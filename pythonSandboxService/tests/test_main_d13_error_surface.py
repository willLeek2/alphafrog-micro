"""D13 (26Q3) Python 侧错误面契约测试（PostgreSQL 存储版）。

固定 D13 冻结的 Python 侧映射（ccqwen 1f4e16d4 + 5c543fea，codex 3d78edba
接受；Cindy 8e21955c / 6a6e6158 / 45dafcda）：

* 有界接收队列：队列满时 create 在落库之前回答 503（网关把 503 映射成
  OVERLOADED_OR_UNAVAILABLE）；排队名额的权威计数在存储包，名额耗尽
  （AdmissionExhaustedError）同样映射 503；
* 任务超时上限：seconds/millis 一致性归一之后，最终生效超时按
  ``0 < effective <= max_task_timeout_seconds`` 只校验一次（拒绝阈值是
  ``effective > max``；网关的长读余量不属于业务上限）。NaN / Infinity /
  负数 / 零全部失败关闭；
* 声明的指纹对不上规范重算值（CanonicalFingerprintMismatch）→ 400
  （INVALID_ARGUMENT）；真正的存储层冲突（同一操作号绑了不同指纹）仍是
  409（CONFLICT）；
* 结果未就绪 → 425 Too Early（未知 4xx → 网关 UNSPECIFIED，失败关闭地
  继续轮询），不再是 D13 之前的 409；
* 终态但没有结果 → JSON 500（DOWNSTREAM_FAILURE），不再是 400；
* 操作号查询的「查无此事」= 200 + found=false + 空 error，绝不是 404；
* 所有未处理异常（包括存储层的 psycopg.OperationalError）都经全局处理器
  变成 JSON 500；
* MF2（codex 5457b713 MUST-FIX 2）：两个超时字段都缺时，最终生效超时冻结
  为 config.execution_timeout_seconds，且同样受上限约束；配置的默认执行
  超时超过上限在 load_config 和 create 两处都快速失败。

本模块分成两个类：MainD13ErrorSurfaceTest 需要测试数据库（经
tests/store_test_base.StoreTestBase 注入 app.main.task_store，未设置
AF_SANDBOX_STORE_TEST_DSN 时整体干净跳过）；MainD13ConfigFailFastTest 只测
load_config 的快速失败，不碰存储，任何环境都运行。端点协程统一用
asyncio.run 直接调用，不起 TestClient 的 lifespan（本机没有 Docker，
lifespan 起的 worker 会把任务跑成 EXECUTION_ERROR）。
"""

from __future__ import annotations

import asyncio
import dataclasses
import hashlib
import json
import os
import sys
import types
import unittest
from types import SimpleNamespace
from unittest.mock import patch

# app.config.load_config() 在导入阶段运行，要求合法的 AF_SANDBOX_IMAGE
# digest 引用（Spec §12）。没有环境变量时给测试进程固定一个开发用引用，
# 并固定 strict-release 模式：260814 起的默认模式 local-image-id 会拒绝
# registry digest 引用，而本模块测的是 D13 超时绑定，不是镜像引用策略。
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

import psycopg  # noqa: E402

from fastapi import HTTPException  # noqa: E402

from app import main  # noqa: E402
from app.canonical_fingerprint import CanonicalSandboxCreateSpec  # noqa: E402
from app.config import (  # noqa: E402
    load_config,
    validate_max_task_timeout_binding,
)
from app.models import ExecuteRequest, Task, TaskStatus  # noqa: E402
from tests.store_test_base import DSN, StoreTestBase, ws_request  # noqa: E402
from app.store import DurableTaskStore  # noqa: E402


class MainD13ErrorSurfaceTest(StoreTestBase):
    """需要数据库的错误面用例；每个用例注入连着测试库的存储包实例。"""

    def setUp(self) -> None:
        super().setUp()
        # D14：本套件的无号 create 夹具仍要能被接收。显式声明非生产兼容
        # 开关——生产默认拒绝的覆盖在 test_main_d14_operation_id_gate.py。
        self.config_patch = patch.object(
            main,
            "config",
            dataclasses.replace(main.config, allow_create_without_operation_id=True),
        )
        self.config_patch.start()
        self.addCleanup(self.config_patch.stop)

    # ------------------------------------------------------------------ #
    # 辅助方法
    # ------------------------------------------------------------------ #

    def request(
        self,
        code: str = "print(1)",
        operation_id: str | None = "run-1:call-1:1",
        timeout_millis: int | None = 60_000,
        timeout_seconds: float | None = None,
    ) -> ExecuteRequest:
        code_hash = "sha256:" + hashlib.sha256(code.encode("utf-8")).hexdigest()
        if operation_id:
            spec = CanonicalSandboxCreateSpec(
                schema_version="sandbox_create_v1",
                operation_id=operation_id,
                code_hash=code_hash,
                immutable_dataset_snapshot_digest="sha256:" + "c" * 64,
                resource_class="STANDARD",
                memory_limit_bytes=512 * 1024 * 1024,
                timeout_millis=timeout_millis if timeout_millis is not None else 60_000,
                runtime_environment_version="python-runtime-v1",
                libraries_digest="sha256:" + "d" * 64,
                sandbox_options_digest="sha256:" + "e" * 64,
            )
            request_fingerprint = spec.request_fingerprint()
        else:
            # 无操作号的 create：没有 operation_id/指纹对（合法；幂等校验
            # 要求两者成对出现或都不出现）。
            request_fingerprint = None
        return ExecuteRequest(
            dataset_id="dataset-1",
            code=code,
            operation_id=operation_id,
            request_fingerprint=request_fingerprint,
            resource_class="STANDARD",
            capacity_units=1,
            memory_limit_bytes=512 * 1024 * 1024,
            timeout_millis=timeout_millis,
            timeout_seconds=timeout_seconds,
            runtime_environment_version="python-runtime-v1",
            canonical_spec_schema_version="sandbox_create_v1",
            code_hash=code_hash,
            immutable_dataset_snapshot_digest="sha256:" + "c" * 64,
            libraries_digest="sha256:" + "d" * 64,
            sandbox_options_digest="sha256:" + "e" * 64,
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

    # --- 有界接收队列（503 → OVERLOADED_OR_UNAVAILABLE） ------------------

    def test_queue_full_of_live_residents_rejects_with_503(self) -> None:
        # 本地队列只在残留是「活」的时候才拒绝：占位的是真实排队中的任务，
        # 陈旧残留清扫不能腾出名额，入口预检直接 503，库与队列都原样保留
        # 那个残留。（队列里全是陈旧号——排队中被取消——不得拒绝；这个
        # 反例由 test_cancel_endpoint 负责。）
        resident = self.make_queued_task(call="resident")
        bounded: asyncio.Queue = asyncio.Queue(maxsize=1)
        bounded.put_nowait(resident.task_id)
        with patch.object(main, "task_queue", bounded):
            with self.assertRaises(HTTPException) as raised:
                asyncio.run(main.create_task(self.request()))

        self.assertEqual(raised.exception.status_code, 503)
        # 没有新记录落库：被拒的 create 只留下预先存在的残留，队列仍握着
        # 活任务号。
        self.assertEqual(self.task_count(), 1)
        self.assertEqual(list(bounded._queue), [resident.task_id])

    def test_module_level_queue_is_bounded_by_config(self) -> None:
        self.assertEqual(
            main.task_queue.maxsize, main.config.queue_max_size
        )

    def test_admission_quota_exhausted_maps_to_503(self) -> None:
        """排队名额的权威计数在存储包（QUEUED 行数）：名额耗尽时端点把
        AdmissionExhaustedError 映射成 503（D13 语义不变）。"""
        capped = DurableTaskStore(DSN, instance_id="inst-cap-d13", queue_cap=1)
        self.addCleanup(capped.close)
        with patch.object(main, "task_store", capped):
            # 第一个 create 用掉唯一的名额；新的操作号走完整登记路径时
            # 名额检查拒绝。本地队列（上限 128）远没满，所以 503 一定来自
            # 存储包的名额裁决，不是队列预检。
            first = asyncio.run(
                main.create_task(self.request(operation_id="run-cap:call-1:1"))
            )
            self.assertFalse(first.existing)
            with self.assertRaises(HTTPException) as raised:
                asyncio.run(
                    main.create_task(self.request(operation_id="run-cap:call-9:1"))
                )
            self.assertEqual(raised.exception.status_code, 503)
            self.assertIn("quota", raised.exception.detail)
            # 已有任务的重复提交不受名额影响。
            replay = asyncio.run(
                main.create_task(self.request(operation_id="run-cap:call-1:1"))
            )
        self.assertTrue(replay.existing)
        self.assertEqual(replay.task_id, first.task_id)
        # 被拒的 create 没留痕，库里只有第一个任务。
        self.assertEqual(self.task_count(), 1)

    # --- 生效超时上限（Cindy 8e21955c 回归集） -----------------------------

    def max_seconds(self) -> float:
        return main.config.max_task_timeout_seconds

    def test_only_millis_over_max_is_invalid_argument(self) -> None:
        request = self.request(timeout_millis=int(self.max_seconds() * 1000) + 1)
        with self.assertRaises(HTTPException) as raised:
            asyncio.run(main.create_task(request))
        self.assertEqual(raised.exception.status_code, 400)
        self.assertIn("effective task timeout", raised.exception.detail)
        self.assertEqual(len(self.queue_ids()), 0)

    def test_only_seconds_over_max_is_invalid_argument(self) -> None:
        # 旧式纯 seconds 请求：无操作号（规范要求 timeout_millis，带号的
        # 纯 seconds 请求不可能合法）。
        request = self.request(
            operation_id=None,
            timeout_millis=None,
            timeout_seconds=self.max_seconds() + 1,
        )
        with self.assertRaises(HTTPException) as raised:
            asyncio.run(main.create_task(request))
        self.assertEqual(raised.exception.status_code, 400)
        self.assertIn("effective task timeout", raised.exception.detail)

    def test_both_fields_agree_over_max_is_invalid_argument(self) -> None:
        over_millis = int(self.max_seconds() * 1000) + 1
        request = self.request(
            timeout_millis=over_millis,
            timeout_seconds=over_millis / 1000.0,
        )
        with self.assertRaises(HTTPException) as raised:
            asyncio.run(main.create_task(request))
        self.assertEqual(raised.exception.status_code, 400)
        self.assertIn("effective task timeout", raised.exception.detail)

    def test_both_fields_conflict_stays_invalid_argument(self) -> None:
        request = self.request(timeout_millis=60_000, timeout_seconds=70.0)
        with self.assertRaises(HTTPException) as raised:
            asyncio.run(main.create_task(request))
        self.assertEqual(raised.exception.status_code, 400)
        self.assertIn("conflicts", raised.exception.detail)

    def test_exactly_max_is_accepted(self) -> None:
        request = self.request(timeout_millis=int(self.max_seconds() * 1000))
        response = asyncio.run(main.create_task(request))
        self.assertFalse(response.existing)
        self.assertEqual(len(self.queue_ids()), 1)

    def test_fractional_seconds_max_plus_epsilon_is_rejected(self) -> None:
        # Cindy 1b29792d MF2 的镜像：恰好比上限多一点的小数秒不得因截断漏过。
        # 秒域浮点比较直接拒绝 1800.0009 > 1800.0。
        request = self.request(
            operation_id=None,
            timeout_millis=None,
            timeout_seconds=self.max_seconds() + 0.0009,
        )
        with self.assertRaises(HTTPException) as raised:
            asyncio.run(main.create_task(request))
        self.assertEqual(raised.exception.status_code, 400)
        self.assertIn("effective task timeout", raised.exception.detail)

    def test_nan_seconds_fail_closed(self) -> None:
        request = self.request(
            operation_id=None, timeout_millis=None, timeout_seconds=float("nan")
        )
        with self.assertRaises(HTTPException) as raised:
            asyncio.run(main.create_task(request))
        self.assertEqual(raised.exception.status_code, 400)
        self.assertIn("effective task timeout", raised.exception.detail)

    def test_infinity_seconds_fail_closed(self) -> None:
        request = self.request(
            operation_id=None, timeout_millis=None, timeout_seconds=float("inf")
        )
        with self.assertRaises(HTTPException) as raised:
            asyncio.run(main.create_task(request))
        self.assertEqual(raised.exception.status_code, 400)
        self.assertIn("effective task timeout", raised.exception.detail)

    def test_negative_seconds_fail_closed(self) -> None:
        request = self.request(
            operation_id=None, timeout_millis=None, timeout_seconds=-1.0
        )
        with self.assertRaises(HTTPException) as raised:
            asyncio.run(main.create_task(request))
        self.assertEqual(raised.exception.status_code, 400)
        self.assertIn("effective task timeout", raised.exception.detail)

    def test_zero_seconds_fail_closed(self) -> None:
        request = self.request(
            operation_id=None, timeout_millis=None, timeout_seconds=0.0
        )
        with self.assertRaises(HTTPException) as raised:
            asyncio.run(main.create_task(request))
        self.assertEqual(raised.exception.status_code, 400)
        self.assertIn("effective task timeout", raised.exception.detail)

    # --- 指纹不匹配 400 vs 存储冲突 409 ------------------------------------

    def test_store_conflict_same_operation_id_stays_409(self) -> None:
        first = self.request(code="print(1)")
        asyncio.run(main.create_task(first))
        # 同一操作号、不同载荷、各自正确的指纹：真正的状态冲突 → 409
        # → CONFLICT（D13 不变）。
        second = self.request(code="print(2)")
        with self.assertRaises(HTTPException) as raised:
            asyncio.run(main.create_task(second))
        self.assertEqual(raised.exception.status_code, 409)
        self.assertEqual(len(self.queue_ids()), 1)

    # --- 结果端点错误面 -----------------------------------------------------

    def test_result_not_finished_is_425(self) -> None:
        queued = self.make_queued_task(call="still-queued")
        with self.assertRaises(HTTPException) as raised_queued:
            asyncio.run(main.get_task_result(queued.task_id))
        self.assertEqual(raised_queued.exception.status_code, 425)

        running = self.make_queued_task(call="still-running")
        begun = self.store.begin_execution_exclusive(running.task_id)
        self.assertIsNotNone(begun.task)
        with self.assertRaises(HTTPException) as raised_running:
            asyncio.run(main.get_task_result(running.task_id))
        self.assertEqual(raised_running.exception.status_code, 425)

    def test_failed_terminal_without_result_is_json_500(self) -> None:
        task = self.make_queued_task(call="failed-no-result")
        # 模拟「终态没有持久化结果」的崩溃窗口（例如重启恢复缺口）：
        # 直接把排队任务改成 FAILED 且不写 result。
        self.sql(
            "UPDATE alphafrog_sandbox_task SET status = 'FAILED', error = %s,"
            " finished_at = now() WHERE task_id = %s",
            ("restart-recovery gap", task.task_id),
        )
        with self.assertRaises(HTTPException) as raised:
            asyncio.run(main.get_task_result(task.task_id))
        self.assertEqual(raised.exception.status_code, 500)
        self.assertIn("restart-recovery gap", raised.exception.detail)

    # --- 操作号查询的权威缺失（硬规则） ------------------------------------

    def test_operation_lookup_unknown_is_authoritative_absence(self) -> None:
        response = asyncio.run(main.get_task_by_operation_id("never-seen"))
        self.assertFalse(response.found)
        self.assertIsNone(response.task_id)
        # error 保持空——缺失是权威结论，绝不是 404。
        self.assertFalse(response.error)

    # --- 全局未处理异常处理器（JSON 500） -----------------------------------

    def test_unhandled_exception_handler_is_registered_and_json(self) -> None:
        self.assertIn(Exception, main.app.exception_handlers)
        fake_request = SimpleNamespace(
            method="GET", url=SimpleNamespace(path="/tasks/boom")
        )
        # 存储层连不上库等持久化失败是真实场景：psycopg.OperationalError 与
        # 其他一切未处理异常走同一个全局处理器，都变成 JSON 500。
        for exc in (
            RuntimeError("persist layer exploded"),
            psycopg.OperationalError("connection refused"),
        ):
            with self.subTest(exception=type(exc).__name__):
                response = asyncio.run(
                    main.unhandled_exception_handler(fake_request, exc)
                )
                self.assertEqual(response.status_code, 500)
                body = json.loads(response.body)
                self.assertIn(str(exc), body["detail"])
                self.assertIn(type(exc).__name__, body["detail"])

    # --- MF2：最终生效超时的冻结（codex 5457b713 MUST-FIX 2） --------------

    def test_absent_timeout_freezes_configured_default(self) -> None:
        # 两个字段都缺的无号 create：最终生效超时是
        # config.execution_timeout_seconds，必须冻结进持久化的请求体
        # （执行路径绝不能在运行时重新推导一个没校验过的值）。
        request = self.request(
            operation_id=None, timeout_millis=None, timeout_seconds=None
        )
        response = asyncio.run(main.create_task(request))
        self.assertFalse(response.existing)
        self.assertEqual(len(self.queue_ids()), 1)
        persisted = self.store.get(response.task_id)
        self.assertEqual(
            persisted.request.timeout_seconds,
            main.config.execution_timeout_seconds,
        )

    def test_absent_timeout_rejected_when_configured_default_over_max(self) -> None:
        # codex 5457b713 的反例在 create 一侧：配置的默认执行超时 1801 超过
        # 上限 1800，两个超时字段都缺 → 冻结出的 1801 必须在接收时被拒
        # （400），不落库、不执行。
        over_config = dataclasses.replace(
            main.config,
            execution_timeout_seconds=main.config.max_task_timeout_seconds + 1,
        )
        request = self.request(
            operation_id=None, timeout_millis=None, timeout_seconds=None
        )
        with patch.object(main, "config", over_config):
            with self.assertRaises(HTTPException) as raised:
                asyncio.run(main.create_task(request))
        self.assertEqual(raised.exception.status_code, 400)
        self.assertIn("effective task timeout", raised.exception.detail)
        self.assertEqual(len(self.queue_ids()), 0)
        self.assertEqual(self.task_count(), 0)


class MainD13ConfigFailFastTest(unittest.TestCase):
    """load_config 的快速失败/放行矩阵；不碰存储，任何环境都运行。"""

    # --- 队列与上限的基础校验 ----------------------------------------------

    def test_queue_max_size_below_one_fails_config_load(self) -> None:
        with patch.dict(os.environ, {"AF_SANDBOX_QUEUE_MAX_SIZE": "0"}):
            with self.assertRaises(ValueError):
                load_config()

    def test_max_task_timeout_seconds_non_positive_fails_config_load(self) -> None:
        with patch.dict(os.environ, {"AF_SANDBOX_MAX_TASK_TIMEOUT_SECONDS": "0"}):
            with self.assertRaises(ValueError):
                load_config()

    # --- MF1：发布绑定 millis 伴随键（codex 5457b713 MUST-FIX 1） ----------

    def test_load_config_rejects_execution_timeout_over_max(self) -> None:
        # codex 5457b713 反例的启动侧：配置的默认执行超时高过上限是启动期
        # 的自相矛盾（快速失败），不是逐请求才被发现的问题。
        env = {
            "AF_SANDBOX_EXECUTION_TIMEOUT": "1801",
            "AF_SANDBOX_MAX_TASK_TIMEOUT_SECONDS": "1800",
        }
        with patch.dict(os.environ, env):
            with self.assertRaises(ValueError):
                load_config()

    def test_load_config_accepts_execution_timeout_at_exactly_max(self) -> None:
        env = {
            "AF_SANDBOX_EXECUTION_TIMEOUT": "1800",
            "AF_SANDBOX_MAX_TASK_TIMEOUT_SECONDS": "1800",
        }
        with patch.dict(os.environ, env):
            self.assertEqual(load_config().execution_timeout_seconds, 1800.0)

    def test_load_config_rejects_infinite_max_task_timeout(self) -> None:
        # 旧的 `<= 0` 检查会放过 inf，悄悄关掉上限（codex 5457b713 MF2）。
        with patch.dict(os.environ, {"AF_SANDBOX_MAX_TASK_TIMEOUT_SECONDS": "inf"}):
            with self.assertRaises(ValueError):
                load_config()

    def test_load_config_rejects_nan_max_task_timeout(self) -> None:
        with patch.dict(os.environ, {"AF_SANDBOX_MAX_TASK_TIMEOUT_SECONDS": "nan"}):
            with self.assertRaises(ValueError):
                load_config()

    def test_load_config_rejects_non_finite_execution_timeout(self) -> None:
        for raw in ("inf", "nan"):
            with self.subTest(raw=raw):
                with patch.dict(os.environ, {"AF_SANDBOX_EXECUTION_TIMEOUT": raw}):
                    with self.assertRaises(ValueError):
                        load_config()

    def test_companion_millis_equal_default_passes(self) -> None:
        env = {
            "AF_SANDBOX_MAX_TASK_TIMEOUT_SECONDS": "1800",
            "AF_SANDBOX_MAX_TASK_TIMEOUT_MILLIS": "1800000",
        }
        with patch.dict(os.environ, env):
            self.assertEqual(load_config().max_task_timeout_seconds, 1800.0)

    def test_companion_millis_equal_override_passes(self) -> None:
        env = {
            "AF_SANDBOX_MAX_TASK_TIMEOUT_SECONDS": "1200",
            "AF_SANDBOX_MAX_TASK_TIMEOUT_MILLIS": "1200000",
        }
        with patch.dict(os.environ, env):
            self.assertEqual(load_config().max_task_timeout_seconds, 1200.0)

    def test_companion_millis_fractional_seconds_exact_passes(self) -> None:
        # 十进制精确等价：小数秒不得有浮点误差漏洞（0.1 类的二进制误差
        # 不能造成误报失败）。执行超时一并调低，保持在上限之内。
        env = {
            "AF_SANDBOX_MAX_TASK_TIMEOUT_SECONDS": "1.5",
            "AF_SANDBOX_MAX_TASK_TIMEOUT_MILLIS": "1500",
            "AF_SANDBOX_EXECUTION_TIMEOUT": "1.5",
        }
        with patch.dict(os.environ, env):
            self.assertEqual(load_config().max_task_timeout_seconds, 1.5)

    def test_companion_millis_mismatch_fails_fast(self) -> None:
        for millis in ("1799999", "1800001", "1800000.5"):
            with self.subTest(millis=millis):
                env = {
                    "AF_SANDBOX_MAX_TASK_TIMEOUT_SECONDS": "1800",
                    "AF_SANDBOX_MAX_TASK_TIMEOUT_MILLIS": millis,
                }
                with patch.dict(os.environ, env):
                    with self.assertRaises(ValueError):
                        load_config()

    def test_companion_millis_non_positive_fails_fast(self) -> None:
        for millis in ("0", "-1000"):
            with self.subTest(millis=millis):
                env = {
                    "AF_SANDBOX_MAX_TASK_TIMEOUT_SECONDS": "1800",
                    "AF_SANDBOX_MAX_TASK_TIMEOUT_MILLIS": millis,
                }
                with patch.dict(os.environ, env):
                    with self.assertRaises(ValueError):
                        load_config()

    def test_companion_millis_non_finite_fails_fast(self) -> None:
        for millis in ("inf", "nan"):
            with self.subTest(millis=millis):
                env = {
                    "AF_SANDBOX_MAX_TASK_TIMEOUT_SECONDS": "1800",
                    "AF_SANDBOX_MAX_TASK_TIMEOUT_MILLIS": millis,
                }
                with patch.dict(os.environ, env):
                    with self.assertRaises(ValueError):
                        load_config()

    def test_companion_millis_non_numeric_fails_fast(self) -> None:
        for seconds, millis in (("1800", "abc"), ("xyz", "1800000")):
            with self.subTest(seconds=seconds, millis=millis):
                env = {
                    "AF_SANDBOX_MAX_TASK_TIMEOUT_SECONDS": seconds,
                    "AF_SANDBOX_MAX_TASK_TIMEOUT_MILLIS": millis,
                }
                with patch.dict(os.environ, env):
                    with self.assertRaises(ValueError):
                        load_config()

    def test_companion_millis_absent_still_permitted_for_dev(self) -> None:
        # 没有发布绑定的开发/测试环境继续可用；发布环境的「必须携带」由
        # 发布绑定提交里的 compose 契约测试强制（codex a1b749ad），
        # 不由这里的强制存在性检查负责。
        minimal_env = {
            "AF_SANDBOX_IMAGE": os.environ["AF_SANDBOX_IMAGE"],
            # 260814 scheduler-03：clear=True 会清掉模块级 strict-release 固定，
            # 而默认 local-image-id 模式拒绝 digest 引用；最小环境必须显式
            # 带上校验模式。
            "AF_SANDBOX_IMAGE_VERIFY_MODE": "strict-release",
            "AF_SANDBOX_MAX_TASK_TIMEOUT_SECONDS": "1200",
        }
        with patch.dict(os.environ, minimal_env, clear=True):
            self.assertEqual(load_config().max_task_timeout_seconds, 1200.0)

    def test_binding_seam_mismatch_error_names_both_release_keys(self) -> None:
        # compose 契约测试复用 validate_max_task_timeout_binding；失败信息
        # 必须只看报错就能定位。
        with self.assertRaises(ValueError) as raised:
            validate_max_task_timeout_binding("1800", "999")
        message = str(raised.exception)
        self.assertIn("AF_SANDBOX_MAX_TASK_TIMEOUT_MILLIS", message)
        self.assertIn("AF_SANDBOX_MAX_TASK_TIMEOUT_SECONDS", message)
        self.assertIn("999", message)


if __name__ == "__main__":
    unittest.main()
