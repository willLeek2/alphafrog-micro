"""归档版本表：过期分页游标、按逻辑工作区号列出、恢复锁与过期时刻更新。"""

from __future__ import annotations

import os
import sys
import unittest
import uuid
from datetime import datetime, timedelta, timezone
from pathlib import Path

import psycopg

from app.store import versions
from app.store._rows import from_db_time

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from tests.store_schema import ensure_store_schema  # noqa: E402

STORE_TEST_DSN = os.environ.get("AF_SANDBOX_STORE_TEST_DSN")


class ExpiredCursorCodecTest(unittest.TestCase):
    def test_roundtrip_keeps_expires_at_and_version_id(self):
        expires_at = datetime(2026, 12, 19, 12, 0, 0, 123456, tzinfo=timezone.utc)
        version_id = "11111111-1111-1111-1111-111111111111"
        token = versions.encode_expired_page_token(expires_at, version_id)
        decoded_at, decoded_id = versions.decode_expired_page_token(token)
        self.assertEqual(decoded_id, version_id)
        self.assertEqual(
            decoded_at.astimezone(timezone.utc).replace(tzinfo=None),
            expires_at.replace(tzinfo=None),
        )

    def test_invalid_token_is_input_error(self):
        with self.assertRaises(ValueError):
            versions.decode_expired_page_token("not-a-cursor")
        with self.assertRaises(ValueError):
            versions.decode_expired_page_token("11111111-1111-1111-1111-111111111111")


class StoreVersionsTest(unittest.TestCase):
    conn = None

    @classmethod
    def setUpClass(cls):
        if not STORE_TEST_DSN:
            raise unittest.SkipTest(
                "AF_SANDBOX_STORE_TEST_DSN 未设置：跳过需要 PostgreSQL 的存储包测试"
            )
        ensure_store_schema()
        cls.conn = psycopg.connect(STORE_TEST_DSN, autocommit=True)

    @classmethod
    def tearDownClass(cls):
        if cls.conn is not None:
            cls.conn.close()

    def setUp(self):
        self.conn.execute(
            "TRUNCATE alphafrog_sandbox_task, alphafrog_sandbox_workspace,"
            " alphafrog_sandbox_workspace_version"
        )

    def insert_version(
        self,
        *,
        status: str = "READY",
        expires_at: datetime | None = None,
        logical_workspace_id: str | None = None,
        workspace_id: str | None = None,
        run_id: str | None = None,
        completed_at: datetime | None = None,
        object_key: str | None = None,
        idempotency_key: str | None = None,
        parent_version_id: str | None = None,
        reject_reason: str | None = None,
    ) -> str:
        version_id = str(uuid.uuid4())
        logical = logical_workspace_id or str(uuid.uuid4())
        workspace = workspace_id or str(uuid.uuid4())
        now = datetime.now(timezone.utc)
        completed = completed_at or now
        self.conn.execute(
            """
            INSERT INTO alphafrog_sandbox_workspace_version (
                version_id, logical_workspace_id, workspace_id, run_id, user_id,
                workspace_generation, parent_version_id, object_key, archive_sha256,
                archive_size_bytes, file_count, status, terminal_status, completed_at,
                idempotency_key, source_task_id, reject_reason, expires_at
            ) VALUES (
                %s, %s, %s, %s, %s,
                %s, %s, %s, %s,
                %s, %s, %s, %s, %s,
                %s, %s, %s, %s
            )
            """,
            (
                version_id,
                logical,
                workspace,
                run_id or f"run-{version_id}",
                "user-1",
                "1",
                parent_version_id,
                object_key or f"alphafrog-sandbox-v1/{version_id}.tgz",
                "abc",
                12,
                1,
                status,
                "COMPLETED",
                completed,
                idempotency_key or f"idem-{version_id}",
                None,
                reject_reason,
                expires_at,
            ),
        )
        return version_id

    def insert_workspace(
        self,
        *,
        run_id: str,
        status: str = "ACTIVE",
        holder_task_id: str | None = None,
        restored_version_id: str | None = None,
    ) -> str:
        workspace_id = str(uuid.uuid4())
        self.conn.execute(
            "INSERT INTO alphafrog_sandbox_workspace"
            " (workspace_id, run_id, generation, status, holder_task_id, restored_version_id)"
            " VALUES (%s, %s, '1', %s, %s, %s)",
            (workspace_id, run_id, status, holder_task_id, restored_version_id),
        )
        return workspace_id

    def test_expired_page_survives_deleting_the_cursor_row(self):
        base = datetime.now(timezone.utc) - timedelta(days=2)
        first = self.insert_version(expires_at=base)
        second = self.insert_version(expires_at=base + timedelta(seconds=1))
        third = self.insert_version(expires_at=base + timedelta(seconds=2))
        page, token = versions.list_expired_versions(self.conn, page_size=1, page_token="")
        self.assertEqual([row.version_id for row in page], [first])
        self.assertTrue(token)
        self.conn.execute(
            "DELETE FROM alphafrog_sandbox_workspace_version WHERE version_id = %s",
            (first,),
        )
        page, next_token = versions.list_expired_versions(
            self.conn, page_size=1, page_token=token
        )
        self.assertEqual([row.version_id for row in page], [second])
        self.assertTrue(next_token)
        page, last_token = versions.list_expired_versions(
            self.conn, page_size=1, page_token=next_token
        )
        self.assertEqual([row.version_id for row in page], [third])
        self.assertEqual(last_token, "")

    def test_list_versions_by_logical_workspace_id(self):
        logical = str(uuid.uuid4())
        physical = str(uuid.uuid4())
        other_physical = str(uuid.uuid4())
        kept = self.insert_version(
            logical_workspace_id=logical, workspace_id=physical
        )
        self.insert_version(
            logical_workspace_id=str(uuid.uuid4()), workspace_id=other_physical
        )
        by_physical, _ = versions.list_versions(
            self.conn, workspace_id=physical, page_size=10, page_token=""
        )
        by_logical, _ = versions.list_versions(
            self.conn, workspace_id=logical, page_size=10, page_token=""
        )
        self.assertEqual([row.version_id for row in by_physical], [kept])
        self.assertEqual([row.version_id for row in by_logical], [kept])

    def test_try_begin_restore_existing_when_idle_active_already_restored(self):
        version_id = str(uuid.uuid4())
        workspace_id = self.insert_workspace(
            run_id="run-restore", restored_version_id=version_id
        )
        decision = versions.try_begin_restore(
            self.conn,
            workspace_id=workspace_id,
            run_id="run-restore",
            version_id=str(uuid.uuid4()),
        )
        self.assertEqual(decision.outcome, "EXISTING")
        self.assertEqual(decision.restored_version_id, version_id)
        row = self.conn.execute(
            "SELECT restore_in_progress FROM alphafrog_sandbox_workspace"
            " WHERE workspace_id = %s",
            (workspace_id,),
        ).fetchone()
        self.assertFalse(row[0])

    def test_try_begin_restore_busy_when_holder_present(self):
        holder = str(uuid.uuid4())
        self.conn.execute(
            "INSERT INTO alphafrog_sandbox_task (task_id, status) VALUES (%s, 'RUNNING')",
            (holder,),
        )
        workspace_id = self.insert_workspace(
            run_id="run-busy", holder_task_id=holder
        )
        decision = versions.try_begin_restore(
            self.conn,
            workspace_id=workspace_id,
            run_id="run-busy",
            version_id=str(uuid.uuid4()),
        )
        self.assertEqual(decision.outcome, "BUSY")

    def test_finish_restore_updates_expires_only_for_ready_and_partial(self):
        logical = str(uuid.uuid4())
        workspace_id = self.insert_workspace(run_id="run-finish")
        ready = self.insert_version(
            logical_workspace_id=logical, workspace_id=workspace_id, status="READY"
        )
        partial = self.insert_version(
            logical_workspace_id=logical,
            workspace_id=workspace_id,
            status="PARTIAL",
        )
        rejected = self.insert_version(
            logical_workspace_id=logical,
            workspace_id=workspace_id,
            status="REJECTED",
            expires_at=None,
            reject_reason="too many files",
        )
        expired_at = datetime.now(timezone.utc) - timedelta(days=1)
        expired = self.insert_version(
            logical_workspace_id=logical,
            workspace_id=workspace_id,
            status="READY",
            expires_at=expired_at,
        )
        expired_before = self.conn.execute(
            "SELECT expires_at FROM alphafrog_sandbox_workspace_version"
            " WHERE version_id = %s",
            (expired,),
        ).fetchone()[0]
        versions.finish_restore(
            self.conn, workspace_id=workspace_id, version_id=ready, retention_days=7
        )
        rows = {
            str(row[0]): from_db_time(row[1])
            for row in self.conn.execute(
                "SELECT version_id, expires_at FROM alphafrog_sandbox_workspace_version"
                " WHERE logical_workspace_id = %s",
                (logical,),
            ).fetchall()
        }
        expired_after = self.conn.execute(
            "SELECT expires_at FROM alphafrog_sandbox_workspace_version"
            " WHERE version_id = %s",
            (expired,),
        ).fetchone()[0]
        self.assertIsNotNone(rows[ready])
        self.assertIsNotNone(rows[partial])
        self.assertIsNone(rows[rejected])
        self.assertEqual(expired_before, expired_after)


if __name__ == "__main__":
    unittest.main()
