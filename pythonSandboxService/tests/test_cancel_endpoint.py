"""D11 取消端点（POST /tasks/cancel）的单元测试（PostgreSQL 存储版）。

覆盖：请求体校验（端点自己的 400 面，取代 FastAPI 的 422）、五种业务结果
（CANCELED / CANCEL_INTENT_RECORDED / ALREADY_TERMINAL / NOT_FOUND 都是 200
带响应体）、按操作号的「取消比创建先到」墓碑与其被迟到创建按原样认领、
排队满时的 503 拒绝与登记回滚（一个事务里不留任何记录），以及取消停止
信号经 cancel_registry 的派发与合并规则（codex c6c49248）。

改造后的预期行为（与旧版测试的差异，均为设计变更而非缺陷）：

* 取消请求号不再落库绑定：同一请求号重复提交返回任务的当前记录——第一次
  CANCELED，之后 ALREADY_TERMINAL，都是 200；换一个任务复用同一请求号也
  不再报 409（CancelRequestBindingError 分支已删除）。
* Task.cancellation_evidence 分级字段已删除（GET /tasks/{id} 的 JSON 里
  没有这个键）；终态由执行器直接写。
* 「取消比创建先到」的墓碑按原样返回：迟到创建拿到 existing=True 和同一个
  任务号，请求体不再回填（request 保持 None）。

端点协程用 asyncio.run 直接调用（不起 TestClient 的 lifespan——本机没有
Docker，lifespan 起的 worker 会把任务跑成 EXECUTION_ERROR）；存储包由
tests/store_test_base.StoreTestBase 注入 app.main.task_store，未设置
AF_SANDBOX_STORE_TEST_DSN 时存储相关测试类整体干净跳过。HTTP 层的 422→400
转换测试（CancelEndpointHttpLayerTest）不碰存储，任何环境都运行。
"""

from __future__ import annotations

import asyncio
import hashlib
import os
import queue
import sys
import threading
import types
import unittest
from concurrent.futures import Future, ThreadPoolExecutor
from unittest.mock import MagicMock, patch

# D15 release-binding (codex a1b749ad) made AF_SANDBOX_IMAGE required at
# config load (no implicit default, no silent 'latest' fallback). Set a
# valid digest reference before app.main import so the cancel endpoint
# tests can load the production config.
os.environ.setdefault(
    "AF_SANDBOX_IMAGE",
    "registry.local/alphafrog/runtime@sha256:" + "a" * 64,
)
# 260814 scheduler-03: 默认校验模式 local-image-id 只接受裸 sha256:<64hex>；
# 本测试用 digest 引用，按 test_main_d13_error_surface 同款方式固定
# strict-release 模式。
os.environ.setdefault("AF_SANDBOX_IMAGE_VERIFY_MODE", "strict-release")

llm_sandbox = types.ModuleType("llm_sandbox")
llm_sandbox.SandboxSession = object
llm_sandbox_exceptions = types.ModuleType("llm_sandbox.exceptions")
llm_sandbox_exceptions.SandboxTimeoutError = TimeoutError
sys.modules.setdefault("llm_sandbox", llm_sandbox)
sys.modules.setdefault("llm_sandbox.exceptions", llm_sandbox_exceptions)

from fastapi.testclient import TestClient  # noqa: E402

from fastapi import HTTPException  # noqa: E402

from app import cancel_registry as cancel_registry_module  # noqa: E402
from app import main  # noqa: E402
from app.canonical_fingerprint import CanonicalSandboxCreateSpec  # noqa: E402
from app.models import (  # noqa: E402
    CancelOutcome,
    CancelTaskRequest,
    CancelTaskResponse,
    ExecuteRequest,
    OperationCancelTarget,
    Task,
    TaskIdCancelTarget,
    TaskStatus,
)
from tests.store_test_base import StoreTestBase, ws_request  # noqa: E402


class _AlwaysFullOnPutQueue:
    """full() 报告未满、但 put_nowait 恒抛 QueueFull 的桩队列。

    模拟「入口预检通过之后、事务内准入入队之前」队列被并发塞满的竞态窗口：
    只有让 QueueFull 从准入回调里同步抛出，存储包才会在同一个事务里回滚
    本次登记。三个只读方法（full/empty/get_nowait）按空队列作答，陈旧清理
    循环扫不到任何残留。
    """

    def __init__(self) -> None:
        self.put_nowait_calls: list = []

    def full(self) -> bool:
        return False

    def empty(self) -> bool:
        return True

    def get_nowait(self):
        raise asyncio.QueueFull  # 与真实空队列行为一致

    def task_done(self) -> None:
        pass

    def put_nowait(self, item: object) -> None:
        self.put_nowait_calls.append(item)
        raise asyncio.QueueFull


class _CapturingExecutor:
    """把每个提交的 Future 收进队列的线程池（取消标记派发测试用）。

    测试要等「派发整轮结束」（写手执行、异常处理、外层 finally 复位
    _marker_dispatch_idle）之后再断言句柄状态，靠收住的 Future 等待。
    """

    def __init__(self, max_workers: int = 2) -> None:
        self._pool = ThreadPoolExecutor(
            max_workers=max_workers, thread_name_prefix="af-test-marker"
        )
        self._queue: queue.Queue[Future] = queue.Queue()

    def submit(self, fn, *args, **kwargs) -> Future:
        future: Future = self._pool.submit(fn, *args, **kwargs)
        self._queue.put(future)
        return future

    def captured(self) -> Future:
        """阻塞等到有 Future 可取，然后返回它。"""
        return self._queue.get(timeout=5.0)

    def captured_nowait(self) -> Future | None:
        """有 Future 就立即返回，否则马上返回 None。"""
        try:
            return self._queue.get(timeout=0.1)
        except queue.Empty:
            return None

    def shutdown(self, wait: bool = True) -> None:
        self._pool.shutdown(wait=wait)


class CancelEndpointTest(StoreTestBase):
    # ------------------------------------------------------------------ #
    # 辅助方法
    # ------------------------------------------------------------------ #

    def fingerprint_for(self, operation_id: str, code: str = "print(1)") -> str:
        """按真实规范算出操作身份对应的请求指纹。

        与 tests/test_main_idempotency.py 的做法一致，保证 request() 造出的
        请求能通过 verify_request_fingerprint 的重算比对。
        """
        code_hash = "sha256:" + hashlib.sha256(code.encode("utf-8")).hexdigest()
        spec = CanonicalSandboxCreateSpec(
            schema_version="sandbox_create_v1",
            operation_id=operation_id,
            code_hash=code_hash,
            immutable_dataset_snapshot_digest="sha256:" + "c" * 64,
            resource_class="STANDARD",
            memory_limit_bytes=512 * 1024 * 1024,
            timeout_millis=60_000,
            runtime_environment_version="python-runtime-v1",
            libraries_digest="sha256:" + "d" * 64,
            sandbox_options_digest="sha256:" + "e" * 64,
        )
        return spec.request_fingerprint()

    def request(
        self, code: str = "print(1)", operation_id: str = "run-1:call-1:1"
    ) -> ExecuteRequest:
        """一个指纹真实匹配的带号请求（能走完 create_task 全流程）。"""
        code_hash = "sha256:" + hashlib.sha256(code.encode("utf-8")).hexdigest()
        return ExecuteRequest(
            dataset_id="dataset-1",
            code=code,
            operation_id=operation_id,
            request_fingerprint=self.fingerprint_for(operation_id, code),
            resource_class="STANDARD",
            capacity_units=1,
            memory_limit_bytes=512 * 1024 * 1024,
            timeout_millis=60_000,
            runtime_environment_version="python-runtime-v1",
            canonical_spec_schema_version="sandbox_create_v1",
            code_hash=code_hash,
            immutable_dataset_snapshot_digest="sha256:" + "c" * 64,
            libraries_digest="sha256:" + "d" * 64,
            sandbox_options_digest="sha256:" + "e" * 64,
        )

    def make_queued_task(self, call: str = "call-1") -> Task:
        """直接经存储包登记一个排队中的任务（不进本地队列）。"""
        task = Task(
            task_id=self.new_task_id(),
            status=TaskStatus.QUEUED,
            request=ws_request(None, None, call=call),
        )
        decision = self.store.create_with_admission(task)
        self.assertFalse(decision.existing)
        return decision.task

    def make_running_task(self, call: str = "call-1") -> Task:
        """登记一个排队任务并让它开始执行（排队 → 运行中）。"""
        task = self.make_queued_task(call=call)
        begun = self.store.begin_execution_exclusive(task.task_id)
        self.assertIsNotNone(begun.task)
        return begun.task

    def task_count(self) -> int:
        return self.fetchone("SELECT count(*) FROM alphafrog_sandbox_task")[0]

    def assert_store_untouched(self) -> None:
        """被拒绝的取消必须一个记录都没写。"""
        self.assertEqual(self.task_count(), 0)

    def assert_cancel_rejected(
        self, request: CancelTaskRequest, expected_status: int
    ) -> None:
        with self.assertRaises(HTTPException) as raised:
            asyncio.run(main.cancel_task(request))
        self.assertEqual(raised.exception.status_code, expected_status)

    # ------------------------------------------------------------------ #
    # 请求体校验：每种缺陷都在碰存储之前回答 400
    # ------------------------------------------------------------------ #

    def test_cancel_request_id_missing_or_blank_is_rejected(self) -> None:
        for bad_id in (None, "   "):
            with self.assertRaises(HTTPException) as raised:
                asyncio.run(
                    main.cancel_task(
                        CancelTaskRequest(
                            by_task_id=TaskIdCancelTarget(task_id="task-x"),
                            cancel_request_id=bad_id,
                        )
                    )
                )
            self.assertEqual(raised.exception.status_code, 400)
        self.assert_store_untouched()

    def test_cancel_with_both_targets_set_is_rejected(self) -> None:
        self.assert_cancel_rejected(
            CancelTaskRequest(
                by_task_id=TaskIdCancelTarget(task_id="task-x"),
                by_operation=OperationCancelTarget(
                    operation_id="run-1:call-1:1",
                    request_fingerprint="sha256:" + "a" * 64,
                ),
                cancel_request_id="cr-validation",
            ),
            400,
        )
        self.assert_store_untouched()

    def test_cancel_with_no_target_is_rejected(self) -> None:
        self.assert_cancel_rejected(
            CancelTaskRequest(cancel_request_id="cr-validation"),
            400,
        )
        self.assert_store_untouched()

    def test_cancel_by_task_id_with_blank_task_id_is_rejected(self) -> None:
        self.assert_cancel_rejected(
            CancelTaskRequest(
                by_task_id=TaskIdCancelTarget(task_id="   "),
                cancel_request_id="cr-validation",
            ),
            400,
        )
        self.assert_store_untouched()

    def test_cancel_by_operation_with_blank_operation_id_is_rejected(self) -> None:
        self.assert_cancel_rejected(
            CancelTaskRequest(
                by_operation=OperationCancelTarget(
                    operation_id="",
                    request_fingerprint="sha256:" + "a" * 64,
                ),
                cancel_request_id="cr-validation",
            ),
            400,
        )
        self.assert_store_untouched()

    def test_cancel_by_operation_with_blank_fingerprint_is_rejected(self) -> None:
        self.assert_cancel_rejected(
            CancelTaskRequest(
                by_operation=OperationCancelTarget(
                    operation_id="run-1:call-1:1",
                    request_fingerprint=None,
                ),
                cancel_request_id="cr-validation",
            ),
            400,
        )
        self.assert_store_untouched()

    # ------------------------------------------------------------------ #
    # by_task_id 主路径
    # ------------------------------------------------------------------ #

    def test_cancel_queued_task_terminalizes_and_records_reason(self) -> None:
        task = self.make_queued_task()

        response = asyncio.run(
            main.cancel_task(
                CancelTaskRequest(
                    by_task_id=TaskIdCancelTarget(task_id=task.task_id),
                    cancel_request_id="cr-queued",
                    reason="user requested",
                )
            )
        )

        self.assertIsInstance(response, CancelTaskResponse)
        self.assertEqual(response.outcome, CancelOutcome.CANCELED)
        self.assertEqual(response.status, TaskStatus.CANCELED)
        self.assertEqual(response.task_id, task.task_id)
        self.assertIsNone(response.error)
        persisted = self.store.get(task.task_id)
        self.assertEqual(persisted.status, TaskStatus.CANCELED)
        # 改造后没有 cancellation_evidence 分级字段：GET /tasks/{id} 的 JSON
        # 里没有这个键，终态就是已取消本身。
        self.assertNotIn("cancellation_evidence", persisted.model_dump())
        self.assertIs(persisted.retryable, False)
        self.assertEqual(persisted.cancel_reason, "user requested")
        self.assertIsNotNone(persisted.result)
        self.assertIs(persisted.result.retryable, False)
        self.assertEqual(persisted.result.exit_code, -1)
        self.assertEqual(persisted.result.resource_usage.exit_reason, "CANCELED")

    def test_cancel_running_task_dispatches_stop_to_registered_handle(self) -> None:
        task = self.make_running_task()
        # 执行路径本来会先登记句柄；这里模拟它，让端点的停止信号有着落。
        handle = cancel_registry_module.registry.register(task.task_id)
        self.addCleanup(cancel_registry_module.registry.unregister, task.task_id)

        response = asyncio.run(
            main.cancel_task(
                CancelTaskRequest(
                    by_task_id=TaskIdCancelTarget(task_id=task.task_id),
                    cancel_request_id="cr-running",
                )
            )
        )

        self.assertEqual(response.outcome, CancelOutcome.CANCEL_INTENT_RECORDED)
        self.assertEqual(response.status, TaskStatus.RUNNING)
        self.assertEqual(response.task_id, task.task_id)
        persisted = self.store.get(task.task_id)
        self.assertEqual(persisted.status, TaskStatus.RUNNING)
        self.assertTrue(persisted.cancel_requested)
        # 没填原因时审计字段为空（存储包把请求里的空串原样落库）。
        self.assertFalse(persisted.cancel_reason)
        # 端点确实经注册表派发了真正的停止信号。
        self.assertIs(handle.stop_requested(), True)

    def test_cancel_running_task_without_handle_records_intent_safely(self) -> None:
        task = self.make_running_task()

        response = asyncio.run(
            main.cancel_task(
                CancelTaskRequest(
                    by_task_id=TaskIdCancelTarget(task_id=task.task_id),
                    cancel_request_id="cr-orphan",
                )
            )
        )

        self.assertEqual(response.outcome, CancelOutcome.CANCEL_INTENT_RECORDED)
        self.assertEqual(response.status, TaskStatus.RUNNING)
        self.assertEqual(response.task_id, task.task_id)
        persisted = self.store.get(task.task_id)
        self.assertEqual(persisted.status, TaskStatus.RUNNING)
        self.assertTrue(persisted.cancel_requested)
        # 对未知任务的 request_stop 必须是安静的无操作，端点也不该顺手造句柄。
        self.assertIsNone(cancel_registry_module.registry.get(task.task_id))

    def test_cancel_replay_returns_current_record_regardless_of_request_id(self) -> None:
        """取消请求号不再落库：同一请求号重复提交（甚至换号重提）都返回任务
        当前的记录——第一次 CANCELED，之后 ALREADY_TERMINAL，都是 200。"""
        task = self.make_queued_task()
        cancel_request = CancelTaskRequest(
            by_task_id=TaskIdCancelTarget(task_id=task.task_id),
            cancel_request_id="cr-1",
        )

        first = asyncio.run(main.cancel_task(cancel_request))
        replay_same_id = asyncio.run(main.cancel_task(cancel_request))
        replay_new_id = asyncio.run(
            main.cancel_task(
                CancelTaskRequest(
                    by_task_id=TaskIdCancelTarget(task_id=task.task_id),
                    cancel_request_id="cr-2",
                )
            )
        )

        self.assertEqual(first.outcome, CancelOutcome.CANCELED)
        self.assertEqual(first.status, TaskStatus.CANCELED)
        # 重放拿到的是任务的当前记录：结果分支变成 ALREADY_TERMINAL，
        # 状态仍是已取消，任务号不变，且不抛任何 HTTP 错误。
        self.assertEqual(replay_same_id.outcome, CancelOutcome.ALREADY_TERMINAL)
        self.assertEqual(replay_same_id.status, TaskStatus.CANCELED)
        self.assertEqual(replay_same_id.task_id, task.task_id)
        self.assertEqual(replay_new_id.outcome, CancelOutcome.ALREADY_TERMINAL)
        self.assertEqual(replay_new_id.status, TaskStatus.CANCELED)
        self.assertEqual(replay_new_id.task_id, task.task_id)

    def test_cancel_unknown_task_id_is_business_not_found(self) -> None:
        """查无此任务（包括不是 UUID 的任务号）是业务上的 NOT_FOUND：200 + 空任务号。"""
        for bad_task_id in (str(self.new_task_id()), "not-a-uuid"):
            response = asyncio.run(
                main.cancel_task(
                    CancelTaskRequest(
                        by_task_id=TaskIdCancelTarget(task_id=bad_task_id),
                        cancel_request_id="cr-not-found",
                    )
                )
            )
            self.assertEqual(response.outcome, CancelOutcome.NOT_FOUND)
            self.assertIsNone(response.task_id)
            self.assertIsNone(response.status)
        self.assert_store_untouched()

    def test_cancel_terminal_task_is_already_terminal(self) -> None:
        task = self.make_queued_task()
        # 先失败掉：排队任务被排队超时记失败，落一个 FAILED 终态。
        self.sql(
            "UPDATE alphafrog_sandbox_task SET status = 'FAILED', finished_at = now()"
            " WHERE task_id = %s",
            (task.task_id,),
        )

        response = asyncio.run(
            main.cancel_task(
                CancelTaskRequest(
                    by_task_id=TaskIdCancelTarget(task_id=task.task_id),
                    cancel_request_id="cr-terminal",
                )
            )
        )

        self.assertEqual(response.outcome, CancelOutcome.ALREADY_TERMINAL)
        self.assertEqual(response.status, TaskStatus.FAILED)
        self.assertEqual(response.task_id, task.task_id)
        self.assertEqual(self.store.get(task.task_id).status, TaskStatus.FAILED)

    # ------------------------------------------------------------------ #
    # by_operation 路径（墓碑、认领、冲突）
    # ------------------------------------------------------------------ #

    def test_cancel_by_operation_unknown_operation_creates_tombstone(self) -> None:
        operation_id = "run-9:call-9:1"

        response = asyncio.run(
            main.cancel_task(
                CancelTaskRequest(
                    by_operation=OperationCancelTarget(
                        operation_id=operation_id,
                        request_fingerprint=self.fingerprint_for(operation_id),
                    ),
                    cancel_request_id="cr-pre-create",
                )
            )
        )

        self.assertEqual(response.outcome, CancelOutcome.CANCELED)
        self.assertEqual(response.status, TaskStatus.CANCELED)
        self.assertIsNotNone(response.task_id)
        tombstone = self.store.get(response.task_id)
        self.assertIsNotNone(tombstone)
        self.assertEqual(tombstone.status, TaskStatus.CANCELED)
        self.assertIsNone(tombstone.request)
        self.assertIs(tombstone.retryable, False)
        # 操作号索引指向这条墓碑；墓碑没有请求体，载荷摘要也无从谈起。
        indexed = self.store.get_by_operation_id(operation_id)
        self.assertIsNotNone(indexed)
        self.assertEqual(indexed.task_id, response.task_id)
        self.assertIsNone(indexed.request)

    def test_create_after_pre_create_cancel_adopts_tombstone(self) -> None:
        """主路径：by_operation 取消先到，迟到的创建按原样认领墓碑，永不执行。"""
        operation_id = "run-9:call-9:1"
        cancel_response = asyncio.run(
            main.cancel_task(
                CancelTaskRequest(
                    by_operation=OperationCancelTarget(
                        operation_id=operation_id,
                        request_fingerprint=self.fingerprint_for(operation_id),
                    ),
                    cancel_request_id="cr-golden",
                )
            )
        )
        self.assertEqual(cancel_response.outcome, CancelOutcome.CANCELED)

        create_response = asyncio.run(
            main.create_task(self.request(operation_id=operation_id))
        )

        self.assertTrue(create_response.existing)
        self.assertEqual(create_response.task_id, cancel_response.task_id)
        self.assertEqual(create_response.status, TaskStatus.CANCELED)
        # 认领不需要排队名额：本地队列全程是空的。
        self.assertEqual(self.queue_ids(), [])
        adopted = self.store.get(cancel_response.task_id)
        # 预期行为变化：请求体不再回填，墓碑保持没有请求体的样子。
        self.assertIsNone(adopted.request)
        self.assertEqual(adopted.status, TaskStatus.CANCELED)
        self.assertIs(adopted.retryable, False)

    def test_cancel_by_operation_wrong_fingerprint_is_conflict(self) -> None:
        operation_id = "run-3:call-3:1"
        asyncio.run(main.create_task(self.request(operation_id=operation_id)))
        wrong_fingerprint = "sha256:" + "f" * 64

        with self.assertRaises(HTTPException) as raised:
            asyncio.run(
                main.cancel_task(
                    CancelTaskRequest(
                        by_operation=OperationCancelTarget(
                            operation_id=operation_id,
                            request_fingerprint=wrong_fingerprint,
                        ),
                        cancel_request_id="cr-mismatch",
                    )
                )
            )
        self.assertEqual(raised.exception.status_code, 409)
        # 指纹对不上的取消不能碰已有任务。
        self.assertEqual(
            self.store.get_by_operation_id(operation_id).status, TaskStatus.QUEUED
        )

    def test_cancel_by_operation_malformed_operation_id_is_invalid(self) -> None:
        self.assert_cancel_rejected(
            CancelTaskRequest(
                by_operation=OperationCancelTarget(
                    operation_id="no-colons-here",
                    request_fingerprint="sha256:" + "a" * 64,
                ),
                cancel_request_id="cr-bad-format",
            ),
            400,
        )
        # 存储包的 ValueError 在写任何记录之前就变成了 400。
        self.assertIsNone(self.store.get_by_operation_id("no-colons-here"))

    # ------------------------------------------------------------------ #
    # 排队满：入口预检 503、陈旧残留放行、墓碑认领、事务内回滚
    # ------------------------------------------------------------------ #

    def test_queue_full_of_live_resident_rejects_503_without_trace(self) -> None:
        """队列里是真实排队任务的活残留时：预检 503，新任务一个字节都不落库。"""
        resident = self.make_queued_task(call="resident")
        bounded: asyncio.Queue = asyncio.Queue(maxsize=1)
        bounded.put_nowait(resident.task_id)
        operation_id = "run-19:call-19:1"

        with patch.object(main, "task_queue", bounded):
            with self.assertRaises(HTTPException) as raised:
                asyncio.run(main.create_task(self.request(operation_id=operation_id)))

        self.assertEqual(raised.exception.status_code, 503)
        # 库里只有那个活残留，队列也原样保留它。
        self.assertEqual(self.task_count(), 1)
        self.assertEqual(list(bounded._queue), [resident.task_id])
        self.assertIsNone(self.store.get_by_operation_id(operation_id))

    def test_queue_full_of_stale_ids_does_not_refuse_create(self) -> None:
        """队列里只剩陈旧残留（排队中被取消、终态已在库里）时不拒新任务：
        预检先把陈旧号清出去，登记照常完成并入队。"""
        stale = self.make_queued_task(call="stale")
        decision = self.store.cancel_by_task_id("cr-stale", stale.task_id, "")
        self.assertEqual(decision.outcome, "CANCELED")
        bounded: asyncio.Queue = asyncio.Queue(maxsize=1)
        bounded.put_nowait(stale.task_id)  # 唯一名额被一个死号占着
        operation_id = "run-stale:call-2:1"

        with patch.object(main, "task_queue", bounded):
            response = asyncio.run(
                main.create_task(self.request(operation_id=operation_id))
            )

        self.assertFalse(response.existing)
        # 陈旧号被清掉，新任务占住了这个名额。
        self.assertEqual(len(list(bounded._queue)), 1)
        self.assertNotIn(stale.task_id, list(bounded._queue))
        self.assertEqual(self.store.get(response.task_id).status, TaskStatus.QUEUED)

    def test_queue_full_still_adopts_existing_tombstone(self) -> None:
        """v4-4 re-check #2：认领墓碑不需要排队名额，队列满也不能拒绝已被
        预先取消的操作的迟到创建。"""
        operation_id = "run-20:call-20:1"
        cancel_response = asyncio.run(
            main.cancel_task(
                CancelTaskRequest(
                    by_operation=OperationCancelTarget(
                        operation_id=operation_id,
                        request_fingerprint=self.fingerprint_for(operation_id),
                    ),
                    cancel_request_id="cr-full-queue",
                )
            )
        )
        self.assertEqual(cancel_response.outcome, CancelOutcome.CANCELED)

        resident = self.make_queued_task(call="resident")
        bounded: asyncio.Queue = asyncio.Queue(maxsize=1)
        bounded.put_nowait(resident.task_id)
        with patch.object(main, "task_queue", bounded):
            create_response = asyncio.run(
                main.create_task(self.request(operation_id=operation_id))
            )

        self.assertTrue(create_response.existing)
        self.assertEqual(create_response.task_id, cancel_response.task_id)
        self.assertEqual(create_response.status, TaskStatus.CANCELED)
        # 队列全程没被碰：认领完全绕开准入。
        self.assertEqual(list(bounded._queue), [resident.task_id])

    def test_queue_full_at_admission_rolls_back_create(self) -> None:
        """准入回调约束（评审固定）：入口预检通过后队列才真正塞满（竞态），
        put_nowait 抛出的 QueueFull 从同步回调传进存储包的登记事务并回滚——
        任务行与操作号索引都不留记录，端点回答 503。"""
        stub = _AlwaysFullOnPutQueue()
        operation_id = "run-18:call-18:1"

        with patch.object(main, "task_queue", stub):
            with patch.object(
                self.store,
                "create_with_admission",
                wraps=self.store.create_with_admission,
            ) as spy:
                with self.assertRaises(HTTPException) as raised:
                    asyncio.run(
                        main.create_task(self.request(operation_id=operation_id))
                    )

        self.assertEqual(raised.exception.status_code, 503)
        # 503 确实来自事务内的准入回滚，不是入口预检直接拒绝。
        spy.assert_called_once()
        # 回滚干净：任务行和操作号绑定都不存在。
        self.assertEqual(self.task_count(), 0)
        self.assertIsNone(self.store.get_by_operation_id(operation_id))

    def test_admission_callback_only_enqueues_and_never_touches_store(self) -> None:
        """准入回调约束（评审固定）：_admission_callback(task_id) 返回的必须
        是普通同步可调用对象——只调用一次 _admit_to_queue(task_id)、不需要
        await、全程不碰存储包的任何方法（在跨实例排队名额锁内borrow连接会
        死锁）。"""
        task_id = self.new_task_id()

        with patch.object(main, "_admit_to_queue") as admit_mock:
            with patch.object(
                main, "task_store", MagicMock(wraps=self.store)
            ) as store_mock:
                callback = main._admission_callback(task_id)
                # 必须是普通函数对象：不是协程函数，也不是可等待对象，
                # 直接同步调用就完成（不需要 await）。
                self.assertFalse(asyncio.iscoroutinefunction(callback))
                self.assertFalse(hasattr(callback, "__await__"))
                callback()
                admit_mock.assert_called_once_with(task_id)
                # 回调全程没有访问存储包（mock_calls 记录任何方法触碰）。
                self.assertEqual(store_mock.mock_calls, [])
        # 真实接线下的同一个回调：返回 None、无协程，并且任务号真的进了
        # main.task_queue（默认队列有空间）。
        real_callback = main._admission_callback(task_id)
        self.assertIsNone(real_callback())
        self.assertFalse(asyncio.iscoroutine(real_callback()))
        self.assertIn(task_id, self.queue_ids())

    # ------------------------------------------------------------------ #
    # codex c6c49248：第一轮写完（无论成败）之后，取消重放要重新派发标记。
    # 第一次写手失败不能堵死同号重放或换号重提的重试路径。
    # ------------------------------------------------------------------ #

    def test_writer_failure_then_same_key_replay_re_dispatches(self) -> None:
        """第一次写手抛异常 → 外层 finally 复位 idle → 同号重放再派发一次。"""
        task = self.make_running_task()
        handle = cancel_registry_module.registry.register(task.task_id)
        self.addCleanup(cancel_registry_module.registry.unregister, task.task_id)
        executor = _CapturingExecutor(max_workers=2)
        self.addCleanup(executor.shutdown, True)
        dispatch_log: list[str] = []
        fail_next: list[bool] = [True]

        def writer():
            if fail_next[0]:
                fail_next[0] = False
                dispatch_log.append("fail")
                raise RuntimeError("simulated marker write failure")
            dispatch_log.append("success")

        handle.set_marker_writer(writer)

        request = CancelTaskRequest(
            by_task_id=TaskIdCancelTarget(task_id=task.task_id),
            cancel_request_id="cr-fail",
        )
        # 派发必须走测试自己的线程池，收得住每一个 Future。
        with patch.object(
            cancel_registry_module, "_get_write_pool", return_value=executor
        ):
            resp1 = asyncio.run(main.cancel_task(request))
            self.assertEqual(resp1.outcome, CancelOutcome.CANCEL_INTENT_RECORDED)
            # 等整轮派发结束（写手已跑、异常已吞、idle 已复位）。
            executor.captured().result(timeout=5.0)
            self.assertEqual(dispatch_log, ["fail"])

            replay = asyncio.run(main.cancel_task(request))
            self.assertEqual(replay.outcome, CancelOutcome.CANCEL_INTENT_RECORDED)
            executor.captured().result(timeout=5.0)
            self.assertEqual(dispatch_log, ["fail", "success"])

    def test_different_cancel_request_id_re_dispatches_marker(self) -> None:
        """同一个运行中的任务换一个取消请求号重提：上一轮完整结束后再派发，
        派发次数恰好等于 2。"""
        task = self.make_running_task()
        handle = cancel_registry_module.registry.register(task.task_id)
        self.addCleanup(cancel_registry_module.registry.unregister, task.task_id)
        executor = _CapturingExecutor(max_workers=2)
        self.addCleanup(executor.shutdown, True)
        dispatch_counter: list[int] = [0]

        def writer():
            dispatch_counter[0] += 1

        handle.set_marker_writer(writer)

        with patch.object(
            cancel_registry_module, "_get_write_pool", return_value=executor
        ):
            resp1 = asyncio.run(
                main.cancel_task(
                    CancelTaskRequest(
                        by_task_id=TaskIdCancelTarget(task_id=task.task_id),
                        cancel_request_id="cr-a",
                    )
                )
            )
            self.assertEqual(resp1.outcome, CancelOutcome.CANCEL_INTENT_RECORDED)
            executor.captured().result(timeout=5.0)
            self.assertEqual(dispatch_counter[0], 1)

            resp2 = asyncio.run(
                main.cancel_task(
                    CancelTaskRequest(
                        by_task_id=TaskIdCancelTarget(task_id=task.task_id),
                        cancel_request_id="cr-b",
                    )
                )
            )
            self.assertEqual(resp2.outcome, CancelOutcome.CANCEL_INTENT_RECORDED)
            executor.captured().result(timeout=5.0)
            self.assertEqual(dispatch_counter[0], 2)

    def test_concurrent_replays_coalesce_to_one_inflight_write(self) -> None:
        """写手被卡住时，并发来的停止请求合并成一次在途写；释放并等整轮结束
        之后，下一次停止再派发一次，且没有多余的第三次。"""
        task = self.make_running_task()
        handle = cancel_registry_module.registry.register(task.task_id)
        self.addCleanup(cancel_registry_module.registry.unregister, task.task_id)
        executor = _CapturingExecutor(max_workers=2)
        self.addCleanup(executor.shutdown, True)
        dispatch_counter: list[int] = [0]
        entered: threading.Event = threading.Event()
        release: threading.Event = threading.Event()

        def blocking_writer():
            dispatch_counter[0] += 1
            entered.set()
            release.wait()  # 测试控制这个写手何时结束

        handle.set_marker_writer(blocking_writer)

        with patch.object(
            cancel_registry_module, "_get_write_pool", return_value=executor
        ):
            # 第一次取消——写手在池线程里被卡住。
            resp1 = asyncio.run(
                main.cancel_task(
                    CancelTaskRequest(
                        by_task_id=TaskIdCancelTarget(task_id=task.task_id),
                        cancel_request_id="cr-blocked",
                    )
                )
            )
            self.assertEqual(resp1.outcome, CancelOutcome.CANCEL_INTENT_RECORDED)
            # 先把在途的 Future 抓出来，最后等它结束。
            in_flight = executor.captured()
            self.assertTrue(entered.wait(timeout=5.0))
            self.assertEqual(dispatch_counter[0], 1)

            # 写手被卡期间再来的停止请求全部合并。
            for i in range(3):
                replay = asyncio.run(
                    main.cancel_task(
                        CancelTaskRequest(
                            by_task_id=TaskIdCancelTarget(task_id=task.task_id),
                            cancel_request_id=f"cr-coalesce-{i}",
                        )
                    )
                )
                self.assertEqual(replay.outcome, CancelOutcome.CANCEL_INTENT_RECORDED)
            # 没有提交第二个 Future——全部被合并。
            self.assertIsNone(executor.captured_nowait())
            self.assertEqual(dispatch_counter[0], 1)

            # 放开被卡的写手，等整轮结束。
            release.set()
            in_flight.result(timeout=5.0)
            self.assertEqual(dispatch_counter[0], 1)

            # 现在 idle 已复位；再来的停止派发一次。
            final = asyncio.run(
                main.cancel_task(
                    CancelTaskRequest(
                        by_task_id=TaskIdCancelTarget(task_id=task.task_id),
                        cancel_request_id="cr-after-unblock",
                    )
                )
            )
            self.assertEqual(final.outcome, CancelOutcome.CANCEL_INTENT_RECORDED)
            executor.captured().result(timeout=5.0)
            self.assertEqual(dispatch_counter[0], 2)

            # 也没有多出来的第三个 Future。
            self.assertIsNone(executor.captured_nowait())


class CancelEndpointHttpLayerTest(unittest.TestCase):
    """codex c6c49248：真实 HTTP 层测试，抓身体类型缺陷漏成 422 的情况。

    端点处理函数在函数体内校验字段（400），但 FastAPI 内建的请求体解析在
    处理函数之前运行，默认对类型/形状缺陷回答 422。/tasks/cancel 上挂的
    异常处理器必须把这些转换成 400。这些用例在进入处理函数之前就被拦下，
    不碰存储，所以不需要数据库（TestClient 不进 with 块，不触发 lifespan）。
    """

    @classmethod
    def setUpClass(cls) -> None:
        cls.client = TestClient(main.app)

    def test_cancel_with_object_body_where_array_expected_returns_400(self) -> None:
        """by_task_id 必须是对象；传数组是形状缺陷。"""
        resp = self.client.post(
            "/tasks/cancel",
            json={"by_task_id": [1, 2, 3], "cancel_request_id": "cr-test"},
        )
        self.assertEqual(resp.status_code, 400)

    def test_cancel_with_scalar_type_instead_of_object_returns_400(self) -> None:
        """cancel_request_id 必须是字符串；传数字是形状缺陷。"""
        resp = self.client.post(
            "/tasks/cancel",
            json={
                "by_task_id": {"task_id": "task-x"},
                "cancel_request_id": 42,
            },
        )
        self.assertEqual(resp.status_code, 400)

    def test_cancel_with_non_object_request_body_returns_400(self) -> None:
        """请求体必须是 JSON 对象；裸数组也要回答 400。"""
        resp = self.client.post("/tasks/cancel", json=[1, 2, 3])
        self.assertEqual(resp.status_code, 400)

    def test_cancel_with_malformed_json_returns_400(self) -> None:
        """解不开的请求体也必须 400，而不是裸 422。"""
        resp = self.client.post(
            "/tasks/cancel",
            data=b"not json",
            headers={"Content-Type": "application/json"},
        )
        self.assertEqual(resp.status_code, 400)

    def test_cancel_with_nested_field_type_mismatch_returns_400(self) -> None:
        """by_task_id 里的 task_id 是字符串；传数字必须回答 400。"""
        resp = self.client.post(
            "/tasks/cancel",
            json={
                "by_task_id": {"task_id": 123},
                "cancel_request_id": "cr-test",
            },
        )
        self.assertEqual(resp.status_code, 400)

    def test_non_cancel_route_still_returns_422(self) -> None:
        """codex 5e7f7a48：cancel 的 400 处理器绝不能改变其他路由的行为。
        POST /tasks 带坏请求体必须仍然是 422。"""
        resp = self.client.post("/tasks", json=[])
        self.assertEqual(resp.status_code, 422)


if __name__ == "__main__":
    unittest.main()
