"""容器运行与安全包：一次任务的容器怎么创建、以什么身份和限制运行、怎样核验与销毁，都在这个包里。

执行器主干（sandbox_runner.run_in_sandbox）只调用 `open_task_container` 一次拿到 `TaskContainer`，
用它的 `session` 跑任务，结束时调 `close`。容器的创建参数（镜像、非 root 用户、丢弃全部能力位、
禁止提权、内存上限、工作区挂载、网络策略开关）只在 `hardening.build_session_kwargs` 里决定；
容器身份标签、启动清扫、删除前检查、状态读回在 `containers`；非 root 的免 chown 拷贝与
身份活核验在 `container_copy`。
"""
from .container_copy import (
    NonRootContractError,
    copy_file_to_container,
    resolve_container_identity,
    verify_container_identity,
)
from .containers import (
    CONTAINER_PERSISTENT_WORKSPACE_MOUNT,
    SANDBOX_WORKER_LABELS,
    WorkspaceMount,
    classify_workspace_container,
    container_was_oom_killed,
    reconcile_workspace_containers,
    verify_completed_task_container,
    verify_workspace_containers_stopped,
    workspace_has_no_running_containers,
)
from .hardening import ConfigurationError, build_session_kwargs, validate_dynamic_install_safety
from .session import TaskContainer, get_session_container_id, open_task_container

__all__ = [
    "CONTAINER_PERSISTENT_WORKSPACE_MOUNT",
    "SANDBOX_WORKER_LABELS",
    "ConfigurationError",
    "NonRootContractError",
    "TaskContainer",
    "WorkspaceMount",
    "build_session_kwargs",
    "classify_workspace_container",
    "container_was_oom_killed",
    "copy_file_to_container",
    "get_session_container_id",
    "open_task_container",
    "reconcile_workspace_containers",
    "resolve_container_identity",
    "validate_dynamic_install_safety",
    "verify_completed_task_container",
    "verify_container_identity",
    "verify_workspace_containers_stopped",
    "workspace_has_no_running_containers",
]
