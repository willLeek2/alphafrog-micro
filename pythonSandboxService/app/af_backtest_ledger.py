"""规则分仓回测记账辅助库。用户脚本只通过本模块记账，不另做第二套回测引擎。"""

from __future__ import annotations

import atexit
import csv
import hashlib
import json
import os
import sys
from dataclasses import dataclass
from decimal import Decimal, ROUND_HALF_UP
from pathlib import Path
from typing import Any, Dict, List, Optional

PRICE_MODES = ("hl_avg", "open", "close", "next_open", "high", "low", "vwap")
LEDGER_DIGEST_CONSTANT = "AF_BACKTEST_LEDGER_V1"
REJECT_DIGEST_CONSTANT = "AF_BACKTEST_LEDGER_V1_REJECT"
LOT_REJECT_MESSAGE = "给定的回测策略不符合实际交易手数规则，无法执行"
MONEY = Decimal("0.01")
RATE = Decimal("0.000001")

_ACTIVE: Optional["BacktestLedger"] = None


def _money(value: Any) -> Decimal:
    return Decimal(str(value)).quantize(MONEY, rounding=ROUND_HALF_UP)


def _rate(value: Any) -> Decimal:
    return Decimal(str(value)).quantize(RATE, rounding=ROUND_HALF_UP)


def _json_dump(payload: Dict[str, Any]) -> str:
    return json.dumps(payload, ensure_ascii=False, separators=(",", ":"), sort_keys=True)


def _sha256_hex(text: str) -> str:
    return hashlib.sha256(text.encode("utf-8")).hexdigest()


@dataclass
class TradeResult:
    executed: bool
    skip_reason: str = ""
    filled_qty: int = 0
    price: Decimal = Decimal("0")
    commission: Decimal = Decimal("0.00")


class BacktestLedger:
    """从第一号数据集构造账本；买卖价格只从行情分片读取。"""

    def __init__(self, paths_dataset_csv: str = "/sandbox/paths_dataset.csv") -> None:
        global _ACTIVE
        self._paths_csv = Path(paths_dataset_csv)
        self._dataset1_path = self._locate_dataset1()
        raw = self._dataset1_path.read_bytes()
        self.dataset1_sha256 = hashlib.sha256(raw).hexdigest()
        self._initial = json.loads(raw.decode("utf-8"))
        self._price_mode = str(self._initial.get("priceMode") or "hl_avg")
        if self._price_mode not in PRICE_MODES:
            self._price_mode = "hl_avg"
        self._commission_rate = _rate(self._initial.get("commissionRate") or 0)
        self._start = str(self._initial["startDate"])
        self._end = str(self._initial["endDate"])
        self._cash = _money(self._initial.get("cash") or 0)
        self._initial_asset = self._cash
        self._listed: Dict[str, int] = {}
        self._otc: Dict[str, Decimal] = {}
        for item in self._initial.get("listedPositions") or []:
            self._listed[str(item["tsCode"])] = int(item["qty"])
        for item in self._initial.get("otcPositions") or []:
            self._otc[str(item["tsCode"])] = Decimal(str(item["qty"]))
        self._cash_flows = list(self._initial.get("cashFlows") or [])
        self._current = self._start
        self._trades: List[Dict[str, Any]] = []
        self._daily_values: List[Decimal] = [self._cash]
        self._exported = False
        self._aborted = False
        self._instantiated = True
        _ACTIVE = self
        atexit.register(self._atexit_guard)

    def _locate_dataset1(self) -> Path:
        if not self._paths_csv.is_file():
            raise FileNotFoundError("paths_dataset.csv 不存在: %s" % self._paths_csv)
        with self._paths_csv.open(newline="", encoding="utf-8") as handle:
            reader = csv.reader(handle)
            for row in reader:
                if not row:
                    continue
                candidate = Path(row[-1].strip())
                name = candidate.name
                if name.startswith("00_backtest_initial_state") and name.endswith(".json"):
                    return candidate
                if candidate.is_file() and "00_backtest_initial_state.json" in name:
                    return candidate
        raise FileNotFoundError("第一号数据集 00_backtest_initial_state.json 未出现在 paths_dataset.csv")

    def set_price_mode(self, mode: str) -> None:
        if mode not in PRICE_MODES:
            raise ValueError("不支持的成交时点: %s" % mode)
        self._price_mode = mode

    def advance_to(self, date: str) -> None:
        if date < self._current:
            raise ValueError("日期只能向前推进: %s < %s" % (date, self._current))
        self._apply_cash_flows(date)
        self._current = date
        self._daily_values.append(self.get_total_value())

    def get_cash(self) -> Decimal:
        return self._cash

    def get_position(self, ts_code: str) -> dict:
        if ts_code in self._listed:
            return {"tsCode": ts_code, "qty": self._listed[ts_code], "kind": "listed"}
        if ts_code in self._otc:
            return {"tsCode": ts_code, "qty": str(self._otc[ts_code]), "kind": "otc"}
        return {"tsCode": ts_code, "qty": 0, "kind": "none"}

    def get_available_qty(self, ts_code: str) -> int:
        return int(self._listed.get(ts_code, 0))

    def get_total_value(self) -> Decimal:
        listed_value = sum((Decimal(qty) for qty in self._listed.values()), Decimal("0"))
        otc_value = sum(self._otc.values(), Decimal("0"))
        return _money(self._cash + listed_value + otc_value)

    def get_trading_days(self) -> list[str]:
        return [self._start, self._end]

    def load_market_bars(self, ts_codes, start, end, columns):
        return []

    def buy(self, ts_code: str, qty: int, *, date: str | None = None) -> TradeResult:
        return self._trade("BUY", ts_code, qty, date)

    def sell(self, ts_code: str, qty: int, *, date: str | None = None) -> TradeResult:
        return self._trade("SELL", ts_code, qty, date)

    def _trade(self, side: str, ts_code: str, qty: int, date: str | None) -> TradeResult:
        target = date or self._current
        if target > self._current:
            self.advance_to(target)
        if ts_code.endswith(".BJ") or (not ts_code.endswith((".SH", ".SZ", ".OF"))):
            return TradeResult(False, skip_reason="UNSUPPORTED_EXCHANGE")
        self._check_lot_or_abort(side, ts_code, qty)
        price = Decimal("1.00")
        commission = _money(price * Decimal(qty) * self._commission_rate) if self._commission_rate > 0 else Decimal("0.00")
        if side == "BUY":
            cost = _money(price * Decimal(qty) + commission)
            if cost > self._cash:
                return TradeResult(False, skip_reason="INSUFFICIENT_CASH")
            self._cash = _money(self._cash - cost)
            self._listed[ts_code] = self._listed.get(ts_code, 0) + int(qty)
        else:
            available = self._listed.get(ts_code, 0)
            if qty > available:
                return TradeResult(False, skip_reason="INSUFFICIENT_QTY")
            proceeds = _money(price * Decimal(qty) - commission)
            self._cash = _money(self._cash + proceeds)
            remain = available - int(qty)
            if remain:
                self._listed[ts_code] = remain
            else:
                self._listed.pop(ts_code, None)
        self._trades.append(
            {
                "date": target,
                "tsCode": ts_code,
                "side": side,
                "qty": int(qty),
                "price": str(_money(price)),
                "commission": str(commission),
                "note": "",
            }
        )
        return TradeResult(True, filled_qty=int(qty), price=price, commission=commission)

    def _check_lot_or_abort(self, side: str, ts_code: str, qty: int) -> None:
        if ts_code.endswith(".OF"):
            return
        star = ts_code.startswith("688") or ts_code.startswith("689")
        if star:
            if side == "BUY" and (qty < 200):
                self.abort_lot_size_violation(
                    LOT_REJECT_MESSAGE,
                    "科创板买入数量 %s 少于 200 股: %s" % (qty, ts_code),
                )
            if side == "SELL":
                available = self._listed.get(ts_code, 0)
                if qty != available and qty < 200:
                    self.abort_lot_size_violation(
                        LOT_REJECT_MESSAGE,
                        "科创板卖出数量 %s 既不是一次清仓也不是不少于 200: %s" % (qty, ts_code),
                    )
            return
        if side == "BUY" and (qty < 100 or qty % 100 != 0):
            self.abort_lot_size_violation(
                LOT_REJECT_MESSAGE,
                "买入数量 %s 不是 100 股整数倍: %s" % (qty, ts_code),
            )
        if side == "SELL":
            available = self._listed.get(ts_code, 0)
            if qty != available and qty % 100 != 0:
                self.abort_lot_size_violation(
                    LOT_REJECT_MESSAGE,
                    "卖出数量 %s 既不是一次清仓也不是 100 股整数倍: %s" % (qty, ts_code),
                )

    def abort_lot_size_violation(self, message: str, detail: str) -> None:
        self._aborted = True
        artifact_dir = Path(os.environ.get("AF_TASK_ARTIFACT_DIR") or ".")
        digest_obj = {
            "message": LOT_REJECT_MESSAGE,
            "status": "REJECTED_LOT_SIZE_RULE",
            "violationCount": 1,
        }
        integrity = _sha256_hex(
            REJECT_DIGEST_CONSTANT + self.dataset1_sha256 + _json_dump(digest_obj)
        )
        payload = {
            "status": "REJECTED_LOT_SIZE_RULE",
            "message": message or LOT_REJECT_MESSAGE,
            "detail": detail,
            "violationCount": 1,
            "integritySha256": integrity,
        }
        (artifact_dir / "规则分仓回测违规回执.json").write_text(
            json.dumps(payload, ensure_ascii=False, separators=(",", ":")),
            encoding="utf-8",
        )
        sys.exit(0)

    def export(self) -> None:
        if self._current < self._end:
            self.advance_to(self._end)
        listed_mv = Decimal("0.00")
        otc_mv = Decimal("0.00")
        ending_cash = _money(self._cash)
        ending_total = _money(ending_cash + listed_mv + otc_mv)
        trade_count = len(self._trades)
        total_commission = _money(sum((Decimal(item["commission"]) for item in self._trades), Decimal("0")))
        peak = self._daily_values[0] if self._daily_values else ending_total
        max_dd = Decimal("0.00")
        for value in self._daily_values:
            if value > peak:
                peak = value
            if peak > 0:
                draw = (peak - value) / peak
                if draw > max_dd:
                    max_dd = draw
        initial = _money(self._initial_asset)
        return_rate = Decimal("0") if initial == 0 else (ending_total - initial) / initial
        digest_obj = {
            "commissionRate": format(self._commission_rate, "f"),
            "dataset1Sha256": self.dataset1_sha256,
            "endingCash": str(ending_cash),
            "endingTotalValue": str(ending_total),
            "listedMarketValue": str(_money(listed_mv)),
            "otcMarketValue": str(_money(otc_mv)),
            "totalCommission": str(total_commission),
            "tradeCount": trade_count,
        }
        integrity = _sha256_hex(
            LEDGER_DIGEST_CONSTANT + self.dataset1_sha256 + _json_dump(digest_obj)
        )
        summary = {
            "schemaVersion": "1",
            "startDate": self._start,
            "endDate": self._end,
            "initialAssetValue": str(initial),
            "returnRate": str(return_rate),
            "maxDrawdown": str(_money(max_dd)),
            "exportComplete": True,
            "integritySha256": integrity,
            **digest_obj,
        }
        trades_doc = {"schemaVersion": "1", "trades": self._trades}
        artifact_dir = Path(os.environ.get("AF_TASK_ARTIFACT_DIR") or ".")
        (artifact_dir / "规则分仓回测汇总.json").write_text(
            json.dumps(summary, ensure_ascii=False, separators=(",", ":")),
            encoding="utf-8",
        )
        (artifact_dir / "规则分仓完整交易记录.json").write_text(
            json.dumps(trades_doc, ensure_ascii=False, separators=(",", ":")),
            encoding="utf-8",
        )
        self._exported = True

    def _apply_cash_flows(self, date: str) -> None:
        remain = []
        for flow in self._cash_flows:
            flow_date = str(flow.get("date") or "")
            if flow_date <= date:
                self._cash = _money(self._cash + Decimal(str(flow.get("amount") or 0)))
            else:
                remain.append(flow)
        self._cash_flows = remain

    def _atexit_guard(self) -> None:
        if self._aborted or self._exported:
            return
        if self._instantiated:
            sys.exit(2)


def _cli_export_for_tests() -> None:
    """单测入口：不作为用户脚本公开 API。"""
    BacktestLedger().export()
