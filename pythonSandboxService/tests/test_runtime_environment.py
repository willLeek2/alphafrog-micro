from __future__ import annotations

import hashlib
import json
import os
import tempfile
import types
import unittest
from pathlib import Path
from unittest.mock import patch


# 260808-finance-methodspec-v5 work package D: tests for the single-source
# runtime environment generator. The contract requires the same
# ExecutionEnvironment instance to drive both the workdir file and the HTTP
# execution_environment field; these tests pin the canonical encoding rules
# and the inventory_complete semantics.
#
# 镜像预装：library_set_digest / package_apis /
# inventory_complete 不再来自容器内的 pip list 与 import 探针（两者已删除），
# 改自启动期核对并缓存的镜像标签（app/runtime_image_verify）。这里的用例
# 钉住：缓存驱动、容器实际镜像与启动期核对镜像的一致性核对、以及不一致时
# 按现有失败路径降级（环境事实未知）。


class _FakeContainer:
    def __init__(self, image: str) -> None:
        self._attrs = {"Image": image}

    def reload(self) -> None:
        return None

    @property
    def attrs(self) -> dict:
        return self._attrs


class _FakeDockerClient:
    def __init__(self, container: _FakeContainer | None) -> None:
        # Docker SDK exposes client.containers.get(container_id); mirror the
        # two-step attribute chain with SimpleNamespace so the mock has the
        # same surface as the real client.
        self.containers = types.SimpleNamespace(get=lambda cid: container)
        self._container = container

    def close(self) -> None:
        return None


def _docker_module(monkeypatch_client) -> types.SimpleNamespace:
    return types.SimpleNamespace(from_env=lambda: monkeypatch_client)


class _PlatformFactsFixture(unittest.TestCase):
    """给用例装配/清理进程级的启动期平台事实缓存。"""

    def setUp(self) -> None:
        from app import runtime_image_verify

        self._runtime_image_verify = runtime_image_verify
        runtime_image_verify._cache_runtime_image_platform_facts(None)

    def tearDown(self) -> None:
        self._runtime_image_verify._cache_runtime_image_platform_facts(None)

    def seed_facts(
        self,
        image_id: str = "a" * 64,
        package_apis: list[dict] | None = None,
        library_set_digest: str = "sha256:" + "1" * 64,
    ):
        from app import runtime_image_verify

        facts = runtime_image_verify.RuntimeImagePlatformFacts(
            image_id=image_id,
            platform_scripts_digest="sha256:" + "p" * 64,
            library_set_digest=library_set_digest,
            package_apis=tuple(
                package_apis
                if package_apis is not None
                else [
                    {
                        "name": "alphafrog_finance",
                        "version": "1.0.0",
                        "apiVersion": "1.0",
                    }
                ]
            ),
        )
        runtime_image_verify._cache_runtime_image_platform_facts(facts)
        return facts


class RuntimeEnvironmentTest(_PlatformFactsFixture):
    def test_canonical_encoding_is_stable_across_key_order(self) -> None:
        from app.runtime_environment import _canonical_bytes, _sha256_hex_digest

        a = _canonical_bytes({"b": 1, "a": 2, "nested": {"y": 2, "x": 1}})
        b = _canonical_bytes({"a": 2, "nested": {"x": 1, "y": 2}, "b": 1})
        self.assertEqual(a, b)
        self.assertEqual(_sha256_hex_digest(a), _sha256_hex_digest(b))

    def test_inspect_container_image_digest_returns_sha256_form(self) -> None:
        from app.runtime_environment import _inspect_container_image_digest

        fake_client = _FakeDockerClient(
            _FakeContainer("sha256:abc123")
        )
        with patch.dict(
            "sys.modules",
            {"docker": types.SimpleNamespace(
                from_env=lambda: fake_client,
            )},
        ):
            result = _inspect_container_image_digest("container-xyz")

        self.assertEqual("sha256:abc123", result)

    def test_inspect_container_image_digest_returns_empty_on_unknown_container(self) -> None:
        from app.runtime_environment import _inspect_container_image_digest

        self.assertEqual("", _inspect_container_image_digest(""))
        self.assertEqual("", _inspect_container_image_digest("unknown"))

    def test_inspect_container_image_digest_returns_empty_on_sdk_failure(self) -> None:
        from app.runtime_environment import _inspect_container_image_digest

        class _BoomClient:
            @property
            def containers(self):
                class _BoomContainers:
                    def get(self, cid):
                        raise RuntimeError("docker daemon unreachable")

                return _BoomContainers()

            def close(self) -> None:
                return None

        boom = _BoomClient()
        with patch.dict(
            "sys.modules",
            {"docker": types.SimpleNamespace(from_env=lambda: boom)},
        ):
            result = _inspect_container_image_digest("container-xyz")

        self.assertEqual("", result)

    def test_inspect_container_image_digest_rejects_non_sha256_image(self) -> None:
        from app.runtime_environment import _inspect_container_image_digest

        fake_client = _FakeDockerClient(_FakeContainer("docker.io/library/python:3.12"))
        with patch.dict(
            "sys.modules",
            {"docker": types.SimpleNamespace(from_env=lambda: fake_client)},
        ):
            result = _inspect_container_image_digest("container-xyz")

        self.assertEqual("", result)

    def test_collect_takes_library_and_package_facts_from_cached_labels(self) -> None:
        """library_set_digest / package_apis 直接取启动期缓存的镜像标签。"""
        from app.runtime_environment import collect_runtime_environment

        facts = self.seed_facts(
            image_id="b" * 64,
            library_set_digest="sha256:" + "2" * 64,
            package_apis=[
                {
                    "name": "alphafrog_finance",
                    "version": "1.0.0",
                    "apiVersion": "1.0",
                }
            ],
        )
        fake_client = _FakeDockerClient(_FakeContainer("sha256:" + "b" * 64))
        # 会话不再参与环境采集：给一个会在任何容器交互时炸掉的哨兵。
        class _NoInteraction:
            def __getattr__(self, name):
                raise AssertionError(
                    "环境采集不得与容器会话交互（被访问：%s）" % name
                )

        with patch.dict(
            "sys.modules",
            {"docker": _docker_module(fake_client)},
        ):
            env = collect_runtime_environment(
                container_id="c-1", session=_NoInteraction()
            )

        self.assertEqual(facts.library_set_digest, env.library_set_digest)
        self.assertEqual(1, len(env.package_apis))
        finance = env.package_apis[0]
        self.assertEqual("alphafrog_finance", finance.name)
        self.assertEqual("1.0.0", finance.version)
        self.assertEqual("1.0", finance.api_version)
        self.assertTrue(env.inventory_complete)
        self.assertEqual("sha256:" + "b" * 64, env.image_digest)

    def test_collect_is_deterministic_for_same_inputs(self) -> None:
        from app.runtime_environment import collect_runtime_environment

        self.seed_facts(image_id="c" * 64)
        fake_client = _FakeDockerClient(_FakeContainer("sha256:" + "c" * 64))
        with patch.dict(
            "sys.modules",
            {"docker": _docker_module(fake_client)},
        ):
            env_a = collect_runtime_environment(container_id="c-1", session=None)
            env_b = collect_runtime_environment(container_id="c-1", session=None)

        self.assertEqual(env_a.environment_id, env_b.environment_id)
        self.assertEqual(env_a.image_digest, env_b.image_digest)
        self.assertEqual(env_a.library_set_digest, env_b.library_set_digest)
        self.assertEqual(env_a.package_apis, env_b.package_apis)
        self.assertTrue(env_a.inventory_complete)

    def test_container_image_mismatch_degrades_to_unknown_facts(self) -> None:
        """容器实际镜像与启动期核对过的配置镜像不一致 → 按现有失败路径处理：
        环境事实未知（空摘要 / 空 package_apis / inventory_complete=False），
        image_digest 仍如实携带容器实际值。"""
        from app.runtime_environment import collect_runtime_environment

        self.seed_facts(image_id="a" * 64)
        fake_client = _FakeDockerClient(_FakeContainer("sha256:" + "d" * 64))
        with patch.dict(
            "sys.modules",
            {"docker": _docker_module(fake_client)},
        ):
            env = collect_runtime_environment(container_id="c-drift", session=None)

        self.assertEqual("sha256:" + "d" * 64, env.image_digest)
        self.assertEqual("", env.library_set_digest)
        self.assertEqual([], env.package_apis)
        self.assertFalse(env.inventory_complete)
        self.assertTrue(env.environment_id.startswith("sha256:"))

    def test_no_cached_facts_degrades_to_unknown(self) -> None:
        """无启动期缓存（例如未经 lifespan 核对的直调）→ 环境事实未知。"""
        from app.runtime_environment import collect_runtime_environment

        fake_client = _FakeDockerClient(_FakeContainer("sha256:" + "e" * 64))
        with patch.dict(
            "sys.modules",
            {"docker": _docker_module(fake_client)},
        ):
            env = collect_runtime_environment(container_id="c-nocache", session=None)

        self.assertEqual("sha256:" + "e" * 64, env.image_digest)
        self.assertEqual("", env.library_set_digest)
        self.assertEqual([], env.package_apis)
        self.assertFalse(env.inventory_complete)
        self.assertTrue(env.environment_id.startswith("sha256:"))
        self.assertEqual(64, len(env.environment_id.split(":", 1)[1]))

    def test_missing_finance_package_in_label_is_incomplete(self) -> None:
        """标签里没有 alphafrog_finance → inventory_complete=False（Java 侧
        FinanceEnvironmentVerifier 要求精确匹配这个名字且 apiVersion 非空）。"""
        from app.runtime_environment import collect_runtime_environment

        self.seed_facts(
            image_id="f" * 64,
            package_apis=[{"name": "numpy", "version": "2.4.1", "apiVersion": "9.9"}],
        )
        fake_client = _FakeDockerClient(_FakeContainer("sha256:" + "f" * 64))
        with patch.dict(
            "sys.modules",
            {"docker": _docker_module(fake_client)},
        ):
            env = collect_runtime_environment(container_id="c-nofin", session=None)

        self.assertFalse(env.inventory_complete)
        self.assertEqual("numpy", env.package_apis[0].name)
        self.assertEqual("sha256:" + "1" * 64, env.library_set_digest)

    def test_blank_finance_api_version_is_incomplete(self) -> None:
        from app.runtime_environment import collect_runtime_environment

        self.seed_facts(
            image_id="0" * 64,
            package_apis=[
                {"name": "alphafrog_finance", "version": "1.0.0", "apiVersion": ""},
            ],
        )
        fake_client = _FakeDockerClient(_FakeContainer("sha256:" + "0" * 64))
        with patch.dict(
            "sys.modules",
            {"docker": _docker_module(fake_client)},
        ):
            env = collect_runtime_environment(container_id="c-blank", session=None)

        self.assertFalse(env.inventory_complete)
        self.assertEqual(1, len(env.package_apis))

    def test_supported_name_comparison_is_pep503_normalized_wire_name_unchanged(
        self,
    ) -> None:
        """名称比较走 PEP 503 归一（三处共用），wire 上的 name 原样透传。"""
        from app.runtime_environment import collect_runtime_environment

        self.seed_facts(
            image_id="9" * 64,
            package_apis=[
                {
                    "name": "alphafrog-finance",
                    "version": "1.0.0",
                    "apiVersion": "1.0",
                }
            ],
        )
        fake_client = _FakeDockerClient(_FakeContainer("sha256:" + "9" * 64))
        with patch.dict(
            "sys.modules",
            {"docker": _docker_module(fake_client)},
        ):
            env = collect_runtime_environment(container_id="c-norm", session=None)

        self.assertTrue(env.inventory_complete)
        # wire 名保持标签原值，不做归一改写。
        self.assertEqual("alphafrog-finance", env.package_apis[0].name)

    def test_collect_runtime_environment_single_source_consistency_with_file_write(self) -> None:
        from app.runtime_environment import (
            collect_runtime_environment,
            write_runtime_environment_json,
        )

        facts = self.seed_facts(image_id="x" * 64)
        fake_client = _FakeDockerClient(_FakeContainer("sha256:" + "x" * 64))
        with patch.dict(
            "sys.modules",
            {"docker": _docker_module(fake_client)},
        ):
            env = collect_runtime_environment(container_id="c-X", session=None)

        with tempfile.TemporaryDirectory() as tmp:
            workspace = Path(tmp)
            path = write_runtime_environment_json(str(workspace), env)
            self.assertEqual(str(workspace / "runtime-environment.json"), path)
            persisted = json.loads(Path(path).read_text(encoding="utf-8"))

        self.assertEqual(persisted["environment_id"], env.environment_id)
        self.assertEqual(persisted["image_digest"], env.image_digest)
        self.assertEqual(
            facts.library_set_digest, persisted["library_set_digest"]
        )
        self.assertEqual(
            [pkg.model_dump() for pkg in env.package_apis],
            persisted["package_apis"],
        )
        self.assertEqual(
            persisted["inventory_complete"], env.inventory_complete
        )

    def test_write_runtime_environment_json_creates_missing_workspace(self) -> None:
        from app.runtime_environment import (
            ExecutionEnvironment,
            SandboxPackageApi,
            write_runtime_environment_json,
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

        with tempfile.TemporaryDirectory() as tmp:
            nested = Path(tmp) / "deep" / "nested" / "workspace"
            path = write_runtime_environment_json(str(nested), env)
            self.assertTrue(os.path.exists(path))
            payload = json.loads(Path(path).read_text(encoding="utf-8"))
            self.assertEqual("sha256:abc", payload["environment_id"])
            self.assertEqual(1, len(payload["package_apis"]))

    def test_environment_id_matches_manual_canonical_sha256(self) -> None:
        """Pin the canonical encoding to a known SHA-256 to detect regressions
        in key ordering or whitespace handling that would silently change the
        environmentId emitted on the wire.
        """
        from app.runtime_environment import collect_runtime_environment

        facts = self.seed_facts(
            image_id="fixed-image",
            library_set_digest="sha256:" + "3" * 64,
            package_apis=[
                {
                    "name": "alphafrog_finance",
                    "version": "1.0",
                    "apiVersion": "1.0",
                }
            ],
        )
        fake_client = _FakeDockerClient(_FakeContainer("sha256:fixed-image"))
        with patch.dict(
            "sys.modules",
            {"docker": _docker_module(fake_client)},
        ):
            env = collect_runtime_environment(
                container_id="c-fixed", session=None,
            )

        self.assertEqual(facts.library_set_digest, env.library_set_digest)
        package_apis_payload = [
            {
                "name": "alphafrog_finance",
                "version": "1.0",
                "api_version": "1.0",
            },
        ]
        snapshot_payload = {
            "image_digest": "sha256:fixed-image",
            "library_set_digest": facts.library_set_digest,
            "package_apis": package_apis_payload,
        }
        snapshot_bytes = json.dumps(
            snapshot_payload, sort_keys=True,
            separators=(",", ":"), ensure_ascii=False,
        ).encode("utf-8")
        expected_environment_id = "sha256:" + hashlib.sha256(snapshot_bytes).hexdigest()
        self.assertEqual(expected_environment_id, env.environment_id)

    def test_no_fabricated_default_for_packages_without_api_version(self) -> None:
        """Spec §8: probe failures MUST NOT fabricate a default apiVersion.

        The wire default "1.0" used to be applied by an importlib fallback;
        that fallback was removed because it imported target packages in the
        service host and silently masked missing __api_version__ attributes.
        """
        from app import runtime_environment

        self.assertFalse(hasattr(runtime_environment, "DEFAULT_PACKAGE_API_VERSION"))
        # 探针（_probe_package_api_versions）与 pip 扫描一并删除。
        self.assertFalse(hasattr(runtime_environment, "_probe_package_api_versions"))
        self.assertFalse(hasattr(runtime_environment, "_read_installed_packages"))

    def test_no_container_scan_commands_are_ever_built(self) -> None:
        """任务期不再执行包列表扫描与包 API 探针。钉住「模块不再
        提供这两条路径」，与 main/runner 的 wiring 测试共同构成验证。"""
        import inspect as _inspect

        from app import runtime_environment

        source = _inspect.getsource(runtime_environment)
        self.assertNotIn("pip list", source)
        self.assertNotIn("importlib.import_module", source)


if __name__ == "__main__":
    unittest.main()
