"""平台 04（阿里云沙箱接入生产）：动态键、判定逻辑、会话与创建期冻结的单元测试。

本机没有 Docker、没有阿里云凭据，也不需要：开发包用替身对象代替，文件系统用
临时目录。覆盖：
- 四个动态键的校验与整份应用（非法值整份拒绝；回退要显式写默认值）；
- 四步判定的每一步与边界（总开关、机器配置缺失、允许名单、体积预检四项、稳定抽签）；
- 机器设置解析与 ``aliyun:<地域>:<模板>`` 引用的拆解；
- CloudSession 的命令、安装、拷贝钩子与 run() 拒绝；
- create_task 把判定结果冻结进 runtime_image_ref，以及任务执行按冻结值分流、
  云端沙箱编号无条件落库。
"""

from __future__ import annotations

import asyncio
import dataclasses
import hashlib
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

from app import main  # noqa: E402
from app.security import container_copy  # noqa: E402
from app.backend_policy import (  # noqa: E402
    InputStats,
    allowlist_hit,
    decide_backend,
    input_limit_violations,
    lottery_hit,
    measure_inputs,
)
from app.cloud.executor import InputTooLargeForCloudError  # noqa: E402
from app.cloud.session import CloudSession  # noqa: E402
from app.cloud.settings import (  # noqa: E402
    CloudSettings,
    load_cloud_settings,
    parse_aliyun_image_ref,
)
from app.config import SandboxConfig  # noqa: E402
from app.models import EffectiveOutputLimits, ExecuteRequest, Task, TaskStatus  # noqa: E402
from app.nacos_config import DynamicSandboxConfig  # noqa: E402
from app.providers.aliyun import CommandOutcome  # noqa: E402

MB = 1024 * 1024
IMAGE_REF = "aliyun:cn-beijing:tpl-1"


def _config(**overrides) -> SandboxConfig:
    base = dict(
        data_dir=Path(tempfile.gettempdir()) / "af-p04-test-data",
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


def _cloud_settings(**overrides) -> CloudSettings:
    base = dict(
        api_key="secret-key-value",
        region="cn-beijing",
        template="tpl-1",
        api_url="https://api.cn-beijing.sandbox.aliyuncs.com",
        domain="cn-beijing.sandbox.aliyuncs.com",
        upload_max_bytes=30 * MB,
    )
    base.update(overrides)
    return CloudSettings(**base)


def _routing(**overrides) -> dict:
    base = {
        "executionBackend": "aliyun",
        "aliyunRolloutPercent": 0,
        "aliyunRunIdAllowlist": [],
        "aliyunOperationAllowlist": [],
        "sourceRevision": "rev-test",
    }
    base.update(overrides)
    return base


# ---------------------------------------------------------------------- #
# dynamic keys
# ---------------------------------------------------------------------- #
class CloudRoutingDynamicKeysTest(unittest.TestCase):
    def setUp(self) -> None:
        self.dynamic = DynamicSandboxConfig(_config())

    def test_defaults_are_all_local_docker(self):
        snapshot = self.dynamic.cloud_routing_snapshot()
        self.assertEqual(snapshot["executionBackend"], "docker")
        self.assertEqual(snapshot["aliyunRolloutPercent"], 0)
        self.assertEqual(snapshot["aliyunRunIdAllowlist"], [])
        self.assertEqual(snapshot["aliyunOperationAllowlist"], [])

    def test_valid_payload_applies_all_four_keys(self):
        ok = self.dynamic.apply_dynamic_payload(
            {
                "executionBackend": "aliyun",
                "aliyunRolloutPercent": 10,
                "aliyunRunIdAllowlist": [" run-1 ", "run-2", "run-1"],
                "aliyunOperationAllowlist": ["op-1:"],
            }
        )
        self.assertTrue(ok)
        snapshot = self.dynamic.cloud_routing_snapshot()
        self.assertEqual(snapshot["executionBackend"], "aliyun")
        self.assertEqual(snapshot["aliyunRolloutPercent"], 10)
        self.assertEqual(snapshot["aliyunRunIdAllowlist"], ["run-1", "run-2"])
        self.assertEqual(snapshot["aliyunOperationAllowlist"], ["op-1:"])
        self.assertNotEqual(snapshot["sourceRevision"], "static-default")

    def test_invalid_value_rejects_the_whole_payload(self):
        self.assertTrue(self.dynamic.apply_dynamic_payload({"aliyunRolloutPercent": 5}))
        for bad in (
            {"executionBackend": "k8s"},
            {"executionBackend": None},
            {"aliyunRolloutPercent": 101},
            {"aliyunRolloutPercent": -1},
            {"aliyunRolloutPercent": True},
            {"aliyunRunIdAllowlist": "run-1"},
            {"aliyunRunIdAllowlist": ["run-1", 7]},
            {"aliyunRunIdAllowlist": ["  "]},
            {"aliyunOperationAllowlist": {}},
        ):
            with self.subTest(bad=bad):
                self.assertFalse(self.dynamic.apply_dynamic_payload(bad))
                snapshot = self.dynamic.cloud_routing_snapshot()
                self.assertEqual(snapshot["aliyunRolloutPercent"], 5, "last-known-good kept")

    def test_rollback_needs_explicit_defaults(self):
        self.dynamic.apply_dynamic_payload(
            {"executionBackend": "aliyun", "aliyunRolloutPercent": 50, "aliyunRunIdAllowlist": ["run-1"]}
        )
        # 只删键不会回退内存值：空载荷保持原值。
        self.dynamic.apply_dynamic_payload({})
        snapshot = self.dynamic.cloud_routing_snapshot()
        self.assertEqual(snapshot["executionBackend"], "aliyun")
        self.assertEqual(snapshot["aliyunRunIdAllowlist"], ["run-1"])
        self.dynamic.apply_dynamic_payload(
            {"executionBackend": "docker", "aliyunRolloutPercent": 0, "aliyunRunIdAllowlist": []}
        )
        snapshot = self.dynamic.cloud_routing_snapshot()
        self.assertEqual(snapshot["executionBackend"], "docker")
        self.assertEqual(snapshot["aliyunRolloutPercent"], 0)
        self.assertEqual(snapshot["aliyunRunIdAllowlist"], [])

    def test_snapshot_returns_copies(self):
        self.dynamic.apply_dynamic_payload({"aliyunRunIdAllowlist": ["run-1"]})
        first = self.dynamic.cloud_routing_snapshot()
        first["aliyunRunIdAllowlist"].append("mutated")
        self.assertEqual(self.dynamic.cloud_routing_snapshot()["aliyunRunIdAllowlist"], ["run-1"])


# ---------------------------------------------------------------------- #
# settings
# ---------------------------------------------------------------------- #
class CloudSettingsTest(unittest.TestCase):
    def test_loads_from_environment_and_derives_endpoints(self):
        settings = load_cloud_settings(
            {
                "E2B_API_KEY": " k ",
                "AF_SANDBOX_ALIYUN_REGION": "cn-beijing",
                "AF_SANDBOX_ALIYUN_TEMPLATE": "tpl",
            }
        )
        self.assertTrue(settings.available)
        self.assertEqual(settings.api_key, "k")
        self.assertEqual(settings.api_url, "https://api.cn-beijing.sandbox.aliyuncs.com")
        self.assertEqual(settings.domain, "cn-beijing.sandbox.aliyuncs.com")
        self.assertEqual(settings.upload_max_bytes, 30 * MB)
        self.assertEqual(settings.image_ref, "aliyun:cn-beijing:tpl")
        self.assertNotIn("k", repr(settings).replace("key=", ""))

    def test_missing_any_item_means_unavailable(self):
        self.assertFalse(load_cloud_settings({}).available)
        self.assertFalse(
            load_cloud_settings({"E2B_API_KEY": "k", "AF_SANDBOX_ALIYUN_REGION": "r", "AF_SANDBOX_ALIYUN_TEMPLATE": ""}).available
        )

    def test_invalid_upload_limit_falls_back_to_default(self):
        env = {"E2B_API_KEY": "k", "AF_SANDBOX_ALIYUN_REGION": "r", "AF_SANDBOX_ALIYUN_TEMPLATE": "t"}
        self.assertEqual(load_cloud_settings({**env, "AF_SANDBOX_ALIYUN_UPLOAD_MAX_BYTES": "abc"}).upload_max_bytes, 30 * MB)
        self.assertEqual(load_cloud_settings({**env, "AF_SANDBOX_ALIYUN_UPLOAD_MAX_BYTES": "0"}).upload_max_bytes, 30 * MB)
        self.assertEqual(load_cloud_settings({**env, "AF_SANDBOX_ALIYUN_UPLOAD_MAX_BYTES": "1048576"}).upload_max_bytes, MB)

    def test_parse_image_ref(self):
        self.assertEqual(parse_aliyun_image_ref("aliyun:cn-beijing:tpl-1"), ("cn-beijing", "tpl-1"))
        self.assertIsNone(parse_aliyun_image_ref("sha256:" + "a" * 64))
        self.assertIsNone(parse_aliyun_image_ref("aliyun:cn-beijing"))
        self.assertIsNone(parse_aliyun_image_ref("aliyun::tpl"))


# ---------------------------------------------------------------------- #
# decision
# ---------------------------------------------------------------------- #
class BackendDecisionTest(unittest.TestCase):
    def setUp(self):
        self.settings = _cloud_settings()
        self.empty = InputStats()

    def test_backend_off_stays_local_even_when_allowlisted(self):
        decision = decide_backend(
            _routing(executionBackend="docker", aliyunRunIdAllowlist=["run-1"]),
            self.settings,
            run_id="run-1",
            operation_id="run-1:c:1",
            stats=self.empty,
            max_entries=10000,
        )
        self.assertEqual(decision.backend, "docker")
        self.assertEqual(decision.reason, "backend-off")
        self.assertEqual(decision.runtime_image_ref, "")

    def test_unconfigured_machine_stays_local(self):
        decision = decide_backend(
            _routing(aliyunRunIdAllowlist=["run-1"]),
            _cloud_settings(api_key=""),
            run_id="run-1",
            operation_id="run-1:c:1",
            stats=self.empty,
            max_entries=10000,
        )
        self.assertEqual(decision.backend, "docker")
        self.assertEqual(decision.reason, "cloud-unconfigured")

    def test_allowlist_hit_goes_cloud_regardless_of_percent(self):
        decision = decide_backend(
            _routing(aliyunRolloutPercent=0, aliyunRunIdAllowlist=["run-1"]),
            self.settings,
            run_id="run-1",
            operation_id="run-1:c:1",
            stats=self.empty,
            max_entries=10000,
        )
        self.assertEqual(decision.backend, "aliyun")
        self.assertEqual(decision.runtime_image_ref, IMAGE_REF)
        self.assertEqual(decision.reason, "allowlist:run-1")
        self.assertEqual(decision.routing_source_revision, "rev-test")

    def test_allowlist_hit_with_oversized_input_is_an_error(self):
        big = InputStats(dataset_max_file_bytes=31 * MB)
        with self.assertRaises(InputTooLargeForCloudError) as raised:
            decide_backend(
                _routing(aliyunRunIdAllowlist=["run-1"]),
                self.settings,
                run_id="run-1",
                operation_id="run-1:c:1",
                stats=big,
                max_entries=10000,
            )
        self.assertIn("allowlist entry 'run-1'", str(raised.exception))
        self.assertIn("single dataset file", str(raised.exception))

    def test_four_precheck_conditions_each_keep_the_task_local(self):
        cases = {
            "dataset single file": InputStats(dataset_max_file_bytes=31 * MB),
            "workspace single file": InputStats(workspace_max_file_bytes=31 * MB),
            "workspace total": InputStats(workspace_total_bytes=31 * MB),
            "workspace file count": InputStats(workspace_file_count=10001),
        }
        for name, stats in cases.items():
            with self.subTest(name):
                decision = decide_backend(
                    _routing(aliyunRolloutPercent=100),
                    self.settings,
                    run_id=None,
                    operation_id="op-1",
                    stats=stats,
                    max_entries=10000,
                )
                self.assertEqual(decision.backend, "docker", name)
                self.assertEqual(decision.reason, "input-too-large", name)
        # 刚好等于上限不算超限。
        edge = InputStats(workspace_max_file_bytes=30 * MB, workspace_total_bytes=30 * MB, workspace_file_count=10000)
        self.assertEqual(input_limit_violations(edge, max_file_bytes=30 * MB, max_total_bytes=30 * MB, max_entries=10000), [])

    def test_lottery_percent_boundaries_and_stability(self):
        def decide(percent, operation_id):
            return decide_backend(
                _routing(aliyunRolloutPercent=percent),
                self.settings,
                run_id=None,
                operation_id=operation_id,
                stats=self.empty,
                max_entries=10000,
            )

        self.assertEqual(decide(0, "op-1").reason, "lottery-miss")
        self.assertEqual(decide(100, "op-1").reason, "lottery-hit")
        self.assertEqual(decide(100, "op-1").backend, "aliyun")
        first = decide(50, "run-9:call-2:1").backend
        for _ in range(5):
            self.assertEqual(decide(50, "run-9:call-2:1").backend, first)
        self.assertFalse(lottery_hit("", 0))
        self.assertTrue(lottery_hit("", 100))

    def test_lottery_distribution_is_close_to_percent(self):
        hits = sum(1 for i in range(2000) if lottery_hit(f"op-{i}", 25))
        self.assertTrue(400 <= hits <= 600, f"hits={hits}")

    def test_allowlist_matching_rules(self):
        self.assertEqual(allowlist_hit(["run-1"], run_id="run-1", operation_id="x"), "run-1")
        # 运行编号为空时按操作编号的 <运行编号>: 前缀兼容。
        self.assertEqual(allowlist_hit(["run-1"], run_id=None, operation_id="run-1:c:1"), "run-1")
        self.assertEqual(allowlist_hit(["run-1"], run_id=None, operation_id="run-10:c:1"), None)
        self.assertEqual(allowlist_hit(["run-1:"], run_id=None, operation_id="run-1:c:1"), "run-1:")
        self.assertEqual(allowlist_hit([""], run_id="run-1", operation_id="run-1"), None)
        operation_hit = decide_backend(
            _routing(aliyunOperationAllowlist=["op-9"]),
            self.settings,
            run_id=None,
            operation_id="op-9",
            stats=self.empty,
            max_entries=10000,
        )
        self.assertEqual(operation_hit.reason, "allowlist:op-9")
        prefix_hit = decide_backend(
            _routing(aliyunOperationAllowlist=["op-9:"]),
            self.settings,
            run_id=None,
            operation_id="op-9:c:1",
            stats=self.empty,
            max_entries=10000,
        )
        self.assertEqual(prefix_hit.reason, "allowlist:op-9:")

    def test_measure_inputs_counts_dataset_and_workspace_files(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            data_dir = root / "data"
            (data_dir / "ds-1").mkdir(parents=True)
            (data_dir / "ds-1" / "a.csv").write_bytes(b"x" * 10)
            (data_dir / "ds-1" / "b.csv").write_bytes(b"y" * 30)
            (data_dir / "ds-1" / "skip.log").write_bytes(b"z" * 999)
            workspace = root / "ws"
            (workspace / "sub").mkdir(parents=True)
            (workspace / "one.py").write_bytes(b"1" * 100)
            (workspace / "sub" / "two.py").write_bytes(b"2" * 200)
            (workspace / ".env").write_bytes(b"3" * 5000)
            (workspace / "tmp").mkdir()
            (workspace / "tmp" / "three.py").write_bytes(b"4" * 5000)
            csv_text = "agent_run_dataset_id,dataset_file_path,from_ts_code,source_path\n1,/x/a.csv,,%s\nNONE,/x/manifest.json,,\n" % (
                data_dir / "ds-1" / "a.csv"
            )
            stats = measure_inputs(_config(data_dir=data_dir), ["ds-1"], csv_text, str(workspace))
            self.assertEqual(stats.dataset_file_count, 1)
            self.assertEqual(stats.dataset_max_file_bytes, 10)
            legacy = measure_inputs(_config(data_dir=data_dir), ["ds-1"], None, str(workspace))
            self.assertEqual(legacy.dataset_file_count, 3)
            self.assertEqual(legacy.dataset_max_file_bytes, 999)
            self.assertEqual(stats.workspace_file_count, 2)
            self.assertEqual(stats.workspace_total_bytes, 300)
            self.assertEqual(stats.workspace_max_file_bytes, 200)
            missing = measure_inputs(_config(data_dir=data_dir), ["does-not-exist"], None, None)
            self.assertEqual(missing, InputStats())


# ---------------------------------------------------------------------- #
# session
# ---------------------------------------------------------------------- #
class _FakeClient:
    def __init__(self):
        self.calls = []
        self.outcome = CommandOutcome(0, "out", "err")
        self.written = {}
        self.install_exit = 0

    def run_command(self, handle, command, **kwargs):
        self.calls.append(("run", command, kwargs))
        if "pip install" in command:
            return CommandOutcome(self.install_exit, "", "pip failed")
        return self.outcome

    def write_file(self, handle, path, data, *, user=None):
        self.calls.append(("write", path, user))
        self.written[path] = data


class CloudSessionTest(unittest.TestCase):
    def test_execute_command_passes_user_cwd_and_long_timeout(self):
        client = _FakeClient()
        session = CloudSession(client, object(), sandbox_id="sbx-1", command_user="alphafrog-sandbox")
        output = session.execute_command("echo hi", workdir="/sandbox/runs/t1")
        self.assertEqual((output.exit_code, output.stdout, output.stderr), (0, "out", "err"))
        _, command, kwargs = client.calls[0]
        self.assertEqual(command, "echo hi")
        self.assertEqual(kwargs["cwd"], "/sandbox/runs/t1")
        self.assertEqual(kwargs["user"], "alphafrog-sandbox")
        self.assertGreaterEqual(kwargs["timeout"], 3600)
        self.assertGreater(kwargs["request_timeout"], kwargs["timeout"])
        self.assertEqual(session.container_id, "sbx-1")

    def test_install_runs_pip_as_user_and_raises_on_failure(self):
        client = _FakeClient()
        session = CloudSession(client, object(), sandbox_id="sbx-1", command_user="u1")
        session.install([" numpy ", "pandas==2.0"])
        command = client.calls[0][1]
        self.assertIn("pip install --user", command)
        self.assertIn("numpy", command)
        self.assertIn("pandas==2.0", command)
        session.install([])
        self.assertEqual(len(client.calls), 1)
        client.install_exit = 1
        with self.assertRaises(RuntimeError):
            session.install(["numpy"])

    def test_run_is_refused_and_copy_hook_writes_bytes(self):
        client = _FakeClient()
        session = CloudSession(client, object(), sandbox_id="sbx-1", command_user="u1")
        with self.assertRaises(NotImplementedError):
            session.run("print(1)")
        with tempfile.NamedTemporaryFile(delete=False) as handle:
            handle.write(b"payload")
            path = handle.name
        container_copy.copy_file_to_container(session, path, "/sandbox/runtime-environment.json")
        self.assertEqual(client.written, {"/sandbox/runtime-environment.json": b"payload"})
        self.assertEqual(client.calls[0][2], "u1")


# ---------------------------------------------------------------------- #
# create_task freezing and worker dispatch
# ---------------------------------------------------------------------- #
def _keyed_request(code: str = "print(1)", **extra) -> ExecuteRequest:
    operation_id = extra.pop("operation_id", "run-1:call-1:1")
    fields = dict(
        dataset_ids=["dataset-1"],
        code=code,
        operation_id=operation_id,
        request_fingerprint="sha256:" + hashlib.sha256(f"{operation_id}:{code}".encode()).hexdigest(),
        resource_class="STANDARD",
        memory_limit_bytes=512 * 1024 * 1024,
        timeout_seconds=60.0,
    )
    fields.update(extra)
    return ExecuteRequest(**fields)


class CreateTaskBackendFreezeTest(unittest.TestCase):
    def setUp(self):
        self.store = MagicMock()
        self.store.find_existing.return_value = None
        self.store.create_with_admission.side_effect = (
            lambda task, admission=None: SimpleNamespace(workspace_result=None, task=task, existing=False)
        )
        self.patches = [
            patch.object(main, "task_store", self.store),
            patch.object(main, "cloud_settings", _cloud_settings()),
            patch.object(main, "task_queue", MagicMock(full=lambda: False, put_nowait=lambda *_: None)),
        ]
        for item in self.patches:
            item.start()
            self.addCleanup(item.stop)
        self.dynamic = DynamicSandboxConfig(_config())
        dynamic_patch = patch.object(main, "dynamic_config", self.dynamic)
        dynamic_patch.start()
        self.addCleanup(dynamic_patch.stop)

    def _created_task(self) -> Task:
        """最近一次登记的任务（多次创建时取最后一次）。"""
        self.assertTrue(self.store.create_with_admission.called)
        return self.store.create_with_admission.call_args[0][0]

    def test_backend_off_keeps_the_docker_image(self):
        asyncio.run(main.create_task(_keyed_request()))
        self.assertEqual(self._created_task().runtime_image_ref, main.config.sandbox_image)

    def test_allowlisted_run_is_frozen_as_cloud_image(self):
        self.dynamic.apply_dynamic_payload({"executionBackend": "aliyun", "aliyunRunIdAllowlist": ["run-1"]})
        asyncio.run(main.create_task(_keyed_request()))
        self.assertEqual(self._created_task().runtime_image_ref, IMAGE_REF)

    def test_lottery_miss_keeps_docker_and_percent_hundred_goes_cloud(self):
        self.dynamic.apply_dynamic_payload({"executionBackend": "aliyun", "aliyunRolloutPercent": 0})
        asyncio.run(main.create_task(_keyed_request()))
        self.assertEqual(self._created_task().runtime_image_ref, main.config.sandbox_image)
        self.dynamic.apply_dynamic_payload({"executionBackend": "aliyun", "aliyunRolloutPercent": 100})
        asyncio.run(main.create_task(_keyed_request(code="print(2)")))
        self.assertEqual(self._created_task().runtime_image_ref, IMAGE_REF)

    def test_unconfigured_machine_never_freezes_cloud(self):
        self.dynamic.apply_dynamic_payload({"executionBackend": "aliyun", "aliyunRolloutPercent": 100})
        with patch.object(main, "cloud_settings", _cloud_settings(api_key="")):
            asyncio.run(main.create_task(_keyed_request()))
        self.assertEqual(self._created_task().runtime_image_ref, main.config.sandbox_image)

    def test_explicit_allowlist_with_oversized_workspace_is_rejected(self):
        self.dynamic.apply_dynamic_payload({"executionBackend": "aliyun", "aliyunRunIdAllowlist": ["run-1"]})
        with tempfile.TemporaryDirectory() as tmp:
            workspace_root = Path(tmp)
            (workspace_root / "ws-1").mkdir()
            (workspace_root / "ws-1" / "big.bin").write_bytes(b"0" * (31 * MB))
            request = _keyed_request(run_id="run-1", workspace_id="ws-1", workspace_generation="1")
            with patch.object(main, "_workspace_directory", lambda workspace_id: workspace_root / workspace_id):
                with self.assertRaises(main.HTTPException) as raised:
                    asyncio.run(main.create_task(request))
            self.assertEqual(raised.exception.status_code, 400)
            self.assertIn("INPUT_TOO_LARGE_FOR_CLOUD", str(raised.exception.detail))
        self.store.create_with_admission.assert_not_called()


class WorkerDispatchTest(unittest.TestCase):
    def setUp(self):
        self.store = MagicMock()
        self.patches = [
            patch.object(main, "task_store", self.store),
            patch.object(main, "cloud_settings", _cloud_settings()),
        ]
        for item in self.patches:
            item.start()
            self.addCleanup(item.stop)

    def _task(self, image_ref: str) -> Task:
        request = _keyed_request()
        return Task(
            task_id="11111111-1111-1111-1111-111111111111",
            status=TaskStatus.QUEUED,
            request=request,
            effective_output_limits=EffectiveOutputLimits(**DynamicSandboxConfig(_config()).output_limits_snapshot()),
            runtime_image_ref=image_ref,
        )

    def _run(self, task: Task):
        self.store.begin_execution_exclusive.return_value = SimpleNamespace(busy=False, task=task)
        with patch.object(main, "_executing_task_ids", set()), patch.object(main, "cancel_registry", MagicMock()):
            asyncio.run(main._process_task_inner(task, worker_id=1))

    def test_cloud_task_runs_the_cloud_runner_and_records_sandbox_id_unconditionally(self):
        task = self._task(IMAGE_REF)
        fake_result = {
            "exit_code": 0,
            "stdout": "",
            "stderr": "",
            "dataset_dir": None,
            "timings": {},
            "container_id": "sbx-abc",
            "resource_usage": None,
            "workspace_safe_to_continue": False,
        }
        with patch.object(main, "run_in_cloud_sandbox", return_value=fake_result) as cloud, patch.object(
            main, "run_in_sandbox"
        ) as local:
            self._run(task)
        self.assertEqual(local.call_count, 0)
        self.assertEqual(cloud.call_count, 1)
        kwargs = cloud.call_args.kwargs
        self.assertEqual(kwargs["cloud_settings"].image_ref, IMAGE_REF)
        self.assertIn("archiveMaxEntries", kwargs["archive_limits"])
        self.assertTrue(callable(kwargs["on_sandbox_created"]))
        # 回调一触发就落库，不等任务结束、不看工作区是否为空。
        kwargs["on_sandbox_created"]("sbx-abc")
        self.store.record_container_id.assert_called_once_with(task.task_id, "sbx-abc")

    def test_local_task_keeps_the_docker_runner_without_cloud_kwargs(self):
        task = self._task("registry.local/alphafrog/runtime@sha256:" + "a" * 64)
        with patch.object(main, "run_in_cloud_sandbox") as cloud, patch.object(main, "run_in_sandbox", return_value={}) as local:
            self._run(task)
        self.assertEqual(cloud.call_count, 0)
        self.assertEqual(local.call_count, 1)
        self.assertNotIn("cloud_settings", local.call_args.kwargs)


if __name__ == "__main__":
    unittest.main()
