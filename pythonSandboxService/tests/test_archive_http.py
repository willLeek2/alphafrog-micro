"""对象存储短期链接的标准库访问。"""

from __future__ import annotations

import io
import unittest
from unittest import mock
from urllib.error import HTTPError

from app.archive_http import (
    ArchiveHttpError,
    ArchivePrefixRejected,
    delete_object,
    get_bytes,
    put_bytes,
)

ALLOWED_URL = "https://example.test/alphafrog-sandbox-v1/object"
VIRTUAL_HOST_ALLOWED = (
    "https://bucket.oss-cn-beijing.aliyuncs.com/alphafrog-sandbox-v1/run-1.tgz"
)


class _FakeResponse:
    def __init__(self, payload: bytes = b"", status: int = 200):
        self._payload = payload
        self.status = status

    def read(self) -> bytes:
        return self._payload

    def __enter__(self):
        return self

    def __exit__(self, exc_type, exc, tb):
        return False


class ArchiveHttpTest(unittest.TestCase):
    def test_put_sends_payload(self):
        with mock.patch("urllib.request.urlopen", return_value=_FakeResponse()) as opener:
            put_bytes(ALLOWED_URL, b"abc")
        request = opener.call_args[0][0]
        self.assertEqual(request.method, "PUT")
        self.assertEqual(request.data, b"abc")

    def test_get_returns_bytes(self):
        with mock.patch("urllib.request.urlopen", return_value=_FakeResponse(b"xyz")):
            self.assertEqual(get_bytes(VIRTUAL_HOST_ALLOWED), b"xyz")

    def test_delete_ignores_missing_object(self):
        error = HTTPError(
            ALLOWED_URL, 404, "missing", hdrs=None, fp=io.BytesIO(b"")
        )
        with mock.patch("urllib.request.urlopen", side_effect=error):
            delete_object(ALLOWED_URL)

    def test_delete_raises_other_failures(self):
        error = HTTPError(
            ALLOWED_URL, 403, "denied", hdrs=None, fp=io.BytesIO(b"no")
        )
        with mock.patch("urllib.request.urlopen", side_effect=error):
            with self.assertRaises(ArchiveHttpError):
                delete_object(ALLOWED_URL)

    def test_put_get_delete_reject_out_of_prefix_without_http(self):
        rejected_urls = (
            "https://bucket.oss-cn-beijing.aliyuncs.com/alphafrog-rag/secret.md",
            "https://bucket.oss-cn-beijing.aliyuncs.com/alphafrog-sandbox-v1-evil/x",
        )
        for url in rejected_urls:
            with self.subTest(url=url):
                with mock.patch("urllib.request.urlopen") as opener:
                    with self.assertRaises(ArchivePrefixRejected):
                        put_bytes(url, b"abc")
                    opener.assert_not_called()
                    with self.assertRaises(ArchivePrefixRejected):
                        get_bytes(url)
                    opener.assert_not_called()
                    with self.assertRaises(ArchivePrefixRejected):
                        delete_object(url)
                    opener.assert_not_called()


if __name__ == "__main__":
    unittest.main()
