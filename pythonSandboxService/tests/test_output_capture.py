"""Tests for ``app.output_capture``.

Finance results are ordinary stdout. These tests cover UTF-8 reassembly
across chunk boundaries and the stdout byte cap. They do not classify
intercept prefixes.

Run: ``cd pythonSandboxService && python3 -m unittest tests.test_output_capture -v``
"""

from __future__ import annotations

import importlib
import unittest


class OutputCaptureTest(unittest.TestCase):
    """Behavioral contract for ``app.output_capture``."""

    def setUp(self) -> None:
        self.capture = importlib.import_module("app.output_capture")

    def test_utf8_split_across_chunk_boundaries_reassembles_byte_exact(self) -> None:
        """Multi-byte characters split across read chunk boundaries must be
        reassembled without corruption."""
        text = "金融计算结果通道必须按字节无损重组"
        raw = text.encode("utf-8")
        self.assertEqual(len(raw), 3 * len(text))  # every char is 3 bytes

        decoder = self.capture.IncrementalUtf8Decoder()
        parts = []
        chunk_size = 5  # not a multiple of 3 -> cuts through codepoints
        for start in range(0, len(raw), chunk_size):
            parts.append(decoder.feed(raw[start : start + chunk_size]))
        parts.append(decoder.flush())

        reassembled = "".join(parts)
        for part in parts:
            self.assertNotIn(
                "\ufffd",
                part,
                "partial codepoint must be buffered, never replaced/corrupted",
            )
        self.assertEqual(reassembled, text)
        self.assertEqual(reassembled.encode("utf-8"), raw)

    def test_bounded_ordinary_stdout_keeps_original_bytes_when_under_cap(self) -> None:
        payload = '{"sourceResolverToolCallId":"call-1"}'
        raw = (
            b"line-one\n"
            + payload.encode("utf-8")
            + b"\n"
            + b"line-two\n"
        )
        bounded, truncated = self.capture.bounded_ordinary_stdout(raw, 10**9)
        self.assertFalse(truncated)
        self.assertEqual(bounded, raw)

    def test_bounded_ordinary_stdout_caps_bytes_without_reordering(self) -> None:
        raw = b"A" * 300 + b"\n" + b'{"v":1}\n' + b"B" * 50 + b"\n"
        cap = 100
        bounded, truncated = self.capture.bounded_ordinary_stdout(raw, cap)
        self.assertTrue(truncated)
        self.assertEqual(bounded, raw[:cap])
        self.assertEqual(len(bounded), cap)

    def test_json_print_bytes_stay_in_stdout(self) -> None:
        json_line = b'{"schemaVersion":"1","value":1.0}\n'
        raw = b"before\n" + json_line + b"after\n"
        bounded, truncated = self.capture.bounded_ordinary_stdout(raw, 10**9)
        self.assertFalse(truncated)
        self.assertEqual(bounded, raw)
        self.assertIn(json_line, bounded)


if __name__ == "__main__":
    unittest.main()
