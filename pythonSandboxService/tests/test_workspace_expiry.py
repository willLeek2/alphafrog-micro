"""工作区到期阶段（封存、查询、到期候选、条件删除、活动时刻）的回归测试。

被测对象是 PostgreSQL 存储包（app.store）与 HTTP 传输层（app.main 的工作区路由），
替代旧的本地单文件存储测试（同文件旧版）。运行条件：环境变量
AF_SANDBOX_STORE_TEST_DSN 指向测试库；没设置时整个模块的存储类全部跳过，
不影响其他测试。每个用例前清空两张表；任务号、工作区号在库里是 UUID 列，
一律用 ``str(uuid.uuid4())`` 生成。时间相关的断言不靠睡眠：需要「旧行」「过期
行」时直接用 SQL 把时刻改到过去（``last_active_at``、``lease_expires_at``）。

与旧版测试的有意差异（新设计，不是缺陷，按预期行为断言）：

* 「无目录封存」不再是一条独立的 run 级记录：封存总是落一行工作区表记录
  （状态 SEALED、最近活跃时刻为空），``seal_workspace`` 恒返回附带的
  workspace，查询 FOUND 也附带它（旧版断言 workspace 为 None）；
* 服务重启不再触发恢复动作：失联持有者由租约到期扫描（expire_leases）记失败
  并处理工作区，测试用 SQL 把租约改到过去来模拟；标脏时活动时刻改成当前时间，
  与旧版重启恢复一致；
* 确认删除后请求体不再就地替换成绑定（purge 已删除）：请求行保留到保留期，
  迟到的旧身份创建按 WORKSPACE_DELETED 审计拒绝；
* 旧版 v4 状态文件升级锚点、v5-only 段拒绝等「文件格式」测试随旧实现删除；
* 条件删除的时刻比较按时间值（同一瞬间的多种拼写等价）、活动时刻只在
  ACTIVE/DIRTY 上刷新、DELETING/DELETED/SEALED 冻结——这些语义不变，逐条保留。

输入错误在传输层的回答：``expected_last_active_at`` 格式非法、``page_token`` 不是
工作区号（UUID），都由请求模型在进入端点之前拒绝，``/workspaces/`` 路径下的请求体
缺陷统一回答 400 ``invalid request body``；存储包对同样的输入抛 ValueError，是给
不经 HTTP 的调用方兜底（存储层断言见各自用例）。
"""

from __future__ import annotations

import os
import sys
import tempfile
import types
import unittest
import uuid
from datetime import datetime
from pathlib import Path
from unittest import mock

# 导入 app.main / tests.store_test_base（它们会加载 app.config）之前先固定镜像配置
os.environ.setdefault("AF_SANDBOX_IMAGE", "sha256:" + "a" * 64)
os.environ.setdefault("AF_SANDBOX_IMAGE_ALLOW_DEV_TAG", "true")

# 本模块不真连 llm_sandbox：用桩模块占位，让 app.main 可以无 Docker 地导入
llm_sandbox = types.ModuleType("llm_sandbox")
llm_sandbox.SandboxSession = object
llm_sandbox_exceptions = types.ModuleType("llm_sandbox.exceptions")
llm_sandbox_exceptions.SandboxTimeoutError = TimeoutError
sys.modules.setdefault("llm_sandbox", llm_sandbox)
sys.modules.setdefault("llm_sandbox.exceptions", llm_sandbox_exceptions)

from fastapi.testclient import TestClient  # noqa: E402
from psycopg.rows import dict_row  # noqa: E402

from app import main as main_module  # noqa: E402
from app.models import (  # noqa: E402
    AcquireWorkspaceRequest,
    ExecuteResult,
    SandboxResourceUsage,
    Task,
    TaskStatus,
    WorkspaceQueryOutcome,
    WorkspaceResult,
    WorkspaceStatus,
)
from app.store import (  # noqa: E402
    DELETE_BUSY,
    DELETE_DONE,
    DELETE_REVOKED,
    DELETE_RETRYABLE,
    DELETE_STARTED,
    CompletionCandidate,
    DurableTaskStore,
    format_activity_utc,
)
from app.store._rows import from_db_time  # noqa: E402
from tests.store_test_base import DSN, StoreTestBase, ws_request  # noqa: E402

# 一个确定性的「陈旧」时刻：用例先把它种进数据库，再断言某个动作刷新了时刻，
# 不依赖两次调用之间墙钟是否前进。
STALE = datetime(2020, 1, 1, 0, 0, 0)
STALE_TEXT = "2020-01-01T00:00:00+00:00"
# 一个确定的「已知」时刻：冻结类断言用它在前后读到的值必须完全相等。
FROZEN_TEXT = "2026-06-01T12:34:56+00:00"
FROZEN = datetime(2026, 6, 1, 12, 34, 56)


def ok_result() -> ExecuteResult:
    return ExecuteResult(
        exit_code=0, stdout="ok", stderr="", dataset_dir="/tmp/done",
        resource_usage=SandboxResourceUsage(
            resource_class="STANDARD", exit_reason="SUCCEEDED",
        ),
        retryable=False,
    )


def failed_result() -> ExecuteResult:
    return ExecuteResult(
        exit_code=1, stdout="", stderr="boom", dataset_dir="/tmp/done",
        resource_usage=SandboxResourceUsage(
            resource_class="STANDARD", exit_reason="NON_ZERO_EXIT",
        ),
        retryable=False,
    )


class _ExpiryStoreBase(StoreTestBase):
    """到期阶段测试的公共小工具：申请工作区、登记任务、写终态、种时刻、到期扫描。"""

    def acquire_active_workspace(self, run_id: str) -> str:
        response = self.store.acquire_workspace(AcquireWorkspaceRequest(run_id=run_id))
        assert response.workspace is not None
        assert response.workspace_result is None
        return response.workspace.workspace_id

    def add_ws_task(self, run_id: str, workspace_id: str, call: str = "call-1") -> Task:
        task = Task(
            task_id=str(uuid.uuid4()),
            status=TaskStatus.QUEUED,
            request=ws_request(run_id, workspace_id, call=call),
        )
        decision = self.store.create_with_admission(task)
        assert decision.task is not None
        assert decision.workspace_result is None
        return decision.task

    def begin(self, task_id: str):
        return self.store.begin_execution_exclusive(task_id)

    def complete(self, task_id: str, result: ExecuteResult, status: TaskStatus | None = None) -> Task:
        return self.store.complete_execution(
            task_id,
            CompletionCandidate(
                status=(
                    status
                    or (TaskStatus.SUCCEEDED if result.exit_code == 0 else TaskStatus.FAILED)
                ),
                result=result,
            ),
        )

    def delete_workspace(self, workspace_id: str, key: str = "dk-1") -> None:
        """把一个工作区走到已删除终态，供已删除场景复用。"""
        begin = self.store.delete_workspace_begin(workspace_id, key)
        assert begin.outcome == DELETE_STARTED, begin.outcome
        finish = self.store.delete_workspace_finish(workspace_id, True)
        assert finish.outcome == DELETE_DONE, finish.outcome

    def ws(self, workspace_id: str):
        return self.store.get_workspace(workspace_id)

    def ws_row(self, workspace_id: str):
        with self.admin.cursor(row_factory=dict_row) as cur:
            cur.execute(
                "SELECT * FROM alphafrog_sandbox_workspace WHERE workspace_id = %s",
                (workspace_id,),
            )
            return cur.fetchone()

    def count(self, statement: str, params=()) -> int:
        return self.fetchone(statement, params)[0]

    def plant_last_active(self, workspace_id: str, moment: str = STALE_TEXT) -> None:
        """把最近活跃时刻改到过去（或某个已知值），不靠墙钟推进。"""
        self.sql(
            "UPDATE alphafrog_sandbox_workspace SET last_active_at = %s::timestamptz"
            " WHERE workspace_id = %s",
            (moment, workspace_id),
        )

    def expire_holder(self, task_id: str):
        """把持有者的租约改到过去并跑一次到期扫描，模拟持有实例失联。"""
        self.sql(
            "UPDATE alphafrog_sandbox_task SET lease_expires_at = now() - interval '1 second'"
            " WHERE task_id = %s",
            (task_id,),
        )
        return self.store.expire_leases()

    def scanned_moment(self, workspace_id: str) -> str:
        """读当前活动时刻并格式化成调用方（协调端）看到的 RFC3339 带 Z 字符串。"""
        row = self.fetchone(
            "SELECT last_active_at FROM alphafrog_sandbox_workspace WHERE workspace_id = %s",
            (workspace_id,),
        )
        return format_activity_utc(from_db_time(row[0]))

    def second_store(self, instance_id: str = "inst-expiry-second") -> DurableTaskStore:
        """另起一个连同一测试库的存储包实例，替代旧版「重启后重读状态文件」的断言。"""
        store = DurableTaskStore(DSN, instance_id=instance_id)
        self.addCleanup(store.close)
        return store


# ---------------------------------------------------------------------------
# 封存（seal_workspace）
# ---------------------------------------------------------------------------


class SealStoreTests(_ExpiryStoreBase):
    def test_diskless_seal_idempotent_and_wins_the_create_race(self) -> None:
        """无目录封存：落一行 SEALED、活动时刻为空的行；重复封存保留第一个键；申请被拒。"""
        first = self.store.seal_workspace("run-seal", "sk-1")
        self.assertTrue(first.sealed)
        self.assertIsNotNone(first.workspace, "无目录封存也返回工作区记录（新设计）")
        ws_id = first.workspace.workspace_id
        self.assertEqual(first.workspace.status, WorkspaceStatus.SEALED)
        row = self.ws_row(ws_id)
        self.assertEqual(row["status"], "SEALED")
        self.assertIsNone(row["last_active_at"], "无目录封存行没有活动时刻")
        self.assertEqual(row["seal_idempotency_key"], "sk-1")
        self.assertIsNotNone(row["sealed_at"])
        sealed_at = from_db_time(row["sealed_at"])

        # 同一个键和不同的键都原样返回已持久化的记录（第一个键保持不动，与删除幂等键同一规则）
        again = self.store.seal_workspace("run-seal", "sk-1")
        other_key = self.store.seal_workspace("run-seal", "sk-2")
        self.assertTrue(again.sealed and other_key.sealed)
        kept = self.ws_row(ws_id)
        self.assertEqual(kept["seal_idempotency_key"], "sk-1", "重复封存时第一个键保持不动")
        self.assertEqual(from_db_time(kept["sealed_at"]), sealed_at, "重复封存不再改封存时刻")

        # 申请侧输了「资格与建行」的竞争：不为已封存的 run 建工作区，回答走 WORKSPACE_DELETING
        acquire = self.store.acquire_workspace(AcquireWorkspaceRequest(run_id="run-seal"))
        self.assertIsNone(acquire.workspace)
        self.assertEqual(acquire.workspace_result, WorkspaceResult.WORKSPACE_DELETING)
        self.assertEqual(
            self.count(
                "SELECT count(*) FROM alphafrog_sandbox_workspace WHERE run_id = %s",
                ("run-seal",),
            ),
            1,
            "申请没有再长出 ACTIVE 行",
        )

        # 换一个存储包实例（等价旧版的重启重读）看到同一份封存
        reloaded = self.second_store()
        acquire2 = reloaded.acquire_workspace(AcquireWorkspaceRequest(run_id="run-seal"))
        self.assertEqual(acquire2.workspace_result, WorkspaceResult.WORKSPACE_DELETING)
        self.assertEqual(
            self.count("SELECT count(*) FROM alphafrog_sandbox_workspace WHERE run_id = %s", ("run-seal",)),
            1,
        )

    def test_seal_with_disk_refuses_acquire_and_create(self) -> None:
        """有目录封存：状态翻成 SEALED；申请（扫描与已知身份两条路）与创建都被拒。"""
        workspace_id = self.acquire_active_workspace("run-sealws")
        decision = self.store.seal_workspace("run-sealws", "sk-ws")
        self.assertTrue(decision.sealed)
        self.assertEqual(decision.workspace.workspace_id, workspace_id)
        self.assertEqual(decision.workspace.status, WorkspaceStatus.SEALED)
        self.assertEqual(decision.workspace.seal_idempotency_key, "sk-ws")
        self.assertIsNotNone(decision.workspace.sealed_at)

        # 重复封存回答同一条记录（第一个键保留）
        repeat = self.store.seal_workspace("run-sealws", "sk-other")
        self.assertEqual(repeat.workspace.status, WorkspaceStatus.SEALED)
        self.assertEqual(repeat.workspace.seal_idempotency_key, "sk-ws")

        # 申请的扫描路径与已知身份恢复路径都回答 DELETING
        scan = self.store.acquire_workspace(AcquireWorkspaceRequest(run_id="run-sealws"))
        self.assertEqual(scan.workspace_result, WorkspaceResult.WORKSPACE_DELETING)
        self.assertIsNone(scan.workspace)
        known = self.store.acquire_workspace(AcquireWorkspaceRequest(
            run_id="run-sealws",
            known_workspace_id=workspace_id,
            known_workspace_generation="1",
        ))
        self.assertEqual(known.workspace_result, WorkspaceResult.WORKSPACE_DELETING)

        # 带封存身份的创建被同一道门槛拒绝——不登记任何任务
        created = self.store.create_with_admission(Task(
            task_id=str(uuid.uuid4()),
            status=TaskStatus.QUEUED,
            request=ws_request("run-sealws", workspace_id),
        ))
        self.assertIsNone(created.task)
        self.assertEqual(created.workspace_result, WorkspaceResult.WORKSPACE_DELETING)
        self.assertIsNone(self.store.get_by_operation_id("run-sealws:call-1:1"))

        # 另一个存储包实例读到同样的封存状态
        self.assertEqual(self.second_store().get_workspace(workspace_id).status, WorkspaceStatus.SEALED)

    def test_seal_after_deleting_and_deleted_returns_the_truth(self) -> None:
        """删除中/已删除后再封存：原样返回真实状态，不翻转、不另立记录。"""
        workspace_id = self.acquire_active_workspace("run-sealdel")
        begin = self.store.delete_workspace_begin(workspace_id, "dk-1")
        self.assertEqual(begin.outcome, DELETE_STARTED)
        # 删除已在进行：封存无意义，原样返回 DELETING（第一个删除键也不动）
        sealing = self.store.seal_workspace("run-sealdel", "sk-d")
        self.assertTrue(sealing.sealed)
        self.assertEqual(sealing.workspace.status, WorkspaceStatus.DELETING)
        row = self.ws_row(workspace_id)
        self.assertEqual(row["delete_idempotency_key"], "dk-1")
        self.assertIsNone(row["seal_idempotency_key"], "删除中的行不被封存翻状态，封存键也不落")

        finish = self.store.delete_workspace_finish(workspace_id, True)
        self.assertEqual(finish.outcome, DELETE_DONE)
        sealed_after = self.store.seal_workspace("run-sealdel", "sk-d")
        self.assertEqual(sealed_after.workspace.status, WorkspaceStatus.DELETED)
        # 一个 run 只有这一行工作区记录：不存在并行的 run 级封存记录（旧版 run_seals 已并入）
        self.assertEqual(
            self.count("SELECT count(*) FROM alphafrog_sandbox_workspace WHERE run_id = %s", ("run-sealdel",)),
            1,
        )

    def test_sealed_holder_finish_keeps_sealed(self) -> None:
        """持有者跑完只释放名额：封存状态不回退，排队任务留给删除去终结。"""
        workspace_id = self.acquire_active_workspace("run-sealhold")
        holder = self.add_ws_task("run-sealhold", workspace_id, call="c1")
        sibling = self.add_ws_task("run-sealhold", workspace_id, call="c2")
        self.assertIsNotNone(self.begin(holder.task_id).task)

        # 持有者运行中封存：封存落库，名额仍归运行中的任务
        self.store.seal_workspace("run-sealhold", "sk-h")
        held = self.ws(workspace_id)
        self.assertEqual(held.status, WorkspaceStatus.SEALED)
        self.assertEqual(held.holder_task_id, holder.task_id)
        moment_before_finish = held.last_active_at

        # 持有者以失败收场：只释放名额——封存不回退成 DIRTY，活动时刻不刷新
        self.complete(holder.task_id, failed_result(), status=TaskStatus.FAILED)
        after = self.ws(workspace_id)
        self.assertEqual(after.status, WorkspaceStatus.SEALED)
        self.assertIsNone(after.holder_task_id)
        self.assertEqual(after.last_active_at, moment_before_finish, "封存行的活动时刻不因完成写回刷新")
        self.assertEqual(self.store.get(sibling.task_id).status, TaskStatus.QUEUED)

        # 随后的删除照常在封存记录上推进，并终结排队中的同盘任务
        deleted = self.store.delete_workspace_begin(workspace_id, "dk-h")
        self.assertEqual(deleted.outcome, DELETE_STARTED)
        sibling_row = self.store.get(sibling.task_id)
        self.assertEqual(sibling_row.status, TaskStatus.FAILED)
        self.assertEqual(sibling_row.result.resource_usage.exit_reason, "WORKSPACE_DELETING")

    def test_sealed_lease_expiry_keeps_sealed(self) -> None:
        """持有实例失联（租约到期）后：任务记失败，封存工作区保持封存、只释放名额。"""
        workspace_id = self.acquire_active_workspace("run-sealrst")
        holder = self.add_ws_task("run-sealrst", workspace_id)
        self.assertIsNotNone(self.begin(holder.task_id).task)
        self.store.seal_workspace("run-sealrst", "sk-r")
        self.plant_last_active(workspace_id)

        failed, dirtied, siblings = self.expire_holder(holder.task_id)
        self.assertEqual((failed, dirtied, siblings), (1, 0, 0), "封存行不标脏、没有同盘排队任务")

        task = self.store.get(holder.task_id)
        self.assertEqual(task.status, TaskStatus.FAILED)
        self.assertEqual(task.error, "OWNER_LOST")
        self.assertTrue(task.retryable)
        self.assertEqual(task.result.resource_usage.exit_reason, "UNKNOWN")
        self.assertIsNotNone(task.finished_at)
        workspace = self.ws(workspace_id)
        self.assertEqual(workspace.status, WorkspaceStatus.SEALED)
        self.assertIsNone(workspace.holder_task_id)
        self.assertEqual(workspace.last_active_at, STALE, "封存行的活动时刻不被到期扫描改动")

        # 再起一个实例读到的还是封存（等价旧版的重启后再校验）
        self.assertEqual(self.second_store().get_workspace(workspace_id).status, WorkspaceStatus.SEALED)


# ---------------------------------------------------------------------------
# 按 run 的只读查询（query_workspace）
# ---------------------------------------------------------------------------


class QueryStoreTests(_ExpiryStoreBase):
    def test_not_found_creates_nothing(self) -> None:
        """查无此 run：回答 NOT_FOUND 且什么都不创建（只读）。"""
        decision = self.store.query_workspace("run-unknown")
        self.assertEqual(decision.outcome, WorkspaceQueryOutcome.WORKSPACE_QUERY_NOT_FOUND)
        self.assertIsNone(decision.workspace)
        self.assertEqual(self.count("SELECT count(*) FROM alphafrog_sandbox_workspace"), 0)

    def test_found_diskless_seal_is_carried_by_the_query(self) -> None:
        """无目录封存（新设计）：FOUND 附带那行 SEALED 记录，活动时刻为空。"""
        self.store.seal_workspace("run-qseal", "sk-q")
        decision = self.store.query_workspace("run-qseal")
        self.assertEqual(decision.outcome, WorkspaceQueryOutcome.WORKSPACE_QUERY_FOUND)
        self.assertIsNotNone(decision.workspace, "封存是工作区的一种状态，查询原样带回")
        self.assertEqual(decision.workspace.status, WorkspaceStatus.SEALED)
        self.assertIsNone(decision.workspace.last_active_at)

    def test_found_states_return_the_record_as_is(self) -> None:
        """其余任何非删除状态都 FOUND 原样返回。"""
        workspace_id = self.acquire_active_workspace("run-qactive")
        found = self.store.query_workspace("run-qactive")
        self.assertEqual(found.outcome, WorkspaceQueryOutcome.WORKSPACE_QUERY_FOUND)
        self.assertEqual(found.workspace.workspace_id, workspace_id)
        self.assertEqual(found.workspace.status, WorkspaceStatus.ACTIVE)
        self.assertIsNotNone(found.workspace.last_active_at)

        sealed = self.store.seal_workspace("run-qactive", "sk-qa")
        self.assertTrue(sealed.sealed)
        found_sealed = self.store.query_workspace("run-qactive")
        self.assertEqual(found_sealed.outcome, WorkspaceQueryOutcome.WORKSPACE_QUERY_FOUND)
        self.assertEqual(found_sealed.workspace.status, WorkspaceStatus.SEALED)

    def test_found_deleted_vouches_the_old_identity(self) -> None:
        """已删除：FOUND_DELETED 附带旧身份，活动时刻冻结在删除前的值。"""
        workspace_id = self.acquire_active_workspace("run-qdel")
        pre_delete_activity = self.ws(workspace_id).last_active_at
        self.delete_workspace(workspace_id)

        decision = self.store.query_workspace("run-qdel")
        self.assertEqual(decision.outcome, WorkspaceQueryOutcome.WORKSPACE_QUERY_FOUND_DELETED)
        workspace = decision.workspace
        self.assertIsNotNone(workspace)
        self.assertEqual(workspace.workspace_id, workspace_id)
        self.assertEqual(workspace.generation, "1")
        self.assertEqual(workspace.run_id, "run-qdel")
        self.assertEqual(workspace.status, WorkspaceStatus.DELETED)
        self.assertEqual(workspace.last_active_at, pre_delete_activity, "删除不改活动时刻（审计冻结）")
        self.assertIsNotNone(workspace.deleted_at)

    def test_query_never_interferes_with_a_later_acquire(self) -> None:
        """NOT_FOUND 不留痕迹：之后的真实申请照常建工作区。"""
        self.store.query_workspace("run-qlater")
        workspace_id = self.acquire_active_workspace("run-qlater")
        self.assertTrue(workspace_id)


# ---------------------------------------------------------------------------
# 到期候选（list_workspace_expiry_candidates）
# ---------------------------------------------------------------------------


class CandidatesStoreTests(_ExpiryStoreBase):
    def _create_workspaces(self, run_prefix: str, count: int) -> list:
        return [self.acquire_active_workspace(f"{run_prefix}-{index}") for index in range(count)]

    def test_multi_page_walk_is_complete_and_sorted(self) -> None:
        """翻页完整且按工作区号排序（UUID 序），令牌走到底为空串。"""
        created = self._create_workspaces("run-page", 5)
        seen: list = []
        token = ""
        pages = 0
        while True:
            page, token = self.store.list_workspace_expiry_candidates(2, token)
            seen.extend(row.workspace_id for row in page)
            pages += 1
            if not token:
                break
            self.assertLessEqual(pages, 10, "翻页没有终止")
        self.assertEqual(sorted(created), seen)
        self.assertEqual(len(seen), 5)

    def test_page_token_boundary_excludes_already_seen_rows(self) -> None:
        """令牌边界：下一页从上一页最后一行之后开始，不重复。"""
        created = sorted(self._create_workspaces("run-bound", 3))
        first_page, token = self.store.list_workspace_expiry_candidates(2, "")
        self.assertEqual([row.workspace_id for row in first_page], created[:2])
        second_page, token = self.store.list_workspace_expiry_candidates(2, token)
        self.assertEqual([row.workspace_id for row in second_page], created[2:])
        self.assertEqual(token, "")

    def test_deleted_and_diskless_rows_never_appear(self) -> None:
        """已删除行与无目录封存行都不进候选页；已删除审计按 run 永远可查。"""
        created = self._create_workspaces("run-delc", 3)
        self.delete_workspace(created[0], "dk-c")
        self.store.seal_workspace("run-delc-ghost", "sk-ghost")
        page, token = self.store.list_workspace_expiry_candidates(100, "")
        self.assertEqual(token, "")
        self.assertEqual(sorted(row.workspace_id for row in page), sorted(created[1:]))
        self.assertNotIn(
            "run-delc-ghost",
            [row.run_id for row in page],
            "无目录封存行（活动时刻为空）不进到期候选",
        )
        decision = self.store.query_workspace("run-delc-0")
        self.assertEqual(decision.outcome, WorkspaceQueryOutcome.WORKSPACE_QUERY_FOUND_DELETED)

    def test_page_size_is_capped_server_side(self) -> None:
        """页大小在服务端按上限截断（超出部分走下一页令牌）。"""
        self._create_workspaces("run-cap", 3)
        with mock.patch("app.store.workspaces.EXPIRY_CANDIDATES_PAGE_CAP", 2):
            page, token = self.store.list_workspace_expiry_candidates(100, "")
        self.assertEqual(len(page), 2)
        self.assertTrue(token)

    def test_page_size_must_be_positive(self) -> None:
        """页大小必须为正。"""
        with self.assertRaises(ValueError):
            self.store.list_workspace_expiry_candidates(0, "")

    def test_invalid_page_token_is_an_input_error(self) -> None:
        """令牌不是本方法发过的工作区号（非 UUID）：按输入错误抛 ValueError。"""
        with self.assertRaises(ValueError):
            self.store.list_workspace_expiry_candidates(2, "not-a-token")

    def test_rows_carry_the_contract_fields(self) -> None:
        """候选行的字段形状与 RFC3339 带 Z 的活动时刻。"""
        workspace_id = self.acquire_active_workspace("run-row")
        page, _ = self.store.list_workspace_expiry_candidates(10, "")
        (row,) = [row for row in page if row.workspace_id == workspace_id]
        self.assertEqual(row.run_id, "run-row")
        self.assertEqual(row.workspace_generation, "1")
        self.assertEqual(row.status, WorkspaceStatus.ACTIVE)
        self.assertTrue(row.last_active_at.endswith("Z"))
        parsed = datetime.fromisoformat(row.last_active_at.replace("Z", "+00:00"))
        self.assertIsNotNone(parsed.tzinfo)


# ---------------------------------------------------------------------------
# 条件删除（delete_workspace_begin 的 expected_last_active_at）
# ---------------------------------------------------------------------------


class ConditionalDeleteTests(_ExpiryStoreBase):
    def test_matching_scan_value_deletes(self) -> None:
        """扫描时刻仍匹配：进入删除中并确认删除。"""
        workspace_id = self.acquire_active_workspace("run-cond")
        scanned = self.scanned_moment(workspace_id)
        begin = self.store.delete_workspace_begin(
            workspace_id, "dk-c", expected_last_active_at=scanned
        )
        self.assertEqual(begin.outcome, DELETE_STARTED)
        finish = self.store.delete_workspace_finish(workspace_id, True)
        self.assertEqual(finish.outcome, DELETE_DONE)

    def test_equivalent_spelling_of_the_same_moment_deletes(self) -> None:
        """同一瞬间的不同拼写都算匹配（比较按时间值，不按字符串）。"""
        spellings = (
            "2026-01-01T12:00:00.123000Z",
            "2026-01-01T12:00:00.123Z",
            "2026-01-01T12:00:00.123000+00:00",
            "2026-01-01T20:00:00.123+08:00",
        )
        for index, spelling in enumerate(spellings):
            workspace_id = self.acquire_active_workspace(f"run-equiv-{index}")
            self.plant_last_active(workspace_id, "2026-01-01T12:00:00.123+00:00")
            begin = self.store.delete_workspace_begin(
                workspace_id, "dk-e", expected_last_active_at=spelling
            )
            self.assertEqual(begin.outcome, DELETE_STARTED, spelling)
            finish = self.store.delete_workspace_finish(workspace_id, True)
            self.assertEqual(finish.outcome, DELETE_DONE, spelling)

    def test_invalid_expected_format_is_an_input_error(self) -> None:
        """无法解析的期望时刻是输入错误：既不匹配也不算不匹配，什么都不动。"""
        workspace_id = self.acquire_active_workspace("run-badfmt")
        with self.assertRaises(ValueError):
            self.store.delete_workspace_begin(
                workspace_id, "dk-f", expected_last_active_at="not-a-time"
            )
        self.assertEqual(self.ws(workspace_id).status, WorkspaceStatus.ACTIVE)

    def test_new_activity_since_the_scan_revokes(self) -> None:
        """扫描之后有过活动（登记任务刷新活动时刻）：条件删除被撤销，什么都没删。"""
        workspace_id = self.acquire_active_workspace("run-rev")
        scanned = self.scanned_moment(workspace_id)
        # 扫描之后的新活动：一次任务登记刷新活动时刻
        admitted = self.add_ws_task("run-rev", workspace_id)
        begin = self.store.delete_workspace_begin(
            workspace_id, "dk-r", expected_last_active_at=scanned
        )
        self.assertEqual(begin.outcome, DELETE_REVOKED)
        # 什么都没删：记录仍是 ACTIVE，任务原样排队
        workspace = self.ws(workspace_id)
        self.assertEqual(workspace.status, WorkspaceStatus.ACTIVE)
        self.assertEqual(self.store.get(admitted.task_id).status, TaskStatus.QUEUED)
        # 带当前值重试则放行
        retry = self.store.delete_workspace_begin(
            workspace_id, "dk-r", expected_last_active_at=self.scanned_moment(workspace_id)
        )
        self.assertEqual(retry.outcome, DELETE_STARTED)

    def test_check_is_skipped_once_deleting(self) -> None:
        """删除意图已存在：条件复核不再适用，带陈旧值的重试照样继续。"""
        workspace_id = self.acquire_active_workspace("run-skip")
        first = self.store.delete_workspace_begin(workspace_id, "dk-s")
        self.assertEqual(first.outcome, DELETE_STARTED)
        retry = self.store.delete_workspace_begin(
            workspace_id, "dk-s", expected_last_active_at="1970-01-01T00:00:00Z"
        )
        self.assertEqual(retry.outcome, DELETE_STARTED)

    def test_busy_holder_stays_retryable_under_a_matching_value(self) -> None:
        """持有者还在运行：即使扫描值匹配也回答 BUSY，删除稍后再试。"""
        workspace_id = self.acquire_active_workspace("run-cbusy")
        holder = self.add_ws_task("run-cbusy", workspace_id)
        self.assertIsNotNone(self.begin(holder.task_id).task)
        scanned = self.scanned_moment(workspace_id)
        begin = self.store.delete_workspace_begin(
            workspace_id, "dk-b", expected_last_active_at=scanned
        )
        self.assertEqual(begin.outcome, DELETE_BUSY)

    def test_deleted_repeat_ignores_the_condition(self) -> None:
        """已删除后的重复删除是稳定的幂等回答，不再看条件。"""
        workspace_id = self.acquire_active_workspace("run-cdone")
        self.delete_workspace(workspace_id)
        repeat = self.store.delete_workspace_begin(
            workspace_id, "dk-d", expected_last_active_at="1970-01-01T00:00:00Z"
        )
        self.assertEqual(repeat.outcome, DELETE_DONE)

    def test_manual_unconditional_path_unchanged(self) -> None:
        """手工无条件路径：进入删除中；没删掉盘保持在删除中可重试。"""
        workspace_id = self.acquire_active_workspace("run-man")
        begin = self.store.delete_workspace_begin(workspace_id, "dk-m")
        self.assertEqual(begin.outcome, DELETE_STARTED)
        finish = self.store.delete_workspace_finish(workspace_id, False)
        self.assertEqual(finish.outcome, DELETE_RETRYABLE)
        retry = self.store.delete_workspace_begin(workspace_id, "dk-m")
        self.assertEqual(retry.outcome, DELETE_STARTED)


# ---------------------------------------------------------------------------
# 活动时刻（last_active_at）的刷新与冻结
# ---------------------------------------------------------------------------


class ActivityTimestampTests(_ExpiryStoreBase):
    def test_acquire_and_create_refresh(self) -> None:
        """申请（含重复申请）刷新活动时刻。"""
        workspace_id = self.acquire_active_workspace("run-act")
        self.assertIsNotNone(self.ws(workspace_id).last_active_at)

        self.plant_last_active(workspace_id)
        self.store.acquire_workspace(AcquireWorkspaceRequest(run_id="run-act"))
        self.assertGreater(self.ws(workspace_id).last_active_at, STALE)

    def test_admission_holder_begin_and_completion_refresh(self) -> None:
        """登记、持有者开始、完成写回各自刷新活动时刻。"""
        workspace_id = self.acquire_active_workspace("run-act2")
        self.plant_last_active(workspace_id)
        admitted = self.add_ws_task("run-act2", workspace_id)
        self.assertGreater(self.ws(workspace_id).last_active_at, STALE, "登记刷新活动时刻")

        self.plant_last_active(workspace_id)
        self.assertIsNotNone(self.begin(admitted.task_id).task)
        self.assertGreater(self.ws(workspace_id).last_active_at, STALE, "开始执行刷新活动时刻")

        self.plant_last_active(workspace_id)
        self.complete(admitted.task_id, ok_result())
        self.assertGreater(self.ws(workspace_id).last_active_at, STALE, "完成写回刷新活动时刻")

    def test_lease_expiry_dirty_restarts_the_activity_clock(self) -> None:
        """租约到期标脏把活动时刻改成当前时间（与改造前重启恢复一致）。

        失联持有者被记失败、工作区标脏并释放名额；失联任务在这里到达终态，工作区的空闲计时
        从这一刻重新开始——否则一个跑了很久的任务失联后，工作区会按它开始前的活跃时刻计龄，
        远早于真实的结束时间就被到期扫描收走。
        """
        workspace_id = self.acquire_active_workspace("run-expire")
        holder = self.add_ws_task("run-expire", workspace_id)
        self.assertIsNotNone(self.begin(holder.task_id).task)
        self.plant_last_active(workspace_id)

        failed, dirtied, siblings = self.expire_holder(holder.task_id)
        self.assertEqual((failed, dirtied, siblings), (1, 1, 0))

        task = self.store.get(holder.task_id)
        self.assertEqual(task.status, TaskStatus.FAILED)
        self.assertEqual(task.error, "OWNER_LOST")
        self.assertTrue(task.retryable)
        self.assertIsNotNone(task.finished_at)
        workspace = self.ws(workspace_id)
        self.assertEqual(workspace.status, WorkspaceStatus.DIRTY)
        self.assertIsNone(workspace.holder_task_id)
        self.assertGreater(workspace.last_active_at, STALE, "到期标脏把活动时刻改成当前时间")
        # 同一个事务里的 now() 是同一个时刻：工作区的新活动时刻就是失联任务的结束时刻
        self.assertEqual(workspace.last_active_at, task.finished_at)

    def test_lease_expiry_keeps_a_sealed_workspace_sealed(self) -> None:
        """封存是已持久化的清理意图：失联持有者只释放名额，不解除封存、不标脏、不动活动时刻。"""
        workspace_id = self.acquire_active_workspace("run-sealed")
        holder = self.add_ws_task("run-sealed", workspace_id)
        self.assertIsNotNone(self.begin(holder.task_id).task)
        sealed = self.store.seal_workspace("run-sealed", "sk-recover")
        self.assertTrue(sealed.sealed)
        self.plant_last_active(workspace_id)

        failed, dirtied, siblings = self.expire_holder(holder.task_id)
        self.assertEqual((failed, dirtied, siblings), (1, 0, 0))

        task = self.store.get(holder.task_id)
        self.assertEqual(task.status, TaskStatus.FAILED)
        workspace = self.ws(workspace_id)
        self.assertEqual(workspace.status, WorkspaceStatus.SEALED)
        self.assertIsNone(workspace.holder_task_id)
        self.assertEqual(workspace.last_active_at, STALE)

    def test_deleting_and_deleted_freeze_the_moment(self) -> None:
        """进入删除中/已删除后活动时刻冻结（保留删除前的值做审计）。"""
        workspace_id = self.acquire_active_workspace("run-frz")
        self.plant_last_active(workspace_id, FROZEN_TEXT)
        frozen = self.ws(workspace_id).last_active_at
        self.assertEqual(frozen, FROZEN)
        self.store.delete_workspace_begin(workspace_id, "dk-f")
        self.assertEqual(self.ws(workspace_id).last_active_at, frozen)
        self.store.delete_workspace_finish(workspace_id, True)
        self.assertEqual(self.ws(workspace_id).last_active_at, frozen)


# ---------------------------------------------------------------------------
# 已删除审计对迟到旧身份创建的拒绝（旧版 purge 测试里仍然成立的点）
# ---------------------------------------------------------------------------


class DeletedAuditTests(_ExpiryStoreBase):
    def test_late_old_identity_create_refused_after_deletion(self) -> None:
        """确认删除后：迟到的旧身份创建被工作区审计拒绝，不登记任何任务。"""
        workspace_id = self.acquire_active_workspace("run-late-del")
        self.delete_workspace(workspace_id)
        decision = self.store.create_with_admission(Task(
            task_id=str(uuid.uuid4()),
            status=TaskStatus.QUEUED,
            request=ws_request("run-late-del", workspace_id),
        ))
        self.assertIsNone(decision.task)
        self.assertEqual(decision.workspace_result, WorkspaceResult.WORKSPACE_DELETED)
        self.assertIsNone(self.store.get_by_operation_id("run-late-del:call-1:1"))


# ---------------------------------------------------------------------------
# 传输层形状（app.main 工作区路由）：正常 200 体上的业务结果
# ---------------------------------------------------------------------------


class TransportShapeTests(_ExpiryStoreBase):
    """封存、查询、到期候选、删除结果分类端点的映射。"""

    def setUp(self) -> None:
        super().setUp()
        # 删除端点真的会动磁盘：把受信根指到一个临时目录里。
        # SandboxConfig 是冻结 dataclass，改值要走 object.__setattr__（与旧测试同一手法）。
        self._temp_root = tempfile.TemporaryDirectory()
        self.addCleanup(self._temp_root.cleanup)
        previous_root = main_module.config.persistent_workspace_root
        object.__setattr__(
            main_module.config,
            "persistent_workspace_root",
            Path(self._temp_root.name) / "persistent_workspaces",
        )
        self.addCleanup(self._restore_root, previous_root)
        self.client = TestClient(main_module.app)

    @staticmethod
    def _restore_root(previous_root) -> None:
        object.__setattr__(main_module.config, "persistent_workspace_root", previous_root)

    def _acquire(self, run_id: str) -> str:
        response = self.client.post("/workspaces/acquire", json={"run_id": run_id})
        assert response.status_code == 200, response.text
        return response.json()["workspace"]["workspace_id"]

    def test_seal_endpoint_diskless_and_with_disk(self) -> None:
        """封存端点：无目录封存也附带 workspace（状态 sealed）；空 run_id 回 400。"""
        diskless = self.client.post(
            "/workspaces/seal",
            json={"run_id": "run-tseal", "idempotency_key": "sk-t"},
        )
        self.assertEqual(diskless.status_code, 200)
        body = diskless.json()
        self.assertTrue(body["sealed"])
        # 新设计：封存总是落一行工作区记录，端点原样附带（旧版这里 workspace 为 None）
        self.assertIsNotNone(body["workspace"])
        self.assertEqual(body["workspace"]["status"], "sealed")

        workspace_id = self._acquire("run-tseal2")
        with_disk = self.client.post(
            "/workspaces/seal",
            json={"run_id": "run-tseal2", "idempotency_key": "sk-t2"},
        )
        self.assertEqual(with_disk.status_code, 200)
        body = with_disk.json()
        self.assertTrue(body["sealed"])
        self.assertEqual(body["workspace"]["workspace_id"], workspace_id)
        self.assertEqual(body["workspace"]["status"], "sealed")

        blank = self.client.post(
            "/workspaces/seal", json={"run_id": " ", "idempotency_key": "sk"}
        )
        self.assertEqual(blank.status_code, 400)

    def test_query_endpoint_three_outcomes(self) -> None:
        """查询端点三态：NOT_FOUND；FOUND（含无目录封存，活动时刻为空）；FOUND_DELETED。"""
        missing = self.client.post("/workspaces/query", json={"run_id": "run-tq-none"})
        self.assertEqual(missing.status_code, 200)
        self.assertEqual(missing.json()["outcome"], "WORKSPACE_QUERY_NOT_FOUND")
        self.assertIsNone(missing.json()["workspace"])

        self.client.post(
            "/workspaces/seal",
            json={"run_id": "run-tq-seal", "idempotency_key": "sk-q"},
        )
        diskless = self.client.post("/workspaces/query", json={"run_id": "run-tq-seal"})
        self.assertEqual(diskless.json()["outcome"], "WORKSPACE_QUERY_FOUND")
        self.assertIsNotNone(diskless.json()["workspace"], "无目录封存按工作区记录返回")
        self.assertEqual(diskless.json()["workspace"]["status"], "sealed")
        self.assertIsNone(diskless.json()["last_active_at"], "无目录封存没有活动时刻")

        workspace_id = self._acquire("run-tq-del")
        with mock.patch(
            "app.main.verify_workspace_containers_stopped", return_value=True
        ):
            self.client.post(
                "/workspaces/delete",
                json={"workspace_id": workspace_id, "idempotency_key": "dk-q"},
            )
        deleted = self.client.post("/workspaces/query", json={"run_id": "run-tq-del"})
        body = deleted.json()
        self.assertEqual(body["outcome"], "WORKSPACE_QUERY_FOUND_DELETED")
        self.assertEqual(body["workspace"]["workspace_id"], workspace_id)
        self.assertEqual(body["workspace"]["status"], "deleted")
        self.assertEqual(body["workspace"]["owned_by_run_id"], "run-tq-del")
        self.assertTrue(body["last_active_at"].endswith("Z"))
        self.assertTrue(body["deleted_at"].endswith("Z"))

    def test_expiry_candidates_endpoint_walks_pages(self) -> None:
        """到期候选端点：翻页、行字段形状、页大小 0 回 400。"""
        created = sorted(self._acquire(f"run-tc-{i}") for i in range(3))
        first = self.client.post(
            "/workspaces/expiry-candidates",
            json={"page_size": 2, "page_token": ""},
        )
        self.assertEqual(first.status_code, 200)
        body = first.json()
        self.assertEqual(len(body["candidates"]), 2)
        token = body["next_page_token"]
        self.assertTrue(token)
        second = self.client.post(
            "/workspaces/expiry-candidates",
            json={"page_size": 2, "page_token": token},
        )
        rows = body["candidates"] + second.json()["candidates"]
        self.assertEqual(sorted(row["workspace_id"] for row in rows), created)
        self.assertEqual(second.json()["next_page_token"], "")
        row = rows[0]
        self.assertEqual(
            set(row),
            {
                "run_id",
                "workspace_id",
                "workspace_generation",
                "status",
                "last_active_at",
            },
        )

        invalid = self.client.post(
            "/workspaces/expiry-candidates",
            json={"page_size": 0, "page_token": ""},
        )
        self.assertEqual(invalid.status_code, 400)

    def test_expiry_candidates_endpoint_rejects_non_uuid_page_token(self) -> None:
        """到期候选端点：翻页令牌不是工作区号时在进入端点前拒绝，回答 400。"""
        self._acquire("run-tc-bad")
        for token in ("not-a-uuid", "0", "00000000-0000-0000-0000-00000000000g"):
            with self.subTest(token=token):
                response = self.client.post(
                    "/workspaces/expiry-candidates",
                    json={"page_size": 2, "page_token": token},
                )
                self.assertEqual(response.status_code, 400, response.text)
                self.assertEqual(response.json()["detail"], "invalid request body")

    def test_delete_endpoint_rejects_invalid_expected_format(self) -> None:
        """删除端点：expected_last_active_at 格式非法时在进入端点前拒绝，回答 400，工作区不动。"""
        workspace_id = self._acquire("run-td-bad")
        response = self.client.post(
            "/workspaces/delete",
            json={
                "workspace_id": workspace_id,
                "idempotency_key": "dk-bad",
                "expected_last_active_at": "not-a-time",
            },
        )
        self.assertEqual(response.status_code, 400)
        self.assertEqual(
            self.ws(workspace_id).status,
            WorkspaceStatus.ACTIVE,
        )

    def test_delete_endpoint_classifies_the_three_outcomes(self) -> None:
        """删除端点三分类：已删除 / 容器未停（可重试）/ 扫描后又有活动（撤销）。"""
        # DELETED：手工无条件路径
        workspace_id = self._acquire("run-td-1")
        with mock.patch(
            "app.main.verify_workspace_containers_stopped", return_value=True
        ):
            deleted = self.client.post(
                "/workspaces/delete",
                json={"workspace_id": workspace_id, "idempotency_key": "dk-1"},
            )
        body = deleted.json()
        self.assertTrue(body["deleted"])
        self.assertEqual(body["outcome"], "WORKSPACE_DELETE_DELETED")

        # TEMPORARILY_UNAVAILABLE：容器预检拒绝（删除意图已落库，保持可重试）
        workspace_id = self._acquire("run-td-2")
        with mock.patch(
            "app.main.verify_workspace_containers_stopped", return_value=False
        ):
            refused = self.client.post(
                "/workspaces/delete",
                json={"workspace_id": workspace_id, "idempotency_key": "dk-2"},
            )
        body = refused.json()
        self.assertFalse(body["deleted"])
        self.assertTrue(body["retryable_failure"])
        self.assertEqual(
            body["outcome"], "WORKSPACE_DELETE_TEMPORARILY_UNAVAILABLE"
        )
        self.assertEqual(self.ws(workspace_id).status, WorkspaceStatus.DELETING)

        # REVOKED_NEW_ACTIVITY：扫描时刻已不匹配，什么都没删
        workspace_id = self._acquire("run-td-3")
        revoked = self.client.post(
            "/workspaces/delete",
            json={
                "workspace_id": workspace_id,
                "idempotency_key": "dk-3",
                "expected_last_active_at": "1970-01-01T00:00:00Z",
            },
        )
        body = revoked.json()
        self.assertFalse(body["deleted"])
        self.assertFalse(body["retryable_failure"])
        self.assertEqual(body["outcome"], "WORKSPACE_DELETE_REVOKED_NEW_ACTIVITY")
        self.assertEqual(self.ws(workspace_id).status, WorkspaceStatus.ACTIVE)


if __name__ == "__main__":
    unittest.main()
