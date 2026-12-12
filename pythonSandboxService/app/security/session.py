"""一次任务的容器：创建、打开后的核验、销毁，都在 `TaskContainer` 这一个对象上。

每个任务一个新容器，跑完就销毁。执行器主干只做两件事：`open_task_container(...)` 拿到对象，
用它的 `session` 跑任务，最后在 `finally` 里调 `close(task_result=...)`。
创建参数来自 `hardening.build_session_kwargs`；容器打开后立刻活核验实际运行身份，
任何一步失败都先把刚起的容器关掉再把异常抛出去——调用方拿不到这个会话，不关就是漏一个容器。
"""

from __future__ import annotations

import logging
import os
from pathlib import Path
from typing import Dict

from llm_sandbox import SandboxSession

from ..config import SandboxConfig
from . import container_copy
from .containers import WorkspaceMount, verify_completed_task_container
from .hardening import build_session_kwargs

logger = logging.getLogger(__name__)

# Fixed uid/gid of the unprivileged task user baked into the runtime image
# (config.container_user "alphafrog-sandbox"); the persistent directory is
# owned by it so task containers can write.
PERSISTENT_WORKSPACE_UID = 10000
PERSISTENT_WORKSPACE_GID = 10001


def _prepare_persistent_workspace_dir(host_dir: str) -> None:
    """Materialize the workspace directory BEFORE the container exists.

    Docker auto-creates a missing bind source as root, which the uid-10000
    task user could not write; the service creates it instead with the
    fixed task-user ownership. The ownership change is best-effort (a
    less-privileged service logs and continues) — the in-container write
    probe is the authoritative gate either way: if the directory is not
    writable by the task user, no child starts.
    """
    directory = Path(host_dir)
    directory.mkdir(parents=True, exist_ok=True)
    try:
        os.chown(directory, PERSISTENT_WORKSPACE_UID, PERSISTENT_WORKSPACE_GID)
    except OSError as error:
        logger.warning(
            "WORKSPACE_CHOWN_SKIPPED dir=%s error=%s (write probe decides)",
            host_dir, error,
        )
    os.chmod(directory, 0o755)


def get_session_container_id(session: SandboxSession) -> str:
    """Best-effort container id extraction across llm-sandbox versions."""
    for attr in ("container_id", "_container_id"):
        value = getattr(session, attr, None)
        if value:
            return str(value)
    container = getattr(session, "container", None) or getattr(session, "_container", None)
    if container is not None:
        value = getattr(container, "id", None) or getattr(container, "short_id", None)
        if value:
            return str(value)
    return "unknown"


class TaskContainer:
    """一次任务的容器。`open()` 创建并核验，`close()` 核验后销毁并再核验。"""

    def __init__(
        self,
        config: SandboxConfig,
        *,
        task_id: str,
        workspace_mount: WorkspaceMount | None = None,
        execution_timeout: float | None = None,
        memory_limit_bytes: int | None = None,
    ) -> None:
        self.config = config
        self.task_id = task_id
        self.workspace_mount = workspace_mount
        self.execution_timeout = execution_timeout
        self.memory_limit_bytes = memory_limit_bytes
        self.session: SandboxSession | None = None
        self.container_id: str = "unknown"

    def open(self) -> "TaskContainer":
        """创建容器会话并活核验实际运行身份。失败时关闭刚起的容器再抛。"""
        mount = self.workspace_mount
        if mount is not None:
            # 容器出现之前宿主机目录必须已存在、且归任务用户所有（docker 会把缺失的挂载源建给 root）。
            _prepare_persistent_workspace_dir(mount.host_dir)
        session = SandboxSession(
            **build_session_kwargs(
                self.config,
                execution_timeout=self.execution_timeout,
                memory_limit_bytes=self.memory_limit_bytes,
                container_labels=mount.labels if mount is not None else None,
                workspace_mount=mount,
            )
        )
        session.open()
        # Non-root contract, checked at runtime: the container's
        # LIVE identity is verified against the configured user (uid/gid 0
        # rejected, numeric specs matched exactly), so "the container runs as
        # the unprivileged user it was created with" is a checked fact rather
        # than a config assumption.  The creation parameters themselves are
        # the enforcement point for "no root process ever starts in this
        # container" (non-root --user, no-new-privileges, cap_drop ALL — see
        # hardening.build_session_kwargs), and production code never calls the
        # library's root paths (copy_to_runtime / environment_setup).  ANY
        # failure in this post-open step closes the just-started container
        # before re-raising — the caller cannot reach this local session, so
        # leaking it here would leak a Docker container.
        try:
            container_copy.verify_container_identity(session, self.config.container_user)
        except BaseException:
            try:
                session.close()
            except Exception as close_error:  # noqa: BLE001 - best-effort cleanup
                logger.warning(
                    "SANDBOX_SESSION_CLOSE_FAILED after non-root contract "
                    "failure: %s", close_error,
                )
            raise
        self.session = session
        self.container_id = get_session_container_id(session)
        return self

    def close(self, *, task_result: Dict | None) -> bool:
        """销毁容器，返回「带工作区的任务是否可以继续使用这个工作区」。

        task_result 是任务主体的结果；None 表示主体没跑出结果（异常退出）。
        带工作区的任务在脚本安全跑完时，关闭前先核验一次容器身份与非 OOM 状态，
        关闭后再核验一次（已停止或已不存在）；三次都成立才允许继续使用工作区。
        关闭失败：主体已有结果时只取消继续资格并记日志，主体没有结果时直接抛出。
        不带工作区的任务一律返回 False。
        """
        session = self.session
        if session is None:
            return False
        mount = self.workspace_mount
        identity_verified = False
        if (
            mount is not None
            and task_result is not None
            and task_result.get("workspace_script_completed_safely") is True
        ):
            identity_verified = verify_completed_task_container(self.container_id, mount.labels)
        close_ok = True
        try:
            session.close()
        except Exception as error:
            # 脚本已完成时保留真实结果；关闭失败只取消工作区继续资格。
            if task_result is None or mount is None:
                raise
            close_ok = False
            logger.warning(
                "WORKSPACE_TASK_CONTAINER_CLOSE_FAILED task=%s container=%s error=%s",
                self.task_id, self.container_id, error,
            )
        if task_result is None:
            return False
        safe_to_continue = (
            close_ok
            and identity_verified
            and mount is not None
            and verify_completed_task_container(
                self.container_id, mount.labels, after_close=True,
            )
        )
        if safe_to_continue:
            logger.info(
                "WORKSPACE_TASK_SAFE_TO_CONTINUE task=%s container=%s",
                self.task_id, self.container_id,
            )
        return safe_to_continue


def open_task_container(
    config: SandboxConfig,
    *,
    task_id: str,
    workspace_mount: WorkspaceMount | None = None,
    execution_timeout: float | None = None,
    memory_limit_bytes: int | None = None,
) -> TaskContainer:
    """创建并打开一次任务的容器；返回的对象由调用方在任务结束后 `close`。"""
    return TaskContainer(
        config,
        task_id=task_id,
        workspace_mount=workspace_mount,
        execution_timeout=execution_timeout,
        memory_limit_bytes=memory_limit_bytes,
    ).open()
