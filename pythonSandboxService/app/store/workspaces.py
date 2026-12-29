"""工作区表的全部事务：申请、读取、封存、查询、到期候选、两阶段删除与保留期清理。

这里的每个函数接收一个已打开的 psycopg 连接，在自己的 ``with conn.transaction():``
块里完成全部语句：事务正常结束就提交，抛异常就整体回滚。函数不做借还连接、建池、
断线重连这些提交以外的连接管理，那些归调用方（存储包的服务层包装）。

行为对照改造前的本地文件存储（随本次改造删除的旧存储模块）：

- 一个 run 全库只有一个工作区行（run_id 唯一约束），删除后不重建，generation 永远是 "1"；
- 状态在表里是大写（ACTIVE/DIRTY/DELETING/DELETED/SEALED），模型里是小写，读出时换回；
- 已封存（SEALED）的行在申请时与「删除中」一样回答 WORKSPACE_DELETING：清理意图已经
  落库，它唯一的去向就是删除，新的申请必须被拒，不能把磁盘再交出去；
- 没有目录的封存行（status='SEALED' 且 last_active_at 为空）是一个 run 从未申请过目录时
  落下的永久封存记录：它自己就是终态，永远不会变成已删除，也不参与到期扫描（没有目录
  可删），只按保留期整行删掉；
- 最后活跃时刻只在 ACTIVE 和 DIRTY 上刷新：DELETING/DELETED 保留删除前的时刻做审计，
  封存行的清理时刻由 sealed_at 单独记录。
"""
from __future__ import annotations

import uuid
from typing import List, Optional, Tuple

from psycopg.rows import dict_row

from app.models import (
    AcquireWorkspaceResponse,
    ExecuteRequest,
    WorkspaceExpiryCandidate,
    WorkspaceQueryOutcome,
    WorkspaceResult,
    WorkspaceState,
    parse_rfc3339_utc,
)
from app.store.contracts import (
    DELETE_BUSY,
    DELETE_DONE,
    DELETE_MISSING,
    DELETE_RETRYABLE,
    DELETE_REVOKED,
    DELETE_STARTED,
    EXPIRY_CANDIDATES_PAGE_CAP,
    DeleteDecision,
    QueryDecision,
    SealDecision,
    build_workspace_unavailable_result,
    format_activity_utc,
    workspace_info,
)
from app.store._rows import (
    from_db_time,
    jsonb,
    to_db_time,
    workspace_from_row,
    workspace_status_from_db,
)


def acquire_workspace(
    conn,
    *,
    workspace_id: str,
    run_id: str,
    known_workspace_id: Optional[str],
    known_generation: Optional[str],
    creation_enabled: bool,
) -> AcquireWorkspaceResponse:
    """取得或创建一个 run 的工作区（改造前 acquire_workspace 的语义）。

    带已知身份的申请必须完全匹配（工作区行存在、run_id 一致、generation 一致），
    否则回答 WORKSPACE_IDENTITY_CONFLICT 且不落任何新行——绝不发第二个身份。
    允许创建时先按「run_id 冲突就不插」试插一行 ACTIVE（已有的行把插入挡住，
    所以永远只有一个行）；不允许创建时跳过插入。之后按 run_id 读行：
    已封存回答 WORKSPACE_DELETING；其余状态原样返回（删除中/已删除/脏都让调用方
    看到真实状态）；ACTIVE/DIRTY 顺带刷新最后活跃时刻。没有行且不允许创建时回答
    WORKSPACE_UNSUPPORTED；已有的行不受创建开关影响，照常服务。
    """
    run_id = run_id.strip()
    if not run_id:
        # 与改造前一致：空 run_id 不允许拥有工作区，否则无关的非法调用会塌缩到同一个磁盘上。
        raise ValueError("run_id must not be blank")
    with conn.transaction():
        with conn.cursor(row_factory=dict_row) as cur:
            if known_workspace_id is not None:
                cur.execute(
                    "SELECT run_id, generation FROM alphafrog_sandbox_workspace"
                    " WHERE workspace_id = %s",
                    (known_workspace_id,),
                )
                known = cur.fetchone()
                if (
                    known is None
                    or known["run_id"] != run_id
                    or known["generation"] != known_generation
                ):
                    return AcquireWorkspaceResponse(
                        workspace=None,
                        workspace_result=WorkspaceResult.WORKSPACE_IDENTITY_CONFLICT,
                    )
            if creation_enabled:
                # ON CONFLICT (run_id) DO NOTHING：已有的行（包括已删除的行）把插入挡住，
                # 所以删除后的迟来申请拿到的是原行原状态，而不是新建的第二个工作区。
                cur.execute(
                    "INSERT INTO alphafrog_sandbox_workspace"
                    " (workspace_id, run_id, status, last_active_at)"
                    " VALUES (%s, %s, 'ACTIVE', now())"
                    " ON CONFLICT (run_id) DO NOTHING",
                    (workspace_id, run_id),
                )
            cur.execute(
                "SELECT * FROM alphafrog_sandbox_workspace WHERE run_id = %s",
                (run_id,),
            )
            row = cur.fetchone()
            if row is None:
                # 没有行且这次也没有插入：创建开关关着，这个部署从未给该 run 建过工作区。
                return AcquireWorkspaceResponse(
                    workspace=None,
                    workspace_result=WorkspaceResult.WORKSPACE_UNSUPPORTED,
                )
            if row["status"] == "SEALED":
                # 已封存（含没有目录的封存行）：清理意图已经持久化，按「即将删除」回答。
                return AcquireWorkspaceResponse(
                    workspace=None,
                    workspace_result=WorkspaceResult.WORKSPACE_DELETING,
                )
            if row["status"] in ("ACTIVE", "DIRTY"):
                # 只有活跃状态刷新活动时刻；删除中/已删除/封存保留原时刻做审计。
                cur.execute(
                    "UPDATE alphafrog_sandbox_workspace SET last_active_at = now()"
                    " WHERE workspace_id = %s AND status IN ('ACTIVE', 'DIRTY')",
                    (row["workspace_id"],),
                )
            return AcquireWorkspaceResponse(workspace=workspace_info(workspace_from_row(row)))


def get_workspace(conn, workspace_id: str) -> Optional[WorkspaceState]:
    """按工作区号读一行快照（服务层做唤醒/清除决定时用）；没有就返回 None。"""
    with conn.transaction():
        with conn.cursor(row_factory=dict_row) as cur:
            cur.execute(
                "SELECT * FROM alphafrog_sandbox_workspace WHERE workspace_id = %s",
                (workspace_id,),
            )
            row = cur.fetchone()
            if row is None:
                return None
            return workspace_from_row(row)


def seal_workspace(conn, *, run_id: str, idempotency_key: str) -> SealDecision:
    """把一个 run 的清理意图持久化（幂等）。

    有工作区行就把状态翻成 SEALED（占着名额也封存，持有者之后只释放名额）；一个
    run 从来没有过目录就插一行没有活跃时刻的封存行——它自己就是终态，永远不会
    变成已删除。重复封存原样返回已持久化的记录：与删除幂等键同一规则，第一个键
    留在行上，后来的键照样拿到已有封存的回答。返回的 workspace 恒不为 None。
    """
    run_id = run_id.strip()
    idempotency_key = idempotency_key.strip()
    if not run_id or not idempotency_key:
        raise ValueError("run_id and idempotency_key must not be blank")
    with conn.transaction():
        with conn.cursor(row_factory=dict_row) as cur:
            cur.execute(
                "SELECT * FROM alphafrog_sandbox_workspace WHERE run_id = %s FOR UPDATE",
                (run_id,),
            )
            row = cur.fetchone()
            if row is None:
                # 这个 run 没有过目录：落一行没有活跃时刻的封存行（workspace_id 用新 UUID，
                # 反正没有目录挂在它下面）。并发下另一个连接先插了就由 run_id 唯一约束挡住，
                # 重读拿到已落库的那行。
                cur.execute(
                    "INSERT INTO alphafrog_sandbox_workspace"
                    " (workspace_id, run_id, status, sealed_at, seal_idempotency_key)"
                    " VALUES (%s, %s, 'SEALED', now(), %s)"
                    " ON CONFLICT (run_id) DO NOTHING",
                    (str(uuid.uuid4()), run_id, idempotency_key),
                )
                cur.execute(
                    "SELECT * FROM alphafrog_sandbox_workspace WHERE run_id = %s",
                    (run_id,),
                )
                row = cur.fetchone()
            elif row["status"] not in ("DELETING", "DELETED", "SEALED"):
                # 只有还在活跃状态的行才需要翻成封存；删除中/已删除/已封存保持原样，
                # 第一个封存键也保持不动。
                cur.execute(
                    "UPDATE alphafrog_sandbox_workspace"
                    " SET status = 'SEALED', sealed_at = now(),"
                    " seal_idempotency_key = %s, status_changed_at = now()"
                    " WHERE workspace_id = %s",
                    (idempotency_key, row["workspace_id"]),
                )
            cur.execute(
                "SELECT * FROM alphafrog_sandbox_workspace WHERE workspace_id = %s",
                (row["workspace_id"],),
            )
            return SealDecision(sealed=True, workspace=workspace_from_row(cur.fetchone()))


def query_workspace(conn, run_id: str) -> QueryDecision:
    """按 run 只读三态查询，从不创建（改造前 query_workspace 的语义）。

    已删除回答 FOUND_DELETED（审计行仍带着旧身份，调用方据此拒绝错投的回答）；
    其余任何行（含没有目录的封存行）回答 FOUND；没有任何记录回答 NOT_FOUND——
    那不代表已成功删除，磁盘可能在别的泳道或别的部署代次上。
    """
    run_id = run_id.strip()
    if not run_id:
        raise ValueError("run_id must not be blank")
    with conn.transaction():
        with conn.cursor(row_factory=dict_row) as cur:
            cur.execute(
                "SELECT * FROM alphafrog_sandbox_workspace WHERE run_id = %s",
                (run_id,),
            )
            row = cur.fetchone()
            if row is None:
                return QueryDecision(
                    outcome=WorkspaceQueryOutcome.WORKSPACE_QUERY_NOT_FOUND
                )
            workspace = workspace_from_row(row)
            if row["status"] == "DELETED":
                return QueryDecision(
                    outcome=WorkspaceQueryOutcome.WORKSPACE_QUERY_FOUND_DELETED,
                    workspace=workspace,
                )
            return QueryDecision(
                outcome=WorkspaceQueryOutcome.WORKSPACE_QUERY_FOUND,
                workspace=workspace,
            )


def list_workspace_expiry_candidates(
    conn, *, page_size: int, page_token: str = ""
) -> Tuple[List[WorkspaceExpiryCandidate], str]:
    """到期扫描的一页候选：未删除、有过活动的工作区，按工作区号排序。

    没有目录的封存行（最后活跃时刻为空）不参与到期扫描——它们没有目录可删，
    只按保留期删行；已删除的行也被排除，它的审计按 run 永远可查，不该把
    候选页淹没在历史里。弱一致游标：令牌是上一页最后一行的工作区号，并发
    写入可能重复或跳过某行，每行自带 run_id 和活动时刻供调用方逐行复核。
    页大小超过上限时按上限服务。令牌不是本方法发过的工作区号时抛 ValueError（输入错误）。
    """
    if page_size <= 0:
        raise ValueError("page_size must be positive")
    if page_token:
        try:
            uuid.UUID(page_token)
        except (ValueError, AttributeError, TypeError):
            raise ValueError("page_token must be a workspace_id issued by this method") from None
    limit = min(page_size, EXPIRY_CANDIDATES_PAGE_CAP)
    with conn.transaction():
        with conn.cursor(row_factory=dict_row) as cur:
            cur.execute(
                "SELECT run_id, workspace_id, generation, status, last_active_at"
                " FROM alphafrog_sandbox_workspace"
                " WHERE status <> 'DELETED' AND last_active_at IS NOT NULL"
                " AND (%s::uuid IS NULL OR workspace_id > %s::uuid)"
                " ORDER BY workspace_id"
                " LIMIT %s",
                # 令牌为空表示从头翻页：空串不能转成 UUID，改传 NULL 走无令牌分支。
                (page_token or None, page_token or None, limit + 1),
            )
            rows = cur.fetchall()
    # 多取一行只为判断「还有没有下一页」；有下一页时令牌 = 本页最后一行的工作区号。
    more = len(rows) > limit
    page = rows[:limit]
    next_token = str(page[-1]["workspace_id"]) if more and page else ""
    candidates = [
        WorkspaceExpiryCandidate(
            run_id=row["run_id"],
            workspace_id=str(row["workspace_id"]),
            workspace_generation=row["generation"],
            status=workspace_status_from_db(row["status"]),
            last_active_at=format_activity_utc(from_db_time(row["last_active_at"])),
        )
        for row in page
    ]
    return candidates, next_token


def delete_workspace_begin(
    conn,
    *,
    workspace_id: str,
    idempotency_key: str,
    expected_last_active_at: Optional[str] = None,
) -> DeleteDecision:
    """删除第一阶段：持久写入「删除中」，在任何磁盘/容器操作之前完成。

    与改造前 delete_workspace_begin 一致：没有行回答 MISSING；已删除回答幂等的
    DONE；带扫描时刻的条件删除在库里按时间值（不按字符串拼写）复核，扫描之后
    又有过活动或根本没有活动时刻就回答 REVOKED，什么都不删；已经在删除中则继续
    （第一个幂等键保持不动）；持有者任务还在运行中回答 BUSY，删除稍后再试。
    真正进入删除中的那一步把同一工作区还在排队的任务全部记失败（工作区删除了，
    不能留任务等一个永远不会来的唤醒），记失败用的合成结果与改造前同一个构造器
    （build_workspace_unavailable_result），失败原因 WORKSPACE_DELETING。
    """
    workspace_id = workspace_id.strip()
    idempotency_key = idempotency_key.strip()
    with conn.transaction():
        with conn.cursor(row_factory=dict_row) as cur:
            cur.execute(
                "SELECT * FROM alphafrog_sandbox_workspace"
                " WHERE workspace_id = %s FOR UPDATE",
                (workspace_id,),
            )
            row = cur.fetchone()
            if row is None:
                return DeleteDecision(outcome=DELETE_MISSING)
            workspace = workspace_from_row(row)
            if row["status"] == "DELETED":
                # 已删除后的每次重复都拿到同一份稳定的幂等回答。
                return DeleteDecision(outcome=DELETE_DONE, workspace=workspace)
            if expected_last_active_at is not None and row["status"] != "DELETING":
                # 格式非法是输入错误不是时刻不匹配：先解析（ValueError 向上传播），
                # 任何状态变化都没发生。时刻按时间值比较：调用方可能用等价但不同
                # 的拼写重新序列化过同一个瞬间。
                expected_moment = parse_rfc3339_utc(expected_last_active_at)
                cur.execute(
                    "SELECT (last_active_at IS NULL OR last_active_at <> %s::timestamptz)"
                    " AS stale FROM alphafrog_sandbox_workspace WHERE workspace_id = %s",
                    (to_db_time(expected_moment), workspace_id),
                )
                if cur.fetchone()["stale"]:
                    return DeleteDecision(
                        outcome=DELETE_REVOKED, workspace=workspace
                    )
            if row["status"] == "DELETING":
                # 未完成的删除重试就是继续；第一个键保持不动（共享结果的幂等）。
                # 一旦删除意图存在，活动时刻被冻结，不再做条件复核。
                if not row["delete_idempotency_key"]:
                    cur.execute(
                        "UPDATE alphafrog_sandbox_workspace"
                        " SET delete_idempotency_key = %s WHERE workspace_id = %s",
                        (idempotency_key, workspace_id),
                    )
                return DeleteDecision(outcome=DELETE_STARTED, workspace=workspace)
            # N-47 步骤 1：同一事务先清理该工作区已过期（expires_at <= now()）的租约行，
            # 并在占用槽仍等于被删租约的 holder_id 时先清空占用槽——不等后台清理任务。
            cur.execute(
                "DELETE FROM alphafrog_sandbox_file_holder"
                " WHERE workspace_id = %s AND expires_at <= now()"
                " RETURNING holder_id",
                (workspace_id,),
            )
            expired_holders = {
                str(item["holder_id"]) for item in cur.fetchall()
            }
            holder_value = row["holder_task_id"]
            if holder_value is not None and str(holder_value) in expired_holders:
                cur.execute(
                    "UPDATE alphafrog_sandbox_workspace SET holder_task_id = NULL"
                    " WHERE workspace_id = %s AND holder_task_id = %s",
                    (workspace_id, holder_value),
                )
                row["holder_task_id"] = None
                workspace = workspace_from_row(row)
            # N-47 步骤 2：槽仍非空时只有两种情况让删除让路——任务表存在
            # task_id = holder 且 RUNNING 的任务，或租约表存在 holder_id = holder
            # 且 expires_at > now() 的未过期租约行。
            if row["holder_task_id"] is not None:
                # 持有者的申请刚赢下并发：这一轮删除让路，稍后重试。
                cur.execute(
                    "SELECT 1 FROM alphafrog_sandbox_task"
                    " WHERE task_id = %s AND status = 'RUNNING'",
                    (row["holder_task_id"],),
                )
                if cur.fetchone() is not None:
                    return DeleteDecision(outcome=DELETE_BUSY, workspace=workspace)
                cur.execute(
                    "SELECT 1 FROM alphafrog_sandbox_file_holder"
                    " WHERE holder_id = %s AND expires_at > now()",
                    (row["holder_task_id"],),
                )
                if cur.fetchone() is not None:
                    return DeleteDecision(outcome=DELETE_BUSY, workspace=workspace)
                # 其余情况（任务已非 RUNNING，或租约行已不存在/已过期）：先把
                # holder_task_id 置空（仅当仍等于刚读到的值），再按基线翻成 DELETING。
                cur.execute(
                    "UPDATE alphafrog_sandbox_workspace SET holder_task_id = NULL"
                    " WHERE workspace_id = %s AND holder_task_id = %s",
                    (workspace_id, row["holder_task_id"]),
                )
                row["holder_task_id"] = None
                workspace = workspace_from_row(row)
            # 同一个事务里两件事：工作区进入删除中；同工作区还在排队的任务全部记失败。
            cur.execute(
                "UPDATE alphafrog_sandbox_workspace"
                " SET status = 'DELETING', status_changed_at = now(),"
                " delete_idempotency_key = %s"
                " WHERE workspace_id = %s",
                (idempotency_key, workspace_id),
            )
            cur.execute(
                "SELECT task_id, request FROM alphafrog_sandbox_task"
                " WHERE workspace_id = %s AND status = 'QUEUED' FOR UPDATE",
                (workspace_id,),
            )
            for sibling in cur.fetchall():
                # 逐行用与改造前相同的构造器拼合成结果（没有请求体的排队任务按
                # resource_class=UNKNOWN 处理），错误说明也沿用改造前的写法。
                request = (
                    ExecuteRequest.model_validate(sibling["request"])
                    if sibling["request"] is not None
                    else None
                )
                result = build_workspace_unavailable_result(
                    request, "WORKSPACE_DELETING"
                )
                cur.execute(
                    "UPDATE alphafrog_sandbox_task"
                    " SET status = 'FAILED', error = %s,"
                    " retryable = FALSE, finished_at = now(), result = %s"
                    " WHERE task_id = %s AND status = 'QUEUED'",
                    (
                        f"workspace {workspace_id} entered deletion; task not re-admitted",
                        jsonb(result),
                        sibling["task_id"],
                    ),
                )
            cur.execute(
                "SELECT * FROM alphafrog_sandbox_workspace WHERE workspace_id = %s",
                (workspace_id,),
            )
            return DeleteDecision(
                outcome=DELETE_STARTED, workspace=workspace_from_row(cur.fetchone())
            )


def delete_workspace_finish(
    conn, *, workspace_id: str, disk_removed: bool
) -> DeleteDecision:
    """删除第二阶段：磁盘结果落成终态记账。

    只有确认目录已删才写不可撤销的已删除审计行；没删掉就留在可重试的删除中，
    下一次删除继续。审计行在保留期内永远存在、上面没有用户文件——带着死身份
    的迟到申请拿到稳定的「已删除」回答，而不是悄悄重建。
    """
    workspace_id = workspace_id.strip()
    with conn.transaction():
        with conn.cursor(row_factory=dict_row) as cur:
            cur.execute(
                "SELECT * FROM alphafrog_sandbox_workspace"
                " WHERE workspace_id = %s FOR UPDATE",
                (workspace_id,),
            )
            row = cur.fetchone()
            if row is None:
                return DeleteDecision(outcome=DELETE_MISSING)
            workspace = workspace_from_row(row)
            if row["status"] == "DELETED":
                return DeleteDecision(outcome=DELETE_DONE, workspace=workspace)
            if row["status"] != "DELETING":
                # 没有进行中的删除就没有第二阶段可收尾。
                return DeleteDecision(outcome=DELETE_BUSY, workspace=workspace)
            if not disk_removed:
                return DeleteDecision(
                    outcome=DELETE_RETRYABLE, workspace=workspace
                )
            cur.execute(
                "UPDATE alphafrog_sandbox_workspace"
                " SET status = 'DELETED', deleted_at = now(), status_changed_at = now()"
                " WHERE workspace_id = %s",
                (workspace_id,),
            )
            cur.execute(
                "SELECT * FROM alphafrog_sandbox_workspace WHERE workspace_id = %s",
                (workspace_id,),
            )
            return DeleteDecision(
                outcome=DELETE_DONE, workspace=workspace_from_row(cur.fetchone())
            )


def sweep_workspace_retention(conn, *, retention_days: int) -> int:
    """保留期清理：删掉过期的已删除行与没有目录的封存行，返回删掉的行数。

    已删除行按 deleted_at 计龄；没有目录的封存行按 sealed_at 计龄。有目录的
    封存行（最后活跃时刻非空）不在这里删——它要正常走到期扫描加两阶段删除，
    删完之后下一轮保留期才会收走审计行。
    """
    with conn.transaction():
        with conn.cursor() as cur:
            cur.execute(
                "DELETE FROM alphafrog_sandbox_workspace"
                " WHERE (status = 'DELETED' AND deleted_at < now() - make_interval(days => %s::int))"
                " OR (status = 'SEALED' AND last_active_at IS NULL"
                "     AND sealed_at < now() - make_interval(days => %s::int))",
                (retention_days, retention_days),
            )
            return cur.rowcount
