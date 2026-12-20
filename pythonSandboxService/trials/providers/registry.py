"""提供方注册表：按名字取实现，拒绝未知名字。

注册表只登记试验要评估的提供方。当前只有 aliyun_agent_sandbox 一个占位
实现；将来加新提供方（例如另一个云厂商或本地对照）在这里登记即可，命令行
--provider 的可选值会随之变化。
"""

from __future__ import annotations

from trials.errors import TrialError
from trials.providers.aliyun_agent_sandbox import AliyunAgentSandboxProvider
from trials.providers.base import SandboxProvider

# 提供方名 → 实现类。名字是稳定标识，报告与原始记录都引用它。
PROVIDERS: dict[str, type[SandboxProvider]] = {
    "aliyun_agent_sandbox": AliyunAgentSandboxProvider,
}


def get_provider(name: str) -> SandboxProvider:
    """按名字实例化提供方；名字不存在时抛 TrialError 并列出允许的名字。"""
    provider_cls = PROVIDERS.get(name)
    if provider_cls is None:
        allowed = ", ".join(sorted(PROVIDERS))
        raise TrialError(f"未知的沙箱提供方：{name}。当前允许的提供方：{allowed}")
    return provider_cls()
