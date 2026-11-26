"""260818 non-root simplification: the sandbox container runs as an
unprivileged user selected at CONTAINER CREATION time.

Two surfaces are pinned here:

1. ``app.config.load_config`` reads ``AF_SANDBOX_CHILD_USER`` into
   ``SandboxConfig.container_user`` (default ``alphafrog-sandbox``;
   empty/whitespace values are rejected fail-fast).
2. ``app.security`` (``open_task_container`` → ``TaskContainer``) forwards
   that user into the container ``runtime_configs`` (docker ``--user``
   semantics), so nothing inside a sandbox container ever runs as root.
   No llm-sandbox / Docker dependency: the session class is patched out.
"""

from __future__ import annotations

import os
import sys
import types
import unittest
from types import SimpleNamespace
from unittest import mock

# Host-runnable llm_sandbox stub (same pattern as test_bounded_wrapper_wiring:
# these tests never touch Docker).
if "llm_sandbox" not in sys.modules:
    _llm_sandbox = types.ModuleType("llm_sandbox")
    _llm_sandbox.SandboxSession = object
    sys.modules["llm_sandbox"] = _llm_sandbox
    _llm_sandbox_exceptions = types.ModuleType("llm_sandbox.exceptions")
    _llm_sandbox_exceptions.SandboxTimeoutError = TimeoutError
    sys.modules["llm_sandbox.exceptions"] = _llm_sandbox_exceptions

from app.config import load_config  # noqa: E402
from app.security import open_task_container  # noqa: E402

GOOD_LOCAL_ID = "sha256:" + "ab" * 32


class _EnvIsolation(unittest.TestCase):
    """Isolate the whole AF_SANDBOX_IMAGE* family + the child-user key.

    Under full-suite discovery many sibling tests mutate these keys; a
    leaked verify-mode/image combination would fail load_config for
    reasons unrelated to this suite.
    """

    def setUp(self):
        self._keys = [
            k for k in os.environ
            if k.startswith("AF_SANDBOX_IMAGE") or k == "AF_SANDBOX_CHILD_USER"
        ]
        self._saved = {k: os.environ.get(k) for k in self._keys}
        for k in self._keys:
            os.environ.pop(k, None)
        os.environ["AF_SANDBOX_IMAGE"] = GOOD_LOCAL_ID

    def tearDown(self):
        # Tests SET the child-user key mid-test, so it may be absent from
        # the setUp snapshot; always clear it along with the tracked keys,
        # then replay the snapshot.
        for key in set(self._keys) | {"AF_SANDBOX_CHILD_USER"}:
            os.environ.pop(key, None)
        for key in self._keys:
            value = self._saved.get(key)
            if value is not None:
                os.environ[key] = value


class ContainerUserConfigTest(_EnvIsolation):
    def test_default_is_alphafrog_sandbox(self):
        self.assertEqual(load_config().container_user, "alphafrog-sandbox")

    def test_username_form_passes_through_verbatim(self):
        os.environ["AF_SANDBOX_CHILD_USER"] = "alphafrog-sandbox"
        self.assertEqual(load_config().container_user, "alphafrog-sandbox")

    def test_numeric_uid_gid_form_passes_through_verbatim(self):
        os.environ["AF_SANDBOX_CHILD_USER"] = "10000:10001"
        self.assertEqual(load_config().container_user, "10000:10001")

    def test_empty_value_is_rejected_fail_fast(self):
        os.environ["AF_SANDBOX_CHILD_USER"] = ""
        with self.assertRaises(ValueError) as raised:
            load_config()
        self.assertIn("AF_SANDBOX_CHILD_USER", str(raised.exception))

    def test_whitespace_value_is_rejected_fail_fast(self):
        os.environ["AF_SANDBOX_CHILD_USER"] = "   "
        with self.assertRaises(ValueError):
            load_config()

    def test_root_user_is_rejected_fail_fast(self):
        # Never allow the container to come back as root through this knob.
        os.environ["AF_SANDBOX_CHILD_USER"] = "root"
        with self.assertRaises(ValueError) as raised:
            load_config()
        self.assertIn("AF_SANDBOX_CHILD_USER", str(raised.exception))

    def test_numeric_root_uid_is_rejected_fail_fast(self):
        os.environ["AF_SANDBOX_CHILD_USER"] = "0:0"
        with self.assertRaises(ValueError):
            load_config()

    def test_root_on_either_side_of_the_pair_is_rejected(self):
        # grace review bypass vectors: docker accepts ``user[:group]`` where
        # each side may independently be a name or numeric id, so ``root:10001``
        # (uid 0) and ``alphafrog-sandbox:root`` (gid 0) are legal docker
        # spellings that still produce a root-owned side.  Both are rejected.
        for value in (
            "root:10001",
            "alphafrog-sandbox:root",
            "0:10001",
            "alphafrog-sandbox:0",
            "ROOT",
            "alphafrog-sandbox:ROOT",
        ):
            with self.subTest(value=value):
                os.environ["AF_SANDBOX_CHILD_USER"] = value
                with self.assertRaises(ValueError):
                    load_config()

    def test_malformed_pairs_are_rejected(self):
        # Extra colons and empty fields are malformed, never silently parsed.
        for value in (
            "10000:10001:5",
            "10000:",
            ":10001",
            ":",
        ):
            with self.subTest(value=value):
                os.environ["AF_SANDBOX_CHILD_USER"] = value
                with self.assertRaises(ValueError):
                    load_config()


class _ContractFakeSession:
    """Open-session fake satisfying the post-open non-root contract:
    open()/close() bookkeeping, a guardable container proxy (put_archive
    + exec_run), and an in-container ``id`` that reports uid/gid 10000/
    10001.  ``uid``/``gid``/``container`` let tests break the contract
    on purpose."""

    def __init__(self, *args, **kwargs):
        self.constructor_kwargs = kwargs
        self.closed = 0
        self._uid = 10000
        self._gid = 10001
        self.container = SimpleNamespace(
            put_archive=lambda *a, **k: None,
            exec_run=lambda *a, **k: SimpleNamespace(exit_code=0),
        )

    def open(self):
        return None

    def close(self):
        self.closed += 1

    def execute_command(self, command: str):
        flag = command.split()[-1]
        out = {"-u": str(self._uid), "-g": str(self._gid)}.get(flag, "")
        return SimpleNamespace(exit_code=0, stdout=out, stderr="")


class CreateSessionUserPassthroughTest(_EnvIsolation):
    def _created_session(self, config):
        session = _ContractFakeSession()

        def factory(*args, **kwargs):
            session.constructor_kwargs = kwargs
            return session

        with mock.patch("app.security.session.SandboxSession", side_effect=factory):
            open_task_container(config, task_id="t")
        return session

    def test_runtime_configs_carry_container_user(self):
        config = load_config()
        session = self._created_session(config)
        self.assertEqual(
            session.constructor_kwargs["runtime_configs"].get("user"),
            config.container_user,
            "the container must be created as the unprivileged user "
            "(docker --user), replacing the removed privilege-drop machinery",
        )

    def test_runtime_configs_carry_no_new_privileges_and_cap_drop(self):
        # Container-boundary replacements for the removed child-side
        # privilege-drop chain (grace review on 874b77ad): a non-root uid
        # alone does not stop setuid/file-capability escalation —
        # no-new-privileges (the old PR_SET_NO_NEW_PRIVS) and cap_drop ALL
        # (the old empty capset) are pinned here EXACTLY, hardcoded in
        # production with no env knob to turn them off.
        config = load_config()
        session = self._created_session(config)
        runtime_configs = session.constructor_kwargs["runtime_configs"]
        self.assertEqual(runtime_configs.get("security_opt"), ["no-new-privileges:true"])
        self.assertEqual(runtime_configs.get("cap_drop"), ["ALL"])

    def test_dynamic_environment_setup_is_rejected_fail_fast(self):
        # Non-root contract (grace review): AF_SANDBOX_SKIP_ENVIRONMENT_SETUP=false
        # drives llm-sandbox's environment_setup() into _ensure_ownership, which
        # execs chown as ROOT — exactly what this simplification removes.  The
        # combination is a configuration error, not a silent root fallback.
        from dataclasses import replace

        config = replace(load_config(), skip_environment_setup=False)
        with self.assertRaises(ValueError) as raised:
            open_task_container(config, task_id="t")
        message = str(raised.exception)
        self.assertIn("AF_SANDBOX_SKIP_ENVIRONMENT_SETUP", message)
        self.assertIn("non-root", message)

    def test_post_open_identity_failure_closes_session_once(self):
        # grace round-3 MUST-FIX 3: the identity verification added after
        # open() can fail; the just-started container MUST be closed
        # exactly once before the error propagates (the caller cannot
        # reach this local session to clean it up itself).
        root_session = _ContractFakeSession()
        root_session._uid = 0
        root_session._gid = 0
        with mock.patch(
            "app.security.session.SandboxSession",
            side_effect=lambda *a, **kw: root_session,
        ):
            with self.assertRaisesRegex(Exception, "root"):
                open_task_container(load_config(), task_id="t")
        self.assertEqual(
            root_session.closed, 1,
            "a failed post-open identity check MUST close the started "
            "container exactly once — otherwise it leaks",
        )

    def test_post_open_guard_failure_closes_session_once(self):
        # Same lifecycle contract for a guard that cannot be installed
        # (container proxy without exec_run — fail closed by design).
        unguardable = _ContractFakeSession()
        unguardable.container = SimpleNamespace(put_archive=lambda *a, **k: None)
        with mock.patch(
            "app.security.session.SandboxSession",
            side_effect=lambda *a, **kw: unguardable,
        ):
            with self.assertRaisesRegex(Exception, "exec_run"):
                open_task_container(load_config(), task_id="t")
        self.assertEqual(
            unguardable.closed, 1,
            "a failed guard install MUST close the started container "
            "exactly once — otherwise it leaks",
        )


class TaskControlRootDefaultTest(unittest.TestCase):
    """grace review MUST-FIX 1 on 874b77ad: the D11 cancel-marker control
    root defaulted to ``/run/alphafrog-task-control``, which a non-root
    container user can never create (/run is root-owned).  Both sides of
    the contract — the runner (host side, creates the dir) and the
    wrapper (container side, reads markers under it) — must default to
    the SAME path, and that path must live under the container-writable
    /sandbox tree, never under /run or any other root-owned root.
    """

    def test_runner_and_wrapper_share_a_writable_default(self):
        from app import bounded_exec_wrapper, sandbox_runner

        self.assertEqual(
            sandbox_runner.TASK_CONTROL_ROOT_DEFAULT,
            bounded_exec_wrapper.TASK_CONTROL_ROOT_DEFAULT,
            "runner and wrapper must agree on the SAME control root or the "
            "cancel-marker contract silently breaks",
        )
        shared = sandbox_runner.TASK_CONTROL_ROOT_DEFAULT
        self.assertTrue(
            shared.startswith("/sandbox/"),
            f"the control root must live under the container-writable "
            f"/sandbox tree (non-root user cannot create dirs under /run); "
            f"got {shared!r}",
        )
        self.assertNotIn("/run", shared)


if __name__ == "__main__":
    unittest.main()
