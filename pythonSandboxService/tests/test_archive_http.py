"""对象存储短期链接的标准库访问。"""

from __future__ import annotations

import io
import unittest
from unittest import mock
from urllib.error import HTTPError

from app.archive_http import ArchiveHttpError, delete_object, get_bytes, put_bytes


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
            put_bytes("https://example.test/object", b"abc")
        request = opener.call_args[0][0]
        self.assertEqual(request.method, "PUT")
        self.assertEqual(request.data, b"abc")

    def test_get_returns_bytes(self):
        with mock.patch("urllib.request.urlopen", return_value=_FakeResponse(b"xyz")):
            self.assertEqual(get_bytes("https://example.test/object"), b"xyz")

    def test_delete_ignores_missing_object(self):
        error = HTTPError(
            "https://example.test/object", 404, "missing", hdrs=None, fp=io.BytesIO(b"")
        )
        with mock.patch("urllib.request.urlopen", side_effect=error):
            delete_object("https://example.test/object")

    def test_delete_raises_other_failures(self):
        error = HTTPError(
            "https://example.test/object", 403, "denied", hdrs=None, fp=io.BytesIO(b"no")
        )
        with mock.patch("urllib.request.urlopen", side_effect=error):
            with self.assertRaises(ArchiveHttpError):
                delete_object("https://example.test/object")


if __name__ == "__main__":
    unittest.main()
