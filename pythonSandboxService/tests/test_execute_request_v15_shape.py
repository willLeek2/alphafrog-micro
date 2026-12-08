"""ExecuteRequest 的 V1.5 需求 02 第七步 15 字段形态契约测试（不碰存储，任何环境都运行）。

钉住三条契约：

1. 创建请求＝幂等键（operation_id + request_fingerprint，同有同无）+ 核心运行参数，
   共 15 个字段；主数据集编号从 dataset_ids 首项推出（primary_dataset_id）。
2. 老网关滚动发布兼容：28 字段旧形态请求体被模型接受，13 个多余键直接忽略，
   15 个保留字段的值与对应的新形态完全相等（两个模型对象相等）。
3. 指纹格式：必须带 ``sha256:`` 前缀且是 64 位小写十六进制；缺前缀、大写、
   少一位都是参数错误（pydantic ValidationError，端点上变成 422）。
"""

from __future__ import annotations

import hashlib
import os
import sys
import types
import unittest

from pydantic import ValidationError

# app.config.load_config() 在导入阶段运行，要求合法的镜像引用（D15 发布绑定）；
# 本文件不碰 Docker，给一个能通过校验的开发用引用即可。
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

from app.models import ExecuteRequest  # noqa: E402


OPERATION_ID = "run-compat:call-1:1"
FINGERPRINT = "sha256:" + hashlib.sha256(b"print(1)").hexdigest()


def new_form(code: str = "print(1)", fingerprint: str = FINGERPRINT) -> ExecuteRequest:
    """15 字段新形态的最小请求。"""
    return ExecuteRequest(
        dataset_ids=["ds-1"],
        code=code,
        libraries=["numpy"],
        timeout_seconds=60.0,
        resource_class="STANDARD",
        operation_id=OPERATION_ID,
        request_fingerprint=fingerprint,
        memory_limit_bytes=512 * 1024 * 1024,
    )


def legacy_form() -> dict:
    """28 字段旧形态请求体：新形态的 15 个保留字段加上 13 个已删除的旧键。

    保留字段的值与 new_form() 一一对应（旧网关一直把 dataset_id 设成
    dataset_ids 首项、把 timeout_millis 换算成 timeout_seconds）。
    """
    payload = new_form().model_dump()
    payload.update(
        {
            # dataset_id 恒等于 dataset_ids[0]
            "dataset_id": "ds-1",
            "files": ["data.csv", "meta.json"],
            "estimated_rows": 100,
            "estimated_bytes": 2048,
            "file_count": 2,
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
    return payload


class FifteenFieldShapeTests(unittest.TestCase):
    """15 字段形态本身的行为。"""

    def test_primary_dataset_id_is_first_entry(self) -> None:
        request = new_form()
        self.assertEqual(request.primary_dataset_id, "ds-1")
        # 不带数据集的请求（纯计算 / 只读工作区）：主数据集为 None。
        no_dataset = ExecuteRequest(code="print(1)")
        self.assertIsNone(no_dataset.primary_dataset_id)
        self.assertIsNone(no_dataset.dataset_ids)

    def test_operation_id_and_fingerprint_must_pair(self) -> None:
        with self.assertRaises(ValidationError):
            ExecuteRequest(code="print(1)", operation_id=OPERATION_ID)
        with self.assertRaises(ValidationError):
            ExecuteRequest(code="print(1)", request_fingerprint=FINGERPRINT)

    def test_memory_limit_must_be_positive_when_given(self) -> None:
        with self.assertRaises(ValidationError):
            ExecuteRequest(code="print(1)", memory_limit_bytes=0)
        with self.assertRaises(ValidationError):
            ExecuteRequest(code="print(1)", memory_limit_bytes=-1)
        # 缺省合法：create_task 会按资源档位补配置默认值。
        self.assertIsNone(ExecuteRequest(code="print(1)").memory_limit_bytes)

    def test_collect_artifacts_requires_positive_cap(self) -> None:
        with self.assertRaises(ValidationError):
            ExecuteRequest(code="print(1)", collect_artifacts=True)
        ok = ExecuteRequest(
            code="print(1)", collect_artifacts=True, collect_artifact_max_bytes=1024
        )
        self.assertTrue(ok.collect_artifacts)

    def test_header_only_csvs_normalize_when_no_dataset(self) -> None:
        request = ExecuteRequest(
            code="print(1)", paths_dataset_csv="dataset_id,source_path\n"
        )
        self.assertIsNone(request.paths_dataset_csv)


class LegacyGatewayCompatTests(unittest.TestCase):
    """老网关 28 字段形态的滚动发布兼容。"""

    def test_legacy_body_is_accepted_and_equals_new_form(self) -> None:
        # 13 个多余键被忽略；15 个保留字段的值一一对应，两个模型对象相等。
        self.assertEqual(
            ExecuteRequest.model_validate(legacy_form()),
            new_form(),
        )

    def test_legacy_body_keeps_workspace_identity(self) -> None:
        payload = legacy_form()
        payload.update(
            {
                "run_id": "run-compat",
                "workspace_id": "0e8f9c1e-1111-2222-3333-444455556666",
                "workspace_generation": "1",
            }
        )
        request = ExecuteRequest.model_validate(payload)
        self.assertEqual(request.run_id, "run-compat")
        self.assertEqual(request.workspace_id, "0e8f9c1e-1111-2222-3333-444455556666")
        self.assertEqual(request.workspace_generation, "1")
        # 操作号内嵌的 run id 与 run_id 一致，校验器放行。
        self.assertEqual(request.primary_dataset_id, "ds-1")


class FingerprintFormatTests(unittest.TestCase):
    """指纹格式是幂等键的一部分：严格小写 + sha256: 前缀。"""

    def test_valid_lowercase_prefixed_fingerprint_accepted(self) -> None:
        request = new_form()
        self.assertEqual(request.request_fingerprint, FINGERPRINT)

    def test_missing_prefix_is_rejected(self) -> None:
        with self.assertRaises(ValidationError):
            new_form(fingerprint="a" * 64)

    def test_uppercase_hex_is_rejected(self) -> None:
        with self.assertRaises(ValidationError):
            new_form(fingerprint="sha256:" + "A" * 64)

    def test_short_digest_is_rejected(self) -> None:
        with self.assertRaises(ValidationError):
            new_form(fingerprint="sha256:" + "a" * 63)

    def test_wrong_algorithm_prefix_is_rejected(self) -> None:
        with self.assertRaises(ValidationError):
            new_form(fingerprint="md5:" + "a" * 64)


if __name__ == "__main__":
    unittest.main()
