from __future__ import annotations

import hashlib
import json
import logging
import os
import tempfile
from pathlib import Path
from typing import Any, List, Optional

from .models import ExecutionEnvironment, SandboxPackageApi
from .platform_manifest import normalize_package_name
from .runtime_image_verify import get_runtime_image_platform_facts
from .security import container_copy


logger = logging.getLogger(__name__)


# 260808-finance-methodspec-v5 work package D: single-source generator for the
# runtime environment snapshot. Both the workdir/runtime-environment.json file
# and the HTTP execution_environment field MUST derive from the same
# ExecutionEnvironment instance returned here. This module is the proto
# authoritative source for environmentId / imageDigest / librarySetDigest /
# packageApis; downstream consumers must NOT recompute these values.
#
# 镜像预装：librarySetDigest / packageApis /
# inventoryComplete 不再进容器扫描（容器内包列表扫描与 import 探针已删），
# 改从启动期核对并缓存的镜像标签取（app/runtime_image_verify，零容器交互）。
# 镜像内容在
# 服务生命周期内不变（AF_SANDBOX_IMAGE 是不可变 Image ID），任务期只核对容器
# 实际镜像 ID 与启动期核对过的配置镜像一致；不一致按现有失败路径处理——环境
# 事实按「未知」上报（inventory_complete=False + 空 package_apis），由 Java 侧
# FinanceEnvironmentVerifier 判 ACTUAL_PACKAGE_INVENTORY_INCOMPLETE。

def _canonical_bytes(data: Any) -> bytes:
    """Stable JSON encoding: sorted keys, no whitespace, UTF-8."""
    return json.dumps(
        data, sort_keys=True, separators=(",", ":"), ensure_ascii=False
    ).encode("utf-8")


def _sha256_hex_digest(data: bytes) -> str:
    return "sha256:" + hashlib.sha256(data).hexdigest()


SUPPORTED_PACKAGE_API_NAMES = frozenset({"alphafrog_finance"})

# 支持集的归一形态：与标签里的 wire 名比较时两侧都先过 PEP 503 归一
# （与 config 预装清单解析、sandbox_runner 请求库名归一共用同一实现）。
_NORMALIZED_SUPPORTED = frozenset(
    normalize_package_name(name) for name in SUPPORTED_PACKAGE_API_NAMES
)


def _inspect_container_image_digest(container_id: str) -> str:
    """Best-effort Docker SDK inspect for the running container's image digest.

    Returns the `sha256:...` digest if the SDK is importable and the inspect
    succeeds. Returns "" on any failure (SDK missing, container missing,
    unexpected image format). Callers must NOT silently substitute a fake
    value; an empty digest combined with inventory_complete=False signals
    "environment facts unknown" to downstream consumers.
    """
    if not container_id or container_id == "unknown":
        return ""
    client = None
    try:
        import docker

        client = docker.from_env()
        container = client.containers.get(container_id)
        container.reload()
        image = container.attrs.get("Image") or ""
        if isinstance(image, str) and image.startswith("sha256:"):
            return image
        logger.warning(
            "RUNTIME_ENVIRONMENT_IMAGE_DIGEST_UNEXPECTED container=%s image=%r",
            container_id, image,
        )
        return ""
    except Exception as exc:
        logger.warning(
            "RUNTIME_ENVIRONMENT_DOCKER_INSPECT_FAILED container=%s error=%s",
            container_id, exc,
        )
        return ""
    finally:
        if client is not None:
            try:
                client.close()
            except Exception:
                pass


def collect_runtime_environment(
    *,
    container_id: str,
    session: Any = None,
) -> ExecutionEnvironment:
    """Single-source generator for the runtime environment snapshot.

    Both the workdir runtime-environment.json file and the HTTP
    execution_environment field MUST come from the same ExecutionEnvironment
    instance returned here. Callers should:
      1. env = collect_runtime_environment(container_id=...)
      2. write_runtime_environment_json(task_workspace, env)
      3. surface env on the HTTP ExecuteResult
    Three places, one ExecutionEnvironment instance — never recomputed.

    镜像预装后的数据来源：
      - ``image_digest``：仍是容器实际镜像的 Docker API 读取（不是容器内命令）；
      - ``library_set_digest`` / ``package_apis``：启动期从镜像标签核对并缓存的
        事实（``app/runtime_image_verify.get_runtime_image_platform_facts``）；
      - ``inventory_complete``：标签可解析且包含 ``alphafrog_finance``（按
        PEP 503 归一比较，wire 名不变）且 apiVersion 非空，并且容器实际镜像
        与启动期核对过的配置镜像一致。

    ``session`` 参数保留以兼容既有调用方（动态安装路径等），现在环境采集
    不再与容器会话交互。镜像不一致（或无启动期缓存）时按现有失败路径处理：
    环境事实按未知上报（空摘要 / 空 package_apis / inventory_complete=False），
    image_digest 仍如实携带容器实际值。
    """
    image_digest = _inspect_container_image_digest(container_id)
    facts = get_runtime_image_platform_facts()
    image_id = image_digest.removeprefix("sha256:") if image_digest else ""
    facts_usable = (
        facts is not None
        and bool(image_id)
        and image_id == facts.image_id
    )
    if not facts_usable:
        if facts is not None and image_id:
            logger.warning(
                "RUNTIME_ENVIRONMENT_IMAGE_MISMATCH container=%s "
                "actual_image=%s startup_verified_image=%s — 环境事实按未知处理"
                "（inventory_complete=False），请核对 AF_SANDBOX_IMAGE 配置",
                container_id, image_digest, facts.image_id,
            )
        library_set_digest = ""
        package_apis: List[SandboxPackageApi] = []
        inventory_complete = False
    else:
        library_set_digest = facts.library_set_digest
        package_apis = sorted(
            (
                SandboxPackageApi(
                    name=item["name"],
                    version=item["version"],
                    api_version=item["apiVersion"],
                )
                for item in facts.package_apis
            ),
            key=lambda pkg: pkg.name,
        )
        inventory_complete = any(
            normalize_package_name(pkg.name) in _NORMALIZED_SUPPORTED
            and bool(pkg.api_version)
            for pkg in package_apis
        )

    snapshot = {
        "image_digest": image_digest,
        "library_set_digest": library_set_digest,
        "package_apis": [
            {
                "name": pkg.name,
                "version": pkg.version,
                "api_version": pkg.api_version,
            }
            for pkg in package_apis
        ],
    }
    environment_id = _sha256_hex_digest(_canonical_bytes(snapshot))

    return ExecutionEnvironment(
        environment_id=environment_id,
        image_digest=image_digest,
        library_set_digest=library_set_digest,
        package_apis=package_apis,
        inventory_complete=inventory_complete,
    )


def write_runtime_environment_json(
    task_workspace: str, env: ExecutionEnvironment
) -> str:
    """Persist the ExecutionEnvironment snapshot on the **service** filesystem.

    The service host's <task_workspace>/runtime-environment.json is an ops
    audit copy only — user code inside the execution container reads from a
    SEPARATE file written via write_runtime_environment_to_container (the
    service host's filesystem is not visible inside the running sandbox
    container; only volumes explicitly mounted are shared, and the python-
    sandbox-service compose does not mount the sandbox workdir into the
    execution container).

    Use write_runtime_environment_to_container for the runtime-visible
    file that user code actually consults. This helper is kept for ops
    audit / debugging on the service host.
    """
    os.makedirs(task_workspace, exist_ok=True)
    path = os.path.join(task_workspace, "runtime-environment.json")
    payload = json.dumps(
        env.model_dump(mode="json"), indent=2, sort_keys=True
    )
    with open(path, "w", encoding="utf-8") as fp:
        fp.write(payload)
    return path


def write_runtime_environment_to_container(
    session: Any,
    env: ExecutionEnvironment,
    dest_path: str,
) -> str:
    """Serialize env and push it into the execution container via the
    non-root staging path (container_copy → docker ``put_archive``).

    Spec §8 L1019 (codex rework 2026-08-08 22:49): the runtime-environment.json
    that user code (e.g., report()) reads MUST live inside the execution
    container, not on the service host's filesystem. The two have independent
    /sandbox roots — the service's local /sandbox/runtime-environment.json
    is invisible to a Python subprocess inside the container. This helper
    serializes the ExecutionEnvironment to JSON, drops it onto a local
    tempfile, and asks the llm-sandbox session to copy that file into the
    container at dest_path. The tempfile is cleaned up regardless of outcome.

    Returns dest_path so callers can chain it (e.g., echo into log lines).
    Raises whatever the non-root copy path raises; callers may catch and
    downgrade to a warning if best-effort, but Spec §8 treats the container
    file as the runtime-visible single source of truth for environmentId.
    """
    payload = env.model_dump(mode="json")
    temp_path: Optional[str] = None
    try:
        with tempfile.NamedTemporaryFile(
            "w", encoding="utf-8", delete=False, suffix=".json",
        ) as handle:
            json.dump(payload, handle, indent=2, sort_keys=True, ensure_ascii=False)
            temp_path = handle.name
        # Non-root copy path (grace review): llm-sandbox copy_to_runtime
        # ends with a root chown; container_copy stages the file as the
        # container user with no root exec.
        container_copy.copy_file_to_container(session, temp_path, dest_path)
        return dest_path
    finally:
        if temp_path is not None:
            Path(temp_path).unlink(missing_ok=True)


__all__ = [
    "collect_runtime_environment",
    "write_runtime_environment_json",
    "write_runtime_environment_to_container",
]
