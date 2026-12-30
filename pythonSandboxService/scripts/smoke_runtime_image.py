#!/usr/bin/env python3
# === work-package-H (ccqwen) ===
"""Runtime image smoke gate (MethodSpec V5 Spec §12, round-2 R2-1).

Asserts, INSIDE the target interpreter:

* ``import alphafrog_finance`` succeeds;
* ``alphafrog_finance.__version__ == "1.0.0"``;
* ``alphafrog_finance.__api_version__ == "1.0"``;
* the three frozen method specs exist VERBATIM (methodId ->
  methodVersion + specDigest), loaded through
  ``alphafrog_finance.reporting._method_specs`` (in-package static metadata);
* the 18 public metric functions import as callables.

docker_build.sh runs this script post-build via ``docker run`` against the
built image, once under the image's SYSTEM python and once under the compat
venv (``/sandbox/.sandbox-venv/bin/python``); any non-zero exit fails the
build CLOSED. The same assertions therefore guard both interpreters.

The pure-logic core ``verify_runtime_metadata`` operates on fabricated
metadata (no import of the real distribution) and is unit-tested in
tests/test_build_runtime_manifest.py. The expected triples are FROZEN
contract values (Spec §6 / work package A canonical JSON) -- they are public
method identities, not secrets; diagnostics stay within §18 discipline
(method ids, versions and digests only, never content).
"""

from __future__ import annotations

import argparse
import contextlib
import hashlib
import io
import json
import os
import re
import sys
import warnings
from typing import Any, Dict, List, Mapping, Optional, Tuple

# Frozen distribution metadata (Spec §6 / Spec §12 R2-1).
EXPECTED_VERSION = "1.0.0"
EXPECTED_API_VERSION = "1.0"

# === 镜像预装 ==========================================================
# 预装平台脚本目录与清单在镜像内的固定路径（docker_build.sh COPY 进来）。
# CLI 参数可以覆盖（宿主机单元测试用），默认值就是镜像内路径。
PLATFORM_DIR = "/opt/alphafrog/sandbox-platform"
PLATFORM_MANIFEST_PATH = "/opt/alphafrog/build/platform-scripts.json"

# 八个预装平台脚本：装载器两个和规则分仓回测记账辅助库在顶层，包装器五个在 app/ 子目录。
# 与 app/platform_manifest.py 的 PLATFORM_SCRIPT_NAMES 保持一致。
PLATFORM_SCRIPT_NAMES: Tuple[str, ...] = (
    "af_dataset_loader.py",
    "af_backtest_ledger.py",
    "dataset_manifest.py",
    "__init__.py",
    "output_capture.py",
    "bounded_exec_wrapper.py",
    "capture_reader.py",
    "payload_contract.py",
)

# import 名与文件名的对应：装载器是顶层模块，包装器是 app 包成员。
PLATFORM_IMPORT_NAMES: Tuple[str, ...] = (
    "af_dataset_loader",
    "af_backtest_ledger",
    "dataset_manifest",
    "app",
    "app.output_capture",
    "app.bounded_exec_wrapper",
    "app.capture_reader",
    "app.payload_contract",
)
# === 镜像预装结束 ======================================================

# Frozen method identities: methodId -> {"methodVersion", "specDigest"}.
# The specDigests are the work-package-A canonical digests of the three
# method specs (cagr / annualized_volatility / sharpe_ratio).
EXPECTED_METRIC_FUNCTIONS: Tuple[str, ...] = (
    "ah_premium",
    "annualized_volatility",
    "cagr",
    "cb_daily_return",
    "cb_premium",
    "dividend_yield",
    "drawdown_sortino_calmar",
    "dupont_roe",
    "etf_adj_return",
    "forward_pe_peg",
    "free_float_turnover",
    "fund_accum_nav_return",
    "index_pe_pb",
    "moving_average",
    "price_momentum",
    "price_to_book",
    "rolling_pe",
    "sharpe",
)

EXPECTED_BINDINGS: Dict[str, Dict[str, str]] = {
    "finance.growth.cagr": {
        "methodVersion": "1.0.0",
        "specDigest": (
            "sha256:cff05d88e83b787478edfd0252c414ded02b8236b9b1032126f5cd51c4d7b25e"
        ),
    },
    "finance.risk.annualized_volatility": {
        "methodVersion": "1.0.0",
        "specDigest": (
            "sha256:2843745f0c4903083430ef0b4eef6be253b09a4c014c28decbf5884466f0d668"
        ),
    },
    "finance.risk.sharpe_ratio": {
        "methodVersion": "1.0.0",
        "specDigest": (
            "sha256:fccc1f0f9264dc90730f7a3b6a35abce2c6f2884c79a3e3b9ce0a7190058db90"
        ),
    },
}


def verify_runtime_metadata(
    version: Any,
    api_version: Any,
    bindings: Optional[Mapping[str, Any]],
) -> List[str]:
    """Verify fabricated/loaded runtime metadata against the frozen contract.

    Returns the list of problem strings; an EMPTY list means the smoke gate
    passes. ``bindings`` is a mapping methodId -> {"methodVersion",
    "specDigest"} (or ``None`` when ``_method_specs`` could not be loaded,
    which is itself a problem). Every frozen binding must exist VERBATIM:
    a wrong methodVersion or specDigest is a problem, a missing methodId is
    a problem. Extra bindings beyond the frozen three are not a smoke concern.
    """
    problems: List[str] = []
    if version != EXPECTED_VERSION:
        problems.append(
            "alphafrog_finance.__version__ is %r, expected %r"
            % (version, EXPECTED_VERSION)
        )
    if api_version != EXPECTED_API_VERSION:
        problems.append(
            "alphafrog_finance.__api_version__ is %r, expected %r"
            % (api_version, EXPECTED_API_VERSION)
        )
    if bindings is None:
        problems.append(
            "method specs are unavailable "
            "(alphafrog_finance.reporting._method_specs failed)"
        )
    else:
        for method_id in sorted(EXPECTED_BINDINGS):
            expected = EXPECTED_BINDINGS[method_id]
            actual = bindings.get(method_id)
            if not isinstance(actual, Mapping):
                problems.append("missing method binding %r" % method_id)
                continue
            for field in ("methodVersion", "specDigest"):
                if actual.get(field) != expected[field]:
                    problems.append(
                        "method binding %r field %r is %r, expected %r (verbatim)"
                        % (method_id, field, actual.get(field), expected[field])
                    )
    return problems


def _locate_platform_file(platform_dir: str, name: str) -> Optional[str]:
    """在预装目录下定位一个平台脚本：先顶层、再 app/ 子目录（镜像布局）。"""
    nested = name in {
        "__init__.py",
        "output_capture.py",
        "bounded_exec_wrapper.py",
        "capture_reader.py",
        "payload_contract.py",
    }
    path = os.path.join(platform_dir, "app", name) if nested else os.path.join(
        platform_dir, name
    )
    return path if os.path.isfile(path) else None


def verify_platform_scripts(
    platform_dir: str, manifest_path: str
) -> List[str]:
    """构建期冒烟：预装文件与清单逐个比对 sha256（fail-closed）。

    清单（platform-scripts.json，docker_build.sh 用 app/platform_manifest.py
    在宿主侧生成）是 ``[{"name", "sha256"}]`` 数组；任何缺文件、摘要不一致、
    清单缺失或形状不对都作为 problem 返回，调用方据此让构建失败。
    """
    problems: List[str] = []
    try:
        with open(manifest_path, "r", encoding="utf-8") as handle:
            entries = json.load(handle)
    except (OSError, ValueError) as exc:
        return [
            "platform manifest %s unreadable: %s: %s"
            % (manifest_path, type(exc).__name__, exc)
        ]
    if not isinstance(entries, list) or len(entries) != len(PLATFORM_SCRIPT_NAMES):
        return [
            "platform manifest %s must be a JSON array of exactly %d entries"
            % (manifest_path, len(PLATFORM_SCRIPT_NAMES))
        ]
    seen: Dict[str, str] = {}
    for entry in entries:
        if (
            not isinstance(entry, dict)
            or set(entry) != {"name", "sha256"}
            or not isinstance(entry["name"], str)
            or not isinstance(entry["sha256"], str)
        ):
            problems.append(
                "platform manifest entry malformed: %r" % (entry,)
            )
            continue
        seen[entry["name"]] = entry["sha256"]
    if sorted(seen) != sorted(PLATFORM_SCRIPT_NAMES):
        problems.append(
            "platform manifest names %r != expected %r"
            % (sorted(seen), sorted(PLATFORM_SCRIPT_NAMES))
        )
        return problems
    for name in sorted(PLATFORM_SCRIPT_NAMES):
        path = _locate_platform_file(platform_dir, name)
        if path is None:
            problems.append(
                "missing preinstalled platform script %r under %s" % (name, platform_dir)
            )
            continue
        with open(path, "rb") as handle:
            actual = hashlib.sha256(handle.read()).hexdigest()
        if actual != seen[name]:
            problems.append(
                "platform script %r digest mismatch: manifest %s, file %s"
                % (name, seen[name], actual)
            )
    return problems


def verify_platform_imports(platform_dir: str) -> List[str]:
    """构建期冒烟：从预装目录把 7 个平台模块各 import 一次。

    import 后核对 ``__file__`` 确实落在预装目录下——同进程里被其它路径
    遮蔽（或解释器根本找不到预装目录）都会在这里失败关闭。
    """
    import importlib

    problems: List[str] = []
    platform_real = os.path.realpath(platform_dir)
    sys.path.insert(0, platform_dir)
    try:
        for module_name in PLATFORM_IMPORT_NAMES:
            try:
                module = importlib.import_module(module_name)
            except Exception as exc:
                problems.append(
                    "cannot import %r from the preinstalled platform dir %s: "
                    "%s: %s" % (module_name, platform_dir, type(exc).__name__, exc)
                )
                continue
            module_file = getattr(module, "__file__", None)
            if not module_file:
                problems.append(
                    "module %r resolved without a source file (shadowed?)"
                    % module_name
                )
            elif not os.path.realpath(module_file).startswith(platform_real):
                problems.append(
                    "module %r resolved OUTSIDE the preinstalled platform dir: "
                    "%s" % (module_name, module_file)
                )
    finally:
        sys.path.remove(platform_dir)
    return problems


def verify_metric_functions(module: Any) -> List[str]:
    """Confirm the 18 public metric functions import as callables."""
    problems: List[str] = []
    for name in EXPECTED_METRIC_FUNCTIONS:
        function = getattr(module, name, None)
        if function is None or not callable(function):
            problems.append(
                "alphafrog_finance is missing callable %r" % name
            )
    return problems


MPL_SMOKE_DIR = "/tmp/alphafrog-mpl-smoke"
MPL_SMOKE_MIN_BYTES = 256
_GLYPH_MISSING_RE = re.compile(
    r"glyph.*missing|missing from font|does not have a glyph",
    re.IGNORECASE,
)


def verify_matplotlib_chart_smoke() -> List[str]:
    """Write a Chinese-title chart as png/jpg; called only from ``main()``.

    Host unit tests drive ``verify_runtime_metadata`` without fonts; this
    helper is intentionally not used there. ``docker_build.sh`` runs the
    smoke script as uid 10000 / gid 10001.
    """
    problems: List[str] = []
    import matplotlib  # noqa: PLC0415 -- image-only chart smoke

    matplotlib.use("Agg")

    def _dpi_value(raw: Any) -> Any:
        try:
            return float(raw)
        except (TypeError, ValueError):
            return raw

    if _dpi_value(matplotlib.rcParams["figure.dpi"]) != 240:
        problems.append(
            "figure.dpi is %r, expected 240" % matplotlib.rcParams["figure.dpi"]
        )
    if _dpi_value(matplotlib.rcParams["savefig.dpi"]) != 240:
        problems.append(
            "savefig.dpi is %r, expected 240" % matplotlib.rcParams["savefig.dpi"]
        )
    if matplotlib.rcParams["axes.unicode_minus"] is True:
        problems.append("axes.unicode_minus is True, expected False")
    if problems:
        return problems

    import matplotlib.pyplot as plt  # noqa: PLC0415 -- after Agg + rc checks

    os.makedirs(MPL_SMOKE_DIR, exist_ok=True)
    png_path = os.path.join(MPL_SMOKE_DIR, "smoke.png")
    jpg_path = os.path.join(MPL_SMOKE_DIR, "smoke.jpg")
    stderr_buf = io.StringIO()
    with warnings.catch_warnings(record=True) as caught:
        warnings.simplefilter("always")
        with contextlib.redirect_stderr(stderr_buf):
            fig, ax = plt.subplots()
            ax.plot([0, 1, 2], [1.0, -1.5, 0.25], label="累计收益")
            ax.set_title("中文标题测试")
            ax.legend()
            fig.savefig(png_path)
            fig.savefig(jpg_path)
            plt.close(fig)
    combined = stderr_buf.getvalue() + "\n" + "\n".join(
        str(item.message) for item in caught
    )
    if _GLYPH_MISSING_RE.search(combined):
        problems.append("glyph missing warning: %s" % combined.strip())
    for path in (png_path, jpg_path):
        if not os.path.isfile(path):
            problems.append("chart file missing: %s" % path)
            continue
        size = os.path.getsize(path)
        if size < MPL_SMOKE_MIN_BYTES:
            problems.append("chart file tiny (%d bytes): %s" % (size, path))
    return problems


def load_installed_metadata() -> Tuple[Any, Any, Optional[Dict[str, Any]], Any]:
    """Import the installed distribution and collect the smoke inputs.

    Returns ``(version, api_version, bindings, module)``. ``bindings`` is
    ``None`` when ``_method_specs`` cannot be loaded; the import itself
    raising is handled by the caller.
    """
    import alphafrog_finance  # noqa: PLC0415 -- intentional in-image import

    version = getattr(alphafrog_finance, "__version__", None)
    api_version = getattr(alphafrog_finance, "__api_version__", None)
    bindings: Optional[Dict[str, Any]]
    try:
        from alphafrog_finance.reporting import (  # noqa: PLC0415
            _method_specs,
        )

        bindings = {
            method_id: dict(spec) for method_id, spec in _method_specs().items()
        }
    except Exception:
        bindings = None
    return version, api_version, bindings, alphafrog_finance


def main(argv: Optional[List[str]] = None) -> int:
    parser = argparse.ArgumentParser(
        prog="smoke_runtime_image.py",
        description=(
            "Smoke gate for the AlphaFrog runtime image (Spec §12 R2-1): "
            "verifies alphafrog_finance metadata, the three frozen method "
            "specs VERBATIM, and that the 18 public metric functions import, "
            "plus the preinstalled platform scripts: import each of the seven modules "
            "from the preinstall dir and compare every file's sha256 against "
            "platform-scripts.json. Exits non-zero on any problem "
            "(fail-closed)."
        ),
    )
    parser.add_argument(
        "--platform-dir",
        default=PLATFORM_DIR,
        help="预装平台脚本目录（默认镜像内 %s；宿主机测试可覆盖）" % PLATFORM_DIR,
    )
    parser.add_argument(
        "--platform-manifest",
        default=PLATFORM_MANIFEST_PATH,
        help="预装清单 JSON 路径（默认镜像内 %s）" % PLATFORM_MANIFEST_PATH,
    )
    args = parser.parse_args(argv)

    interpreter = "%s (%s)" % (sys.executable, sys.version.split()[0])
    try:
        version, api_version, bindings, finance_module = load_installed_metadata()
    except Exception as exc:
        print(
            "smoke FAILED [%s]: cannot import alphafrog_finance: %s"
            % (interpreter, exc),
            file=sys.stderr,
        )
        return 1

    problems = verify_runtime_metadata(version, api_version, bindings)
    problems.extend(verify_metric_functions(finance_module))
    # 预装平台脚本核对（逐文件 sha256 + 逐模块 import）。
    problems.extend(verify_platform_scripts(args.platform_dir, args.platform_manifest))
    problems.extend(verify_platform_imports(args.platform_dir))
    if problems:
        print(
            "smoke FAILED [%s]: %d problem(s):" % (interpreter, len(problems)),
            file=sys.stderr,
        )
        for problem in problems:
            print("smoke FAILED:   - %s" % problem, file=sys.stderr)
        return 1

    # Chart smoke runs only here (not in verify_runtime_metadata) so host
    # unit tests stay font-free. docker_build.sh invokes this script as
    # uid 10000.
    chart_problems = verify_matplotlib_chart_smoke()
    if chart_problems:
        print(
            "smoke FAILED [%s]: %d matplotlib problem(s):"
            % (interpreter, len(chart_problems)),
            file=sys.stderr,
        )
        for problem in chart_problems:
            print("smoke FAILED:   - %s" % problem, file=sys.stderr)
        return 1

    print(
        "smoke OK [%s]: alphafrog_finance %s (apiVersion %s), %d/%d frozen "
        "method specs verbatim, %d metric functions, %d preinstalled "
        "platform scripts verified, matplotlib chart smoke wrote png/jpg"
        % (
            interpreter,
            version,
            api_version,
            len(EXPECTED_BINDINGS),
            len(EXPECTED_BINDINGS),
            len(EXPECTED_METRIC_FUNCTIONS),
            len(PLATFORM_SCRIPT_NAMES),
        )
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
