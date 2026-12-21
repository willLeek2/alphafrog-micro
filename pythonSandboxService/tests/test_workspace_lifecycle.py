"""持久工作区生命周期测试（PostgreSQL 存储包、配置互斥与 HTTP 传输形状）。

本文件把改造前针对本地文件存储（已删除的 app/task_store.py）写的生命周期
用例迁到新的 PostgreSQL 存储包（app/store）上，逐条保住同一批可观察行为：
申请 → 登记 → 开始（占用单写者名额）→ 写回（释放名额）→ 删除两阶段。
一切不连 Docker；容器层的对账行为里只有「身份元组双向比对」这类纯逻辑留在
这里（假 Docker 客户端），真实 Docker 的用例仍在 test_workspace_docker.py。

与改造前有意不同的行为（按新存储包的语义写成期望，不算缺陷）：

* 写回终态一律正常释放工作区（改造前：不可信的失败/超时/取消/OOM 会标脏）；
  现在标脏只发生在「租约到期清理」（expire_leases）：任务记失败 OWNER_LOST、
  工作区标脏（dirtied_by_task_id），同盘排队任务一并记失败 WORKSPACE_DIRTY；
* recover_after_restart 已删除：进程死亡后的运行中任务由租约到期扫描处理，
  启动重排只取数据库里排队中的任务（list_queued_tasks）；
* 工作区状态在库里是大写、模型里是小写；acquire 对已删除的行原样返回；
* 排队名额以数据库里 QUEUED 行数为权威（advisory lock 下计数）。

运行条件：环境变量 AF_SANDBOX_STORE_TEST_DSN 指向测试库（StoreTestBase 负责
建表、清表并把 main.task_store 换成本用例的实例）；没设 DSN 时存储相关的类
整体跳过，配置校验、compose 合同这类不碰存储的类照常运行。
"""
from __future__ import annotations

import asyncio
import logging
import os
import sys
import tempfile
import threading
import types
import unittest
import uuid
from pathlib import Path
from unittest.mock import patch

import pytest
from pydantic import ValidationError

# --- 环境前置：必须在导入 app.* 之前设置（load_config 要求显式镜像引用） ---
os.environ.setdefault(
    "AF_SANDBOX_IMAGE",
    "sha256:" + "a" * 64,
)
os.environ.setdefault("AF_SANDBOX_IMAGE_ALLOW_DEV_TAG", "true")

llm_sandbox = types.ModuleType("llm_sandbox")
llm_sandbox.SandboxSession = object
llm_sandbox_exceptions = types.ModuleType("llm_sandbox.exceptions")
llm_sandbox_exceptions.SandboxTimeoutError = TimeoutError
sys.modules.setdefault("llm_sandbox", llm_sandbox)
sys.modules.setdefault("llm_sandbox.exceptions", llm_sandbox_exceptions)

from app.models import (  # noqa: E402
    AcquireWorkspaceRequest,
    DeleteWorkspaceRequest,
    ExecuteRequest,
    ExecuteResult,
    SandboxResourceUsage,
    Task,
    TaskStatus,
    WorkspaceResult,
    WorkspaceStatus,
)
from app.store import (  # noqa: E402
    DELETE_BUSY,
    DELETE_DONE,
    DELETE_MISSING,
    DELETE_RETRYABLE,
    DELETE_STARTED,
    AdmissionExhaustedError,
    CompletionCandidate,
    ContainerReclaimVerdict,
    DurableTaskStore,
    OperationConflictError,
    RECLAIM_IN_FLIGHT,
    RECLAIM_RECLAIMABLE,
    RECLAIM_UNTOUCHED,
    request_payload_digest,
)
from tests.store_test_base import (  # noqa: E402
    DSN,
    FINGERPRINT_A,
    FINGERPRINT_B,
    StoreTestBase,
    ws_request,
)

from app import main  # noqa: E402
from fastapi.testclient import TestClient  # noqa: E402

IMAGE_REF = "registry.local/alphafrog/runtime@sha256:" + "f" * 64


def legacy_request(
    operation_id: str = "run-legacy:call-1:1",
    fingerprint: str = FINGERPRINT_A,
    code: str = "print(1)",
) -> ExecuteRequest:
    """不带工作区身份的请求：三个身份字段同时缺省；dataset_ids 可有可无，这里带一个。"""
    return ExecuteRequest(
        dataset_ids=["dataset-1"],
        code=code,
        operation_id=operation_id,
        request_fingerprint=fingerprint,
        resource_class="STANDARD",
        memory_limit_bytes=512 * 1024 * 1024,
        timeout_seconds=60.0,
    )


def ok_result() -> ExecuteResult:
    return ExecuteResult(
        exit_code=0,
        stdout="ok",
        stderr="",
        dataset_dir="/tmp/done",
        resource_usage=SandboxResourceUsage(
            resource_class="STANDARD",
            exit_reason="SUCCEEDED",
            oom_killed=False,
            timed_out=False,
        ),
        retryable=False,
    )


def failed_result() -> ExecuteResult:
    """普通脚本失败（非零退出）：与改造前同一形状，退出原因 NON_ZERO_EXIT。"""
    return ExecuteResult(
        exit_code=1,
        stdout="",
        stderr="boom",
        dataset_dir="/tmp/done",
        resource_usage=SandboxResourceUsage(
            resource_class="STANDARD",
            exit_reason="NON_ZERO_EXIT",
        ),
        retryable=False,
    )


def endpoint_request(run_id: str, workspace_id: str, call: str) -> dict:
    """工作区请求体（15 字段形态），供 /tasks 端点用。

    沙箱不再重算指纹，指纹只要求带 sha256: 前缀的
    合法格式，ws_request 造的 FINGERPRINT_A 直接可用。
    """
    return ws_request(run_id, workspace_id, call=call).model_dump()


class patched_config:
    """临时改写 main.config 的一个字段（frozen dataclass，走 object.__setattr__）。"""

    def __init__(self, attr: str, value) -> None:
        self._attr = attr
        self._value = value

    def __enter__(self):
        self._previous = getattr(main.config, self._attr)
        object.__setattr__(main.config, self._attr, self._value)
        return self._value

    def __exit__(self, *exc_info) -> None:
        object.__setattr__(main.config, self._attr, self._previous)


class LifecycleStoreTest(StoreTestBase):
    """存储相关的生命周期用例共用的基类：在 StoreTestBase 上补几个小工具。

    任务号必须是 UUID（表里是 uuid 列），统一在这里生成；
    「租约到期」一律用数据库侧的 UPDATE 把到期时间拨到过去，不靠真实等待。
    """

    def acquire_active_workspace(self, run_id: str) -> str:
        response = self.store.acquire_workspace(AcquireWorkspaceRequest(run_id=run_id))
        self.assertIsNone(response.workspace_result)
        self.assertIsNotNone(response.workspace)
        return response.workspace.workspace_id

    def add_ws_task(
        self,
        run_id: str,
        workspace_id: str,
        call: str = "call-1",
        code: str = "print(1)",
        fingerprint: str = FINGERPRINT_A,
    ) -> Task:
        task = Task(
            task_id=str(uuid.uuid4()),
            status=TaskStatus.QUEUED,
            request=ws_request(
                run_id, workspace_id, call=call, code=code, fingerprint=fingerprint
            ),
        )
        decision = self.store.create_with_admission(task)
        self.assertIsNone(decision.workspace_result)
        self.assertIsNotNone(decision.task)
        return decision.task

    def begin(self, task: Task):
        return self.store.begin_execution_exclusive(task.task_id)

    def complete(self, task: Task, result: ExecuteResult):
        return self.store.complete_execution(
            task.task_id,
            CompletionCandidate(
                status=(
                    TaskStatus.SUCCEEDED
                    if result.exit_code == 0
                    else TaskStatus.FAILED
                ),
                result=result,
            ),
        )

    def age_lease(self, task_id: str) -> None:
        """把任务的租约到期时间拨到过去：模拟持有实例失联。"""
        self.sql(
            "UPDATE alphafrog_sandbox_task SET lease_expires_at = now()"
            " - interval '1 second' WHERE task_id = %s",
            (task_id,),
        )

    def count_rows(self, statement: str) -> int:
        return self.fetchone(statement)[0]


class AcceptancePositiveTests(LifecycleStoreTest):
    """正向验收：申请建行、任务占用/释放名额、旧式任务不受影响。"""

    def test_first_acquisition_creates_and_second_returns_same(self) -> None:
        first = self.store.acquire_workspace(AcquireWorkspaceRequest(run_id="run-pos"))
        second = self.store.acquire_workspace(AcquireWorkspaceRequest(run_id="run-pos"))
        self.assertIsNotNone(first.workspace)
        self.assertIsNone(first.workspace_result)
        self.assertEqual(first.workspace.workspace_id, second.workspace.workspace_id)
        self.assertEqual(first.workspace.workspace_generation, "1")
        self.assertEqual(first.workspace.status, WorkspaceStatus.ACTIVE)
        self.assertEqual(first.workspace.owned_by_run_id, "run-pos")
        # 持久性：另一个实例（模拟进程重启后）对同一个 run 回答同一个身份。
        reloaded = DurableTaskStore(DSN, instance_id="inst-second")
        self.addCleanup(reloaded.close)
        third = reloaded.acquire_workspace(AcquireWorkspaceRequest(run_id="run-pos"))
        self.assertEqual(third.workspace.workspace_id, first.workspace.workspace_id)

    def test_workspace_task_lifecycle_takes_and_releases_holder(self) -> None:
        workspace_id = self.acquire_active_workspace("run-life")
        task = self.add_ws_task("run-life", workspace_id)

        begin = self.begin(task)
        self.assertIsNotNone(begin.task)
        self.assertFalse(begin.busy)
        self.assertEqual(begin.task.status, TaskStatus.RUNNING)
        holder = self.store.get_workspace(workspace_id)
        self.assertEqual(holder.holder_task_id, task.task_id)

        self.complete(task, ok_result())
        released = self.store.get_workspace(workspace_id)
        self.assertEqual(released.status, WorkspaceStatus.ACTIVE)
        self.assertIsNone(released.holder_task_id)

        # 同一工作区的下一个任务可以再拿到名额。
        nxt = self.add_ws_task("run-life", workspace_id, call="call-2")
        begin2 = self.begin(nxt)
        self.assertIsNotNone(begin2.task)
        self.assertEqual(
            self.store.get_workspace(workspace_id).holder_task_id, nxt.task_id
        )
        self.assertEqual(begin2.task.status, TaskStatus.RUNNING)

    def test_legacy_task_lifecycle_unchanged(self) -> None:
        task = Task(
            task_id=str(uuid.uuid4()),
            status=TaskStatus.QUEUED,
            request=legacy_request(),
        )
        decision = self.store.create_with_admission(task)
        self.assertIsNone(decision.workspace_result)
        begin = self.store.begin_execution_exclusive(task.task_id)
        self.assertIsNotNone(begin.task)
        self.complete(task, ok_result())
        self.assertEqual(
            self.store.get(task.task_id).status, TaskStatus.SUCCEEDED
        )
        # 旧式任务不给工作区表留下任何行。
        self.assertEqual(
            self.count_rows("SELECT count(*) FROM alphafrog_sandbox_workspace"), 0
        )


class DigestProjectionTests(LifecycleStoreTest):
    """请求摘要的身份投影：同一操作号按内容判断重复与冲突。"""

    def test_identity_fields_change_the_payload_digest(self) -> None:
        # 两边的操作号相同：两个摘要唯一的差别就是身份投影。
        legacy = legacy_request(operation_id="run-dig:call-1:1")
        workspace = ws_request("run-dig", "ws-dig-1")
        # 旧式投影保持升级前的字节布局：去掉身份字段、补回 dataset 之后，
        # 与字段相同的不带身份请求摘要一致。
        stripped = ws_request("run-dig", "ws-dig-1").model_dump()
        for key in ("run_id", "workspace_id", "workspace_generation"):
            stripped[key] = None
        stripped["dataset_ids"] = ["dataset-1"]
        stripped_request = ExecuteRequest.model_validate(stripped)

        self.assertNotEqual(
            request_payload_digest(workspace),
            request_payload_digest(stripped_request),
        )
        self.assertEqual(
            request_payload_digest(stripped_request),
            request_payload_digest(legacy),
        )
        # 身份投影在重复求值时保持稳定。
        self.assertEqual(
            request_payload_digest(workspace),
            request_payload_digest(ws_request("run-dig", "ws-dig-1")),
        )

    def test_same_operation_replays_are_refused_or_conflict_never_wrong_disk(
        self,
    ) -> None:
        workspace = self.acquire_active_workspace("run-conf")
        # 另一个 run 的工作区，用来当这个 run 的操作号的伪造身份。
        foreign = self.acquire_active_workspace("run-conf-2")

        first_id = str(uuid.uuid4())
        first = Task(
            task_id=first_id,
            status=TaskStatus.QUEUED,
            request=ws_request("run-conf", workspace, call="c1"),
        )
        self.store.create_with_admission(first)

        # 同一操作号带着别人的工作区身份：准入门在查重复提交之前就拒绝——
        # 重复提交永远不可能把第一个任务从另一块盘上还回来。
        foreign_duplicate = Task(
            task_id=str(uuid.uuid4()),
            status=TaskStatus.QUEUED,
            request=ws_request("run-conf", foreign, call="c1"),
        )
        decision = self.store.create_with_admission(foreign_duplicate)
        self.assertIsNone(decision.task)
        self.assertEqual(
            decision.workspace_result, WorkspaceResult.WORKSPACE_OWNERSHIP_MISMATCH
        )
        self.assertIsNone(self.store.get(foreign_duplicate.task_id))
        found = self.store.get_by_operation_id("run-conf:c1:1")
        self.assertIsNotNone(found)
        self.assertEqual(found.task_id, first_id)

        # 同一操作号、声明了不同的指纹：存储包按指纹冲突拒绝
        # （操作号永不改绑另一份指纹）。
        mutated = Task(
            task_id=str(uuid.uuid4()),
            status=TaskStatus.QUEUED,
            request=ws_request(
                "run-conf", workspace, call="c1", fingerprint=FINGERPRINT_B
            ),
        )
        with pytest.raises(OperationConflictError):
            self.store.create_with_admission(mutated)

        # 同一操作号、同一身份、同一声明指纹但请求体不同：同样按冲突拒绝
        # （存储包按请求体现算摘要再比一遍，与改造前一致——客户端把指纹
        # 算错时不能悄悄拿回旧任务），与改造前测试的断言相同。
        mutated_payload = Task(
            task_id=str(uuid.uuid4()),
            status=TaskStatus.QUEUED,
            request=ws_request("run-conf", workspace, call="c1", code="print(2)"),
        )
        with pytest.raises(OperationConflictError):
            self.store.create_with_admission(mutated_payload)
        # 冲突不留任何新记录。
        self.assertIsNone(self.store.get(mutated_payload.task_id))

        # 同一操作号、同一身份、同一份请求体：幂等重放返回原任务。
        replay = Task(
            task_id=str(uuid.uuid4()),
            status=TaskStatus.QUEUED,
            request=ws_request("run-conf", workspace, call="c1"),
        )
        replay_decision = self.store.create_with_admission(replay)
        self.assertIsNotNone(replay_decision.task)
        self.assertTrue(replay_decision.existing)
        self.assertEqual(replay_decision.task.task_id, first_id)


class BusyAndDirtyTests(LifecycleStoreTest):
    """占用（busy）与标脏（dirty）：busy 靠持有名额，dirty 只来自租约到期。"""

    def test_second_begin_on_held_workspace_reports_busy(self) -> None:
        workspace_id = self.acquire_active_workspace("run-busy")
        first = self.add_ws_task("run-busy", workspace_id, call="c1")
        second = self.add_ws_task("run-busy", workspace_id, call="c2")
        self.assertIsNotNone(self.begin(first).task)

        begin2 = self.begin(second)
        self.assertTrue(begin2.busy)
        self.assertIsNone(begin2.task)
        # 被让路的任务在数据库里仍然是排队中——延后从不终态化任何任务。
        self.assertEqual(
            self.store.get(second.task_id).status, TaskStatus.QUEUED
        )

    def test_failed_holder_releases_workspace_and_sibling_takes_over(self) -> None:
        # 有意的行为变化：普通脚本失败（非零退出）现在正常释放工作区，
        # 不再标脏；同盘排队任务照常接盘。
        workspace_id = self.acquire_active_workspace("run-fail")
        holder = self.add_ws_task("run-fail", workspace_id, call="c1")
        sibling = self.add_ws_task("run-fail", workspace_id, call="c2")
        self.assertIsNotNone(self.begin(holder).task)

        final = self.complete(holder, failed_result())
        self.assertEqual(final.status, TaskStatus.FAILED)
        self.assertEqual(final.result.stderr, "boom")
        self.assertFalse(final.retryable)

        workspace = self.store.get_workspace(workspace_id)
        self.assertEqual(workspace.status, WorkspaceStatus.ACTIVE)
        self.assertIsNone(workspace.holder_task_id)
        self.assertEqual(
            self.store.get(sibling.task_id).status, TaskStatus.QUEUED
        )
        begin2 = self.begin(sibling)
        self.assertIsNotNone(begin2.task)
        self.assertEqual(
            self.store.get_workspace(workspace_id).holder_task_id, sibling.task_id
        )

    def test_lease_expiry_dirties_workspace_and_fails_queued_siblings(self) -> None:
        # 标脏的唯一路径：持有任务的租约到期（持有实例失联）。
        dirty_id = self.acquire_active_workspace("run-dirty")
        healthy_id = self.acquire_active_workspace("run-healthy")
        holder = self.add_ws_task("run-dirty", dirty_id, call="c1")
        sibling = self.add_ws_task("run-dirty", dirty_id, call="c2")
        healthy = self.add_ws_task("run-healthy", healthy_id, call="c1")
        self.assertIsNotNone(self.begin(holder).task)

        self.age_lease(holder.task_id)
        failed_tasks, dirtied_workspaces, failed_siblings = self.store.expire_leases()
        self.assertEqual((failed_tasks, dirtied_workspaces, failed_siblings), (1, 1, 1))

        holder_row = self.store.get(holder.task_id)
        self.assertEqual(holder_row.status, TaskStatus.FAILED)
        self.assertEqual(holder_row.error, "OWNER_LOST")
        self.assertTrue(holder_row.retryable)
        self.assertEqual(holder_row.result.resource_usage.exit_reason, "UNKNOWN")
        self.assertIsNotNone(holder_row.finished_at)

        workspace = self.store.get_workspace(dirty_id)
        self.assertEqual(workspace.status, WorkspaceStatus.DIRTY)
        self.assertIsNone(workspace.holder_task_id)
        self.assertEqual(workspace.dirtied_by_task_id, holder.task_id)

        sibling_row = self.store.get(sibling.task_id)
        self.assertEqual(sibling_row.status, TaskStatus.FAILED)
        self.assertFalse(sibling_row.retryable)
        self.assertEqual(
            sibling_row.result.resource_usage.exit_reason, "WORKSPACE_DIRTY"
        )
        self.assertEqual(
            sibling_row.error,
            f"workspace {dirty_id} marked dirty by task {holder.task_id};"
            " not re-admitted",
        )

        # 健康的工作区毫发无损。
        self.assertEqual(
            self.store.get_workspace(healthy_id).status, WorkspaceStatus.ACTIVE
        )
        self.assertEqual(
            self.store.get(healthy.task_id).status, TaskStatus.QUEUED
        )

        # 对标脏工作区的新登记被拒绝。
        refused = Task(
            task_id=str(uuid.uuid4()),
            status=TaskStatus.QUEUED,
            request=ws_request("run-dirty", dirty_id, call="c3"),
        )
        decision = self.store.create_with_admission(refused)
        self.assertIsNone(decision.task)
        self.assertEqual(decision.workspace_result, WorkspaceResult.WORKSPACE_DIRTY)

    def test_late_duplicate_create_after_refusal_still_refused(self) -> None:
        # 准入门是持久状态（单调变化）的纯函数：拒绝之后，同一操作号迟到的
        # 重复提交必须再次被拒——调用方可以在第一次拒绝上安全定论，不留孤儿任务。
        workspace_id = self.acquire_active_workspace("run-late")
        holder = self.add_ws_task("run-late", workspace_id, call="c1")
        self.assertIsNotNone(self.begin(holder).task)
        # 新路径：让持有任务失联，把工作区标脏。
        self.age_lease(holder.task_id)
        self.store.expire_leases()

        refused_request = ws_request("run-late", workspace_id, call="c2")
        first = Task(
            task_id=str(uuid.uuid4()), status=TaskStatus.QUEUED, request=refused_request
        )
        first_decision = self.store.create_with_admission(first)
        self.assertEqual(
            first_decision.workspace_result, WorkspaceResult.WORKSPACE_DIRTY
        )
        self.assertIsNone(first_decision.task)

        # 迟到的重复提交：同一操作号、同一内容。
        late = Task(
            task_id=str(uuid.uuid4()),
            status=TaskStatus.QUEUED,
            request=ws_request("run-late", workspace_id, call="c2"),
        )
        late_decision = self.store.create_with_admission(late)
        self.assertIsNone(late_decision.task)
        self.assertEqual(
            late_decision.workspace_result, WorkspaceResult.WORKSPACE_DIRTY
        )

        # 这个操作号从来没有留下任何任务记录。
        self.assertIsNone(self.store.get_by_operation_id("run-late:c2:1"))
        self.assertIsNone(self.store.get(first.task_id))
        self.assertIsNone(self.store.get(late.task_id))
        # 登记前的只读咨询入口给同一个回答。
        consult = self.store.find_existing(
            ws_request("run-late", workspace_id, call="c2")
        )
        self.assertIsNotNone(consult)
        self.assertEqual(consult.workspace_result, WorkspaceResult.WORKSPACE_DIRTY)

    def test_replay_after_dirty_refused_but_query_finds_task(self) -> None:
        # 任务在工作区标脏之前已登记、调用方又丢了登记响应：重放被门拒绝
        # （这次调用什么都不创建），但权威的操作号查询仍能找到原任务和它
        # 诚实的终态结果——这就是文档化的恢复路径。
        workspace_id = self.acquire_active_workspace("run-replay")
        admitted = self.add_ws_task("run-replay", workspace_id, call="c1")
        self.assertIsNotNone(self.begin(admitted).task)
        self.age_lease(admitted.task_id)
        self.store.expire_leases()
        self.assertEqual(
            self.store.get(admitted.task_id).status, TaskStatus.FAILED
        )

        replay = Task(
            task_id=str(uuid.uuid4()),
            status=TaskStatus.QUEUED,
            request=ws_request("run-replay", workspace_id, call="c1"),
        )
        decision = self.store.create_with_admission(replay)
        self.assertIsNone(decision.task)
        self.assertEqual(decision.workspace_result, WorkspaceResult.WORKSPACE_DIRTY)

        found = self.store.get_by_operation_id("run-replay:c1:1")
        self.assertIsNotNone(found)
        self.assertEqual(found.task_id, admitted.task_id)
        self.assertEqual(found.status, TaskStatus.FAILED)


class AdmissionQuotaTests(LifecycleStoreTest):
    """排队名额：数据库里 QUEUED 行数是权威，重复提交不占名额。"""

    def test_concurrent_creates_capped_by_durable_quota(self) -> None:
        capped = DurableTaskStore(DSN, instance_id="inst-quota", queue_cap=4)
        self.addCleanup(capped.close)
        barrier = threading.Barrier(10)
        outcomes: list[str] = []
        lock = threading.Lock()

        def creator(index: int) -> None:
            request = legacy_request(operation_id=f"run-q:call-{index}:1")
            task = Task(
                task_id=str(uuid.uuid4()), status=TaskStatus.QUEUED, request=request
            )
            barrier.wait()
            try:
                decision = capped.create_with_admission(task)
                with lock:
                    outcomes.append("admitted" if decision.task is not None else "refused")
            except AdmissionExhaustedError:
                with lock:
                    outcomes.append("exhausted")

        threads = [threading.Thread(target=creator, args=(i,)) for i in range(10)]
        for thread in threads:
            thread.start()
        for thread in threads:
            thread.join()

        self.assertEqual(outcomes.count("admitted"), 4)
        self.assertEqual(outcomes.count("exhausted"), 6)
        self.assertEqual(outcomes.count("refused"), 0)
        queued = self.count_rows(
            "SELECT count(*) FROM alphafrog_sandbox_task WHERE status = 'QUEUED'"
        )
        self.assertEqual(queued, 4)
        # 被拒的登记不留下任何持久痕迹。
        self.assertEqual(
            self.count_rows("SELECT count(*) FROM alphafrog_sandbox_task"), 4
        )

    def test_running_transition_frees_quota_slot(self) -> None:
        capped = DurableTaskStore(DSN, instance_id="inst-quota1", queue_cap=1)
        self.addCleanup(capped.close)
        first = Task(
            task_id=str(uuid.uuid4()),
            status=TaskStatus.QUEUED,
            request=legacy_request(operation_id="run-f:c1:1"),
        )
        capped.create_with_admission(first)

        # 排队 → 运行中把任务移出计数集合，所以下一个登记不用等终态就放得下。
        self.assertIsNotNone(capped.begin_execution_exclusive(first.task_id).task)
        second = Task(
            task_id=str(uuid.uuid4()),
            status=TaskStatus.QUEUED,
            request=legacy_request(operation_id="run-f:c2:1"),
        )
        decision = capped.create_with_admission(second)
        self.assertIsNotNone(decision.task)

    def test_idempotent_replay_takes_no_second_slot(self) -> None:
        capped = DurableTaskStore(DSN, instance_id="inst-quota-r", queue_cap=1)
        self.addCleanup(capped.close)
        first = Task(
            task_id=str(uuid.uuid4()),
            status=TaskStatus.QUEUED,
            request=legacy_request(operation_id="run-i:c1:1"),
        )
        capped.create_with_admission(first)
        replay = Task(
            task_id=str(uuid.uuid4()),
            status=TaskStatus.QUEUED,
            request=legacy_request(operation_id="run-i:c1:1"),
        )
        decision = capped.create_with_admission(replay)
        # 重放解析到已有任务，而不是消耗（已经用完的）名额。
        self.assertIsNotNone(decision.task)
        self.assertTrue(decision.existing)
        self.assertEqual(decision.task.task_id, first.task_id)


class OwnershipGateTests(LifecycleStoreTest):
    """登记前的工作区准入：身份、归属、代数与创建开关。"""

    def test_unknown_workspace_not_found_then_unsupported_when_off(self) -> None:
        unknown = str(uuid.uuid4())
        decision = self.store.create_with_admission(
            Task(
                task_id=str(uuid.uuid4()),
                status=TaskStatus.QUEUED,
                request=ws_request("run-unk", unknown),
            )
        )
        self.assertEqual(
            decision.workspace_result, WorkspaceResult.WORKSPACE_NOT_FOUND
        )

        closed = DurableTaskStore(
            DSN, instance_id="inst-closed", workspace_creation_enabled=False
        )
        self.addCleanup(closed.close)
        decision_off = closed.create_with_admission(
            Task(
                task_id=str(uuid.uuid4()),
                status=TaskStatus.QUEUED,
                request=ws_request("run-unk2", str(uuid.uuid4())),
            )
        )
        self.assertEqual(
            decision_off.workspace_result, WorkspaceResult.WORKSPACE_UNSUPPORTED
        )

    def test_ownership_mismatch_refused(self) -> None:
        workspace_id = self.acquire_active_workspace("run-owner")
        decision = self.store.create_with_admission(
            Task(
                task_id=str(uuid.uuid4()),
                status=TaskStatus.QUEUED,
                request=ws_request("run-other", workspace_id),
            )
        )
        self.assertIsNone(decision.task)
        self.assertEqual(
            decision.workspace_result, WorkspaceResult.WORKSPACE_OWNERSHIP_MISMATCH
        )

    def test_generation_mismatch_refused(self) -> None:
        workspace_id = self.acquire_active_workspace("run-gen")
        request = ws_request("run-gen", workspace_id).model_copy(
            update={"workspace_generation": "2"}
        )
        decision = self.store.create_with_admission(
            Task(task_id=str(uuid.uuid4()), status=TaskStatus.QUEUED, request=request)
        )
        self.assertEqual(
            decision.workspace_result, WorkspaceResult.WORKSPACE_IDENTITY_CONFLICT
        )

    def test_known_identity_recovery_pair_rules(self) -> None:
        workspace_id = self.acquire_active_workspace("run-rec")
        match = self.store.acquire_workspace(
            AcquireWorkspaceRequest(
                run_id="run-rec",
                known_workspace_id=workspace_id,
                known_workspace_generation="1",
            )
        )
        self.assertIsNotNone(match.workspace)
        conflict = self.store.acquire_workspace(
            AcquireWorkspaceRequest(
                run_id="run-rec",
                known_workspace_id=workspace_id,
                known_workspace_generation="2",
            )
        )
        self.assertIsNone(conflict.workspace)
        self.assertEqual(
            conflict.workspace_result, WorkspaceResult.WORKSPACE_IDENTITY_CONFLICT
        )
        # 半知身份是参数错误，不是悄悄的首次申请。
        with pytest.raises(ValidationError):
            AcquireWorkspaceRequest(
                run_id="run-rec", known_workspace_id=workspace_id
            )

    def test_dataset_rules_apply_to_legacy_and_workspace_requests(self) -> None:
        # 请求里只有 dataset_ids 一个清单字段（首项是主
        # 数据集），不再有 dataset_id / files 字段；数据集规则的可见面收窄成
        # 「无数据集请求的表头 CSV 归一化」＋身份与指纹规则。
        # 不带 dataset 的请求可以完全不带数据（纯计算任务）；只有表头的路径
        # CSV 没有东西可挂载，归一化成 None，免得运行期报「CSV 没拷到文件」。
        legacy_no_dataset = legacy_request().model_dump()
        legacy_no_dataset["dataset_ids"] = None
        legacy_no_dataset["paths_dataset_csv"] = "dataset_id,source_path,dest_path\n"
        pure_compute = ExecuteRequest.model_validate(legacy_no_dataset)
        self.assertIsNone(pure_compute.dataset_ids)
        self.assertIsNone(pure_compute.paths_dataset_csv)
        self.assertIsNone(pure_compute.primary_dataset_id)
        # 工作区身份：只有表头的 CSV 同样归一化（对带身份的请求也一样生效）。
        workspace_no_dataset = ws_request("run-ds", "ws-ds").model_dump()
        workspace_no_dataset["dataset_ids"] = None
        workspace_no_dataset["path_manifest_csv"] = "manifest_id,source_path\n"
        normalized = ExecuteRequest.model_validate(workspace_no_dataset)
        self.assertIsNone(normalized.path_manifest_csv)
        # 带数据集时不归一化：表头 CSV 留给运行器暴露配置错误。
        with_dataset = legacy_request().model_dump()
        with_dataset["paths_dataset_csv"] = "dataset_id,source_path,dest_path\n"
        kept = ExecuteRequest.model_validate(with_dataset)
        self.assertIsNotNone(kept.paths_dataset_csv)
        # 半拉子身份是参数错误。
        partial = ws_request("run-ds", "ws-ds").model_dump()
        partial["workspace_generation"] = None
        with pytest.raises(ValidationError):
            ExecuteRequest.model_validate(partial)
        # 操作号内嵌 run id；对不上的组合被拒绝。
        mismatched = ws_request("run-ds", "ws-ds").model_dump()
        mismatched["operation_id"] = "run-other:c1:1"
        with pytest.raises(ValidationError):
            ExecuteRequest.model_validate(mismatched)


class LeaseExpiryTests(LifecycleStoreTest):
    """失联窗口：等价于改造前的重启恢复——持有任务记失败、工作区标脏、
    同盘排队任务一并记失败；启动重排只取健康的排队任务。"""

    def test_lease_expiry_dirties_holder_fails_siblings_requeues_healthy(self) -> None:
        dirty_id = self.acquire_active_workspace("run-crash")
        healthy_id = self.acquire_active_workspace("run-fine")
        holder = self.add_ws_task("run-crash", dirty_id, call="c1")
        sibling = self.add_ws_task("run-crash", dirty_id, call="c2")
        healthy = self.add_ws_task("run-fine", healthy_id, call="c1")
        self.assertIsNotNone(self.begin(holder).task)

        # 失联后的清理：新存储没有 recover_after_restart，改由租约到期扫描处理。
        self.age_lease(holder.task_id)
        failed_tasks, dirtied_workspaces, failed_siblings = self.store.expire_leases()
        self.assertEqual((failed_tasks, dirtied_workspaces, failed_siblings), (1, 1, 1))

        # 被遗弃的运行中持有者被记失败，工作区在同一事务里标脏。
        self.assertEqual(
            self.store.get(holder.task_id).status, TaskStatus.FAILED
        )
        workspace = self.store.get_workspace(dirty_id)
        self.assertEqual(workspace.status, WorkspaceStatus.DIRTY)
        self.assertEqual(workspace.dirtied_by_task_id, holder.task_id)
        # 同工作区的排队任务被明确记失败，绝不重新准入。
        sibling_row = self.store.get(sibling.task_id)
        self.assertEqual(sibling_row.status, TaskStatus.FAILED)
        self.assertEqual(
            sibling_row.result.resource_usage.exit_reason, "WORKSPACE_DIRTY"
        )
        # 只有健康的排队任务会被启动重排取走。
        requeue = [t.task_id for t in self.store.list_queued_tasks()]
        self.assertEqual(requeue, [healthy.task_id])
        self.assertEqual(
            self.store.get_workspace(healthy_id).status, WorkspaceStatus.ACTIVE
        )
        # 重启后的存储拒绝给已标脏的工作区派新活。
        decision = self.store.create_with_admission(
            Task(
                task_id=str(uuid.uuid4()),
                status=TaskStatus.QUEUED,
                request=ws_request("run-crash", dirty_id, call="c3"),
            )
        )
        self.assertEqual(decision.workspace_result, WorkspaceResult.WORKSPACE_DIRTY)


class DeleteRaceTests(LifecycleStoreTest):
    """删除状态机：占用时忙、两阶段删除（排队任务终态化）、失败可重试、
    幂等重复、死身份的稳定拒绝。"""

    def test_delete_busy_while_holder_running(self) -> None:
        workspace_id = self.acquire_active_workspace("run-delbusy")
        task = self.add_ws_task("run-delbusy", workspace_id)
        self.assertIsNotNone(self.begin(task).task)
        decision = self.store.delete_workspace_begin(workspace_id, "dk-1")
        self.assertEqual(decision.outcome, DELETE_BUSY)
        self.assertEqual(
            self.store.get_workspace(workspace_id).status, WorkspaceStatus.ACTIVE
        )

    def test_delete_two_phase_terminalizes_siblings_and_confirms(self) -> None:
        workspace_id = self.acquire_active_workspace("run-del")
        first = self.add_ws_task("run-del", workspace_id, call="c1")
        sibling = self.add_ws_task("run-del", workspace_id, call="c2")
        self.assertIsNotNone(self.begin(first).task)
        self.complete(first, ok_result())

        decision = self.store.delete_workspace_begin(workspace_id, "dk-1")
        self.assertEqual(decision.outcome, DELETE_STARTED)
        # 进入 DELETING 的那一步把还在排队的同盘任务全部终态化——
        # 没有任务可以等一个永远不会来的唤醒。
        sibling_row = self.store.get(sibling.task_id)
        self.assertEqual(sibling_row.status, TaskStatus.FAILED)
        self.assertEqual(
            sibling_row.result.resource_usage.exit_reason, "WORKSPACE_DELETING"
        )
        self.assertEqual(
            sibling_row.error,
            f"workspace {workspace_id} entered deletion; task not re-admitted",
        )

        finish = self.store.delete_workspace_finish(workspace_id, True)
        self.assertEqual(finish.outcome, DELETE_DONE)
        deleted = self.store.get_workspace(workspace_id)
        self.assertEqual(deleted.status, WorkspaceStatus.DELETED)
        self.assertIsNotNone(deleted.deleted_at)
        self.assertEqual(deleted.delete_idempotency_key, "dk-1")

        # 幂等重复直接回答 DONE，不再进状态机。
        self.assertEqual(
            self.store.delete_workspace_begin(workspace_id, "dk-1").outcome,
            DELETE_DONE,
        )
        self.assertEqual(
            self.store.delete_workspace_begin(workspace_id, "dk-other").outcome,
            DELETE_DONE,
        )
        # 死身份的迟到登记被拒绝；该 run 的首次申请原样报告已记录的事实，
        # 而不是悄悄重建一个替身。
        late = self.store.create_with_admission(
            Task(
                task_id=str(uuid.uuid4()),
                status=TaskStatus.QUEUED,
                request=ws_request("run-del", workspace_id, call="c3"),
            )
        )
        self.assertEqual(late.workspace_result, WorkspaceResult.WORKSPACE_DELETED)
        acquired = self.store.acquire_workspace(
            AcquireWorkspaceRequest(run_id="run-del")
        )
        self.assertIsNotNone(acquired.workspace)
        self.assertEqual(acquired.workspace.status, WorkspaceStatus.DELETED)

    def test_delete_failed_removal_stays_retryable(self) -> None:
        workspace_id = self.acquire_active_workspace("run-retry")
        self.store.delete_workspace_begin(workspace_id, "dk-r")
        finish = self.store.delete_workspace_finish(workspace_id, False)
        self.assertEqual(finish.outcome, DELETE_RETRYABLE)
        self.assertEqual(
            self.store.get_workspace(workspace_id).status, WorkspaceStatus.DELETING
        )

        # 重复删除继续删除动作，直到确认为止。
        again = self.store.delete_workspace_begin(workspace_id, "dk-r")
        self.assertEqual(again.outcome, DELETE_STARTED)
        confirmed = self.store.delete_workspace_finish(workspace_id, True)
        self.assertEqual(confirmed.outcome, DELETE_DONE)

    def test_delete_unknown_workspace_reports_missing(self) -> None:
        decision = self.store.delete_workspace_begin(str(uuid.uuid4()), "dk-x")
        self.assertEqual(decision.outcome, DELETE_MISSING)


class SwitchRoutingTests(LifecycleStoreTest):
    """开关路由：创建开关只挡新工作区；已有工作区照常服务（登记与删除）。"""

    def test_creation_off_blocks_new_and_serves_existing(self) -> None:
        workspace_id = self.acquire_active_workspace("run-sw")

        closed = DurableTaskStore(
            DSN, instance_id="inst-sw-closed", workspace_creation_enabled=False
        )
        self.addCleanup(closed.close)

        # 新 run：申请与未知身份的登记都被拒绝。
        self.assertEqual(
            closed.acquire_workspace(
                AcquireWorkspaceRequest(run_id="run-sw-new")
            ).workspace_result,
            WorkspaceResult.WORKSPACE_UNSUPPORTED,
        )
        # 已有的工作区：登记照常服务（行的存在与开关无关）。
        task = self.add_ws_task("run-sw", workspace_id, call="c1")
        self.assertIsNotNone(self.begin(task).task)
        self.complete(task, ok_result())
        # 开关翻转之后，已有工作区的删除照常工作。
        self.assertEqual(
            self.store.delete_workspace_begin(workspace_id, "dk-sw").outcome,
            DELETE_STARTED,
        )


# ---------------------------------------------------------------------------
# 传输形状（app.main）：登记拒绝坐普通 200 响应；申请/删除端点映射业务结论。
# ---------------------------------------------------------------------------


class TransportShapeTests(LifecycleStoreTest):
    def setUp(self) -> None:
        super().setUp()
        self._temp_dir = tempfile.TemporaryDirectory()
        self.addCleanup(self._temp_dir.cleanup)
        self._root_patch = patched_config(
            "persistent_workspace_root",
            Path(self._temp_dir.name) / "persistent_workspaces",
        )
        self._root_patch.__enter__()
        self.addCleanup(self._root_patch.__exit__, None, None, None)
        self.client = TestClient(main.app)

    def test_acquire_create_refusal_and_delete_endpoints(self) -> None:
        acquired = self.client.post("/workspaces/acquire", json={"run_id": "run-ep"})
        self.assertEqual(acquired.status_code, 200)
        # snake_case 响应体与 pydantic 模型一致。
        body = acquired.json()["workspace"]
        workspace_id = body["workspace_id"]
        self.assertEqual(body["status"], WorkspaceStatus.ACTIVE.value)
        self.assertEqual(body["owned_by_run_id"], "run-ep")

        created = self.client.post(
            "/tasks", json=endpoint_request("run-ep", workspace_id, "c1")
        )
        self.assertEqual(created.status_code, 200)
        self.assertTrue(created.json()["task_id"])
        self.assertIsNone(created.json().get("workspace_result"))

        # 新的标脏路径：让持有任务失联，由租约到期扫描标脏工作区，
        # 然后新的登记必须在 200 响应体里回答机器可读的拒绝。
        holder = self.store.get_by_operation_id("run-ep:c1:1")
        self.assertIsNotNone(self.store.begin_execution_exclusive(holder.task_id).task)
        self.age_lease(holder.task_id)
        self.store.expire_leases()

        refused = self.client.post(
            "/tasks", json=endpoint_request("run-ep", workspace_id, "c2")
        )
        self.assertEqual(refused.status_code, 200)
        payload = refused.json()
        self.assertEqual(payload["task_id"], "")
        self.assertIsNone(payload["status"])
        self.assertEqual(payload["workspace_result"], "WORKSPACE_DIRTY")

        # 权威查询仍能找到已登记的任务。
        lookup = self.client.get("/operations/run-ep:c1:1")
        self.assertEqual(lookup.status_code, 200)
        self.assertTrue(lookup.json()["found"])

        # 删除：两阶段，真目录在临时根下（活容器预检在这里假绿，
        # 其拒绝路径有下面的专项用例）。
        with patch(
            "app.main.verify_workspace_containers_stopped",
            return_value=True,
        ):
            deleted = self.client.post(
                "/workspaces/delete",
                json={"workspace_id": workspace_id, "idempotency_key": "dk-ep"},
            )
        self.assertEqual(deleted.status_code, 200)
        self.assertTrue(deleted.json()["deleted"])
        self.assertFalse(deleted.json()["retryable_failure"])

        missing = self.client.post(
            "/workspaces/delete",
            json={"workspace_id": str(uuid.uuid4()), "idempotency_key": "dk-x"},
        )
        self.assertEqual(missing.status_code, 404)

        # 申请时带半知的恢复身份：参数错误 400。
        bad_acquire = self.client.post(
            "/workspaces/acquire",
            json={"run_id": "run-ep", "known_workspace_id": workspace_id},
        )
        self.assertEqual(bad_acquire.status_code, 400)

    def test_delete_keeps_deleting_when_container_check_fails(self) -> None:
        acquired = self.client.post("/workspaces/acquire", json={"run_id": "run-dcc"})
        workspace_id = acquired.json()["workspace"]["workspace_id"]

        # 活容器预检拒绝（Docker 不可达，或别人的容器还占着目录）必须保持
        # 可重试的 DELETING 状态——目录绝不盲删。
        with patch(
            "app.main.verify_workspace_containers_stopped",
            return_value=False,
        ):
            refused = self.client.post(
                "/workspaces/delete",
                json={
                    "workspace_id": workspace_id,
                    "idempotency_key": "dk-dcc",
                },
            )
        self.assertEqual(refused.status_code, 200)
        self.assertFalse(refused.json()["deleted"])
        self.assertTrue(refused.json()["retryable_failure"])
        self.assertEqual(
            self.store.get_workspace(workspace_id).status, WorkspaceStatus.DELETING
        )

        # 同一个幂等键在预检放行后继续删除。
        with patch(
            "app.main.verify_workspace_containers_stopped",
            return_value=True,
        ):
            finished = self.client.post(
                "/workspaces/delete",
                json={
                    "workspace_id": workspace_id,
                    "idempotency_key": "dk-dcc",
                },
            )
        self.assertTrue(finished.json()["deleted"])


class ComposeWorkspaceMountContractTests(unittest.TestCase):
    """钉住持久工作区根目录的 compose 接线。

    服务在自己的容器里解析可信根，并把同一路径作为绑定源交给宿主 Docker
    守护进程（守护进程按宿主文件系统解析）。宿主路径、容器路径与配置的根
    因此永远不能分叉：compose 用同一个替换源接这三个位置，替换默认值必须是
    绝对路径。
    """

    def test_persistent_workspace_mount_uses_one_identity_path(self) -> None:
        try:
            import yaml  # type: ignore[import-untyped]
        except ImportError:  # pragma: no cover
            self.skipTest("pyyaml not installed")
        repo_root = Path(__file__).resolve().parents[2]
        compose = yaml.safe_load(
            (repo_root / "docker-compose.yml").read_text(encoding="utf-8")
        )
        service = compose["services"]["python-sandbox-service"]
        env_root = service["environment"]["AF_SANDBOX_PERSISTENT_WORKSPACE_ROOT"]
        mounts = [
            volume
            for volume in service["volumes"]
            if "persistent_workspaces" in volume
        ]
        self.assertEqual(len(mounts), 1)
        # 两边都可能是 ${VAR:-default} 替换，直接按冒号切有歧义；
        # 挂载分隔符用 "}:${" 边界（纯路径回退到最后一个冒号）。
        raw_mount = mounts[0]
        if "}:${" in raw_mount:
            host_side, rest = raw_mount.split("}:${", 1)
            host_side += "}"
            container_side = "${" + rest
        else:
            host_side, container_side = raw_mount.rsplit(":", 1)
        self.assertEqual(
            host_side,
            container_side,
            "宿主侧与容器侧必须是同一条绝对路径：服务把配置的根交给宿主"
            " Docker 当绑定源，一旦分叉任务容器就会挂到无关的宿主目录上",
        )
        self.assertEqual(
            env_root,
            container_side,
            "服务的可信根必须与卷来自同一个替换源，这样它算出的绑定源"
            "才总是与挂进服务容器的目录一致",
        )
        for side in (host_side, container_side, env_root):
            candidate = side
            if candidate.startswith("${"):
                candidate = candidate.split(":-", 1)[1].rstrip("}")
            self.assertTrue(
                candidate.startswith("/"),
                f"替换默认值必须是绝对路径，得到 {side!r}",
            )


class HeaderOnlyCsvNormalizationTests(unittest.TestCase):
    """只有表头的 CSV 在不带 dataset_ids 的调用里归一化成「缺席」。"""

    def test_header_only_csvs_normalize_to_absent_when_no_dataset(self) -> None:
        base = ws_request("run-csv", "ws-csv").model_dump()
        base["dataset_ids"] = None
        base["paths_dataset_csv"] = "run_local_id,persisted_path"
        base["path_manifest_csv"] = "manifest_id,source_path\n\n"
        request = ExecuteRequest.model_validate(base)
        self.assertIsNone(request.paths_dataset_csv)
        self.assertIsNone(request.path_manifest_csv)
        # 唯一投影：只有表头与缺席的摘要完全一致，所以两种线上形态之间的
        # 幂等重放是稳定的。
        self.assertEqual(
            request_payload_digest(request),
            request_payload_digest(ws_request("run-csv", "ws-csv")),
        )
        # 带真实数据行的 CSV 永远不归一化。
        filled = ws_request("run-csv", "ws-csv").model_dump()
        filled["dataset_ids"] = None
        filled["paths_dataset_csv"] = "run_local_id,persisted_path\n1,/data/x\n"
        filled_request = ExecuteRequest.model_validate(filled)
        self.assertIsNotNone(filled_request.paths_dataset_csv)
        # 带 dataset_ids 时，只有表头仍是配置错误，由运行器去暴露——
        # 归一化只是无数据集调用的人情。
        with_dataset = legacy_request().model_dump()
        with_dataset["paths_dataset_csv"] = "run_local_id,persisted_path"
        with_dataset_request = ExecuteRequest.model_validate(with_dataset)
        self.assertIsNotNone(with_dataset_request.paths_dataset_csv)


class ReadmitBusyRestoresHeadTests(LifecycleStoreTest):
    """工作区再次被占时，延后队的队头必须回到队首而不是被丢掉。"""

    def test_busy_workspace_head_returns_to_fifo_front(self) -> None:
        workspace_id = self.acquire_active_workspace("run-rm")
        first = self.add_ws_task("run-rm", workspace_id, call="c1")
        second = self.add_ws_task("run-rm", workspace_id, call="c2")
        # 持有者拿走名额；第二个任务落进延后 FIFO。
        self.assertIsNotNone(self.begin(first).task)
        main.workspace_deferrals.defer(workspace_id, second.task_id)
        main._readmit_inflight.discard(workspace_id)

        asyncio.run(main._readmit_workspace_head(workspace_id))

        # 工作区又被占了，所以队头必须回到 FIFO 里（不是被丢），
        # 全局队列里也不能进任何东西。
        self.assertEqual(
            main.workspace_deferrals.pending().get(workspace_id), [second.task_id]
        )
        self.assertEqual(self.queue_ids(), [])
        # FIFO 顺序在之后的恢复里也活着：队头优先。
        third_id = self.new_task_id()
        main.workspace_deferrals.defer(workspace_id, third_id)
        popped = main.workspace_deferrals.pop_head(workspace_id)
        self.assertEqual(popped, second.task_id)
        main.workspace_deferrals.push_front(workspace_id, popped)
        self.assertEqual(main.workspace_deferrals.pop_head(workspace_id), second.task_id)


class QueueStaleResidentPurgeTests(LifecycleStoreTest):
    """数据库里的 QUEUED 数是唯一的准入权威。

    这里钉一个反例：容量 1，任务 A 登记后、其 id 还留在内存队列里时被取消；
    新的登记 B 必须被接纳——陈旧的队列住户既不能触发提前的 full() 拒绝，
    也不能让最后的入队失败。
    """

    def test_canceled_resident_does_not_refuse_next_create(self) -> None:
        def endpoint_request(operation_id: str) -> dict:
            # 沙箱不再重算指纹，带前缀的合法指纹直接可用。
            return legacy_request(operation_id=operation_id).model_dump()

        original_queue = main.task_queue
        main.task_queue = asyncio.Queue(maxsize=1)
        try:

            async def scenario() -> None:
                first = await main.create_task(
                    ExecuteRequest.model_validate(endpoint_request("run-stale:c1:1"))
                )
                self.assertTrue(first.task_id)
                self.assertTrue(main.task_queue.full())

                # 排队时取消：持久名额立即释放，内存住户已成陈旧。
                self.store.cancel_by_task_id("cr-stale", first.task_id, "USER_REQUEST")
                self.assertEqual(
                    self.store.get(first.task_id).status, TaskStatus.CANCELED
                )
                self.assertTrue(main.task_queue.full())

                second = await main.create_task(
                    ExecuteRequest.model_validate(endpoint_request("run-stale:c2:1"))
                )
                # B 被接纳：没有 503，也没有回滚。
                self.assertTrue(second.task_id)
                self.assertIsNone(second.workspace_result)
                self.assertEqual(
                    self.store.get(second.task_id).status, TaskStatus.QUEUED
                )
                # 传输队列现在只持有活着的那个 id。
                residents = []
                while not main.task_queue.empty():
                    residents.append(main.task_queue.get_nowait())
                    main.task_queue.task_done()
                self.assertEqual(residents, [second.task_id])

            asyncio.run(scenario())
        finally:
            main.task_queue = original_queue


class DeleteContainerCheckTests(LifecycleStoreTest):
    """删除前的容器预检用完整的身份元组。

    未知任务号、或同部署同工作区容器上的错代数，都必须不被停掉；
    只有标签与持久化任务记录两两全对的容器才会被移除。
    """

    class _FakeContainer:
        def __init__(self, labels: dict):
            self.labels = dict(labels)
            self.id = "ctr-" + labels.get("com.alphafrog.sandbox.task-id", "x")[:8]
            self.status = "running"
            self.stopped = False
            self.removed = False

        def stop(self, timeout: int = 10) -> None:
            self.stopped = True

        def remove(self, force: bool = False) -> None:
            self.removed = True

    class _FakeClient:
        def __init__(self, containers):
            self._containers = containers
            self.containers = self

        def list(self, all=False, filters=None):  # noqa: A002 - docker API
            return self._containers

    def test_unknown_task_and_wrong_generation_are_not_stopped(self) -> None:
        from app.security import verify_workspace_containers_stopped

        workspace_id = self.acquire_active_workspace("run-vc")
        task = self.add_ws_task("run-vc", workspace_id)
        identity = self.store.prepare_container_identity(task.task_id, "deploy-test")
        config = types.SimpleNamespace(deployment_id="deploy-test")

        forged = {
            "com.alphafrog.role": "python-sandbox-worker",
            "com.alphafrog.sandbox.store-instance": self.store.instance_id,
            "com.alphafrog.sandbox.deployment-id": "deploy-test",
            "com.alphafrog.sandbox.task-id": str(uuid.uuid4()),
            "com.alphafrog.sandbox.workspace-id": workspace_id,
            "com.alphafrog.sandbox.workspace-generation": "999",
        }
        stale_generation = dict(identity)
        stale_generation["com.alphafrog.sandbox.workspace-generation"] = "2"
        for labels in (forged, stale_generation):
            container = self._FakeContainer(labels)
            client = self._FakeClient([container])
            with patch(
                "app.security.containers.build_docker_client", return_value=client
            ):
                verified = verify_workspace_containers_stopped(
                    config, self.store, workspace_id
                )
            self.assertFalse(verified)
            self.assertFalse(container.stopped)
            self.assertFalse(container.removed)

    def test_fully_matched_container_is_stopped_and_removed(self) -> None:
        from app.security import verify_workspace_containers_stopped

        workspace_id = self.acquire_active_workspace("run-vc2")
        task = self.add_ws_task("run-vc2", workspace_id)
        identity = self.store.prepare_container_identity(task.task_id, "deploy-test")
        config = types.SimpleNamespace(deployment_id="deploy-test")

        matched = self._FakeContainer(
            {
                "com.alphafrog.role": "python-sandbox-worker",
                **identity,
            }
        )
        client = self._FakeClient([matched])
        with patch("app.security.containers.build_docker_client", return_value=client):
            verified = verify_workspace_containers_stopped(
                config, self.store, workspace_id
            )
        self.assertTrue(verified)
        self.assertTrue(matched.stopped)
        self.assertTrue(matched.removed)


class RestartSweepInFlightTests(LifecycleStoreTest):
    """启动对账（reconcile_workspace_containers）对「判定为本部署遗留」的容器先查库再动手。

    蓝绿切换并存时，旧实例正在执行的任务容器（任务运行中且租约仍有效，按数据库时钟）
    必须放行不动，且不论容器本体是运行中还是已退出——旧实例做任务完成后的关闭核验
    时可能还要读一个已退出的容器，所以有效租约同时阻止停止和删除；任务已终态、租约
    已过期或为空、排队态异常窗口照旧回收（保持崩溃后重启的清理能力）；单个容器的
    核对查询（分类查询或裁决查询）抛异常时该容器不碰并单独计数，且不中断整轮对账
    （数据库不可达时每个容器都会走这条放行路径，属可接受的降级）；任务行不存在
    （包括分类之后、裁决之前刚被删掉的竞态窗口）的容器一律不碰——这两条是既有
    行为「查无此任务＝身份不符、绝不触碰」的回归钉。
    """

    class _FakeContainer:
        def __init__(self, labels: dict):
            self.labels = dict(labels)
            self.id = "ctr-" + labels.get("com.alphafrog.sandbox.task-id", "x")[:8]
            self.status = "running"
            self.stopped = False
            self.removed = False

        def stop(self, timeout: int = 10) -> None:
            self.stopped = True

        def remove(self, force: bool = False) -> None:
            self.removed = True

    class _FakeClient:
        def __init__(self, containers):
            self._containers = containers
            self.containers = self

        def list(self, all=False, filters=None):  # noqa: A002 - docker API
            return self._containers

    def _matched_container(self, task_id: str, deployment: str = "deploy-test"):
        """给任务持久化容器身份并伪造一个带完整标签、正在运行的容器。"""
        identity = self.store.prepare_container_identity(task_id, deployment)
        labels = {"com.alphafrog.role": "python-sandbox-worker", **identity}
        return self._FakeContainer(labels)

    def _sweep(self, containers, deployment: str = "deploy-test") -> dict:
        from app.security import reconcile_workspace_containers

        config = types.SimpleNamespace(deployment_id=deployment)
        client = self._FakeClient(containers)
        with patch("app.security.containers.build_docker_client", return_value=client):
            return reconcile_workspace_containers(config, self.store)

    def test_in_flight_task_container_is_left_running(self) -> None:
        workspace_id = self.acquire_active_workspace("run-ift")
        task = self.add_ws_task("run-ift", workspace_id)
        self.begin(task)  # 运行中、租约 90 秒后到期（数据库时钟）
        container = self._matched_container(task.task_id)

        report = self._sweep([container])

        self.assertFalse(container.stopped)
        self.assertFalse(container.removed)
        self.assertEqual(report["stopped"], 0)
        self.assertEqual(report["in_flight_left_untouched"], 1)

    def test_expired_lease_container_is_reclaimed(self) -> None:
        workspace_id = self.acquire_active_workspace("run-ift2")
        task = self.add_ws_task("run-ift2", workspace_id)
        self.begin(task)
        self.age_lease(task.task_id)  # 运行中但租约已过期：照旧回收
        container = self._matched_container(task.task_id)

        report = self._sweep([container])

        self.assertTrue(container.stopped)
        self.assertTrue(container.removed)
        self.assertEqual(report["stopped"], 1)
        self.assertEqual(report["in_flight_left_untouched"], 0)

    def test_terminal_task_containers_are_reclaimed(self) -> None:
        workspace_id = self.acquire_active_workspace("run-ift3")
        failed = self.add_ws_task("run-ift3", workspace_id, call="c1")
        self.begin(failed)
        self.complete(failed, failed_result())
        succeeded = self.add_ws_task("run-ift3", workspace_id, call="c2")
        self.begin(succeeded)
        self.complete(succeeded, ok_result())
        failed_container = self._matched_container(failed.task_id)
        succeeded_container = self._matched_container(succeeded.task_id)

        report = self._sweep([failed_container, succeeded_container])

        self.assertTrue(failed_container.stopped)
        self.assertTrue(failed_container.removed)
        self.assertTrue(succeeded_container.stopped)
        self.assertTrue(succeeded_container.removed)
        self.assertEqual(report["stopped"], 2)
        self.assertEqual(report["in_flight_left_untouched"], 0)

    def test_queued_task_container_is_reclaimed(self) -> None:
        # 正常流程排队中不会有活容器；真出现了说明上次进程死在中间态，照旧回收。
        workspace_id = self.acquire_active_workspace("run-ift4")
        task = self.add_ws_task("run-ift4", workspace_id)
        container = self._matched_container(task.task_id)

        report = self._sweep([container])

        self.assertTrue(container.stopped)
        self.assertTrue(container.removed)
        self.assertEqual(report["stopped"], 1)
        self.assertEqual(report["in_flight_left_untouched"], 0)

    def test_exited_container_with_live_lease_is_not_removed(self) -> None:
        # 有效租约对已退出的容器同样生效：旧实例在任务完成后的关闭核验里
        # 可能还要读它，所以既不停止也不删除，和在途运行中的容器一视同仁。
        workspace_id = self.acquire_active_workspace("run-ift6")
        task = self.add_ws_task("run-ift6", workspace_id)
        self.begin(task)  # 运行中、租约在未来
        container = self._matched_container(task.task_id)
        container.status = "exited"

        report = self._sweep([container])

        self.assertFalse(container.stopped)
        self.assertFalse(container.removed)
        self.assertEqual(report["stopped"], 0)
        self.assertEqual(report["in_flight_left_untouched"], 1)

    def test_blank_lease_is_invalid_and_reclaimed(self) -> None:
        # 运行中但租约为空（lease_expires_at 置 NULL）＝持有信息已不完整，
        # 按无效租约处理，照旧回收，保持崩溃后重启的清理能力。
        workspace_id = self.acquire_active_workspace("run-ift7")
        task = self.add_ws_task("run-ift7", workspace_id)
        self.begin(task)
        self.sql(
            "UPDATE alphafrog_sandbox_task SET lease_expires_at = NULL"
            " WHERE task_id = %s",
            (task.task_id,),
        )
        container = self._matched_container(task.task_id)

        report = self._sweep([container])

        self.assertTrue(container.stopped)
        self.assertTrue(container.removed)
        self.assertEqual(report["stopped"], 1)
        self.assertEqual(report["in_flight_left_untouched"], 0)

    def test_verdict_query_failure_leaves_container_untouched(self) -> None:
        workspace_id = self.acquire_active_workspace("run-ift5")
        task = self.add_ws_task("run-ift5", workspace_id)
        self.begin(task)
        container = self._matched_container(task.task_id)

        with patch.object(
            self.store,
            "container_reclaim_verdict",
            side_effect=RuntimeError("verdict query down"),
        ):
            report = self._sweep([container])

        self.assertFalse(container.stopped)
        self.assertFalse(container.removed)
        self.assertEqual(report["stopped"], 0)
        self.assertEqual(report["check_failed_left_untouched"], 1)
        self.assertEqual(report["missing_row_left_untouched"], 0)

    def test_verdict_query_failure_does_not_abort_round(self) -> None:
        # 两个 matched 容器：第一个的裁决查询抛异常（不碰并计 check_failed），
        # 第二个租约已过期、应照常停删——单个容器的查询失败不中断整轮对账。
        # 一个工作区同一时刻只允许一个任务执行，所以两个任务各占一个工作区，
        # 并断言两个任务都真的进入了运行中：过期的那条才是「运行中但租约到期」。
        flaky = self.add_ws_task(
            "run-ift8-a", self.acquire_active_workspace("run-ift8-a"), call="c1"
        )
        self.assertIsNotNone(self.begin(flaky).task)
        expired = self.add_ws_task(
            "run-ift8-b", self.acquire_active_workspace("run-ift8-b"), call="c2"
        )
        self.assertIsNotNone(self.begin(expired).task)
        self.age_lease(expired.task_id)
        flaky_container = self._matched_container(flaky.task_id)
        expired_container = self._matched_container(expired.task_id)

        original_verdict = self.store.container_reclaim_verdict

        def flaky_verdict(task_id: str):
            if task_id == flaky.task_id:
                raise RuntimeError("verdict query down for one task")
            return original_verdict(task_id)

        with patch.object(
            self.store,
            "container_reclaim_verdict",
            side_effect=flaky_verdict,
        ):
            report = self._sweep([flaky_container, expired_container])

        self.assertFalse(flaky_container.stopped)
        self.assertFalse(flaky_container.removed)
        self.assertTrue(expired_container.stopped)
        self.assertTrue(expired_container.removed)
        self.assertEqual(report["stopped"], 1)
        self.assertEqual(report["check_failed_left_untouched"], 1)
        self.assertEqual(report["in_flight_left_untouched"], 0)

    def test_classification_query_failure_does_not_abort_round(self) -> None:
        # 分类阶段的 store.get 对某一个容器抛异常：该容器不碰并计 check_failed，
        # 同轮其余容器照常核对与回收——整轮对账同样不中断。
        # 两个任务各占一个工作区（一个工作区同一时刻只允许一个任务执行），
        # 并断言两个任务都真的进入了运行中：过期的那条才是「运行中但租约到期」。
        flaky = self.add_ws_task(
            "run-ift9-a", self.acquire_active_workspace("run-ift9-a"), call="c1"
        )
        self.assertIsNotNone(self.begin(flaky).task)
        expired = self.add_ws_task(
            "run-ift9-b", self.acquire_active_workspace("run-ift9-b"), call="c2"
        )
        self.assertIsNotNone(self.begin(expired).task)
        self.age_lease(expired.task_id)
        flaky_container = self._matched_container(flaky.task_id)
        expired_container = self._matched_container(expired.task_id)

        original_get = self.store.get

        def flaky_get(task_id: str):
            if task_id == flaky.task_id:
                raise RuntimeError("classification query down for one task")
            return original_get(task_id)

        with patch.object(self.store, "get", side_effect=flaky_get):
            report = self._sweep([flaky_container, expired_container])

        self.assertFalse(flaky_container.stopped)
        self.assertFalse(flaky_container.removed)
        self.assertTrue(expired_container.stopped)
        self.assertTrue(expired_container.removed)
        self.assertEqual(report["stopped"], 1)
        self.assertEqual(report["check_failed_left_untouched"], 1)
        self.assertEqual(report["mismatched"], 0)

    def test_store_verdict_answers_untouched_for_missing_row(self) -> None:
        # 存储层口径：查无任务行回答「不碰」（found=False），绝不判可回收——
        # 这是「任何路径下无任务行都不停不删」在查询这一侧的钉子。
        missing = self.store.container_reclaim_verdict(str(uuid.uuid4()))
        self.assertFalse(missing.found)
        self.assertEqual(missing.verdict, RECLAIM_UNTOUCHED)
        # 对照：行存在且运行中、租约有效时回答「在途」，租约过期后回答「可回收」。
        workspace_id = self.acquire_active_workspace("run-ift-verdict")
        task = self.add_ws_task("run-ift-verdict", workspace_id)
        self.begin(task)
        in_flight = self.store.container_reclaim_verdict(task.task_id)
        self.assertTrue(in_flight.found)
        self.assertEqual(in_flight.verdict, RECLAIM_IN_FLIGHT)
        self.assertTrue(in_flight.lease_alive)
        self.age_lease(task.task_id)
        expired = self.store.container_reclaim_verdict(task.task_id)
        self.assertTrue(expired.found)
        self.assertEqual(expired.verdict, RECLAIM_RECLAIMABLE)
        self.assertFalse(expired.lease_alive)

    def test_missing_row_at_verdict_stage_is_untouched(self) -> None:
        # 竞态窗口：分类时行还在（判 matched），裁决查询时行刚被删掉——
        # 查询成功但没有行＝不碰，绝不停、绝不删，并与查询异常的计数分开。
        workspace_id = self.acquire_active_workspace("run-ift10")
        task = self.add_ws_task("run-ift10", workspace_id)
        self.begin(task)
        container = self._matched_container(task.task_id)

        def row_deleted_between_queries(task_id: str):
            return ContainerReclaimVerdict(found=False, verdict=RECLAIM_UNTOUCHED)

        with patch.object(
            self.store,
            "container_reclaim_verdict",
            side_effect=row_deleted_between_queries,
        ):
            report = self._sweep([container])

        self.assertFalse(container.stopped)
        self.assertFalse(container.removed)
        self.assertEqual(report["stopped"], 0)
        self.assertEqual(report["missing_row_left_untouched"], 1)
        self.assertEqual(report["check_failed_left_untouched"], 0)
        self.assertEqual(report["mismatched"], 0)

    def test_missing_task_row_is_mismatched_and_untouched(self) -> None:
        container = self._FakeContainer(
            {
                "com.alphafrog.role": "python-sandbox-worker",
                "com.alphafrog.sandbox.store-instance": self.store.instance_id,
                "com.alphafrog.sandbox.deployment-id": "deploy-test",
                "com.alphafrog.sandbox.task-id": str(uuid.uuid4()),
                "com.alphafrog.sandbox.workspace-id": str(uuid.uuid4()),
                "com.alphafrog.sandbox.workspace-generation": "1",
            }
        )

        report = self._sweep([container])

        self.assertFalse(container.stopped)
        self.assertFalse(container.removed)
        self.assertEqual(report["stopped"], 0)
        self.assertEqual(report["mismatched"], 1)

    def test_generic_label_and_other_deployment_containers_are_counted_apart(self) -> None:
        # 三类「不是本部署遗留」的容器分开计数，都不停不删：
        # ①只有通用角色标签、没有部署标识标签 → 身份不全，计入 mismatched；
        # ②部署标识标签存在但值为空串 → 同样计入 mismatched；
        # ③明确带着另一个部署的标识 → 计入 foreign。
        # 对照：同一轮里本部署、任务运行中但租约已过期的容器照常回收。
        workspace_id = self.acquire_active_workspace("run-ift11")
        expired = self.add_ws_task("run-ift11", workspace_id)
        self.begin(expired)
        self.age_lease(expired.task_id)
        other_task = self.add_ws_task(
            "run-ift11-other", self.acquire_active_workspace("run-ift11-other"), call="c2"
        )
        other_labels = {
            "com.alphafrog.role": "python-sandbox-worker",
            **self.store.prepare_container_identity(other_task.task_id, "deploy-other"),
        }
        generic = self._FakeContainer({"com.alphafrog.role": "python-sandbox-worker"})
        empty_deployment = self._FakeContainer({
            "com.alphafrog.role": "python-sandbox-worker",
            "com.alphafrog.sandbox.deployment-id": "",
            "com.alphafrog.sandbox.task-id": str(uuid.uuid4()),
        })
        other = self._FakeContainer(other_labels)
        expired_container = self._matched_container(expired.task_id)

        with patch.object(self.store, "get", wraps=self.store.get) as classification_get:
            report = self._sweep([generic, empty_deployment, other, expired_container])

        for container in (generic, empty_deployment, other):
            self.assertFalse(container.stopped)
            self.assertFalse(container.removed)
        self.assertTrue(expired_container.stopped)
        self.assertTrue(expired_container.removed)
        self.assertEqual(report["mismatched"], 2)
        self.assertEqual(report["foreign"], 1)
        self.assertEqual(report["stopped"], 1)
        self.assertEqual(report["in_flight_left_untouched"], 0)
        self.assertEqual(report["check_failed_left_untouched"], 0)
        # 身份不全或其他部署的容器不进入任务记录比对，整轮只有对照那一个容器查了库。
        classification_get.assert_called_once_with(expired.task_id)


class DelayedSweepTests(LifecycleStoreTest):
    """启动对账的补做（main._delayed_reconciliation）：启动后等两倍租约时长再对账一次。

    启动对账放行的在途容器里，持有实例随后停止的那部分要等租约过期后才能回收。
    补做对账等够两倍租约时长才动手；等待结束时租约仍有效的容器照旧放行，租约已经
    过期的按遗留容器停掉并删除；Docker 不可用时只记错误日志、不抛出；等待期间实例
    停止（协程被取消）就不再对账。等待用假的 asyncio.sleep 代替，不真的等。
    """

    class _Capture(logging.Handler):
        def __init__(self) -> None:
            super().__init__(level=logging.INFO)
            self.lines: list[str] = []

        def emit(self, record: logging.LogRecord) -> None:
            self.lines.append(record.getMessage())

    def _running_container(self, task_id: str):
        identity = self.store.prepare_container_identity(task_id, "deploy-test")
        return RestartSweepInFlightTests._FakeContainer(
            {"com.alphafrog.role": "python-sandbox-worker", **identity}
        )

    def _run_delayed(
        self,
        containers,
        *,
        lease_seconds: float = 90.0,
        during_wait=None,
        block: bool = False,
        docker_error: Exception | None = None,
    ):
        """跑一次补做对账，返回（它要求等待的秒数列表，模块日志的正文列表）。

        during_wait 在等待结束时执行，模拟等待期间发生的事（比如租约过期）；
        block 为真时假的等待永不返回，用来测试等待期间被取消。
        """
        real_sleep = asyncio.sleep
        waited: list[float] = []

        async def fake_sleep(seconds, *args, **kwargs):
            if seconds == lease_seconds * main._DELAYED_SWEEP_DELAY_FACTOR:
                waited.append(seconds)
                if block:
                    await asyncio.get_running_loop().create_future()
                if during_wait:
                    during_wait()
                return None
            await real_sleep(seconds, *args, **kwargs)

        async def cancelled_run():
            pending = asyncio.create_task(main._delayed_reconciliation())
            await real_sleep(0.01)
            pending.cancel()
            with self.assertRaises(asyncio.CancelledError):
                await pending

        capture = self._Capture()
        module_logger = logging.getLogger("app.main")
        old_level = module_logger.level
        module_logger.setLevel(logging.INFO)
        module_logger.addHandler(capture)
        docker_patch = (
            patch("app.security.containers.build_docker_client", side_effect=docker_error)
            if docker_error is not None
            else patch(
                "app.security.containers.build_docker_client",
                return_value=RestartSweepInFlightTests._FakeClient(containers),
            )
        )
        try:
            with (
                patch.object(
                    main,
                    "config",
                    types.SimpleNamespace(deployment_id="deploy-test", store_lease_seconds=lease_seconds),
                ),
                patch.object(main, "task_store", self.store),
                docker_patch,
                patch("app.main.asyncio.sleep", fake_sleep),
            ):
                if block:
                    asyncio.run(cancelled_run())
                else:
                    asyncio.run(main._delayed_reconciliation())
        finally:
            module_logger.removeHandler(capture)
            module_logger.setLevel(old_level)
        return waited, capture.lines

    def test_waits_two_lease_periods_then_spares_live_task(self) -> None:
        workspace_id = self.acquire_active_workspace("run-dly1")
        task = self.add_ws_task("run-dly1", workspace_id)
        self.begin(task)  # 运行中、租约有效：持有它的实例还在执行
        container = self._running_container(task.task_id)

        waited, lines = self._run_delayed([container])

        self.assertEqual(waited, [180.0])  # 默认租约 90 秒 × 2
        self.assertFalse(container.stopped)
        self.assertFalse(container.removed)
        self.assertEqual(len(lines), 1)
        self.assertTrue(lines[0].startswith("WORKSPACE_CONTAINER_SWEEP_DELAYED "))
        self.assertIn("'stopped': 0", lines[0])
        self.assertIn("'in_flight_left_untouched': 1", lines[0])

    def test_delay_follows_configured_lease_seconds(self) -> None:
        for lease_seconds, expected in ((30.0, 60.0), (120.0, 240.0)):
            with self.subTest(lease_seconds=lease_seconds):
                waited, _ = self._run_delayed([], lease_seconds=lease_seconds)
                self.assertEqual(waited, [expected])

    def test_reclaims_task_whose_lease_expired_during_the_wait(self) -> None:
        workspace_id = self.acquire_active_workspace("run-dly2")
        task = self.add_ws_task("run-dly2", workspace_id)
        self.begin(task)
        container = self._running_container(task.task_id)

        # 启动时租约有效（启动对账放行），等待期间持有实例停止、不再续租，租约过期
        waited, lines = self._run_delayed(
            [container], during_wait=lambda: self.age_lease(task.task_id)
        )

        self.assertEqual(waited, [180.0])
        self.assertTrue(container.stopped)
        self.assertTrue(container.removed)
        self.assertEqual(len(lines), 1)
        self.assertTrue(lines[0].startswith("WORKSPACE_CONTAINER_SWEEP_DELAYED "))
        self.assertIn("'stopped': 1", lines[0])
        self.assertIn("'in_flight_left_untouched': 0", lines[0])

    def test_docker_failure_is_logged_and_not_raised(self) -> None:
        waited, lines = self._run_delayed([], docker_error=RuntimeError("docker down"))

        self.assertEqual(waited, [180.0])
        self.assertEqual(len(lines), 1)
        self.assertTrue(lines[0].startswith("WORKSPACE_CONTAINER_SWEEP_DELAYED_FAILED"))
        self.assertIn("docker down", lines[0])

    def test_cancelled_while_waiting_does_not_reconcile(self) -> None:
        workspace_id = self.acquire_active_workspace("run-dly3")
        task = self.add_ws_task("run-dly3", workspace_id)
        self.begin(task)
        self.age_lease(task.task_id)  # 就算是该回收的容器，取消后也不能动
        container = self._running_container(task.task_id)

        waited, lines = self._run_delayed([container], block=True)

        self.assertEqual(waited, [180.0])
        self.assertFalse(container.stopped)
        self.assertFalse(container.removed)
        self.assertEqual(lines, [])


class ConfigWorkspaceValidationTests(unittest.TestCase):
    """启动阶段对可信根与部署身份的校验。"""

    def setUp(self) -> None:
        self._temp_dir = tempfile.TemporaryDirectory()

    def tearDown(self) -> None:
        self._temp_dir.cleanup()

    def _load(
        self, extra: dict, pop_deployment: bool = False, pop_root: bool = False
    ):
        from app.config import load_config

        env = {
            "AF_SANDBOX_IMAGE": "sha256:" + "a" * 64,
            "AF_SANDBOX_IMAGE_ALLOW_DEV_TAG": "true",
            "AF_SANDBOX_WORKDIR": str(Path(self._temp_dir.name) / "sandbox"),
        }
        env.update(extra)
        with patch.dict(os.environ, env, clear=False):
            if pop_deployment:
                os.environ.pop("AF_DEPLOYMENT_ID", None)
            if pop_root:
                os.environ.pop("AF_SANDBOX_PERSISTENT_WORKSPACE_ROOT", None)
            return load_config()

    def test_missing_root_variable_rejected_when_enabled(self) -> None:
        # 功能开着就没有默认位置：变量本身必须在且非空，忘了配的部署应该
        # 启动失败，而不是悄悄用一个从未挂进服务容器的宿主路径。
        with pytest.raises(ValueError) as raised:
            self._load(
                {
                    "AF_SANDBOX_PERSISTENT_WORKSPACE_ENABLED": "true",
                    "AF_DEPLOYMENT_ID": "deploy-a",
                },
                pop_root=True,
            )
        self.assertIn("AF_SANDBOX_PERSISTENT_WORKSPACE_ROOT", str(raised.value))
        for blank in ("", "   "):
            with pytest.raises(ValueError) as raised:
                self._load(
                    {
                        "AF_SANDBOX_PERSISTENT_WORKSPACE_ENABLED": "true",
                        "AF_SANDBOX_PERSISTENT_WORKSPACE_ROOT": blank,
                        "AF_DEPLOYMENT_ID": "deploy-a",
                    }
                )
            self.assertIn(
                "AF_SANDBOX_PERSISTENT_WORKSPACE_ROOT", str(raised.value)
            )

    def test_whitespace_padded_root_rejected_when_enabled(self) -> None:
        # compose 的卷挂载按原文替换变量，所以带空白的值必须让启动失败，
        # 而不是在服务内部归一化——归一化会把服务根和挂载目录劈开。
        for padded in (
            " /data/persistent_workspaces",
            "/data/persistent_workspaces ",
            " /data/persistent_workspaces ",
        ):
            with pytest.raises(ValueError) as raised:
                self._load(
                    {
                        "AF_SANDBOX_PERSISTENT_WORKSPACE_ENABLED": "true",
                        "AF_SANDBOX_PERSISTENT_WORKSPACE_ROOT": padded,
                        "AF_DEPLOYMENT_ID": "deploy-a",
                    }
                )
            self.assertIn(
                "AF_SANDBOX_PERSISTENT_WORKSPACE_ROOT", str(raised.value)
            )
            self.assertIn("whitespace", str(raised.value))

    def test_default_root_kept_when_feature_off(self) -> None:
        config = self._load({}, pop_root=True, pop_deployment=True)
        self.assertEqual(
            config.persistent_workspace_root,
            Path("/sandbox/persistent_workspaces"),
        )

    def test_relative_root_rejected_when_enabled(self) -> None:
        with pytest.raises(ValueError) as raised:
            self._load(
                {
                    "AF_SANDBOX_PERSISTENT_WORKSPACE_ENABLED": "true",
                    "AF_SANDBOX_PERSISTENT_WORKSPACE_ROOT": "relative/ws",
                    "AF_DEPLOYMENT_ID": "deploy-a",
                }
            )
        self.assertIn("absolute", str(raised.value))

    def test_root_aliasing_control_tree_rejected_after_normalization(self) -> None:
        workdir = str(Path(self._temp_dir.name) / "sandbox")
        # 环境值故意带冗余的 /./ 或 /sub/../ 段：别名判定必须按归一化后的
        # 路径算，不按原始字符串算。
        for env_root in (
            workdir + "/.",
            workdir + "/sub/../runs",
            workdir + "/sub/ws",
        ):
            with pytest.raises(ValueError) as raised:
                self._load(
                    {
                        "AF_SANDBOX_PERSISTENT_WORKSPACE_ENABLED": "true",
                        "AF_SANDBOX_PERSISTENT_WORKSPACE_ROOT": env_root,
                        "AF_DEPLOYMENT_ID": "deploy-a",
                    }
                )
            self.assertIn("control", str(raised.value))

    def test_valid_root_stored_normalized(self) -> None:
        root = str(Path(self._temp_dir.name) / "ws")
        config = self._load(
            {
                "AF_SANDBOX_PERSISTENT_WORKSPACE_ENABLED": "true",
                "AF_SANDBOX_PERSISTENT_WORKSPACE_ROOT": root + "/.",
                "AF_DEPLOYMENT_ID": "deploy-a",
            }
        )
        self.assertEqual(config.persistent_workspace_root, Path(root).resolve())
        self.assertEqual(config.deployment_id, "deploy-a")

    def test_deployment_identity_required_when_enabled(self) -> None:
        base = {
            "AF_SANDBOX_PERSISTENT_WORKSPACE_ENABLED": "true",
            "AF_SANDBOX_PERSISTENT_WORKSPACE_ROOT": str(
                Path(self._temp_dir.name) / "ws"
            ),
        }
        for deployment_value, pop in (
            ("stable", False),
            ("", False),
            (None, True),
            ("   ", False),
        ):
            extra = dict(base)
            if deployment_value is not None:
                extra["AF_DEPLOYMENT_ID"] = deployment_value
            with pytest.raises(ValueError) as raised:
                self._load(extra, pop_deployment=pop)
            self.assertIn("AF_DEPLOYMENT_ID", str(raised.value))

    def test_stable_identity_allowed_when_explicit_flag_on(self) -> None:
        root = str(Path(self._temp_dir.name) / "ws")
        for deployment_value, pop in (
            ("stable", False),
            ("", False),
            (None, True),
            ("   ", False),
        ):
            extra = {
                "AF_SANDBOX_PERSISTENT_WORKSPACE_ENABLED": "true",
                "AF_SANDBOX_PERSISTENT_WORKSPACE_ROOT": root,
                "AF_SANDBOX_PERSISTENT_WORKSPACE_ALLOW_STABLE": "true",
            }
            if deployment_value is not None:
                extra["AF_DEPLOYMENT_ID"] = deployment_value
            config = self._load(extra, pop_deployment=pop)
            self.assertEqual(config.deployment_id, "stable")
            self.assertTrue(config.persistent_workspace_allow_stable)

    def test_stable_identity_still_rejected_when_flag_off(self) -> None:
        extra = {
            "AF_SANDBOX_PERSISTENT_WORKSPACE_ENABLED": "true",
            "AF_SANDBOX_PERSISTENT_WORKSPACE_ROOT": str(
                Path(self._temp_dir.name) / "ws"
            ),
            "AF_SANDBOX_PERSISTENT_WORKSPACE_ALLOW_STABLE": "false",
            "AF_DEPLOYMENT_ID": "stable",
        }
        with pytest.raises(ValueError) as raised:
            self._load(extra)
        self.assertIn("AF_DEPLOYMENT_ID", str(raised.value))

    def test_deployment_placeholder_kept_when_feature_off(self) -> None:
        config = self._load({}, pop_deployment=True)
        self.assertEqual(config.deployment_id, "stable")
        self.assertFalse(config.persistent_workspace_allow_stable)


class BlankIdentityTests(LifecycleStoreTest):
    """空白身份一律拒绝：模型层与存储层双重防御。"""

    def test_blank_acquire_identity_rejected(self) -> None:
        with pytest.raises(ValidationError):
            AcquireWorkspaceRequest(run_id="   ")
        with pytest.raises(ValidationError):
            AcquireWorkspaceRequest(
                run_id="run-bi",
                known_workspace_id="ws-1",
                known_workspace_generation="  ",
            )
        stripped = AcquireWorkspaceRequest(
            run_id="  run-bi  ",
            known_workspace_id=" ws-1 ",
            known_workspace_generation=" 1 ",
        )
        self.assertEqual(stripped.run_id, "run-bi")
        self.assertEqual(stripped.known_workspace_id, "ws-1")
        self.assertEqual(stripped.known_workspace_generation, "1")

    def test_blank_delete_identifiers_rejected(self) -> None:
        with pytest.raises(ValidationError):
            DeleteWorkspaceRequest(workspace_id="  ", idempotency_key="dk")
        with pytest.raises(ValidationError):
            DeleteWorkspaceRequest(workspace_id="ws-1", idempotency_key=" ")

    def test_blank_execute_identity_rejected_not_silently_legacy(self) -> None:
        request = legacy_request().model_dump()
        request["run_id"] = "   "
        request["workspace_id"] = "ws-1"
        request["workspace_generation"] = "1"
        with pytest.raises(ValidationError):
            ExecuteRequest.model_validate(request)

    def test_store_defends_against_blank_run_id(self) -> None:
        # 绕过模型校验（model_construct）后，存储包自己也要拒绝空 run_id。
        with pytest.raises(ValueError):
            self.store.acquire_workspace(
                AcquireWorkspaceRequest.model_construct(run_id="   ")
            )


if __name__ == "__main__":
    unittest.main()
