"""用标准库访问对象存储短期链接：只上传、下载、删除单个对象。"""

from __future__ import annotations

import logging
import urllib.error
import urllib.request
from urllib.parse import unquote, urlparse

logger = logging.getLogger(__name__)

ALLOWED_OBJECT_PREFIX = "alphafrog-sandbox-v1/"


class ArchiveHttpError(Exception):
    def __init__(self, status: int, reason: str):
        super().__init__(f"对象存储 HTTP {status}: {reason}")
        self.status = status
        self.reason = reason


class ArchivePrefixRejected(Exception):
    def __init__(self, object_key: str):
        super().__init__(
            f"只允许操作 {ALLOWED_OBJECT_PREFIX} 下的对象，且路径不得包含 ..: {object_key}"
        )
        self.object_key = object_key


def require_allowed_object_key(object_key: str) -> None:
    key = object_key or ""
    # 含 ".." 的路径一律拒绝：文件名本身带 ".." 的合法对象也会被拒绝，
    # 换来的是不依赖各对象存储实现路径规范化的差异。
    if not key.startswith(ALLOWED_OBJECT_PREFIX) or ".." in key:
        logger.warning(
            "拒绝越出 %s 前缀的归档对象路径: %s", ALLOWED_OBJECT_PREFIX, object_key
        )
        raise ArchivePrefixRejected(key)


def _require_allowed_url(url: str) -> None:
    path = unquote(urlparse(url).path or "")
    if path.startswith("/"):
        path = path[1:]
    require_allowed_object_key(path)


def put_bytes(url: str, payload: bytes, content_type: str = "application/gzip") -> None:
    _require_allowed_url(url)
    request = urllib.request.Request(
        url,
        data=payload,
        method="PUT",
        headers={"Content-Type": content_type, "Content-Length": str(len(payload))},
    )
    _open(request)


def get_bytes(url: str) -> bytes:
    _require_allowed_url(url)
    request = urllib.request.Request(url, method="GET")
    with urllib.request.urlopen(request, timeout=600) as response:
        return response.read()


def delete_object(url: str) -> None:
    _require_allowed_url(url)
    request = urllib.request.Request(url, method="DELETE")
    try:
        _open(request)
    except ArchiveHttpError as error:
        if error.status == 404:
            return
        raise


def _open(request: urllib.request.Request) -> None:
    try:
        with urllib.request.urlopen(request, timeout=600) as response:
            status = getattr(response, "status", 200)
            if status >= 400:
                raise ArchiveHttpError(status, "对象存储返回失败状态")
    except urllib.error.HTTPError as error:
        body = ""
        try:
            body = error.read().decode("utf-8", errors="replace")[:200]
        except Exception:
            body = ""
        raise ArchiveHttpError(error.code, body or error.reason) from error
