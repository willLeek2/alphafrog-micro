"""用标准库访问对象存储短期链接：只上传、下载、删除单个对象。"""

from __future__ import annotations

import urllib.error
import urllib.request


class ArchiveHttpError(Exception):
    def __init__(self, status: int, reason: str):
        super().__init__(f"对象存储 HTTP {status}: {reason}")
        self.status = status
        self.reason = reason


def put_bytes(url: str, payload: bytes, content_type: str = "application/gzip") -> None:
    request = urllib.request.Request(
        url,
        data=payload,
        method="PUT",
        headers={"Content-Type": content_type, "Content-Length": str(len(payload))},
    )
    _open(request)


def get_bytes(url: str) -> bytes:
    request = urllib.request.Request(url, method="GET")
    with urllib.request.urlopen(request, timeout=600) as response:
        return response.read()


def delete_object(url: str) -> None:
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
