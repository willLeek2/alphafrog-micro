"""阿里云提供方适配器（trials.providers.aliyun_agent_sandbox）的行为检查。

方式：往 sys.modules 注入假 e2b 开发包（模块级延迟导入的替身），把只读探测
替换成打桩函数——全部进程内运行，不发生任何网络请求，也不需要真实钥匙。
每次"厂商调用"都记进 calls 列表，测试据此断言调用形状与参数。
"""

import sys
import types
import urllib.error
from pathlib import Path
from types import SimpleNamespace

import pytest

from trials.errors import TrialError
from trials.providers import aliyun_agent_sandbox
from trials.providers.aliyun_agent_sandbox import AliyunAgentSandboxProvider
from trials.providers.base import (
    CreateSandboxInput,
    ExecInput,
    SandboxIdInput,
    TransferInput,
)

FAKE_KEY = "af-test-key-not-real"
FAKE_REGION = "cn-beijing"
FAKE_API_URL = f"https://api.{FAKE_REGION}.sandbox.aliyuncs.com"
FAKE_DOMAIN = f"{FAKE_REGION}.sandbox.aliyuncs.com"


@pytest.fixture
def env(monkeypatch):
    """统一的试验环境：试验标记、假钥匙、清代理。"""
    monkeypatch.setenv("AF_TRIAL_PROVIDER_PROFILE", "trial")
    monkeypatch.setenv("E2B_API_KEY", FAKE_KEY)
    for name in ("http_proxy", "https_proxy", "HTTP_PROXY", "HTTPS_PROXY", "all_proxy", "ALL_PROXY"):
        monkeypatch.delenv(name, raising=False)


class FakeLifecycle(dict):
    """SandboxLifecycle 的替身：按关键字构造成 dict，调用形状与真实 TypedDict 一致。"""


class FakeCommands:
    def __init__(self, calls, script):
        self._calls = calls
        self._script = script

    def run(self, cmd, timeout=None, **kwargs):
        self._calls.append(("commands.run", cmd, timeout))
        behavior = self._script.get("run")
        if isinstance(behavior, Exception):
            raise behavior
        if callable(behavior):
            return behavior(cmd, timeout)
        if behavior is not None:
            return behavior  # 直接给返回值（CommandResult 形状的 SimpleNamespace）
        return SimpleNamespace(stdout="ok\n", stderr="", exit_code=0, error=None)


class FakeFiles:
    def __init__(self, calls, script):
        self._calls = calls
        self._script = script

    def write(self, path, data, request_timeout=None, **kwargs):
        size = len(data) if isinstance(data, (bytes, bytearray)) else len(str(data))
        self._calls.append(("files.write", path, size, request_timeout))
        behavior = self._script.get("write")
        if isinstance(behavior, Exception):
            raise behavior
        return SimpleNamespace(name=Path(path).name, path=path)

    def read(self, path, format="text", request_timeout=None, **kwargs):
        self._calls.append(("files.read", path, format, request_timeout))
        behavior = self._script.get("read")
        if isinstance(behavior, Exception):
            raise behavior
        if callable(behavior):
            return behavior(path, format)
        if behavior is not None:
            return behavior  # 直接给返回值（bytearray / str）
        return bytearray(b"fake-bytes")


class FakeSbx:
    """活句柄替身：commands / files / pause / get_info 按脚本响应。"""

    def __init__(self, sandbox_id, calls, script):
        self.sandbox_id = sandbox_id
        self.commands = FakeCommands(calls, script)
        self.files = FakeFiles(calls, script)
        self._calls = calls
        self._script = script

    def pause(self, keep_memory=True, **kwargs):
        self._calls.append(("pause", keep_memory))
        behavior = self._script.get("pause")
        if isinstance(behavior, Exception):
            raise behavior
        return True

    def get_info(self, **kwargs):
        self._calls.append(("get_info",))
        behavior = self._script.get("get_info")
        if isinstance(behavior, Exception):
            raise behavior
        info = self._script.get("info") or {}
        return SimpleNamespace(
            sandbox_id=self.sandbox_id,
            template_id=info.get("template_id", "tpl-fake-1"),
            state=info.get("state", "running"),
            cpu_count=info.get("cpu_count", 2),
            memory_mb=info.get("memory_mb", 1024),
            allow_internet_access=info.get("allow_internet_access", True),
            started_at=info.get("started_at", "2026-12-20T00:00:00Z"),
            end_at=info.get("end_at", "2026-12-20T00:01:00Z"),
        )


def install_fake_sdk(monkeypatch, calls, script=None):
    """注入假 e2b 开发包，返回 (FakeSandbox 类, 下一个将分配的 id 计数器)。

    script 里的键是行为开关：create / connect / kill / run / write / read /
    pause / get_info 的值若为 Exception 则抛出，kill 例外——它的
    "kill_result" 键控制返回值（False 表示沙箱本来就不存在）。
    """
    script = dict(script or {})
    counter = {"next_id": 0}

    class FakeSandbox:
        @classmethod
        def create(cls, template=None, timeout=None, lifecycle=None, api_key=None,
                   api_url=None, domain=None, **kwargs):
            calls.append(("Sandbox.create", template, timeout, dict(lifecycle or {}),
                          api_key, api_url, domain))
            behavior = script.get("create")
            if isinstance(behavior, Exception):
                raise behavior
            counter["next_id"] += 1
            return FakeSbx(f"sbx-fake-{counter['next_id']}", calls, script)

        @classmethod
        def connect(cls, sandbox_id=None, timeout=None, logger=None, api_key=None,
                    api_url=None, domain=None, **kwargs):
            calls.append(("Sandbox.connect", sandbox_id, api_key, api_url, domain))
            behavior = script.get("connect")
            if isinstance(behavior, Exception):
                raise behavior
            return FakeSbx(sandbox_id, calls, script)

        @classmethod
        def kill(cls, sandbox_id=None, **kwargs):
            calls.append(("Sandbox.kill", sandbox_id))
            behavior = script.get("kill")
            if isinstance(behavior, Exception):
                raise behavior
            return script.get("kill_result", True)

    fake_e2b = types.ModuleType("e2b")
    fake_e2b.Sandbox = FakeSandbox
    fake_pkg = types.ModuleType("e2b.sandbox")
    fake_api = types.ModuleType("e2b.sandbox.sandbox_api")
    fake_api.SandboxLifecycle = FakeLifecycle
    fake_pkg.sandbox_api = fake_api
    fake_e2b.sandbox = fake_pkg
    monkeypatch.setitem(sys.modules, "e2b", fake_e2b)
    monkeypatch.setitem(sys.modules, "e2b.sandbox", fake_pkg)
    monkeypatch.setitem(sys.modules, "e2b.sandbox.sandbox_api", fake_api)
    return FakeSandbox, counter


# ---------------------------------------------------------------------------
# 守卫 assert_trial_environment
# ---------------------------------------------------------------------------


def test_guard_missing_key_rejected(env, monkeypatch):
    provider = AliyunAgentSandboxProvider(region=FAKE_REGION)
    monkeypatch.delenv("E2B_API_KEY", raising=False)
    with pytest.raises(TrialError, match="E2B_API_KEY"):
        provider.assert_trial_environment()

    monkeypatch.setenv("E2B_API_KEY", "   ")  # 全空白等同缺失
    with pytest.raises(TrialError, match="E2B_API_KEY"):
        provider.assert_trial_environment()


def test_guard_missing_region_rejected(env):
    provider = AliyunAgentSandboxProvider(region=None)
    with pytest.raises(TrialError, match="region"):
        provider.assert_trial_environment()


def _patch_probe(monkeypatch, calls, result):
    def fake_probe(api_url, api_key):
        calls.append(("probe", api_url, api_key))
        return result

    monkeypatch.setattr(aliyun_agent_sandbox, "_probe_sandboxes", fake_probe)


def test_guard_probe_200_passes(env, monkeypatch):
    calls: list = []
    _patch_probe(monkeypatch, calls, 200)
    provider = AliyunAgentSandboxProvider(region=FAKE_REGION)
    provider.assert_trial_environment()
    # 探测请求必须带钥匙、打按地域拼出的接入点。
    assert calls == [("probe", FAKE_API_URL, FAKE_KEY)]


def test_guard_probe_401_means_key_region_mismatch(env, monkeypatch):
    monkeypatch.setattr(
        aliyun_agent_sandbox,
        "_probe_sandboxes",
        lambda api_url, api_key: (_ for _ in ()).throw(
            urllib.error.HTTPError(api_url, 401, "api key is invalid", None, None)
        ),
    )
    provider = AliyunAgentSandboxProvider(region=FAKE_REGION)
    with pytest.raises(TrialError, match="401"):
        provider.assert_trial_environment()


def test_guard_probe_403_means_source_ip_not_allowed(env, monkeypatch):
    monkeypatch.setattr(
        aliyun_agent_sandbox,
        "_probe_sandboxes",
        lambda api_url, api_key: (_ for _ in ()).throw(
            urllib.error.HTTPError(api_url, 403, "source IP is not allowed by API key policy", None, None)
        ),
    )
    provider = AliyunAgentSandboxProvider(region=FAKE_REGION)
    with pytest.raises(TrialError, match="403") as exc_info:
        provider.assert_trial_environment()
    # 403 的结论里要写清代理处理方式（钥匙按本机公网地址核对来源）。
    assert "代理" in str(exc_info.value)


def test_guard_probe_unreachable_redacted(env, monkeypatch):
    monkeypatch.setattr(
        aliyun_agent_sandbox,
        "_probe_sandboxes",
        lambda api_url, api_key: (_ for _ in ()).throw(
            urllib.error.URLError(f"connect timeout with key {FAKE_KEY}")
        ),
    )
    provider = AliyunAgentSandboxProvider(region=FAKE_REGION)
    with pytest.raises(TrialError, match="URLError") as exc_info:
        provider.assert_trial_environment()
    # 不可达消息必须脱敏：钥匙值一个字都不能出现。
    assert FAKE_KEY not in str(exc_info.value)


# ---------------------------------------------------------------------------
# create / exec
# ---------------------------------------------------------------------------


def test_create_calls_sdk_and_returns_handle(env, monkeypatch):
    calls: list = []
    install_fake_sdk(monkeypatch, calls)
    provider = AliyunAgentSandboxProvider(region=FAKE_REGION)
    handle = provider.create(
        CreateSandboxInput(image_ref="tpl-ho5f4638c8aps8eddk8a", region=FAKE_REGION, timeout_seconds=60)
    )
    assert handle.sandbox_id == "sbx-fake-1"
    assert handle.provider == "aliyun_agent_sandbox"
    assert handle.region == FAKE_REGION
    assert handle.created_at  # UTC ISO 字符串
    assert len(calls) == 1
    action, template, timeout, lifecycle, api_key, api_url, domain = calls[0]
    assert action == "Sandbox.create"
    assert template == "tpl-ho5f4638c8aps8eddk8a"
    assert timeout == 60
    assert lifecycle == {"on_timeout": "kill"}  # 到期直接销毁，防止实例泄漏计费
    assert api_key == FAKE_KEY and api_url == FAKE_API_URL and domain == FAKE_DOMAIN


def test_create_wraps_sdk_error_and_redacts_key(env, monkeypatch):
    calls: list = []
    install_fake_sdk(
        monkeypatch,
        calls,
        script={"create": RuntimeError(f"create denied for key {FAKE_KEY} at {FAKE_API_URL}")},
    )
    provider = AliyunAgentSandboxProvider(region=FAKE_REGION)
    with pytest.raises(TrialError) as exc_info:
        provider.create(CreateSandboxInput(image_ref="tpl-1", region=FAKE_REGION, timeout_seconds=60))
    message = str(exc_info.value)
    # 消息带异常类名供归因，但钥匙值必须被替换成 ***。
    assert "RuntimeError" in message
    assert FAKE_KEY not in message
    assert "***" in message


def test_create_without_image_ref_uses_template_env_var(env, monkeypatch):
    # file_sync 没有 --image：模板从环境变量 AF_TRIAL_SANDBOX_TEMPLATE 取。
    # 开发包对 template=None 会退回默认名 "base"，阿里云一侧没有这个模板，
    # 所以空模板绝不能落到开发包。
    calls: list = []
    install_fake_sdk(monkeypatch, calls)
    monkeypatch.setenv("AF_TRIAL_SANDBOX_TEMPLATE", "ho5f4638c8aps8eddk8a")
    provider = AliyunAgentSandboxProvider(region=FAKE_REGION)
    handle = provider.create(CreateSandboxInput(image_ref=None, region=FAKE_REGION, timeout_seconds=60))
    assert handle.sandbox_id == "sbx-fake-1"
    assert calls[0][0] == "Sandbox.create"
    assert calls[0][1] == "ho5f4638c8aps8eddk8a"


def test_create_without_image_ref_or_env_var_rejected_before_sdk_call(env, monkeypatch):
    # 调用方没给、环境变量也没给：在发任何请求之前报错，消息点名环境变量
    # 与原因（开发包默认名 base），不让开发包拿 None 去找模板。
    calls: list = []
    install_fake_sdk(monkeypatch, calls)
    monkeypatch.delenv("AF_TRIAL_SANDBOX_TEMPLATE", raising=False)
    provider = AliyunAgentSandboxProvider(region=FAKE_REGION)
    with pytest.raises(TrialError, match="AF_TRIAL_SANDBOX_TEMPLATE") as excinfo:
        provider.create(CreateSandboxInput(image_ref=None, region=FAKE_REGION, timeout_seconds=60))
    assert "base" in str(excinfo.value)
    assert calls == []  # 没有发生任何厂商调用


def test_create_explicit_image_ref_wins_over_env_var(env, monkeypatch):
    # 冷启动用 --image 传了模板：即使环境变量也设了，以调用方给的为准。
    calls: list = []
    install_fake_sdk(monkeypatch, calls)
    monkeypatch.setenv("AF_TRIAL_SANDBOX_TEMPLATE", "env-template-should-lose")
    provider = AliyunAgentSandboxProvider(region=FAKE_REGION)
    provider.create(CreateSandboxInput(image_ref="cli-template", region=FAKE_REGION, timeout_seconds=60))
    assert calls[0][1] == "cli-template"


def test_exec_joins_quotes_and_maps_result(env, monkeypatch):
    calls: list = []
    install_fake_sdk(monkeypatch, calls)
    provider = AliyunAgentSandboxProvider(region=FAKE_REGION)
    provider.create(CreateSandboxInput(image_ref="tpl-1", region=FAKE_REGION, timeout_seconds=60))
    result = provider.exec(
        ExecInput(sandbox_id="sbx-fake-1", command=["printf", "%s", "a b"], timeout_seconds=10)
    )
    # 参数列表按 shlex.quote 逐段加引号拼成一条 shell 字符串。
    assert calls[1] == ("commands.run", "printf %s 'a b'", 10)
    assert result.exit_code == 0
    assert result.stdout == "ok\n"
    assert result.stderr == ""
    assert result.duration_ms >= 0


def test_exec_reuses_cached_handle_without_reconnect(env, monkeypatch):
    calls: list = []
    install_fake_sdk(monkeypatch, calls)
    provider = AliyunAgentSandboxProvider(region=FAKE_REGION)
    provider.create(CreateSandboxInput(image_ref="tpl-1", region=FAKE_REGION, timeout_seconds=60))
    provider.exec(ExecInput(sandbox_id="sbx-fake-1", command=["true"], timeout_seconds=10))
    # 第二次操作必须复用活句柄：全程只有一次 Sandbox.create、没有 connect。
    assert [name for name, *_ in calls] == ["Sandbox.create", "commands.run"]


def test_exec_unknown_id_falls_back_to_connect(env, monkeypatch):
    calls: list = []
    install_fake_sdk(monkeypatch, calls)
    provider = AliyunAgentSandboxProvider(region=FAKE_REGION)
    provider.exec(ExecInput(sandbox_id="sbx-other", command=["true"], timeout_seconds=10))
    assert ("Sandbox.connect", "sbx-other", FAKE_KEY, FAKE_API_URL, FAKE_DOMAIN) in calls


# ---------------------------------------------------------------------------
# upload / download（native_api 通道）
# ---------------------------------------------------------------------------


def test_upload_reads_local_file_and_writes_via_files_api(env, monkeypatch, tmp_path):
    calls: list = []
    install_fake_sdk(monkeypatch, calls)
    provider = AliyunAgentSandboxProvider(region=FAKE_REGION)
    provider.create(CreateSandboxInput(image_ref="tpl-1", region=FAKE_REGION, timeout_seconds=60))
    local = tmp_path / "src.bin"
    local.write_bytes(b"0123456789abcdef")
    result = provider.upload(
        TransferInput(
            sandbox_id="sbx-fake-1", local_path=str(local),
            remote_path="/tmp/p04-sync-1mib-r1.bin", transfer_mode="native_api",
        )
    )
    assert calls[1][0] == "files.write"
    assert calls[1][1] == "/tmp/p04-sync-1mib-r1.bin"
    assert calls[1][2] == 16  # 本地文件被整体读出后交给开发包
    import hashlib

    assert result.sha256 == hashlib.sha256(b"0123456789abcdef").hexdigest()
    assert result.size_bytes == 16
    assert result.duration_ms >= 0


def test_download_writes_local_file_with_received_bytes(env, monkeypatch, tmp_path):
    calls: list = []
    install_fake_sdk(monkeypatch, calls, script={"read": bytearray(b"received-bytes")})
    provider = AliyunAgentSandboxProvider(region=FAKE_REGION)
    provider.create(CreateSandboxInput(image_ref="tpl-1", region=FAKE_REGION, timeout_seconds=60))
    target = tmp_path / "dst" / "out.bin"
    target.parent.mkdir(parents=True, exist_ok=True)
    result = provider.download(
        TransferInput(
            sandbox_id="sbx-fake-1", local_path=str(target),
            remote_path="/tmp/p04-sync-1mib-r1.bin", transfer_mode="native_api",
        )
    )
    # 开发包的 read 必须按 bytes 格式取内容，再原样写出本地文件。
    assert calls[1][0] == "files.read"
    assert calls[1][1] == "/tmp/p04-sync-1mib-r1.bin"
    assert calls[1][2] == "bytes"
    assert target.read_bytes() == b"received-bytes"
    assert result.size_bytes == len(b"received-bytes")
    assert result.sha256  # 收到内容的 sha256，供往返一致率比对


def test_presigned_url_channel_is_not_implemented_yet(env, monkeypatch, tmp_path):
    install_fake_sdk(monkeypatch, [])
    provider = AliyunAgentSandboxProvider(region=FAKE_REGION)
    provider.create(CreateSandboxInput(image_ref="tpl-1", region=FAKE_REGION, timeout_seconds=60))
    local = tmp_path / "f.bin"
    local.write_bytes(b"x")
    for direction in ("upload", "download"):
        method = getattr(provider, direction)
        with pytest.raises(TrialError, match="签名链接通道"):
            method(
                TransferInput(
                    sandbox_id="sbx-fake-1", local_path=str(local),
                    remote_path="/tmp/whatever.bin", transfer_mode="presigned_url",
                )
            )


def test_transfer_sdk_error_is_redacted(env, monkeypatch, tmp_path):
    install_fake_sdk(monkeypatch, [], script={"write": RuntimeError(f"upload leaked key {FAKE_KEY}")})
    provider = AliyunAgentSandboxProvider(region=FAKE_REGION)
    provider.create(CreateSandboxInput(image_ref="tpl-1", region=FAKE_REGION, timeout_seconds=60))
    local = tmp_path / "f.bin"
    local.write_bytes(b"x")
    with pytest.raises(TrialError) as exc_info:
        provider.upload(
            TransferInput(
                sandbox_id="sbx-fake-1", local_path=str(local),
                remote_path="/tmp/whatever.bin", transfer_mode="native_api",
            )
        )
    assert FAKE_KEY not in str(exc_info.value)
    assert "***" in str(exc_info.value)


# ---------------------------------------------------------------------------
# pause / resume / destroy / status
# ---------------------------------------------------------------------------


def test_pause_calls_sdk_with_keep_memory(env, monkeypatch):
    calls: list = []
    install_fake_sdk(monkeypatch, calls)
    provider = AliyunAgentSandboxProvider(region=FAKE_REGION)
    provider.create(CreateSandboxInput(image_ref="tpl-1", region=FAKE_REGION, timeout_seconds=60))
    provider.pause(SandboxIdInput(sandbox_id="sbx-fake-1"))
    assert calls[1] == ("pause", True)


def test_pause_sdk_error_is_redacted(env, monkeypatch):
    install_fake_sdk(monkeypatch, [], script={"pause": RuntimeError(f"pause leaked key {FAKE_KEY}")})
    provider = AliyunAgentSandboxProvider(region=FAKE_REGION)
    provider.create(CreateSandboxInput(image_ref="tpl-1", region=FAKE_REGION, timeout_seconds=60))
    with pytest.raises(TrialError) as exc_info:
        provider.pause(SandboxIdInput(sandbox_id="sbx-fake-1"))
    assert FAKE_KEY not in str(exc_info.value)


def test_resume_uses_connect_and_returns_same_id(env, monkeypatch):
    calls: list = []
    install_fake_sdk(monkeypatch, calls)
    provider = AliyunAgentSandboxProvider(region=FAKE_REGION)
    handle = provider.resume(SandboxIdInput(sandbox_id="sbx-paused-1"))
    assert handle.sandbox_id == "sbx-paused-1"
    assert handle.region == FAKE_REGION
    assert calls == [("Sandbox.connect", "sbx-paused-1", FAKE_KEY, FAKE_API_URL, FAKE_DOMAIN)]
    # 恢复后的新句柄入缓存：随后的操作不再重连。
    provider.exec(ExecInput(sandbox_id="sbx-paused-1", command=["true"], timeout_seconds=10))
    assert [name for name, *_ in calls][-1] == "commands.run"


def test_destroy_uses_kill_by_id_and_is_idempotent_on_not_found(env, monkeypatch):
    calls: list = []
    install_fake_sdk(monkeypatch, calls, script={"kill_result": False})
    provider = AliyunAgentSandboxProvider(region=FAKE_REGION)
    # 开发包对"沙箱不存在"返回 False：视为已删除，幂等成功、不抛错。
    provider.destroy(SandboxIdInput(sandbox_id="sbx-gone"))
    assert calls == [("Sandbox.kill", "sbx-gone")]
    # 正常删除同理。
    provider.destroy(SandboxIdInput(sandbox_id="sbx-live"))
    assert calls[-1] == ("Sandbox.kill", "sbx-live")


def test_destroy_removes_cached_handle(env, monkeypatch):
    calls: list = []
    install_fake_sdk(monkeypatch, calls)
    provider = AliyunAgentSandboxProvider(region=FAKE_REGION)
    provider.create(CreateSandboxInput(image_ref="tpl-1", region=FAKE_REGION, timeout_seconds=60))
    provider.destroy(SandboxIdInput(sandbox_id="sbx-fake-1"))
    # 销毁后同一 id 的操作要走重连（缓存里不再有句柄）。
    provider.exec(ExecInput(sandbox_id="sbx-fake-1", command=["true"], timeout_seconds=10))
    assert ("Sandbox.connect", "sbx-fake-1", FAKE_KEY, FAKE_API_URL, FAKE_DOMAIN) in calls


def test_status_maps_info_fields(env, monkeypatch):
    calls: list = []
    install_fake_sdk(
        monkeypatch,
        calls,
        script={"info": {"state": "paused", "cpu_count": 4, "memory_mb": 2048}},
    )
    provider = AliyunAgentSandboxProvider(region=FAKE_REGION)
    provider.create(CreateSandboxInput(image_ref="tpl-1", region=FAKE_REGION, timeout_seconds=60))
    status = provider.status(SandboxIdInput(sandbox_id="sbx-fake-1"))
    assert status.state == "paused"
    raw = status.raw
    assert raw["sandbox_id"] == "sbx-fake-1"
    assert raw["template_id"] == "tpl-fake-1"
    assert raw["state"] == "paused"
    assert raw["cpu_count"] == 4
    assert raw["memory_mb"] == 2048
    assert raw["allow_internet_access"] is True
    assert raw["started_at"] == "2026-12-20T00:00:00Z"
    assert raw["end_at"] == "2026-12-20T00:01:00Z"


def test_status_sdk_error_is_redacted(env, monkeypatch):
    install_fake_sdk(monkeypatch, [], script={"get_info": RuntimeError(f"info leaked key {FAKE_KEY}")})
    provider = AliyunAgentSandboxProvider(region=FAKE_REGION)
    provider.create(CreateSandboxInput(image_ref="tpl-1", region=FAKE_REGION, timeout_seconds=60))
    with pytest.raises(TrialError) as exc_info:
        provider.status(SandboxIdInput(sandbox_id="sbx-fake-1"))
    assert FAKE_KEY not in str(exc_info.value)
