"""规则分仓回测记账辅助库：真实 parquet 分片、成交时点、手数、T+1 与时间加权收益率。"""

from __future__ import annotations

import csv
import json
import os
import subprocess
import sys
import tempfile
import unittest
from contextlib import contextmanager
from decimal import Decimal
from pathlib import Path

from app.af_backtest_ledger import (
    LEDGER_DIGEST_CONSTANT,
    LOT_REJECT_MESSAGE,
    BacktestLedger,
    _gzip_combined_size,
    _json_dump,
    _money,
    _parquet_kind,
    _rate,
    _sha256_hex,
)

SERVICE_ROOT = Path(__file__).resolve().parents[1]


def _copy_parquet(path: Path, select_sql: str) -> Path:
    import duckdb

    path.parent.mkdir(parents=True, exist_ok=True)
    with duckdb.connect() as con:
        con.execute("COPY (%s) TO ? (FORMAT PARQUET)" % select_sql, [str(path)])
    return path


def _write_paths_csv(root: Path, files: list[tuple[Path, str]]) -> Path:
    csv_path = root / "paths_dataset.csv"
    with csv_path.open("w", newline="", encoding="utf-8") as handle:
        writer = csv.DictWriter(
            handle,
            fieldnames=["agent_run_dataset_id", "dataset_file_path", "from_ts_code"],
        )
        writer.writeheader()
        for index, (path, shard) in enumerate(files, start=1):
            writer.writerow(
                {
                    "agent_run_dataset_id": str(index),
                    "dataset_file_path": str(path),
                    "from_ts_code": shard,
                }
            )
    return csv_path


def _calendar_sql() -> str:
    return """
    SELECT 'SSE'::VARCHAR AS exchange, '20191231'::VARCHAR AS cal_date, TRUE AS is_open,
           '20191230'::VARCHAR AS pre_trade_date
    UNION ALL SELECT 'SZSE', '20191231', TRUE, '20191230'
    UNION ALL SELECT 'SSE', '20200102', TRUE, '20191231'
    UNION ALL SELECT 'SZSE', '20200102', TRUE, '20191231'
    UNION ALL SELECT 'SSE', '20200103', TRUE, '20200102'
    UNION ALL SELECT 'SZSE', '20200103', TRUE, '20200102'
    UNION ALL SELECT 'SSE', '20200104', FALSE, '20200103'
    UNION ALL SELECT 'SZSE', '20200104', FALSE, '20200103'
    UNION ALL SELECT 'SSE', '20200105', FALSE, '20200103'
    UNION ALL SELECT 'SSE', '20200106', TRUE, '20200103'
    UNION ALL SELECT 'SZSE', '20200106', TRUE, '20200103'
    UNION ALL SELECT 'SSE', '20200107', TRUE, '20200106'
    UNION ALL SELECT 'SZSE', '20200107', TRUE, '20200106'
    """


def _stock_daily_sql() -> str:
    # 20191231 供期初「严格早于 startDate」估值；20200102 的 OHLC 拉开，方便核对七种成交时点。
    return """
    SELECT '600000.SH'::VARCHAR AS ts_code, 'stock'::VARCHAR AS symbol_type,
           '20191231'::VARCHAR AS trade_date, 10.0 AS open, 10.0 AS high, 10.0 AS low, 10.0 AS close,
           10.0 AS pre_close, 0.0 AS change, 0.0 AS pct_chg, 100.0 AS vol, 100.0 AS amount,
           1.0 AS adj_factor, TRUE AS has_ohlc
    UNION ALL SELECT '600000.SH', 'stock', '20200102', 10.0, 14.0, 6.0, 12.0, 10.0, 2.0, 20.0, 100.0, 500.0, 1.0, TRUE
    UNION ALL SELECT '600000.SH', 'stock', '20200103', 11.0, 11.0, 11.0, 12.0, 12.0, 0.0, 0.0, 100.0, 110.0, 1.0, TRUE
    UNION ALL SELECT '600000.SH', 'stock', '20200106', 12.0, 12.0, 8.0, 10.0, 12.0, -2.0, -16.67, 100.0, 100.0, 1.0, TRUE
    UNION ALL SELECT '300001.SZ', 'stock', '20191231', 9.0, 9.0, 9.0, 9.0, 9.0, 0.0, 0.0, 100.0, 90.0, 1.0, TRUE
    UNION ALL SELECT '300001.SZ', 'stock', '20200102', 9.0, 9.0, 9.0, 9.0, 9.0, 0.0, 0.0, 100.0, 90.0, 1.0, TRUE
    UNION ALL SELECT '300001.SZ', 'stock', '20200103', 9.5, 9.5, 9.5, 9.5, 9.0, 0.5, 5.5, 100.0, 95.0, 1.0, TRUE
    UNION ALL SELECT '300001.SZ', 'stock', '20200106', 9.6, 9.6, 9.6, 9.6, 9.5, 0.1, 1.0, 100.0, 96.0, 1.0, TRUE
    UNION ALL SELECT '688001.SH', 'stock', '20191231', 20.0, 20.0, 20.0, 20.0, 20.0, 0.0, 0.0, 100.0, 200.0, 1.0, TRUE
    UNION ALL SELECT '688001.SH', 'stock', '20200102', 20.0, 20.0, 20.0, 20.0, 20.0, 0.0, 0.0, 100.0, 200.0, 1.0, TRUE
    """


def _etf_daily_sql() -> str:
    return """
    SELECT '510300.SH'::VARCHAR AS ts_code, 'etf'::VARCHAR AS symbol_type,
           '20191231'::VARCHAR AS trade_date, 3.0 AS open, 3.0 AS high, 3.0 AS low, 3.0 AS close,
           3.0 AS pre_close, 0.0 AS change, 0.0 AS pct_chg, 100.0 AS vol, 30.0 AS amount,
           1.2 AS adj_factor, TRUE AS has_ohlc
    UNION ALL SELECT '510300.SH', 'etf', '20200102', 3.1, 3.2, 3.0, 3.1, 3.0, 0.1, 3.3, 100.0, 31.0, 1.2, TRUE
    """


def _etf_adj_sql() -> str:
    return """
    SELECT '510300.SH'::VARCHAR AS ts_code, 'etf'::VARCHAR AS symbol_type,
           '20200102'::VARCHAR AS trade_date, 9.9 AS adj_factor
    """


def _fund_nav_sql() -> str:
    return """
    SELECT '000001.OF'::VARCHAR AS ts_code, '20191231'::VARCHAR AS nav_date,
           1.50 AS unit_nav, 1.50 AS accum_nav, 1.50 AS adj_nav
    UNION ALL SELECT '000001.OF', '20200102', 1.51, 1.51, 1.51
    UNION ALL SELECT '000001.OF', '20200103', 1.52, 1.52, 1.52
    UNION ALL SELECT '000001.OF', '20200106', 1.53, 1.53, 1.53
    """


def _dividend_sql() -> str:
    return """
    SELECT '600000.SH'::VARCHAR AS ts_code, '20191231'::VARCHAR AS end_date,
           '20200101'::VARCHAR AS ann_date, '实施'::VARCHAR AS div_proc,
           0.2 AS stk_div, 0.10 AS cash_div, 0.15 AS cash_div_tax,
           '20200103'::VARCHAR AS record_date, '20200103'::VARCHAR AS ex_date
    """


def _pending_dividend_sql() -> str:
    return """
    SELECT '600000.SH'::VARCHAR AS ts_code, '20191231'::VARCHAR AS end_date,
           '20200101'::VARCHAR AS ann_date, '实施'::VARCHAR AS div_proc,
           9.0 AS stk_div, 9.0 AS cash_div, 9.0 AS cash_div_tax,
           '20200103'::VARCHAR AS record_date, '20200103'::VARCHAR AS ex_date
    """


def _stk_limit_sql() -> str:
    return """
    SELECT '600000.SH'::VARCHAR AS ts_code, '20200102'::VARCHAR AS trade_date,
           10.0 AS pre_close, 10.5 AS up_limit, 9.5 AS down_limit,
           'stock'::VARCHAR AS asset_type, 'SSE'::VARCHAR AS exchange
    """


def _halt_stock_sql() -> str:
    return """
    SELECT '600000.SH'::VARCHAR AS ts_code, 'stock'::VARCHAR AS symbol_type,
           '20191231'::VARCHAR AS trade_date, 10.0 AS open, 10.0 AS high, 10.0 AS low, 10.0 AS close,
           10.0 AS pre_close, 0.0 AS change, 0.0 AS pct_chg, 100.0 AS vol, 100.0 AS amount,
           1.0 AS adj_factor, TRUE AS has_ohlc
    UNION ALL SELECT '600000.SH', 'stock', '20200102', 10.0, 14.0, 6.0, 12.0, 10.0, 2.0, 20.0, 100.0, 500.0, 1.0, TRUE
    UNION ALL SELECT '600000.SH', 'stock', '20200103', 11.0, 11.0, 11.0, 11.0, 12.0, 0.0, 0.0, 0.0, 0.0, 1.0, FALSE
    UNION ALL SELECT '600000.SH', 'stock', '20200106', 12.0, 12.0, 8.0, 10.0, 12.0, -2.0, -16.67, 100.0, 100.0, 1.0, TRUE
    """


def build_world(
    root: Path,
    initial: dict | None = None,
    *,
    halt: bool = False,
    with_limit: bool = False,
    with_dividend: bool = False,
) -> tuple[Path, Path, Path]:
    body = {
        "schemaVersion": "1",
        "portfolioId": 1,
        "startDate": "2020-01-02",
        "endDate": "2020-01-06",
        "priceMode": "close",
        "commissionRate": 0,
        "cash": "100000.00",
        "listedPositions": [],
        "otcPositions": [],
        "cashFlows": [],
    }
    if initial:
        body.update(initial)
    dataset = root / "00_backtest_initial_state.json"
    dataset.write_text(json.dumps(body), encoding="utf-8")
    calendar = _copy_parquet(root / "trade_calendar_2020_SSE_Q1_202001.parquet", _calendar_sql())
    stock = _copy_parquet(
        root / "stock_daily_2020_SSE_Q1_202001.parquet",
        _halt_stock_sql() if halt else _stock_daily_sql(),
    )
    etf_daily = _copy_parquet(root / "etf_daily_2020_SSE_Q1_202001.parquet", _etf_daily_sql())
    etf_adj = _copy_parquet(root / "etf_adj_2020_SSE_Q1_202001.parquet", _etf_adj_sql())
    fund_nav = _copy_parquet(root / "fund_nav_2020_SSE_Q1_202001.parquet", _fund_nav_sql())
    files = [
        (dataset, "UNCERTAIN"),
        (calendar, "UNCERTAIN"),
        (stock, "UNCERTAIN"),
        (etf_daily, "UNCERTAIN"),
        (etf_adj, "UNCERTAIN"),
        (fund_nav, "UNCERTAIN"),
    ]
    if with_dividend:
        dividend = _copy_parquet(root / "stock_dividend_2020_SSE_Q1_202001.parquet", _dividend_sql())
        pending = _copy_parquet(
            root / "stock_dividend_pending_2020_SSE_Q1_202001.parquet",
            _pending_dividend_sql(),
        )
        files.extend([(dividend, "UNCERTAIN"), (pending, "UNCERTAIN")])
    if with_limit:
        limit = _copy_parquet(root / "stk_limit_2020_SSE_Q1_202001.parquet", _stk_limit_sql())
        files.append((limit, "UNCERTAIN"))
    csv_path = _write_paths_csv(root, files)
    artifacts = root / "artifacts"
    return csv_path, artifacts, dataset


@contextmanager
def open_ledger(csv_path: Path, artifacts: Path):
    artifacts.mkdir(parents=True, exist_ok=True)
    os.environ["AF_TASK_ARTIFACT_DIR"] = str(artifacts)
    ledger = BacktestLedger(str(csv_path))
    try:
        yield ledger
    finally:
        ledger._exported = True
        ledger._aborted = True


class BacktestLedgerParquetTest(unittest.TestCase):
    def test_dict_reader_uses_dataset_file_path_not_last_column(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            csv_path, artifacts, dataset = build_world(root)
            with csv_path.open(newline="", encoding="utf-8") as handle:
                rows = list(csv.DictReader(handle))
            self.assertEqual(
                list(rows[0].keys()),
                ["agent_run_dataset_id", "dataset_file_path", "from_ts_code"],
            )
            self.assertEqual(rows[0]["agent_run_dataset_id"], "1")
            self.assertEqual(rows[0]["dataset_file_path"], str(dataset))
            self.assertEqual(rows[0]["from_ts_code"], "UNCERTAIN")
            self.assertNotEqual(rows[0]["from_ts_code"], rows[0]["dataset_file_path"])
            with open_ledger(csv_path, artifacts) as ledger:
                self.assertEqual(ledger._dataset1_path, dataset)
                self.assertEqual(
                    ledger.get_trading_days(),
                    ["2020-01-02", "2020-01-03", "2020-01-06"],
                )
                self.assertIn("2019-12-31", ledger._trading_days)
                self.assertNotIn("2019-12-31", ledger.get_trading_days())
                self.assertNotIn("2020-01-07", ledger.get_trading_days())
                for day in ledger.get_trading_days():
                    ledger.advance_to(day)

    def test_seven_price_modes_including_vwap_amount_times_ten_over_vol(self):
        expected = {
            "hl_avg": Decimal("10"),
            "open": Decimal("10"),
            "close": Decimal("12"),
            "high": Decimal("14"),
            "low": Decimal("6"),
            "vwap": Decimal("50"),
            "next_open": Decimal("11"),
        }
        for mode, price in expected.items():
            with self.subTest(mode=mode), tempfile.TemporaryDirectory() as tmp:
                csv_path, artifacts, _ = build_world(Path(tmp), {"cash": "100000.00"})
                with open_ledger(csv_path, artifacts) as ledger:
                    ledger.set_price_mode(mode)
                    result = ledger.buy("600000.SH", 100, date="2020-01-02")
                    self.assertTrue(result.executed, result.skip_reason)
                    self.assertEqual(result.price, price)

    def test_lot_abort_50_shares_writes_receipt_and_exits_zero(self):
        with tempfile.TemporaryDirectory() as tmp:
            csv_path, artifacts, _ = build_world(Path(tmp))
            with open_ledger(csv_path, artifacts) as ledger:
                with self.assertRaises(SystemExit) as caught:
                    ledger.buy("600000.SH", 50, date="2020-01-02")
                self.assertEqual(caught.exception.code, 0)
            receipt = json.loads((artifacts / "规则分仓回测违规回执.json").read_text(encoding="utf-8"))
            self.assertEqual(receipt["status"], "REJECTED_LOT_SIZE_RULE")
            self.assertEqual(receipt["message"], LOT_REJECT_MESSAGE)
            self.assertIn("50", receipt["detail"])
            self.assertEqual(receipt["violationCount"], 1)

    def test_abort_accepts_one_or_two_args_and_message_is_constant(self):
        with tempfile.TemporaryDirectory() as tmp:
            csv_path, artifacts, _ = build_world(Path(tmp))
            with open_ledger(csv_path, artifacts) as ledger:
                with self.assertRaises(SystemExit):
                    ledger.abort_lot_size_violation("只有详情")
            receipt = json.loads((artifacts / "规则分仓回测违规回执.json").read_text(encoding="utf-8"))
            self.assertEqual(receipt["message"], LOT_REJECT_MESSAGE)
            self.assertEqual(receipt["detail"], "只有详情")
        with tempfile.TemporaryDirectory() as tmp:
            csv_path, artifacts, _ = build_world(Path(tmp))
            with open_ledger(csv_path, artifacts) as ledger:
                with self.assertRaises(SystemExit):
                    ledger.abort_lot_size_violation("会被丢掉的说明", "真正的详情")
            receipt = json.loads((artifacts / "规则分仓回测违规回执.json").read_text(encoding="utf-8"))
            self.assertEqual(receipt["message"], LOT_REJECT_MESSAGE)
            self.assertEqual(receipt["detail"], "真正的详情")

    def test_t_plus_one_cannot_sell_same_day(self):
        with tempfile.TemporaryDirectory() as tmp:
            csv_path, artifacts, _ = build_world(Path(tmp))
            with open_ledger(csv_path, artifacts) as ledger:
                bought = ledger.buy("600000.SH", 100, date="2020-01-02")
                self.assertTrue(bought.executed)
                self.assertEqual(ledger.get_available_qty("600000.SH"), 0)
                same_day = ledger.sell("600000.SH", 100, date="2020-01-02")
                self.assertFalse(same_day.executed)
                self.assertEqual(same_day.skip_reason, "INSUFFICIENT_QTY")
                later = ledger.sell("600000.SH", 100, date="2020-01-03")
                self.assertTrue(later.executed, later.skip_reason)

    def test_halt_and_limit_skip_reasons(self):
        with tempfile.TemporaryDirectory() as tmp:
            csv_path, artifacts, _ = build_world(Path(tmp), halt=True, with_limit=True)
            with open_ledger(csv_path, artifacts) as ledger:
                ledger.set_price_mode("close")
                limited = ledger.buy("600000.SH", 100, date="2020-01-02")
                self.assertFalse(limited.executed)
                self.assertEqual(limited.skip_reason, "LIMIT_UP")
                halted = ledger.buy("600000.SH", 100, date="2020-01-03")
                self.assertFalse(halted.executed)
                self.assertEqual(halted.skip_reason, "SUSPENDED")

    def test_dividend_uses_per_share_stk_div_and_cash_div_tax_without_dividing_by_ten(self):
        with tempfile.TemporaryDirectory() as tmp:
            csv_path, artifacts, _ = build_world(
                Path(tmp),
                {
                    "listedPositions": [{"tsCode": "600000.SH", "qty": 1000}],
                    "cash": "100000.00",
                },
                with_dividend=True,
            )
            with open_ledger(csv_path, artifacts) as ledger:
                ledger.export()
            payload = json.loads((artifacts / "规则分仓完整交易记录.json").read_text(encoding="utf-8"))
            self.assertEqual(payload["trades"], [])
            sides = {item["side"]: item for item in payload["corporateActions"]}
            self.assertEqual(sides["STK_DIV"]["qty"], 200)
            self.assertEqual(sides["CASH_DIV"]["qty"], 1000)
            self.assertEqual(sides["CASH_DIV"]["price"], "0.150000")
            self.assertEqual(sides["CASH_DIV"]["cash_ps"], "0.150000")
            self.assertEqual(len(sides["CASH_DIV"]["cash_ps"].split(".")[-1]), 6)
            summary = json.loads((artifacts / "规则分仓回测汇总.json").read_text(encoding="utf-8"))
            # 1000 * 0.15 = 150.00；若错误地再除以 10，现金只会多 15.00。
            self.assertEqual(summary["endingCash"], "100150.00")
            self.assertEqual(summary["tradeCount"], 0)
            self.assertEqual(sides["STK_DIV"]["qty"] + 1000, 1200)

    def test_bse_prefixes_and_otc_of_are_rejected_and_of_stays_otc(self):
        with tempfile.TemporaryDirectory() as tmp:
            csv_path, artifacts, _ = build_world(
                Path(tmp),
                {
                    "otcPositions": [{"tsCode": "000001.OF", "qty": "1000.00"}],
                    "listedPositions": [{"tsCode": "000001.OF", "qty": 8}],
                },
            )
            with open_ledger(csv_path, artifacts) as ledger:
                pos = ledger.get_position("000001.OF")
                self.assertEqual(pos["kind"], "otc")
                for code in ("430047.BJ", "830001.BJ", "870001.SZ", "920001.SH", "159001.OF"):
                    result = ledger.buy(code, 100, date="2020-01-02")
                    self.assertFalse(result.executed)
                    self.assertEqual(result.skip_reason, "UNSUPPORTED_EXCHANGE")
                self.assertNotIn("159001.OF", ledger._listed)
                self.assertNotIn("000001.OF", ledger._listed)
                ledger.export()
            summary = json.loads((artifacts / "规则分仓回测汇总.json").read_text(encoding="utf-8"))
            # 8 股从 listedPositions 挪进场外账户，加上场外 1000 份，期末净值 1.53。
            self.assertEqual(summary["otcMarketValue"], "1542.24")

    def test_cashflow_on_start_date_and_weekend_delay(self):
        with tempfile.TemporaryDirectory() as tmp:
            csv_path, artifacts, _ = build_world(
                Path(tmp),
                {
                    "cash": "100000.00",
                    "cashFlows": [
                        {"date": "2020-01-02", "amount": "500.00"},
                        {"date": "2020-01-04", "amount": "1000.00"},
                    ],
                },
            )
            with open_ledger(csv_path, artifacts) as ledger:
                self.assertEqual(ledger.get_cash(), Decimal("100500.00"))
                self.assertEqual(str(ledger._initial_asset), "100000.00")
                ledger.export()
            summary = json.loads((artifacts / "规则分仓回测汇总.json").read_text(encoding="utf-8"))
            self.assertEqual(summary["endingCash"], "101500.00")
            self.assertEqual(summary["initialAssetValue"], "100000.00")

    def test_nav_drawdown_uses_six_decimal_places_not_money(self):
        with tempfile.TemporaryDirectory() as tmp:
            csv_path, artifacts, _ = build_world(
                Path(tmp),
                {
                    "cash": "0.00",
                    "listedPositions": [{"tsCode": "600000.SH", "qty": 100}],
                    "commissionRate": 0,
                },
            )
            with open_ledger(csv_path, artifacts) as ledger:
                self.assertEqual(ledger._initial_asset, Decimal("1000.00"))
                ledger.export()
            summary = json.loads((artifacts / "规则分仓回测汇总.json").read_text(encoding="utf-8"))
            # 收盘 10 -> 12 -> 10：时间加权净值 1 -> 1.2 -> 1，最大回撤 1/6 = 0.166666...
            # 用金额两位小数格式化会变成 0.17。
            self.assertEqual(summary["maxDrawdown"], "0.166667")
            self.assertEqual(summary["returnRate"], "0.000000")
            self.assertEqual(len(summary["maxDrawdown"].split(".")[-1]), 6)
            self.assertEqual(len(summary["returnRate"].split(".")[-1]), 6)

    def test_negative_zero_formats_as_positive_zero(self):
        self.assertEqual(str(_money("-0.001")), "0.00")
        self.assertEqual(str(_rate("-0.0000004")), "0.000000")
        self.assertFalse(str(_money("-0.001")).startswith("-"))
        self.assertFalse(str(_rate("-0.0000004")).startswith("-"))

    def test_export_creates_artifact_dir_and_identity_holds(self):
        with tempfile.TemporaryDirectory() as tmp:
            csv_path, artifacts, _ = build_world(Path(tmp), {"cash": "100000.00"})
            os.environ["AF_TASK_ARTIFACT_DIR"] = str(artifacts)
            self.assertFalse(artifacts.exists())
            ledger = BacktestLedger(str(csv_path))
            try:
                ledger.export()
            finally:
                ledger._exported = True
            self.assertTrue(artifacts.is_dir())
            summary = json.loads((artifacts / "规则分仓回测汇总.json").read_text(encoding="utf-8"))
            cash = Decimal(summary["endingCash"])
            listed = Decimal(summary["listedMarketValue"])
            otc = Decimal(summary["otcMarketValue"])
            total = Decimal(summary["endingTotalValue"])
            self.assertEqual(cash + listed + otc, total)
            self.assertTrue(summary["exportComplete"])
            digest = {
                "commissionRate": summary["commissionRate"],
                "dataset1Sha256": summary["dataset1Sha256"],
                "endingCash": summary["endingCash"],
                "endingTotalValue": summary["endingTotalValue"],
                "listedMarketValue": summary["listedMarketValue"],
                "otcMarketValue": summary["otcMarketValue"],
                "totalCommission": summary["totalCommission"],
                "tradeCount": summary["tradeCount"],
            }
            expected = _sha256_hex(
                LEDGER_DIGEST_CONSTANT + summary["dataset1Sha256"] + _json_dump(digest)
            )
            self.assertEqual(summary["integritySha256"], expected)
            self.assertIsInstance(summary["tradeCount"], int)

    def test_cash_identity_holds_with_cashflow_trades_commission_and_dividend(self):
        with tempfile.TemporaryDirectory() as tmp:
            csv_path, artifacts, _ = build_world(
                Path(tmp),
                {
                    "cash": "100000.00",
                    "commissionRate": "0.001",
                    "listedPositions": [{"tsCode": "600000.SH", "qty": 1000}],
                    "cashFlows": [{"date": "2020-01-02", "amount": "500.00"}],
                },
                with_dividend=True,
            )
            with open_ledger(csv_path, artifacts) as ledger:
                bought = ledger.buy("600000.SH", 100, date="2020-01-02")
                self.assertTrue(bought.executed, bought.skip_reason)
                sold = ledger.sell("600000.SH", 100, date="2020-01-03")
                self.assertTrue(sold.executed, sold.skip_reason)
                ledger.export()
                net_cashflow = ledger._cash_in - ledger._cash_out
                residual = (
                    ledger._initial_cash
                    + net_cashflow
                    + ledger._cash_div_accum
                    - ledger._buy_notional
                    + ledger._sell_notional
                    - ledger._commission_accum
                    - ledger.get_cash()
                )
                self.assertLessEqual(residual.copy_abs(), Decimal("0.01"))
                self.assertGreater(ledger._cash_in, 0)
                self.assertGreater(ledger._cash_div_accum, 0)
                self.assertGreater(ledger._buy_notional, 0)
                self.assertGreater(ledger._sell_notional, 0)
                self.assertGreater(ledger._commission_accum, 0)
            summary = json.loads((artifacts / "规则分仓回测汇总.json").read_text(encoding="utf-8"))
            self.assertTrue(summary["exportComplete"])

    def test_cash_identity_failure_throws_and_exits_nonzero(self):
        with tempfile.TemporaryDirectory() as tmp:
            csv_path, artifacts, _ = build_world(Path(tmp), {"cash": "100000.00"})
            with open_ledger(csv_path, artifacts) as ledger:
                ledger._buy_notional = Decimal("99.00")
                with self.assertRaises(RuntimeError) as caught:
                    ledger.export()
                self.assertIn("期末现金恒等式失败", str(caught.exception))
            self.assertFalse((artifacts / "规则分仓回测汇总.json").exists())
        with tempfile.TemporaryDirectory() as tmp:
            csv_path, artifacts, _ = build_world(Path(tmp), {"cash": "100000.00"})
            script = (
                "from decimal import Decimal\n"
                "from app.af_backtest_ledger import BacktestLedger\n"
                "ledger = BacktestLedger(%r)\n"
                "ledger._buy_notional = Decimal('99.00')\n"
                "ledger.export()\n"
            ) % str(csv_path)
            env = os.environ.copy()
            env["PYTHONPATH"] = str(SERVICE_ROOT) + os.pathsep + env.get("PYTHONPATH", "")
            env["AF_TASK_ARTIFACT_DIR"] = str(artifacts)
            proc = subprocess.run(
                [sys.executable, "-c", script],
                cwd=str(SERVICE_ROOT),
                env=env,
                capture_output=True,
                text=True,
            )
            self.assertNotEqual(proc.returncode, 0)
            self.assertIn("期末现金恒等式失败", proc.stderr)

    def test_size_precheck_deletes_partial_files(self):
        with tempfile.TemporaryDirectory() as tmp:
            csv_path, artifacts, _ = build_world(Path(tmp))
            import app.af_backtest_ledger as mod

            original = mod.MAX_ARTIFACT_FILE_BYTES
            try:
                mod.MAX_ARTIFACT_FILE_BYTES = 20
                with open_ledger(csv_path, artifacts) as ledger:
                    with self.assertRaises(RuntimeError) as caught:
                        ledger.export()
                    self.assertIn("超出体积上限", str(caught.exception))
                    self.assertFalse((artifacts / "规则分仓回测汇总.json").exists())
                    self.assertFalse((artifacts / "规则分仓完整交易记录.json").exists())
            finally:
                mod.MAX_ARTIFACT_FILE_BYTES = original

    def test_load_market_bars_iso_dates_and_etf_daily_not_etf_adj(self):
        with tempfile.TemporaryDirectory() as tmp:
            csv_path, artifacts, _ = build_world(Path(tmp))
            with open_ledger(csv_path, artifacts) as ledger:
                stock_rows = ledger.load_market_bars(["600000.SH"], "2020-01-02", "2020-01-02")
                self.assertEqual(stock_rows[0]["trade_date"], "2020-01-02")
                self.assertNotEqual(stock_rows[0]["trade_date"], "20200102")
                etf_rows = ledger.load_market_bars(["510300.SH"], "2020-01-02", "2020-01-02")
                self.assertEqual(1, len(etf_rows))
                self.assertIn("open", etf_rows[0])
                self.assertAlmostEqual(float(etf_rows[0]["close"]), 3.1)
                self.assertNotEqual(etf_rows[0].get("adj_factor"), 9.9)

    def test_qty_must_be_positive_int_not_bool(self):
        with tempfile.TemporaryDirectory() as tmp:
            csv_path, artifacts, _ = build_world(Path(tmp))
            with open_ledger(csv_path, artifacts) as ledger:
                with self.assertRaises(ValueError):
                    ledger.buy("600000.SH", 0, date="2020-01-02")
                with self.assertRaises(ValueError):
                    ledger.buy("600000.SH", True, date="2020-01-02")
                with self.assertRaises(ValueError):
                    ledger.sell("600000.SH", -1, date="2020-01-02")

    def test_next_open_unavailable_on_last_day(self):
        with tempfile.TemporaryDirectory() as tmp:
            csv_path, artifacts, _ = build_world(Path(tmp))
            with open_ledger(csv_path, artifacts) as ledger:
                ledger.set_price_mode("next_open")
                result = ledger.buy("600000.SH", 100, date="2020-01-06")
                self.assertFalse(result.executed)
                self.assertEqual(result.skip_reason, "NEXT_OPEN_UNAVAILABLE")

    def test_star_buy_199_aborts_200_passes(self):
        with tempfile.TemporaryDirectory() as tmp:
            csv_path, artifacts, _ = build_world(Path(tmp), {"cash": "100000.00"})
            with open_ledger(csv_path, artifacts) as ledger:
                with self.assertRaises(SystemExit) as caught:
                    ledger.buy("688001.SH", 199, date="2020-01-02")
                self.assertEqual(caught.exception.code, 0)
        with tempfile.TemporaryDirectory() as tmp:
            csv_path, artifacts, _ = build_world(Path(tmp), {"cash": "100000.00"})
            with open_ledger(csv_path, artifacts) as ledger:
                result = ledger.buy("688001.SH", 200, date="2020-01-02")
                self.assertTrue(result.executed, result.skip_reason)

    def test_normal_exit_without_export_uses_code_two(self):
        with tempfile.TemporaryDirectory() as tmp:
            csv_path, _, _ = build_world(Path(tmp))
            script = "from app.af_backtest_ledger import BacktestLedger\nBacktestLedger(%r)\n" % str(csv_path)
            env = os.environ.copy()
            env["PYTHONPATH"] = str(SERVICE_ROOT) + os.pathsep + env.get("PYTHONPATH", "")
            env["AF_TASK_ARTIFACT_DIR"] = str(Path(tmp) / "artifacts")
            proc = subprocess.run(
                [sys.executable, "-c", script],
                cwd=str(SERVICE_ROOT),
                env=env,
                capture_output=True,
                text=True,
            )
            self.assertEqual(proc.returncode, 2)
            self.assertIn("没有写出回测汇总", proc.stderr)

    def test_uncaught_exception_does_not_force_exit_two(self):
        with tempfile.TemporaryDirectory() as tmp:
            csv_path, _, _ = build_world(Path(tmp))
            script = (
                "from app.af_backtest_ledger import BacktestLedger\n"
                "BacktestLedger(%r)\n"
                "raise RuntimeError('boom')\n"
            ) % str(csv_path)
            env = os.environ.copy()
            env["PYTHONPATH"] = str(SERVICE_ROOT) + os.pathsep + env.get("PYTHONPATH", "")
            env["AF_TASK_ARTIFACT_DIR"] = str(Path(tmp) / "artifacts")
            proc = subprocess.run(
                [sys.executable, "-c", script],
                cwd=str(SERVICE_ROOT),
                env=env,
                capture_output=True,
                text=True,
            )
            self.assertNotEqual(proc.returncode, 2)
            self.assertEqual(proc.returncode, 1)

    def test_window_days_clip_and_next_open_settles_on_fill_day(self):
        with tempfile.TemporaryDirectory() as tmp:
            csv_path, artifacts, _ = build_world(Path(tmp), {"endDate": "2020-01-03"})
            with open_ledger(csv_path, artifacts) as ledger:
                self.assertEqual(ledger.get_trading_days(), ["2020-01-02", "2020-01-03"])
                with self.assertRaises(ValueError) as before_start:
                    ledger.advance_to("2019-12-31")
                self.assertIn("开始日与结束日", str(before_start.exception))
                with self.assertRaises(ValueError) as after_end:
                    ledger.buy("600000.SH", 100, date="2020-01-06")
                self.assertIn("开始日与结束日", str(after_end.exception))
                ledger.set_price_mode("next_open")
                last = ledger.buy("600000.SH", 100, date="2020-01-03")
                self.assertFalse(last.executed)
                self.assertEqual(last.skip_reason, "NEXT_OPEN_UNAVAILABLE")
        with tempfile.TemporaryDirectory() as tmp:
            csv_path, artifacts, _ = build_world(Path(tmp))
            with open_ledger(csv_path, artifacts) as ledger:
                ledger.set_price_mode("next_open")
                bought = ledger.buy("600000.SH", 100, date="2020-01-02")
                self.assertTrue(bought.executed, bought.skip_reason)
                self.assertEqual(bought.price, Decimal("11"))
                self.assertEqual(ledger._current, "2020-01-03")
                self.assertEqual(ledger._trades[0]["date"], "2020-01-03")
                self.assertEqual(ledger.get_available_qty("600000.SH"), 0)
                same_fill_open = ledger.sell("600000.SH", 100, date="2020-01-02")
                self.assertFalse(same_fill_open.executed)
                self.assertEqual(same_fill_open.skip_reason, "INSUFFICIENT_QTY")
                later = ledger.sell("600000.SH", 100, date="2020-01-03")
                self.assertTrue(later.executed, later.skip_reason)
                self.assertEqual(ledger._trades[-1]["date"], "2020-01-06")

    def test_duckdb_connection_reused_and_kind_parquet_filename(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            csv_path, artifacts, _ = build_world(root)
            plain = root / "stock_daily.parquet"
            import shutil

            shutil.copy(root / "stock_daily_2020_SSE_Q1_202001.parquet", plain)
            with csv_path.open("a", newline="", encoding="utf-8") as handle:
                writer = csv.DictWriter(
                    handle,
                    fieldnames=["agent_run_dataset_id", "dataset_file_path", "from_ts_code"],
                )
                writer.writerow(
                    {
                        "agent_run_dataset_id": "99",
                        "dataset_file_path": str(plain),
                        "from_ts_code": "UNCERTAIN",
                    }
                )
            with open_ledger(csv_path, artifacts) as ledger:
                first = ledger._duck
                bars = ledger.load_market_bars(["600000.SH", "510300.SH"], "2019-12-31", "2020-01-02")
                self.assertIs(ledger._duck, first)
                ledger._ohlc_rows_for("600000.SH")
                ledger._nav_rows_for("000001.OF")
                self.assertIn("600000.SH", ledger._ohlc_by_code)
                self.assertIn("000001.OF", ledger._nav_by_code)
                self.assertIs(ledger._duck, first)
                self.assertTrue(any(row.get("ts_code") == "510300.SH" for row in bars))
                self.assertLessEqual(
                    [str(row.get("ts_code")) for row in bars],
                    sorted(str(row.get("ts_code")) for row in bars),
                )
                etf = [row for row in bars if row.get("ts_code") == "510300.SH"]
                self.assertTrue(etf)
                self.assertIsInstance(etf[-1]["adj_close"], float)
                self.assertIn("stock_daily.parquet", [path.name for path in ledger._parquet_by_kind["stock_daily"]])
                self.assertTrue(ledger._parquet_by_kind["etf_adj"])

    def test_halt_zero_close_skipped_and_vwap_falls_back_to_hl_avg(self):
        halt_zero_sql = """
        SELECT '600000.SH'::VARCHAR AS ts_code, 'stock'::VARCHAR AS symbol_type,
               '20191231'::VARCHAR AS trade_date, 10.0 AS open, 10.0 AS high, 10.0 AS low, 10.0 AS close,
               10.0 AS pre_close, 0.0 AS change, 0.0 AS pct_chg, 100.0 AS vol, 100.0 AS amount,
               1.0 AS adj_factor, TRUE AS has_ohlc
        UNION ALL SELECT '600000.SH', 'stock', '20200102', 10.0, 14.0, 6.0, 12.0, 10.0, 2.0, 20.0, 100.0, 500.0, 1.0, TRUE
        UNION ALL SELECT '600000.SH', 'stock', '20200103', 0.0, 0.0, 0.0, 0.0, 12.0, 0.0, 0.0, 0.0, 0.0, 1.0, TRUE
        UNION ALL SELECT '600000.SH', 'stock', '20200106', 12.0, 12.0, 8.0, 10.0, 12.0, -2.0, -16.67, 100.0, 100.0, 1.0, TRUE
        """
        vwap_sql = """
        SELECT '600000.SH'::VARCHAR AS ts_code, 'stock'::VARCHAR AS symbol_type,
               '20191231'::VARCHAR AS trade_date, 10.0 AS open, 10.0 AS high, 10.0 AS low, 10.0 AS close,
               10.0 AS pre_close, 0.0 AS change, 0.0 AS pct_chg, 100.0 AS vol, 100.0 AS amount,
               1.0 AS adj_factor, TRUE AS has_ohlc
        UNION ALL SELECT '600000.SH', 'stock', '20200102', 10.0, 14.0, 6.0, 12.0, 10.0, 2.0, 20.0, 0.0, 0.0, 1.0, TRUE
        """
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            csv_path, artifacts, _ = build_world(
                root,
                {"cash": "0.00", "listedPositions": [{"tsCode": "600000.SH", "qty": 100}]},
            )
            _copy_parquet(root / "stock_daily_2020_SSE_Q1_202001.parquet", halt_zero_sql)
            with open_ledger(csv_path, artifacts) as ledger:
                ledger.advance_to("2020-01-03")
                self.assertEqual(ledger._listed_unit_price("600000.SH", "2020-01-03", initial=False), Decimal("12"))
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            csv_path, artifacts, _ = build_world(root)
            _copy_parquet(root / "stock_daily_2020_SSE_Q1_202001.parquet", vwap_sql)
            with open_ledger(csv_path, artifacts) as ledger:
                ledger.set_price_mode("vwap")
                result = ledger.buy("600000.SH", 100, date="2020-01-02")
                self.assertTrue(result.executed, result.skip_reason)
                self.assertEqual(result.price, Decimal("10"))

    def test_cashflow_window_overdraft_and_nonpositive_denom(self):
        with tempfile.TemporaryDirectory() as tmp:
            csv_path, artifacts, _ = build_world(
                Path(tmp),
                {
                    "cash": "100000.00",
                    "cashFlows": [
                        {"date": "2019-12-31", "amount": "9999.00"},
                        {"date": "2020-01-02", "amount": "500.00"},
                        {"date": "2020-01-07", "amount": "888.00"},
                    ],
                },
            )
            with open_ledger(csv_path, artifacts) as ledger:
                self.assertEqual(ledger.get_cash(), Decimal("100500.00"))
                ledger.export()
            summary = json.loads((artifacts / "规则分仓回测汇总.json").read_text(encoding="utf-8"))
            self.assertEqual(summary["endingCash"], "100500.00")
        with tempfile.TemporaryDirectory() as tmp:
            csv_path, artifacts, _ = build_world(
                Path(tmp),
                {"cash": "100.00", "cashFlows": [{"date": "2020-01-02", "amount": "-200.00"}]},
            )
            with self.assertRaises(ValueError) as caught:
                with open_ledger(csv_path, artifacts) as ledger:
                    pass
            self.assertIn("现金不能为负", str(caught.exception))
        with tempfile.TemporaryDirectory() as tmp:
            csv_path, artifacts, _ = build_world(Path(tmp), {"cash": "100000.00"})
            with open_ledger(csv_path, artifacts) as ledger:
                before = ledger._twr_nav
                ledger._v_prev = Decimal("0")
                ledger._external_cf_today = Decimal("-1")
                ledger._close_recorded.discard(ledger._current)
                ledger._record_close(ledger._current)
                self.assertEqual(ledger._twr_nav, before)

    def test_gzip_size_is_sum_of_independent_file_compressions(self):
        import gzip as gzip_mod
        import io

        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            first = root / "a.json"
            second = root / "b.json"
            first.write_bytes(b"alpha-alpha-alpha")
            second.write_bytes(b"beta-beta-beta-beta")
            independent = len(gzip_mod.compress(first.read_bytes())) + len(
                gzip_mod.compress(second.read_bytes())
            )
            self.assertEqual(_gzip_combined_size([first, second]), independent)
            buf = io.BytesIO()
            with gzip_mod.GzipFile(fileobj=buf, mode="wb", mtime=0) as handle:
                handle.write(first.read_bytes())
                handle.write(second.read_bytes())
            self.assertNotEqual(len(buf.getvalue()), independent)

    def test_next_open_same_day_two_symbols_keeps_signal_day(self):
        with tempfile.TemporaryDirectory() as tmp:
            csv_path, artifacts, _ = build_world(Path(tmp), {"cash": "100000.00"})
            with open_ledger(csv_path, artifacts) as ledger:
                ledger.set_price_mode("next_open")
                first = ledger.buy("600000.SH", 100, date="2020-01-02")
                second = ledger.buy("300001.SZ", 100, date="2020-01-02")
                self.assertTrue(first.executed, first.skip_reason)
                self.assertTrue(second.executed, second.skip_reason)
                self.assertEqual(ledger._signal_day, "2020-01-02")
                self.assertEqual(ledger._current, "2020-01-03")
                self.assertEqual([item["date"] for item in ledger._trades], ["2020-01-03", "2020-01-03"])
                self.assertEqual(first.price, Decimal("11"))
                self.assertEqual(second.price, Decimal("9.5"))

    def test_next_open_omitted_date_stays_on_signal_day(self):
        with tempfile.TemporaryDirectory() as tmp:
            csv_path, artifacts, _ = build_world(Path(tmp), {"cash": "100000.00"})
            with open_ledger(csv_path, artifacts) as ledger:
                ledger.set_price_mode("next_open")
                first = ledger.buy("600000.SH", 100, date="2020-01-02")
                self.assertTrue(first.executed, first.skip_reason)
                second = ledger.buy("300001.SZ", 100)
                self.assertTrue(second.executed, second.skip_reason)
                self.assertEqual(second.price, Decimal("9.5"))
                self.assertEqual(ledger._trades[-1]["date"], "2020-01-03")
                self.assertEqual(ledger._current, "2020-01-03")

    def test_next_open_applies_fill_day_cash_before_checks_and_unlocks_t_plus_one(self):
        with tempfile.TemporaryDirectory() as tmp:
            csv_path, artifacts, _ = build_world(
                Path(tmp),
                {
                    "cash": "2000.00",
                    "cashFlows": [{"date": "2020-01-03", "amount": "-1000.00"}],
                },
            )
            with open_ledger(csv_path, artifacts) as ledger:
                ledger.set_price_mode("next_open")
                skipped = ledger.buy("600000.SH", 100, date="2020-01-02")
                self.assertFalse(skipped.executed)
                self.assertEqual(skipped.skip_reason, "INSUFFICIENT_CASH")
                self.assertEqual(ledger.get_cash(), Decimal("1000.00"))
        with tempfile.TemporaryDirectory() as tmp:
            csv_path, artifacts, _ = build_world(Path(tmp), {"cash": "100000.00"})
            with open_ledger(csv_path, artifacts) as ledger:
                ledger.set_price_mode("next_open")
                bought = ledger.buy("600000.SH", 100, date="2020-01-02")
                self.assertTrue(bought.executed, bought.skip_reason)
                sold = ledger.sell("600000.SH", 100, date="2020-01-03")
                self.assertTrue(sold.executed, sold.skip_reason)
                self.assertEqual(sold.price, Decimal("12"))
                self.assertEqual(ledger._trades[-1]["date"], "2020-01-06")

    def test_next_open_missing_or_halted_bar_is_suspended(self):
        null_open_sql = """
        SELECT '600000.SH'::VARCHAR AS ts_code, 'stock'::VARCHAR AS symbol_type,
               '20191231'::VARCHAR AS trade_date, 10.0 AS open, 10.0 AS high, 10.0 AS low, 10.0 AS close,
               10.0 AS pre_close, 0.0 AS change, 0.0 AS pct_chg, 100.0 AS vol, 100.0 AS amount,
               1.0 AS adj_factor, TRUE AS has_ohlc
        UNION ALL SELECT '600000.SH', 'stock', '20200102', 10.0, 14.0, 6.0, 12.0, 10.0, 2.0, 20.0, 100.0, 500.0, 1.0, TRUE
        UNION ALL SELECT '600000.SH', 'stock', '20200103', NULL, NULL, NULL, NULL, 12.0, 0.0, 0.0, 0.0, 0.0, 1.0, FALSE
        """
        with tempfile.TemporaryDirectory() as tmp:
            csv_path, artifacts, _ = build_world(Path(tmp), halt=True)
            with open_ledger(csv_path, artifacts) as ledger:
                ledger.set_price_mode("next_open")
                halted = ledger.buy("600000.SH", 100, date="2020-01-02")
                self.assertFalse(halted.executed)
                self.assertEqual(halted.skip_reason, "SUSPENDED")
                missing = ledger.buy("688001.SH", 200, date="2020-01-02")
                self.assertFalse(missing.executed)
                self.assertEqual(missing.skip_reason, "SUSPENDED")
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            csv_path, artifacts, _ = build_world(root)
            _copy_parquet(root / "stock_daily_2020_SSE_Q1_202001.parquet", null_open_sql)
            with open_ledger(csv_path, artifacts) as ledger:
                ledger.set_price_mode("next_open")
                result = ledger.buy("600000.SH", 100, date="2020-01-02")
                self.assertFalse(result.executed)
                self.assertEqual(result.skip_reason, "SUSPENDED")

    def test_parquet_kind_exact_name_longest_match_and_pending_excluded(self):
        self.assertEqual(_parquet_kind("stock_daily.parquet"), "stock_daily")
        self.assertEqual(_parquet_kind("etf_daily_2020_SSE.parquet"), "etf_daily")
        self.assertEqual(_parquet_kind("etf_adj_2020_SSE.parquet"), "etf_adj")
        self.assertNotEqual(_parquet_kind("etf_adj_2020_SSE.parquet"), "etf_daily")
        self.assertEqual(_parquet_kind("stock_dividend_2020.parquet"), "stock_dividend")
        self.assertIsNone(_parquet_kind("stock_dividend_pending_2020.parquet"))
        self.assertIsNone(_parquet_kind("notes.txt"))


if __name__ == "__main__":
    unittest.main()
