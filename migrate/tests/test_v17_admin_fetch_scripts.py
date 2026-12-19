"""v1.7 平台 01 抓取任务控制面迁移脚本的发现规则、事务归属与幂等写法。

这份测试不连数据库：它检查的是「脚本还没被应用就能发现的规范问题」——
文件名不符合框架规则、三位数字前缀缺失或 v1.7 目录内序号重复、序号超出平台 01
分配的 001 到 009 号段、回退脚本缺失、脚本自己管事务、清单里被提前写进未发布版本、
重复执行会报错的写法，以及写死数据库账号或属主。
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
CONTROL_PLANE_SCRIPT = "001_admin_fetch_control_plane.sql"
CONTROL_PLANE_ROLLBACK = "001_admin_fetch_control_plane_down.sql"
CONTROL_PLANE_VERSION_DIR = "v1.7"
UPGRADE_DIR = MIGRATIONS_DIR / "upgrades" / CONTROL_PLANE_VERSION_DIR
ROLLBACK_DIR = ROLLBACKS_DIR / CONTROL_PLANE_VERSION_DIR
# v1.7 编号按平台分段：平台 01 使用 001 到 009（平台 06 使用 010 到 019）。
PLATFORM01_SEQUENCE_RANGE = range(1, 10)

# 迁移框架会把整份升级脚本包在一个事务里执行，脚本自己不能开事务或切回滚。
FORBIDDEN_TRANSACTION_TOKENS = ("BEGIN;", "COMMIT;", "ROLLBACK;", "\\")
# 独立的事务关键字同样不允许出现在升级脚本里（注释和字符串也不应该写它们）。
TRANSACTION_KEYWORD_PATTERN = re.compile(r"\b(?:BEGIN|COMMIT|ROLLBACK)\b", re.IGNORECASE)
# 不允许在迁移脚本里写死账号或属主（账号由执行环境提供）。
FORBIDDEN_OWNERSHIP_PATTERN = re.compile(
    r"\bOWNER\s+TO\b|\bGRANT\b|\bALTER\s+ROLE\b|\bSET\s+ROLE\b",
    re.IGNORECASE,
)


def _version_dir_scripts(directory: Path):
    """返回目录中符合 序号_描述.sql 规则的脚本文件。"""
    return sorted(
        path
        for path in directory.glob("[0-9]*_*.sql")
        if re.match(r"^(\d+)_", path.name)
    )


def _strip_comment_lines(text: str) -> str:
    """去掉以 -- 开头的 SQL 注释部分，只保留真正会执行的语句。"""
    return "\n".join(line.split("--", 1)[0] for line in text.splitlines())


class V17AdminFetchScriptDiscoveryTest(unittest.TestCase):

    def test_filename_matches_framework_pattern(self):
        parsed = Migration.from_file(UPGRADE_DIR / CONTROL_PLANE_SCRIPT)
        self.assertIsNotNone(parsed, "文件名必须符合框架的 序号_描述.sql 规则")
        self.assertEqual(CONTROL_PLANE_VERSION_DIR, parsed.module)
        self.assertEqual("001", parsed.version)

    def test_rollback_script_exists_and_matches_upgrade_number(self):
        rollback_path = ROLLBACK_DIR / CONTROL_PLANE_ROLLBACK
        self.assertTrue(rollback_path.is_file(), "回退脚本必须与升级脚本成对存在")
        upgrade_number = re.match(r"^(\d+)_", CONTROL_PLANE_SCRIPT).group(1)
        rollback_number = re.match(r"^(\d+)_", CONTROL_PLANE_ROLLBACK).group(1)
        self.assertEqual(upgrade_number, rollback_number, "回退脚本序号必须与升级脚本一致")
        self.assertTrue(rollback_path.name.endswith("_down.sql"), "回退脚本文件名必须以 _down.sql 结尾")

    def test_planner_includes_control_plane_script_for_current_versions(self):
        planner = MigrationPlanner(MANIFEST_PATH, MIGRATIONS_DIR)
        migrations, _ = planner.plan_current("v1.1")
        filenames = [migration.filename for migration in migrations]
        self.assertIn(
            CONTROL_PLANE_SCRIPT,
            filenames,
            "规划器必须把 001_admin_fetch_control_plane.sql 排进计划",
        )
        script = next(migration for migration in migrations if migration.filename == CONTROL_PLANE_SCRIPT)
        self.assertEqual(CONTROL_PLANE_VERSION_DIR, script.module)
        self.assertTrue(script.checksum)

    def test_v17_upgrade_filenames_use_three_digit_prefix(self):
        scripts = _version_dir_scripts(UPGRADE_DIR)
        self.assertIn(
            CONTROL_PLANE_SCRIPT,
            [path.name for path in scripts],
            "v1.7 至少包含平台 01 的 001_admin_fetch_control_plane.sql",
        )
        for path in scripts:
            self.assertRegex(
                path.name,
                r"^\d{3}_[A-Za-z0-9_]+\.sql$",
                f"v1.7 升级脚本必须使用三位数字前缀加下划线：{path.name}",
            )
        for name in (CONTROL_PLANE_SCRIPT, CONTROL_PLANE_ROLLBACK):
            self.assertRegex(name, r"^\d{3}_", f"平台 01 脚本必须使用三位数字前缀：{name}")

    def test_v17_upgrade_sequence_numbers_are_unique(self):
        # v1.7 按需求分段编号（平台 01 为 001 到 009，平台 06 为 010 到 019），
        # 合在一起时 001 与 010 之间本来就有空号，所以这里不强求从 1 开始连续，
        # 只要求同一个版本目录里没有重复序号。
        scripts = _version_dir_scripts(UPGRADE_DIR)
        numbers = [int(re.match(r"^(\d+)_", path.name).group(1)) for path in scripts]
        duplicates = sorted({number for number in numbers if numbers.count(number) > 1})
        self.assertEqual(
            [],
            duplicates,
            f"upgrades/v1.7/ 目录里出现重复序号：{duplicates}",
        )

    def test_control_plane_sequence_number_within_allocated_range(self):
        upgrade_number = int(re.match(r"^(\d+)_", CONTROL_PLANE_SCRIPT).group(1))
        rollback_number = int(re.match(r"^(\d+)_", CONTROL_PLANE_ROLLBACK).group(1))
        self.assertIn(
            upgrade_number,
            PLATFORM01_SEQUENCE_RANGE,
            f"平台 01 的升级脚本序号 {upgrade_number:03d} 超出分配区间 001 到 009",
        )
        self.assertIn(
            rollback_number,
            PLATFORM01_SEQUENCE_RANGE,
            f"平台 01 的回退脚本序号 {rollback_number:03d} 超出分配区间 001 到 009",
        )

    def test_every_v17_upgrade_number_has_rollback_script(self):
        upgrade_numbers = {
            int(re.match(r"^(\d+)_", path.name).group(1))
            for path in _version_dir_scripts(UPGRADE_DIR)
        }
        rollback_numbers = {
            int(match.group(1))
            for path in ROLLBACK_DIR.glob("*.sql")
            if (match := re.match(r"^(\d+)_.*_down\.sql$", path.name))
        }
        missing = sorted(upgrade_numbers - rollback_numbers)
        self.assertEqual(
            [],
            missing,
            f"v1.7 升级脚本序号 {missing} 缺少对应的 序号_描述_down.sql 回退脚本",
        )
        orphan = sorted(rollback_numbers - upgrade_numbers)
        self.assertEqual(
            [],
            orphan,
            f"v1.7 回退脚本序号 {orphan} 找不到对应的 序号_描述.sql 升级脚本（必须一一对应）",
        )
        self.assertEqual(
            sorted(upgrade_numbers),
            sorted(rollback_numbers),
            "v1.7 升级脚本与回退脚本的序号集合必须完全一致（一一对应）",
        )

    def test_upgrade_script_does_not_control_transactions_itself(self):
        text = (UPGRADE_DIR / CONTROL_PLANE_SCRIPT).read_text(encoding="utf-8")
        for token in FORBIDDEN_TRANSACTION_TOKENS:
            self.assertNotIn(
                token,
                text,
                f"迁移管理器按整份文件执行并且自己管事务，脚本里不允许出现 {token!r}",
            )
        keyword = TRANSACTION_KEYWORD_PATTERN.search(text)
        self.assertIsNone(
            keyword,
            f"001 升级脚本里不允许出现独立的事务关键字 {keyword.group(0) if keyword else ''!r}",
        )

    def test_all_v17_upgrade_scripts_do_not_contain_transaction_tokens(self):
        for path in _version_dir_scripts(UPGRADE_DIR):
            text = path.read_text(encoding="utf-8")
            for token in FORBIDDEN_TRANSACTION_TOKENS:
                self.assertNotIn(
                    token,
                    text,
                    f"{path.name} 里不允许出现 {token!r}（迁移框架自己管事务）",
                )

    def test_manifest_does_not_contain_v17(self):
        manifest_text = MANIFEST_PATH.read_text(encoding="utf-8")
        self.assertNotIn(
            '"v1.7"',
            manifest_text,
            "v1.7 是开发中版本，由负责人统一发布，脚本不许自己往清单里加版本",
        )
        manifest = json.loads(manifest_text)
        tags = [version.get("tag") for version in manifest.get("versions", [])]
        self.assertNotIn(CONTROL_PLANE_VERSION_DIR, tags, "清单里不能出现 v1.7 条目")
        for version in manifest.get("versions", []):
            for upgrade in version.get("upgrades", []):
                self.assertNotIn(
                    CONTROL_PLANE_VERSION_DIR,
                    upgrade,
                    "清单里任何版本的 upgrades 列表都不能引用 v1.7 目录",
                )

    def test_upgrade_script_writes_are_idempotent(self):
        text = (UPGRADE_DIR / CONTROL_PLANE_SCRIPT).read_text(encoding="utf-8")
        for required in (
            "CREATE TABLE IF NOT EXISTS",
            "ADD COLUMN IF NOT EXISTS",
            "CREATE INDEX IF NOT EXISTS",
            "CREATE UNIQUE INDEX IF NOT EXISTS",
        ):
            self.assertIn(required, text, f"升级脚本必须使用 {required} 保证可重复执行")

        sql = _strip_comment_lines(text)
        checks = (
            (r"\bCREATE\s+TABLE\b(?!\s+IF\s+NOT\s+EXISTS\b)", "CREATE TABLE 必须带 IF NOT EXISTS"),
            (r"\bCREATE\s+(?:UNIQUE\s+)?INDEX\b(?!\s+IF\s+NOT\s+EXISTS\b)",
             "CREATE INDEX / CREATE UNIQUE INDEX 必须带 IF NOT EXISTS"),
            (r"\bADD\s+COLUMN\b(?!\s+IF\s+NOT\s+EXISTS\b)",
             "ADD COLUMN 必须带 IF NOT EXISTS"),
        )
        for pattern, message in checks:
            found = re.search(pattern, sql, re.IGNORECASE)
            self.assertIsNone(
                found,
                f"{message}；发现写成: {found.group(0) if found else ''!r}",
            )

    def test_scripts_do_not_hardcode_owner_or_account(self):
        for label, path in (
            ("升级脚本", UPGRADE_DIR / CONTROL_PLANE_SCRIPT),
            ("回退脚本", ROLLBACK_DIR / CONTROL_PLANE_ROLLBACK),
        ):
            text = path.read_text(encoding="utf-8")
            found = FORBIDDEN_OWNERSHIP_PATTERN.search(text)
            self.assertIsNone(
                found,
                f"{label}不允许写死属主或账号相关语句：{found.group(0) if found else ''!r}",
            )

    def test_rollback_script_drops_idempotently_in_a_transaction(self):
        text = (ROLLBACK_DIR / CONTROL_PLANE_ROLLBACK).read_text(encoding="utf-8")
        for required in (
            "BEGIN;",
            "COMMIT;",
            "DROP TABLE IF EXISTS",
            "DROP COLUMN IF EXISTS",
        ):
            self.assertIn(required, text, f"回退脚本必须包含 {required}")


if __name__ == "__main__":
    unittest.main()
