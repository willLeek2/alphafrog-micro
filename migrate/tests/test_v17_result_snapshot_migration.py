"""v1.7 组合计算结果快照迁移脚本的静态检查。

本机不连数据库。校验 080–085 号段、升级脚本不写事务控制语句、回退脚本带 BEGIN/COMMIT、
唯一索引写法，以及 version_manifest.json 不被改动。
"""

from __future__ import annotations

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
SNAPSHOT_SCRIPTS = (
    "080_result_snapshot_table.sql",
    "081_result_snapshot_status_log.sql",
    "082_temporary_result.sql",
    "083_portfolio_input_version.sql",
    "084_backtest_run_calculation_rules.sql",
    "085_result_snapshot_indexes.sql",
)
FILENAME = re.compile(r"^(\d{3})_([a-z0-9_]+)\.sql$")
FORBIDDEN = ("BEGIN;", "COMMIT;", "ROLLBACK;", "\\")


class V17ResultSnapshotMigrationTest(unittest.TestCase):

    def _upgrade_path(self, filename: str) -> Path:
        return MIGRATIONS_DIR / "upgrades" / VERSION_DIR / filename

    def _rollback_path(self, filename: str) -> Path:
        return REPO_ROOT / "migrate" / "rollbacks" / "v1.7" / filename.replace(".sql", "_down.sql")

    def test_filenames_use_three_digit_prefix(self):
        for name in SNAPSHOT_SCRIPTS:
            matched = FILENAME.match(name)
            self.assertIsNotNone(matched, f"文件名必须是三位序号加描述：{name}")
            parsed = Migration.from_file(self._upgrade_path(name))
            self.assertIsNotNone(parsed, f"{name} 必须符合序号_描述.sql 规则")
            self.assertEqual(VERSION_DIR, parsed.module)
            number = int(parsed.version)
            self.assertGreaterEqual(number, 80)
            self.assertLessEqual(number, 89)

    def test_upgrade_filenames_unique_across_history(self):
        names = set(SNAPSHOT_SCRIPTS)
        seen = {}
        for path in (MIGRATIONS_DIR / "upgrades").rglob("*.sql"):
            if path.parent.name == "v1.7":
                continue
            if path.name in names:
                seen.setdefault(path.name, []).append(str(path.relative_to(MIGRATIONS_DIR)))
        self.assertEqual(seen, {}, f"完整文件名不能与历史版本重复：{seen}")

    def test_upgrade_scripts_do_not_control_transactions(self):
        for name in SNAPSHOT_SCRIPTS:
            text = self._upgrade_path(name).read_text(encoding="utf-8")
            for token in FORBIDDEN:
                self.assertNotIn(token, text, f"{name} 含有 {token!r}")

    def test_rollback_scripts_use_down_suffix_and_own_transaction(self):
        for name in SNAPSHOT_SCRIPTS:
            down_name = name.replace(".sql", "_down.sql")
            path = self._rollback_path(name)
            self.assertTrue(path.is_file(), f"缺少回退脚本 {down_name}")
            text = path.read_text(encoding="utf-8")
            self.assertIn("BEGIN;", text)
            self.assertIn("COMMIT;", text)

    def test_rollback_scripts_require_on_error_stop(self):
        for name in SNAPSHOT_SCRIPTS:
            down_name = name.replace(".sql", "_down.sql")
            text = self._rollback_path(name).read_text(encoding="utf-8")
            self.assertIn(
                f"psql -v ON_ERROR_STOP=1 -f {down_name}",
                text,
                f"{down_name} 头部必须写明 psql -v ON_ERROR_STOP=1 执行方式",
            )
            self.assertIn("必须带 ON_ERROR_STOP=1", text)

    def test_rollback_drops_in_reverse_dependency_order(self):
        self.assertIn("DROP INDEX IF EXISTS", self._rollback_path("085_result_snapshot_indexes.sql").read_text(encoding="utf-8"))
        self.assertIn("DROP COLUMN IF EXISTS", self._rollback_path("084_backtest_run_calculation_rules.sql").read_text(encoding="utf-8"))
        self.assertIn("DROP TABLE IF EXISTS alphafrog_portfolio_input_version", self._rollback_path("083_portfolio_input_version.sql").read_text(encoding="utf-8"))
        self.assertIn("DROP TABLE IF EXISTS alphafrog_temporary_result", self._rollback_path("082_temporary_result.sql").read_text(encoding="utf-8"))
        self.assertIn("DROP TABLE IF EXISTS alphafrog_result_snapshot_status_log", self._rollback_path("081_result_snapshot_status_log.sql").read_text(encoding="utf-8"))
        self.assertIn("DROP TABLE IF EXISTS alphafrog_result_snapshot", self._rollback_path("080_result_snapshot_table.sql").read_text(encoding="utf-8"))

    def test_planner_includes_scripts_from_v16(self):
        planner = MigrationPlanner(MANIFEST_PATH, MIGRATIONS_DIR)
        migrations, _ = planner.plan_current("v1.6")
        filenames = [migration.filename for migration in migrations]
        for name in SNAPSHOT_SCRIPTS:
            self.assertIn(name, filenames, f"规划器必须把 {name} 排进从 v1.6 出发的计划")
            script = next(migration for migration in migrations if migration.filename == name)
            self.assertEqual("v1.7", script.module)
            self.assertTrue(script.checksum)

    def test_manifest_does_not_contain_v17(self):
        manifest = json.loads(MANIFEST_PATH.read_text(encoding="utf-8"))
        tags = [version["tag"] for version in manifest["versions"]]
        self.assertNotIn(VERSION_DIR, tags, "开发中版本不写入 version_manifest.json")
        upgrades = [
            upgrade
            for version in manifest["versions"]
            for upgrade in version.get("upgrades", [])
        ]
        self.assertFalse(
            any(upgrade.startswith(VERSION_DIR + "/") for upgrade in upgrades),
            "version_manifest.json 不能提前登记 v1.7 目录",
        )

    def test_unique_indexes_use_create_unique_index_if_not_exists(self):
        text = self._upgrade_path("085_result_snapshot_indexes.sql").read_text(encoding="utf-8")
        self.assertNotIn("ADD CONSTRAINT", text)
        self.assertIn("CREATE UNIQUE INDEX IF NOT EXISTS uq_result_snapshot_result_no", text)
        self.assertIn("CREATE UNIQUE INDEX IF NOT EXISTS uq_result_snapshot_idempotency", text)
        self.assertIn("WHERE idempotency_key IS NOT NULL", text)
        self.assertIn("CREATE UNIQUE INDEX IF NOT EXISTS uq_result_snapshot_chain_seq", text)
        self.assertIn("CREATE UNIQUE INDEX IF NOT EXISTS uq_result_snapshot_chain_available", text)
        self.assertIn("WHERE status = 'AVAILABLE'", text)

    def test_snapshot_table_has_no_cascade_delete(self):
        text = self._upgrade_path("080_result_snapshot_table.sql").read_text(encoding="utf-8")
        self.assertIn("CREATE TABLE IF NOT EXISTS alphafrog_result_snapshot", text)
        self.assertIn("content_canonical TEXT NOT NULL", text)
        self.assertIn("content_sha256 VARCHAR(64) NOT NULL", text)
        self.assertNotIn("ON DELETE CASCADE", text)

    def test_run_calculation_columns_allow_null(self):
        text = self._upgrade_path("084_backtest_run_calculation_rules.sql").read_text(encoding="utf-8")
        self.assertIn("ADD COLUMN IF NOT EXISTS calculation_rule_json TEXT", text)
        self.assertIn("ADD COLUMN IF NOT EXISTS calculation_rebalance_rule TEXT", text)
        self.assertIn("ADD COLUMN IF NOT EXISTS calculation_benchmark_symbol VARCHAR(64)", text)
        self.assertNotIn("NOT NULL", text)


if __name__ == "__main__":
    unittest.main()
