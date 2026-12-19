"""v1.7 平台 02 迁移脚本：分段编号、不照搬从 1 连续无跳号。"""

from __future__ import annotations

import re
import unittest
from pathlib import Path

REPO_ROOT = Path(__file__).resolve().parents[2]
MIGRATIONS_DIR = REPO_ROOT / "migrate" / "migrations"
UPGRADES_V17 = MIGRATIONS_DIR / "upgrades" / "v1.7"
ROLLBACKS_V17 = REPO_ROOT / "migrate" / "rollbacks" / "v1.7"
FILENAME = re.compile(r"^(\d{3})_([a-z0-9_]+)\.sql$")
FORBIDDEN = ("BEGIN;", "COMMIT;", "ROLLBACK;", "\\")


class V17Platform02MigrationScriptTest(unittest.TestCase):
    def test_upgrade_filenames_use_three_digit_prefix_in_020_029(self):
        files = sorted(UPGRADES_V17.glob("*.sql"))
        self.assertTrue(files, "v1.7 升级目录必须有脚本")
        numbers = []
        for path in files:
            matched = FILENAME.match(path.name)
            self.assertIsNotNone(matched, f"文件名必须是三位序号加描述：{path.name}")
            number = int(matched.group(1))
            numbers.append(number)
            self.assertGreaterEqual(number, 20)
            self.assertLessEqual(number, 29)
        self.assertEqual(len(numbers), len(set(numbers)), "upgrades/v1.7/ 内序号不能重复")

    def test_upgrade_filenames_unique_across_history(self):
        names = [path.name for path in UPGRADES_V17.glob("*.sql")]
        seen = {}
        for path in (MIGRATIONS_DIR / "upgrades").rglob("*.sql"):
            if path.parent.name == "v1.7":
                continue
            if path.name in names:
                seen.setdefault(path.name, []).append(str(path.relative_to(MIGRATIONS_DIR)))
        self.assertEqual(seen, {}, f"完整文件名不能与历史版本重复：{seen}")

    def test_upgrade_scripts_do_not_control_transactions(self):
        for path in sorted(UPGRADES_V17.glob("*.sql")):
            text = path.read_text(encoding="utf-8")
            for token in FORBIDDEN:
                self.assertNotIn(token, text, f"{path.name} 含有 {token!r}")

    def test_rollback_scripts_match_upgrade_numbers_under_v17(self):
        upgrades = {path.name for path in UPGRADES_V17.glob("*.sql")}
        rollbacks = {path.name for path in ROLLBACKS_V17.glob("*.sql")}
        self.assertEqual(upgrades, rollbacks)
        for path in ROLLBACKS_V17.glob("*.sql"):
            self.assertEqual(path.parent.name, "v1.7")

    def test_does_not_require_contiguous_from_one(self):
        numbers = sorted(
            int(FILENAME.match(path.name).group(1))
            for path in UPGRADES_V17.glob("*.sql")
        )
        self.assertNotEqual(
            numbers,
            list(range(1, len(numbers) + 1)),
            "v1.7 分段编号本来就不是从 1 连续，本用例禁止照搬旧断言",
        )


if __name__ == "__main__":
    unittest.main()
