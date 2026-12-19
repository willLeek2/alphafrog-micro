"""沙箱工作区归档版本表：短事务确认空闲、写入版本行、列出待淘汰版本、恢复锁与删除行。"""

from __future__ import annotations

import base64
import binascii
import json
import uuid
from dataclasses import dataclass
from datetime import datetime, timezone
from typing import List, Optional, Sequence, Tuple

from psycopg.rows import dict_row

from app.store._rows import from_db_time, jsonb, to_db_time


MAX_KEPT_VERSIONS = 3
RESTORE_LOCK_SECONDS = 600.0


@dataclass(frozen=True)
class VersionRow:
    version_id: str
    logical_workspace_id: str
    workspace_id: str
    run_id: str
    user_id: str
    workspace_generation: str
    parent_version_id: Optional[str]
    object_key: str
    archive_sha256: str
    archive_size_bytes: int
    file_count: int
    status: str
    terminal_status: str
    completed_at: datetime
    idempotency_key: str
    source_task_id: Optional[str]
    reject_reason: Optional[str]
    soft_limit_exceeded: bool
    skipped_entries: Tuple[str, ...]
    created_at: datetime
    last_used_at: datetime
    expires_at: Optional[datetime]


@dataclass(frozen=True)
class PersistIdleSnapshot:
    workspace_id: str
    run_id: str
    generation: str
    last_active_at: Optional[datetime]
    restored_version_id: Optional[str]


@dataclass(frozen=True)
class RestoreLockDecision:
    outcome: str
    restored_version_id: Optional[str] = None


def encode_expired_page_token(expires_at: datetime, version_id: str) -> str:
    """Encode the expired-list cursor as (expires_at, version_id) so the next
    page does not look up a row that may already have been deleted."""
    aware = expires_at if expires_at.tzinfo else expires_at.replace(tzinfo=timezone.utc)
    stamp = aware.astimezone(timezone.utc).strftime("%Y-%m-%dT%H:%M:%S.%fZ")
    raw = f"{stamp}|{version_id}".encode("utf-8")
    return base64.urlsafe_b64encode(raw).decode("ascii").rstrip("=")


def decode_expired_page_token(token: str) -> Tuple[datetime, str]:
    padded = token + "=" * ((4 - len(token) % 4) % 4)
    try:
        payload = base64.urlsafe_b64decode(padded.encode("ascii")).decode("utf-8")
        stamp, version_id = payload.split("|", 1)
        uuid.UUID(version_id)
        if stamp.endswith("Z"):
            stamp = stamp[:-1] + "+00:00"
        expires_at = datetime.fromisoformat(stamp)
        if expires_at.tzinfo is None:
            expires_at = expires_at.replace(tzinfo=timezone.utc)
        return expires_at, version_id
    except (ValueError, AttributeError, TypeError, binascii.Error, UnicodeDecodeError) as error:
        raise ValueError("page_token must be a cursor issued by this method") from error


def _row_to_version(row: dict) -> VersionRow:
    return VersionRow(
        version_id=str(row["version_id"]),
        logical_workspace_id=str(row["logical_workspace_id"]),
        workspace_id=str(row["workspace_id"]),
        run_id=row["run_id"],
        user_id=row["user_id"],
        workspace_generation=row["workspace_generation"],
        parent_version_id=(
            str(row["parent_version_id"]) if row["parent_version_id"] is not None else None
        ),
        object_key=row["object_key"],
        archive_sha256=row["archive_sha256"],
        archive_size_bytes=int(row["archive_size_bytes"]),
        file_count=int(row["file_count"]),
        status=row["status"],
        terminal_status=row["terminal_status"],
        completed_at=from_db_time(row["completed_at"]),
        idempotency_key=row["idempotency_key"],
        source_task_id=(
            str(row["source_task_id"]) if row["source_task_id"] is not None else None
        ),
        reject_reason=row["reject_reason"],
        soft_limit_exceeded=bool(row.get("soft_limit_exceeded")),
        skipped_entries=_skipped_entries_from_row(row.get("skipped_entries")),
        created_at=from_db_time(row["created_at"]),
        last_used_at=from_db_time(row["last_used_at"]),
        expires_at=from_db_time(row["expires_at"]),
    )


def _skipped_entries_from_row(value) -> Tuple[str, ...]:
    if not value:
        return ()
    if isinstance(value, str):
        value = json.loads(value)
    return tuple(str(item) for item in value)


def find_by_idempotency(conn, idempotency_key: str) -> Optional[VersionRow]:
    with conn.cursor(row_factory=dict_row) as cur:
        cur.execute(
            "SELECT * FROM alphafrog_sandbox_workspace_version"
            " WHERE idempotency_key = %s",
            (idempotency_key,),
        )
        row = cur.fetchone()
        return None if row is None else _row_to_version(row)


def find_by_id(conn, version_id: str) -> Optional[VersionRow]:
    with conn.cursor(row_factory=dict_row) as cur:
        cur.execute(
            "SELECT * FROM alphafrog_sandbox_workspace_version WHERE version_id = %s",
            (version_id,),
        )
        row = cur.fetchone()
        return None if row is None else _row_to_version(row)


def _persist_idle_blocked(row: dict, *, run_id: str, generation: str) -> bool:
    if row is None or row["run_id"] != run_id:
        return True
    if row["status"] in ("DELETING", "DELETED"):
        return True
    if row.get("restore_in_progress"):
        return True
    if generation and row["generation"] != generation:
        return True
    if row["holder_task_id"] is not None:
        return True
    return False


def confirm_persist_idle(
    conn, *, workspace_id: str, run_id: str, generation: str = ""
) -> Optional[PersistIdleSnapshot]:
    """短事务：确认单写者空闲、没有排队或运行中任务。忙碌时返回 None。"""
    with conn.transaction():
        with conn.cursor(row_factory=dict_row) as cur:
            cur.execute(
                "SELECT * FROM alphafrog_sandbox_workspace"
                " WHERE workspace_id = %s FOR UPDATE",
                (workspace_id,),
            )
            row = cur.fetchone()
            if _persist_idle_blocked(row, run_id=run_id, generation=generation):
                return None
            cur.execute(
                "SELECT 1 FROM alphafrog_sandbox_task"
                " WHERE workspace_id = %s AND status IN ('QUEUED', 'RUNNING') LIMIT 1",
                (workspace_id,),
            )
            if cur.fetchone() is not None:
                return None
            return PersistIdleSnapshot(
                workspace_id=str(row["workspace_id"]),
                run_id=row["run_id"],
                generation=row["generation"],
                last_active_at=from_db_time(row["last_active_at"]),
                restored_version_id=(
                    str(row["restored_version_id"])
                    if row.get("restored_version_id") is not None
                    else None
                ),
            )


def recheck_persist_idle(
    conn,
    *,
    workspace_id: str,
    last_active_at: Optional[datetime],
    generation: str = "",
) -> bool:
    """压缩上传后再核：工作区仍可归档、单写者仍空、最后活跃时间未变。"""
    with conn.transaction():
        with conn.cursor(row_factory=dict_row) as cur:
            cur.execute(
                "SELECT * FROM alphafrog_sandbox_workspace"
                " WHERE workspace_id = %s FOR UPDATE",
                (workspace_id,),
            )
            row = cur.fetchone()
            if row is None:
                return False
            if _persist_idle_blocked(
                row, run_id=row["run_id"], generation=generation
            ):
                return False
            current = from_db_time(row["last_active_at"])
            return current == last_active_at


def insert_version(
    conn,
    *,
    logical_workspace_id: str,
    workspace_id: str,
    run_id: str,
    user_id: str,
    workspace_generation: str,
    parent_version_id: Optional[str],
    object_key: str,
    archive_sha256: str,
    archive_size_bytes: int,
    file_count: int,
    status: str,
    terminal_status: str,
    completed_at: datetime,
    idempotency_key: str,
    source_task_id: Optional[str],
    reject_reason: Optional[str],
    expires_at: Optional[datetime],
    soft_limit_exceeded: bool = False,
    skipped_entries: Optional[Sequence[str]] = None,
) -> VersionRow:
    version_id = str(uuid.uuid4())
    with conn.transaction():
        with conn.cursor(row_factory=dict_row) as cur:
            cur.execute(
                """
                INSERT INTO alphafrog_sandbox_workspace_version (
                    version_id, logical_workspace_id, workspace_id, run_id, user_id,
                    workspace_generation, parent_version_id, object_key, archive_sha256,
                    archive_size_bytes, file_count, status, terminal_status, completed_at,
                    idempotency_key, source_task_id, reject_reason, expires_at,
                    soft_limit_exceeded, skipped_entries
                ) VALUES (
                    %s, %s, %s, %s, %s,
                    %s, %s, %s, %s,
                    %s, %s, %s, %s, %s,
                    %s, %s, %s, %s,
                    %s, %s
                )
                ON CONFLICT DO NOTHING
                RETURNING *
                """,
                (
                    version_id,
                    logical_workspace_id,
                    workspace_id,
                    run_id,
                    user_id,
                    workspace_generation,
                    parent_version_id,
                    object_key,
                    archive_sha256,
                    archive_size_bytes,
                    file_count,
                    status,
                    terminal_status,
                    to_db_time(completed_at),
                    idempotency_key,
                    source_task_id,
                    reject_reason,
                    to_db_time(expires_at),
                    bool(soft_limit_exceeded),
                    jsonb(list(skipped_entries or ())),
                ),
            )
            inserted = cur.fetchone()
            if inserted is not None:
                return _row_to_version(inserted)
            cur.execute(
                "SELECT * FROM alphafrog_sandbox_workspace_version"
                " WHERE idempotency_key = %s",
                (idempotency_key,),
            )
            existing = cur.fetchone()
            if existing is not None:
                return _row_to_version(existing)
            cur.execute(
                "SELECT * FROM alphafrog_sandbox_workspace_version"
                " WHERE run_id = %s AND completed_at = %s",
                (run_id, to_db_time(completed_at)),
            )
            existing = cur.fetchone()
            if existing is not None:
                return _row_to_version(existing)
            cur.execute(
                "SELECT * FROM alphafrog_sandbox_workspace_version"
                " WHERE object_key = %s",
                (object_key,),
            )
            existing = cur.fetchone()
            if existing is None:
                raise RuntimeError("归档版本唯一约束冲突后读不到已有行")
            return _row_to_version(existing)


def list_stale_versions(
    conn, *, logical_workspace_id: str, keep: int = MAX_KEPT_VERSIONS
) -> List[VersionRow]:
    with conn.cursor(row_factory=dict_row) as cur:
        cur.execute(
            """
            SELECT * FROM alphafrog_sandbox_workspace_version
             WHERE logical_workspace_id = %s AND status IN ('READY', 'PARTIAL')
             ORDER BY created_at DESC, version_id DESC
            """,
            (logical_workspace_id,),
        )
        rows = [_row_to_version(row) for row in cur.fetchall()]
    if keep < 0:
        keep = 0
    return rows[keep:]


def list_versions(
    conn, *, workspace_id: str, page_size: int, page_token: str
) -> Tuple[List[VersionRow], str]:
    with conn.cursor(row_factory=dict_row) as cur:
        if page_token:
            cur.execute(
                """
                SELECT * FROM alphafrog_sandbox_workspace_version
                 WHERE (workspace_id = %s OR logical_workspace_id = %s)
                   AND (created_at, version_id) < (
                        SELECT created_at, version_id
                          FROM alphafrog_sandbox_workspace_version
                         WHERE version_id = %s
                   )
                 ORDER BY created_at DESC, version_id DESC
                 LIMIT %s
                """,
                (workspace_id, workspace_id, page_token, page_size + 1),
            )
        else:
            cur.execute(
                """
                SELECT * FROM alphafrog_sandbox_workspace_version
                 WHERE workspace_id = %s OR logical_workspace_id = %s
                 ORDER BY created_at DESC, version_id DESC
                 LIMIT %s
                """,
                (workspace_id, workspace_id, page_size + 1),
            )
        rows = [_row_to_version(row) for row in cur.fetchall()]
    next_token = ""
    if len(rows) > page_size:
        next_token = rows[page_size - 1].version_id
        rows = rows[:page_size]
    return rows, next_token


def list_expired_versions(
    conn, *, page_size: int, page_token: str = ""
) -> Tuple[List[VersionRow], str]:
    """一页已过 ``expires_at`` 的归档版本，按过期时刻和版本号排序。

    失败删对象或删行后仍留下该行，下一轮扫描会再次返回它。
    """
    if page_size <= 0:
        raise ValueError("page_size must be positive")
    cursor_expires_at = None
    cursor_version_id = ""
    if page_token:
        cursor_expires_at, cursor_version_id = decode_expired_page_token(page_token)
    with conn.cursor(row_factory=dict_row) as cur:
        if page_token:
            cur.execute(
                """
                SELECT * FROM alphafrog_sandbox_workspace_version
                 WHERE expires_at IS NOT NULL
                   AND expires_at < now()
                   AND (expires_at, version_id) > (%s, %s)
                 ORDER BY expires_at ASC, version_id ASC
                 LIMIT %s
                """,
                (to_db_time(cursor_expires_at), cursor_version_id, page_size + 1),
            )
        else:
            cur.execute(
                """
                SELECT * FROM alphafrog_sandbox_workspace_version
                 WHERE expires_at IS NOT NULL
                   AND expires_at < now()
                 ORDER BY expires_at ASC, version_id ASC
                 LIMIT %s
                """,
                (page_size + 1,),
            )
        rows = [_row_to_version(row) for row in cur.fetchall()]
    next_token = ""
    if len(rows) > page_size:
        last = rows[page_size - 1]
        next_token = encode_expired_page_token(last.expires_at, last.version_id)
        rows = rows[:page_size]
    return rows, next_token


def try_begin_restore(
    conn,
    *,
    workspace_id: str,
    run_id: str,
    version_id: str,
    lock_seconds: float = RESTORE_LOCK_SECONDS,
) -> RestoreLockDecision:
    """短事务占住「恢复进行中」。空闲 ACTIVE 且已有恢复版本时直接返回已完成。

    租约过期后允许抢锁，避免进程崩溃后 ``restore_in_progress`` 永久挡住执行。
    """
    with conn.transaction():
        with conn.cursor(row_factory=dict_row) as cur:
            cur.execute(
                "SELECT restored_version_id, restore_in_progress, restore_lock_expires_at,"
                " run_id, status, holder_task_id"
                " FROM alphafrog_sandbox_workspace"
                " WHERE workspace_id = %s FOR UPDATE",
                (workspace_id,),
            )
            row = cur.fetchone()
            if row is None or row["run_id"] != run_id:
                return RestoreLockDecision(outcome="MISSING")
            current = (
                str(row["restored_version_id"])
                if row["restored_version_id"] is not None
                else None
            )
            if (
                row["status"] == "ACTIVE"
                and row["holder_task_id"] is None
                and current is not None
            ):
                return RestoreLockDecision(outcome="EXISTING", restored_version_id=current)
            if row["status"] != "ACTIVE" or row["holder_task_id"] is not None:
                return RestoreLockDecision(outcome="BUSY")
            cur.execute(
                """
                UPDATE alphafrog_sandbox_workspace
                   SET restore_in_progress = TRUE,
                       restore_lock_expires_at = now() + make_interval(secs => %s),
                       status_changed_at = now()
                 WHERE workspace_id = %s
                   AND (
                        restore_in_progress = FALSE
                        OR restore_lock_expires_at IS NULL
                        OR restore_lock_expires_at < now()
                   )
                """,
                (lock_seconds, workspace_id),
            )
            if cur.rowcount != 1:
                return RestoreLockDecision(outcome="BUSY")
            return RestoreLockDecision(outcome="STARTED")


def finish_restore(
    conn, *, workspace_id: str, version_id: str, retention_days: int = 30
) -> None:
    with conn.transaction():
        with conn.cursor() as cur:
            cur.execute(
                "UPDATE alphafrog_sandbox_workspace"
                " SET restore_in_progress = FALSE, restore_lock_expires_at = NULL,"
                " restored_version_id = %s, status_changed_at = now()"
                " WHERE workspace_id = %s",
                (version_id, workspace_id),
            )
            days = max(int(retention_days), 1)
            cur.execute(
                """
                UPDATE alphafrog_sandbox_workspace_version
                   SET last_used_at = now(),
                       expires_at = now() + make_interval(days => %s)
                 WHERE status IN ('READY', 'PARTIAL')
                   AND (expires_at IS NULL OR expires_at > now())
                   AND logical_workspace_id = (
                        SELECT logical_workspace_id
                          FROM alphafrog_sandbox_workspace_version
                         WHERE version_id = %s
                 )
                """,
                (days, version_id),
            )


def abort_restore(conn, *, workspace_id: str) -> None:
    with conn.transaction():
        with conn.cursor() as cur:
            cur.execute(
                "UPDATE alphafrog_sandbox_workspace"
                " SET restore_in_progress = FALSE, restore_lock_expires_at = NULL,"
                " status_changed_at = now()"
                " WHERE workspace_id = %s",
                (workspace_id,),
            )


def version_identity_matches(
    row: VersionRow, *, workspace_id: str, logical_workspace_id: str = ""
) -> bool:
    """淘汰身份：历史版本属于旧运行，不要求新运行的物理工作区号。"""
    if row.workspace_id == workspace_id:
        return True
    if row.logical_workspace_id == workspace_id:
        return True
    if logical_workspace_id and row.logical_workspace_id == logical_workspace_id:
        return True
    return False


def delete_version_row(
    conn,
    *,
    version_id: str,
    workspace_id: str = "",
    logical_workspace_id: str = "",
) -> bool:
    with conn.transaction():
        with conn.cursor() as cur:
            cur.execute(
                """
                DELETE FROM alphafrog_sandbox_workspace_version
                 WHERE version_id = %s
                   AND (
                        workspace_id = %s
                        OR logical_workspace_id = %s
                        OR (%s <> '' AND logical_workspace_id = %s)
                   )
                """,
                (
                    version_id,
                    workspace_id,
                    workspace_id,
                    logical_workspace_id,
                    logical_workspace_id,
                ),
            )
            return cur.rowcount == 1
