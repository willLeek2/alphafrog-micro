"""库名归一的两处实现共用同一规则（PEP 503）。

请求里的库名（``pandas>=2``）先剥离版本约束再归一，归一结果用来判断是否
属于镜像预装库、决定要不要在任务期安装；配置里的预装清单（环境变量
AF_SANDBOX_PREINSTALLED_LIBRARIES）用同一规则归一，两边才能对得上。
"""
from __future__ import annotations

import os
import sys
import types
import unittest

os.environ.setdefault("AF_SANDBOX_IMAGE", "sha256:" + "ab" * 32)
os.environ.setdefault("AF_SANDBOX_IMAGE_ALLOW_DEV_TAG", "true")
# 不真连 llm_sandbox：用桩模块占位（与 test_security_package 同做法）
if "llm_sandbox" not in sys.modules:
    _llm_sandbox = types.ModuleType("llm_sandbox")
    _llm_sandbox.SandboxSession = object
    sys.modules["llm_sandbox"] = _llm_sandbox
    _llm_sandbox_exceptions = types.ModuleType("llm_sandbox.exceptions")
    _llm_sandbox_exceptions.SandboxTimeoutError = TimeoutError
    sys.modules["llm_sandbox.exceptions"] = _llm_sandbox_exceptions

from app.config import _normalize_preinstalled_library  # noqa: E402
from app.sandbox_runner import _normalize_library_name  # noqa: E402


class RequestLibraryNameNormalizationTest(unittest.TestCase):
    def test_version_specifier_is_stripped_before_normalizing(self) -> None:
        for raw in ("pandas>=2", "pandas==2.2.3", "pandas<3", "pandas!=2.0", "pandas~=2.1", "pandas[excel]"):
            with self.subTest(raw=raw):
                self.assertEqual("pandas", _normalize_library_name(raw))

    def test_pep503_equivalences_match_preinstalled_list(self) -> None:
        # ``-`` / ``_`` / ``.`` 等价再小写：与 config 预装清单的归一结果相同。
        for raw in ("AlphaFrog_Finance", "alphafrog-finance", "ALPHAFROG.FINANCE"):
            with self.subTest(raw=raw):
                self.assertEqual("alphafrog-finance", _normalize_library_name(raw))
                self.assertEqual(
                    _normalize_preinstalled_library(raw), _normalize_library_name(raw)
                )

    def test_entry_without_name_normalizes_to_empty_string(self) -> None:
        # 版本约束前没有库名：归一得到空串（不等于任何预装库），调用方据此把
        # 原条目交给安装步骤按无法安装处理；这里不抛异常。
        for raw in (">=2", "  <=3  ", "=="):
            with self.subTest(raw=raw):
                self.assertEqual("", _normalize_library_name(raw))

    def test_config_side_rejects_blank_entry_at_startup(self) -> None:
        # 配置侧（预装清单）不剥离版本约束——清单里本就该写裸库名；对空白或
        # 只剩分隔符的条目是启动失败关闭。
        for raw in ("", "   ", "-._"):
            with self.subTest(raw=raw):
                with self.assertRaises(ValueError) as ctx:
                    _normalize_preinstalled_library(raw)
                self.assertIn("AF_SANDBOX_PREINSTALLED_LIBRARIES", str(ctx.exception))


if __name__ == "__main__":
    unittest.main()
