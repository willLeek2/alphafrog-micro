"""v1.7 平台 05 统一后台审计表与角色 schema 迁移脚本的静态检查。

这份测试不连数据库：它检查脚本在进入真库前就能发现的规范问题——
文件名不符合框架规则、三位数字前缀、平台 05 序号落在 040 到 049、
回退脚本成对、脚本自己管事务、清单里被提前写进未发布版本、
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
VERSION_DIR = "v1.7"
UPGRADE_DIR = MIGRATIONS_DIR / "upgrades" / VERSION_DIR
ROLLBACK_DIR = ROLLBACKS_DIR / VERSION_DIR
PLATFORM05_SEQUENCE_RANGE = range(40, 50)

PLATFORM05_SCRIPTS = (
    "040_admin_operation_audit.sql",
    "041_admin_audit_export_request.sql",
    "042_admin_console_role_capabilities.sql",
)
PLATFORM05_ROLLBACKS = (
    "040_admin_operation_audit_down.sql",
    "041_admin_audit_export_request_down.sql",
    "042_admin_console_role_capabilities_down.sql",
)

FORBIDDEN_TRANSACTION_TOKENS = ("BEGIN;", "COMMIT;", "ROLLBACK;", "\\")
TRANSACTION_KEYWORD_PATTERN = re.compile(r"\b(?:BEGIN|COMMIT|ROLLBACK)\b", re.IGNORECASE)
FORBIDDEN_OWNERSHIP_PATTERN = re.compile(
    r"\bOWNER\s+TO\b|\bGRANT\b|\bALTER\s+ROLE\b|\bSET\s+ROLE\b|\bCREATE\s+ROLE\b",
    re.IGNORECASE,
)


def _version_dir_scripts(directory: Path):
    return sorted(
        path
        for path in directory.glob("[0-9]*_*.sql")
        if re.match(r"^(\d+)_", path.name)
    )


def _strip_comment_lines(text: str) -> str:
    return "\n".join(line.split("--", 1)[0] for line in text.splitlines())


def _strip_dollar_quoted_bodies(text: str) -> str:
    """去掉函数体里的 dollar-quote，避免 plpgsql 的 BEGIN 被当成脚本自己管事务。"""
    return re.sub(r"\$audit_guard\$[\s\S]*?\$audit_guard\$", "$$ $$", text)


class V17AdminConsoleScriptDiscoveryTest(unittest.TestCase):

    def test_filenames_match_framework_pattern(self):
        for name in PLATFORM05_SCRIPTS:
            parsed = Migration.from_file(UPGRADE_DIR / name)
            self.assertIsNotNone(parsed, f"{name} 文件名必须符合框架的 序号_描述.sql 规则")
            self.assertEqual(VERSION_DIR, parsed.module)
            self.assertRegex(parsed.version, r"^04[0-2]$")

    def test_rollback_scripts_exist_and_match_upgrade_numbers(self):
        for upgrade_name, rollback_name in zip(PLATFORM05_SCRIPTS, PLATFORM05_ROLLBACKS):
            rollback_path = ROLLBACK_DIR / rollback_name
            self.assertTrue(rollback_path.is_file(), f"回退脚本必须存在：{rollback_name}")
            upgrade_number = re.match(r"^(\d+)_", upgrade_name).group(1)
            rollback_number = re.match(r"^(\d+)_", rollback_name).group(1)
            self.assertEqual(upgrade_number, rollback_number)
            self.assertTrue(rollback_path.name.endswith("_down.sql"))

    def test_planner_includes_platform05_scripts_for_current_versions(self):
        planner = MigrationPlanner(MANIFEST_PATH, MIGRATIONS_DIR)
        migrations, _ = planner.plan_current("v1.1")
        filenames = [migration.filename for migration in migrations]
        for name in PLATFORM05_SCRIPTS:
            self.assertIn(name, filenames, f"规划器必须把 {name} 排进计划")
            script = next(migration for migration in migrations if migration.filename == name)
            self.assertEqual(VERSION_DIR, script.module)
            self.assertTrue(script.checksum)

    def test_platform05_sequence_numbers_within_allocated_range(self):
        for name in PLATFORM05_SCRIPTS + PLATFORM05_ROLLBACKS:
            number = int(re.match(r"^(\d+)_", name).group(1))
            self.assertIn(
                number,
                PLATFORM05_SEQUENCE_RANGE,
                f"平台 05 脚本序号 {number:03d} 超出分配区间 040 到 049",
            )

    def test_v17_upgrade_sequence_numbers_are_unique(self):
        scripts = _version_dir_scripts(UPGRADE_DIR)
        numbers = [int(re.match(r"^(\d+)_", path.name).group(1)) for path in scripts]
        duplicates = sorted({number for number in numbers if numbers.count(number) > 1})
        self.assertEqual([], duplicates, f"upgrades/v1.7/ 目录里出现重复序号：{duplicates}")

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
        self.assertEqual([], missing, f"v1.7 升级脚本序号 {missing} 缺少对应回退脚本")
        orphan = sorted(rollback_numbers - upgrade_numbers)
        self.assertEqual([], orphan, f"v1.7 回退脚本序号 {orphan} 找不到对应升级脚本")

    def test_upgrade_scripts_do_not_control_transactions_themselves(self):
        for name in PLATFORM05_SCRIPTS:
            text = _strip_dollar_quoted_bodies((UPGRADE_DIR / name).read_text(encoding="utf-8"))
            for token in FORBIDDEN_TRANSACTION_TOKENS:
                self.assertNotIn(token, text, f"{name} 里不允许出现 {token!r}")
            keyword = TRANSACTION_KEYWORD_PATTERN.search(text)
            self.assertIsNone(
                keyword,
                f"{name} 里不允许出现独立的事务关键字 {keyword.group(0) if keyword else ''!r}",
            )

    def test_manifest_does_not_contain_v17(self):
        manifest_text = MANIFEST_PATH.read_text(encoding="utf-8")
        self.assertNotIn('"v1.7"', manifest_text)
        manifest = json.loads(manifest_text)
        tags = [version.get("tag") for version in manifest.get("versions", [])]
        self.assertNotIn(VERSION_DIR, tags)

    def test_upgrade_script_writes_are_idempotent(self):
        audit_text = (UPGRADE_DIR / "040_admin_operation_audit.sql").read_text(encoding="utf-8")
        export_text = (UPGRADE_DIR / "041_admin_audit_export_request.sql").read_text(encoding="utf-8")
        for text, name in ((audit_text, "040"), (export_text, "041")):
            self.assertIn("CREATE TABLE IF NOT EXISTS", text, f"{name} 必须幂等建表")
            self.assertIn("CREATE INDEX IF NOT EXISTS", text, f"{name} 必须幂等建索引")
            sql = _strip_comment_lines(text)
            found_table = re.search(r"\bCREATE\s+TABLE\b(?!\s+IF\s+NOT\s+EXISTS\b)", sql, re.IGNORECASE)
            self.assertIsNone(found_table, f"{name} CREATE TABLE 必须带 IF NOT EXISTS")
            found_index = re.search(
                r"\bCREATE\s+(?:UNIQUE\s+)?INDEX\b(?!\s+IF\s+NOT\s+EXISTS\b)", sql, re.IGNORECASE
            )
            self.assertIsNone(found_index, f"{name} CREATE INDEX 必须带 IF NOT EXISTS")

        schema_text = (UPGRADE_DIR / "042_admin_console_role_capabilities.sql").read_text(encoding="utf-8")
        self.assertIn("adminConsoleSections", schema_text)
        self.assertIn("allowAdminWrite", schema_text)
        self.assertIn("AND NOT", schema_text)

    def test_audit_table_columns_match_contract(self):
        text = (UPGRADE_DIR / "040_admin_operation_audit.sql").read_text(encoding="utf-8")
        for column in (
            "audit_id",
            "operator_id",
            "operator_username",
            "entry",
            "action",
            "target_type",
            "target_id",
            "result",
            "detail_json",
            "retention_days",
            "expire_at",
            "created_at",
        ):
            self.assertIn(column, text, f"审计表必须包含列 {column}")
        self.assertNotIn("alphafrog_admin_fetch_task_event", text)
        self.assertNotRegex(text, r"\bCREATE\s+ROLE\b", re.IGNORECASE)

    def test_scripts_do_not_hardcode_owner_or_account(self):
        for name in PLATFORM05_SCRIPTS:
            text = (UPGRADE_DIR / name).read_text(encoding="utf-8")
            found = FORBIDDEN_OWNERSHIP_PATTERN.search(text)
            self.assertIsNone(found, f"{name} 不允许写死属主或账号：{found.group(0) if found else ''!r}")
        for name in PLATFORM05_ROLLBACKS:
            text = (ROLLBACK_DIR / name).read_text(encoding="utf-8")
            found = FORBIDDEN_OWNERSHIP_PATTERN.search(text)
            self.assertIsNone(found, f"{name} 不允许写死属主或账号：{found.group(0) if found else ''!r}")

    def test_audit_guard_blocks_business_update_delete_and_allows_cleanup_switch(self):
        text = (UPGRADE_DIR / "040_admin_operation_audit.sql").read_text(encoding="utf-8")
        self.assertIn("CREATE OR REPLACE FUNCTION alphafrog_admin_operation_audit_guard()", text)
        self.assertIn("current_setting('alphafrog.audit_cleanup', true) = 'on'", text)
        self.assertIn("TG_OP = 'DELETE'", text)
        self.assertIn("RAISE EXCEPTION 'alphafrog_admin_operation_audit is insert-only'", text)
        self.assertIn("BEFORE UPDATE OR DELETE ON alphafrog_admin_operation_audit", text)
        self.assertIn("BEFORE TRUNCATE ON alphafrog_admin_operation_audit", text)
        self.assertIn("SET LOCAL alphafrog.audit_cleanup = 'on'", text)
        self.assertIn("RETURN OLD", text)
        function_body = re.search(
            r"\$audit_guard\$(.*?)\$audit_guard\$",
            text,
            re.DOTALL,
        )
        self.assertIsNotNone(function_body, "必须有可识别的触发器函数体")
        body = function_body.group(1)
        delete_gate = re.search(
            r"IF TG_OP = 'DELETE'\s+AND current_setting\('alphafrog\.audit_cleanup', true\) = 'on' THEN\s+RETURN OLD;",
            body,
        )
        self.assertIsNotNone(delete_gate, "清理路径必须在同一事务打开开关后才 RETURN OLD")
        self.assertIn("RAISE EXCEPTION", body)
        raise_after_gate = body.find("RAISE EXCEPTION") > body.find("RETURN OLD")
        self.assertTrue(raise_after_gate, "未打开开关的改、删必须落到 RAISE EXCEPTION")

    def test_rollback_drops_audit_guard_before_table(self):
        text = (ROLLBACK_DIR / "040_admin_operation_audit_down.sql").read_text(encoding="utf-8")
        self.assertIn("DROP TRIGGER IF EXISTS trg_admin_operation_audit_no_update_delete", text)
        self.assertIn("DROP TRIGGER IF EXISTS trg_admin_operation_audit_no_truncate", text)
        self.assertIn("DROP FUNCTION IF EXISTS alphafrog_admin_operation_audit_guard()", text)
        drop_fn = text.find("DROP FUNCTION IF EXISTS alphafrog_admin_operation_audit_guard()")
        drop_table = text.find("DROP TABLE IF EXISTS alphafrog_admin_operation_audit")
        self.assertGreater(drop_table, drop_fn, "回退必须先删触发器和函数，再删表")

    def test_rollback_scripts_drop_idempotently_in_a_transaction(self):
        for name, required in (
            ("040_admin_operation_audit_down.sql", "DROP TABLE IF EXISTS alphafrog_admin_operation_audit"),
            ("041_admin_audit_export_request_down.sql", "DROP TABLE IF EXISTS alphafrog_admin_audit_export_request"),
        ):
            text = (ROLLBACK_DIR / name).read_text(encoding="utf-8")
            self.assertIn("BEGIN;", text)
            self.assertIn("COMMIT;", text)
            self.assertIn(required, text)

        schema_down = (ROLLBACK_DIR / "042_admin_console_role_capabilities_down.sql").read_text(encoding="utf-8")
        self.assertIn("BEGIN;", schema_down)
        self.assertIn("COMMIT;", schema_down)
        self.assertIn("adminConsoleSections", schema_down)
        self.assertIn("allowAdminWrite", schema_down)


if __name__ == "__main__":
    unittest.main()
