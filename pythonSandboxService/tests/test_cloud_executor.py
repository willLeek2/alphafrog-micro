"""阿里云沙箱执行器的单元测试（开发包用替身，不联网）。

覆盖：
- 沙箱创建后立即回调落库；创建沙箱之前的输入体积复核（超限则不创建沙箱）；
- 初始化：按编号复用或新建执行用户（getent / useradd / usermod）、探测解释器、
  建目录、平台脚本以 root 两层上传、整体赋权、平台目录只读，以及各步的先后顺序；
- 工作区上行同步：过滤规则、上限、远端建目录分批、上传途中收到取消就停下；
- 下行同步：包装器安全完成才同步（取消或崩溃则跳过）、同名文件与目录互相替代、
  指向宿主机其他位置的符号链接被替换成常规文件、变空的子目录删除、越界条目拒绝、
  符号链接与特殊文件跳过、超限时整任务失败且不碰宿主机目录、中途出错也规范属主
  并清理暂存目录；
- 复用 run_in_open_session 时传入的三个云端钩子；冻结的镜像引用决定模板；
- finally 里销毁沙箱。
"""

from __future__ import annotations

import os
import sys
import tempfile
import types
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest.mock import MagicMock, patch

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

from app.cloud import executor  # noqa: E402
from app.cloud.executor import (  # noqa: E402
    CLOUD_WORKSPACE_PATH,
    CloudWorkspaceTooLargeError,
    InputTooLargeForCloudError,
    collect_cloud_environment,
    dataset_source_paths,
    parse_child_user,
    platform_upload_plan,
    run_in_cloud_sandbox,
    service_root,
)
from app.cloud.session import CloudSession  # noqa: E402
from app.cloud.settings import CloudSettings  # noqa: E402
from app.config import SandboxConfig  # noqa: E402
from app.providers.aliyun import CloudSandboxError, CommandOutcome, RemoteEntry  # noqa: E402
from app.sandbox_runner import _resolve_wrapper_interpreter  # noqa: E402
from app.security.containers import WorkspaceMount  # noqa: E402

MB = 1024 * 1024
KB = 1024
IMAGE_REF = "aliyun:cn-beijing:tpl-1"
INTERPRETER = "/usr/local/bin/python3"
PLATFORM_DIR = "/opt/alphafrog/sandbox-platform"


def _config(**overrides) -> SandboxConfig:
    base = dict(
        data_dir=Path(tempfile.gettempdir()) / "af-cloud-exec-data",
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
    """记录调用顺序的开发包替身；``remote_files`` 模拟云沙箱 /sandbox 下的常规文件。

    ``run_command`` 按命令内容模拟这台「机器」的应答：
    - ``getent passwd <uid>``：``existing_users`` 里有该编号就回答那一行，否则非零；
    - ``command -v python3 || command -v python``：回答 ``interpreter``（空串表示没有）；
    - ``test "$(id -g <user>)" = <gid>``：``wrong_primary_group`` 为真时非零；
    - ``fail_on`` 里的子串出现在命令里就按给定退出码失败（模拟某一步出错）。

    ``list_overrides`` 给某个目录额外塞目录项（符号链接、特殊文件、越界条目）；
    ``symlinked_dirs`` 里的目录当作符号链接的目标：其中的文件不会自动出现在列目录
    结果里，只有 ``list_overrides`` 里给的目录项代表它。
    ``events`` 按发生顺序记录 create / write / command / list / read / kill。
    """

    def __init__(self, sandbox_id="sbx-0001"):
        self.id = sandbox_id
        self.created = []
        self.killed = []
        self.commands = []
        self.writes = []
        self.reads = []
        self.events = []
        self.remote_files: dict[str, bytes] = {}
        self.size_override: dict[str, int] = {}
        self.list_overrides: dict[str, list] = {}
        self.symlinked_dirs: set[str] = set()
        self.existing_users: dict[int, str] = {}
        self.wrong_primary_group = False
        self.interpreter = INTERPRETER
        self.fail_on: dict[str, int] = {}
        self.handle = SimpleNamespace(sandbox_id=sandbox_id)

    def create(self, **kwargs):
        self.created.append(kwargs)
        self.events.append(("create", kwargs.get("template")))
        return self.handle

    def sandbox_id(self, handle):
        return self.id

    def kill(self, sandbox_id):
        self.killed.append(sandbox_id)
        self.events.append(("kill", sandbox_id))
        return True

    def run_command(self, handle, command, *, cwd=None, envs=None, user=None, timeout=None, request_timeout=None):
        self.commands.append((command, user))
        self.events.append(("command", command))
        for marker, code in self.fail_on.items():
            if marker in command:
                return CommandOutcome(code, "", f"{marker}: simulated failure")
        if "getent passwd" in command:
            uid = int(command.rsplit(" ", 1)[1])
            if uid in self.existing_users:
                name = self.existing_users[uid]
                return CommandOutcome(0, f"{name}:x:{uid}:10001::/sandbox:/sbin/nologin\n", "")
            return CommandOutcome(2, "", "")
        if "command -v python3" in command:
            if self.interpreter:
                return CommandOutcome(0, self.interpreter + "\n", "")
            return CommandOutcome(1, "", "")
        if 'test "$(id -g' in command:
            return CommandOutcome(1, "", "") if self.wrong_primary_group else CommandOutcome(0, "", "")
        return CommandOutcome(0, "", "")

    def write_file(self, handle, path, data, *, user=None):
        self.writes.append((path, user))
        self.events.append(("write", path))
        self.remote_files[path] = data

    def read_file(self, handle, path, *, user=None):
        self.reads.append(path)
        self.events.append(("read", path))
        return self.remote_files[path]

    def list_dir(self, handle, path, *, user=None):
        self.events.append(("list", path))
        prefix = path.rstrip("/") + "/"
        children: dict[str, str] = {}
        for key in self.remote_files:
            if key.startswith(prefix) and not any(key.startswith(link + "/") for link in self.symlinked_dirs):
                rest = key[len(prefix):]
                name = rest.split("/", 1)[0]
                children[name] = rest
        entries = []
        for name, rest in children.items():
            full = prefix + name
            if "/" in rest:
                entries.append(RemoteEntry(name=name, path=full, is_dir=True, is_regular_file=False, size=0))
            else:
                entries.append(
                    RemoteEntry(
                        name=name,
                        path=full,
                        is_dir=False,
                        is_regular_file=True,
                        size=self.size_override.get(full, len(self.remote_files[full])),
                    )
                )
        return entries + list(self.list_overrides.get(path.rstrip("/"), []))

    # helpers for assertions
    def commands_with(self, fragment: str) -> list:
        return [command for command, _ in self.commands if fragment in command]

    def event_index(self, kind: str, fragment: str) -> int:
        for index, event in enumerate(self.events):
            if event[0] == kind and fragment in str(event[1]):
                return index
        self.fail(f"no {kind} event containing {fragment!r} in {[e[0] for e in self.events]}")
        raise AssertionError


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
        config = overrides.pop("config", None) or _config()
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
            outcome = run_in_cloud_sandbox(config, "task-1", [], "print(1)", None, 30.0, **kwargs)
        self.outcome = outcome
        return outcome

    def _mount(self) -> WorkspaceMount:
        return WorkspaceMount(host_dir=str(self.host_dir), labels={})

    def _workspace_writes(self) -> set:
        return {path for path, _ in self.client.writes if path.startswith(CLOUD_WORKSPACE_PATH + "/")}

    def _staging_left(self) -> bool:
        return any(name.startswith("cloud-sync-") for name in os.listdir(self.workspace_root))


class HappyPathTest(_Base):
    def test_full_flow_with_workspace(self):
        result = self._run(self._mount())
        # 创建参数：存活上限 = 任务超时 + 余量；环境变量带运行环境文件位置；模板来自机器配置。
        self.assertEqual(self.client.created[0]["timeout_seconds"], 30 + executor.SANDBOX_LIFETIME_MARGIN_SECONDS)
        self.assertEqual(self.client.created[0]["metadata"]["taskId"], "task-1")
        self.assertEqual(self.client.created[0]["envs"], {"AF_RUNTIME_ENVIRONMENT_FILE": "/sandbox/runtime-environment.json"})
        self.assertEqual(self.client.created[0]["template"], "tpl-1")
        self.assertEqual(self.recorded, ["sbx-0001"], "sandbox id is recorded right after create")
        commands = [command for command, _ in self.client.commands]
        users = [user for _, user in self.client.commands]
        # 初始化命令：按编号查组、查用户、新建用户（家目录在 /sandbox）、核对编号、探测解释器、
        # 建目录、整体赋权、平台目录只读；全部以 root 执行。
        self.assertTrue(any("getent group 10001 >/dev/null 2>&1 || groupadd -g 10001 alphafrog-sandbox" in c for c in commands))
        self.assertIn("getent passwd 10000", commands)
        self.assertTrue(any("useradd -u 10000 -g 10001 -d /sandbox -M -s /sbin/nologin alphafrog-sandbox" in c for c in commands))
        self.assertTrue(any('test "$(id -u alphafrog-sandbox)" = 10000 && test "$(id -g alphafrog-sandbox)" = 10001' in c for c in commands))
        self.assertTrue(any(f"mkdir -p /sandbox/alphafrog-task-control /sandbox/runs /sandbox/workspace /sandbox/input {PLATFORM_DIR}/app {PLATFORM_DIR}/alphafrog_finance" == c for c in commands))
        self.assertTrue(any("chown -R root:root /opt/alphafrog/sandbox-platform && chmod -R u=rwX,go=rX /opt/alphafrog/sandbox-platform" in c for c in commands))
        self.assertEqual(users[0], "root")
        # 平台脚本两层结构：顶层 2 个 + app/ 5 个 + 金融包源码，全部以 root 写入。
        plan = platform_upload_plan(service_root())
        platform_writes = [(path, user) for path, user in self.client.writes if path.startswith(PLATFORM_DIR + "/")]
        self.assertEqual(sorted(path for path, _ in platform_writes), sorted(target for _, target in plan))
        self.assertEqual({user for _, user in platform_writes}, {"root"})
        self.assertIn(f"{PLATFORM_DIR}/app/bounded_exec_wrapper.py", self.client.remote_files)
        self.assertIn(f"{PLATFORM_DIR}/af_dataset_loader.py", self.client.remote_files)
        self.assertTrue(any(path.startswith(f"{PLATFORM_DIR}/alphafrog_finance/") for path in self.client.remote_files))
        # 上行同步：过滤 .env、tmp/、*.log、符号链接；以执行用户写入；远端先建目录。
        self.assertEqual(
            self._workspace_writes(),
            {f"{CLOUD_WORKSPACE_PATH}/note.py", f"{CLOUD_WORKSPACE_PATH}/sub/data.csv"},
        )
        self.assertEqual({user for path, user in self.client.writes if path.startswith(CLOUD_WORKSPACE_PATH)}, {"alphafrog-sandbox"})
        self.assertIn(f"mkdir -p {CLOUD_WORKSPACE_PATH}/sub", commands)
        self.assertIn((f"mkdir -p {CLOUD_WORKSPACE_PATH}/sub", "alphafrog-sandbox"), self.client.commands)
        # 写入探测与运行环境文件。
        self.assertTrue(any(c.startswith("touch /sandbox/workspace/.af-write-probe-") for c in commands))
        self.assertIn("/sandbox/runtime-environment.json", self.client.remote_files)
        # 先后顺序：回调落库 → 查组 → 查用户 → 建用户 → 核对编号 → 探测解释器 → 建目录 →
        # 平台脚本 → 第一次整体赋权 → 平台目录只读 → 工作区建目录 → 工作区上传 →
        # 上传后再整体赋权 → 写入探测 → 运行环境文件 → 列目录 → 读文件 → 销毁。
        events = self.client.events
        recorded_at = next(i for i, e in enumerate(events) if e[0] == "create")
        self.assertEqual(self.recorded, ["sbx-0001"])
        order = [
            self.client.event_index("command", "getent group 10001"),
            self.client.event_index("command", "getent passwd 10000"),
            self.client.event_index("command", "useradd -u 10000"),
            self.client.event_index("command", 'test "$(id -u alphafrog-sandbox)"'),
            self.client.event_index("command", "command -v python3"),
            self.client.event_index("command", "mkdir -p /sandbox/alphafrog-task-control"),
            self.client.event_index("write", f"{PLATFORM_DIR}/af_dataset_loader.py"),
            self.client.event_index("command", "chown -R 10000:10001 /sandbox"),
            self.client.event_index("command", f"chown -R root:root {PLATFORM_DIR}"),
            self.client.event_index("command", f"mkdir -p {CLOUD_WORKSPACE_PATH}/sub"),
            self.client.event_index("write", f"{CLOUD_WORKSPACE_PATH}/note.py"),
            [i for i, e in enumerate(events) if e == ("command", "chown -R 10000:10001 /sandbox")][1],
            self.client.event_index("command", "touch /sandbox/workspace/.af-write-probe-"),
            self.client.event_index("write", "/sandbox/runtime-environment.json"),
            self.client.event_index("list", CLOUD_WORKSPACE_PATH),
            self.client.event_index("read", f"{CLOUD_WORKSPACE_PATH}/note.py"),
            self.client.event_index("kill", "sbx-0001"),
        ]
        self.assertEqual(order, sorted(order), f"init/upload steps out of order: {events}")
        self.assertLess(recorded_at, order[0], "sandbox id recorded before any init command")
        # run_in_open_session 收到的三个云端钩子、沙箱编号与探测到的解释器。
        call = self.runner.call_args
        self.assertEqual(call.kwargs["container_id"], "sbx-0001")
        self.assertEqual(call.kwargs["persistent_workspace"], CLOUD_WORKSPACE_PATH)
        self.assertEqual(call.args[1].probed_python_executable, INTERPRETER)
        self.assertFalse(call.kwargs["oom_check"]("sbx-0001"))
        self.assertEqual(call.kwargs["environment_collector"](container_id="sbx-0001", session=None).image_digest, IMAGE_REF)
        with self.assertRaises(NotImplementedError):
            call.kwargs["sampler_factory"]("sbx-0001")()
        # 下行同步把云端变化镜像回宿主机：内容相同的文件不改写。
        self.assertEqual((self.host_dir / "note.py").read_bytes(), b"print('v1')")
        self.assertTrue(result["workspace_safe_to_continue"])
        self.assertEqual(result["container_id"], "sbx-0001")
        self.assertEqual(result["timings"]["cloud_sync"]["uploaded_files"], 2)
        self.assertIn("init_total_ms", result["timings"])
        self.assertEqual(self.client.killed, ["sbx-0001"])
        self.assertFalse(self._staging_left(), "staging removed")

    def test_download_applies_new_changed_and_deleted_files(self):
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

        result = self._run(self._mount(), script=user_script)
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

    def test_download_replaces_same_name_file_and_directory_both_ways(self):
        # 宿主机：a 是文件、b/ 是目录；云端：a/ 是目录、b 是文件。
        (self.host_dir / "a").write_bytes(b"old-a")
        (self.host_dir / "b").mkdir()
        (self.host_dir / "b" / "y").write_bytes(b"old-by")

        def user_script():
            self.client.remote_files[f"{CLOUD_WORKSPACE_PATH}/a/x"] = b"new-ax"
            self.client.remote_files[f"{CLOUD_WORKSPACE_PATH}/b"] = b"new-b"
            return _result()

        self._run(self._mount(), script=user_script)
        self.assertTrue((self.host_dir / "a").is_dir())
        self.assertEqual((self.host_dir / "a" / "x").read_bytes(), b"new-ax")
        self.assertTrue((self.host_dir / "b").is_file())
        self.assertEqual((self.host_dir / "b").read_bytes(), b"new-b")
        self.assertFalse((self.host_dir / "b" / "y").exists())

    def test_download_replaces_host_symlink_with_regular_file(self):
        def user_script():
            self.client.remote_files[f"{CLOUD_WORKSPACE_PATH}/hosts_link"] = b"plain"
            return _result()

        hosts_before = Path("/etc/hosts").read_bytes()
        self._run(self._mount(), script=user_script)
        target = self.host_dir / "hosts_link"
        self.assertFalse(target.is_symlink())
        self.assertEqual(target.read_bytes(), b"plain")
        self.assertEqual(Path("/etc/hosts").read_bytes(), hosts_before, "the link target is never written through")

    def test_download_removes_emptied_in_scope_directories_only(self):
        def user_script():
            del self.client.remote_files[f"{CLOUD_WORKSPACE_PATH}/sub/data.csv"]
            return _result()

        self._run(self._mount(), script=user_script)
        self.assertFalse((self.host_dir / "sub").exists(), "directory emptied on the cloud is removed on the host")
        self.assertTrue((self.host_dir / "tmp").exists(), "excluded directories are never removed")

    def test_cancel_observed_skips_download(self):
        def cancelled_script():
            self.client.remote_files[f"{CLOUD_WORKSPACE_PATH}/result.csv"] = b"partial"
            return _result(cancel_observed=True, workspace_script_completed_safely=False, exit_reason="CANCELED")

        result = self._run(self._mount(), script=cancelled_script)
        self.assertFalse((self.host_dir / "result.csv").exists())
        self.assertFalse(result["workspace_safe_to_continue"])
        self.assertEqual(self.client.reads, [], "nothing downloaded")

    def test_wrapper_crash_skips_download(self):
        result = self._run(self._mount(), result=_result(workspace_script_completed_safely=False))
        self.assertFalse(result["workspace_safe_to_continue"])
        self.assertEqual(self.client.reads, [])

    def test_user_script_nonzero_exit_still_downloads(self):
        def failing_script():
            self.client.remote_files[f"{CLOUD_WORKSPACE_PATH}/out.txt"] = b"x"
            return _result(exit_code=1)

        result = self._run(self._mount(), script=failing_script)
        self.assertTrue((self.host_dir / "out.txt").exists())
        self.assertTrue(result["workspace_safe_to_continue"])

    def test_existing_user_with_the_same_uid_is_reused_and_primary_group_fixed(self):
        self.client.existing_users = {10000: "somebody"}
        self._run(self._mount())
        commands = [command for command, _ in self.client.commands]
        self.assertEqual([c for c in commands if "useradd" in c], [], "no new user when the uid already exists")
        self.assertTrue(any('test "$(id -g somebody)" = 10001 || usermod -g 10001 somebody' in c for c in commands))
        self.assertTrue(any("chown -R 10000:10001 /sandbox" == c for c in commands))
        self.assertEqual({user for path, user in self.client.writes if path.startswith(CLOUD_WORKSPACE_PATH)}, {"somebody"})
        self.assertEqual(self.runner.call_args.args[1].command_user, "somebody")

    def test_child_user_spec_forms(self):
        self.assertEqual(parse_child_user(None), ("alphafrog-sandbox", 10000, 10001))
        self.assertEqual(parse_child_user("  "), ("alphafrog-sandbox", 10000, 10001))
        self.assertEqual(parse_child_user("10000"), ("alphafrog-sandbox", 10000, 10001))
        self.assertEqual(parse_child_user("2000:2000"), ("alphafrog-sandbox", 2000, 2000))
        self.assertEqual(parse_child_user("2000:"), ("alphafrog-sandbox", 2000, 10001))
        self.assertEqual(parse_child_user("ubuntu"), ("ubuntu", 10000, 10001))
        # 编号与主组由配置决定：查组、建用户、赋权都用解析出的数值。
        self._run(self._mount(), config=_config(container_user="2000:2000"))
        commands = [command for command, _ in self.client.commands]
        self.assertTrue(any("getent group 2000 >/dev/null 2>&1 || groupadd -g 2000 alphafrog-sandbox" in c for c in commands))
        self.assertIn("getent passwd 2000", commands)
        self.assertTrue(any("useradd -u 2000 -g 2000 -d /sandbox -M -s /sbin/nologin alphafrog-sandbox" in c for c in commands))
        self.assertEqual(commands.count("chown -R 2000:2000 /sandbox"), 2, "once after platform upload, once after workspace upload")
        # 名字写法：用户名变了，编号不变。
        self.client = FakeSandboxClient()
        self._run(None, config=_config(container_user="ubuntu"))
        commands = [command for command, _ in self.client.commands]
        self.assertTrue(any("groupadd -g 10001 ubuntu" in c for c in commands))
        self.assertTrue(any("useradd -u 10000 -g 10001 -d /sandbox -M -s /sbin/nologin ubuntu" in c for c in commands))
        self.assertEqual(self.runner.call_args.args[1].command_user, "ubuntu")

    def test_wrapper_uses_the_probed_interpreter_regardless_of_environment_setup_flag(self):
        # 本地规则：不做环境准备时包装器用 PATH 里的 python（本地会话没有这个属性，规则不变）；
        # 云沙箱没有这个保证，探测到的绝对路径优先，两种配置下都一样，且不再发探测命令。
        cloud_session = CloudSession(FakeSandboxClient(), object(), sandbox_id="sbx-1", command_user="u")
        cloud_session.probed_python_executable = INTERPRETER
        self.assertEqual(_resolve_wrapper_interpreter(cloud_session, _config(), "task-1"), INTERPRETER)
        self.assertEqual(_resolve_wrapper_interpreter(cloud_session, _config(skip_environment_setup=False), "task-1"), INTERPRETER)
        self.assertEqual(cloud_session._client.commands, [])
        self.assertEqual(_resolve_wrapper_interpreter(SimpleNamespace(), _config(), "task-1"), "python")
        # 没有解释器、或探测结果不是绝对路径：任务失败、沙箱销毁、沙箱编号已落库、工作区不上传。
        for interpreter in ("", "python3"):
            with self.subTest(interpreter=interpreter):
                client = FakeSandboxClient()
                client.interpreter = interpreter
                recorded = []
                with self.assertRaises(CloudSandboxError) as raised:
                    self._run(self._mount(), client=client, on_sandbox_created=recorded.append)
                self.assertIn("no python interpreter", str(raised.exception))
                self.assertEqual(recorded, ["sbx-0001"])
                self.assertEqual(client.killed, ["sbx-0001"])
                self.assertFalse(any(path.startswith(CLOUD_WORKSPACE_PATH) for path, _ in client.writes))

    def test_init_step_failure_reports_the_step_and_destroys_the_sandbox(self):
        self.client.fail_on = {"useradd": 4}
        with self.assertRaises(CloudSandboxError) as raised:
            self._run(self._mount())
        message = str(raised.exception)
        self.assertIn("cloud step 'useradd' failed", message)
        self.assertIn("exit_code=4", message)
        self.assertIn("simulated failure", message)
        self.assertEqual(self.recorded, ["sbx-0001"])
        self.assertEqual(self.client.killed, ["sbx-0001"])
        self.runner.assert_not_called()

    def test_upload_stops_once_cancel_is_requested(self):
        handle = MagicMock()
        handle.stop_requested.side_effect = [False, True, True, True]
        with patch("app.cancel_registry.registry") as registry:
            registry.get.return_value = handle
            result = self._run(self._mount())
        registry.get.assert_called_with("task-1")
        self.assertEqual(self._workspace_writes(), {f"{CLOUD_WORKSPACE_PATH}/note.py"})
        self.assertEqual(result["timings"]["cloud_sync"]["uploaded_files"], 1)
        self.runner.assert_called()

    def test_remote_directories_are_created_in_batches(self):
        for index in range(450):
            (self.host_dir / f"d{index:03d}").mkdir()
            (self.host_dir / f"d{index:03d}" / "f.txt").write_bytes(b"x")
        self._run(self._mount())
        mkdirs = [command for command, _ in self.client.commands if command.startswith(f"mkdir -p {CLOUD_WORKSPACE_PATH}/")]
        self.assertEqual([command.count(f"{CLOUD_WORKSPACE_PATH}/") for command in mkdirs], [200, 200, 51])
        self.assertEqual(len(self._workspace_writes()), 452)

    def test_frozen_image_ref_selects_template_and_environment_snapshot(self):
        self._run(self._mount(), runtime_image_ref="aliyun:cn-beijing:tpl-9")
        self.assertEqual(self.client.created[0]["template"], "tpl-9")
        self.assertEqual(self.runner.call_args.kwargs["environment_collector"](container_id="sbx-0001", session=None).image_digest, "aliyun:cn-beijing:tpl-9")
        with self.assertRaises(ValueError):
            self._run(self._mount(), runtime_image_ref="not-a-cloud-ref")
        self.assertEqual(len(self.client.created), 1, "invalid ref refused before create")


class FailureHandlingTest(_Base):
    def test_download_over_limit_fails_the_task_without_touching_host(self):
        mount = self._mount()
        self._run(mount)
        self.client.remote_files[f"{CLOUD_WORKSPACE_PATH}/big.bin"] = b"0" * 10
        self.client.size_override[f"{CLOUD_WORKSPACE_PATH}/big.bin"] = 31 * MB
        with patch.object(executor, "_normalize_ownership") as normalize, self.assertRaises(CloudWorkspaceTooLargeError):
            self._run(mount)
        normalize.assert_not_called()
        self.assertFalse((self.host_dir / "big.bin").exists())
        self.assertFalse(self._staging_left())
        self.assertEqual(self.client.killed, ["sbx-0001", "sbx-0001"])

    def test_download_entry_count_over_limit_fails(self):
        for index in range(3):
            self.client.remote_files[f"{CLOUD_WORKSPACE_PATH}/f{index}.bin"] = b"x"
        with self.assertRaises(CloudWorkspaceTooLargeError):
            self._run(self._mount(), archive_limits={"archiveMaxEntries": 2})
        self.assertFalse((self.host_dir / "f0.bin").exists())
        self.assertEqual(self.client.reads, [], "limit checked while listing, nothing read")

    def test_download_rejects_entries_outside_the_workspace_root(self):
        for bad in (
            RemoteEntry(name="..", path=f"{CLOUD_WORKSPACE_PATH}/..", is_dir=False, is_regular_file=True, size=1),
            RemoteEntry(name="etc", path="/etc/passwd", is_dir=False, is_regular_file=True, size=1),
            RemoteEntry(name="", path=CLOUD_WORKSPACE_PATH, is_dir=False, is_regular_file=True, size=1),
            RemoteEntry(name="x", path=f"{CLOUD_WORKSPACE_PATH}/../x", is_dir=True, is_regular_file=False, size=0),
        ):
            with self.subTest(path=bad.path):
                self.client.list_overrides[CLOUD_WORKSPACE_PATH] = [bad]
                with self.assertRaises(CloudSandboxError):
                    self._run(self._mount())
                self.assertEqual(self.client.reads, [])
                self.assertEqual((self.host_dir / "note.py").read_bytes(), b"print('v1')")
                self.assertEqual(self.client.killed, ["sbx-0001"])
                self.client = FakeSandboxClient()

    def test_download_skips_symlinks_and_special_entries(self):
        skipped = [
            RemoteEntry(name="link", path=f"{CLOUD_WORKSPACE_PATH}/link", is_dir=False, is_regular_file=False, size=0),
            RemoteEntry(name="dirlink", path=f"{CLOUD_WORKSPACE_PATH}/dirlink", is_dir=False, is_regular_file=False, size=0),
            RemoteEntry(name="pipe", path=f"{CLOUD_WORKSPACE_PATH}/pipe", is_dir=False, is_regular_file=False, size=0),
        ]
        self.client.list_overrides[CLOUD_WORKSPACE_PATH] = skipped
        # 目录链接指向的目录里有文件：不递归进去、不读。
        self.client.symlinked_dirs = {f"{CLOUD_WORKSPACE_PATH}/dirlink"}
        self.client.remote_files[f"{CLOUD_WORKSPACE_PATH}/dirlink/secret"] = b"s"
        with self.assertLogs(executor.logger, level="INFO") as logs:
            self._run(self._mount())
        self.assertEqual(self.client.reads, [f"{CLOUD_WORKSPACE_PATH}/note.py", f"{CLOUD_WORKSPACE_PATH}/sub/data.csv"])
        self.assertNotIn(f"{CLOUD_WORKSPACE_PATH}/dirlink", [path for kind, path in self.client.events if kind == "list"])
        for entry in skipped:
            self.assertFalse((self.host_dir / entry.name).exists())
        self.assertEqual(sum("CLOUD_WORKSPACE_ENTRY_SKIPPED" in line for line in logs.output), 3)

    def test_download_apply_failure_still_normalizes_ownership_and_removes_staging(self):
        def user_script():
            self.client.remote_files[f"{CLOUD_WORKSPACE_PATH}/result.csv"] = b"r\n"
            return _result()

        with patch.object(executor, "_normalize_ownership") as normalize, patch.object(
            executor.os, "replace", side_effect=OSError("disk full")
        ), self.assertRaises(OSError):
            self._run(self._mount(), script=user_script)
        normalize.assert_called_once_with(self.host_dir)
        self.assertFalse((self.host_dir / "result.csv").exists())
        self.assertFalse(any(".cloud-tmp-" in name for name in os.listdir(self.host_dir)), "half-written temp file removed")
        self.assertFalse(self._staging_left())
        self.assertEqual(self.client.killed, ["sbx-0001"])

    def test_upload_over_limit_is_refused_before_the_sandbox_is_created(self):
        (self.host_dir / "big.bin").write_bytes(b"0" * (20 * KB))
        with self.assertRaises(InputTooLargeForCloudError) as raised:
            self._run(self._mount(), cloud_settings=_settings(upload_max_bytes=16 * KB))
        self.assertIn("big.bin", str(raised.exception))
        self.assertEqual(self.client.created, [], "no sandbox created")
        self.assertEqual(self.recorded, [])
        self.assertEqual(self.client.killed, [])
        self.assertEqual(self.client.writes, [])
        self.runner.assert_not_called()

    def test_workspace_entry_count_over_limit_is_refused_before_create(self):
        for index in range(3):
            (self.host_dir / f"f{index}.bin").write_bytes(b"x")
        with self.assertRaises(InputTooLargeForCloudError) as raised:
            self._run(self._mount(), archive_limits={"archiveMaxEntries": 4})
        self.assertIn("files", str(raised.exception))
        self.assertEqual(self.client.created, [])

    def test_dataset_file_over_limit_is_refused_before_create(self):
        data_dir = self.tmp / "data"
        data_dir.mkdir()
        big = data_dir / "big.csv"
        big.write_bytes(b"0" * (20 * KB))
        csv_text = f"agent_run_dataset_id,dataset_file_path,from_ts_code,source_path\n1,/sandbox/input/big.csv,,{big}\n"
        with self.assertRaises(InputTooLargeForCloudError) as raised:
            self._run(self._mount(), paths_dataset_csv=csv_text, cloud_settings=_settings(upload_max_bytes=16 * KB))
        self.assertIn("big.csv", str(raised.exception))
        self.assertEqual(self.client.created, [])

    def test_dataset_source_paths_survive_a_broken_manifest(self):
        data_dir = self.tmp / "data"
        (data_dir / "ds-broken").mkdir(parents=True)
        (data_dir / "ds-broken" / "ds-broken.manifest.json").write_text("{not json")
        (data_dir / "ds-broken" / "a.csv").write_bytes(b"a")
        # 清单解析失败时退回原始编号：预检不因此报错，仍能数到目录里的文件。
        paths = dataset_source_paths(_config(data_dir=data_dir), ["ds-broken"], None)
        self.assertEqual([p.name for p in paths], ["a.csv", "ds-broken.manifest.json"])
        # 不存在的数据集与空白 CSV 都按「没有文件」处理。
        self.assertEqual(dataset_source_paths(_config(data_dir=data_dir), ["missing"], None), [])
        self.assertEqual(dataset_source_paths(_config(data_dir=data_dir), ["ds-broken"], "   "), [p for p in paths])

    def test_missing_output_limits_is_refused_before_create(self):
        with self.assertRaises(ValueError):
            self._run(self._mount(), effective_output_limits=None)
        self.assertEqual(self.client.created, [])

    def test_no_workspace_mount_means_no_sync(self):
        result = self._run(None)
        self.assertFalse(result["workspace_safe_to_continue"])
        self.assertEqual(self._workspace_writes(), set())
        self.assertEqual(self.runner.call_args.kwargs["persistent_workspace"], None)
        self.assertEqual(self.client.reads, [])
        self.assertEqual([c for c, _ in self.client.commands if c.startswith(f"mkdir -p {CLOUD_WORKSPACE_PATH}/")], [])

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
        self.assertIn(f"{PLATFORM_DIR}/af_dataset_loader.py", targets)
        self.assertIn(f"{PLATFORM_DIR}/dataset_manifest.py", targets)
        for name in executor.PLATFORM_APP_FILES:
            self.assertIn(f"{PLATFORM_DIR}/app/{name}", targets)
        self.assertEqual(len([t for t in targets if "/alphafrog_finance/" in t]), 5)
        for source, _ in plan:
            self.assertTrue(source.is_file(), source)

    def test_staging_prefix_is_not_reaped_at_startup(self):
        self.assertFalse(executor.STAGING_PREFIX.startswith("ws-restore-"))


if __name__ == "__main__":
    unittest.main()
