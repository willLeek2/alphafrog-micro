"""阿里云 Agent Sandbox 提供方：对 e2b 兼容开发包（``e2b`` 2.31.0）的薄封装。

只做三件事：
1. 把钥匙、地域接口地址按参数显式传给开发包，不让它自己读环境变量；
2. 把开发包的异常统一包装成 :class:`CloudSandboxError`，包装前把消息里的钥匙替换掉，
   并且不把原始异常挂在 ``__cause__`` 上，避免日志链路把钥匙带出去；
3. 把「命令以非零退出码结束」这种正常结果从异常还原成返回值（开发包对非零退出
   直接抛 ``CommandExitException``），与本地会话的 ``ConsoleOutput`` 语义对齐。

开发包在本模块首次使用时才导入：没有安装 ``e2b`` 的环境（例如只做本地 Docker 的
旧部署）仍然可以启动服务，只是云端执行不可用。
"""

from __future__ import annotations

import logging
from dataclasses import dataclass
from typing import Any

from ..cloud.settings import TRANSFER_REQUEST_TIMEOUT_SECONDS, CloudSettings

logger = logging.getLogger(__name__)


class CloudSandboxError(RuntimeError):
    """云端调用失败。消息已经脱敏，可以安全地写日志。"""


@dataclass(frozen=True)
class CommandOutcome:
    """一条命令的执行结果；退出码非零也是正常返回，不算异常。"""

    exit_code: int
    stdout: str
    stderr: str


@dataclass(frozen=True)
class RemoteEntry:
    """云沙箱里的一个目录项。"""

    name: str
    path: str
    is_dir: bool
    size: int


def redact(text: str, *secrets: str) -> str:
    """把文本里出现的每个秘密值替换成 ``***``。"""
    for secret in secrets:
        if secret:
            text = text.replace(secret, "***")
    return text


def _describe(exc: BaseException, *secrets: str) -> str:
    return redact(f"{type(exc).__name__}: {exc}", *secrets)


class AliyunSandboxClient:
    """同步客户端。``sandbox_cls`` 只为单元测试注入替身，生产留空。"""

    def __init__(self, settings: CloudSettings, sandbox_cls: Any = None) -> None:
        self._settings = settings
        self._sandbox_cls = sandbox_cls

    # ------------------------------------------------------------------
    # helpers
    # ------------------------------------------------------------------
    def _api(self) -> dict[str, str]:
        return {
            "api_key": self._settings.api_key,
            "api_url": self._settings.api_url,
            "domain": self._settings.domain,
        }

    def _sdk(self) -> Any:
        if self._sandbox_cls is None:
            from e2b import Sandbox  # 延迟导入：没有安装开发包的环境仍能启动服务

            self._sandbox_cls = Sandbox
        return self._sandbox_cls

    def _wrap(self, exc: BaseException, action: str) -> CloudSandboxError:
        message = f"{action} failed: {_describe(exc, self._settings.api_key)}"
        return CloudSandboxError(message)

    # ------------------------------------------------------------------
    # lifecycle
    # ------------------------------------------------------------------
    def create(
        self,
        *,
        timeout_seconds: int,
        metadata: dict[str, str] | None = None,
        envs: dict[str, str] | None = None,
    ) -> Any:
        """Create a sandbox from the configured template and return the SDK handle."""
        try:
            return self._sdk().create(
                template=self._settings.template,
                timeout=timeout_seconds,
                metadata=metadata,
                envs=envs,
                **self._api(),
            )
        except Exception as exc:  # 开发包的异常类型很多，统一在这里包装
            raise self._wrap(exc, "Sandbox.create") from None

    def connect(self, sandbox_id: str, *, timeout_seconds: int) -> Any:
        try:
            return self._sdk().connect(sandbox_id, timeout=timeout_seconds, **self._api())
        except Exception as exc:
            raise self._wrap(exc, f"Sandbox.connect({sandbox_id})") from None

    def kill(self, sandbox_id: str) -> bool:
        """Kill a sandbox. Returns False when it no longer exists; never raises."""
        try:
            return bool(self._sdk().kill(sandbox_id, **self._api()))
        except Exception as exc:
            logger.warning("CLOUD_SANDBOX_KILL_FAILED sandbox_id=%s error=%s", sandbox_id, _describe(exc, self._settings.api_key))
            return False

    @staticmethod
    def sandbox_id(handle: Any) -> str:
        return str(getattr(handle, "sandbox_id", "") or "")

    # ------------------------------------------------------------------
    # commands
    # ------------------------------------------------------------------
    def run_command(
        self,
        handle: Any,
        command: str,
        *,
        cwd: str | None = None,
        envs: dict[str, str] | None = None,
        user: str | None = None,
        timeout: float | None = 60,
        request_timeout: float | None = None,
    ) -> CommandOutcome:
        """Run one command and return its outcome, including non-zero exits.

        命令超时、网络失败等不是「命令的结果」，仍然抛 :class:`CloudSandboxError`。
        """
        try:
            result = handle.commands.run(
                command,
                cwd=cwd,
                envs=envs,
                user=user,
                timeout=timeout,
                request_timeout=request_timeout,
            )
        except Exception as exc:
            if _is_command_exit(exc):
                return CommandOutcome(
                    exit_code=int(getattr(exc, "exit_code", 1) or 0),
                    stdout=str(getattr(exc, "stdout", "") or ""),
                    stderr=str(getattr(exc, "stderr", "") or ""),
                )
            raise self._wrap(exc, "commands.run") from None
        return CommandOutcome(
            exit_code=int(getattr(result, "exit_code", 0) or 0),
            stdout=str(getattr(result, "stdout", "") or ""),
            stderr=str(getattr(result, "stderr", "") or ""),
        )

    # ------------------------------------------------------------------
    # files
    # ------------------------------------------------------------------
    def write_file(self, handle: Any, path: str, data: bytes, *, user: str | None = None) -> None:
        try:
            handle.files.write(
                path,
                data,
                user=user,
                request_timeout=TRANSFER_REQUEST_TIMEOUT_SECONDS,
            )
        except Exception as exc:
            raise self._wrap(exc, f"files.write({path})") from None

    def read_file(self, handle: Any, path: str, *, user: str | None = None) -> bytes:
        try:
            data = handle.files.read(
                path,
                format="bytes",
                user=user,
                request_timeout=TRANSFER_REQUEST_TIMEOUT_SECONDS,
            )
        except Exception as exc:
            raise self._wrap(exc, f"files.read({path})") from None
        return bytes(data)

    def list_dir(self, handle: Any, path: str, *, user: str | None = None) -> list[RemoteEntry]:
        try:
            entries = handle.files.list(path, depth=1, user=user)
        except Exception as exc:
            raise self._wrap(exc, f"files.list({path})") from None
        result: list[RemoteEntry] = []
        for entry in entries:
            name = str(getattr(entry, "name", "") or "")
            entry_type = str(getattr(entry, "type", "") or "")
            entry_path = str(getattr(entry, "path", "") or "")
            result.append(
                RemoteEntry(
                    name=name,
                    path=entry_path or f"{path.rstrip('/')}/{name}",
                    is_dir=entry_type in ("dir", "directory"),
                    size=int(getattr(entry, "size", 0) or 0),
                )
            )
        return result

    def remove(self, handle: Any, path: str, *, user: str | None = None) -> None:
        try:
            handle.files.remove(path, user=user)
        except Exception as exc:
            raise self._wrap(exc, f"files.remove({path})") from None


def _is_command_exit(exc: BaseException) -> bool:
    """Whether ``exc`` is the SDK's "command exited non-zero" exception.

    按类名与属性形状判断而不直接导入类型：开发包把这个类放在内部模块里，
    导入位置在版本间变过。
    """
    return type(exc).__name__ == "CommandExitException" and all(
        hasattr(exc, name) for name in ("exit_code", "stdout", "stderr")
    )
