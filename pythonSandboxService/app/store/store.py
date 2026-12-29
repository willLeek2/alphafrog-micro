"""存储包的对外类：服务层只跟它打交道。

每个公开方法从连接池借一个连接、跑一个事务，再把决定对象返回给服务层。
类名沿用改造前的 DurableTaskStore（状态现在持久在 PostgreSQL 里，仍然「持久」），
方法名也沿用；语义变了的两个已改名：find_existing（只读的重复提交检查，不再补写请求体）、
list_queued_tasks（启动时只取排队中的任务，运行中的任务交给租约到期清理）。
"""
from __future__ import annotations

import uuid
from typing import Callable, List, Optional, Sequence, Tuple

import psycopg

from app.models import (
    AcquireWorkspaceRequest,
    AcquireWorkspaceResponse,
    ExecuteRequest,
    ExecuteResult,
    Task,
    WorkspaceExpiryCandidate,
    WorkspaceState,
)
from app.store import file_holders, tasks, versions, workspaces
from app.store._pool import ConnectionPool
from app.store.contracts import (
    DELETE_MISSING,
    CancelDecision,
    CompletionCandidate,
    ContainerReclaimVerdict,
    CreateDecision,
    DeleteDecision,
    ExclusiveBegin,
    QueryDecision,
    RECLAIM_UNTOUCHED,
    SealDecision,
)


def _is_uuid(value: str) -> bool:
    """外部传来的任务号、工作区号必须是 UUID；不是就按「不存在」处理，与改造前查不到字典键一致。"""
    try:
        uuid.UUID(value)
    except (ValueError, AttributeError, TypeError):
        return False
    return True


class DurableTaskStore:
    def __init__(
        self,
        conninfo: str,
        *,
        instance_id: str,
        queue_cap: Optional[int] = 128,
        lease_seconds: float = 90.0,
        queue_wait_seconds: float = 30.0,
        retention_days: int = 30,
        workspace_creation_enabled: bool = True,
        max_connections: int = 8,
    ):
        """conninfo 是 libpq 连接串（postgresql://...）；instance_id 是本实例的身份，写进租约的持有实例字段。

        queue_cap 是排队上限（None 表示不限）；lease_seconds 是租约到期时长，续租间隔由服务层安排；
        queue_wait_seconds 是从登记时刻起的排队等待上限；retention_days 是历史记录保留天数。
        """
        if not instance_id:
            raise ValueError("instance_id must not be blank")
        self.instance_id = instance_id
        self.queue_cap = queue_cap
        self.lease_seconds = lease_seconds
        self.queue_wait_seconds = queue_wait_seconds
        self.retention_days = retention_days
        self.workspace_creation_enabled = workspace_creation_enabled
        self._pool = ConnectionPool(
            lambda: psycopg.connect(conninfo, autocommit=True, options="-c timezone=UTC"),
            max_size=max_connections,
        )

    def close(self) -> None:
        """关闭连接池；之后不能再调用任何方法。"""
        self._pool.close()

    # ------------------------------------------------------------ 任务：登记

    def create_with_admission(self, task: Task, admission: Optional[Callable[[], object]] = None) -> CreateDecision:
        """登记任务；新任务登记成功后在同一个事务里调用 admission（通常是放进本地执行队列）。

        admission 抛异常时整个事务回滚，任务不留记录，与改造前一致；重复提交不调用 admission。
        调用期间持有的是跨实例的排队名额锁，所以 admission 必须立即返回：不能阻塞等待，
        也不能再向本存储包借连接。
        """
        with self._pool.connection() as conn:
            with conn.transaction():
                decision = tasks.create_task(
                    conn, task=task, queue_cap=self.queue_cap,
                    creation_enabled=self.workspace_creation_enabled,
                )
                if admission is not None and decision.task is not None and not decision.existing:
                    admission()
        return decision

    def find_existing(self, request: ExecuteRequest) -> Optional[CreateDecision]:
        """登记前的重复提交检查（只读）。"""
        with self._pool.connection() as conn:
            return tasks.find_existing(
                conn, request=request, creation_enabled=self.workspace_creation_enabled
            )

    # ------------------------------------------------------------ 任务：开始与写回

    def begin_execution_exclusive(self, task_id: str) -> ExclusiveBegin:
        if not _is_uuid(task_id):
            return ExclusiveBegin(task=None)
        with self._pool.connection() as conn:
            return tasks.begin_execution_exclusive(
                conn, task_id=task_id, instance_id=self.instance_id, lease_seconds=self.lease_seconds
            )

    def complete_execution(self, task_id: str, candidate: CompletionCandidate) -> Task:
        with self._pool.connection() as conn:
            return tasks.complete_execution(
                conn, task_id=task_id, instance_id=self.instance_id, candidate=candidate
            )

    # ------------------------------------------------------------ 任务：读取

    def get(self, task_id: str) -> Optional[Task]:
        if not _is_uuid(task_id):
            return None
        with self._pool.connection() as conn:
            return tasks.get_task(conn, task_id)

    def get_by_operation_id(self, operation_id: str) -> Optional[Task]:
        with self._pool.connection() as conn:
            return tasks.get_by_operation_id(conn, operation_id)

    def list_queued_tasks(self, limit: int = 1000) -> List[Task]:
        """启动时取排队中的任务（按登记先后），交给服务层重新入队。"""
        with self._pool.connection() as conn:
            return tasks.list_queued_tasks(conn, limit=limit)

    def list_inflight_image_refs(self) -> List[str]:
        """排队中与运行中的任务引用的镜像（去重）。镜像清理脚本的只读接口用它。"""
        with self._pool.connection() as conn:
            return tasks.list_inflight_image_refs(conn)

    # ------------------------------------------------------------ 任务：取消

    def cancel_by_task_id(self, cancel_request_id: str, task_id: str, reason: str) -> CancelDecision:
        """按任务号取消。cancel_request_id 保留在签名里但不再落库：重复提交返回任务当前记录。"""
        del cancel_request_id
        if not _is_uuid(task_id):
            return CancelDecision("NOT_FOUND", None, None)
        with self._pool.connection() as conn:
            return tasks.cancel_by_task_id(conn, task_id=task_id, reason=reason)

    def cancel_by_operation(
        self, cancel_request_id: str, operation_id: str, request_fingerprint: str, reason: str
    ) -> CancelDecision:
        """按操作号取消；操作号还没登记时登记一条没有请求体的已取消任务。"""
        del cancel_request_id
        with self._pool.connection() as conn:
            return tasks.cancel_by_operation(
                conn, operation_id=operation_id, fingerprint=request_fingerprint, reason=reason
            )

    # ------------------------------------------------------------ 容器身份

    def prepare_container_identity(self, task_id: str, deployment_id: str = "stable") -> dict:
        with self._pool.connection() as conn:
            return tasks.prepare_container_identity(
                conn, task_id=task_id, instance_id=self.instance_id, deployment_id=deployment_id
            )

    def record_container_id(self, task_id: str, container_id: Optional[str]) -> None:
        with self._pool.connection() as conn:
            tasks.record_container_id(conn, task_id=task_id, container_id=container_id)

    def container_reclaim_verdict(self, task_id: str) -> ContainerReclaimVerdict:
        """启动对账的只读裁决：任务状态与租约（按数据库时钟算）还撑不撑得起一个活容器。

        查不到行（包括任务号不是 UUID 这种查不到的情形）判「不碰」，与分类函数
        对「查无此任务」判身份不符、绝不触碰的既有口径一致；查询语句本身抛出的
        异常向上传给调用方，由它放行容器并单独计数上报。
        """
        if not _is_uuid(task_id):
            return ContainerReclaimVerdict(found=False, verdict=RECLAIM_UNTOUCHED)
        with self._pool.connection() as conn:
            return tasks.container_reclaim_verdict(conn, task_id=task_id)

    # ------------------------------------------------------------ 后台动作

    def renew_leases(self, task_ids: Sequence[str]) -> int:
        """给本实例正在执行的指定任务续租（只续其中仍是运行中、且归本实例持有的）。返回续上的条数。

        调用方只点名工作进程正在执行的任务：执行过程异常退出的任务不再被点名，租约到期后记失败。
        名单为空时不碰数据库。
        """
        task_ids = list(task_ids)
        if not task_ids:
            return 0
        with self._pool.connection() as conn:
            return tasks.renew_leases(
                conn, instance_id=self.instance_id, lease_seconds=self.lease_seconds, task_ids=task_ids
            )

    def expire_leases(self, batch: int = 100) -> Tuple[int, int, int]:
        """把到期的运行中任务记失败并处理所属工作区，返回 (任务数, 标脏的工作区数, 一并记失败的排队任务数)。"""
        with self._pool.connection() as conn:
            return tasks.expire_leases(conn, batch=batch)

    def fail_queue_timeouts(self, build_result: Optional[Callable[[Task, int], ExecuteResult]] = None) -> int:
        """把等待超过上限的排队任务记失败（排队超时）。返回条数。"""
        with self._pool.connection() as conn:
            return tasks.fail_queue_timeouts(
                conn, wait_seconds=self.queue_wait_seconds, build_result=build_result
            )

    def sweep_retention(self) -> Tuple[int, int]:
        """历史数据清理：终态任务、已删除的工作区行、没有目录的封存行满保留期删行。返回 (任务数, 工作区数)。"""
        with self._pool.connection() as conn:
            with conn.transaction():
                removed_tasks = tasks.sweep_task_retention(conn, retention_days=self.retention_days)
                removed_workspaces = workspaces.sweep_workspace_retention(
                    conn, retention_days=self.retention_days
                )
        return removed_tasks, removed_workspaces

    # ------------------------------------------------------------ 工作区

    def acquire_workspace(self, request: AcquireWorkspaceRequest) -> AcquireWorkspaceResponse:
        with self._pool.connection() as conn:
            return workspaces.acquire_workspace(
                conn,
                workspace_id=str(uuid.uuid4()),
                run_id=request.run_id,
                known_workspace_id=request.known_workspace_id,
                known_generation=request.known_workspace_generation,
                creation_enabled=self.workspace_creation_enabled,
            )

    def get_workspace(self, workspace_id: str) -> Optional[WorkspaceState]:
        if not _is_uuid(workspace_id):
            return None
        with self._pool.connection() as conn:
            return workspaces.get_workspace(conn, workspace_id)

    def seal_workspace(self, run_id: str, idempotency_key: str) -> SealDecision:
        with self._pool.connection() as conn:
            return workspaces.seal_workspace(conn, run_id=run_id, idempotency_key=idempotency_key)

    def query_workspace(self, run_id: str) -> QueryDecision:
        with self._pool.connection() as conn:
            return workspaces.query_workspace(conn, run_id)

    def list_workspace_expiry_candidates(
        self, page_size: int, page_token: str = ""
    ) -> Tuple[List[WorkspaceExpiryCandidate], str]:
        with self._pool.connection() as conn:
            return workspaces.list_workspace_expiry_candidates(
                conn, page_size=page_size, page_token=page_token
            )

    def delete_workspace_begin(
        self, workspace_id: str, idempotency_key: str, expected_last_active_at: Optional[str] = None
    ) -> DeleteDecision:
        if not _is_uuid(workspace_id):
            return DeleteDecision(outcome=DELETE_MISSING)
        with self._pool.connection() as conn:
            return workspaces.delete_workspace_begin(
                conn,
                workspace_id=workspace_id,
                idempotency_key=idempotency_key,
                expected_last_active_at=expected_last_active_at,
            )

    def delete_workspace_finish(self, workspace_id: str, disk_removed: bool) -> DeleteDecision:
        if not _is_uuid(workspace_id):
            return DeleteDecision(outcome=DELETE_MISSING)
        with self._pool.connection() as conn:
            return workspaces.delete_workspace_finish(conn, workspace_id=workspace_id, disk_removed=disk_removed)

    def find_workspace_version_by_idempotency(self, idempotency_key: str):
        with self._pool.connection() as conn:
            return versions.find_by_idempotency(conn, idempotency_key)

    def find_workspace_version_by_id(self, version_id: str):
        if not _is_uuid(version_id):
            return None
        with self._pool.connection() as conn:
            return versions.find_by_id(conn, version_id)

    def confirm_workspace_persist_idle(
        self, workspace_id: str, run_id: str, generation: str = ""
    ):
        if not _is_uuid(workspace_id):
            return None
        with self._pool.connection() as conn:
            return versions.confirm_persist_idle(
                conn, workspace_id=workspace_id, run_id=run_id, generation=generation
            )

    def recheck_workspace_persist_idle(
        self, workspace_id: str, last_active_at, generation: str = ""
    ):
        if not _is_uuid(workspace_id):
            return False
        with self._pool.connection() as conn:
            return versions.recheck_persist_idle(
                conn,
                workspace_id=workspace_id,
                last_active_at=last_active_at,
                generation=generation,
            )

    def insert_workspace_version(self, **kwargs):
        with self._pool.connection() as conn:
            return versions.insert_version(conn, **kwargs)

    def list_stale_workspace_versions(self, logical_workspace_id: str, keep: int = versions.MAX_KEPT_VERSIONS):
        if not _is_uuid(logical_workspace_id):
            return []
        with self._pool.connection() as conn:
            return versions.list_stale_versions(
                conn, logical_workspace_id=logical_workspace_id, keep=keep
            )

    def list_workspace_versions(self, workspace_id: str, page_size: int, page_token: str):
        if not _is_uuid(workspace_id):
            return [], ""
        if page_token and not _is_uuid(page_token):
            return [], ""
        with self._pool.connection() as conn:
            return versions.list_versions(
                conn, workspace_id=workspace_id, page_size=page_size, page_token=page_token
            )

    def list_expired_workspace_versions(self, page_size: int, page_token: str = ""):
        with self._pool.connection() as conn:
            return versions.list_expired_versions(
                conn, page_size=page_size, page_token=page_token
            )

    def try_begin_workspace_restore(self, workspace_id: str, run_id: str, version_id: str):
        if not _is_uuid(workspace_id) or not _is_uuid(version_id):
            return versions.RestoreLockDecision(outcome="MISSING")
        with self._pool.connection() as conn:
            return versions.try_begin_restore(
                conn, workspace_id=workspace_id, run_id=run_id, version_id=version_id
            )

    def finish_workspace_restore(
        self, workspace_id: str, version_id: str, retention_days: int = 30
    ) -> None:
        if not _is_uuid(workspace_id) or not _is_uuid(version_id):
            return
        with self._pool.connection() as conn:
            versions.finish_restore(
                conn,
                workspace_id=workspace_id,
                version_id=version_id,
                retention_days=retention_days,
            )

    def abort_workspace_restore(self, workspace_id: str) -> None:
        if not _is_uuid(workspace_id):
            return
        with self._pool.connection() as conn:
            versions.abort_restore(conn, workspace_id=workspace_id)

    # ------------------------------------------------------------ 文件写占用槽与租约

    def begin_file_holder(
        self, workspace_id: str, holder_id: str, ttl_seconds: float
    ) -> file_holders.FileHolderAdmission:
        """抢占用槽并登记文件写租约（Begin/替换/删除共用）。"""
        if not _is_uuid(workspace_id) or not _is_uuid(holder_id):
            return file_holders.FileHolderAdmission(
                outcome=file_holders.WORKSPACE_NOT_FOUND
            )
        with self._pool.connection() as conn:
            return file_holders.acquire_file_holder(
                conn,
                workspace_id=workspace_id,
                holder_id=holder_id,
                ttl_seconds=ttl_seconds,
            )

    def recheck_file_holder(
        self, workspace_id: str, holder_id: str
    ) -> file_holders.FileHolderRecheck:
        """短事务复核状态 ACTIVE、持有者一致、租约未过期。"""
        if not _is_uuid(workspace_id) or not _is_uuid(holder_id):
            return file_holders.FileHolderRecheck(
                outcome=file_holders.WORKSPACE_NOT_FOUND
            )
        with self._pool.connection() as conn:
            return file_holders.recheck_file_holder(
                conn, workspace_id=workspace_id, holder_id=holder_id
            )

    def renew_file_holder(
        self, workspace_id: str, holder_id: str, ttl_seconds: float
    ):
        """刷新仍未过期的自有租约；返回新的 expires_at 或 None。"""
        if not _is_uuid(workspace_id) or not _is_uuid(holder_id):
            return None
        with self._pool.connection() as conn:
            return file_holders.renew_file_holder(
                conn,
                workspace_id=workspace_id,
                holder_id=holder_id,
                ttl_seconds=ttl_seconds,
            )

    def release_file_holder(
        self, workspace_id: str, holder_id: str
    ) -> file_holders.FileHolderRelease:
        """清空占用槽（仅当仍等于 holder_id）并删除租约行。"""
        if not _is_uuid(workspace_id) or not _is_uuid(holder_id):
            return file_holders.FileHolderRelease()
        with self._pool.connection() as conn:
            return file_holders.release_file_holder(
                conn, workspace_id=workspace_id, holder_id=holder_id
            )

    def expire_file_holders(
        self, batch: int = 100
    ) -> List[file_holders.FileHolderExpiry]:
        """按 expires_at <= now() 释放过期租约并返回处理列表。"""
        with self._pool.connection() as conn:
            return file_holders.expire_file_holders(conn, batch=batch)

    def delete_workspace_version_row(
        self, workspace_id: str, version_id: str, logical_workspace_id: str = ""
    ) -> bool:
        if not _is_uuid(version_id):
            return False
        if workspace_id and not _is_uuid(workspace_id):
            return False
        if logical_workspace_id and not _is_uuid(logical_workspace_id):
            logical_workspace_id = ""
        with self._pool.connection() as conn:
            return versions.delete_version_row(
                conn,
                version_id=version_id,
                workspace_id=workspace_id,
                logical_workspace_id=logical_workspace_id,
            )
