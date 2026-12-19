"""v1.7 运行轨迹长期明细表迁移脚本的静态检查。

本机不连数据库：这里盯的是脚本在进入真库前就能发现的问题——v1.7 按需求分段分配编号，
001_ 与 010_ 之间是有意留空的空号，不要求从 1 开始连续无跳号；改为校验三位数字前缀、
版本目录内没有重复序号、本项平台 06 脚本序号落在 010_ 到 019_ 的分配区间内。同时检查
文件名符合框架规则、所有版本目录里没有同名脚本、脚本自己写了事务控制语句、版本清单被提前登记、
建表/建索引不是幂等写法、表结构缺列缺约束或误加级联外键。回退脚本按现有格式单独校验。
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
TRACE_SCRIPT = "010_agent_run_trace_detail.sql"
TRACE_ROLLBACK_SCRIPT = "010_agent_run_trace_detail_down.sql"
TRACE_VERSION_DIR = "v1.7"
PLATFORM06_SEQ_MIN = 10
PLATFORM06_SEQ_MAX = 19
TABLE_NAME = "alphafrog_agent_run_trace_detail"
EXPECTED_COLUMNS = [
    "id",
    "run_id",
    "call_seq",
    "trace_id",
    "content_type",
    "chunk_no",
    "chunk_total",
    "content",
    "content_truncated",
    "occurred_at",
    "expires_at",
    "created_at",
]
EXPECTED_CONTENT_TYPES = [
    "PROMPT",
    "REASONING",
    "MODEL_OUTPUT",
    "TOOL_PARAMS",
    "TOOL_OUTPUT",
    "RAW_HTTP",
]


class V17AgentRunTraceDetailMigrationTest(unittest.TestCase):

    def _upgrade_path(self) -> Path:
        return MIGRATIONS_DIR / "upgrades" / TRACE_VERSION_DIR / TRACE_SCRIPT

    def _rollback_path(self) -> Path:
        # 显式按 v1.7 回退目录读取，避免与其它版本的 _down.sql 混淆。
        return REPO_ROOT / "migrate" / "rollbacks" / "v1.7" / TRACE_ROLLBACK_SCRIPT

    def _upgrade_text(self) -> str:
        return self._upgrade_path().read_text(encoding="utf-8")

    def test_filename_matches_framework_pattern(self):
        parsed = Migration.from_file(self._upgrade_path())
        self.assertIsNotNone(parsed, "文件名必须符合框架的 序号_描述.sql 规则")
        self.assertEqual(TRACE_VERSION_DIR, parsed.module)
        self.assertEqual("010", parsed.version)
        self.assertTrue(parsed.description)

    def test_planner_includes_trace_script_for_current_versions(self):
        planner = MigrationPlanner(MANIFEST_PATH, MIGRATIONS_DIR)
        migrations, _ = planner.plan_current("v1.1")
        filenames = [migration.filename for migration in migrations]
        self.assertIn(
            TRACE_SCRIPT,
            filenames,
            "规划器必须把 010_agent_run_trace_detail.sql 排进计划",
        )
        script = next(migration for migration in migrations if migration.filename == TRACE_SCRIPT)
        self.assertEqual(TRACE_VERSION_DIR, script.module)
        self.assertTrue(script.checksum)

    def test_v17_upgrade_filenames_use_three_digit_numeric_prefix(self):
        version_dir = MIGRATIONS_DIR / "upgrades" / TRACE_VERSION_DIR
        self.assertTrue(version_dir.is_dir(), "v1.7 升级目录必须存在")
        files = [path for path in version_dir.iterdir()
                 if path.is_file() and not path.name.startswith(".")]
        self.assertIn(TRACE_SCRIPT, [path.name for path in files],
                      "平台 06 的升级脚本必须存在于 upgrades/v1.7/")
        for path in files:
            self.assertRegex(
                path.name,
                r"^\d{3}_.+\.(sql|py)$",
                f"v1.7 目录下的脚本文件名必须是三位数字前缀，例如 010_xxx.sql：{path.name}",
            )
            self.assertIsNotNone(
                Migration.from_file(path),
                f"v1.7 目录下的脚本文件名必须符合迁移框架规则：{path.name}",
            )

    def test_v17_upgrade_sequence_numbers_have_no_duplicates(self):
        # v1.7 按需求分段编号，允许有意识留空号，但同一版本目录里不能有重复序号。
        version_dir = MIGRATIONS_DIR / "upgrades" / TRACE_VERSION_DIR
        numbers = []
        for path in version_dir.iterdir():
            if not path.is_file() or path.name.startswith("."):
                continue
            match = re.match(r"^(\d{3})_", path.name)
            self.assertIsNotNone(
                match,
                f"v1.7 目录下脚本必须带三位数字序号前缀：{path.name}",
            )
            numbers.append((int(match.group(1)), path.name))
        seen = {}
        duplicates = []
        for number, name in numbers:
            if number in seen:
                duplicates.append((number, seen[number], name))
            else:
                seen[number] = name
        self.assertEqual(
            [],
            duplicates,
            "upgrades/v1.7/ 目录里不能出现重复序号",
        )

    def test_platform_06_script_sequence_is_within_allocated_range(self):
        upgrade_match = re.match(r"^(\d{3})_", TRACE_SCRIPT)
        self.assertIsNotNone(upgrade_match)
        upgrade_number = int(upgrade_match.group(1))
        self.assertEqual("010_", TRACE_SCRIPT[:4], "本项平台 06 当前脚本使用分配区间内的 010_")
        self.assertGreaterEqual(upgrade_number, PLATFORM06_SEQ_MIN)
        self.assertLessEqual(upgrade_number, PLATFORM06_SEQ_MAX)
        self.assertTrue(self._upgrade_path().is_file(), "升级脚本必须按 v1.7 路径存在")

        rollback_match = re.match(r"^(\d{3})_", TRACE_ROLLBACK_SCRIPT)
        self.assertIsNotNone(rollback_match)
        rollback_number = int(rollback_match.group(1))
        self.assertEqual(upgrade_number, rollback_number, "回退脚本序号必须与升级脚本一一对应")
        self.assertGreaterEqual(rollback_number, PLATFORM06_SEQ_MIN)
        self.assertLessEqual(rollback_number, PLATFORM06_SEQ_MAX)

    def test_upgrade_filenames_are_unique_across_all_version_directories(self):
        # Java 侧 MigrationStatements.read 按文件名在全部 upgrades 版本目录里查找，
        # v1.7 的完整文件名不能与历史或其他版本重复，否则会读到另一份脚本。
        # 历史目录里 v0.3-phase1 与 v0.6 有同名的 002_config_check.py（非 SQL 配置检查脚本），
        # 因此 SQL 迁移脚本在全部版本目录做唯一性检查，v1.7 的所有文件名额外做跨目录查重。
        upgrades_dir = MIGRATIONS_DIR / "upgrades"
        all_occurrences = {}
        sql_occurrences = {}
        v17_names = set()
        for version_dir in sorted(upgrades_dir.iterdir()):
            if not version_dir.is_dir():
                continue
            for path in sorted(version_dir.iterdir()):
                if not path.is_file() or path.name.startswith("."):
                    continue
                location = f"{version_dir.name}/{path.name}"
                all_occurrences.setdefault(path.name, []).append(location)
                if path.suffix == ".sql":
                    sql_occurrences.setdefault(path.name, []).append(location)
                if version_dir.name == TRACE_VERSION_DIR:
                    v17_names.add(path.name)
        duplicate_sql = {
            name: locations
            for name, locations in sql_occurrences.items()
            if len(locations) > 1
        }
        self.assertEqual(
            {},
            duplicate_sql,
            "upgrades 所有版本目录里不能出现同名 SQL 迁移脚本，Java 侧按文件名查找会撞车",
        )
        v17_collisions = {
            name: all_occurrences[name]
            for name in sorted(v17_names)
            if len(all_occurrences.get(name, [])) > 1
        }
        self.assertEqual(
            {},
            v17_collisions,
            "v1.7 的完整文件名不能与历史或其他版本目录重复（Java 侧按文件名在全部版本目录查找）",
        )
        self.assertEqual(
            1,
            len(all_occurrences.get(TRACE_SCRIPT, [])),
            "010_agent_run_trace_detail.sql 在全部版本目录里必须唯一存在",
        )

    def test_upgrade_script_does_not_control_transactions_itself(self):
        text = self._upgrade_text()
        for token in ("BEGIN;", "COMMIT;", "ROLLBACK;", "\\"):
            self.assertNotIn(
                token,
                text,
                f"迁移管理器按整份文件执行并且自己管事务，脚本里不允许出现 {token!r}",
            )
        self.assertIsNone(
            re.search(r"(?im)^\s*(BEGIN|COMMIT|ROLLBACK)\b", text),
            "脚本里不允许出现任何行首事务控制语句",
        )

    def test_manifest_does_not_contain_v17(self):
        manifest = json.loads(MANIFEST_PATH.read_text(encoding="utf-8"))
        tags = [version["tag"] for version in manifest["versions"]]
        self.assertNotIn(TRACE_VERSION_DIR, tags, "开发中版本不写入 version_manifest.json")
        upgrades = [
            upgrade
            for version in manifest["versions"]
            for upgrade in version.get("upgrades", [])
        ]
        self.assertFalse(
            any(upgrade.startswith(TRACE_VERSION_DIR + "/") for upgrade in upgrades),
            "version_manifest.json 不能提前登记 v1.7 目录",
        )

    def test_upgrade_script_is_idempotent(self):
        text = self._upgrade_text()
        self.assertIn(f"CREATE TABLE IF NOT EXISTS {TABLE_NAME}", text)
        self.assertIn(
            "CREATE INDEX IF NOT EXISTS idx_agent_run_trace_detail_run_seq",
            text,
        )
        self.assertIn(
            "CREATE INDEX IF NOT EXISTS idx_agent_run_trace_detail_expires",
            text,
        )
        create_statements = re.findall(r"CREATE\s+(?:TABLE|INDEX)\b[^;]*;", text, re.S)
        self.assertEqual(3, len(create_statements), "应有 1 条建表与 2 条建索引语句")
        for statement in create_statements:
            self.assertRegex(
                statement,
                r"^CREATE\s+(?:TABLE|INDEX)\s+IF\s+NOT\s+EXISTS\b",
                "所有建表与建索引语句都必须带 IF NOT EXISTS",
            )
        upper = text.upper()
        for forbidden in (r"\bDROP TABLE\b", r"\bDROP INDEX\b", r"\bALTER TABLE\b",
                          r"\bTRUNCATE\b", r"\bDELETE FROM\b"):
            self.assertIsNone(
                re.search(forbidden, upper),
                f"升级脚本只建新结构，不允许出现 {forbidden}",
            )

    def test_upgrade_script_defines_expected_table_columns_and_constraints(self):
        text = self._upgrade_text()
        self.assertIn(f"CREATE TABLE IF NOT EXISTS {TABLE_NAME}", text)
        expected_definitions = [
            "id BIGSERIAL PRIMARY KEY",
            "run_id VARCHAR(64) NOT NULL",
            "call_seq BIGINT NOT NULL",
            "trace_id VARCHAR(256) NOT NULL",
            "content_type VARCHAR(32) NOT NULL",
            "chunk_no INTEGER NOT NULL DEFAULT 0",
            "chunk_total INTEGER NOT NULL DEFAULT 1",
            "content TEXT NOT NULL",
            "content_truncated BOOLEAN NOT NULL DEFAULT FALSE",
            "occurred_at TIMESTAMPTZ NOT NULL",
            "expires_at TIMESTAMPTZ NOT NULL",
            "created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP",
        ]
        for definition in expected_definitions:
            self.assertIn(definition, text, f"表结构缺少字段定义：{definition}")

        self.assertIn(
            "CONSTRAINT uq_agent_run_trace_detail_chunk "
            "UNIQUE (run_id, trace_id, content_type, chunk_no)",
            text,
            "幂等唯一约束必须按 (run_id, trace_id, content_type, chunk_no)",
        )
        content_check = re.search(
            r"CHECK\s*\(\s*content_type\s+IN\s*\(([^)]*)\)\s*\)",
            text,
            re.S,
        )
        self.assertIsNotNone(content_check, "content_type 必须有英文短码 CHECK 约束")
        self.assertEqual(
            EXPECTED_CONTENT_TYPES,
            re.findall(r"'([A-Z0-9_]+)'", content_check.group(1)),
            "content_type 只允许六个固定英文短码",
        )
        self.assertIn("CHECK (chunk_no >= 0)", text)
        self.assertIn("CHECK (chunk_total >= 1)", text)
        self.assertIn("CHECK (chunk_no < chunk_total)", text)

        self.assertIn(
            "ON alphafrog_agent_run_trace_detail (run_id, call_seq, id)",
            text,
            "按运行顺序读取的普通索引必须存在",
        )
        self.assertIn(
            "ON alphafrog_agent_run_trace_detail (expires_at, id)",
            text,
            "清理任务按到期时间定位的普通索引必须存在",
        )
        self.assertNotRegex(
            text,
            r"CREATE\s+UNIQUE\s+INDEX\s+IF\s+NOT\s+EXISTS\s+idx_agent_run_trace_detail_",
            "运行查询索引和到期索引都必须是普通索引",
        )

    def test_upgrade_script_has_no_foreign_key_or_cascade(self):
        upper = self._upgrade_text().upper()
        self.assertNotIn("REFERENCES", upper, "长期明细表不设外键，运行删除后明细保留到到期")
        self.assertNotIn("FOREIGN KEY", upper)
        self.assertNotIn("ON DELETE CASCADE", upper)

    def test_upgrade_script_comments_every_table_and_column_in_chinese(self):
        text = self._upgrade_text()
        self.assertIn(f"COMMENT ON TABLE {TABLE_NAME} IS", text)
        for column in EXPECTED_COLUMNS:
            self.assertIn(
                f"COMMENT ON COLUMN {TABLE_NAME}.{column} IS",
                text,
                f"列 {column} 缺少中文 COMMENT ON 注释",
            )

    def test_scripts_do_not_hardcode_account_or_owner(self):
        for path in (self._upgrade_path(), self._rollback_path()):
            text = path.read_text(encoding="utf-8")
            upper = text.upper()
            self.assertNotIn("OWNER TO", upper, f"{path.name} 不能写死属主")
            self.assertNotIn("GRANT ", upper, f"{path.name} 不能写死授权账号")
            self.assertNotIn("SET ROLE", upper, f"{path.name} 不能切换账号")
            for account in ("alphafrogbeta", "af_observe_ro", "afobserve_ro"):
                self.assertNotIn(account, text, f"{path.name} 不能写死环境账号 {account}")

    def test_rollback_script_follows_existing_format(self):
        path = self._rollback_path()
        self.assertTrue(path.is_file(), "回退脚本必须与升级脚本同目录序号成对存在")
        text = path.read_text(encoding="utf-8")
        self.assertIn(
            f"psql -v ON_ERROR_STOP=1 -f {TRACE_ROLLBACK_SCRIPT}",
            text,
            "回退脚本头注释必须写明 psql 执行用法",
        )
        begin = text.find("BEGIN;")
        drop = text.find(f"DROP TABLE IF EXISTS {TABLE_NAME};")
        commit = text.find("COMMIT;")
        self.assertGreaterEqual(begin, 0, "回退脚本必须自带 BEGIN;")
        self.assertGreater(drop, begin, "回退脚本必须在事务内删除新表")
        self.assertGreater(commit, drop, "回退脚本必须在删除后 COMMIT;")
        self.assertNotIn("DROP TABLE", text[:begin].upper(), "删除语句必须在事务内")
        self.assertEqual(text.count("BEGIN;"), 1)
        self.assertEqual(text.count("COMMIT;"), 1)
        # 回退脚本只允许删除本次新建的明细表：统计 DROP 关键字出现次数必须为 1，防止将来误加其它删除语句。
        drop_tokens = re.findall(r"(?i)\bDROP\b", text)
        self.assertEqual(1, len(drop_tokens), "回退脚本中只允许出现一处 DROP 语句")
        drop_table_statements = re.findall(
            rf"(?i)\bDROP\s+TABLE\s+IF\s+EXISTS\s+{TABLE_NAME}\s*;",
            text,
        )
        self.assertEqual(
            1,
            len(drop_table_statements),
            f"唯一的 DROP 语句必须删除 {TABLE_NAME}",
        )


if __name__ == "__main__":
    unittest.main()
