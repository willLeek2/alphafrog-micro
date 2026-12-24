"""阿里云 Agent Sandbox 提供方：对 e2b 兼容开发包（``e2b`` 2.31.0）的薄封装。

只做四件事：
1. 把钥匙、地域接口地址按参数显式传给开发包，不让它自己读环境变量；
2. 把开发包的异常统一包装成 :class:`CloudSandboxError`，包装前把消息里的钥匙替换掉，
   并且不把原始异常挂在 ``__cause__`` 上，避免日志把钥匙带出去；
3. 把「命令以非零退出码结束」这种正常结果从异常还原成返回值（开发包对非零退出
   直接抛 ``CommandExitException``），与本地会话的 ``ConsoleOutput`` 语义对齐；
4. 把 ``files.list`` 返回的目录项整理成 :class:`RemoteEntry`：类型字段是开发包的
   枚举对象（要取 ``.value``），符号链接与管道、套接字、设备文件要单独识别出来，
   调用方只下载常规文件、只递归真实目录。

开发包在本模块首次使用时才导入：没有安装 ``e2b`` 的环境（例如只做本地 Docker 的
旧部署）仍然可以启动服务，只是云端执行不可用。
"""

from __future__ import annotations

import logging
import time
from dataclasses import dataclass
from typing import Any

from ..cloud.settings import TRANSFER_REQUEST_TIMEOUT_SECONDS, CloudSettings

logger = logging.getLogger(__name__)

# 销毁沙箱的尝试次数与间隔。阶段 0 真实运行里，上传被云端拒绝（单文件超过上限）之后
# 紧接着的销毁调用两次都以「连接已断」失败，沙箱只能等云端到期回收；隔几秒再试一次
# 就能成功，所以这里最多试三次。
KILL_MAX_ATTEMPTS = 3
KILL_RETRY_DELAY_SECONDS = 3.0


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
    """云沙箱里的一个目录项。

    ``is_dir`` 与 ``is_regular_file`` 最多只有一个为真：符号链接（无论指向文件还是
    目录）与命名管道、套接字、设备文件两者都是假，调用方据此跳过它们。
    """

    name: str
    path: str
    is_dir: bool
    is_regular_file: bool
    size: int


def redact(text: str, *secrets: str) -> str:
    """把文本里出现的每个秘密值替换成 ``***``。"""
    for secret in secrets:
        if secret:
            text = text.replace(secret, "***")
    return text


def _describe(exc: BaseException, *secrets: str) -> str:
    return redact(f"{type(exc).__name__}: {exc}", *secrets)


# ``files.list`` 权限串（形如 ``rwxr-xr-x``）的首字符：``-`` 常规文件、``d`` 目录，
# 其余都是不该上传下载的特殊条目。沙箱里的守护进程 envd 是 Go 程序，它的
# ``io/fs.FileMode.String()`` 对软链接输出大写 ``L``、套接字 ``S``、设备文件 ``D``、
# 未知非常规文件 ``?``，大小写两套都认；小写 ``d`` 是目录，绝不能加进来。
_SPECIAL_PERMISSION_PREFIXES = ("l", "L", "p", "P", "s", "S", "c", "C", "b", "B", "D", "?")


def classify_entry(entry: Any, listed_dir: str) -> RemoteEntry:
    """把开发包 ``files.list`` 的一个 ``EntryInfo`` 整理成 :class:`RemoteEntry`。

    ``type`` 在 e2b 2.31.0 里是 ``enum.Enum``（``FileType.FILE`` / ``FileType.DIR``），
    ``str()`` 得到的是 ``"FileType.DIR"`` 而不是 ``"dir"``，所以先取 ``.value``。
    符号链接由 ``symlink_target`` 非空或权限串首字符 ``l`` / ``L`` 识别；命名管道、
    套接字、设备文件由权限串首字符识别。开发包没有列出 ``path`` 时按所列目录拼出来。
    """
    name = str(getattr(entry, "name", "") or "")
    raw_type = getattr(entry, "type", None)
    entry_type = str(getattr(raw_type, "value", raw_type) or "").strip().lower()
    entry_path = str(getattr(entry, "path", "") or "")
    permissions = str(getattr(entry, "permissions", "") or "")
    symlink_target = getattr(entry, "symlink_target", None)
    is_symlink = symlink_target is not None or entry_type == "symlink" or permissions[:1] in ("l", "L")
    special = permissions[:1] in _SPECIAL_PERMISSION_PREFIXES
    is_dir = (not is_symlink) and (not special) and entry_type in ("dir", "directory")
    is_regular_file = (not is_symlink) and (not special) and entry_type == "file"
    return RemoteEntry(
        name=name,
        path=entry_path or f"{listed_dir.rstrip('/')}/{name}",
        is_dir=is_dir,
        is_regular_file=is_regular_file,
        size=int(getattr(entry, "size", 0) or 0),
    )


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
        template: str | None = None,
    ) -> Any:
        """Create a sandbox from the configured template and return the SDK handle.

        ``template`` 可以覆盖机器配置里的模板：任务记录里冻结的镜像引用可能比当前
        配置旧，执行器按冻结值传入。``on_timeout="kill"`` 显式写明到期直接销毁，
        不依赖开发包的默认值。
        """
        try:
            return self._sdk().create(
                template=template or self._settings.template,
                timeout=timeout_seconds,
                metadata=metadata,
                envs=envs,
                lifecycle={"on_timeout": "kill"},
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
        """Kill a sandbox. Returns False when it no longer exists or every attempt failed; never raises.

        失败后间隔 :data:`KILL_RETRY_DELAY_SECONDS` 秒重试，最多 :data:`KILL_MAX_ATTEMPTS` 次。
        开发包对「沙箱已经不存在」返回 ``False``：这已经是想要的结果，不再重试，
        只单独记一行日志，让它和「试过几次都没成功」区分开。
        """
        for attempt in range(1, KILL_MAX_ATTEMPTS + 1):
            try:
                killed = bool(self._sdk().kill(sandbox_id, **self._api()))
            except Exception as exc:
                logger.warning(
                    "CLOUD_SANDBOX_KILL_FAILED sandbox_id=%s attempt=%s/%s error=%s",
                    sandbox_id, attempt, KILL_MAX_ATTEMPTS, _describe(exc, self._settings.api_key),
                )
                if attempt < KILL_MAX_ATTEMPTS:
                    time.sleep(KILL_RETRY_DELAY_SECONDS)
                continue
            if not killed:
                logger.info("CLOUD_SANDBOX_KILL_NOT_FOUND sandbox_id=%s attempt=%s", sandbox_id, attempt)
            return killed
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
                    exit_code=_exit_code_of(exc),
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
            entries = handle.files.list(path, depth=1, user=user, request_timeout=TRANSFER_REQUEST_TIMEOUT_SECONDS)
        except Exception as exc:
            raise self._wrap(exc, f"files.list({path})") from None
        return [classify_entry(entry, path) for entry in entries]

    def remove(self, handle: Any, path: str, *, user: str | None = None) -> None:
        try:
            handle.files.remove(path, user=user, request_timeout=TRANSFER_REQUEST_TIMEOUT_SECONDS)
        except Exception as exc:
            raise self._wrap(exc, f"files.remove({path})") from None


def _exit_code_of(exc: BaseException) -> int:
    """``CommandExitException`` 的退出码；缺失或为空按 1（异常中断不是成功）。"""
    raw_code = getattr(exc, "exit_code", None)
    if raw_code is None:
        return 1
    try:
        return int(raw_code) or 1
    except (TypeError, ValueError):
        return 1


def _is_command_exit(exc: BaseException) -> bool:
    """Whether ``exc`` is the SDK's "command exited non-zero" exception.

    按类名与属性形状判断而不直接导入类型：开发包把这个类放在内部模块里，
    导入位置在版本间变过。
    """
    return type(exc).__name__ == "CommandExitException" and all(
        hasattr(exc, name) for name in ("exit_code", "stdout", "stderr")
    )
