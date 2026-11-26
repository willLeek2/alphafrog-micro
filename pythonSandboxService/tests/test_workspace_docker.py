"""需要真实 Docker 的持久工作区容器测试（仅在授权验收环境运行）。

运行条件（两条同时满足，否则整类跳过，开发机上保持跳过、绝不当作已执行）：

    导出了 AF_RUN_DOCKER_TESTS=1 且 `docker info` 可用。

存储侧的测试类还需要环境变量 AF_SANDBOX_STORE_TEST_DSN 指向 PostgreSQL 测试库
（未设置时该类整体跳过；AF_SANDBOX_IMAGE 未设置时模块按默认镜像引用兜底，
镜像不在 daemon 上时在 setUpClass 跳过）。

覆盖的行为（契约的容器侧一半）：

* 持久目录的属主边界：以 uid 10000 / gid 10001、mode 0755 准备，非特权容器
  用户能通过挂载写入，其他 uid 不能；
* 同盘共享语义：两个独立的一次性容器绑同一个宿主目录，能看到彼此的文件
  （同一个 Run 的后续调用能读到前面调用写的内容）；
* 失联清扫（对账）：reconcile_workspace_containers(config, store) 只停止并
  删除「完整标签元组与库里的记录双向一致」的容器——其他部署的容器和只有
  通用标签的容器照常运行、绝不触碰。仲裁键是部署标识，「store-instance」
  标签仍作为双向身份元组的一部分参与比对。
"""

from __future__ import annotations

import os
import subprocess
import tempfile
import unittest
import uuid
from pathlib import Path

# 本模块的测试类会经由 tests.store_test_base 导入 app.main，先准备好镜像环境
# 变量（授权环境应显式覆盖为 daemon 上真实存在的镜像）。
os.environ.setdefault(
    "AF_SANDBOX_IMAGE",
    "sha256:" + "a" * 64,
)
os.environ.setdefault("AF_SANDBOX_IMAGE_ALLOW_DEV_TAG", "true")

from tests.store_test_base import StoreTestBase, ws_request  # noqa: E402
from app.models import AcquireWorkspaceRequest  # noqa: E402

_DOCKER_GATED = os.environ.get("AF_RUN_DOCKER_TESTS") == "1"

_DOCKER_GATE_MESSAGE = (
    "docker-gated: set AF_RUN_DOCKER_TESTS=1 with a reachable docker"
    " daemon (authorized verification environment only)"
)


def _docker_reachable() -> bool:
    try:
        subprocess.run(
            ["docker", "info"],
            capture_output=True,
            timeout=30,
            check=True,
        )
        return True
    except Exception:
        return False


def _docker(*args: str, timeout: int = 120) -> subprocess.CompletedProcess:
    return subprocess.run(
        ["docker", *args], capture_output=True, text=True, timeout=timeout
    )


@unittest.skipUnless(_DOCKER_GATED and _docker_reachable(), _DOCKER_GATE_MESSAGE)
class WorkspaceDirectoryDockerTests(unittest.TestCase):
    """持久目录的属主与共享语义（不涉及存储）。"""

    @classmethod
    def setUpClass(cls) -> None:
        cls.image = os.environ["AF_SANDBOX_IMAGE"].strip()
        cls._proc = subprocess.run(
            ["docker", "image", "inspect", cls.image],
            capture_output=True,
            timeout=60,
        )
        if cls._proc.returncode != 0:
            raise unittest.SkipTest(
                f"AF_SANDBOX_IMAGE not present on the daemon: {cls.image}"
            )

    def setUp(self) -> None:
        self._temp_dir = tempfile.TemporaryDirectory()
        self.root = Path(self._temp_dir.name) / "persistent_workspaces"

    def tearDown(self) -> None:
        self._temp_dir.cleanup()

    # -- helpers ---------------------------------------------------------

    def _prepare_dir(self) -> Path:
        from app.sandbox_runner import _prepare_persistent_workspace_dir

        host_dir = self.root / str(uuid.uuid4())
        _prepare_persistent_workspace_dir(str(host_dir))
        return host_dir

    def _oneshot(self, host_dir: Path, user: str, script: str
                 ) -> subprocess.CompletedProcess:
        from app.sandbox_runner import CONTAINER_PERSISTENT_WORKSPACE_MOUNT

        return _docker(
            "run", "--rm",
            "--user", user,
            "-v", f"{host_dir}:{CONTAINER_PERSISTENT_WORKSPACE_MOUNT}",
            self.image,
            "sh", "-c", script,
        )

    # -- tests -----------------------------------------------------------

    def test_owner_uid_can_write_other_uid_cannot(self) -> None:
        host_dir = self._prepare_dir()
        stat = host_dir.stat()
        self.assertEqual(stat.st_uid, 10000)
        self.assertEqual(stat.st_gid, 10001)

        probe = self._oneshot(host_dir, "10000:10001",
                              "touch /sandbox/workspace/.probe && echo ok")
        self.assertEqual(
            probe.returncode, 0,
            f"owner write probe failed: {probe.stderr}",
        )
        self.assertTrue((host_dir / ".probe").exists())

        # 目录是 0755、属主是工作区 uid：另一个 uid 不得在其中创建文件。
        stranger = self._oneshot(host_dir, "65534:65534",
                                 "touch /sandbox/workspace/.stranger")
        self.assertNotEqual(stranger.returncode, 0)
        self.assertFalse((host_dir / ".stranger").exists())

    def test_two_containers_share_the_persistent_directory(self) -> None:
        host_dir = self._prepare_dir()
        writer = self._oneshot(
            host_dir, "10000:10001",
            "echo hello-from-first > /sandbox/workspace/shared.txt",
        )
        self.assertEqual(writer.returncode, 0, writer.stderr)
        reader = self._oneshot(
            host_dir, "10000:10001",
            "cat /sandbox/workspace/shared.txt",
        )
        self.assertEqual(reader.returncode, 0, reader.stderr)
        self.assertIn("hello-from-first", reader.stdout)


@unittest.skipUnless(_DOCKER_GATED and _docker_reachable(), _DOCKER_GATE_MESSAGE)
class RestartSweepDockerTests(StoreTestBase):
    """失联清扫（对账）只动「标签元组与库中记录双向一致」的容器。

    存储侧用 PostgreSQL 测试库（StoreTestBase 注入 self.store）；
    Docker 侧用真实 daemon。
    """

    @classmethod
    def setUpClass(cls) -> None:
        super().setUpClass()  # needs_db：未设置 DSN 时整类跳过
        from app.config import load_config

        cls.config = load_config()
        cls.image = os.environ["AF_SANDBOX_IMAGE"].strip()
        cls._proc = subprocess.run(
            ["docker", "image", "inspect", cls.image],
            capture_output=True,
            timeout=60,
        )
        if cls._proc.returncode != 0:
            raise unittest.SkipTest(
                f"AF_SANDBOX_IMAGE not present on the daemon: {cls.image}"
            )

    def setUp(self) -> None:
        super().setUp()
        self._started_containers = []

    def tearDown(self) -> None:
        for name in self._started_containers:
            _docker("rm", "-f", name, timeout=60)
        super().tearDown()

    def test_restart_sweep_stops_only_matched_containers(self) -> None:
        from app.models import Task, TaskStatus
        from app.sandbox_runner import reconcile_workspace_containers

        workspace_id = self.store.acquire_workspace(
            AcquireWorkspaceRequest(run_id="run-sweep")
        ).workspace.workspace_id
        task_id = str(uuid.uuid4())
        decision = self.store.create_with_admission(Task(
            task_id=task_id,
            status=TaskStatus.QUEUED,
            request=ws_request("run-sweep", workspace_id, call="sweep"),
        ))
        self.assertIsNone(decision.workspace_result)
        labels = self.store.prepare_container_identity(
            task_id, self.config.deployment_id
        )

        base = {
            "com.alphafrog.role": "python-sandbox-worker",
            "com.alphafrog.owner": "python-sandbox-service",
        }
        matched_name = f"af-sweep-matched-{uuid.uuid4().hex[:8]}"
        foreign_name = f"af-sweep-foreign-{uuid.uuid4().hex[:8]}"
        generic_name = f"af-sweep-generic-{uuid.uuid4().hex[:8]}"
        self._started_containers = [matched_name, foreign_name, generic_name]

        def run_label_args(extra: dict) -> list[str]:
            return [
                arg for key, value in {**base, **extra}.items()
                for arg in ("-l", f"{key}={value}")
            ]
        for name, extra in (
            (matched_name, labels),
            # 同一 daemon 上的另一个部署：绝不触碰。
            (foreign_name, {**labels,
                            "com.alphafrog.sandbox.deployment-id":
                                "not-this-deployment"}),
            # 只有通用 worker 标签、没有身份元组的容器：上报，但绝不停止。
            (generic_name, {}),
        ):
            started = _docker(
                "run", "-d", "--name", name, *run_label_args(extra),
                self.image, "sleep", "120",
            )
            self.assertEqual(started.returncode, 0, started.stderr)

        report = reconcile_workspace_containers(self.config, self.store)

        self.assertEqual(report["stopped"], 1)
        self.assertGreaterEqual(report["foreign"], 1)
        self.assertGreaterEqual(report["mismatched"], 1)
        # 匹配的容器已被停止并删除（inspect 不到）。
        gone = _docker("inspect", matched_name)
        self.assertNotEqual(gone.returncode, 0)
        # 其他部署的容器和通用标签容器照常运行。
        for name in (foreign_name, generic_name):
            state = _docker("inspect", "-f", "{{.State.Running}}", name)
            self.assertEqual(state.returncode, 0, state.stderr)
            self.assertEqual(state.stdout.strip(), "true")


if __name__ == "__main__":
    unittest.main()
