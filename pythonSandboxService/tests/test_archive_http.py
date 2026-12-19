"""对象存储短期链接的标准库访问。"""

from __future__ import annotations

import io
import tempfile
import unittest
from pathlib import Path
from unittest import mock
from urllib.error import HTTPError

from app.archive_http import (
    ArchiveHttpError,
    ArchivePrefixRejected,
    ArchiveProtocolRejected,
    delete_object,
    download_to_file,
    put_file,
)

ALLOWED_URL = "https://example.test/alphafrog-sandbox-v1/object"
VIRTUAL_HOST_ALLOWED = (
    "https://bucket.oss-cn-beijing.aliyuncs.com/alphafrog-sandbox-v1/run-1.tgz"
)


class _FakeResponse:
    def __init__(self, payload: bytes = b"", status: int = 200):
        self._payload = payload
        self.status = status

    def read(self, n: int = -1) -> bytes:
        if n is None or n < 0:
            data = self._payload
            self._payload = b""
            return data
        data = self._payload[:n]
        self._payload = self._payload[n:]
        return data

    def __enter__(self):
        return self

    def __exit__(self, exc_type, exc, tb):
        return False


class ArchiveHttpTest(unittest.TestCase):
    def test_put_file_streams_gzip_content_type(self):
        with tempfile.NamedTemporaryFile(delete=False) as tmp:
            tmp.write(b"abc")
            tmp.flush()
            path = Path(tmp.name)
        self.addCleanup(path.unlink, missing_ok=True)
        with mock.patch("urllib.request.urlopen", return_value=_FakeResponse()) as opener:
            put_file(ALLOWED_URL, path)
        request = opener.call_args[0][0]
        self.assertEqual(request.method, "PUT")
        self.assertEqual(request.get_header("Content-type"), "application/gzip")
        self.assertEqual(request.get_header("Content-length"), "3")

    def test_download_to_file_writes_bytes(self):
        dest = Path(tempfile.mkstemp()[1])
        self.addCleanup(dest.unlink, missing_ok=True)
        with mock.patch("urllib.request.urlopen", return_value=_FakeResponse(b"xyz")):
            written = download_to_file(VIRTUAL_HOST_ALLOWED, dest, max_bytes=100)
        self.assertEqual(written, 3)
        self.assertEqual(dest.read_bytes(), b"xyz")

    def test_download_to_file_enforces_byte_cap(self):
        dest = Path(tempfile.mkstemp()[1])
        self.addCleanup(dest.unlink, missing_ok=True)
        with mock.patch("urllib.request.urlopen", return_value=_FakeResponse(b"abcdef")):
            with self.assertRaises(ArchiveHttpError):
                download_to_file(VIRTUAL_HOST_ALLOWED, dest, max_bytes=3)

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
        dummy = Path("/tmp/does-not-need-to-exist-for-prefix-check")
        for url in rejected_urls:
            with self.subTest(url=url):
                with mock.patch("urllib.request.urlopen") as opener:
                    with self.assertRaises(ArchivePrefixRejected):
                        put_file(url, dummy)
                    opener.assert_not_called()
                    with self.assertRaises(ArchivePrefixRejected):
                        download_to_file(url, dummy, max_bytes=10)
                    opener.assert_not_called()
                    with self.assertRaises(ArchivePrefixRejected):
                        delete_object(url)
                    opener.assert_not_called()

    def test_rejects_non_http_protocol_without_http(self):
        dummy = Path("/tmp/does-not-need-to-exist-for-protocol-check")
        rejected_urls = (
            "file:///alphafrog-sandbox-v1/object",
            "ftp://example.test/alphafrog-sandbox-v1/object",
        )
        for url in rejected_urls:
            with self.subTest(url=url):
                with mock.patch("urllib.request.urlopen") as opener:
                    with self.assertRaises(ArchiveProtocolRejected):
                        put_file(url, dummy)
                    opener.assert_not_called()
                    with self.assertRaises(ArchiveProtocolRejected):
                        download_to_file(url, dummy, max_bytes=10)
                    opener.assert_not_called()
                    with self.assertRaises(ArchiveProtocolRejected):
                        delete_object(url)
                    opener.assert_not_called()


if __name__ == "__main__":
    unittest.main()
