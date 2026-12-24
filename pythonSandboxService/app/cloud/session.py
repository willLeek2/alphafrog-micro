"""云沙箱会话：与本地 ``llm_sandbox.SandboxSession`` 同形的对象。

``sandbox_runner.run_in_open_session`` 只通过 ``session`` 与执行环境交互：
``execute_command``、``install``，以及 ``container_copy.copy_file_to_container``
里的文件拷贝。这里实现前两个，并提供 ``copy_file_to_remote`` 钩子供拷贝函数
调用；``run`` 在生产任务里不会被调用（有输出上限的任务都走限流执行包装器），
所以明确抛错而不是悄悄支持。

命令以非特权执行用户身份运行（``user`` 参数），与本地容器一致；只有执行器
在初始化阶段临时把 ``command_user`` 切成 ``root`` 去建用户、改属主。

命令超时分三层：运行限流执行包装器的那条命令用任务级的长超时；``pip install``
用中等超时；其余控制命令（建目录、清理、写取消标记等）用短超时。开发包默认
60 秒就把命令杀掉，所以每一层都显式传 ``timeout`` 与 ``request_timeout``。
"""

from __future__ import annotations

import logging
import shlex
from dataclasses import dataclass
from pathlib import Path

from ..providers.aliyun import AliyunSandboxClient, CloudSandboxError

logger = logging.getLogger(__name__)

# 运行限流执行包装器的命令的等待上限。用户脚本由包装器自己控制超时，这里的值
# 只需要比任何任务超时都长，否则开发包会在 60 秒默认值处把包装器杀掉。
DEFAULT_COMMAND_TIMEOUT_SECONDS = 3 * 3600

# 普通控制命令（建目录、建用户、清理、写取消标记、读产物等）的等待上限。
DEFAULT_CONTROL_TIMEOUT_SECONDS = 120

# ``pip install --user`` 的等待上限：大包（pandas、matplotlib 一类）安装要几分钟。
DEFAULT_INSTALL_TIMEOUT_SECONDS = 900

# 开发包请求超时相对命令超时的余量，让命令超时异常先于 HTTP 超时出现。
REQUEST_TIMEOUT_MARGIN_SECONDS = 30

# 包装器命令的识别特征：sandbox_runner 用 ``python -m app.bounded_exec_wrapper`` 启动它。
WRAPPER_COMMAND_MARKER = "-m app.bounded_exec_wrapper"


@dataclass(frozen=True)
class CommandOutput:
    """``llm_sandbox`` 的 ``ConsoleOutput`` 同形对象（退出码、标准输出、标准错误）。"""

    exit_code: int
    stdout: str
    stderr: str


class CloudSession:
    def __init__(
        self,
        client: AliyunSandboxClient,
        handle,
        *,
        sandbox_id: str,
        command_user: str | None,
        command_timeout_seconds: float = DEFAULT_COMMAND_TIMEOUT_SECONDS,
        control_timeout_seconds: float = DEFAULT_CONTROL_TIMEOUT_SECONDS,
        install_timeout_seconds: float = DEFAULT_INSTALL_TIMEOUT_SECONDS,
    ) -> None:
        self._client = client
        self.handle = handle  # 开发包的沙箱句柄，执行器直接用它传文件
        self.container_id = sandbox_id  # get_session_container_id() 读这个属性
        self.command_user = command_user
        self.command_timeout_seconds = command_timeout_seconds
        self.control_timeout_seconds = control_timeout_seconds
        self.install_timeout_seconds = install_timeout_seconds
        # 执行器在初始化时探测并填上；sandbox_runner 的 _resolve_wrapper_interpreter
        # 先看这个属性决定包装器用哪个解释器（云沙箱没有本地镜像那种预装的虚拟环境，
        # ``python`` 也未必在 PATH 里）。名字刻意不与 llm-sandbox 的
        # ``python_executable_path`` 相同：那个属性在本地会话上恒为虚拟环境路径。
        self.probed_python_executable: str | None = None
        self.closed = False

    # ------------------------------------------------------------------
    # session protocol
    # ------------------------------------------------------------------
    @property
    def sandbox_id(self) -> str:
        return self.container_id

    def open(self) -> "CloudSession":
        return self

    def close(self) -> None:
        """No-op here: the executor owns the sandbox lifecycle and kills it."""
        self.closed = True

    def execute_command(self, command: str, workdir: str | None = None) -> CommandOutput:
        timeout = (
            self.command_timeout_seconds
            if WRAPPER_COMMAND_MARKER in command
            else self.control_timeout_seconds
        )
        request_timeout = timeout + REQUEST_TIMEOUT_MARGIN_SECONDS
        outcome = self._client.run_command(
            self.handle,
            command,
            cwd=workdir,
            user=self.command_user,
            timeout=timeout,
            request_timeout=request_timeout,
        )
        return CommandOutput(exit_code=outcome.exit_code, stdout=outcome.stdout, stderr=outcome.stderr)

    def install(self, libraries) -> None:
        """Install packages into the executing user's site-packages.

        与本地 ``session.install`` 不同，云端没有镜像内的共享虚拟环境可改，
        装到执行用户的 ``--user`` 目录；任务沙箱用完即销毁，不会污染别的任务。
        用初始化时探测到的解释器，与包装器用的是同一个。
        """
        libs = [str(lib).strip() for lib in (libraries or []) if str(lib).strip()]
        if not libs:
            return
        interpreter = self.probed_python_executable or "python"
        command = shlex.join([interpreter, "-m", "pip", "install", "--user", "--disable-pip-version-check", *libs])
        outcome = self._client.run_command(
            self.handle,
            command,
            user=self.command_user,
            timeout=self.install_timeout_seconds,
            request_timeout=self.install_timeout_seconds + REQUEST_TIMEOUT_MARGIN_SECONDS,
        )
        output = CommandOutput(exit_code=outcome.exit_code, stdout=outcome.stdout, stderr=outcome.stderr)
        if output.exit_code != 0:
            raise CloudSandboxError(
                f"pip install failed in sandbox {self.container_id}: "
                f"exit_code={output.exit_code} stderr={(output.stderr or '')[:512]!r}"
            )

    def run(self, code, libraries=None, timeout=None):  # noqa: D401 - protocol stub
        raise NotImplementedError(
            "CloudSession.run() is not supported: cloud tasks must go through the "
            "bounded exec wrapper (effective_output_limits must be set)"
        )

    # ------------------------------------------------------------------
    # file copy hook (container_copy.copy_file_to_container checks for it)
    # ------------------------------------------------------------------
    def copy_file_to_remote(self, source: Path, dest_path: str) -> None:
        """Replace ``dest_path`` in the sandbox with the local file's bytes."""
        self._client.write_file(self.handle, dest_path, Path(source).read_bytes(), user=self.command_user)
