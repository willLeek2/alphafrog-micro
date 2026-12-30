"""预装平台脚本的清单与摘要。

预装平台脚本（两个数据集装载器、规则分仓回测记账辅助库、五个有界包装器模块）从「每任务拷进容器」
改为「构建期预装进运行镜像 /opt/alphafrog/sandbox-platform/」。本模块是
清单与摘要的唯一实现，供两侧共用：

* 构建期：``docker_build.sh`` 通过本文件的命令行入口把清单写到
  ``.runtime-build/platform-scripts.json``、算出整体摘要，并作为 OCI 标签
  ``com.alphafrog.runtime.platformScriptsDigest`` 写进镜像；
* 服务启动期：``app/runtime_image_verify.py`` 用同一个函数对服务自身
  ``app/`` 目录算摘要，与镜像标签比对，不一致就拒绝启动；
* 构建期冒烟（``scripts/smoke_runtime_image.py``）逐个核对镜像内文件的
  sha256 与清单是否一致。

摘要算法（构建脚本、镜像内重算与服务启动期调用的是同一个函数，所以三处
按构造一致）：按文件名排序，逐个拼一行 ``文件名:sha256十六进制\\n``
（十六进制不带前缀），把所有行按 UTF-8 编码拼接后整体取一次 sha256，
输出带 ``sha256:`` 前缀（与 lockDigest / librarySetDigest 等既有摘要同形态）。

文件定位规则：目录布局有两种——服务仓库里七个文件平铺在 ``app/`` 下；
镜像里装载器在顶层、包装器五个模块在 ``app/`` 子目录。本模块对每个文件
先找 ``<root>/<文件名>``，再找 ``<root>/app/<文件名>``，两种布局都支持。

只依赖 Python 标准库：构建机的 python3 与镜像内的解释器都要能直接运行。
"""

from __future__ import annotations

import argparse
import hashlib
import json
import re
import sys
from pathlib import Path
from typing import Dict, List, Optional, Tuple

# 预装平台脚本文件名（两个数据集装载器、规则分仓回测记账辅助库、五个有界包装器）。
# 顺序不参与摘要，摘要按文件名排序。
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

# 镜像内包装器模块所在的子目录名（服务仓库布局里没有这一层）。
PLATFORM_APP_SUBDIR = "app"

# PEP 503 包名归一：连续的连字符/下划线/点归成一个连字符再转小写。
# 与 scripts/runtime_image_inventory.py 的 normalize_package_name 同一规则；
# 那边服务于构建期清单，本实现服务于运行期（config 解析预装清单、
# sandbox_runner 请求库名归一、runtime_environment 名称比较）。
_PEP503_RUN_RE = re.compile(r"[-_.]+")


def normalize_package_name(name: str) -> str:
    """PEP 503 归一：``[-_.]+`` 折叠为单个 ``-`` 再小写；非法输入报错。

    只用于「身份比较」与配置解析；wire 上的 ``package_apis[].name`` 与
    模块名（``alphafrog_finance``）保持原样，不做归一。
    """
    if not isinstance(name, str) or not name.strip():
        raise ValueError(
            "package name must be a non-empty string (got %r)" % (name,)
        )
    normalized = _PEP503_RUN_RE.sub("-", name.strip()).lower()
    if not normalized or set(normalized) == {"-"}:
        raise ValueError("package name %r normalizes to nothing" % (name,))
    return normalized


def _locate_platform_script(root: Path, name: str) -> Path:
    """在 root 下定位一个平台脚本：先平铺、再 ``app/`` 子目录。"""
    flat = root / name
    if flat.is_file():
        return flat
    nested = root / PLATFORM_APP_SUBDIR / name
    if nested.is_file():
        return nested
    raise FileNotFoundError(
        "platform script %r not found under %s (tried %s and %s); the "
        "preinstalled platform layout requires it at either location"
        % (name, root, flat, nested)
    )


def platform_scripts_manifest(app_dir: str | Path) -> List[Dict[str, str]]:
    """预装平台脚本的清单：[{"name": 文件名, "sha256": 64 位小写十六进制}]。

    按文件名排序，保证清单与摘要与目录遍历顺序无关。
    """
    root = Path(app_dir)
    entries: List[Dict[str, str]] = []
    for name in PLATFORM_SCRIPT_NAMES:
        path = _locate_platform_script(root, name)
        digest = hashlib.sha256(path.read_bytes()).hexdigest()
        entries.append({"name": name, "sha256": digest})
    entries.sort(key=lambda entry: entry["name"])
    return entries


def _combined_digest(entries: List[Dict[str, str]]) -> str:
    """对已排好序的清单取整体摘要（清单与摘要的唯一算法实现）。"""
    combined = "".join(
        "%s:%s\n" % (entry["name"], entry["sha256"]) for entry in entries
    )
    return "sha256:" + hashlib.sha256(combined.encode("utf-8")).hexdigest()


def platform_scripts_digest(app_dir: str | Path) -> str:
    """预装平台脚本的整体摘要，形如 ``sha256:<64 位小写十六进制>``。

    计算方式见模块 docstring；构建脚本、镜像内重算与服务启动期共用
    本函数，摘要按构造一致。
    """
    return _combined_digest(platform_scripts_manifest(app_dir))


def write_platform_scripts_manifest(
    app_dir: str | Path, output_path: str | Path
) -> Tuple[str, str]:
    """把清单写成 JSON 文件，返回 ``(文件路径, 整体摘要)``。

    docker_build.sh 在阶段 2 构建前调用：清单 ``COPY`` 进镜像供启动期审计
    与构建期冒烟逐文件核对，摘要写进 OCI 标签。
    """
    entries = platform_scripts_manifest(app_dir)
    digest = _combined_digest(entries)
    output = Path(output_path)
    output.parent.mkdir(parents=True, exist_ok=True)
    with output.open("w", encoding="utf-8") as handle:
        json.dump(entries, handle, ensure_ascii=False, indent=2, sort_keys=True)
        handle.write("\n")
    return str(output), digest


def build_arg_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        prog="platform_manifest.py",
        description=(
            "计算预装平台脚本清单与整体摘要。默认把摘要打到"
            "stdout；--manifest-out 同时写出清单 JSON；--expected-digest 给出"
            "期望摘要时不一致则以非零码退出（fail-closed）。"
        ),
    )
    parser.add_argument(
        "--app-dir",
        required=True,
        help=(
            "平台脚本所在目录：服务仓库的 app/ 目录（七个文件平铺）或镜像内"
            " /opt/alphafrog/sandbox-platform（装载器在顶层、包装器在 app/ 子目录）"
        ),
    )
    parser.add_argument(
        "--manifest-out",
        help="把清单 JSON 写到该路径（可选）",
    )
    parser.add_argument(
        "--expected-digest",
        help="期望的整体摘要（sha256:<64hex>）；给出时不一致即退出非零（可选）",
    )
    return parser


def main(argv: Optional[List[str]] = None) -> int:
    args = build_arg_parser().parse_args(argv)
    try:
        if args.manifest_out:
            _, digest = write_platform_scripts_manifest(
                args.app_dir, args.manifest_out
            )
        else:
            digest = platform_scripts_digest(args.app_dir)
    except (OSError, FileNotFoundError) as exc:
        print("platform_manifest: error: %s" % exc, file=sys.stderr)
        return 1
    if args.expected_digest:
        if args.expected_digest != digest:
            print(
                "platform_manifest: digest MISMATCH: expected %s, computed %s "
                "(the preinstalled platform scripts do not match the manifest "
                "this build attests; fail-closed)." % (args.expected_digest, digest),
                file=sys.stderr,
            )
            return 1
        print("platform_manifest: digest verified: %s" % digest)
        return 0
    print(digest)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
