"""容器运行与安全包（app/security）：创建参数、打开与关闭的生命周期、加固参数只住在包里。

本机没有 Docker：创建参数靠断言交给 SandboxSession 的构造参数来核对（会话类打桩），
关闭时的核验函数打桩；真实容器执行留到测试泳道。
"""
from __future__ import annotations

import os
import re
import sys
import tempfile
import types
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest import mock

os.environ.setdefault("AF_SANDBOX_IMAGE", "sha256:" + "ab" * 32)
os.environ.setdefault("AF_SANDBOX_IMAGE_ALLOW_DEV_TAG", "true")

# 不真连 llm_sandbox：用桩模块占位（与 test_container_user_config 同做法）
if "llm_sandbox" not in sys.modules:
    _llm_sandbox = types.ModuleType("llm_sandbox")
    _llm_sandbox.SandboxSession = object
    sys.modules["llm_sandbox"] = _llm_sandbox
    _llm_sandbox_exceptions = types.ModuleType("llm_sandbox.exceptions")
    _llm_sandbox_exceptions.SandboxTimeoutError = TimeoutError
    sys.modules["llm_sandbox.exceptions"] = _llm_sandbox_exceptions

from app.config import SandboxConfig  # noqa: E402
from app.security import (  # noqa: E402
    ConfigurationError,
    CONTAINER_PERSISTENT_WORKSPACE_MOUNT,
    SANDBOX_WORKER_LABELS,
    TaskContainer,
    WorkspaceMount,
    build_session_kwargs,
    open_task_container,
)
from app.security import session as security_session  # noqa: E402

APP_DIR = Path(__file__).resolve().parents[1] / "app"
IDENTITY_LABELS = {
    "com.alphafrog.sandbox.store-instance": "inst-1",
    "com.alphafrog.sandbox.task-id": "11111111-1111-1111-1111-111111111111",
    "com.alphafrog.sandbox.deployment-id": "deploy-1",
    "com.alphafrog.sandbox.workspace-id": "22222222-2222-2222-2222-222222222222",
    "com.alphafrog.sandbox.workspace-generation": "3",
}


def _config(root: Path, **overrides) -> SandboxConfig:
    fields = dict(
        data_dir=root / "data",
        max_concurrency=1,
        execution_timeout_seconds=30.0,
        memory_limit="512m",
        memswap_limit="512m",
        docker_backend="docker",
        workdir=f"{root}/sandbox",
        log_level="INFO",
        sandbox_image="alphafrog-sandbox-runtime:latest",
        skip_environment_setup=True,
        preinstalled_libraries=frozenset(),
        container_max_concurrency=1,
        workspace_root=f"{root}/sandbox/runs",
        compat_input_path_enabled=True,
    )
    fields.update(overrides)
    return SandboxConfig(**fields)


class _FakeSession:
    """满足打开后非 root 约定的假会话：记录构造参数、开关次数，容器里的 id 报 10000/10001。"""

    def __init__(self, *args, **kwargs):
        self.constructor_kwargs = kwargs
        self.closed = 0
        self.close_error: Exception | None = None
        self.uid = 10000
        self.gid = 10001
        self.container_id = "a" * 64
        self.container = SimpleNamespace(
            put_archive=lambda *a, **k: None,
            exec_run=lambda *a, **k: SimpleNamespace(exit_code=0),
        )

    def open(self):
        return None

    def close(self):
        self.closed += 1
        if self.close_error is not None:
            raise self.close_error

    def execute_command(self, command: str):
        flag = command.split()[-1]
        out = {"-u": str(self.uid), "-g": str(self.gid)}.get(flag, "")
        return SimpleNamespace(exit_code=0, stdout=out, stderr="")


def _opened(testcase, config, *, session_attrs=None, expect_error=None, **kwargs):
    """用假会话走一遍 open_task_container，返回 (容器对象, 实际被构造出来的假会话)。

    expect_error 给出时断言打开过程抛出这个正则匹配的异常，此时容器对象为 None。
    """
    created: list[_FakeSession] = []

    def factory(*args, **ctor_kwargs):
        fake = _FakeSession(*args, **ctor_kwargs)
        for key, value in (session_attrs or {}).items():
            setattr(fake, key, value)
        created.append(fake)
        return fake

    with mock.patch.object(security_session, "SandboxSession", side_effect=factory):
        if expect_error is None:
            container = open_task_container(config, **kwargs)
        else:
            with testcase.assertRaisesRegex(Exception, expect_error):
                open_task_container(config, **kwargs)
            container = None
    return container, created[0]


class BuildSessionKwargsTests(unittest.TestCase):
    """创建参数是纯函数：默认值、工作区挂载、内存上限、网络开关、两道前置检查。"""

    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.root = Path(self._tmp.name)
        self.addCleanup(self._tmp.cleanup)

    def test_default_parameters_carry_the_hardening_contract(self):
        kwargs = build_session_kwargs(_config(self.root), execution_timeout=12.0)
        runtime_configs = kwargs["runtime_configs"]
        self.assertEqual(kwargs["lang"], "python")
        self.assertEqual(kwargs["execution_timeout"], 12.0)
        self.assertTrue(kwargs["skip_environment_setup"])
        self.assertEqual(runtime_configs["user"], "alphafrog-sandbox")
        self.assertEqual(runtime_configs["security_opt"], ["no-new-privileges:true"])
        self.assertEqual(runtime_configs["cap_drop"], ["ALL"])
        self.assertEqual(runtime_configs["mem_limit"], "512m")
        self.assertEqual(runtime_configs["memswap_limit"], "512m")
        self.assertEqual(runtime_configs["labels"], SANDBOX_WORKER_LABELS)
        self.assertNotIn("volumes", runtime_configs, "不带工作区的任务不挂任何目录")
        self.assertNotIn("network_disabled", runtime_configs, "网络开关默认关闭：创建参数里不出现它")

    def test_execution_timeout_falls_back_to_the_config_value(self):
        kwargs = build_session_kwargs(_config(self.root))
        self.assertEqual(kwargs["execution_timeout"], 30.0)

    def test_per_task_memory_limit_disables_swap(self):
        runtime_configs = build_session_kwargs(
            _config(self.root), memory_limit_bytes=512 * 1024 * 1024
        )["runtime_configs"]
        self.assertEqual(runtime_configs["mem_limit"], 512 * 1024 * 1024)
        self.assertEqual(runtime_configs["memswap_limit"], 512 * 1024 * 1024)

    def test_workspace_mount_binds_the_host_dir_read_write_at_the_fixed_path(self):
        mount = WorkspaceMount(host_dir=str(self.root / "ws"), labels=IDENTITY_LABELS)
        runtime_configs = build_session_kwargs(
            _config(self.root), container_labels=mount.labels, workspace_mount=mount
        )["runtime_configs"]
        self.assertEqual(
            runtime_configs["volumes"],
            {str(self.root / "ws"): {"bind": CONTAINER_PERSISTENT_WORKSPACE_MOUNT, "mode": "rw"}},
        )
        self.assertEqual(
            runtime_configs["labels"], {**SANDBOX_WORKER_LABELS, **IDENTITY_LABELS}
        )

    def test_network_switch_adds_the_docker_flag_only_when_enabled(self):
        runtime_configs = build_session_kwargs(
            _config(self.root, container_network_disabled=True)
        )["runtime_configs"]
        self.assertIs(runtime_configs["network_disabled"], True)

    def test_dynamic_environment_setup_is_rejected_before_any_container_exists(self):
        from dataclasses import replace

        config = replace(_config(self.root), skip_environment_setup=False)
        with self.assertRaises(ValueError) as raised:
            build_session_kwargs(config)
        self.assertIn("AF_SANDBOX_SKIP_ENVIRONMENT_SETUP", str(raised.exception))

    def test_more_than_one_task_per_container_is_rejected(self):
        with self.assertRaises(ConfigurationError):
            build_session_kwargs(_config(self.root, container_max_concurrency=2))


class TaskContainerOpenTests(unittest.TestCase):
    """打开：装守卫、核验身份、取出容器号；任何一步失败都先关闭再抛。"""

    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.root = Path(self._tmp.name)
        self.addCleanup(self._tmp.cleanup)
        self.config = _config(self.root)

    def test_open_installs_guards_verifies_identity_and_records_the_container_id(self):
        container, fake = _opened(self, self.config, task_id="t1")
        self.assertIs(container.session, fake)
        self.assertEqual(container.container_id, "a" * 64)
        self.assertTrue(getattr(fake.container.exec_run, "_af_no_root_guard", False))
        self.assertEqual(getattr(fake, "af_container_uid_gid"), (10000, 10001))
        self.assertEqual(fake.constructor_kwargs["runtime_configs"]["labels"], SANDBOX_WORKER_LABELS)
        self.assertEqual(fake.closed, 0)

    def test_identity_failure_closes_the_just_started_container_once(self):
        _, fake = _opened(self, self.config, session_attrs={"uid": 0}, expect_error="root", task_id="t1")
        self.assertEqual(fake.closed, 1)

    def test_guard_failure_closes_the_just_started_container_once(self):
        # 容器代理没有 exec_run 可守：约定装不上就按失败处理
        unguardable = SimpleNamespace(put_archive=lambda *a, **k: None)
        _, fake = _opened(
            self, self.config, session_attrs={"container": unguardable}, expect_error="exec_run", task_id="t1"
        )
        self.assertEqual(fake.closed, 1)

    def test_workspace_host_directory_is_prepared_before_the_container_is_created(self):
        host_dir = self.root / "ws"
        seen: list[bool] = []
        mount = WorkspaceMount(host_dir=str(host_dir), labels=IDENTITY_LABELS)
        created: list[_FakeSession] = []

        def factory(*args, **ctor_kwargs):
            # 容器被构造（也就是被创建）的那一刻，宿主机目录必须已经在
            seen.append(host_dir.is_dir())
            fake = _FakeSession(*args, **ctor_kwargs)
            created.append(fake)
            return fake

        with mock.patch.object(security_session, "SandboxSession", side_effect=factory):
            open_task_container(self.config, task_id="t1", workspace_mount=mount)
        self.assertEqual(seen, [True], "容器创建之前宿主机目录必须已经存在")
        self.assertEqual(host_dir.stat().st_mode & 0o777, 0o755)
        self.assertEqual(
            created[0].constructor_kwargs["runtime_configs"]["volumes"],
            {str(host_dir): {"bind": CONTAINER_PERSISTENT_WORKSPACE_MOUNT, "mode": "rw"}},
        )


class TaskContainerCloseTests(unittest.TestCase):
    """关闭：不带工作区直接销毁；带工作区先核验、销毁、再核验，决定能否继续用工作区。"""

    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.root = Path(self._tmp.name)
        self.addCleanup(self._tmp.cleanup)
        self.config = _config(self.root)
        self.mount = WorkspaceMount(host_dir=str(self.root / "ws"), labels=IDENTITY_LABELS)
        self.fake = _FakeSession()
        container = TaskContainer(self.config, task_id="t1", workspace_mount=self.mount)
        container.session = self.fake
        container.container_id = "a" * 64
        self.container = container
        patcher = mock.patch.object(security_session, "verify_completed_task_container", return_value=True)
        self.verify = patcher.start()
        self.addCleanup(patcher.stop)
        docker = mock.patch("app.security.containers.build_docker_client")
        self.docker = docker.start()
        self.addCleanup(docker.stop)

    def test_plain_task_destroys_the_container_without_any_verification(self):
        plain = TaskContainer(self.config, task_id="t2")
        plain.session = self.fake
        self.assertFalse(plain.close(task_result={"exit_code": 0}))
        self.assertEqual(self.fake.closed, 1)
        self.verify.assert_not_called()

    def test_workspace_task_with_a_safely_finished_script_may_continue(self):
        result = {"exit_code": 0, "workspace_script_completed_safely": True}
        self.assertTrue(self.container.close(task_result=result))
        self.assertEqual(self.fake.closed, 1)
        self.assertEqual(
            [call.kwargs.get("after_close", False) for call in self.verify.call_args_list],
            [False, True],
            "先在关闭前核验，再在关闭后核验",
        )
        for call in self.verify.call_args_list:
            self.assertEqual(call.args, ("a" * 64, IDENTITY_LABELS))

    def test_workspace_task_whose_script_did_not_finish_safely_may_not_continue(self):
        result = {"exit_code": 1, "workspace_script_completed_safely": False}
        self.assertFalse(self.container.close(task_result=result))
        self.assertEqual(self.fake.closed, 1, "容器照样销毁")
        # 脚本没有安全跑完：关闭前就不核验，结论已经是否，关闭后也不再核验
        self.verify.assert_not_called()

    def test_body_exception_still_destroys_the_container(self):
        self.assertFalse(self.container.close(task_result=None))
        self.assertEqual(self.fake.closed, 1)
        self.verify.assert_not_called()

    def test_close_failure_after_a_finished_script_only_cancels_continuation(self):
        self.fake.close_error = RuntimeError("close failed")
        result = {"exit_code": 0, "workspace_script_completed_safely": True}
        self.assertFalse(self.container.close(task_result=result))
        self.verify.assert_called_once()  # 只有关闭前那一次；关闭后不再核验

    def test_close_failure_without_a_result_propagates(self):
        self.fake.close_error = RuntimeError("close failed")
        with self.assertRaisesRegex(RuntimeError, "close failed"):
            self.container.close(task_result=None)

    def test_unopened_container_closes_to_nothing(self):
        self.assertFalse(TaskContainer(self.config, task_id="t3").close(task_result=None))


class HardeningLivesOnlyInThePackageTests(unittest.TestCase):
    """验收项：容器加固参数只出现在 app/security/ 里，执行器与端点代码只剩调用。"""

    PATTERNS = {
        "no-new-privileges": re.compile(r"no-new-privileges"),
        "cap_drop": re.compile(r"\bcap_drop\b"),
        "security_opt": re.compile(r"\bsecurity_opt\b"),
        "network_disabled": re.compile(r"\bnetwork_disabled\b"),
        "mem_limit": re.compile(r"\bmem_limit\b"),
        "SandboxSession(": re.compile(r"\bSandboxSession\("),
    }

    def test_no_hardening_parameter_outside_the_package(self):
        package_dir = APP_DIR / "security"
        offenders = []
        for path in sorted(APP_DIR.rglob("*.py")):
            if package_dir in path.parents:
                continue
            text = path.read_text(encoding="utf-8")
            for name, pattern in self.PATTERNS.items():
                if pattern.search(text):
                    offenders.append(f"{path.relative_to(APP_DIR)}:{name}")
        self.assertEqual(offenders, [], "加固参数只能由 app/security 生成")


class TrunkCallsThePackageOnceTests(unittest.TestCase):
    """执行器主干 run_in_sandbox：只调用一次 open_task_container，结束时调用一次 close。"""

    def setUp(self):
        self._tmp = tempfile.TemporaryDirectory()
        self.root = Path(self._tmp.name)
        self.addCleanup(self._tmp.cleanup)
        from app import sandbox_runner

        self.runner = sandbox_runner
        self.config = _config(self.root)
        self.body_result = {"exit_code": 0, "stdout": "", "stderr": "", "dataset_dir": "/d",
                            "timings": {}, "container_id": "a" * 64}
        # 主干对会话只做两件事：工作区任务的写探针与挂载日志（都走 execute_command）
        fake_session = SimpleNamespace(
            execute_command=lambda command: SimpleNamespace(exit_code=0, stdout="", stderr=""),
        )
        self.fake_container = SimpleNamespace(
            session=fake_session,
            container_id="a" * 64,
            close=mock.Mock(return_value=False),
        )
        for patcher in (
            mock.patch.object(self.runner, "open_task_container", return_value=self.fake_container),
            mock.patch.object(self.runner, "initialize_runtime_environment", return_value=None),
            mock.patch.object(self.runner, "run_in_open_session", return_value=self.body_result),
        ):
            patcher.start()
            self.addCleanup(patcher.stop)

    def run_task(self, **kwargs):
        # V1.5 需求 02 第七步：run_in_sandbox 只收 dataset_ids 一个清单。
        return self.runner.run_in_sandbox(
            self.config, "t1", ["ds1"], "print(1)", None, None, **kwargs
        )

    def test_one_open_and_one_close_per_task(self):
        result = self.run_task(memory_limit_bytes=256 * 1024 * 1024)
        self.runner.open_task_container.assert_called_once()
        call = self.runner.open_task_container.call_args
        self.assertEqual(call.kwargs["task_id"], "t1")
        self.assertEqual(call.kwargs["memory_limit_bytes"], 256 * 1024 * 1024)
        self.assertEqual(call.kwargs["execution_timeout"], 30.0)
        self.assertIsNone(call.kwargs.get("workspace_mount"))
        self.fake_container.close.assert_called_once_with(task_result=self.body_result)
        self.assertFalse(result["workspace_safe_to_continue"])
        self.assertIsInstance(result["timings"]["container_create_ms"], int)

    def test_workspace_task_hands_its_mount_to_the_package_and_takes_back_the_continuation_flag(self):
        mount = WorkspaceMount(host_dir=str(self.root / "ws"), labels=IDENTITY_LABELS)
        self.fake_container.close.return_value = True
        result = self.run_task(workspace_mount=mount)
        call = self.runner.open_task_container.call_args
        self.assertIs(call.kwargs["workspace_mount"], mount)
        self.assertTrue(result["workspace_safe_to_continue"])

    def test_body_exception_still_closes_the_container(self):
        self.runner.run_in_open_session.side_effect = RuntimeError("body failed")
        with self.assertRaisesRegex(RuntimeError, "body failed"):
            self.run_task()
        self.fake_container.close.assert_called_once_with(task_result=None)


if __name__ == "__main__":
    unittest.main()
