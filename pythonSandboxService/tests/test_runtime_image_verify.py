"""Tests for app/runtime_image_verify.py (260814 scheduler-03, local-image-id mode).

The verification function takes an injectable docker client, so these tests
use a fake client -- no real Docker daemon, socket or image is touched. The
fake client emulates the docker SDK's ``images.get(ref).id`` surface plus the
failure modes a real socket can produce (image missing, daemon unreachable).

镜像预装新增平台标签核对测试：镜像 inspect 的
attrs["Config"]["Labels"] 由假客户端携带，七个平台脚本文件从服务自身 app/
临时拷贝一份当作 app_dir，钉住「标签缺失 / 摘要不一致 / 形态非法 / JSON
畸形 / librarySetDigest 缺失」全部拒绝启动、一致时缓存平台事实。
"""

import shutil
import tempfile
import unittest
from pathlib import Path

from app import runtime_image_verify
from app.platform_manifest import PLATFORM_SCRIPT_NAMES, platform_scripts_digest
from app.runtime_image_verify import (
    ImageVerificationError,
    verify_local_image_id,
    verify_runtime_image_platform,
)

GOOD_ID = "sha256:" + "ab" * 32  # 64 lowercase hex chars
OTHER_ID = "sha256:" + "cd" * 32


class FakeImage:
    def __init__(self, image_id: str):
        self.id = image_id


class FakeDockerClient:
    """Docker SDK surface emulation for images.get(ref).id."""

    def __init__(self, *, present_ids=(), tag_aliases=None, id_aliases=None, socket_error=None):
        # present_ids: full "sha256:..." IDs that exist locally.
        self._present = set(present_ids)
        # tag_aliases: {tag_ref: "sha256:..." id}
        self._tags = dict(tag_aliases or {})
        # id_aliases: {ref: returned id} for emulating a daemon that resolves a
        # reference to a DIFFERENT image than the queried ref.
        self._id_aliases = dict(id_aliases or {})
        # socket_error: exception raised for EVERY images.get call (daemon
        # unreachable / API error emulation).
        self._socket_error = socket_error
        self.inspect_calls = []

    def images_get(self, ref):
        self.inspect_calls.append(ref)
        if self._socket_error is not None:
            raise self._socket_error
        if ref in self._tags:
            return FakeImage(self._tags[ref])
        if ref in self._id_aliases:
            return FakeImage(self._id_aliases[ref])
        if ref in self._present:
            return FakeImage(ref)
        raise LookupError("image not found: %r" % ref)

    class _Images:
        def __init__(self, outer):
            self._outer = outer

        def get(self, ref):
            return self._outer.images_get(ref)

    @property
    def images(self):
        return self._Images(self)


class ImageNotFound(Exception):
    pass


class DockerException(Exception):
    pass


class VerifyLocalImageIdTest(unittest.TestCase):
    def client(self, **kwargs):
        return FakeDockerClient(**kwargs)

    def test_exact_match_passes_and_returns_frozen_id(self):
        client = self.client(present_ids={GOOD_ID})
        result = verify_local_image_id(GOOD_ID, client=client)
        self.assertEqual(result, GOOD_ID)
        self.assertEqual(client.inspect_calls, [GOOD_ID])

    def test_missing_image_fails_closed(self):
        client = self.client(present_ids=set())
        with self.assertRaises(ImageVerificationError) as ctx:
            verify_local_image_id(GOOD_ID, client=client)
        self.assertIn("refuses to start", str(ctx.exception))

    def test_socket_error_fails_closed(self):
        client = self.client(socket_error=DockerException("daemon down"))
        with self.assertRaises(ImageVerificationError):
            verify_local_image_id(GOOD_ID, client=client)

    def test_empty_image_id_from_docker_fails_closed(self):
        client = self.client(present_ids={GOOD_ID})
        # Corrupt client: returns an image whose id attribute is None.
        client._present = {GOOD_ID}
        orig = client.images_get

        def broken(ref):
            return FakeImage(None)

        client.images_get = broken
        with self.assertRaises(ImageVerificationError):
            verify_local_image_id(GOOD_ID, client=client)

    def test_tag_check_same_id_passes(self):
        client = self.client(
            present_ids={GOOD_ID},
            tag_aliases={"alphafrog-sandbox-runtime:latest": GOOD_ID},
        )
        result = verify_local_image_id(
            GOOD_ID, client=client, tag_check="alphafrog-sandbox-runtime:latest"
        )
        self.assertEqual(result, GOOD_ID)

    def test_tag_check_different_id_fails_closed(self):
        client = self.client(
            present_ids={GOOD_ID},
            tag_aliases={"alphafrog-sandbox-runtime:latest": OTHER_ID},
        )
        with self.assertRaises(ImageVerificationError) as ctx:
            verify_local_image_id(
                GOOD_ID, client=client, tag_check="alphafrog-sandbox-runtime:latest"
            )
        self.assertIn("no longer points", str(ctx.exception))

    def test_tag_check_missing_tag_fails_closed(self):
        client = self.client(present_ids={GOOD_ID})
        with self.assertRaises(ImageVerificationError):
            verify_local_image_id(
                GOOD_ID, client=client, tag_check="alphafrog-sandbox-runtime:latest"
            )

    def test_tag_check_with_socket_error_fails_closed(self):
        client = self.client(socket_error=DockerException("daemon down"))
        with self.assertRaises(ImageVerificationError):
            verify_local_image_id(GOOD_ID, client=client, tag_check="some-tag")

    def test_no_tag_check_skips_tag_resolution(self):
        client = self.client(present_ids={GOOD_ID})
        verify_local_image_id(GOOD_ID, client=client)
        # Only the configured ID is inspected; no extra resolution happens.
        self.assertEqual(client.inspect_calls, [GOOD_ID])

    def test_query_succeeds_but_returns_different_id_fails_closed(self):
        # Reviewer MUST-FIX: a daemon that resolves the configured reference to
        # a DIFFERENT Image ID must not pass verification.
        client = self.client(present_ids={GOOD_ID}, id_aliases={GOOD_ID: OTHER_ID})
        with self.assertRaises(ImageVerificationError) as ctx:
            verify_local_image_id(GOOD_ID, client=client)
        self.assertIn("refusing to start", str(ctx.exception))

    def test_returned_id_with_sha256_prefix_matches(self):
        # Normalization: the daemon normally reports IDs with the sha256:
        # prefix; stripping it must still compare equal to the configured value.
        client = self.client(id_aliases={GOOD_ID: GOOD_ID})
        self.assertEqual(verify_local_image_id(GOOD_ID, client=client), GOOD_ID)

    def test_returned_bare_digest_matches(self):
        # A daemon reporting the bare 64-hex digest (no sha256: prefix) is also
        # an exact match after normalization.
        client = self.client(id_aliases={GOOD_ID: GOOD_ID[len("sha256:"):]})
        self.assertEqual(verify_local_image_id(GOOD_ID, client=client), GOOD_ID)

    def test_tag_check_compares_against_configured_id_not_resolved_id(self):
        # The tag must point at the CONFIGURED Image ID; when the daemon
        # resolves the configured ref to a different ID the startup already
        # fails before any tag resolution.
        client = self.client(
            present_ids={GOOD_ID},
            id_aliases={GOOD_ID: OTHER_ID},
            tag_aliases={"alphafrog-sandbox-runtime:latest": OTHER_ID},
        )
        with self.assertRaises(ImageVerificationError):
            verify_local_image_id(
                GOOD_ID, client=client, tag_check="alphafrog-sandbox-runtime:latest"
            )


class LabelledImage:
    """带 attrs（Config.Labels）与 id 的假镜像对象，模拟 docker images.get()."""

    def __init__(self, image_id: str, labels: dict):
        self.id = image_id
        self.attrs = {"Config": {"Labels": labels}}


class LabelledDockerClient:
    """模拟 ``images.get(ref)`` 返回带标签镜像；其余引用一律按缺失处理。"""

    def __init__(self, images_by_ref: dict):
        self._images = dict(images_by_ref)
        self.inspect_calls = []

    def images_get(self, ref):
        self.inspect_calls.append(ref)
        image = self._images.get(ref)
        if image is None:
            raise LookupError("image not found: %r" % ref)
        return image

    class _Images:
        def __init__(self, outer):
            self._outer = outer

        def get(self, ref):
            return self._outer.images_get(ref)

    @property
    def images(self):
        return self._Images(self)


class VerifyRuntimeImagePlatformTest(unittest.TestCase):
    """启动期平台核对的三态与标签解析（三态：缺失 / 不一致 / 一致）。"""

    PACKAGE_APIS_OK = (
        '[{"name":"alphafrog_finance","version":"1.0.0","apiVersion":"1.0"}]'
    )
    LIBRARY_SET_OK = "sha256:" + "1" * 64

    def setUp(self):
        # 七个平台脚本从服务自身 app/ 拷到临时目录（平铺布局即可：
        # _locate_platform_script 支持平铺与嵌套两种）。
        self._tmp = tempfile.TemporaryDirectory(prefix="af-verify-platform-")
        self.addCleanup(self._tmp.cleanup)
        self.app_dir = Path(self._tmp.name) / "app"
        self.app_dir.mkdir()
        service_app = Path(runtime_image_verify.__file__).resolve().parent
        for name in PLATFORM_SCRIPT_NAMES:
            shutil.copy(service_app / name, self.app_dir / name)
        self.expected_digest = platform_scripts_digest(self.app_dir)
        # 每个用例前后都清进程级缓存，互不串扰。
        runtime_image_verify._cache_runtime_image_platform_facts(None)
        self.addCleanup(runtime_image_verify._cache_runtime_image_platform_facts, None)

    def client(self, labels=None, *, image_id=None):
        labels = dict(
            labels
            if labels is not None
            else {
                runtime_image_verify.PLATFORM_SCRIPTS_LABEL: self.expected_digest,
                runtime_image_verify.PACKAGE_APIS_LABEL: self.PACKAGE_APIS_OK,
                runtime_image_verify.LIBRARY_SET_LABEL: self.LIBRARY_SET_OK,
            }
        )
        return LabelledDockerClient(
            {GOOD_ID: LabelledImage(image_id or GOOD_ID, labels)}
        )

    def test_all_labels_match_caches_facts(self):
        """一致：返回并缓存平台事实，任务期据此组装 execution_environment。"""
        client = self.client()
        facts = verify_runtime_image_platform(
            GOOD_ID, client=client, app_dir=self.app_dir
        )
        self.assertEqual(GOOD_ID[len("sha256:"):], facts.image_id)
        self.assertEqual(self.expected_digest, facts.platform_scripts_digest)
        self.assertEqual(self.LIBRARY_SET_OK, facts.library_set_digest)
        self.assertEqual(1, len(facts.package_apis))
        self.assertEqual(
            {
                "name": "alphafrog_finance",
                "version": "1.0.0",
                "apiVersion": "1.0",
            },
            facts.package_apis[0],
        )
        cached = runtime_image_verify.get_runtime_image_platform_facts()
        self.assertIsNotNone(cached)
        self.assertEqual(facts, cached)
        self.assertEqual([GOOD_ID], client.inspect_calls)

    def test_missing_platform_scripts_label_refuses_startup(self):
        labels = {
            runtime_image_verify.PACKAGE_APIS_LABEL: self.PACKAGE_APIS_OK,
            runtime_image_verify.LIBRARY_SET_LABEL: self.LIBRARY_SET_OK,
        }
        with self.assertRaises(ImageVerificationError) as ctx:
            verify_runtime_image_platform(
                GOOD_ID, client=self.client(labels), app_dir=self.app_dir
            )
        self.assertIn("运行镜像与服务版本不匹配", str(ctx.exception))
        self.assertIn(
            runtime_image_verify.PLATFORM_SCRIPTS_LABEL, str(ctx.exception)
        )
        self.assertIsNone(runtime_image_verify.get_runtime_image_platform_facts())

    def test_digest_mismatch_refuses_startup(self):
        """镜像里的脚本与服务自身的七个文件不一致 → 拒绝启动。"""
        labels = {
            runtime_image_verify.PLATFORM_SCRIPTS_LABEL: "sha256:" + "9" * 64,
            runtime_image_verify.PACKAGE_APIS_LABEL: self.PACKAGE_APIS_OK,
            runtime_image_verify.LIBRARY_SET_LABEL: self.LIBRARY_SET_OK,
        }
        with self.assertRaises(ImageVerificationError) as ctx:
            verify_runtime_image_platform(
                GOOD_ID, client=self.client(labels), app_dir=self.app_dir
            )
        message = str(ctx.exception)
        self.assertIn("运行镜像与服务版本不匹配", message)
        self.assertIn("平台脚本摘要不一致", message)
        self.assertIsNone(runtime_image_verify.get_runtime_image_platform_facts())

    def test_malformed_digest_form_refuses_startup(self):
        labels = {
            runtime_image_verify.PLATFORM_SCRIPTS_LABEL: "deadbeef",
            runtime_image_verify.PACKAGE_APIS_LABEL: self.PACKAGE_APIS_OK,
            runtime_image_verify.LIBRARY_SET_LABEL: self.LIBRARY_SET_OK,
        }
        with self.assertRaises(ImageVerificationError) as ctx:
            verify_runtime_image_platform(
                GOOD_ID, client=self.client(labels), app_dir=self.app_dir
            )
        self.assertIn("形态非法", str(ctx.exception))

    def test_missing_package_apis_label_refuses_startup(self):
        labels = {
            runtime_image_verify.PLATFORM_SCRIPTS_LABEL: self.expected_digest,
            runtime_image_verify.LIBRARY_SET_LABEL: self.LIBRARY_SET_OK,
        }
        with self.assertRaises(ImageVerificationError) as ctx:
            verify_runtime_image_platform(
                GOOD_ID, client=self.client(labels), app_dir=self.app_dir
            )
        self.assertIn(runtime_image_verify.PACKAGE_APIS_LABEL, str(ctx.exception))

    def test_malformed_package_apis_json_refuses_startup(self):
        for bad in (
            "not-json",
            '{"name":"alphafrog_finance"}',
            "[]",
            '[{"name":"alphafrog_finance","version":"1.0.0"}]',
            '[{"name":"","version":"1.0.0","apiVersion":"1.0"}]',
        ):
            with self.subTest(bad=bad):
                labels = {
                    runtime_image_verify.PLATFORM_SCRIPTS_LABEL: self.expected_digest,
                    runtime_image_verify.PACKAGE_APIS_LABEL: bad,
                    runtime_image_verify.LIBRARY_SET_LABEL: self.LIBRARY_SET_OK,
                }
                with self.assertRaises(ImageVerificationError):
                    verify_runtime_image_platform(
                        GOOD_ID, client=self.client(labels), app_dir=self.app_dir
                    )
                self.assertIsNone(
                    runtime_image_verify.get_runtime_image_platform_facts()
                )

    def test_missing_library_set_label_refuses_startup(self):
        labels = {
            runtime_image_verify.PLATFORM_SCRIPTS_LABEL: self.expected_digest,
            runtime_image_verify.PACKAGE_APIS_LABEL: self.PACKAGE_APIS_OK,
        }
        with self.assertRaises(ImageVerificationError) as ctx:
            verify_runtime_image_platform(
                GOOD_ID, client=self.client(labels), app_dir=self.app_dir
            )
        self.assertIn(runtime_image_verify.LIBRARY_SET_LABEL, str(ctx.exception))

    def test_malformed_library_set_label_refuses_startup(self):
        labels = {
            runtime_image_verify.PLATFORM_SCRIPTS_LABEL: self.expected_digest,
            runtime_image_verify.PACKAGE_APIS_LABEL: self.PACKAGE_APIS_OK,
            runtime_image_verify.LIBRARY_SET_LABEL: "not-a-sha256-digest",
        }
        with self.assertRaises(ImageVerificationError) as ctx:
            verify_runtime_image_platform(
                GOOD_ID, client=self.client(labels), app_dir=self.app_dir
            )
        self.assertIn(runtime_image_verify.LIBRARY_SET_LABEL, str(ctx.exception))

    def test_registry_digest_reference_is_inspected_as_configured(self):
        """严格发布形态下 AF_SANDBOX_IMAGE 是 ``repo@sha256:...``：平台核对
        用同一个引用原样 inspect，解析出的 Image ID 进缓存事实。"""
        repo_digest = "invalid.invalid/alphafrog/sandbox@sha256:" + "ef" * 32
        client = self.client()
        labels = dict(client._images[GOOD_ID].attrs["Config"]["Labels"])
        client._images[repo_digest] = LabelledImage(GOOD_ID, labels)
        facts = verify_runtime_image_platform(
            repo_digest, client=client, app_dir=self.app_dir
        )
        self.assertEqual([repo_digest], client.inspect_calls)
        self.assertEqual(GOOD_ID.removeprefix("sha256:"), facts.image_id)
        self.assertEqual(self.LIBRARY_SET_OK, facts.library_set_digest)

    def test_image_inspect_failure_refuses_startup(self):
        client = LabelledDockerClient({})  # 镜像不存在
        with self.assertRaises(ImageVerificationError):
            verify_runtime_image_platform(
                GOOD_ID, client=client, app_dir=self.app_dir
            )
        self.assertIsNone(runtime_image_verify.get_runtime_image_platform_facts())

    def test_missing_image_id_refuses_startup(self):
        # 损坏客户端：inspect 成功但没有 id。
        client = LabelledDockerClient({GOOD_ID: LabelledImage("", {})})
        with self.assertRaises(ImageVerificationError):
            verify_runtime_image_platform(
                GOOD_ID, client=client, app_dir=self.app_dir
            )

    def test_tampered_service_script_changes_expected_digest(self):
        """服务自身任一平台脚本变动 → 本地重算摘要随之变化，与旧镜像标签
        比对必然不一致（这正是启动核对要拦的「新服务 + 老镜像」组合）。"""
        (self.app_dir / "output_capture.py").write_text(
            "# tampered\n", encoding="utf-8"
        )
        tampered_digest = platform_scripts_digest(self.app_dir)
        self.assertNotEqual(tampered_digest, self.expected_digest)
        labels = {
            runtime_image_verify.PLATFORM_SCRIPTS_LABEL: self.expected_digest,
            runtime_image_verify.PACKAGE_APIS_LABEL: self.PACKAGE_APIS_OK,
            runtime_image_verify.LIBRARY_SET_LABEL: self.LIBRARY_SET_OK,
        }
        with self.assertRaises(ImageVerificationError) as ctx:
            verify_runtime_image_platform(
                GOOD_ID, client=self.client(labels), app_dir=self.app_dir
            )
        self.assertIn("平台脚本摘要不一致", str(ctx.exception))


if __name__ == "__main__":
    unittest.main()
