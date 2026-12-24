"""平台 04：阿里云沙箱执行器的单元测试（开发包用替身，不联网）。

覆盖：沙箱创建后立即回调落库、初始化命令与平台脚本两层上传、工作区上行同步的
过滤与上限、复用 run_in_open_session 时传入的三个云端钩子、下行同步的触发条件
（包装器安全完成才同步；取消则跳过）、下行超限时整任务失败且不碰宿主机目录、
暂存目录命名与清理、finally 里销毁沙箱。
"""

from __future__ import annotations

import logging
import os
import sys
import tempfile
import types
import unittest
from pathlib import Path
from unittest.mock import patch

os.environ.setdefault(
    "AF_SANDBOX_IMAGE",
    "registry.local/alphafrog/runtime@sha256:" + "a" * 64,
)
os.environ.setdefault("AF_SANDBOX_IMAGE_VERIFY_MODE", "strict-release")
llm_sandbox = types.ModuleType("llm_sandbox")
llm_sandbox.SandboxSession = object
llm_sandbox_exceptions = types.ModuleType("llm_sandbox.exceptions")
llm_sandbox_exceptions.SandboxTimeoutError = TimeoutError
sys.modules.setdefault("llm_sandbox", llm_sandbox)
sys.modules.setdefault("llm_sandbox.exceptions", llm_sandbox_exceptions)

from app import cloud  # noqa: E402
from app.cloud import executor  # noqa: E402
from app.cloud.executor import (  # noqa: E402
    CLOUD_WORKSPACE_PATH,
    CloudWorkspaceTooLargeError,
    InputTooLargeForCloudError,
    collect_cloud_environment,
    platform_upload_plan,
    run_in_cloud_sandbox,
    service_root,
)
from app.cloud.settings import CloudSettings  # noqa: E402
from app.config import SandboxConfig  # noqa: E402
from app.providers.aliyun import CommandOutcome, RemoteEntry  # noqa: E402
from app.security.containers import WorkspaceMount  # noqa: E402

MB = 1024 * 1024
IMAGE_REF = "aliyun:cn-beijing:tpl-1"


def _config(**overrides) -> SandboxConfig:
    base = dict(
        data_dir=Path(tempfile.gettempdir()) / "af-p04-exec-data",
        max_concurrency=1,
        execution_timeout_seconds=5.0,
        memory_limit="512m",
        memswap_limit="512m",
        docker_backend="docker",
        workdir="/sandbox",
        log_level="INFO",
        sandbox_image="registry.local/alphafrog/runtime@sha256:" + "a" * 64,
        skip_environment_setup=True,
        preinstalled_libraries=frozenset(),
        container_max_concurrency=1,
        workspace_root="/sandbox/runs",
        compat_input_path_enabled=True,
    )
    base.update(overrides)
    return SandboxConfig(**base)


def _settings(**overrides) -> CloudSettings:
    base = dict(
        api_key="secret",
        region="cn-beijing",
        template="tpl-1",
        api_url="https://api.cn-beijing.sandbox.aliyuncs.com",
        domain="cn-beijing.sandbox.aliyuncs.com",
        upload_max_bytes=30 * MB,
    )
    base.update(overrides)
    return CloudSettings(**base)


class FakeSandboxClient:
    """记录调用的开发包替身；``remote_files`` 模拟云沙箱 /sandbox 下的文件。"""

    def __init__(self, sandbox_id="sbx-0001"):
        self.id = sandbox_id
        self.created = []
        self.killed = []
        self.commands = []
        self.writes = []
        self.reads = []
        self.remote_files: dict[str, bytes] = {}
        self.size_override: dict[str, int] = {}
        self.handle = types.SimpleNamespace(sandbox_id=sandbox_id)

    def create(self, **kwargs):
        self.created.append(kwargs)
        return self.handle

    def sandbox_id(self, handle):
        return self.id

    def kill(self, sandbox_id):
        self.killed.append(sandbox_id)
        return True

    def run_command(self, handle, command, **kwargs):
        self.commands.append((command, kwargs.get("user")))
        return CommandOutcome(0, "", "")

    def write_file(self, handle, path, data, *, user=None):
        self.writes.append((path, user))
        self.remote_files[path] = data

    def read_file(self, handle, path, *, user=None):
        self.reads.append(path)
        return self.remote_files[path]

    def list_dir(self, handle, path, *, user=None):
        prefix = path.rstrip("/") + "/"
        children: dict[str, str] = {}
        for key in self.remote_files:
            if key.startswith(prefix):
                rest = key[len(prefix):]
                name = rest.split("/", 1)[0]
                children[name] = rest
        entries = []
        for name, rest in children.items():
            full = prefix + name
            if "/" in rest:
                entries.append(RemoteEntry(name=name, path=full, is_dir=True, size=0))
            else:
                entries.append(
                    RemoteEntry(name=name, path=full, is_dir=False, size=self.size_override.get(full, len(self.remote_files[full])))
                )
        return entries


def _result(**overrides) -> dict:
    base = {
        "exit_code": 0,
        "stdout": "",
        "stderr": "",
        "dataset_dir": None,
        "timings": {"script_run_ms": 1},
        "container_id": "ignored",
        "resource_usage": None,
        "workspace_script_completed_safely": True,
        "cancel_observed": False,
    }
    base.update(overrides)
    return base


class _Base(unittest.TestCase):
    def setUp(self):
        self.tmp = Path(tempfile.mkdtemp())
        self.addCleanup(lambda: __import__("shutil").rmtree(self.tmp, ignore_errors=True))
        self.workspace_root = self.tmp / "persistent_workspaces"
        self.host_dir = self.workspace_root / "ws-1"
        (self.host_dir / "sub").mkdir(parents=True)
        (self.host_dir / "note.py").write_bytes(b"print('v1')")
        (self.host_dir / "sub" / "data.csv").write_bytes(b"a,b\n1,2\n")
        (self.host_dir / ".env").write_bytes(b"SECRET=1")
        (self.host_dir / "tmp").mkdir()
        (self.host_dir / "tmp" / "scratch.py").write_bytes(b"x")
        (self.host_dir / "run.log").write_bytes(b"log")
        os.symlink("/etc/hosts", self.host_dir / "hosts_link")
        self.client = FakeSandboxClient()
        self.recorded = []

    def _run(self, mount, result=None, script=None, **overrides):
        """``script`` 模拟用户脚本在云端的工作区改动：在上传之后、下行同步之前执行，
        它返回值就是 run_in_open_session 的返回值（默认 ``result``）。"""
        kwargs = dict(
            paths_dataset_csv=None,
            path_manifest_csv=None,
            effective_output_limits={"stdoutMaxBytes": 1024, "stderrMaxBytes": 1024, "recordChannelMaxBytes": 1024, "recordChannelMaxRecords": 8, "sourceRevision": "t"},
            workspace_mount=mount,
            cloud_settings=_settings(),
            on_sandbox_created=self.recorded.append,
            archive_limits={"archiveMaxEntries": 10000},
            client=self.client,
        )
        kwargs.update(overrides)
        patched = patch.object(executor, "run_in_open_session")
        if script is not None:
            patched = patch.object(executor, "run_in_open_session", side_effect=lambda *_args, **_kwargs: script())
        with patched as runner:
            self.runner = runner
            if script is None:
                runner.return_value = result or _result()
            outcome = run_in_cloud_sandbox(_config(), "task-1", [], "print(1)", None, 30.0, **kwargs)
        self.outcome = outcome
        return outcome


class HappyPathTest(_Base):
    def test_full_flow_with_workspace(self):
        mount = WorkspaceMount(host_dir=str(self.host_dir), labels={})
        result = self._run(mount)
        # 创建参数：存活上限 = 任务超时 + 余量；环境变量带运行环境文件位置。
        self.assertEqual(self.client.created[0]["timeout_seconds"], 30 + executor.SANDBOX_LIFETIME_MARGIN_SECONDS)
        self.assertEqual(self.client.created[0]["metadata"]["taskId"], "task-1")
        self.assertEqual(self.client.created[0]["envs"], {"AF_RUNTIME_ENVIRONMENT_FILE": "/sandbox/runtime-environment.json"})
        self.assertEqual(self.recorded, ["sbx-0001"], "sandbox id is recorded right after create")
        # 初始化命令：建组、建用户、核对编号、建目录、整体赋权、平台目录只读；都是 root 执行。
        commands = [command for command, _ in self.client.commands]
        users = [user for _, user in self.client.commands]
        self.assertTrue(any("groupadd -g 10001" in c for c in commands))
        self.assertTrue(any("useradd -u 10000 -g 10001" in c for c in commands))
        self.assertTrue(any("mkdir -p /sandbox/alphafrog-task-control /sandbox/runs /sandbox/workspace" in c for c in commands))
        self.assertTrue(any(c.startswith("chown -R 10000:10001 /sandbox") for c in commands))
        self.assertTrue(any("chown -R root:root /opt/alphafrog/sandbox-platform" in c and "chmod -R u=rwX,go=rX" in c for c in commands))
        self.assertEqual(users[0], "root")
        # 平台脚本两层结构：顶层 2 个 + app/ 5 个 + 金融包源码，全部以 root 写入。
        plan = platform_upload_plan(service_root())
        platform_writes = [(path, user) for path, user in self.client.writes if path.startswith("/opt/alphafrog/sandbox-platform/")]
        self.assertEqual(sorted(path for path, _ in platform_writes), sorted(target for _, target in plan))
        self.assertEqual({user for _, user in platform_writes}, {"root"})
        self.assertIn("/opt/alphafrog/sandbox-platform/app/bounded_exec_wrapper.py", self.client.remote_files)
        self.assertIn("/opt/alphafrog/sandbox-platform/af_dataset_loader.py", self.client.remote_files)
        self.assertTrue(any(path.startswith("/opt/alphafrog/sandbox-platform/alphafrog_finance/") for path in self.client.remote_files))
        # 上行同步：过滤 .env、tmp/、*.log、符号链接；以执行用户写入。
        uploaded = {path for path, _ in self.client.writes if path.startswith(CLOUD_WORKSPACE_PATH + "/")}
        self.assertEqual(
            uploaded,
            {f"{CLOUD_WORKSPACE_PATH}/note.py", f"{CLOUD_WORKSPACE_PATH}/sub/data.csv"},
        )
        self.assertEqual({user for path, user in self.client.writes if path.startswith(CLOUD_WORKSPACE_PATH)}, {"alphafrog-sandbox"})
        # 写入探测与运行环境文件。
        self.assertTrue(any(c.startswith("touch /sandbox/workspace/.af-write-probe-") for c in commands))
        self.assertIn("/sandbox/runtime-environment.json", self.client.remote_files)
        # run_in_open_session 收到的三个云端钩子与沙箱编号。
        call = self.runner.call_args
        self.assertEqual(call.kwargs["container_id"], "sbx-0001")
        self.assertEqual(call.kwargs["persistent_workspace"], CLOUD_WORKSPACE_PATH)
        self.assertFalse(call.kwargs["oom_check"]("sbx-0001"))
        self.assertEqual(call.kwargs["environment_collector"](container_id="sbx-0001", session=None).image_digest, IMAGE_REF)
        with self.assertRaises(NotImplementedError):
            call.kwargs["sampler_factory"]("sbx-0001")()
        # 下行同步把云端变化镜像回宿主机：新文件下载、删除的文件删掉、过滤范围外的条目不动。
        self.assertEqual((self.host_dir / "note.py").read_bytes(), b"print('v1')")
        self.assertTrue(result["workspace_safe_to_continue"])
        self.assertEqual(result["container_id"], "sbx-0001")
        self.assertEqual(result["timings"]["cloud_sync"]["uploaded_files"], 2)
        self.assertIn("init_total_ms", result["timings"])
        self.assertEqual(self.client.killed, ["sbx-0001"])
        self.assertFalse(any(name.startswith("cloud-sync-") for name in os.listdir(self.workspace_root)), "staging removed")

    def test_download_applies_new_changed_and_deleted_files(self):
        mount = WorkspaceMount(host_dir=str(self.host_dir), labels={})

        def user_script():
            # 上行之后云端有这两个文件；用户脚本新增一个、修改一个、删除一个。
            self.assertEqual(
                {path for path in self.client.remote_files if path.startswith(CLOUD_WORKSPACE_PATH)},
                {f"{CLOUD_WORKSPACE_PATH}/note.py", f"{CLOUD_WORKSPACE_PATH}/sub/data.csv"},
            )
            self.client.remote_files[f"{CLOUD_WORKSPACE_PATH}/result.csv"] = b"r\n"
            self.client.remote_files[f"{CLOUD_WORKSPACE_PATH}/sub/data.csv"] = b"a,b\n9,9\n"
            del self.client.remote_files[f"{CLOUD_WORKSPACE_PATH}/note.py"]
            return _result()

        result = self._run(mount, script=user_script)
        self.assertEqual((self.host_dir / "result.csv").read_bytes(), b"r\n")
        self.assertEqual((self.host_dir / "sub" / "data.csv").read_bytes(), b"a,b\n9,9\n")
        self.assertFalse((self.host_dir / "note.py").exists())
        self.assertTrue((self.host_dir / ".env").exists(), "excluded entries are never deleted")
        self.assertTrue((self.host_dir / "run.log").exists())
        self.assertTrue((self.host_dir / "tmp" / "scratch.py").exists())
        stats = result["timings"]["cloud_sync"]
        self.assertEqual(stats["downloaded_files"], 2)
        self.assertEqual(stats["removed_files"], 1)
        # 目录内文件模式：常规文件 0644（属主规范化为 10000:10001，非 root 下静默跳过）。
        self.assertEqual((self.host_dir / "result.csv").stat().st_mode & 0o777, 0o644)

    def test_cancel_observed_skips_download(self):
        mount = WorkspaceMount(host_dir=str(self.host_dir), labels={})

        def cancelled_script():
            self.client.remote_files[f"{CLOUD_WORKSPACE_PATH}/result.csv"] = b"partial"
            return _result(cancel_observed=True, workspace_script_completed_safely=False, exit_reason="CANCELED")

        result = self._run(mount, script=cancelled_script)
        self.assertFalse((self.host_dir / "result.csv").exists())
        self.assertFalse(result["workspace_safe_to_continue"])
        self.assertEqual(self.client.reads, [], "nothing downloaded")

    def test_wrapper_crash_skips_download(self):
        mount = WorkspaceMount(host_dir=str(self.host_dir), labels={})
        result = self._run(mount, result=_result(workspace_script_completed_safely=False))
        self.assertFalse(result["workspace_safe_to_continue"])
        self.assertEqual(self.client.reads, [])

    def test_user_script_nonzero_exit_still_downloads(self):
        mount = WorkspaceMount(host_dir=str(self.host_dir), labels={})

        def failing_script():
            self.client.remote_files[f"{CLOUD_WORKSPACE_PATH}/out.txt"] = b"x"
            return _result(exit_code=1)

        result = self._run(mount, script=failing_script)
        self.assertTrue((self.host_dir / "out.txt").exists())
        self.assertTrue(result["workspace_safe_to_continue"])


class FailureHandlingTest(_Base):
    def test_download_over_limit_fails_the_task_without_touching_host(self):
        mount = WorkspaceMount(host_dir=str(self.host_dir), labels={})
        self._run(mount)
        self.client.remote_files[f"{CLOUD_WORKSPACE_PATH}/big.bin"] = b"0" * 10
        self.client.size_override[f"{CLOUD_WORKSPACE_PATH}/big.bin"] = 31 * MB
        with self.assertRaises(CloudWorkspaceTooLargeError):
            self._run(mount)
        self.assertFalse((self.host_dir / "big.bin").exists())
        self.assertFalse(any(name.startswith("cloud-sync-") for name in os.listdir(self.workspace_root)))
        self.assertEqual(self.client.killed, ["sbx-0001", "sbx-0001"])

    def test_download_entry_count_over_limit_fails(self):
        mount = WorkspaceMount(host_dir=str(self.host_dir), labels={})
        for index in range(3):
            self.client.remote_files[f"{CLOUD_WORKSPACE_PATH}/f{index}.bin"] = b"x"
        with self.assertRaises(CloudWorkspaceTooLargeError):
            self._run(mount, archive_limits={"archiveMaxEntries": 2})
        self.assertFalse((self.host_dir / "f0.bin").exists())

    def test_upload_over_limit_is_refused_before_any_workspace_write(self):
        mount = WorkspaceMount(host_dir=str(self.host_dir), labels={})
        (self.host_dir / "big.bin").write_bytes(b"0" * (31 * MB))
        with self.assertRaises(InputTooLargeForCloudError):
            self._run(mount)
        self.assertFalse(any(path.startswith(CLOUD_WORKSPACE_PATH) for path, _ in self.client.writes))
        self.assertEqual(self.recorded, ["sbx-0001"], "sandbox id recorded even on failure")
        self.assertEqual(self.client.killed, ["sbx-0001"], "sandbox destroyed on failure")
        self.runner.assert_not_called()

    def test_missing_output_limits_is_refused_before_create(self):
        mount = WorkspaceMount(host_dir=str(self.host_dir), labels={})
        with self.assertRaises(ValueError):
            self._run(mount, effective_output_limits=None)
        self.assertEqual(self.client.created, [])

    def test_no_workspace_mount_means_no_sync(self):
        result = self._run(None)
        self.assertFalse(result["workspace_safe_to_continue"])
        self.assertFalse(any(path.startswith(CLOUD_WORKSPACE_PATH) for path, _ in self.client.writes))
        self.assertEqual(self.runner.call_args.kwargs["persistent_workspace"], None)
        self.assertEqual(self.client.reads, [])

    def test_callback_failure_still_destroys_the_sandbox(self):
        def boom(_sandbox_id):
            raise RuntimeError("db down")

        with self.assertRaises(RuntimeError):
            self._run(None, on_sandbox_created=boom)
        self.assertEqual(self.client.killed, ["sbx-0001"])


class HelpersTest(unittest.TestCase):
    def test_collect_cloud_environment_is_honest_about_unknown_facts(self):
        env = collect_cloud_environment(IMAGE_REF)
        self.assertEqual(env.image_digest, IMAGE_REF)
        self.assertEqual(env.environment_id, collect_cloud_environment(IMAGE_REF).environment_id)
        self.assertNotEqual(env.environment_id, collect_cloud_environment("aliyun:cn-beijing:tpl-2").environment_id)
        self.assertFalse(env.inventory_complete)
        self.assertEqual(env.package_apis, [])

    def test_platform_plan_matches_runtime_layout(self):
        plan = platform_upload_plan(service_root())
        targets = [target for _, target in plan]
        self.assertIn("/opt/alphafrog/sandbox-platform/af_dataset_loader.py", targets)
        self.assertIn("/opt/alphafrog/sandbox-platform/dataset_manifest.py", targets)
        for name in executor.PLATFORM_APP_FILES:
            self.assertIn(f"/opt/alphafrog/sandbox-platform/app/{name}", targets)
        self.assertEqual(len([t for t in targets if "/alphafrog_finance/" in t]), 5)
        for source, _ in plan:
            self.assertTrue(source.is_file(), source)

    def test_staging_prefix_is_not_reaped_at_startup(self):
        self.assertFalse(executor.STAGING_PREFIX.startswith("ws-restore-"))


if __name__ == "__main__":
    unittest.main()
