"""文件写操作占用槽与租约表（alphafrog_sandbox_file_holder）的全部事务。

文件写/替换/删除接口与沙箱任务共用工作区行的单写者占用槽 holder_task_id：
Begin（以及替换、删除）在一个事务里按与任务准入相同形状的条件抢槽并登记
一条租约行（holder_id 为服务端生成的文件操作占用编号 UUID）；租约到期后由
过期清理任务按 ``expires_at <= now()`` 释放占用槽、删除租约行并唤醒延后任务。

每个函数接收一个已打开的 psycopg 连接，在自己的 ``with conn.transaction():``
块里完成全部语句；不管理连接借还。
"""
from __future__ import annotations

from dataclasses import dataclass
from datetime import datetime
from typing import List, Optional

from psycopg.rows import dict_row

# 准入结果码；前四个与工作区状态错误码同名，方便服务层直接映射中文消息。
ADMISSION_OK = "OK"
WORKSPACE_BUSY = "WORKSPACE_BUSY"
WORKSPACE_NOT_FOUND = "WORKSPACE_NOT_FOUND"
WORKSPACE_DIRTY = "WORKSPACE_DIRTY"
WORKSPACE_DELETING = "WORKSPACE_DELETING"
WORKSPACE_DELETED = "WORKSPACE_DELETED"


@dataclass(frozen=True)
class FileHolderAdmission:
    """抢占用槽并登记租约的结论。expires_at 是数据库时钟算出的租约到期时刻。"""

    outcome: str
    expires_at: Optional[datetime] = None


@dataclass(frozen=True)
class FileHolderRecheck:
    """短事务复核的结论：状态 ACTIVE、持有者一致、租约仍存在且未过期。"""

    outcome: str
    status: Optional[str] = None


@dataclass(frozen=True)
class FileHolderRelease:
    """释放占用槽与租约的结论。"""

    released: bool = False
    slot_cleared: bool = False
    lease_deleted: bool = False


@dataclass(frozen=True)
class FileHolderExpiry:
    """一条被过期清理收口的租约：持有编号、所属工作区、是否清空了占用槽。"""

    holder_id: str
    workspace_id: str
    slot_cleared: bool = False


def _status_outcome(status: Optional[str]) -> str:
    if status is None:
        return WORKSPACE_NOT_FOUND
    if status == "ACTIVE":
        return WORKSPACE_BUSY
    if status == "DIRTY":
        return WORKSPACE_DIRTY
    if status in ("DELETING", "SEALED"):
        # SEALED 与基线一致映射到「即将删除」。
        return WORKSPACE_DELETING
    if status == "DELETED":
        return WORKSPACE_DELETED
    return WORKSPACE_BUSY


def _recheck_status_outcome(status: Optional[str]) -> str:
    if status is None:
        return WORKSPACE_NOT_FOUND
    if status == "ACTIVE":
        return "OK"
    if status == "DIRTY":
        return WORKSPACE_DIRTY
    if status in ("DELETING", "SEALED"):
        return WORKSPACE_DELETING
    if status == "DELETED":
        return WORKSPACE_DELETED
    return WORKSPACE_DELETING


# 与基线任务准入（store/tasks.py 299–320 行）同形状：跳过已上锁行、只接受
# ACTIVE 且空闲的槽、未过期的恢复锁也会挡住文件写操作（恢复进行中返回 BUSY）。
_ACQUIRE_SLOT_SQL = """
WITH picked AS (
    SELECT workspace_id FROM alphafrog_sandbox_workspace
     WHERE workspace_id = %s AND status = 'ACTIVE' AND holder_task_id IS NULL
       AND (
             restore_in_progress IS NOT TRUE
             OR restore_lock_expires_at IS NULL
             OR restore_lock_expires_at < now()
       )
     FOR UPDATE SKIP LOCKED
)
UPDATE alphafrog_sandbox_workspace w
   SET holder_task_id = %s, last_active_at = now(), status_changed_at = now(),
       restore_in_progress = FALSE, restore_lock_expires_at = NULL
  FROM picked WHERE w.workspace_id = picked.workspace_id
RETURNING w.workspace_id
"""


def acquire_file_holder(
    conn,
    *,
    workspace_id: str,
    holder_id: str,
    ttl_seconds: float,
) -> FileHolderAdmission:
    """一个事务内抢占用槽并登记租约行（Begin / 替换 / 删除共用）。

    抢不到时重读当前状态：ACTIVE 返回 WORKSPACE_BUSY（可重试），其他状态返回
    对应状态错误码。抢到后同事务插入租约行并返回数据库算出的 expires_at。
    """
    with conn.transaction():
        with conn.cursor(row_factory=dict_row) as cur:
            cur.execute(_ACQUIRE_SLOT_SQL, (workspace_id, holder_id))
            picked = cur.fetchone()
            if picked is None:
                cur.execute(
                    "SELECT status FROM alphafrog_sandbox_workspace WHERE workspace_id = %s",
                    (workspace_id,),
                )
                row = cur.fetchone()
                status = row["status"] if row is not None else None
                return FileHolderAdmission(outcome=_status_outcome(status))
            cur.execute(
                "INSERT INTO alphafrog_sandbox_file_holder"
                " (holder_id, workspace_id, expires_at)"
                " VALUES (%s, %s, now() + make_interval(secs => %s))"
                " RETURNING expires_at",
                (holder_id, workspace_id, ttl_seconds),
            )
            lease = cur.fetchone()
            return FileHolderAdmission(
                outcome=ADMISSION_OK,
                expires_at=lease["expires_at"] if lease is not None else None,
            )


def recheck_file_holder(conn, *, workspace_id: str, holder_id: str) -> FileHolderRecheck:
    """短事务复核（FOR UPDATE）：状态仍为 ACTIVE、槽仍归本操作、租约存在且未过期。

    复核逻辑与 Finish 第一个短事务、替换与删除的复核共用。状态非 ACTIVE 按
    规则 4 映射；持有者不符或租约已过期/不存在返回 WORKSPACE_BUSY。
    """
    with conn.transaction():
        with conn.cursor(row_factory=dict_row) as cur:
            cur.execute(
                "SELECT status, holder_task_id FROM alphafrog_sandbox_workspace"
                " WHERE workspace_id = %s FOR UPDATE",
                (workspace_id,),
            )
            row = cur.fetchone()
            if row is None:
                return FileHolderRecheck(outcome=WORKSPACE_NOT_FOUND)
            status = row["status"]
            outcome = _recheck_status_outcome(status)
            if outcome != "OK":
                return FileHolderRecheck(outcome=outcome, status=status)
            current_holder = row["holder_task_id"]
            if current_holder is None or str(current_holder) != holder_id:
                return FileHolderRecheck(outcome=WORKSPACE_BUSY, status=status)
            cur.execute(
                "SELECT 1 FROM alphafrog_sandbox_file_holder"
                " WHERE holder_id = %s AND workspace_id = %s AND expires_at > now()",
                (holder_id, workspace_id),
            )
            if cur.fetchone() is None:
                return FileHolderRecheck(outcome=WORKSPACE_BUSY, status=status)
            return FileHolderRecheck(outcome="OK", status=status)


def renew_file_holder(
    conn,
    *,
    workspace_id: str,
    holder_id: str,
    ttl_seconds: float,
) -> Optional[datetime]:
    """续租（WriteChunk）：只刷新仍未过期的自有租约，返回新的到期时刻；续不上返回 None。"""
    with conn.transaction():
        with conn.cursor(row_factory=dict_row) as cur:
            cur.execute(
                "UPDATE alphafrog_sandbox_file_holder"
                " SET expires_at = now() + make_interval(secs => %s)"
                " WHERE holder_id = %s AND workspace_id = %s AND expires_at > now()"
                " RETURNING expires_at",
                (ttl_seconds, holder_id, workspace_id),
            )
            row = cur.fetchone()
            return row["expires_at"] if row is not None else None


def release_file_holder(conn, *, workspace_id: str, holder_id: str) -> FileHolderRelease:
    """短事务释放：清空占用槽（仅当仍等于本操作 holder_id）并删除自己的租约行。

    Finish 第二个短事务、Abort、替换与删除的释放以及失败后的立即释放都走这里。
    """
    with conn.transaction():
        with conn.cursor() as cur:
            cur.execute(
                "UPDATE alphafrog_sandbox_workspace"
                " SET holder_task_id = NULL, status_changed_at = now()"
                " WHERE workspace_id = %s AND holder_task_id = %s",
                (workspace_id, holder_id),
            )
            slot_cleared = cur.rowcount == 1
            cur.execute(
                "DELETE FROM alphafrog_sandbox_file_holder"
                " WHERE holder_id = %s AND workspace_id = %s",
                (holder_id, workspace_id),
            )
            lease_deleted = cur.rowcount >= 1
            return FileHolderRelease(
                released=bool(slot_cleared or lease_deleted),
                slot_cleared=slot_cleared,
                lease_deleted=lease_deleted,
            )


def expire_file_holders(conn, *, batch: int = 100) -> List[FileHolderExpiry]:
    """租约过期清理：按 ``expires_at <= now()`` 收口一批过期租约。

    同一事务里删除租约行并执行 UPDATE：仅当占用槽仍等于过期 holder_id 且工作区
    行处于非终态（ACTIVE/DIRTY）时才清空 holder_task_id 并刷新 status_changed_at，
    不改已删除或已封存行的 status_changed_at。返回本事务处理掉的租约列表，暂存
    文件清理与唤醒由服务层在提交后按列表完成。
    """
    if batch <= 0:
        return []
    expired: List[FileHolderExpiry] = []
    with conn.transaction():
        with conn.cursor(row_factory=dict_row) as cur:
            cur.execute(
                "SELECT holder_id, workspace_id FROM alphafrog_sandbox_file_holder"
                " WHERE expires_at <= now()"
                " ORDER BY expires_at"
                " FOR UPDATE SKIP LOCKED"
                " LIMIT %s",
                (batch,),
            )
            rows = cur.fetchall()
            for row in rows:
                holder_id = str(row["holder_id"])
                workspace_id = str(row["workspace_id"])
                cur.execute(
                    "DELETE FROM alphafrog_sandbox_file_holder"
                    " WHERE holder_id = %s AND workspace_id = %s",
                    (holder_id, workspace_id),
                )
                cur.execute(
                    "UPDATE alphafrog_sandbox_workspace"
                    " SET holder_task_id = NULL, status_changed_at = now()"
                    " WHERE workspace_id = %s AND holder_task_id = %s"
                    " AND status IN ('ACTIVE', 'DIRTY')",
                    (workspace_id, holder_id),
                )
                expired.append(
                    FileHolderExpiry(
                        holder_id=holder_id,
                        workspace_id=workspace_id,
                        slot_cleared=cur.rowcount == 1,
                    )
                )
    return expired
