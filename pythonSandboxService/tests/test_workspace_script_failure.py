"""普通脚本失败后同盘修正，以及失联标脏的回归测试（PostgreSQL 存储版）。

真实包装器作为本机子进程运行；Docker 身份查询和会话由替身承担，
不连接 Docker。容器停止/OOM 的真实远端行为仍需另行验收。

需要数据库：环境变量 AF_SANDBOX_STORE_TEST_DSN 指向测试库时，需要存储的
测试类才会运行；未设置时整类跳过。

与改造前（本地文件存储）相比有两处有意的行为差异，本文件按新语义钉死：

1. 执行器写终态一律正常释放工作区：成功、普通失败、超时、OOM、未知退出码、
   取消都不再标脏磁盘；工作区只有在持有任务的租约到期（store.expire_leases，
   持有实例失联）时才标脏，标脏时同盘排队任务一并记失败；
2. 改造前「可信停止证明」的判断挪到了执行器的输出：run_in_sandbox 返回的
   workspace_safe_to_continue 标志只在「关闭成功且关闭后容器身份核验通过」时
   为 True，但服务层不再把它喂给存储包——它只是执行器自己的观察结果。
"""
from __future__ import annotations

import asyncio
import json
import os
import sys
import tempfile
import types
import unittest
import uuid
from pathlib import Path
from types import SimpleNamespace
from unittest import mock

# 存储包基类会连带导入 app.main（进而导入沙箱执行器），先准备好镜像环境变量
# 和 llm_sandbox 替身模块，再导入任何 app 代码。
os.environ.setdefault(
    "AF_SANDBOX_IMAGE",
    "sha256:" + "a" * 64,
)
os.environ.setdefault("AF_SANDBOX_IMAGE_ALLOW_DEV_TAG", "true")

llm_sandbox = types.ModuleType("llm_sandbox")
llm_sandbox.SandboxSession = object
llm_sandbox_exceptions = types.ModuleType("llm_sandbox.exceptions")
llm_sandbox_exceptions.SandboxTimeoutError = TimeoutError
sys.modules.setdefault("llm_sandbox", llm_sandbox)
sys.modules.setdefault("llm_sandbox.exceptions", llm_sandbox_exceptions)

from tests.store_test_base import StoreTestBase, ws_request  # noqa: E402
from tests.test_bounded_wrapper_wiring import (  # noqa: E402
    FakeContainerSession,
    _LIMITS,
    _make_dataset,
    _patch_platform_dir,
    _test_config,
)
from app import main, sandbox_runner  # noqa: E402
from app.models import (  # noqa: E402
    AcquireWorkspaceRequest,
    EffectiveOutputLimits,
    ExecuteResult,
    SandboxResourceUsage,
    Task,
    TaskStatus,
    WorkspaceStatus,
)
from app.security import TaskContainer  # noqa: E402
from app.security import containers as security_containers  # noqa: E402
from app.security.session import _prepare_persistent_workspace_dir  # noqa: E402
from app.store import CompletionCandidate  # noqa: E402


LABELS = {
    "com.alphafrog.sandbox.store-instance": "store",
    "com.alphafrog.sandbox.task-id": "task",
    "com.alphafrog.sandbox.deployment-id": "deployment",
    "com.alphafrog.sandbox.workspace-id": "workspace",
    "com.alphafrog.sandbox.workspace-generation": "1",
}
CONTAINER_ID = "a" * 64


def container_attrs(labels=LABELS):
    return {
        "Id": CONTAINER_ID,
        "Config": {"Labels": {**labels, "com.alphafrog.role": "python-sandbox-worker"}},
        "State": {"Running": True, "Status": "running", "Pid": 123,
                  "Restarting": False, "OOMKilled": False},
    }


class ContainerProofTests(unittest.TestCase):
    """执行器侧的容器身份核验：与存储无关，行为与改造前一致。"""

    def check(self, attrs, *, after_close=False, expected=LABELS, error=None):
        container = mock.Mock(attrs=attrs)
        client = mock.Mock()
        client.containers.get.side_effect = error
        client.containers.get.return_value = container
        with mock.patch.object(security_containers, "build_docker_client", return_value=client):
            result = security_containers.verify_completed_task_container(
                CONTAINER_ID, expected, after_close=after_close,
            )
        client.containers.get.assert_called_once_with(CONTAINER_ID)
        client.containers.list.assert_not_called()
        container.stop.assert_not_called()
        container.remove.assert_not_called()
        client.close.assert_called_once()
        return result

    def test_running_verified_before_close_but_not_after(self):
        self.assertTrue(self.check(container_attrs()))
        self.assertFalse(self.check(container_attrs(), after_close=True))

    def test_stopped_exact_container_is_verified(self):
        attrs = container_attrs()
        attrs["State"].update(Running=False, Status="exited", Pid=0)
        self.assertTrue(self.check(attrs, after_close=True))

    def test_explicit_not_found_only_counts_after_close(self):
        from docker.errors import NotFound
        self.assertFalse(self.check({}, error=NotFound("missing")))
        self.assertTrue(self.check({}, after_close=True, error=NotFound("missing")))

    def test_unknown_daemon_errors_are_not_absence(self):
        for error in (RuntimeError("unreachable"), TimeoutError("inspect timeout")):
            with self.subTest(error=type(error).__name__):
                self.assertFalse(self.check({}, after_close=True, error=error))

    def test_non_workspace_close_error_keeps_existing_exception_behavior(self):
        with tempfile.TemporaryDirectory() as directory:
            config = _test_config(Path(directory), skip_environment_setup=False)
            session = SimpleNamespace(container_id=CONTAINER_ID,
                                      close=mock.Mock(side_effect=RuntimeError("close failed")))
            # 真实 TaskContainer 承担关闭语义：主体没有结果时，关闭失败必须抛出。
            container = TaskContainer(config, task_id="plain")
            container.session = session
            with mock.patch.object(sandbox_runner, "open_task_container", return_value=container), \
                 mock.patch.object(sandbox_runner, "initialize_runtime_environment", return_value=None), \
                 mock.patch.object(sandbox_runner, "run_in_open_session", return_value={"exit_code": 0}):
                with self.assertRaisesRegex(RuntimeError, "close failed"):
                    sandbox_runner.run_in_sandbox(config, "plain", ["ds1"],
                        "print('ok')", None, None)

    def test_every_identity_label_is_required_in_both_directions(self):
        for key in LABELS:
            with self.subTest(key=key):
                attrs = container_attrs()
                del attrs["Config"]["Labels"][key]
                self.assertFalse(self.check(attrs))
                attrs["Config"]["Labels"][key] = "other"
                self.assertFalse(self.check(attrs))
        attrs = container_attrs()
        attrs["Config"]["Labels"]["com.alphafrog.sandbox.extra"] = "foreign"
        self.assertFalse(self.check(attrs))

    def test_oom_missing_state_and_wrong_container_are_rejected(self):
        for change in (
            lambda a: a["State"].update(OOMKilled=True),
            lambda a: a["State"].pop("OOMKilled"),
            lambda a: a["State"].update(Restarting=True),
            lambda a: a.update(Id="b" * 64),
        ):
            attrs = container_attrs()
            change(attrs)
            self.assertFalse(self.check(attrs))


class StoreFailureTests(StoreTestBase):
    """存储侧的终态写回语义：终态一律正常释放工作区，只有租约到期才标脏。"""

    def new_run(self, run_id: str) -> str:
        """申请一个工作区，返回工作区号。"""
        response = self.store.acquire_workspace(AcquireWorkspaceRequest(run_id=run_id))
        self.assertIsNone(response.workspace_result)
        assert response.workspace is not None
        return response.workspace.workspace_id

    def add_ws_task(self, run_id: str, workspace_id: str, call: str = "call-1") -> Task:
        task = Task(
            task_id=str(uuid.uuid4()),
            status=TaskStatus.QUEUED,
            request=ws_request(run_id, workspace_id, call=call),
        )
        decision = self.store.create_with_admission(task)
        self.assertIsNone(decision.workspace_result)
        self.assertIsNotNone(decision.task)
        return decision.task

    def setup_holder(self):
        """一个运行中的持有者任务加一个排队中的同盘任务，返回 (工作区号, 持有者, 排队者)。"""
        workspace_id = self.new_run("run-correct")
        holder = self.add_ws_task("run-correct", workspace_id, call="1")
        sibling = self.add_ws_task("run-correct", workspace_id, call="2")
        self.store.begin_execution_exclusive(holder.task_id)
        return workspace_id, holder.task_id, sibling.task_id

    def candidate(self, *, exit_code=1, reason="NON_ZERO_EXIT",
                  oom=False, timeout=False) -> CompletionCandidate:
        """执行器的一次失败终态报告（退出原因、OOM、超时可按用例调整）。"""
        return CompletionCandidate(
            status=TaskStatus.FAILED,
            result=ExecuteResult(
                exit_code=exit_code, stdout="before failure", stderr="KeyError",
                dataset_dir="/input", retryable=False,
                resource_usage=SandboxResourceUsage(
                    resource_class="STANDARD", exit_reason=reason,
                    oom_killed=oom, timed_out=timeout,
                ),
            ),
        )

    def age_lease(self, task_id: str) -> None:
        """把任务的租约到期时间改到过去，模拟持有实例失联 90 秒没有续租。"""
        self.sql(
            "UPDATE alphafrog_sandbox_task SET lease_expires_at = now() - interval '1 second'"
            " WHERE task_id = %s",
            (task_id,),
        )

    def test_failed_holder_keeps_failed_result_and_sibling_takes_same_disk(self):
        """改造前的「可信失败保盘」用例：失败终态保真，工作区释放后排队任务接盘。"""
        workspace_id, holder, sibling = self.setup_holder()
        self.store.complete_execution(holder, self.candidate())
        failed = self.store.get(holder)
        self.assertEqual(failed.status, TaskStatus.FAILED)
        self.assertEqual(failed.result.stderr, "KeyError")
        self.assertFalse(failed.retryable)
        workspace = self.store.get_workspace(workspace_id)
        self.assertEqual(workspace.status, WorkspaceStatus.ACTIVE)
        self.assertIsNone(workspace.holder_task_id)
        self.assertEqual(self.store.get(sibling).status, TaskStatus.QUEUED)
        begin = self.store.begin_execution_exclusive(sibling)
        self.assertIsNotNone(begin.task)
        self.assertEqual(
            self.store.get_workspace(workspace_id).holder_task_id, sibling
        )

    def test_excluded_causes_release_normally_and_sibling_stays_queued(self):
        """超时、OOM、未知退出码等不再标脏（有意变更）：终态保真，工作区照常释放。"""
        causes = [
            {"reason": "TIMEOUT"},
            {"reason": "EXECUTION_ERROR"},
            {"reason": "UNKNOWN"},
            {"reason": "OOM_KILLED"},
            {"oom": True},
            {"timeout": True},
            {"exit_code": -9},
            {"exit_code": 124},
            {"exit_code": 127},
            {"exit_code": 137},
        ]
        for n, options in enumerate(causes):
            with self.subTest(options=options):
                run_id = f"run-exc-{n}"
                workspace_id = self.new_run(run_id)
                holder = self.add_ws_task(run_id, workspace_id, call="1")
                sibling = self.add_ws_task(run_id, workspace_id, call="2")
                self.store.begin_execution_exclusive(holder.task_id)
                self.store.complete_execution(holder.task_id, self.candidate(**options))
                failed = self.store.get(holder.task_id)
                self.assertEqual(failed.status, TaskStatus.FAILED)
                self.assertEqual(failed.result.exit_code, options.get("exit_code", 1))
                workspace = self.store.get_workspace(workspace_id)
                self.assertEqual(workspace.status, WorkspaceStatus.ACTIVE)
                self.assertIsNone(workspace.holder_task_id)
                self.assertEqual(self.store.get(sibling.task_id).status, TaskStatus.QUEUED)

    def test_success_keeps_workspace_active(self):
        """成功终态同样只释放名额：工作区保持活跃，排队任务不受影响。"""
        workspace_id, holder, sibling = self.setup_holder()
        result = ExecuteResult(
            exit_code=0, stdout="ok", stderr="", dataset_dir="/input",
            resource_usage=SandboxResourceUsage(
                resource_class="STANDARD", exit_reason="SUCCEEDED"
            ),
        )
        self.store.complete_execution(
            holder, CompletionCandidate(status=TaskStatus.SUCCEEDED, result=result)
        )
        self.assertEqual(self.store.get(holder).status, TaskStatus.SUCCEEDED)
        workspace = self.store.get_workspace(workspace_id)
        self.assertEqual(workspace.status, WorkspaceStatus.ACTIVE)
        self.assertEqual(self.store.get(sibling).status, TaskStatus.QUEUED)

    def test_cancel_intent_then_failed_completion_still_releases(self):
        """运行中任务先记取消意图，再写失败终态：工作区照常释放（有意变更）。"""
        workspace_id, holder, _sibling = self.setup_holder()
        decision = self.store.cancel_by_task_id("cancel-id", holder, "user request")
        self.assertEqual(decision.outcome, "CANCEL_INTENT_RECORDED")
        self.store.complete_execution(holder, self.candidate())
        self.assertEqual(
            self.store.get_workspace(workspace_id).status, WorkspaceStatus.ACTIVE
        )

    def test_lease_expiry_dirties_and_late_completion_is_dropped(self):
        """失联崩溃窗口：租约到期扫描标脏并记失败排队任务；迟到的可信结果被丢弃。"""
        workspace_id, holder, sibling = self.setup_holder()
        self.age_lease(holder)
        failed, dirtied, siblings = self.store.expire_leases()
        self.assertEqual((failed, dirtied, siblings), (1, 1, 1))

        lost = self.store.get(holder)
        self.assertEqual(lost.status, TaskStatus.FAILED)
        self.assertEqual(lost.error, "OWNER_LOST")
        self.assertTrue(lost.retryable)
        self.assertEqual(lost.result.resource_usage.exit_reason, "UNKNOWN")
        self.assertIsNotNone(lost.finished_at)

        workspace = self.store.get_workspace(workspace_id)
        self.assertEqual(workspace.status, WorkspaceStatus.DIRTY)
        self.assertEqual(workspace.dirtied_by_task_id, holder)
        self.assertIsNone(workspace.holder_task_id)

        failed_sibling = self.store.get(sibling)
        self.assertEqual(failed_sibling.status, TaskStatus.FAILED)
        self.assertEqual(
            failed_sibling.result.resource_usage.exit_reason, "WORKSPACE_DIRTY"
        )

        # 即使锁外已完成执行/容器核验，未提交的证据不持久化：迟到的可信结果
        # 不能翻转已恢复的终态，也不能把工作区从脏改回活跃。
        ok = ExecuteResult(
            exit_code=0, stdout="ok", stderr="", dataset_dir="/input",
            resource_usage=SandboxResourceUsage(
                resource_class="STANDARD", exit_reason="SUCCEEDED"
            ),
        )
        returned = self.store.complete_execution(
            holder, CompletionCandidate(status=TaskStatus.SUCCEEDED, result=ok)
        )
        self.assertEqual(returned.status, TaskStatus.FAILED)
        self.assertEqual(returned.error, "OWNER_LOST")
        self.assertEqual(
            self.store.get_workspace(workspace_id).status, WorkspaceStatus.DIRTY
        )


class WorkspaceFailureChainTests(StoreTestBase):
    """走完 main.process_task 真实执行链的回归：脚本失败保盘、修正调用复用同盘。

    会话与 Docker 查询全部由替身承担；包装器脚本在本机子进程里真实运行。
    """

    def setUp(self):
        super().setUp()
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name).resolve()
        _make_dataset(self.root)
        # 包装器从预装目录替身运行（本机没有镜像内目录）。
        _patch_platform_dir(self)
        self.workspace_dir = self.root / "persistent"
        self.config = _test_config(self.root, skip_environment_setup=False)
        self.workspace_id = self.new_workspace("run-correct").workspace_id
        self.attrs = None
        self.removed = False
        self.close_mode = "removed"
        self.extra_oom = False
        self.protocol_mode = None
        self.cleanup_ok = True
        owner = self

        class Session(FakeContainerSession):
            container_id = CONTAINER_ID

            def execute_command(self, command, workdir=None):
                output = super().execute_command(command, workdir)
                # 按 -m 模块名识别包装器执行（不再有 run_wrapper.py 引导脚本）。
                if "app.bounded_exec_wrapper" in command:
                    if owner.protocol_mode == "lost":
                        return SimpleNamespace(exit_code=0, stdout="", stderr="")
                    if owner.protocol_mode == "wrapper_error":
                        return SimpleNamespace(exit_code=1, stdout="", stderr="internal error")
                    if owner.protocol_mode in {"invalid", "legacy", "sweep_incomplete"}:
                        doc = json.loads(output.stdout)
                        if owner.protocol_mode == "invalid":
                            doc["completion"]["timedOut"] = "false"
                        elif owner.protocol_mode == "legacy":
                            doc.pop("completion")
                        else:
                            doc["completion"]["processTreeCleaned"] = False
                        return SimpleNamespace(exit_code=0, stdout=json.dumps(doc), stderr="")
                return output

            def close(self):
                if owner.close_mode == "removed":
                    owner.removed = True
                elif owner.close_mode == "stopped":
                    owner.attrs["State"].update(Running=False, Status="exited", Pid=0)
                elif owner.close_mode == "unknown":
                    owner.removed = None
                elif owner.close_mode == "raise":
                    raise RuntimeError("close failed")
                # 模拟 SDK 吞掉 stop 失败，close 正常返回但容器仍在运行。

        def create_container(config, *, task_id, workspace_mount=None, **kwargs):
            self.attrs = container_attrs(
                workspace_mount.labels if workspace_mount is not None else None
            )
            self.attrs["State"]["OOMKilled"] = self.extra_oom
            self.removed = False
            # 真实 TaskContainer 承担打开/关闭语义（宿主机目录准备、关闭前后
            # 核验、失败时的结果保留）；这里替身只覆盖「创建容器」这一步，
            # open() 里容器出现之前的宿主机目录准备要在替身里重演。
            if workspace_mount is not None:
                _prepare_persistent_workspace_dir(workspace_mount.host_dir)
            container = TaskContainer(config, task_id=task_id, workspace_mount=workspace_mount)
            container.session = Session(self.root, skip_environment_setup=False)
            container.container_id = CONTAINER_ID
            return container

        def get_container(container_id):
            from docker.errors import NotFound
            self.assertEqual(container_id, CONTAINER_ID)
            if self.removed is None:
                raise TimeoutError("daemon unreachable")
            if self.removed:
                raise NotFound("removed")
            return SimpleNamespace(attrs=self.attrs, reload=lambda: None)

        client = mock.Mock()
        client.containers.get.side_effect = get_container
        self.patches = [
            mock.patch.multiple(
                main,
                task_store=self.store,
                config=self.config,
                dynamic_config=main.DynamicSandboxConfig(self.config),
            ),
            mock.patch.object(main, "_workspace_directory", return_value=self.workspace_dir),
            # 挂载点常量已搬进安全包，WorkspaceMount.container_path 在那里读取。
            mock.patch.object(security_containers, "CONTAINER_PERSISTENT_WORKSPACE_MOUNT", str(self.workspace_dir)),
            mock.patch.object(sandbox_runner, "open_task_container", side_effect=create_container),
            mock.patch.object(sandbox_runner, "initialize_runtime_environment", return_value=None),
            # 容器核验函数的全局 build_docker_client 现在住在安全包里。
            mock.patch.object(security_containers, "build_docker_client", return_value=client),
            mock.patch.object(sandbox_runner, "container_was_oom_killed", return_value=False),
            mock.patch.object(sandbox_runner, "_cleanup_task_control_dir", side_effect=lambda *a: self.cleanup_ok),
            mock.patch.dict(os.environ, {"AF_TASK_CONTROL_ROOT": str(self.root / "control")}),
            # 采样器的 Docker 查询也禁止落到真实本机 daemon。
            mock.patch("docker.from_env", side_effect=RuntimeError("host Docker forbidden in test")),
        ]
        for patcher in self.patches:
            patcher.start()
            self.addCleanup(patcher.stop)

    # ---- 本类的小工具 -----------------------------------------------------

    def run_runner(self, task_id: str, labels: dict, code: str = "print('flag check')") -> dict:
        """直接调一次执行器（绕开 main），用于钉住 workspace_safe_to_continue 标志。"""
        return sandbox_runner.run_in_sandbox(
            self.config, task_id, ["ds1"], code, None, None,
            effective_output_limits=_LIMITS,
            workspace_mount=sandbox_runner.WorkspaceMount(str(self.workspace_dir), labels),
        )

    def make_labels(self, workspace_id: str) -> dict:
        """手工拼一份容器身份元组（执行器只拿它做容器标签与核验，不查存储）。"""
        return {
            "com.alphafrog.sandbox.store-instance": self.store.instance_id,
            "com.alphafrog.sandbox.task-id": str(uuid.uuid4()),
            "com.alphafrog.sandbox.deployment-id": self.config.deployment_id,
            "com.alphafrog.sandbox.workspace-id": workspace_id,
            "com.alphafrog.sandbox.workspace-generation": "1",
        }

    def execute(self, task_id: str, code: str, call: str, timeout=None) -> Task:
        """登记一个带工作区的任务并走完 main.process_task 的真实执行路径。"""
        request = ws_request("run-correct", self.workspace_id, call=call, code=code)
        request.dataset_ids = ["ds1"]
        request.timeout_seconds = timeout
        task = Task(
            task_id=task_id,
            status=TaskStatus.QUEUED,
            request=request,
            effective_output_limits=EffectiveOutputLimits(**_LIMITS),
        )
        decision = self.store.create_with_admission(task)
        self.assertIsNone(decision.workspace_result)
        asyncio.run(self._process(task))
        return task

    def execute_on(self, run_id: str, workspace_id: str, task_id: str, code: str, call: str) -> Task:
        """在指定 run 的工作区上登记并执行一个任务（多 run 的用例用）。"""
        request = ws_request(run_id, workspace_id, call=call, code=code)
        request.dataset_ids = ["ds1"]
        task = Task(
            task_id=task_id,
            status=TaskStatus.QUEUED,
            request=request,
            effective_output_limits=EffectiveOutputLimits(**_LIMITS),
        )
        decision = self.store.create_with_admission(task)
        self.assertIsNone(decision.workspace_result)
        asyncio.run(self._process(task))
        return task

    async def _process(self, task: Task) -> None:
        await main.process_task(task, worker_id=1)
        # 完成回调会派生工作区释放钩子；稍等片刻让它跑完再关事件循环。
        await asyncio.sleep(0.05)

    def age_lease(self, task_id: str) -> None:
        self.sql(
            "UPDATE alphafrog_sandbox_task SET lease_expires_at = now() - interval '1 second'"
            " WHERE task_id = %s",
            (task_id,),
        )

    # ---- 用例 -------------------------------------------------------------

    def test_real_script_failure_preserves_file_and_corrected_call_reuses_disk(self):
        """普通脚本失败保真且保盘：部分产出文件还在，修正后的调用复用同一块盘。"""
        first_id = str(uuid.uuid4())
        self.execute(
            first_id,
            "from pathlib import Path\nPath('partial.txt').write_text('saved')\nraise KeyError('match_conditions')",
            call="c1",
        )
        failed = self.store.get(first_id)
        self.assertEqual(failed.status, TaskStatus.FAILED)
        self.assertEqual(failed.result.exit_code, 1)
        self.assertIn("match_conditions", failed.result.stderr)
        self.assertEqual(
            self.store.get_workspace(self.workspace_id).status, WorkspaceStatus.ACTIVE
        )
        self.assertEqual((self.workspace_dir / "partial.txt").read_text(), "saved")

        second_id = str(uuid.uuid4())
        self.execute(
            second_id,
            "from pathlib import Path\nassert Path('partial.txt').read_text() == 'saved'\nprint('corrected')",
            call="c2",
        )
        corrected = self.store.get(second_id)
        self.assertEqual(corrected.status, TaskStatus.SUCCEEDED)
        self.assertIn("corrected", corrected.result.stdout)
        self.assertEqual(self.store.get(first_id).status, TaskStatus.FAILED)

    def test_verified_close_keeps_same_disk_usable(self):
        """干净的关闭（容器已移除）之后，下一个调用仍能读到上一个调用留下的文件。"""
        first_id = str(uuid.uuid4())
        self.execute(
            first_id,
            "from pathlib import Path\nPath('success.txt').write_text('saved')",
            call="c1",
        )
        self.assertEqual(self.store.get(first_id).status, TaskStatus.SUCCEEDED)
        self.assertEqual(
            self.store.get_workspace(self.workspace_id).status, WorkspaceStatus.ACTIVE
        )
        second_id = str(uuid.uuid4())
        self.execute(
            second_id,
            "from pathlib import Path\nassert Path('success.txt').read_text() == 'saved'",
            call="c2",
        )
        self.assertEqual(self.store.get(second_id).status, TaskStatus.SUCCEEDED)

    def test_unverified_close_preserves_success_and_releases_workspace(self):
        """关闭存疑（容器还在跑/查询不到/关闭抛错）不再标脏（有意变更）：
        真实成功照常保留，工作区正常释放，排队任务与迟到的新任务都能接盘；
        执行器自己的 workspace_safe_to_continue 标志仍如实报告 False。"""
        for mode in ("running", "unknown", "raise"):
            with self.subTest(mode=mode):
                self.close_mode = mode
                run_id = "run-success-" + mode
                workspace_id = self.new_workspace(run_id).workspace_id
                first_id = str(uuid.uuid4())
                sibling_id = str(uuid.uuid4())
                self.execute_on(
                    run_id, workspace_id, first_id,
                    "print('real success')", call="first",
                )
                sibling_request = ws_request(
                    run_id, workspace_id, call="queued",
                    code="raise AssertionError('must not run')",
                )
                sibling_request.dataset_ids = ["ds1"]
                sibling = Task(
                    task_id=sibling_id,
                    status=TaskStatus.QUEUED,
                    request=sibling_request,
                    effective_output_limits=EffectiveOutputLimits(**_LIMITS),
                )
                self.store.create_with_admission(sibling)

                final = self.store.get(first_id)
                self.assertEqual(final.status, TaskStatus.SUCCEEDED)
                self.assertEqual(final.result.exit_code, 0)
                self.assertIn("real success", final.result.stdout)
                workspace = self.store.get_workspace(workspace_id)
                self.assertEqual(workspace.status, WorkspaceStatus.ACTIVE)
                self.assertIsNone(workspace.holder_task_id)

                # 排队任务可以接盘（新语义：不再有标脏记失败的连锁）。
                begin = self.store.begin_execution_exclusive(sibling_id)
                self.assertIsNotNone(begin.task)
                # 迟到的新任务也被照常准入。
                late = Task(
                    task_id=str(uuid.uuid4()),
                    status=TaskStatus.QUEUED,
                    request=ws_request(run_id, workspace_id, call="late"),
                )
                decision = self.store.create_with_admission(late)
                self.assertIsNone(decision.workspace_result)
                self.assertIsNotNone(decision.task)

                # 执行器自己的观察结果仍是「同盘继续资格丢失」。
                self.assertFalse(
                    self.run_runner(str(uuid.uuid4()), self.make_labels(workspace_id))[
                        "workspace_safe_to_continue"
                    ]
                )

    def test_stopped_container_is_sufficient_without_removal(self):
        """容器停止（未删除）的关闭仍是干净关闭：普通失败保真，同盘保持可用。"""
        self.close_mode = "stopped"
        task_id = str(uuid.uuid4())
        self.execute(task_id, "raise ValueError('ordinary')", call="c1")
        failed = self.store.get(task_id)
        self.assertEqual(failed.status, TaskStatus.FAILED)
        self.assertEqual(
            self.store.get_workspace(self.workspace_id).status, WorkspaceStatus.ACTIVE
        )
        # 关闭后核验：已退出的原容器身份可核验，同盘继续资格为 True。
        self.assertTrue(
            self.run_runner(str(uuid.uuid4()), self.make_labels(self.workspace_id))[
                "workspace_safe_to_continue"
            ]
        )

    def test_wrapper_timeout_is_explicit(self):
        """包装器超时如实在结果里报告（timed_out、TIMEOUT），工作区照常释放。"""
        task_id = str(uuid.uuid4())
        self.execute(
            task_id, "import time\ntime.sleep(10)", call="c1", timeout=0.05,
        )
        timed_out = self.store.get(task_id)
        self.assertEqual(timed_out.status, TaskStatus.FAILED)
        self.assertTrue(timed_out.result.resource_usage.timed_out)
        self.assertEqual(timed_out.result.resource_usage.exit_reason, "TIMEOUT")
        self.assertEqual(
            self.store.get_workspace(self.workspace_id).status, WorkspaceStatus.ACTIVE
        )

    def test_signal_exit_is_not_ordinary_failure(self):
        """信号退出保留真实退出码 -9；新语义下工作区照常释放。"""
        task_id = str(uuid.uuid4())
        self.execute(
            task_id, "import os,signal\nos.kill(os.getpid(), signal.SIGKILL)", call="c1",
        )
        signaled = self.store.get(task_id)
        self.assertEqual(signaled.result.exit_code, -9)
        self.assertEqual(
            self.store.get_workspace(self.workspace_id).status, WorkspaceStatus.ACTIVE
        )

    def test_observed_cancel_stays_canceled(self):
        """观察到取消标记：终态为已取消（退出原因 CANCELED、不可重试），工作区释放。"""
        started_file = self.workspace_dir / "started.txt"

        async def scenario():
            task_id = str(uuid.uuid4())
            request = ws_request(
                "run-correct",
                self.workspace_id,
                call="c9",
                code="from pathlib import Path\nimport time\n"
                     "Path('started.txt').write_text('ready')\ntime.sleep(20)",
            )
            request.dataset_ids = ["ds1"]
            task = Task(
                task_id=task_id,
                status=TaskStatus.QUEUED,
                request=request,
                effective_output_limits=EffectiveOutputLimits(**_LIMITS),
            )
            self.store.create_with_admission(task)
            running = asyncio.create_task(main.process_task(task, worker_id=1))
            try:
                for _ in range(200):
                    if started_file.exists():
                        break
                    await asyncio.sleep(0.05)
                self.assertTrue(started_file.exists())
                self.store.cancel_by_task_id("cancel-id", task_id, "user request")
                sandbox_runner.cancel_registry.request_stop(task_id)
                await asyncio.wait_for(running, 10)
            finally:
                if not running.done():
                    await running
            return task_id

        task_id = asyncio.run(scenario())
        canceled = self.store.get(task_id)
        self.assertEqual(canceled.status, TaskStatus.CANCELED)
        self.assertEqual(canceled.result.resource_usage.exit_reason, "CANCELED")
        self.assertFalse(canceled.retryable)
        self.assertEqual(
            self.store.get_workspace(self.workspace_id).status, WorkspaceStatus.ACTIVE
        )

    def test_invalid_wrapper_evidence_fails_task_and_releases_workspace(self):
        """包装器证据缺失/损坏（输出丢失、包装器报错、证据字段非法）：任务如实记失败，
        新语义下工作区照常释放。"""
        for name, value in (
            ("protocol_mode", "lost"),
            ("protocol_mode", "wrapper_error"),
            ("protocol_mode", "invalid"),
        ):
            with self.subTest(name=name, value=value):
                previous = getattr(self, name)
                setattr(self, name, value)
                try:
                    run_id = "run-proof-" + str(value)
                    workspace_id = self.new_workspace(run_id).workspace_id
                    task_id = str(uuid.uuid4())
                    self.execute_on(run_id, workspace_id, task_id, "print('finished')", call="first")
                    failed = self.store.get(task_id)
                    self.assertEqual(failed.status, TaskStatus.FAILED)
                    self.assertEqual(
                        self.store.get_workspace(workspace_id).status,
                        WorkspaceStatus.ACTIVE,
                    )
                finally:
                    setattr(self, name, previous)

    def test_runner_safe_to_continue_flag_matrix(self):
        """执行器侧的 workspace_safe_to_continue 标志矩阵（改造前标脏判断的现居地）：
        只有「关闭成功且关闭后身份核验通过」才为 True。"""
        cases = [
            ("close_mode", "removed", True),
            ("close_mode", "stopped", True),
            ("close_mode", "running", False),
            ("close_mode", "unknown", False),
            ("close_mode", "raise", False),
            ("extra_oom", True, False),
            ("cleanup_ok", False, False),
            ("protocol_mode", "legacy", False),
            ("protocol_mode", "sweep_incomplete", False),
        ]
        for name, value, expected in cases:
            with self.subTest(name=name, value=value, expected=expected):
                previous = getattr(self, name)
                setattr(self, name, value)
                try:
                    result = self.run_runner(
                        str(uuid.uuid4()), self.make_labels(self.workspace_id)
                    )
                    self.assertIs(result["workspace_safe_to_continue"], expected)
                finally:
                    setattr(self, name, previous)

    def test_verified_result_lost_before_commit_is_not_recovered_as_clean(self):
        """真实核验过的结果在提交前失联：租约到期扫描如实记失败，工作区标脏，
        不当作干净完成。"""
        task_id = str(uuid.uuid4())
        request = ws_request(
            "run-correct", self.workspace_id, call="c7", code="raise ValueError('ordinary')"
        )
        request.dataset_ids = ["ds1"]
        task = Task(
            task_id=task_id,
            status=TaskStatus.QUEUED,
            request=request,
            effective_output_limits=EffectiveOutputLimits(**_LIMITS),
        )
        self.store.create_with_admission(task)
        self.assertIsNotNone(self.store.begin_execution_exclusive(task_id).task)
        labels = self.store.prepare_container_identity(task_id, self.config.deployment_id)
        result = sandbox_runner.run_in_sandbox(
            self.config, task_id, ["ds1"], request.code, None, None,
            effective_output_limits=_LIMITS,
            workspace_mount=sandbox_runner.WorkspaceMount(str(self.workspace_dir), labels),
        )
        # 执行器已经完成核验（标志为 True），但终态还没有写进存储。
        self.assertIs(result["workspace_safe_to_continue"], True)

        # 持有实例失联：租约到期扫描把任务记失败并标脏工作区。
        self.age_lease(task_id)
        self.store.expire_leases()
        lost = self.store.get(task_id)
        self.assertEqual(lost.status, TaskStatus.FAILED)
        self.assertEqual(lost.error, "OWNER_LOST")
        self.assertEqual(lost.result.resource_usage.exit_reason, "UNKNOWN")
        self.assertEqual(
            self.store.get_workspace(self.workspace_id).status, WorkspaceStatus.DIRTY
        )


if __name__ == "__main__":
    unittest.main()
