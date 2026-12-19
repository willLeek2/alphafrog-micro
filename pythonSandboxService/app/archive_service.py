"""工作区归档保存、恢复、列表与按短期删除链接清理。"""

from __future__ import annotations

import logging
from datetime import datetime, timedelta, timezone
from pathlib import Path
from typing import Callable, Optional

from app.archive_http import (
    ArchiveHttpError,
    ArchivePrefixRejected,
    delete_object,
    get_bytes,
    put_bytes,
    require_allowed_object_key,
)
from app.archive_pack import ArchiveRejected, pack_workspace, unpack_workspace
from app.models import (
    ListWorkspaceVersionsRequest,
    ListWorkspaceVersionsResponse,
    PersistWorkspaceVersionRequest,
    PersistWorkspaceVersionResponse,
    PruneWorkspaceVersionsRequest,
    PruneWorkspaceVersionsResponse,
    RestoreWorkspaceVersionRequest,
    RestoreWorkspaceVersionResponse,
    WorkspaceVersionInfo,
)
from app.store import versions as version_store

logger = logging.getLogger(__name__)

RESULT_CREATED = "CREATED"
RESULT_EXISTING = "EXISTING"
RESULT_BUSY = "BUSY"
RESULT_REJECTED = "REJECTED"
RESULT_RESTORED = "RESTORED"
RESULT_MISSING = "MISSING"


def _format_time(value: Optional[datetime]) -> str:
    if value is None:
        return ""
    if value.tzinfo is None:
        value = value.replace(tzinfo=timezone.utc)
    return value.astimezone(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def _parse_time(value: str) -> datetime:
    text = value.strip()
    if text.endswith("Z"):
        text = text[:-1] + "+00:00"
    parsed = datetime.fromisoformat(text)
    if parsed.tzinfo is None:
        return parsed
    return parsed.astimezone(timezone.utc).replace(tzinfo=None)


def _to_info(row: version_store.VersionRow) -> WorkspaceVersionInfo:
    return WorkspaceVersionInfo(
        version_id=row.version_id,
        logical_workspace_id=row.logical_workspace_id,
        workspace_id=row.workspace_id,
        run_id=row.run_id,
        workspace_generation=row.workspace_generation,
        parent_version_id=row.parent_version_id or "",
        object_key=row.object_key,
        archive_sha256=row.archive_sha256,
        archive_size_bytes=row.archive_size_bytes,
        file_count=row.file_count,
        status=row.status,
        terminal_status=row.terminal_status,
        created_at=_format_time(row.created_at),
        expires_at=_format_time(row.expires_at),
        reject_reason=row.reject_reason or "",
    )


def persist_workspace_version(
    store,
    request: PersistWorkspaceVersionRequest,
    workspace_dir: Path,
    *,
    containers_stopped: Callable[[str], bool],
    retention_days: int = 30,
    max_versions: int = version_store.MAX_KEPT_VERSIONS,
) -> PersistWorkspaceVersionResponse:
    try:
        require_allowed_object_key(request.object_key)
    except ArchivePrefixRejected as rejected:
        return PersistWorkspaceVersionResponse(
            result=RESULT_REJECTED, error=str(rejected)
        )

    existing = store.find_workspace_version_by_idempotency(request.idempotency_key)
    if existing is not None:
        stale = store.list_stale_workspace_versions(
            existing.logical_workspace_id, keep=max_versions
        )
        return PersistWorkspaceVersionResponse(
            version=_to_info(existing),
            result=RESULT_EXISTING,
            stale_versions=[_to_info(row) for row in stale],
        )

    idle = store.confirm_workspace_persist_idle(request.workspace_id, request.run_id)
    if idle is None:
        return PersistWorkspaceVersionResponse(result=RESULT_BUSY, error="workspace is busy")
    if not containers_stopped(request.workspace_id):
        return PersistWorkspaceVersionResponse(
            result=RESULT_BUSY, error="workspace containers still running"
        )
    try:
        packed = pack_workspace(workspace_dir)
    except ArchiveRejected as rejected:
        completed_at = _parse_time(request.completed_at)
        row = store.insert_workspace_version(
            logical_workspace_id=request.logical_workspace_id or request.workspace_id,
            workspace_id=request.workspace_id,
            run_id=request.run_id,
            user_id=request.user_id or "",
            workspace_generation=request.workspace_generation or idle.generation,
            parent_version_id=request.parent_version_id or None,
            object_key=request.object_key,
            archive_sha256="",
            archive_size_bytes=0,
            file_count=0,
            status="REJECTED",
            terminal_status=request.terminal_status or "",
            completed_at=completed_at,
            idempotency_key=request.idempotency_key,
            source_task_id=request.source_task_id or None,
            reject_reason=rejected.reason,
            expires_at=None,
        )
        return PersistWorkspaceVersionResponse(
            version=_to_info(row),
            result=RESULT_REJECTED,
            error=rejected.reason,
        )

    try:
        put_bytes(request.upload_url, packed.payload)
    except ArchiveHttpError as error:
        return PersistWorkspaceVersionResponse(
            result=RESULT_BUSY, error=str(error)
        )

    if not store.recheck_workspace_persist_idle(request.workspace_id, idle.last_active_at):
        return PersistWorkspaceVersionResponse(
            result=RESULT_BUSY, error="workspace changed during pack"
        )

    completed_at = _parse_time(request.completed_at)
    expires_at = completed_at + timedelta(days=retention_days)
    row = store.insert_workspace_version(
        logical_workspace_id=request.logical_workspace_id or request.workspace_id,
        workspace_id=request.workspace_id,
        run_id=request.run_id,
        user_id=request.user_id or "",
        workspace_generation=request.workspace_generation or idle.generation,
        parent_version_id=request.parent_version_id or None,
        object_key=request.object_key,
        archive_sha256=packed.sha256,
        archive_size_bytes=packed.size_bytes,
        file_count=packed.file_count,
        status="READY",
        terminal_status=request.terminal_status or "",
        completed_at=completed_at,
        idempotency_key=request.idempotency_key,
        source_task_id=request.source_task_id or None,
        reject_reason=None,
        expires_at=expires_at,
    )
    stale = store.list_stale_workspace_versions(row.logical_workspace_id, keep=max_versions)
    logger.info(
        "WORKSPACE_VERSION_PERSISTED workspace=%s version=%s files=%s stale=%s",
        request.workspace_id,
        row.version_id,
        packed.file_count,
        len(stale),
    )
    return PersistWorkspaceVersionResponse(
        version=_to_info(row),
        result=RESULT_EXISTING if row.idempotency_key == request.idempotency_key and existing else RESULT_CREATED,
        stale_versions=[_to_info(item) for item in stale],
    )


def restore_workspace_version(
    store,
    request: RestoreWorkspaceVersionRequest,
    workspace_dir: Path,
) -> RestoreWorkspaceVersionResponse:
    lock = store.try_begin_workspace_restore(
        request.workspace_id, request.run_id, request.version_id
    )
    if lock.outcome == "EXISTING":
        return RestoreWorkspaceVersionResponse(
            result=RESULT_EXISTING,
            restored_version_id=lock.restored_version_id or request.version_id,
            workspace_id=request.workspace_id,
        )
    if lock.outcome == "BUSY":
        return RestoreWorkspaceVersionResponse(
            result=RESULT_BUSY,
            workspace_id=request.workspace_id,
            error="restore already in progress",
        )
    if lock.outcome == "MISSING":
        return RestoreWorkspaceVersionResponse(
            result=RESULT_MISSING,
            workspace_id=request.workspace_id,
            error="workspace not found",
        )
    try:
        payload = get_bytes(request.download_url)
        file_count = unpack_workspace(payload, workspace_dir)
        store.finish_workspace_restore(request.workspace_id, request.version_id)
        return RestoreWorkspaceVersionResponse(
            result=RESULT_RESTORED,
            restored_version_id=request.version_id,
            target_sandbox_id=request.target_sandbox_id,
            workspace_id=request.workspace_id,
            file_count=file_count,
        )
    except Exception as error:
        store.abort_workspace_restore(request.workspace_id)
        logger.warning(
            "WORKSPACE_VERSION_RESTORE_FAILED workspace=%s version=%s error=%s",
            request.workspace_id,
            request.version_id,
            error,
        )
        return RestoreWorkspaceVersionResponse(
            result=RESULT_BUSY,
            workspace_id=request.workspace_id,
            error=str(error),
        )


def list_workspace_versions(
    store, request: ListWorkspaceVersionsRequest
) -> ListWorkspaceVersionsResponse:
    rows, next_token = store.list_workspace_versions(
        request.workspace_id, request.page_size, request.page_token
    )
    return ListWorkspaceVersionsResponse(
        versions=[_to_info(row) for row in rows],
        next_page_token=next_token,
    )


def prune_workspace_version(
    store, request: PruneWorkspaceVersionsRequest
) -> PruneWorkspaceVersionsResponse:
    row = store.find_workspace_version_by_id(request.version_id)
    if row is None or row.workspace_id != request.workspace_id:
        return PruneWorkspaceVersionsResponse(deleted=False, outcome="MISSING")
    try:
        delete_object(request.delete_url)
    except ArchivePrefixRejected as error:
        return PruneWorkspaceVersionsResponse(
            deleted=False, outcome="BUSY", error=str(error)
        )
    except ArchiveHttpError as error:
        return PruneWorkspaceVersionsResponse(
            deleted=False, outcome="BUSY", error=str(error)
        )
    deleted = store.delete_workspace_version_row(request.workspace_id, request.version_id)
    return PruneWorkspaceVersionsResponse(
        deleted=deleted,
        deleted_version_ids=[request.version_id] if deleted else [],
        outcome="DELETED" if deleted else "MISSING",
    )
