# === work-package-C (ccqwen) ===
"""Tests for the §5.1 finance_record_channel write path (Spec §7.1 steps 7-8,
contract §4.2/§5.1): capture-summary -> snake_case channel mapping, §4.2
bounded-stdout reassembly, and the in-memory envelope assembly.

The wrapper classifies the child's output into in-memory bounded buffers,
reassembles the §4.2 report stream in the container and emits ONE envelope
(``files`` = capture-result.json / stdout / stderr, base64-encoded).  The
host assembles the result with ``finance_channel_from_envelope`` — no
temporary directory, no second reassembly, no per-file verification: the
layout the summary counters imply and the envelope bytes must agree exactly,
or the task fails closed.

The canonical fixture pythonSandboxService/tests/fixtures/finance-record-channel-v1.json
(SHA-256 19559b46…) supplies the record payloads: reassembled lines must be
byte-identical to the fixture's stdoutLines (marker framing restored).

Run from pythonSandboxService/:

    python3 -m unittest tests.test_finance_channel_writepath -v
"""
import base64
import json
import os
import sys
import unittest

_SERVICE_ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
if _SERVICE_ROOT not in sys.path:
    sys.path.insert(0, _SERVICE_ROOT)

from app.finance_record_channel import (  # noqa: E402
    CHANNEL_FIELD_ORDER,
    EMPTY_BATCH_DIGEST,
    decode_capture_text,
    finance_channel_from_capture,
    finance_channel_from_envelope,
    reassemble_bounded_stdout,
)
from app.output_capture import (  # noqa: E402
    MARKER_V1_PREFIX_BYTES,
    raw_digest,
    record_batch_digest,
)

_FIXTURE = os.path.join(
    _SERVICE_ROOT, "tests", "fixtures", "finance-record-channel-v1.json"
)


def _load_fixture():
    with open(_FIXTURE, encoding="utf-8") as fh:
        return json.load(fh)


def _summary(**overrides):
    # The full frozen 14-key capture-result.json shape: the ten §7.1 fields,
    # the D11 cancelObserved cancellation-evidence flag (task #108), plus the
    # three internal unknown-marker audit counters (§4.1/§4.2).
    base = {
        "exitCode": 0,
        "ordinaryStdoutBytes": 7,
        "stderrBytes": 0,
        "stdoutTruncated": False,
        "stderrTruncated": False,
        "emittedRecordCount": 1,
        "emittedRecordBytes": 401,
        "recordSetComplete": True,
        "dropReason": "",
        "recordDigest": "d8df42125c1d75224cb9a91b7e254c9dedd342bcca4084ab66bfa2979396bdb9",
        "unknownMarkerLines": 0,
        "unknownMarkerBytes": 0,
        "unknownMarkerTruncated": False,
        "cancelObserved": False,
    }
    base.update(overrides)
    return base


class TestChannelMapping(unittest.TestCase):
    def test_full_summary_maps_to_snake_case_in_5_1_order(self):
        channel = finance_channel_from_capture(_summary())
        self.assertEqual(list(channel.keys()), list(CHANNEL_FIELD_ORDER))
        self.assertEqual(
            channel,
            {
                "emitted_record_count": 1,
                "emitted_record_bytes": 401,
                "record_set_complete": True,
                "drop_reason": "",
                "record_digest": (
                    "d8df42125c1d75224cb9a91b7e254c9dedd342bcca4084ab66bfa2979396bdb9"
                ),
                "stdout_truncated": False,
                "stderr_truncated": False,
            },
        )

    def test_none_summary_is_presence_aware_absent(self):
        # §5.1/§5.2: no capture -> field absent (producer predates protocol);
        # this is NOT the empty-but-active batch.
        self.assertIsNone(finance_channel_from_capture(None))

    def test_empty_batch_uses_empty_bytes_digest(self):
        channel = finance_channel_from_capture(
            _summary(
                emittedRecordCount=0,
                emittedRecordBytes=0,
                recordDigest=EMPTY_BATCH_DIGEST,
            )
        )
        self.assertEqual(channel["emitted_record_count"], 0)
        self.assertEqual(channel["record_digest"], EMPTY_BATCH_DIGEST)
        self.assertTrue(channel["record_set_complete"])

    def test_missing_source_field_raises(self):
        for key in (
            "emittedRecordCount",
            "emittedRecordBytes",
            "recordSetComplete",
            "dropReason",
            "recordDigest",
            "stdoutTruncated",
            "stderrTruncated",
        ):
            with self.subTest(key=key):
                summary = _summary()
                del summary[key]
                with self.assertRaisesRegex(ValueError, key):
                    finance_channel_from_capture(summary)

    def test_malformed_types_raise(self):
        cases = {
            "bool count": _summary(emittedRecordCount=True),
            "negative count": _summary(emittedRecordCount=-1),
            "float bytes": _summary(emittedRecordBytes=401.0),
            "non-bool complete": _summary(recordSetComplete="yes"),
            "non-str dropReason": _summary(dropReason=None),
            "short digest": _summary(recordDigest="abc"),
            "uppercase digest": _summary(recordDigest="D" * 64),
            "empty-batch wrong digest": _summary(
                emittedRecordCount=0,
                emittedRecordBytes=0,
                recordDigest="a" * 64,
            ),
        }
        for name, summary in cases.items():
            with self.subTest(case=name):
                with self.assertRaises(ValueError):
                    finance_channel_from_capture(summary)

    def test_non_object_summary_raises(self):
        with self.assertRaises(ValueError):
            finance_channel_from_capture([1, 2, 3])


class TestReassembly(unittest.TestCase):
    def test_no_records_returns_ordinary_unchanged(self):
        ordinary = b"rows=5\n"
        self.assertEqual(
            reassemble_bounded_stdout(ordinary, [], 1048576), ordinary
        )

    def test_records_are_remarked_and_appended_in_order(self):
        ordinary = b"head\n"
        payloads = [b'{"schemaVersion":"1","value":1}', b'{"second":true}']
        result = reassemble_bounded_stdout(ordinary, payloads, 1048576)
        self.assertEqual(
            result,
            ordinary
            + MARKER_V1_PREFIX_BYTES
            + payloads[0]
            + b"\n"
            + MARKER_V1_PREFIX_BYTES
            + payloads[1]
            + b"\n",
        )

    def test_payload_with_newline_rejected(self):
        with self.assertRaises(ValueError):
            reassemble_bounded_stdout(b"", [b'{"a":1}\n'], 1024)

    def test_records_survive_when_ordinary_is_exactly_at_cap(self):
        # §4.2: bounded ordinary stdout first, then the COMPLETE record lines.
        # The record channel has its own recordChannelMaxBytes/Records budget
        # (already enforced by the wrapper), so record lines must NOT consume
        # the ordinary stdout budget a second time.  When ordinary bytes sit
        # exactly at the cap, every record line is still appended in full and
        # the total length legitimately exceeds stdout_max_bytes.
        ordinary = b"x" * 99 + b"\n"  # exactly 100 bytes, newline-terminated
        payloads = [b'{"v":1}']
        result = reassemble_bounded_stdout(ordinary, payloads, 100)
        expected = ordinary + MARKER_V1_PREFIX_BYTES + b'{"v":1}' + b"\n"
        self.assertEqual(result, expected)
        self.assertGreater(len(result), 100)
        # Deterministic (idempotent) — re-running gives the same bytes.
        self.assertEqual(result, reassemble_bounded_stdout(ordinary, payloads, 100))

    def test_ordinary_over_cap_raises(self):
        # The wrapper is the sole consumer of the stdoutMaxBytes budget; if
        # the ordinary bytes it hands over already exceed the cap, that is a
        # wrapper invariant violation and must fail loudly, not be re-capped.
        with self.assertRaisesRegex(ValueError, "stdout_max_bytes"):
            reassemble_bounded_stdout(b"x" * 101, [], 100)

    def test_unterminated_ordinary_tail_is_separated_from_marker_lines(self):
        # The wrapper flushes a child's final unterminated line without a
        # newline.  A re-marked record line glued onto that tail would be a
        # mid-line marker (framing violation the consumer transport check
        # rejects), so reassembly terminates the ordinary tail first.
        result = reassemble_bounded_stdout(b"done", [b'{"v":1}'], 100)
        self.assertEqual(
            result, b"done\n" + MARKER_V1_PREFIX_BYTES + b'{"v":1}' + b"\n"
        )

    def test_no_separator_added_when_ordinary_ends_with_newline(self):
        result = reassemble_bounded_stdout(b"done\n", [b'{"v":1}'], 100)
        self.assertEqual(
            result, b"done\n" + MARKER_V1_PREFIX_BYTES + b'{"v":1}' + b"\n"
        )

    # --- §4.1/§4.2 unknown-marker audit segment -------------------------

    def test_unknown_lines_appended_after_known_records_verbatim(self):
        # Layout: ordinary, then known records re-marked with v1, then
        # unknown marker lines VERBATIM (original prefix kept), each
        # newline-terminated, in original order.
        ordinary = b"head\n"
        payloads = [b'{"v":1}']
        unknown = [
            b"__AF_FINANCE_RESULT_v2__" + b'{"value":9}',
            b"__AF_FINANCE_RESULT_v9__" + b'{"other":1}',
        ]
        result = reassemble_bounded_stdout(ordinary, payloads, 1048576, unknown)
        self.assertEqual(
            result,
            ordinary
            + MARKER_V1_PREFIX_BYTES
            + b'{"v":1}'
            + b"\n"
            + unknown[0]
            + b"\n"
            + unknown[1]
            + b"\n",
        )

    def test_unknown_only_batch_appended_verbatim(self):
        unknown = [b"__AF_FINANCE_RESULT_v2__" + b'{"value":9}']
        result = reassemble_bounded_stdout(b"rows=1\n", [], 1048576, unknown)
        self.assertEqual(result, b"rows=1\n" + unknown[0] + b"\n")

    def test_separator_applies_when_only_unknown_lines_follow(self):
        # The separator-newline rule for an unterminated ordinary tail
        # applies when ANY marker line follows — here only unknown lines.
        unknown = [b"__AF_FINANCE_RESULT_v2__" + b'{"value":9}']
        result = reassemble_bounded_stdout(b"done", [], 100, unknown)
        self.assertEqual(result, b"done\n" + unknown[0] + b"\n")

    def test_unknown_lines_do_not_consume_stdout_cap_a_second_time(self):
        # The record channel (joint budget, enforced by the wrapper) is
        # separate from stdoutMaxBytes: with ordinary exactly at the cap,
        # known records AND unknown lines are still appended in full.
        ordinary = b"x" * 99 + b"\n"  # exactly 100 bytes
        unknown = [b"__AF_FINANCE_RESULT_v2__" + b'{"value":9}']
        result = reassemble_bounded_stdout(ordinary, [b'{"v":1}'], 100, unknown)
        self.assertEqual(
            result,
            ordinary
            + MARKER_V1_PREFIX_BYTES
            + b'{"v":1}'
            + b"\n"
            + unknown[0]
            + b"\n",
        )
        self.assertGreater(len(result), 100)

    def test_unknown_line_with_newline_rejected(self):
        with self.assertRaises(ValueError):
            reassemble_bounded_stdout(
                b"", [], 1024, [b"__AF_FINANCE_RESULT_v2__x\ny"]
            )

    def test_empty_unknown_line_rejected(self):
        with self.assertRaises(ValueError):
            reassemble_bounded_stdout(b"", [], 1024, [b""])

    def test_reassembled_line_is_byte_identical_to_canonical_fixture(self):
        fixture = _load_fixture()
        for case in fixture["cases"]:
            expected_marker_lines = [
                line
                for line in case["stdoutLines"]
                if line.startswith(MARKER_V1_PREFIX_BYTES.decode("utf-8"))
            ]
            payloads = [
                line.encode("utf-8")[len(MARKER_V1_PREFIX_BYTES):]
                for line in expected_marker_lines
            ]
            if not payloads:
                continue
            with self.subTest(case=case.get("name", "?")):
                result = reassemble_bounded_stdout(b"", payloads, 1048576)
                expected = "".join(line + "\n" for line in expected_marker_lines)
                self.assertEqual(result, expected.encode("utf-8"))
                for payload, case_digest in zip(
                    payloads, case["expected"]["rawDigests"]
                ):
                    self.assertEqual(raw_digest(payload), case_digest)

    def test_negative_cap_rejected(self):
        with self.assertRaises(ValueError):
            reassemble_bounded_stdout(b"x", [], -1)


class TestFinanceChannelFromEnvelope(unittest.TestCase):
    """信封组装（宿主机内存里完成）的失败关闭行为。

    夹具按包装器的真实产出构造一致的信封：``stdout`` 是三类通道按 §4.2 拼
    回的报告流，摘要计数器与字节严格对齐；需要单独考察某条不变量时，用例
    再显式篡改特定字段（计数器、条目名、base64 文本）。"""

    _CAPS = {
        "stdout_max_bytes": 1024,
        "stderr_max_bytes": 1024,
        "record_channel_max_bytes": 1048576,
        "record_channel_max_records": 1024,
    }

    def _envelope(
        self,
        summary,
        *,
        ordinary=b"",
        stderr=b"",
        payloads=(),
        audit=(),
        align=True,
        raw_stdout=None,
    ):
        """构造信封 ``files`` 映射（条目名 -> base64 文本）。

        记录通道与审计通道的计数器永远取调用方传入的摘要原样——考察
        「计数器被篡改必须失败」的用例直接通过 ``_summary(**overrides)``
        篡改对应键。``align=True``（默认）只把 ``ordinaryStdoutBytes`` 与
        ``stderrBytes`` 同步成 ``ordinary`` / ``stderr`` 字节的实际长度
        （旧文件版夹具 ``align_byte_counters`` 的语义）；``align=False``
        连这两个也不动。``raw_stdout`` 直接指定 stdout 条目字节（绕过
        拼回，用于构造布局矛盾）。"""
        if align:
            summary = dict(summary)
            summary["ordinaryStdoutBytes"] = len(ordinary)
            summary["stderrBytes"] = len(stderr)
        if raw_stdout is not None:
            stdout = raw_stdout
        else:
            stdout = reassemble_bounded_stdout(
                ordinary, list(payloads), 1048576, list(audit)
            )
        return {
            "capture-result.json": base64.b64encode(
                json.dumps(summary).encode("utf-8")
            ).decode("ascii"),
            "stdout": base64.b64encode(stdout).decode("ascii"),
            "stderr": base64.b64encode(stderr).decode("ascii"),
        }

    def _assemble(self, files, **cap_overrides):
        caps = dict(self._CAPS)
        caps.update(cap_overrides)
        return finance_channel_from_envelope(files, **caps)

    # --- 正常读回 --------------------------------------------------------

    def test_end_to_end_assemble_and_map(self):
        payload = b'{"schemaVersion":"1","value":0.5}'
        files = self._envelope(
            _summary(
                emittedRecordBytes=len(payload),
                recordDigest=record_batch_digest([payload]),
            ),
            ordinary=b"rows=5\n",
            stderr=b"warn\n",
            payloads=[payload],
        )
        artifacts = self._assemble(files)
        self.assertEqual(artifacts["exit_code"], 0)
        self.assertEqual(
            artifacts["stdout_bytes"],
            b"rows=5\n" + MARKER_V1_PREFIX_BYTES + payload + b"\n",
        )
        self.assertEqual(artifacts["stderr_bytes"], b"warn\n")
        self.assertEqual(
            artifacts["channel"]["emitted_record_bytes"], len(payload)
        )
        self.assertEqual(artifacts["summary"]["exitCode"], 0)

    def test_empty_batch_envelope_is_readable(self):
        # 0-record complete batch: no record lines in the report stream, the
        # empty-batch digest, and a fully populated §5.1 channel.
        files = self._envelope(
            _summary(
                emittedRecordCount=0,
                emittedRecordBytes=0,
                recordDigest=EMPTY_BATCH_DIGEST,
            ),
            ordinary=b"only-ordinary\n",
        )
        artifacts = self._assemble(files)
        self.assertEqual(artifacts["stdout_bytes"], b"only-ordinary\n")
        self.assertEqual(artifacts["channel"]["emitted_record_count"], 0)
        self.assertEqual(artifacts["channel"]["record_digest"], EMPTY_BATCH_DIGEST)

    # --- 信封结构与摘要 JSON ---------------------------------------------

    def test_missing_summary_entry_raises(self):
        files = self._envelope(_summary(), ordinary=b"ok\n")
        del files["capture-result.json"]
        with self.assertRaisesRegex(ValueError, "lacks artifact"):
            self._assemble(files)

    def test_malformed_summary_raises(self):
        files = self._envelope(_summary(), ordinary=b"ok\n")
        files["capture-result.json"] = base64.b64encode(b"{not json").decode()
        with self.assertRaisesRegex(ValueError, "not valid JSON"):
            self._assemble(files)

    def test_summary_without_exit_code_raises(self):
        summary = _summary()
        del summary["exitCode"]
        files = self._envelope(summary, ordinary=b"ok\n")
        with self.assertRaisesRegex(ValueError, "exitCode"):
            self._assemble(files)

    # --- 记录通道一致性（记录不允许无声丢失）------------------------------

    def test_complete_summary_with_records_absent_from_stream_raises(self):
        # Declares one record but the report stream carries none (the
        # envelope bytes were truncated/tampered): the summary counters and
        # the stdout bytes disagree — fail closed, never report a "complete"
        # channel whose records silently vanished.
        payload = b'{"v":1}'
        summary = _summary(
            emittedRecordBytes=len(payload),
            recordDigest=record_batch_digest([payload]),
        )
        files = self._envelope(summary, ordinary=b"ok\n", raw_stdout=b"ok\n")
        with self.assertRaisesRegex(ValueError, "summary counters"):
            self._assemble(files)

    def test_complete_summary_with_wrong_record_count_raises(self):
        payload = b'{"v":1}'
        summary = _summary(
            emittedRecordCount=2,  # declares two, stream carries one
            emittedRecordBytes=len(payload),
            recordDigest=record_batch_digest([payload]),
        )
        files = self._envelope(summary, ordinary=b"ok\n", payloads=[payload])
        with self.assertRaisesRegex(ValueError, "summary counters"):
            self._assemble(files)

    def test_complete_summary_with_wrong_record_bytes_raises(self):
        payload = b'{"v":1}'
        summary = _summary(
            emittedRecordBytes=len(payload) + 100,  # byte count lies
            recordDigest=record_batch_digest([payload]),
        )
        files = self._envelope(summary, ordinary=b"ok\n", payloads=[payload])
        with self.assertRaisesRegex(ValueError, "summary counters"):
            self._assemble(files)

    def test_incomplete_batch_without_drop_reason_raises(self):
        summary = _summary(
            emittedRecordCount=0,
            emittedRecordBytes=0,
            recordSetComplete=False,
            dropReason="",  # no explanation for the drop
            recordDigest=EMPTY_BATCH_DIGEST,
        )
        files = self._envelope(summary, ordinary=b"ok\n")
        with self.assertRaisesRegex(ValueError, "dropReason"):
            self._assemble(files)

    def test_complete_summary_with_nonempty_drop_reason_raises(self):
        summary = _summary(
            emittedRecordCount=0,
            emittedRecordBytes=0,
            recordSetComplete=True,
            dropReason="some drop reason",  # contradicts completeness
            recordDigest=EMPTY_BATCH_DIGEST,
        )
        files = self._envelope(summary, ordinary=b"ok\n")
        with self.assertRaisesRegex(ValueError, "dropReason"):
            self._assemble(files)

    def test_incomplete_batch_with_no_records_is_readable(self):
        # A legitimately dropped batch: complete=false, dropReason set, and
        # no record lines in the report stream.  This must read through (the
        # channel surfaces the drop; Java discards the batch on complete=false).
        summary = _summary(
            emittedRecordCount=0,
            emittedRecordBytes=0,
            recordSetComplete=False,
            dropReason="recordChannelMaxBytes exceeded: limit=262144",
            recordDigest=EMPTY_BATCH_DIGEST,
        )
        files = self._envelope(summary, ordinary=b"ordinary only\n")
        artifacts = self._assemble(files)
        self.assertEqual(artifacts["stdout_bytes"], b"ordinary only\n")
        self.assertFalse(artifacts["channel"]["record_set_complete"])
        self.assertTrue(artifacts["channel"]["drop_reason"])

    # --- 未知版本标记的审计传输（§4.1/§4.2）------------------------------

    def test_unknown_only_batch_transport(self):
        # No known records; unknown marker lines must reach the reassembled
        # stream VERBATIM (Java audits UNSUPPORTED_MARKER_VERSION), and the
        # internal counters stay out of the §5.1 channel mapping.
        unknown = [
            b"__AF_FINANCE_RESULT_v2__" + b'{"value":9}',
            b"__AF_FINANCE_RESULT_v1__" + b'{"unterminated":true}',
        ]
        audit_bytes = sum(len(line) + 1 for line in unknown)
        summary = _summary(
            emittedRecordCount=0,
            emittedRecordBytes=0,
            recordDigest=EMPTY_BATCH_DIGEST,
            unknownMarkerLines=len(unknown),
            unknownMarkerBytes=audit_bytes,
        )
        files = self._envelope(
            summary, ordinary=b"rows=2\n", stderr=b"", audit=unknown
        )
        artifacts = self._assemble(files)
        self.assertEqual(
            artifacts["stdout_bytes"],
            b"rows=2\n" + unknown[0] + b"\n" + unknown[1] + b"\n",
        )
        self.assertEqual(artifacts["summary"]["unknownMarkerLines"], 2)
        self.assertEqual(artifacts["summary"]["unknownMarkerBytes"], audit_bytes)
        self.assertFalse(artifacts["summary"]["unknownMarkerTruncated"])
        # §5.1 channel stays exactly its 7 fields — no audit counters leak.
        self.assertEqual(list(artifacts["channel"].keys()), list(CHANNEL_FIELD_ORDER))
        self.assertEqual(artifacts["channel"]["emitted_record_count"], 0)

    def test_mixed_known_and_unknown_stream_layout(self):
        # Layout order: bounded ordinary stdout first, then known records
        # re-marked with the v1 marker in original order, then unknown lines
        # verbatim in original order.
        payload = b'{"schemaVersion":"1","value":0.5}'
        unknown = [b"__AF_FINANCE_RESULT_v2__" + b'{"value":9}']
        summary = _summary(
            emittedRecordBytes=len(payload),
            recordDigest=record_batch_digest([payload]),
            unknownMarkerLines=1,
            unknownMarkerBytes=len(unknown[0]) + 1,
        )
        files = self._envelope(
            summary, ordinary=b"rows=5\n", stderr=b"warn\n",
            payloads=[payload], audit=unknown,
        )
        artifacts = self._assemble(files)
        self.assertEqual(
            artifacts["stdout_bytes"],
            b"rows=5\n"
            + MARKER_V1_PREFIX_BYTES
            + payload
            + b"\n"
            + unknown[0]
            + b"\n",
        )

    def test_unterminated_ordinary_tail_separated_from_unknown_only(self):
        # Separator-newline rule applies when ANY marker line follows.
        unknown = [b"__AF_FINANCE_RESULT_v2__" + b'{"value":9}']
        summary = _summary(
            emittedRecordCount=0,
            emittedRecordBytes=0,
            recordDigest=EMPTY_BATCH_DIGEST,
            unknownMarkerLines=1,
            unknownMarkerBytes=len(unknown[0]) + 1,
        )
        files = self._envelope(
            summary, ordinary=b"done", audit=unknown  # unterminated tail
        )
        artifacts = self._assemble(files)
        self.assertEqual(
            artifacts["stdout_bytes"], b"done\n" + unknown[0] + b"\n"
        )

    def test_unknown_lines_do_not_consume_stdout_cap_in_assembly(self):
        # Ordinary sits exactly at stdout_max_bytes; known records and
        # unknown lines (joint record-channel budget, already enforced by
        # the wrapper) must still be appended in full.
        ordinary = b"x" * 1023 + b"\n"  # exactly 1024 bytes
        payload = b'{"v":1}'
        unknown = [b"__AF_FINANCE_RESULT_v2__" + b'{"value":9}']
        summary = _summary(
            emittedRecordBytes=len(payload),
            recordDigest=record_batch_digest([payload]),
            unknownMarkerLines=1,
            unknownMarkerBytes=len(unknown[0]) + 1,
        )
        files = self._envelope(
            summary, ordinary=ordinary, payloads=[payload], audit=unknown
        )
        artifacts = self._assemble(files)
        self.assertEqual(
            artifacts["stdout_bytes"],
            ordinary
            + MARKER_V1_PREFIX_BYTES
            + payload
            + b"\n"
            + unknown[0]
            + b"\n",
        )

    # --- 信封与摘要互相矛盾必须失败 --------------------------------------

    def test_stdout_shorter_than_declared_raises(self):
        summary = _summary()  # declares ordinaryStdoutBytes=7
        files = self._envelope(
            summary, ordinary=b"ok\n", align=False, raw_stdout=b"ok\n"
        )
        with self.assertRaisesRegex(ValueError, "summary counters"):
            self._assemble(files)

    def test_stdout_longer_than_declared_raises(self):
        summary = _summary(ordinaryStdoutBytes=2)
        files = self._envelope(
            summary, ordinary=b"ok\n", align=False, raw_stdout=b"ok\n"
        )
        with self.assertRaisesRegex(ValueError, "summary counters"):
            self._assemble(files)

    def test_missing_stdout_entry_raises(self):
        summary = _summary(ordinaryStdoutBytes=0)
        files = self._envelope(summary)
        del files["stdout"]
        with self.assertRaisesRegex(ValueError, "stdout"):
            self._assemble(files)

    def test_missing_stderr_entry_raises(self):
        summary = _summary(ordinaryStdoutBytes=0)
        files = self._envelope(summary)
        del files["stderr"]
        with self.assertRaisesRegex(ValueError, "stderr"):
            self._assemble(files)

    def test_stderr_over_stderr_max_bytes_raises(self):
        files = self._envelope(_summary(), ordinary=b"ok\n", stderr=b"e" * 2048)
        with self.assertRaisesRegex(ValueError, "stderr_max_bytes"):
            self._assemble(files)

    def test_ordinary_over_stdout_max_bytes_raises(self):
        files = self._envelope(_summary(), ordinary=b"o" * 2048)
        with self.assertRaisesRegex(ValueError, "stdout_max_bytes"):
            self._assemble(files)

    def test_audit_bytes_mismatch_raises(self):
        unknown = [b"__AF_FINANCE_RESULT_v2__" + b'{"value":9}']
        summary = _summary(
            emittedRecordCount=0,
            emittedRecordBytes=0,
            recordDigest=EMPTY_BATCH_DIGEST,
            unknownMarkerLines=1,
            unknownMarkerBytes=len(unknown[0]) + 99,  # byte count lies
        )
        files = self._envelope(summary, ordinary=b"ok\n", audit=unknown)
        with self.assertRaisesRegex(ValueError, "summary counters"):
            self._assemble(files)

    def test_audit_present_but_zero_declared_lines_raises(self):
        unknown = [b"__AF_FINANCE_RESULT_v2__" + b'{"value":9}']
        summary = _summary(
            emittedRecordCount=0,
            emittedRecordBytes=0,
            recordDigest=EMPTY_BATCH_DIGEST,
            unknownMarkerLines=0,
            unknownMarkerBytes=0,
        )
        # The report stream carries the audit bytes while the summary
        # declares none — the counters and the envelope disagree.
        files = self._envelope(summary, ordinary=b"ok\n", audit=unknown)
        with self.assertRaisesRegex(ValueError, "summary counters"):
            self._assemble(files)

    def test_declared_audit_lines_absent_from_stream_raises(self):
        summary = _summary(
            emittedRecordCount=0,
            emittedRecordBytes=0,
            recordDigest=EMPTY_BATCH_DIGEST,
            unknownMarkerLines=1,
            unknownMarkerBytes=10,
        )
        files = self._envelope(summary, ordinary=b"ok\n", raw_stdout=b"ok\n")
        with self.assertRaisesRegex(ValueError, "summary counters"):
            self._assemble(files)

    def test_zero_audit_lines_but_nonzero_audit_bytes_raises(self):
        summary = _summary(
            emittedRecordCount=0,
            emittedRecordBytes=0,
            recordDigest=EMPTY_BATCH_DIGEST,
            unknownMarkerLines=0,
            unknownMarkerBytes=5,  # contradicts zero lines
        )
        files = self._envelope(summary, ordinary=b"ok\n")
        with self.assertRaisesRegex(ValueError, "unknownMarkerBytes"):
            self._assemble(files)

    # --- 整份摘要的形状校验 ----------------------------------------------

    def test_exit_code_as_bool_rejected(self):
        files = self._envelope(_summary(exitCode=True), ordinary=b"ok\n")
        with self.assertRaisesRegex(ValueError, "exitCode"):
            self._assemble(files)

    def test_counter_as_bool_rejected(self):
        files = self._envelope(
            _summary(unknownMarkerLines=True), ordinary=b"ok\n"
        )
        with self.assertRaisesRegex(ValueError, "unknownMarkerLines"):
            self._assemble(files)

    def test_negative_counter_rejected(self):
        files = self._envelope(
            _summary(stderrBytes=-1), ordinary=b"ok\n", align=False
        )
        with self.assertRaisesRegex(ValueError, "stderrBytes"):
            self._assemble(files)

    def test_non_bool_truncation_flag_rejected(self):
        files = self._envelope(
            _summary(unknownMarkerTruncated="yes"), ordinary=b"ok\n"
        )
        with self.assertRaisesRegex(ValueError, "unknownMarkerTruncated"):
            self._assemble(files)

    def test_unknown_extra_summary_key_rejected(self):
        files = self._envelope(_summary(surpriseKey=1), ordinary=b"ok\n")
        with self.assertRaisesRegex(ValueError, "unknown key"):
            self._assemble(files)

    def test_missing_summary_key_rejected(self):
        summary = _summary()
        del summary["unknownMarkerLines"]
        files = self._envelope(summary, ordinary=b"ok\n")
        with self.assertRaisesRegex(ValueError, "unknownMarkerLines"):
            self._assemble(files)

    # --- 冻结上限的宿主机侧复核（§13：绝不信任容器侧自报）----------------

    def test_emitted_record_count_over_record_cap_raises(self):
        # The envelope is INTERNALLY CONSISTENT (count/bytes/digest agree
        # with the report stream); only the frozen §13 count cap is violated
        # — the host re-validates it instead of trusting the container.
        payloads = [b'{"v":%d}' % index for index in range(3)]
        summary = _summary(
            emittedRecordCount=len(payloads),
            emittedRecordBytes=sum(len(p) for p in payloads),
            recordDigest=record_batch_digest(payloads),
        )
        files = self._envelope(summary, ordinary=b"ok\n", payloads=payloads)
        with self.assertRaisesRegex(ValueError, "record_channel_max_records"):
            self._assemble(files, record_channel_max_records=2)

    def test_record_channel_joint_bytes_over_cap_raises(self):
        # The summary stays internally consistent (declared record/audit
        # counters match the report stream); the JOINT record + audit line
        # bytes exceed the frozen recordChannelMaxBytes budget.  Each class
        # is individually under the budget.
        payload = b'{"v":1}' + b"x" * 593  # 600-byte record payload
        audit_line = b"__AF_FINANCE_RESULT_v2__" + b"y" * 576  # 600 bytes
        summary = _summary(
            emittedRecordBytes=len(payload),
            recordDigest=record_batch_digest([payload]),
            unknownMarkerLines=1,
            unknownMarkerBytes=len(audit_line) + 1,
        )
        files = self._envelope(
            summary, ordinary=b"ok\n", payloads=[payload], audit=[audit_line]
        )
        with self.assertRaisesRegex(ValueError, "record_channel_max_bytes"):
            self._assemble(files, record_channel_max_bytes=1024)

    def test_negative_caps_rejected(self):
        files = self._envelope(_summary(), ordinary=b"ok\n")
        for key in self._CAPS:
            with self.subTest(cap=key):
                caps = dict(self._CAPS)
                caps[key] = -1
                with self.assertRaisesRegex(ValueError, key):
                    finance_channel_from_envelope(files, **caps)

    def test_files_object_of_wrong_type_rejected(self):
        for bad in (None, "files", 42, [("stdout", "abc")]):
            with self.subTest(bad=bad):
                with self.assertRaisesRegex(ValueError, "files object"):
                    finance_channel_from_envelope(bad, **self._CAPS)


class TestDecode(unittest.TestCase):
    def test_valid_utf8_round_trips(self):
        text = "交易日加权\n"
        self.assertEqual(decode_capture_text(text.encode("utf-8")), text)

    def test_invalid_bytes_become_replacement_char(self):
        self.assertEqual(decode_capture_text(b"\xff\xfe"), "��")


if __name__ == "__main__":
    unittest.main()
