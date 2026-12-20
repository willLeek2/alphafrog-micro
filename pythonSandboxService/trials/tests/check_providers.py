"""提供方抽象层（trials.providers）的契约检查。"""

import inspect

import pytest

from trials.errors import TrialEnvironmentError, TrialError
from trials.providers import PROVIDER_ALIYUN_AGENT_SANDBOX, get_provider
from trials.providers.aliyun_agent_sandbox import AliyunAgentSandboxProvider
from trials.providers.base import (
    CreateSandboxInput,
    ExecInput,
    SandboxIdInput,
    SandboxProvider,
    TransferInput,
)
from trials.providers.registry import PROVIDERS


def test_get_provider_returns_instance_for_known_name():
    provider = get_provider(PROVIDER_ALIYUN_AGENT_SANDBOX)
    assert isinstance(provider, AliyunAgentSandboxProvider)
    assert provider.name == PROVIDER_ALIYUN_AGENT_SANDBOX


def test_get_provider_unknown_name_lists_allowed_names():
    with pytest.raises(TrialError) as exc_info:
        get_provider("docker_local")
    message = str(exc_info.value)
    assert "docker_local" in message
    assert "aliyun_agent_sandbox" in message


def test_registry_has_exactly_the_aliyun_placeholder():
    assert set(PROVIDERS) == {PROVIDER_ALIYUN_AGENT_SANDBOX}


def test_assert_trial_environment_requires_trial_marker(monkeypatch):
    provider = AliyunAgentSandboxProvider()
    monkeypatch.setenv("AF_TRIAL_PROVIDER_PROFILE", "trial")
    # 打了试验标记：守卫放行，不应抛异常。
    provider.assert_trial_environment()

    monkeypatch.setenv("AF_TRIAL_PROVIDER_PROFILE", "production")
    with pytest.raises(TrialEnvironmentError, match="AF_TRIAL_PROVIDER_PROFILE"):
        provider.assert_trial_environment()

    monkeypatch.delenv("AF_TRIAL_PROVIDER_PROFILE", raising=False)
    with pytest.raises(TrialEnvironmentError):
        provider.assert_trial_environment()


def test_every_sandbox_operation_is_an_unimplemented_stub(monkeypatch):
    monkeypatch.setenv("AF_TRIAL_PROVIDER_PROFILE", "trial")
    provider = AliyunAgentSandboxProvider()
    cases = [
        ("create", (CreateSandboxInput(image_ref=None, region="cn-hangzhou", timeout_seconds=60),)),
        ("exec", (ExecInput(sandbox_id="sbx-1", command=["true"], timeout_seconds=10),)),
        ("upload", (TransferInput(sandbox_id="sbx-1", local_path="a", remote_path="b", transfer_mode="native_api"),)),
        ("download", (TransferInput(sandbox_id="sbx-1", local_path="a", remote_path="b", transfer_mode="presigned_url"),)),
        ("pause", (SandboxIdInput(sandbox_id="sbx-1"),)),
        ("resume", (SandboxIdInput(sandbox_id="sbx-1"),)),
        ("destroy", (SandboxIdInput(sandbox_id="sbx-1"),)),
        ("status", (SandboxIdInput(sandbox_id="sbx-1"),)),
    ]
    for name, args in cases:
        with pytest.raises(NotImplementedError, match="待核实"):
            getattr(provider, name)(*args)


def test_abstract_method_order_and_spelling_are_frozen():
    # 方法的定义顺序与拼写是评审时要核对的内容：与规格逐字一致，顺序也一致。
    declared = [
        name
        for name, value in vars(SandboxProvider).items()
        if getattr(value, "__isabstractmethod__", False)
    ]
    assert declared == [
        "assert_trial_environment",
        "create",
        "exec",
        "upload",
        "download",
        "pause",
        "resume",
        "destroy",
        "status",
    ]


def test_every_abstract_method_docstring_carries_todo_note():
    # 每个方法的 docstring 都必须带上"待核实"说明，防止后来人把内部方法名
    # 当成厂商 SDK 的真实方法名。
    for name in SandboxProvider.__abstractmethods__:
        doc = inspect.getdoc(getattr(SandboxProvider, name))
        assert doc, f"{name} 缺少 docstring"
        assert "待核实" in doc
