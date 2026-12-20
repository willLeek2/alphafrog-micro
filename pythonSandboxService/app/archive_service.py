"""工作区归档保存、恢复、列表与按短期删除链接清理。"""

from __future__ import annotations

import hashlib
import logging
import os
import tarfile
import tempfile
import time
from datetime import datetime, timedelta, timezone
from pathlib import Path
from typing import Callable, Optional

from app.archive_http import (
    ArchiveHttpError,
    ArchivePrefixRejected,
    ArchiveProtocolRejected,
    delete_object,
    download_to_file,
    put_file,
    require_allowed_object_key,
)
from app.archive_pack import (
    DEFAULT_MAX_ENTRIES,
    DEFAULT_REJECT_LIMIT_BYTES,
    DEFAULT_SOFT_LIMIT_BYTES,
    DEFAULT_UNPACK_MAX_BYTES,
    STREAM_CHUNK_BYTES,
    ArchiveRejected,
    pack_workspace,
    unpack_workspace,
)
from app.models import (
    ListExpiredWorkspaceVersionsRequest,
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
PARTIAL_TERMINAL_STATUSES = frozenset({"CANCELED", "PARTIAL"})
RESTORE_WAIT_TIMEOUT_SECONDS = 30.0
RESTORE_WAIT_POLL_SECONDS = 0.2
MAX_STORED_SKIPPED_ENTRIES = 200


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


def _version_status(terminal_status: str) -> str:
    if terminal_status in PARTIAL_TERMINAL_STATUSES:
        return "PARTIAL"
    return "READY"


def _skipped_entries_for_store(entries) -> list[str]:
    return [str(item) for item in list(entries)[:MAX_STORED_SKIPPED_ENTRIES]]


def _file_sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        while True:
            chunk = handle.read(STREAM_CHUNK_BYTES)
            if not chunk:
                break
            digest.update(chunk)
    return digest.hexdigest()


def _logical_workspace_id(store, request: PersistWorkspaceVersionRequest) -> str:
    logical_id = (request.logical_workspace_id or "").strip()
    if logical_id:
        return logical_id
    parent_id = (request.parent_version_id or "").strip()
    if parent_id:
        parent = store.find_workspace_version_by_id(parent_id)
        if parent is not None and parent.logical_workspace_id:
            return parent.logical_workspace_id
    return request.workspace_id


def _abort_uploaded_object(request: PersistWorkspaceVersionRequest) -> None:
    delete_url = (request.delete_url or "").strip()
    if not delete_url:
        logger.warning(
            "persist aborted after upload without delete_url; object left in place object_key=%s",
            request.object_key,
        )
        return
    try:
        delete_object(delete_url)
    except Exception as error:
        logger.warning(
            "persist abort delete failed object_key=%s error=%s",
            request.object_key,
            error,
        )


def persist_workspace_version(
    store,
    request: PersistWorkspaceVersionRequest,
    workspace_dir: Path,
    *,
    containers_stopped: Callable[[str], bool],
    retention_days: int = 30,
    max_versions: int = version_store.MAX_KEPT_VERSIONS,
    soft_limit_bytes: int = DEFAULT_SOFT_LIMIT_BYTES,
    reject_limit_bytes: int = DEFAULT_REJECT_LIMIT_BYTES,
    max_entries: int = DEFAULT_MAX_ENTRIES,
    unpack_max_bytes: int = DEFAULT_UNPACK_MAX_BYTES,
) -> PersistWorkspaceVersionResponse:
    try:
        require_allowed_object_key(request.object_key)
    except ArchivePrefixRejected as rejected:
        return PersistWorkspaceVersionResponse(
            result=RESULT_REJECTED, error=str(rejected)
        )

    existing = store.find_workspace_version_by_idempotency(request.idempotency_key)
    if existing is not None:
        if existing.status == "REJECTED":
            return PersistWorkspaceVersionResponse(
                version=_to_info(existing),
                result=RESULT_REJECTED,
                error=existing.reject_reason,
            )
        stale = store.list_stale_workspace_versions(
            existing.logical_workspace_id, keep=max_versions
        )
        return PersistWorkspaceVersionResponse(
            version=_to_info(existing),
            result=RESULT_EXISTING,
            stale_versions=[_to_info(row) for row in stale],
        )

    idle = store.confirm_workspace_persist_idle(
        request.workspace_id, request.run_id, request.workspace_generation
    )
    if idle is None:
        return PersistWorkspaceVersionResponse(result=RESULT_BUSY, error="workspace is busy")
    if not containers_stopped(request.workspace_id):
        return PersistWorkspaceVersionResponse(
            result=RESULT_BUSY, error="workspace containers still running"
        )
    try:
        packed = pack_workspace(
            workspace_dir,
            soft_limit_bytes=soft_limit_bytes,
            reject_limit_bytes=reject_limit_bytes,
            max_entries=max_entries,
            unpack_max_bytes=unpack_max_bytes,
        )
    except ArchiveRejected as rejected:
        completed_at = _parse_time(request.completed_at)
        row = store.insert_workspace_version(
            logical_workspace_id=_logical_workspace_id(store, request),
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
            soft_limit_exceeded=False,
            skipped_entries=[],
        )
        return PersistWorkspaceVersionResponse(
            version=_to_info(row),
            result=RESULT_REJECTED,
            error=rejected.reason,
        )

    try:
        try:
            put_file(request.upload_url, packed.path)
        except (ArchivePrefixRejected, ArchiveProtocolRejected) as rejected:
            return PersistWorkspaceVersionResponse(
                result=RESULT_REJECTED, error=str(rejected)
            )
        except ArchiveHttpError as error:
            return PersistWorkspaceVersionResponse(
                result=RESULT_BUSY, error=str(error)
            )

        expected_generation = request.workspace_generation or idle.generation
        if not store.recheck_workspace_persist_idle(
            request.workspace_id, idle.last_active_at, expected_generation
        ):
            _abort_uploaded_object(request)
            return PersistWorkspaceVersionResponse(
                result=RESULT_BUSY, error="workspace changed during pack"
            )

        completed_at = _parse_time(request.completed_at)
        expires_at = completed_at + timedelta(days=retention_days)
        try:
            row = store.insert_workspace_version(
                logical_workspace_id=_logical_workspace_id(store, request),
                workspace_id=request.workspace_id,
                run_id=request.run_id,
                user_id=request.user_id or "",
                workspace_generation=request.workspace_generation or idle.generation,
                parent_version_id=request.parent_version_id or None,
                object_key=request.object_key,
                archive_sha256=packed.sha256,
                archive_size_bytes=packed.size_bytes,
                file_count=packed.file_count,
                status=_version_status(request.terminal_status or ""),
                terminal_status=request.terminal_status or "",
                completed_at=completed_at,
                idempotency_key=request.idempotency_key,
                source_task_id=request.source_task_id or None,
                reject_reason=None,
                expires_at=expires_at,
                soft_limit_exceeded=packed.soft_limit_exceeded,
                skipped_entries=_skipped_entries_for_store(packed.skipped),
            )
        except Exception as error:
            logger.warning(
                "WORKSPACE_VERSION_INSERT_FAILED workspace=%s object_key=%s error=%s",
                request.workspace_id,
                request.object_key,
                error,
            )
            _abort_uploaded_object(request)
            return PersistWorkspaceVersionResponse(result=RESULT_BUSY, error=str(error))
        stale = store.list_stale_workspace_versions(row.logical_workspace_id, keep=max_versions)
        logger.info(
            "WORKSPACE_VERSION_PERSISTED workspace=%s version=%s files=%s stale=%s",
            request.workspace_id,
            row.version_id,
            packed.file_count,
            len(stale),
        )
        result = (
            RESULT_EXISTING
            if row.idempotency_key != request.idempotency_key
            else RESULT_CREATED
        )
        return PersistWorkspaceVersionResponse(
            version=_to_info(row),
            result=result,
            stale_versions=[_to_info(item) for item in stale],
            soft_limit_exceeded=packed.soft_limit_exceeded,
            skipped=list(packed.skipped),
        )
    finally:
        packed.path.unlink(missing_ok=True)


def restore_workspace_version(
    store,
    request: RestoreWorkspaceVersionRequest,
    workspace_dir: Path,
    *,
    unpack_max_bytes: int = DEFAULT_UNPACK_MAX_BYTES,
    max_entries: int = DEFAULT_MAX_ENTRIES,
    wait_timeout_seconds: float = RESTORE_WAIT_TIMEOUT_SECONDS,
    retention_days: int = 30,
) -> RestoreWorkspaceVersionResponse:
    deadline = time.monotonic() + max(wait_timeout_seconds, 0.0)
    while True:
        lock = store.try_begin_workspace_restore(
            request.workspace_id, request.run_id, request.version_id
        )
        if lock.outcome == "EXISTING":
            return RestoreWorkspaceVersionResponse(
                result=RESULT_EXISTING,
                restored_version_id=lock.restored_version_id or request.version_id,
                workspace_id=request.workspace_id,
            )
        if lock.outcome == "STARTED":
            break
        if lock.outcome == "MISSING":
            return RestoreWorkspaceVersionResponse(
                result=RESULT_MISSING,
                workspace_id=request.workspace_id,
                error="workspace not found",
            )
        if time.monotonic() >= deadline:
            return RestoreWorkspaceVersionResponse(
                result=RESULT_BUSY,
                workspace_id=request.workspace_id,
                error="restore already in progress",
            )
        time.sleep(RESTORE_WAIT_POLL_SECONDS)
    fd, raw_path = tempfile.mkstemp(prefix="ws-archive-dl-", suffix=".tgz")
    os.close(fd)
    download_path = Path(raw_path)
    try:
        download_to_file(
            request.download_url, download_path, max_bytes=unpack_max_bytes
        )
        recorded = store.find_workspace_version_by_id(request.version_id)
        if recorded is not None and recorded.archive_sha256:
            digest = _file_sha256(download_path)
            if digest != recorded.archive_sha256:
                raise ArchiveRejected("压缩包摘要与记录不一致")
        file_count = unpack_workspace(
            download_path,
            workspace_dir,
            unpack_max_bytes=unpack_max_bytes,
            max_entries=max_entries,
        )
        store.finish_workspace_restore(
            request.workspace_id, request.version_id, retention_days=retention_days
        )
        return RestoreWorkspaceVersionResponse(
            result=RESULT_RESTORED,
            restored_version_id=request.version_id,
            target_sandbox_id=request.target_sandbox_id,
            workspace_id=request.workspace_id,
            file_count=file_count,
        )
    except (ArchiveRejected, ArchivePrefixRejected, ArchiveProtocolRejected) as error:
        store.abort_workspace_restore(request.workspace_id)
        logger.warning(
            "WORKSPACE_VERSION_RESTORE_REJECTED workspace=%s version=%s error=%s",
            request.workspace_id,
            request.version_id,
            error,
        )
        return RestoreWorkspaceVersionResponse(
            result=RESULT_REJECTED,
            workspace_id=request.workspace_id,
            error=str(error),
        )
    except ArchiveHttpError as error:
        store.abort_workspace_restore(request.workspace_id)
        result = RESULT_REJECTED if error.status == 413 else RESULT_BUSY
        logger.warning(
            "WORKSPACE_VERSION_RESTORE_HTTP workspace=%s version=%s status=%s error=%s",
            request.workspace_id,
            request.version_id,
            error.status,
            error,
        )
        return RestoreWorkspaceVersionResponse(
            result=result,
            workspace_id=request.workspace_id,
            error=str(error),
        )
    except (tarfile.TarError, EOFError) as error:
        store.abort_workspace_restore(request.workspace_id)
        logger.warning(
            "WORKSPACE_VERSION_RESTORE_REJECTED workspace=%s version=%s error=%s",
            request.workspace_id,
            request.version_id,
            error,
        )
        return RestoreWorkspaceVersionResponse(
            result=RESULT_REJECTED,
            workspace_id=request.workspace_id,
            error=str(error),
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
    finally:
        download_path.unlink(missing_ok=True)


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
    logical_id = getattr(request, "logical_workspace_id", "") or ""
    if row is None:
        return PruneWorkspaceVersionsResponse(deleted=False, outcome="MISSING")
    if not version_store.version_identity_matches(
        row, workspace_id=request.workspace_id, logical_workspace_id=logical_id
    ):
        return PruneWorkspaceVersionsResponse(deleted=False, outcome="REJECTED")
    try:
        delete_object(request.delete_url)
    except ArchivePrefixRejected as error:
        return PruneWorkspaceVersionsResponse(
            deleted=False, outcome="REJECTED", error=str(error)
        )
    except ArchiveProtocolRejected as error:
        return PruneWorkspaceVersionsResponse(
            deleted=False, outcome="REJECTED", error=str(error)
        )
    except ArchiveHttpError as error:
        return PruneWorkspaceVersionsResponse(
            deleted=False, outcome="BUSY", error=str(error)
        )
    deleted = store.delete_workspace_version_row(
        row.workspace_id, request.version_id, row.logical_workspace_id
    )
    return PruneWorkspaceVersionsResponse(
        deleted=deleted,
        deleted_version_ids=[request.version_id] if deleted else [],
        outcome="DELETED" if deleted else "MISSING",
    )


def list_expired_workspace_versions(
    store, request: ListExpiredWorkspaceVersionsRequest
) -> ListWorkspaceVersionsResponse:
    rows, next_token = store.list_expired_workspace_versions(
        request.page_size, request.page_token
    )
    return ListWorkspaceVersionsResponse(
        versions=[_to_info(row) for row in rows],
        next_page_token=next_token,
    )
