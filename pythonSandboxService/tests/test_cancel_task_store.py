"""D11（task #108）取消语义在 PostgreSQL 存储包上的行为对等测试。

被测对象：app/store/store.py 的 DurableTaskStore（改造前是单个 state.json 文件加
一把 RLock，现在状态持久在 PostgreSQL 里，表由 026 号迁移脚本建出）。本文件对应
改造前的 tests/test_cancel_task_store.py，逐条保留它对可观察行为的断言：按任务号
取消 / 按操作号取消的契约、「取消比创建先到」的墓碑及其迟到创建、执行器写回终态、
登记回滚与并发去重、合成已取消结果的形状。

改造后的已知差异（预期行为，不是缺陷，测试按新行为写断言）：
1. 取消请求号不再落库——同一取消请求重复提交返回任务当前记录（第一次 CANCELED，
   之后 ALREADY_TERMINAL）；「同一取消请求号指向不同目标要报 409」的行为取消。
2. Task.cancellation_evidence 分级字段删除；终态由执行器直接判定，存储包原样落库。
3. 取消比创建先到时，迟到的创建拿到墓碑原样返回，不再补写请求体/输出上限/镜像引用。
4. 取消与超时的终态写回正常释放工作区（改造前标脏）；只有租约到期失联才标脏。
5. recover_after_restart 删除：list_queued_tasks 只取排队中的任务，运行中任务
   由 expire_leases 在租约到期后记失败。

没有设置环境变量 AF_SANDBOX_STORE_TEST_DSN 时，继承 StoreTestBase 的测试类整体跳过。
"""

from __future__ import annotations

import asyncio
import hashlib
import os
import threading
import unittest
import uuid

# 环境变量要在导入 app（经由 tests.store_test_base 间接导入 app.main）之前设好：
# 配置加载阶段就要求显式给出镜像引用（D15 发布绑定）。本模块不连 Docker，只需要
# 一个能通过校验的引用字符串。
os.environ.setdefault(
    "AF_SANDBOX_IMAGE",
    "registry.local/alphafrog/runtime@sha256:" + "a" * 64,
)
os.environ.setdefault("AF_SANDBOX_IMAGE_VERIFY_MODE", "strict-release")

from app.models import (  # noqa: E402
    CancelOutcome,
    EffectiveOutputLimits,
    ExecuteRequest,
    ExecuteResult,
    SandboxResourceUsage,
    Task,
    TaskStatus,
    WorkspaceStatus,
)
from app.store import (  # noqa: E402
    CompletionCandidate,
    DurableTaskStore,
    OperationConflictError,
    build_canceled_result,
    request_payload_digest,
)
from app.store.contracts import SYNTHETIC_EXIT_CODE, _MISSING_MEASUREMENT_FIELDS  # noqa: E402
from tests.store_test_base import (  # noqa: E402
    DSN,
    FINGERPRINT_A,
    FINGERPRINT_B,
    StoreTestBase,
    ws_request,
)


OPERATION_ID = "run-1:call-1:1"
IMAGE_REF = "registry.local/alphafrog/runtime@sha256:" + "f" * 64


def new_uuid() -> str:
    """新任务号：存储包按 UUID 校验外部任务号，不是 UUID 一律按不存在处理。"""
    return str(uuid.uuid4())


def anonymous_request(code: str = "print(1)") -> ExecuteRequest:
    """不带操作号的旧式请求：没有重复识别，每次登记都是新任务。"""
    return ExecuteRequest(dataset_id="dataset-1", code=code)


def identified_request(
    operation_id: str = OPERATION_ID,
    fingerprint: str = FINGERPRINT_A,
    code: str = "print(1)",
) -> ExecuteRequest:
    """带完整规范身份的请求：操作号和指纹必须一起给，外加六个规范字段。"""
    return ExecuteRequest(
        dataset_id="dataset-1",
        code=code,
        operation_id=operation_id,
        request_fingerprint=fingerprint,
        resource_class="STANDARD",
        memory_limit_bytes=512 * 1024 * 1024,
        timeout_millis=60_000,
        runtime_environment_version="python-runtime-v1",
        canonical_spec_schema_version="sandbox_create_v1",
        code_hash="sha256:" + hashlib.sha256(code.encode("utf-8")).hexdigest(),
        immutable_dataset_snapshot_digest="sha256:" + "c" * 64,
        libraries_digest="sha256:" + "d" * 64,
        sandbox_options_digest="sha256:" + "e" * 64,
    )


def sample_limits() -> EffectiveOutputLimits:
    """登记时冻结的输出上限样例（「取消比创建先到」时不该被补写进墓碑）。"""
    return EffectiveOutputLimits(
        stdoutMaxBytes=1024,
        stderrMaxBytes=2048,
        recordChannelMaxBytes=4096,
        recordChannelMaxRecords=32,
        sourceRevision="rev-test-1",
    )


def ok_result(stdout: str = "ok", exit_code: int = 0) -> ExecuteResult:
    """执行器写回的真实结果样例（不带测量值，够本文件的断言用）。"""
    return ExecuteResult(exit_code=exit_code, stdout=stdout, stderr="", dataset_dir="")


class CancelStoreTestBase(StoreTestBase):
    """取消语义测试的公共基类：每个用例前两张表已清空，self.store 已注入。

    second_store 用来替代改造前的「重新打开 state.json」：同一数据库上另开一个
    存储包实例，验证状态对重启后的实例同样可见。
    """

    def queued_task(self, request=None) -> Task:
        """登记一条排队中的任务，返回登记结论里的任务对象（任务号为随机 UUID）。"""
        task = Task(
            task_id=new_uuid(),
            status=TaskStatus.QUEUED,
            request=request if request is not None else anonymous_request(),
        )
        decision = self.store.create_with_admission(task)
        self.assertFalse(decision.existing)
        self.assertIsNotNone(decision.task)
        return decision.task

    def begin(self, task_id: str):
        """排队 -> 运行中的独占开始；返回 ExclusiveBegin。"""
        return self.store.begin_execution_exclusive(task_id)

    def second_store(self, instance_id: str) -> DurableTaskStore:
        """另开一个存储包实例（用例结束时自动关闭）。"""
        reloaded = DurableTaskStore(DSN, instance_id=instance_id)
        self.addCleanup(reloaded.close)
        return reloaded


class CancelByTaskIdTests(CancelStoreTestBase):
    def test_cancel_queued_task_terminalizes_with_honest_result(self) -> None:
        # 契约：排队中的任务被取消后立即落成 CANCELED 终态，结果是一份诚实的
        # 合成取消结果（什么都没跑过）。改造前还断言 cancellation_evidence，
        # 该字段已删除（预期行为变化 2）。
        task = self.queued_task()

        decision = self.store.cancel_by_task_id("cancel-q1", task.task_id, "USER_REQUEST")

        self.assertEqual(decision.outcome, CancelOutcome.CANCELED.value)
        self.assertEqual(decision.task_id, task.task_id)
        self.assertEqual(decision.status, TaskStatus.CANCELED)
        self.assertFalse(decision.replayed)

        stored = self.store.get(task.task_id)
        self.assertEqual(stored.status, TaskStatus.CANCELED)
        self.assertTrue(stored.cancel_requested)
        self.assertEqual(stored.cancel_reason, "USER_REQUEST")
        self.assertIsNotNone(stored.finished_at)
        self.assertFalse(stored.retryable)

        result = stored.result
        self.assertIsNotNone(result)
        self.assertEqual(result.exit_code, SYNTHETIC_EXIT_CODE)
        self.assertEqual(result.resource_usage.exit_reason, "CANCELED")
        self.assertFalse(result.retryable)
        # 资源档位取自任务自己的请求体（旧式请求缺省 STANDARD）。
        self.assertEqual(result.resource_usage.resource_class, "STANDARD")

        # 持久：重启后的另一个存储包实例读到同样的终态。
        reloaded = self.second_store("inst-reload")
        self.assertEqual(reloaded.get(task.task_id).status, TaskStatus.CANCELED)

    def test_cancel_running_task_records_intent_only(self) -> None:
        # 契约：取消一个运行中的任务只落一条持久的取消意图；任务保持 RUNNING，
        # 不编造任何结果，终态由执行器停掉容器后自己写回。
        task = self.queued_task()
        self.assertFalse(self.begin(task.task_id).busy)

        decision = self.store.cancel_by_task_id("cancel-r1", task.task_id, "RUN_CANCELED")

        self.assertEqual(decision.outcome, CancelOutcome.CANCEL_INTENT_RECORDED.value)
        self.assertEqual(decision.task_id, task.task_id)
        self.assertEqual(decision.status, TaskStatus.RUNNING)

        stored = self.store.get(task.task_id)
        self.assertEqual(stored.status, TaskStatus.RUNNING)
        self.assertTrue(stored.cancel_requested)
        self.assertEqual(stored.cancel_reason, "RUN_CANCELED")
        self.assertIsNone(stored.result)
        self.assertIsNone(stored.finished_at)

        reloaded = self.second_store("inst-reload")
        reloaded_task = reloaded.get(task.task_id)
        self.assertEqual(reloaded_task.status, TaskStatus.RUNNING)
        self.assertTrue(reloaded_task.cancel_requested)

    def test_cancel_terminal_tasks_report_already_terminal(self) -> None:
        # 契约：取消已经是终态的任务回答 ALREADY_TERMINAL，status 原样回显当前状态，
        # 记录本身不变（手工写终态的两条不会被补上合成取消结果）。
        succeeded = self.queued_task()
        self.begin(succeeded.task_id)
        self.store.complete_execution(
            succeeded.task_id,
            CompletionCandidate(status=TaskStatus.SUCCEEDED, result=ok_result("done")),
        )
        failed = self.queued_task()
        self.begin(failed.task_id)
        self.store.complete_execution(
            failed.task_id,
            CompletionCandidate(
                status=TaskStatus.FAILED, result=ok_result("bad", exit_code=1), error="boom"
            ),
        )
        canceled = self.queued_task()
        self.store.cancel_by_task_id("cancel-term-c", canceled.task_id, "USER_REQUEST")

        cases = [
            ("cancel-term-s", succeeded.task_id, TaskStatus.SUCCEEDED),
            ("cancel-term-f", failed.task_id, TaskStatus.FAILED),
            ("cancel-term-c", canceled.task_id, TaskStatus.CANCELED),
        ]
        for cancel_id, task_id, expected_status in cases:
            with self.subTest(task_id=task_id):
                decision = self.store.cancel_by_task_id(cancel_id, task_id, "late")
                self.assertEqual(decision.outcome, CancelOutcome.ALREADY_TERMINAL.value)
                self.assertEqual(decision.task_id, task_id)
                self.assertEqual(decision.status, expected_status)

        stored_succeeded = self.store.get(succeeded.task_id)
        self.assertEqual(stored_succeeded.result.exit_code, 0)
        self.assertIsNone(stored_succeeded.error)
        stored_failed = self.store.get(failed.task_id)
        self.assertEqual(stored_failed.result.exit_code, 1)
        self.assertEqual(stored_failed.error, "boom")

    def test_cancel_unknown_task_reports_not_found(self) -> None:
        # 契约：不存在的任务号是业务上的 NOT_FOUND（task_id 为 None，不建任何记录）。
        # 取消请求号不再落库（预期行为变化 1）：重复提交不再有 replayed 标记，
        # 仍然稳定地回答 NOT_FOUND；内存字典与取消绑定表的内部断言改成查表行数。
        ghost = new_uuid()
        decision = self.store.cancel_by_task_id("cancel-nf", ghost, "USER_REQUEST")

        self.assertEqual(decision.outcome, CancelOutcome.NOT_FOUND.value)
        self.assertIsNone(decision.task_id)
        self.assertIsNone(decision.status)
        self.assertFalse(decision.replayed)
        self.assertEqual(self.fetchone("SELECT count(*) FROM alphafrog_sandbox_task")[0], 0)

        replay = self.store.cancel_by_task_id("cancel-nf", ghost, "USER_REQUEST")
        self.assertEqual(replay.outcome, CancelOutcome.NOT_FOUND.value)
        self.assertIsNone(replay.task_id)
        self.assertIsNone(replay.status)
        self.assertFalse(replay.replayed)


class CancelReplayTests(CancelStoreTestBase):
    """改造前的 CancelBindingDurabilityTests：绑定与重放分级随取消请求号一起取消，
    保留「同一取消请求重复提交」的可观察行为（预期行为变化 1）。"""

    def test_repeat_cancel_returns_current_record(self) -> None:
        # 契约：同一个取消请求号重复提交时返回任务当前记录。排队取消第一次
        # CANCELED、之后 ALREADY_TERMINAL；运行中取消第一次只记意图，执行器写回
        # 已取消终态后，重复提交回显的就是已取消的当前记录。
        queued = self.queued_task()
        first = self.store.cancel_by_task_id("cancel-rep", queued.task_id, "USER_REQUEST")
        self.assertEqual(first.outcome, CancelOutcome.CANCELED.value)
        self.assertFalse(first.replayed)

        again = self.store.cancel_by_task_id("cancel-rep", queued.task_id, "USER_REQUEST")
        self.assertEqual(again.outcome, CancelOutcome.ALREADY_TERMINAL.value)
        self.assertEqual(again.task_id, queued.task_id)
        self.assertEqual(again.status, TaskStatus.CANCELED)
        # 取消请求号不落库：重复提交不会被打上重放标记。
        self.assertFalse(again.replayed)

        running = self.queued_task()
        self.assertFalse(self.begin(running.task_id).busy)
        intent = self.store.cancel_by_task_id("cancel-rep2", running.task_id, "USER_REQUEST")
        self.assertEqual(intent.outcome, CancelOutcome.CANCEL_INTENT_RECORDED.value)
        self.assertEqual(intent.status, TaskStatus.RUNNING)

        # 执行器停掉容器后直接写已取消终态（终态由执行器判定，预期行为变化 2）。
        self.store.complete_execution(
            running.task_id,
            CompletionCandidate(
                status=TaskStatus.CANCELED, result=build_canceled_result(running.request)
            ),
        )
        replay = self.store.cancel_by_task_id("cancel-rep2", running.task_id, "USER_REQUEST")
        self.assertEqual(replay.outcome, CancelOutcome.ALREADY_TERMINAL.value)
        self.assertEqual(replay.task_id, running.task_id)
        self.assertEqual(replay.status, TaskStatus.CANCELED)


class CancelByOperationTests(CancelStoreTestBase):
    def test_unknown_operation_creates_pre_create_tombstone(self) -> None:
        # 契约：取消一个还没登记的操作号会登记一条持久的「已取消」任务（墓碑）：
        # 没有请求体、没有 started_at、有诚实的合成取消结果、取消登记齐全；
        # 操作号到任务号的索引在数据库里可查。
        decision = self.store.cancel_by_operation(
            "cancel-pre1", "run-9:call-9:1", FINGERPRINT_A, "RUN_CANCELED"
        )

        self.assertEqual(decision.outcome, CancelOutcome.CANCELED.value)
        self.assertEqual(decision.status, TaskStatus.CANCELED)
        task_id = decision.task_id
        self.assertIsNotNone(task_id)

        tombstone = self.store.get(task_id)
        self.assertIsNotNone(tombstone)
        self.assertEqual(tombstone.status, TaskStatus.CANCELED)
        self.assertIsNone(tombstone.request)
        self.assertIsNone(tombstone.started_at)
        self.assertIsNotNone(tombstone.created_at)
        self.assertIsNotNone(tombstone.finished_at)
        self.assertTrue(tombstone.cancel_requested)
        self.assertEqual(tombstone.cancel_reason, "RUN_CANCELED")
        self.assertFalse(tombstone.retryable)

        result = tombstone.result
        self.assertIsNotNone(result)
        self.assertEqual(result.exit_code, SYNTHETIC_EXIT_CODE)
        self.assertEqual(result.stdout, "")
        self.assertEqual(result.stderr, "")
        self.assertEqual(result.resource_usage.exit_reason, "CANCELED")
        self.assertEqual(result.resource_usage.resource_class, "UNKNOWN")
        self.assertFalse(result.retryable)

        # 改造前查内存字典 store.operations；现在查数据库里的操作号索引。
        self.assertEqual(self.store.get_by_operation_id("run-9:call-9:1").task_id, task_id)
        stored_fingerprint = self.fetchone(
            "SELECT request_fingerprint FROM alphafrog_sandbox_task WHERE operation_id = %s",
            ("run-9:call-9:1",),
        )[0]
        self.assertEqual(stored_fingerprint, FINGERPRINT_A)

        # 重启后的实例同样能看到墓碑（改造前靠重开 state.json 验证）。
        reloaded = self.second_store("inst-reload")
        reloaded_tombstone = reloaded.get(task_id)
        self.assertEqual(reloaded_tombstone.status, TaskStatus.CANCELED)
        self.assertIsNone(reloaded_tombstone.request)

    def test_known_queued_task_canceled_via_operation(self) -> None:
        # 契约：对已登记的排队任务按操作号取消，语义与按任务号取消一致；
        # 指纹不对是冲突（409），任务保持原样。
        task = self.queued_task(identified_request(operation_id="run-3:call-3:1"))

        with self.assertRaises(OperationConflictError):
            self.store.cancel_by_operation("cancel-op0", "run-3:call-3:1", FINGERPRINT_B, "r")
        self.assertEqual(self.store.get(task.task_id).status, TaskStatus.QUEUED)

        decision = self.store.cancel_by_operation(
            "cancel-op1", "run-3:call-3:1", FINGERPRINT_A, "USER_REQUEST"
        )
        self.assertEqual(decision.outcome, CancelOutcome.CANCELED.value)
        self.assertEqual(decision.task_id, task.task_id)
        self.assertEqual(decision.status, TaskStatus.CANCELED)

        stored = self.store.get(task.task_id)
        self.assertEqual(stored.status, TaskStatus.CANCELED)
        self.assertFalse(stored.retryable)
        self.assertEqual(stored.result.exit_code, SYNTHETIC_EXIT_CODE)
        self.assertEqual(stored.result.resource_usage.exit_reason, "CANCELED")
        self.assertEqual(stored.cancel_reason, "USER_REQUEST")
        self.assertTrue(stored.cancel_requested)
        self.assertIsNotNone(stored.finished_at)

    def test_malformed_identity_rejected_before_any_state_change(self) -> None:
        # 契约：操作号或指纹不合格式时在动任何状态之前就抛 ValueError——
        # 没有任务、没有索引记录、没有任何落库。改造前还断言没有状态文件，
        # 改后改成查表行数。
        with self.assertRaises(ValueError):
            self.store.cancel_by_operation("cancel-bad1", "nocolons", FINGERPRINT_A, "r")
        with self.assertRaises(ValueError):
            self.store.cancel_by_operation(
                "cancel-bad2", "run-1:call-1:1", "not-a-sha256", "r"
            )

        self.assertEqual(self.fetchone("SELECT count(*) FROM alphafrog_sandbox_task")[0], 0)


class PreCreateTombstoneTests(CancelStoreTestBase):
    """改造前的 TombstoneAdoptionTests：改造后不再有「补写冻结字段」的采纳步骤，
    保留墓碑对迟到创建/查询的回答行为（预期行为变化 3）。"""

    def test_late_create_returns_tombstone_without_backfill(self) -> None:
        # 契约（预期行为变化 3）：取消比创建先到时，迟到的创建按已有任务回答，
        # 拿到的是墓碑本身——任务号、CANCELED 状态与取消登记保持不变；
        # 改造前会把请求体、指纹、请求摘要、输出上限和镜像引用补写进这条记录，
        # 改后一概不补（对外接口的回答相同）。
        operation_id = "run-4:call-4:1"
        pre = self.store.cancel_by_operation(
            "cancel-adopt", operation_id, FINGERPRINT_A, "RUN_CANCELED"
        )
        tombstone_id = pre.task_id

        late = Task(
            task_id=new_uuid(),
            status=TaskStatus.QUEUED,
            request=identified_request(operation_id=operation_id),
        )
        late.effective_output_limits = sample_limits()
        late.runtime_image_ref = IMAGE_REF
        decision = self.store.create_with_admission(late)

        self.assertIsNotNone(decision)
        self.assertTrue(decision.existing)
        self.assertEqual(decision.task.task_id, tombstone_id)
        self.assertEqual(decision.task.status, TaskStatus.CANCELED)

        stored = self.store.get(tombstone_id)
        self.assertIsNone(stored.request)
        self.assertIsNone(stored.effective_output_limits)
        self.assertIsNone(stored.runtime_image_ref)
        self.assertIsNone(stored.payload_digest)
        self.assertEqual(stored.cancel_reason, "RUN_CANCELED")

        # 登记前的只读查重同样原样返回墓碑。
        consult = self.store.find_existing(identified_request(operation_id=operation_id))
        self.assertIsNotNone(consult)
        self.assertTrue(consult.existing)
        self.assertEqual(consult.task.task_id, tombstone_id)
        self.assertIsNone(consult.task.request)

        # 持久：重启后的实例读到的仍然是没有请求体的已取消任务。
        reloaded = self.second_store("inst-reload")
        reloaded_task = reloaded.get_by_operation_id(operation_id)
        self.assertEqual(reloaded_task.task_id, tombstone_id)
        self.assertEqual(reloaded_task.status, TaskStatus.CANCELED)
        self.assertIsNone(reloaded_task.request)
        self.assertIsNone(reloaded_task.effective_output_limits)
        self.assertIsNone(reloaded_task.runtime_image_ref)

    def test_different_fingerprint_on_tombstone_conflicts(self) -> None:
        # 契约：查重时指纹与墓碑登记的不一致是 409 冲突，且不改动墓碑本身。
        pre = self.store.cancel_by_operation("cancel-conf", "run-5:call-5:1", FINGERPRINT_A, "r")
        conflicting = identified_request(
            operation_id="run-5:call-5:1", fingerprint=FINGERPRINT_B
        )

        with self.assertRaises(OperationConflictError):
            self.store.find_existing(conflicting)

        tombstone = self.store.get(pre.task_id)
        self.assertIsNone(tombstone.request)
        self.assertIsNone(tombstone.payload_digest)

    def test_existing_normal_task_returned_without_mutation(self) -> None:
        # 契约：对已登记的普通任务，查重返回已有任务且不改任何字段；
        # 操作号未知或请求不带操作号时返回 None（创建流程继续）。
        request = identified_request(operation_id="run-6:call-6:1")
        task = self.queued_task(request)

        consult = self.store.find_existing(request)
        self.assertIsNotNone(consult)
        self.assertTrue(consult.existing)
        self.assertEqual(consult.task.task_id, task.task_id)

        # 不是墓碑：查重也不会补冻结字段；请求摘要是按请求体重算的。
        stored = self.store.get(task.task_id)
        self.assertIsNone(stored.effective_output_limits)
        self.assertIsNone(stored.runtime_image_ref)
        self.assertEqual(stored.payload_digest, request_payload_digest(request))

        self.assertIsNone(
            self.store.find_existing(identified_request(operation_id="run-x:call-x:1"))
        )
        self.assertIsNone(self.store.find_existing(anonymous_request()))


class ExecutionTransitionTests(CancelStoreTestBase):
    def test_begin_execution_refuses_canceled_task(self) -> None:
        # 契约：开始是「排队 -> 运行中」的原子闸门；任务已被取消（或任务号未知）
        # 时拒绝开始（task 为 None 且不占工作区），调用方不要再碰它。
        task = self.queued_task()
        self.store.cancel_by_task_id("cancel-be", task.task_id, "USER_REQUEST")

        refused = self.begin(task.task_id)
        self.assertIsNone(refused.task)
        self.assertFalse(refused.busy)
        self.assertEqual(self.store.get(task.task_id).status, TaskStatus.CANCELED)

        self.assertIsNone(self.begin(new_uuid()).task)

        live = self.queued_task()
        begun = self.begin(live.task_id)
        self.assertIsNotNone(begun.task)
        self.assertEqual(begun.task.status, TaskStatus.RUNNING)
        self.assertIsNotNone(begun.task.started_at)

    def test_executor_canceled_completion_keeps_observations(self) -> None:
        # 契约（预期行为变化 2 与 4）：改造前由存储包按 cancellation_evidence 分级
        # 改写终态；改后终态由执行器直接判定、存储包原样落库——观察到取消标记停掉
        # 容器时保留真实输出（退出码、部分输出），分类为已取消、不可重试、退出原因
        # 改写为 CANCELED。写回终态即正常释放工作区（改造前标脏）。
        ws = self.new_workspace("run-mo").workspace_id
        task = self.queued_task(ws_request("run-mo", ws))
        self.assertFalse(self.begin(task.task_id).busy)
        intent = self.store.cancel_by_task_id("cancel-mo", task.task_id, "USER_REQUEST")
        self.assertEqual(intent.outcome, CancelOutcome.CANCEL_INTENT_RECORDED.value)

        observed = ExecuteResult(
            exit_code=137,
            stdout="partial",
            stderr="err",
            dataset_dir="",
            resource_usage=SandboxResourceUsage(
                resource_class="STANDARD", exit_reason="CANCELED", cpu_millis=12
            ),
            retryable=False,
        )
        returned = self.store.complete_execution(
            task.task_id,
            CompletionCandidate(status=TaskStatus.CANCELED, result=observed),
        )

        self.assertEqual(returned.status, TaskStatus.CANCELED)
        # 观察值保留，分类由执行器给定。
        self.assertEqual(returned.result.exit_code, 137)
        self.assertEqual(returned.result.stdout, "partial")
        self.assertFalse(returned.result.retryable)
        self.assertEqual(returned.result.resource_usage.exit_reason, "CANCELED")
        self.assertEqual(returned.resource_usage.exit_reason, "CANCELED")
        self.assertFalse(returned.retryable)
        self.assertIsNone(returned.error)
        self.assertIsNotNone(returned.finished_at)

        work = self.store.get_workspace(ws)
        self.assertEqual(work.status, WorkspaceStatus.ACTIVE)
        self.assertIsNone(work.holder_task_id)

    def test_canceled_before_start_writes_synthetic_result(self) -> None:
        # 契约：执行器在开工前就被取消（改造前的 CANCELED_BEFORE_START 分支）时，
        # 由执行器构造合成取消结果并写已取消终态；存储包原样落库。
        task = self.queued_task()
        self.assertFalse(self.begin(task.task_id).busy)
        self.store.cancel_by_task_id("cancel-cbs", task.task_id, "USER_REQUEST")

        returned = self.store.complete_execution(
            task.task_id,
            CompletionCandidate(
                status=TaskStatus.CANCELED, result=build_canceled_result(task.request)
            ),
        )

        self.assertEqual(returned.status, TaskStatus.CANCELED)
        self.assertEqual(returned.result.exit_code, SYNTHETIC_EXIT_CODE)
        self.assertEqual(returned.result.resource_usage.exit_reason, "CANCELED")
        self.assertEqual(returned.result.resource_usage.resource_class, "STANDARD")
        self.assertFalse(returned.result.retryable)
        self.assertFalse(returned.retryable)
        self.assertIsNotNone(returned.finished_at)

    def test_intent_recorded_but_genuine_result_stands(self) -> None:
        # 契约（codex c6c49248 的对等断言）：运行中的任务带着取消意图但脚本赶在
        # 停止生效前正常跑完时，真实结果照常生效——只有意图绝不编造取消终态
        # （改造前的 evidence 无意图分支；改后分类整体移到执行器侧）。
        task = self.queued_task()
        self.assertFalse(self.begin(task.task_id).busy)
        intent = self.store.cancel_by_task_id("cancel-genuine", task.task_id, "USER_REQUEST")
        self.assertEqual(intent.outcome, CancelOutcome.CANCEL_INTENT_RECORDED.value)

        returned = self.store.complete_execution(
            task.task_id,
            CompletionCandidate(status=TaskStatus.SUCCEEDED, result=ok_result()),
        )

        self.assertEqual(returned.status, TaskStatus.SUCCEEDED)
        self.assertEqual(returned.result.exit_code, 0)
        self.assertEqual(returned.result.stdout, "ok")

    def test_terminal_task_ignores_late_completion(self) -> None:
        # 契约：已经终态的任务原样返回当前记录，迟到的写回改变不了任何东西。
        # 改造前的用例直接对一个排队任务写终态（旧实现允许）；改后写回只作用于
        # 本实例持有的运行中任务，所以补一条「排队任务的写回被丢弃」。
        task = self.queued_task()
        self.assertFalse(self.begin(task.task_id).busy)
        finished = self.store.complete_execution(
            task.task_id,
            CompletionCandidate(status=TaskStatus.SUCCEEDED, result=ok_result()),
        )
        self.assertEqual(finished.status, TaskStatus.SUCCEEDED)

        late = ExecuteResult(exit_code=1, stdout="late", stderr="", dataset_dir="")
        returned = self.store.complete_execution(
            task.task_id,
            CompletionCandidate(status=TaskStatus.FAILED, result=late, error="late failure"),
        )

        self.assertEqual(returned.status, TaskStatus.SUCCEEDED)
        self.assertEqual(returned.result.exit_code, 0)
        self.assertIsNone(returned.error)

        fresh = self.queued_task()
        dropped = self.store.complete_execution(
            fresh.task_id,
            CompletionCandidate(status=TaskStatus.FAILED, result=late, error="too early"),
        )
        self.assertEqual(dropped.status, TaskStatus.QUEUED)
        self.assertIsNone(dropped.result)
        self.assertIsNone(dropped.error)

    def test_invalid_completion_status_or_unknown_task_rejected(self) -> None:
        # 契约：写回的终态必须是 SUCCEEDED / FAILED / CANCELED，否则 ValueError
        # （状态校验在查任务之前，所以对不存在的任务号也先抛 ValueError）；
        # 任务号不存在时是 KeyError。CANCELED 现在是执行器的合法终态（预期行为
        # 变化 2），不再在拒绝名单里；改造前的 evidence 参数校验随字段一起删除。
        result = ExecuteResult(exit_code=0, stdout="", stderr="", dataset_dir="")
        ghost = new_uuid()
        for bad_status in (TaskStatus.QUEUED, TaskStatus.RUNNING):
            with self.subTest(status=bad_status):
                with self.assertRaises(ValueError):
                    self.store.complete_execution(
                        ghost, CompletionCandidate(status=bad_status, result=result)
                    )

        with self.assertRaises(KeyError):
            self.store.complete_execution(
                ghost, CompletionCandidate(status=TaskStatus.FAILED, result=result)
            )


class RecoveryTests(CancelStoreTestBase):
    def test_running_tasks_are_failed_by_expire_leases_and_queued_tasks_survive(self) -> None:
        # 契约（预期行为变化 5）：改造前 recover_after_restart 在启动时把排队任务
        # 重新入队、把失联的运行中任务记失败（诚实重启结果：退出原因未知、不作
        # 可重试判断）；改后排队任务由 list_queued_tasks 取回，失联（租约到期）的
        # 运行中任务由 expire_leases 记失败。带取消意图的运行中任务同样记失败：
        # 停止从来没有被观察到（服务死了），强写已取消是编造证据；持久的取消意图
        # 与原因在失败后仍然保留。
        ws = self.new_workspace("run-recover").workspace_id
        running = self.queued_task(ws_request("run-recover", ws))
        # 带取消意图的任务不带工作区：一个工作区同时只能被一个任务占住开始，
        # 两个运行中任务若共用工作区，第二个只会留在排队（busy）。
        intent = self.queued_task(ws_request(None, None, call="c2"))
        queued = self.queued_task(ws_request(None, None, call="q1"))
        self.assertFalse(self.begin(running.task_id).busy)
        self.assertFalse(self.begin(intent.task_id).busy)
        decision = self.store.cancel_by_task_id("cancel-recover", intent.task_id, "USER_REQUEST")
        self.assertEqual(decision.outcome, CancelOutcome.CANCEL_INTENT_RECORDED.value)

        # 重启后的实例：只有排队任务在重新入队名单里。
        restored = self.second_store("inst-restored")
        self.assertEqual([t.task_id for t in restored.list_queued_tasks()], [queued.task_id])

        # 模拟持有实例失联：租约到期后被清理扫描记失败。
        self.sql(
            "UPDATE alphafrog_sandbox_task SET lease_expires_at = now() - interval '1 second' "
            "WHERE status = 'RUNNING'"
        )
        self.assertEqual(restored.expire_leases(), (2, 1, 0))

        for task_id in (running.task_id, intent.task_id):
            with self.subTest(task_id=task_id):
                failed = restored.get(task_id)
                self.assertEqual(failed.status, TaskStatus.FAILED)
                self.assertEqual(failed.error, "OWNER_LOST")
                self.assertTrue(failed.retryable)
                self.assertEqual(failed.result.exit_code, SYNTHETIC_EXIT_CODE)
                self.assertEqual(failed.result.resource_usage.exit_reason, "UNKNOWN")
                self.assertIsNone(failed.result.retryable)
                self.assertIsNotNone(failed.finished_at)

        lost = restored.get(intent.task_id)
        self.assertTrue(lost.cancel_requested)
        self.assertEqual(lost.cancel_reason, "USER_REQUEST")
        self.assertEqual(restored.get(queued.task_id).status, TaskStatus.QUEUED)

        # 再开一个实例核对：失败结果对重启后的读者同样可见。
        reloaded = self.second_store("inst-reload")
        self.assertEqual(reloaded.get(running.task_id).status, TaskStatus.FAILED)
        self.assertEqual(reloaded.get(intent.task_id).status, TaskStatus.FAILED)
        self.assertTrue(reloaded.get(intent.task_id).cancel_requested)
        self.assertEqual(reloaded.get(queued.task_id).status, TaskStatus.QUEUED)


class AdmissionRollbackTests(CancelStoreTestBase):
    def test_queue_full_admission_rolls_back_durably(self) -> None:
        # 契约（codex 4334bc9d 约束 1）：admission 抛异常（队列满）时，刚写的记录
        # 在同一个事务里回滚——被拒绝的登记不留任何持久痕迹。改造前还要靠重读
        # state.json 验证；现在直接查表并另开实例核对。
        task = Task(task_id=new_uuid(), status=TaskStatus.QUEUED, request=identified_request())

        def admit() -> None:
            raise asyncio.QueueFull()

        with self.assertRaises(asyncio.QueueFull):
            self.store.create_with_admission(task, admission=admit)

        self.assertIsNone(self.store.get(task.task_id))
        self.assertEqual(self.fetchone("SELECT count(*) FROM alphafrog_sandbox_task")[0], 0)
        reloaded = self.second_store("inst-reload")
        self.assertIsNone(reloaded.get(task.task_id))
        self.assertIsNone(reloaded.get_by_operation_id(OPERATION_ID))

    def test_concurrent_same_operation_creates_admit_once(self) -> None:
        # 契约（codex 4334bc9d 约束 1）：查重、插入和 admission 共享同一个临界区
        # （数据库里的排队名额咨询锁）——8 个线程同时登记同一个操作号，恰好一个
        # 被准入，全部解析到同一条任务。
        thread_count = 8
        barrier = threading.Barrier(thread_count)
        decisions: list = []
        admissions: list = []
        errors: list = []
        collected_lock = threading.Lock()

        def worker(index: int) -> None:
            try:
                task = Task(
                    task_id=new_uuid(),
                    status=TaskStatus.QUEUED,
                    request=identified_request(),
                )

                def admit() -> None:
                    with collected_lock:
                        admissions.append(task.task_id)

                barrier.wait(timeout=10)
                decision = self.store.create_with_admission(task, admission=admit)
                with collected_lock:
                    decisions.append(decision)
            except Exception as exc:  # noqa: BLE001 - 线程里的任何失败都汇总给主线程
                with collected_lock:
                    errors.append(exc)

        threads = [
            threading.Thread(target=worker, args=(i,)) for i in range(thread_count)
        ]
        for thread in threads:
            thread.start()
        for thread in threads:
            thread.join(timeout=30)
        for thread in threads:
            self.assertFalse(thread.is_alive())

        self.assertEqual(errors, [])
        self.assertEqual(len(decisions), thread_count)
        fresh = [d for d in decisions if not d.existing]
        replayed = [d for d in decisions if d.existing]
        self.assertEqual(len(fresh), 1)
        self.assertEqual(len(replayed), thread_count - 1)
        winner_id = fresh[0].task.task_id
        for decision in replayed:
            self.assertEqual(decision.task.task_id, winner_id)
        self.assertEqual(len(admissions), 1)
        self.assertEqual(
            self.fetchone(
                "SELECT count(*) FROM alphafrog_sandbox_task WHERE operation_id = %s",
                (OPERATION_ID,),
            )[0],
            1,
        )
        self.assertEqual(self.store.get_by_operation_id(OPERATION_ID).task_id, winner_id)

        reloaded = self.second_store("inst-reload")
        self.assertEqual(reloaded.get_by_operation_id(OPERATION_ID).task_id, winner_id)


class SyntheticResultShapeTests(unittest.TestCase):
    def test_build_canceled_result_shape(self) -> None:
        # 契约：唯一的诚实取消结果——合成退出码 -1、空输出流、退出原因 CANCELED、
        # 不可重试、什么都没量过（attribution_complete False，12 个测量字段全部
        # 列进 missing_fields）。构造函数随存储包搬进了 app/store/contracts.py，
        # 形状与改造前一致。
        result = build_canceled_result(None)
        self.assertEqual(SYNTHETIC_EXIT_CODE, -1)
        self.assertEqual(result.exit_code, SYNTHETIC_EXIT_CODE)
        self.assertEqual(result.stdout, "")
        self.assertEqual(result.stderr, "")
        self.assertEqual(result.dataset_dir, "")
        self.assertFalse(result.retryable)
        usage = result.resource_usage
        self.assertEqual(usage.exit_reason, "CANCELED")
        self.assertFalse(usage.attribution_complete)
        self.assertEqual(usage.resource_class, "UNKNOWN")
        self.assertEqual(usage.missing_fields, list(_MISSING_MEASUREMENT_FIELDS))
        self.assertEqual(len(usage.missing_fields), 12)

        with_request = build_canceled_result(identified_request())
        self.assertEqual(with_request.exit_code, SYNTHETIC_EXIT_CODE)
        self.assertEqual(with_request.resource_usage.resource_class, "STANDARD")
        self.assertFalse(with_request.retryable)


if __name__ == "__main__":
    unittest.main()
