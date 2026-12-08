"""D14 (Q-14)：生产默认拒绝没有操作号的 create（PostgreSQL 存储版）。

默认 config.allow_create_without_operation_id 为 False：没有操作号（或只有
空白）的 create 一律 400，库不落任何记录。显式设置
AF_SANDBOX_ALLOW_CREATE_WITHOUT_OPERATION_ID=true 只用于注明是非生产的
夹具（没有操作号索引、没有幂等恢复）。带号 create 不受开关影响：幂等判定
由存储包按操作号 + 指纹 + 请求内容做出；无号 create 不写操作号索引。
V1.5 需求 02 第七步删除了 capacity_units 校验与六个规范字段必填规则。

存储包由 tests/store_test_base.StoreTestBase 注入 app.main.task_store，
未设置 AF_SANDBOX_STORE_TEST_DSN 时整个类干净跳过。端点协程用 asyncio.run
直接调用，不起 TestClient 的 lifespan（本机没有 Docker）。
"""

from __future__ import annotations

import asyncio
import dataclasses
import hashlib
import os
import sys
import types
import unittest
from unittest.mock import patch

os.environ.setdefault(
    "AF_SANDBOX_IMAGE",
    "registry.local/alphafrog/runtime@sha256:" + "a" * 64,
)
# 260814 scheduler-03：默认校验模式 local-image-id 只接受裸 sha256:<64hex>，
# 本测试用 digest 引用，按 test_main_d13_error_surface 同款方式固定
# strict-release 模式。
os.environ.setdefault("AF_SANDBOX_IMAGE_VERIFY_MODE", "strict-release")

llm_sandbox = types.ModuleType("llm_sandbox")
llm_sandbox.SandboxSession = object
llm_sandbox_exceptions = types.ModuleType("llm_sandbox.exceptions")
llm_sandbox_exceptions.SandboxTimeoutError = TimeoutError
sys.modules.setdefault("llm_sandbox", llm_sandbox)
sys.modules.setdefault("llm_sandbox.exceptions", llm_sandbox_exceptions)

from fastapi import HTTPException  # noqa: E402

from app import main  # noqa: E402
from app.models import ExecuteRequest, TaskStatus  # noqa: E402
from tests.store_test_base import StoreTestBase  # noqa: E402


class MainD14OperationIdGateTest(StoreTestBase):
    def setUp(self) -> None:
        super().setUp()
        # 本套件固定生产默认：无号 create 被拒。
        self.config_patch = patch.object(
            main,
            "config",
            dataclasses.replace(main.config, allow_create_without_operation_id=False),
        )
        self.config_patch.start()
        self.addCleanup(self.config_patch.stop)

    # ------------------------------------------------------------------ #
    # 辅助方法
    # ------------------------------------------------------------------ #

    def keyed_request(self, code: str = "print(1)") -> ExecuteRequest:
        """带幂等键的 15 字段形态请求；指纹是带前缀的合法占位。"""
        operation_id = "run-1:call-1:1"
        return ExecuteRequest(
            dataset_ids=["dataset-1"],
            code=code,
            operation_id=operation_id,
            request_fingerprint=(
                "sha256:" + hashlib.sha256(f"{operation_id}:{code}".encode("utf-8")).hexdigest()
            ),
            resource_class="STANDARD",
            memory_limit_bytes=512 * 1024 * 1024,
            timeout_seconds=60.0,
        )

    def keyless_request(self) -> ExecuteRequest:
        return ExecuteRequest(
            dataset_ids=["dataset-1"],
            code="print(1)",
            resource_class="STANDARD",
            memory_limit_bytes=512 * 1024 * 1024,
            timeout_seconds=60.0,
        )

    def task_count(self) -> int:
        return self.fetchone("SELECT count(*) FROM alphafrog_sandbox_task")[0]

    # ------------------------------------------------------------------ #
    # 用例
    # ------------------------------------------------------------------ #

    def test_production_rejects_create_without_operation_id(self) -> None:
        with self.assertRaises(HTTPException) as raised:
            asyncio.run(main.create_task(self.keyless_request()))
        self.assertEqual(raised.exception.status_code, 400)
        self.assertIn("operation_id is required", str(raised.exception.detail))
        self.assertEqual(self.task_count(), 0)

    def test_production_rejects_whitespace_only_operation_id(self) -> None:
        request = self.keyless_request()
        request.operation_id = "   "
        with self.assertRaises(HTTPException) as raised:
            asyncio.run(main.create_task(request))
        self.assertEqual(raised.exception.status_code, 400)
        self.assertIn("operation_id is required", str(raised.exception.detail))
        self.assertEqual(self.task_count(), 0)

    def test_keyed_create_still_succeeds_and_indexes_operation(self) -> None:
        response = asyncio.run(main.create_task(self.keyed_request()))
        self.assertTrue(response.task_id)
        lookup = asyncio.run(main.get_task_by_operation_id("run-1:call-1:1"))
        self.assertTrue(lookup.found)
        self.assertEqual(lookup.task_id, response.task_id)
        self.assertEqual(self.store.get(response.task_id).status, TaskStatus.QUEUED)

    # V1.5 需求 02 第七步删除了 capacity_units 校验（排队名额的权威计数在
    # 存储包按 QUEUED 行数统计，与容量单位字段无关），钉住该校验的用例
    # test_compat_flag_does_not_bypass_keyed_units_validation 一并删除。

    def test_explicit_non_production_flag_allows_keyless_create(self) -> None:
        with patch.object(
            main,
            "config",
            dataclasses.replace(main.config, allow_create_without_operation_id=True),
        ):
            response = asyncio.run(main.create_task(self.keyless_request()))
        self.assertTrue(response.task_id)
        # 无号 create 不写操作号索引，任务本身照常落库（排队中）。
        self.assertEqual(self.store.get(response.task_id).status, TaskStatus.QUEUED)
        lookup = asyncio.run(main.get_task_by_operation_id("run-1:call-1:1"))
        self.assertFalse(lookup.found)

    def test_keyless_create_without_dataset_is_accepted(self) -> None:
        """V1.5 需求 02 第六步：请求不再要求带数据集，纯计算任务可以直接登记。

        请求只带代码与资源档位、不带任何数据集，另附一份只有表头的路径 CSV；
        校验器把表头 CSV 归一化成 None，任务照常落库排队。
        """
        request = ExecuteRequest(
            code="print(1)",
            resource_class="STANDARD",
            memory_limit_bytes=512 * 1024 * 1024,
            timeout_seconds=60.0,
            paths_dataset_csv="dataset_id,source_path,dest_path\n",
        )
        self.assertIsNone(request.dataset_ids)
        self.assertIsNone(request.primary_dataset_id)
        self.assertIsNone(request.paths_dataset_csv)
        with patch.object(
            main,
            "config",
            dataclasses.replace(main.config, allow_create_without_operation_id=True),
        ):
            response = asyncio.run(main.create_task(request))
        self.assertTrue(response.task_id)
        task = self.store.get(response.task_id)
        self.assertEqual(task.status, TaskStatus.QUEUED)
        self.assertIsNone(task.request.primary_dataset_id)


if __name__ == "__main__":
    unittest.main()
