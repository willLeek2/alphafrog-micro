"""镜像预装：app/platform_manifest.py 的清单、摘要与包名归一测试。

钉住三件事：
1. ``platform_scripts_digest`` 的确定性与算法形状（按文件名排序、
   ``名字:sha256\\n`` 拼接后整体 sha256、带 ``sha256:`` 前缀），以及服务仓库
   平铺布局与镜像内嵌套布局算出同一个摘要；
2. bash 构建侧与 Python 服务侧的一致性：两侧调用同一个实现——这里直接用
   命令行入口（构建期的调用形态）与进程内函数（启动期的调用形态）对真实
   服务 ``app/`` 目录各算一次，要求逐字节相等；
3. ``normalize_package_name`` 的 PEP 503 行为。
"""

from __future__ import annotations

import hashlib
import json
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

SERVICE_ROOT = Path(__file__).resolve().parents[1]
PLATFORM_MANIFEST_SCRIPT = SERVICE_ROOT / "app" / "platform_manifest.py"

# 与 app/platform_manifest.py 保持一致的八件套（测试钉住这份名单本身）。
EXPECTED_NAMES = frozenset(
    {
        "af_dataset_loader.py",
        "af_backtest_ledger.py",
        "dataset_manifest.py",
        "__init__.py",
        "output_capture.py",
        "bounded_exec_wrapper.py",
        "capture_reader.py",
        "payload_contract.py",
    }
)


def _write_platform_layout(root: Path, *, payload: bytes = b"content") -> None:
    """在 root 下物化「服务仓库平铺」布局：八个文件全部直接在 root 里。"""
    root.mkdir(parents=True, exist_ok=True)
    for name in EXPECTED_NAMES:
        (root / name).write_bytes(payload + name.encode("utf-8"))


def _write_nested_layout(root: Path, *, payload: bytes = b"content") -> None:
    """在 root 下物化「镜像内嵌套」布局：装载器在顶层，包装器在 app/ 子目录。"""
    nested_names = {
        "__init__.py",
        "output_capture.py",
        "bounded_exec_wrapper.py",
        "capture_reader.py",
        "payload_contract.py",
    }
    root.mkdir(parents=True, exist_ok=True)
    (root / "app").mkdir(exist_ok=True)
    for name in EXPECTED_NAMES:
        target = root / "app" / name if name in nested_names else root / name
        target.write_bytes(payload + name.encode("utf-8"))


class NormalizePackageNameTest(unittest.TestCase):
    def test_pep503_vectors(self):
        from app.platform_manifest import normalize_package_name

        vectors = {
            "numpy": "numpy",
            "DuckDB": "duckdb",
            "alphafrog_finance": "alphafrog-finance",
            "alphafrog-finance": "alphafrog-finance",
            "Foo.Bar": "foo-bar",
            "foo...bar": "foo-bar",
            "  pandas  ": "pandas",
        }
        for raw, expected in vectors.items():
            with self.subTest(raw=raw):
                self.assertEqual(expected, normalize_package_name(raw))

    def test_invalid_names_rejected(self):
        from app.platform_manifest import normalize_package_name

        for bad in ("", "   ", None, "---", ".", 42):
            with self.subTest(bad=bad):
                with self.assertRaises(ValueError):
                    normalize_package_name(bad)


class PlatformScriptsManifestTest(unittest.TestCase):
    def test_manifest_lists_exactly_the_eight_platform_scripts(self):
        from app.platform_manifest import (
            PLATFORM_SCRIPT_NAMES,
            platform_scripts_manifest,
        )

        self.assertEqual(8, len(PLATFORM_SCRIPT_NAMES))
        self.assertEqual(EXPECTED_NAMES, set(PLATFORM_SCRIPT_NAMES))
        # 真实服务仓库本身就是一份平铺布局：清单必须完整覆盖八个文件。
        entries = platform_scripts_manifest(SERVICE_ROOT / "app")
        self.assertEqual(
            sorted(EXPECTED_NAMES), [entry["name"] for entry in entries]
        )
        for entry in entries:
            self.assertRegex(entry["sha256"], r"^[0-9a-f]{64}$")

    def test_missing_script_fails_closed(self):
        from app.platform_manifest import platform_scripts_manifest

        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            _write_platform_layout(root)
            (root / "payload_contract.py").unlink()
            with self.assertRaises(FileNotFoundError):
                platform_scripts_manifest(root)

    def test_flat_and_nested_layouts_yield_the_same_digest(self):
        from app.platform_manifest import platform_scripts_digest

        with tempfile.TemporaryDirectory() as tmp:
            flat_root = Path(tmp) / "flat"
            nested_root = Path(tmp) / "nested"
            _write_platform_layout(flat_root)
            _write_nested_layout(nested_root)
            self.assertEqual(
                platform_scripts_digest(flat_root),
                platform_scripts_digest(nested_root),
            )


class PlatformScriptsDigestTest(unittest.TestCase):
    def test_digest_is_deterministic_and_matches_manual_computation(self):
        from app.platform_manifest import platform_scripts_digest

        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            _write_platform_layout(root)
            first = platform_scripts_digest(root)
            second = platform_scripts_digest(root)
            self.assertEqual(first, second)
            self.assertTrue(first.startswith("sha256:"))
            self.assertRegex(first[7:], r"^[0-9a-f]{64}$")

            # 手工按算法重算一遍：按文件名排序，逐行「名字:sha256\n」拼接。
            lines = "".join(
                "%s:%s\n"
                % (
                    name,
                    hashlib.sha256(
                        (root / name).read_bytes()
                    ).hexdigest(),
                )
                for name in sorted(EXPECTED_NAMES)
            )
            expected = "sha256:" + hashlib.sha256(
                lines.encode("utf-8")
            ).hexdigest()
            self.assertEqual(expected, first)

    def test_digest_changes_when_any_script_changes(self):
        from app.platform_manifest import platform_scripts_digest

        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            _write_platform_layout(root)
            before = platform_scripts_digest(root)
            (root / "capture_reader.py").write_bytes(b"tampered")
            after = platform_scripts_digest(root)
            self.assertNotEqual(before, after)


class PlatformManifestCliTest(unittest.TestCase):
    """构建期（docker_build.sh）通过命令行入口调用；服务启动期通过
    进程内函数调用。两条路径必须对同一目录给出同一摘要。"""

    def test_cli_digest_matches_inprocess_digest_on_real_service_app_dir(self):
        from app.platform_manifest import platform_scripts_digest

        expected = platform_scripts_digest(SERVICE_ROOT / "app")
        proc = subprocess.run(
            [
                sys.executable,
                str(PLATFORM_MANIFEST_SCRIPT),
                "--app-dir",
                str(SERVICE_ROOT / "app"),
            ],
            capture_output=True,
            text=True,
            timeout=60,
        )
        self.assertEqual(0, proc.returncode, proc.stderr)
        self.assertEqual(expected, proc.stdout.strip())

    def test_cli_manifest_out_and_expected_digest_gate(self):
        from app.platform_manifest import platform_scripts_manifest

        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp) / "platform"
            _write_platform_layout(root)
            manifest_out = Path(tmp) / "platform-scripts.json"
            proc = subprocess.run(
                [
                    sys.executable,
                    str(PLATFORM_MANIFEST_SCRIPT),
                    "--app-dir",
                    str(root),
                    "--manifest-out",
                    str(manifest_out),
                ],
                capture_output=True,
                text=True,
                timeout=60,
            )
            self.assertEqual(0, proc.returncode, proc.stderr)
            digest = proc.stdout.strip()

            # 清单 JSON 形状：文件名 + sha256，按文件名排序。
            entries = json.loads(manifest_out.read_text(encoding="utf-8"))
            self.assertEqual(
                sorted(EXPECTED_NAMES), [entry["name"] for entry in entries]
            )
            self.assertEqual(platform_scripts_manifest(root), entries)

            # --expected-digest 一致 → 退出零；被篡改的目录 → 非零（fail-closed）。
            ok = subprocess.run(
                [
                    sys.executable,
                    str(PLATFORM_MANIFEST_SCRIPT),
                    "--app-dir",
                    str(root),
                    "--expected-digest",
                    digest,
                ],
                capture_output=True,
                text=True,
                timeout=60,
            )
            self.assertEqual(0, ok.returncode, ok.stderr)

            (root / "output_capture.py").write_bytes(b"drifted")
            bad = subprocess.run(
                [
                    sys.executable,
                    str(PLATFORM_MANIFEST_SCRIPT),
                    "--app-dir",
                    str(root),
                    "--expected-digest",
                    digest,
                ],
                capture_output=True,
                text=True,
                timeout=60,
            )
            self.assertNotEqual(0, bad.returncode)
            self.assertIn("MISMATCH", bad.stderr)


if __name__ == "__main__":
    unittest.main()
