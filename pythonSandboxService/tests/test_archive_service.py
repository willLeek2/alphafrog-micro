"""归档保存与恢复：忙碌时不打包，恢复锁拦住并发解包。"""

from __future__ import annotations

import hashlib
import tarfile
import tempfile
import unittest
from pathlib import Path
from types import SimpleNamespace
from unittest import mock

from app.archive_http import ArchiveHttpError
from app.archive_service import (
    RESULT_BUSY,
    RESULT_CREATED,
    RESULT_EXISTING,
    RESULT_REJECTED,
    RESULT_RESTORED,
    persist_workspace_version,
    prune_workspace_version,
    restore_workspace_version,
)
from app.models import (
    ListExpiredWorkspaceVersionsRequest,
    PersistWorkspaceVersionRequest,
    PruneWorkspaceVersionsRequest,
    RestoreWorkspaceVersionRequest,
)
from app.store.versions import PersistIdleSnapshot, RestoreLockDecision, VersionRow

_DOWNLOAD_BYTES = b"archive-bytes"
_DOWNLOAD_SHA256 = hashlib.sha256(_DOWNLOAD_BYTES).hexdigest()


def _write_download(_url, dest, max_bytes=0):
    dest.write_bytes(_DOWNLOAD_BYTES)


def _version_row(**overrides) -> VersionRow:
    from datetime import datetime

    now = datetime(2026, 12, 19, 12, 0, 0)
    fields = dict(
        version_id="11111111-1111-1111-1111-111111111111",
        logical_workspace_id="22222222-2222-2222-2222-222222222222",
        workspace_id="33333333-3333-3333-3333-333333333333",
        run_id="run-1",
        user_id="user-1",
        workspace_generation="1",
        parent_version_id=None,
        object_key="alphafrog-sandbox-v1/run-1.tgz",
        archive_sha256=_DOWNLOAD_SHA256,
        archive_size_bytes=12,
        file_count=1,
        status="READY",
        terminal_status="COMPLETED",
        completed_at=now,
        idempotency_key="run-1:2026-12-19T12:00:00Z",
        source_task_id=None,
        reject_reason=None,
        soft_limit_exceeded=False,
        skipped_entries=(),
        created_at=now,
        last_used_at=now,
        expires_at=now,
    )
    fields.update(overrides)
    return VersionRow(**fields)


def _idle() -> PersistIdleSnapshot:
    return PersistIdleSnapshot(
        workspace_id="33333333-3333-3333-3333-333333333333",
        run_id="run-1",
        generation="1",
        last_active_at=None,
        restored_version_id=None,
    )


def _packed(**overrides) -> SimpleNamespace:
    fields = dict(
        path=Path("/tmp/ws-archive-test.tgz"),
        sha256="abc",
        size_bytes=3,
        file_count=1,
        skipped=("cycle/left:circular-symlink",),
        soft_limit_exceeded=True,
    )
    fields.update(overrides)
    return SimpleNamespace(**fields)


class ArchiveServiceTest(unittest.TestCase):
    def test_persist_returns_existing_without_packing(self):
        store = mock.Mock()
        store.find_workspace_version_by_idempotency.return_value = _version_row()
        store.list_stale_workspace_versions.return_value = []
        request = PersistWorkspaceVersionRequest(
            run_id="run-1",
            workspace_id="33333333-3333-3333-3333-333333333333",
            idempotency_key="run-1:2026-12-19T12:00:00Z",
            upload_url="https://example.test/alphafrog-sandbox-v1/run-1.tgz",
            object_key="alphafrog-sandbox-v1/run-1.tgz",
            completed_at="2026-12-19T12:00:00Z",
        )
        with mock.patch("app.archive_service.pack_workspace") as packer:
            response = persist_workspace_version(
                store, request, Path("/tmp/missing"), containers_stopped=lambda _: True
            )
        packer.assert_not_called()
        self.assertEqual(response.result, RESULT_EXISTING)
        store.list_stale_workspace_versions.assert_called_once()

    def test_persist_rejected_idempotency_retry_does_not_list_stale(self):
        store = mock.Mock()
        store.find_workspace_version_by_idempotency.return_value = _version_row(
            status="REJECTED",
            reject_reason="文件数量至少 4，超过默认上限 3",
        )
        request = PersistWorkspaceVersionRequest(
            run_id="run-1",
            workspace_id="33333333-3333-3333-3333-333333333333",
            idempotency_key="run-1:2026-12-19T12:00:00Z",
            upload_url="https://example.test/alphafrog-sandbox-v1/run-1.tgz",
            object_key="alphafrog-sandbox-v1/run-1.tgz",
            completed_at="2026-12-19T12:00:00Z",
        )
        with mock.patch("app.archive_service.pack_workspace") as packer:
            response = persist_workspace_version(
                store, request, Path("/tmp/missing"), containers_stopped=lambda _: True
            )
        packer.assert_not_called()
        store.list_stale_workspace_versions.assert_not_called()
        self.assertEqual(response.result, RESULT_REJECTED)
        self.assertEqual(response.error, "文件数量至少 4，超过默认上限 3")
        self.assertEqual(response.version.status, "REJECTED")
        self.assertEqual(response.stale_versions, [])

    def test_persist_inherits_logical_workspace_id_from_parent(self):
        store = mock.Mock()
        store.find_workspace_version_by_idempotency.return_value = None
        store.confirm_workspace_persist_idle.return_value = _idle()
        store.recheck_workspace_persist_idle.return_value = True
        parent = _version_row()
        store.find_workspace_version_by_id.return_value = parent
        store.insert_workspace_version.return_value = _version_row(idempotency_key="k")
        store.list_stale_workspace_versions.return_value = []
        request = PersistWorkspaceVersionRequest(
            run_id="run-1",
            workspace_id="33333333-3333-3333-3333-333333333333",
            parent_version_id=parent.version_id,
            idempotency_key="k",
            upload_url="https://example.test/alphafrog-sandbox-v1/run-1.tgz",
            object_key="alphafrog-sandbox-v1/run-1.tgz",
            completed_at="2026-12-19T12:00:00Z",
        )
        with mock.patch("app.archive_service.pack_workspace", return_value=_packed()), mock.patch(
            "app.archive_service.put_file"
        ), mock.patch.object(Path, "unlink"):
            persist_workspace_version(
                store, request, Path("/tmp/missing"), containers_stopped=lambda _: True
            )
        self.assertEqual(
            store.insert_workspace_version.call_args.kwargs["logical_workspace_id"],
            parent.logical_workspace_id,
        )

    def test_persist_rejected_pack_keeps_reason_and_clears_soft_limit_column(self):
        from app.archive_pack import ArchiveRejected

        store = mock.Mock()
        store.find_workspace_version_by_idempotency.return_value = None
        store.confirm_workspace_persist_idle.return_value = _idle()
        store.insert_workspace_version.return_value = _version_row(
            status="REJECTED",
            reject_reason="文件数量至少 4，超过默认上限 3",
        )
        request = PersistWorkspaceVersionRequest(
            run_id="run-1",
            workspace_id="33333333-3333-3333-3333-333333333333",
            idempotency_key="k",
            upload_url="https://example.test/alphafrog-sandbox-v1/run-1.tgz",
            object_key="alphafrog-sandbox-v1/run-1.tgz",
            completed_at="2026-12-19T12:00:00Z",
        )
        with mock.patch(
            "app.archive_service.pack_workspace",
            side_effect=ArchiveRejected("文件数量至少 4，超过默认上限 3"),
        ):
            response = persist_workspace_version(
                store, request, Path("/tmp/missing"), containers_stopped=lambda _: True
            )
        kwargs = store.insert_workspace_version.call_args.kwargs
        self.assertEqual(kwargs["status"], "REJECTED")
        self.assertEqual(kwargs["reject_reason"], "文件数量至少 4，超过默认上限 3")
        self.assertFalse(kwargs["soft_limit_exceeded"])
        self.assertEqual(kwargs["skipped_entries"], [])
        self.assertEqual(response.result, RESULT_REJECTED)

    def test_persist_busy_when_holder_present(self):
        store = mock.Mock()
        store.find_workspace_version_by_idempotency.return_value = None
        store.confirm_workspace_persist_idle.return_value = None
        request = PersistWorkspaceVersionRequest(
            run_id="run-1",
            workspace_id="33333333-3333-3333-3333-333333333333",
            idempotency_key="k",
            upload_url="https://example.test/alphafrog-sandbox-v1/run-1.tgz",
            object_key="alphafrog-sandbox-v1/run-1.tgz",
            completed_at="2026-12-19T12:00:00Z",
        )
        response = persist_workspace_version(
            store, request, Path("/tmp/missing"), containers_stopped=lambda _: True
        )
        self.assertEqual(response.result, RESULT_BUSY)

    def test_persist_busy_when_containers_running(self):
        store = mock.Mock()
        store.find_workspace_version_by_idempotency.return_value = None
        store.confirm_workspace_persist_idle.return_value = _idle()
        request = PersistWorkspaceVersionRequest(
            run_id="run-1",
            workspace_id="33333333-3333-3333-3333-333333333333",
            idempotency_key="k",
            upload_url="https://example.test/alphafrog-sandbox-v1/run-1.tgz",
            object_key="alphafrog-sandbox-v1/run-1.tgz",
            completed_at="2026-12-19T12:00:00Z",
        )
        with mock.patch("app.archive_service.pack_workspace") as packer:
            response = persist_workspace_version(
                store, request, Path("/tmp/missing"), containers_stopped=lambda _: False
            )
        packer.assert_not_called()
        self.assertEqual(response.result, RESULT_BUSY)

    def test_persist_creates_after_idle_pack_and_upload(self):
        store = mock.Mock()
        store.find_workspace_version_by_idempotency.return_value = None
        store.confirm_workspace_persist_idle.return_value = _idle()
        store.recheck_workspace_persist_idle.return_value = True
        store.insert_workspace_version.return_value = _version_row(idempotency_key="k")
        store.list_stale_workspace_versions.return_value = [_version_row()]
        packed = _packed()
        request = PersistWorkspaceVersionRequest(
            run_id="run-1",
            workspace_id="33333333-3333-3333-3333-333333333333",
            idempotency_key="k",
            upload_url="https://example.test/alphafrog-sandbox-v1/run-1.tgz",
            object_key="alphafrog-sandbox-v1/run-1.tgz",
            completed_at="2026-12-19T12:00:00Z",
            terminal_status="COMPLETED",
        )
        with mock.patch("app.archive_service.pack_workspace", return_value=packed), mock.patch(
            "app.archive_service.put_file"
        ) as uploader, mock.patch.object(Path, "unlink"):
            with tempfile.TemporaryDirectory() as tmp:
                response = persist_workspace_version(
                    store, request, Path(tmp), containers_stopped=lambda _: True
                )
        uploader.assert_called_once()
        self.assertEqual(response.result, RESULT_CREATED)
        self.assertEqual(len(response.stale_versions), 1)
        self.assertTrue(response.soft_limit_exceeded)
        self.assertEqual(response.skipped, ["cycle/left:circular-symlink"])
        kwargs = store.insert_workspace_version.call_args.kwargs
        self.assertEqual(kwargs["status"], "READY")
        self.assertIsNone(kwargs["reject_reason"])
        self.assertTrue(kwargs["soft_limit_exceeded"])
        self.assertEqual(kwargs["skipped_entries"], ["cycle/left:circular-symlink"])

    def test_persist_truncates_stored_skipped_entries(self):
        store = mock.Mock()
        store.find_workspace_version_by_idempotency.return_value = None
        store.confirm_workspace_persist_idle.return_value = _idle()
        store.recheck_workspace_persist_idle.return_value = True
        store.insert_workspace_version.return_value = _version_row(idempotency_key="k")
        store.list_stale_workspace_versions.return_value = []
        packed = _packed(skipped=tuple(f"devices/pipe{index}:fifo" for index in range(201)))
        request = PersistWorkspaceVersionRequest(
            run_id="run-1",
            workspace_id="33333333-3333-3333-3333-333333333333",
            idempotency_key="k",
            upload_url="https://example.test/alphafrog-sandbox-v1/run-1.tgz",
            object_key="alphafrog-sandbox-v1/run-1.tgz",
            completed_at="2026-12-19T12:00:00Z",
        )
        with mock.patch("app.archive_service.pack_workspace", return_value=packed), mock.patch(
            "app.archive_service.put_file"
        ), mock.patch.object(Path, "unlink"):
            response = persist_workspace_version(
                store, request, Path("/tmp/missing"), containers_stopped=lambda _: True
            )
        stored = store.insert_workspace_version.call_args.kwargs["skipped_entries"]
        self.assertEqual(len(stored), 200)
        self.assertEqual(stored[0], "devices/pipe0:fifo")
        self.assertEqual(stored[-1], "devices/pipe199:fifo")
        self.assertEqual(len(response.skipped), 201)

    def test_persist_canceled_and_partial_write_partial_status(self):
        for terminal in ("CANCELED", "PARTIAL"):
            with self.subTest(terminal=terminal):
                store = mock.Mock()
                store.find_workspace_version_by_idempotency.return_value = None
                store.confirm_workspace_persist_idle.return_value = _idle()
                store.recheck_workspace_persist_idle.return_value = True
                store.insert_workspace_version.return_value = _version_row(
                    status="PARTIAL", terminal_status=terminal, idempotency_key="k"
                )
                store.list_stale_workspace_versions.return_value = []
                request = PersistWorkspaceVersionRequest(
                    run_id="run-1",
                    workspace_id="33333333-3333-3333-3333-333333333333",
                    idempotency_key="k",
                    upload_url="https://example.test/alphafrog-sandbox-v1/run-1.tgz",
                    object_key="alphafrog-sandbox-v1/run-1.tgz",
                    completed_at="2026-12-19T12:00:00Z",
                    terminal_status=terminal,
                )
                with mock.patch(
                    "app.archive_service.pack_workspace", return_value=_packed()
                ), mock.patch("app.archive_service.put_file"), mock.patch.object(
                    Path, "unlink"
                ):
                    persist_workspace_version(
                        store, request, Path("/tmp/missing"), containers_stopped=lambda _: True
                    )
                kwargs = store.insert_workspace_version.call_args.kwargs
                self.assertEqual(kwargs["status"], "PARTIAL")
                self.assertIsNone(kwargs["reject_reason"])
                self.assertTrue(kwargs["soft_limit_exceeded"])

    def test_persist_recheck_busy_deletes_uploaded_object(self):
        store = mock.Mock()
        store.find_workspace_version_by_idempotency.return_value = None
        store.confirm_workspace_persist_idle.return_value = _idle()
        store.recheck_workspace_persist_idle.return_value = False
        request = PersistWorkspaceVersionRequest(
            run_id="run-1",
            workspace_id="33333333-3333-3333-3333-333333333333",
            idempotency_key="k",
            upload_url="https://example.test/alphafrog-sandbox-v1/run-1.tgz",
            object_key="alphafrog-sandbox-v1/run-1.tgz",
            completed_at="2026-12-19T12:00:00Z",
            delete_url="https://example.test/alphafrog-sandbox-v1/run-1.tgz",
        )
        with mock.patch("app.archive_service.pack_workspace", return_value=_packed()), mock.patch(
            "app.archive_service.put_file"
        ), mock.patch("app.archive_service.delete_object") as deleter, mock.patch.object(
            Path, "unlink"
        ):
            response = persist_workspace_version(
                store, request, Path("/tmp/missing"), containers_stopped=lambda _: True
            )
        deleter.assert_called_once()
        store.insert_workspace_version.assert_not_called()
        self.assertEqual(response.result, RESULT_BUSY)

    def test_persist_recheck_busy_without_delete_url_leaves_object(self):
        store = mock.Mock()
        store.find_workspace_version_by_idempotency.return_value = None
        store.confirm_workspace_persist_idle.return_value = _idle()
        store.recheck_workspace_persist_idle.return_value = False
        request = PersistWorkspaceVersionRequest(
            run_id="run-1",
            workspace_id="33333333-3333-3333-3333-333333333333",
            idempotency_key="k",
            upload_url="https://example.test/alphafrog-sandbox-v1/run-1.tgz",
            object_key="alphafrog-sandbox-v1/run-1.tgz",
            completed_at="2026-12-19T12:00:00Z",
        )
        with mock.patch("app.archive_service.pack_workspace", return_value=_packed()), mock.patch(
            "app.archive_service.put_file"
        ), mock.patch("app.archive_service.delete_object") as deleter, mock.patch.object(
            Path, "unlink"
        ):
            response = persist_workspace_version(
                store, request, Path("/tmp/missing"), containers_stopped=lambda _: True
            )
        deleter.assert_not_called()
        self.assertEqual(response.result, RESULT_BUSY)

    def test_persist_unique_conflict_returns_existing(self):
        store = mock.Mock()
        store.find_workspace_version_by_idempotency.return_value = None
        store.confirm_workspace_persist_idle.return_value = _idle()
        store.recheck_workspace_persist_idle.return_value = True
        store.insert_workspace_version.return_value = _version_row()
        store.list_stale_workspace_versions.return_value = []
        request = PersistWorkspaceVersionRequest(
            run_id="run-1",
            workspace_id="33333333-3333-3333-3333-333333333333",
            idempotency_key="other-key",
            upload_url="https://example.test/alphafrog-sandbox-v1/run-1.tgz",
            object_key="alphafrog-sandbox-v1/run-1.tgz",
            completed_at="2026-12-19T12:00:00Z",
        )
        with mock.patch("app.archive_service.pack_workspace", return_value=_packed()), mock.patch(
            "app.archive_service.put_file"
        ), mock.patch.object(Path, "unlink"):
            response = persist_workspace_version(
                store, request, Path("/tmp/missing"), containers_stopped=lambda _: True
            )
        self.assertEqual(response.result, RESULT_EXISTING)

    def test_persist_rejects_object_key_outside_prefix(self):
        store = mock.Mock()
        request = PersistWorkspaceVersionRequest(
            run_id="run-1",
            workspace_id="33333333-3333-3333-3333-333333333333",
            idempotency_key="k",
            upload_url="https://example.test/alphafrog-sandbox-v1/run-1.tgz",
            object_key="alphafrog-rag/secret.md",
            completed_at="2026-12-19T12:00:00Z",
        )
        with mock.patch("app.archive_service.pack_workspace") as packer, mock.patch(
            "app.archive_service.put_file"
        ) as uploader:
            response = persist_workspace_version(
                store, request, Path("/tmp/missing"), containers_stopped=lambda _: True
            )
        packer.assert_not_called()
        uploader.assert_not_called()
        store.insert_workspace_version.assert_not_called()
        self.assertEqual(response.result, RESULT_REJECTED)

    def test_restore_finishes_with_retention_days(self):
        store = mock.Mock()
        store.try_begin_workspace_restore.return_value = RestoreLockDecision(outcome="STARTED")
        store.find_workspace_version_by_id.return_value = _version_row()
        request = RestoreWorkspaceVersionRequest(
            run_id="run-1",
            workspace_id="33333333-3333-3333-3333-333333333333",
            version_id="11111111-1111-1111-1111-111111111111",
            idempotency_key="restore-1",
            download_url="https://example.test/alphafrog-sandbox-v1/get",
        )
        with mock.patch(
            "app.archive_service.download_to_file", side_effect=_write_download
        ), mock.patch(
            "app.archive_service.unpack_workspace", return_value=2
        ), mock.patch("app.archive_service.os.close"), mock.patch(
            "app.archive_service.tempfile.mkstemp", return_value=(3, "/tmp/ws-archive-dl-x.tgz")
        ), mock.patch.object(Path, "unlink"):
            response = restore_workspace_version(
                store, request, Path("/tmp/ws"), retention_days=7
            )
        store.finish_workspace_restore.assert_called_once_with(
            request.workspace_id, request.version_id, retention_days=7
        )
        self.assertEqual(response.result, RESULT_RESTORED)
        self.assertEqual(response.file_count, 2)

    def test_restore_existing_skips_download(self):
        store = mock.Mock()
        store.try_begin_workspace_restore.return_value = RestoreLockDecision(
            outcome="EXISTING",
            restored_version_id="11111111-1111-1111-1111-111111111111",
        )
        request = RestoreWorkspaceVersionRequest(
            run_id="run-1",
            workspace_id="33333333-3333-3333-3333-333333333333",
            version_id="11111111-1111-1111-1111-111111111111",
            idempotency_key="restore-1",
            download_url="https://example.test/alphafrog-sandbox-v1/get",
        )
        with mock.patch("app.archive_service.download_to_file") as downloader:
            response = restore_workspace_version(store, request, Path("/tmp/ws"))
        downloader.assert_not_called()
        self.assertEqual(response.result, RESULT_EXISTING)

    def test_restore_busy_when_lock_held(self):
        store = mock.Mock()
        store.try_begin_workspace_restore.return_value = RestoreLockDecision(outcome="BUSY")
        request = RestoreWorkspaceVersionRequest(
            run_id="run-1",
            workspace_id="33333333-3333-3333-3333-333333333333",
            version_id="11111111-1111-1111-1111-111111111111",
            idempotency_key="restore-1",
            download_url="https://example.test/alphafrog-sandbox-v1/get",
        )
        response = restore_workspace_version(
            store, request, Path("/tmp/ws"), wait_timeout_seconds=0
        )
        self.assertEqual(response.result, RESULT_BUSY)

    def test_restore_waits_for_existing_instead_of_failing_busy(self):
        store = mock.Mock()
        store.try_begin_workspace_restore.side_effect = [
            RestoreLockDecision(outcome="BUSY"),
            RestoreLockDecision(
                outcome="EXISTING",
                restored_version_id="11111111-1111-1111-1111-111111111111",
            ),
        ]
        request = RestoreWorkspaceVersionRequest(
            run_id="run-1",
            workspace_id="33333333-3333-3333-3333-333333333333",
            version_id="11111111-1111-1111-1111-111111111111",
            idempotency_key="restore-1",
            download_url="https://example.test/alphafrog-sandbox-v1/get",
        )
        with mock.patch("app.archive_service.time.sleep") as sleeper, mock.patch(
            "app.archive_service.download_to_file"
        ) as downloader:
            response = restore_workspace_version(
                store, request, Path("/tmp/ws"), wait_timeout_seconds=1
            )
        sleeper.assert_called()
        downloader.assert_not_called()
        self.assertEqual(response.result, RESULT_EXISTING)

    def test_prune_accepts_logical_workspace_id_or_stale_row_workspace(self):
        store = mock.Mock()
        store.find_workspace_version_by_id.return_value = _version_row()
        store.delete_workspace_version_row.return_value = True
        request = PruneWorkspaceVersionsRequest(
            workspace_id="22222222-2222-2222-2222-222222222222",
            version_id="11111111-1111-1111-1111-111111111111",
            idempotency_key="prune-1",
            delete_url="https://example.test/alphafrog-sandbox-v1/run-1.tgz",
        )
        with mock.patch("app.archive_service.delete_object") as deleter:
            response = prune_workspace_version(store, request)
        deleter.assert_called_once()
        store.delete_workspace_version_row.assert_called_once()
        self.assertTrue(response.deleted)
        self.assertEqual(response.outcome, "DELETED")

    def test_prune_rejects_unrelated_workspace_id(self):
        store = mock.Mock()
        store.find_workspace_version_by_id.return_value = _version_row()
        request = PruneWorkspaceVersionsRequest(
            workspace_id="44444444-4444-4444-4444-444444444444",
            version_id="11111111-1111-1111-1111-111111111111",
            idempotency_key="prune-1",
            delete_url="https://example.test/alphafrog-sandbox-v1/run-1.tgz",
        )
        with mock.patch("app.archive_service.delete_object") as deleter:
            response = prune_workspace_version(store, request)
        deleter.assert_not_called()
        store.delete_workspace_version_row.assert_not_called()
        self.assertEqual(response.outcome, "REJECTED")

    def test_prune_missing_version_row_returns_missing(self):
        store = mock.Mock()
        store.find_workspace_version_by_id.return_value = None
        request = PruneWorkspaceVersionsRequest(
            workspace_id="33333333-3333-3333-3333-333333333333",
            version_id="11111111-1111-1111-1111-111111111111",
            idempotency_key="prune-1",
            delete_url="https://example.test/alphafrog-sandbox-v1/run-1.tgz",
        )
        with mock.patch("app.archive_service.delete_object") as deleter:
            response = prune_workspace_version(store, request)
        deleter.assert_not_called()
        self.assertEqual(response.outcome, "MISSING")

    def test_restore_rejected_archive_is_not_busy(self):
        from app.archive_pack import ArchiveRejected

        store = mock.Mock()
        store.try_begin_workspace_restore.return_value = RestoreLockDecision(outcome="STARTED")
        store.find_workspace_version_by_id.return_value = _version_row()
        request = RestoreWorkspaceVersionRequest(
            run_id="run-1",
            workspace_id="33333333-3333-3333-3333-333333333333",
            version_id="11111111-1111-1111-1111-111111111111",
            idempotency_key="restore-1",
            download_url="https://example.test/alphafrog-sandbox-v1/get",
        )
        with mock.patch(
            "app.archive_service.download_to_file", side_effect=_write_download
        ), mock.patch(
            "app.archive_service.unpack_workspace",
            side_effect=ArchiveRejected("越界路径：../x"),
        ), mock.patch("app.archive_service.os.close"), mock.patch(
            "app.archive_service.tempfile.mkstemp", return_value=(3, "/tmp/ws-archive-dl-x.tgz")
        ), mock.patch.object(Path, "unlink"):
            response = restore_workspace_version(store, request, Path("/tmp/ws"))
        store.abort_workspace_restore.assert_called_once()
        self.assertEqual(response.result, RESULT_REJECTED)

    def test_restore_sha256_mismatch_is_rejected(self):
        store = mock.Mock()
        store.try_begin_workspace_restore.return_value = RestoreLockDecision(outcome="STARTED")
        store.find_workspace_version_by_id.return_value = _version_row(archive_sha256="deadbeef")
        request = RestoreWorkspaceVersionRequest(
            run_id="run-1",
            workspace_id="33333333-3333-3333-3333-333333333333",
            version_id="11111111-1111-1111-1111-111111111111",
            idempotency_key="restore-1",
            download_url="https://example.test/alphafrog-sandbox-v1/get",
        )
        with mock.patch(
            "app.archive_service.download_to_file", side_effect=_write_download
        ), mock.patch("app.archive_service.unpack_workspace") as unpacker, mock.patch(
            "app.archive_service.os.close"
        ), mock.patch(
            "app.archive_service.tempfile.mkstemp", return_value=(3, "/tmp/ws-archive-dl-x.tgz")
        ), mock.patch.object(Path, "unlink"):
            response = restore_workspace_version(store, request, Path("/tmp/ws"))
        unpacker.assert_not_called()
        store.finish_workspace_restore.assert_not_called()
        store.abort_workspace_restore.assert_called_once()
        self.assertEqual(response.result, RESULT_REJECTED)

    def test_restore_http_413_is_rejected(self):
        store = mock.Mock()
        store.try_begin_workspace_restore.return_value = RestoreLockDecision(outcome="STARTED")
        request = RestoreWorkspaceVersionRequest(
            run_id="run-1",
            workspace_id="33333333-3333-3333-3333-333333333333",
            version_id="11111111-1111-1111-1111-111111111111",
            idempotency_key="restore-1",
            download_url="https://example.test/alphafrog-sandbox-v1/get",
        )
        with mock.patch(
            "app.archive_service.download_to_file",
            side_effect=ArchiveHttpError(413, "too large"),
        ), mock.patch("app.archive_service.os.close"), mock.patch(
            "app.archive_service.tempfile.mkstemp", return_value=(3, "/tmp/ws-archive-dl-x.tgz")
        ), mock.patch.object(Path, "unlink"):
            response = restore_workspace_version(store, request, Path("/tmp/ws"))
        store.abort_workspace_restore.assert_called_once()
        self.assertEqual(response.result, RESULT_REJECTED)

    def test_restore_tar_error_is_rejected(self):
        store = mock.Mock()
        store.try_begin_workspace_restore.return_value = RestoreLockDecision(outcome="STARTED")
        store.find_workspace_version_by_id.return_value = _version_row()
        request = RestoreWorkspaceVersionRequest(
            run_id="run-1",
            workspace_id="33333333-3333-3333-3333-333333333333",
            version_id="11111111-1111-1111-1111-111111111111",
            idempotency_key="restore-1",
            download_url="https://example.test/alphafrog-sandbox-v1/get",
        )
        with mock.patch(
            "app.archive_service.download_to_file", side_effect=_write_download
        ), mock.patch(
            "app.archive_service.unpack_workspace",
            side_effect=tarfile.ReadError("truncated"),
        ), mock.patch("app.archive_service.os.close"), mock.patch(
            "app.archive_service.tempfile.mkstemp", return_value=(3, "/tmp/ws-archive-dl-x.tgz")
        ), mock.patch.object(Path, "unlink"):
            response = restore_workspace_version(store, request, Path("/tmp/ws"))
        store.abort_workspace_restore.assert_called_once()
        self.assertEqual(response.result, RESULT_REJECTED)

    def test_expired_list_request_accepts_encoded_cursor(self):
        from datetime import datetime, timezone

        from app.store.versions import encode_expired_page_token

        token = encode_expired_page_token(
            datetime(2026, 12, 19, 12, 0, 0, tzinfo=timezone.utc),
            "11111111-1111-1111-1111-111111111111",
        )
        request = ListExpiredWorkspaceVersionsRequest(page_size=2, page_token=token)
        self.assertEqual(request.page_token, token)
        with self.assertRaises(Exception):
            ListExpiredWorkspaceVersionsRequest(page_size=2, page_token="not-a-cursor")

    def test_prune_prefix_reject_is_not_busy(self):
        store = mock.Mock()
        store.find_workspace_version_by_id.return_value = _version_row()
        request = PruneWorkspaceVersionsRequest(
            workspace_id="33333333-3333-3333-3333-333333333333",
            version_id="11111111-1111-1111-1111-111111111111",
            idempotency_key="prune-1",
            delete_url="https://example.test/alphafrog-rag/secret.md",
        )
        response = prune_workspace_version(store, request)
        store.delete_workspace_version_row.assert_not_called()
        self.assertEqual(response.outcome, "REJECTED")


if __name__ == "__main__":
    unittest.main()
