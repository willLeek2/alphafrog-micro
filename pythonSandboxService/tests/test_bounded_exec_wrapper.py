"""Tests for the bounded execution wrapper ``app.bounded_exec_wrapper``.

The wrapper drains user stdout/stderr into bounded in-memory buffers and
hands the host one envelope on its own stdout. Finance ``report()`` lines
are ordinary print bytes; they are not split into a side channel.

Run: ``cd pythonSandboxService && python3 -m unittest tests.test_bounded_exec_wrapper -v``
"""

from __future__ import annotations

import base64
import hashlib
import importlib
import json
import os
import subprocess
import sys
import tempfile
import time
import unittest
from pathlib import Path

SERVICE_ROOT = Path(__file__).resolve().parents[1]

EMPTY_BATCH_DIGEST = hashlib.sha256(b"").hexdigest()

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
        finance_json = (
            '{"sourceResolverToolCallId":"call-1","token":"' + token + '"}'
        )
        script = self._write_script(
            "import sys\n"
            f"token = '{token}'\n"
            "sys.stdout.write(token + '-out\\n')\n"
            "sys.stderr.write(token + '-err\\n')\n"
            f"sys.stdout.write({finance_json!r} + '\\n')\n"
            "sys.stdout.flush()\n"
            "sys.stderr.flush()\n"
        )
        proc = self._run_wrapper(script)

        wrapper_stdout = proc.stdout.decode("utf-8", errors="replace")
        wrapper_stderr = proc.stderr.decode("utf-8", errors="replace")
        self.assertNotIn(token, wrapper_stdout)
        self.assertNotIn(token, wrapper_stderr)
        # User print bytes, including a JSON finance line, reach the host
        # inside the envelope stdout (base64), not as wrapper plaintext.
        self.assertIn(
            finance_json.encode("utf-8") + b"\n",
            self._files(proc)["stdout"],
        )

    def test_no_capture_directory_is_created_envelope_comes_from_memory(self) -> None:
        """内存采集模型的核心反面断言：不管哪类通道有内容，包装器都不创建
        capture 目录——分类产物只活在包装器私有内存里，宿主机从信封拿数据，
        没有任何落盘文件可被用户代码抢先写、改、删。"""
        payload = '{"sourceResolverToolCallId":"call-1"}'
        script = self._write_script(
            "import sys\n"
            "sys.stdout.write('plain\\n')\n"
            f"sys.stdout.write({payload!r} + '\\n')\n"
            "sys.stderr.write('err-line\\n')\n"
            "sys.stdout.flush()\n"
            "sys.stderr.flush()\n"
        )
        proc = self._run_wrapper(script)

        files = self._files(proc)  # helper also asserts no capture/ dir
        self.assertEqual(
            files["stdout"],
            b"plain\n" + payload.encode() + b"\n",
        )
        self.assertEqual(files["stderr"], b"err-line\n")
        result = json.loads(files["capture-result.json"].decode("utf-8"))
        self.assertEqual(result["emittedRecordCount"], 0)
        self.assertEqual(result["unknownMarkerLines"], 0)


class CaptureInvariantTest(unittest.TestCase):
    """包装器内部不变量断言（``_assert_capture_invariants``）的单测。"""

    def setUp(self) -> None:
        self.wrapper = importlib.import_module("app.bounded_exec_wrapper")

    def _baseline(self, *, ordinary=b"rows=5\n", stderr=b"", limits=None):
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
        summary = {
            "exitCode": 0,
            "ordinaryStdoutBytes": stdout_sink.stored_bytes,
            "stderrBytes": stderr_sink.stored_bytes,
            "stdoutTruncated": stdout_sink.truncated,
            "stderrTruncated": stderr_sink.truncated,
            "emittedRecordCount": 0,
            "emittedRecordBytes": 0,
            "recordSetComplete": True,
            "dropReason": "",
            "recordDigest": EMPTY_BATCH_DIGEST,
            "unknownMarkerLines": 0,
            "unknownMarkerBytes": 0,
            "unknownMarkerTruncated": False,
            "cancelObserved": False,
        }
        buffers = {
            "ordinary": stdout_sink.data,
            "stderr_bytes": stderr_sink.data,
            "limits": limits,
            "reportable_stdout": stdout_sink.data,
        }
        return summary, buffers

    def _assert_ok(self, summary, buffers) -> None:
        self.wrapper._assert_capture_invariants(summary, **buffers)

    def _assert_rejected(self, summary, buffers, fragment: str) -> None:
        with self.assertRaisesRegex(
            self.wrapper.CaptureInvariantError, fragment
        ):
            self.wrapper._assert_capture_invariants(summary, **buffers)

    def test_consistent_baseline_passes(self) -> None:
        summary, buffers = self._baseline(stderr=b"e\n")
        self._assert_ok(summary, buffers)

    def test_ordinary_over_stdout_cap_raises(self) -> None:
        summary, buffers = self._baseline(ordinary=b"o" * 2048)
        buffers["limits"]["stdoutMaxBytes"] = 1024
        self._assert_rejected(summary, buffers, "stdoutMaxBytes")

    def test_stderr_over_stderr_cap_raises(self) -> None:
        summary, buffers = self._baseline(stderr=b"e" * 2048)
        buffers["limits"]["stderrMaxBytes"] = 1024
        self._assert_rejected(summary, buffers, "stderrMaxBytes")

    def test_reportable_must_equal_ordinary(self) -> None:
        summary, buffers = self._baseline(ordinary=b"rows=5\n")
        buffers["reportable_stdout"] = b"TAMPERED\n"
        self._assert_rejected(summary, buffers, "must equal ordinary stdout")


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
