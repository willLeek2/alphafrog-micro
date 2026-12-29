"""V1.8 平台 01 子项 A：受控单文件接口（app/file_ops.py）的单元测试。

不依赖 PostgreSQL 与 Docker：占用槽/租约由内存测试替身 FakeFileHolderStore
模拟；另用测试替身连接核对 app.store.file_holders 与 delete_workspace_begin
的关键 SQL 语义（expires_at <= now()、UPDATE 只改 ACTIVE/DIRTY 行等），
真实落库用例放在本文件末尾的 PG 跳过类里，留到泳道验证。
"""
from __future__ import annotations

import base64
import errno
import fnmatch
import hashlib
import json
import os
import stat
import sys
import tempfile
import time
import types
import unittest
import uuid
from contextlib import contextmanager
from datetime import datetime, timezone
from pathlib import Path
from unittest import mock

from app import archive_pack
from app.cloud.settings import CHILD_GID, CHILD_UID, CloudSettings
from app.config import (
    DEFAULT_FILE_CHUNK_BYTES,
    DEFAULT_FILE_HOLDER_TTL_SECONDS,
    DEFAULT_INPUT_ROOT_PATHS,
    DEFAULT_INPUT_ROOTS,
    DEFAULT_SKILL_ROOT,
    SandboxConfig,
    load_config,
    parse_input_roots,
)
from app.file_ops import (
    FileOpError,
    FileOpsService,
    resolve_model_path,
    validate_path_segments,
)
from app.models import (
    AbortSandboxFileWriteRequest,
    BeginSandboxFileWriteRequest,
    DeleteSandboxFileRequest,
    FinishSandboxFileWriteRequest,
    GetSkillCatalogDigestRequest,
    ListSandboxFilesRequest,
    ReadSandboxFileChunkRequest,
    ReplaceSandboxFileTextRequest,
    SearchSandboxFilesRequest,
    WorkspaceState,
    WorkspaceStatus,
    WriteSandboxFileChunkRequest,
)

DEFAULT_LIMIT = 30 * 1024 * 1024


# ----------------------------------------------------------------------
# 内存测试替身：工作区记录 + 文件写占用槽 + 租约表
# ----------------------------------------------------------------------
_STATUS_TO_OUTCOME = {
    "ACTIVE": "WORKSPACE_BUSY",
    "DIRTY": "WORKSPACE_DIRTY",
    "DELETING": "WORKSPACE_DELETING",
    "SEALED": "WORKSPACE_DELETING",
    "DELETED": "WORKSPACE_DELETED",
}


class FakeFileHolderStore:
    """与 app/store/file_holders.py 同口径的内存替身（expires_at <= now 视为过期）。"""

    def __init__(self) -> None:
        self.now = 1000.0
        self.workspaces: dict[str, dict] = {}
        self.holders: dict[str, dict] = {}
        self.wake_enabled = True
        self.release_error: Exception | None = None
        self.expire_error: Exception | None = None
        self.renew_error: Exception | None = None
        self.begin_error: Exception | None = None
        self.after_begin = None
        self.after_recheck = None
        self.after_release = None
        self.begin_calls: list[tuple[str, str, float]] = []
        self.release_calls: list[tuple[str, str]] = []
        self.recheck_calls: list[tuple[str, str]] = []
        self.renew_calls: list[tuple[str, str, float]] = []
        self.expire_calls: list[int] = []

    # ---- 工作区 ----

    def add_workspace(
        self,
        *,
        run_id: str = "run-1",
        generation: str = "1",
        status: WorkspaceStatus = WorkspaceStatus.ACTIVE,
        workspace_id: str | None = None,
        holder_task_id: str | None = None,
    ) -> str:
        wid = workspace_id or str(uuid.uuid4())
        state = WorkspaceState(
            workspace_id=wid,
            run_id=run_id,
            generation=generation,
            status=status,
            holder_task_id=holder_task_id,
        )
        self.workspaces[wid] = {
            "state": state,
            "restore_in_progress": False,
            "restore_lock_expires_at": None,
        }
        return wid

    def get_workspace(self, workspace_id: str):
        try:
            uuid.UUID(str(workspace_id))
        except (ValueError, AttributeError, TypeError):
            return None
        entry = self.workspaces.get(str(workspace_id))
        return None if entry is None else entry["state"]

    def set_status(self, workspace_id: str, status: WorkspaceStatus) -> None:
        self.workspaces[workspace_id]["state"].status = status

    def add_lease(self, workspace_id: str, holder_id: str, *, expires_at: float) -> None:
        self.holds_holder(workspace_id, holder_id)
        self.holders[holder_id] = {"workspace_id": workspace_id, "expires_at": expires_at}

    def holds_holder(self, workspace_id: str, holder_id: str) -> None:
        self.workspaces[workspace_id]["state"].holder_task_id = holder_id

    # ---- 租约协议 ----

    def _now_iso(self) -> datetime:
        return datetime.fromtimestamp(self.now, tz=timezone.utc)

    def _iso_at(self, timestamp: float) -> datetime:
        return datetime.fromtimestamp(timestamp, tz=timezone.utc)

    def _outcome_for_status(self, status: str | None) -> str:
        if status is None:
            return "WORKSPACE_NOT_FOUND"
        return _STATUS_TO_OUTCOME.get(status, "WORKSPACE_BUSY")

    def begin_file_holder(self, workspace_id: str, holder_id: str, ttl_seconds: float):
        self.begin_calls.append((workspace_id, holder_id, ttl_seconds))
        if self.begin_error is not None:
            raise self.begin_error
        entry = self.workspaces.get(str(workspace_id))
        if entry is None:
            return types.SimpleNamespace(outcome="WORKSPACE_NOT_FOUND", expires_at=None)
        state = entry["state"]
        status = state.status.value.upper()
        restore_locked = bool(entry["restore_in_progress"]) and (
            entry["restore_lock_expires_at"] is None
            or entry["restore_lock_expires_at"] >= self.now
        )
        if (
            status == "ACTIVE"
            and state.holder_task_id is None
            and not restore_locked
        ):
            state.holder_task_id = holder_id
            state.last_active_at = datetime.utcfromtimestamp(self.now)
            state.status_changed_at = datetime.utcfromtimestamp(self.now)
            entry["restore_in_progress"] = False
            entry["restore_lock_expires_at"] = None
            expires_at = self.now + ttl_seconds
            self.holders[holder_id] = {
                "workspace_id": str(workspace_id),
                "expires_at": expires_at,
            }
            if self.after_begin is not None:
                self.after_begin(str(workspace_id), holder_id)
            return types.SimpleNamespace(
                outcome="OK", expires_at=self._iso_at(expires_at)
            )
        return types.SimpleNamespace(
            outcome=self._outcome_for_status(status), expires_at=None
        )

    def recheck_file_holder(self, workspace_id: str, holder_id: str):
        self.recheck_calls.append((workspace_id, holder_id))
        entry = self.workspaces.get(str(workspace_id))
        if entry is None:
            return types.SimpleNamespace(outcome="WORKSPACE_NOT_FOUND", status=None)
        state = entry["state"]
        status = state.status.value.upper()
        if self.after_recheck is not None:
            self.after_recheck(str(workspace_id), holder_id)
            entry = self.workspaces.get(str(workspace_id))
            state = entry["state"]
            status = state.status.value.upper()
        if status != "ACTIVE":
            outcome = _STATUS_TO_OUTCOME.get(status, "WORKSPACE_DELETING")
            return types.SimpleNamespace(outcome=outcome, status=status)
        if state.holder_task_id is None or str(state.holder_task_id) != holder_id:
            return types.SimpleNamespace(outcome="WORKSPACE_BUSY", status=status)
        lease = self.holders.get(holder_id)
        if (
            lease is None
            or lease["workspace_id"] != str(workspace_id)
            or lease["expires_at"] <= self.now
        ):
            return types.SimpleNamespace(outcome="WORKSPACE_BUSY", status=status)
        return types.SimpleNamespace(outcome="OK", status=status)

    def renew_file_holder(self, workspace_id: str, holder_id: str, ttl_seconds: float):
        self.renew_calls.append((workspace_id, holder_id, ttl_seconds))
        if self.renew_error is not None:
            raise self.renew_error
        lease = self.holders.get(holder_id)
        if (
            lease is None
            or lease["workspace_id"] != str(workspace_id)
            or lease["expires_at"] <= self.now
        ):
            return None
        lease["expires_at"] = self.now + ttl_seconds
        return self._iso_at(lease["expires_at"])

    def release_file_holder(self, workspace_id: str, holder_id: str):
        self.release_calls.append((workspace_id, holder_id))
        if self.release_error is not None:
            raise self.release_error
        slot_cleared = False
        entry = self.workspaces.get(str(workspace_id))
        if entry is not None and str(entry["state"].holder_task_id) == holder_id:
            entry["state"].holder_task_id = None
            entry["state"].status_changed_at = datetime.utcfromtimestamp(self.now)
            slot_cleared = True
        lease_deleted = self.holders.pop(holder_id, None) is not None
        if self.after_release is not None:
            self.after_release(str(workspace_id), holder_id)
        return types.SimpleNamespace(
            released=bool(slot_cleared or lease_deleted),
            slot_cleared=slot_cleared,
            lease_deleted=lease_deleted,
        )

    def expire_file_holders(self, batch: int = 100):
        self.expire_calls.append(batch)
        if self.expire_error is not None:
            raise self.expire_error
        expired_ids = [
            hid
            for hid, lease in self.holders.items()
            if lease["expires_at"] <= self.now
        ]
        expired_ids.sort(key=lambda hid: self.holders[hid]["expires_at"])
        results = []
        for hid in expired_ids[: max(0, batch)]:
            lease = self.holders.pop(hid)
            wid = lease["workspace_id"]
            entry = self.workspaces.get(wid)
            slot_cleared = False
            if entry is not None:
                state = entry["state"]
                if (
                    str(state.holder_task_id) == hid
                    and state.status in (WorkspaceStatus.ACTIVE, WorkspaceStatus.DIRTY)
                ):
                    state.holder_task_id = None
                    state.status_changed_at = datetime.utcfromtimestamp(self.now)
                    slot_cleared = True
            results.append(
                types.SimpleNamespace(
                    holder_id=hid, workspace_id=wid, slot_cleared=slot_cleared
                )
            )
        return results


# ----------------------------------------------------------------------
# 测试基类
# ----------------------------------------------------------------------
class FileOpsTestBase(unittest.TestCase):
    def setUp(self) -> None:
        self.tmp = tempfile.TemporaryDirectory()
        self.addCleanup(self.tmp.cleanup)
        self.base = Path(self.tmp.name)
        self.ws_root = self.base / "workspaces"
        self.ws_root.mkdir()
        self.staging_root = self.ws_root / ".file-staging"
        self.skills_root = self.base / "skills"
        self.skills_root.mkdir()
        self.input_datasets = self.base / "agent_datasets"
        self.input_datasets.mkdir()
        self.db_fetched = self.base / "database_fetched"
        self.db_fetched.mkdir()
        self.manifests = self.base / "manifests"
        self.manifests.mkdir()
        # 本机非 root：chown 到 10000:10001 会 EPERM，默认桩成空操作；归属真实验证留给泳道（root）。
        self._fchown_patch = None
        if hasattr(os, "geteuid") and os.geteuid() != 0:
            self._fchown_patch = mock.patch("os.fchown")
            self._fchown_patch.start()
            self.addCleanup(self._fchown_patch.stop)
        self.store = FakeFileHolderStore()
        self.wake_calls: list[str] = []
        self.monotonic_now = 5000.0
        self.service = self.make_service()

    def make_service(self, **overrides) -> FileOpsService:
        kwargs = dict(
            persistent_workspace_root=self.ws_root,
            staging_root=self.staging_root,
            skill_root=self.skills_root,
            input_roots={
                "agent_datasets": self.input_datasets,
                "database_fetched": self.db_fetched,
                "manifests": self.manifests,
            },
            upload_max_bytes=DEFAULT_LIMIT,
            chunk_bytes=DEFAULT_FILE_CHUNK_BYTES,
            holder_ttl_seconds=DEFAULT_FILE_HOLDER_TTL_SECONDS,
            archive_max_entries=lambda: 10000,
            store_provider=lambda: self.store,
            wake=self.wake_calls.append,
            clock=lambda: self.store.now,
            monotonic_clock=lambda: self.monotonic_now,
        )
        kwargs.update(overrides)
        return FileOpsService(**kwargs)

    def new_workspace(
        self,
        run_id: str = "run-1",
        generation: str = "1",
        status: WorkspaceStatus = WorkspaceStatus.ACTIVE,
        *,
        with_dir: bool = True,
    ) -> str:
        wid = self.store.add_workspace(run_id=run_id, generation=generation, status=status)
        if with_dir:
            (self.ws_root / wid).mkdir(parents=True, exist_ok=True)
        return wid

    def ws_dir(self, workspace_id: str) -> Path:
        return self.ws_root / workspace_id

    def fields(
        self,
        workspace_id: str | None,
        *,
        run_id: str = "run-1",
        generation: str = "1",
        path: str,
        root: str = "",
        input_root: str = "",
        **extra,
    ) -> dict:
        payload = dict(path=path, root=root, input_root=input_root)
        payload.update(extra)
        if workspace_id is not None:
            payload.update(
                run_id=run_id,
                workspace_id=workspace_id,
                workspace_generation=generation,
            )
        return payload

    @contextmanager
    def file_error(self, code: str, message_contains: str | None = None, retryable: bool | None = None):
        with self.assertRaises(FileOpError) as caught:
            yield
        self.assertEqual(code, caught.exception.code, msg=str(caught.exception))
        if message_contains is not None:
            self.assertIn(message_contains, caught.exception.message)
        if retryable is not None:
            self.assertEqual(retryable, caught.exception.retryable)

    def write_content(
        self,
        workspace_id: str,
        path: str,
        content: bytes,
        *,
        service: FileOpsService | None = None,
        run_id: str = "run-1",
        generation: str = "1",
        expected_sha256: str = "",
        sha256: str | None = None,
        chunk_size: int | None = None,
    ) -> object:
        svc = service or self.service
        begin = svc.begin_write(
            BeginSandboxFileWriteRequest(
                **self.fields(
                    workspace_id, run_id=run_id, generation=generation, path=path
                ),
                total_size=len(content),
                expected_sha256=expected_sha256,
            )
        )
        upload_id = begin.upload_id
        step = chunk_size or svc.chunk_bytes
        offset = 0
        while offset < len(content):
            piece = content[offset : offset + step]
            reply = svc.write_chunk(
                WriteSandboxFileChunkRequest(
                    upload_id=upload_id,
                    offset=offset,
                    data=base64.b64encode(piece).decode("ascii"),
                )
            )
            self.assertEqual(offset + len(piece), reply.bytes_written)
            offset += len(piece)
        if not content:
            svc.write_chunk(
                WriteSandboxFileChunkRequest(upload_id=upload_id, offset=0, data="")
            )
        digest = hashlib.sha256(content).hexdigest() if sha256 is None else sha256
        return svc.finish_write(
            FinishSandboxFileWriteRequest(upload_id=upload_id, sha256=digest)
        )


# ----------------------------------------------------------------------
# 配置单测（4.6 配置项）
# ----------------------------------------------------------------------
class FileOpsConfigTest(unittest.TestCase):
    def test_defaults_and_single_source_of_limits(self) -> None:
        config = SandboxConfig(
            data_dir=Path("data/agent_datasets"),
            max_concurrency=2,
            execution_timeout_seconds=5.0,
            memory_limit="512m",
            memswap_limit="512m",
            docker_backend="docker",
            workdir="/sandbox",
            log_level="INFO",
            sandbox_image="img",
            skip_environment_setup=True,
            preinstalled_libraries=frozenset(),
            container_max_concurrency=1,
            workspace_root="/sandbox/runs",
            compat_input_path_enabled=True,
            persistent_workspace_root=Path("/data/persistent_workspaces"),
        )
        self.assertEqual(DEFAULT_FILE_CHUNK_BYTES, config.file_chunk_bytes)
        self.assertEqual(1048576, config.file_chunk_bytes)
        self.assertEqual(Path(DEFAULT_SKILL_ROOT), config.skill_root)
        self.assertEqual(DEFAULT_FILE_HOLDER_TTL_SECONDS, config.file_holder_ttl_seconds)
        self.assertEqual(120.0, config.file_holder_ttl_seconds)
        self.assertEqual(
            Path("/data/persistent_workspaces/.file-staging"), config.file_staging_root
        )
        # 暂存默认路径位于持久工作区根目录之下、与各 <workspace_id> 目录同级
        self.assertEqual(Path("/data/persistent_workspaces"), config.file_staging_root.parent)
        # 默认输入根映射
        self.assertEqual(
            {
                "agent_datasets": Path("/data/agent_datasets").resolve(),
                "database_fetched": Path("/data/database_fetched").resolve(),
                "manifests": Path("/data/manifests").resolve(),
            },
            config.input_roots,
        )
        # 不新增文件上限变量：单文件与工作区总量上限统一取 CloudSettings.upload_max_bytes
        settings = CloudSettings(api_key="", region="", template="", api_url="", domain="")
        self.assertEqual(31457280, settings.upload_max_bytes)
        self.assertEqual(30 * 1024 * 1024, DEFAULT_LIMIT)
        # 归属常量与 cloud/settings.py 的 CHILD_UID/CHILD_GID 一致
        self.assertEqual(10000, CHILD_UID)
        self.assertEqual(10001, CHILD_GID)
        # 排除名单常量与 archive_pack 引用同一份定义（不复制字面量）
        from app import file_ops as file_ops_module

        self.assertIs(file_ops_module.EXCLUDED_NAMES, archive_pack.EXCLUDED_NAMES)
        self.assertIs(file_ops_module.EXCLUDED_PREFIXES, archive_pack.EXCLUDED_PREFIXES)
        self.assertIs(file_ops_module.EXCLUDED_SUFFIXES, archive_pack.EXCLUDED_SUFFIXES)
        self.assertIs(file_ops_module._is_excluded, archive_pack._is_excluded)

    def test_parse_input_roots(self) -> None:
        roots = parse_input_roots("a=/tmp/a, b = /tmp/b ,")
        self.assertEqual({"a": Path("/tmp/a").resolve(), "b": Path("/tmp/b").resolve()}, roots)
        self.assertEqual({}, parse_input_roots(""))
        self.assertEqual(parse_input_roots(None), parse_input_roots(DEFAULT_INPUT_ROOTS))
        with self.assertRaises(ValueError):
            parse_input_roots("missing_equals")
        with self.assertRaises(ValueError):
            parse_input_roots("= /tmp/a")
        with self.assertRaises(ValueError):
            parse_input_roots("a=/tmp/a,a=/tmp/b")
        with self.assertRaises(ValueError):
            parse_input_roots("bad/name=/tmp/a")

    def test_load_config_new_env_vars(self) -> None:
        env = {
            "AF_SANDBOX_IMAGE": "sha256:" + "a" * 64,
            "AF_SANDBOX_FILE_CHUNK_BYTES": "4096",
            "AF_SANDBOX_SKILL_ROOT": "",
            "AF_SANDBOX_INPUT_ROOTS": "only=/tmp/only",
            "AF_SANDBOX_FILE_STAGING_ROOT": "/tmp/custom-staging",
        }
        with mock.patch.dict(os.environ, env, clear=True):
            config = load_config()
        self.assertEqual(4096, config.file_chunk_bytes)
        self.assertIsNone(config.skill_root)
        self.assertEqual({"only": Path("/tmp/only").resolve()}, config.input_roots)
        self.assertEqual(Path("/tmp/custom-staging").resolve(), config.file_staging_root)
        self.assertEqual(120.0, config.file_holder_ttl_seconds)

        env2 = {
            "AF_SANDBOX_IMAGE": "sha256:" + "a" * 64,
            "AF_SANDBOX_PERSISTENT_WORKSPACE_ENABLED": "true",
            "AF_SANDBOX_PERSISTENT_WORKSPACE_ROOT": "/tmp/persistent-ws",
            "AF_DEPLOYMENT_ID": "lane-1",
        }
        with mock.patch.dict(os.environ, env2, clear=True):
            config2 = load_config()
        self.assertEqual(
            Path("/tmp/persistent-ws/.file-staging").resolve(), config2.file_staging_root
        )
        self.assertEqual(Path(DEFAULT_SKILL_ROOT).resolve(), Path(os.path.realpath(config2.skill_root)))
        self.assertEqual(parse_input_roots(None), config2.input_roots)
        self.assertEqual(1048576, config2.file_chunk_bytes)

    def test_load_config_rejects_small_chunk_bytes(self) -> None:
        env = {
            "AF_SANDBOX_IMAGE": "sha256:" + "a" * 64,
            "AF_SANDBOX_FILE_CHUNK_BYTES": "3",
        }
        with mock.patch.dict(os.environ, env, clear=True):
            with self.assertRaises(ValueError):
                load_config()


# ----------------------------------------------------------------------
# 路径解析与安全规则
# ----------------------------------------------------------------------
class PathRuleTest(unittest.TestCase):
    ROOTS = {"agent_datasets": Path("/data/agent_datasets")}

    def resolve(self, path: str, **kwargs):
        return resolve_model_path(
            path, input_roots=self.ROOTS, **kwargs
        )

    def test_empty_nul_out_of_scope_and_traversal(self) -> None:
        with self.assertRaises(FileOpError) as ctx:
            self.resolve("")
        self.assertEqual("INVALID_ARGUMENT", ctx.exception.code)
        self.assertEqual("路径不能为空", ctx.exception.message)

        with self.assertRaises(FileOpError) as ctx:
            self.resolve("/sandbox/workspace/a\x00b")
        self.assertEqual("INVALID_ARGUMENT", ctx.exception.code)
        self.assertEqual("路径包含非法字符", ctx.exception.message)

        for bad in ("/etc/passwd", "/sandbox", "/sandbox/other/a", "/sandbox/workspace2/x"):
            with self.assertRaises(FileOpError) as ctx:
                self.resolve(bad)
            self.assertEqual("PATH_OUT_OF_SCOPE", ctx.exception.code, bad)
            if bad in ("/etc/passwd", "/sandbox"):
                self.assertEqual("只能访问 /sandbox/ 下的路径", ctx.exception.message)
            else:
                self.assertEqual(
                    "只能访问 /sandbox/ 下的工作区、技能与输入目录", ctx.exception.message
                )

        for bad in (
            "/sandbox/workspace/../skills/a.md",
            "/sandbox/workspace/a/../b",
            "../x",
            "a/../../b",
            "/sandbox/workspace/..",
        ):
            with self.assertRaises(FileOpError) as ctx:
                self.resolve(bad)
            self.assertEqual("PATH_TRAVERSAL", ctx.exception.code, bad)
            self.assertEqual("不允许上级路径跳转", ctx.exception.message)

    def test_relative_path_resolves_against_workspace_root(self) -> None:
        resolved = self.resolve("notes/a.txt")
        self.assertEqual("/sandbox/workspace/notes/a.txt", resolved.canonical)
        self.assertEqual("workspace", resolved.root)
        self.assertFalse(resolved.read_only)
        self.assertEqual(("notes", "a.txt"), resolved.segments)
        self.assertEqual("/sandbox/workspace", self.resolve(".").canonical)
        self.assertEqual("/sandbox/workspace", self.resolve("./").canonical)
        self.assertEqual("/sandbox/workspace/a", self.resolve("./a/").canonical)
        self.assertEqual("/sandbox/workspace/a", self.resolve("a/").canonical)

    def test_root_prefixes_and_read_only(self) -> None:
        ws = self.resolve("/sandbox/workspace")
        self.assertEqual(("workspace", "", ()), (ws.root, ws.input_root, ws.segments))
        self.assertFalse(ws.read_only)
        skills = self.resolve("/sandbox/skills/guide.md")
        self.assertEqual(("skills", "", ("guide.md",)), (skills.root, skills.input_root, skills.segments))
        self.assertTrue(skills.read_only)
        self.assertEqual("/sandbox/skills/guide.md", skills.canonical)
        ds = self.resolve("/sandbox/input/agent_datasets/x.csv")
        self.assertEqual(("input", "agent_datasets", ("x.csv",)), (ds.root, ds.input_root, ds.segments))
        self.assertTrue(ds.read_only)
        self.assertEqual("/sandbox/input/agent_datasets/x.csv", ds.canonical)
        with self.assertRaises(FileOpError) as ctx:
            self.resolve("/sandbox/input/unknown/x")
        self.assertEqual("INVALID_ARGUMENT", ctx.exception.code)
        with self.assertRaises(FileOpError) as ctx:
            self.resolve("/sandbox/input")
        self.assertEqual("INVALID_ARGUMENT", ctx.exception.code)

    def test_root_and_input_root_declarations(self) -> None:
        # 空串等价于未提供
        self.assertEqual(
            "/sandbox/workspace/a",
            self.resolve("/sandbox/workspace/a", root="", input_root="").canonical,
        )
        # 一致
        self.resolve("/sandbox/workspace/a", root="workspace")
        self.resolve("/sandbox/skills/a", root="skills")
        self.resolve(
            "/sandbox/input/agent_datasets/a",
            root="input",
            input_root="agent_datasets",
        )
        self.resolve("/sandbox/input/agent_datasets/a", input_root="agent_datasets")
        # 非法根名
        with self.assertRaises(FileOpError) as ctx:
            self.resolve("/sandbox/workspace/a", root="root")
        self.assertEqual("INVALID_ARGUMENT", ctx.exception.code)
        self.assertEqual("root 只接受 workspace、skills、input", ctx.exception.message)
        with self.assertRaises(FileOpError) as ctx:
            self.resolve("/sandbox/workspace/a", input_root="unknown")
        self.assertEqual("INVALID_ARGUMENT", ctx.exception.code)
        # 不一致 → INVALID_ARGUMENT
        for path, kwargs in (
            ("/sandbox/workspace/a", {"root": "skills"}),
            ("/sandbox/skills/a", {"root": "workspace"}),
            ("/sandbox/input/agent_datasets/a", {"root": "workspace"}),
            ("/sandbox/workspace/a", {"root": "input"}),
            ("/sandbox/workspace/a", {"input_root": "agent_datasets"}),
            ("/sandbox/input/agent_datasets/a", {"input_root": "manifests"}),
            ("/sandbox/skills/a", {"root": "skills", "input_root": "agent_datasets"}),
        ):
            with self.assertRaises(FileOpError) as ctx:
                self.resolve(path, **kwargs)
            self.assertEqual("INVALID_ARGUMENT", ctx.exception.code, (path, kwargs))

    def test_name_check_order_excluded_then_sensitive_then_hidden(self) -> None:
        excluded_cases = [
            "/sandbox/workspace/.git",
            "/sandbox/workspace/.git/config",
            "/sandbox/workspace/.env",
            "/sandbox/workspace/.env.local",
            "/sandbox/workspace/.env.prod",
            "/sandbox/workspace/tmp/x",
            "/sandbox/workspace/node_modules/a.js",
            "/sandbox/workspace/a.log",
            "/sandbox/workspace/__pycache__/a.pyc",
            "nested/tmp/x.txt",
        ]
        for path in excluded_cases:
            with self.assertRaises(FileOpError) as ctx:
                self.resolve(path)
            self.assertEqual("EXCLUDED_NAME", ctx.exception.code, path)
            segment = path.rsplit("/", 1)[-1]
            self.assertIn("该名字在云端同步排除名单中，文件接口不允许创建：", ctx.exception.message)

        # 同时命中排除名单与隐藏段：按固定顺序先报 EXCLUDED_NAME
        with self.assertRaises(FileOpError) as ctx:
            self.resolve("/sandbox/workspace/.git")
        self.assertIn("：.git", ctx.exception.message)
        with self.assertRaises(FileOpError) as ctx:
            self.resolve("a/.hidden/.git")
        self.assertEqual("EXCLUDED_NAME", ctx.exception.code)

        sensitive_cases = [
            ("/sandbox/workspace/.git-credentials", ".git-credentials"),
            ("/sandbox/workspace/.docker/config.json", ".docker/config.json"),
            ("/sandbox/workspace/sub/.docker/config.json", ".docker/config.json"),
            ("/sandbox/workspace/server.pem", "server.pem"),
            ("/sandbox/workspace/tls.key", "tls.key"),
            ("/sandbox/workspace/cert.p12", "cert.p12"),
            ("/sandbox/workspace/id_rsa", "id_rsa"),
            ("/sandbox/workspace/id_ed25519.pub", "id_ed25519.pub"),
            ("/sandbox/workspace/credentials.txt", "credentials.txt"),
            ("/sandbox/workspace/secrets.json", "secrets.json"),
            ("/sandbox/workspace/token.json", "token.json"),
        ]
        for path, hit in sensitive_cases:
            with self.assertRaises(FileOpError) as ctx:
                self.resolve(path)
            self.assertEqual("SENSITIVE_FILE_FORBIDDEN", ctx.exception.code, path)
            self.assertEqual(f"命中敏感文件名单：{hit}", ctx.exception.message)

        for path in (
            "/sandbox/workspace/.hidden",
            "/sandbox/workspace/a/.hidden",
            "/sandbox/workspace/.config/settings.toml",
        ):
            with self.assertRaises(FileOpError) as ctx:
                self.resolve(path)
            self.assertEqual("HIDDEN_FILE_FORBIDDEN", ctx.exception.code, path)
            self.assertIn("不允许访问隐藏文件或目录：", ctx.exception.message)

    def test_validate_path_segments_public_helper(self) -> None:
        validate_path_segments(("a", "b.txt"))
        with self.assertRaises(FileOpError):
            validate_path_segments(("a", ".env"))
        with self.assertRaises(FileOpError):
            validate_path_segments(("a", ".hidden"))


# ----------------------------------------------------------------------
# 列举 / 读取 / 检索 / 技能摘要
# ----------------------------------------------------------------------
class ReadListSearchTest(FileOpsTestBase):
    def test_list_entries_hidden_excluded_sensitive_symlink_fifo(self) -> None:
        wid = self.new_workspace()
        root = self.ws_dir(wid)
        (root / "a.txt").write_text("hello", encoding="utf-8")
        (root / "sub").mkdir()
        (root / "sub" / "b.csv").write_text("x,y\n", encoding="utf-8")
        (root / ".hidden").write_text("h", encoding="utf-8")
        (root / ".env").write_text("SECRET=1", encoding="utf-8")
        (root / "x.log").write_text("log", encoding="utf-8")
        (root / "server.pem").write_text("key", encoding="utf-8")
        (root / "node_modules").mkdir()
        (root / "node_modules" / "m.js").write_text("m", encoding="utf-8")
        os.symlink(root / "a.txt", root / "link.txt")
        os.symlink(root / "sub", root / "linkdir")
        os.mkfifo(root / "pipe")
        reply = self.service.list_files(
            ListSandboxFilesRequest(
                **self.fields(wid, path="/sandbox/workspace"), max_entries=200
            )
        )
        names = [entry.name for entry in reply.entries]
        self.assertEqual(["a.txt", "sub"], names)
        self.assertFalse(reply.truncated)
        self.assertNotIn("skipped_files", reply.model_dump())
        entry = reply.entries[0]
        self.assertEqual("file", entry.type)
        self.assertEqual(5, entry.size)
        self.assertIsInstance(entry.mtime, int)
        self.assertEqual("/sandbox/workspace/a.txt", entry.path)
        self.assertEqual("dir", reply.entries[1].type)

        # pattern 文件名通配
        filtered = self.service.list_files(
            ListSandboxFilesRequest(
                **self.fields(wid, path="/sandbox/workspace", pattern="*.csv")
            )
        )
        self.assertEqual([], filtered.entries)

        # recursive 不跟随软链接（linkdir 不进入，sub/b.csv 可见）
        recursive = self.service.list_files(
            ListSandboxFilesRequest(
                **self.fields(wid, path="/sandbox/workspace", recursive=True)
            )
        )
        paths = sorted(entry.path for entry in recursive.entries)
        self.assertEqual(
            [
                "/sandbox/workspace/a.txt",
                "/sandbox/workspace/sub",
                "/sandbox/workspace/sub/b.csv",
            ],
            paths,
        )
        self.assertFalse(any("link" in p for p in paths))

    def test_list_truncation_and_max_entries_clamp(self) -> None:
        wid = self.new_workspace()
        root = self.ws_dir(wid)
        for index in range(5):
            (root / f"f{index}.txt").write_text(str(index), encoding="utf-8")
        reply = self.service.list_files(
            ListSandboxFilesRequest(
                **self.fields(wid, path="/sandbox/workspace"), max_entries=2
            )
        )
        self.assertEqual(["f0.txt", "f1.txt"], [e.name for e in reply.entries])
        self.assertTrue(reply.truncated)
        # 0 按默认 200；超过上限夹紧到 2000
        all_entries = self.service.list_files(
            ListSandboxFilesRequest(
                **self.fields(wid, path="/sandbox/workspace"), max_entries=0
            )
        )
        self.assertEqual(5, len(all_entries.entries))
        clamped = self.service.list_files(
            ListSandboxFilesRequest(
                **self.fields(wid, path="/sandbox/workspace"), max_entries=999999
            )
        )
        self.assertEqual(5, len(clamped.entries))
        with self.file_error("INVALID_ARGUMENT"):
            self.service.list_files(
                ListSandboxFilesRequest(
                    **self.fields(wid, path="/sandbox/workspace"), max_entries=-1
                )
            )

    def test_list_target_errors_and_relative_path(self) -> None:
        wid = self.new_workspace()
        root = self.ws_dir(wid)
        (root / "sub").mkdir()
        (root / "sub" / "a.txt").write_text("a", encoding="utf-8")
        reply = self.service.list_files(
            ListSandboxFilesRequest(**self.fields(wid, path="sub"))
        )
        self.assertEqual(["/sandbox/workspace/sub/a.txt"], [e.path for e in reply.entries])
        with self.file_error("FILE_NOT_FOUND"):
            self.service.list_files(
                ListSandboxFilesRequest(**self.fields(wid, path="/sandbox/workspace/nope"))
            )
        with self.file_error("INVALID_ARGUMENT", "路径不是目录"):
            self.service.list_files(
                ListSandboxFilesRequest(**self.fields(wid, path="/sandbox/workspace/sub/a.txt"))
            )
        os.symlink(root / "sub", root / "linkdir")
        with self.file_error("SYMLINK_FORBIDDEN"):
            self.service.list_files(
                ListSandboxFilesRequest(**self.fields(wid, path="/sandbox/workspace/linkdir"))
            )
        os.mkfifo(root / "pipe")
        with self.file_error("NOT_A_FILE"):
            self.service.list_files(
                ListSandboxFilesRequest(**self.fields(wid, path="/sandbox/workspace/pipe"))
            )

    def test_list_and_read_read_only_roots_need_no_workspace(self) -> None:
        (self.skills_root / "guide.md").write_text("skill guide\n", encoding="utf-8")
        (self.input_datasets / "data.csv").write_text("a,b\n1,2\n", encoding="utf-8")
        # 不存在的 workspace_id 也不影响只读根读取
        listing = self.service.list_files(
            ListSandboxFilesRequest(
                path="/sandbox/skills", run_id="run-1", workspace_id="not-a-workspace"
            )
        )
        self.assertEqual(["guide.md"], [e.name for e in listing.entries])
        self.assertEqual("/sandbox/skills/guide.md", listing.entries[0].path)
        read_skill = self.service.read_file_chunk(
            ReadSandboxFileChunkRequest(path="/sandbox/skills/guide.md")
        )
        self.assertEqual("skill guide\n", read_skill.text)
        read_input = self.service.read_file_chunk(
            ReadSandboxFileChunkRequest(
                path="/sandbox/input/agent_datasets/data.csv",
                root="input",
                input_root="agent_datasets",
            )
        )
        self.assertEqual("a,b\n1,2\n", read_input.text)
        self.assertEqual([], self.store.begin_calls)

    def test_list_on_deleted_or_non_active_workspace_rejected(self) -> None:
        for status, code in (
            (WorkspaceStatus.DIRTY, "WORKSPACE_DIRTY"),
            (WorkspaceStatus.DELETING, "WORKSPACE_DELETING"),
            (WorkspaceStatus.DELETED, "WORKSPACE_DELETED"),
            (WorkspaceStatus.SEALED, "WORKSPACE_DELETING"),
        ):
            wid = self.new_workspace(status=status)
            with self.file_error(code):
                self.service.list_files(
                    ListSandboxFilesRequest(**self.fields(wid, path="/sandbox/workspace"))
                )

    # ---- 读取 ----

    def test_read_basic_paging_and_eof(self) -> None:
        wid = self.new_workspace()
        root = self.ws_dir(wid)
        (root / "lines.txt").write_bytes(b"line1\nline2\nline3\n")
        page = self.service.read_file_chunk(
            ReadSandboxFileChunkRequest(
                **self.fields(wid, path="/sandbox/workspace/lines.txt"),
                start_line=1,
                max_lines=2,
            )
        )
        self.assertEqual("line1\nline2\n", page.text)
        self.assertEqual(2, page.line_count)
        self.assertEqual(3, page.total_lines)
        self.assertEqual(len(b"line1\nline2\nline3\n"), page.total_bytes)
        self.assertEqual(3, page.next_line)
        self.assertEqual(0, page.next_byte_offset)
        self.assertFalse(page.eof)
        self.assertFalse(page.truncated_by_bytes)
        self.assertFalse(page.line_truncated)
        last = self.service.read_file_chunk(
            ReadSandboxFileChunkRequest(
                **self.fields(wid, path="/sandbox/workspace/lines.txt"),
                start_line=3,
                max_lines=2,
            )
        )
        self.assertEqual("line3\n", last.text)
        self.assertEqual(1, last.line_count)
        self.assertEqual(4, last.next_line)
        self.assertTrue(last.eof)

    def test_read_no_trailing_newline_and_empty_file_and_page_beyond(self) -> None:
        wid = self.new_workspace()
        root = self.ws_dir(wid)
        (root / "no_nl.txt").write_bytes(b"a\nb")
        page = self.service.read_file_chunk(
            ReadSandboxFileChunkRequest(
                **self.fields(wid, path="/sandbox/workspace/no_nl.txt"),
                start_line=2,
                max_lines=10,
            )
        )
        self.assertEqual("b", page.text)
        self.assertEqual(2, page.total_lines)
        self.assertTrue(page.eof)
        self.assertEqual(3, page.next_line)

        (root / "empty.txt").write_bytes(b"")
        empty = self.service.read_file_chunk(
            ReadSandboxFileChunkRequest(
                **self.fields(wid, path="/sandbox/workspace/empty.txt")
            )
        )
        self.assertEqual("", empty.text)
        self.assertEqual(0, empty.line_count)
        self.assertEqual(0, empty.total_lines)
        self.assertEqual(0, empty.total_bytes)
        self.assertTrue(empty.eof)
        self.assertEqual(1, empty.next_line)
        self.assertEqual(0, empty.next_byte_offset)

        beyond = self.service.read_file_chunk(
            ReadSandboxFileChunkRequest(
                **self.fields(wid, path="/sandbox/workspace/no_nl.txt"),
                start_line=5,
            )
        )
        self.assertEqual("", beyond.text)
        self.assertEqual(0, beyond.line_count)
        self.assertTrue(beyond.eof)
        self.assertEqual(3, beyond.next_line)
        self.assertEqual(0, beyond.next_byte_offset)

    def test_read_crlf_is_not_normalized(self) -> None:
        wid = self.new_workspace()
        root = self.ws_dir(wid)
        (root / "crlf.txt").write_bytes(b"a\r\nb\r\n")
        page = self.service.read_file_chunk(
            ReadSandboxFileChunkRequest(
                **self.fields(wid, path="/sandbox/workspace/crlf.txt")
            )
        )
        self.assertEqual("a\r\nb\r\n", page.text)
        self.assertEqual(2, page.total_lines)

    def test_read_argument_validation(self) -> None:
        wid = self.new_workspace()
        root = self.ws_dir(wid)
        (root / "a.txt").write_bytes(b"abc\ndef\n")
        base = self.fields(wid, path="/sandbox/workspace/a.txt")
        with self.file_error("INVALID_ARGUMENT"):
            self.service.read_file_chunk(
                ReadSandboxFileChunkRequest(**base, start_line=0)
            )
        with self.file_error("INVALID_ARGUMENT"):
            self.service.read_file_chunk(
                ReadSandboxFileChunkRequest(**base, start_byte_offset=-1)
            )
        with self.file_error("INVALID_ARGUMENT"):
            self.service.read_file_chunk(
                ReadSandboxFileChunkRequest(**base, max_lines=0)
            )
        with self.file_error("INVALID_ARGUMENT"):
            self.service.read_file_chunk(
                ReadSandboxFileChunkRequest(**base, max_bytes=3)
            )
        # max_bytes=4 是最小合法值
        page = self.service.read_file_chunk(
            ReadSandboxFileChunkRequest(
                **base, max_lines=10, max_bytes=4
            )
        )
        self.assertLessEqual(len(page.text.encode("utf-8")), 4)
        with self.file_error("INVALID_ARGUMENT", "起始偏移超过该行长度"):
            self.service.read_file_chunk(
                ReadSandboxFileChunkRequest(**base, start_line=2, start_byte_offset=100)
            )
        (root / "utf8.txt").write_bytes("中文\n".encode("utf-8"))
        utf8_base = self.fields(wid, path="/sandbox/workspace/utf8.txt")
        with self.file_error("INVALID_ARGUMENT", "起始偏移不在字符边界上"):
            self.service.read_file_chunk(
                ReadSandboxFileChunkRequest(**utf8_base, start_byte_offset=1)
            )
        # 恰好在字符边界与行尾都可以
        ok = self.service.read_file_chunk(
            ReadSandboxFileChunkRequest(**utf8_base, start_byte_offset=3, max_bytes=4)
        )
        self.assertTrue(ok.text.startswith("文"))

    def test_read_long_line_progress_with_small_max_bytes_and_multibyte(self) -> None:
        wid = self.new_workspace()
        root = self.ws_dir(wid)
        original = "中中中中\n".encode("utf-8")
        (root / "long.txt").write_bytes(original)
        base = self.fields(wid, path="/sandbox/workspace/long.txt")
        collected = []
        line, offset = 1, 0
        calls = 0
        while True:
            calls += 1
            self.assertLess(calls, 20, "续读必须前进")
            page = self.service.read_file_chunk(
                ReadSandboxFileChunkRequest(
                    **base,
                    start_line=line,
                    start_byte_offset=offset,
                    max_bytes=4,
                )
            )
            collected.append(page.text)
            if page.eof:
                break
            self.assertTrue(page.truncated_by_bytes)
            self.assertTrue(page.line_truncated)
            self.assertEqual(1, page.line_count)
            self.assertEqual(line, page.next_line)
            offset = page.next_byte_offset
            self.assertGreater(offset, 0)
        self.assertEqual(original.decode("utf-8"), "".join(collected))
        self.assertGreaterEqual(calls, 4)

    def test_read_multiple_lines_exhausting_budget_at_boundary_and_partial(self) -> None:
        wid = self.new_workspace()
        root = self.ws_dir(wid)
        # 先读满两行后剩余预算不足以容纳下一行的多字节字符：必须停下，不得返回空前缀
        (root / "mix.txt").write_bytes("ab\ncd\n中".encode("utf-8"))
        base = self.fields(wid, path="/sandbox/workspace/mix.txt")
        first = self.service.read_file_chunk(
            ReadSandboxFileChunkRequest(**base, max_bytes=4, max_lines=10)
        )
        self.assertEqual("ab\nc", first.text)
        self.assertTrue(first.line_truncated)
        self.assertTrue(first.truncated_by_bytes)
        self.assertEqual(2, first.next_line)
        self.assertEqual(1, first.next_byte_offset)
        # 预算只剩 2 字节而下一行是多字节字符：必须停在该行行首，不返回空前缀
        second = self.service.read_file_chunk(
            ReadSandboxFileChunkRequest(
                **base,
                start_line=first.next_line,
                start_byte_offset=first.next_byte_offset,
                max_bytes=4,
                max_lines=10,
            )
        )
        self.assertEqual("d\n", second.text)
        self.assertFalse(second.line_truncated)
        self.assertTrue(second.truncated_by_bytes)
        self.assertEqual(3, second.next_line)
        self.assertEqual(0, second.next_byte_offset)
        third = self.service.read_file_chunk(
            ReadSandboxFileChunkRequest(
                **base,
                start_line=second.next_line,
                start_byte_offset=second.next_byte_offset,
                max_bytes=4,
                max_lines=10,
            )
        )
        self.assertEqual("中", third.text)
        self.assertTrue(third.eof)

        (root / "ascii.txt").write_bytes(b"ab\ncd\nef\n")
        ascii_base = self.fields(wid, path="/sandbox/workspace/ascii.txt")
        p1 = self.service.read_file_chunk(
            ReadSandboxFileChunkRequest(**ascii_base, max_bytes=4, max_lines=10)
        )
        self.assertEqual("ab\nc", p1.text)
        self.assertTrue(p1.line_truncated)
        self.assertTrue(p1.truncated_by_bytes)
        self.assertEqual(2, p1.next_line)
        self.assertEqual(1, p1.next_byte_offset)
        self.assertEqual(2, p1.line_count)
        p2 = self.service.read_file_chunk(
            ReadSandboxFileChunkRequest(
                **ascii_base,
                start_line=p1.next_line,
                start_byte_offset=p1.next_byte_offset,
                max_bytes=4,
                max_lines=10,
            )
        )
        self.assertEqual("d\nef", p2.text)
        self.assertEqual("ab\ncd\nef\n", p1.text + p2.text + self.service.read_file_chunk(
            ReadSandboxFileChunkRequest(
                **ascii_base,
                start_line=p2.next_line,
                start_byte_offset=p2.next_byte_offset,
                max_bytes=4,
                max_lines=10,
            )
        ).text)

    def test_read_max_bytes_clamped_to_chunk_bytes(self) -> None:
        service = self.make_service(chunk_bytes=8)
        wid = self.new_workspace()
        (self.ws_dir(wid) / "long.txt").write_bytes(b"0123456789abcdef\n")
        page = service.read_file_chunk(
            ReadSandboxFileChunkRequest(
                **self.fields(wid, path="/sandbox/workspace/long.txt"),
                max_bytes=1000,
            )
        )
        self.assertEqual(8, len(page.text.encode("utf-8")))
        self.assertTrue(page.truncated_by_bytes)
        self.assertTrue(page.line_truncated)

    def test_read_binary_and_file_errors(self) -> None:
        wid = self.new_workspace()
        root = self.ws_dir(wid)
        (root / "nul.bin").write_bytes(b"abc\x00def")
        (root / "bad.bin").write_bytes(b"\xff\xfe\xfd")
        for name in ("nul.bin", "bad.bin"):
            with self.file_error("BINARY_FILE", "该文件不是文本文件，请用 executePython 处理"):
                self.service.read_file_chunk(
                    ReadSandboxFileChunkRequest(
                        **self.fields(wid, path=f"/sandbox/workspace/{name}")
                    )
                )
        with self.file_error("FILE_NOT_FOUND"):
            self.service.read_file_chunk(
                ReadSandboxFileChunkRequest(**self.fields(wid, path="/sandbox/workspace/nope.txt"))
            )
        (root / "dir").mkdir()
        with self.file_error("IS_DIRECTORY"):
            self.service.read_file_chunk(
                ReadSandboxFileChunkRequest(**self.fields(wid, path="/sandbox/workspace/dir"))
            )
        with self.file_error("IS_DIRECTORY"):
            self.service.read_file_chunk(
                ReadSandboxFileChunkRequest(**self.fields(wid, path="/sandbox/workspace"))
            )
        os.symlink(root / "nul.bin", root / "link")
        with self.file_error("SYMLINK_FORBIDDEN"):
            self.service.read_file_chunk(
                ReadSandboxFileChunkRequest(**self.fields(wid, path="/sandbox/workspace/link"))
            )
        (root / "realdir").mkdir()
        (root / "realdir" / "x.txt").write_text("x", encoding="utf-8")
        os.symlink(root / "realdir", root / "linkdir")
        with self.file_error("SYMLINK_FORBIDDEN"):
            self.service.read_file_chunk(
                ReadSandboxFileChunkRequest(
                    **self.fields(wid, path="/sandbox/workspace/linkdir/x.txt")
                )
            )
        os.mkfifo(root / "pipe")
        with self.file_error("NOT_A_FILE", "只允许访问常规文件"):
            self.service.read_file_chunk(
                ReadSandboxFileChunkRequest(**self.fields(wid, path="/sandbox/workspace/pipe"))
            )

    def test_read_file_larger_than_limit_rejected(self) -> None:
        service = self.make_service(upload_max_bytes=10)
        wid = self.new_workspace()
        (self.ws_dir(wid) / "big.txt").write_bytes(b"x" * 11)
        with self.file_error("FILE_TOO_LARGE", "10 字节"):
            service.read_file_chunk(
                ReadSandboxFileChunkRequest(**self.fields(wid, path="/sandbox/workspace/big.txt"))
            )

    def test_read_rejects_symlink_replaced_between_check_and_open(self) -> None:
        # 构造「检查后被替换」场景：步进目录 a 时把它换成软链接，O_NOFOLLOW 步进必须拒绝
        wid = self.new_workspace()
        root = self.ws_dir(wid)
        (root / "a").mkdir()
        (root / "a" / "secret.txt").write_text("inside", encoding="utf-8")
        outside = self.base / "outside"
        outside.mkdir()
        (outside / "secret.txt").write_text("OUTSIDE", encoding="utf-8")
        real_open = os.open

        def racing_open(path, flags, *, dir_fd=None, **kwargs):
            if dir_fd is not None and path == "a" and flags & os.O_DIRECTORY:
                # 在真正打开前把 a 换成指向根外的软链接
                os.rename(root / "a", root / "a_real")
                os.symlink(outside, root / "a")
            return real_open(path, flags, dir_fd=dir_fd, **kwargs)

        with mock.patch("app.file_ops.os.open", side_effect=racing_open):
            with self.file_error("SYMLINK_FORBIDDEN"):
                self.service.read_file_chunk(
                    ReadSandboxFileChunkRequest(
                        **self.fields(wid, path="/sandbox/workspace/a/secret.txt")
                    )
                )

    # ---- 检索 ----

    def test_search_plain_and_regex_case_sensitivity_and_limits(self) -> None:
        wid = self.new_workspace()
        root = self.ws_dir(wid)
        (root / "a.txt").write_text("Hello world\nsecond hello\n", encoding="utf-8")
        (root / "sub").mkdir()
        (root / "sub" / "b.txt").write_text("nothing\nHELLO there\n", encoding="utf-8")
        base = self.fields(wid, path="/sandbox/workspace")
        reply = self.service.search_files(
            SearchSandboxFilesRequest(**base, pattern="hello", case_sensitive=False)
        )
        self.assertEqual(3, reply.match_count)
        self.assertEqual("Hello world", reply.matches[0].line_text)
        self.assertEqual("/sandbox/workspace/a.txt", reply.matches[0].path)
        self.assertEqual(1, reply.matches[0].line_number)
        self.assertEqual(0, reply.skipped_files)
        self.assertEqual(
            {"binary": 0, "too_large": 0, "symlink": 0, "special": 0},
            reply.skipped_reasons.model_dump(),
        )

        case_sensitive = self.service.search_files(
            SearchSandboxFilesRequest(**base, pattern="hello", case_sensitive=True)
        )
        self.assertEqual(1, case_sensitive.match_count)
        self.assertEqual(2, case_sensitive.matches[0].line_number)

        regex = self.service.search_files(
            SearchSandboxFilesRequest(
                **base, pattern=r"h\w+o", regex=True, case_sensitive=False
            )
        )
        self.assertEqual(3, regex.match_count)

        with self.file_error("SEARCH_PATTERN_INVALID"):
            self.service.search_files(
                SearchSandboxFilesRequest(**base, pattern="[unclosed", regex=True)
            )
        with self.file_error("SEARCH_PATTERN_INVALID"):
            self.service.search_files(SearchSandboxFilesRequest(**base, pattern=""))

        # 命中上限：max_matches 夹紧到 500
        (root / "many.txt").write_text("hit\n" * 600, encoding="utf-8")
        limited = self.service.search_files(
            SearchSandboxFilesRequest(**base, pattern="hit", max_matches=9999)
        )
        self.assertEqual(500, limited.match_count)
        self.assertTrue(limited.truncated)
        self.assertEqual(500, len(limited.matches))
        small = self.service.search_files(
            SearchSandboxFilesRequest(**base, pattern="hit", max_matches=3)
        )
        self.assertEqual(3, small.match_count)
        self.assertTrue(small.truncated)

    def test_search_skips_binary_too_large_symlink_and_special(self) -> None:
        service = self.make_service()
        wid = self.new_workspace()
        root = self.ws_dir(wid)
        (root / "ok.txt").write_text("needle\n", encoding="utf-8")
        (root / "bin.dat").write_bytes(b"needle\x00binary")
        (root / "badutf.bin").write_bytes(b"\xffneedle\xfe")
        (root / "big.txt").write_text("needle\n" + "x" * 200, encoding="utf-8")
        (root / ".hidden").write_text("needle\n", encoding="utf-8")
        (root / "x.log").write_text("needle\n", encoding="utf-8")
        os.symlink(root / "ok.txt", root / "link.txt")
        os.mkfifo(root / "pipe")
        reply = service.search_files(
            SearchSandboxFilesRequest(
                **self.fields(wid, path="/sandbox/workspace"),
                pattern="needle",
                max_file_bytes=100,
            )
        )
        self.assertEqual(1, reply.match_count)
        self.assertEqual("/sandbox/workspace/ok.txt", reply.matches[0].path)
        # 二进制 2 个（bin.dat + badutf.bin）、超大 1 个、软链接 1 个、FIFO 1 个
        self.assertEqual(2, reply.skipped_reasons.binary)
        self.assertEqual(1, reply.skipped_reasons.too_large)
        self.assertEqual(1, reply.skipped_reasons.symlink)
        self.assertEqual(1, reply.skipped_reasons.special)
        self.assertEqual(5, reply.skipped_files)

    def test_search_line_text_truncated_to_500_chars_and_explicit_file_path(self) -> None:
        wid = self.new_workspace()
        root = self.ws_dir(wid)
        long_line = "needle" + "x" * 800
        (root / "long.txt").write_text(long_line + "\n", encoding="utf-8")
        reply = self.service.search_files(
            SearchSandboxFilesRequest(
                **self.fields(wid, path="/sandbox/workspace/long.txt"),
                pattern="needle",
            )
        )
        self.assertEqual(1, reply.match_count)
        self.assertEqual(500, len(reply.matches[0].line_text))
        self.assertTrue(reply.matches[0].line_text.startswith("needle"))
        self.assertEqual("/sandbox/workspace/long.txt", reply.matches[0].path)

    def test_search_argument_and_target_errors(self) -> None:
        wid = self.new_workspace()
        base = self.fields(wid, path="/sandbox/workspace")
        with self.file_error("INVALID_ARGUMENT"):
            self.service.search_files(
                SearchSandboxFilesRequest(**base, pattern="x", max_matches=-1)
            )
        with self.file_error("INVALID_ARGUMENT"):
            self.service.search_files(
                SearchSandboxFilesRequest(**base, pattern="x", max_file_bytes=-1)
            )
        with self.file_error("FILE_NOT_FOUND"):
            self.service.search_files(
                SearchSandboxFilesRequest(
                    **self.fields(wid, path="/sandbox/workspace/none"), pattern="x"
                )
            )
        os.symlink(self.ws_dir(wid), self.ws_dir(wid) / "selflink")
        with self.file_error("SYMLINK_FORBIDDEN"):
            self.service.search_files(
                SearchSandboxFilesRequest(
                    **self.fields(wid, path="/sandbox/workspace/selflink"), pattern="x"
                )
            )

    # ---- 技能目录摘要 ----

    def test_skill_catalog_digest_stable_cached_and_unconfigured(self) -> None:
        (self.skills_root / "finance").mkdir()
        (self.skills_root / "finance" / "a.md").write_text("aaa", encoding="utf-8")
        (self.skills_root / "b.md").write_text("bbbb", encoding="utf-8")
        os.symlink(self.skills_root / "b.md", self.skills_root / "link.md")
        os.mkfifo(self.skills_root / "pipe")
        first = self.service.get_skill_catalog_digest(GetSkillCatalogDigestRequest())
        self.assertTrue(first.configured)
        self.assertTrue(first.digest.startswith("sha256:"))
        self.assertEqual(64, len(first.digest) - len("sha256:"))
        self.assertEqual(2, first.file_count)
        self.assertEqual(7, first.total_bytes)

        # 第二次命中缓存：不再重新遍历
        with mock.patch.object(
            self.service, "_compute_skill_digest", wraps=self.service._compute_skill_digest
        ) as compute:
            second = self.service.get_skill_catalog_digest()
            self.assertEqual(first.digest, second.digest)
            compute.assert_not_called()

        # 过期后重新计算并反映内容变化
        self.monotonic_now += 10000.0
        (self.skills_root / "b.md").write_text("bbbbb", encoding="utf-8")
        third = self.service.get_skill_catalog_digest()
        self.assertNotEqual(first.digest, third.digest)
        self.assertEqual(8, third.total_bytes)

        # 未配置 / 不存在的技能根返回空摘要与 configured=false
        missing = self.make_service(skill_root=self.base / "missing-skills")
        reply = missing.get_skill_catalog_digest()
        self.assertFalse(reply.configured)
        self.assertEqual("", reply.digest)
        self.assertEqual(0, reply.file_count)
        self.assertEqual(0, reply.total_bytes)
        none_service = self.make_service(skill_root=None)
        self.assertFalse(none_service.get_skill_catalog_digest().configured)


# 由第二部分追加：写/替换/删除/生命周期/SQL 替身/PG 跳过类


# ----------------------------------------------------------------------
# 分块写（Begin / Chunk / Finish / Abort）
# ----------------------------------------------------------------------
class WriteFlowTest(FileOpsTestBase):
    def test_begin_does_not_create_parent_and_finish_atomic_commit(self) -> None:
        wid = self.new_workspace()
        root = self.ws_dir(wid)
        fields = self.fields(wid, path="/sandbox/workspace/nested/deep/a.txt")
        begin = self.service.begin_write(
            BeginSandboxFileWriteRequest(**fields, total_size=5)
        )
        self.assertTrue(begin.upload_id)
        self.assertFalse((root / "nested").exists(), "Begin 不提前创建父目录")
        self.assertEqual(1, len(self.store.holders))
        holder_id = next(iter(self.store.holders))
        self.assertEqual(holder_id, self.store.workspaces[wid]["state"].holder_task_id)
        self.assertTrue((self.staging_root / begin.upload_id / "meta.json").exists())

        chunk = self.service.write_chunk(
            WriteSandboxFileChunkRequest(
                upload_id=begin.upload_id, offset=0, data=base64.b64encode(b"hello").decode()
            )
        )
        self.assertEqual(5, chunk.bytes_written)
        finish = self.service.finish_write(
            FinishSandboxFileWriteRequest(
                upload_id=begin.upload_id,
                sha256=hashlib.sha256(b"hello").hexdigest(),
            )
        )
        self.assertEqual("/sandbox/workspace/nested/deep/a.txt", finish.path)
        self.assertEqual(5, finish.size_bytes)
        self.assertTrue(finish.created)
        target = root / "nested" / "deep" / "a.txt"
        self.assertEqual(b"hello", target.read_bytes())
        # 新建目录 0755、文件 0644（fchown 在非 root 本机已桩成空操作，归属留泳道）
        self.assertEqual(0o755, stat.S_IMODE((root / "nested").stat().st_mode))
        self.assertEqual(0o755, stat.S_IMODE((root / "nested" / "deep").stat().st_mode))
        self.assertEqual(0o644, stat.S_IMODE(target.stat().st_mode))
        # 槽与租约释放、唤醒一次、暂存清理
        self.assertEqual({}, self.store.holders)
        self.assertIsNone(self.store.workspaces[wid]["state"].holder_task_id)
        self.assertEqual([wid], self.wake_calls)
        self.assertFalse((self.staging_root / begin.upload_id).exists())

        # 覆盖已有常规文件：created=false
        second = self.write_content(wid, "/sandbox/workspace/nested/deep/a.txt", b"hi")
        self.assertFalse(second.created)
        self.assertEqual(2, second.size_bytes)
        self.assertEqual(b"hi", target.read_bytes())
        self.assertEqual(0o644, stat.S_IMODE(target.stat().st_mode))

    def test_finish_ownership_failure_removes_new_dirs_and_commits_nothing(self) -> None:
        wid = self.new_workspace()
        root = self.ws_dir(wid)
        fields = self.fields(wid, path="/sandbox/workspace/newdir/sub/a.txt")
        begin = self.service.begin_write(
            BeginSandboxFileWriteRequest(**fields, total_size=3)
        )
        self.service.write_chunk(
            WriteSandboxFileChunkRequest(
                upload_id=begin.upload_id, offset=0, data=base64.b64encode(b"new").decode()
            )
        )
        calls = []

        def failing_fchown(fd, uid, gid):
            calls.append((fd, uid, gid))
            # 第一次是新建目录 newdir（目录归属规范化），第二次是暂存文件
            if len(calls) >= 2:
                raise OSError(errno.EPERM, "chown denied")

        with mock.patch("os.fchown", side_effect=failing_fchown):
            with self.file_error("OWNERSHIP_NORMALIZATION_FAILED", "文件归属或权限设置失败"):
                self.service.finish_write(
                    FinishSandboxFileWriteRequest(
                        upload_id=begin.upload_id,
                        sha256=hashlib.sha256(b"new").hexdigest(),
                    )
                )
        self.assertGreaterEqual(len(calls), 2)
        self.assertFalse((root / "newdir").exists(), "本次新建的目录必须清理")
        self.assertEqual([], list(root.iterdir()))
        self.assertFalse((self.staging_root / begin.upload_id).exists())
        self.assertEqual({}, self.store.holders)
        self.assertIsNone(self.store.workspaces[wid]["state"].holder_task_id)
        self.assertEqual([wid], self.wake_calls)

    def test_finish_ownership_failure_keeps_existing_target_untouched(self) -> None:
        wid = self.new_workspace()
        root = self.ws_dir(wid)
        target = root / "a.txt"
        target.write_bytes(b"old")
        fields = self.fields(wid, path="/sandbox/workspace/a.txt")
        begin = self.service.begin_write(
            BeginSandboxFileWriteRequest(**fields, total_size=3)
        )
        self.service.write_chunk(
            WriteSandboxFileChunkRequest(
                upload_id=begin.upload_id, offset=0, data=base64.b64encode(b"new").decode()
            )
        )
        with mock.patch("os.fchown", side_effect=OSError(errno.EPERM, "chown denied")):
            with self.file_error("OWNERSHIP_NORMALIZATION_FAILED"):
                self.service.finish_write(
                    FinishSandboxFileWriteRequest(
                        upload_id=begin.upload_id,
                        sha256=hashlib.sha256(b"new").hexdigest(),
                    )
                )
        self.assertEqual(b"old", target.read_bytes())
        self.assertFalse((self.staging_root / begin.upload_id).exists())
        self.assertEqual({}, self.store.holders)
        self.assertEqual([wid], self.wake_calls)

    def test_finish_failure_cleans_created_dirs_for_target_type_and_totals(self) -> None:
        wid = self.new_workspace()
        root = self.ws_dir(wid)
        # 目标是符号链接：预检拒绝，不提交
        victim = self.base / "victim.txt"
        victim.write_text("victim", encoding="utf-8")
        os.symlink(victim, root / "link.txt")
        for target, code in (
            ("/sandbox/workspace/link.txt", "SYMLINK_FORBIDDEN"),
        ):
            begin = self.service.begin_write(
                BeginSandboxFileWriteRequest(
                    **self.fields(wid, path=target), total_size=1
                )
            )
            self.service.write_chunk(
                WriteSandboxFileChunkRequest(
                    upload_id=begin.upload_id, offset=0, data=base64.b64encode(b"x").decode()
                )
            )
            with self.file_error(code):
                self.service.finish_write(
                    FinishSandboxFileWriteRequest(
                        upload_id=begin.upload_id,
                        sha256=hashlib.sha256(b"x").hexdigest(),
                    )
                )
            self.assertEqual({}, self.store.holders)
            self.assertEqual([wid] * len(self.wake_calls), self.wake_calls)
        self.assertEqual("victim", victim.read_text(encoding="utf-8"))
        self.assertTrue((root / "link.txt").is_symlink())

        # 目标是目录 / 特殊文件
        (root / "adir").mkdir()
        os.mkfifo(root / "pipe")
        for target, code in (
            ("/sandbox/workspace/adir", "IS_DIRECTORY"),
            ("/sandbox/workspace/pipe", "NOT_A_FILE"),
        ):
            begin = self.service.begin_write(
                BeginSandboxFileWriteRequest(
                    **self.fields(wid, path=target), total_size=1
                )
            )
            self.service.write_chunk(
                WriteSandboxFileChunkRequest(
                    upload_id=begin.upload_id, offset=0, data=base64.b64encode(b"x").decode()
                )
            )
            with self.file_error(code):
                self.service.finish_write(
                    FinishSandboxFileWriteRequest(
                        upload_id=begin.upload_id,
                        sha256=hashlib.sha256(b"x").hexdigest(),
                    )
                )
            self.assertEqual({}, self.store.holders)

        # 在新建目录里写入后，Finish 复核发现总量/条目超限：清理新建目录、不提交
        service = self.make_service(upload_max_bytes=10)
        wid2 = self.new_workspace()
        root2 = self.ws_dir(wid2)
        begin = service.begin_write(
            BeginSandboxFileWriteRequest(
                **self.fields(wid2, path="/sandbox/workspace/newdir/a.txt"),
                total_size=6,
            )
        )
        service.write_chunk(
            WriteSandboxFileChunkRequest(
                upload_id=begin.upload_id,
                offset=0,
                data=base64.b64encode(b"123456").decode(),
            )
        )
        (root2 / "other.bin").write_bytes(b"z" * 5)  # 总量 11 > 10
        with self.file_error("WORKSPACE_TOO_LARGE", "工作区总大小超过"):
            service.finish_write(
                FinishSandboxFileWriteRequest(
                    upload_id=begin.upload_id,
                    sha256=hashlib.sha256(b"123456").hexdigest(),
                )
            )
        self.assertFalse((root2 / "newdir").exists())
        self.assertFalse((self.staging_root / begin.upload_id).exists())
        self.assertEqual({}, self.store.holders)

        # 条目上限在 Finish 复核：max_entries=2，Begin 时 1 个文件，Finish 前又出现 1 个
        service2 = self.make_service(archive_max_entries=lambda: 2)
        wid3 = self.new_workspace()
        root3 = self.ws_dir(wid3)
        (root3 / "one.txt").write_text("1", encoding="utf-8")
        begin = service2.begin_write(
            BeginSandboxFileWriteRequest(
                **self.fields(wid3, path="/sandbox/workspace/newdir/two.txt"),
                total_size=1,
            )
        )
        service2.write_chunk(
            WriteSandboxFileChunkRequest(
                upload_id=begin.upload_id, offset=0, data=base64.b64encode(b"2").decode()
            )
        )
        (root3 / "two_manual.txt").write_text("2", encoding="utf-8")
        with self.file_error("WORKSPACE_TOO_MANY_ENTRIES"):
            service2.finish_write(
                FinishSandboxFileWriteRequest(
                    upload_id=begin.upload_id,
                    sha256=hashlib.sha256(b"2").hexdigest(),
                )
            )
        self.assertFalse((root3 / "newdir").exists())
        self.assertEqual({}, self.store.holders)

    def test_write_chunk_validation_order_size_checksum_and_too_large(self) -> None:
        wid = self.new_workspace()
        base = self.fields(wid, path="/sandbox/workspace/a.bin")
        begin = self.service.begin_write(
            BeginSandboxFileWriteRequest(**base, total_size=5)
        )
        upload_id = begin.upload_id
        with self.file_error("CHUNK_OUT_OF_ORDER"):
            self.service.write_chunk(
                WriteSandboxFileChunkRequest(
                    upload_id=upload_id, offset=1, data=base64.b64encode(b"a").decode()
                )
            )
        with self.file_error("INVALID_ARGUMENT"):
            self.service.write_chunk(
                WriteSandboxFileChunkRequest(
                    upload_id=upload_id, offset=0, data=base64.b64encode(b"abcdef").decode()
                )
            )
        with self.file_error("INVALID_ARGUMENT"):
            self.service.write_chunk(
                WriteSandboxFileChunkRequest(
                    upload_id=upload_id, offset=0, data="not-base64!!"
                )
            )
        self.service.write_chunk(
            WriteSandboxFileChunkRequest(
                upload_id=upload_id, offset=0, data=base64.b64encode(b"abc").decode()
            )
        )
        # 累计大小不足
        with self.file_error("UPLOAD_SIZE_MISMATCH"):
            self.service.finish_write(
                FinishSandboxFileWriteRequest(upload_id=upload_id, sha256="")
            )
        self.service.write_chunk(
            WriteSandboxFileChunkRequest(
                upload_id=upload_id, offset=3, data=base64.b64encode(b"de").decode()
            )
        )
        # 摘要不符
        with self.file_error("CHECKSUM_MISMATCH"):
            self.service.finish_write(
                FinishSandboxFileWriteRequest(
                    upload_id=upload_id, sha256=hashlib.sha256(b"wrong").hexdigest()
                )
            )
        # 缺少摘要（既无 Finish 摘要也无 Begin 期望摘要）
        with self.file_error("INVALID_ARGUMENT", "缺少文件摘要"):
            self.service.finish_write(
                FinishSandboxFileWriteRequest(upload_id=upload_id, sha256="")
            )
        # 校验失败时暂存与槽保留，可继续 Finish 成功
        finish = self.service.finish_write(
            FinishSandboxFileWriteRequest(
                upload_id=upload_id, sha256=hashlib.sha256(b"abcde").hexdigest()
            )
        )
        self.assertEqual(5, finish.size_bytes)

        # expected_sha256 与 Finish 摘要都要与内容一致
        base2 = self.fields(wid, path="/sandbox/workspace/b.bin")
        begin2 = self.service.begin_write(
            BeginSandboxFileWriteRequest(
                **base2, total_size=3, expected_sha256=hashlib.sha256(b"other").hexdigest()
            )
        )
        self.service.write_chunk(
            WriteSandboxFileChunkRequest(
                upload_id=begin2.upload_id, offset=0, data=base64.b64encode(b"abc").decode()
            )
        )
        with self.file_error("CHECKSUM_MISMATCH"):
            self.service.finish_write(
                FinishSandboxFileWriteRequest(
                    upload_id=begin2.upload_id,
                    sha256=hashlib.sha256(b"abc").hexdigest(),
                )
            )
        self.service.abort_write(AbortSandboxFileWriteRequest(upload_id=begin2.upload_id))

        # 未知 upload_id / 非法 id
        for bad_id in (str(uuid.uuid4()), "not-a-uuid", ""):
            with self.file_error("UPLOAD_NOT_FOUND"):
                self.service.write_chunk(
                    WriteSandboxFileChunkRequest(upload_id=bad_id, offset=0, data="")
                )
            with self.file_error("UPLOAD_NOT_FOUND"):
                self.service.finish_write(
                    FinishSandboxFileWriteRequest(upload_id=bad_id, sha256="")
                )

    def test_begin_limits_and_chunk_too_large(self) -> None:
        service = self.make_service(chunk_bytes=8)
        wid = self.new_workspace()
        base = self.fields(wid, path="/sandbox/workspace/a.bin")
        with self.file_error("FILE_TOO_LARGE", "30 MiB"):
            service.begin_write(BeginSandboxFileWriteRequest(**base, total_size=DEFAULT_LIMIT + 1))
        with self.file_error("INVALID_ARGUMENT"):
            service.begin_write(BeginSandboxFileWriteRequest(**base, total_size=-1))
        begin = service.begin_write(
            BeginSandboxFileWriteRequest(**base, total_size=20)
        )
        with self.file_error("CHUNK_TOO_LARGE", "8 字节"):
            service.write_chunk(
                WriteSandboxFileChunkRequest(
                    upload_id=begin.upload_id, offset=0, data=base64.b64encode(b"123456789").decode()
                )
            )
        service.abort_write(AbortSandboxFileWriteRequest(upload_id=begin.upload_id))

    def test_zero_byte_file_and_utf8_split_across_chunks(self) -> None:
        wid = self.new_workspace()
        base = self.fields(wid, path="/sandbox/workspace/empty.txt")
        begin = self.service.begin_write(
            BeginSandboxFileWriteRequest(**base, total_size=0)
        )
        finish = self.service.finish_write(
            FinishSandboxFileWriteRequest(
                upload_id=begin.upload_id,
                sha256=hashlib.sha256(b"").hexdigest(),
            )
        )
        self.assertTrue(finish.created)
        self.assertEqual(0, finish.size_bytes)
        self.assertEqual(b"", (self.ws_dir(wid) / "empty.txt").read_bytes())

        # 分块切开 UTF-8 字符（「中文」按字节拆成 3 段）
        payload = "中文".encode("utf-8")
        base2 = self.fields(wid, path="/sandbox/workspace/utf8.txt")
        begin2 = self.service.begin_write(
            BeginSandboxFileWriteRequest(**base2, total_size=len(payload))
        )
        offset = 0
        for piece in (payload[:2], payload[2:4], payload[4:]):
            self.service.write_chunk(
                WriteSandboxFileChunkRequest(
                    upload_id=begin2.upload_id,
                    offset=offset,
                    data=base64.b64encode(piece).decode(),
                )
            )
            offset += len(piece)
        self.service.finish_write(
            FinishSandboxFileWriteRequest(
                upload_id=begin2.upload_id,
                sha256=hashlib.sha256(payload).hexdigest(),
            )
        )
        self.assertEqual(payload, (self.ws_dir(wid) / "utf8.txt").read_bytes())

    def test_write_chunk_renews_lease_and_expired_chunk_busy(self) -> None:
        wid = self.new_workspace()
        base = self.fields(wid, path="/sandbox/workspace/a.bin")
        begin = self.service.begin_write(
            BeginSandboxFileWriteRequest(**base, total_size=4)
        )
        holder_id = next(iter(self.store.holders))
        self.assertEqual(self.store.now + 120.0, self.store.holders[holder_id]["expires_at"])
        meta_path = self.staging_root / begin.upload_id / "meta.json"
        meta = json.loads(meta_path.read_text(encoding="utf-8"))
        self.assertEqual(self.store.now + 120.0, meta["expires_at"])
        self.store.now += 50.0
        self.service.write_chunk(
            WriteSandboxFileChunkRequest(
                upload_id=begin.upload_id, offset=0, data=base64.b64encode(b"ab").decode()
            )
        )
        self.assertEqual(self.store.now + 120.0, self.store.holders[holder_id]["expires_at"])
        self.assertEqual(self.store.now + 120.0, json.loads(meta_path.read_text())["expires_at"])
        # 租约过期后写块：续租失败 → 可重试 WORKSPACE_BUSY
        self.store.now += 121.0
        with self.file_error("WORKSPACE_BUSY", "工作区正在执行沙箱任务或另一个写操作，请稍后重试", retryable=True):
            self.service.write_chunk(
                WriteSandboxFileChunkRequest(
                    upload_id=begin.upload_id, offset=2, data=base64.b64encode(b"cd").decode()
                )
            )

    def test_abort_cleans_staging_releases_and_is_idempotent(self) -> None:
        wid = self.new_workspace()
        begin = self.service.begin_write(
            BeginSandboxFileWriteRequest(
                **self.fields(wid, path="/sandbox/workspace/a.txt"), total_size=1
            )
        )
        upload_dir = self.staging_root / begin.upload_id
        self.assertTrue(upload_dir.exists())
        self.service.abort_write(AbortSandboxFileWriteRequest(upload_id=begin.upload_id))
        self.assertFalse(upload_dir.exists())
        self.assertEqual({}, self.store.holders)
        self.assertIsNone(self.store.workspaces[wid]["state"].holder_task_id)
        self.assertEqual([wid], self.wake_calls)
        # 再次 Abort 同一 id / 不存在的 id：幂等成功
        self.service.abort_write(AbortSandboxFileWriteRequest(upload_id=begin.upload_id))
        self.service.abort_write(AbortSandboxFileWriteRequest(upload_id=str(uuid.uuid4())))
        self.service.abort_write(AbortSandboxFileWriteRequest(upload_id="bad"))
        self.assertEqual(1, len(self.wake_calls))

    def test_busy_and_restore_lock(self) -> None:
        wid = self.new_workspace()
        task_id = str(uuid.uuid4())
        self.store.holds_holder(wid, task_id)
        with self.file_error("WORKSPACE_BUSY", "请稍后重试", retryable=True):
            self.service.begin_write(
                BeginSandboxFileWriteRequest(
                    **self.fields(wid, path="/sandbox/workspace/a.txt"), total_size=1
                )
            )
        self.assertEqual({}, self.store.holders)

        wid2 = self.new_workspace()
        self.store.workspaces[wid2]["restore_in_progress"] = True
        self.store.workspaces[wid2]["restore_lock_expires_at"] = self.store.now + 60.0
        with self.file_error("WORKSPACE_BUSY", retryable=True):
            self.service.begin_write(
                BeginSandboxFileWriteRequest(
                    **self.fields(wid2, path="/sandbox/workspace/a.txt"), total_size=1
                )
            )
        # 恢复锁过期后可以准入
        self.store.workspaces[wid2]["restore_lock_expires_at"] = self.store.now - 1.0
        begin = self.service.begin_write(
            BeginSandboxFileWriteRequest(
                **self.fields(wid2, path="/sandbox/workspace/a.txt"), total_size=1
            )
        )
        self.assertFalse(self.store.workspaces[wid2]["restore_in_progress"])
        self.assertIsNone(self.store.workspaces[wid2]["restore_lock_expires_at"])
        # 同一工作区第二个写操作：BUSY
        with self.file_error("WORKSPACE_BUSY", retryable=True):
            self.service.begin_write(
                BeginSandboxFileWriteRequest(
                    **self.fields(wid2, path="/sandbox/workspace/b.txt"), total_size=1
                )
            )
        self.service.abort_write(AbortSandboxFileWriteRequest(upload_id=begin.upload_id))

    def test_finish_recheck_failures_delete_seal_expired_cleanup(self) -> None:
        # 封存 / 删除 / 已删除 / 租约过期 / 工作区消失后复核失败并清理暂存与槽
        cases = [
            ("sealed", WorkspaceStatus.SEALED, "WORKSPACE_DELETING", "sealed"),
            ("deleting", WorkspaceStatus.DELETING, "WORKSPACE_DELETING", "deleting"),
            ("deleted", WorkspaceStatus.DELETED, "WORKSPACE_DELETED", "deleted"),
        ]
        for label, status, code, status_word in cases:
            with self.subTest(label=label):
                wid = self.new_workspace()
                begin = self.service.begin_write(
                    BeginSandboxFileWriteRequest(
                        **self.fields(wid, path="/sandbox/workspace/a.txt"), total_size=1
                    )
                )
                self.service.write_chunk(
                    WriteSandboxFileChunkRequest(
                        upload_id=begin.upload_id, offset=0, data=base64.b64encode(b"x").decode()
                    )
                )
                self.store.set_status(wid, status)
                self.wake_calls.clear()
                with self.file_error(code, status_word):
                    self.service.finish_write(
                        FinishSandboxFileWriteRequest(
                            upload_id=begin.upload_id,
                            sha256=hashlib.sha256(b"x").hexdigest(),
                        )
                    )
                self.assertFalse((self.ws_dir(wid) / "a.txt").exists())
                self.assertFalse((self.staging_root / begin.upload_id).exists())
                self.assertEqual({}, self.store.holders)
                self.assertIsNone(self.store.workspaces[wid]["state"].holder_task_id)
                self.assertEqual([wid], self.wake_calls)

        # 租约过期：复核失败 WORKSPACE_BUSY 可重试
        wid = self.new_workspace()
        begin = self.service.begin_write(
            BeginSandboxFileWriteRequest(
                **self.fields(wid, path="/sandbox/workspace/a.txt"), total_size=1
            )
        )
        self.service.write_chunk(
            WriteSandboxFileChunkRequest(
                upload_id=begin.upload_id, offset=0, data=base64.b64encode(b"x").decode()
            )
        )
        self.store.now += 121.0
        self.wake_calls.clear()
        with self.file_error("WORKSPACE_BUSY", retryable=True):
            self.service.finish_write(
                FinishSandboxFileWriteRequest(
                    upload_id=begin.upload_id, sha256=hashlib.sha256(b"x").hexdigest()
                )
            )
        self.assertFalse((self.staging_root / begin.upload_id).exists())
        self.assertEqual({}, self.store.holders)
        self.assertIsNone(self.store.workspaces[wid]["state"].holder_task_id)
        self.assertEqual([wid], self.wake_calls)

        # 工作区记录消失
        wid = self.new_workspace()
        begin = self.service.begin_write(
            BeginSandboxFileWriteRequest(
                **self.fields(wid, path="/sandbox/workspace/a.txt"), total_size=1
            )
        )
        self.service.write_chunk(
            WriteSandboxFileChunkRequest(
                upload_id=begin.upload_id, offset=0, data=base64.b64encode(b"x").decode()
            )
        )
        self.store.workspaces.pop(wid)
        self.wake_calls.clear()
        with self.file_error("WORKSPACE_NOT_FOUND"):
            self.service.finish_write(
                FinishSandboxFileWriteRequest(
                    upload_id=begin.upload_id, sha256=hashlib.sha256(b"x").hexdigest()
                )
            )
        self.assertEqual({}, self.store.holders)
        self.assertEqual([wid], self.wake_calls)

    def test_seal_after_recheck_commit_window_allows_commit(self) -> None:
        # 建议 40 的窗口：封存若发生在复核提交之后、os.replace 之前，本次写会提交。
        wid = self.new_workspace()
        begin = self.service.begin_write(
            BeginSandboxFileWriteRequest(
                **self.fields(wid, path="/sandbox/workspace/a.txt"), total_size=1
            )
        )
        self.service.write_chunk(
            WriteSandboxFileChunkRequest(
                upload_id=begin.upload_id, offset=0, data=base64.b64encode(b"x").decode()
            )
        )
        real_replace = os.replace

        def seal_then_replace(src, dst, *args, **kwargs):
            if kwargs.get("dst_dir_fd") is not None:
                self.store.set_status(wid, WorkspaceStatus.SEALED)
            return real_replace(src, dst, *args, **kwargs)

        with mock.patch("app.file_ops.os.replace", side_effect=seal_then_replace):
            finish = self.service.finish_write(
                FinishSandboxFileWriteRequest(
                    upload_id=begin.upload_id, sha256=hashlib.sha256(b"x").hexdigest()
                )
            )
        self.assertTrue(finish.created)
        self.assertEqual(b"x", (self.ws_dir(wid) / "a.txt").read_bytes())
        # 第二个短事务仍释放槽与租约
        self.assertEqual({}, self.store.holders)
        self.assertIsNone(self.store.workspaces[wid]["state"].holder_task_id)
        self.assertEqual(WorkspaceStatus.SEALED, self.store.workspaces[wid]["state"].status)

    def test_workspace_total_and_entry_limits_cloud_parity(self) -> None:
        # 条目上限（小上限快速验证）：排除名单子树、符号链接、FIFO 不计入；点开头常规文件计入
        service = self.make_service(archive_max_entries=lambda: 3)
        wid = self.new_workspace()
        root = self.ws_dir(wid)
        (root / ".hidden").write_text("hidden", encoding="utf-8")
        (root / "a.txt").write_text("a", encoding="utf-8")
        os.symlink(root / "a.txt", root / "link")
        os.mkfifo(root / "pipe")
        (root / "node_modules" / "deep").mkdir(parents=True)
        for index in range(20):
            (root / "node_modules" / f"m{index}.js").write_text("m", encoding="utf-8")
            (root / "node_modules" / "deep" / f"d{index}.js").write_text("d", encoding="utf-8")
        (root / "tmp").mkdir()
        for index in range(10):
            (root / "tmp" / f"t{index}.tmp").write_text("t", encoding="utf-8")
        # 当前按云端口径计入 2 个（.hidden 与 a.txt）；新增 1 个到 3 个允许
        first = self.write_content(wid, "/sandbox/workspace/new1.txt", b"1", service=service)
        self.assertTrue(first.created)
        # 再新增 → 4 > 3 拒绝
        with self.file_error("WORKSPACE_TOO_MANY_ENTRIES", "超过 3 条上限"):
            service.begin_write(
                BeginSandboxFileWriteRequest(
                    **self.fields(wid, path="/sandbox/workspace/new2.txt"), total_size=1
                )
            )
        # 覆盖已有常规文件不增加条目：成功
        overwrite = self.write_content(wid, "/sandbox/workspace/a.txt", b"edited", service=service)
        self.assertFalse(overwrite.created)
        self.assertEqual(b"edited", (root / "a.txt").read_bytes())

        # 默认 10000 条上限：已有 10000 个常规文件再新增 → 拒绝；覆盖已有常规文件成功
        service_default = self.make_service()
        wid_big = self.new_workspace()
        root_big = self.ws_dir(wid_big)
        for index in range(10000):
            fd = os.open(str(root_big / f"f{index:05d}.txt"), os.O_WRONLY | os.O_CREAT, 0o644)
            os.close(fd)
        with self.file_error("WORKSPACE_TOO_MANY_ENTRIES", "超过 10000 条上限"):
            service_default.begin_write(
                BeginSandboxFileWriteRequest(
                    **self.fields(wid_big, path="/sandbox/workspace/new.txt"),
                    total_size=0,
                )
            )
        allowed = service_default.begin_write(
            BeginSandboxFileWriteRequest(
                **self.fields(wid_big, path="/sandbox/workspace/f00000.txt"),
                total_size=0,
            )
        )
        service_default.abort_write(AbortSandboxFileWriteRequest(upload_id=allowed.upload_id))

    def test_single_file_and_workspace_total_30mib_boundaries(self) -> None:
        wid = self.new_workspace()
        root = self.ws_dir(wid)
        payload = b"a" * DEFAULT_LIMIT
        finish = self.write_content(wid, "/sandbox/workspace/exact30.bin", payload)
        self.assertEqual(DEFAULT_LIMIT, finish.size_bytes)
        self.assertEqual(DEFAULT_LIMIT, (root / "exact30.bin").stat().st_size)
        with self.file_error("FILE_TOO_LARGE", "文件大小超过 30 MiB 上限"):
            self.service.begin_write(
                BeginSandboxFileWriteRequest(
                    **self.fields(wid, path="/sandbox/workspace/too_big.bin"),
                    total_size=DEFAULT_LIMIT + 1,
                )
            )

        # 工作区总量：已有 20 MiB 再写 11 MiB 拒绝；写 10 MiB 恰好 30 MiB 允许
        wid2 = self.new_workspace()
        root2 = self.ws_dir(wid2)
        (root2 / "existing.bin").write_bytes(b"\0" * (20 * 1024 * 1024))
        with self.file_error("WORKSPACE_TOO_LARGE", "工作区总大小超过 30 MiB 上限"):
            self.service.begin_write(
                BeginSandboxFileWriteRequest(
                    **self.fields(wid2, path="/sandbox/workspace/eleven.bin"),
                    total_size=11 * 1024 * 1024,
                )
            )
        exactly = self.service.begin_write(
            BeginSandboxFileWriteRequest(
                **self.fields(wid2, path="/sandbox/workspace/ten.bin"),
                total_size=10 * 1024 * 1024,
            )
        )
        self.service.abort_write(AbortSandboxFileWriteRequest(upload_id=exactly.upload_id))
        # 覆盖已有 20 MiB 文件为 11 MiB：净增量为负，总量不超
        overwrite = self.service.begin_write(
            BeginSandboxFileWriteRequest(
                **self.fields(wid2, path="/sandbox/workspace/existing.bin"),
                total_size=11 * 1024 * 1024,
            )
        )
        self.service.abort_write(AbortSandboxFileWriteRequest(upload_id=overwrite.upload_id))


# ----------------------------------------------------------------------
# 文本替换（Replace）
# ----------------------------------------------------------------------
class ReplaceFlowTest(FileOpsTestBase):
    def test_replace_counts_crlf_and_validation(self) -> None:
        wid = self.new_workspace()
        root = self.ws_dir(wid)
        (root / "a.txt").write_text("hello world hello", encoding="utf-8")
        base = self.fields(wid, path="/sandbox/workspace/a.txt")
        with self.file_error("INVALID_ARGUMENT", "待替换的旧文本不能为空"):
            self.service.replace_text(
                ReplaceSandboxFileTextRequest(**base, old_text="", new_text="x")
            )
        with self.file_error("INVALID_ARGUMENT", "待替换文本总长度超过 1 MiB 上限"):
            self.service.replace_text(
                ReplaceSandboxFileTextRequest(
                    **base, old_text="a" * 600000, new_text="b" * 600000
                )
            )
        with self.file_error("INVALID_ARGUMENT", "期望替换次数必须大于等于 1"):
            self.service.replace_text(
                ReplaceSandboxFileTextRequest(
                    **base, old_text="hello", new_text="hi", expected_replacements=0
                )
            )
        with self.file_error("EDIT_TARGET_NOT_FOUND"):
            self.service.replace_text(
                ReplaceSandboxFileTextRequest(**base, old_text="absent", new_text="x")
            )
        with self.file_error("EDIT_TARGET_NOT_UNIQUE", "出现 2 次"):
            self.service.replace_text(
                ReplaceSandboxFileTextRequest(
                    **base, old_text="hello", new_text="hi", expected_replacements=1
                )
            )
        self.wake_calls.clear()
        result = self.service.replace_text(
            ReplaceSandboxFileTextRequest(
                **base, old_text="hello", new_text="hi", expected_replacements=2
            )
        )
        self.assertEqual(2, result.replacements)
        self.assertEqual(len(b"hi world hi"), result.size_bytes)
        self.assertEqual("hi world hi", (root / "a.txt").read_text(encoding="utf-8"))
        self.assertEqual({}, self.store.holders)
        self.assertIsNone(self.store.workspaces[wid]["state"].holder_task_id)
        self.assertEqual([wid], self.wake_calls)
        # 删除文本：new_text 为空串
        deleted = self.service.replace_text(
            ReplaceSandboxFileTextRequest(**base, old_text=" world", new_text="")
        )
        self.assertEqual(1, deleted.replacements)
        self.assertEqual("hi hi", (root / "a.txt").read_text(encoding="utf-8"))

        # 不重叠计数：aaaa 中 aa 出现 2 次
        (root / "aaaa.txt").write_text("aaaa", encoding="utf-8")
        aa_base = self.fields(wid, path="/sandbox/workspace/aaaa.txt")
        with self.file_error("EDIT_TARGET_NOT_UNIQUE", "出现 2 次"):
            self.service.replace_text(
                ReplaceSandboxFileTextRequest(**aa_base, old_text="aa", new_text="b")
            )
        replaced = self.service.replace_text(
            ReplaceSandboxFileTextRequest(
                **aa_base, old_text="aa", new_text="b", expected_replacements=2
            )
        )
        self.assertEqual(2, replaced.replacements)
        self.assertEqual("bb", (root / "aaaa.txt").read_text(encoding="utf-8"))

        # CRLF 不归一化：old_text 必须包含 \r 才匹配
        (root / "crlf.txt").write_bytes(b"a\r\nb\r\n")
        crlf_base = self.fields(wid, path="/sandbox/workspace/crlf.txt")
        with self.file_error("EDIT_TARGET_NOT_FOUND"):
            self.service.replace_text(
                ReplaceSandboxFileTextRequest(**crlf_base, old_text="a\nb", new_text="x")
            )
        ok = self.service.replace_text(
            ReplaceSandboxFileTextRequest(
                **crlf_base, old_text="a\r\nb", new_text="x\r\ny"
            )
        )
        self.assertEqual(1, ok.replacements)
        self.assertEqual(b"x\r\ny\r\n", (root / "crlf.txt").read_bytes())

    def test_replace_target_and_size_errors(self) -> None:
        wid = self.new_workspace()
        root = self.ws_dir(wid)
        missing_base = self.fields(wid, path="/sandbox/workspace/nope.txt")
        with self.file_error("FILE_NOT_FOUND"):
            self.service.replace_text(
                ReplaceSandboxFileTextRequest(**missing_base, old_text="a", new_text="b")
            )
        (root / "dir").mkdir()
        with self.file_error("IS_DIRECTORY"):
            self.service.replace_text(
                ReplaceSandboxFileTextRequest(
                    **self.fields(wid, path="/sandbox/workspace/dir"), old_text="a", new_text="b"
                )
            )
        victim = self.base / "victim.txt"
        victim.write_text("a", encoding="utf-8")
        os.symlink(victim, root / "link.txt")
        with self.file_error("SYMLINK_FORBIDDEN"):
            self.service.replace_text(
                ReplaceSandboxFileTextRequest(
                    **self.fields(wid, path="/sandbox/workspace/link.txt"),
                    old_text="a",
                    new_text="b",
                )
            )
        os.mkfifo(root / "pipe")
        with self.file_error("NOT_A_FILE"):
            self.service.replace_text(
                ReplaceSandboxFileTextRequest(
                    **self.fields(wid, path="/sandbox/workspace/pipe"), old_text="a", new_text="b"
                )
            )
        (root / "bin.dat").write_bytes(b"a\x00b")
        with self.file_error("BINARY_FILE"):
            self.service.replace_text(
                ReplaceSandboxFileTextRequest(
                    **self.fields(wid, path="/sandbox/workspace/bin.dat"),
                    old_text="a",
                    new_text="b",
                )
            )
        (root / "bad.bin").write_bytes(b"\xffa")
        with self.file_error("BINARY_FILE"):
            self.service.replace_text(
                ReplaceSandboxFileTextRequest(
                    **self.fields(wid, path="/sandbox/workspace/bad.bin"),
                    old_text="a",
                    new_text="b",
                )
            )
        # 单文件与工作区总量上限
        service = self.make_service(upload_max_bytes=100)
        wid2 = self.new_workspace()
        root2 = self.ws_dir(wid2)
        (root2 / "small.txt").write_text("AAAA", encoding="utf-8")
        base2 = self.fields(wid2, path="/sandbox/workspace/small.txt")
        with self.file_error("FILE_TOO_LARGE"):
            service.replace_text(
                ReplaceSandboxFileTextRequest(
                    **base2, old_text="AAAA", new_text="B" * 101
                )
            )
        (root2 / "other.bin").write_bytes(b"o" * 90)
        with self.file_error("WORKSPACE_TOO_LARGE"):
            service.replace_text(
                ReplaceSandboxFileTextRequest(
                    **base2, old_text="AAAA", new_text="B" * 20
                )
            )
        self.assertEqual("AAAA", (root2 / "small.txt").read_text(encoding="utf-8"))

    def test_replace_target_swapped_to_symlink_before_commit_is_prechecked(self) -> None:
        import app.file_ops as file_ops_module

        wid = self.new_workspace()
        root = self.ws_dir(wid)
        target = root / "a.txt"
        target.write_text("hello", encoding="utf-8")
        victim = self.base / "victim.txt"
        victim.write_text("VICTIM", encoding="utf-8")
        real_scan = file_ops_module._scan_workspace_stats

        def scan_and_swap(root_fd):
            target.unlink()
            os.symlink(victim, target)
            return real_scan(root_fd)

        base = self.fields(wid, path="/sandbox/workspace/a.txt")
        with mock.patch.object(
            file_ops_module, "_scan_workspace_stats", side_effect=scan_and_swap
        ):
            with self.file_error("SYMLINK_FORBIDDEN"):
                self.service.replace_text(
                    ReplaceSandboxFileTextRequest(**base, old_text="hello", new_text="bye")
                )
        self.assertEqual("VICTIM", victim.read_text(encoding="utf-8"))
        self.assertTrue(target.is_symlink())
        self.assertEqual({}, self.store.holders)
        self.assertEqual([wid], self.wake_calls)
        self.assertEqual([], list(self.staging_root.iterdir()))

    def test_replace_atomic_failure_release_failure_and_recheck_failure(self) -> None:
        wid = self.new_workspace()
        root = self.ws_dir(wid)
        target = root / "a.txt"
        target.write_text("hello", encoding="utf-8")
        base = self.fields(wid, path="/sandbox/workspace/a.txt")
        real_replace = os.replace

        def failing_replace(src, dst, *args, **kwargs):
            if kwargs.get("dst_dir_fd") is not None:
                raise OSError(errno.EIO, "replace failed")
            return real_replace(src, dst, *args, **kwargs)

        with mock.patch("app.file_ops.os.replace", side_effect=failing_replace):
            with self.file_error("FINISH_REPLACE_FAILED", "写入目标文件失败"):
                self.service.replace_text(
                    ReplaceSandboxFileTextRequest(**base, old_text="hello", new_text="bye")
                )
        self.assertEqual("hello", target.read_text(encoding="utf-8"))
        self.assertEqual({}, self.store.holders)
        self.assertIsNone(self.store.workspaces[wid]["state"].holder_task_id)
        self.assertEqual([wid], self.wake_calls)
        self.assertEqual([], list(self.staging_root.iterdir()))

        # 成功路径释放短事务失败：FINISH_RELEASE_FAILED，不重试释放、不唤醒
        self.store.release_error = RuntimeError("release failed")
        self.wake_calls.clear()
        with self.file_error(
            "FINISH_RELEASE_FAILED", "替换已生效，但释放工作区占用失败，请稍后核对文件内容"
        ):
            self.service.replace_text(
                ReplaceSandboxFileTextRequest(**base, old_text="hello", new_text="bye")
            )
        self.assertEqual("bye", target.read_text(encoding="utf-8"))
        self.assertEqual([], self.wake_calls)
        self.assertEqual([], list(self.staging_root.iterdir()))
        # 释放失败后槽与租约未被强改，交给过期清理
        self.assertEqual(1, len(self.store.holders))
        self.store.release_error = None
        # 清理本次释放失败留下的槽与租约（后续用例需要干净的替身状态）
        self.store.holders.clear()
        self.store.workspaces[wid]["state"].holder_task_id = None

        # 复核失败（封存发生在准入之后）：立即释放槽与租约并唤醒
        wid2 = self.new_workspace()
        (self.ws_dir(wid2) / "a.txt").write_text("hello", encoding="utf-8")
        self.store.after_begin = lambda ws_id, holder: self.store.set_status(
            ws_id, WorkspaceStatus.SEALED
        )
        self.wake_calls.clear()
        try:
            with self.file_error("WORKSPACE_DELETING", "sealed"):
                self.service.replace_text(
                    ReplaceSandboxFileTextRequest(
                        **self.fields(wid2, path="/sandbox/workspace/a.txt"),
                        old_text="hello",
                        new_text="bye",
                    )
                )
        finally:
            self.store.after_begin = None
        self.assertEqual("hello", (self.ws_dir(wid2) / "a.txt").read_text(encoding="utf-8"))
        self.assertEqual({}, self.store.holders)
        self.assertIsNone(self.store.workspaces[wid2]["state"].holder_task_id)
        self.assertEqual([wid2], self.wake_calls)

        # 中途失败（归属权限设置失败）：立即释放槽与租约并唤醒，目标不变
        wid3 = self.new_workspace()
        (self.ws_dir(wid3) / "a.txt").write_text("hello", encoding="utf-8")
        self.wake_calls.clear()
        real_fchown = os.fchown

        def fail_fchown_for_files_only(fd, uid, gid):
            # 工作区目录本身的归属规范化照常放行，只让普通文件（替换暂存文件）失败。
            if stat.S_ISDIR(os.fstat(fd).st_mode):
                return real_fchown(fd, uid, gid)
            raise OSError(errno.EPERM, "denied")

        with mock.patch("os.fchown", side_effect=fail_fchown_for_files_only):
            with self.file_error("OWNERSHIP_NORMALIZATION_FAILED"):
                self.service.replace_text(
                    ReplaceSandboxFileTextRequest(
                        **self.fields(wid3, path="/sandbox/workspace/a.txt"),
                        old_text="hello",
                        new_text="bye",
                    )
                )
        self.assertEqual("hello", (self.ws_dir(wid3) / "a.txt").read_text(encoding="utf-8"))
        self.assertEqual({}, self.store.holders)
        self.assertIsNone(self.store.workspaces[wid3]["state"].holder_task_id)
        self.assertEqual([wid3], self.wake_calls)

    def test_replace_busy_when_slot_taken(self) -> None:
        wid = self.new_workspace()
        (self.ws_dir(wid) / "a.txt").write_text("hello", encoding="utf-8")
        self.store.holds_holder(wid, str(uuid.uuid4()))
        with self.file_error("WORKSPACE_BUSY", retryable=True):
            self.service.replace_text(
                ReplaceSandboxFileTextRequest(
                    **self.fields(wid, path="/sandbox/workspace/a.txt"),
                    old_text="hello",
                    new_text="bye",
                )
            )
        self.assertEqual({}, self.store.holders)


# ----------------------------------------------------------------------
# 删除（Delete）
# ----------------------------------------------------------------------
class DeleteFlowTest(FileOpsTestBase):
    def test_delete_regular_missing_dir_symlink_fifo_and_root(self) -> None:
        wid = self.new_workspace()
        root = self.ws_dir(wid)
        (root / "a.txt").write_text("a", encoding="utf-8")
        base = self.fields(wid, path="/sandbox/workspace/a.txt")
        result = self.service.delete_file(DeleteSandboxFileRequest(**base))
        self.assertTrue(result.deleted)
        self.assertEqual("/sandbox/workspace/a.txt", result.path)
        self.assertFalse((root / "a.txt").exists())
        self.assertEqual({}, self.store.holders)
        self.assertIsNone(self.store.workspaces[wid]["state"].holder_task_id)
        self.assertEqual([wid], self.wake_calls)

        # 不存在（含父目录不存在）幂等成功 deleted=false
        missing = self.service.delete_file(
            DeleteSandboxFileRequest(**self.fields(wid, path="/sandbox/workspace/nope.txt"))
        )
        self.assertFalse(missing.deleted)
        missing_parent = self.service.delete_file(
            DeleteSandboxFileRequest(
                **self.fields(wid, path="/sandbox/workspace/no_dir/nope.txt")
            )
        )
        self.assertFalse(missing_parent.deleted)

        # 目录
        (root / "dir").mkdir()
        with self.file_error("IS_DIRECTORY"):
            self.service.delete_file(
                DeleteSandboxFileRequest(**self.fields(wid, path="/sandbox/workspace/dir"))
            )
        self.assertTrue((root / "dir").is_dir())
        # 符号链接：拒绝且不删除链接本身
        victim = self.base / "victim.txt"
        victim.write_text("v", encoding="utf-8")
        os.symlink(victim, root / "link")
        with self.file_error("SYMLINK_FORBIDDEN"):
            self.service.delete_file(
                DeleteSandboxFileRequest(**self.fields(wid, path="/sandbox/workspace/link"))
            )
        self.assertTrue((root / "link").is_symlink())
        self.assertTrue(victim.exists())
        # FIFO
        os.mkfifo(root / "pipe")
        with self.file_error("NOT_A_FILE"):
            self.service.delete_file(
                DeleteSandboxFileRequest(**self.fields(wid, path="/sandbox/workspace/pipe"))
            )
        self.assertTrue((root / "pipe").exists())
        # 工作区根（含末尾斜杠 / 相对 "."）
        for path in ("/sandbox/workspace", "/sandbox/workspace/", "."):
            before = len(self.store.begin_calls)
            with self.file_error("INVALID_ARGUMENT", "不允许删除工作区根"):
                self.service.delete_file(
                    DeleteSandboxFileRequest(**self.fields(wid, path=path))
                )
            self.assertEqual(before, len(self.store.begin_calls))
        # 只读根
        with self.file_error("READ_ONLY_ROOT", "只读目录不允许写入、修改或删除"):
            self.service.delete_file(
                DeleteSandboxFileRequest(
                    run_id="run-1",
                    workspace_id=wid,
                    path="/sandbox/skills/guide.md",
                )
            )

    def test_delete_release_failure_and_recheck_failure(self) -> None:
        wid = self.new_workspace()
        root = self.ws_dir(wid)
        (root / "a.txt").write_text("a", encoding="utf-8")
        base = self.fields(wid, path="/sandbox/workspace/a.txt")
        self.store.release_error = RuntimeError("release failed")
        self.wake_calls.clear()
        with self.file_error(
            "FINISH_RELEASE_FAILED", "文件已删除，但释放工作区占用失败，请稍后重试"
        ):
            self.service.delete_file(DeleteSandboxFileRequest(**base))
        self.assertFalse((root / "a.txt").exists())
        self.assertEqual([], self.wake_calls)
        self.assertEqual(1, len(self.store.holders))
        self.store.release_error = None
        # 清理上一轮残留的槽，继续用例
        self.store.holders.clear()
        self.store.workspaces[wid]["state"].holder_task_id = None

        (root / "b.txt").write_text("b", encoding="utf-8")
        self.store.after_begin = lambda ws_id, holder: self.store.set_status(
            ws_id, WorkspaceStatus.DELETING
        )
        self.wake_calls.clear()
        try:
            with self.file_error("WORKSPACE_DELETING", "deleting"):
                self.service.delete_file(
                    DeleteSandboxFileRequest(
                        **self.fields(wid, path="/sandbox/workspace/b.txt")
                    )
                )
        finally:
            self.store.after_begin = None
        self.assertTrue((root / "b.txt").exists())
        self.assertEqual({}, self.store.holders)
        self.assertIsNone(self.store.workspaces[wid]["state"].holder_task_id)
        self.assertEqual([wid], self.wake_calls)


# ----------------------------------------------------------------------
# 工作区归属、代际与状态错误码
# ----------------------------------------------------------------------
class WorkspaceAccessTest(FileOpsTestBase):
    def test_workspace_lookup_ownership_generation_and_status(self) -> None:
        wid = self.new_workspace(run_id="run-a", generation="3")
        base = self.fields(wid, run_id="run-a", generation="3", path="/sandbox/workspace")
        self.service.list_files(ListSandboxFilesRequest(**base))

        # 工作区不存在
        with self.file_error("WORKSPACE_NOT_FOUND"):
            self.service.list_files(
                ListSandboxFilesRequest(
                    **self.fields(str(uuid.uuid4()), path="/sandbox/workspace")
                )
            )
        with self.file_error("INVALID_ARGUMENT", "缺少 workspace_id"):
            self.service.list_files(ListSandboxFilesRequest(path="/sandbox/workspace"))
        with self.file_error("INVALID_ARGUMENT", "缺少 run_id"):
            self.service.list_files(
                ListSandboxFilesRequest(
                    workspace_id=wid, path="/sandbox/workspace"
                )
            )
        with self.file_error("WORKSPACE_OWNERSHIP_MISMATCH"):
            self.service.list_files(
                ListSandboxFilesRequest(
                    **self.fields(wid, run_id="run-b", generation="3", path="/sandbox/workspace")
                )
            )
        with self.assertRaises(FileOpError) as caught:
            self.service.list_files(
                ListSandboxFilesRequest(
                    **self.fields(wid, run_id="run-a", generation="99", path="/sandbox/workspace")
                )
            )
        self.assertEqual("WORKSPACE_IDENTITY_CONFLICT", caught.exception.code)
        self.assertIn("3", caught.exception.message)
        self.assertIn("99", caught.exception.message)
        # 不给代际时跳过代际校验
        no_generation = self.fields(wid, run_id="run-a", path="/sandbox/workspace")
        no_generation["workspace_generation"] = ""
        self.service.list_files(ListSandboxFilesRequest(**no_generation))

        # 各状态错误码（含 SEALED 映射 WORKSPACE_DELETING）
        for status, code, word in (
            (WorkspaceStatus.DIRTY, "WORKSPACE_DIRTY", "dirty"),
            (WorkspaceStatus.DELETING, "WORKSPACE_DELETING", "deleting"),
            (WorkspaceStatus.DELETED, "WORKSPACE_DELETED", "deleted"),
            (WorkspaceStatus.SEALED, "WORKSPACE_DELETING", "sealed"),
        ):
            self.store.set_status(wid, status)
            with self.file_error(code, word):
                self.service.list_files(
                    ListSandboxFilesRequest(
                        **self.fields(wid, run_id="run-a", generation="3", path="/sandbox/workspace")
                    )
                )
            for request_factory in (
                lambda: self.service.read_file_chunk(
                    ReadSandboxFileChunkRequest(
                        **self.fields(
                            wid, run_id="run-a", generation="3", path="/sandbox/workspace/a.txt"
                        )
                    )
                ),
                lambda: self.service.search_files(
                    SearchSandboxFilesRequest(
                        **self.fields(
                            wid, run_id="run-a", generation="3", path="/sandbox/workspace"
                        ),
                        pattern="x",
                    )
                ),
                lambda: self.service.begin_write(
                    BeginSandboxFileWriteRequest(
                        **self.fields(
                            wid, run_id="run-a", generation="3", path="/sandbox/workspace/a.txt"
                        ),
                        total_size=1,
                    )
                ),
                lambda: self.service.replace_text(
                    ReplaceSandboxFileTextRequest(
                        **self.fields(
                            wid, run_id="run-a", generation="3", path="/sandbox/workspace/a.txt"
                        ),
                        old_text="a",
                        new_text="b",
                    )
                ),
                lambda: self.service.delete_file(
                    DeleteSandboxFileRequest(
                        **self.fields(
                            wid, run_id="run-a", generation="3", path="/sandbox/workspace/a.txt"
                        )
                    )
                ),
            ):
                with self.file_error(code, word):
                    request_factory()
        # 只读根不校验工作区状态
        (self.skills_root / "x.md").write_text("x", encoding="utf-8")
        reply = self.service.read_file_chunk(
            ReadSandboxFileChunkRequest(
                path="/sandbox/skills/x.md",
                run_id="run-a",
                workspace_id=wid,
                workspace_generation="wrong",
            )
        )
        self.assertEqual("x", reply.text)

    def test_first_write_materializes_missing_workspace_directory_with_owner_and_mode(self) -> None:
        # 新运行的工作区记录先建立、宿主机目录尚未由 executePython 创建时，
        # 文件工具首次写必须补建目录并按任务用户归属（10000:10001）与 0755 规范化。
        wid = self.new_workspace(with_dir=False)
        self.assertFalse(self.ws_dir(wid).exists())
        with mock.patch("os.fchown") as fchown_mock:
            self.write_content(wid, "/sandbox/workspace/first.txt", b"hello from tool\n")
        workspace_dir = self.ws_dir(wid)
        self.assertTrue(workspace_dir.is_dir())
        self.assertEqual(0o755, stat.S_IMODE(workspace_dir.stat().st_mode))
        target = workspace_dir / "first.txt"
        self.assertEqual(b"hello from tool\n", target.read_bytes())
        self.assertEqual(0o644, stat.S_IMODE(target.stat().st_mode))
        chown_targets = [call.args[1:] for call in fchown_mock.call_args_list]
        self.assertIn((CHILD_UID, CHILD_GID), chown_targets)

    def test_existing_workspace_directory_with_wrong_owner_or_mode_is_normalized(self) -> None:
        # 目录已存在但归属或权限不符合要求（如 Docker 以 root 自动创建）：仍要规范化。
        wid = self.new_workspace(with_dir=False)
        ws_dir = self.ws_dir(wid)
        ws_dir.mkdir(parents=True, exist_ok=True)
        os.chmod(ws_dir, 0o700)
        with mock.patch("os.fchown") as fchown_mock:
            listing = self.service.list_files(
                ListSandboxFilesRequest(**self.fields(wid, path="/sandbox/workspace"))
            )
        self.assertEqual([], listing.entries)
        self.assertEqual(0o755, stat.S_IMODE(ws_dir.stat().st_mode))
        chown_targets = [call.args[1:] for call in fchown_mock.call_args_list]
        self.assertIn((CHILD_UID, CHILD_GID), chown_targets)

    def test_read_only_operations_on_missing_workspace_directory_materialize_empty_dir(self) -> None:
        wid = self.new_workspace(with_dir=False)
        listing = self.service.list_files(
            ListSandboxFilesRequest(**self.fields(wid, path="/sandbox/workspace"))
        )
        self.assertEqual([], listing.entries)
        self.assertTrue(self.ws_dir(wid).is_dir())
        search = self.service.search_files(
            SearchSandboxFilesRequest(
                **self.fields(wid, path="/sandbox/workspace"), pattern="x"
            )
        )
        self.assertEqual(0, len(search.matches))
        with self.file_error("FILE_NOT_FOUND", "文件或目录不存在"):
            self.service.read_file_chunk(
                ReadSandboxFileChunkRequest(
                    **self.fields(wid, path="/sandbox/workspace/nope.txt")
                )
            )

    def test_workspace_directory_ownership_failure_fails_closed(self) -> None:
        wid = self.new_workspace(with_dir=False)
        with mock.patch("os.fchown", side_effect=OSError(errno.EPERM, "operation not permitted")):
            with self.file_error("OWNERSHIP_NORMALIZATION_FAILED", "文件归属或权限设置失败"):
                self.write_content(wid, "/sandbox/workspace/x.txt", b"x")
        self.assertFalse((self.ws_dir(wid) / "x.txt").exists())
        self.assertFalse(self.ws_dir(wid).exists())
        self.assertEqual({}, self.store.holders)


# ----------------------------------------------------------------------
# 暂存过期清理与启动清理
# ----------------------------------------------------------------------
class CleanupTest(FileOpsTestBase):
    def test_expire_lease_releases_slot_deletes_staging_and_wakes(self) -> None:
        wid = self.new_workspace()
        begin = self.service.begin_write(
            BeginSandboxFileWriteRequest(
                **self.fields(wid, path="/sandbox/workspace/a.txt"), total_size=1
            )
        )
        upload_dir = self.staging_root / begin.upload_id
        self.store.now += 121.0
        self.wake_calls.clear()
        report = self.service.cleanup_expired_staging()
        self.assertEqual(1, report["expired_holders"])
        self.assertEqual(1, report["removed_uploads"])
        self.assertFalse(upload_dir.exists())
        self.assertEqual({}, self.store.holders)
        self.assertIsNone(self.store.workspaces[wid]["state"].holder_task_id)
        self.assertEqual([wid], self.wake_calls)

    def test_expire_only_clears_slot_for_active_or_dirty(self) -> None:
        for status in (WorkspaceStatus.ACTIVE, WorkspaceStatus.DIRTY):
            with self.subTest(status=status):
                wid = self.new_workspace(status=status)
                holder_id = str(uuid.uuid4())
                self.store.add_lease(wid, holder_id, expires_at=self.store.now - 1.0)
                self.wake_calls.clear()
                report = self.service.cleanup_expired_staging()
                self.assertEqual(1, report["expired_holders"])
                self.assertIsNone(self.store.workspaces[wid]["state"].holder_task_id)
                self.assertNotIn(holder_id, self.store.holders)
                self.assertEqual([wid], self.wake_calls)

        for status in (WorkspaceStatus.SEALED, WorkspaceStatus.DELETED, WorkspaceStatus.DELETING):
            with self.subTest(status=status):
                wid = self.new_workspace(status=status)
                holder_id = str(uuid.uuid4())
                self.store.add_lease(wid, holder_id, expires_at=self.store.now - 1.0)
                self.wake_calls.clear()
                report = self.service.cleanup_expired_staging()
                self.assertEqual(1, report["expired_holders"])
                # 不看 status 的槽不在这里清空（UPDATE 只改 ACTIVE/DIRTY 行）
                self.assertEqual(holder_id, self.store.workspaces[wid]["state"].holder_task_id)
                self.assertNotIn(holder_id, self.store.holders)
                self.assertEqual([wid], self.wake_calls)

    def test_expire_boundary_is_expires_at_less_or_equal_now(self) -> None:
        wid = self.new_workspace()
        holder_id = str(uuid.uuid4())
        self.store.add_lease(wid, holder_id, expires_at=self.store.now)  # 恰好等于 now()
        report = self.service.cleanup_expired_staging()
        self.assertEqual(1, report["expired_holders"])
        self.assertIsNone(self.store.workspaces[wid]["state"].holder_task_id)
        # 未到期的租约不清理
        wid2 = self.new_workspace()
        holder_id2 = str(uuid.uuid4())
        self.store.add_lease(wid2, holder_id2, expires_at=self.store.now + 0.001)
        report2 = self.service.cleanup_expired_staging()
        self.assertEqual(0, report2["expired_holders"])
        self.assertEqual(holder_id2, self.store.workspaces[wid2]["state"].holder_task_id)

    def test_expire_batch_limit_and_crash_holder_cleanup(self) -> None:
        workspaces = []
        for _ in range(2):
            wid = self.new_workspace()
            self.store.add_lease(
                wid, str(uuid.uuid4()), expires_at=self.store.now - 5.0
            )
            workspaces.append(wid)
        first = self.service.cleanup_expired_staging(batch=1)
        self.assertEqual(1, first["expired_holders"])
        self.assertEqual(1, len(self.store.holders))
        second = self.service.cleanup_expired_staging(batch=1)
        self.assertEqual(1, second["expired_holders"])
        self.assertEqual({}, self.store.holders)
        # 崩溃后残留的槽（租约过期）由清理收口
        for wid in workspaces:
            self.assertIsNone(self.store.workspaces[wid]["state"].holder_task_id)

    def test_orphan_staging_by_mtime_and_meta_expiry(self) -> None:
        self.staging_root.mkdir(parents=True, exist_ok=True)
        self.store.now = time.time()
        now_wall = self.store.now

        # 无元数据、mtime 超过 24 小时：回收
        old_orphan = self.staging_root / "orphan-old"
        old_orphan.mkdir()
        (old_orphan / "data").write_bytes(b"x")
        old_mtime = now_wall - 25 * 3600
        os.utime(old_orphan, (old_mtime, old_mtime))
        # 无元数据、mtime 新：保留
        new_orphan = self.staging_root / "orphan-new"
        new_orphan.mkdir()
        (new_orphan / "data").write_bytes(b"x")
        # 损坏元数据且 mtime 旧：按无元数据口径回收
        corrupt = self.staging_root / "corrupt"
        corrupt.mkdir()
        (corrupt / "meta.json").write_text("{not json", encoding="utf-8")
        os.utime(corrupt, (old_mtime, old_mtime))
        # 有元数据且已过期（即使 mtime 新）：回收
        expired_meta = self.staging_root / "meta-expired"
        expired_meta.mkdir()
        (expired_meta / "meta.json").write_text(
            json.dumps({"holder_id": str(uuid.uuid4()), "expires_at": self.store.now - 1.0}),
            encoding="utf-8",
        )
        # 有元数据且未过期（即使 mtime 旧）：保留（多实例可能正在续传）
        live_meta = self.staging_root / "meta-live"
        live_meta.mkdir()
        (live_meta / "meta.json").write_text(
            json.dumps({"holder_id": str(uuid.uuid4()), "expires_at": self.store.now + 60.0}),
            encoding="utf-8",
        )
        os.utime(live_meta, (old_mtime, old_mtime))
        # 无元数据的旧普通文件：回收
        old_file = self.staging_root / "old-file"
        old_file.write_bytes(b"x")
        os.utime(old_file, (old_mtime, old_mtime))

        report = self.service.cleanup_expired_staging()
        self.assertTrue(report["removed_orphans"] >= 3)
        self.assertTrue(report["removed_uploads"] >= 1)
        self.assertFalse(old_orphan.exists())
        self.assertTrue(new_orphan.exists())
        self.assertFalse(corrupt.exists())
        self.assertFalse(expired_meta.exists())
        self.assertTrue(live_meta.exists())
        self.assertFalse(old_file.exists())
        # 没有数据库过期租约时不唤醒
        self.assertEqual([], self.wake_calls)

    def test_cleanup_survives_store_errors(self) -> None:
        self.store.expire_error = RuntimeError("db down")
        report = self.service.cleanup_expired_staging()
        self.assertEqual(0, report["expired_holders"])




# ----------------------------------------------------------------------
# 存储层 SQL 语句与状态机（psycopg 不在本机测试 venv 时用最小桩导入；
# 只验证 SQL 形状、参数和结果映射；真实 PostgreSQL 验证见下方 PG 跳过类）
# ----------------------------------------------------------------------
def _install_psycopg_stub() -> None:
    if "psycopg" in sys.modules:
        return
    psycopg = types.ModuleType("psycopg")
    rows = types.ModuleType("psycopg.rows")
    rows.dict_row = object()
    psycopg.rows = rows
    ptypes = types.ModuleType("psycopg.types")
    json_mod = types.ModuleType("psycopg.types.json")
    json_mod.Jsonb = lambda value: value
    ptypes.json = json_mod
    psycopg.types = ptypes
    psycopg.connect = lambda *args, **kwargs: None
    psycopg.Connection = object
    pq = types.ModuleType("psycopg.pq")
    pq.TransactionStatus = types.SimpleNamespace(IDLE=0)
    psycopg.pq = pq
    sys.modules["psycopg"] = psycopg
    sys.modules["psycopg.rows"] = rows
    sys.modules["psycopg.types"] = ptypes
    sys.modules["psycopg.types.json"] = json_mod
    sys.modules["psycopg.pq"] = pq


def _load_store_modules():
    _install_psycopg_stub()
    from app.store import contracts, file_holders, workspaces

    return file_holders, workspaces, contracts


class _NullTransaction:
    def __enter__(self):
        return self

    def __exit__(self, *exc):
        return False


class _ScriptedCursor:
    def __init__(self, conn) -> None:
        self.conn = conn
        self._rows = []
        self.rowcount = 0
        self._pos = 0

    def __enter__(self):
        return self

    def __exit__(self, *exc):
        return False

    def execute(self, sql, params=None):
        normalized = " ".join(sql.split())
        self.conn.executed.append((normalized, params))
        rows, rowcount = self.conn.respond(normalized, params)
        self._rows = list(rows or [])
        self._pos = 0
        self.rowcount = len(self._rows) if rowcount is None else rowcount

    def fetchone(self):
        if self._pos >= len(self._rows):
            return None
        row = self._rows[self._pos]
        self._pos += 1
        return row

    def fetchall(self):
        rows = self._rows[self._pos :]
        self._pos = len(self._rows)
        return list(rows)


class _ScriptedConnection:
    """最小 psycopg 连接替身：记录全部执行的 SQL 与参数，按路由函数回答查询结果。"""

    def __init__(self, responder) -> None:
        self.responder = responder
        self.executed: list[tuple[str, object]] = []
        self.transaction_count = 0

    def transaction(self):
        self.transaction_count += 1
        return _NullTransaction()

    def cursor(self, *args, **kwargs):
        return _ScriptedCursor(self)

    def respond(self, sql, params):
        return self.responder(sql, params, self)

    def sqls(self) -> list[str]:
        return [sql for sql, _ in self.executed]

    def find_sql(self, fragment: str) -> list[tuple[str, object]]:
        matched = [(sql, params) for sql, params in self.executed if fragment in sql]
        if not matched:
            raise AssertionError(f"未执行的 SQL 片段：{fragment}; 已执行={self.sqls()}")
        return matched


class FileHolderStoreSqlTest(unittest.TestCase):
    def setUp(self) -> None:
        self.file_holders, self.workspaces, self.contracts = _load_store_modules()
        self.now = datetime(2026, 1, 2, 3, 4, 5, tzinfo=timezone.utc)
        self.workspace_id = "11111111-1111-4111-8111-111111111111"
        self.holder_id = "22222222-2222-4222-8222-222222222222"

    def _route(self, mapping):
        def responder(sql, params, conn):
            for fragment, reply in mapping:
                if fragment in sql:
                    return reply(params) if callable(reply) else reply
            raise AssertionError(f"意外的 SQL：{sql} params={params}")

        return responder

    def test_acquire_sql_shape_and_lease_insert(self) -> None:
        lease_at = datetime(2026, 1, 2, 3, 6, 5, tzinfo=timezone.utc)
        conn = _ScriptedConnection(
            self._route(
                [
                    ("WITH picked AS", ([{"workspace_id": self.workspace_id}], 1)),
                    (
                        "INSERT INTO alphafrog_sandbox_file_holder",
                        ([{"expires_at": lease_at}], 1),
                    ),
                ]
            )
        )
        result = self.file_holders.acquire_file_holder(
            conn,
            workspace_id=self.workspace_id,
            holder_id=self.holder_id,
            ttl_seconds=120.0,
        )
        self.assertEqual("OK", result.outcome)
        self.assertEqual(lease_at, result.expires_at)
        self.assertEqual(1, conn.transaction_count)
        acquire_sql, acquire_params = conn.executed[0]
        self.assertEqual((self.workspace_id, self.holder_id), acquire_params)
        self.assertIn("status = 'ACTIVE'", acquire_sql)
        self.assertIn("holder_task_id IS NULL", acquire_sql)
        self.assertIn("restore_in_progress IS NOT TRUE", acquire_sql)
        self.assertIn("restore_lock_expires_at IS NULL", acquire_sql)
        self.assertIn("restore_lock_expires_at < now()", acquire_sql)
        self.assertIn("FOR UPDATE SKIP LOCKED", acquire_sql)
        self.assertIn("SET holder_task_id = %s, last_active_at = now()", acquire_sql)
        self.assertIn("restore_in_progress = FALSE, restore_lock_expires_at = NULL", acquire_sql)
        insert_sql, insert_params = conn.executed[1]
        self.assertIn("now() + make_interval(secs => %s)", insert_sql)
        self.assertIn("RETURNING expires_at", insert_sql)
        self.assertEqual((self.holder_id, self.workspace_id, 120.0), insert_params)

    def test_acquire_busy_and_status_outcomes_when_slot_not_taken(self) -> None:
        cases = (
            ("ACTIVE", "WORKSPACE_BUSY"),
            ("DIRTY", "WORKSPACE_DIRTY"),
            ("DELETING", "WORKSPACE_DELETING"),
            ("SEALED", "WORKSPACE_DELETING"),
            ("DELETED", "WORKSPACE_DELETED"),
            ("UNKNOWN", "WORKSPACE_BUSY"),
            (None, "WORKSPACE_NOT_FOUND"),
        )
        for status, expected in cases:
            with self.subTest(status=status):
                conn = _ScriptedConnection(
                    self._route(
                        [
                            ("WITH picked AS", ([], 0)),
                            (
                                "SELECT status FROM alphafrog_sandbox_workspace",
                                ([{"status": status}] if status is not None else [], 1),
                            ),
                        ]
                    )
                )
                result = self.file_holders.acquire_file_holder(
                    conn,
                    workspace_id=self.workspace_id,
                    holder_id=self.holder_id,
                    ttl_seconds=120.0,
                )
                self.assertEqual(expected, result.outcome)
                self.assertIsNone(result.expires_at)
                self.assertEqual(2, len(conn.executed))
                self.assertNotIn("INSERT INTO alphafrog_sandbox_file_holder", conn.executed[1][0])
                self.assertEqual((self.workspace_id,), conn.executed[1][1])

    def test_recheck_queries_holder_and_unexpired_lease(self) -> None:
        def recheck_with(row, lease_rows):
            conn = _ScriptedConnection(
                self._route(
                    [
                        ("SELECT status, holder_task_id FROM alphafrog_sandbox_workspace", (row, 1)),
                        (
                            "SELECT 1 FROM alphafrog_sandbox_file_holder",
                            (lease_rows, None),
                        ),
                    ]
                )
            )
            return conn, self.file_holders.recheck_file_holder(
                conn, workspace_id=self.workspace_id, holder_id=self.holder_id
            )

        conn, result = recheck_with([], [])
        self.assertEqual("WORKSPACE_NOT_FOUND", result.outcome)
        self.assertEqual(1, len(conn.executed))

        conn, result = recheck_with(
            [{"status": "ACTIVE", "holder_task_id": "other-holder"}], []
        )
        self.assertEqual("WORKSPACE_BUSY", result.outcome)
        self.assertEqual("ACTIVE", result.status)
        self.assertEqual(1, len(conn.executed), "持有者不符时不再查租约")

        conn, result = recheck_with(
            [{"status": "ACTIVE", "holder_task_id": None}], []
        )
        self.assertEqual("WORKSPACE_BUSY", result.outcome)

        conn, result = recheck_with(
            [{"status": "SEALED", "holder_task_id": self.holder_id}], []
        )
        self.assertEqual("WORKSPACE_DELETING", result.outcome)
        self.assertEqual("SEALED", result.status)

        conn, result = recheck_with(
            [{"status": "ACTIVE", "holder_task_id": self.holder_id}], []
        )
        self.assertEqual("WORKSPACE_BUSY", result.outcome, "租约缺失按 BUSY")

        conn, result = recheck_with(
            [{"status": "ACTIVE", "holder_task_id": self.holder_id}],
            [{"?column?": 1}],
        )
        self.assertEqual("OK", result.outcome)
        self.assertEqual("ACTIVE", result.status)
        first_sql, first_params = conn.executed[0]
        self.assertEqual((self.workspace_id,), first_params)
        self.assertIn("FOR UPDATE", first_sql)
        lease_sql, lease_params = conn.executed[1]
        self.assertEqual((self.holder_id, self.workspace_id), lease_params)
        self.assertIn("expires_at > now()", lease_sql)

    def test_renew_updates_only_unexpired_own_lease(self) -> None:
        new_expiry = datetime(2026, 1, 2, 3, 9, 5, tzinfo=timezone.utc)
        conn = _ScriptedConnection(
            self._route(
                [
                    (
                        "UPDATE alphafrog_sandbox_file_holder SET expires_at",
                        ([{"expires_at": new_expiry}], 1),
                    )
                ]
            )
        )
        result = self.file_holders.renew_file_holder(
            conn,
            workspace_id=self.workspace_id,
            holder_id=self.holder_id,
            ttl_seconds=300.0,
        )
        self.assertEqual(new_expiry, result)
        sql, params = conn.executed[0]
        self.assertIn("now() + make_interval(secs => %s)", sql)
        self.assertIn("WHERE holder_id = %s AND workspace_id = %s AND expires_at > now()", sql)
        self.assertIn("RETURNING expires_at", sql)
        self.assertEqual((300.0, self.holder_id, self.workspace_id), params)

        conn2 = _ScriptedConnection(
            self._route(
                [
                    (
                        "UPDATE alphafrog_sandbox_file_holder SET expires_at",
                        ([], 0),
                    )
                ]
            )
        )
        self.assertIsNone(
            self.file_holders.renew_file_holder(
                conn2,
                workspace_id=self.workspace_id,
                holder_id=self.holder_id,
                ttl_seconds=300.0,
            )
        )

    def test_release_sql_and_result_flags(self) -> None:
        for slot_rowcount, lease_rowcount, expected in (
            (1, 1, (True, True, True)),
            (0, 1, (True, False, True)),
            (1, 0, (True, True, False)),
            (0, 0, (False, False, False)),
        ):
            with self.subTest(slot=slot_rowcount, lease=lease_rowcount):
                conn = _ScriptedConnection(
                    self._route(
                        [
                            (
                                "UPDATE alphafrog_sandbox_workspace SET holder_task_id = NULL",
                                ([], slot_rowcount),
                            ),
                            (
                                "DELETE FROM alphafrog_sandbox_file_holder",
                                ([], lease_rowcount),
                            ),
                        ]
                    )
                )
                result = self.file_holders.release_file_holder(
                    conn,
                    workspace_id=self.workspace_id,
                    holder_id=self.holder_id,
                )
                self.assertEqual(expected, (result.released, result.slot_cleared, result.lease_deleted))
                self.assertEqual(1, conn.transaction_count)
                update_sql, update_params = conn.executed[0]
                self.assertIn("WHERE workspace_id = %s AND holder_task_id = %s", update_sql)
                self.assertIn("status_changed_at = now()", update_sql)
                self.assertEqual((self.workspace_id, self.holder_id), update_params)
                delete_sql, delete_params = conn.executed[1]
                self.assertIn("WHERE holder_id = %s AND workspace_id = %s", delete_sql)
                self.assertEqual((self.holder_id, self.workspace_id), delete_params)

    def test_expire_selects_due_leases_and_updates_only_active_dirty(self) -> None:
        other_holder = "33333333-3333-4333-8333-333333333333"
        other_workspace = "44444444-4444-4444-8444-444444444444"
        update_calls = []

        def handle_update(params):
            update_calls.append(params)
            return ([], 1 if params[1] == self.holder_id else 0)

        conn = _ScriptedConnection(
            self._route(
                [
                    (
                        "SELECT holder_id, workspace_id FROM alphafrog_sandbox_file_holder",
                        (
                            [
                                {"holder_id": self.holder_id, "workspace_id": self.workspace_id},
                                {"holder_id": other_holder, "workspace_id": other_workspace},
                            ],
                            None,
                        ),
                    ),
                    ("DELETE FROM alphafrog_sandbox_file_holder", ([], 1)),
                    (
                        "UPDATE alphafrog_sandbox_workspace SET holder_task_id = NULL",
                        handle_update,
                    ),
                ]
            )
        )
        expired = self.file_holders.expire_file_holders(conn, batch=50)
        self.assertEqual(2, len(expired))
        self.assertEqual(
            (self.holder_id, self.workspace_id, True),
            (expired[0].holder_id, expired[0].workspace_id, expired[0].slot_cleared),
        )
        self.assertEqual(
            (other_holder, other_workspace, False),
            (expired[1].holder_id, expired[1].workspace_id, expired[1].slot_cleared),
        )
        select_sql, select_params = conn.executed[0]
        self.assertIn("expires_at <= now()", select_sql)
        self.assertIn("ORDER BY expires_at", select_sql)
        self.assertIn("FOR UPDATE SKIP LOCKED", select_sql)
        self.assertIn("LIMIT %s", select_sql)
        self.assertEqual((50,), select_params)
        self.assertEqual(
            [((self.workspace_id, self.holder_id)), (other_workspace, other_holder)],
            update_calls,
        )
        update_sql = conn.find_sql("UPDATE alphafrog_sandbox_workspace SET holder_task_id = NULL")[0][0]
        self.assertIn("status IN ('ACTIVE', 'DIRTY')", update_sql)
        delete_params = [p for sql, p in conn.executed if "DELETE FROM" in sql]
        self.assertEqual(
            [(self.holder_id, self.workspace_id), (other_holder, other_workspace)],
            delete_params,
        )

        # batch <= 0 不执行任何 SQL
        conn_empty = _ScriptedConnection(self._route([]))
        self.assertEqual([], self.file_holders.expire_file_holders(conn_empty, batch=0))
        self.assertEqual([], conn_empty.executed)


class DeleteWorkspaceBeginN47SqlTest(unittest.TestCase):
    def setUp(self) -> None:
        self.file_holders, self.workspaces, self.contracts = _load_store_modules()
        self.now = datetime(2026, 1, 2, 3, 4, 5, tzinfo=timezone.utc)
        self.workspace_id = "11111111-1111-4111-8111-111111111111"
        self.holder_id = "22222222-2222-4222-8222-222222222222"
        self.task_id = "55555555-5555-4555-8555-555555555555"

    def _make_row(self, *, status="ACTIVE", holder=None):
        return {
            "workspace_id": self.workspace_id,
            "run_id": "run-1",
            "generation": "1",
            "status": status,
            "holder_task_id": holder,
            "dirtied_by_task_id": None,
            "last_active_at": self.now,
            "delete_idempotency_key": None,
            "deleted_at": None,
            "seal_idempotency_key": None,
            "sealed_at": None,
            "restored_version_id": None,
            "restore_in_progress": False,
            "created_at": self.now,
            "status_changed_at": self.now,
        }

    def _run_begin(self, *, row, expired_holders=(), task_running=False, lease_unexpired=False):
        state = {
            "row": row,
            "expired": list(expired_holders),
            "clear_calls": [],
            "delete_expired_calls": [],
        }

        def delete_expired(params):
            state["delete_expired_calls"].append(params)
            return ([{"holder_id": hid} for hid in state["expired"]], len(state["expired"]))

        def clear_holder(params):
            state["clear_calls"].append(params)
            if state["row"]["holder_task_id"] is not None and str(
                state["row"]["holder_task_id"]
            ) == str(params[1]):
                state["row"]["holder_task_id"] = None
                return ([], 1)
            return ([], 0)

        def set_deleting(params):
            state["row"]["status"] = "DELETING"
            state["row"]["delete_idempotency_key"] = params[0]
            return ([], 1)

        def responder(sql, params, conn):
            if sql.startswith("SELECT * FROM alphafrog_sandbox_workspace WHERE workspace_id = %s FOR UPDATE"):
                return ([dict(state["row"])], 1)
            if sql.startswith("DELETE FROM alphafrog_sandbox_file_holder WHERE workspace_id = %s AND expires_at <= now() RETURNING holder_id"):
                return delete_expired(params)
            if sql.startswith("UPDATE alphafrog_sandbox_workspace SET holder_task_id = NULL WHERE workspace_id = %s AND holder_task_id = %s"):
                return clear_holder(params)
            if sql.startswith("SELECT 1 FROM alphafrog_sandbox_task WHERE task_id = %s AND status = 'RUNNING'"):
                return ([{"?column?": 1}] if task_running else [], 1)
            if sql.startswith("SELECT 1 FROM alphafrog_sandbox_file_holder WHERE holder_id = %s AND expires_at > now()"):
                return ([{"?column?": 1}] if lease_unexpired else [], 1)
            if sql.startswith("UPDATE alphafrog_sandbox_workspace SET status = 'DELETING'"):
                return set_deleting(params)
            if sql.startswith("SELECT task_id, request FROM alphafrog_sandbox_task WHERE workspace_id = %s AND status = 'QUEUED' FOR UPDATE"):
                return ([], 0)
            if sql.startswith("SELECT * FROM alphafrog_sandbox_workspace WHERE workspace_id = %s"):
                return ([dict(state["row"])], 1)
            raise AssertionError(f"意外的 SQL：{sql} params={params}")

        conn = _ScriptedConnection(responder)
        decision = self.workspaces.delete_workspace_begin(
            conn,
            workspace_id=self.workspace_id,
            idempotency_key="delete-key-1",
        )
        return decision, conn, state

    def test_running_task_holder_makes_delete_busy(self) -> None:
        decision, conn, state = self._run_begin(
            row=self._make_row(holder=self.task_id), task_running=True
        )
        self.assertEqual("busy", decision.outcome)
        self.assertEqual("ACTIVE", state["row"]["status"])
        self.assertEqual(self.task_id, state["row"]["holder_task_id"])
        self.assertEqual([], state["clear_calls"])
        self.assertEqual([(self.workspace_id,)], state["delete_expired_calls"])
        conn.find_sql("SELECT 1 FROM alphafrog_sandbox_task WHERE task_id = %s AND status = 'RUNNING'")
        self.assertEqual(
            [],
            [sql for sql in conn.sqls() if "SET status = 'DELETING'" in sql],
        )

    def test_unexpired_file_lease_holder_makes_delete_busy(self) -> None:
        decision, conn, state = self._run_begin(
            row=self._make_row(holder=self.holder_id), lease_unexpired=True
        )
        self.assertEqual("busy", decision.outcome)
        self.assertEqual("ACTIVE", state["row"]["status"])
        self.assertEqual(self.holder_id, state["row"]["holder_task_id"])
        self.assertEqual([], state["clear_calls"])
        lease_sql, lease_params = conn.find_sql(
            "SELECT 1 FROM alphafrog_sandbox_file_holder WHERE holder_id = %s AND expires_at > now()"
        )[0]
        self.assertEqual((self.holder_id,), lease_params)

    def test_expired_lease_same_holder_is_cleaned_then_delete_starts(self) -> None:
        decision, conn, state = self._run_begin(
            row=self._make_row(holder=self.holder_id), expired_holders=[self.holder_id]
        )
        self.assertEqual("started", decision.outcome)
        self.assertEqual("DELETING", state["row"]["status"])
        self.assertIsNone(state["row"]["holder_task_id"])
        self.assertIsNone(decision.workspace.holder_task_id)
        self.assertEqual("deleting", decision.workspace.status.value)
        self.assertEqual("delete-key-1", decision.workspace.delete_idempotency_key)
        self.assertEqual([(self.workspace_id, self.holder_id)], state["clear_calls"])
        delete_sql, delete_params = conn.find_sql(
            "DELETE FROM alphafrog_sandbox_file_holder WHERE workspace_id = %s AND expires_at <= now() RETURNING holder_id"
        )[0]
        self.assertEqual((self.workspace_id,), delete_params)
        conn.find_sql("UPDATE alphafrog_sandbox_workspace SET status = 'DELETING'")
        # 占用槽已清空，不再查询任务/租约
        self.assertEqual(
            [],
            [
                sql
                for sql in conn.sqls()
                if "SELECT 1 FROM alphafrog_sandbox_task" in sql
                or "SELECT 1 FROM alphafrog_sandbox_file_holder WHERE holder_id" in sql
            ],
        )

    def test_crashed_file_holder_without_lease_is_cleared_then_delete_starts(self) -> None:
        decision, conn, state = self._run_begin(
            row=self._make_row(holder=self.holder_id),
            expired_holders=[],
            task_running=False,
            lease_unexpired=False,
        )
        self.assertEqual("started", decision.outcome)
        self.assertEqual("DELETING", state["row"]["status"])
        self.assertIsNone(state["row"]["holder_task_id"])
        self.assertEqual([(self.workspace_id, self.holder_id)], state["clear_calls"])
        conn.find_sql("SELECT 1 FROM alphafrog_sandbox_task WHERE task_id = %s AND status = 'RUNNING'")
        conn.find_sql("SELECT 1 FROM alphafrog_sandbox_file_holder WHERE holder_id = %s AND expires_at > now()")

    def test_non_running_task_holder_is_cleared_then_delete_starts(self) -> None:
        decision, conn, state = self._run_begin(
            row=self._make_row(holder=self.task_id),
            task_running=False,
            lease_unexpired=False,
        )
        self.assertEqual("started", decision.outcome)
        self.assertEqual("DELETING", state["row"]["status"])
        self.assertIsNone(state["row"]["holder_task_id"])
        self.assertEqual([(self.workspace_id, self.task_id)], state["clear_calls"])

    def test_expired_lease_for_other_holder_does_not_clear_slot(self) -> None:
        other = "66666666-6666-4666-8666-666666666666"
        decision, conn, state = self._run_begin(
            row=self._make_row(holder=other),
            expired_holders=[self.holder_id],
            lease_unexpired=True,
        )
        self.assertEqual("busy", decision.outcome)
        self.assertEqual("ACTIVE", state["row"]["status"])
        self.assertEqual(other, state["row"]["holder_task_id"])
        self.assertEqual([], state["clear_calls"])
        self.assertEqual([(self.workspace_id,)], state["delete_expired_calls"])


# ----------------------------------------------------------------------
# 需要真实 PostgreSQL 的存储层验证：默认跳过，设置 AF_SANDBOX_STORE_TEST_DSN 后在
# 泳道/CI 的 PostgreSQL 上执行（本机禁止 Docker，不启动数据库）。
# ----------------------------------------------------------------------
PG_TEST_DSN = os.environ.get("AF_SANDBOX_STORE_TEST_DSN", "")


@unittest.skipUnless(PG_TEST_DSN, "AF_SANDBOX_STORE_TEST_DSN 未设置：跳过需要 PostgreSQL 的文件占用租约用例")
class PostgresFileHolderStoreTest(unittest.TestCase):
    @classmethod
    def setUpClass(cls) -> None:
        _install_psycopg_stub_if_missing_real()
        import psycopg

        from tests.store_schema import ensure_store_schema

        ensure_store_schema()
        cls.conn = psycopg.connect(PG_TEST_DSN, autocommit=True)

    @classmethod
    def tearDownClass(cls) -> None:
        cls.conn.close()

    def setUp(self) -> None:
        self.conn.execute(
            "TRUNCATE alphafrog_sandbox_task, alphafrog_sandbox_workspace, alphafrog_sandbox_file_holder"
        )
        self.workspace_id = str(uuid.uuid4())
        self.holder_id = str(uuid.uuid4())
        self.conn.execute(
            "INSERT INTO alphafrog_sandbox_workspace (workspace_id, run_id, status)"
            " VALUES (%s, %s, 'ACTIVE')",
            (self.workspace_id, "run-" + self.workspace_id),
        )
        self.file_holders, self.workspaces, self.contracts = _load_store_modules()

    def _set_lease_expired(self, holder_id: str) -> None:
        self.conn.execute(
            "UPDATE alphafrog_sandbox_file_holder"
            " SET expires_at = now() - interval '1 second' WHERE holder_id = %s",
            (holder_id,),
        )

    def test_acquire_recheck_renew_release_and_expire_roundtrip(self) -> None:
        admission = self.file_holders.acquire_file_holder(
            self.conn,
            workspace_id=self.workspace_id,
            holder_id=self.holder_id,
            ttl_seconds=120.0,
        )
        self.assertEqual("OK", admission.outcome)
        self.assertIsNotNone(admission.expires_at)
        second = self.file_holders.acquire_file_holder(
            self.conn,
            workspace_id=self.workspace_id,
            holder_id=str(uuid.uuid4()),
            ttl_seconds=120.0,
        )
        self.assertEqual("WORKSPACE_BUSY", second.outcome)
        recheck = self.file_holders.recheck_file_holder(
            self.conn, workspace_id=self.workspace_id, holder_id=self.holder_id
        )
        self.assertEqual("OK", recheck.outcome)
        renewed = self.file_holders.renew_file_holder(
            self.conn,
            workspace_id=self.workspace_id,
            holder_id=self.holder_id,
            ttl_seconds=300.0,
        )
        self.assertIsNotNone(renewed)
        self.assertGreaterEqual(renewed, admission.expires_at)
        self._set_lease_expired(self.holder_id)
        self.assertEqual(
            "WORKSPACE_BUSY",
            self.file_holders.recheck_file_holder(
                self.conn, workspace_id=self.workspace_id, holder_id=self.holder_id
            ).outcome,
        )
        expired = self.file_holders.expire_file_holders(self.conn, batch=10)
        self.assertEqual([self.holder_id], [item.holder_id for item in expired])
        self.assertTrue(expired[0].slot_cleared)
        workspace = self.workspaces.get_workspace(self.conn, self.workspace_id)
        self.assertIsNone(workspace.holder_task_id)

    def test_release_clears_slot_and_deletes_lease(self) -> None:
        self.file_holders.acquire_file_holder(
            self.conn,
            workspace_id=self.workspace_id,
            holder_id=self.holder_id,
            ttl_seconds=120.0,
        )
        release = self.file_holders.release_file_holder(
            self.conn, workspace_id=self.workspace_id, holder_id=self.holder_id
        )
        self.assertTrue(release.released)
        self.assertTrue(release.slot_cleared)
        self.assertTrue(release.lease_deleted)
        self.assertIsNone(
            self.workspaces.get_workspace(self.conn, self.workspace_id).holder_task_id
        )

    def test_expire_does_not_clear_slot_of_sealed_workspace(self) -> None:
        self.file_holders.acquire_file_holder(
            self.conn,
            workspace_id=self.workspace_id,
            holder_id=self.holder_id,
            ttl_seconds=120.0,
        )
        self.conn.execute(
            "UPDATE alphafrog_sandbox_workspace SET status = 'SEALED', status_changed_at = now()"
            " WHERE workspace_id = %s",
            (self.workspace_id,),
        )
        self._set_lease_expired(self.holder_id)
        expired = self.file_holders.expire_file_holders(self.conn, batch=10)
        self.assertEqual(1, len(expired))
        self.assertFalse(expired[0].slot_cleared)
        row = self.conn.execute(
            "SELECT holder_task_id FROM alphafrog_sandbox_workspace WHERE workspace_id = %s",
            (self.workspace_id,),
        ).fetchone()
        self.assertEqual(self.holder_id, str(row[0]))

    def test_delete_workspace_begin_n47_with_real_rows(self) -> None:
        # 1) 未过期文件租约：BUSY
        self.file_holders.acquire_file_holder(
            self.conn,
            workspace_id=self.workspace_id,
            holder_id=self.holder_id,
            ttl_seconds=120.0,
        )
        busy = self.workspaces.delete_workspace_begin(
            self.conn, workspace_id=self.workspace_id, idempotency_key="k1"
        )
        self.assertEqual("busy", busy.outcome)
        # 2) 过期租约：同事务清槽并进入 DELETING
        self._set_lease_expired(self.holder_id)
        started = self.workspaces.delete_workspace_begin(
            self.conn, workspace_id=self.workspace_id, idempotency_key="k2"
        )
        self.assertEqual("started", started.outcome)
        self.assertIsNone(started.workspace.holder_task_id)
        self.assertEqual("deleting", started.workspace.status.value)
        count = self.conn.execute(
            "SELECT count(*) FROM alphafrog_sandbox_file_holder WHERE workspace_id = %s",
            (self.workspace_id,),
        ).fetchone()[0]
        self.assertEqual(0, count)

    def test_delete_workspace_begin_n47_crash_holder_and_running_task(self) -> None:
        # 崩溃残留 holder（无租约行）：清槽后继续删除
        crash_ws = str(uuid.uuid4())
        crash_holder = str(uuid.uuid4())
        self.conn.execute(
            "INSERT INTO alphafrog_sandbox_workspace (workspace_id, run_id, status, holder_task_id)"
            " VALUES (%s, %s, 'ACTIVE', %s)",
            (crash_ws, "run-" + crash_ws, crash_holder),
        )
        started = self.workspaces.delete_workspace_begin(
            self.conn, workspace_id=crash_ws, idempotency_key="kc"
        )
        self.assertEqual("started", started.outcome)
        self.assertIsNone(started.workspace.holder_task_id)
        # RUNNING 任务持有：BUSY
        task_ws = str(uuid.uuid4())
        task_id = str(uuid.uuid4())
        self.conn.execute(
            "INSERT INTO alphafrog_sandbox_workspace (workspace_id, run_id, status, holder_task_id)"
            " VALUES (%s, %s, 'ACTIVE', %s)",
            (task_ws, "run-" + task_ws, task_id),
        )
        self.conn.execute(
            "INSERT INTO alphafrog_sandbox_task (task_id, status, workspace_id, run_id)"
            " VALUES (%s, 'RUNNING', %s, %s)",
            (task_id, task_ws, "run-" + task_ws),
        )
        busy = self.workspaces.delete_workspace_begin(
            self.conn, workspace_id=task_ws, idempotency_key="kt"
        )
        self.assertEqual("busy", busy.outcome)
        self.assertEqual(task_id, busy.workspace.holder_task_id)


def _install_psycopg_stub_if_missing_real() -> None:
    try:
        import psycopg  # noqa: F401
    except ImportError:
        _install_psycopg_stub()
