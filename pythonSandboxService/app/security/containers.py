"""容器身份与清算：哪些容器是本服务起的、怎样核对身份、怎样停掉删掉、怎样读回状态。

一个任务容器的身份是它创建时写上去的一组标签（com.alphafrog.sandbox.* 前缀）：
存储实例号、任务号、部署标识，工作区任务再加工作区号与代次。服务启动时的清扫、
删除工作区前的检查、任务结束后的核验，都拿这组标签和数据库里的记录比对，
只处置身份完全对得上的容器，其它一律不碰并计数上报。启动清扫对「身份对得上」的
容器（不论本体是否还在运行）还会再查一次数据库里的任务状态与租约（按数据库时钟）：
任务仍在运行且租约有效判在途，不停也不删（蓝绿切换并存时那是旧实例正在执行的
任务，旧实例做任务完成后的关闭核验时可能还要读一个已退出的容器）；查无任务行、
或单个容器的核对查询抛异常，同样不碰并单独计数，且不中断其余容器的处理。
"""

from __future__ import annotations

import logging
import re
from typing import Dict

from ..config import SandboxConfig
from ..runtime_image_verify import build_docker_client
from ..store.contracts import RECLAIM_IN_FLIGHT, RECLAIM_UNTOUCHED

logger = logging.getLogger(__name__)

# Static labels on every task container this service starts. Sweeps list
# containers by the role label; task identity (store instance, task id,
# workspace + generation, deployment) is merged over these at creation.
SANDBOX_WORKER_LABELS = {
    "com.alphafrog.role": "python-sandbox-worker",
    "com.alphafrog.owner": "python-sandbox-service",
}

# Container-absolute mount point of a Run's persistent user directory.
# Deliberately distinct from the per-task control workspace root
# ({config.workspace_root}/{task_id}) so control artifacts and user data can
# never share a tree (the payload contract rejects any nesting).
CONTAINER_PERSISTENT_WORKSPACE_MOUNT = "/sandbox/workspace"


class WorkspaceMount:
    """One persistent workspace's container integration.

    host_dir is the trusted-root-resolved directory the deployment mounts;
    labels carry the full container identity tuple (state-store instance,
    task, workspace + generation, deployment) persisted BEFORE the container
    exists so a sweep can two-way-check records against live containers.
    """

    def __init__(self, host_dir: str, labels: Dict[str, str]) -> None:
        self.host_dir = host_dir
        self.labels = dict(labels)

    @property
    def container_path(self) -> str:
        return CONTAINER_PERSISTENT_WORKSPACE_MOUNT


def classify_workspace_container(labels: Dict[str, str], config, store) -> str:
    """Full-tuple verdict of one live container's labels vs the records.

    Returns "matched" only when EVERY identity element agrees with a
    persisted record in the database: the deployment identity (a
    container explicitly carrying ANOTHER deployment's id is "foreign"
    — never touched; a container whose deployment label is missing or
    empty — including containers carrying only the generic worker
    labels — has an incomplete identity and answers "mismatched"), a
    known task id with a persisted container_identity tuple that
    matches the live labels in BOTH directions, and (for workspace
    tasks) the workspace id and generation recorded on the task's
    request. Unknown tasks, missing identities, tampered or
    wrong-generation labels all answer "mismatched".
    """
    task_id = labels.get("com.alphafrog.sandbox.task-id", "")
    deployment = labels.get("com.alphafrog.sandbox.deployment-id", "")
    # 部署标识标签缺失或值为空串＝身份不全，按「身份不符」上报（与汇总里
    # unlabeled-or-mismatched 的口径一致）：只有通用角色标签的容器走这里。
    if not deployment:
        return "mismatched"
    # 容器对账的实例身份改为部署标识（设计 3.5 节）：状态迁入 PostgreSQL 后
    # 记录跨进程共享，同一次部署内跨进程重启留下的容器也必须能被清扫，所以
    # 不再比对进程级的存储实例号；「store-instance」标签仍随持久化的身份
    # 元组参与下面的双向比对，进程级身份由它间接保证。
    if deployment != config.deployment_id:
        return "foreign"
    if not task_id:
        return "mismatched"
    task = store.get(task_id)
    identity = task.container_identity if task is not None else None
    if (
        task is None
        or not identity
        or any(identity.get(key) != value for key, value in labels.items()
              if key.startswith("com.alphafrog.sandbox."))
    ):
        return "mismatched"
    request = task.request
    if request is not None and request.workspace_id:
        if (
            labels.get("com.alphafrog.sandbox.workspace-id")
            != request.workspace_id
            or labels.get("com.alphafrog.sandbox.workspace-generation")
            != (request.workspace_generation or "")
        ):
            return "mismatched"
    return "matched"


def reconcile_workspace_containers(config: SandboxConfig, store) -> dict:
    """Two-way, identity-checked sweep of leftover task containers.

    Runs at service startup. A container is stopped ONLY when its FULL
    label tuple matches a persisted record in the database — same
    deployment identity (the arbitration key since the store moved to
    PostgreSQL), same task id, and (workspace tasks) the same workspace id
    + generation. Everything else is left untouched and reported: another
    deployment's containers on a shared Docker host, containers carrying
    only the generic worker labels, and containers whose labels were
    tampered with. Docker being unreachable propagates to the caller (the
    service logs an alarm and continues; no workspace is auto-released —
    abandoned RUNNING tasks and their workspaces are handled by the
    lease-expiry sweep).

    A MATCHED container gets one extra read-only database check before it
    is stopped or removed — regardless of whether the container itself is
    still running: while its task is RUNNING with a live lease (decided by
    the database clock, the same clock the renewal and expiry sweeps use),
    the container belongs to a task another instance of THIS deployment is
    still executing (blue-green rolling restart), and an EXITED container
    stays in place too because the old instance may still be running its
    post-completion verification against it — counted as
    "in_flight_left_untouched". A matched container whose task row has
    vanished between classification and the verdict query is left
    untouched as well (counted as "missing_row_left_untouched"), the same
    hands-off answer classification gives for unknown tasks. Terminal
    tasks, RUNNING tasks whose lease is blank or already expired, and
    queued tasks all answer reclaimable, so the crash-restart cleanup
    below keeps working.

    The WHOLE check of one container (classification query + verdict
    query) is exception-isolated: when either query raises, that one
    container is left untouched — counted as
    "check_failed_left_untouched" — and the sweep moves on to the next
    container, so one container's database failure no longer aborts the
    whole round (an unreachable database makes every container take this
    path, which is the accepted degradation). Docker being unreachable
    still propagates to the caller (the service logs an alarm and
    continues; no workspace is auto-released — abandoned RUNNING tasks
    and their workspaces are handled by the lease-expiry sweep).

    Returns counters: stopped (reclaimed) / matched-left-running (stop
    failed) / foreign (another deployment's container) /
    unlabeled-or-mismatched (generic labels, missing or empty deployment
    label, unknown task, tampered labels) / in-flight-left-untouched /
    missing-row-left-untouched / check-failed-left-untouched.
    """
    client = build_docker_client()
    candidates = client.containers.list(
        all=True,
        filters={"label": "com.alphafrog.role=python-sandbox-worker"},
    )
    report = {
        "stopped": 0,
        "matched_left_running": 0,
        "foreign": 0,
        "mismatched": 0,
        "in_flight_left_untouched": 0,
        "missing_row_left_untouched": 0,
        "check_failed_left_untouched": 0,
    }
    for container in candidates:
        labels = container.labels or {}
        task_id = labels.get("com.alphafrog.sandbox.task-id", "")
        # Exception isolation for ONE container's whole check process
        # (classification query + verdict query): a failing query leaves
        # this container untouched and counted, then the sweep continues
        # with the next container instead of failing the entire round.
        try:
            verdict = classify_workspace_container(labels, config, store)
            reclaim = (
                store.container_reclaim_verdict(task_id)
                if verdict == "matched"
                else None
            )
        except Exception as error:  # noqa: BLE001 - check failed = hands off
            logger.error(
                "WORKSPACE_CONTAINER_SWEEP_CHECK_FAILED task=%s"
                " container=%s error=%s",
                task_id, container.id, error,
            )
            report["check_failed_left_untouched"] += 1
            continue
        if verdict == "foreign":
            # Never touch another deployment's container, even when every
            # other label looks familiar.
            report["foreign"] += 1
            continue
        if verdict == "mismatched":
            # Generic labels only (no deployment label), unknown task,
            # identity never persisted, or tampered labels: report and
            # leave the container alone.
            report["mismatched"] += 1
            continue
        # Matched: BOTH hands-off gates run before stop AND remove, for
        # running and exited containers alike — an in-flight task may be
        # executed by another instance (blue-green rolling restart) whose
        # post-completion verification still reads an exited container,
        # and a task row that vanished between the two queries must not
        # turn this container into a reclaim either.
        if reclaim.verdict == RECLAIM_IN_FLIGHT:
            logger.info(
                "WORKSPACE_CONTAINER_SWEEP_IN_FLIGHT task=%s"
                " container=%s status=%s owner=%s lease_expires_at=%s",
                task_id, container.id, container.status,
                reclaim.owner_instance_id, reclaim.lease_expires_at,
            )
            report["in_flight_left_untouched"] += 1
            continue
        if reclaim.verdict == RECLAIM_UNTOUCHED or not reclaim.found:
            logger.warning(
                "WORKSPACE_CONTAINER_SWEEP_ROW_GONE task=%s container=%s",
                task_id, container.id,
            )
            report["missing_row_left_untouched"] += 1
            continue
        # Reclaimable (terminal / blank or expired lease / queued):
        # reclaim exactly as before the in-flight check existed.
        if container.status == "running":
            try:
                container.stop(timeout=10)
            except Exception as error:  # noqa: BLE001 - report and continue
                logger.error(
                    "WORKSPACE_SWEEP_STOP_FAILED container=%s error=%s",
                    container.id, error,
                )
                report["matched_left_running"] += 1
                continue
        try:
            container.remove(force=True)
        except Exception as error:  # noqa: BLE001 - report and continue
            logger.error(
                "WORKSPACE_SWEEP_REMOVE_FAILED container=%s error=%s",
                container.id, error,
            )
        report["stopped"] += 1
    return report


def verify_workspace_containers_stopped(config, store, workspace_id: str) -> bool:
    """Pre-removal container check for the delete flow.

    The directory may only be removed once no LIVE container still binds
    it. Candidates (containers carrying this workspace's id label) are
    judged by the SAME full-tuple verdict as the restart sweep:
    only a container whose labels match a persisted task record of this
    state document two-for-two — instance, deployment, task id, the
    task's persisted container identity, and the task's workspace id +
    generation — is stopped and removed. Unknown task ids, missing or
    tampered identities and wrong generations mean the live container
    cannot be attributed to a record here, so the caller keeps the
    retryable DELETING state instead of deleting the directory blind;
    Docker being unreachable answers False for the same reason.
    """
    try:
        client = build_docker_client()
        candidates = client.containers.list(
            all=False,
            filters={
                "label": [
                    "com.alphafrog.role=python-sandbox-worker",
                    f"com.alphafrog.sandbox.workspace-id={workspace_id}",
                ]
            },
        )
    except Exception as error:  # noqa: BLE001 - unreachable daemon = unchecked
        logger.error(
            "WORKSPACE_DELETE_CONTAINER_CHECK_UNREACHABLE id=%s error=%s",
            workspace_id, error,
        )
        return False
    for container in candidates:
        labels = container.labels or {}
        verdict = classify_workspace_container(labels, config, store)
        if verdict != "matched":
            logger.error(
                "WORKSPACE_DELETE_CONTAINER_%s id=%s container=%s",
                verdict.upper(), workspace_id, container.id,
            )
            return False
        try:
            container.stop(timeout=10)
            container.remove(force=True)
        except Exception as error:  # noqa: BLE001 - stop/remove failed = retry
            logger.error(
                "WORKSPACE_DELETE_CONTAINER_STOP_FAILED id=%s container=%s"
                " error=%s",
                workspace_id, container.id, error,
            )
            return False
    return True


def workspace_has_no_running_containers(config, store, workspace_id: str) -> bool:
    """归档保存前的只读检查：工作区上没有仍在运行的绑定容器时返回 True。

    不停止、不删除任何容器。Docker 不可达时返回 False，调用方按 BUSY 处理。
    config 与 store 与删除前检查使用同一套入参，方便调用方替换回调。
    """
    del config, store
    try:
        client = build_docker_client()
        candidates = client.containers.list(
            all=False,
            filters={
                "label": [
                    "com.alphafrog.role=python-sandbox-worker",
                    f"com.alphafrog.sandbox.workspace-id={workspace_id}",
                ]
            },
        )
    except Exception as error:  # noqa: BLE001 - unreachable daemon = busy
        logger.error(
            "WORKSPACE_PERSIST_CONTAINER_CHECK_UNREACHABLE id=%s error=%s",
            workspace_id, error,
        )
        return False
    for container in candidates:
        logger.info(
            "WORKSPACE_PERSIST_CONTAINER_RUNNING id=%s container=%s",
            workspace_id, getattr(container, "id", ""),
        )
        return False
    return True


def container_was_oom_killed(container_id: str) -> bool:
    """读回一个容器的「被内核因内存超限杀掉」标志；读不到一律按否处理。"""
    if not container_id or container_id == "unknown":
        return False
    client = None
    try:
        import docker

        client = docker.from_env()
        container = client.containers.get(container_id)
        container.reload()
        return bool((container.attrs.get("State") or {}).get("OOMKilled"))
    except Exception:
        return False
    finally:
        if client is not None:
            try:
                client.close()
            except Exception:
                pass


def verify_completed_task_container(
    container_id: str, expected_labels: Dict[str, str], *, after_close: bool = False
) -> bool:
    """只读核验精确旧容器，绝不停止、删除或按工作区搜索其他任务。

    关闭前必须读到完整身份和明确非 OOM 状态；关闭后只接受停止状态
    或 Docker 明确报告该完整 ID 不存在。调用方仅在关闭前核验成功时
    才能把关闭后的不存在作为证据，SDK 吞掉清理异常不影响此检查。
    """
    required = {
        "com.alphafrog.sandbox.store-instance",
        "com.alphafrog.sandbox.task-id",
        "com.alphafrog.sandbox.deployment-id",
        "com.alphafrog.sandbox.workspace-id",
        "com.alphafrog.sandbox.workspace-generation",
    }
    if (
        not re.fullmatch(r"[0-9a-f]{64}", container_id or "")
        or set(expected_labels) != required
        or any(not isinstance(value, str) or not value for value in expected_labels.values())
    ):
        return False
    client = None
    try:
        from docker.errors import NotFound

        client = build_docker_client()
        try:
            container = client.containers.get(container_id)
            container.reload()
        except NotFound:
            return after_close
        attrs = container.attrs
        labels = (attrs.get("Config") or {}).get("Labels") or {}
        actual_identity = {
            key: value for key, value in labels.items()
            if key.startswith("com.alphafrog.sandbox.")
        }
        state = attrs.get("State") or {}
        if (
            attrs.get("Id") != container_id
            or actual_identity != expected_labels
            or labels.get("com.alphafrog.role") != "python-sandbox-worker"
            or state.get("OOMKilled") is not False
            or state.get("Restarting") is not False
        ):
            return False
        if after_close:
            return (
                state.get("Running") is False
                and state.get("Status") in {"exited", "dead"}
                and state.get("Pid") == 0
            )
        return state.get("Running") is True and state.get("Status") == "running"
    except Exception as error:
        logger.warning("WORKSPACE_TASK_CONTAINER_UNVERIFIED container=%s error=%s", container_id, error)
        return False
    finally:
        if client is not None:
            try:
                client.close()
            except Exception:
                pass
