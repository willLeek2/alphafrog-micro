from __future__ import annotations

import asyncio
import logging
import math
import shutil
import threading
import uuid
from collections import deque
from contextlib import asynccontextmanager
from datetime import datetime
from pathlib import Path
from typing import Dict, List

from fastapi import FastAPI, HTTPException, Request
from fastapi.exception_handlers import (
    request_validation_exception_handler as _fastapi_422_handler,
)
from fastapi.exceptions import RequestValidationError
from fastapi.responses import JSONResponse

from .canonical_fingerprint import (
    CanonicalFingerprintMismatch,
    CanonicalSpecError,
    verify_request_fingerprint,
)
from .config import SandboxConfig, load_config
from .cancel_registry import registry as cancel_registry, shutdown_marker_write_pool
from .models import (
    AcquireWorkspaceRequest,
    AcquireWorkspaceResponse,
    CancelOutcome,
    CancelTaskRequest,
    CancelTaskResponse,
    CreateTaskResponse,
    DeleteWorkspaceRequest,
    DeleteWorkspaceResponse,
    EffectiveOutputLimits,
    ExecuteRequest,
    ExecuteResult,
    ExecutionEnvironment,
    FinanceRecordChannel,
    ListWorkspaceExpiryCandidatesRequest,
    ListWorkspaceExpiryCandidatesResponse,
    InflightImageRefsResponse,
    OperationLookupResponse,
    QueryWorkspaceRequest,
    QueryWorkspaceResponse,
    SandboxResourceUsage,
    SealWorkspaceRequest,
    SealWorkspaceResponse,
    Task,
    TaskStatus,
    WorkspaceDeleteOutcome,
    WorkspaceStatus,
)
from .nacos_config import DynamicSandboxConfig, start_nacos_listener
from .pool_scheduler import (
    ContainerPoolScheduler,
    SandboxTaskCanceledBeforeStart,
)
from .retry_classification import classify_terminal_retryable
from .runtime_image_verify import build_docker_client, verify_local_image_id
from .sandbox_runner import (
    WorkspaceMount,
    reconcile_workspace_containers,
    run_in_sandbox,
    verify_workspace_containers_stopped,
)
from .store import (
    DELETE_BUSY,
    DELETE_DONE,
    DELETE_MISSING,
    DELETE_REVOKED,
    AdmissionExhaustedError,
    CompletionCandidate,
    DurableTaskStore,
    OperationConflictError,
    build_canceled_result,
    format_activity_utc,
    workspace_info,
)

# Setup logging with Asia/Shanghai timezone
from zoneinfo import ZoneInfo


class ShanghaiFormatter(logging.Formatter):
    def formatTime(self, record, datefmt=None):
        dt = datetime.fromtimestamp(record.created, tz=ZoneInfo("Asia/Shanghai"))
        if datefmt:
            return dt.strftime(datefmt)
        return dt.isoformat()


_formatter = ShanghaiFormatter(
    fmt="%(asctime)s [%(levelname)s] %(message)s",
    datefmt="%Y-%m-%d %H:%M:%S %z",
)
_handler = logging.StreamHandler()
_handler.setFormatter(_formatter)
logging.basicConfig(level=logging.INFO, handlers=[_handler], force=True)

# Suppress uvicorn access logs to reduce polling noise
uvicorn_access = logging.getLogger("uvicorn.access")
uvicorn_access.handlers = []
uvicorn_access.addHandler(_handler)
uvicorn_access.setLevel(logging.WARNING)

logger = logging.getLogger(__name__)

config = load_config()
dynamic_config = DynamicSandboxConfig(config)


def build_task_store(sandbox_config: SandboxConfig) -> DurableTaskStore | None:
    """构造 PostgreSQL 存储包实例；未配置数据库连接串时返回 None。

    排队上限沿用 AF_SANDBOX_QUEUE_MAX_SIZE（排队名额的权威计数在存储包里，
    与本地有界队列共用同一个值）；排队等待上限沿用 AF_SANDBOX_QUEUE_WAIT_TIMEOUT
    （config.queue_wait_timeout_seconds，单一事实来源）；持久工作区开关保持
    实例级配置，不迁库。
    """
    if not sandbox_config.store_dsn:
        return None
    return DurableTaskStore(
        sandbox_config.store_dsn,
        instance_id=sandbox_config.store_instance_id,
        queue_cap=sandbox_config.queue_max_size,
        workspace_creation_enabled=sandbox_config.persistent_workspace_enabled,
        lease_seconds=sandbox_config.store_lease_seconds,
        queue_wait_seconds=sandbox_config.queue_wait_timeout_seconds,
        retention_days=sandbox_config.store_retention_days,
    )


# 存储包实例：导入阶段绝不连接数据库——DSN 未配置时保持 None，lifespan
# 启动阶段快速失败并给出中文报错。测试可以直接给 main.task_store 赋值注入
# 自己的实例。
task_store: DurableTaskStore | None = build_task_store(config)

# D13 (26Q3): BOUNDED acceptance queue. create_task rejects 503 BEFORE
# persisting when the queue is full, making capacity exhaustion
# machine-observable (frozen D13 category OVERLOADED_OR_UNAVAILABLE →
# Gateway maps purely by downstream HTTP status). Size comes from
# AF_SANDBOX_QUEUE_MAX_SIZE (default 128, config.queue_max_size).
task_queue: asyncio.Queue = asyncio.Queue(maxsize=config.queue_max_size)


def _purge_stale_queue_ids() -> int:
    """Drop queue residents whose durable state is no longer QUEUED.

    The in-memory queue is a WAKEUP TRANSPORT, never an admission
    authority: a task canceled while queued stays terminal in the store
    (its durable quota slot is already released) but its id lingers here
    until a worker dequeues it. Left in place, stale ids would make a
    bounded queue look full and wrongly refuse fresh creates with 503.
    Draining and refilling the live ids in one synchronous pass (no
    awaits, so no worker interleaving) preserves FIFO order; refilling
    exactly what was removed can never overflow. Returns the number of
    stale ids dropped.
    """
    purged = 0
    live: List[str] = []
    while not task_queue.empty():
        task_id = task_queue.get_nowait()
        task = task_store.get(task_id)
        if task is not None and task.status == TaskStatus.QUEUED:
            live.append(task_id)
        else:
            purged += 1
        task_queue.task_done()
    for task_id in live:
        task_queue.put_nowait(task_id)
    return purged


def _admit_to_queue(task_id: str) -> None:
    """Best-effort enqueue with one stale-purge retry.

    Runs inside the store's create critical section. A QueueFull here can
    only come from stale (terminal) residents: the durable admission
    check has already capped live QUEUED tasks at the same limit the
    queue is sized with, and deferred workspace tasks are not queue
    residents. Purging the stale ids once therefore always makes room;
    if the put STILL fails, the raised QueueFull rolls the just-written
    records back under the same lock (no durable trace).
    """
    try:
        task_queue.put_nowait(task_id)
    except asyncio.QueueFull:
        _purge_stale_queue_ids()
        task_queue.put_nowait(task_id)


class _WorkspaceDeferralRegistry:
    """In-memory deferred-task side table: one FIFO per workspace.

    A QUEUED task whose workspace is held by another task waits here
    instead of occupying a worker. The table is memory-only by design: the
    durable truth is the task's QUEUED status in the database, so a restart
    loses nothing (启动时 list_queued_tasks 把每个健康的排队任务重新入队)
    and a lost wake is repaired by the periodic sweeper.
    """

    def __init__(self) -> None:
        self._lock = threading.Lock()
        self._queues: Dict[str, deque] = {}

    def defer(self, workspace_id: str, task_id: str) -> None:
        with self._lock:
            self._queues.setdefault(workspace_id, deque()).append(task_id)

    def pop_head(self, workspace_id: str) -> str | None:
        with self._lock:
            queue = self._queues.get(workspace_id)
            return queue.popleft() if queue else None

    def push_front(self, workspace_id: str, task_id: str) -> None:
        """Restore a popped head that could not be admitted yet.

        Used when the release hook finds the workspace busy AGAIN: the
        entry must return to the FRONT so FIFO order survives and the
        next release signal still wakes the longest-waiting task.
        """
        with self._lock:
            self._queues.setdefault(workspace_id, deque()).appendleft(task_id)

    def purge(self, workspace_id: str) -> None:
        with self._lock:
            self._queues.pop(workspace_id, None)

    def pending(self) -> Dict[str, List[str]]:
        with self._lock:
            return {k: list(v) for k, v in self._queues.items() if v}

# Container scheduler (created in lifespan)
pool: ContainerPoolScheduler | None = None

workspace_deferrals = _WorkspaceDeferralRegistry()
# Single-flight guard so the completion hook and the sweeper never admit two
# heads of one workspace at the same moment (the worker-side begin CAS would
# re-defer the loser anyway; this keeps the wake-one-head rule clean).
_readmit_inflight: set[str] = set()


def _queue_timeout_result(task: Task, queued_ms: int) -> ExecuteResult:
    """The shared honest queue-wait timeout result.

    Used by BOTH the worker's post-dequeue check and the deferral sweeper;
    the wait anchor is always task.created_at — deferral and re-admission
    never reset it.
    """
    resource_usage = SandboxResourceUsage(
        resource_class=task.request.resource_class,
        queue_wait_millis=queued_ms,
        exit_reason="QUEUE_TIMEOUT",
        attribution_complete=False,
        missing_fields=[
            "cpuMillis",
            "memoryPeakBytes",
            "logicalBytesScanned",
            "prepareMillis",
            "executionWallMillis",
            "cleanupMillis",
            "datasetOpenCount",
        ],
    )
    return ExecuteResult(
        exit_code=-1,
        stdout="",
        stderr="sandbox queue wait timeout",
        dataset_dir=f"{config.workdir}/input/{task.request.dataset_id or ''}",
        resource_usage=resource_usage,
        retryable=classify_terminal_retryable(
            status=TaskStatus.FAILED,
            exit_code=-1,
            resource_usage=resource_usage,
        ),
    )


async def _readmit_workspace_head(workspace_id: str) -> None:
    """Release hook: re-admit the head of one freed workspace's FIFO.

    Spawned as an independent asyncio task by the completing worker (or by
    the sweeper), so no worker ever waits on the bounded queue — the
    re-admission path is deadlock-free by construction. Dead heads (the
    entry was canceled or timed out while deferred, or the workspace turned
    dirty/deleting) are skipped and the next entry is considered, so one
    canceled head cannot strand the tasks behind it. The worker-side begin
    CAS re-checks the holder under the store lock, so a race can only defer
    a task again, never double-run it.
    """
    if workspace_id in _readmit_inflight:
        return
    _readmit_inflight.add(workspace_id)
    try:
        while True:
            task_id = workspace_deferrals.pop_head(workspace_id)
            if task_id is None:
                return
            # 阻塞的数据库读取放线程池，不挡事件循环。
            task = await asyncio.to_thread(task_store.get, task_id)
            workspace = await asyncio.to_thread(
                task_store.get_workspace, workspace_id
            )
            if task is None or task.status != TaskStatus.QUEUED:
                # Dead head (canceled/timed out/terminalized while
                # deferred): dropping it is correct — nothing needs a wake.
                continue
            if workspace is None or workspace.status != WorkspaceStatus.ACTIVE:
                # Dirty/deleting workspaces terminalize their QUEUED
                # siblings inside the store, so a still-QUEUED task here
                # is unreachable through normal transitions.
                continue
            if workspace.holder_task_id is not None:
                # Busy AGAIN (another task took the slot between the
                # release signal and this wake): the popped head goes
                # BACK to the front — silently continuing would drop it
                # from the FIFO while it stays durably QUEUED with no
                # remaining wake (the sweeper only sees FIFO residents).
                workspace_deferrals.push_front(workspace_id, task_id)
                return
            # Bounded queue: the admitted-task cap makes a full queue
            # impossible here, but await put stays safe regardless and never
            # discards a durable task.
            await task_queue.put(task_id)
            return
    finally:
        _readmit_inflight.discard(workspace_id)


async def _release_workspace_after_completion(final_task: Task) -> None:
    """Schedule the workspace release hook for one finished attempt.

    写回终态即在同一事务里释放工作区名额（设计 3.3 规则 4），所以这里只
    唤醒一个延后任务。工作区已是标脏状态时（只有租约到期失联会标脏），
    到期扫描已把该盘全部排队任务记失败，内存延后表随之清除，避免把这些
    任务重新投入执行。阻塞的数据库读取放线程池。
    """
    request = final_task.request
    if request is None or not request.workspace_id:
        return
    workspace = await asyncio.to_thread(
        task_store.get_workspace, request.workspace_id
    )
    if workspace is None:
        return
    if (
        workspace.status == WorkspaceStatus.ACTIVE
        and workspace.holder_task_id is None
    ):
        asyncio.create_task(_readmit_workspace_head(request.workspace_id))
    elif workspace.status == WorkspaceStatus.DIRTY:
        workspace_deferrals.purge(request.workspace_id)


_DEFERRAL_SWEEP_INTERVAL_SECONDS = 5.0


def _admission_callback(task_id: str):
    """登记事务内的准入回调：只做本地有界队列的非阻塞入队。

    这个回调在存储包的数据库事务里、持有跨实例排队名额锁期间执行，必须
    立即返回：不允许等待，也不允许再向存储包借连接（会在连接池上死锁）。
    所以改造前「工作区被占用就改进延后队列」的检查挪到了 worker 领取任务
    时做——begin_execution_exclusive 返回 busy 时把任务放进延后 FIFO（见
    _process_task_inner），被占用期间任务保持在排队状态，由延后清扫器和
    完成回调重新入队（设计 3.3 规则 2）。队列满时 _admit_to_queue 抛
    asyncio.QueueFull，存储包回滚本次登记（任务不留任何记录），端点回答 503，
    与改造前的回滚行为一致。
    """
    return lambda: _admit_to_queue(task_id)


def _workspace_directory(workspace_id: str) -> Path:
    """Resolve a workspace's persistent directory under the trusted root.

    Only server-generated UUID identifiers ever reach here (the registry
    gate rejected everything else), but the resolution stays defensive:
    the normalized path must sit strictly INSIDE the configured root, and
    callers must never be able to steer host paths through an id.
    """
    root = config.persistent_workspace_root.resolve()
    candidate = (root / workspace_id).resolve()
    if candidate == root or root not in candidate.parents:
        raise ValueError("workspace id resolves outside the workspace root")
    return candidate


def _remove_workspace_directory(workspace_id: str) -> bool:
    """Best-attempt directory removal; the CALLER decides the durable
    outcome from this return value (only a confirmed removal writes the
    irrevocable DELETED audit row in the store)."""
    try:
        directory = _workspace_directory(workspace_id)
    except ValueError as error:
        logger.error(
            "WORKSPACE_DIR_RESOLVE_FAILED id=%s error=%s", workspace_id, error
        )
        return False
    try:
        if directory.is_symlink() or directory.is_file():
            # A workspace root entry must be a real directory; anything
            # else is unexpected state — report failure, never delete blind.
            logger.error("WORKSPACE_PATH_NOT_A_DIRECTORY path=%s", directory)
            return False
        if not directory.exists():
            return True  # already gone: idempotent success
        shutil.rmtree(directory)
        return True
    except OSError as error:
        logger.error(
            "WORKSPACE_DIR_REMOVAL_FAILED id=%s error=%s", workspace_id, error
        )
        return False


async def _workspace_deferral_sweeper():
    """Periodic bottom-up safety net for the deferral side table.

    Three jobs per round: (1) log deferred tasks whose local queue-wait
    estimate exceeded the configured timeout (anchor stays created_at);
    (2) let the store fail EVERY overdue QUEUED task in one transaction —
    the durable timeout verdict is computed from the DATABASE clock, so the
    deferred table, the queue residents and any other instance's queued
    tasks all share one authority; (3) re-admit heads that became
    admissible without a completion signal. All steps are idempotent with
    the completion hook.
    """
    while True:
        try:
            await asyncio.sleep(_DEFERRAL_SWEEP_INTERVAL_SECONDS)
            now = datetime.utcnow()
            pending = workspace_deferrals.pending()
            for workspace_id, task_ids in pending.items():
                for task_id in task_ids:
                    task = await asyncio.to_thread(task_store.get, task_id)
                    if task is None or task.status != TaskStatus.QUEUED:
                        continue
                    queued_ms = int(
                        (now - task.created_at).total_seconds() * 1000
                    )
                    if queued_ms > int(
                        config.queue_wait_timeout_seconds * 1000
                    ):
                        logger.info(
                            "TASK_DEFERRED_QUEUE_TIMEOUT task=%s"
                            " workspace=%s queued_ms=%s",
                            task_id, workspace_id, queued_ms,
                        )
            # 排队超时的最终裁决以数据库时钟为准：一次调用把库里所有超过
            # 等待上限的排队任务（不限于延后表里的）记失败。
            failed = await asyncio.to_thread(
                task_store.fail_queue_timeouts,
                build_result=_queue_timeout_result,
            )
            if failed:
                logger.info("QUEUE_TIMEOUT_SWEEP failed_tasks=%s", failed)
            for workspace_id in pending:
                workspace = await asyncio.to_thread(
                    task_store.get_workspace, workspace_id
                )
                if (
                    workspace is not None
                    and workspace.status == WorkspaceStatus.ACTIVE
                    and workspace.holder_task_id is None
                ):
                    asyncio.create_task(_readmit_workspace_head(workspace_id))
        except asyncio.CancelledError:
            break
        except Exception:
            # 数据库连接被服务端断开等错误只记日志，循环不退出，下一轮再试
            # （存储包不自动重连，下一次借连接时会重建）。
            logger.exception("workspace deferral sweeper error")


# 本实例此刻正在执行的任务号：工作进程领取任务时登记，执行结束（无论正常还是异常）时注销。
# 续租循环只给这些任务续租，所以执行过程一旦异常退出，任务不再被续租，按租约到期处理。
# 只在事件循环线程里读写，不需要加锁。
_executing_task_ids: set[str] = set()


async def _lease_renew_loop():
    """本实例正在执行的任务定时续租（设计 3.3 规则 3）。

    续租跟随任务的执行过程：只给工作进程正在执行的任务（_executing_task_ids）续租。
    执行过程异常退出——进程被杀，或者工作进程在任务还是运行中时就放弃——任务就不再被
    续租，租约到期后由到期扫描把任务记失败。没有在执行的任务时不碰数据库。
    数据库连接被服务端断开等错误只记日志，循环不退出，下一轮再试。
    """
    while True:
        try:
            await asyncio.sleep(config.store_lease_renew_seconds)
            executing = tuple(_executing_task_ids)
            if not executing:
                continue
            renewed = await asyncio.to_thread(task_store.renew_leases, executing)
            if renewed:
                # 每 30 秒一次的常规续租只记调试日志，不刷屏
                logger.debug("LEASE_RENEWED count=%s", renewed)
        except asyncio.CancelledError:
            break
        except Exception:
            logger.exception("lease renew loop error")


_LEASE_EXPIRY_SWEEP_INTERVAL_SECONDS = 15.0


async def _lease_expiry_loop():
    """租约到期扫描：把失联实例名下的运行中任务记失败、所属工作区标脏。

    等价改造前的重启恢复（设计 3.3 规则 3）；标脏时同工作区的排队任务由
    存储包在同一事务里一并记失败。记日志的三个数字是（记失败任务数，
    标脏工作区数，一并记失败的排队任务数）。循环永不退出。
    """
    while True:
        try:
            await asyncio.sleep(_LEASE_EXPIRY_SWEEP_INTERVAL_SECONDS)
            (
                failed_tasks,
                dirtied_workspaces,
                failed_siblings,
            ) = await asyncio.to_thread(task_store.expire_leases)
            if failed_tasks or dirtied_workspaces or failed_siblings:
                logger.info(
                    "LEASE_EXPIRY_SWEEP failed_tasks=%s dirtied_workspaces=%s"
                    " failed_queued_siblings=%s",
                    failed_tasks, dirtied_workspaces, failed_siblings,
                )
        except asyncio.CancelledError:
            break
        except Exception:
            logger.exception("lease expiry sweep error")


_RETENTION_SWEEP_INTERVAL_SECONDS = 24 * 3600.0


async def _retention_sweep_loop():
    """历史数据每日清理（限制 L6）：终态任务与已删除工作区满保留期删行。"""
    while True:
        try:
            await asyncio.sleep(_RETENTION_SWEEP_INTERVAL_SECONDS)
            removed_tasks, removed_workspaces = await asyncio.to_thread(
                task_store.sweep_retention
            )
            logger.info(
                "RETENTION_SWEEP removed_tasks=%s removed_workspaces=%s",
                removed_tasks, removed_workspaces,
            )
        except asyncio.CancelledError:
            break
        except Exception:
            logger.exception("retention sweep error")


async def _log_pool_stats():
    """Background task: emit pool stats every 30s so operators can see warm-up progress."""
    while True:
        try:
            await asyncio.sleep(30)
            if pool is not None:
                try:
                    stats = pool.get_stats()
                    logger.info(
                        "POOL_STATS total=%s ready=%s busy=%s queued=%s max=%s min=%s states=%s",
                        stats.get("total_size"),
                        stats.get("ready"),
                        stats.get("busy"),
                        stats.get("queued"),
                        stats.get("max_size"),
                        stats.get("min_size"),
                        stats.get("state_counts"),
                    )
                except Exception:
                    pass
        except asyncio.CancelledError:
            break
        except Exception:
            pass


async def worker(worker_id: int):
    logger.info("Worker %s started", worker_id)
    while True:
        try:
            task_id = await task_queue.get()
            task = await asyncio.to_thread(task_store.get, task_id)
            if task and task.status == TaskStatus.QUEUED:
                await process_task(task, worker_id)
            task_queue.task_done()
        except asyncio.CancelledError:
            logger.info("Worker %s cancelled", worker_id)
            break
        except Exception as e:
            logger.error("Worker %s error: %s", worker_id, e)


def _attach_finance_record_channel(result: ExecuteResult, channel, model_cls=None) -> ExecuteResult:
    """Merge-safe §5.1 attach of the captured finance_record_channel.

    The frozen consumer DTO field is declared by work package D (models.py
    NOTE, owner split msg f4341b21); until it lands at owner merge the fully
    VALIDATED channel is simply not attached, keeping the C write path
    tolerant of the field's absence.  Once D's field exists on ExecuteResult
    this attaches without any further change here.

    Real-DTO branch (model_cls=None): ``model_copy(update=...)`` does NOT
    validate/coerce, so the channel is explicitly validated against D's frozen
    ``FinanceRecordChannel`` first — a malformed payload raises (fail-closed)
    instead of bypassing the DTO as a raw dict.
    """
    if channel is None:
        return result
    cls = model_cls if model_cls is not None else ExecuteResult
    if "finance_record_channel" not in getattr(cls, "model_fields", {}):
        return result
    if model_cls is None:
        channel = FinanceRecordChannel.model_validate(channel)
    return result.model_copy(update={"finance_record_channel": channel})


def _safe_parse_execution_environment(payload):
    """260808-finance-methodspec-v5 work package D: best-effort parse.

    Returns a validated ExecutionEnvironment when the sandbox runner supplied
    a payload, None when the payload is absent (queue timeout, exception
    before collection) or malformed (validation failure logged at WARNING).
    Presence-aware consumers translate None into proto parent absence, which
    is the v5 signal for "old producer / environment facts unknown".
    """
    if not payload:
        return None
    try:
        return ExecutionEnvironment.model_validate(payload)
    except Exception as exc:
        logger.warning(
            "EXECUTION_ENVIRONMENT_VALIDATION_FAILED error=%s payload=%s",
            exc, payload,
        )
        return None


async def process_task(task: Task, worker_id: int):
    # 260809-26Q3-stage1-w2 D11 (task #108): this task's cancel handle exists
    # before any other processing, so a stop request that arrives at ANY
    # moment (pool Future not built yet / job enqueued / child running) can
    # be delivered by the registry; it is removed only after the terminal
    # state is persisted.  register() is idempotent, so a handle created by
    # an earlier interleaving is reused, never replaced.
    cancel_registry.register(task.task_id)
    # 从这里到执行结束，续租循环会给这个任务续租；工作进程无论怎么退出都会注销它。
    _executing_task_ids.add(task.task_id)
    try:
        await _process_task_inner(task, worker_id)
    finally:
        cancel_registry.unregister(task.task_id)
        _executing_task_ids.discard(task.task_id)


async def _process_task_inner(task: Task, worker_id: int):
    task_id = task.task_id
    started_at = datetime.utcnow()
    queued_ms = int((started_at - task.created_at).total_seconds() * 1000)
    if queued_ms > int(config.queue_wait_timeout_seconds * 1000):
        # 本地时钟先发现可能超时；是否真的记失败以数据库时钟为准——存储包
        # 一次把库里所有超过等待上限的排队任务记失败（含其他实例的排队任务）。
        # 之后重读任务：已不是排队状态（被超时清扫记失败，或已被取消/删除）
        # 就不再处理。排队超时发生在沙箱打开之前，没有 execution_environment
        # 可用；presence-aware 的消费方看到 hasExecutionEnvironment() == false。
        await asyncio.to_thread(
            task_store.fail_queue_timeouts, build_result=_queue_timeout_result
        )
        task = await asyncio.to_thread(task_store.get, task_id)
        if task is None or task.status != TaskStatus.QUEUED:
            logger.info(
                "TASK_QUEUE_TIMEOUT task=%s worker=%s queued_ms=%s",
                task_id, worker_id, queued_ms,
            )
            return
    # The begin gate returns a snapshot so the execution path
    # reads a stable frozen task.  For workspace tasks
    # the SAME atomic commit also takes the workspace single-writer slot;
    # busy means another task holds it — the task is deferred to the
    # per-workspace FIFO and the worker moves on.  task=None without busy
    # means the task is no longer QUEUED in the database — a cancel
    # terminalized it and the worker must not touch it.
    begin = await asyncio.to_thread(task_store.begin_execution_exclusive, task_id)
    if begin.busy:
        workspace_deferrals.defer(task.request.workspace_id, task_id)
        logger.info(
            "TASK_WORKSPACE_DEFERRED task=%s worker=%s workspace=%s queued_ms=%s",
            task_id, worker_id, task.request.workspace_id, queued_ms,
        )
        return
    task = begin.task
    if task is None:
        logger.info(
            "TASK_CANCELED_BEFORE_START task=%s worker=%s queued_ms=%s",
            task_id, worker_id, queued_ms,
        )
        return
    logger.info(
        "TASK_START task=%s worker=%s queued_ms=%s dataset=%s pool_enabled=%s",
        task.task_id, worker_id, queued_ms,
        task.request.dataset_id, config.pool_enabled,
    )

    result_dict: dict = {}
    # §7.2/§13: execution reads ONLY the snapshot frozen at create_task; the
    # hot dynamic config is never re-read mid-run.
    frozen_limits = (
        task.effective_output_limits.model_dump()
        if task.effective_output_limits is not None
        else None
    )
    # 014-new-03: 产物收割请求开关。只在开启时以关键字参数透传给 runner
    # （条件展开，同下面 workspace_mount 的先例）——缺省 false 时不传，
    # 老调用方/测试桩的函数签名完全不受影响。
    collect_kwargs = (
        {
            "collect_artifacts": True,
            "collect_artifact_max_bytes": task.request.collect_artifact_max_bytes,
        }
        if task.request.collect_artifacts
        else {}
    )
    try:
        # Run synchronous sandbox runner in thread pool.  Workspace tasks
        # NEVER ride the warm pool: a pooled container is reused across
        # tasks and carries no per-Run mount, so an old Run would silently
        # lose its persistent directory.  This also covers the restart
        # where the feature was switched OFF while workspaces exist (the
        # startup mutex only fires while the feature is ON) and the pool
        # was enabled — legacy tasks keep pooling, workspace tasks take a
        # fresh container with their mount.
        if (
            pool is not None
            and config.pool_enabled
            and not task.request.workspace_id
        ):
            result_dict = await asyncio.to_thread(
                pool.run_task,
                task.task_id,
                task.request.dataset_id,
                task.request.dataset_ids,
                task.request.code,
                task.request.files,
                task.request.libraries,
                task.request.timeout_seconds,
                task.request.paths_dataset_csv,
                task.request.path_manifest_csv,
                task.request.resource_class,
                effective_output_limits=frozen_limits,
                **collect_kwargs,
            )
        else:
            # Workspace tasks: persist the container identity tuple BEFORE
            # the container exists and bind the Run's persistent directory
            # into the task container (the write probe runs inside the
            # runner before any user code starts).
            workspace_mount = None
            if task.request.workspace_id:
                identity_labels = await asyncio.to_thread(
                    task_store.prepare_container_identity,
                    task.task_id,
                    config.deployment_id,
                )
                try:
                    host_dir = _workspace_directory(task.request.workspace_id)
                except ValueError as error:
                    raise RuntimeError(
                        f"unresolvable workspace directory for"
                        f" {task.request.workspace_id}: {error}"
                    ) from error
                workspace_mount = WorkspaceMount(host_dir=str(host_dir), labels=identity_labels)
            result_dict = await asyncio.to_thread(
                run_in_sandbox,
                config,
                task.task_id,
                task.request.dataset_id,
                task.request.dataset_ids,
                task.request.code,
                task.request.files,
                task.request.libraries,
                task.request.timeout_seconds,
                paths_dataset_csv=task.request.paths_dataset_csv,
                path_manifest_csv=task.request.path_manifest_csv,
                queue_wait_ms=queued_ms,
                resource_class=task.request.resource_class,
                memory_limit_bytes=task.request.memory_limit_bytes,
                effective_output_limits=frozen_limits,
                **(
                    {"workspace_mount": workspace_mount}
                    if workspace_mount is not None
                    else {}
                ),
                **collect_kwargs,
            )
            if workspace_mount is not None:
                await asyncio.to_thread(
                    task_store.record_container_id,
                    task.task_id,
                    result_dict.get("container_id"),
                )
        usage_payload = result_dict.get("resource_usage")
        resource_usage = None
        if usage_payload:
            resource_usage = SandboxResourceUsage.model_validate(usage_payload)
        status = (
            TaskStatus.SUCCEEDED
            if result_dict["exit_code"] == 0
            else TaskStatus.FAILED
        )
        result = ExecuteResult(
            exit_code=result_dict["exit_code"],
            stdout=result_dict["stdout"],
            stderr=result_dict["stderr"],
            dataset_dir=result_dict["dataset_dir"],
            artifacts={
                "timings": result_dict.get("timings", {}),
                "container_id": result_dict.get("container_id"),
                "container_recycled": result_dict.get("container_recycled", False),
                "recycle_reason": result_dict.get("recycle_reason"),
            },
            resource_usage=resource_usage,
            retryable=classify_terminal_retryable(
                status=status,
                exit_code=result_dict["exit_code"],
                resource_usage=resource_usage,
            ),
            # 260808-finance-methodspec-v5 work package D: same ExecutionEnvironment
            # instance that drove the workdir file is surfaced here on the HTTP
            # ExecuteResult; gateway presence-aware mapping then sets the proto
            # executionEnvironment parent when this is non-None.
            execution_environment=_safe_parse_execution_environment(
                result_dict.get("execution_environment"),
            ),
            # 014-new-03: 收割结果只在收割实际运行时非 None（presence-aware）；
            # 上面的异常路径不构造这两个字段（默认 None）。
            collected_artifacts=result_dict.get("collected_artifacts"),
            skipped_artifacts=result_dict.get("skipped_artifacts"),
        )
        # §5.1: attach the validated channel from the §7.1 write path (the
        # attach is merge-safe: it no-ops until D's frozen DTO field lands).
        result = _attach_finance_record_channel(
            result, result_dict.get("finance_record_channel")
        )
        # 取消终态由执行器直接判定：只有包装脚本观察到取消标记并因此停掉
        # 自己的子进程（容器确实是被取消停掉的），才写已取消；否则即使收到过
        # 取消请求，脚本赶在停止生效前跑完的真实结果照常生效（设计 3.3 规则 5）。
        # 观察到标记时保留真实输出，与改造前 MARKER_OBSERVED 分支一致：
        # 不可重试，退出原因改写为 CANCELED。
        if result_dict.get("cancel_observed"):
            result.retryable = False
            if result.resource_usage is not None:
                result.resource_usage.exit_reason = "CANCELED"
            candidate = CompletionCandidate(
                status=TaskStatus.CANCELED,
                result=result,
                error=None,
            )
        else:
            candidate = CompletionCandidate(
                status=status,
                result=result,
                error=(
                    f"sandbox exited with code {result_dict['exit_code']}"
                    if status == TaskStatus.FAILED
                    else None
                ),
            )
    except SandboxTaskCanceledBeforeStart as canceled_exc:
        # 池 Future 在容器开工前就被取消：触发这条路径的唯一入口是取消登记
        # （cancel_registry 是唯一的取消方），所以直接写已取消终态，结果用
        # 与改造前同一份合成取消结果（无退出码、无测量值、不可重试）。
        logger.info(
            "Task %s canceled before pool execution started: %s",
            task.task_id, canceled_exc,
        )
        candidate = CompletionCandidate(
            status=TaskStatus.CANCELED,
            result=build_canceled_result(task.request),
            error=None,
        )
    except Exception as e:
        logger.error("Task %s failed: %s", task.task_id, e)
        usage_payload = getattr(e, "resource_usage", None)
        if usage_payload:
            resource_usage = SandboxResourceUsage.model_validate(usage_payload)
        else:
            resource_usage = SandboxResourceUsage(
                resource_class=task.request.resource_class,
                queue_wait_millis=queued_ms,
                exit_reason="EXECUTION_ERROR",
                attribution_complete=False,
                missing_fields=[
                    "cpuMillis",
                    "memoryPeakBytes",
                    "logicalBytesScanned",
                    "prepareMillis",
                    "executionWallMillis",
                    "cleanupMillis",
                    "datasetOpenCount",
                ],
            )
        result = ExecuteResult(
            exit_code=-1,
            stdout="",
            stderr=str(e),
            dataset_dir=f"{config.workdir}/input/{task.request.dataset_id}",
            artifacts={"timings": getattr(e, "timings", {})},
            resource_usage=resource_usage,
            retryable=classify_terminal_retryable(
                status=TaskStatus.FAILED,
                exit_code=-1,
                resource_usage=resource_usage,
            ),
            # 260808-finance-methodspec-v5 work package D: execution_environment
            # may be missing or partially populated if the exception happened
            # before/around runtime_environment collection. _safe_parse handles
            # both cases; None propagates as proto parent absence.
            # codex 529a823f (#97 owner additive): when the runner raised, the
            # environment rides the EXCEPTION attribute (baked, or post-install
            # once install+recollect+push all succeeded) while result_dict is
            # still empty — the attribute wins; result_dict is only a fallback.
            execution_environment=_safe_parse_execution_environment(
                getattr(e, "execution_environment", None)
                if getattr(e, "execution_environment", None) is not None
                else result_dict.get("execution_environment"),
            ),
        )
        # 运行包抛异常是真实失败，不是取消证据：即使收到过取消请求，
        # 崩溃也不是「观察到停止」，终态按失败写（设计 3.3 规则 5）。
        candidate = CompletionCandidate(
            status=TaskStatus.FAILED,
            result=result,
            error=str(e),
        )
    final_task = await asyncio.to_thread(
        task_store.complete_execution, task.task_id, candidate
    )
    await _release_workspace_after_completion(final_task)
    duration_ms = int(
        (final_task.finished_at - final_task.started_at).total_seconds() * 1000
    )

    timings = result_dict.get("timings", {})
    container_recycled = result_dict.get("container_recycled", False)
    recycle_reason = result_dict.get("recycle_reason")
    container_id = result_dict.get("container_id", "-")
    container_create_ms = timings.get("container_create_ms")
    if container_create_ms is None:
        container_create_ms = "n/a" if config.pool_enabled else "-"

    if final_task.status == TaskStatus.SUCCEEDED:
        status_label = "SUCCESS"
    elif final_task.status == TaskStatus.CANCELED:
        status_label = "CANCELED"
    else:
        status_label = "FAILED"
    logger.info(
        "TASK_COMPLETED task=%s worker=%s status=%s duration_ms=%s "
        "queued_ms=%s pool_enabled=%s queue_wait_ms=%s container_id=%s container_create_ms=%s "
        "workspace_prepare_ms=%s script_run_ms=%s workspace_cleanup_ms=%s "
        "env_load_ms=%s code_exec_ms=%s artifact_collect_ms=%s "
        "total_runner_ms=%s total_duration_ms=%s container_recycled=%s recycle_reason=%s",
        task.task_id,
        worker_id,
        status_label,
        duration_ms,
        queued_ms,
        config.pool_enabled,
        timings.get("queue_wait_ms", "-"),
        container_id,
        container_create_ms,
        timings.get("workspace_prepare_ms", "-"),
        timings.get("script_run_ms", "-"),
        timings.get("workspace_cleanup_ms", "-"),
        timings.get("env_load_ms", "-"),
        timings.get("code_exec_ms", "-"),
        timings.get("artifact_collect_ms", "-"),
        timings.get("total_runner_ms", "-"),
        timings.get("total_duration_ms", "-"),
        container_recycled,
        recycle_reason or "none",
    )


@asynccontextmanager
async def lifespan(app: FastAPI):
    global pool
    # 存储是硬依赖：导入阶段允许没有连接串（方便无数据库的静态导入），
    # 但对外服务必须在有存储时才开放，缺配置就在启动阶段快速失败。
    if task_store is None:
        raise RuntimeError(
            "存储数据库未配置：环境变量 AF_SANDBOX_STORE_DSN 不能为空。"
            "任务与工作区状态现在保存在 PostgreSQL（libpq 连接串，例如"
            " postgresql://user@127.0.0.1:5432/af_sandbox），服务拒绝在"
            "没有存储的情况下启动。"
        )
    worker_count = max(1, config.max_concurrency)

    # 260814 scheduler-03: in local-image-id mode the configured Image ID must
    # exist on this host before anything else starts. Fail CLOSED: missing
    # image, unreachable socket or a tag-check mismatch refuses startup.
    if config.verify_mode == "local-image-id":
        verify_local_image_id(
            config.sandbox_image,
            client=build_docker_client(),
            tag_check=config.image_tag_check,
        )

    # D13 (26Q3): the acceptance queue is bounded (config.queue_max_size).
    # Enqueueing recovered tasks BEFORE the workers start would deadlock
    # startup whenever the recovered backlog exceeds the queue capacity, so
    # recovery IDs are materialized here and only enqueued AFTER the workers
    # exist (workers drain the queue while the backlog is being put).
    # 启动重排：只取数据库里排队中的任务（部分索引，按登记先后）；运行中
    # 的任务不重排，由租约到期扫描记失败（持有实例已随上次进程消失）。
    recovered_tasks = await asyncio.to_thread(task_store.list_queued_tasks)

    # Restart container reconciliation (identity-checked, best effort):
    # this pass reclaims leftover containers whose FULL persisted label
    # tuple matches a record in the database — another deployment's
    # containers, generic-label containers and tampered labels are never
    # touched (arbitration is by deployment identity now, see
    # classify_workspace_container). Docker being unreachable fails soft
    # with an alarm (nothing is auto-released; the workspace was or will
    # be marked dirty by the lease-expiry sweep).
    try:
        sweep_report = await asyncio.to_thread(
            reconcile_workspace_containers, config, task_store
        )
        if sweep_report.get("stopped") or sweep_report.get("foreign"):
            logger.info("WORKSPACE_CONTAINER_SWEEP %s", sweep_report)
    except Exception as sweep_error:
        logger.error(
            "WORKSPACE_CONTAINER_SWEEP_FAILED error=%s (containers left"
            " untouched; workspaces are handled by the lease-expiry sweep)",
            sweep_error,
        )

    # Start Nacos config listener for hot-reloadable values.
    start_nacos_listener(config, dynamic_config)

    # Create container pool if enabled
    if config.pool_enabled:
        pool = ContainerPoolScheduler(config, dynamic_config=dynamic_config)
        pool.start()
        logger.info("Container scheduler initialized for sandbox runner")
    else:
        logger.info("Container pool disabled, using fresh containers per task")

    worker_tasks = [asyncio.create_task(worker(i + 1)) for i in range(worker_count)]
    # D13 (26Q3): enqueue recovered tasks only after the workers exist so a
    # backlog larger than the bounded queue cannot deadlock startup.
    # 重排走与新建任务相同的本地入队路径（非阻塞 put，带一次陈旧清理重试）；
    # 队列满时放弃这一条并保持其在库里的排队状态——由排队超时清扫记失败，
    # 或等下次启动再重排。
    for recovered_task in recovered_tasks:
        try:
            _admit_to_queue(recovered_task.task_id)
        except asyncio.QueueFull:
            logger.warning(
                "STARTUP_REQUEUE_LEFT_QUEUED task=%s (本地队列已满，任务保持"
                "排队状态，由排队超时清扫或下次启动重排)",
                recovered_task.task_id,
            )
    stats_task = asyncio.create_task(_log_pool_stats())
    deferral_sweeper_task = asyncio.create_task(_workspace_deferral_sweeper())
    lease_renew_task = asyncio.create_task(_lease_renew_loop())
    lease_expiry_task = asyncio.create_task(_lease_expiry_loop())
    retention_task = asyncio.create_task(_retention_sweep_loop())
    yield

    # Shutdown workers and background sweeps
    for background_task in (
        stats_task,
        deferral_sweeper_task,
        lease_renew_task,
        lease_expiry_task,
        retention_task,
    ):
        background_task.cancel()
    for worker_task in worker_tasks:
        worker_task.cancel()
    await asyncio.gather(
        *worker_tasks,
        stats_task,
        deferral_sweeper_task,
        lease_renew_task,
        lease_expiry_task,
        retention_task,
        return_exceptions=True
    )

    # Close pool
    if pool is not None:
        logger.info("Closing container pool...")
        pool.close()
        pool = None

    # D11 (task #108): stop accepting cancel-marker writes.  wait=False:
    # marker writes are best-effort by contract and must never hang shutdown.
    shutdown_marker_write_pool()


app = FastAPI(title="alphafrog-python-sandbox", version="0.3.0", lifespan=lifespan)


@app.exception_handler(Exception)
async def unhandled_exception_handler(request: Request, exc: Exception):
    # D13 (26Q3, ccqwen 1f4e16d4 #5): every unhandled exception must surface
    # as a JSON 500 (→ Gateway DOWNSTREAM_FAILURE). This eliminates the
    # non-JSON bare 500s that previously escaped straight out of the stack
    # (e.g. task_store RuntimeError/OSError paths). HTTPException keeps its
    # own dedicated handler, so the typed status codes raised by the
    # endpoints above are unaffected.
    logger.error(
        "UNHANDLED_EXCEPTION method=%s path=%s error=%r",
        request.method,
        request.url.path,
        exc,
    )
    return JSONResponse(
        status_code=500,
        content={"detail": f"internal error: {type(exc).__name__}: {exc}"},
    )


@app.exception_handler(RequestValidationError)
async def cancel_validation_handler(request: Request, exc: RequestValidationError):
    # D11 (task #108, codex c6c49248 review): FastAPI's default 422 for a
    # request-body type/shape defect is NOT in the frozen D13 status vocabulary
    # (only 400 / 409 / 500 / 503).  Every body defect on the /tasks/cancel
    # route must answer 400 → Gateway INVALID_ARGUMENT, which is what the
    # endpoint already does for the business-rule validations inside the
    # handler body.  The workspace routes follow the same convention: a
    # half-known recovery identity or a blank id is a parameter error, and
    # the frozen vocabulary has no 422 slot for it.  Other routes keep their
    # builtin 422 behavior untouched (this handler is deliberately
    # route-scoped, not global).
    if request.url.path == "/tasks/cancel" or request.url.path.startswith(
        "/workspaces/"
    ):
        return JSONResponse(
            status_code=400,
            content={"detail": "invalid request body"},
        )
    # Other routes: explicitly delegate back to FastAPI's builtin 422
    # handler.  Raising the exception would instead land in the generic
    # unhandled_exception_handler above → an incorrect 500.
    return await _fastapi_422_handler(request, exc)


@app.get("/health")
async def health() -> dict:
    result = {
        "status": "ok",
        "pool_enabled": config.pool_enabled,
        # The effective boolean only — no user file or code content is ever
        # reflected here.
        "persistent_workspace_enabled": config.persistent_workspace_enabled,
        # Queue-wait governance read-back (014-opt-04): the effective frozen
        # value plus its source ("env" | "default"). No execution logic reads
        # these keys; they exist so the deployed value is observable without
        # shell access to the container.
        "queue_wait_timeout_seconds": config.queue_wait_timeout_seconds,
        "queue_wait_timeout_source": config.queue_wait_timeout_source,
    }
    if pool is not None:
        try:
            stats = pool.get_stats()
            result["pool_stats"] = stats
        except Exception:
            pass
    return result


@app.post("/tasks", response_model=CreateTaskResponse)
async def create_task(request: ExecuteRequest):
    # D14 (Q-14): production refuse create without operation_id. Non-empty is
    # judged AFTER strip; empty / all-whitespace are rejected and never
    # auto-generated. Non-production fixtures must set
    # AF_SANDBOX_ALLOW_CREATE_WITHOUT_OPERATION_ID=true (no operation index /
    # no idempotent recovery). The switch only admits keyless creates —
    # keyed creates still run fingerprint/units/memory validation below.
    operation_id = (request.operation_id or "").strip()
    if not operation_id and not config.allow_create_without_operation_id:
        logger.warning(
            "sandbox.create.reject_missing_operation_id "
            "non_production_switch=AF_SANDBOX_ALLOW_CREATE_WITHOUT_OPERATION_ID"
        )
        raise HTTPException(
            status_code=400,
            detail=(
                "operation_id is required for sandbox create "
                "(D14 production refuse create without idempotency key; "
                "non-production fixtures must enable the documented Legacy "
                "compatibility switches as a group — no global capacity "
                "admission, no idempotent recovery)"
            ),
        )
    if operation_id:
        request.operation_id = operation_id
    expected_memory = (
        config.heavy_memory_limit_bytes
        if request.resource_class == "HEAVY"
        else config.standard_memory_limit_bytes
    )
    expected_units = 3 if request.resource_class == "HEAVY" else 1
    if request.memory_limit_bytes is None:
        request.memory_limit_bytes = expected_memory
    elif request.memory_limit_bytes != expected_memory:
        raise HTTPException(
            status_code=400,
            detail=f"memory_limit_bytes must equal {expected_memory} for {request.resource_class}",
        )
    if request.capacity_units is not None and request.capacity_units != expected_units:
        raise HTTPException(
            status_code=400,
            detail=f"capacity_units must equal {expected_units} for {request.resource_class}",
        )
    if request.timeout_millis is not None:
        timeout_seconds = request.timeout_millis / 1000.0
        if request.timeout_seconds is not None and abs(request.timeout_seconds - timeout_seconds) > 0.001:
            raise HTTPException(status_code=400, detail="timeout_seconds conflicts with timeout_millis")
        request.timeout_seconds = timeout_seconds
    # D13 (26Q3, Cindy 91490076 MUST-FIX 3 execution-entry side + Cindy
    # 8e21955c/6a6e6158 + codex 5457b713 MUST-FIX 2): after BOTH legacy
    # timeout_seconds and canonical timeout_millis are consistency-normalized
    # above, RESOLVE AND FREEZE the FINAL effective timeout, then validate it
    # ONCE: `0 < effective <= max`.
    #
    # MF2 freeze: when neither timeout_seconds nor timeout_millis is
    # supplied, the execution path (run_in_sandbox / pool.run_task) falls
    # back to config.execution_timeout_seconds — that configured default IS
    # the final effective timeout. It is frozen into the persisted request
    # HERE (same mutation precedent as the millis→seconds normalization
    # above), so execution never re-derives an unvalidated value at run
    # time and an idempotent re-create returns the original frozen task.
    # load_config already rejects a configured default that exceeds the
    # ceiling (fail-fast at startup); the gate below is defense in depth
    # for both branches. The fingerprint is unaffected: the canonical spec
    # binds timeout_millis (required for keyed creates), never
    # timeout_seconds.
    #
    # Rejection threshold is `effective > max` — the Gateway long-read
    # margin is NOT part of this business limit. A Pydantic field constraint
    # is deliberately NOT used: canonical timeout_millis is normalized into
    # timeout_seconds AFTER field validation, so field revalidation may
    # never fire (Cindy 8e21955c). The seconds-domain float comparison has
    # no integer-truncation hole: millis → seconds is exact IEEE-754
    # division (e.g. 1800.0009s > 1800.0 is rejected); NaN/Infinity/
    # negative/zero fail closed via math.isfinite + the chained comparison.
    # max_task_timeout_seconds (AF_SANDBOX_MAX_TASK_TIMEOUT_SECONDS, default
    # 1800s = 30min) is lock-step aligned with the Gateway-side key
    # `sandbox.service.max-task-timeout-millis` (default 1800000, ccmax
    # a1687d2f); release config binds both ends through the canonical
    # companion AF_SANDBOX_MAX_TASK_TIMEOUT_MILLIS with fail-fast
    # equivalence checking in load_config (codex 5457b713 MUST-FIX 1).
    if request.timeout_seconds is None:
        request.timeout_seconds = config.execution_timeout_seconds
    if not math.isfinite(request.timeout_seconds) or not (
        0 < request.timeout_seconds <= config.max_task_timeout_seconds
    ):
        raise HTTPException(
            status_code=400,
            detail=(
                "effective task timeout must satisfy 0 < effective <= "
                f"{config.max_task_timeout_seconds} seconds; got "
                f"timeout_seconds={request.timeout_seconds!r}, "
                f"timeout_millis={request.timeout_millis!r}"
            ),
        )
    try:
        verify_request_fingerprint(request)
    except CanonicalFingerprintMismatch as error:
        # D13 (26Q3, ccqwen 1f4e16d4 #1): a declared request_fingerprint that
        # does not match the recomputed canonical fingerprint is
        # SELF-CONTRADICTORY CLIENT DATA → 400 → Gateway INVALID_ARGUMENT
        # (was 409). It is NOT a state conflict; a genuine conflict
        # (operation_id already bound to another fingerprint/payload) stays
        # 409 → CONFLICT at the store layer below.
        raise HTTPException(status_code=400, detail=str(error)) from error
    except CanonicalSpecError as error:
        raise HTTPException(status_code=400, detail=str(error)) from error
    # §7.2/§13: freeze the output-limit snapshot at creation time.  An
    # idempotent re-create returns the ORIGINAL task from the store, so the
    # original snapshot is kept untouched by any later Nacos update.
    # §7.1 (codex b5a92810, C/H seam): freeze the validated image reference
    # the task will run on.  Set ONCE here: an idempotent re-create returns
    # the ORIGINAL task (original ref kept), execution never re-reads hot
    # config, and a later image change only affects NEW tasks.
    # D11 (task #108, v4-3): both values are frozen BEFORE any store consult
    # so a pre-create tombstone adoption fills exactly the same snapshot an
    # ordinary create would have used.
    frozen_limits = EffectiveOutputLimits(
        **dynamic_config.output_limits_snapshot()
    )
    frozen_image_ref = config.sandbox_image
    # D11 (task #108, v4-4 re-check #1): the authoritative store consult
    # BEFORE the capacity check.  An idempotent replay and the canceled
    # pre-create tombstone need no queue slot, so they must never be
    # rejected by a full queue (cancellation cannot be bypassed by racing
    # capacity); None means the operation is still unknown and a fresh
    # create proceeds.
    try:
        early_decision = await asyncio.to_thread(task_store.find_existing, request)
    except OperationConflictError as error:
        raise HTTPException(status_code=409, detail=str(error)) from error
    except ValueError as error:
        raise HTTPException(status_code=400, detail=str(error)) from error
    if early_decision is not None:
        if early_decision.workspace_result is not None:
            # The workspace state gate refused before any replay answer:
            # no task exists or is returned for this call.
            return CreateTaskResponse(
                task_id="",
                existing=False,
                workspace_result=early_decision.workspace_result,
            )
        return CreateTaskResponse(
            task_id=early_decision.task.task_id,
            status=early_decision.task.status,
            existing=early_decision.existing,
            request_fingerprint=early_decision.task.request_fingerprint,
        )
    task_id = str(uuid.uuid4())
    task = Task(
        task_id=task_id,
        status=TaskStatus.QUEUED,
        request=request,
        effective_output_limits=frozen_limits,
        runtime_image_ref=frozen_image_ref,
    )
    # D13 (26Q3, ccqwen 1f4e16d4 #4): bounded acceptance queue. Reject
    # BEFORE persisting when the queue is already full so no task is ever
    # stored without a queue entry (no orphan). 503 → frozen category
    # OVERLOADED_OR_UNAVAILABLE.
    # D11 (task #108, v4-4 re-check #2): a by_operation cancel may have
    # created a tombstone for this operation between re-check #1 and now —
    # consult the store once more before rejecting, because adopting a
    # tombstone needs no queue slot.  Only a genuinely unknown operation is
    # rejected with 503 while the queue is full.
    if task_queue.full():
        # A full transport queue may be stale residents only (canceled
        # while queued): the durable quota — the real authority — may
        # still have room. Purge before refusing anyone.
        _purge_stale_queue_ids()
    if task_queue.full():
        try:
            full_decision = await asyncio.to_thread(
                task_store.find_existing, request
            )
        except OperationConflictError as error:
            raise HTTPException(status_code=409, detail=str(error)) from error
        except ValueError as error:
            raise HTTPException(status_code=400, detail=str(error)) from error
        if full_decision is not None:
            if full_decision.workspace_result is not None:
                return CreateTaskResponse(
                    task_id="",
                    existing=False,
                    workspace_result=full_decision.workspace_result,
                )
            return CreateTaskResponse(
                task_id=full_decision.task.task_id,
                status=full_decision.task.status,
                existing=full_decision.existing,
                request_fingerprint=full_decision.task.request_fingerprint,
            )
        raise HTTPException(
            status_code=503,
            detail="sandbox task queue is full; retry later",
        )
    # D11 / codex 4334bc9d constraint 1 (v4-4 re-check #3): the final dedup
    # re-check, the insert, the transaction AND the queue admission share
    # ONE store critical section.  When the queue filled between full()
    # above and the admission, the store rolls the just-written row back in
    # the SAME transaction before the QueueFull propagates — a rejected
    # create leaves no durable trace, so the 503 below is honest.
    # (Crash boundary: if the process dies after the transaction commits
    # but before the enqueue returns, the task stays QUEUED in the database
    # and the startup requeue re-enqueues it on the next start — the
    # documented honest resolution.)
    # 这一次调用有意不放进线程池：准入回调必须同步地把任务放进本事件循环的
    # asyncio.Queue（跨线程 put_nowait 不安全，而且只有同步抛出 QueueFull
    # 才能触发存储包在事务内回滚）。
    try:
        decision = task_store.create_with_admission(
            task, admission=_admission_callback(task.task_id)
        )
    except OperationConflictError as error:
        raise HTTPException(status_code=409, detail=str(error)) from error
    except ValueError as error:
        raise HTTPException(status_code=400, detail=str(error)) from error
    except AdmissionExhaustedError as error:
        # The durable admission quota (count of QUEUED tasks) is the
        # authority; the queue-full pre-check above is only a cheap filter.
        logger.warning("sandbox.create.admission_exhausted limit=%s", config.queue_max_size)
        raise HTTPException(
            status_code=503,
            detail="sandbox admission quota exhausted; retry later",
        ) from error
    except asyncio.QueueFull as error:
        raise HTTPException(
            status_code=503,
            detail="sandbox task queue is full; retry later",
        ) from error
    if decision.workspace_result is not None:
        # 200 + machine field: the workspace refused, nothing was created.
        # No task reference is attached — callers decide on this field.
        return CreateTaskResponse(
            task_id="",
            existing=False,
            workspace_result=decision.workspace_result,
        )
    return CreateTaskResponse(
        task_id=decision.task.task_id,
        status=decision.task.status,
        existing=decision.existing,
        request_fingerprint=decision.task.request_fingerprint,
    )


# === 260809-26Q3-stage1-w2 D11 (task #108): POST /tasks/cancel ============
# HTTP mirror of the frozen proto cancelTask RPC (pythonSandbox.proto, codex
# a3aee2ad v3).  Business outcomes answer 200 + body — including the
# business NOT_FOUND (an authoritative "this taskId never existed here");
# failure outcomes follow the D13 convention and are expressed purely by
# HTTP status (400 INVALID_ARGUMENT / 409 CONFLICT), because this service
# has no errorDetail body field and the Gateway maps by status code.
@app.post("/tasks/cancel", response_model=CancelTaskResponse)
async def cancel_task(request: CancelTaskRequest):
    # Deliberate endpoint-side validation (the pydantic model is loose on
    # purpose): the frozen D13 status vocabulary has no 422, so every body
    # defect must answer a plain 400.  proto3 oneof only gives compile-time
    # mutual exclusion; these runtime checks are the service-side equivalent
    # (codex a3aee2ad section 二).
    cancel_request_id = (request.cancel_request_id or "").strip()
    if not cancel_request_id:
        raise HTTPException(
            status_code=400, detail="cancel_request_id must not be empty"
        )
    has_by_task_id = request.by_task_id is not None
    has_by_operation = request.by_operation is not None
    if has_by_task_id == has_by_operation:
        raise HTTPException(
            status_code=400,
            detail="exactly one of by_task_id or by_operation must be set",
        )
    reason = (request.reason or "").strip()
    if has_by_task_id:
        target_task_id = (request.by_task_id.task_id or "").strip()
        if not target_task_id:
            raise HTTPException(
                status_code=400, detail="by_task_id.task_id must not be empty"
            )
        # 取消请求号保留在签名里但存储包不再落库：同一请求重复提交时按任务
        # 当前记录幂等返回。排队中的任务由存储包直接改已取消；运行中的任务
        # 只记取消意图，终态由执行器写回（设计 3.3 规则 5）。
        decision = await asyncio.to_thread(
            task_store.cancel_by_task_id, cancel_request_id, target_task_id, reason
        )
    else:
        operation_id = (request.by_operation.operation_id or "").strip()
        fingerprint = (request.by_operation.request_fingerprint or "").strip()
        if not operation_id or not fingerprint:
            raise HTTPException(
                status_code=400,
                detail=(
                    "by_operation.operation_id and"
                    " by_operation.request_fingerprint must not be empty"
                ),
            )
        try:
            decision = await asyncio.to_thread(
                task_store.cancel_by_operation,
                cancel_request_id,
                operation_id,
                fingerprint,
                reason,
            )
        except OperationConflictError as error:
            # Same operationId, different fingerprint (codex a3aee2ad
            # section 四末: the by_operation path verifies identity before
            # answering) → UNSPECIFIED outcome + CONFLICT category → 409.
            raise HTTPException(status_code=409, detail=str(error)) from error
        except ValueError as error:
            # 操作号或指纹不合格式（runId:toolCallId:attempt / sha256:<64 位
            # 十六进制>）是参数错误 → 400。
            raise HTTPException(status_code=400, detail=str(error)) from error
    # The actual stop signal for a RUNNING task travels the cancel registry
    # OUTSIDE the store lock: pool Future cancellation / cancel-marker write
    # are best-effort deliveries, and the durable CANCELED terminal state is
    # only ever written by complete_execution once the execution layer
    # reports real observed evidence (d6841a2e rules 2+4).  A repeated or
    # replayed CANCEL_INTENT_RECORDED re-requests idempotently (the handle
    # deduplicates).
    if (
        decision.outcome == CancelOutcome.CANCEL_INTENT_RECORDED.value
        and decision.task_id
    ):
        stop_newly_requested = cancel_registry.request_stop(decision.task_id)
        logger.info(
            "TASK_CANCEL_STOP task=%s newly_requested=%s outcome=%s reason=%s",
            decision.task_id,
            stop_newly_requested,
            decision.outcome,
            reason or "none",
        )
    return CancelTaskResponse(
        outcome=CancelOutcome(decision.outcome),
        task_id=decision.task_id,
        status=decision.status,
        error=None,
    )


@app.post("/workspaces/acquire", response_model=AcquireWorkspaceResponse)
async def acquire_workspace(request: AcquireWorkspaceRequest):
    """取得或创建工作区.

    Business outcomes answer 200 + the workspace/workspace_result body per
    the frozen transport contract (presence decides; the error channel is
    reserved for transport faults). The sandbox never judges Run-level
    eligibility here — a first acquisition simply creates or returns the
    Run's workspace; callers that must check Run state do it before
    calling.
    """
    response = await asyncio.to_thread(task_store.acquire_workspace, request)
    if response.workspace_result is not None:
        logger.info(
            "WORKSPACE_ACQUIRE_REFUSED run=%s result=%s",
            request.run_id, response.workspace_result.value,
        )
    else:
        logger.info(
            "WORKSPACE_ACQUIRED run=%s workspace=%s generation=%s status=%s",
            request.run_id,
            response.workspace.workspace_id,
            response.workspace.workspace_generation,
            response.workspace.status.value,
        )
    return response


@app.post("/workspaces/delete", response_model=DeleteWorkspaceResponse)
async def delete_workspace(request: DeleteWorkspaceRequest):
    """Delete a workspace (manual unconditional path and the expiry
    coordinator's conditional path share this entry).

    Phase 1 flips the durable state to DELETING (a concurrent worker
    acquire loses in the store lock); phase 2 removes the directory and
    only a CONFIRMED removal writes the irrevocable DELETED audit row. A
    failed removal keeps the retryable DELETING state — repeat calls
    continue the removal. A conditional delete whose scan-time activity
    moment no longer matches is refused with REVOKED_NEW_ACTIVITY
    (deleted=false, retryable_failure=false): nothing was deleted and the
    coordinator revokes its cleanup mark.
    """
    decision = await asyncio.to_thread(
        task_store.delete_workspace_begin,
        request.workspace_id,
        request.idempotency_key,
        expected_last_active_at=request.expected_last_active_at,
    )
    if decision.outcome == DELETE_MISSING:
        raise HTTPException(status_code=404, detail="workspace not found")
    if decision.outcome == DELETE_REVOKED:
        logger.info(
            "WORKSPACE_DELETE_REVOKED id=%s (new activity since the scan)",
            request.workspace_id,
        )
        return DeleteWorkspaceResponse(
            deleted=False,
            retryable_failure=False,
            outcome=WorkspaceDeleteOutcome.WORKSPACE_DELETE_REVOKED_NEW_ACTIVITY,
        )
    if decision.outcome == DELETE_BUSY:
        # A concurrent acquire won; the delete retries later.
        return DeleteWorkspaceResponse(
            deleted=False,
            retryable_failure=True,
            outcome=(
                WorkspaceDeleteOutcome.WORKSPACE_DELETE_TEMPORARILY_UNAVAILABLE
            ),
        )
    if decision.outcome == DELETE_DONE:
        return DeleteWorkspaceResponse(
            deleted=True, outcome=WorkspaceDeleteOutcome.WORKSPACE_DELETE_DELETED
        )
    # 进入删除中：DELETING 状态已落库。动磁盘之前，确认没有仍在运行、绑定
    # 这个目录的容器（对账清扫失败留下的崩溃窗口容器，或其他部署的容器）：
    # 不检查就删会把还在跑的容器留在已删除的目录上，而审计行已经写着删除。
    # 任何存疑都保持可重试的删除中状态——重复调用会继续删除。
    if not await asyncio.to_thread(
        verify_workspace_containers_stopped,
        config,
        task_store,
        request.workspace_id,
    ):
        logger.warning(
            "WORKSPACE_DELETE_CONTAINERS_UNVERIFIED id=%s", request.workspace_id
        )
        return DeleteWorkspaceResponse(
            deleted=False,
            retryable_failure=True,
            outcome=(
                WorkspaceDeleteOutcome.WORKSPACE_DELETE_TEMPORARILY_UNAVAILABLE
            ),
        )
    disk_removed = _remove_workspace_directory(request.workspace_id)
    finish = await asyncio.to_thread(
        task_store.delete_workspace_finish, request.workspace_id, disk_removed
    )
    if finish.outcome == DELETE_DONE:
        # Memory hygiene only — the store already terminalized every
        # still-QUEUED task of this workspace when it entered DELETING.
        workspace_deferrals.purge(request.workspace_id)
        logger.info(
            "WORKSPACE_DELETED id=%s idempotency_key=%s",
            request.workspace_id, request.idempotency_key,
        )
        return DeleteWorkspaceResponse(
            deleted=True, outcome=WorkspaceDeleteOutcome.WORKSPACE_DELETE_DELETED
        )
    logger.warning(
        "WORKSPACE_DELETE_RETRYABLE id=%s disk_removed=%s",
        request.workspace_id, disk_removed,
    )
    return DeleteWorkspaceResponse(
        deleted=False,
        retryable_failure=True,
        outcome=WorkspaceDeleteOutcome.WORKSPACE_DELETE_TEMPORARILY_UNAVAILABLE,
    )


@app.post("/workspaces/seal", response_model=SealWorkspaceResponse)
async def seal_workspace(request: SealWorkspaceRequest):
    """Idempotent seal: persist the cleanup intent for one Run.

    Decided under the same state lock that arbitrates acquire and task
    admission, so the create side of an eligibility-to-creation race
    always loses to a persisted seal. The attached workspace (when the
    Run has one) reports its status as-is: sealed after this call, or
    deleting/deleted when a deletion was already underway.
    """
    decision = await asyncio.to_thread(
        task_store.seal_workspace, request.run_id, request.idempotency_key
    )
    logger.info(
        "WORKSPACE_SEALED run=%s workspace=%s status=%s",
        request.run_id,
        decision.workspace.workspace_id if decision.workspace else None,
        decision.workspace.status.value if decision.workspace else "diskless",
    )
    return SealWorkspaceResponse(
        sealed=decision.sealed,
        workspace=(
            workspace_info(decision.workspace)
            if decision.workspace is not None
            else None
        ),
    )


@app.post("/workspaces/query", response_model=QueryWorkspaceResponse)
async def query_workspace(request: QueryWorkspaceRequest):
    """Read-only three-state query for one Run; never creates a record.

    NOT_FOUND means this instance holds no record of the Run — callers
    must not read it as a successful deletion (the disk may live on
    another lane or another deployment generation's instance), and after
    a persisted seal it marks unclear routing/state rather than a
    confirmed diskless Run. Only FOUND_DELETED vouches a completed
    deletion (with the old identity attached); FOUND without a workspace
    is the durable diskless seal.
    """
    decision = await asyncio.to_thread(task_store.query_workspace, request.run_id)
    response = QueryWorkspaceResponse(outcome=decision.outcome)
    if decision.workspace is not None:
        response.workspace = workspace_info(decision.workspace)
        # 改造前的「无目录封存」单独记录（run_seal）已并入工作区表：封存是
        # 工作区的一种状态，这类行 last_active_at 为空，按空处理即可。
        if decision.workspace.last_active_at is not None:
            response.last_active_at = format_activity_utc(
                decision.workspace.last_active_at
            )
        if decision.workspace.deleted_at is not None:
            response.deleted_at = format_activity_utc(
                decision.workspace.deleted_at
            )
    return response


@app.post(
    "/workspaces/expiry-candidates",
    response_model=ListWorkspaceExpiryCandidatesResponse,
)
async def list_workspace_expiry_candidates(
    request: ListWorkspaceExpiryCandidatesRequest,
):
    """One bounded page of non-DELETED workspaces recorded in the store.

    The rows come from the shared store (every instance reads the same
    table); the coordinator walks pages across every deployment generation
    and re-checks each row (due-ness with its current retention
    configuration, lane ownership from its database) before acting; DELETED
    audit rows stay per-Run queryable forever and never appear here. A
    page_token that is not a workspace_id is rejected at the edge (400).
    """
    candidates, next_token = await asyncio.to_thread(
        task_store.list_workspace_expiry_candidates,
        request.page_size,
        request.page_token,
    )
    return ListWorkspaceExpiryCandidatesResponse(
        candidates=candidates, next_page_token=next_token
    )


@app.get("/tasks/{task_id}", response_model=Task)
async def get_task(task_id: str):
    task = await asyncio.to_thread(task_store.get, task_id)
    if task is None:
        raise HTTPException(status_code=404, detail="Task not found")
    return task


@app.get("/operations/{operation_id}", response_model=OperationLookupResponse)
async def get_task_by_operation_id(operation_id: str):
    task = await asyncio.to_thread(task_store.get_by_operation_id, operation_id)
    if task is None:
        return OperationLookupResponse(found=False)
    return OperationLookupResponse(
        found=True,
        task_id=task.task_id,
        status=task.status,
        request_fingerprint=task.request_fingerprint,
    )


@app.get("/internal/inflight-image-refs", response_model=InflightImageRefsResponse)
async def get_inflight_image_refs():
    """镜像清理脚本的只读接口：排队中与运行中的任务正在引用的镜像。

    这些镜像不能删；只被终态任务引用过的镜像不在名单里。脚本调用失败时自己
    按一次都不删处理，所以这里只回答数据，不做判断。
    """
    refs = await asyncio.to_thread(task_store.list_inflight_image_refs)
    return InflightImageRefsResponse(refs=refs)


@app.get("/tasks/{task_id}/result", response_model=ExecuteResult)
async def get_task_result(task_id: str):
    task = await asyncio.to_thread(task_store.get, task_id)
    if task is None:
        raise HTTPException(status_code=404, detail="Task not found")
    if task.status != TaskStatus.SUCCEEDED:
        if task.status in {TaskStatus.FAILED, TaskStatus.CANCELED}:
            if task.result is not None:
                return task.result
            terminal_status = task.status.value.lower()
            # D13 (26Q3, ccqwen 1f4e16d4 #3): a TERMINAL task without a
            # persisted result is an execution-entry INTERNAL failure (e.g.
            # restart-recovery gap), not a client argument defect → JSON 500
            # → Gateway DOWNSTREAM_FAILURE (was bare 400, which the Gateway
            # would mis-map to INVALID_ARGUMENT).
            raise HTTPException(
                status_code=500,
                detail=f"Task {terminal_status} without result: {task.error}",
            )
        # D13 (26Q3, ccqwen 1f4e16d4 #2): task not finished yet. 425 Too
        # Early is an UNKNOWN 4xx to the Gateway mapping → UNSPECIFIED with
        # the downstream status preserved → Gateway fails closed and keeps
        # polling, instead of misreading a live task as a terminal 409
        # CONFLICT (the pre-D13 behavior).
        raise HTTPException(
            status_code=425,
            detail=f"Task not finished. Status: {task.status}",
        )
    return task.result
