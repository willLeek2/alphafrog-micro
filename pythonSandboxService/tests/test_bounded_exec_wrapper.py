"""Tests for the bounded execution wrapper ``app.bounded_exec_wrapper``.

Authoritative spec: 金融MethodSpec-V5-源码实施与Agent分工计划
  - §7.1 新增执行包装器 — wrapper behavior plus the input/output JSON shapes
    (wrapper input keys ``scriptPath``/``timeoutSeconds``/``effectiveOutputLimits``/
    ``runtimeEnvironmentPath``; the in-memory bounded buffers for ordinary
    stdout, stderr and the finance record channel).
  - §4.1 stdout 记录字节规则 — marker family ``__AF_FINANCE_RESULT_``, first
    version marker ``__AF_FINANCE_RESULT_v1__``, batch digest rule.
  - §4.2 报告流拼回 — the classified channels are reassembled IN MEMORY
    (bounded ordinary segment first, re-marked v1 record lines, unknown
    marker lines verbatim) and handed to the host as ONE envelope:
    ``{"files": {"capture-result.json", "stdout", "stderr"}, "completion"}``
    with base64 entries on the wrapper's stdout.  NO capture directory is
    ever created, so there is nothing on disk for a malicious child to
    tamper with; the old per-file readback is gone.
  - §18 停止条件 — the wrapper must never let full user stdout/stderr flow
    back into its own streams in plaintext.

All tests in ``BoundedExecWrapperTest`` import the module inside ``setUp`` so
they fail loudly with ``ModuleNotFoundError`` until
``pythonSandboxService/app/bounded_exec_wrapper.py`` lands.
``RecordDigestReferenceTest`` is pure §4.1 logic and must PASS even before the
wrapper exists (its reference digest helper is defined inline below).

Invocation pinned here (final binding awaits CONTRACT_BASE_SHA): the wrapper is
started as ``python3 -m app.bounded_exec_wrapper <wrapper-input.json>`` with
cwd at the pythonSandboxService root; the input JSON has exactly the §7.1
example shape and the envelope JSON document is the ONLY thing on the
wrapper's stdout.

Run: ``cd pythonSandboxService && python3 -m unittest tests.test_bounded_exec_wrapper -v``
"""

from __future__ import annotations

import base64
import hashlib
import importlib
import json
import os
import struct
import subprocess
import sys
import tempfile
import time
import unittest
from pathlib import Path

SERVICE_ROOT = Path(__file__).resolve().parents[1]

MARKER_FAMILY_PREFIX = "__AF_FINANCE_RESULT_"  # §4.1 标记族前缀
MARKER_V1_PREFIX = "__AF_FINANCE_RESULT_v1__"  # §4.1 首版标记

EMPTY_BATCH_DIGEST = hashlib.sha256(b"").hexdigest()  # §4.1 空记录批次摘要

# Shape mirrors the §7.1 effectiveOutputLimits example (values are test-local).
DEFAULT_LIMITS = {
    "stdoutMaxBytes": 1024 * 1024,
    "stderrMaxBytes": 256 * 1024,
    "recordChannelMaxBytes": 256 * 1024,
    "recordChannelMaxRecords": 128,
}

# 信封里三个固定条目名（与包装器常量一致，wiring 测试钉住不能漂移）。
ENVELOPE_ENTRY_NAMES = ("capture-result.json", "stdout", "stderr")


def _parse_envelope(completed: subprocess.CompletedProcess) -> tuple:
    """解析包装器 stdout 上的信封：返回 (envelope 文档, files 字节映射)。

    信封必须是 stdout 上唯一的 JSON 文档；``files`` 必须恰好携带三个固定
    条目（base64 文本），这里统一解码成字节。"""
    envelope = json.loads(completed.stdout.decode("utf-8"))
    self_names = tuple(envelope["files"].keys())
    assert set(self_names) == set(ENVELOPE_ENTRY_NAMES), (
        f"envelope files must be exactly {ENVELOPE_ENTRY_NAMES}, "
        f"got {self_names}"
    )
    files = {
        name: base64.b64decode(envelope["files"][name])
        for name in ENVELOPE_ENTRY_NAMES
    }
    return envelope, files


class BoundedExecWrapperTest(unittest.TestCase):
    """Behavioral contract for ``app.bounded_exec_wrapper`` (spec §7.1)."""

    def setUp(self) -> None:
        # Import inside setUp so every test fails loudly with
        # ModuleNotFoundError until the implementation lands (no repo
        # convention exists yet for not-yet-written modules).
        self.wrapper = importlib.import_module("app.bounded_exec_wrapper")
        self._tmp = tempfile.TemporaryDirectory(prefix="af-wrapper-test-")
        self.task_dir = Path(self._tmp.name)

    def tearDown(self) -> None:
        if hasattr(self, "_tmp"):
            self._tmp.cleanup()

    # ------------------------------------------------------------------
    # helpers
    # ------------------------------------------------------------------

    def _write_script(self, source: str, name: str = "user_code.py") -> Path:
        script = self.task_dir / name
        script.write_text(source, encoding="utf-8")
        return script

    def _run_wrapper(
        self,
        script: Path,
        *,
        timeout_seconds: int = 30,
        limits: dict | None = None,
    ) -> subprocess.CompletedProcess:
        """Run the wrapper the way §7.1 shapes its input.

        The exact CLI binding (argv path vs stdin) awaits CONTRACT_BASE_SHA;
        the JSON payload shape below is already fixed by the §7.1 example.
        """
        merged = dict(DEFAULT_LIMITS)
        if limits:
            merged.update(limits)
        runtime_env = self.task_dir / "runtime-environment.json"
        if not runtime_env.exists():
            # The runtime-environment.json schema belongs to another work
            # package; these tests only need the path to exist.
            runtime_env.write_text("{}", encoding="utf-8")
        # D15 §4.2 (Scenario B): the wrapper now requires task-scoped
        # taskWorkspace + taskEnvironment (AF_TASK_* isolation moves out of
        # the global sitecustomize.py). Tests stage them under the task_dir.
        task_workspace = str(self.task_dir)
        task_env = {
            "AF_TASK_WORKSPACE": task_workspace,
            "AF_TASK_ARTIFACT_DIR": f"{task_workspace}/artifacts",
            "AF_TASK_TMP_DIR": f"{task_workspace}/tmp",
            "AF_TASK_METRICS_PATH": f"{task_workspace}/metrics/loader.jsonl",
        }
        payload = {
            "scriptPath": str(script),
            "timeoutSeconds": timeout_seconds,
            "effectiveOutputLimits": merged,
            "runtimeEnvironmentPath": str(runtime_env),
            "taskWorkspace": task_workspace,
            "taskEnvironment": task_env,
            "loaderPythonPath": task_workspace,
        }
        input_path = self.task_dir / "wrapper-input.json"
        input_path.write_text(json.dumps(payload), encoding="utf-8")
        return subprocess.run(
            [sys.executable, "-m", "app.bounded_exec_wrapper", str(input_path)],
            cwd=SERVICE_ROOT,
            capture_output=True,
            timeout=120,
        )

    def _files(self, proc: subprocess.CompletedProcess) -> dict:
        """跑完断言：没有 capture 目录、信封可解析；返回三键字节映射。"""
        self.assertFalse(
            (self.task_dir / "capture").exists(),
            "the wrapper must never create a capture directory — the "
            "classified output lives in wrapper-private memory",
        )
        _, files = _parse_envelope(proc)
        return files

    def _summary(self, proc: subprocess.CompletedProcess) -> dict:
        return json.loads(self._files(proc)["capture-result.json"].decode("utf-8"))

    # ------------------------------------------------------------------
    # tests
    # ------------------------------------------------------------------

    def test_streams_are_read_separately_into_their_own_bounded_buffers(self) -> None:
        """§7.1 实施方式 3-4: Popen the user code, read stdout/stderr
        separately and continuously, and keep ordinary stdout, stderr and
        finance record lines each in their OWN bounded in-memory buffer; the
        envelope carries the ordinary segment and the stderr bytes apart."""
        script = self._write_script(
            "import sys\n"
            "sys.stdout.write('hello-out\\n')\n"
            "sys.stdout.flush()\n"
            "sys.stderr.write('hello-err\\n')\n"
            "sys.stderr.flush()\n"
        )
        proc = self._run_wrapper(script)

        files = self._files(proc)
        self.assertEqual(files["stdout"], b"hello-out\n")
        self.assertEqual(files["stderr"], b"hello-err\n")
        self.assertNotIn(b"hello-err", files["stdout"])
        self.assertNotIn(b"hello-out", files["stderr"])

    def test_capture_result_summary_values_for_plain_run(self) -> None:
        """§7.1 output example + §4.1: a small plain run produces exitCode 0,
        exact byte counters, no truncation, an empty record batch and the
        empty-batch digest (SHA-256 of empty bytes)."""
        script = self._write_script(
            "import sys\n"
            "sys.stdout.write('hello\\n')\n"
            "sys.stderr.write('warn\\n')\n"
            "sys.stdout.flush()\n"
            "sys.stderr.flush()\n"
        )
        proc = self._run_wrapper(script)

        result = self._summary(proc)
        self.assertEqual(result["exitCode"], 0)
        self.assertEqual(result["ordinaryStdoutBytes"], len(b"hello\n"))
        self.assertEqual(result["stderrBytes"], len(b"warn\n"))
        self.assertFalse(result["stdoutTruncated"])
        self.assertFalse(result["stderrTruncated"])
        self.assertEqual(result["emittedRecordCount"], 0)
        self.assertEqual(result["emittedRecordBytes"], 0)
        self.assertTrue(result["recordSetComplete"])
        self.assertEqual(result["dropReason"], "")
        self.assertEqual(result["recordDigest"], EMPTY_BATCH_DIGEST)
        # Internal unknown-marker counters: nothing to audit in a plain run.
        self.assertEqual(result["unknownMarkerLines"], 0)
        self.assertEqual(result["unknownMarkerBytes"], 0)
        self.assertFalse(result["unknownMarkerTruncated"])
        # D11: a plain run has no cancel marker — no cancellation evidence.
        self.assertFalse(result["cancelObserved"])
        # The report stream is exactly the ordinary segment (nothing to
        # reassemble) and stderr is the raw bounded bytes.
        self.assertEqual(self._files(proc)["stdout"], b"hello\n")
        self.assertEqual(self._files(proc)["stderr"], b"warn\n")

    def test_capture_result_json_matches_spec_field_shape(self) -> None:
        """§7.1 capture-result.json shape: exactly the ten frozen keys, the
        D11 cancelObserved flag, plus the three internal unknown-marker audit
        counters (§4.1/§4.2); nothing else may appear (the reader rejects
        unknown keys fail-closed)."""
        script = self._write_script("print('shape-probe')\n")
        proc = self._run_wrapper(script)

        result = self._summary(proc)
        # Field-name source: spec §7.1 example; final field binding awaits
        # CONTRACT_BASE_SHA.
        expected_fields = {
            "exitCode",
            "ordinaryStdoutBytes",
            "stderrBytes",
            "stdoutTruncated",
            "stderrTruncated",
            "emittedRecordCount",
            "emittedRecordBytes",
            "recordSetComplete",
            "dropReason",
            "recordDigest",
            # Internal unknown-marker counters — NOT part of the §5.1 channel.
            "unknownMarkerLines",
            "unknownMarkerBytes",
            "unknownMarkerTruncated",
            # D11 (task #108): the cancellation-evidence flag, consumed by
            # the runner to classify MARKER_OBSERVED cancellations.
            "cancelObserved",
        }
        self.assertEqual(set(result.keys()), expected_fields)

    def test_record_lines_classified_by_fixed_prefix_only_not_report_origin(self) -> None:
        """§7.1 实施方式 4 + §4.1 + §16.2: classification is ONLY by the fixed
        line prefix ``__AF_FINANCE_RESULT_v1__``; the wrapper does not care
        whether a record came from ``report()`` or ``report_custom()`` (both
        use the identical v1 marker). Lines that merely contain the marker
        mid-line stay ordinary. In the reassembled report stream the ordinary
        segment keeps its original order and the known record lines follow,
        re-marked with the v1 marker in their original relative order."""
        payload_report = '{"sourceResolverToolCallId":"call-1","kind":"CAGR","value":0.05}'
        payload_custom = '{"sourceResolverToolCallId":"call-2","customKey":"开放参数键"}'
        script = self._write_script(
            "import sys\n"
            f"payload_report = '{payload_report}'\n"
            f"payload_custom = {json.dumps(payload_custom)}\n"
            "sys.stdout.write('plain-before\\n')\n"
            f"sys.stdout.write('{MARKER_V1_PREFIX}' + payload_report + '\\n')\n"
            f"sys.stdout.write('{MARKER_V1_PREFIX}' + payload_custom + '\\n')\n"
            f"sys.stdout.write('not-a-record {MARKER_V1_PREFIX} stays ordinary\\n')\n"
            "sys.stdout.write('plain-after\\n')\n"
            "sys.stdout.flush()\n"
        )
        proc = self._run_wrapper(script)

        files = self._files(proc)
        reportable = files["stdout"]
        ordinary_head = (
            "plain-before\n"
            f"not-a-record {MARKER_V1_PREFIX} stays ordinary\n"
            "plain-after\n"
        ).encode("utf-8")
        self.assertTrue(
            reportable.startswith(ordinary_head),
            f"ordinary segment must be the report-stream prefix: {reportable!r}",
        )
        re_marked = reportable[len(ordinary_head):].decode("utf-8")
        record_lines = [line for line in re_marked.split("\n") if line.strip()]
        self.assertEqual(
            record_lines,
            [
                MARKER_V1_PREFIX + payload_report,
                MARKER_V1_PREFIX + payload_custom,
            ],
        )
        # Counters: rawPayload bytes only — no markers, no newlines.
        result = self._summary(proc)
        self.assertEqual(result["emittedRecordCount"], 2)
        self.assertEqual(
            result["emittedRecordBytes"],
            len(payload_report.encode("utf-8")) + len(payload_custom.encode("utf-8")),
        )

    def test_stdout_over_limit_keeps_draining_but_stops_storing(self) -> None:
        """§7.1 实施方式 4: when ordinary stdout exceeds its byte limit the
        wrapper keeps draining the pipe (the child is never blocked by
        backpressure) but stops storing bytes and reports
        ``stdoutTruncated=true``. The child running to exit code 0 despite
        printing far more than the cap proves the pipe kept draining."""
        flood_lines = 20000  # 20000 * 64 bytes ~= 1.22 MiB >> 64 KiB cap
        script = self._write_script(
            "import sys\n"
            "chunk = 'x' * 63 + '\\n'\n"
            f"for _ in range({flood_lines}):\n"
            "    sys.stdout.write(chunk)\n"
            "sys.stdout.write('SENTINEL_END_OF_FLOOD\\n')\n"
            "sys.stdout.flush()\n"
        )
        cap = 65536
        proc = self._run_wrapper(script, limits={"stdoutMaxBytes": cap})
        result = self._summary(proc)

        # Child completed => the wrapper drained the pipe continuously.
        self.assertEqual(result["exitCode"], 0)
        self.assertTrue(result["stdoutTruncated"])
        reportable = self._files(proc)["stdout"]
        self.assertLessEqual(len(reportable), cap)
        self.assertLessEqual(result["ordinaryStdoutBytes"], cap)
        # The tail of the flood was drained but never stored.
        self.assertNotIn(b"SENTINEL_END_OF_FLOOD", reportable)

    def test_record_count_limit_drops_batch_and_marks_incomplete(self) -> None:
        """§7.1 实施方式 5 + §17 整批放弃: exceeding the record count limit
        drops the WHOLE batch — the report stream carries NO record line for
        a dropped batch (the in-memory equivalent of the old "delete the
        batch file"), the frozen counters keep the pre-drop stock, and
        ``recordSetComplete=false`` with a non-empty ``dropReason``."""
        script = self._write_script(
            "import sys\n"
            "for i in range(5):\n"
            "    sys.stdout.write('__AF_FINANCE_RESULT_v1__'\n"
            "        + '{\"sourceResolverToolCallId\":\"call-%d\"}' % i + '\\n')\n"
            "sys.stdout.flush()\n"
        )
        proc = self._run_wrapper(script, limits={"recordChannelMaxRecords": 2})

        result = self._summary(proc)
        self.assertFalse(result["recordSetComplete"])
        self.assertNotEqual(result["dropReason"], "")
        # 整批放弃：报告流里没有任何记录行（与旧「删除批次文件」逐字节一致）。
        reportable = self._files(proc)["stdout"]
        self.assertNotIn(MARKER_V1_PREFIX.encode("ascii"), reportable)
        self.assertEqual(reportable, b"")
        # 冻结指标：保留丢弃前的存量（前 2 条），摘要仍可核对。
        self.assertEqual(result["emittedRecordCount"], 2)

    def test_record_byte_limit_drops_batch_and_marks_incomplete(self) -> None:
        """§7.1 实施方式 5: exceeding the record channel total byte limit
        also drops the whole batch (no record lines in the report stream,
        ``recordSetComplete=false``, non-empty ``dropReason``)."""
        script = self._write_script(
            "import sys\n"
            "payload = ('{\"sourceResolverToolCallId\":\"call-1\",\"blob\":\"'\n"
            "    + 'y' * 200 + '\"}')\n"
            "for _ in range(3):\n"
            "    sys.stdout.write('__AF_FINANCE_RESULT_v1__' + payload + '\\n')\n"
            "sys.stdout.flush()\n"
        )
        proc = self._run_wrapper(script, limits={"recordChannelMaxBytes": 256})

        result = self._summary(proc)
        self.assertFalse(result["recordSetComplete"])
        self.assertNotEqual(result["dropReason"], "")
        reportable = self._files(proc)["stdout"]
        self.assertNotIn(MARKER_V1_PREFIX.encode("ascii"), reportable)
        self.assertEqual(reportable, b"")

    # ------------------------------------------------------------------
    # unknown-marker audit + the single joint recordChannelMaxBytes budget
    # (contract §4.1/§4.2)
    # ------------------------------------------------------------------

    def test_unknown_marker_lines_are_stored_verbatim_in_the_report_stream(self) -> None:
        """§4.1/§4.2: marker-family lines with an unknown version never enter
        the ordinary segment or the v1 record channel; they reach the
        reassembled report stream VERBATIM (original marker prefix kept, in
        original order) so the Java side can audit
        UNSUPPORTED_MARKER_VERSION, and the internal summary counters track
        them."""
        unknown_v2 = MARKER_FAMILY_PREFIX + 'v2__{"value":9}'
        unknown_v9 = MARKER_FAMILY_PREFIX + 'v9__{"other":true}'
        script = self._write_script(
            "import sys\n"
            "sys.stdout.write('plain\\n')\n"
            f"sys.stdout.write('{unknown_v2}\\n')\n"
            f"sys.stdout.write('{unknown_v9}\\n')\n"
            "sys.stdout.flush()\n"
        )
        proc = self._run_wrapper(script)

        result = self._summary(proc)
        self.assertEqual(
            self._files(proc)["stdout"],
            b"plain\n" + unknown_v2.encode() + b"\n" + unknown_v9.encode() + b"\n",
        )
        self.assertEqual(result["unknownMarkerLines"], 2)
        self.assertEqual(
            result["unknownMarkerBytes"],
            len(unknown_v2.encode()) + 1 + len(unknown_v9.encode()) + 1,
        )
        self.assertFalse(result["unknownMarkerTruncated"])
        # The v1 batch is untouched: empty-but-complete with frozen metrics.
        self.assertEqual(result["emittedRecordCount"], 0)
        self.assertEqual(result["emittedRecordBytes"], 0)
        self.assertTrue(result["recordSetComplete"])
        self.assertEqual(result["dropReason"], "")
        self.assertEqual(result["recordDigest"], EMPTY_BATCH_DIGEST)

    def test_unterminated_v1_marker_line_goes_to_audit_verbatim(self) -> None:
        """§4.1: a v1 marker line missing its terminating newline is malformed
        and joins the unknown-marker audit bucket (with its marker prefix
        kept), while a well-formed v1 line stays a known record. In the
        report stream the known record is re-marked first and the audit line
        follows verbatim."""
        payload = '{"sourceResolverToolCallId":"call-1"}'
        unterminated = MARKER_V1_PREFIX + '{"unterminated":true}'
        script = self._write_script(
            "import sys\n"
            f"sys.stdout.write('{MARKER_V1_PREFIX}' + '{payload}' + '\\n')\n"
            f"sys.stdout.write('{unterminated}')"  # EOF without newline
            "\n"
            "sys.stdout.flush()\n"
        )
        proc = self._run_wrapper(script)

        result = self._summary(proc)
        self.assertEqual(
            self._files(proc)["stdout"],
            MARKER_V1_PREFIX.encode("ascii") + payload.encode() + b"\n"
            + unterminated.encode() + b"\n",
        )
        self.assertEqual(result["emittedRecordCount"], 1)
        self.assertEqual(result["unknownMarkerLines"], 1)
        self.assertEqual(
            result["unknownMarkerBytes"], len(unterminated.encode()) + 1
        )
        self.assertFalse(result["unknownMarkerTruncated"])

    def test_known_and_unknown_lines_share_one_joint_byte_budget(self) -> None:
        """§4.1/§4.2: there is ONE recordChannelMaxBytes budget for BOTH
        record-channel classes; the combined stored bytes never exceed it and
        the counters account for each class exactly as its lines serialize
        (payload + newline / line + newline)."""
        unknown_line = MARKER_FAMILY_PREFIX + 'v2__{"value":9}'
        payload = '{"sourceResolverToolCallId":"call-1"}'
        cap = 200
        script = self._write_script(
            "import sys\n"
            f"sys.stdout.write('{unknown_line}\\n')\n"
            f"sys.stdout.write('{MARKER_V1_PREFIX}' + '{payload}' + '\\n')\n"
            "sys.stdout.flush()\n"
        )
        proc = self._run_wrapper(script, limits={"recordChannelMaxBytes": cap})

        result = self._summary(proc)
        # §4.2 layout: known records re-marked first, audit lines verbatim
        # after them (cross-class interleaving is not recoverable by design).
        self.assertEqual(
            self._files(proc)["stdout"],
            MARKER_V1_PREFIX.encode("ascii") + payload.encode() + b"\n"
            + unknown_line.encode() + b"\n",
        )
        # Joint accounting: counters of both classes together, within cap.
        self.assertEqual(result["unknownMarkerBytes"], len(unknown_line.encode()) + 1)
        self.assertEqual(result["emittedRecordBytes"], len(payload.encode()))
        self.assertLessEqual(
            (result["emittedRecordBytes"] + result["emittedRecordCount"])
            + result["unknownMarkerBytes"],
            cap,
        )
        self.assertTrue(result["recordSetComplete"])
        self.assertFalse(result["unknownMarkerTruncated"])

    def test_unknown_lines_exhaust_joint_budget_and_drop_the_known_batch(self) -> None:
        """§4.1/§4.2: unknown audit lines consume the SAME budget.  When they
        exhaust it, the NEXT v1 record triggers the whole-batch drop — but
        the audit transport is independent of the record batch (the stored
        audit line still reaches the report stream) and the budget is frozen
        for both classes."""
        unknown_big = MARKER_FAMILY_PREFIX + 'v2__{"blob":"' + "u" * 100 + '"}'
        cap = len(unknown_big) + 1  # the unknown line alone fills the budget
        payload = '{"sourceResolverToolCallId":"call-1"}'
        unknown_small = MARKER_FAMILY_PREFIX + 'v3__{"late":true}'
        script = self._write_script(
            "import sys\n"
            f"sys.stdout.write('{unknown_big}\\n')\n"      # fits, fills budget
            f"sys.stdout.write('{MARKER_V1_PREFIX}' + '{payload}' + '\\n')\n"  # drop
            f"sys.stdout.write('{unknown_small}\\n')\n"    # frozen budget
            "sys.stdout.flush()\n"
        )
        proc = self._run_wrapper(script, limits={"recordChannelMaxBytes": cap})

        result = self._summary(proc)
        self.assertFalse(result["recordSetComplete"])
        self.assertEqual(
            result["dropReason"], f"recordChannelMaxBytes exceeded: limit={cap}"
        )
        # Audit retained with only the first line; the post-drop line is out.
        self.assertEqual(
            self._files(proc)["stdout"], unknown_big.encode() + b"\n"
        )
        self.assertNotIn(unknown_small.encode(), self._files(proc)["stdout"])
        self.assertEqual(result["unknownMarkerLines"], 1)
        self.assertEqual(result["unknownMarkerBytes"], len(unknown_big.encode()) + 1)
        self.assertTrue(result["unknownMarkerTruncated"])
        # Frozen metrics: no v1 record was ever stored.
        self.assertEqual(result["emittedRecordCount"], 0)
        self.assertEqual(result["emittedRecordBytes"], 0)
        self.assertEqual(result["recordDigest"], EMPTY_BATCH_DIGEST)

    def test_count_limit_drop_keeps_unknown_lines_storing(self) -> None:
        """§7.1/§4.2: after a COUNT-only drop the joint byte budget is still
        open, so unknown audit lines keep storing while the budget allows."""
        payload = '{"sourceResolverToolCallId":"call-%d"}'
        unknown_line = MARKER_FAMILY_PREFIX + 'v2__{"value":9}'
        script = self._write_script(
            "import sys\n"
            f"sys.stdout.write('{MARKER_V1_PREFIX}' + ('{payload}' % 1) + '\\n')\n"
            f"sys.stdout.write('{MARKER_V1_PREFIX}' + ('{payload}' % 2) + '\\n')\n"  # drop
            f"sys.stdout.write('{unknown_line}\\n')\n"  # still stored
            "sys.stdout.flush()\n"
        )
        proc = self._run_wrapper(script, limits={"recordChannelMaxRecords": 1})

        result = self._summary(proc)
        self.assertFalse(result["recordSetComplete"])
        self.assertEqual(
            result["dropReason"], "recordChannelMaxRecords exceeded: limit=1"
        )
        # A dropped batch leaves no record lines in the report stream, but
        # the audit line still reaches it verbatim.
        self.assertNotIn(MARKER_V1_PREFIX.encode("ascii"), self._files(proc)["stdout"])
        self.assertEqual(
            self._files(proc)["stdout"], unknown_line.encode() + b"\n"
        )
        self.assertEqual(result["unknownMarkerLines"], 1)
        self.assertFalse(result["unknownMarkerTruncated"])

    def test_exact_boundary_joint_budget_stores_and_cap_plus_one_drops(self) -> None:
        """§4.1/§4.2 boundary semantics: combined stored bytes == cap stores
        everything; one byte over the cap (cap+1 needed) drops the batch."""
        unknown_line = MARKER_FAMILY_PREFIX + 'v2__{"value":9}'
        payload = '{"sourceResolverToolCallId":"call-1"}'
        size_unknown = len(unknown_line.encode()) + 1
        size_record = len(payload.encode()) + 1

        # Run A: cap == size_unknown + size_record (exact boundary) -> stored.
        cap = size_unknown + size_record
        script_a = self._write_script(
            "import sys\n"
            f"sys.stdout.write('{unknown_line}\\n')\n"
            f"sys.stdout.write('{MARKER_V1_PREFIX}' + '{payload}' + '\\n')\n"
            "sys.stdout.flush()\n",
            name="boundary_exact.py",
        )
        proc_a = self._run_wrapper(script_a, limits={"recordChannelMaxBytes": cap})
        result = self._summary(proc_a)
        self.assertTrue(result["recordSetComplete"])
        self.assertEqual(result["emittedRecordCount"], 1)
        self.assertEqual(result["unknownMarkerLines"], 1)
        self.assertFalse(result["unknownMarkerTruncated"])
        self.assertEqual(
            (result["emittedRecordBytes"] + result["emittedRecordCount"])
            + result["unknownMarkerBytes"],
            cap,
        )
        # Both classes reach the report stream: the known record re-marked
        # first, the audit line verbatim after it (§4.2 layout).
        self.assertEqual(
            self._files(proc_a)["stdout"],
            MARKER_V1_PREFIX.encode("ascii") + payload.encode() + b"\n"
            + unknown_line.encode() + b"\n",
        )

        # Run B: same cap with one more record needing size_record bytes
        # (joint total would be cap + size_record > cap) -> whole-batch drop.
        script_b = self._write_script(
            "import sys\n"
            f"sys.stdout.write('{unknown_line}\\n')\n"
            f"sys.stdout.write('{MARKER_V1_PREFIX}' + '{payload}' + '\\n')\n"
            f"sys.stdout.write('{MARKER_V1_PREFIX}' + '{payload}' + '\\n')\n"
            "sys.stdout.flush()\n",
            name="boundary_over.py",
        )
        proc_b = self._run_wrapper(script_b, limits={"recordChannelMaxBytes": cap})
        result = self._summary(proc_b)
        self.assertFalse(result["recordSetComplete"])
        self.assertEqual(
            result["dropReason"], f"recordChannelMaxBytes exceeded: limit={cap}"
        )
        # The audit transport survives the record-batch drop.  The
        # byte-budget drop exhausts the joint budget, so the audit
        # truncation flag is set at the drop itself — even though no further
        # audit line arrived afterwards (§4.1/§4.2).
        self.assertEqual(result["unknownMarkerLines"], 1)
        self.assertTrue(result["unknownMarkerTruncated"])
        self.assertEqual(
            self._files(proc_b)["stdout"], unknown_line.encode() + b"\n"
        )
        self.assertNotIn(
            MARKER_V1_PREFIX.encode("ascii"), self._files(proc_b)["stdout"]
        )

        # Run C: a lone record one byte over a tight cap -> dropped as well.
        cap_c = size_record - 1
        script_c = self._write_script(
            "import sys\n"
            f"sys.stdout.write('{MARKER_V1_PREFIX}' + '{payload}' + '\\n')\n"
            "sys.stdout.flush()\n",
            name="boundary_plus_one.py",
        )
        proc_c = self._run_wrapper(script_c, limits={"recordChannelMaxBytes": cap_c})
        result = self._summary(proc_c)
        self.assertFalse(result["recordSetComplete"])
        self.assertEqual(
            result["dropReason"], f"recordChannelMaxBytes exceeded: limit={cap_c}"
        )
        self.assertEqual(result["emittedRecordCount"], 0)
        self.assertEqual(result["recordDigest"], EMPTY_BATCH_DIGEST)

    def test_timeout_kills_entire_process_group_and_still_emits_envelope(self) -> None:
        """§7.1 实施方式 6 + §7.1 风险清单 (line 864): on timeout the wrapper
        kills the ENTIRE process group (no orphan grandchild survives in the
        reused container) and still emits the envelope with a non-zero
        exit/signal translation."""
        script = self._write_script(
            "import os, subprocess, sys, time\n"
            "pid_file = os.path.join(\n"
            "    os.path.dirname(os.path.abspath(__file__)), 'grandchild.pid')\n"
            "grandchild = subprocess.Popen(\n"
            "    [sys.executable, '-c', 'import time\\nwhile True:\\n    time.sleep(1)'])\n"
            "with open(pid_file, 'w') as handle:\n"
            "    handle.write(str(grandchild.pid))\n"
            "while True:\n"
            "    time.sleep(0.1)\n"
        )
        # subprocess.run raises TimeoutExpired if the wrapper fails to
        # terminate itself around its own timeoutSeconds (§7.1 实施方式 6).
        proc = self._run_wrapper(script, timeout_seconds=2)

        result = self._summary(proc)
        # Exact signal translation (negative exit code vs 128+signal) awaits
        # CONTRACT_BASE_SHA; the spec only fixes that it must be non-zero.
        self.assertNotEqual(result["exitCode"], 0)
        self.assertFalse((self.task_dir / "capture").exists())

        pid_path = self.task_dir / "grandchild.pid"
        self.assertTrue(pid_path.exists(), "user script did not record grandchild pid")
        grandchild_pid = int(pid_path.read_text(encoding="utf-8").strip())
        deadline = time.monotonic() + 10.0
        while True:
            try:
                os.kill(grandchild_pid, 0)
            except ProcessLookupError:
                break  # grandchild is gone: the whole process group was killed
            self.assertLess(
                time.monotonic(),
                deadline,
                f"grandchild pid {grandchild_pid} survived the wrapper timeout "
                "(process group was not killed, §7.1 实施方式 6)",
            )
            time.sleep(0.2)

    def test_wrapper_never_reprints_user_output_to_its_own_streams(self) -> None:
        """§7.1 实施方式 2 + §18 stop condition (line 1571): nothing
        user-produced may reach the wrapper's own stdout/stderr in PLAINTEXT.
        The envelope on stdout carries user bytes only base64-encoded (pure
        ASCII, no marker or payload text), so a raw token or marker prefix
        appearing in either stream is a leak."""
        token = "AF_USER_TOKEN_9f2c7e"
        script = self._write_script(
            "import sys\n"
            f"token = '{token}'\n"
            "sys.stdout.write(token + '-out\\n')\n"
            "sys.stderr.write(token + '-err\\n')\n"
            "sys.stdout.write('__AF_FINANCE_RESULT_v1__'\n"
            "    + '{\"sourceResolverToolCallId\":\"call-1\",\"token\":\"' + token + '\"}\\n')\n"
            "sys.stdout.flush()\n"
            "sys.stderr.flush()\n"
        )
        proc = self._run_wrapper(script)

        wrapper_stdout = proc.stdout.decode("utf-8", errors="replace")
        wrapper_stderr = proc.stderr.decode("utf-8", errors="replace")
        self.assertNotIn(token, wrapper_stdout)
        self.assertNotIn(token, wrapper_stderr)
        self.assertNotIn(MARKER_V1_PREFIX, wrapper_stdout)
        self.assertNotIn(MARKER_V1_PREFIX, wrapper_stderr)
        # The record DID reach the host — inside the envelope's report
        # stream, re-marked, token base64-encoded.
        self.assertIn(
            MARKER_V1_PREFIX.encode("ascii") + b'{"sourceResolverToolCallId":"call-1"',
            self._files(proc)["stdout"],
        )

    def test_no_capture_directory_is_created_envelope_comes_from_memory(self) -> None:
        """内存采集模型的核心反面断言：不管哪类通道有内容，包装器都不创建
        capture 目录——分类产物只活在包装器私有内存里，宿主机从信封拿数据，
        没有任何落盘文件可被用户代码抢先写、改、删。"""
        payload = '{"sourceResolverToolCallId":"call-1"}'
        unknown = MARKER_FAMILY_PREFIX + 'v2__{"value":9}'
        script = self._write_script(
            "import sys\n"
            "sys.stdout.write('plain\\n')\n"
            f"sys.stdout.write('{MARKER_V1_PREFIX}' + '{payload}' + '\\n')\n"
            f"sys.stdout.write('{unknown}\\n')\n"
            "sys.stderr.write('err-line\\n')\n"
            "sys.stdout.flush()\n"
            "sys.stderr.flush()\n"
        )
        proc = self._run_wrapper(script)

        files = self._files(proc)  # helper also asserts no capture/ dir
        self.assertEqual(
            files["stdout"],
            b"plain\n"
            + MARKER_V1_PREFIX.encode("ascii") + payload.encode() + b"\n"
            + unknown.encode() + b"\n",
        )
        self.assertEqual(files["stderr"], b"err-line\n")
        result = json.loads(files["capture-result.json"].decode("utf-8"))
        self.assertEqual(result["emittedRecordCount"], 1)
        self.assertEqual(result["unknownMarkerLines"], 1)


class CaptureInvariantTest(unittest.TestCase):
    """包装器内部不变量断言（``_assert_capture_invariants``）的单测。

    拼回移进包装器之后，旧链路里宿主机侧「逐文件核验＋交叉核对摘要」的
    失败关闭语义变成「内存缓冲与摘要互相印证」：摘要与缓冲由同一段代码
    产出，任何分歧都是缺陷，必须抛 ``CaptureInvariantError`` 且不发信封。
    这里用真实的内存通道对象构造一致基线，再逐项篡改摘要，钉住每条不变量
    都会失败关闭——包括旧文件版读回测试里「digest 不符」「审计行缺标记
    前缀」这两个覆盖点（信封模型下宿主机无法核验它们，只能由包装器在
    发信封前把关）。"""

    def setUp(self) -> None:
        self.wrapper = importlib.import_module("app.bounded_exec_wrapper")

    def _baseline(
        self,
        *,
        ordinary=b"rows=5\n",
        stderr=b"",
        payloads=(),
        audit=(),
        limits=None,
    ):
        """用真实通道对象构造一份一致的 (summary, buffers, reportable)。"""
        limits = dict(
            limits
            or {
                "stdoutMaxBytes": 1024 * 1024,
                "stderrMaxBytes": 256 * 1024,
                "recordChannelMaxBytes": 256 * 1024,
                "recordChannelMaxRecords": 128,
            }
        )
        wrapper = self.wrapper
        stdout_sink = wrapper._BoundedByteSink(limits["stdoutMaxBytes"])
        stdout_sink.write(ordinary)
        stderr_sink = wrapper._BoundedByteSink(limits["stderrMaxBytes"])
        stderr_sink.write(stderr)
        budget = wrapper._JointByteBudget(limits["recordChannelMaxBytes"])
        records = wrapper._RecordChannel(
            limits["recordChannelMaxRecords"], budget
        )
        for payload in payloads:
            records.add(payload)
        audit_channel = wrapper._UnknownMarkerAudit(budget)
        for line in audit:
            audit_channel.add(line)
        summary = {
            "exitCode": 0,
            "ordinaryStdoutBytes": stdout_sink.stored_bytes,
            "stderrBytes": stderr_sink.stored_bytes,
            "stdoutTruncated": stdout_sink.truncated,
            "stderrTruncated": stderr_sink.truncated,
            "emittedRecordCount": records.emitted_count,
            "emittedRecordBytes": records.emitted_bytes,
            "recordSetComplete": records.complete,
            "dropReason": records.drop_reason,
            "recordDigest": records.record_digest,
            "unknownMarkerLines": audit_channel.stored_lines,
            "unknownMarkerBytes": audit_channel.stored_bytes,
            "unknownMarkerTruncated": audit_channel.truncated,
            "cancelObserved": False,
        }
        reportable = wrapper.reassemble_bounded_stdout(
            stdout_sink.data,
            records.stored_payloads,
            limits["stdoutMaxBytes"],
            audit_channel.stored_lines_verbatim,
        )
        buffers = {
            "ordinary": stdout_sink.data,
            "stderr_bytes": stderr_sink.data,
            "record_payloads": records.stored_payloads,
            "audit_lines": audit_channel.stored_lines_verbatim,
            "limits": limits,
            "reportable_stdout": reportable,
        }
        return summary, buffers

    def _assert_ok(self, summary, buffers) -> None:
        # 一致基线必须原样通过：先证明断言本身没有误报。
        self.wrapper._assert_capture_invariants(summary, **buffers)

    def _assert_rejected(self, summary, buffers, fragment: str) -> None:
        with self.assertRaisesRegex(
            self.wrapper.CaptureInvariantError, fragment
        ):
            self.wrapper._assert_capture_invariants(summary, **buffers)

    def test_consistent_baseline_passes(self) -> None:
        summary, buffers = self._baseline(payloads=[b'{"a":1}'], stderr=b"e\n")
        self._assert_ok(summary, buffers)

    def test_digest_mismatch_raises(self) -> None:
        summary, buffers = self._baseline(payloads=[b'{"a":1}'])
        summary["recordDigest"] = "0" * 64
        self._assert_rejected(summary, buffers, "recordDigest mismatch")

    def test_audit_line_lacking_marker_prefix_raises(self) -> None:
        # 审计通道接受任何行；不变量在发信封前把关「审计行必须带标记族前缀」
        # （旧文件版读回测试的覆盖点移到这里）。
        summary, buffers = self._baseline(audit=[b"not-a-marker-line"])
        self._assert_rejected(summary, buffers, "marker family prefix")

    def test_record_count_mismatch_raises(self) -> None:
        summary, buffers = self._baseline(payloads=[b'{"a":1}'])
        summary["emittedRecordCount"] = 2
        self._assert_rejected(summary, buffers, "emittedRecordCount")

    def test_record_bytes_mismatch_raises(self) -> None:
        summary, buffers = self._baseline(payloads=[b'{"a":1}'])
        summary["emittedRecordBytes"] = 99
        self._assert_rejected(summary, buffers, "emittedRecordBytes")

    def test_audit_line_count_mismatch_raises(self) -> None:
        unknown = b"__AF_FINANCE_RESULT_v2__" + b'{"value":9}'
        summary, buffers = self._baseline(audit=[unknown])
        summary["unknownMarkerLines"] = 3
        self._assert_rejected(summary, buffers, "unknownMarkerLines")

    def test_audit_bytes_mismatch_raises(self) -> None:
        unknown = b"__AF_FINANCE_RESULT_v2__" + b'{"value":9}'
        summary, buffers = self._baseline(audit=[unknown])
        summary["unknownMarkerBytes"] = 99
        self._assert_rejected(summary, buffers, "unknownMarkerBytes")

    def test_complete_with_nonempty_drop_reason_raises(self) -> None:
        summary, buffers = self._baseline()
        summary["dropReason"] = "contradiction"
        self._assert_rejected(summary, buffers, "dropReason is non-empty")

    def test_incomplete_without_drop_reason_raises(self) -> None:
        summary, buffers = self._baseline()
        summary["recordSetComplete"] = False
        self._assert_rejected(summary, buffers, "non-empty dropReason")

    def test_dropped_batch_must_leave_nothing_behind(self) -> None:
        summary, buffers = self._baseline(payloads=[b'{"a":1}'])
        # 模拟「整批放弃却没清空缓冲」的缺陷：complete=false 但缓冲仍有记录。
        summary["recordSetComplete"] = False
        summary["dropReason"] = "recordChannelMaxRecords exceeded: limit=0"
        self._assert_rejected(
            summary, buffers, "must leave nothing behind"
        )

    def test_dropped_batch_excludes_record_counters_from_report_stream(self) -> None:
        # 整批放弃时计数器保留存量、报告流不含记录行：期望长度公式必须把
        # 已知记录两项归零，否则长度断言会把被弃记录算进报告流。
        payloads = [b'{"a":1}', b'{"b":2}']
        summary, buffers = self._baseline(payloads=payloads)
        summary["recordSetComplete"] = False
        summary["dropReason"] = "recordChannelMaxRecords exceeded: limit=1"
        buffers["record_payloads"] = []
        buffers["reportable_stdout"] = self.wrapper.reassemble_bounded_stdout(
            buffers["ordinary"],
            [],
            buffers["limits"]["stdoutMaxBytes"],
            buffers["audit_lines"],
        )
        expected = self.wrapper._expected_reportable_stdout_length(
            summary, buffers["ordinary"]
        )
        self.assertEqual(expected, len(buffers["ordinary"]))
        self._assert_ok(summary, buffers)

    def test_joint_byte_budget_over_raises(self) -> None:
        payloads = [b'{"a":1}' + b"x" * 600]
        audit = [b"__AF_FINANCE_RESULT_v2__" + b"y" * 600]
        summary, buffers = self._baseline(payloads=payloads, audit=audit)
        # 每一类单独都在各自小额预算内，联合超出。
        buffers["limits"]["recordChannelMaxBytes"] = 1024
        self._assert_rejected(summary, buffers, "jointly")

    def test_reportable_length_mismatch_raises(self) -> None:
        summary, buffers = self._baseline(payloads=[b'{"a":1}'])
        buffers["reportable_stdout"] = buffers["reportable_stdout"] + b"tail\n"
        self._assert_rejected(summary, buffers, "expected")

    def test_ordinary_segment_not_a_prefix_raises(self) -> None:
        # 总长度保持不变，只换掉报告流头部：长度断言放行、前缀断言必须拦下。
        summary, buffers = self._baseline(ordinary=b"rows=5\n")
        reportable = buffers["reportable_stdout"]
        buffers["reportable_stdout"] = b"TAMPERE" + reportable[len(b"TAMPERE"):]
        self._assert_rejected(summary, buffers, "prefix")

    def test_ordinary_over_stdout_cap_raises(self) -> None:
        summary, buffers = self._baseline(ordinary=b"o" * 2048)
        buffers["limits"]["stdoutMaxBytes"] = 1024
        self._assert_rejected(summary, buffers, "stdoutMaxBytes")

    def test_stderr_over_stderr_cap_raises(self) -> None:
        summary, buffers = self._baseline(stderr=b"e" * 2048)
        buffers["limits"]["stderrMaxBytes"] = 1024
        self._assert_rejected(summary, buffers, "stderrMaxBytes")

    def test_record_count_over_frozen_cap_raises(self) -> None:
        payloads = [b'{"a":1}', b'{"b":2}', b'{"c":3}']
        summary, buffers = self._baseline(payloads=payloads)
        buffers["limits"]["recordChannelMaxRecords"] = 2
        self._assert_rejected(summary, buffers, "recordChannelMaxRecords")


class RecordDigestReferenceTest(unittest.TestCase):
    """Pure-logic §4.1 batch-digest tests.

    These must PASS even before ``app.bounded_exec_wrapper`` exists; the
    reference helper below is the normative reading of the spec rule.
    """

    @staticmethod
    def _reference_batch_digest(payloads) -> str:
        # Reference implementation of spec §4.1 批次摘要规则:
        # batch digest = SHA-256 over the sequence of
        # [4-byte big-endian length || rawPayload UTF-8] for each record in
        # original order; empty batch = SHA-256 of empty bytes.
        hasher = hashlib.sha256()
        for payload in payloads:
            raw = payload.encode("utf-8")
            hasher.update(struct.pack(">I", len(raw)))
            hasher.update(raw)
        return hasher.hexdigest()

    def test_reference_batch_digest_matches_hardcoded_values(self) -> None:
        """§4.1: verify the reference rule against expected digests computed
        ahead of time with python3 hashlib/struct (two tiny payloads, one of
        them multi-byte UTF-8, plus the empty batch)."""
        self.assertEqual(
            self._reference_batch_digest([]),
            "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
        )
        self.assertEqual(
            self._reference_batch_digest(['{"a":1}']),
            "3c08fd5e67b6124539ce88879c8cc4cbfd872432a07b202c8f0004a28ba1fb14",
        )
        self.assertEqual(
            self._reference_batch_digest(['{"a":1}', '{"名称":"净值"}']),
            "30c19f005bb51ff938853596a0cbd906090b2c4c131f23c43d8426615ba29d0c",
        )

    def test_wrapper_module_digest_matches_reference_when_available(self) -> None:
        """§4.1: once ``app.bounded_exec_wrapper`` lands, its batch digest
        must match the reference rule bit-for-bit. Fails with
        ModuleNotFoundError until then. Exact exported function name awaits
        CONTRACT_BASE_SHA."""
        try:
            wrapper = importlib.import_module("app.bounded_exec_wrapper")
        except ModuleNotFoundError as exc:
            self.fail(
                "app.bounded_exec_wrapper is not implemented yet (spec §7.1): "
                f"{exc}"
            )
        digest_fn = None
        for name in ("record_batch_digest", "batch_digest", "compute_record_digest"):
            candidate = getattr(wrapper, name, None)
            if callable(candidate):
                digest_fn = candidate
                break
        if digest_fn is None:
            self.fail(
                "no record batch digest function found on "
                "app.bounded_exec_wrapper; exported name awaits CONTRACT_BASE_SHA"
            )
        payloads = ['{"a":1}', '{"名称":"净值"}']
        self.assertEqual(
            digest_fn(payloads),
            self._reference_batch_digest(payloads),
        )
        self.assertEqual(digest_fn([]), EMPTY_BATCH_DIGEST)


class ProcessTreeSweepTest(unittest.TestCase):
    """P0-2 (codex b39f5e6b / 1d81ca85): bounded post-exit process-tree
    cleanup.  A child that exits promptly may leave grandchildren that
    inherited the capture pipes; the drain threads only reach EOF when the
    LAST pipe holder dies, so the wrapper must actively sweep the tree —
    promptly, and with no survivor — instead of blocking to its own timeout
    and still reporting success (the live red baseline f319ad54: main
    exit(0) + sleep-120 grandchild produced wrapperExitCode 0 after ~30s
    with the grandchild still alive).

    Non-docker: these run on the macOS host (no /proc, no prctl) and pin
    the ppid-chain + lsof pipe-holder fallback; the Linux subreaper + /proc
    path is exercised by the docker-gated codex repro in
    tests/test_wrapper_uid_isolation.py.
    """

    def setUp(self) -> None:
        self.wrapper = importlib.import_module("app.bounded_exec_wrapper")
        self._tmp = tempfile.TemporaryDirectory(prefix="af-sweep-test-")
        self.task_dir = Path(self._tmp.name).resolve()

    def tearDown(self) -> None:
        self._tmp.cleanup()

    def _write_script(self, source: str) -> Path:
        script = self.task_dir / "user_code.py"
        script.write_text(source, encoding="utf-8")
        return script

    def _run_wrapper(self, script: Path, timeout_seconds: int = 30):
        # D15 §4.2 (Scenario B): wrapper-input now carries AF_TASK_* in
        # taskEnvironment + a task-local taskWorkspace, replacing the legacy
        # global /sandbox/sitecustomize.py bootstrap.
        task_workspace = str(self.task_dir)
        task_env = {
            "AF_TASK_WORKSPACE": task_workspace,
            "AF_TASK_ARTIFACT_DIR": f"{task_workspace}/artifacts",
            "AF_TASK_TMP_DIR": f"{task_workspace}/tmp",
            "AF_TASK_METRICS_PATH": f"{task_workspace}/metrics/loader.jsonl",
        }
        payload = {
            "scriptPath": str(script),
            "timeoutSeconds": timeout_seconds,
            "effectiveOutputLimits": dict(DEFAULT_LIMITS),
            "runtimeEnvironmentPath": str(self.task_dir / "runtime-environment.json"),
            "taskWorkspace": task_workspace,
            "taskEnvironment": task_env,
            "loaderPythonPath": task_workspace,
        }
        (self.task_dir / "runtime-environment.json").write_text("{}", encoding="utf-8")
        input_path = self.task_dir / "wrapper-input.json"
        input_path.write_text(json.dumps(payload), encoding="utf-8")
        started = time.monotonic()
        completed = subprocess.run(
            [sys.executable, "-m", "app.bounded_exec_wrapper", str(input_path)],
            cwd=SERVICE_ROOT,
            capture_output=True,
            timeout=90,
        )
        return completed, time.monotonic() - started

    def _summary(self, completed: subprocess.CompletedProcess) -> dict:
        _, files = _parse_envelope(completed)
        return json.loads(files["capture-result.json"].decode("utf-8"))

    def _assert_grandchild_dead(self, wall_seconds: float) -> None:
        pid_path = self.task_dir / "grandchild.pid"
        self.assertTrue(pid_path.exists(), "user script did not record the grandchild pid")
        grandchild_pid = int(pid_path.read_text(encoding="utf-8").strip())
        deadline = time.monotonic() + 10.0
        while True:
            try:
                os.kill(grandchild_pid, 0)
            except ProcessLookupError:
                return  # gone: the sweep killed it
            self.assertLess(
                time.monotonic(),
                deadline,
                f"grandchild pid {grandchild_pid} survived the wrapper "
                f"(wall {wall_seconds:.1f}s) — the process-tree sweep missed it",
            )
            time.sleep(0.2)

    def test_exit0_with_slow_writing_grandchild_returns_promptly_and_kills_it(self) -> None:
        """(i) main exit(0) + long-lived grandchild inheriting stdout and
        writing slowly: prompt return (no 30s drain block), grandchild dead
        after the wrapper, its pre-kill output captured bounded, and the
        child's own exit code still reported as 0."""
        grandchild_src = (
            "import sys, time\n"
            "sys.stdout.write('gc-slow-line\\n')\n"
            "sys.stdout.flush()\n"
            "time.sleep(120)\n"
        )
        script = self._write_script(
            "import os, subprocess, sys\n"
            "pid_file = os.path.join(\n"
            "    os.path.dirname(os.path.abspath(__file__)), 'grandchild.pid')\n"
            "grandchild = subprocess.Popen(\n"
            f"    [sys.executable, '-c', {grandchild_src!r}])\n"
            "with open(pid_file, 'w') as handle:\n"
            "    handle.write(str(grandchild.pid))\n"
            "sys.stdout.write('main-line\\n')\n"
            "sys.exit(0)\n"
        )
        completed, wall = self._run_wrapper(script)
        self.assertEqual(
            completed.returncode, 0,
            f"wrapper must exit 0 with an envelope; stderr={completed.stderr!r}",
        )
        # Prompt: bounded sweep (~3s budget) + enumeration overhead, never
        # the old ~30s drain join.
        self.assertLess(wall, 15.0, f"wrapper blocked {wall:.1f}s on the grandchild")
        summary = self._summary(completed)
        self.assertEqual(summary["exitCode"], 0)  # the child's OWN exit code
        _, files = _parse_envelope(completed)
        stdout_bytes = files["stdout"]
        self.assertIn(b"main-line\n", stdout_bytes)
        self.assertIn(b"gc-slow-line\n", stdout_bytes)  # pre-kill output kept
        self._assert_grandchild_dead(wall)

    def test_silent_grandchild_holding_stdout_is_killed_so_eof_is_reached(self) -> None:
        """(ii) a grandchild that holds the stdout fd but writes NOTHING
        still blocks EOF; the sweep must kill it so the wrapper returns."""
        grandchild_src = "import time\ntime.sleep(120)\n"
        script = self._write_script(
            "import os, subprocess, sys\n"
            "pid_file = os.path.join(\n"
            "    os.path.dirname(os.path.abspath(__file__)), 'grandchild.pid')\n"
            "grandchild = subprocess.Popen(\n"
            f"    [sys.executable, '-c', {grandchild_src!r}])\n"
            "with open(pid_file, 'w') as handle:\n"
            "    handle.write(str(grandchild.pid))\n"
            "sys.exit(0)\n"
        )
        completed, wall = self._run_wrapper(script)
        self.assertEqual(completed.returncode, 0, repr(completed.stderr))
        self.assertLess(wall, 15.0, f"wrapper blocked {wall:.1f}s on a silent pipe holder")
        self.assertEqual(self._summary(completed)["exitCode"], 0)
        self._assert_grandchild_dead(wall)

    def test_escaped_session_grandchild_is_killed_too(self) -> None:
        """(iii) a grandchild in its OWN session (start_new_session=True)
        escapes the process-group kill and — on macOS — is reparented to
        launchd, breaking ppid chains; the pipe-holder correlation must
        still find and kill it (on Linux the subreaper reparents it to the
        wrapper instead)."""
        grandchild_src = (
            "import sys, time\n"
            "sys.stdout.write('escaped-gc\\n')\n"
            "sys.stdout.flush()\n"
            "time.sleep(120)\n"
        )
        script = self._write_script(
            "import os, subprocess, sys\n"
            "pid_file = os.path.join(\n"
            "    os.path.dirname(os.path.abspath(__file__)), 'grandchild.pid')\n"
            "grandchild = subprocess.Popen(\n"
            f"    [sys.executable, '-c', {grandchild_src!r}],\n"
            "    start_new_session=True)\n"
            "with open(pid_file, 'w') as handle:\n"
            "    handle.write(str(grandchild.pid))\n"
            "sys.exit(0)\n"
        )
        completed, wall = self._run_wrapper(script)
        self.assertEqual(completed.returncode, 0, repr(completed.stderr))
        self.assertLess(wall, 15.0, f"wrapper blocked {wall:.1f}s on an escaped grandchild")
        self.assertEqual(self._summary(completed)["exitCode"], 0)
        _, files = _parse_envelope(completed)
        self.assertIn(b"escaped-gc\n", files["stdout"])
        self._assert_grandchild_dead(wall)


class StreamingClassifierTest(unittest.TestCase):
    """P0-3 (codex 21aaf3b8): the bounded streaming line state machine.

    Unit tier over ``_StreamingStdoutClassifier``: the old
    ``pending + chunk`` accumulation is gone, so a no-newline stdout can
    never grow pending unbounded (quadratic concat -> OOM), while marker
    classification semantics stay EXACTLY the frozen classify_line rules.
    The channels are pure in-memory objects — no files anywhere.
    """

    def setUp(self) -> None:
        self.wrapper = importlib.import_module("app.bounded_exec_wrapper")
        self._tmp = tempfile.TemporaryDirectory(prefix="af-classifier-test-")
        self.dir = Path(self._tmp.name)

    def tearDown(self) -> None:
        self._tmp.cleanup()

    def _make(
        self,
        *,
        stdout_cap: int = 1024 * 1024,
        record_budget: int = 256 * 1024,
        max_records: int = 128,
    ):
        sink = self.wrapper._BoundedByteSink(stdout_cap)
        budget = self.wrapper._JointByteBudget(record_budget)
        records = self.wrapper._RecordChannel(max_records, budget)
        audit = self.wrapper._UnknownMarkerAudit(budget)
        classifier = self.wrapper._StreamingStdoutClassifier(
            sink, records, audit, budget
        )
        return classifier, sink, records, audit, budget

    def test_64mb_single_nonewline_ordinary_stays_bounded_and_linear(self) -> None:
        """(i) 64 MB of no-newline ordinary bytes through a 1 MB cap:
        pending stays bounded (instrumented), the sink stores exactly the
        cap, truncated flips, and wall time stays linear."""
        cap = 1024 * 1024
        classifier, sink, records, audit, budget = self._make(stdout_cap=cap)
        payload = b"o" * (64 * 1024 * 1024)
        started = time.monotonic()
        classifier.feed(payload)
        classifier.finalize()
        wall = time.monotonic() - started
        self.assertEqual(sink.stored_bytes, cap)
        self.assertTrue(sink.truncated)
        # Ordinary data never accumulates: pending is bounded by the marker
        # family prefix probe regardless of the unterminated line's length.
        marker_family = len(MARKER_FAMILY_PREFIX)
        self.assertLessEqual(classifier.max_pending_bytes, marker_family)
        self.assertLess(wall, 10.0, f"64MB feed took {wall:.1f}s (not linear?)")
        self.assertEqual(records.emitted_count, 0)
        self.assertTrue(records.complete)

    def test_marker_prefix_split_across_chunks_still_classifies(self) -> None:
        """(iii) the v1 marker prefix arriving split across chunk boundaries
        ('__AF_FIN' + 'ANCE_RESULT_v1__' + rest) is still one record."""
        classifier, sink, records, audit, budget = self._make()
        classifier.feed(b"__AF_FIN")
        classifier.feed(b"ANCE_RESULT_v1__")
        classifier.feed(b'{"a":1}\n')
        classifier.finalize()
        self.assertEqual(records.emitted_count, 1)
        self.assertEqual(records.emitted_bytes, len('{"a":1}'))
        self.assertTrue(records.complete)
        self.assertEqual(sink.stored_bytes, 0)
        self.assertEqual(audit.stored_lines, 0)

    def test_overlong_unterminated_v1_line_drops_the_batch(self) -> None:
        """(iv) a v1 marker line that never terminates and outruns the joint
        budget + slack applies the SAME whole-batch-drop as a completed
        over-limit line: byte-budget drop exhausts the budget."""
        classifier, sink, records, audit, budget = self._make(record_budget=100)
        classifier.feed(MARKER_V1_PREFIX.encode("ascii") + b"y" * 500)
        classifier.feed(b"\n")
        classifier.finalize()
        self.assertFalse(records.complete)
        self.assertEqual(
            records.drop_reason,
            "recordChannelMaxBytes exceeded: limit=100",
        )
        self.assertTrue(budget.exhausted)
        self.assertTrue(audit.truncated)  # frozen post-byte-drop rule
        self.assertGreater(classifier.discarded_marker_bytes, 0)
        self.assertEqual(sink.stored_bytes, 0)  # never ordinary stdout
        # 整批放弃：缓冲不留任何 payload。
        self.assertEqual(records.stored_payloads, [])

    def test_overlong_unterminated_v1_line_count_limit_drops_first(self) -> None:
        """(iv) count-limit branch order preserved on overflow: with the
        record count already exhausted the drop reason is the COUNT reason
        and the joint budget stays open for audit lines."""
        classifier, sink, records, audit, budget = self._make(
            record_budget=100000, max_records=0
        )
        classifier.feed(MARKER_V1_PREFIX.encode("ascii") + b"y" * 500)
        classifier.feed(b"\n")
        classifier.finalize()
        self.assertFalse(records.complete)
        self.assertEqual(
            records.drop_reason,
            "recordChannelMaxRecords exceeded: limit=0",
        )
        self.assertFalse(budget.exhausted)

    def test_overlong_unterminated_unknown_marker_truncates_audit_only(self) -> None:
        """(iv) an unknown-version marker line that never terminates and
        outruns the budget sets the audit truncation flag WITHOUT dropping
        the v1 batch (unknown-truncated semantics)."""
        classifier, sink, records, audit, budget = self._make(record_budget=100)
        classifier.feed(MARKER_FAMILY_PREFIX.encode("ascii") + b"v9_" + b"z" * 500)
        classifier.feed(b"\n")
        classifier.finalize()
        self.assertTrue(records.complete)
        self.assertEqual(records.drop_reason, "")
        self.assertTrue(audit.truncated)
        self.assertEqual(audit.stored_lines, 0)
        self.assertGreater(classifier.discarded_marker_bytes, 0)

    def test_ordinary_long_line_then_marker_keeps_order_and_classes(self) -> None:
        """(v) an ordinary long line followed by a marker line: order and
        classification preserved, ordinary bounded by its own cap, record
        stored, whole-batch-drop invariant intact."""
        classifier, sink, records, audit, budget = self._make(stdout_cap=1000)
        classifier.feed(b"o" * 100000 + b"\n")
        classifier.feed(MARKER_V1_PREFIX.encode("ascii") + b'{"a":1}\n')
        classifier.finalize()
        self.assertEqual(sink.stored_bytes, 1000)
        self.assertTrue(sink.truncated)
        self.assertEqual(records.emitted_count, 1)
        self.assertTrue(records.complete)
        self.assertEqual(audit.stored_lines, 0)

    def test_unterminated_marker_prefix_at_eof_routes_like_legacy(self) -> None:
        """EOF with a pending COMPLETE family prefix audits it verbatim
        (legacy classify_line(line, False)); a PARTIAL prefix flushes to the
        ordinary sink."""
        classifier, sink, records, audit, budget = self._make()
        classifier.feed(MARKER_FAMILY_PREFIX.encode("ascii"))
        classifier.finalize()
        self.assertEqual(audit.stored_lines, 1)
        self.assertEqual(sink.stored_bytes, 0)

        classifier2, sink2, records2, audit2, _ = self._make()
        classifier2.feed(b"__AF_FIN")
        classifier2.finalize()
        self.assertEqual(audit2.stored_lines, 0)
        self.assertEqual(sink2.stored_bytes, len(b"__AF_FIN"))


class StreamingStdoutEndToEndTest(unittest.TestCase):
    """P0-3 (codex 21aaf3b8) end-to-end tier: the REAL wrapper subprocess
    bounds a multi-MB no-newline stdout at the frozen cap and the child
    still exits normally."""

    def setUp(self) -> None:
        importlib.import_module("app.bounded_exec_wrapper")
        self._tmp = tempfile.TemporaryDirectory(prefix="af-stdout-e2e-")
        self.task_dir = Path(self._tmp.name).resolve()

    def tearDown(self) -> None:
        self._tmp.cleanup()

    def test_multimegabyte_nonewline_stdout_is_bounded_and_child_succeeds(self) -> None:
        """(ii) the child writes 8 MB with NO newline under a 64 KB stdout
        cap: it exits normally, the report stream's ordinary segment is
        EXACTLY the cap, truncated=true, and the wrapper emits one envelope
        promptly."""
        cap = 64 * 1024
        script = self.task_dir / "user_code.py"
        script.write_text(
            "import sys\n"
            "sys.stdout.write('A' * (8 * 1024 * 1024))\n"
            "sys.stdout.flush()\n"
            "sys.exit(0)\n",
            encoding="utf-8",
        )
        payload = {
            "scriptPath": str(script),
            "timeoutSeconds": 30,
            "effectiveOutputLimits": {
                **DEFAULT_LIMITS,
                "stdoutMaxBytes": cap,
            },
            "runtimeEnvironmentPath": str(self.task_dir / "runtime-environment.json"),
            # D15 §4.2 (Scenario B): task-scoped AF_TASK_* isolation.
            "taskWorkspace": str(self.task_dir),
            "taskEnvironment": {
                "AF_TASK_WORKSPACE": str(self.task_dir),
                "AF_TASK_ARTIFACT_DIR": f"{self.task_dir}/artifacts",
                "AF_TASK_TMP_DIR": f"{self.task_dir}/tmp",
                "AF_TASK_METRICS_PATH": f"{self.task_dir}/metrics/loader.jsonl",
            },
            "loaderPythonPath": str(self.task_dir),
        }
        (self.task_dir / "runtime-environment.json").write_text("{}", encoding="utf-8")
        input_path = self.task_dir / "wrapper-input.json"
        input_path.write_text(json.dumps(payload), encoding="utf-8")
        started = time.monotonic()
        completed = subprocess.run(
            [sys.executable, "-m", "app.bounded_exec_wrapper", str(input_path)],
            cwd=SERVICE_ROOT,
            capture_output=True,
            timeout=90,
        )
        wall = time.monotonic() - started
        self.assertEqual(completed.returncode, 0, repr(completed.stderr[:512]))
        self.assertLess(wall, 30.0)
        _, files = _parse_envelope(completed)
        summary = json.loads(files["capture-result.json"].decode("utf-8"))
        self.assertEqual(summary["exitCode"], 0)
        self.assertEqual(summary["ordinaryStdoutBytes"], cap)
        self.assertTrue(summary["stdoutTruncated"])
        self.assertEqual(len(files["stdout"]), cap)
        self.assertEqual(files["stdout"], b"A" * cap)
        self.assertFalse((self.task_dir / "capture").exists())


if __name__ == "__main__":
    unittest.main()
