"""存储包（PostgreSQL）任务侧行为对等测试：对应《需求具体怎么做》里存储包的对等清单。

需要本机或测试环境提供一个 PostgreSQL，并把连接串放在环境变量 AF_SANDBOX_STORE_TEST_DSN；
没有设置时整个模块跳过。表结构由 033 号迁移脚本建出（幂等），每个用例前清空两张表。
"""
from __future__ import annotations

import hashlib
import json
import os
import threading
import unittest
from unittest import mock
import uuid
from pathlib import Path
from typing import Callable, List, Optional

import psycopg

from app.models import (
    AcquireWorkspaceRequest,
    EffectiveOutputLimits,
    ExecuteRequest,
    ExecuteResult,
    SandboxResourceUsage,
    Task,
    TaskStatus,
    WorkspaceStatus,
)
from app.store import tasks as app_store_tasks
from app.store import (
    AdmissionExhaustedError,
    CompletionCandidate,
    DurableTaskStore,
    OperationConflictError,
    build_canceled_result,
    build_queue_timeout_result,
    request_payload_digest,
)

_DSN = os.environ.get("AF_SANDBOX_STORE_TEST_DSN", "")
# 迁移脚本在仓库根目录的 migrate/ 下，不在本服务目录里
_MIGRATION = Path(__file__).resolve().parents[2] / "migrate" / "migrations" / "upgrades" / "v1.5" / "033_sandbox_task_and_workspace.sql"
FINGERPRINT_A = "sha256:" + "a" * 64
FINGERPRINT_B = "sha256:" + "b" * 64
IMAGE_REF = "registry.local/alphafrog/runtime@sha256:" + "f" * 64


def ws_request(run_id: str, workspace_id: Optional[str], call: str = "call-1",
               fingerprint: str = FINGERPRINT_A, code: str = "print(1)",
               with_operation_id: bool = True) -> ExecuteRequest:
    """构造执行请求（15 字段形态）：带工作区的三个身份字段；
    with_operation_id 为 False 时模拟不带幂等键的请求。"""
    return ExecuteRequest(
        code=code,
        operation_id=f"{run_id}:{call}:1" if with_operation_id else None,
        request_fingerprint=fingerprint if with_operation_id else None,
        resource_class="STANDARD",
        memory_limit_bytes=512 * 1024 * 1024,
        timeout_seconds=60.0,
        run_id=run_id,
        workspace_id=workspace_id,
        workspace_generation="1" if workspace_id is not None else None,
    )


def plain_request(call: str = "call-1", fingerprint: str = FINGERPRINT_A) -> ExecuteRequest:
    """不带工作区的请求：run_id、workspace_id、workspace_generation 三者必须同时缺省；dataset_ids 可有可无，这里带一个。"""
    return ExecuteRequest(
        dataset_ids=["ds"],
        code="print(1)",
        operation_id=f"cap:{call}:1",
        request_fingerprint=fingerprint,
        resource_class="STANDARD",
        memory_limit_bytes=512 * 1024 * 1024,
        timeout_seconds=60.0,
    )


def new_task(request: Optional[ExecuteRequest], task_id: Optional[str] = None) -> Task:
    return Task(task_id=task_id or str(uuid.uuid4()), status=TaskStatus.QUEUED, request=request)


def ok_result(stdout: str = "ok") -> ExecuteResult:
    return ExecuteResult(
        exit_code=0, stdout=stdout, stderr="", dataset_dir="/data/out",
        resource_usage=SandboxResourceUsage(resource_class="STANDARD", exit_reason="SUCCEEDED"),
        retryable=False,
    )


def script_error_result() -> ExecuteResult:
    return ExecuteResult(
        exit_code=1, stdout="", stderr="boom", dataset_dir="/data/out",
        resource_usage=SandboxResourceUsage(resource_class="STANDARD", exit_reason="NON_ZERO_EXIT"),
        retryable=False,
    )


def _needs_db() -> None:
    if not _DSN:
        raise unittest.SkipTest("AF_SANDBOX_STORE_TEST_DSN 未设置：跳过需要 PostgreSQL 的存储包测试")


class _StoreTestBase(unittest.TestCase):
    """每个用例一个新的存储包实例（同一个实例身份 inst-1），表在用例前清空。"""

    INSTANCE = "inst-1"

    @classmethod
    def setUpClass(cls) -> None:
        _needs_db()
        with psycopg.connect(_DSN, autocommit=True) as conn:
            conn.execute(_MIGRATION.read_text(encoding="utf-8"))

    def setUp(self) -> None:
        self.admin = psycopg.connect(_DSN, autocommit=True)
        self.admin.execute("TRUNCATE alphafrog_sandbox_task, alphafrog_sandbox_workspace")
        self.store = DurableTaskStore(_DSN, instance_id=self.INSTANCE)
        self.addCleanup(self.admin.close)
        self.addCleanup(self.store.close)

    def sql(self, statement: str, params=()) -> None:
        self.admin.execute(statement, params)

    def new_run(self, run_id: str) -> str:
        response = self.store.acquire_workspace(AcquireWorkspaceRequest(run_id=run_id))
        self.assertIsNone(response.workspace_result)
        assert response.workspace is not None
        return response.workspace.workspace_id

    def add_task(self, run_id: Optional[str], workspace_id: Optional[str], call: str = "call-1",
                 fingerprint: str = FINGERPRINT_A, with_operation_id: bool = True,
                 store: Optional[DurableTaskStore] = None) -> Task:
        task = new_task(ws_request(run_id, workspace_id, call, fingerprint, with_operation_id=with_operation_id)
                        if run_id is not None else None)
        decision = (store or self.store).create_with_admission(task)
        self.assertFalse(decision.existing)
        self.assertIsNone(decision.workspace_result)
        self.assertIsNotNone(decision.task)
        return decision.task

    def begin(self, task_id: str, store: Optional[DurableTaskStore] = None):
        return (store or self.store).begin_execution_exclusive(task_id)

    def complete(self, task_id: str, result: ExecuteResult, status: TaskStatus = TaskStatus.SUCCEEDED,
                 error: Optional[str] = None, store: Optional[DurableTaskStore] = None) -> Task:
        return (store or self.store).complete_execution(
            task_id, CompletionCandidate(status=status, result=result, error=error)
        )

    def expire_now(self, task_id: str) -> None:
        """把任务的租约到期时间改到过去，模拟持有实例 90 秒没有续租。"""
        self.sql("UPDATE alphafrog_sandbox_task SET lease_expires_at = now() - interval '1 second' WHERE task_id = %s", (task_id,))

    def age_created(self, task_id: str, seconds: int = 31) -> None:
        self.sql("UPDATE alphafrog_sandbox_task SET created_at = now() - make_interval(secs => %s) WHERE task_id = %s", (seconds, task_id))

    def ws(self, workspace_id: str):
        return self.store.get_workspace(workspace_id)


class CreateTests(_StoreTestBase):
    def test_create_replay_and_fingerprint_conflict(self) -> None:
        """规则 1：同号同指纹返回已有任务，不同指纹冲突。"""
        ws = self.new_run("run-c")
        first = self.add_task("run-c", ws)
        again = new_task(ws_request("run-c", ws))
        decision = self.store.create_with_admission(again)
        self.assertTrue(decision.existing)
        self.assertEqual(decision.task.task_id, first.task_id)
        self.assertEqual(decision.task.status, TaskStatus.QUEUED)
        with self.assertRaises(OperationConflictError):
            self.store.create_with_admission(new_task(ws_request("run-c", ws, fingerprint=FINGERPRINT_B)))
        # 同一操作号、同一指纹但请求体不同（这里是代码不同）：同样按冲突处理，不悄悄返回旧任务
        with self.assertRaises(OperationConflictError):
            self.store.create_with_admission(new_task(ws_request("run-c", ws, code="print(2)")))
        with self.assertRaises(OperationConflictError):
            self.store.find_existing(ws_request("run-c", ws, code="print(2)"))
        self.assertEqual(self.store.get_by_operation_id("run-c:call-1:1").task_id, first.task_id)
        self.assertEqual(self.store.find_existing(ws_request("run-c", ws)).task.task_id, first.task_id)
        self.assertIsNone(self.store.find_existing(ws_request("run-c", ws, call="later")))

    def test_pre_deploy_28_key_row_replays_with_new_form_request(self) -> None:
        """部署前落库的 28 键任务行，用 15 键新形态请求重放必须返回原任务（不 409）。

        兼容链路：老行 request JSONB 里有 13 个模型已删除的旧键；读取时经
        ExecuteRequest.model_validate 丢掉多余键，请求摘要在读时按请求体现算
        （request_payload_digest），所以 15 个保留字段的值与新形态一一相同时，
        两边摘要相等 → 幂等重放命中，而不是指纹/载荷冲突。
        """
        new_form = ExecuteRequest(
            dataset_ids=["ds"],
            code="print(1)",
            operation_id="run-old:old1:1",
            request_fingerprint=FINGERPRINT_A,
            resource_class="STANDARD",
            memory_limit_bytes=512 * 1024 * 1024,
            timeout_seconds=60.0,
        )
        legacy_payload = new_form.model_dump()
        # 在 15 键形态上补回 13 个旧键（合理值；timeout_seconds 等保留字段
        # 与之后重放的请求保持一致）。
        legacy_payload.update(
            {
                "dataset_id": "ds",  # 恒等于 dataset_ids[0]
                "files": ["data.csv"],
                "estimated_rows": 100,
                "estimated_bytes": 2048,
                "file_count": 1,
                "capacity_units": 1,
                "timeout_millis": 60_000,
                "runtime_environment_version": "python-runtime-v1",
                "canonical_spec_schema_version": "sandbox_create_v1",
                "code_hash": "sha256:" + hashlib.sha256(b"print(1)").hexdigest(),
                "immutable_dataset_snapshot_digest": "sha256:" + "c" * 64,
                "libraries_digest": "sha256:" + "d" * 64,
                "sandbox_options_digest": "sha256:" + "e" * 64,
            }
        )
        self.assertEqual(len(legacy_payload), 28)
        task_id = str(uuid.uuid4())
        self.sql(
            """
            INSERT INTO alphafrog_sandbox_task
                (task_id, operation_id, status, request, request_fingerprint, created_at)
            VALUES (%s, %s, 'QUEUED', %s, %s, now())
            """,
            (task_id, "run-old:old1:1", json.dumps(legacy_payload), FINGERPRINT_A),
        )

        # 只读的重复提交检查：同操作号 + 同指纹 + 同内容（15 个保留字段一致）
        # 返回已有任务，不是冲突。
        found = self.store.find_existing(new_form)
        self.assertIsNotNone(found)
        self.assertTrue(found.existing)
        self.assertEqual(found.task.task_id, task_id)
        # 摘要在读取时现算：老行经模型丢掉旧键后的载荷摘要与新形态一致。
        self.assertEqual(found.task.payload_digest, request_payload_digest(new_form))

        # 完整登记路径同样按幂等命中回答（不插新行、不占排队名额）。
        replay = self.store.create_with_admission(new_task(new_form))
        self.assertTrue(replay.existing)
        self.assertEqual(replay.task.task_id, task_id)
        self.assertEqual(
            self.admin.execute("SELECT count(*) FROM alphafrog_sandbox_task").fetchone()[0], 1
        )

    def test_legacy_request_without_operation_id_is_always_new(self) -> None:
        """不带幂等键的请求每次都是新任务，不做重复识别。"""
        request = ExecuteRequest(dataset_ids=["ds"], code="print(1)", resource_class="STANDARD",
                                 memory_limit_bytes=1024)
        a = self.store.create_with_admission(new_task(request))
        b = self.store.create_with_admission(new_task(request))
        self.assertFalse(a.existing)
        self.assertFalse(b.existing)
        self.assertNotEqual(a.task.task_id, b.task.task_id)

    def test_invalid_identity_is_a_value_error(self) -> None:
        ws = self.new_run("run-v")
        bad = ws_request("run-v", ws)
        bad.operation_id = "not-an-operation-id"
        with self.assertRaises(ValueError):
            self.store.create_with_admission(new_task(bad))

    def test_workspace_gate_refusals(self) -> None:
        """登记前的工作区准入：不存在、运行号不匹配、已封存、已标脏、已删除都拒绝且不登记。"""
        ws = self.new_run("run-g")
        decision = self.store.create_with_admission(new_task(ws_request("run-g", "00000000-0000-0000-0000-000000000001")))
        self.assertIsNone(decision.task)
        self.assertEqual(decision.workspace_result.value, "WORKSPACE_NOT_FOUND")
        decision = self.store.create_with_admission(new_task(ws_request("run-other", ws)))
        self.assertEqual(decision.workspace_result.value, "WORKSPACE_OWNERSHIP_MISMATCH")
        self.store.seal_workspace("run-g", "seal-1")
        decision = self.store.create_with_admission(new_task(ws_request("run-g", ws)))
        self.assertEqual(decision.workspace_result.value, "WORKSPACE_DELETING")
        self.sql("UPDATE alphafrog_sandbox_workspace SET status = 'DIRTY' WHERE workspace_id = %s", (ws,))
        decision = self.store.create_with_admission(new_task(ws_request("run-g", ws)))
        self.assertEqual(decision.workspace_result.value, "WORKSPACE_DIRTY")
        self.sql("UPDATE alphafrog_sandbox_workspace SET status = 'DELETED' WHERE workspace_id = %s", (ws,))
        decision = self.store.create_with_admission(new_task(ws_request("run-g", ws)))
        self.assertEqual(decision.workspace_result.value, "WORKSPACE_DELETED")
        self.assertIsNone(self.store.get_by_operation_id("run-g:call-1:1"))

    def test_queue_cap_counts_queued_and_ignores_replay(self) -> None:
        """排队中的任务到上限后新登记被拒（503），重复提交不受影响。"""
        capped = DurableTaskStore(_DSN, instance_id="inst-cap", queue_cap=2)
        self.addCleanup(capped.close)
        request = plain_request()
        first = capped.create_with_admission(new_task(request)).task
        second = capped.create_with_admission(new_task(plain_request("c2"))).task
        with self.assertRaises(AdmissionExhaustedError):
            capped.create_with_admission(new_task(plain_request("c3")))
        replay = capped.create_with_admission(new_task(request))
        self.assertTrue(replay.existing)
        self.assertEqual(replay.task.task_id, first.task_id)
        capped.begin_execution_exclusive(second.task_id)
        third = capped.create_with_admission(new_task(plain_request("c3")))
        self.assertFalse(third.existing)

    def test_workspace_gate_answers_unsupported_when_creation_disabled(self) -> None:
        """创建开关关着时，不存在的工作区回答「不支持」（部署不匹配的信号），与改造前一致。"""
        closed = DurableTaskStore(_DSN, instance_id="inst-closed", workspace_creation_enabled=False)
        self.addCleanup(closed.close)
        unknown = "00000000-0000-0000-0000-000000000002"
        self.assertEqual(
            closed.create_with_admission(new_task(ws_request("run-u", unknown))).workspace_result.value,
            "WORKSPACE_UNSUPPORTED",
        )
        self.assertEqual(closed.find_existing(ws_request("run-u", unknown)).workspace_result.value, "WORKSPACE_UNSUPPORTED")
        # 开关开着时同一情况回答「不存在」；已有的工作区不受开关影响
        self.assertEqual(
            self.store.create_with_admission(new_task(ws_request("run-u", unknown))).workspace_result.value,
            "WORKSPACE_NOT_FOUND",
        )
        ws = self.new_run("run-kept")
        created = closed.create_with_admission(new_task(ws_request("run-kept", ws)))
        self.assertFalse(created.existing)

    def test_create_conflicting_with_cancel_tombstone_answers_existing(self) -> None:
        """查重之后、插入之前被「取消比创建先到」抢先登记：插入作废，按已有任务回答，不报数据库错误。"""
        ws = self.new_run("run-cf")
        operation_id = "run-cf:late:1"
        tombstone = self.store.cancel_by_operation("c-1", operation_id, FINGERPRINT_B, "RUN_CANCELED").task_id
        real_lookup = app_store_tasks._lookup_existing
        lookups: List[object] = []

        def lookup_missing_first_time(conn, op, fp, request=None):
            result = real_lookup(conn, op, fp, request)
            if op == operation_id and result is not None and not lookups:
                lookups.append(result)
                return None  # 只把第一次查重伪装成「还没登记」
            return result

        with mock.patch.object(app_store_tasks, "_lookup_existing", side_effect=lookup_missing_first_time):
            # 第一次查重被伪装成「还没登记」，插入撞上唯一约束后改走已有任务分支
            late = self.store.create_with_admission(new_task(ws_request("run-cf", ws, call="late", fingerprint=FINGERPRINT_B)))
            self.assertTrue(late.existing)
            self.assertEqual(late.task.task_id, tombstone)
        with self.assertRaises(OperationConflictError):
            self.store.create_with_admission(new_task(ws_request("run-cf", ws, call="late", fingerprint=FINGERPRINT_A)))
        self.assertEqual(self.admin.execute("SELECT count(*) FROM alphafrog_sandbox_task WHERE operation_id = %s", (operation_id,)).fetchone()[0], 1)

    def test_non_uuid_ids_are_treated_as_missing(self) -> None:
        """任务号、工作区号不是 UUID 时按不存在处理，不向数据库发语句（改造前查不到字典键也是不存在）。"""
        self.assertIsNone(self.store.get("not-a-task"))
        self.assertIsNone(self.store.begin_execution_exclusive("not-a-task").task)
        self.assertEqual(self.store.cancel_by_task_id("c", "not-a-task", "USER_REQUEST").outcome, "NOT_FOUND")
        self.assertIsNone(self.store.get_workspace("not-a-workspace"))
        self.assertEqual(self.store.delete_workspace_begin("not-a-workspace", "k").outcome, "missing")
        self.assertEqual(self.store.delete_workspace_finish("not-a-workspace", True).outcome, "missing")

    def test_admission_callback_runs_inside_transaction_and_rolls_back(self) -> None:
        """登记成功后调用 admission；admission 抛异常时任务不留记录；重复提交不调用 admission。"""
        ws = self.new_run("run-adm")
        calls: List[str] = []
        task = new_task(ws_request("run-adm", ws))

        def admission() -> None:
            calls.append("called")
            raise RuntimeError("queue full")

        with self.assertRaises(RuntimeError):
            self.store.create_with_admission(task, admission=admission)
        self.assertIsNone(self.store.get(task.task_id))
        created = self.store.create_with_admission(task, admission=lambda: calls.append("ok"))
        self.assertFalse(created.existing)
        replay = self.store.create_with_admission(new_task(ws_request("run-adm", ws)), admission=lambda: calls.append("replay"))
        self.assertTrue(replay.existing)
        self.assertEqual(calls, ["called", "ok"])

    def test_model_fields_round_trip(self) -> None:
        """冻结的输出上限、镜像引用、请求摘要（读出时重算）都能原样读回；时间为不带时区的 UTC。"""
        ws = self.new_run("run-rt")
        request = ws_request("run-rt", ws)
        task = new_task(request)
        limits = EffectiveOutputLimits(stdoutMaxBytes=1, stderrMaxBytes=2, recordChannelMaxBytes=3, recordChannelMaxRecords=4)
        task.effective_output_limits = limits
        task.runtime_image_ref = IMAGE_REF
        created = self.store.create_with_admission(task).task
        loaded = self.store.get(created.task_id)
        self.assertEqual(loaded.effective_output_limits, limits)
        self.assertEqual(loaded.runtime_image_ref, IMAGE_REF)
        self.assertEqual(loaded.payload_digest, request_payload_digest(request))
        self.assertEqual(loaded.request, request)
        self.assertIsNone(loaded.created_at.tzinfo)
        self.assertIsNone(loaded.purged_request)
        labels = self.store.prepare_container_identity(created.task_id, deployment_id="dep-1")
        self.assertEqual(labels["com.alphafrog.sandbox.task-id"], created.task_id)
        self.assertEqual(labels["com.alphafrog.sandbox.workspace-id"], ws)
        self.assertEqual(self.store.get(created.task_id).container_identity, labels)
        self.store.record_container_id(created.task_id, "container-abc")
        self.assertEqual(self.store.get(created.task_id).container_id, "container-abc")


    def test_inflight_image_refs_list_queued_and_running_only(self) -> None:
        """镜像清理脚本的只读接口：只列排队中与运行中任务的镜像，去重；终态任务的不算。"""
        ws = self.new_run("run-img")
        queued = new_task(ws_request("run-img", ws))
        queued.runtime_image_ref = IMAGE_REF
        self.store.create_with_admission(queued)
        running = new_task(ws_request("run-img", ws, call="c2"))
        running.runtime_image_ref = IMAGE_REF
        self.store.create_with_admission(running)
        self.begin(running.task_id)
        done = new_task(ws_request("run-img", ws, call="c3"))
        done.runtime_image_ref = "sha256:" + "9" * 64
        self.store.create_with_admission(done)
        self.store.begin_execution_exclusive(done.task_id)  # 工作区被占，留在排队
        # 云端任务的引用形如 aliyun:<地域>:<模板>，不是本机 Docker 镜像：排队中、运行中都不列。
        cloud = new_task(ws_request("run-img", ws, call="c4"))
        cloud.runtime_image_ref = "aliyun:cn-beijing:tpl-1"
        self.store.create_with_admission(cloud)
        self.assertEqual(self.store.list_inflight_image_refs(), [IMAGE_REF, done.runtime_image_ref])
        self.complete(running.task_id, ok_result())
        self.store.begin_execution_exclusive(done.task_id)
        self.complete(done.task_id, ok_result())
        self.assertEqual(self.store.list_inflight_image_refs(), [IMAGE_REF])
        # 引用本身按原样保存。
        self.assertEqual(self.store.get(cloud.task_id).runtime_image_ref, "aliyun:cn-beijing:tpl-1")


class BeginAndCompleteTests(_StoreTestBase):
    def test_begin_takes_workspace_slot_and_second_instance_skips(self) -> None:
        """规则 2：开始与占工作区名额同一次事务；另一个实例开始同一任务被跳过。"""
        ws = self.new_run("run-b")
        a = self.add_task("run-b", ws)
        other = DurableTaskStore(_DSN, instance_id="inst-2")
        self.addCleanup(other.close)
        begun = self.begin(a.task_id)
        self.assertFalse(begun.busy)
        self.assertEqual(begun.task.status, TaskStatus.RUNNING)
        self.assertEqual(self.ws(ws).holder_task_id, a.task_id)
        self.assertEqual(self.ws(ws).status, WorkspaceStatus.ACTIVE)
        self.assertEqual(other.begin_execution_exclusive(a.task_id).task, None)
        self.assertEqual(self.store.get(a.task_id).status, TaskStatus.RUNNING)
        self.assertIsNotNone(self.store.get(a.task_id).started_at)

    def test_same_workspace_second_task_waits_then_starts_after_release(self) -> None:
        ws = self.new_run("run-w")
        a = self.add_task("run-w", ws)
        b = self.add_task("run-w", ws, call="c2")
        self.begin(a.task_id)
        busy = self.begin(b.task_id)
        self.assertTrue(busy.busy)
        self.assertIsNone(busy.task)
        self.assertEqual(self.store.get(b.task_id).status, TaskStatus.QUEUED)
        self.complete(a.task_id, ok_result())
        self.assertIsNone(self.ws(ws).holder_task_id)
        self.assertFalse(self.begin(b.task_id).busy)

    def test_non_owner_write_dropped_and_terminal_state_immutable(self) -> None:
        """规则 3、4：非持有实例的写回被丢弃；终态后不再改变。"""
        ws = self.new_run("run-i")
        a = self.add_task("run-i", ws)
        other = DurableTaskStore(_DSN, instance_id="inst-2")
        self.addCleanup(other.close)
        self.begin(a.task_id)
        dropped = self.complete(a.task_id, ok_result("intruder"), store=other)
        self.assertEqual(dropped.status, TaskStatus.RUNNING)
        self.assertIsNone(dropped.result)
        done = self.complete(a.task_id, ok_result())
        self.assertEqual(done.status, TaskStatus.SUCCEEDED)
        self.assertEqual(done.result.stdout, "ok")
        self.assertEqual(done.resource_usage.exit_reason, "SUCCEEDED")
        self.assertIsNotNone(done.finished_at)
        again = self.complete(a.task_id, script_error_result(), status=TaskStatus.FAILED)
        self.assertEqual(again.status, TaskStatus.SUCCEEDED)
        self.assertEqual(self.ws(ws).holder_task_id, None)
        self.assertEqual(self.ws(ws).status, WorkspaceStatus.ACTIVE)

    def test_completion_status_must_be_terminal(self) -> None:
        ws = self.new_run("run-cs")
        a = self.add_task("run-cs", ws)
        self.begin(a.task_id)
        with self.assertRaises(ValueError):
            self.complete(a.task_id, ok_result(), status=TaskStatus.QUEUED)

    def test_timeout_write_releases_workspace_without_dirtying(self) -> None:
        """对等清单「超时与取消后的工作区状态」：改后正常释放（改造前标脏，属预期差异）。"""
        ws = self.new_run("run-t")
        a = self.add_task("run-t", ws)
        self.begin(a.task_id)
        done = self.complete(a.task_id, ExecuteResult(exit_code=-1, stdout="", stderr="timeout", dataset_dir="",
                                                       resource_usage=SandboxResourceUsage(resource_class="STANDARD", exit_reason="TIMEOUT", timed_out=True),
                                                       retryable=True), status=TaskStatus.FAILED, error="TIMEOUT")
        self.assertEqual(done.status, TaskStatus.FAILED)
        self.assertTrue(done.retryable)
        self.assertEqual(self.ws(ws).status, WorkspaceStatus.ACTIVE)
        self.assertIsNone(self.ws(ws).holder_task_id)

    def test_sealed_while_held_completion_only_frees_slot(self) -> None:
        ws = self.new_run("run-s")
        a = self.add_task("run-s", ws)
        self.begin(a.task_id)
        decision = self.store.seal_workspace("run-s", "seal-1")
        self.assertTrue(decision.sealed)
        self.assertEqual(decision.workspace.status, WorkspaceStatus.SEALED)
        self.assertEqual(decision.workspace.holder_task_id, a.task_id)
        self.complete(a.task_id, ok_result())
        after = self.ws(ws)
        self.assertEqual(after.status, WorkspaceStatus.SEALED)
        self.assertIsNone(after.holder_task_id)

    def test_sealed_between_create_and_begin_fails_task(self) -> None:
        ws = self.new_run("run-sb")
        a = self.add_task("run-sb", ws)
        self.store.seal_workspace("run-sb", "seal-1")
        begun = self.begin(a.task_id)
        self.assertIsNone(begun.task)
        self.assertFalse(begun.busy)
        failed = self.store.get(a.task_id)
        self.assertEqual(failed.status, TaskStatus.FAILED)
        self.assertIn("status=sealed", failed.error)
        self.assertFalse(failed.retryable)
        self.assertEqual(failed.result.resource_usage.exit_reason, "WORKSPACE_UNAVAILABLE")


class LeaseTests(_StoreTestBase):
    def test_expiry_fails_task_dirties_workspace_and_fails_siblings(self) -> None:
        """规则 3、4：到期任务记失败、所属工作区标脏、同工作区的排队任务一并记失败。"""
        ws = self.new_run("run-l")
        a = self.add_task("run-l", ws)
        b = self.add_task("run-l", ws, call="c2")
        self.begin(a.task_id)
        self.assertEqual(self.store.renew_leases([a.task_id]), 1)
        self.expire_now(a.task_id)
        self.assertEqual(self.store.expire_leases(), (1, 1, 1))
        expired = self.store.get(a.task_id)
        self.assertEqual(expired.status, TaskStatus.FAILED)
        self.assertEqual(expired.error, "OWNER_LOST")
        self.assertTrue(expired.retryable)
        self.assertEqual(expired.result.resource_usage.exit_reason, "UNKNOWN")
        sibling = self.store.get(b.task_id)
        self.assertEqual(sibling.status, TaskStatus.FAILED)
        # 错误说明沿用改造前标脏时的写法：写明哪个工作区被哪个任务标脏
        self.assertEqual(sibling.error, f"workspace {ws} marked dirty by task {a.task_id}; not re-admitted")
        self.assertFalse(sibling.retryable)
        self.assertEqual(sibling.result.resource_usage.resource_class, "STANDARD")
        work = self.ws(ws)
        self.assertEqual(work.status, WorkspaceStatus.DIRTY)
        self.assertIsNone(work.holder_task_id)
        self.assertEqual(work.dirtied_by_task_id, a.task_id)
        self.assertEqual(self.store.expire_leases(), (0, 0, 0))

    def test_late_write_after_expiry_is_dropped_and_dirty_workspace_refuses_tasks(self) -> None:
        ws = self.new_run("run-ll")
        a = self.add_task("run-ll", ws)
        self.begin(a.task_id)
        self.expire_now(a.task_id)
        self.store.expire_leases()
        late = self.complete(a.task_id, ok_result("late"))
        self.assertEqual(late.status, TaskStatus.FAILED)
        # 迟到的写回被丢弃：记录里仍是清理扫描写的合成结果（没有输出，退出原因未知），不是「late」
        self.assertEqual(late.result.stdout, "")
        self.assertEqual(late.result.resource_usage.exit_reason, "UNKNOWN")
        refused = self.store.create_with_admission(new_task(ws_request("run-ll", ws, call="c2")))
        self.assertEqual(refused.workspace_result.value, "WORKSPACE_DIRTY")

    def test_write_before_sweep_wins(self) -> None:
        ws = self.new_run("run-lw")
        a = self.add_task("run-lw", ws)
        self.begin(a.task_id)
        self.expire_now(a.task_id)
        self.assertEqual(self.complete(a.task_id, ok_result()).status, TaskStatus.SUCCEEDED)
        self.assertEqual(self.store.expire_leases(), (0, 0, 0))
        self.assertEqual(self.ws(ws).status, WorkspaceStatus.ACTIVE)

    def test_expiry_on_sealed_workspace_only_frees_slot(self) -> None:
        ws = self.new_run("run-ls")
        a = self.add_task("run-ls", ws)
        self.begin(a.task_id)
        self.store.seal_workspace("run-ls", "seal-1")
        self.expire_now(a.task_id)
        self.assertEqual(self.store.expire_leases(), (1, 0, 0))
        work = self.ws(ws)
        self.assertEqual(work.status, WorkspaceStatus.SEALED)
        self.assertIsNone(work.holder_task_id)

    def test_other_instance_cannot_renew(self) -> None:
        ws = self.new_run("run-lr")
        a = self.add_task("run-lr", ws)
        self.begin(a.task_id)
        other = DurableTaskStore(_DSN, instance_id="inst-2")
        self.addCleanup(other.close)
        self.assertEqual(other.renew_leases([a.task_id]), 0)
        self.assertEqual(self.store.renew_leases([a.task_id]), 1)
        # 续租跟随执行过程：没有点名的任务不续（工作进程已放弃的任务就让它到期）
        self.assertEqual(self.store.renew_leases([]), 0)
        self.assertEqual(self.store.renew_leases([str(uuid.uuid4())]), 0)

    def test_queue_timeout_counts_from_created_at_including_workspace_wait(self) -> None:
        """规则 2：从登记时刻起等待超过上限的排队任务记失败，包括因工作区被占用而等待的任务。"""
        ws = self.new_run("run-q")
        holder = self.add_task("run-q", ws)
        waiter = self.add_task("run-q", ws, call="c2")
        self.begin(holder.task_id)
        self.assertTrue(self.begin(waiter.task_id).busy)
        self.age_created(waiter.task_id)
        seen: List[int] = []

        def build(task: Task, queued_ms: int) -> ExecuteResult:
            seen.append(queued_ms)
            result = build_queue_timeout_result(task.request, queued_ms)
            result.dataset_dir = "/sandbox/input/ds"
            return result

        self.assertEqual(self.store.fail_queue_timeouts(build_result=build), 1)
        timed_out = self.store.get(waiter.task_id)
        self.assertEqual(timed_out.status, TaskStatus.FAILED)
        self.assertTrue(timed_out.retryable)
        self.assertEqual(timed_out.result.resource_usage.exit_reason, "QUEUE_TIMEOUT")
        self.assertEqual(timed_out.result.resource_usage.queue_wait_millis, seen[0])
        self.assertGreaterEqual(seen[0], 30_000)
        self.assertEqual(timed_out.result.dataset_dir, "/sandbox/input/ds", "服务层构造函数给的目录路径原样落库")
        self.assertEqual(self.store.get(holder.task_id).status, TaskStatus.RUNNING)
        self.assertEqual(self.ws(ws).holder_task_id, holder.task_id)
        self.assertEqual(self.store.fail_queue_timeouts(), 0)

    def test_list_queued_tasks_and_retention(self) -> None:
        ws = self.new_run("run-r")
        queued = self.add_task("run-r", ws)
        done = self.add_task("run-r", ws, call="c2")
        self.begin(done.task_id)
        self.complete(done.task_id, ok_result())
        listed = self.store.list_queued_tasks()
        self.assertEqual([t.task_id for t in listed], [queued.task_id])
        self.sql("UPDATE alphafrog_sandbox_task SET finished_at = now() - interval '31 days' WHERE task_id = %s", (done.task_id,))
        removed_tasks, _ = self.store.sweep_retention()
        self.assertEqual(removed_tasks, 1)
        self.assertEqual(self.store.get(done.task_id), None)
        self.assertEqual(self.store.get(queued.task_id).status, TaskStatus.QUEUED)


class CancelTests(_StoreTestBase):
    def test_cancel_queued_then_repeat_returns_current_record(self) -> None:
        """取消一：排队中取消；同一请求重复提交返回任务当前记录。"""
        ws = self.new_run("run-k")
        q = self.add_task("run-k", ws)
        decision = self.store.cancel_by_task_id("cancel-1", q.task_id, "USER_REQUEST")
        self.assertEqual(decision.outcome, "CANCELED")
        self.assertEqual(decision.status, TaskStatus.CANCELED)
        again = self.store.cancel_by_task_id("cancel-1", q.task_id, "USER_REQUEST")
        self.assertEqual((again.outcome, again.task_id, again.status), ("ALREADY_TERMINAL", q.task_id, TaskStatus.CANCELED))
        self.assertIsNone(self.begin(q.task_id).task)
        canceled = self.store.get(q.task_id)
        self.assertTrue(canceled.cancel_requested)
        self.assertEqual(canceled.result.resource_usage.exit_reason, "CANCELED")
        self.assertEqual(canceled.result.resource_usage.resource_class, "STANDARD")
        self.assertIsNone(self.ws(ws).holder_task_id)
        self.assertEqual(self.ws(ws).status, WorkspaceStatus.ACTIVE)

    def test_cancel_running_then_executor_writes_canceled_and_releases(self) -> None:
        """取消二：运行中取消成功——只记意图，执行器停掉容器后写回已取消，工作区正常释放。"""
        ws = self.new_run("run-k2")
        r = self.add_task("run-k2", ws)
        self.begin(r.task_id)
        decision = self.store.cancel_by_task_id("cancel-2", r.task_id, "USER_REQUEST")
        self.assertEqual((decision.outcome, decision.status), ("CANCEL_INTENT_RECORDED", TaskStatus.RUNNING))
        self.assertTrue(self.store.get(r.task_id).cancel_requested)
        self.assertEqual(self.store.get(r.task_id).cancel_reason, "USER_REQUEST")
        done = self.complete(r.task_id, build_canceled_result(r.request), status=TaskStatus.CANCELED)
        self.assertEqual(done.status, TaskStatus.CANCELED)
        work = self.ws(ws)
        self.assertEqual(work.status, WorkspaceStatus.ACTIVE)
        self.assertIsNone(work.holder_task_id)
        self.assertEqual(self.store.cancel_by_task_id("cancel-2", r.task_id, "USER_REQUEST").outcome, "ALREADY_TERMINAL")

    def test_cancel_intent_but_genuine_result_stands(self) -> None:
        """取消三：运行中带取消意图但正常跑完——真实结果优先。"""
        ws = self.new_run("run-k3")
        s = self.add_task("run-k3", ws)
        self.begin(s.task_id)
        self.store.cancel_by_task_id("cancel-3", s.task_id, "USER_REQUEST")
        done = self.complete(s.task_id, ok_result())
        self.assertEqual(done.status, TaskStatus.SUCCEEDED)
        self.assertEqual(self.ws(ws).status, WorkspaceStatus.ACTIVE)

    def test_cancel_unknown_task_is_not_found(self) -> None:
        decision = self.store.cancel_by_task_id("cancel-4", str(uuid.uuid4()), "USER_REQUEST")
        self.assertEqual((decision.outcome, decision.task_id, decision.status), ("NOT_FOUND", None, None))

    def test_cancel_before_create_registers_canceled_task_without_request(self) -> None:
        """取消四：取消比创建先到——登记一条已取消任务；迟到的创建拿到它且不执行。

        已知差异：改造前会把迟到的请求体补写进这条记录，改后不补（接口返回相同）。
        """
        ws = self.new_run("run-k4")
        operation_id = "run-k4:late:1"
        decision = self.store.cancel_by_operation("cancel-5", operation_id, FINGERPRINT_B, "RUN_CANCELED")
        self.assertEqual((decision.outcome, decision.status), ("CANCELED", TaskStatus.CANCELED))
        tombstone = self.store.get(decision.task_id)
        self.assertIsNone(tombstone.request)
        self.assertIsNone(self.begin(tombstone.task_id).task)
        late = self.store.create_with_admission(new_task(ws_request("run-k4", ws, call="late", fingerprint=FINGERPRINT_B)))
        self.assertTrue(late.existing)
        self.assertEqual(late.task.task_id, tombstone.task_id)
        self.assertEqual(late.task.status, TaskStatus.CANCELED)
        self.assertIsNone(self.store.get(tombstone.task_id).request)
        with self.assertRaises(OperationConflictError):
            self.store.create_with_admission(new_task(ws_request("run-k4", ws, call="late", fingerprint=FINGERPRINT_A)))
        with self.assertRaises(OperationConflictError):
            self.store.cancel_by_operation("cancel-6", operation_id, FINGERPRINT_A, "RUN_CANCELED")
        self.assertEqual(self.store.cancel_by_operation("cancel-5", operation_id, FINGERPRINT_B, "RUN_CANCELED").outcome, "ALREADY_TERMINAL")


class ConcurrencyTests(_StoreTestBase):
    """两个存储包实例（不同实例身份）各用线程同时操作。"""

    def _race(self, jobs: List[Callable[[], object]]) -> dict:
        results: dict = {}
        barrier = threading.Barrier(len(jobs))

        def run(name: str, fn: Callable[[], object]) -> None:
            barrier.wait()
            try:
                results[name] = fn()
            except Exception as exc:  # 让主线程看到并发下的异常
                results[name] = exc

        threads = [threading.Thread(target=run, args=(f"t{i}", fn)) for i, fn in enumerate(jobs)]
        for t in threads:
            t.start()
        for t in threads:
            t.join()
        return results

    def _other(self, instance_id: str) -> DurableTaskStore:
        other = DurableTaskStore(_DSN, instance_id=instance_id)
        self.addCleanup(other.close)
        return other

    def test_two_instances_begin_same_task(self) -> None:
        ws = self.new_run("run-race")
        a = self.add_task("run-race", ws)
        other = self._other("inst-2")
        res = self._race([lambda: self.begin(a.task_id), lambda: other.begin_execution_exclusive(a.task_id)])
        self.assertEqual(sorted(["STARTED" if r.task else "SKIP" for r in res.values()]), ["SKIP", "STARTED"], res)
        owner = self.store.get(a.task_id).status
        self.assertEqual(owner, TaskStatus.RUNNING)
        self.assertEqual(self.ws(ws).holder_task_id, a.task_id)

    def test_two_tasks_race_for_one_workspace(self) -> None:
        ws = self.new_run("run-race-w")
        a = self.add_task("run-race-w", ws)
        b = self.add_task("run-race-w", ws, call="c2")
        other = self._other("inst-2")
        res = self._race([lambda: self.begin(a.task_id), lambda: other.begin_execution_exclusive(b.task_id)])
        outcomes = sorted("STARTED" if r.task else ("BUSY" if r.busy else "SKIP") for r in res.values())
        self.assertEqual(outcomes, ["BUSY", "STARTED"], res)
        self.assertIn(self.ws(ws).holder_task_id, (a.task_id, b.task_id))
        waiter = b if self.ws(ws).holder_task_id == a.task_id else a
        self.assertEqual(self.store.get(waiter.task_id).status, TaskStatus.QUEUED)

    def test_concurrent_create_same_operation_returns_same_task(self) -> None:
        ws = self.new_run("run-race-c")
        other = self._other("inst-2")
        res = self._race([lambda: self.store.create_with_admission(new_task(ws_request("run-race-c", ws))),
                          lambda: other.create_with_admission(new_task(ws_request("run-race-c", ws)))])
        self.assertEqual(sorted(r.existing for r in res.values()), [False, True], res)
        self.assertEqual(res["t0"].task.task_id, res["t1"].task.task_id)

    def test_concurrent_cancel_by_operation_registers_one_tombstone(self) -> None:
        self.new_run("run-race-t")
        other = self._other("inst-2")
        operation_id = "run-race-t:op:1"
        res = self._race([lambda: self.store.cancel_by_operation("c1", operation_id, FINGERPRINT_A, "r"),
                          lambda: other.cancel_by_operation("c2", operation_id, FINGERPRINT_A, "r")])
        self.assertEqual(sorted(r.outcome for r in res.values()), ["ALREADY_TERMINAL", "CANCELED"], res)
        self.assertEqual(res["t0"].task_id, res["t1"].task_id)
        self.assertEqual(self.admin.execute("SELECT count(*) FROM alphafrog_sandbox_task WHERE operation_id = %s", (operation_id,)).fetchone()[0], 1)

    def test_concurrent_expire_leases_count_once(self) -> None:
        ws = self.new_run("run-race-e")
        a = self.add_task("run-race-e", ws)
        b = self.add_task("run-race-e", ws, call="c2")
        self.begin(a.task_id)
        self.expire_now(a.task_id)
        other = self._other("inst-2")
        res = self._race([self.store.expire_leases, other.expire_leases])
        self.assertEqual(tuple(res["t0"][i] + res["t1"][i] for i in range(3)), (1, 1, 1), res)
        self.assertEqual(self.ws(ws).status, WorkspaceStatus.DIRTY)
        self.assertEqual(self.store.get(b.task_id).status, TaskStatus.FAILED)

    def test_cancel_racing_begin_has_one_winner(self) -> None:
        """排队中的取消与开始同时发生：要么取消赢（任务已取消、不再运行），要么开始赢（运行中且带取消意图）。"""
        other = self._other("inst-2")
        for attempt in range(5):
            ws = self.new_run(f"run-race-x{attempt}")
            t = self.add_task(f"run-race-x{attempt}", ws)
            res = self._race([lambda: self.begin(t.task_id), lambda: other.cancel_by_task_id("c", t.task_id, "USER_REQUEST")])
            begun, canceled = res["t0"], res["t1"]
            self.assertNotIsInstance(begun, Exception, res)
            self.assertNotIsInstance(canceled, Exception, res)
            current = self.store.get(t.task_id)
            if canceled.outcome == "CANCELED":
                self.assertIsNone(begun.task, res)
                self.assertEqual(current.status, TaskStatus.CANCELED)
            else:
                self.assertIsNotNone(begun.task, res)
                self.assertEqual(current.status, TaskStatus.RUNNING)
                self.assertTrue(current.cancel_requested)


if __name__ == "__main__":
    unittest.main()
