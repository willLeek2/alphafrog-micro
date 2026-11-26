"""容器的创建参数：一次任务的容器用什么镜像、以什么用户运行、带哪些加固限制，只在这里决定。

`build_session_kwargs` 是纯函数，不碰 Docker，返回交给 llm-sandbox `SandboxSession` 的全部参数。
其中 `runtime_configs` 这一项会被 llm-sandbox 原样转给 docker SDK 的 `containers.create(...)`，
所以它的键就是 docker 的创建参数（已对照 llm_sandbox 0.3.33 源码 `llm_sandbox/docker.py` 的 `open()`）。
执行器主干不拼这些参数，只调用 `open_task_container`。
"""

from __future__ import annotations

from typing import Any, Dict

from ..config import SandboxConfig
from .containers import SANDBOX_WORKER_LABELS, WorkspaceMount


class ConfigurationError(RuntimeError):
    """Raised when SandboxConfig violates a finance-methodspec-v5 invariant."""


def validate_dynamic_install_safety(config: SandboxConfig) -> None:
    """Spec §8 L1019 + codex (A) plan 2026-08-08 23:06 safety invariant.

    finance-methodspec-v5 enforces ``container_max_concurrency == 1`` for
    every config (regardless of skip_environment_setup). D15 §4.2 (Scenario B)
    removed the per-task write of AF_TASK_* into the SHARED global
    ``/sandbox/sitecustomize.py``: those vars now travel inside the
    task-local wrapper-input.json and the wrapper injects them per-child via
    Popen(env=...). That eliminates the sitecustomize race as a concurrency
    blocker. The cmc==1 invariant STILL holds, now driven solely by the
    dynamic-install venv race described below — lifting cmc>1 is gated by
    S3B-04 and out of scope for D15.

    Dynamic install (skip_environment_setup=False) mutates the shared venv
    via ``session.install()``: a second task in the same container would
    read an environment captured before the previous task's install while
    the container's actual venv had already been mutated. To prevent that
    drift, exactly one task per container. Raise ``ConfigurationError``
    (with a stable code) if the invariant is violated. Callers that mutate
    config dynamically (Nacos hot-reload, etc.) MUST re-run this check
    before accepting the new config; failing closed prevents silent
    throughput drift that would corrupt environment identity under the
    surface.

    codex 2026-08-08 23:16 (bc11e841 item 2): the original plan only
    enforced this for skip_environment_setup=False; the per-task bootstrap
    race (now eliminated by D15 §4.2) required extending it to all configs.
    The cmc==1 rule continues to apply to ALL SandboxConfig instances
    because of the venv mutation race alone.
    """
    if config.container_max_concurrency != 1:
        raise ConfigurationError(
            "CONTAINER_MAX_CONCURRENCY_REQUIRES_ONE: "
            f"container_max_concurrency={config.container_max_concurrency} "
            "is not allowed. Dynamic install (skip_environment_setup=False) "
            "mutates the shared venv via session.install(); a second task "
            "in the same container would read a stale environmentId while "
            "the container's venv had already been mutated. (D15 §4.2 "
            "removed the historical sitecustomize.py race as a concurrency "
            "blocker; lifting cmc>1 is gated by S3B-04 and remains out of "
            "scope.) Both invariants collapse to: one task per container "
            "at a time."
        )


def build_session_kwargs(
    config: SandboxConfig,
    *,
    execution_timeout: float | None = None,
    memory_limit_bytes: int | None = None,
    container_labels: Dict[str, str] | None = None,
    workspace_mount: WorkspaceMount | None = None,
) -> Dict[str, Any]:
    """返回创建一次任务的容器要交给 `SandboxSession(**kwargs)` 的全部参数。

    container_labels 叠在固定的服务标签之上（任务与容器身份）；workspace_mount 给出时，
    它的宿主机目录以读写方式挂到容器里的固定路径。memory_limit_bytes 是按资源类别
    定好的单任务内存上限；不给就退回配置里的全局上限。
    """
    validate_dynamic_install_safety(config)
    if not config.skip_environment_setup:
        # Non-root contract (grace review on 874b77ad): llm-sandbox 0.3.33's
        # session.open() environment_setup() path calls _ensure_ownership,
        # which execs `chown -R` AS ROOT — and the image's
        # /sandbox/.sandbox-venv + .sandbox-pip-cache are build-time
        # root-owned, so dynamic install cannot work as uid 10000 either.
        # Dynamic install stays supported only with the historical root
        # container, which this configuration no longer creates.
        raise ValueError(
            "AF_SANDBOX_SKIP_ENVIRONMENT_SETUP=false is incompatible with "
            "the non-root sandbox container (llm-sandbox environment_setup "
            "execs chown as root and the baked venv is root-owned); the "
            "supported non-root mode is skip_environment_setup=true"
        )
    effective_memory_limit: int | str = memory_limit_bytes or config.memory_limit
    session_labels = dict(SANDBOX_WORKER_LABELS)
    if container_labels:
        session_labels.update(container_labels)
    runtime_configs: Dict[str, Any] = {
        "mem_limit": effective_memory_limit,
        "memswap_limit": effective_memory_limit if memory_limit_bytes else config.memswap_limit,
        "labels": session_labels,
        # 260817 non-root simplification (frog 9dab5e2d): the container is
        # CREATED as the unprivileged user (docker --user semantics).  The
        # user is resolved by the container runtime against the runtime
        # image's passwd database (alphafrog-sandbox = uid 10000/gid 10001).
        # Nothing inside the container ever runs as root, which replaced the
        # old wrapper-side privilege-drop machinery wholesale.
        "user": config.container_user,
        # Container-boundary replacements for the two child-side protections
        # the old drop chain enforced (grace review: non-root uid alone does
        # not provide them — setuid/file-capability binaries in the image
        # would remain an escalation path):
        #   * no-new-privileges  == the old PR_SET_NO_NEW_PRIVS, now applied
        #     to EVERY process in the container at the kernel level;
        #   * cap_drop ALL       == the old explicit capset(empty), now the
        #     container's bounding+effective sets start empty.
        # Hardcoded on purpose: these are the contract, not deploy knobs —
        # no environment variable may turn them off.
        "security_opt": ["no-new-privileges:true"],
        "cap_drop": ["ALL"],
        # 260808-finance-methodspec-v5 work package D: contract with package
        # B/C (ccqwen). The Python finance library reads environmentId from
        # the read-only task environment file; the file path is communicated
        # to user code via this env var, set at container creation so all
        # child processes inherit it. The file itself is written by the
        # executor right after the container is opened.
        "environment": [
            f"AF_RUNTIME_ENVIRONMENT_FILE={config.workdir.rstrip('/')}/runtime-environment.json",
        ],
    }
    if workspace_mount is not None:
        # 工作区任务每次都把同一个宿主机目录挂到容器里的固定路径，任务之间文件可见。
        runtime_configs["volumes"] = {
            workspace_mount.host_dir: {
                "bind": workspace_mount.container_path,
                "mode": "rw",
            }
        }
    if config.container_network_disabled:
        # 网络策略开关：打开即创建成断网容器（docker 的 NetworkDisabled）。
        # 本轮只预留，默认关闭、保持现状；启用留给后续安全专项。
        runtime_configs["network_disabled"] = True
    return {
        "lang": "python",
        "image": config.sandbox_image,
        "backend": config.docker_backend,
        "runtime_configs": runtime_configs,
        "workdir": config.workdir,
        "execution_timeout": execution_timeout or config.execution_timeout_seconds,
        "skip_environment_setup": config.skip_environment_setup,
    }
