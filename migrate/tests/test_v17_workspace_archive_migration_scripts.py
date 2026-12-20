"""v1.7 工作区归档迁移脚本：三位序号、历史文件名唯一、规划器可发现。"""

from __future__ import annotations

import re
import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[2]))

from migrate.migrate import MigrationPlanner

REPO_ROOT = Path(__file__).resolve().parents[2]
MIGRATIONS_DIR = REPO_ROOT / "migrate" / "migrations"
UPGRADES_V17 = MIGRATIONS_DIR / "upgrades" / "v1.7"
ROLLBACKS_V17 = REPO_ROOT / "migrate" / "rollbacks" / "v1.7"
MANIFEST_PATH = REPO_ROOT / "migrate" / "version_manifest.json"
FILENAME = re.compile(r"^(\d{3})_([a-z0-9_]+)\.sql$")
FORBIDDEN = ("BEGIN;", "COMMIT;", "ROLLBACK;", "\\")
ARCHIVE_SCRIPTS = (
    "020_sandbox_workspace_version.sql",
    "021_sandbox_workspace_restore_columns.sql",
    "022_agent_run_workspace_archive.sql",
    "023_agent_workspace_archive_prune.sql",
)


class V17WorkspaceArchiveMigrationScriptTest(unittest.TestCase):
    def test_upgrade_scripts_include_020_021_022(self):
        files = {path.name for path in UPGRADES_V17.glob("*.sql")}
        missing = [name for name in ARCHIVE_SCRIPTS if name not in files]
        self.assertEqual([], missing, f"缺少本需求的升级脚本：{missing}")

    def test_upgrade_filenames_use_three_digit_prefix(self):
        for name in ARCHIVE_SCRIPTS:
            matched = FILENAME.match(name)
            self.assertIsNotNone(matched, f"文件名必须是三位序号加描述：{name}")

    def test_upgrade_filenames_unique_across_history(self):
        names = set(ARCHIVE_SCRIPTS)
        seen = {}
        for path in (MIGRATIONS_DIR / "upgrades").rglob("*.sql"):
            if path.parent.name == "v1.7":
                continue
            if path.name in names:
                seen.setdefault(path.name, []).append(str(path.relative_to(MIGRATIONS_DIR)))
        self.assertEqual(seen, {}, f"完整文件名不能与历史版本重复：{seen}")

    def test_upgrade_scripts_do_not_control_transactions(self):
        for name in ARCHIVE_SCRIPTS:
            text = (UPGRADES_V17 / name).read_text(encoding="utf-8")
            for token in FORBIDDEN:
                self.assertNotIn(token, text, f"{name} 含有 {token!r}")

    def test_rollback_scripts_use_down_suffix_and_own_transaction(self):
        for name in ARCHIVE_SCRIPTS:
            down_name = name.replace(".sql", "_down.sql")
            path = ROLLBACKS_V17 / down_name
            self.assertTrue(path.is_file(), f"缺少回退脚本 {down_name}")
            text = path.read_text(encoding="utf-8")
            self.assertIn("BEGIN;", text)
            self.assertIn("COMMIT;", text)

    def test_planner_includes_archive_scripts_from_v16(self):
        planner = MigrationPlanner(MANIFEST_PATH, MIGRATIONS_DIR)
        migrations, _ = planner.plan_current("v1.6")
        filenames = [migration.filename for migration in migrations]
        for name in ARCHIVE_SCRIPTS:
            self.assertIn(name, filenames, f"规划器必须把 {name} 排进从 v1.6 出发的计划")
            script = next(migration for migration in migrations if migration.filename == name)
            self.assertEqual("v1.7", script.module)
            self.assertTrue(script.checksum)

    def test_023_adds_lane_tag_idempotently(self):
        text = (UPGRADES_V17 / "023_agent_workspace_archive_prune.sql").read_text(encoding="utf-8")
        self.assertIn(
            "ALTER TABLE IF EXISTS alphafrog_agent_workspace_archive_prune",
            text,
        )
        self.assertIn("ADD COLUMN IF NOT EXISTS lane_tag TEXT;", text)

    def test_logical_created_index_orders_version_id_desc(self):
        text = (UPGRADES_V17 / "020_sandbox_workspace_version.sql").read_text(encoding="utf-8")
        self.assertIn(
            "(logical_workspace_id, created_at DESC, version_id DESC)",
            text,
        )


if __name__ == "__main__":
    unittest.main()
