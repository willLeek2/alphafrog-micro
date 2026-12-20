"""沙箱提供方的统一接口与输入输出数据类。

重要约定：这里的方法名（create/exec/upload/…）是试验内部定义的统一词汇，
描述"试验需要沙箱做什么"，不代表任何厂商开发包的真实方法名。开发包已按
阿里云官方文档指定的 `e2b==2.31.0` 核对过真实方法名（2026-12-20，只读签名、
未调用接口，见 `aliyun_agent_sandbox.py` 各方法说明）；阿里云服务端的实际
表现仍待试验环境开通后实测，本文件不预填任何实现细节。

另一个约定：所有实现都必须先通过 assert_trial_environment 才能做真实操作
——试验只允许在打了试验标记的环境里运行，防止这套代码被误用在本机或生产
账号上。每个方法的 docstring 里都重复一句"待核实"（待核实的对象是阿里云
服务端的实际表现），提醒实现者去实测，而不是照着这里的名字想当然。
"""

from __future__ import annotations

import abc
from dataclasses import dataclass
from typing import ClassVar

# 提供方的稳定标识。注册表、命令行 --provider、报告里的 provider 字段都用它。
PROVIDER_ALIYUN_AGENT_SANDBOX = "aliyun_agent_sandbox"


@dataclass
class CreateSandboxInput:
    """创建沙箱的输入。

    image_ref 是沙箱模板（预热模板 ID、别名或自定义镜像引用）。为空时由提供方
    取环境变量 AF_TRIAL_SANDBOX_TEMPLATE（文件同步场景没有 --image，走这条）；
    两者都空提供方直接报错——开发包对空模板会退回默认名 base，阿里云一侧没有
    这个模板，不能让空值落到开发包。
    """

    image_ref: str | None
    region: str
    timeout_seconds: int


@dataclass
class SandboxHandle:
    """创建成功后的沙箱句柄：后续所有操作都通过 sandbox_id 找到对应沙箱。"""

    sandbox_id: str
    provider: str
    region: str
    created_at: str


@dataclass
class ExecInput:
    """在沙箱里执行一条命令的输入。command 是参数列表（不做 shell 拼接）。"""

    sandbox_id: str
    command: list[str]
    timeout_seconds: int


@dataclass
class ExecResult:
    """命令执行结果。exit_code/stderr 用于判定成败；内容可能是测试数据，不入报告。"""

    exit_code: int
    stdout: str
    stderr: str
    duration_ms: int


@dataclass
class TransferInput:
    """文件传输输入。transfer_mode 取值 native_api 或 presigned_url（临时签名链接）。"""

    sandbox_id: str
    local_path: str
    remote_path: str
    transfer_mode: str


@dataclass
class TransferResult:
    """文件传输结果。sha256 用于往返一致率校验；size_bytes 是实际传输字节数。"""

    sha256: str | None
    size_bytes: int | None
    duration_ms: int


@dataclass
class SandboxIdInput:
    """只需要沙箱 ID 的操作（暂停/恢复/销毁/查状态）共用这个输入。"""

    sandbox_id: str


@dataclass
class SandboxStatus:
    """沙箱当前状态。state 用提供方原始状态字符串；raw 保留原始返回字段备查。"""

    state: str
    raw: dict


class SandboxProvider(abc.ABC):
    """沙箱提供方抽象基类。方法顺序固定，便于评审时逐项对照。"""

    name: ClassVar[str] = "base"

    @abc.abstractmethod
    def assert_trial_environment(self) -> None:
        """守卫：确认当前环境允许执行试验操作（试验标记、试验账号白名单等）。

        必须在 create/destroy 等任何真实动作之前调用；不通过就抛
        TrialEnvironmentError，什么都不做。
        待核实：阿里云服务端的实际表现仍待试验环境开通后实测——接入点地域
        与账号允许列表怎么核对、钥匙怎么传给开发包。开发包按阿里云官方文档
        指定的 `e2b==2.31.0` 核对过真实配置面（api_url / domain / api_key 等
        参数，2026-12-20 只读签名、未调用接口，见 `aliyun_agent_sandbox.py`
        各方法说明）；骨架阶段只用环境变量标记占位。
        """

    @abc.abstractmethod
    def create(self, spec: CreateSandboxInput) -> SandboxHandle:
        """新建一个沙箱实例，返回句柄。

        冷启动试验用它测量"从发起到可用"的耗时（预热模板、暂停恢复、无缓存
        首次新建三种 case 都走这里）；并发配额试验用它一次性发起批量创建。
        timeout_seconds 到期应视为失败而不是无限等待。
        待核实：阿里云服务端的实际表现仍待试验环境开通后实测。开发包按阿里云
        官方文档指定的 `e2b==2.31.0` 核对过真实方法名（2026-12-20，只读签名、
        未调用接口，见 `aliyun_agent_sandbox.py` 各方法说明）。
        """

    @abc.abstractmethod
    def exec(self, spec: ExecInput) -> ExecResult:
        """在沙箱内执行命令，返回退出码与输出。

        文件同步与失败恢复试验需要它在沙箱里生成校验文件、触发退出；耗时
        计入 duration_ms，供报告统计。
        待核实：阿里云服务端的实际表现仍待试验环境开通后实测。开发包按阿里云
        官方文档指定的 `e2b==2.31.0` 核对过真实方法名（2026-12-20，只读签名、
        未调用接口，见 `aliyun_agent_sandbox.py` 各方法说明）。
        """

    @abc.abstractmethod
    def upload(self, spec: TransferInput) -> TransferResult:
        """把本地文件传进沙箱，返回传输耗时与 sha256。

        文件同步试验的 upload 方向；50 兆字节档要支持 presigned_url（对象
        存储临时签名链接流式传输）通道，1 兆字节档走 native_api。
        待核实：阿里云服务端的实际表现仍待试验环境开通后实测。开发包按阿里云
        官方文档指定的 `e2b==2.31.0` 核对过真实方法名（2026-12-20，只读签名、
        未调用接口，见 `aliyun_agent_sandbox.py` 各方法说明）。
        """

    @abc.abstractmethod
    def download(self, spec: TransferInput) -> TransferResult:
        """把沙箱内文件取回本地，返回传输耗时与 sha256。

        与 upload 同 round_index 配对，两次 sha256 一致才算"往返校验一致"；
        50 兆字节档同样要支持 presigned_url 通道。
        待核实：阿里云服务端的实际表现仍待试验环境开通后实测。开发包按阿里云
        官方文档指定的 `e2b==2.31.0` 核对过真实方法名（2026-12-20，只读签名、
        未调用接口，见 `aliyun_agent_sandbox.py` 各方法说明）。
        """

    @abc.abstractmethod
    def pause(self, spec: SandboxIdInput) -> None:
        """显式暂停（深休眠）一个沙箱。

        成本试验用它验证"等待时段暂停能不能省钱"；冷启动试验用它构造
        pause_resume 场景。暂停必须是显式动作，不能依赖平台自动回收。
        待核实：阿里云服务端的实际表现仍待试验环境开通后实测。开发包按阿里云
        官方文档指定的 `e2b==2.31.0` 核对过真实方法名（2026-12-20，只读签名、
        未调用接口，见 `aliyun_agent_sandbox.py` 各方法说明）。
        """

    @abc.abstractmethod
    def resume(self, spec: SandboxIdInput) -> SandboxHandle:
        """恢复一个已暂停的沙箱，返回句柄。

        冷启动试验的 pause_resume 场景在这里计时；恢复后的沙箱必须能继续
        exec 和传输，否则视为恢复失败。
        待核实：阿里云服务端的实际表现仍待试验环境开通后实测。开发包按阿里云
        官方文档指定的 `e2b==2.31.0` 核对过真实方法名（2026-12-20，只读签名、
        未调用接口，见 `aliyun_agent_sandbox.py` 各方法说明）。
        """

    @abc.abstractmethod
    def destroy(self, spec: SandboxIdInput) -> None:
        """销毁沙箱并释放对应资源。

        试验参数 max_instance_ttl_seconds 到期后必须调用它作为最后一道保护，防止测试
        实例泄漏持续计费；对已经不存在的沙箱应幂等成功。
        待核实：阿里云服务端的实际表现仍待试验环境开通后实测。开发包按阿里云
        官方文档指定的 `e2b==2.31.0` 核对过真实方法名（2026-12-20，只读签名、
        未调用接口，见 `aliyun_agent_sandbox.py` 各方法说明）。
        """

    @abc.abstractmethod
    def status(self, spec: SandboxIdInput) -> SandboxStatus:
        """查询沙箱当前状态。

        失败恢复试验用它确认强杀后的状态；并发试验用它统计实际同时存活的
        实例峰值（peak_created）。
        待核实：阿里云服务端的实际表现仍待试验环境开通后实测。开发包按阿里云
        官方文档指定的 `e2b==2.31.0` 核对过真实方法名（2026-12-20，只读签名、
        未调用接口，见 `aliyun_agent_sandbox.py` 各方法说明）。
        """
