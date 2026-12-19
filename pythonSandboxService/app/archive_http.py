"""用标准库访问对象存储短期链接：只上传、下载、删除单个对象。"""

from __future__ import annotations

import logging
import urllib.error
import urllib.request
from pathlib import Path
from urllib.parse import unquote, urlparse

from app.archive_pack import STREAM_CHUNK_BYTES

logger = logging.getLogger(__name__)

ALLOWED_OBJECT_PREFIX = "alphafrog-sandbox-v1/"
ALLOWED_URL_SCHEMES = frozenset({"http", "https"})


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


class ArchiveProtocolRejected(Exception):
    def __init__(self, url: str):
        super().__init__(f"短期链接只允许 http 或 https: {url}")
        self.url = url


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
    parsed = urlparse(url)
    if parsed.scheme.lower() not in ALLOWED_URL_SCHEMES:
        raise ArchiveProtocolRejected(url)
    path = unquote(parsed.path or "")
    if path.startswith("/"):
        path = path[1:]
    require_allowed_object_key(path)


def put_file(url: str, path: Path, content_type: str = "application/gzip") -> None:
    _require_allowed_url(url)
    size = path.stat().st_size
    with path.open("rb") as body:
        request = urllib.request.Request(
            url,
            data=body,
            method="PUT",
            headers={"Content-Type": content_type, "Content-Length": str(size)},
        )
        _open(request)


def download_to_file(url: str, dest: Path, *, max_bytes: int) -> int:
    _require_allowed_url(url)
    request = urllib.request.Request(url, method="GET")
    written = 0
    with urllib.request.urlopen(request, timeout=600) as response, dest.open("wb") as out:
        while True:
            chunk = response.read(STREAM_CHUNK_BYTES)
            if not chunk:
                break
            written += len(chunk)
            if written > max_bytes:
                raise ArchiveHttpError(
                    413, f"下载对象超过上限 {max_bytes} 字节"
                )
            out.write(chunk)
    return written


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
