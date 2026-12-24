"""阿里云开发包封装层（``app/providers/aliyun.py``）的单元测试。

替身按 e2b 2.31.0 的真实形状构造：``files.list`` 返回的 ``EntryInfo`` 里 ``type`` 是普通
``enum.Enum``（``str()`` 得到 ``"FileType.DIR"``），权限串形如 ``rwxr-xr-x``，符号链接
带 ``symlink_target``；命令非零退出抛 ``CommandExitException``。覆盖：目录项分类、
创建参数显式传递（含到期销毁）、命令退出码还原、文件传输超时、异常包装与钥匙脱敏。
"""

from __future__ import annotations

import enum
import os
import sys
import types
import unittest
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

from app.cloud.settings import TRANSFER_REQUEST_TIMEOUT_SECONDS, CloudSettings  # noqa: E402
from app.providers.aliyun import (  # noqa: E402
    AliyunSandboxClient,
    CloudSandboxError,
    CommandOutcome,
    RemoteEntry,
    classify_entry,
)

API_KEY = "sk-test-secret-value"
SETTINGS = CloudSettings(
    api_key=API_KEY,
    region="cn-beijing",
    template="tpl-1",
    api_url="https://api.cn-beijing.sandbox.aliyuncs.com",
    domain="cn-beijing.sandbox.aliyuncs.com",
)


class FileType(enum.Enum):
    """与 e2b 2.31.0 的 ``FileType`` 同形：普通枚举，不是 ``StrEnum``。"""

    FILE = "file"
    DIR = "dir"


class CommandExitException(Exception):
    """与开发包同名、同属性的异常：按类名与属性形状识别，不直接导入类型。"""

    def __init__(self, exit_code, stdout="", stderr=""):
        super().__init__(f"Command exited with code {exit_code}")
        self.exit_code = exit_code
        self.stdout = stdout
        self.stderr = stderr


def _entry(name, file_type, path=None, permissions="", symlink_target=None, size=0):
    return SimpleNamespace(
        name=name,
        type=file_type,
        path=path if path is not None else "",
        permissions=permissions,
        symlink_target=symlink_target,
        size=size,
    )


def _handle(**file_methods):
    """开发包沙箱句柄替身：``file_methods`` 直接指定 ``handle.files.<名字>`` 的替身。"""
    handle = MagicMock()
    handle.sandbox_id = "sbx-0001"
    for name, value in file_methods.items():
        setattr(handle.files, name, value)
    return handle


class ClassifyEntryTest(unittest.TestCase):
    def test_str_of_the_enum_is_not_the_value(self):
        # 前提：真实枚举的 str() 是 "FileType.DIR"，所以必须取 .value。
        self.assertEqual(str(FileType.DIR), "FileType.DIR")
        self.assertEqual(FileType.DIR.value, "dir")

    def test_directories_and_regular_files(self):
        directory = classify_entry(_entry("sub", FileType.DIR, "/w/sub", "rwxr-xr-x", None, 4096), "/w")
        self.assertEqual(directory, RemoteEntry(name="sub", path="/w/sub", is_dir=True, is_regular_file=False, size=4096))
        file_entry = classify_entry(_entry("a.csv", FileType.FILE, "/w/a.csv", "-rw-r--r--", None, 12), "/w")
        self.assertEqual(file_entry, RemoteEntry(name="a.csv", path="/w/a.csv", is_dir=False, is_regular_file=True, size=12))
        # 开发包没有列出 path 时按所列目录拼出来。
        derived = classify_entry(_entry("b.csv", FileType.FILE, None, "-rw-r--r--", None, 1), "/w/")
        self.assertEqual(derived.path, "/w/b.csv")

    def test_symlinks_and_special_files_are_neither(self):
        cases = {
            "symlink by target": _entry("link", FileType.FILE, "/w/link", "lrwxrwxrwx", "/etc/passwd", 11),
            "dir symlink by target": _entry("dlink", FileType.DIR, "/w/dlink", "lrwxrwxrwx", "/etc", 4096),
            "symlink by permissions": _entry("link2", FileType.DIR, "/w/link2", "lrwxrwxrwx", None, 4096),
            "symlink by type": _entry("link3", "symlink", "/w/link3", "", None, 0),
            "fifo": _entry("pipe", FileType.FILE, "/w/pipe", "prw-r--r--", None, 0),
            "socket": _entry("sock", FileType.FILE, "/w/sock", "srwxr-xr-x", None, 0),
            "char device": _entry("zero", FileType.FILE, "/w/zero", "crw-rw-rw-", None, 0),
            "block device": _entry("disk", FileType.FILE, "/w/disk", "brw-rw----", None, 0),
            # 沙箱里的守护进程 envd 是 Go 程序，权限串用大写首字符表示特殊条目。
            "go symlink": _entry("L", FileType.FILE, "/w/L", "Lrwxrwxrwx", None, 0),
            "go socket": _entry("S", FileType.FILE, "/w/S", "Srwxr-xr-x", None, 0),
            "go device": _entry("D", FileType.FILE, "/w/D", "Drw-r--r--", None, 0),
            "go unknown": _entry("Q", FileType.FILE, "/w/Q", "?rw-r--r--", None, 0),
            "go fifo": _entry("P", FileType.FILE, "/w/P", "Prw-r--r--", None, 0),
        }
        for name, entry in cases.items():
            with self.subTest(name):
                classified = classify_entry(entry, "/w")
                self.assertFalse(classified.is_dir)
                self.assertFalse(classified.is_regular_file)
        # 小写 d 是目录，不能被当成特殊条目。
        self.assertTrue(classify_entry(_entry("d", FileType.DIR, "/w/d", "drwxr-xr-x", None, 4096), "/w").is_dir)

    def test_list_dir_goes_through_the_same_mapping_with_transfer_timeout(self):
        handle = _handle(list=MagicMock(return_value=[_entry("sub", FileType.DIR, "/w/sub", "rwxr-xr-x", None, 4096), _entry("l", FileType.FILE, "/w/l", "lrwxrwxrwx", "/x", 1)]))
        client = AliyunSandboxClient(SETTINGS, sandbox_cls=object())
        entries = client.list_dir(handle, "/w", user="u1")
        self.assertEqual([(e.name, e.is_dir, e.is_regular_file) for e in entries], [("sub", True, False), ("l", False, False)])
        handle.files.list.assert_called_once_with("/w", depth=1, user="u1", request_timeout=TRANSFER_REQUEST_TIMEOUT_SECONDS)
        self.assertEqual(TRANSFER_REQUEST_TIMEOUT_SECONDS, 300)

    def test_list_dir_errors_are_wrapped(self):
        handle = _handle(list=MagicMock(side_effect=RuntimeError(f"boom {API_KEY}")))  # noqa: E501
        client = AliyunSandboxClient(SETTINGS, sandbox_cls=object())
        with self.assertRaises(CloudSandboxError) as raised:
            client.list_dir(handle, "/w")
        self.assertIn("files.list(/w) failed", str(raised.exception))
        self.assertNotIn(API_KEY, str(raised.exception))
        self.assertIsNone(raised.exception.__cause__)


class CreateAndKillTest(unittest.TestCase):
    def _client(self, **sdk):
        sdk_cls = MagicMock(**sdk)
        return AliyunSandboxClient(SETTINGS, sandbox_cls=sdk_cls), sdk_cls

    def test_create_passes_everything_explicitly_and_kills_on_timeout(self):
        sdk = MagicMock()
        client = AliyunSandboxClient(SETTINGS, sandbox_cls=sdk)
        client.create(timeout_seconds=150, metadata={"taskId": "t-1"}, envs={"A": "1"})
        sdk.create.assert_called_once_with(
            template="tpl-1",
            timeout=150,
            metadata={"taskId": "t-1"},
            envs={"A": "1"},
            lifecycle={"on_timeout": "kill"},
            api_key=API_KEY,
            api_url="https://api.cn-beijing.sandbox.aliyuncs.com",
            domain="cn-beijing.sandbox.aliyuncs.com",
        )

    def test_template_override_for_a_frozen_image_ref(self):
        sdk = MagicMock()
        client = AliyunSandboxClient(SETTINGS, sandbox_cls=sdk)
        client.create(timeout_seconds=10, template="tpl-9")
        self.assertEqual(sdk.create.call_args.kwargs["template"], "tpl-9")

    def test_create_error_is_wrapped_without_the_key_or_cause(self):
        client, sdk = self._client()
        sdk.create.side_effect = RuntimeError(f"rejected key={API_KEY}")
        with self.assertRaises(CloudSandboxError) as raised:
            client.create(timeout_seconds=10)
        message = str(raised.exception)
        self.assertIn("Sandbox.create failed: RuntimeError", message)
        self.assertNotIn(API_KEY, message)
        self.assertIn("***", message)
        self.assertIsNone(raised.exception.__cause__)
        self.assertNotIn(API_KEY, repr(raised.exception))

    def test_kill_never_raises(self):
        client, sdk = self._client()
        sdk.kill.return_value = True
        self.assertTrue(client.kill("sbx-1"))
        sdk.kill.assert_called_once_with("sbx-1", api_key=API_KEY, api_url=SETTINGS.api_url, domain=SETTINGS.domain)
        sdk.kill.reset_mock()
        sdk.kill.side_effect = RuntimeError("already gone")
        with patch("app.providers.aliyun.time.sleep") as sleep:
            self.assertFalse(client.kill("sbx-1"))
        self.assertEqual(sdk.kill.call_count, 3)
        self.assertEqual(sleep.call_count, 2)

    def test_kill_retries_after_a_failure_and_then_succeeds(self):
        # 阶段 0 的真实现象：上传被云端拒绝后，第一次销毁以「连接已断」失败，隔几秒再试就成功。
        client, sdk = self._client()
        sdk.kill.side_effect = [RuntimeError("ReadError: [Errno 32] Broken pipe"), True]
        with patch("app.providers.aliyun.time.sleep") as sleep:
            self.assertTrue(client.kill("sbx-1"))
        self.assertEqual(sdk.kill.call_count, 2)
        sleep.assert_called_once()

    def test_kill_gives_up_after_the_last_attempt_without_raising(self):
        client, sdk = self._client()
        sdk.kill.side_effect = RuntimeError(f"boom key={API_KEY}")
        with self.assertLogs("app.providers.aliyun", level="WARNING") as logs:
            with patch("app.providers.aliyun.time.sleep") as sleep:
                self.assertFalse(client.kill("sbx-1"))
        self.assertEqual(sdk.kill.call_count, 3)
        self.assertEqual(sleep.call_count, 2)
        failed = [line for line in logs.output if "CLOUD_SANDBOX_KILL_FAILED" in line]
        self.assertEqual(len(failed), 3)
        self.assertIn("sandbox_id=sbx-1 attempt=1/3", failed[0])
        self.assertIn("attempt=3/3", failed[2])
        self.assertTrue(all(API_KEY not in line for line in logs.output))

    def test_kill_does_not_retry_when_the_sandbox_is_already_gone(self):
        # 开发包对「沙箱已不存在」返回 False：这已经是想要的结果，不再重试，返回值保持 False。
        client, sdk = self._client()
        sdk.kill.side_effect = [False, True]
        with self.assertLogs("app.providers.aliyun", level="INFO") as logs:
            with patch("app.providers.aliyun.time.sleep") as sleep:
                self.assertFalse(client.kill("sbx-1"))
        sdk.kill.assert_called_once()
        sleep.assert_not_called()
        self.assertTrue(any("CLOUD_SANDBOX_KILL_NOT_FOUND sandbox_id=sbx-1 attempt=1" in line for line in logs.output))


class CommandTest(unittest.TestCase):
    def _client(self):
        sdk = MagicMock()
        return AliyunSandboxClient(SETTINGS, sandbox_cls=sdk), sdk

    def test_nonzero_exit_is_returned_not_raised(self):
        client, _ = self._client()
        handle = MagicMock()
        handle.commands.run.side_effect = CommandExitException(3, "out", "err")
        outcome = client.run_command(handle, "false", cwd="/w", envs={"X": "1"}, user="u", timeout=120, request_timeout=150)
        self.assertEqual(outcome, CommandOutcome(exit_code=3, stdout="out", stderr="err"))
        handle.commands.run.assert_called_once_with("false", cwd="/w", envs={"X": "1"}, user="u", timeout=120, request_timeout=150)

    def test_missing_exit_code_counts_as_failure(self):
        # 开发包偶尔不填退出码：按 1 处理，不能变成 0（0 会被当成成功）。
        client, _ = self._client()
        handle = MagicMock()
        for raw in (None, "", "x", 0):
            with self.subTest(raw=raw):
                handle.commands.run.side_effect = CommandExitException(raw)
                self.assertEqual(client.run_command(handle, "false").exit_code, 1)

    def test_zero_exit_and_success_shape(self):
        client, _ = self._client()
        handle = MagicMock()
        handle.commands.run.return_value = SimpleNamespace(exit_code=0, stdout="", stderr=None)
        self.assertEqual(client.run_command(handle, "true"), CommandOutcome(0, "", ""))

    def test_timeouts_and_transport_errors_are_wrapped(self):
        client, _ = self._client()
        handle = MagicMock()
        handle.commands.run.side_effect = TimeoutError(f"60s key={API_KEY}")
        with self.assertRaises(CloudSandboxError) as raised:
            client.run_command(handle, "sleep 1000")
        self.assertIn("commands.run failed", str(raised.exception))
        self.assertNotIn(API_KEY, str(raised.exception))
        self.assertIsNone(raised.exception.__cause__)


class FileTransferTest(unittest.TestCase):
    def test_write_read_pass_the_transfer_timeout(self):
        sdk = MagicMock()
        client = AliyunSandboxClient(SETTINGS, sandbox_cls=sdk)
        handle = _handle(write=MagicMock(), read=MagicMock(return_value=b"abc"))
        client.write_file(handle, "/w/a.bin", b"abc", user="u")
        handle.files.write.assert_called_once_with("/w/a.bin", b"abc", user="u", request_timeout=TRANSFER_REQUEST_TIMEOUT_SECONDS)
        self.assertEqual(client.read_file(handle, "/w/a.bin", user="u"), b"abc")
        handle.files.read.assert_called_once_with("/w/a.bin", format="bytes", user="u", request_timeout=TRANSFER_REQUEST_TIMEOUT_SECONDS)

    def test_write_errors_are_wrapped(self):
        client = AliyunSandboxClient(SETTINGS, sandbox_cls=MagicMock())
        handle = _handle(write=MagicMock(side_effect=RuntimeError("quota")))
        with self.assertRaises(CloudSandboxError) as raised:
            client.write_file(handle, "/w/a.bin", b"abc")
        self.assertIn("files.write(/w/a.bin) failed", str(raised.exception))


if __name__ == "__main__":
    unittest.main()
