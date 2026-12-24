# === work-package-C (ccqwen) ===
"""Tests for app.security.container_copy — the non-root staging path (260818).

grace review on 874b77ad required the replacement copy path to PROVE, in
tests, that:

1. both config forms (username ``alphafrog-sandbox`` and numeric
   ``uid:gid``) resolve to a REAL non-zero ``(uid, gid)`` pair;
2. staging lands the file owned by the container user with the source
   file's permission bits, and re-staging over an existing file REPLACES
   it (never appends or degrades);
3. the non-root contract is enforced by the CONTAINER CREATION parameters
   (non-root --user, no-new-privileges, cap_drop ALL — see
   hardening.build_session_kwargs) plus the post-open live identity
   verification; production code never calls the library's root paths
   (``copy_to_runtime`` / ``_ensure_ownership``), which the source-scan
   test below pins structurally;
4. every production copy entry point routes through this module instead
   of ``session.copy_to_runtime`` (whose library implementation execs
   ``chown -R`` as root — see the module docstring of
   app/security/container_copy.py).

The docker ``put_archive`` call is faked host-side: the tar bytes are
parsed directly for the ownership/mode assertions and extracted onto the
host filesystem for the overwrite-behavior assertion.  No Docker
required.

Run from pythonSandboxService/:

    python3 -m unittest tests.test_container_copy -v
"""

from __future__ import annotations

import ast
import io
import os
import sys
import tarfile
import types
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest import mock

# Host-runnable llm_sandbox stub (same pattern as the other suites).
if "llm_sandbox" not in sys.modules:
    _llm_sandbox = types.ModuleType("llm_sandbox")
    _llm_sandbox.SandboxSession = object
    sys.modules["llm_sandbox"] = _llm_sandbox
    _llm_sandbox_exceptions = types.ModuleType("llm_sandbox.exceptions")
    _llm_sandbox_exceptions.SandboxTimeoutError = TimeoutError
    sys.modules["llm_sandbox.exceptions"] = _llm_sandbox_exceptions

from app.security import container_copy  # noqa: E402
from app.security.container_copy import (  # noqa: E402
    CONTAINER_IDENTITY_ATTR,
    NonRootContractError,
    copy_file_to_container,
    resolve_container_identity,
    verify_container_identity,
)


class FakePutArchiveContainer:
    """Host-backed docker container proxy: ``put_archive`` extracts the
    tar into a literal host directory (so overwrite semantics are real
    filesystem semantics) and records every archive for assertions."""

    def __init__(self, root: Path) -> None:
        self.root = root
        self.archives: list = []
        self.exec_run_calls: list = []
        self.exec_run_impl = None  # installed by guard tests

    def put_archive(self, dest_dir: str, data: bytes) -> None:
        self.archives.append((dest_dir, data))
        dest = Path(dest_dir)
        dest.mkdir(parents=True, exist_ok=True)
        with tarfile.open(fileobj=io.BytesIO(data)) as tar:
            for member in tar.getmembers():
                # Extract as the dev uid; the tar entry's recorded
                # uid/gid/mode stay intact for the assertions.
                member.uid, member.gid = os.getuid(), os.getgid()
                member.uname = member.gname = ""
                tar.extract(member, dest)

    def exec_run(self, *args, **kwargs):
        self.exec_run_calls.append((args, kwargs))
        if self.exec_run_impl is not None:
            return self.exec_run_impl(*args, **kwargs)
        return SimpleNamespace(exit_code=0, stdout=b"", stderr=b"")


class FakeSession:
    """Host-backed llm-sandbox session: execute_command and a container
    proxy with put_archive, exactly the surface container_copy touches."""

    def __init__(self, root: Path, *, uid: int = 10000, gid: int = 10001) -> None:
        self.root = root
        self.container = FakePutArchiveContainer(root)
        self.executed_commands: list = []
        self._uid, self._gid = uid, gid
        # The library's root-chown helper, as it exists on real sessions.
        self._ensure_ownership_ran = False

        def _ensure_ownership(paths):
            self._ensure_ownership_ran = True

        self._ensure_ownership = _ensure_ownership

    def execute_command(self, command, workdir=None):
        self.executed_commands.append(command)
        if command == "id -u":
            out, code = str(self._uid), 0
        elif command == "id -g":
            out, code = str(self._gid), 0
        else:
            out, code = "", 0  # mkdir -p etc.
        return SimpleNamespace(exit_code=code, stdout=out, stderr="")


class ResolveIdentityTest(unittest.TestCase):
    """grace round-3 MUST-FIX 1: identity is a runtime-CHECKED fact.

    Both config forms must be verified against the container's LIVE
    ``id -u``/``id -g`` after open(): uid/gid 0 is rejected whatever the
    config said, and a numeric ``uid:gid`` spec must match the live
    values exactly (a mismatch means docker did not adopt the configured
    user).
    """

    def setUp(self):
        import tempfile

        self._tmp = tempfile.TemporaryDirectory(prefix="af-ccopy-id-")
        self.root = Path(self._tmp.name)

    def tearDown(self):
        self._tmp.cleanup()

    def test_numeric_spec_verified_against_live_identity(self):
        session = FakeSession(self.root, uid=10000, gid=10001)
        identity = verify_container_identity(session, "10000:10001")
        self.assertEqual(identity, (10000, 10001))
        # The numeric form is no longer trusted blindly: the container IS
        # queried and the live values must match the config exactly.
        self.assertIn("id -u", session.executed_commands)
        self.assertIn("id -g", session.executed_commands)
        self.assertEqual(
            getattr(session, CONTAINER_IDENTITY_ATTR), (10000, 10001)
        )

    def test_numeric_spec_mismatch_with_live_identity_rejected(self):
        session = FakeSession(self.root, uid=12345, gid=12345)
        with self.assertRaisesRegex(NonRootContractError, "mismatch"):
            verify_container_identity(session, "10000:10001")
        self.assertIsNone(getattr(session, CONTAINER_IDENTITY_ATTR, None))

    # --- grace round-4: every NUMERIC field is verified on its own side ---
    # Docker-legal forms the round-3 code skipped: a bare numeric uid,
    # numeric uid + name group, and name user + numeric gid.  All three
    # repros use a container whose LIVE identity is 12345:12345.

    def test_bare_numeric_uid_is_verified_against_live_uid(self):
        wrong = FakeSession(self.root, uid=12345, gid=12345)
        with self.assertRaisesRegex(NonRootContractError, "uid"):
            verify_container_identity(wrong, "10000")
        # Matching uid + any non-root live gid passes (no gid was pinned).
        ok = FakeSession(self.root, uid=10000, gid=12345)
        self.assertEqual(
            verify_container_identity(ok, "10000"), (10000, 12345)
        )

    def test_numeric_uid_with_name_group_is_verified_on_uid_side(self):
        wrong = FakeSession(self.root, uid=12345, gid=12345)
        with self.assertRaisesRegex(NonRootContractError, "uid"):
            verify_container_identity(wrong, "10000:staff")
        # The name-group side resolves via the container's group database;
        # only the numeric uid side is pre-compared.
        ok = FakeSession(self.root, uid=10000, gid=12345)
        self.assertEqual(
            verify_container_identity(ok, "10000:staff"), (10000, 12345)
        )

    def test_name_user_with_numeric_group_is_verified_on_gid_side(self):
        wrong = FakeSession(self.root, uid=12345, gid=12345)
        with self.assertRaisesRegex(NonRootContractError, "gid"):
            verify_container_identity(wrong, "alice:10001")
        ok = FakeSession(self.root, uid=12345, gid=10001)
        self.assertEqual(
            verify_container_identity(ok, "alice:10001"), (12345, 10001)
        )

    def test_username_form_verified_live(self):
        session = FakeSession(self.root, uid=10000, gid=10001)
        identity = verify_container_identity(session, "alphafrog-sandbox")
        self.assertEqual(identity, (10000, 10001))
        self.assertIn("id -u", session.executed_commands)
        self.assertIn("id -g", session.executed_commands)

    def test_live_root_identity_rejected_even_for_username_form(self):
        # grace's exact repro: a container that reports (0, 0) must fail
        # verification no matter WHAT the config form says.
        for spec in ("alphafrog-sandbox", "10000:10001", "0:0"):
            with self.subTest(spec=spec):
                root_session = FakeSession(self.root, uid=0, gid=0)
                with self.assertRaisesRegex(NonRootContractError, "root"):
                    verify_container_identity(root_session, spec)

    def test_verification_ignores_stale_cache(self):
        # A pre-set (even root-poisoned) cache cannot influence
        # verification: the LIVE id query runs regardless — here the live
        # identity is healthy, so verification SUCCEEDS and overwrites
        # the poisoned cache (grace: "checked result, not assumption").
        session = FakeSession(self.root, uid=10000, gid=10001)
        setattr(session, CONTAINER_IDENTITY_ATTR, (0, 0))
        identity = verify_container_identity(session, "10000:10001")
        self.assertEqual(identity, (10000, 10001))
        self.assertEqual(
            getattr(session, CONTAINER_IDENTITY_ATTR), (10000, 10001)
        )

    def test_identity_is_cached_after_verification(self):
        session = FakeSession(self.root)
        verify_container_identity(session, "alphafrog-sandbox")
        again = resolve_container_identity(session)
        self.assertEqual(again, (10000, 10001))
        self.assertEqual(
            session.executed_commands.count("id -u"), 1,
            "resolution must run once and be cached on the session",
        )

    def test_unresolvable_user_fails_closed(self):
        class BrokenSession(FakeSession):
            def execute_command(self, command, workdir=None):
                self.executed_commands.append(command)
                return SimpleNamespace(exit_code=1, stdout="", stderr="nope")

        session = BrokenSession(self.root)
        with self.assertRaises(NonRootContractError):
            verify_container_identity(session, "alphafrog-sandbox")

    def test_non_numeric_id_output_fails_closed(self):
        class WeirdSession(FakeSession):
            def execute_command(self, command, workdir=None):
                self.executed_commands.append(command)
                return SimpleNamespace(exit_code=0, stdout="not-a-number", stderr="")

        session = WeirdSession(self.root)
        with self.assertRaises(NonRootContractError):
            resolve_container_identity(session)


class CopyFileToContainerTest(unittest.TestCase):
    def setUp(self):
        import tempfile

        self._tmp = tempfile.TemporaryDirectory(prefix="af-ccopy-file-")
        self.root = Path(self._tmp.name)
        self.session = FakeSession(self.root)
        self.source = self.root / "payload.py"
        self.source.write_text("print('staged')\n", encoding="utf-8")
        self.dest_dir = self.root / "sandbox" / "task-x"
        self.dest = f"{self.dest_dir}/payload.py"

    def tearDown(self):
        self._tmp.cleanup()

    def _single_tar_member(self):
        (dest_dir, data), = self.session.container.archives
        with tarfile.open(fileobj=io.BytesIO(data)) as tar:
            member = tar.getmembers()[0]
            payload = tar.extractfile(member).read()
        return dest_dir, member, payload

    def test_missing_container_object_fails_closed_without_fallback(self):
        session = FakeSession(self.root)
        del session.container
        with self.assertRaisesRegex(NonRootContractError, "copy_to_runtime"):
            copy_file_to_container(session, self.source, self.dest)
        # The fallback the error forbids is exactly the library path that
        # execs chown as root; nothing was staged.
        self.assertEqual(session.container if hasattr(session, "container") else None, None)

    def test_stages_tar_entry_owned_by_container_user_with_source_mode(self):
        self.source.chmod(0o755)
        verify_container_identity(self.session, "10000:10001")
        copy_file_to_container(self.session, self.source, self.dest)

        # The parent directory is created via the session's normal exec
        # (which runs as the container user), before the archive lands.
        self.assertTrue(
            any("mkdir -p" in cmd for cmd in self.session.executed_commands)
        )
        dest_dir, member, payload = self._single_tar_member()
        self.assertEqual(dest_dir, str(self.dest_dir))
        self.assertEqual(member.name, "payload.py")
        self.assertEqual(member.uid, 10000)
        self.assertEqual(member.gid, 10001)
        self.assertNotEqual(member.uid, 0)
        self.assertNotEqual(member.gid, 0)
        self.assertEqual(member.mode & 0o7777, 0o755)
        self.assertEqual(payload, b"print('staged')\n")
        # Ownership arrives via the tar entry, never via a chown exec.
        self.assertFalse(self.session._ensure_ownership_ran)

    def test_restage_replaces_the_existing_file_bytes_exactly(self):
        verify_container_identity(self.session, "10000:10001")
        copy_file_to_container(self.session, self.source, self.dest)
        first_size = (self.dest_dir / "payload.py").stat().st_size

        replacement = self.root / "replacement.py"
        replacement.write_text("x = 1\n", encoding="utf-8")
        copy_file_to_container(self.session, replacement, self.dest)

        landed = self.dest_dir / "payload.py"
        # REPLACED, not appended: the landed bytes are exactly the second
        # payload, and the size went DOWN (old content fully gone).
        self.assertEqual(landed.read_bytes(), b"x = 1\n")
        self.assertLess(landed.stat().st_size, first_size)
        self.assertEqual(len(self.session.container.archives), 2)

    def test_dest_without_file_component_is_rejected(self):
        # normpath collapses trailing slashes, so "/" is the dest whose
        # basename is empty — staging a directory root is a call bug.
        with self.assertRaises(ValueError):
            copy_file_to_container(self.session, self.source, "/")

    def test_mkdir_failure_fails_closed(self):
        class MkdirFailSession(FakeSession):
            def execute_command(self, command, workdir=None):
                self.executed_commands.append(command)
                if command.startswith("mkdir"):
                    return SimpleNamespace(exit_code=1, stdout="", stderr="ro")
                return super().execute_command(command, workdir)

        session = MkdirFailSession(self.root)
        with self.assertRaises(NonRootContractError):
            copy_file_to_container(session, self.source, self.dest)


class ProductionSourceScanTest(unittest.TestCase):
    """生产源码目录的结构性扫描：库的 root 路径不得被生产代码调用。

    非 root 契约的唯一执行点是容器创建参数（hardening.build_session_kwargs
    的 --user / no-new-privileges / cap_drop ALL），加上打开后的活身份核验
    （container_copy.verify_container_identity）。库自带的两条 root 路径
    ——``copy_to_runtime``（内部 ``_ensure_ownership`` 以 root 执行 chown）
    与 ``environment_setup``——生产代码一次都不能调；本用例直接解析
    ``app/`` 下全部生产模块的 AST 钉住这一点，任何新增调用都会让扫描
    失败，而不是等运行时才发现。``session.run(``（legacy 无冻结上限分支）
    在 app/sandbox_runner.py 里按登记的次数放行，其余生产文件一律为零。
    """

    _APP_DIR = Path(container_copy.__file__).resolve().parent.parent

    _FORBIDDEN_ATTRS = frozenset({"copy_to_runtime", "_ensure_ownership"})

    # legacy 分支（effective_output_limits 为 None 的兼容路径）登记：
    # app/sandbox_runner.py 里恰好两处 ``session.run(``。数字变化必须
    # 有意识地更新这里，防止 root 旁路悄悄扩张。
    # providers/aliyun.py 里的一处是 e2b 开发包的 ``handle.commands.run(``（云端
    # 执行一条命令），不是 llm-sandbox 的 ``session.run``；CloudSession.run 只抛错。
    _RUN_ALLOWLIST = {"sandbox_runner.py": 2, "aliyun.py": 1}

    def _production_files(self):
        for path in sorted(self._APP_DIR.rglob("*.py")):
            # 生产源码目录本身不含测试；万一将来有人把测试塞进 app/，
            # 也按目录名排除，避免测试替身（FakeSession 之类）污染扫描。
            if any(part in {"tests", "test"} for part in path.parts):
                continue
            yield path

    def _attribute_call_names(self, tree):
        names = set()
        for node in ast.walk(tree):
            if isinstance(node, ast.Call) and isinstance(node.func, ast.Attribute):
                names.add(node.func.attr)
        return names

    def test_forbidden_root_paths_are_never_called(self):
        offenders = []
        for path in self._production_files():
            tree = ast.parse(path.read_text(encoding="utf-8"))
            names = self._attribute_call_names(tree)
            hit = names & self._FORBIDDEN_ATTRS
            if hit:
                offenders.append(f"{path.name}: {sorted(hit)}")
        self.assertEqual(
            offenders,
            [],
            "production code must never call the library's root paths "
            "(copy_to_runtime / _ensure_ownership) — found: " + "; ".join(offenders),
        )

    def test_session_run_is_confined_to_the_registered_legacy_branch(self):
        counts = {}
        for path in self._production_files():
            tree = ast.parse(path.read_text(encoding="utf-8"))
            runs = sum(
                1
                for node in ast.walk(tree)
                if isinstance(node, ast.Call)
                and isinstance(node.func, ast.Attribute)
                and node.func.attr == "run"
            )
            if runs:
                counts[path.name] = runs
        self.assertEqual(
            counts,
            self._RUN_ALLOWLIST,
            "session.run must stay confined to the legacy no-frozen-limits "
            "branch in sandbox_runner.py at the registered count — "
            "a drift here needs a conscious allowlist update",
        )


class ProductionEntryPointsTest(unittest.TestCase):
    """Every production staging entry routes through container_copy.

    The end-to-end no-copy_to_runtime proof lives in
    tests/test_bounded_wrapper_wiring.py: FakeContainerSession raises
    AssertionError if ``copy_to_runtime`` is ever called, and the whole
    functional wrapper path (dataset staging included) runs green over
    it.  Here the two production entry points are pinned DIRECTLY to the
    container_copy call so a future refactor cannot silently re-route.
    """

    def test_dataset_staging_delegates_to_container_copy(self):
        import app.sandbox_runner as runner

        session = SimpleNamespace()
        source = "/tmp/ds.csv"
        dest = "/sandbox/input/ds.csv"
        with mock.patch.object(
            container_copy, "copy_file_to_container"
        ) as staged:
            runner._copy_dataset_file(session, source, dest)
        staged.assert_called_once_with(session, source, dest)

    def test_runtime_environment_staging_delegates_to_container_copy(self):
        import tempfile

        import app.runtime_environment as runtime_environment
        from app.models import ExecutionEnvironment

        env = ExecutionEnvironment(
            environment_id="sha256:" + "a" * 64,
            image_digest="sha256:" + "b" * 64,
            library_set_digest="sha256:" + "c" * 64,
        )
        with tempfile.TemporaryDirectory(prefix="af-ccopy-entry-") as tmp:
            session = SimpleNamespace()
            dest = "/sandbox/runtime-environment.json"
            with mock.patch.object(
                container_copy, "copy_file_to_container"
            ) as staged:
                landed = runtime_environment.write_runtime_environment_to_container(
                    session, env, dest
                )
            self.assertEqual(landed, dest)
            staged.assert_called_once()
            self.assertEqual(staged.call_args.args[0], session)
            self.assertEqual(staged.call_args.args[2], dest)
            # The staged tempfile was cleaned up (delete=False + unlink).
            staged_temp = staged.call_args.args[1]
            self.assertFalse(Path(staged_temp).exists())


if __name__ == "__main__":
    unittest.main()
