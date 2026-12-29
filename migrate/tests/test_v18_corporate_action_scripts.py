"""v1.8 分红、涨跌停价、曾用名迁移脚本的发现规则、事务归属与幂等写法。

这份测试不连数据库：它检查的是脚本还没被应用就能发现的规范问题。
号段 001 到 003 是这三张新表；004 到 009 预留给同版本后续脚本。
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
ROLLBACKS_DIR = REPO_ROOT / "migrate" / "rollbacks"
MANIFEST_PATH = REPO_ROOT / "migrate" / "version_manifest.json"
VERSION_DIR = "v1.8"
UPGRADE_DIR = MIGRATIONS_DIR / "upgrades" / VERSION_DIR
ROLLBACK_DIR = ROLLBACKS_DIR / VERSION_DIR
ALLOCATED_RANGE = range(1, 10)
CURRENT_SCRIPTS = (
    "001_stock_dividend.sql",
    "002_stk_limit.sql",
    "003_stock_namechange.sql",
)
FORBIDDEN_TRANSACTION_TOKENS = ("BEGIN;", "COMMIT;", "ROLLBACK;", "\\")
TRANSACTION_KEYWORD_PATTERN = re.compile(r"\b(?:BEGIN|COMMIT|ROLLBACK)\b", re.IGNORECASE)
FORBIDDEN_OWNERSHIP_PATTERN = re.compile(
    r"\bOWNER\s+TO\b|\bGRANT\b|\bALTER\s+ROLE\b|\bSET\s+ROLE\b",
    re.IGNORECASE,
)
DIVIDEND_UNIQ = (
    "CREATE UNIQUE INDEX IF NOT EXISTS alphafrog_stock_dividend_uniq ON alphafrog_stock_dividend "
    "(ts_code, end_date, ann_date, div_proc, COALESCE(ex_date, 0), COALESCE(imp_ann_date, 0))"
)


def _version_dir_scripts(directory: Path):
    return sorted(
        path
        for path in directory.glob("[0-9]*_*.sql")
        if re.match(r"^(\d+)_", path.name)
    )


def _strip_comment_lines(text: str) -> str:
    return "\n".join(line.split("--", 1)[0] for line in text.splitlines())


class V18CorporateActionScriptDiscoveryTest(unittest.TestCase):

    def test_current_upgrade_filenames_match_framework_pattern(self):
        for name in CURRENT_SCRIPTS:
            parsed = Migration.from_file(UPGRADE_DIR / name)
            self.assertIsNotNone(parsed, f"{name} 必须符合框架的 序号_描述.sql 规则")
            self.assertEqual(VERSION_DIR, parsed.module)

    def test_upgrade_filenames_use_three_digit_prefix(self):
        scripts = _version_dir_scripts(UPGRADE_DIR)
        actual_names = [path.name for path in scripts]
        for name in CURRENT_SCRIPTS:
            self.assertIn(name, actual_names, f"v1.8 升级目录必须包含 {name}")
        for path in scripts:
            self.assertRegex(
                path.name,
                r"^\d{3}_[A-Za-z0-9_]+\.sql$",
                f"v1.8 升级脚本必须使用三位数字前缀加下划线：{path.name}",
            )

    def test_sequence_numbers_unique_and_within_allocated_range(self):
        scripts = _version_dir_scripts(UPGRADE_DIR)
        numbers = [int(re.match(r"^(\d+)_", path.name).group(1)) for path in scripts]
        duplicates = sorted({number for number in numbers if numbers.count(number) > 1})
        self.assertEqual([], duplicates, f"upgrades/v1.8/ 目录里出现重复序号：{duplicates}")
        for name in CURRENT_SCRIPTS:
            number = int(re.match(r"^(\d+)_", name).group(1))
            self.assertIn(number, ALLOCATED_RANGE, f"序号 {number:03d} 超出 001 到 009")

    def test_every_upgrade_number_has_rollback_script(self):
        upgrade_numbers = {
            int(re.match(r"^(\d+)_", path.name).group(1))
            for path in _version_dir_scripts(UPGRADE_DIR)
        }
        rollback_numbers = {
            int(match.group(1))
            for path in ROLLBACK_DIR.glob("*.sql")
            if (match := re.match(r"^(\d+)_.*_down\.sql$", path.name))
        }
        self.assertEqual(sorted(upgrade_numbers), sorted(rollback_numbers))

    def test_planner_includes_v18_scripts_for_current_versions(self):
        planner = MigrationPlanner(MANIFEST_PATH, MIGRATIONS_DIR)
        migrations, _ = planner.plan_current("v1.1")
        filenames = [migration.filename for migration in migrations]
        for name in CURRENT_SCRIPTS:
            self.assertIn(name, filenames, f"规划器必须把 {name} 排进计划")
            script = next(migration for migration in migrations if migration.filename == name)
            self.assertEqual(VERSION_DIR, script.module)
            self.assertTrue(script.checksum)

    def test_upgrade_scripts_do_not_control_transactions(self):
        for path in _version_dir_scripts(UPGRADE_DIR):
            text = path.read_text(encoding="utf-8")
            for token in FORBIDDEN_TRANSACTION_TOKENS:
                self.assertNotIn(token, text, f"{path.name} 里不允许出现 {token!r}")
            keyword = TRANSACTION_KEYWORD_PATTERN.search(_strip_comment_lines(text))
            self.assertIsNone(
                keyword,
                f"{path.name} 里不允许出现独立的事务关键字",
            )

    def test_rollback_scripts_wrap_drops_in_a_transaction(self):
        for path in ROLLBACK_DIR.glob("*_down.sql"):
            text = path.read_text(encoding="utf-8")
            self.assertIn("BEGIN;", text, f"{path.name} 必须以 BEGIN; 开头事务")
            self.assertIn("COMMIT;", text, f"{path.name} 必须以 COMMIT; 结尾")
            self.assertRegex(
                text,
                r"\bDROP\s+(?:TABLE|INDEX)\s+IF\s+EXISTS\b",
                f"{path.name} 必须幂等删除表或索引",
            )
        for name in CURRENT_SCRIPTS:
            down_path = ROLLBACK_DIR / name.replace(".sql", "_down.sql")
            self.assertIn(
                "DROP TABLE IF EXISTS",
                down_path.read_text(encoding="utf-8"),
                f"{down_path.name} 必须幂等删除表",
            )

    def test_dividend_rollback_drops_unique_index_before_table(self):
        text = (ROLLBACK_DIR / "001_stock_dividend_down.sql").read_text(encoding="utf-8")
        drop_index = text.find("DROP INDEX IF EXISTS alphafrog_stock_dividend_uniq")
        drop_table = text.find("DROP TABLE IF EXISTS alphafrog_stock_dividend")
        self.assertNotEqual(-1, drop_index)
        self.assertNotEqual(-1, drop_table)
        self.assertLess(drop_index, drop_table, "必须先 DROP INDEX 再 DROP TABLE")

    def test_dividend_upgrade_uses_expression_unique_index_not_primary_key(self):
        text = (UPGRADE_DIR / "001_stock_dividend.sql").read_text(encoding="utf-8")
        compact = re.sub(r"\s+", " ", text)
        compact = compact.replace("( ", "(").replace(" )", ")")
        self.assertIn(DIVIDEND_UNIQ, compact)
        sql = _strip_comment_lines(text).upper()
        self.assertNotIn("PRIMARY KEY", sql)
        sql = _strip_comment_lines(text)
        self.assertIsNone(
            re.search(r"\bCREATE\s+(?:UNIQUE\s+)?INDEX\b(?!\s+IF\s+NOT\s+EXISTS\b)", sql, re.IGNORECASE),
            "CREATE INDEX / CREATE UNIQUE INDEX 必须带 IF NOT EXISTS",
        )
        self.assertIsNone(
            re.search(r"\bCREATE\s+TABLE\b(?!\s+IF\s+NOT\s+EXISTS\b)", sql, re.IGNORECASE),
            "CREATE TABLE 必须带 IF NOT EXISTS",
        )

    def test_upgrade_writes_are_idempotent(self):
        for path in _version_dir_scripts(UPGRADE_DIR):
            sql = _strip_comment_lines(path.read_text(encoding="utf-8"))
            checks = (
                (r"\bCREATE\s+TABLE\b(?!\s+IF\s+NOT\s+EXISTS\b)", "CREATE TABLE 必须带 IF NOT EXISTS"),
                (r"\bCREATE\s+(?:UNIQUE\s+)?INDEX\b(?!\s+IF\s+NOT\s+EXISTS\b)",
                 "CREATE INDEX / CREATE UNIQUE INDEX 必须带 IF NOT EXISTS"),
                (r"\bADD\s+COLUMN\b(?!\s+IF\s+NOT\s+EXISTS\b)",
                 "ADD COLUMN 必须带 IF NOT EXISTS"),
            )
            for pattern, message in checks:
                found = re.search(pattern, sql, re.IGNORECASE)
                self.assertIsNone(found, f"{path.name}: {message}；发现写成: {found.group(0) if found else ''!r}")

    def test_scripts_do_not_hardcode_owner_or_account(self):
        for path in list(_version_dir_scripts(UPGRADE_DIR)) + list(ROLLBACK_DIR.glob("*.sql")):
            found = FORBIDDEN_OWNERSHIP_PATTERN.search(path.read_text(encoding="utf-8"))
            self.assertIsNone(found, f"{path.name} 不允许写死属主或账号")

    def test_filenames_are_unique_across_upgrade_directories(self):
        names = {}
        for path in (MIGRATIONS_DIR / "upgrades").rglob("*.sql"):
            names.setdefault(path.name, []).append(str(path.relative_to(REPO_ROOT)))
        collisions = {name: paths for name, paths in names.items() if len(paths) > 1}
        self.assertEqual({}, collisions, f"升级脚本文件名必须跨版本目录唯一：{collisions}")

    def test_manifest_does_not_contain_v18(self):
        manifest_text = MANIFEST_PATH.read_text(encoding="utf-8")
        self.assertNotIn('"v1.8"', manifest_text, "v1.8 是开发中版本，脚本不许自己往清单里加版本")
        manifest = json.loads(manifest_text)
        tags = [version.get("tag") for version in manifest.get("versions", [])]
        self.assertNotIn(VERSION_DIR, tags)
        for version in manifest.get("versions", []):
            for upgrade in version.get("upgrades", []):
                self.assertNotIn(VERSION_DIR, upgrade, "清单里任何版本的 upgrades 列表都不能引用 v1.8 目录")


if __name__ == "__main__":
    unittest.main()
