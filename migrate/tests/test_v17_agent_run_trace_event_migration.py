"""v1.7 运行事件归档表迁移脚本的静态检查。

本机不连数据库。校验 074 号段、升级脚本不写事务控制语句、回退脚本带 BEGIN/COMMIT、
表结构与约束名、version_manifest.json 不提前登记 v1.7。建账号脚本放在 ops，不进自动序列。
"""

import json
import re
import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[2]))

from migrate.migrate import Migration, MigrationPlanner

REPO_ROOT = Path(__file__).resolve().parents[2]
MIGRATIONS_DIR = REPO_ROOT / "migrate" / "migrations"
MANIFEST_PATH = REPO_ROOT / "migrate" / "version_manifest.json"
VERSION_DIR = "v1.7"
EVENT_SCRIPT = "074_agent_run_trace_event.sql"
EVENT_ROLLBACK = "074_agent_run_trace_event_down.sql"
EVENT_SEQ_MIN = 74
EVENT_SEQ_MAX = 79
TABLE_NAME = "alphafrog_agent_run_trace_event"
EXPECTED_COLUMNS = [
    "id",
    "run_id",
    "user_id",
    "seq",
    "event_type",
    "payload_json",
    "payload_truncated",
    "payload_digest",
    "trace_id",
    "source",
    "dedupe_key",
    "occurred_at",
    "archived_at",
    "expires_at",
]


class V17AgentRunTraceEventMigrationTest(unittest.TestCase):

    def _upgrade_path(self) -> Path:
        return MIGRATIONS_DIR / "upgrades" / VERSION_DIR / EVENT_SCRIPT

    def _rollback_path(self) -> Path:
        return REPO_ROOT / "migrate" / "rollbacks" / "v1.7" / EVENT_ROLLBACK

    def _upgrade_text(self) -> str:
        return self._upgrade_path().read_text(encoding="utf-8")

    def test_filename_matches_framework_and_allocated_range(self):
        parsed = Migration.from_file(self._upgrade_path())
        self.assertIsNotNone(parsed)
        self.assertEqual(VERSION_DIR, parsed.module)
        number = int(parsed.version)
        self.assertGreaterEqual(number, EVENT_SEQ_MIN)
        self.assertLessEqual(number, EVENT_SEQ_MAX)
        self.assertTrue(self._rollback_path().is_file())

    def test_planner_includes_event_script_for_current_versions(self):
        planner = MigrationPlanner(MANIFEST_PATH, MIGRATIONS_DIR)
        migrations, _ = planner.plan_current("v1.1")
        filenames = [migration.filename for migration in migrations]
        self.assertIn(EVENT_SCRIPT, filenames)
        script = next(migration for migration in migrations if migration.filename == EVENT_SCRIPT)
        self.assertTrue(script.checksum)

    def test_upgrade_script_does_not_control_transactions_itself(self):
        text = self._upgrade_text()
        for token in ("BEGIN;", "COMMIT;", "ROLLBACK;", "\\"):
            self.assertNotIn(token, text)

    def test_rollback_wraps_in_transaction_and_drops_table(self):
        text = self._rollback_path().read_text(encoding="utf-8")
        self.assertIn("BEGIN;", text)
        self.assertIn("SET LOCAL lock_timeout = '5s'", text)
        self.assertIn("COMMIT;", text)
        self.assertIn("DROP TABLE IF EXISTS alphafrog_agent_run_trace_event", text)
        self.assertIn("DROP COLUMN IF EXISTS trace_incomplete_at", text)
        self.assertIn("DROP COLUMN IF EXISTS trace_incomplete_reason", text)

    def test_manifest_does_not_contain_v17(self):
        manifest = json.loads(MANIFEST_PATH.read_text(encoding="utf-8"))
        tags = [version["tag"] for version in manifest["versions"]]
        self.assertNotIn(VERSION_DIR, tags)
        upgrades = [
            upgrade
            for version in manifest["versions"]
            for upgrade in version.get("upgrades", [])
        ]
        self.assertFalse(any(upgrade.startswith(VERSION_DIR + "/") for upgrade in upgrades))

    def test_table_columns_constraints_and_indexes(self):
        text = self._upgrade_text()
        self.assertIn(f"CREATE TABLE IF NOT EXISTS {TABLE_NAME}", text)
        for column in EXPECTED_COLUMNS:
            self.assertIn(column, text, column)
        self.assertIn("CONSTRAINT alphafrog_agent_run_trace_event_run_id_seq_key UNIQUE (run_id, seq)", text)
        self.assertIn("CREATE INDEX IF NOT EXISTS idx_agent_run_trace_event_run_trace", text)
        self.assertIn("CREATE INDEX IF NOT EXISTS idx_agent_run_trace_event_expires", text)
        self.assertIn("ADD COLUMN IF NOT EXISTS trace_incomplete_at TIMESTAMPTZ", text)
        self.assertIn("ADD COLUMN IF NOT EXISTS trace_incomplete_reason VARCHAR(64)", text)
        self.assertIn("SET LOCAL lock_timeout = '5s'", text)
        self.assertNotIn("REFERENCES", text)
        self.assertIn("COMMENT ON TABLE alphafrog_agent_run_trace_event", text)

    def test_precheck_and_role_scripts_live_in_ops(self):
        ops = REPO_ROOT / "migrate" / "ops"
        self.assertTrue((ops / "precheck_074_agent_run_trace_event.sql").is_file())
        role_script = ops / "create_role_af_agent_trace_console_ro.sql"
        self.assertTrue(role_script.is_file())
        role_text = role_script.read_text(encoding="utf-8")
        self.assertIn("af_agent_trace_console_ro", role_text)
        self.assertIn("CREATE ROLE", role_text)
        self.assertIn("NOREPLICATION", role_text)
        self.assertIn("NOBYPASSRLS", role_text)
        self.assertIn("ALTER ROLE af_agent_trace_console_ro", role_text)
        grant_tables = re.findall(
            r"GRANT SELECT ON\s+([A-Za-z0-9_]+)",
            role_text,
            flags=re.IGNORECASE,
        )
        self.assertEqual(
            {
                "alphafrog_agent_run",
                "alphafrog_agent_run_trace_event",
                "alphafrog_agent_run_trace_detail",
            },
            set(grant_tables),
        )
        created_tables = set()
        for script in MIGRATIONS_DIR.rglob("*.sql"):
            created_tables.update(
                re.findall(
                    r"CREATE TABLE(?: IF NOT EXISTS)?\s+([A-Za-z0-9_]+)",
                    script.read_text(encoding="utf-8"),
                    flags=re.IGNORECASE,
                )
            )
        for table in grant_tables:
            self.assertIn(table, created_tables, table)
        self.assertNotRegex(role_text, r"(?i)PASSWORD\s+'")
        upgrade = self._upgrade_text()
        rollback = self._rollback_path().read_text(encoding="utf-8")
        for token in ("CREATE ROLE", "GRANT SELECT", "ALTER ROLE"):
            self.assertNotIn(token, upgrade)
            self.assertNotIn(token, rollback)

    def test_release_gap_backfill_lives_in_ops_and_is_not_planned(self):
        ops = REPO_ROOT / "migrate" / "ops"
        backfill = ops / "backfill_trace_incomplete_archive_release_gap.sql"
        self.assertTrue(backfill.is_file())
        text = backfill.read_text(encoding="utf-8")
        self.assertIn("ARCHIVE_RELEASE_GAP", text)
        self.assertIn("SET LOCAL lock_timeout = '5s'", text)
        self.assertIn("COALESCE", text)
        self.assertIn(":'batchRunIds'", text)
        self.assertIn(":'windowStartedAt'", text)
        self.assertIn(":'windowEndedAt'", text)
        self.assertIn('{"run-a","run-b"}', text)
        self.assertFalse(
            (MIGRATIONS_DIR / "upgrades" / VERSION_DIR
             / "backfill_trace_incomplete_archive_release_gap.sql").is_file()
        )
        planner = MigrationPlanner(MANIFEST_PATH, MIGRATIONS_DIR)
        migrations, _ = planner.plan_current("v1.1")
        filenames = [migration.filename for migration in migrations]
        self.assertNotIn("backfill_trace_incomplete_archive_release_gap.sql", filenames)


if __name__ == "__main__":
    unittest.main()
