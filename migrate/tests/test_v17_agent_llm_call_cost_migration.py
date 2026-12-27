"""v1.7 模型调用成本表与单价表迁移脚本的静态检查。

本机不连数据库。校验 070–072 号段、升级脚本不写事务控制语句、回退脚本带 BEGIN/COMMIT、
索引与约束名、version_manifest.json 不提前登记 v1.7。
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
COST_SCRIPTS = (
    "070_agent_run_llm_call_cost.sql",
    "071_agent_model_price.sql",
    "072_agent_llm_call_cost_archive.sql",
)
COST_SEQ_MIN = 70
COST_SEQ_MAX = 79


class V17AgentLlmCallCostMigrationTest(unittest.TestCase):

    def _upgrade_path(self, filename: str) -> Path:
        return MIGRATIONS_DIR / "upgrades" / VERSION_DIR / filename

    def _rollback_path(self, filename: str) -> Path:
        return REPO_ROOT / "migrate" / "rollbacks" / "v1.7" / filename.replace(".sql", "_down.sql")

    def _upgrade_text(self, filename: str) -> str:
        return self._upgrade_path(filename).read_text(encoding="utf-8")

    def _rollback_text(self, filename: str) -> str:
        return self._rollback_path(filename).read_text(encoding="utf-8")

    def test_filenames_match_framework_and_allocated_range(self):
        for filename in COST_SCRIPTS:
            parsed = Migration.from_file(self._upgrade_path(filename))
            self.assertIsNotNone(parsed, f"{filename} 必须符合 序号_描述.sql 规则")
            self.assertEqual(VERSION_DIR, parsed.module)
            number = int(parsed.version)
            self.assertGreaterEqual(number, COST_SEQ_MIN)
            self.assertLessEqual(number, COST_SEQ_MAX)
            self.assertTrue(self._rollback_path(filename).is_file(), f"{filename} 必须有对应回退脚本")

    def test_planner_includes_cost_scripts_for_current_versions(self):
        planner = MigrationPlanner(MANIFEST_PATH, MIGRATIONS_DIR)
        migrations, _ = planner.plan_current("v1.1")
        filenames = [migration.filename for migration in migrations]
        for filename in COST_SCRIPTS:
            self.assertIn(filename, filenames, f"规划器必须把 {filename} 排进计划")

    def test_no_placeholder_scripts_in_075_to_079(self):
        version_dir = MIGRATIONS_DIR / "upgrades" / VERSION_DIR
        rollback_dir = REPO_ROOT / "migrate" / "rollbacks" / "v1.7"
        occupied = set()
        for path in list(version_dir.iterdir()) + list(rollback_dir.iterdir()):
            if not path.is_file() or path.name.startswith("."):
                continue
            match = re.match(r"^(\d{3})_", path.name)
            if match is None:
                continue
            number = int(match.group(1))
            if 75 <= number <= 79:
                occupied.add(path.name)
        self.assertEqual(set(), occupied, "075–079 未占用时不得提交占位脚本")

    def test_upgrade_scripts_do_not_control_transactions(self):
        for filename in COST_SCRIPTS:
            text = self._upgrade_text(filename)
            self.assertNotIn("BEGIN;", text, filename)
            self.assertNotIn("COMMIT;", text, filename)
            self.assertNotIn("ROLLBACK;", text, filename)
            self.assertNotIn("\\", text, filename)
            # 071 触发器函数体内会写 PL/pgSQL 的 BEGIN/END，那不是迁移执行器的事务控制。

    def test_rollback_scripts_wrap_in_transaction_and_drop_if_exists(self):
        for filename in COST_SCRIPTS:
            text = self._rollback_text(filename)
            self.assertIn("BEGIN;", text, filename)
            self.assertIn("COMMIT;", text, filename)
            self.assertIn("DROP TABLE IF EXISTS", text, filename)
        price_down = self._rollback_text("071_agent_model_price.sql")
        self.assertIn("DROP TRIGGER IF EXISTS trg_agent_model_price_no_update_delete", price_down)
        self.assertIn("DROP FUNCTION IF EXISTS alphafrog_agent_model_price_guard()", price_down)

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

    def test_cost_table_constraints_and_indexes(self):
        text = self._upgrade_text("070_agent_run_llm_call_cost.sql")
        self.assertIn("CREATE TABLE IF NOT EXISTS alphafrog_agent_run_llm_call_cost", text)
        self.assertIn("CONSTRAINT uq_agent_llm_call_cost_run_trace UNIQUE (run_id, trace_id)", text)
        self.assertIn("CREATE UNIQUE INDEX IF NOT EXISTS uq_agent_llm_call_cost_run_request", text)
        self.assertIn("CREATE INDEX IF NOT EXISTS idx_agent_llm_call_cost_called_cleanup", text)
        self.assertIn("CHECK (billing_status IN ('OK','UNPRICED','TOKENS_MISSING','PROVIDER_ERROR','TIMEOUT'))", text)
        self.assertIn("COMMENT ON TABLE alphafrog_agent_run_llm_call_cost", text)

    def test_price_table_is_insert_only(self):
        text = self._upgrade_text("071_agent_model_price.sql")
        self.assertIn("CREATE TABLE IF NOT EXISTS alphafrog_agent_model_price", text)
        self.assertIn("CONSTRAINT uq_agent_model_price_model_version UNIQUE (model_name, price_version)", text)
        self.assertIn("CONSTRAINT uq_agent_model_price_model_effective UNIQUE (model_name, effective_from)", text)
        self.assertIn("CREATE TRIGGER trg_agent_model_price_no_update_delete", text)
        self.assertNotIn("INSERT INTO alphafrog_agent_model_price", text)

    def test_archive_table_keeps_record_id(self):
        text = self._upgrade_text("072_agent_llm_call_cost_archive.sql")
        self.assertIn("CREATE TABLE IF NOT EXISTS alphafrog_agent_run_llm_call_cost_archive", text)
        self.assertIn("archived_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP", text)
        self.assertIn("record_id VARCHAR(64) NOT NULL UNIQUE", text)


if __name__ == "__main__":
    unittest.main()
