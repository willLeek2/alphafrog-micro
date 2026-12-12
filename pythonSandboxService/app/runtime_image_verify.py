"""Startup verification for the local-image-id image reference mode (260814 scheduler-03).

In ``local-image-id`` mode the service refuses to start unless the configured
``AF_SANDBOX_IMAGE`` (a bare ``sha256:<64hex>`` Image ID) really exists on the
host. The check goes through the mounted Docker socket; a missing image, an
unreachable socket or any query failure fails CLOSED -- the service must not
start with a reference it has not verified.

Optional cross-check: when ``AF_SANDBOX_IMAGE_TAG_CHECK`` is set (a mutable
tag such as ``alphafrog-sandbox-runtime:latest``), the tag is resolved exactly
once at startup and must point to the SAME local Image ID. Task creation never
re-resolves the tag afterwards (the frozen ref comes from config, see
main.create_task).

The verification function takes an injectable docker client so tests can use
a fake client without touching a real Docker daemon; ``build_docker_client``
is the thin production factory used by the lifespan hook.

镜像预装新增 ``verify_runtime_image_platform``：
在 ID 核对之后用同一个客户端 inspect 镜像标签——平台脚本摘要标签必须与服务
自身七个文件一致（不一致拒绝启动），packageApis / librarySetDigest 标签
解析后缓存到进程级 ``RuntimeImagePlatformFacts``，任务期组装
execution_environment 时直接取用，不再进容器执行 pip list / 探针。
"""

from __future__ import annotations

import dataclasses
import json
import logging
import re
from typing import Dict, Optional, Tuple

from .platform_manifest import platform_scripts_digest

logger = logging.getLogger(__name__)

# 镜像预装：运行镜像携带的三个事实标签。
# platformScriptsDigest 由 docker_build.sh 用 app/platform_manifest.py 对七个
# 平台脚本算出；packageApis 是构建期验证过的包 API 事实（wire 形态 JSON 数组，
# 元素 {"name","version","apiVersion"}，name 用模块名 alphafrog_finance）；
# librarySetDigest 是既有标签（已验证的实际库清单摘要）。
PLATFORM_SCRIPTS_LABEL = "com.alphafrog.runtime.platformScriptsDigest"
PACKAGE_APIS_LABEL = "com.alphafrog.runtime.packageApis"
LIBRARY_SET_LABEL = "com.alphafrog.librarySetDigest"

# 与 app/config.py / scripts/af_digest_reference.sh 一致的摘要形态约束。
_SHA256_DIGEST_RE = re.compile(r"^sha256:[0-9a-f]{64}$")


class ImageVerificationError(RuntimeError):
    """Startup refusal: the configured image reference could not be verified."""


@dataclasses.dataclass(frozen=True)
class RuntimeImagePlatformFacts:
    """启动期从运行镜像标签读出并缓存到进程级的平台事实。

    ``image_id`` 是不带 ``sha256:`` 前缀的 64 位镜像 ID（启动期核对过的那个）；
    ``package_apis`` 是标签 JSON 解析后的元素元组（每个元素 name/version/
    apiVersion 三键、均为非空字符串）。任务期组装 execution_environment 时
    直接取用，不再进容器扫描。
    """

    image_id: str
    platform_scripts_digest: str
    library_set_digest: str
    package_apis: Tuple[Dict[str, str], ...]


# 进程级缓存：lifespan 里启动核对通过后写入；任务期只读。
_RUNTIME_IMAGE_PLATFORM_FACTS: Optional[RuntimeImagePlatformFacts] = None


def get_runtime_image_platform_facts() -> Optional[RuntimeImagePlatformFacts]:
    """返回启动期缓存的平台事实；服务未经启动核对（如单测直调）时为 None。"""
    return _RUNTIME_IMAGE_PLATFORM_FACTS


def build_docker_client():
    """Lazily build the Docker SDK client from the environment (DOCKER_HOST etc.).

    Imported lazily so environments without the docker SDK can still run
    config validation and unit tests that never call this factory.
    """
    import docker

    return docker.from_env()


def verify_local_image_id(image_id: str, *, client, tag_check: str = "") -> str:
    """Verify ``image_id`` exists on the host and (optionally) that ``tag_check``
    resolves to the same ID. Returns the frozen image ID on success; raises
    :class:`ImageVerificationError` on ANY failure (fail-closed).

    The ID reported by Docker for the configured reference must be EXACTLY
    equal to the configured ID (both normalized to a bare 64-hex digest):
    a query that succeeds but resolves to a different ID is a verification
    failure, not a pass.

    ``client`` is a docker SDK client (or any object exposing
    ``images.get(ref).id`` and raising ``docker.errors.ImageNotFound`` /
    ``docker.errors.DockerException`` on failure).
    """
    actual_id = _inspect_image_id(image_id, client, description="configured Image ID")
    configured_id = image_id.removeprefix("sha256:")
    if actual_id != configured_id:
        raise ImageVerificationError(
            "Docker resolved the configured reference to Image ID %s, but the "
            "configured value is %s. The actual Image ID must be exactly equal "
            "to the configured one; refusing to start." % (actual_id, image_id)
        )
    if not tag_check:
        logger.info(
            "runtime image verified: local Image ID %s exists on this host",
            image_id,
        )
        return image_id

    tag_id = _inspect_image_id(tag_check, client, description="tag-check reference")
    if tag_id != configured_id:
        raise ImageVerificationError(
            "AF_SANDBOX_IMAGE_TAG_CHECK %r resolves to %s, but the configured "
            "Image ID is %s. The mutable tag no longer points at the verified "
            "image; refusing to start." % (tag_check, tag_id, image_id)
        )
    logger.info(
        "runtime image verified: local Image ID %s exists and tag %s resolves "
        "to the same ID",
        image_id,
        tag_check,
    )
    return image_id


def _inspect_image_id(ref: str, client, *, description: str) -> str:
    try:
        image = client.images.get(ref)
    except ImageVerificationError:
        raise
    except Exception as exc:
        # ImageNotFound (missing image), DockerException/APIError (socket
        # unreachable, daemon down) and any other failure all refuse startup.
        raise ImageVerificationError(
            "Failed to verify %s %r via the Docker socket: %s: %s. "
            "The service refuses to start with an unverified image reference."
            % (description, ref, type(exc).__name__, exc)
        ) from exc
    resolved = getattr(image, "id", None)
    if not resolved:
        raise ImageVerificationError(
            "Docker returned no Image ID for %s %r; refusing to start."
            % (description, ref)
        )
    return resolved.removeprefix("sha256:")


def _inspect_image(ref: str, client, *, description: str):
    """Inspect the image reference through the same fail-closed wrapper used
    for ID verification; returns the docker image object (attrs included)."""
    try:
        return client.images.get(ref)
    except ImageVerificationError:
        raise
    except Exception as exc:
        raise ImageVerificationError(
            "Failed to verify %s %r via the Docker socket: %s: %s. "
            "The service refuses to start with an unverified image reference."
            % (description, ref, type(exc).__name__, exc)
        ) from exc


def _image_labels(image, ref: str) -> Dict[str, str]:
    attrs = getattr(image, "attrs", None) or {}
    config = attrs.get("Config") or {}
    labels = config.get("Labels") if isinstance(config, dict) else None
    if not isinstance(labels, dict):
        logger.warning(
            "RUNTIME_IMAGE_LABELS_UNAVAILABLE image=%s", ref,
        )
        return {}
    return {str(key): str(value) for key, value in labels.items()}


def _parse_package_apis_label(raw: str) -> Tuple[Dict[str, str], ...]:
    """解析 packageApis 标签（wire 形态 JSON 数组），fail-closed。

    每个元素必须是恰好带 name/version/apiVersion 三键的对象且值都是非空
    字符串；任何形状偏差都算标签非法（镜像与服务版本不匹配的一种）。
    """
    document = json.loads(raw)
    if not isinstance(document, list) or not document:
        raise ValueError("label must be a non-empty JSON array")
    entries: list = []
    for item in document:
        if not isinstance(item, dict) or set(item) != {"name", "version", "apiVersion"}:
            raise ValueError(
                "each entry must be an object with exactly name/version/apiVersion"
            )
        for key in ("name", "version", "apiVersion"):
            value = item[key]
            if not isinstance(value, str) or not value.strip():
                raise ValueError("entry field %r must be a non-empty string" % key)
        entries.append(
            {
                "name": item["name"],
                "version": item["version"],
                "apiVersion": item["apiVersion"],
            }
        )
    return tuple(entries)


def verify_runtime_image_platform(
    image_id: str,
    *,
    client,
    app_dir,
) -> RuntimeImagePlatformFacts:
    """启动期核对：镜像里的平台脚本必须与服务自身逐字节同源。

    用与 ``verify_local_image_id`` 同一个 Docker 客户端 inspect 配置的
    ``AF_SANDBOX_IMAGE``：

    1. 读 ``com.alphafrog.runtime.platformScriptsDigest`` 标签，与用
       ``app/platform_manifest.platform_scripts_digest`` 对服务自身 ``app/``
       目录算出的摘要比对——标签缺失、形态非法或不一致都拒绝启动（错误信息
       写明「运行镜像与服务版本不匹配，请用同一提交重建运行镜像」）。这条
       核对替代了原来的「每任务拷贝任务本地副本」安全性：``AF_SANDBOX_IMAGE``
       是不可变 Image ID，启动后镜像内容不变，任务期再核对容器实际镜像 ID
       与配置一致即可信任这里读到的标签。
    2. 读 ``com.alphafrog.runtime.packageApis``（wire 形态 JSON 数组）与
       ``com.alphafrog.librarySetDigest`` 标签，连同镜像 ID 一起缓存到进程级
       ``RuntimeImagePlatformFacts``，供任务期组装 execution_environment
       使用（零容器交互）。

    任何失败都以 :class:`ImageVerificationError` 拒绝启动（fail-closed）。
    成功时返回并缓存平台事实。
    """
    mismatch_prefix = (
        "运行镜像与服务版本不匹配，请用同一提交重建运行镜像"
    )
    image = _inspect_image(image_id, client, description="configured Image ID")
    resolved_id = (getattr(image, "id", None) or "").removeprefix("sha256:")
    if not resolved_id:
        raise ImageVerificationError(
            "Docker returned no Image ID for the configured image %r; "
            "refusing to start." % (image_id,)
        )
    labels = _image_labels(image, image_id)

    digest_label = labels.get(PLATFORM_SCRIPTS_LABEL)
    if not digest_label:
        raise ImageVerificationError(
            "%s：镜像 %s 缺少标签 %s（预装平台脚本摘要）。"
            % (mismatch_prefix, resolved_id, PLATFORM_SCRIPTS_LABEL)
        )
    if not _SHA256_DIGEST_RE.match(digest_label):
        raise ImageVerificationError(
            "%s：标签 %s 形态非法（%r），必须是 sha256:<64 位小写十六进制>。"
            % (mismatch_prefix, PLATFORM_SCRIPTS_LABEL, digest_label)
        )
    local_digest = platform_scripts_digest(app_dir)
    if digest_label != local_digest:
        raise ImageVerificationError(
            "%s：平台脚本摘要不一致——镜像标签 %s，服务自身 %s。"
            % (mismatch_prefix, digest_label, local_digest)
        )

    package_apis_label = labels.get(PACKAGE_APIS_LABEL)
    if not package_apis_label:
        raise ImageVerificationError(
            "%s：镜像 %s 缺少标签 %s（包 API 事实）。"
            % (mismatch_prefix, resolved_id, PACKAGE_APIS_LABEL)
        )
    try:
        package_apis = _parse_package_apis_label(package_apis_label)
    except (ValueError, TypeError) as exc:
        raise ImageVerificationError(
            "%s：标签 %s 不是合法的包 API JSON（%s）。"
            % (mismatch_prefix, PACKAGE_APIS_LABEL, exc)
        ) from exc

    library_set_label = labels.get(LIBRARY_SET_LABEL)
    if not library_set_label or not _SHA256_DIGEST_RE.match(library_set_label):
        raise ImageVerificationError(
            "%s：标签 %s 缺失或形态非法（%r）。"
            % (mismatch_prefix, LIBRARY_SET_LABEL, library_set_label)
        )

    facts = RuntimeImagePlatformFacts(
        image_id=resolved_id,
        platform_scripts_digest=digest_label,
        library_set_digest=library_set_label,
        package_apis=package_apis,
    )
    _cache_runtime_image_platform_facts(facts)
    logger.info(
        "RUNTIME_IMAGE_PLATFORM_VERIFIED image=%s platformScriptsDigest=%s "
        "packageApis=%d 个包 librarySetDigest=%s",
        resolved_id,
        digest_label,
        len(package_apis),
        library_set_label,
    )
    return facts


def _cache_runtime_image_platform_facts(
    facts: RuntimeImagePlatformFacts,
) -> None:
    global _RUNTIME_IMAGE_PLATFORM_FACTS
    _RUNTIME_IMAGE_PLATFORM_FACTS = facts
