"""v1.6 Tiingo 升级脚本由 migrate.py 自动发现，脚本内不得自管事务。"""

import re
import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[2]))

from migrate.migrate import Migration, MigrationPlanner

REPO_ROOT = Path(__file__).resolve().parents[2]
MIGRATIONS_DIR = REPO_ROOT / "migrate" / "migrations"
MANIFEST_PATH = REPO_ROOT / "migrate" / "version_manifest.json"
TIINGO_SCRIPT = "004_tiingo_us_multi_asset.sql"
TIINGO_VERSION_DIR = "v1.6"


class V16TiingoScriptDiscoveryTest(unittest.TestCase):

    def test_filename_matches_framework_pattern(self):
        parsed = Migration.from_file(MIGRATIONS_DIR / "upgrades" / TIINGO_VERSION_DIR / TIINGO_SCRIPT)
        self.assertIsNotNone(parsed, "文件名必须符合框架的 序号_描述.sql 规则")
        self.assertEqual(TIINGO_VERSION_DIR, parsed.module)

    def test_planner_includes_tiingo_script_for_current_versions(self):
        planner = MigrationPlanner(MANIFEST_PATH, MIGRATIONS_DIR)
        migrations, _ = planner.plan_current("v1.1")
        filenames = [migration.filename for migration in migrations]
        self.assertIn(
            TIINGO_SCRIPT,
            filenames,
            "规划器必须把 004_tiingo_us_multi_asset.sql 排进计划",
        )
        script = next(migration for migration in migrations if migration.filename == TIINGO_SCRIPT)
        self.assertEqual(TIINGO_VERSION_DIR, script.module)
        self.assertTrue(script.checksum)

    def test_upgrade_script_does_not_control_transactions_itself(self):
        text = (MIGRATIONS_DIR / "upgrades" / TIINGO_VERSION_DIR / TIINGO_SCRIPT).read_text(
            encoding="utf-8")
        for token in ("BEGIN;", "COMMIT;", "ROLLBACK;", "\\"):
            self.assertNotIn(
                token,
                text,
                f"迁移管理器按整份文件执行并且自己管事务，脚本里不允许出现 {token!r}",
            )

    def test_sequence_numbers_in_v16_are_contiguous(self):
        numbers = sorted(
            int(re.match(r"^(\d+)_", path.name).group(1))
            for path in (MIGRATIONS_DIR / "upgrades" / TIINGO_VERSION_DIR).glob("[0-9]*_*.sql")
            if re.match(r"^(\d+)_", path.name)
        )
        self.assertEqual(list(range(1, len(numbers) + 1)), numbers)


if __name__ == "__main__":
    unittest.main()
