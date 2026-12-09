"""app.main 的幂等创建与执行回写测试（PostgreSQL 存储版）。

覆盖：同号同指纹的重复创建拿到已有任务且不重复入队、同号不同指纹是存储层
冲突（409）、内存上限服从资源档位（缺省补档位默认值，显式值不等于档位默认值
返回 400）、process_task 经存储包的「排队 → 运行中」
独占开始与终态写回（失败结果、未分类异常的 EXECUTION_ERROR、异常携带的
执行环境到达最终结果）、已取消任务的结果面（有持久化结果如实返回；没有
结果不发明可重试性 → JSON 500）。

预期行为（与旧版测试的差异，均为设计变更而非缺陷）：

* 沙箱不再重算指纹、不再核对任何摘要（第三层核验已删除）；幂等判定
  只剩存储包一层：同号同指纹同内容返回原任务，同号不同指纹或同指纹不同
  内容都是 409；
* process_task 不再就地改传入的 Task 对象：开始经存储包的
  begin_execution_exclusive 快照，终态经 complete_execution 落库，断言以
  数据库里的记录为准；
* 排队超时的裁决以数据库时钟为准：worker 领到超龄的排队任务后先调
  fail_queue_timeouts(build_result=main._queue_timeout_result) 把库里所有
  超时的排队任务一次记失败，不再自己执行；
* 任务号是 UUID：非 UUID 的查询按「不存在」回答 404，不报 500。

存储包由 tests/store_test_base.StoreTestBase 注入 app.main.task_store，
未设置 AF_SANDBOX_STORE_TEST_DSN 时整个类干净跳过。端点协程用 asyncio.run
直接调用，不起 TestClient 的 lifespan（本机没有 Docker）。
"""

from __future__ import annotations

import asyncio
import hashlib
import os
import sys
import types
import unittest
from unittest.mock import MagicMock, patch

# app.config.load_config() 在导入阶段运行，要求合法的 AF_SANDBOX_IMAGE
# digest 引用；260814 起默认的 local-image-id 模式拒绝 registry digest
# 引用，这里固定 strict-release 模式（同 test_main_d13_error_surface）。
os.environ.setdefault(
    "AF_SANDBOX_IMAGE",
    "registry.local/alphafrog/runtime@sha256:" + "a" * 64,
)
os.environ.setdefault("AF_SANDBOX_IMAGE_VERIFY_MODE", "strict-release")

llm_sandbox = types.ModuleType("llm_sandbox")
llm_sandbox.SandboxSession = object
llm_sandbox_exceptions = types.ModuleType("llm_sandbox.exceptions")
llm_sandbox_exceptions.SandboxTimeoutError = TimeoutError
sys.modules.setdefault("llm_sandbox", llm_sandbox)
sys.modules.setdefault("llm_sandbox.exceptions", llm_sandbox_exceptions)

from fastapi import HTTPException  # noqa: E402

from app import main  # noqa: E402
from app.models import (  # noqa: E402
    ExecuteRequest,
    ExecuteResult,
    ExecutionEnvironment,
    SandboxResourceUsage,
    Task,
    TaskStatus,
)
from app.store import CompletionCandidate  # noqa: E402
from tests.store_test_base import StoreTestBase, ws_request  # noqa: E402

# 「调用方没有给内存值」与「调用方显式给了 None（交给 create_task 补默认）」
# 要区分开，所以不能用 None 当默认参数值。
_UNSET = object()


class MainIdempotencyTest(StoreTestBase):
    # ------------------------------------------------------------------ #
    # 辅助方法
    # ------------------------------------------------------------------ #

    def request(
        self,
        code: str = "print(1)",
        operation_id: str = "run-1:call-1:1",
        fingerprint: str | None = None,
        resource_class: str = "STANDARD",
        memory_limit_bytes: int | None = _UNSET,
    ) -> ExecuteRequest:
        """15 字段形态的带号请求（能走完 create_task 全流程）。

        沙箱不再重算指纹，指纹只要带 sha256: 前缀的合法格式即可；同一操作号
        重复提交时指纹必须一致，所以默认按操作号 + 代码派生一个稳定的占位
        指纹。内存上限默认取当前配置里该档位的默认值（显式内存值必须等于
        档位默认值才会被接受，所以不能写死数字）；显式传 None 则交给
        create_task 自己补默认值。
        """
        if memory_limit_bytes is _UNSET:
            memory_limit_bytes = (
                main.config.heavy_memory_limit_bytes
                if resource_class == "HEAVY"
                else main.config.standard_memory_limit_bytes
            )
        if fingerprint is None:
            fingerprint = (
                "sha256:" + hashlib.sha256(f"{operation_id}:{code}".encode("utf-8")).hexdigest()
            )
        return ExecuteRequest(
            dataset_ids=["dataset-1"],
            code=code,
            operation_id=operation_id,
            request_fingerprint=fingerprint,
            resource_class=resource_class,
            memory_limit_bytes=memory_limit_bytes,
            timeout_seconds=60.0,
        )

    def make_queued_task(self, call: str = "call-1") -> Task:
        """直接经存储包登记一个排队中的任务（绕开端点校验）。"""
        task = Task(
            task_id=self.new_task_id(),
            status=TaskStatus.QUEUED,
            request=ws_request(None, None, call=call),
        )
        decision = self.store.create_with_admission(task)
        self.assertFalse(decision.existing)
        return decision.task

    def task_count(self) -> int:
        return self.fetchone("SELECT count(*) FROM alphafrog_sandbox_task")[0]

    # ------------------------------------------------------------------ #
    # 幂等创建
    # ------------------------------------------------------------------ #

    def test_duplicate_create_returns_existing_without_duplicate_queue_entry(self) -> None:
        first = asyncio.run(main.create_task(self.request()))
        duplicate = asyncio.run(main.create_task(self.request()))

        self.assertFalse(first.existing)
        self.assertTrue(duplicate.existing)
        self.assertEqual(first.task_id, duplicate.task_id)
        # 重复提交不调用准入回调：本地队列里只有第一个任务。
        self.assertEqual(len(self.queue_ids()), 1)
        lookup = asyncio.run(main.get_task_by_operation_id("run-1:call-1:1"))
        self.assertTrue(lookup.found)
        self.assertEqual(lookup.task_id, first.task_id)

    def test_same_operation_different_fingerprint_conflicts_with_409(self) -> None:
        """同一操作号带着不同指纹再次提交：操作号永不改绑，回答 409 冲突。

        沙箱不再重算指纹，这条冲突判定完全由存储包
        按「操作号绑定的指纹列」做出；服务层把 OperationConflictError 映射
        成 409。冲突不落任何新记录、不占第二个队列名额。
        """
        original = self.request()
        asyncio.run(main.create_task(original))
        changed = self.request(code="print(2)", fingerprint="sha256:" + "f" * 64)

        with self.assertRaises(HTTPException) as raised:
            asyncio.run(main.create_task(changed))

        self.assertEqual(raised.exception.status_code, 409)
        self.assertEqual(len(self.queue_ids()), 1)
        self.assertEqual(self.task_count(), 1)

    def test_memory_limit_must_follow_resource_class(self) -> None:
        """内存上限由资源档位决定：缺省补档位默认值，显式值必须等于档位默认值。

        模型层只校验大于 0；这里钉住服务层的校验——能直接调用沙箱 HTTP 接口
        的调用方申请不到任意内存值：显式给出不等于档位默认值的内存返回 400，
        不落任务记录、不占队列名额。
        """
        non_default = self.request()
        non_default.memory_limit_bytes = 256 * 1024 * 1024

        with self.assertRaises(HTTPException) as raised:
            asyncio.run(main.create_task(non_default))

        self.assertEqual(raised.exception.status_code, 400)
        self.assertIn(str(main.config.standard_memory_limit_bytes), raised.exception.detail)
        self.assertEqual(self.task_count(), 0)
        self.assertEqual(self.queue_ids(), [])

        # 缺省时按档位补配置默认值：STANDARD 与 HEAVY 各取各的默认值。
        defaulted = asyncio.run(
            main.create_task(
                self.request(operation_id="run-1:call-2:1", memory_limit_bytes=None)
            )
        )
        self.assertEqual(
            self.store.get(defaulted.task_id).request.memory_limit_bytes,
            main.config.standard_memory_limit_bytes,
        )
        heavy = asyncio.run(
            main.create_task(
                self.request(operation_id="run-1:call-2:2", resource_class="HEAVY", memory_limit_bytes=None)
            )
        )
        self.assertEqual(
            self.store.get(heavy.task_id).request.memory_limit_bytes,
            main.config.heavy_memory_limit_bytes,
        )
        # 显式给出恰好等于档位默认值的内存：接受。
        exact = asyncio.run(
            main.create_task(
                self.request(
                    operation_id="run-1:call-2:3",
                    resource_class="HEAVY",
                    memory_limit_bytes=main.config.heavy_memory_limit_bytes,
                )
            )
        )
        self.assertFalse(exact.existing)
        # HEAVY 档位显式给出 STANDARD 的默认值：同样是 400。
        with self.assertRaises(HTTPException) as raised_heavy:
            asyncio.run(
                main.create_task(
                    self.request(
                        operation_id="run-1:call-2:4",
                        resource_class="HEAVY",
                        memory_limit_bytes=main.config.standard_memory_limit_bytes,
                    )
                )
            )
        self.assertEqual(raised_heavy.exception.status_code, 400)
        self.assertEqual(self.task_count(), 3)

    # ------------------------------------------------------------------ #
    # 执行回写（process_task 以数据库里的记录为准）
    # ------------------------------------------------------------------ #

    def runner_result(self, exit_code: int, stderr: str) -> dict:
        return {
            "exit_code": exit_code,
            "stdout": "",
            "stderr": stderr,
            "dataset_dir": "/sandbox/input/dataset-1",
            "resource_usage": {
                "resource_class": "STANDARD",
                "cpu_millis": 0,
                "memory_peak_bytes": 0,
                "logical_bytes_scanned": 0,
                "queue_wait_millis": 0,
                "prepare_millis": 0,
                "execution_wall_millis": 0,
                "cleanup_millis": 0,
                "dataset_open_count": 0,
                "exit_reason": "NON_ZERO_EXIT" if exit_code else "SUCCEEDED",
                "attribution_complete": True,
                "missing_fields": [],
            },
        }

    def test_process_task_persists_non_retryable_terminal_result(self) -> None:
        task = self.make_queued_task(call="terminal")
        runner = MagicMock(return_value=self.runner_result(2, "failed"))

        # D11：process_task 先经存储包的排队→运行中独占开始（与生产流程
        # 一致），再把终态经 complete_execution 落库。
        with patch.object(
            main, "run_in_sandbox", runner
        ):
            asyncio.run(main.process_task(task, 1))

        runner.assert_called_once()
        persisted = self.store.get(task.task_id)
        self.assertEqual(persisted.status, TaskStatus.FAILED)
        self.assertIs(persisted.retryable, False)
        self.assertIsNotNone(persisted.result)
        self.assertIs(persisted.result.retryable, False)

    def test_unclassified_runner_exception_becomes_explicit_execution_error(self) -> None:
        task = self.make_queued_task(call="exception")

        with patch.object(
            main,
            "run_in_sandbox",
            side_effect=RuntimeError("runner failed before usage"),
        ):
            asyncio.run(main.process_task(task, 1))

        persisted = self.store.get(task.task_id)
        self.assertEqual(persisted.status, TaskStatus.FAILED)
        self.assertEqual(
            persisted.resource_usage.exit_reason, "EXECUTION_ERROR"
        )
        self.assertIs(persisted.retryable, False)
        self.assertIs(persisted.result.retryable, False)
        self.assertIn("runner failed before usage", persisted.error)

    def test_runner_exception_environment_reaches_final_task_result(self) -> None:
        """codex 529a823f（#97 owner additive）：运行包抛异常时，带类型的
        execution_environment 挂在异常属性上（result_dict 还是空的）；
        FAILED 任务的 result 必须按「存在才给」的原则把它带出来。"""
        task = self.make_queued_task(call="exception-env")
        runner_exc = RuntimeError("wrapper boom after successful recollect")
        runner_exc.execution_environment = ExecutionEnvironment(
            environment_id="sha256:post-install",
            image_digest="sha256:img-baked",
            library_set_digest="sha256:libs-post-install",
            package_apis=[],
            inventory_complete=True,
        ).model_dump(mode="json")

        with patch.object(
            main, "run_in_sandbox", side_effect=runner_exc
        ):
            asyncio.run(main.process_task(task, 1))

        persisted = self.store.get(task.task_id)
        self.assertEqual(persisted.status, TaskStatus.FAILED)
        self.assertIsNotNone(persisted.result.execution_environment)
        self.assertIsInstance(
            persisted.result.execution_environment, ExecutionEnvironment
        )
        self.assertEqual(
            "sha256:post-install",
            persisted.result.execution_environment.environment_id,
        )

    def test_worker_path_queue_timeout_is_decided_by_db_clock(self) -> None:
        """排队超时的最终裁决以数据库时钟为准：worker 领到本地时钟看起来
        超龄的排队任务后，先让存储包把库里所有超过等待上限的排队任务一次
        记失败（结果由 main._queue_timeout_result 构造），重读后不再是
        排队状态就直接放弃，绝不执行。"""
        task = self.make_queued_task(call="aged")
        # 把登记时刻拨到等待上限（默认 30 秒）之前：本地时钟先发现可能超时。
        self.sql(
            "UPDATE alphafrog_sandbox_task SET created_at = now() - interval '31 seconds'"
            " WHERE task_id = %s",
            (task.task_id,),
        )
        runner = MagicMock(return_value=self.runner_result(0, ""))

        with patch.object(
            main, "run_in_sandbox", runner
        ):
            # 领取时重读数据库，拿到拨慢过的登记时刻。
            aged_task = self.store.get(task.task_id)
            asyncio.run(main.process_task(aged_task, 1))

        runner.assert_not_called()
        persisted = self.store.get(task.task_id)
        self.assertEqual(persisted.status, TaskStatus.FAILED)
        self.assertEqual(persisted.error, "sandbox queue wait timeout")
        self.assertIs(persisted.retryable, True)
        self.assertIsNotNone(persisted.result)
        self.assertEqual(persisted.result.exit_code, -1)
        self.assertEqual(
            persisted.result.resource_usage.exit_reason, "QUEUE_TIMEOUT"
        )
        self.assertEqual(
            persisted.result.stderr, "sandbox queue wait timeout"
        )

    # ------------------------------------------------------------------ #
    # 取消任务与「无 UUID 任务号」的读取面
    # ------------------------------------------------------------------ #

    def test_canceled_task_returns_durable_non_retryable_result(self) -> None:
        task = self.make_queued_task(call="canceled")
        decision = self.store.cancel_by_task_id("cr-1", task.task_id, "user")
        self.assertEqual(decision.outcome, "CANCELED")

        result = asyncio.run(main.get_task_result(task.task_id))

        self.assertIs(result.retryable, False)
        self.assertIs(
            result.model_dump(mode="json", exclude_none=True)["retryable"], False
        )

    def test_canceled_task_without_result_does_not_invent_retryability(self) -> None:
        task = self.make_queued_task(call="canceled-no-result")
        # 模拟「取消方没有持久化结果」的缺口：置为已取消但 result 为空。
        self.sql(
            "UPDATE alphafrog_sandbox_task SET status = 'CANCELED',"
            " cancel_requested = TRUE, error = %s, finished_at = now()"
            " WHERE task_id = %s",
            ("cancellation producer did not persist a result", task.task_id),
        )

        with self.assertRaises(HTTPException) as raised:
            asyncio.run(main.get_task_result(task.task_id))

        # D13 (26Q3, ccqwen 1f4e16d4 #3)：终态任务没有持久化结果是执行入口
        # 的内部故障 → JSON 500（网关 DOWNSTREAM_FAILURE），不是 400。
        self.assertEqual(raised.exception.status_code, 500)
        self.assertIsNone(self.store.get(task.task_id).retryable)

    def test_non_uuid_task_id_reads_answer_404(self) -> None:
        """任务号不是 UUID 时按「不存在」处理：详情与结果端点都是 404，
        不向数据库发语句，也不报 500。"""
        for bad_id in ("not-a-task", "../../etc/passwd"):
            with self.subTest(task_id=bad_id):
                with self.assertRaises(HTTPException) as raised_detail:
                    asyncio.run(main.get_task(bad_id))
                self.assertEqual(raised_detail.exception.status_code, 404)
                with self.assertRaises(HTTPException) as raised_result:
                    asyncio.run(main.get_task_result(bad_id))
                self.assertEqual(raised_result.exception.status_code, 404)
        # 查无此任务不影响库里已有的记录。
        self.assertEqual(self.task_count(), 0)

    def test_inflight_image_refs_endpoint_lists_only_inflight(self) -> None:
        """新增只读端点 GET /internal/inflight-image-refs：排队中与运行中
        任务引用的镜像去重后返回；终态任务的镜像不在名单里。"""
        image_ref_a = "registry.local/alphafrog/runtime@sha256:" + "a" * 64
        image_ref_b = "registry.local/alphafrog/runtime@sha256:" + "b" * 64

        def make_task_with_image(call: str, image_ref: str) -> Task:
            task = Task(
                task_id=self.new_task_id(),
                status=TaskStatus.QUEUED,
                request=ws_request(None, None, call=call),
            )
            # 登记之前把镜像引用冻在任务上（与 create_task 的冻结点一致）。
            task.runtime_image_ref = image_ref
            decision = self.store.create_with_admission(task)
            self.assertFalse(decision.existing)
            return decision.task

        unique = make_task_with_image("image-unique", image_ref_a)
        shared_one = make_task_with_image("image-shared-1", image_ref_b)
        shared_two = make_task_with_image("image-shared-2", image_ref_b)

        def complete_ok(task_id: str) -> None:
            begun = self.store.begin_execution_exclusive(task_id)
            self.assertIsNotNone(begun.task)
            self.store.complete_execution(
                task_id,
                CompletionCandidate(
                    status=TaskStatus.SUCCEEDED,
                    result=ExecuteResult(
                        exit_code=0,
                        stdout="ok",
                        stderr="",
                        dataset_dir="/data/out",
                        resource_usage=SandboxResourceUsage(
                            resource_class="STANDARD", exit_reason="SUCCEEDED"
                        ),
                        retryable=False,
                    ),
                ),
            )

        # 三个在途任务引用两个镜像（后两个共用）：只回答两个，去重。
        self.assertEqual(
            sorted(asyncio.run(main.get_inflight_image_refs()).refs),
            [image_ref_a, image_ref_b],
        )

        # 第一个任务跑完（排队 → 运行中 → 成功终态）：它的镜像退出名单。
        complete_ok(unique.task_id)
        self.assertEqual(
            asyncio.run(main.get_inflight_image_refs()).refs, [image_ref_b]
        )
        self.assertEqual(self.store.get(unique.task_id).status, TaskStatus.SUCCEEDED)

        # 共用镜像的两个任务只剩一个在途：镜像仍在名单里，且仍只有一个条目。
        complete_ok(shared_one.task_id)
        self.assertEqual(
            asyncio.run(main.get_inflight_image_refs()).refs, [image_ref_b]
        )

        # 全部终态之后，名单为空。
        complete_ok(shared_two.task_id)
        self.assertEqual(asyncio.run(main.get_inflight_image_refs()).refs, [])


if __name__ == "__main__":
    unittest.main()
