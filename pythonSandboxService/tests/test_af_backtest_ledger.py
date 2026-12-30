"""规则分仓回测记账辅助库：期初读取、手数违规回执、汇总含 totalCommission。"""

from __future__ import annotations

import csv
import json
import os
import tempfile
import unittest
from pathlib import Path

from app.af_backtest_ledger import BacktestLedger, LOT_REJECT_MESSAGE


class BacktestLedgerExportTest(unittest.TestCase):
    def test_export_includes_total_commission_on_summary_top_level(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            initial = {
                "schemaVersion": "1",
                "portfolioId": 1,
                "startDate": "2020-01-01",
                "endDate": "2020-01-02",
                "priceMode": "hl_avg",
                "commissionRate": 0.00025,
                "cash": "100000.00",
                "listedPositions": [],
                "otcPositions": [],
                "cashFlows": [],
            }
            dataset = root / "00_backtest_initial_state.json"
            dataset.write_text(json.dumps(initial), encoding="utf-8")
            csv_path = root / "paths_dataset.csv"
            with csv_path.open("w", newline="", encoding="utf-8") as handle:
                writer = csv.writer(handle)
                writer.writerow(["dataset", "1", str(dataset)])
            artifacts = root / "artifacts"
            artifacts.mkdir()
            os.environ["AF_TASK_ARTIFACT_DIR"] = str(artifacts)
            ledger = BacktestLedger(str(csv_path))
            ledger.set_price_mode("close")
            ledger.export()
            summary = json.loads((artifacts / "规则分仓回测汇总.json").read_text(encoding="utf-8"))
            self.assertIn("totalCommission", summary)
            self.assertEqual(summary["totalCommission"], "0.00")
            self.assertEqual(summary["tradeCount"], 0)
            self.assertEqual(summary["endingCash"], "100000.00")
            self.assertTrue(summary["exportComplete"])
            self.assertEqual(64, len(summary["dataset1Sha256"]))

    def test_abort_lot_size_writes_receipt_and_exits_zero(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            initial = {
                "schemaVersion": "1",
                "portfolioId": 1,
                "startDate": "2020-01-01",
                "endDate": "2020-01-02",
                "priceMode": "hl_avg",
                "commissionRate": 0,
                "cash": "100000.00",
                "listedPositions": [],
                "otcPositions": [],
                "cashFlows": [],
            }
            dataset = root / "00_backtest_initial_state.json"
            dataset.write_text(json.dumps(initial), encoding="utf-8")
            csv_path = root / "paths_dataset.csv"
            with csv_path.open("w", newline="", encoding="utf-8") as handle:
                writer = csv.writer(handle)
                writer.writerow(["dataset", "1", str(dataset)])
            artifacts = root / "artifacts"
            artifacts.mkdir()
            os.environ["AF_TASK_ARTIFACT_DIR"] = str(artifacts)
            ledger = BacktestLedger(str(csv_path))
            with self.assertRaises(SystemExit) as caught:
                ledger.buy("600000.SH", 50)
            self.assertEqual(caught.exception.code, 0)
            receipt = json.loads((artifacts / "规则分仓回测违规回执.json").read_text(encoding="utf-8"))
            self.assertEqual(receipt["status"], "REJECTED_LOT_SIZE_RULE")
            self.assertEqual(receipt["message"], LOT_REJECT_MESSAGE)
            self.assertIsInstance(receipt["detail"], str)
            self.assertIn("50", receipt["detail"])


if __name__ == "__main__":
    unittest.main()
