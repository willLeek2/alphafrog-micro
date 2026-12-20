"""沙箱提供方（provider）抽象层。

试验要对比"本地 Docker 沙箱"和"云沙箱"，所以把沙箱操作抽象成统一接口：
创建、执行、上传、下载、暂停、恢复、销毁、查询状态。当前只登记了
aliyun_agent_sandbox 这一个提供方（本地 Docker 不进试验，因为试验的目的
就是评估替换它）。

注意：接口方法名是我们自己定的试验内部词汇，不是任何厂商开发包的方法名。
开发包已按阿里云官方文档指定的 `e2b==2.31.0` 核对过真实方法名（2026-12-20，
只读签名、未调用接口，见 `aliyun_agent_sandbox.py` 各方法说明）；阿里云服务
端的实际表现仍待试验环境开通后实测，所有实现处都标了"待核实"。
"""

from trials.providers.base import (
    PROVIDER_ALIYUN_AGENT_SANDBOX,
    CreateSandboxInput,
    ExecInput,
    ExecResult,
    SandboxHandle,
    SandboxIdInput,
    SandboxProvider,
    SandboxStatus,
    TransferInput,
    TransferResult,
)
from trials.providers.registry import PROVIDERS, get_provider

__all__ = [
    "PROVIDER_ALIYUN_AGENT_SANDBOX",
    "PROVIDERS",
    "get_provider",
    "SandboxProvider",
    "CreateSandboxInput",
    "SandboxHandle",
    "ExecInput",
    "ExecResult",
    "TransferInput",
    "TransferResult",
    "SandboxIdInput",
    "SandboxStatus",
]
