"""任务表的全部事务。

每个函数接收一个已打开的 psycopg 连接，在自己的 `with conn.transaction():` 里完成，
不管理连接。共同规则（《需求具体怎么做》3.3 节）：
1. 一个任务从登记起只属于一个操作号；同一操作号重复提交返回已有任务，指纹不同则冲突。
2. 只有排队中的任务能开始，开始时就占用所属工作区的单写者名额，两件事同一次事务；
   工作区被占用时任务留在排队。
3. 只有运行中且持有实例仍是自己的任务能写入终态；租约到期的任务由清理扫描记为失败。
4. 任务进入终态后不再改变；写回终态即释放工作区；只有租约到期失联时才标脏。
5. 排队中的任务收到取消立即取消；运行中的任务只记取消意图，终态由执行器写回。
"""
from __future__ import annotations

import uuid
from typing import Any, Callable, Dict, List, Optional, Sequence, Tuple

from psycopg.rows import dict_row

from app.models import (
    ExecuteRequest,
    ExecuteResult,
    Task,
    TaskStatus,
    WorkspaceResult,
    WorkspaceStatus,
)
from app.store._rows import from_db_time, jsonb, task_from_row, to_db_time, workspace_status_from_db
from app.store.contracts import (
    AdmissionExhaustedError,
    CancelDecision,
    CompletionCandidate,
    ContainerReclaimVerdict,
    CreateDecision,
    ExclusiveBegin,
    OperationConflictError,
    RECLAIM_IN_FLIGHT,
    RECLAIM_RECLAIMABLE,
    RECLAIM_UNTOUCHED,
    build_canceled_result,
    build_queue_timeout_result,
    build_restart_failed_result,
    build_workspace_unavailable_result,
    normalize_identity,
    request_payload_digest,
)

TASK_COLUMNS = """
    task_id, operation_id, status, request, request_fingerprint, result, error, resource_usage,
    retryable, effective_output_limits, runtime_image_ref, container_identity, container_id,
    cancel_requested, cancel_reason, workspace_id, run_id, owner_instance_id, lease_expires_at,
    created_at, started_at, finished_at
"""

# 排队名额计数用的咨询锁键：两个实例同时登记时，不会都数到「还差一个」然后各插一条
QUEUE_LOCK_KEY = 72651

# 容器标签前缀，与沙箱镜像内的对账脚本约定一致
_LABEL_PREFIX = "com.alphafrog.sandbox."


# ---------------------------------------------------------------- 读取

def get_task(conn, task_id: str) -> Optional[Task]:
    with conn.cursor(row_factory=dict_row) as cur:
        cur.execute(f"SELECT {TASK_COLUMNS} FROM alphafrog_sandbox_task WHERE task_id = %s", (task_id,))
        row = cur.fetchone()
    return task_from_row(row) if row is not None else None


def get_by_operation_id(conn, operation_id: str) -> Optional[Task]:
    with conn.cursor(row_factory=dict_row) as cur:
        cur.execute(f"SELECT {TASK_COLUMNS} FROM alphafrog_sandbox_task WHERE operation_id = %s", (operation_id,))
        row = cur.fetchone()
    return task_from_row(row) if row is not None else None


def list_queued_tasks(conn, *, limit: int = 1000) -> List[Task]:
    """启动时按部分索引取排队中的任务（按登记先后），交给服务层重新入队。"""
    with conn.cursor(row_factory=dict_row) as cur:
        cur.execute(
            f"SELECT {TASK_COLUMNS} FROM alphafrog_sandbox_task WHERE status = 'QUEUED' ORDER BY created_at LIMIT %s",
            (limit,),
        )
        return [task_from_row(row) for row in cur.fetchall()]


def list_inflight_image_refs(conn) -> List[str]:
    """排队中与运行中的任务正在引用的镜像引用（去重）。镜像清理脚本据此决定哪些镜像不能删。

    云端任务的引用形如 ``aliyun:<地域>:<模板>``，不是本机 Docker 镜像，不参与镜像清理。
    """
    with conn.cursor() as cur:
        cur.execute(
            """
            SELECT DISTINCT runtime_image_ref FROM alphafrog_sandbox_task
            WHERE status IN ('QUEUED', 'RUNNING') AND runtime_image_ref IS NOT NULL
              AND runtime_image_ref NOT LIKE 'aliyun:%'
            """
        )
        return [row[0] for row in cur.fetchall()]


def gate_workspace(
    conn,
    *,
    workspace_id: str,
    run_id: Optional[str],
    generation: Optional[str],
    creation_enabled: bool = True,
) -> Optional[WorkspaceResult]:
    """带工作区的请求在登记前的准入检查；返回 None 表示通过。

    顺序与改造前一致：不存在、运行号不匹配、代数不匹配、已删除、删除中或已封存、已标脏。
    工作区不存在时：创建开关关着回答「不支持」（这个部署不会给该身份建工作区），开着回答「不存在」。
    """
    with conn.cursor(row_factory=dict_row) as cur:
        cur.execute(
            "SELECT run_id, generation, status FROM alphafrog_sandbox_workspace WHERE workspace_id = %s",
            (workspace_id,),
        )
        row = cur.fetchone()
    if row is None:
        if not creation_enabled:
            return WorkspaceResult.WORKSPACE_UNSUPPORTED
        return WorkspaceResult.WORKSPACE_NOT_FOUND
    if run_id is not None and row["run_id"] != run_id:
        return WorkspaceResult.WORKSPACE_OWNERSHIP_MISMATCH
    if generation is not None and row["generation"] != generation:
        return WorkspaceResult.WORKSPACE_IDENTITY_CONFLICT
    status = workspace_status_from_db(row["status"])
    if status == WorkspaceStatus.DELETED:
        return WorkspaceResult.WORKSPACE_DELETED
    if status in (WorkspaceStatus.DELETING, WorkspaceStatus.SEALED):
        return WorkspaceResult.WORKSPACE_DELETING
    if status == WorkspaceStatus.DIRTY:
        return WorkspaceResult.WORKSPACE_DIRTY
    return None


def _request_or_none(request_json: Any) -> Optional[ExecuteRequest]:
    return ExecuteRequest.model_validate(request_json) if request_json is not None else None


def _lookup_existing(
    conn, operation_id: str, fingerprint: str, request: Optional[ExecuteRequest] = None
) -> Optional[CreateDecision]:
    """按操作号找已有任务：指纹相同返回已有任务，不同则冲突，没有则 None。

    传入 request 时再比一遍请求体摘要（按请求体现算，表里不存）：同一操作号、同一指纹
    但请求体不同也按冲突处理，与改造前一致——客户端算错指纹时不能悄悄拿回旧任务。
    已取消任务没有请求体时跳过这一步。
    """
    with conn.cursor(row_factory=dict_row) as cur:
        cur.execute(
            f"SELECT {TASK_COLUMNS} FROM alphafrog_sandbox_task WHERE operation_id = %s",
            (operation_id,),
        )
        row = cur.fetchone()
    if row is None:
        return None
    if (row["request_fingerprint"] or "") != fingerprint:
        raise OperationConflictError(
            "operation_id is already bound to a different request fingerprint"
        )
    if request is not None and row["request"] is not None:
        if request_payload_digest(_request_or_none(row["request"])) != request_payload_digest(request):
            raise OperationConflictError(
                "operation_id is already bound to a different request payload"
            )
    return CreateDecision(task=task_from_row(row), existing=True)


def find_existing(
    conn, *, request: ExecuteRequest, creation_enabled: bool = True
) -> Optional[CreateDecision]:
    """登记前的重复提交检查（只读）：None 表示操作号未知，可以登记。"""
    with conn.transaction():
        refused = _refused_by_workspace(conn, request, creation_enabled=creation_enabled)
        if refused is not None:
            return refused
        if not request.operation_id:
            return None
        operation_id, fingerprint = normalize_identity(request.operation_id, request.request_fingerprint)
        return _lookup_existing(conn, operation_id, fingerprint, request)


def _refused_by_workspace(
    conn, request: ExecuteRequest, *, creation_enabled: bool = True
) -> Optional[CreateDecision]:
    if request.workspace_id is None:
        return None
    result = gate_workspace(
        conn,
        workspace_id=request.workspace_id,
        run_id=request.run_id,
        generation=request.workspace_generation,
        creation_enabled=creation_enabled,
    )
    if result is None:
        return None
    return CreateDecision(task=None, existing=False, workspace_result=result)


# ---------------------------------------------------------------- 规则 1：登记

def create_task(
    conn, *, task: Task, queue_cap: Optional[int], creation_enabled: bool = True
) -> CreateDecision:
    """登记一个新任务并占用排队名额。

    顺序：工作区准入 → 重复提交检查（重复提交不占名额）→ 排队名额 → 插入。
    返回的 task 与传入的是同一个对象（指纹规范化后写回），existing 为 False。
    """
    request = task.request
    if request is None:
        raise ValueError("task.request is required to create a task")
    with conn.transaction():
        refused = _refused_by_workspace(conn, request, creation_enabled=creation_enabled)
        if refused is not None:
            return refused
        with conn.cursor() as cur:
            cur.execute("SELECT pg_advisory_xact_lock(%s)", (QUEUE_LOCK_KEY,))
        # 与改造前一致：指纹规范化结果和请求摘要写回任务对象（Task 上没有操作号字段，操作号只在请求体里）
        task.request_fingerprint = (request.request_fingerprint or "").strip().lower() or None
        task.payload_digest = request_payload_digest(request)
        if request.operation_id:
            operation_id, fingerprint = normalize_identity(request.operation_id, request.request_fingerprint)
            existing = _lookup_existing(conn, operation_id, fingerprint, request)
            if existing is not None:
                return existing
        else:
            operation_id, fingerprint = None, None
        if queue_cap is not None:
            with conn.cursor() as cur:
                cur.execute("SELECT count(*) FROM alphafrog_sandbox_task WHERE status = 'QUEUED'")
                queued = cur.fetchone()[0]
            if queued >= queue_cap:
                raise AdmissionExhaustedError(
                    f"sandbox admission quota exhausted ({queued} admitted tasks not yet started, limit {queue_cap})"
                )
        with conn.cursor() as cur:
            # 操作号撞上唯一约束只会来自「取消比创建先到」登记的已取消任务（取消不走上面的咨询锁）：
            # 这次插入作废，改按已有任务回答，与重复提交同一分支。
            cur.execute(
                """
                INSERT INTO alphafrog_sandbox_task
                    (task_id, operation_id, status, request, request_fingerprint, retryable,
                     effective_output_limits, runtime_image_ref, workspace_id, run_id, created_at)
                VALUES (%s, %s, 'QUEUED', %s, %s, %s, %s, %s, %s, %s, %s)
                ON CONFLICT (operation_id) DO NOTHING
                RETURNING created_at
                """,
                (
                    task.task_id, operation_id, jsonb(request), fingerprint, task.retryable,
                    jsonb(task.effective_output_limits), task.runtime_image_ref,
                    request.workspace_id, request.run_id, to_db_time(task.created_at),
                ),
            )
            inserted = cur.fetchone()
            if inserted is None:
                return _lookup_existing(conn, operation_id, fingerprint, request)
            task.created_at = from_db_time(inserted[0])
        if request.workspace_id is not None:
            with conn.cursor() as cur:
                cur.execute(
                    "UPDATE alphafrog_sandbox_workspace SET last_active_at = now() WHERE workspace_id = %s AND status IN ('ACTIVE', 'DIRTY')",
                    (request.workspace_id,),
                )
        return CreateDecision(task=task, existing=False)


# ---------------------------------------------------------------- 规则 2、3：开始

def begin_execution_exclusive(conn, *, task_id: str, instance_id: str, lease_seconds: float) -> ExclusiveBegin:
    """把排队中的任务改为运行中并占用工作区名额，同一次事务完成。

    先改任务行、再占工作区；占不到就退回到事务内的保存点，任务恢复排队。
    """
    with conn.transaction():
        with conn.cursor() as cur:
            cur.execute("SAVEPOINT begin_task")
            cur.execute(
                """
                UPDATE alphafrog_sandbox_task
                SET status = 'RUNNING', started_at = now(), owner_instance_id = %s,
                    lease_expires_at = now() + make_interval(secs => %s)
                WHERE task_id = %s AND status = 'QUEUED'
                RETURNING workspace_id
                """,
                (instance_id, lease_seconds, task_id),
            )
            got = cur.fetchone()
            if got is None:
                return ExclusiveBegin(task=None)
            workspace_id = got[0]
            if workspace_id is not None:
                # 用「跳过已上锁行」的方式锁工作区：别的实例或完成写回正占着它时不等待，直接按占用处理
                cur.execute(
                    """
                    WITH picked AS (
                        SELECT workspace_id FROM alphafrog_sandbox_workspace
                        WHERE workspace_id = %s AND status = 'ACTIVE' AND holder_task_id IS NULL
                          AND (
                                restore_in_progress IS NOT TRUE
                                OR restore_lock_expires_at IS NULL
                                OR restore_lock_expires_at < now()
                          )
                        FOR UPDATE SKIP LOCKED
                    )
                    UPDATE alphafrog_sandbox_workspace w
                    SET holder_task_id = %s, last_active_at = now(), status_changed_at = now(),
                        restore_in_progress = FALSE, restore_lock_expires_at = NULL
                    FROM picked WHERE w.workspace_id = picked.workspace_id
                    """,
                    (workspace_id, task_id),
                )
                if cur.rowcount != 1:
                    cur.execute("ROLLBACK TO SAVEPOINT begin_task")
                    cur.execute(
                        "SELECT status FROM alphafrog_sandbox_workspace WHERE workspace_id = %s",
                        (workspace_id,),
                    )
                    row = cur.fetchone()
                    status = workspace_status_from_db(row[0]) if row is not None else None
                    if status == WorkspaceStatus.ACTIVE:
                        return ExclusiveBegin(task=None, busy=True)
                    label = status.value if status is not None else "missing"
                    cur.execute("SELECT request FROM alphafrog_sandbox_task WHERE task_id = %s", (task_id,))
                    request_json = cur.fetchone()[0]
                    result = build_workspace_unavailable_result(_request_or_none(request_json), "WORKSPACE_UNAVAILABLE")
                    cur.execute(
                        """
                        UPDATE alphafrog_sandbox_task
                        SET status = 'FAILED', error = %s, retryable = FALSE, finished_at = now(),
                            result = %s, resource_usage = %s
                        WHERE task_id = %s AND status = 'QUEUED'
                        """,
                        (
                            f"workspace {workspace_id} is not acquirable (status={label}); task failed without execution",
                            jsonb(result), jsonb(result.resource_usage), task_id,
                        ),
                    )
        snapshot = get_task(conn, task_id)
        if snapshot is None or snapshot.status != TaskStatus.RUNNING:
            return ExclusiveBegin(task=None)
        return ExclusiveBegin(task=snapshot)


# ---------------------------------------------------------------- 规则 4、5：写回与取消

def complete_execution(conn, *, task_id: str, instance_id: str, candidate: CompletionCandidate) -> Task:
    """持有实例写回终态并释放工作区名额。返回任务当前记录。

    只有运行中且持有实例是自己的任务能写入；迟到的写回（租约已到期被清理、任务已终态）
    不改变任何记录，原样返回当前记录。
    """
    if candidate.status not in (TaskStatus.SUCCEEDED, TaskStatus.FAILED, TaskStatus.CANCELED):
        raise ValueError("completion status must be SUCCEEDED, FAILED or CANCELED")
    with conn.transaction():
        with conn.cursor() as cur:
            cur.execute(
                """
                UPDATE alphafrog_sandbox_task
                SET status = %s, error = %s, result = %s, resource_usage = %s, retryable = %s,
                    finished_at = now(), owner_instance_id = NULL, lease_expires_at = NULL
                WHERE task_id = %s AND status = 'RUNNING' AND owner_instance_id = %s
                RETURNING workspace_id
                """,
                (
                    candidate.status.value, candidate.error, jsonb(candidate.result),
                    jsonb(candidate.result.resource_usage), candidate.result.retryable,
                    task_id, instance_id,
                ),
            )
            got = cur.fetchone()
            if got is not None and got[0] is not None:
                cur.execute(
                    """
                    UPDATE alphafrog_sandbox_workspace
                    SET holder_task_id = NULL, status_changed_at = now(),
                        last_active_at = CASE WHEN status IN ('ACTIVE', 'DIRTY') THEN now() ELSE last_active_at END
                    WHERE workspace_id = %s AND holder_task_id = %s
                    """,
                    (got[0], task_id),
                )
        current = get_task(conn, task_id)
        if current is None:
            raise KeyError(f"unknown task: {task_id}")
        return current


def _cancel_existing(conn, task_id: str, status: TaskStatus, reason: Optional[str]) -> CancelDecision:
    """按任务当前状态分派取消：排队中直接取消，运行中只记意图，终态原样返回。"""
    with conn.cursor() as cur:
        if status == TaskStatus.QUEUED:
            # 结果里的资源档位取自任务自己的请求体
            cur.execute("SELECT request FROM alphafrog_sandbox_task WHERE task_id = %s", (task_id,))
            request_json = cur.fetchone()[0]
            result = build_canceled_result(_request_or_none(request_json))
            cur.execute(
                """
                UPDATE alphafrog_sandbox_task
                SET status = 'CANCELED', cancel_requested = TRUE, cancel_reason = %s, retryable = FALSE,
                    result = %s, resource_usage = %s, finished_at = now()
                WHERE task_id = %s AND status = 'QUEUED'
                """,
                (reason, jsonb(result), jsonb(result.resource_usage), task_id),
            )
            return CancelDecision("CANCELED", task_id, TaskStatus.CANCELED)
        if status == TaskStatus.RUNNING:
            cur.execute(
                "UPDATE alphafrog_sandbox_task SET cancel_requested = TRUE, cancel_reason = %s WHERE task_id = %s",
                (reason, task_id),
            )
            return CancelDecision("CANCEL_INTENT_RECORDED", task_id, TaskStatus.RUNNING)
        return CancelDecision("ALREADY_TERMINAL", task_id, status)


def cancel_by_task_id(conn, *, task_id: str, reason: Optional[str]) -> CancelDecision:
    """按任务号取消。取消请求号不再落库：同一请求重复提交时返回任务当前记录。"""
    with conn.transaction():
        with conn.cursor(row_factory=dict_row) as cur:
            cur.execute(
                "SELECT task_id, status FROM alphafrog_sandbox_task WHERE task_id = %s FOR UPDATE",
                (task_id.strip(),),
            )
            row = cur.fetchone()
        if row is None:
            return CancelDecision("NOT_FOUND", None, None)
        return _cancel_existing(conn, str(row["task_id"]), TaskStatus(row["status"]), reason)


def cancel_by_operation(conn, *, operation_id: str, fingerprint: str, reason: Optional[str]) -> CancelDecision:
    """按操作号取消。操作号还没登记时登记一条没有请求体的已取消任务（取消可能比创建先到）。

    这条已取消任务的指纹取自取消请求，之后同一操作号的创建请求按规则 1 拿到它，不会执行。
    """
    operation_id, fingerprint = normalize_identity(operation_id, fingerprint)
    with conn.transaction():
        with conn.cursor(row_factory=dict_row) as cur:
            cur.execute(
                "SELECT task_id, status, request_fingerprint FROM alphafrog_sandbox_task WHERE operation_id = %s FOR UPDATE",
                (operation_id,),
            )
            row = cur.fetchone()
            if row is None:
                new_id = str(uuid.uuid4())
                result = build_canceled_result(None)
                cur.execute(
                    """
                    INSERT INTO alphafrog_sandbox_task
                        (task_id, operation_id, status, request_fingerprint, result, resource_usage, retryable,
                         cancel_requested, cancel_reason, finished_at)
                    VALUES (%s, %s, 'CANCELED', %s, %s, %s, FALSE, TRUE, %s, now())
                    ON CONFLICT (operation_id) DO NOTHING
                    """,
                    (new_id, operation_id, fingerprint, jsonb(result), jsonb(result.resource_usage), reason),
                )
                if cur.rowcount == 1:
                    return CancelDecision("CANCELED", new_id, TaskStatus.CANCELED)
                # 并发：另一个实例刚登记了这个操作号，按已有任务处理
                cur.execute(
                    "SELECT task_id, status, request_fingerprint FROM alphafrog_sandbox_task WHERE operation_id = %s FOR UPDATE",
                    (operation_id,),
                )
                row = cur.fetchone()
        if (row["request_fingerprint"] or "") != fingerprint:
            raise OperationConflictError(
                "cancel request_fingerprint does not match the fingerprint bound to this operation_id"
            )
        return _cancel_existing(conn, str(row["task_id"]), TaskStatus(row["status"]), reason)


# ---------------------------------------------------------------- 容器身份

def prepare_container_identity(conn, *, task_id: str, instance_id: str, deployment_id: str) -> Dict[str, str]:
    """在容器创建之前持久化容器标签（实例、任务、工作区、部署标识），对账时按它核对。"""
    with conn.transaction():
        with conn.cursor(row_factory=dict_row) as cur:
            cur.execute("SELECT request FROM alphafrog_sandbox_task WHERE task_id = %s", (task_id,))
            row = cur.fetchone()
            if row is None:
                raise KeyError(f"unknown task: {task_id}")
            labels = {
                _LABEL_PREFIX + "store-instance": instance_id,
                _LABEL_PREFIX + "task-id": task_id,
                _LABEL_PREFIX + "deployment-id": deployment_id,
            }
            request = ExecuteRequest.model_validate(row["request"]) if row["request"] is not None else None
            if request is not None and request.workspace_id:
                labels[_LABEL_PREFIX + "workspace-id"] = request.workspace_id
                labels[_LABEL_PREFIX + "workspace-generation"] = request.workspace_generation or ""
            cur.execute(
                "UPDATE alphafrog_sandbox_task SET container_identity = %s WHERE task_id = %s",
                (jsonb(labels), task_id),
            )
    return dict(labels)


def record_container_id(conn, *, task_id: str, container_id: Optional[str]) -> None:
    """把创建出来的容器号写回任务记录；空值或未知任务时不做任何事。"""
    if not container_id:
        return
    with conn.transaction():
        with conn.cursor() as cur:
            cur.execute(
                "UPDATE alphafrog_sandbox_task SET container_id = %s WHERE task_id = %s",
                (container_id, task_id),
            )


def container_reclaim_verdict(conn, *, task_id: str) -> ContainerReclaimVerdict:
    """启动对账的只读裁决：数据库里的任务记录还担不担得起一个活容器。

    租约是否仍有效用数据库时钟（now()）算，与续租、到期扫描同一个时钟；
    只读、不写行、不上锁。裁决规则：
    只有「运行中且租约仍有效」判在途（RECLAIM_IN_FLIGHT）——蓝绿切换并存时
    这台容器是旧实例正在执行的任务，清扫必须放行（不论容器本体是否还在运行，
    旧实例关闭核验可能还要读一个已退出的容器）；
    查不到行判不碰（RECLAIM_UNTOUCHED）——与分类函数对「查无此任务」判身份
    不符的既有口径一致，分类之后、裁决之前行刚被删掉的竞态也绝不触碰容器；
    其余一律判可回收（RECLAIM_RECLAIMABLE）：已终态、运行中但租约为空或已
    到期（持有实例已失联，保持崩溃后重启的清理能力）、排队中（正常流程到
    不了，属异常窗口）。调用方对可回收的容器照旧停止删除。
    """
    with conn.cursor(row_factory=dict_row) as cur:
        cur.execute(
            """
            SELECT status, owner_instance_id, lease_expires_at,
                   (lease_expires_at IS NOT NULL AND lease_expires_at >= now()) AS lease_alive
            FROM alphafrog_sandbox_task
            WHERE task_id = %s
            """,
            (task_id,),
        )
        row = cur.fetchone()
    if row is None:
        return ContainerReclaimVerdict(found=False, verdict=RECLAIM_UNTOUCHED)
    lease_alive = bool(row["lease_alive"])
    in_flight = row["status"] == TaskStatus.RUNNING.value and lease_alive
    return ContainerReclaimVerdict(
        found=True,
        status=row["status"],
        owner_instance_id=row["owner_instance_id"],
        lease_expires_at=from_db_time(row["lease_expires_at"]),
        lease_alive=lease_alive,
        verdict=RECLAIM_IN_FLIGHT if in_flight else RECLAIM_RECLAIMABLE,
    )


# ---------------------------------------------------------------- 规则 3：租约与清理

def renew_leases(
    conn, *, instance_id: str, lease_seconds: float, task_ids: Sequence[str]
) -> int:
    """持有实例给指定的、自己正在执行的任务续租。返回续上的条数。

    只续调用方点名的前台任务（工作进程正在执行的那些），不按「本实例持有的全部运行中任务」续：
    执行过程一旦异常退出，调用方就不再点名它，租约到期后由 expire_leases 记失败。
    不属于本实例或已不是运行中的任务不会被续上。
    """
    task_ids = list(task_ids)
    if not task_ids:
        return 0
    with conn.transaction():
        with conn.cursor() as cur:
            cur.execute(
                """
                UPDATE alphafrog_sandbox_task
                SET lease_expires_at = now() + make_interval(secs => %s)
                WHERE owner_instance_id = %s AND status = 'RUNNING' AND task_id = ANY(%s::uuid[])
                """,
                (lease_seconds, instance_id, task_ids),
            )
            return cur.rowcount


def expire_leases(conn, *, batch: int = 100) -> Tuple[int, int, int]:
    """清理扫描：到期的运行中任务记失败、所属工作区标脏、同工作区的排队任务一并记失败。

    到期任务行用「跳过已上锁行」的方式取：正被写回或续租的任务这一轮跳过，写回成功就不再是运行中。
    已封存或其他非活跃状态的工作区只释放名额，不标脏。返回 (记失败的任务数, 标脏的工作区数, 一并记失败的排队任务数)。
    标脏的同时把工作区的最后活跃时刻改成当前时间：失联任务在这里到达终态，工作区的空闲计时从这一刻
    重新开始（与改造前重启恢复的做法一致），否则一个跑了很久的任务失联后，工作区会按它开始前的
    活跃时刻计龄，远早于真实的结束时间就被到期扫描收走。
    """
    with conn.transaction():
        with conn.cursor(row_factory=dict_row) as cur:
            cur.execute(
                """
                SELECT task_id, request, workspace_id FROM alphafrog_sandbox_task
                WHERE status = 'RUNNING' AND lease_expires_at < now()
                ORDER BY lease_expires_at LIMIT %s FOR UPDATE SKIP LOCKED
                """,
                (batch,),
            )
            expired = cur.fetchall()
            for row in expired:
                request = ExecuteRequest.model_validate(row["request"]) if row["request"] is not None else None
                result = build_restart_failed_result(request)
                cur.execute(
                    """
                    UPDATE alphafrog_sandbox_task
                    SET status = 'FAILED', error = 'OWNER_LOST', retryable = TRUE, result = %s, resource_usage = %s,
                        finished_at = now(), owner_instance_id = NULL, lease_expires_at = NULL
                    WHERE task_id = %s
                    """,
                    (jsonb(result), jsonb(result.resource_usage), row["task_id"]),
                )
            expired_ids = [row["task_id"] for row in expired]
            workspace_ids = [row["workspace_id"] for row in expired if row["workspace_id"] is not None]
            dirtied: Dict[str, str] = {}
            if workspace_ids:
                cur.execute(
                    """
                    UPDATE alphafrog_sandbox_workspace
                    SET status = 'DIRTY', dirtied_by_task_id = holder_task_id, holder_task_id = NULL,
                        status_changed_at = now(), last_active_at = now()
                    WHERE workspace_id = ANY(%(ws)s::uuid[]) AND holder_task_id = ANY(%(ids)s::uuid[]) AND status = 'ACTIVE'
                    RETURNING workspace_id, dirtied_by_task_id
                    """,
                    {"ws": workspace_ids, "ids": expired_ids},
                )
                # 工作区号 → 把它标脏的那个失联任务号，一并记失败的排队任务在错误说明里引用
                dirtied = {str(row["workspace_id"]): str(row["dirtied_by_task_id"]) for row in cur.fetchall()}
                cur.execute(
                    """
                    UPDATE alphafrog_sandbox_workspace
                    SET holder_task_id = NULL, status_changed_at = now()
                    WHERE workspace_id = ANY(%(ws)s::uuid[]) AND holder_task_id = ANY(%(ids)s::uuid[]) AND status <> 'ACTIVE'
                    """,
                    {"ws": workspace_ids, "ids": expired_ids},
                )
            siblings = 0
            if dirtied:
                cur.execute(
                    """
                    SELECT task_id, request, workspace_id FROM alphafrog_sandbox_task
                    WHERE workspace_id = ANY(%s::uuid[]) AND status = 'QUEUED'
                    FOR UPDATE
                    """,
                    (list(dirtied.keys()),),
                )
                for row in cur.fetchall():
                    request = ExecuteRequest.model_validate(row["request"]) if row["request"] is not None else None
                    result = build_workspace_unavailable_result(request, "WORKSPACE_DIRTY")
                    workspace_id = str(row["workspace_id"])
                    # 错误说明沿用改造前标脏时的写法：写明哪个工作区被哪个任务标脏
                    error = f"workspace {workspace_id} marked dirty by task {dirtied[workspace_id]}; not re-admitted"
                    cur.execute(
                        """
                        UPDATE alphafrog_sandbox_task
                        SET status = 'FAILED', error = %s, retryable = FALSE, result = %s, resource_usage = %s,
                            finished_at = now()
                        WHERE task_id = %s AND status = 'QUEUED'
                        """,
                        (error, jsonb(result), jsonb(result.resource_usage), row["task_id"]),
                    )
                    siblings += cur.rowcount
    return len(expired), len(dirtied), siblings


def fail_queue_timeouts(
    conn,
    *,
    wait_seconds: float,
    build_result: Optional[Callable[[Task, int], ExecuteResult]] = None,
) -> int:
    """把从登记时刻起等待超过 wait_seconds 的排队任务记失败（排队超时）。返回条数。

    排队时长按数据库当前时间减登记时刻计算，传入的结果构造函数默认用 contracts 里的合成结果；
    服务层可以传自己的构造函数以保持结果形状。
    """
    build_result = build_result or (lambda task, queued_ms: build_queue_timeout_result(task.request, queued_ms))
    with conn.transaction():
        with conn.cursor(row_factory=dict_row) as cur:
            cur.execute(
                f"""
                SELECT {TASK_COLUMNS}, now() AS db_now FROM alphafrog_sandbox_task
                WHERE status = 'QUEUED' AND created_at < now() - make_interval(secs => %s)
                ORDER BY created_at LIMIT 500 FOR UPDATE SKIP LOCKED
                """,
                (wait_seconds,),
            )
            rows = cur.fetchall()
            for row in rows:
                task = task_from_row(row)
                queued_ms = int((from_db_time(row["db_now"]) - task.created_at).total_seconds() * 1000)
                result = build_result(task, queued_ms)
                cur.execute(
                    """
                    UPDATE alphafrog_sandbox_task
                    SET status = 'FAILED', error = 'sandbox queue wait timeout', retryable = %s, result = %s,
                        resource_usage = %s, finished_at = now()
                    WHERE task_id = %s AND status = 'QUEUED'
                    """,
                    (result.retryable, jsonb(result), jsonb(result.resource_usage), task.task_id),
                )
    return len(rows)


def sweep_task_retention(conn, *, retention_days: int) -> int:
    """终态任务满 retention_days 天删行；排队中与运行中的任务永不删除。返回删除条数。"""
    with conn.transaction():
        with conn.cursor() as cur:
            cur.execute(
                """
                DELETE FROM alphafrog_sandbox_task
                WHERE status IN ('SUCCEEDED', 'FAILED', 'CANCELED')
                  AND finished_at < now() - make_interval(days => %s)
                """,
                (retention_days,),
            )
            return cur.rowcount
