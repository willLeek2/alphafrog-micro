"""阿里云沙箱接入生产：动态键、判定逻辑、会话与创建期冻结的单元测试。

本机没有 Docker、没有阿里云凭据，也不需要：开发包用替身对象代替，文件系统用
临时目录。覆盖：
- 四个动态键的校验与整份应用（非法值整份拒绝；回退要显式写默认值）；
- 四步判定的每一步与边界（总开关、机器配置缺失、允许名单、体积预检四项、稳定抽签），
  以及允许名单命中但输入超限时「照常去云端并记下超限项」；
- 机器设置解析（含可选的接口地址与域名）与 ``aliyun:<地域>:<模板>`` 引用的拆解；
- CloudSession 的三层命令超时、安装用探测到的解释器、拷贝钩子与 run() 拒绝；
- create_task 把判定结果冻结进 runtime_image_ref（机器未配置或重放请求时不统计体积），
  以及任务执行按冻结值分流、把冻结值传给执行器、云端沙箱编号无条件落库、
  执行器抛错时任务按失败收尾。
"""

from __future__ import annotations

import asyncio
import hashlib
from datetime import datetime, timedelta, timezone
import os
import sys
import tempfile
import threading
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
    decision_log_fields,
    decide_backend,
    input_limit_violations,
    lottery_hit,
    measure_inputs,
)
from app.cloud.executor import InputTooLargeForCloudError  # noqa: E402
from app.cloud.session import (  # noqa: E402
    DEFAULT_COMMAND_TIMEOUT_SECONDS,
    DEFAULT_CONTROL_TIMEOUT_SECONDS,
    DEFAULT_INSTALL_TIMEOUT_SECONDS,
    REQUEST_TIMEOUT_MARGIN_SECONDS,
    CloudSession,
)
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
        data_dir=Path(tempfile.gettempdir()) / "af-cloud-test-data",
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

    def test_optional_api_url_and_domain_override_the_derived_defaults(self):
        env = {"E2B_API_KEY": "k", "AF_SANDBOX_ALIYUN_REGION": "cn-beijing", "AF_SANDBOX_ALIYUN_TEMPLATE": "t"}
        settings = load_cloud_settings({**env, "AF_SANDBOX_ALIYUN_API_URL": " https://api.example.internal ", "AF_SANDBOX_ALIYUN_DOMAIN": "example.internal"})
        self.assertEqual(settings.api_url, "https://api.example.internal")
        self.assertEqual(settings.domain, "example.internal")

    def test_settings_for_a_frozen_region_and_template(self):
        settings = load_cloud_settings(
            {
                "E2B_API_KEY": "k",
                "AF_SANDBOX_ALIYUN_REGION": "cn-beijing",
                "AF_SANDBOX_ALIYUN_TEMPLATE": "tpl-1",
                "AF_SANDBOX_ALIYUN_API_URL": "https://api.example.internal",
                "AF_SANDBOX_ALIYUN_DOMAIN": "example.internal",
                "AF_SANDBOX_ALIYUN_UPLOAD_MAX_BYTES": "1048576",
            }
        )
        # 同一地域只换模板：机器上显式配置的接口地址与域名保留。
        same_region = settings.for_region_and_template("cn-beijing", "tpl-9")
        self.assertEqual((same_region.template, same_region.image_ref), ("tpl-9", "aliyun:cn-beijing:tpl-9"))
        self.assertEqual(same_region.api_url, "https://api.example.internal")
        self.assertEqual(same_region.domain, "example.internal")
        self.assertEqual(same_region.upload_max_bytes, MB)
        # 地域不同：显式配置的地址只对配置时的地域有效，改按地域推导默认值。
        other_region = settings.for_region_and_template("cn-shanghai", "tpl-9")
        self.assertEqual(other_region.image_ref, "aliyun:cn-shanghai:tpl-9")
        self.assertEqual(other_region.api_url, "https://api.cn-shanghai.sandbox.aliyuncs.com")
        self.assertEqual(other_region.domain, "cn-shanghai.sandbox.aliyuncs.com")
        self.assertEqual(other_region.api_key, "k")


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

    def test_allowlist_hit_with_oversized_input_still_goes_cloud_and_reports_the_violation(self):
        # 允许名单是显式指定：输入超限也照常去云端并登记（创建接口不能报错，否则上游拿不到
        # 任务编号会反复重发），超限项记在判定里，由执行器在创建沙箱之前复核并以任务失败结束。
        big = InputStats(dataset_max_file_bytes=31 * MB)
        for stats, expected in (
            (big, "single dataset file"),
            (InputStats(workspace_total_bytes=31 * MB), "workspace total"),
        ):
            with self.subTest(expected):
                decision = decide_backend(
                    _routing(aliyunRunIdAllowlist=["run-1"]),
                    self.settings,
                    run_id="run-1",
                    operation_id="run-1:c:1",
                    stats=stats,
                    max_entries=10000,
                )
                self.assertEqual(decision.backend, "aliyun")
                self.assertEqual(decision.runtime_image_ref, IMAGE_REF)
                self.assertEqual(decision.reason, "allowlist:run-1")
                self.assertEqual(len(decision.limit_violations), 1)
                self.assertIn(expected, decision.limit_violations[0])
                self.assertIn(f"{31 * MB} bytes > limit {30 * MB}", decision.limit_violations[0])
        # 操作编号允许名单同理。
        decision = decide_backend(
            _routing(aliyunOperationAllowlist=["op-9"]),
            self.settings,
            run_id=None,
            operation_id="op-9",
            stats=big,
            max_entries=10000,
        )
        self.assertEqual((decision.backend, decision.reason), ("aliyun", "allowlist:op-9"))
        self.assertEqual(len(decision.limit_violations), 1)
        # 没超限的允许名单命中不带超限项。
        clean = decide_backend(
            _routing(aliyunRunIdAllowlist=["run-1"]),
            self.settings,
            run_id="run-1",
            operation_id="run-1:c:1",
            stats=InputStats(),
            max_entries=10000,
        )
        self.assertEqual(clean.limit_violations, ())
        # 判定日志字段里带上超限项，运行时能从日志看出这个任务为何会在创建沙箱前失败。
        fields = decision_log_fields(decision)
        self.assertEqual(fields["backend"], "aliyun")
        self.assertEqual(fields["runtime_image_ref"], IMAGE_REF)
        self.assertEqual(len(fields["limit_violations"]), 1)
        self.assertEqual(decision_log_fields(clean)["runtime_image_ref"], IMAGE_REF)
        local = decide_backend(_routing(), self.settings, run_id=None, operation_id="op-1", stats=InputStats(), max_entries=10000)
        self.assertEqual(decision_log_fields(local)["runtime_image_ref"], "-")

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
                self.assertEqual(len(decision.limit_violations), 1, name)
        # 刚好等于上限不算超限。
        edge = InputStats(workspace_max_file_bytes=30 * MB, workspace_total_bytes=30 * MB, workspace_file_count=10000)
        self.assertEqual(input_limit_violations(edge, max_file_bytes=30 * MB, max_total_bytes=30 * MB, max_entries=10000), [])
        self.assertEqual(
            decide_backend(_routing(aliyunRolloutPercent=100), self.settings, run_id=None, operation_id="op-1", stats=edge, max_entries=10000).limit_violations,
            (),
        )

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
    def test_control_command_uses_the_short_timeout(self):
        # 建目录、清理、写取消标记一类控制命令：120 秒，请求超时多 30 秒余量。
        client = _FakeClient()
        session = CloudSession(client, object(), sandbox_id="sbx-1", command_user="alphafrog-sandbox")
        output = session.execute_command("echo hi", workdir="/sandbox/runs/t1")
        self.assertEqual((output.exit_code, output.stdout, output.stderr), (0, "out", "err"))
        _, command, kwargs = client.calls[0]
        self.assertEqual(command, "echo hi")
        self.assertEqual(kwargs["cwd"], "/sandbox/runs/t1")
        self.assertEqual(kwargs["user"], "alphafrog-sandbox")
        self.assertEqual(kwargs["timeout"], DEFAULT_CONTROL_TIMEOUT_SECONDS)
        self.assertEqual(kwargs["timeout"], 120)
        self.assertEqual(kwargs["request_timeout"], 120 + REQUEST_TIMEOUT_MARGIN_SECONDS)
        self.assertEqual(session.container_id, "sbx-1")

    def test_wrapper_command_uses_the_task_level_long_timeout(self):
        # 运行限流执行包装器的那条命令要等到任务超时：开发包默认 60 秒会把它杀掉。
        client = _FakeClient()
        session = CloudSession(client, object(), sandbox_id="sbx-1", command_user="alphafrog-sandbox")
        session.execute_command("sh -lc 'cd /opt/alphafrog/sandbox-platform && /usr/local/bin/python3 -m app.bounded_exec_wrapper /sandbox/runs/t1/input.json'")
        kwargs = client.calls[0][2]
        self.assertEqual(kwargs["timeout"], DEFAULT_COMMAND_TIMEOUT_SECONDS)
        self.assertGreaterEqual(kwargs["timeout"], 3 * 3600)
        self.assertEqual(kwargs["request_timeout"], DEFAULT_COMMAND_TIMEOUT_SECONDS + REQUEST_TIMEOUT_MARGIN_SECONDS)
        # 超时值可以按机器配置覆盖。
        session = CloudSession(client, object(), sandbox_id="sbx-1", command_user="u", command_timeout_seconds=7200, control_timeout_seconds=60)
        session.execute_command("echo hi")
        self.assertEqual(client.calls[1][2]["timeout"], 60)
        session.execute_command("python -m app.bounded_exec_wrapper x.json")
        self.assertEqual(client.calls[2][2]["timeout"], 7200)
        # 目录名或文件名里恰好含有包装器模块名（没有 ``-m`` 前缀）的控制命令仍是短超时。
        session.execute_command("cd /opt/app.bounded_exec_wrapper.d && cp x.json app.bounded_exec_wrapper.json")
        self.assertEqual(client.calls[3][2]["timeout"], 60)

    def test_install_runs_pip_as_user_and_raises_on_failure(self):
        client = _FakeClient()
        session = CloudSession(client, object(), sandbox_id="sbx-1", command_user="u1")
        session.install([" numpy ", "pandas==2.0"])
        command = client.calls[0][1]
        self.assertIn("pip install --user", command)
        self.assertIn("numpy", command)
        self.assertIn("pandas==2.0", command)
        kwargs = client.calls[0][2]
        self.assertEqual(kwargs["timeout"], DEFAULT_INSTALL_TIMEOUT_SECONDS)
        self.assertEqual(kwargs["timeout"], 900)
        self.assertEqual(kwargs["request_timeout"], 900 + REQUEST_TIMEOUT_MARGIN_SECONDS)
        self.assertEqual(kwargs["user"], "u1")
        session.install([])
        self.assertEqual(len(client.calls), 1)
        client.install_exit = 1
        with self.assertRaises(RuntimeError):
            session.install(["numpy"])

    def test_install_uses_the_interpreter_probed_at_init(self):
        # 包装器与 pip 必须是同一个解释器：初始化探测到的绝对路径优先，没探测到才退回 PATH 里的 python。
        client = _FakeClient()
        session = CloudSession(client, object(), sandbox_id="sbx-1", command_user="u1")
        session.install(["numpy"])
        self.assertTrue(client.calls[0][1].startswith("python -m pip install --user"), client.calls[0][1])
        session.probed_python_executable = "/usr/local/bin/python3"
        session.install(["numpy"])
        self.assertTrue(client.calls[1][1].startswith("/usr/local/bin/python3 -m pip install --user"), client.calls[1][1])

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
        # 目标必须是一个文件名：根目录这种没有文件名的目标在触达远端之前就拒绝。
        with self.assertRaises(ValueError):
            container_copy.copy_file_to_container(session, path, "/")
        self.assertEqual(len(client.calls), 1)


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

    def test_explicit_allowlist_with_oversized_workspace_is_registered_as_a_cloud_task(self):
        # 允许名单命中 + 工作区超限：创建接口照常登记（上游拿到任务编号），任务冻结为云端，
        # 超限项写进判定日志，由执行器在创建沙箱之前复核并以任务失败结束。
        self.dynamic.apply_dynamic_payload({"executionBackend": "aliyun", "aliyunRunIdAllowlist": ["run-1"]})
        with tempfile.TemporaryDirectory() as tmp:
            workspace_root = Path(tmp)
            (workspace_root / "ws-1").mkdir()
            (workspace_root / "ws-1" / "big.bin").write_bytes(b"0" * (20 * 1024))
            request = _keyed_request(run_id="run-1", workspace_id="ws-1", workspace_generation="1")
            with patch.object(main, "_workspace_directory", lambda workspace_id: workspace_root / workspace_id), patch.object(
                main, "cloud_settings", _cloud_settings(upload_max_bytes=16 * 1024)
            ), self.assertLogs(main.logger, level="INFO") as logs:
                response = asyncio.run(main.create_task(request))
            self.assertTrue(response.task_id)
            self.assertEqual(self._created_task().runtime_image_ref, IMAGE_REF)
            self.assertEqual(self._created_task().task_id, response.task_id)
        self.store.create_with_admission.assert_called_once()
        selected = [line for line in logs.output if "TASK_BACKEND_SELECTED" in line]
        self.assertEqual(len(selected), 1)
        self.assertIn("backend=aliyun", selected[0])
        self.assertIn("reason=allowlist:run-1", selected[0])
        self.assertIn("workspace_max_bytes=20480", selected[0])
        self.assertIn("single workspace file 20480 bytes > limit 16384", selected[0])

    def test_unconfigured_machine_skips_input_measurement(self):
        # 总开关是 aliyun 但机器没配钥匙：不扫盘，判定按空统计进行，日志留下
        # reason=cloud-unconfigured 作为证据，任务留在本地。
        self.dynamic.apply_dynamic_payload({"executionBackend": "aliyun", "aliyunOperationAllowlist": ["run-1:call-1:1"]})
        with patch.object(main, "cloud_settings", _cloud_settings(api_key="")), patch.object(
            main, "_measure_cloud_inputs"
        ) as measure, self.assertLogs(main.logger, level="INFO") as logs:
            asyncio.run(main.create_task(_keyed_request()))
        measure.assert_not_called()
        self.assertEqual(self._created_task().runtime_image_ref, main.config.sandbox_image)
        selected = [line for line in logs.output if "TASK_BACKEND_SELECTED" in line]
        self.assertEqual(len(selected), 1)
        self.assertIn("backend=docker", selected[0])
        self.assertIn("reason=cloud-unconfigured", selected[0])

    def test_backend_off_skips_input_measurement(self):
        with patch.object(main, "_measure_cloud_inputs") as measure:
            asyncio.run(main.create_task(_keyed_request()))
        measure.assert_not_called()
        self.assertEqual(self._created_task().runtime_image_ref, main.config.sandbox_image)

    def test_replayed_request_skips_measurement_and_registration(self):
        self.dynamic.apply_dynamic_payload({"executionBackend": "aliyun", "aliyunOperationAllowlist": ["run-1:call-1:1"]})
        existing = SimpleNamespace(
            task=SimpleNamespace(task_id="22222222-2222-2222-2222-222222222222", status=TaskStatus.RUNNING, request_fingerprint="fp"),
            existing=True,
            workspace_result=None,
        )
        self.store.find_existing.return_value = existing
        with patch.object(main, "_measure_cloud_inputs") as measure:
            response = asyncio.run(main.create_task(_keyed_request()))
        measure.assert_not_called()
        self.store.create_with_admission.assert_not_called()
        self.assertEqual(response.task_id, existing.task.task_id)
        self.assertTrue(response.existing)

    def test_measurement_runs_off_the_event_loop_thread(self):
        self.dynamic.apply_dynamic_payload({"executionBackend": "aliyun", "aliyunRolloutPercent": 100})
        seen_threads = []
        original = main._measure_cloud_inputs

        def spy(config, request):
            seen_threads.append(threading.current_thread() is threading.main_thread())
            return original(config, request)

        with patch.object(main, "_measure_cloud_inputs", side_effect=spy) as measure:
            asyncio.run(main.create_task(_keyed_request()))
        measure.assert_called_once()
        self.assertEqual(seen_threads, [False], "host disk scan must not run on the event loop thread")
        self.assertEqual(self._created_task().runtime_image_ref, IMAGE_REF)

    def test_workspace_directory_that_cannot_be_resolved_only_skips_workspace_stats(self):
        # 工作区目录解析失败时只统计数据集，判定不报错（运行时会用同一条错误让任务失败）。
        request = _keyed_request(run_id="run-1", workspace_id="../outside", workspace_generation="1")
        with patch.object(main, "_workspace_directory", side_effect=ValueError("outside")):
            stats = main._measure_cloud_inputs(_config(data_dir=Path(tempfile.gettempdir()) / "af-cloud-test-data"), request)
        self.assertEqual(stats, InputStats())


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

    def test_frozen_image_ref_is_passed_to_the_cloud_runner(self):
        # 排队期间机器配置改了也没关系：执行器按任务记录里冻结的（地域, 模板）创建沙箱。
        task = self._task("aliyun:cn-shanghai:tpl-9")
        with patch.object(main, "run_in_cloud_sandbox", return_value={"exit_code": 0, "stdout": "", "stderr": "", "timings": {}}) as cloud, patch.object(
            main, "run_in_sandbox"
        ) as local:
            self._run(task)
        self.assertEqual(local.call_count, 0)
        kwargs = cloud.call_args.kwargs
        self.assertEqual(kwargs["runtime_image_ref"], "aliyun:cn-shanghai:tpl-9")
        self.assertEqual(kwargs["cloud_settings"].image_ref, IMAGE_REF, "machine settings unchanged; the executor resolves the frozen ref")
        self.assertEqual(cloud.call_args.args[1], task.task_id)

    def test_cloud_runner_failure_fails_the_task_with_the_error_message(self):
        # 创建沙箱之前就被执行器拒绝（输入超限）：没有沙箱编号可落库，任务按失败收尾、不可重试。
        task = self._task(IMAGE_REF)
        with patch.object(main, "run_in_cloud_sandbox", side_effect=InputTooLargeForCloudError("workspace has 5 files, limit 4")), self.assertLogs(
            main.logger, level="ERROR"
        ) as logs:
            self._run(task)
        self.store.record_container_id.assert_not_called()
        self.store.complete_execution.assert_called_once()
        task_id, candidate = self.store.complete_execution.call_args[0]
        self.assertEqual(task_id, task.task_id)
        self.assertEqual(candidate.status, TaskStatus.FAILED)
        self.assertEqual(candidate.result.exit_code, -1)
        # 异常文本原样进入任务的 stderr 与 error，固定前缀可按标识码检索。
        self.assertEqual(candidate.result.stderr, "INPUT_TOO_LARGE_FOR_CLOUD: workspace has 5 files, limit 4")
        self.assertEqual(candidate.error, "INPUT_TOO_LARGE_FOR_CLOUD: workspace has 5 files, limit 4")
        self.assertFalse(candidate.result.retryable)
        self.assertEqual(candidate.result.resource_usage.exit_reason, "EXECUTION_ERROR")
        self.assertTrue(any("Task %s failed" % task.task_id in line for line in logs.output))

    def test_cloud_runner_failure_after_sandbox_creation_keeps_the_recorded_sandbox_id(self):
        # 沙箱建好后才出错：编号已经由回调落库，收尾日志从任务记录里取它，不因异常丢失。
        task = self._task(IMAGE_REF)

        def failing_runner(*_args, **kwargs):
            kwargs["on_sandbox_created"]("sbx-late")
            raise RuntimeError("cloud step 'chown-sandbox' failed")

        def complete(task_id, candidate):
            now = datetime.now(timezone.utc)
            return Task(
                task_id=task_id,
                status=candidate.status,
                request=task.request,
                effective_output_limits=task.effective_output_limits,
                runtime_image_ref=task.runtime_image_ref,
                container_id="sbx-late",
                started_at=now - timedelta(seconds=1),
                finished_at=now,
            )

        self.store.complete_execution.side_effect = complete
        with patch.object(main, "run_in_cloud_sandbox", side_effect=failing_runner), self.assertLogs(main.logger, level="INFO") as logs:
            self._run(task)
        self.store.record_container_id.assert_called_once_with(task.task_id, "sbx-late")
        completed = [line for line in logs.output if "TASK_COMPLETED" in line]
        self.assertEqual(len(completed), 1)
        self.assertIn("status=FAILED", completed[0])
        self.assertIn("container_id=sbx-late", completed[0])

    def test_local_task_keeps_the_docker_runner_without_cloud_kwargs(self):
        task = self._task("registry.local/alphafrog/runtime@sha256:" + "a" * 64)
        with patch.object(main, "run_in_cloud_sandbox") as cloud, patch.object(main, "run_in_sandbox", return_value={}) as local:
            self._run(task)
        self.assertEqual(cloud.call_count, 0)
        self.assertEqual(local.call_count, 1)
        self.assertNotIn("cloud_settings", local.call_args.kwargs)


if __name__ == "__main__":
    unittest.main()
