from __future__ import annotations

import json
import os
import sys
import tempfile
import types
import unittest
from dataclasses import replace
from pathlib import Path
from unittest.mock import Mock, patch

llm_sandbox = types.ModuleType("llm_sandbox")
llm_sandbox.SandboxSession = object
llm_sandbox_exceptions = types.ModuleType("llm_sandbox.exceptions")
llm_sandbox_exceptions.SandboxTimeoutError = TimeoutError
sys.modules.setdefault("llm_sandbox", llm_sandbox)
sys.modules.setdefault("llm_sandbox.exceptions", llm_sandbox_exceptions)

from app.config import SandboxConfig  # noqa: E402
from app.models import ExecutionEnvironment  # noqa: E402
from app.security import (  # noqa: E402
    ConfigurationError,
    validate_dynamic_install_safety,
)
from app.sandbox_runner import run_in_open_session  # noqa: E402


def _test_config() -> SandboxConfig:
    return SandboxConfig(
        data_dir=__import__("pathlib").Path("data/agent_datasets"),
        max_concurrency=1,
        execution_timeout_seconds=5.0,
        memory_limit="512m",
        memswap_limit="512m",
        docker_backend="docker",
        workdir="/sandbox",
        log_level="INFO",
        sandbox_image="alphafrog-sandbox-runtime:latest",
        skip_environment_setup=True,
        preinstalled_libraries=frozenset(),
        container_max_concurrency=1,
        workspace_root="/sandbox/runs",
        compat_input_path_enabled=True,
    )


class _PutArchiveRecorder:
    """Host-side fake for the non-root staging path (260818): production
    staging hands a tar owned by the container user to docker
    ``put_archive`` (app.security.container_copy) instead of llm-sandbox's
    ``copy_to_runtime`` (root chown).  This recorder parses the tar and
    records ``(payload_bytes, dest_path)`` per member; container
    destination paths stay container paths, nothing touches the host
    filesystem.
    """

    def __init__(self) -> None:
        self.calls: list[tuple[bytes, str]] = []

    def put_archive(self, dest_dir: str, data: bytes) -> None:
        import io as _io
        import tarfile as _tarfile

        with _tarfile.open(fileobj=_io.BytesIO(data)) as tar:
            for member in tar.getmembers():
                payload = (
                    tar.extractfile(member).read() if member.isfile() else b""
                )
                self.calls.append(
                    (payload, f"{dest_dir.rstrip('/')}/{member.name}")
                )


def _equip_nonroot(fake) -> None:
    """Give a fake session the container/identity surface the production
    copy path needs: a recording ``container`` proxy plus the cached
    ``(uid, gid)`` identity that ``prime_container_identity`` installs on
    REAL sessions at creation time (so the in-container ``id -u``/``id -g``
    lookup never runs in these suites)."""
    from app.security.container_copy import CONTAINER_IDENTITY_ATTR

    fake.container = _PutArchiveRecorder()
    setattr(fake, CONTAINER_IDENTITY_ATTR, (10000, 10001))


def _bomb_copy_to_runtime(source, dest_path):
    raise AssertionError(
        "production must stage via container.put_archive (non-root "
        "contract, 260818): copy_to_runtime execs chown as root"
    )


class SandboxRunnerLoaderTest(unittest.TestCase):
    # 镜像预装：装载器两脚本的任务期拷入与冒烟导入已删除（清单与导入
    # 语义改由 tests/test_platform_manifest.py 与预装目录核对覆盖），
    # 原有的 loader 文件清单 / 冒烟命令用例随之删除。

    def test_user_code_with_future_import_is_not_rewritten(self) -> None:
        user_code = 'from __future__ import annotations\nprint("ok")\n'
        compile(user_code, "<user>", "exec")

    def test_run_in_open_session_exposes_observability_phase_timings(self) -> None:
        class FakeOutput:
            exit_code = 0
            stdout = ""
            stderr = ""

        class FakeRunResult:
            exit_code = 0
            stdout = "done"
            stderr = ""

        class FakeSession:
            container_id = "container-test"

            def __init__(self) -> None:
                _equip_nonroot(self)

            def execute_command(self, command: str) -> FakeOutput:
                return FakeOutput()

            def copy_to_runtime(self, source: str, dest_path: str) -> None:
                _bomb_copy_to_runtime(source, dest_path)

            def install(self, libraries) -> None:
                return None

            def run(self, code: str, libraries, timeout: float) -> FakeRunResult:
                return FakeRunResult()

        with tempfile.TemporaryDirectory() as temp_dir:
            data_dir = Path(temp_dir)
            dataset_dir = data_dir / "ds1"
            dataset_dir.mkdir()
            (dataset_dir / "ds1.csv").write_text("x\n1\n", encoding="utf-8")
            (dataset_dir / "ds1.meta.json").write_text("{}", encoding="utf-8")

            config = replace(_test_config(), data_dir=data_dir)

            result = run_in_open_session(
                config,
                FakeSession(),
                "task-1",
                ["ds1"],
                "print('done')",
                None,
                5,
            )

        timings = result["timings"]
        self.assertIn("env_load_ms", timings)
        self.assertIn("code_exec_ms", timings)
        self.assertIn("artifact_collect_ms", timings)
        self.assertEqual(timings["env_load_ms"], timings["workspace_prepare_ms"])
        self.assertEqual(timings["code_exec_ms"], timings["script_run_ms"])
        self.assertGreaterEqual(timings["artifact_collect_ms"], 0)
        usage = result["resource_usage"]
        self.assertEqual(usage["resource_class"], "STANDARD")
        self.assertEqual(usage["exit_reason"], "SUCCEEDED")
        self.assertEqual(usage["queue_wait_millis"], 0)
        self.assertIn("attribution_complete", usage)


class PreinstalledPlatformNoTaskCopyTest(unittest.TestCase):
    """镜像预装后的任务期契约：装载器/包装器不再逐任务拷入，冒烟导入
    不再执行（每任务少 12 次 exec、8 次 put_archive 中的装载器部分：
    mkdir -p /sandbox + 2 次拷贝 + 1 次冒烟导入）。"""

    def _config(self, **overrides) -> SandboxConfig:
        base = SandboxConfig(
            data_dir=__import__("pathlib").Path("data/agent_datasets"),
            max_concurrency=1,
            execution_timeout_seconds=5.0,
            memory_limit="512m",
            memswap_limit="512m",
            docker_backend="docker",
            workdir="/sandbox",
            log_level="INFO",
            sandbox_image="alphafrog-sandbox-runtime:latest",
            skip_environment_setup=True,
            preinstalled_libraries=frozenset(),
            container_max_concurrency=1,
            workspace_root="/sandbox/runs",
            compat_input_path_enabled=True,
        )
        return replace(base, **overrides)

    def test_legacy_path_no_longer_copies_loader_or_smoke_imports(self) -> None:
        class _FakeOutput:
            exit_code = 0
            stdout = ""
            stderr = ""

        class _FakeRunResult:
            exit_code = 0
            stdout = "done"
            stderr = ""

        class RecordingSession:
            container_id = "container-preinstall"

            def __init__(self) -> None:
                self.commands: list[str] = []
                _equip_nonroot(self)

            def execute_command(self, command: str) -> _FakeOutput:
                self.commands.append(command)
                return _FakeOutput()

            def copy_to_runtime(self, source: str, dest_path: str) -> None:
                _bomb_copy_to_runtime(source, dest_path)

            def install(self, libraries) -> None:
                return None

            def run(self, code: str, libraries, timeout: float) -> _FakeRunResult:
                return _FakeRunResult()

        session = RecordingSession()
        with tempfile.TemporaryDirectory() as temp_dir:
            data_dir = Path(temp_dir)
            dataset_dir = data_dir / "ds1"
            dataset_dir.mkdir()
            (dataset_dir / "ds1.csv").write_text("x\n1\n", encoding="utf-8")
            (dataset_dir / "ds1.meta.json").write_text("{}", encoding="utf-8")
            config = replace(self._config(), data_dir=data_dir)
            result = run_in_open_session(
                config,
                session,
                "task-preinstall",
                ["ds1"],
                "print('done')",
                None,
                5,
            )

        joined_commands = "\n".join(session.commands)
        # 冒烟导入删除：不再有 af_dataset_loader 的容器内 import 探针。
        self.assertNotIn("from af_dataset_loader import", joined_commands)
        self.assertNotIn("sandbox_loader_ok", joined_commands)
        # 装载器拷贝删除：mkdir -p /sandbox（create_sandbox_module_dir）与
        # 两个装载器文件的 put_archive 都不再出现。
        self.assertNotIn("create_sandbox_module_dir", joined_commands)
        staged_destinations = [dest for _payload, dest in session.container.calls]
        for forbidden in ("af_dataset_loader.py", "dataset_manifest.py"):
            self.assertFalse(
                any(dest.endswith(forbidden) for dest in staged_destinations),
                f"装载器文件 {forbidden} 不应再逐任务拷入：{staged_destinations}",
            )
        self.assertEqual(result["exit_code"], 0)


class SandboxRunnerPostInstallReCollectionTest(unittest.TestCase):
    """Spec §8 L1019 + Kimi rework 2026-08-08: when a task actually installs
    non-preinstalled packages, the runtime environment MUST be re-collected
    after the install so the HTTP execution_environment field reflects the
    post-install state. Pool container reuse across tasks otherwise leaves
    residual installs polluting the next task's environment identity.
    """

    def _test_config(self, **overrides) -> SandboxConfig:
        base = SandboxConfig(
            data_dir=__import__("pathlib").Path("data/agent_datasets"),
            max_concurrency=1,
            execution_timeout_seconds=5.0,
            memory_limit="512m",
            memswap_limit="512m",
            docker_backend="docker",
            workdir="/sandbox",
            log_level="INFO",
            sandbox_image="alphafrog-sandbox-runtime:latest",
            skip_environment_setup=False,
            preinstalled_libraries=frozenset(),
            container_max_concurrency=1,
            workspace_root="/sandbox/runs",
            compat_input_path_enabled=True,
        )
        return replace(base, **overrides)

    def _fake_session(self) -> object:
        class _FakeOutput:
            exit_code = 0
            stdout = ""
            stderr = ""

        class _FakeRunResult:
            exit_code = 0
            stdout = "installed requests"
            stderr = ""

        class _FakeSession:
            container_id = "container-post-install"

            def __init__(self) -> None:
                self.install_calls: list[list[str]] = []
                self.run_calls: list[tuple[str, list | None, float]] = []
                _equip_nonroot(self)

            def execute_command(self, command: str) -> _FakeOutput:
                return _FakeOutput()

            def copy_to_runtime(self, source: str, dest_path: str) -> None:
                _bomb_copy_to_runtime(source, dest_path)

            def install(self, libraries) -> None:
                self.install_calls.append(list(libraries))

            def run(self, code: str, libraries, timeout: float) -> _FakeRunResult:
                self.run_calls.append((code, libraries, timeout))
                return _FakeRunResult()

        return _FakeSession()

    def test_post_install_environment_overrides_baked_when_install_happens(self) -> None:
        """install_libraries non-empty → result env uses post-install re-collection."""
        baked_env = ExecutionEnvironment(
            environment_id="sha256:baked_only_numpy",
            image_digest="sha256:img-baked",
            library_set_digest="sha256:libs-baked",
            package_apis=[],
            inventory_complete=True,
        )
        post_install_env = ExecutionEnvironment(
            environment_id="sha256:post_install_numpy_requests",
            image_digest="sha256:img-post",
            library_set_digest="sha256:libs-post",
            package_apis=[],
            inventory_complete=True,
        )

        config = self._test_config()
        session = self._fake_session()

        with tempfile.TemporaryDirectory() as temp_dir:
            data_dir = Path(temp_dir)
            dataset_dir = data_dir / "ds1"
            dataset_dir.mkdir()
            (dataset_dir / "ds1.csv").write_text("x\n1\n", encoding="utf-8")
            (dataset_dir / "ds1.meta.json").write_text("{}", encoding="utf-8")

            config = replace(config, data_dir=data_dir)

            with patch(
                "app.sandbox_runner.collect_runtime_environment",
                return_value=post_install_env,
            ) as collect_mock:
                result = run_in_open_session(
                    config,
                    session,
                    "task-post-install",
                    ["ds1"],
                    "import requests; print('ok')",
                    # libraries: requests is not preinstalled, so install_libraries
                    # becomes ["requests"] (non-empty) which triggers re-collection.
                    ["requests"],
                    5,
                    execution_environment=baked_env,
                )

        self.assertEqual(1, collect_mock.call_count)
        result_env = result["execution_environment"]
        self.assertIsNotNone(result_env)
        self.assertEqual(
            "sha256:post_install_numpy_requests",
            result_env["environment_id"],
        )
        self.assertNotEqual(result_env["environment_id"], baked_env.environment_id)
        # 环境事实来自镜像标签、不含任务期动态安装的包：动态安装过的任务
        # 必须如实报告清单不完整（上游替身给的是 True，这里要被改写成 False）。
        self.assertFalse(result_env["inventory_complete"])
        # post-install re-collect timing should be reported
        self.assertIn("post_install_recollect_ms", result["timings"])
        # 260808-finance-methodspec-v5 codex rework 2026-08-08 22:49: verify
        # the new install→collect→write→run sequence instead of "run then
        # re-collect after report() already executed".
        self.assertEqual([["requests"]], session.install_calls)
        # session.run() MUST be called WITHOUT install_libraries (we already
        # installed via session.install() before re-collecting).
        self.assertEqual(1, len(session.run_calls))
        run_call = session.run_calls[0]
        self.assertEqual(run_call[0], "import requests; print('ok')")
        self.assertIsNone(run_call[1])
        # install_ms timing must be reported.
        self.assertIn("install_ms", result["timings"])
        # codex (A) plan 2026-08-08 23:06: per-task baked-env writes were
        # removed. The single runtime-environment.json file is the
        # container-global one written once by initialize_runtime_environment
        # at container startup; the post-install phase overwrites it with
        # the post-install env. Only the post-install write happens inside
        # run_in_open_session, so we expect exactly ONE staged archive
        # targeting runtime-environment.json here (non-root put_archive
        # path, 260818).
        copy_destinations = [dest for _payload, dest in session.container.calls]
        runtime_env_destinations = [
            d for d in copy_destinations if d.endswith("runtime-environment.json")
        ]
        self.assertEqual(
            1, len(runtime_env_destinations),
            f"expected exactly 1 copy_to_runtime call writing "
            f"runtime-environment.json (post-install overwrite), got: "
            f"{copy_destinations}",
        )
        self.assertTrue(
            runtime_env_destinations[0].endswith("/sandbox/runtime-environment.json"),
            f"post-install write MUST target the container-global "
            f"<workdir>/runtime-environment.json path, got: "
            f"{runtime_env_destinations[0]}",
        )

    def test_baked_environment_kept_when_no_install_happens(self) -> None:
        """install_libraries empty (all preinstalled or skip_environment_setup=True)
        → result env uses caller-supplied baked env, no re-collection."""
        baked_env = ExecutionEnvironment(
            environment_id="sha256:baked_only",
            image_digest="sha256:img-baked",
            library_set_digest="sha256:libs-baked",
            package_apis=[],
            inventory_complete=True,
        )

        config = self._test_config(skip_environment_setup=True)
        session = self._fake_session()

        with tempfile.TemporaryDirectory() as temp_dir:
            data_dir = Path(temp_dir)
            dataset_dir = data_dir / "ds1"
            dataset_dir.mkdir()
            (dataset_dir / "ds1.csv").write_text("x\n1\n", encoding="utf-8")
            (dataset_dir / "ds1.meta.json").write_text("{}", encoding="utf-8")

            config = replace(config, data_dir=data_dir)

            with patch(
                "app.sandbox_runner.collect_runtime_environment",
            ) as collect_mock:
                result = run_in_open_session(
                    config,
                    session,
                    "task-no-install",
                    ["ds1"],
                    "print('ok')",
                    # Even though the caller asked for these, skip_environment_setup
                    # forces install_libraries=[] so no install path is triggered.
                    ["requests"],
                    5,
                    execution_environment=baked_env,
                )

        # Re-collection MUST NOT have been triggered.
        self.assertEqual(0, collect_mock.call_count)
        result_env = result["execution_environment"]
        self.assertEqual(
            "sha256:baked_only", result_env["environment_id"],
        )
        self.assertNotIn("post_install_recollect_ms", result["timings"])
        # 260808-finance-methodspec-v5 codex rework 2026-08-08 22:49: no-install
        # path MUST NOT call session.install(), and MUST call session.run()
        # with libraries=[] (an explicit no-op for llm-sandbox).
        self.assertEqual([], session.install_calls)
        self.assertEqual(1, len(session.run_calls))
        self.assertEqual([], session.run_calls[0][1])


class SandboxRunnerContainerWriteTest(unittest.TestCase):
    """260808-finance-methodspec-v5 codex rework 2026-08-08 22:49:
    write_runtime_environment_json on the service host's local filesystem is
    invisible to a Python subprocess inside the execution container. The
    sandbox runner MUST push the file into the container via
    session.copy_to_runtime and read it back via the container-creation
    AF_RUNTIME_ENVIRONMENT_FILE env var (D15 §4.2 removed the per-task
    sitecustomize.py override that previously broke pool reuse).
    """

    def _test_config(self, **overrides) -> SandboxConfig:
        base = SandboxConfig(
            data_dir=__import__("pathlib").Path("data/agent_datasets"),
            max_concurrency=1,
            execution_timeout_seconds=5.0,
            memory_limit="512m",
            memswap_limit="512m",
            docker_backend="docker",
            workdir="/sandbox",
            log_level="INFO",
            sandbox_image="alphafrog-sandbox-runtime:latest",
            skip_environment_setup=False,
            preinstalled_libraries=frozenset(),
            container_max_concurrency=1,
            workspace_root="/sandbox/runs",
            compat_input_path_enabled=True,
        )
        return replace(base, **overrides)

    def _fake_session(self) -> object:
        class _FakeOutput:
            exit_code = 0
            stdout = ""
            stderr = ""

        class _FakeRunResult:
            exit_code = 0
            stdout = ""
            stderr = ""

        class _FakeSession:
            container_id = "container-container-write"

            def __init__(self) -> None:
                self.copy_to_runtime_calls: list[tuple[str, str]] = []
                _equip_nonroot(self)

            def execute_command(self, command: str) -> _FakeOutput:
                return _FakeOutput()

            def copy_to_runtime(self, source: str, dest_path: str) -> None:
                _bomb_copy_to_runtime(source, dest_path)

            def install(self, libraries) -> None:
                return None

            def run(self, code: str, libraries, timeout: float) -> _FakeRunResult:
                return _FakeRunResult()

        return _FakeSession()

    def test_run_in_open_session_writes_runtime_environment_json_into_container_global_path(self) -> None:
        """Verify the container-global runtime-environment.json is
        copy_to_runtime'd into the container at <workdir>/runtime-environment.json.
        codex (A) plan 2026-08-08 23:06: the file path is the container-global
        <workdir>/runtime-environment.json set by open_task_container. D15
        §4.2 (Scenario B, 2026-08-10) additionally removed the per-task
        sitecustomize.py write altogether — AF_TASK_* now travels via the
        task-local wrapper-input.json taskEnvironment field. Without the
        global runtime-environment.json, report() inside the container could
        not read environmentId.
        """
        baked_env = ExecutionEnvironment(
            environment_id="sha256:baked_for_container_write",
            image_digest="sha256:img-baked",
            library_set_digest="sha256:libs-baked",
            package_apis=[],
            inventory_complete=True,
        )

        config = self._test_config()
        session = self._fake_session()
        # Capture the staged payload BEFORE the helper cleans up its
        # tempfile: the non-root path (260818) hands the serialized JSON to
        # put_archive inside a tar, so the recorder's payload bytes ARE the
        # tempfile contents — no service-host file handle needed.
        captured_runtime_env_payloads: list[dict] = []
        captured_sitecustomize_text: list[str] = []
        original_put = session.container.put_archive

        def capture_put(dest_dir: str, data: bytes) -> None:
            before = len(session.container.calls)
            original_put(dest_dir, data)
            for payload, dest in session.container.calls[before:]:
                if dest.endswith("runtime-environment.json"):
                    captured_runtime_env_payloads.append(
                        json.loads(payload.decode("utf-8"))
                    )
                elif dest.endswith("sitecustomize.py"):
                    captured_sitecustomize_text.append(payload.decode("utf-8"))

        session.container.put_archive = capture_put  # type: ignore[method-assign]

        with tempfile.TemporaryDirectory() as temp_dir:
            data_dir = Path(temp_dir)
            dataset_dir = data_dir / "ds1"
            dataset_dir.mkdir()
            (dataset_dir / "ds1.csv").write_text("x\n1\n", encoding="utf-8")
            (dataset_dir / "ds1.meta.json").write_text("{}", encoding="utf-8")

            config = replace(config, data_dir=data_dir)

            run_in_open_session(
                config,
                session,
                "task-container-write",
                ["ds1"],
                "print('ok')",
                [],
                5,
                execution_environment=baked_env,
            )

        # _prepare_task_workspace must not stage any per-task
        # runtime-environment.json; the container-global file is written
        # once at container initialization. Per-task writes were removed
        # by the (A) plan.
        runtime_env_writes = [
            (payload, dest) for payload, dest in session.container.calls
            if dest.endswith("runtime-environment.json")
        ]
        # run_in_open_session reuses the container-level environment file written
        # during initialization; it must not rewrite that global file per task.
        self.assertEqual([], runtime_env_writes)
        self.assertEqual([], captured_runtime_env_payloads)

        # D15 §4.2 (Scenario B): the per-task write of /sandbox/sitecustomize.py
        # is GONE — AF_TASK_* now travels inside the task-local wrapper-input.json
        # (staged at {task_workspace}/wrapper-input.json) and the wrapper injects
        # it via Popen(env=...). Asserting ZERO sitecustomize writes here pins
        # the new contract: no global bootstrap file is written per task.
        self.assertEqual(
            [], captured_sitecustomize_text,
            "D15 §4.2: _prepare_task_workspace must NOT write the global "
            "sitecustomize.py per task; AF_TASK_* travels via the task-local "
            "wrapper-input.json taskEnvironment field instead.",
        )


class ValidateDynamicInstallSafetyTest(unittest.TestCase):
    """260808-finance-methodspec-v5 codex (A) plan 2026-08-08 23:06 +
    codex 2026-08-08 23:16 (bc11e841 item 2), updated by D15 §4.2 (2026-08-10):

    The v5 safety invariant is ``container_max_concurrency == 1`` for every
    SandboxConfig. D15 §4.2 removed the historical driver — the per-task
    write of AF_TASK_* into the SHARED global ``/sandbox/sitecustomize.py``
    (those vars now travel via the task-local wrapper-input.json) — so the
    sitecustomize race is no longer a concurrency blocker. The cmc==1 rule
    STILL holds, now driven solely by the dynamic-install venv mutation
    race (the baked environment identity is captured once and never
    refreshed, so concurrent tasks would see stale environmentId while the
    venv had already been mutated by session.install()).

    Lifting cmc>1 is gated by S3B-04 and out of scope for D15. Tests here
    still pin cmc==1 fail-fast for all configurations.
    """

    def _test_config(self, **overrides) -> SandboxConfig:
        base = SandboxConfig(
            data_dir=__import__("pathlib").Path("data/agent_datasets"),
            max_concurrency=1,
            execution_timeout_seconds=5.0,
            memory_limit="512m",
            memswap_limit="512m",
            docker_backend="docker",
            workdir="/sandbox",
            log_level="INFO",
            sandbox_image="alphafrog-sandbox-runtime:latest",
            skip_environment_setup=False,
            preinstalled_libraries=frozenset(),
            container_max_concurrency=1,
            workspace_root="/sandbox/runs",
            compat_input_path_enabled=True,
        )
        return replace(base, **overrides)

    def test_validate_dynamic_install_safety_rejects_concurrency_gt_1_dynamic(self) -> None:
        """skip_environment_setup=False + cmc>=2 must raise."""
        for bad_concurrency in (2, 3, 4, 8):
            config = self._test_config(container_max_concurrency=bad_concurrency)
            with self.assertRaises(
                ConfigurationError,
                msg=f"cmc={bad_concurrency} with dynamic install must raise",
            ) as cm:
                validate_dynamic_install_safety(config)
            self.assertIn(
                "CONTAINER_MAX_CONCURRENCY_REQUIRES_ONE", str(cm.exception),
            )
            self.assertIn(str(bad_concurrency), str(cm.exception))

    def test_validate_dynamic_install_safety_rejects_concurrency_gt_1_preinstalled(self) -> None:
        """codex 2026-08-08 23:16 (bc11e841 item 2): sitecustomize.py races
        even for preinstalled-only configs. cmc>=2 must raise even when
        skip_environment_setup=True."""
        for bad_concurrency in (2, 3, 4, 8, 16):
            config = self._test_config(
                skip_environment_setup=True,
                container_max_concurrency=bad_concurrency,
            )
            with self.assertRaises(
                ConfigurationError,
                msg=f"cmc={bad_concurrency} with skip_environment_setup=True "
                    f"must STILL raise (sitecustomize.py race)",
            ) as cm:
                validate_dynamic_install_safety(config)
            self.assertIn(
                "CONTAINER_MAX_CONCURRENCY_REQUIRES_ONE", str(cm.exception),
            )
            self.assertIn(str(bad_concurrency), str(cm.exception))

    def test_validate_dynamic_install_safety_allows_concurrency_eq_1_dynamic(self) -> None:
        """skip_environment_setup=False + cmc=1 must pass."""
        config = self._test_config(container_max_concurrency=1)
        # MUST NOT raise.
        validate_dynamic_install_safety(config)

    def test_validate_dynamic_install_safety_allows_concurrency_eq_1_preinstalled(self) -> None:
        """skip_environment_setup=True + cmc=1 must pass."""
        config = self._test_config(
            skip_environment_setup=True, container_max_concurrency=1,
        )
        # MUST NOT raise.
        validate_dynamic_install_safety(config)


class PostInstallFailClosedTest(unittest.TestCase):
    """260808-finance-methodspec-v5 codex (A) plan 2026-08-08 23:06:

    install/collect/copy 任一失败 MUST raise before session.run; the
    container is marked recycled so the pool scheduler retires the worker
    and the next task gets a fresh baked container. session.run() MUST
    NOT be called when any post-install step fails.
    """

    def _test_config(self, **overrides) -> SandboxConfig:
        base = SandboxConfig(
            data_dir=__import__("pathlib").Path("data/agent_datasets"),
            max_concurrency=1,
            execution_timeout_seconds=5.0,
            memory_limit="512m",
            memswap_limit="512m",
            docker_backend="docker",
            workdir="/sandbox",
            log_level="INFO",
            sandbox_image="alphafrog-sandbox-runtime:latest",
            skip_environment_setup=False,
            preinstalled_libraries=frozenset(),
            container_max_concurrency=1,
            workspace_root="/sandbox/runs",
            compat_input_path_enabled=True,
        )
        return replace(base, **overrides)

    def _build_session(self, *, install_exc=None, copy_exc=None, copy_runtime_env_only: bool = False):
        """Build a fake session whose install / staging may raise.

        copy_exc now fails the NON-ROOT staging path (container.put_archive,
        260818 — copy_to_runtime is gone). copy_runtime_env_only: when True,
        staging only raises for dest ending in runtime-environment.json, so
        dataset staging succeeds and the post-install env write is the
        failing step.
        """

        class _FakeRunResult:
            exit_code = 0
            stdout = "should-not-run"
            stderr = ""

        class _FakeOutput:
            exit_code = 0
            stdout = ""
            stderr = ""

        class _FakeSession:
            container_id = "container-fail-closed"

            def __init__(self) -> None:
                self.install_calls: list[list[str]] = []
                self.run_calls: list[tuple[str, list | None, float]] = []
                _equip_nonroot(self)
                if copy_exc is not None:
                    original_put = self.container.put_archive

                    def maybe_failing_put(dest_dir: str, data: bytes) -> None:
                        original_put(dest_dir, data)
                        dest = self.container.calls[-1][1]
                        if copy_runtime_env_only and not dest.endswith(
                            "runtime-environment.json"
                        ):
                            return
                        raise copy_exc

                    self.container.put_archive = maybe_failing_put  # type: ignore[method-assign]

            def execute_command(self, command: str) -> _FakeOutput:
                return _FakeOutput()

            def copy_to_runtime(self, source: str, dest_path: str) -> None:
                _bomb_copy_to_runtime(source, dest_path)

            def install(self, libraries) -> None:
                self.install_calls.append(list(libraries))
                if install_exc is not None:
                    raise install_exc

            def run(self, code: str, libraries, timeout: float) -> _FakeRunResult:
                self.run_calls.append((code, libraries, timeout))
                return _FakeRunResult()

        return _FakeSession()

    def _baked_env(self) -> ExecutionEnvironment:
        return ExecutionEnvironment(
            environment_id="sha256:baked",
            image_digest="sha256:img-baked",
            library_set_digest="sha256:libs-baked",
            package_apis=[],
            inventory_complete=True,
        )

    def test_post_install_install_raises_blocks_run_and_recycles_container(self) -> None:
        """session.install() raises → session.run() MUST NOT be called +
        exception propagates with execution_environment falling back to baked."""
        session = self._build_session(
            install_exc=RuntimeError("pip index unreachable"),
        )
        config = self._test_config()
        baked_env = self._baked_env()

        with tempfile.TemporaryDirectory() as temp_dir:
            data_dir = Path(temp_dir)
            dataset_dir = data_dir / "ds1"
            dataset_dir.mkdir()
            (dataset_dir / "ds1.csv").write_text("x\n1\n", encoding="utf-8")
            (dataset_dir / "ds1.meta.json").write_text("{}", encoding="utf-8")
            config = replace(config, data_dir=data_dir)

            with self.assertRaises(RuntimeError) as cm:
                run_in_open_session(
                    config,
                    session,
                    "task-install-raises",
                    ["ds1"],
                    "print('should not run')",
                    ["requests"],  # not preinstalled → triggers install path
                    5,
                    execution_environment=baked_env,
                )
            self.assertIn("pip index unreachable", str(cm.exception))

        # session.run() MUST NOT have been called.
        self.assertEqual(
            0, len(session.run_calls),
            f"session.run() MUST NOT be called when session.install() "
            f"raises; got run_calls={session.run_calls}",
        )
        # session.install() WAS called and raised.
        self.assertEqual([["requests"]], session.install_calls)
        # The exception carries the baked execution_environment fallback
        # so downstream observers see a stable envId even on failure.
        self.assertIsNotNone(getattr(cm.exception, "execution_environment", None))
        self.assertEqual(
            "sha256:baked",
            cm.exception.execution_environment["environment_id"],
        )

    def _post_install_env(self) -> ExecutionEnvironment:
        return ExecutionEnvironment(
            environment_id="sha256:post-install",
            image_digest="sha256:img-baked",
            library_set_digest="sha256:libs-post-install",
            package_apis=[],
            inventory_complete=True,
        )

    def _frozen_limits(self) -> dict:
        return {
            "recordChannelMaxRecords": 10,
            "recordChannelMaxBytes": 4096,
            "stdoutMaxBytes": 4096,
            "stderrMaxBytes": 4096,
            "sourceRevision": "test-rev",
        }

    def _run_wrapper_failure_case(self, wrapper_exc):
        """install+recollect+push succeed, then the bounded wrapper fails.

        codex 88ff8a41/d48a2275 (#97 owner merge additive): the propagated
        exception MUST carry the POST-INSTALL execution_environment (the
        actual container state), not the caller-supplied baked env.
        Returns the caught exception.
        """
        session = self._build_session()
        config = self._test_config()
        baked_env = self._baked_env()

        with tempfile.TemporaryDirectory() as temp_dir:
            data_dir = Path(temp_dir)
            dataset_dir = data_dir / "ds1"
            dataset_dir.mkdir()
            (dataset_dir / "ds1.csv").write_text("x\n1\n", encoding="utf-8")
            (dataset_dir / "ds1.meta.json").write_text("{}", encoding="utf-8")
            config = replace(config, data_dir=data_dir)

            with patch(
                "app.sandbox_runner.collect_runtime_environment",
                return_value=self._post_install_env(),
            ), patch(
                "app.sandbox_runner._run_bounded_wrapper_path",
                side_effect=wrapper_exc,
            ):
                with self.assertRaises(Exception) as cm:
                    run_in_open_session(
                        config,
                        session,
                        "task-wrapper-post-install-env",
                        ["ds1"],
                        "print('x')",
                        ["requests"],  # not preinstalled -> install path
                        5,
                        effective_output_limits=self._frozen_limits(),
                        execution_environment=baked_env,
                    )
        return cm.exception

    def test_wrapper_raise_after_successful_recollect_prefers_post_install_env(self) -> None:
        exc = self._run_wrapper_failure_case(RuntimeError("wrapper boom"))
        self.assertIn("wrapper boom", str(exc))
        self.assertIsNotNone(getattr(exc, "execution_environment", None))
        self.assertEqual(
            "sha256:post-install",
            exc.execution_environment["environment_id"],
        )

    def test_wrapper_timeout_after_successful_recollect_prefers_post_install_env(self) -> None:
        # llm_sandbox is stubbed in this module: SandboxTimeoutError = TimeoutError.
        exc = self._run_wrapper_failure_case(TimeoutError("wrapper timeout"))
        self.assertIsNotNone(getattr(exc, "execution_environment", None))
        self.assertEqual(
            "sha256:post-install",
            exc.execution_environment["environment_id"],
        )

    def test_post_install_collect_raises_blocks_run_and_recycles_container(self) -> None:
        """collect_runtime_environment raises → session.run() MUST NOT be called."""
        session = self._build_session()
        config = self._test_config()
        baked_env = self._baked_env()

        with tempfile.TemporaryDirectory() as temp_dir:
            data_dir = Path(temp_dir)
            dataset_dir = data_dir / "ds1"
            dataset_dir.mkdir()
            (dataset_dir / "ds1.csv").write_text("x\n1\n", encoding="utf-8")
            (dataset_dir / "ds1.meta.json").write_text("{}", encoding="utf-8")
            config = replace(config, data_dir=data_dir)

            with patch(
                "app.sandbox_runner.collect_runtime_environment",
                side_effect=RuntimeError("pip list crash"),
            ):
                with self.assertRaises(RuntimeError) as cm:
                    run_in_open_session(
                        config,
                        session,
                        "task-collect-raises",
                        ["ds1"],
                        "print('should not run')",
                        ["requests"],
                        5,
                        execution_environment=baked_env,
                    )
                self.assertIn("pip list crash", str(cm.exception))

        # session.install() succeeded but collect failed → run still not called.
        self.assertEqual([["requests"]], session.install_calls)
        self.assertEqual(
            0, len(session.run_calls),
            f"session.run() MUST NOT be called when post-install collect "
            f"raises; got run_calls={session.run_calls}",
        )
        # Baked env fallback on the exception.
        self.assertIsNotNone(getattr(cm.exception, "execution_environment", None))
        self.assertEqual(
            "sha256:baked",
            cm.exception.execution_environment["environment_id"],
        )

    def test_post_install_copy_raises_blocks_run_and_recycles_container(self) -> None:
        """write_runtime_environment_to_container raises → session.run() MUST
        NOT be called."""
        session = self._build_session(
            copy_exc=RuntimeError("container copy unreachable"),
            copy_runtime_env_only=True,
        )
        config = self._test_config()
        baked_env = self._baked_env()

        post_install_env = ExecutionEnvironment(
            environment_id="sha256:post_install",
            image_digest="sha256:img-post",
            library_set_digest="sha256:libs-post",
            package_apis=[],
            inventory_complete=True,
        )

        with tempfile.TemporaryDirectory() as temp_dir:
            data_dir = Path(temp_dir)
            dataset_dir = data_dir / "ds1"
            dataset_dir.mkdir()
            (dataset_dir / "ds1.csv").write_text("x\n1\n", encoding="utf-8")
            (dataset_dir / "ds1.meta.json").write_text("{}", encoding="utf-8")
            config = replace(config, data_dir=data_dir)

            with patch(
                "app.sandbox_runner.collect_runtime_environment",
                return_value=post_install_env,
            ):
                with self.assertRaises(RuntimeError) as cm:
                    run_in_open_session(
                        config,
                        session,
                        "task-copy-raises",
                        ["ds1"],
                        "print('should not run')",
                        ["requests"],
                        5,
                        execution_environment=baked_env,
                    )
                self.assertIn("container copy unreachable", str(cm.exception))

        # session.install() and collect succeeded but staging raised.
        self.assertEqual([["requests"]], session.install_calls)
        # put_archive WAS called (the failed one was the post-install
        # write) so at least one staging attempt is recorded.
        self.assertGreaterEqual(len(session.container.calls), 1)
        # session.run() MUST NOT be called.
        self.assertEqual(
            0, len(session.run_calls),
            f"session.run() MUST NOT be called when post-install copy "
            f"raises; got run_calls={session.run_calls}",
        )
        # Baked env fallback on the exception.
        self.assertIsNotNone(getattr(cm.exception, "execution_environment", None))
        self.assertEqual(
            "sha256:baked",
            cm.exception.execution_environment["environment_id"],
        )

    def test_post_install_env_reflects_successful_install(self) -> None:
        """codex 2026-08-08 23:16 (bc11e841 item 1): a successful dynamic
        install MUST still run the user code and record the post-install
        environmentId on the result — the recorded envId has to agree with
        the container's actual (mutated) venv state. 预热池删除后没有
        「回收标志」可言，但这条安装后重采集的契约不变。
        """
        session = self._build_session()
        config = self._test_config()
        baked_env = self._baked_env()

        post_install_env = ExecutionEnvironment(
            environment_id="sha256:post_install",
            image_digest="sha256:img-post",
            library_set_digest="sha256:libs-post",
            package_apis=[],
            inventory_complete=True,
        )

        with tempfile.TemporaryDirectory() as temp_dir:
            data_dir = Path(temp_dir)
            dataset_dir = data_dir / "ds1"
            dataset_dir.mkdir()
            (dataset_dir / "ds1.csv").write_text("x\n1\n", encoding="utf-8")
            (dataset_dir / "ds1.meta.json").write_text("{}", encoding="utf-8")
            config = replace(config, data_dir=data_dir)

            with patch(
                "app.sandbox_runner.collect_runtime_environment",
                return_value=post_install_env,
            ):
                result = run_in_open_session(
                    config,
                    session,
                    "task-pollution-recycle",
                    ["ds1"],
                    "import requests; print('ok')",
                    ["requests"],
                    5,
                    execution_environment=baked_env,
                )

        # session.install + collect + copy + run all succeeded.
        self.assertEqual([["requests"]], session.install_calls)
        self.assertEqual(1, len(session.run_calls))
        # post_install env drives the HTTP execution_environment field.
        result_env = result["execution_environment"]
        self.assertIsNotNone(result_env)
        self.assertEqual("sha256:post_install", result_env["environment_id"])

    def test_no_install_path_does_not_recollect(self) -> None:
        """skip_environment_setup=True OR empty install_libraries MUST NOT
        re-collect the runtime environment — the no-install path leaves the
        venv pristine, so the baked env identity stays honest."""
        session = self._build_session()
        config = self._test_config(skip_environment_setup=True)
        baked_env = self._baked_env()

        with tempfile.TemporaryDirectory() as temp_dir:
            data_dir = Path(temp_dir)
            dataset_dir = data_dir / "ds1"
            dataset_dir.mkdir()
            (dataset_dir / "ds1.csv").write_text("x\n1\n", encoding="utf-8")
            (dataset_dir / "ds1.meta.json").write_text("{}", encoding="utf-8")
            config = replace(config, data_dir=data_dir)

            with patch(
                "app.sandbox_runner.collect_runtime_environment",
            ) as collect_mock:
                result = run_in_open_session(
                    config,
                    session,
                    "task-no-recycle",
                    ["ds1"],
                    "print('ok')",
                    [],  # empty install list
                    5,
                    execution_environment=baked_env,
                )

        self.assertEqual([], session.install_calls)
        self.assertEqual(1, len(session.run_calls))
        self.assertEqual(0, result["exit_code"])
        # Re-collection MUST NOT have been triggered.
        self.assertEqual(0, collect_mock.call_count)


class WriteRuntimeEnvironmentToContainerTest(unittest.TestCase):
    """260808-finance-methodspec-v5 codex rework 2026-08-08 22:49,
    updated 260818: write_runtime_environment_to_container delegates
    persistence to the NON-ROOT staging path (container.put_archive via
    app.security.container_copy). The tempfile is local-only and MUST be cleaned
    up after the staging attempt, even on failure (no leaked
    service-host files).
    """

    def test_stages_serialized_env_via_put_archive(self) -> None:
        from app.runtime_environment import (
            ExecutionEnvironment,
            SandboxPackageApi,
            write_runtime_environment_to_container,
        )

        env = ExecutionEnvironment(
            environment_id="sha256:abc",
            image_digest="sha256:img",
            library_set_digest="sha256:libs",
            package_apis=[
                SandboxPackageApi(name="numpy", version="1.0", api_version="1.0"),
            ],
            inventory_complete=True,
        )

        class _FakeSession:
            def __init__(self) -> None:
                _equip_nonroot(self)

            def execute_command(self, command: str):
                return types.SimpleNamespace(exit_code=0, stdout="", stderr="")

        session = _FakeSession()
        returned = write_runtime_environment_to_container(
            session, env, "/sandbox/runs/t1/runtime-environment.json",
        )
        self.assertEqual("/sandbox/runs/t1/runtime-environment.json", returned)
        # Exactly one staged archive, targeting the requested dest; the
        # recorded payload IS the tempfile content (captured before the
        # helper cleans up), so no service-host handle is needed.
        self.assertEqual(1, len(session.container.calls))
        payload_bytes, dest_path = session.container.calls[0]
        self.assertEqual("/sandbox/runs/t1/runtime-environment.json", dest_path)
        # Payload was a valid JSON document matching the env.
        payload = json.loads(payload_bytes.decode("utf-8"))
        self.assertEqual("sha256:abc", payload["environment_id"])
        self.assertEqual("sha256:img", payload["image_digest"])
        self.assertEqual(1, len(payload["package_apis"]))

    def test_cleans_up_tempfile_even_when_staging_raises(self) -> None:
        from app.runtime_environment import (
            ExecutionEnvironment,
            write_runtime_environment_to_container,
        )

        env = ExecutionEnvironment(
            environment_id="sha256:boom",
            image_digest="",
            library_set_digest="sha256:libs",
            package_apis=[],
            inventory_complete=False,
        )

        class _BoomSession:
            def __init__(self) -> None:
                _equip_nonroot(self)
                self.container.put_archive = lambda dest_dir, data: (
                    _raise(RuntimeError("container unreachable"))
                )

            def execute_command(self, command: str):
                return types.SimpleNamespace(exit_code=0, stdout="", stderr="")

        def _raise(exc):
            raise exc

        # Spy on the tempfile creation so the test can prove the file is
        # GONE after the failing staging attempt (the staging path only
        # exposes tar bytes, never the tempfile path).
        captured_src: list[str] = []
        real_ntf = tempfile.NamedTemporaryFile

        def spying_ntf(*args, **kwargs):
            handle = real_ntf(*args, **kwargs)
            captured_src.append(handle.name)
            return handle

        with patch(
            "app.runtime_environment.tempfile.NamedTemporaryFile",
            side_effect=spying_ntf,
        ):
            with self.assertRaises(RuntimeError):
                write_runtime_environment_to_container(
                    _BoomSession(), env, "/sandbox/runtime-environment.json",
                )
        self.assertEqual(1, len(captured_src))
        self.assertFalse(
            os.path.exists(captured_src[0]),
            "tempfile MUST be cleaned up even when put_archive raises",
        )


class RunInSandboxInitFailClosedTest(unittest.TestCase):
    """codex 2026-08-08 23:28 (msg 0d67cf11) init fail-closed lifecycle:
    ``initialize_runtime_environment`` MUST run inside the same
    ``try/finally container.close(...)`` as ``run_in_open_session``. If the
    helper raises (collect or container write), the freshly-created
    container MUST be closed exactly once so we don't leak
    containers into the pool.
    """

    def _config(self) -> SandboxConfig:
        return _test_config()

    def test_initialize_failure_closes_session_exactly_once(self) -> None:
        from app import sandbox_runner
        from app.security import TaskContainer

        class _TrackingSession:
            def __init__(self) -> None:
                self.close_count = 0

            def close(self) -> None:
                self.close_count += 1

            def copy_to_runtime(self, source: str, dest_path: str) -> None:
                raise RuntimeError("container copy unreachable")

        tracking_session = _TrackingSession()
        # 假容器对象：close 走真实 TaskContainer.close 的语义（内部会关掉
        # 会话），只在外面包一层 spy 记录主干传入的 task_result。
        real_container = TaskContainer(self._config(), task_id="task-init-leak")
        real_container.session = tracking_session
        real_container.container_id = "container-init-leak"
        fake_container = types.SimpleNamespace(
            session=tracking_session,
            container_id="container-init-leak",
            close=Mock(side_effect=real_container.close),
        )

        with patch.object(sandbox_runner, "open_task_container", return_value=fake_container):
            with self.assertRaises(RuntimeError):
                sandbox_runner.run_in_sandbox(
                    self._config(),
                    "task-init-leak",
                    ["ds1"],
                    "print('ok')",
                    None,
                    5.0,
                )
        fake_container.close.assert_called_once_with(task_result=None)
        self.assertEqual(
            1, tracking_session.close_count,
            "run_in_sandbox init failure MUST close the just-created "
            "session/container exactly once; otherwise we leak containers.",
        )

    def test_initialize_failure_does_not_call_run_in_open_session(self) -> None:
        from app import sandbox_runner

        class _TrackingSession:
            def close(self) -> None:
                pass

            def copy_to_runtime(self, source: str, dest_path: str) -> None:
                raise RuntimeError("container copy unreachable")

        fake_container = types.SimpleNamespace(
            session=_TrackingSession(),
            container_id="container-init-leak",
            close=Mock(return_value=False),
        )
        run_calls = []

        def fake_run_in_open_session(*args, **kwargs):
            run_calls.append((args, kwargs))
            return {}

        with patch.object(sandbox_runner, "open_task_container", return_value=fake_container), \
            patch.object(sandbox_runner, "run_in_open_session", side_effect=fake_run_in_open_session):
            with self.assertRaises(RuntimeError):
                sandbox_runner.run_in_sandbox(
                    self._config(),
                    "task-init-leak",
                    ["ds1"],
                    "print('ok')",
                    None,
                    5.0,
                )
        fake_container.close.assert_called_once_with(task_result=None)
        self.assertEqual(
            [], run_calls,
            "run_in_open_session MUST NOT be invoked when initialize raises; "
            "otherwise the worker's user code runs against a stale or "
            "half-initialized environment.",
        )


if __name__ == "__main__":
    unittest.main()
