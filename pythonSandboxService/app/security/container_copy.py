"""Non-root container file copy + runtime identity verification (260818).

Why this module exists (grace review on 874b77ad): llm-sandbox 0.3.33's
``copy_to_runtime`` ends with ``_ensure_ownership``, which executes
``chown -R ...`` **as root** inside the container whenever a non-root
``runtime_configs["user"]`` is configured — and ``session.open()``'s
``environment_setup`` (active when AF_SANDBOX_SKIP_ENVIRONMENT_SETUP=false)
would call it too. frog's decision for the 260818 simplification is that
NOTHING ever runs as root inside a sandbox container, so this module:

* replaces the library copy path for every file the service stages:
  a tar whose single entry carries the CONTAINER USER's uid/gid and the
  source file's mode is handed to docker ``put_archive`` directly — no
  chown, no root exec, correct ownership at extraction time;
* verifies the container's LIVE identity (``id -u``/``id -g``) right
  after ``session.open()``: uid/gid 0 is rejected for both config forms,
  and a numeric ``uid:gid`` spec must match the live values exactly
  (grace round-3 MUST-FIX 1) — identity is a checked runtime fact, not
  a config assumption.

The container CREATION parameters are the single decision point for the
no-root contract (non-root ``--user``, ``no-new-privileges:true``,
``cap_drop ALL`` — see ``app.security.hardening.build_session_kwargs``),
and ``app/config.py`` rejects a root container user at load time.  The
library's two root paths are unreachable by construction: production code
never calls ``copy_to_runtime`` (every staging goes through
``copy_file_to_container`` here), and ``environment_setup`` is hard-rejected
because ``build_session_kwargs`` refuses ``skip_environment_setup=false``
(llm-sandbox 0.3.33's ``execute_command`` takes no ``user=`` argument, so
there is no other exec-identity surface to guard).  A directory-scan test
(``tests/test_container_copy.py``) pins that production code gains no new
call sites into those library entry points.
"""

from __future__ import annotations

import io
import posixpath
import shlex
import tarfile
from pathlib import Path

CONTAINER_IDENTITY_ATTR = "af_container_uid_gid"


class NonRootContractError(RuntimeError):
    """The 'no root process inside the sandbox container' contract broke."""


def _session_container(session):
    """Best-effort docker container object behind an llm-sandbox session."""
    for owner in (session, getattr(session, "_backend_session", None)):
        if owner is None:
            continue
        container = getattr(owner, "container", None) or getattr(
            owner, "_container", None
        )
        if container is not None and hasattr(container, "put_archive"):
            return container
    return None


def resolve_container_identity(session) -> tuple:
    """Resolve the container user to a numeric ``(uid, gid)`` pair.

    Priority: the session-cached pair (installed by
    ``verify_container_identity`` at session creation) → ``id -u`` /
    ``id -g`` executed INSIDE the container as the container user (the
    container's passwd database is authoritative for username specs).
    Resolution runs as the container user, never as root, and the result
    is cached on the session object.

    grace round-3 MUST-FIX 1: a resolved identity with uid 0 or gid 0 is
    REJECTED — "which user does the container run as" must be a checked
    runtime fact, never a cached assumption.
    """
    cached = getattr(session, CONTAINER_IDENTITY_ATTR, None)
    if cached is not None:
        _reject_zero_identity(cached)
        return cached

    def _read_id(flag: str) -> int:
        result = session.execute_command(f"id {flag}")
        text = (getattr(result, "stdout", "") or "").strip()
        if getattr(result, "exit_code", 1) != 0 or not text.isdigit():
            raise NonRootContractError(
                f"cannot resolve the container user's {flag} inside the "
                f"container (exit={getattr(result, 'exit_code', '?')})"
            )
        return int(text)

    identity = (_read_id("-u"), _read_id("-g"))
    _reject_zero_identity(identity)
    setattr(session, CONTAINER_IDENTITY_ATTR, identity)
    return identity


def _reject_zero_identity(identity: tuple) -> None:
    uid, gid = identity
    if uid == 0 or gid == 0:
        raise NonRootContractError(
            f"the sandbox container reports identity uid={uid} gid={gid}: "
            "a root uid or gid violates the non-root container contract "
            "(grace round-3 MUST-FIX 1 — identity is a runtime-checked "
            "fact, not a config assumption)"
        )


def verify_container_identity(session, container_user: str) -> tuple:
    """VERIFY the container's live identity right after ``session.open()``.

    grace round-3 MUST-FIX 1 (+ round-4 gap): both config forms (username
    and numeric) must be validated against the container's ACTUAL running
    identity, read live via ``id -u`` / ``id -g`` (any stale cache is
    ignored).  Rules:

    * either side reading 0 → NonRootContractError (root is never
      acceptable, whatever the config said);
    * every NUMERIC field in the spec is compared against the live value
      on its own side — ``10000`` checks the actual uid,
      ``10000:staff`` checks the actual uid, ``alice:10001`` checks the
      actual gid, and a full ``uid:gid`` pair checks both.  A mismatch
      means the container runtime did not adopt the configured identity.
      Name-only sides cannot be pre-compared numerically (the container's
      passwd/group database resolves them at creation — that resolution
      is what the zero-reject observes), which is the honest boundary of
      this check.

    On success the verified pair is cached on the session for the staging
    path (``copy_file_to_container`` reads it and re-checks non-zero).
    """
    spec = container_user.strip()
    user_part, _, group_part = spec.partition(":")
    expected: dict = {}
    if user_part.isdigit():
        expected["uid"] = int(user_part)
    if group_part and group_part.isdigit():
        expected["gid"] = int(group_part)

    # Read LIVE state: drop any cached value so the verification cannot
    # be satisfied by an assumption.
    if getattr(session, CONTAINER_IDENTITY_ATTR, None) is not None:
        delattr(session, CONTAINER_IDENTITY_ATTR)

    def _read_id(flag: str) -> int:
        result = session.execute_command(f"id {flag}")
        text = (getattr(result, "stdout", "") or "").strip()
        if getattr(result, "exit_code", 1) != 0 or not text.isdigit():
            raise NonRootContractError(
                f"cannot verify the container user's {flag} inside the "
                f"container (exit={getattr(result, 'exit_code', '?')})"
            )
        return int(text)

    identity = (_read_id("-u"), _read_id("-g"))
    _reject_zero_identity(identity)
    mismatches = []
    for side, value in expected.items():
        actual = identity[0] if side == "uid" else identity[1]
        if actual != value:
            mismatches.append(
                f"{side} configured={value} actual={actual}"
            )
    if mismatches:
        raise NonRootContractError(
            f"container identity mismatch: configured user={spec!r} but "
            f"the container reports uid={identity[0]} gid={identity[1]} "
            f"({'; '.join(mismatches)}) — the container runtime did not "
            "adopt the configured identity (grace round-3/4)"
        )
    setattr(session, CONTAINER_IDENTITY_ATTR, identity)
    return identity


def copy_file_to_container(session, source, dest_path: str) -> None:
    """Stage one file into the container WITHOUT any root exec.

    * the parent directory is created (if missing) via the session's
      normal exec — which runs as the container user;
    * the file travels as a tar entry whose uid/gid are the container
      user's and whose mode is the source file's, so docker's archive
      extraction lands it already owned by the container user — the
      library's root ``chown -R`` pass becomes unnecessary;
    * an existing file at ``dest_path`` is REPLACED (tar extraction
      overwrites), so re-staging never degrades into append/partial
      writes.

    Non-Docker sessions (the Aliyun cloud session in ``app/cloud/session.py``)
    expose ``copy_file_to_remote``; when present it does the copy instead of
    the Docker ``put_archive`` path below.
    """
    source = Path(source)
    remote_copy = getattr(session, "copy_file_to_remote", None)
    if callable(remote_copy):
        remote_copy(source, posixpath.normpath(dest_path))
        return
    container = _session_container(session)
    if container is None:
        raise NonRootContractError(
            "session has no container object for the non-root copy path; "
            "refusing to fall back to llm-sandbox copy_to_runtime (it "
            "execs chown as root — see module docstring)"
        )
    dest_path = posixpath.normpath(dest_path)
    parent = posixpath.dirname(dest_path)
    name = posixpath.basename(dest_path)
    if not name:
        raise ValueError(f"dest_path must name a file: {dest_path!r}")

    mkdir = session.execute_command(shlex.join(["mkdir", "-p", parent]))
    if getattr(mkdir, "exit_code", 0) != 0:
        raise NonRootContractError(
            f"mkdir -p {parent!r} failed as the container user "
            f"(exit={getattr(mkdir, 'exit_code', '?')})"
        )

    uid, gid = resolve_container_identity(session)
    stat = source.stat()
    payload = source.read_bytes()
    stream = io.BytesIO()
    with tarfile.open(fileobj=stream, mode="w") as tar:
        info = tarfile.TarInfo(name=name)
        info.size = len(payload)
        info.mode = stat.st_mode & 0o7777
        info.uid = uid
        info.gid = gid
        info.mtime = int(stat.st_mtime)
        info.uname = ""
        info.gname = ""
        tar.addfile(info, io.BytesIO(payload))
    container.put_archive(parent, stream.getvalue())
