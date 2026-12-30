"""规则分仓回测记账辅助库。用户脚本只通过本模块记账，不另做第二套回测引擎。"""

from __future__ import annotations

import atexit
import csv
import gzip
import hashlib
import json
import os
import sys
from dataclasses import dataclass
from decimal import Decimal, ROUND_DOWN, ROUND_HALF_UP
from pathlib import Path
from typing import Any, Dict, List, Optional, Sequence, Tuple

PRICE_MODES = ("hl_avg", "open", "close", "next_open", "high", "low", "vwap")
LEDGER_DIGEST_CONSTANT = "AF_BACKTEST_LEDGER_V1"
REJECT_DIGEST_CONSTANT = "AF_BACKTEST_LEDGER_V1_REJECT"
LOT_REJECT_MESSAGE = "给定的回测策略不符合实际交易手数规则，无法执行"
MONEY = Decimal("0.01")
RATE = Decimal("0.000001")
LIMIT_EPS = Decimal("0.0001")
VALUE_IDENTITY_TOLERANCE = Decimal("0.01")
MAX_ARTIFACT_FILE_BYTES = 10_485_760
MAX_ARTIFACT_GZIP_BYTES = 4_194_304
BSE_CODE_PREFIXES = ("43", "83", "87", "92")
STAR_PREFIXES = ("688", "689")
EXPORT_KINDS = (
    "stock_daily",
    "etf_daily",
    "etf_adj",
    "fund_nav",
    "trade_calendar",
    "index_weight",
    "sw_member",
    "stock_list",
    "stock_dividend",
    "stk_limit",
    "stock_namechange",
)

_ACTIVE: Optional["BacktestLedger"] = None
_INSTANCES: List["BacktestLedger"] = []
_HOOKS_INSTALLED = False
_HAD_UNCAUGHT_EXCEPTION = False
_ORIGINAL_EXCEPTHOOK = sys.excepthook


def _money(value: Any) -> Decimal:
    quantized = Decimal(str(value)).quantize(MONEY, rounding=ROUND_HALF_UP)
    if quantized == 0:
        return Decimal("0.00")
    return quantized


def _rate(value: Any) -> Decimal:
    quantized = Decimal(str(value)).quantize(RATE, rounding=ROUND_HALF_UP)
    if quantized == 0:
        return Decimal("0.000000")
    return quantized


def _money_text(value: Any) -> str:
    return format(_money(value), "f")


def _rate_text(value: Any) -> str:
    return format(_rate(value), "f")


def _json_dump(payload: Dict[str, Any]) -> str:
    return json.dumps(payload, ensure_ascii=False, separators=(",", ":"), sort_keys=True)


def _sha256_hex(text: str) -> str:
    return hashlib.sha256(text.encode("utf-8")).hexdigest()


def _as_iso(date: str) -> str:
    text = str(date).strip()
    if len(text) == 8 and text.isdigit():
        return "%s-%s-%s" % (text[0:4], text[4:6], text[6:8])
    if len(text) == 10 and text[4] == "-" and text[7] == "-":
        return text
    raise ValueError("日期必须是 YYYY-MM-DD：%s" % date)


def _as_ymd(date: str) -> str:
    iso = _as_iso(date)
    return iso.replace("-", "")


def _maybe_iso(value: Any) -> Any:
    if value is None:
        return None
    text = str(value).strip()
    if len(text) == 8 and text.isdigit():
        return _as_iso(text)
    return value


def _decimal_or_none(value: Any) -> Optional[Decimal]:
    if value is None:
        return None
    if isinstance(value, float) and value != value:  # NaN
        return None
    text = str(value).strip()
    if text == "" or text.lower() in {"none", "null", "nan"}:
        return None
    return Decimal(text)


def _is_true(value: Any) -> bool:
    if value is None:
        return False
    if isinstance(value, str):
        return value.strip().lower() in {"true", "t", "1", "yes"}
    try:
        return bool(value) and value != 0
    except Exception:
        return False


def _is_int_qty(qty: Any) -> bool:
    return isinstance(qty, int) and not isinstance(qty, bool)


def _parquet_kind(filename: str) -> Optional[str]:
    if not filename.endswith(".parquet"):
        return None
    if filename.startswith("stock_dividend_pending"):
        return None
    matched: Optional[str] = None
    for kind in EXPORT_KINDS:
        if filename == ("%s.parquet" % kind) or filename.startswith(kind + "_"):
            if matched is None or len(kind) > len(matched):
                matched = kind
    return matched


def _is_unsupported_exchange(ts_code: str) -> bool:
    if ts_code.endswith(".BJ") or ts_code.endswith(".BSE") or ts_code.endswith(".OF"):
        return True
    symbol = ts_code.split(".", 1)[0]
    return symbol.startswith(BSE_CODE_PREFIXES)


def _is_star(ts_code: str) -> bool:
    return ts_code.startswith(STAR_PREFIXES)


def _require_positive_int_qty(qty: Any) -> int:
    if not _is_int_qty(qty) or qty <= 0:
        raise ValueError("买入或卖出数量必须是正整数，不能是 0、负数、布尔值或小数：%r" % (qty,))
    return int(qty)


def _install_process_hooks() -> None:
    global _HOOKS_INSTALLED
    if _HOOKS_INSTALLED:
        return
    _HOOKS_INSTALLED = True
    sys.excepthook = _excepthook
    atexit.register(_process_atexit)


def _excepthook(exc_type, exc, traceback) -> None:
    global _HAD_UNCAUGHT_EXCEPTION
    if exc_type is not None and not issubclass(exc_type, SystemExit):
        _HAD_UNCAUGHT_EXCEPTION = True
    _ORIGINAL_EXCEPTHOOK(exc_type, exc, traceback)


def _process_atexit() -> None:
    if _HAD_UNCAUGHT_EXCEPTION:
        return
    for ledger in list(_INSTANCES):
        ledger._atexit_guard()


def _gzip_combined_size(files: Sequence[Path]) -> int:
    return sum(len(gzip.compress(path.read_bytes())) for path in files)


def _assert_artifact_size_limits(artifact_dir: Path, written: Sequence[Path]) -> None:
    files = [path for path in artifact_dir.iterdir() if path.is_file()]
    oversized = [(path.name, path.stat().st_size) for path in files if path.stat().st_size > MAX_ARTIFACT_FILE_BYTES]
    gzip_size = _gzip_combined_size(files) if files else 0
    if oversized or gzip_size > MAX_ARTIFACT_GZIP_BYTES:
        for path in written:
            try:
                path.unlink()
            except OSError:
                pass
        detail = "、".join("%s=%s" % (name, size) for name, size in oversized) or "无"
        raise RuntimeError(
            "回测产物超出体积上限：单文件上限 %s 字节，全部顶层普通文件 gzip 合计上限 %s 字节；"
            "当前超限单文件（%s），gzip 合计 %s 字节"
            % (MAX_ARTIFACT_FILE_BYTES, MAX_ARTIFACT_GZIP_BYTES, detail, gzip_size)
        )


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
        self._dataset1_path, self._parquet_by_kind = self._read_paths_index()
        raw = self._dataset1_path.read_bytes()
        self.dataset1_sha256 = hashlib.sha256(raw).hexdigest()
        self._initial = json.loads(raw.decode("utf-8"))
        self._price_mode = str(self._initial.get("priceMode") or "hl_avg")
        if self._price_mode not in PRICE_MODES:
            self._price_mode = "hl_avg"
        self._commission_rate = _rate(self._initial.get("commissionRate") or 0)
        self._start = _as_iso(str(self._initial["startDate"]))
        self._end = _as_iso(str(self._initial["endDate"]))
        self._cash = _money(self._initial.get("cash") or 0)
        self._initial_cash = self._cash
        self._cash_in = Decimal("0.00")
        self._cash_out = Decimal("0.00")
        self._cash_div_accum = Decimal("0.00")
        self._buy_notional = Decimal("0.00")
        self._sell_notional = Decimal("0.00")
        self._commission_accum = Decimal("0.00")
        self._listed: Dict[str, int] = {}
        self._otc: Dict[str, Decimal] = {}
        for item in self._initial.get("listedPositions") or []:
            ts_code = str(item["tsCode"])
            qty = int(item["qty"])
            if ts_code.endswith(".OF"):
                self._otc[ts_code] = self._otc.get(ts_code, Decimal("0")) + Decimal(qty)
            else:
                self._listed[ts_code] = self._listed.get(ts_code, 0) + qty
        for item in self._initial.get("otcPositions") or []:
            ts_code = str(item["tsCode"])
            self._otc[ts_code] = self._otc.get(ts_code, Decimal("0")) + Decimal(str(item["qty"]))
        self._cash_flows = []
        for flow in self._initial.get("cashFlows") or []:
            raw_date = flow.get("date") or flow.get("flow_date")
            if raw_date is None or str(raw_date).strip() == "":
                continue
            flow_date = _as_iso(str(raw_date))
            if self._start <= flow_date <= self._end:
                self._cash_flows.append(flow)
        self._bought_today: Dict[str, int] = {}
        self._trades: List[Dict[str, Any]] = []
        self._corporate_actions: List[Dict[str, Any]] = []
        self._opened_days: set[str] = set()
        self._close_recorded: set[str] = set()
        self._exported = False
        self._aborted = False
        self._instantiated = True
        self._duck = None
        self._ohlc_by_code: Dict[str, List[Dict[str, Any]]] = {}
        self._nav_by_code: Dict[str, List[Dict[str, Any]]] = {}
        self._limit_by_code: Dict[str, List[Dict[str, Any]]] = {}
        self._dividends_by_ex_date: Dict[str, List[Dict[str, Any]]] = {}
        self._bar_cache: Dict[Tuple[str, str], Optional[Dict[str, Any]]] = {}
        self._limit_cache: Dict[Tuple[str, str], Optional[Dict[str, Any]]] = {}
        self._ensure_duck()
        self._trading_days = self._load_trading_days()
        window = [day for day in self._trading_days if self._start <= day <= self._end]
        if not window:
            raise RuntimeError(
                "交易日历里没有 startDate=%s 到 endDate=%s 之间的开市日" % (self._start, self._end)
            )
        self._window_days = list(window)
        self._preload_dividends()
        listed_mv = self._listed_market_value(self._start, initial=True)
        otc_mv = self._otc_market_value(self._start, initial=True)
        self._initial_asset = _money(self._cash + listed_mv + otc_mv)
        self._v_prev = self._initial_asset
        self._external_cf_today = Decimal("0.00")
        self._twr_nav = Decimal("1")
        self._twr_peak = Decimal("1")
        self._max_dd = Decimal("0")
        self._current = window[0]
        self._signal_day = window[0]
        self._open_day(self._current)
        self._opened_days.add(self._current)
        _ACTIVE = self
        _INSTANCES.append(self)
        _install_process_hooks()

    def _read_paths_index(self) -> Tuple[Path, Dict[str, List[Path]]]:
        if not self._paths_csv.is_file():
            raise FileNotFoundError("paths_dataset.csv 不存在: %s" % self._paths_csv)
        found_by_id: Optional[Path] = None
        found_by_name: Optional[Path] = None
        parquet_by_kind: Dict[str, List[Path]] = {kind: [] for kind in EXPORT_KINDS}
        with self._paths_csv.open(newline="", encoding="utf-8") as handle:
            reader = csv.DictReader(handle)
            for row in reader:
                path_text = (row.get("dataset_file_path") or "").strip()
                if not path_text:
                    continue
                candidate = Path(path_text)
                dataset_id = (row.get("agent_run_dataset_id") or "").strip()
                name = candidate.name
                if name.endswith(".json"):
                    if dataset_id == "1":
                        found_by_id = candidate
                    if "00_backtest_initial_state" in name:
                        found_by_name = candidate
                kind = _parquet_kind(name)
                if kind is not None:
                    parquet_by_kind[kind].append(candidate)
        dataset1 = found_by_id or found_by_name
        if dataset1 is None:
            raise FileNotFoundError("第一号数据集 00_backtest_initial_state.json 未出现在 paths_dataset.csv")
        return dataset1, parquet_by_kind

    def _ensure_duck(self) -> None:
        if self._duck is None:
            import duckdb

            self._duck = duckdb.connect()

    def _date_bound(self, kind: str) -> Tuple[str, List[Any]]:
        end_ymd = _as_ymd(self._end)
        if kind in ("stock_daily", "etf_daily", "etf_adj", "stk_limit"):
            return " AND trade_date <= ?", [end_ymd]
        if kind == "fund_nav":
            return " AND nav_date <= ?", [end_ymd]
        if kind == "stock_dividend":
            return " AND ex_date <= ?", [end_ymd]
        return "", []

    def _query(self, kind: str, where_sql: str, params: List[Any]) -> List[Dict[str, Any]]:
        paths = [path for path in self._parquet_by_kind.get(kind, []) if path.is_file()]
        if not paths:
            return []
        self._ensure_duck()
        bound_sql, bound_params = self._date_bound(kind)
        sql = "SELECT * FROM read_parquet(?, union_by_name=true) WHERE " + where_sql + bound_sql
        cursor = self._duck.execute(sql, [[str(path) for path in paths]] + list(params) + bound_params)
        columns = [item[0] for item in cursor.description]
        rows = []
        for tup in cursor.fetchall():
            rows.append(dict(zip(columns, tup)))
        return rows

    def _preload_dividends(self) -> None:
        rows = self._query(
            "stock_dividend",
            "div_proc = ? AND ex_date BETWEEN ? AND ?",
            ["实施", _as_ymd(self._start), _as_ymd(self._end)],
        )
        by_ex: Dict[str, List[Dict[str, Any]]] = {}
        for row in rows:
            raw = row.get("ex_date")
            if raw is None:
                continue
            by_ex.setdefault(_as_iso(str(raw)), []).append(row)
        self._dividends_by_ex_date = by_ex

    def _load_trading_days(self) -> List[str]:
        rows = self._query("trade_calendar", "1=1", [])
        days = set()
        for row in rows:
            if not _is_true(row.get("is_open")):
                continue
            cal_date = row.get("cal_date")
            if cal_date is None:
                continue
            days.add(_as_iso(str(cal_date)))
        return sorted(days)

    def _pick_initial_price(
        self, rows: List[Dict[str, Any]], date_field: str, value_field: str, as_of: str
    ) -> Optional[Decimal]:
        as_of_ymd = _as_ymd(as_of)
        before: List[Tuple[str, Decimal]] = []
        on_or_after: List[Tuple[str, Decimal]] = []
        for row in rows:
            raw_date = row.get(date_field)
            amount = _decimal_or_none(row.get(value_field))
            if raw_date is None or amount is None:
                continue
            ymd = _as_ymd(str(raw_date))
            if ymd < as_of_ymd:
                before.append((ymd, amount))
            else:
                on_or_after.append((ymd, amount))
        if before:
            before.sort()
            return before[-1][1]
        if on_or_after:
            on_or_after.sort()
            return on_or_after[0][1]
        return None

    def _pick_latest_on_or_before(
        self, rows: List[Dict[str, Any]], date_field: str, value_field: str, as_of: str
    ) -> Optional[Decimal]:
        as_of_ymd = _as_ymd(as_of)
        best: Optional[Tuple[str, Decimal]] = None
        for row in rows:
            raw_date = row.get(date_field)
            amount = _decimal_or_none(row.get(value_field))
            if raw_date is None or amount is None:
                continue
            ymd = _as_ymd(str(raw_date))
            if ymd <= as_of_ymd and (best is None or ymd > best[0]):
                best = (ymd, amount)
        return None if best is None else best[1]

    def _ohlc_rows_for(self, ts_code: str) -> List[Dict[str, Any]]:
        cached = self._ohlc_by_code.get(ts_code)
        if cached is not None:
            return cached
        rows = self._query("stock_daily", "ts_code = ?", [ts_code])
        rows.extend(self._query("etf_daily", "ts_code = ?", [ts_code]))
        self._ohlc_by_code[ts_code] = rows
        return rows

    def _nav_rows_for(self, ts_code: str) -> List[Dict[str, Any]]:
        cached = self._nav_by_code.get(ts_code)
        if cached is not None:
            return cached
        rows = self._query("fund_nav", "ts_code = ?", [ts_code])
        self._nav_by_code[ts_code] = rows
        return rows

    def _limit_rows_for(self, ts_code: str) -> List[Dict[str, Any]]:
        cached = self._limit_by_code.get(ts_code)
        if cached is not None:
            return cached
        rows = self._query("stk_limit", "ts_code = ?", [ts_code])
        self._limit_by_code[ts_code] = rows
        return rows

    def _listed_unit_price(self, ts_code: str, as_of: str, *, initial: bool) -> Decimal:
        rows = self._ohlc_rows_for(ts_code)
        usable = []
        for row in rows:
            if not _is_true(row.get("has_ohlc")):
                continue
            close = _decimal_or_none(row.get("close"))
            if close is None or close <= 0:
                continue
            usable.append(row)
        if initial:
            price = self._pick_initial_price(usable, "trade_date", "close", as_of)
        else:
            same_day = None
            for row in usable:
                if _as_iso(str(row.get("trade_date"))) == _as_iso(as_of) and _is_true(row.get("has_ohlc")):
                    same_day = Decimal(str(row["close"]))
                    break
            price = same_day if same_day is not None else self._pick_latest_on_or_before(
                usable, "trade_date", "close", as_of
            )
        if price is None:
            raise RuntimeError(
                "无法给上市持仓 %s 估值：行情分片里找不到 startDate=%s 之前或当天及之后的收盘价"
                % (ts_code, self._start)
            )
        return price

    def _otc_unit_nav(self, ts_code: str, as_of: str, *, initial: bool) -> Decimal:
        rows = self._nav_rows_for(ts_code)
        if initial:
            nav = self._pick_initial_price(rows, "nav_date", "unit_nav", as_of)
        else:
            nav = self._pick_latest_on_or_before(rows, "nav_date", "unit_nav", as_of)
        if nav is None:
            raise RuntimeError(
                "无法给场外持仓 %s 估值：基金净值分片里找不到 startDate=%s 之前或当天及之后的单位净值"
                % (ts_code, self._start)
            )
        return nav

    def _listed_market_value(self, as_of: str, *, initial: bool = False) -> Decimal:
        total = Decimal("0")
        for ts_code, qty in self._listed.items():
            if qty == 0:
                continue
            total += Decimal(qty) * self._listed_unit_price(ts_code, as_of, initial=initial)
        return total

    def _otc_market_value(self, as_of: str, *, initial: bool = False) -> Decimal:
        total = Decimal("0")
        for ts_code, qty in self._otc.items():
            if qty == 0:
                continue
            total += Decimal(qty) * self._otc_unit_nav(ts_code, as_of, initial=initial)
        return total

    def _fetch_bar(self, ts_code: str, iso_date: str) -> Optional[Dict[str, Any]]:
        key = (ts_code, iso_date)
        if key in self._bar_cache:
            return self._bar_cache[key]
        ymd = _as_ymd(iso_date)
        bar = None
        for row in self._ohlc_rows_for(ts_code):
            raw = row.get("trade_date")
            if raw is not None and _as_ymd(str(raw)) == ymd:
                bar = row
                break
        self._bar_cache[key] = bar
        return bar

    def _fetch_limit(self, ts_code: str, iso_date: str) -> Optional[Dict[str, Any]]:
        key = (ts_code, iso_date)
        if key in self._limit_cache:
            return self._limit_cache[key]
        ymd = _as_ymd(iso_date)
        row = None
        for item in self._limit_rows_for(ts_code):
            raw = item.get("trade_date")
            if raw is not None and _as_ymd(str(raw)) == ymd:
                row = item
                break
        self._limit_cache[key] = row
        return row

    def _next_open_day(self, iso_date: str) -> Optional[str]:
        for day in self._window_days:
            if day > iso_date:
                return day
        return None

    def _bar_price(self, bar: Dict[str, Any], mode: str) -> Decimal:
        if mode == "hl_avg":
            return (Decimal(str(bar["high"])) + Decimal(str(bar["low"]))) / Decimal(2)
        if mode == "vwap":
            vol = _decimal_or_none(bar.get("vol"))
            amount = _decimal_or_none(bar.get("amount"))
            if vol is None or vol <= 0 or amount is None or amount <= 0:
                return (Decimal(str(bar["high"])) + Decimal(str(bar["low"]))) / Decimal(2)
            return amount * Decimal(10) / vol
        if mode == "open":
            return Decimal(str(bar["open"]))
        if mode == "close":
            return Decimal(str(bar["close"]))
        if mode == "high":
            return Decimal(str(bar["high"]))
        if mode == "low":
            return Decimal(str(bar["low"]))
        return Decimal(str(bar["open"]))

    def _halt_or_limit(self, ts_code: str, iso_date: str, side: str, trade_price: Decimal) -> Optional[str]:
        bar = self._fetch_bar(ts_code, iso_date)
        if bar is None or not _is_true(bar.get("has_ohlc")):
            return "SUSPENDED"
        limit_row = self._fetch_limit(ts_code, iso_date)
        if limit_row is None:
            return None
        up_limit = _decimal_or_none(limit_row.get("up_limit"))
        down_limit = _decimal_or_none(limit_row.get("down_limit"))
        if up_limit is not None and side == "BUY" and trade_price >= up_limit - LIMIT_EPS:
            return "LIMIT_UP"
        if down_limit is not None and side == "SELL" and trade_price <= down_limit + LIMIT_EPS:
            return "LIMIT_DOWN"
        return None

    def _resolve_trade_price(self, ts_code: str, iso_date: str, side: str) -> Tuple[Optional[Decimal], str]:
        if self._price_mode == "next_open":
            next_day = self._next_open_day(iso_date)
            if next_day is None:
                return None, "NEXT_OPEN_UNAVAILABLE"
            next_bar = self._fetch_bar(ts_code, next_day)
            if next_bar is None or not _is_true(next_bar.get("has_ohlc")):
                return None, "SUSPENDED"
            price = self._bar_price(next_bar, "open")
            skip = self._halt_or_limit(ts_code, next_day, side, price)
            if skip:
                return None, skip
            return price, ""
        bar = self._fetch_bar(ts_code, iso_date)
        if bar is None or not _is_true(bar.get("has_ohlc")):
            return None, "SUSPENDED"
        price = self._bar_price(bar, self._price_mode)
        skip = self._halt_or_limit(ts_code, iso_date, side, price)
        if skip:
            return None, skip
        return price, ""

    def set_price_mode(self, mode: str) -> None:
        if mode not in PRICE_MODES:
            raise ValueError("不支持的成交时点: %s" % mode)
        self._price_mode = mode

    def advance_to(self, date: str) -> None:
        target = _as_iso(date)
        if target < self._start or target > self._end:
            raise ValueError("推进日期必须落在回测开始日与结束日之间：%s" % target)
        if target < self._signal_day:
            raise ValueError("日期只能向前推进: %s < %s" % (target, self._signal_day))
        self._signal_day = target
        if target >= self._current:
            self._walk_to(target)

    def get_cash(self) -> Decimal:
        return self._cash

    def get_position(self, ts_code: str) -> dict:
        if ts_code in self._listed:
            return {"tsCode": ts_code, "qty": self._listed[ts_code], "kind": "listed"}
        if ts_code in self._otc:
            return {"tsCode": ts_code, "qty": str(self._otc[ts_code]), "kind": "otc"}
        return {"tsCode": ts_code, "qty": 0, "kind": "none"}

    def get_available_qty(self, ts_code: str) -> int:
        total = int(self._listed.get(ts_code, 0))
        locked = int(self._bought_today.get(ts_code, 0))
        available = total - locked
        return available if available > 0 else 0

    def get_total_value(self) -> Decimal:
        return _money(self._cash + self._listed_market_value(self._current) + self._otc_market_value(self._current))

    def get_trading_days(self) -> list[str]:
        return list(self._window_days)

    def load_market_bars(self, ts_codes, start, end, columns=None):
        if isinstance(ts_codes, str):
            codes = [ts_codes]
        else:
            codes = [str(code) for code in ts_codes]
        if not codes:
            return []
        start_ymd = _as_ymd(start)
        end_ymd = _as_ymd(end)
        placeholders = ",".join(["?"] * len(codes))
        where_sql = "ts_code IN (%s) AND trade_date BETWEEN ? AND ?" % placeholders
        params: List[Any] = list(codes) + [start_ymd, end_ymd]
        rows: List[Dict[str, Any]] = []
        rows.extend(self._query("stock_daily", where_sql, params))
        rows.extend(self._query("etf_daily", where_sql, params))
        out = []
        for row in rows:
            item = {}
            for key, value in row.items():
                item[key] = _maybe_iso(value) if "date" in key else value
            if "close" in item and "adj_factor" in item:
                close = _decimal_or_none(item.get("close"))
                adj = _decimal_or_none(item.get("adj_factor"))
                if close is not None and adj is not None:
                    item["adj_close"] = float(close * adj)
            out.append(item)
        out.sort(key=lambda row: (str(row.get("ts_code") or ""), str(row.get("trade_date") or "")))
        if columns is not None:
            out = [{key: item[key] for key in columns if key in item} for item in out]
        return out

    def buy(self, ts_code: str, qty: int, *, date: str | None = None) -> TradeResult:
        return self._trade("BUY", ts_code, qty, date)

    def sell(self, ts_code: str, qty: int, *, date: str | None = None) -> TradeResult:
        return self._trade("SELL", ts_code, qty, date)

    def _trade(self, side: str, ts_code: str, qty: int, date: str | None) -> TradeResult:
        qty = _require_positive_int_qty(qty)
        target = _as_iso(date) if date else self._signal_day
        if target < self._signal_day:
            raise ValueError("日期只能向前推进: %s < %s" % (target, self._signal_day))
        if target < self._start or target > self._end:
            raise ValueError("成交日期必须落在回测开始日与结束日之间：%s" % target)
        if target not in self._window_days:
            raise ValueError("不是交易日历中的开市日，不能成交：%s" % target)
        if self._price_mode == "next_open":
            next_day = self._next_open_day(target)
            if next_day is None:
                return TradeResult(False, skip_reason="NEXT_OPEN_UNAVAILABLE")
            fill_day = next_day
        else:
            fill_day = target
        if fill_day < self._current:
            raise ValueError("成交日不能早于账本已结算日：%s < %s" % (fill_day, self._current))
        if _is_unsupported_exchange(ts_code):
            return TradeResult(False, skip_reason="UNSUPPORTED_EXCHANGE")
        self._signal_day = target
        self._walk_to(fill_day)
        self._check_lot_or_abort(side, ts_code, qty)
        if self._price_mode == "next_open":
            next_bar = self._fetch_bar(ts_code, fill_day)
            if next_bar is None or not _is_true(next_bar.get("has_ohlc")):
                return TradeResult(False, skip_reason="SUSPENDED")
            price = self._bar_price(next_bar, "open")
            skip = self._halt_or_limit(ts_code, fill_day, side, price)
            if skip:
                return TradeResult(False, skip_reason=skip)
        else:
            price, skip = self._resolve_trade_price(ts_code, target, side)
            if skip:
                return TradeResult(False, skip_reason=skip)
        assert price is not None
        commission = (
            _money(price * Decimal(qty) * self._commission_rate)
            if self._commission_rate > 0
            else Decimal("0.00")
        )
        notional = _money(price * Decimal(qty))
        if side == "BUY":
            cost = _money(notional + commission)
            if cost > self._cash:
                return TradeResult(False, skip_reason="INSUFFICIENT_CASH")
            self._cash = _money(self._cash - cost)
            self._listed[ts_code] = self._listed.get(ts_code, 0) + qty
            self._bought_today[ts_code] = self._bought_today.get(ts_code, 0) + qty
            self._buy_notional = _money(self._buy_notional + notional)
            self._commission_accum = _money(self._commission_accum + commission)
        else:
            available = self.get_available_qty(ts_code)
            if qty > available:
                return TradeResult(False, skip_reason="INSUFFICIENT_QTY")
            proceeds = _money(notional - commission)
            self._cash = _money(self._cash + proceeds)
            remain = self._listed.get(ts_code, 0) - qty
            if remain:
                self._listed[ts_code] = remain
            else:
                self._listed.pop(ts_code, None)
            self._sell_notional = _money(self._sell_notional + notional)
            self._commission_accum = _money(self._commission_accum + commission)
        self._trades.append(
            {
                "date": fill_day,
                "tsCode": ts_code,
                "side": side,
                "qty": qty,
                "price": _money_text(price),
                "commission": _money_text(commission),
                "note": "",
            }
        )
        return TradeResult(True, filled_qty=qty, price=price, commission=commission)

    def _check_lot_or_abort(self, side: str, ts_code: str, qty: int) -> None:
        if ts_code.endswith(".OF"):
            return
        available = self.get_available_qty(ts_code)
        if _is_star(ts_code):
            if side == "BUY" and qty < 200:
                self.abort_lot_size_violation(
                    LOT_REJECT_MESSAGE,
                    "科创板买入数量 %s 少于 200 股: %s" % (qty, ts_code),
                )
            if side == "SELL" and qty != available and qty < 200:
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
        if side == "SELL" and qty != available and qty % 100 != 0:
            self.abort_lot_size_violation(
                LOT_REJECT_MESSAGE,
                "卖出数量 %s 既不是一次清仓也不是 100 股整数倍: %s" % (qty, ts_code),
            )

    def abort_lot_size_violation(self, *args: str) -> None:
        if len(args) == 1:
            detail = args[0]
        elif len(args) == 2:
            detail = args[1]
        else:
            raise TypeError("abort_lot_size_violation 接受 1 个参数（详情）或 2 个参数（说明, 详情）")
        self._aborted = True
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
            "message": LOT_REJECT_MESSAGE,
            "detail": detail,
            "violationCount": 1,
            "integritySha256": integrity,
        }
        self._write_artifact_files(
            {"规则分仓回测违规回执.json": json.dumps(payload, ensure_ascii=False, separators=(",", ":"))}
        )
        raise SystemExit(0)

    def export(self) -> None:
        self._walk_to(self._end)
        if self._current not in self._close_recorded:
            self._record_close(self._current)
        listed_mv = _money(self._listed_market_value(self._end))
        otc_mv = _money(self._otc_market_value(self._end))
        ending_cash = _money(self._cash)
        ending_total = _money(ending_cash + listed_mv + otc_mv)
        net_cashflow = _money(self._cash_in - self._cash_out)
        residual = _money(
            self._initial_cash
            + net_cashflow
            + self._cash_div_accum
            - self._buy_notional
            + self._sell_notional
            - self._commission_accum
            - ending_cash
        )
        if residual.copy_abs() > VALUE_IDENTITY_TOLERANCE:
            raise RuntimeError(
                "期末现金恒等式失败：期初现金 %s + 净现金流 %s + 现金分红 %s - 买入金额 %s "
                "+ 卖出金额 %s - 佣金 %s - 期末现金 %s = %s，绝对值超过 0.01，未写出回测产物"
                % (
                    _money_text(self._initial_cash),
                    _money_text(net_cashflow),
                    _money_text(self._cash_div_accum),
                    _money_text(self._buy_notional),
                    _money_text(self._sell_notional),
                    _money_text(self._commission_accum),
                    _money_text(ending_cash),
                    _money_text(residual),
                )
            )
        trade_count = len(self._trades)
        total_commission = _money(
            sum((Decimal(item["commission"]) for item in self._trades), Decimal("0"))
        )
        digest_obj = {
            "commissionRate": _rate_text(self._commission_rate),
            "dataset1Sha256": self.dataset1_sha256,
            "endingCash": _money_text(ending_cash),
            "endingTotalValue": _money_text(ending_total),
            "listedMarketValue": _money_text(listed_mv),
            "otcMarketValue": _money_text(otc_mv),
            "totalCommission": _money_text(total_commission),
            "tradeCount": trade_count,
        }
        integrity = _sha256_hex(
            LEDGER_DIGEST_CONSTANT + self.dataset1_sha256 + _json_dump(digest_obj)
        )
        summary = {
            "schemaVersion": "1",
            "startDate": self._start,
            "endDate": self._end,
            "initialAssetValue": _money_text(self._initial_asset),
            "returnRate": _rate_text(self._twr_nav - 1),
            "maxDrawdown": _rate_text(self._max_dd),
            "exportComplete": True,
            "integritySha256": integrity,
            **digest_obj,
        }
        trades_doc = {
            "schemaVersion": "1",
            "trades": self._trades,
            "corporateActions": self._corporate_actions,
        }
        self._write_artifact_files(
            {
                "规则分仓回测汇总.json": json.dumps(summary, ensure_ascii=False, separators=(",", ":")),
                "规则分仓完整交易记录.json": json.dumps(trades_doc, ensure_ascii=False, separators=(",", ":")),
            }
        )
        self._exported = True

    def _write_artifact_files(self, files: Dict[str, str]) -> None:
        artifact_dir = Path(os.environ.get("AF_TASK_ARTIFACT_DIR") or ".")
        artifact_dir.mkdir(parents=True, exist_ok=True)
        written: List[Path] = []
        try:
            for name, content in files.items():
                path = artifact_dir / name
                path.write_text(content, encoding="utf-8")
                written.append(path)
            _assert_artifact_size_limits(artifact_dir, written)
        except Exception:
            for path in written:
                try:
                    path.unlink()
                except OSError:
                    pass
            raise

    def _walk_to(self, until: str) -> None:
        days = [day for day in self._window_days if self._current <= day <= until]
        for day in days:
            if self._current in self._opened_days and self._current < day and self._current not in self._close_recorded:
                self._record_close(self._current)
            if day not in self._opened_days:
                self._open_day(day)
                self._opened_days.add(day)
            self._current = day

    def _open_day(self, day: str) -> None:
        self._bought_today = {}
        self._apply_cash_flows(day)
        self._apply_dividends(day)

    def _apply_cash_flows(self, day: str) -> None:
        remain = []
        for flow in self._cash_flows:
            flow_date = _as_iso(str(flow.get("date") or flow.get("flow_date") or ""))
            if flow_date <= day:
                amount = _money(flow.get("amount") or 0)
                if self._cash + amount < 0:
                    raise ValueError(
                        "现金流转出后现金不能为负：日期 %s，金额 %s，当前现金 %s"
                        % (flow_date, _money_text(amount), _money_text(self._cash))
                    )
                self._cash = _money(self._cash + amount)
                self._external_cf_today = _money(self._external_cf_today + amount)
                if amount > 0:
                    self._cash_in = _money(self._cash_in + amount)
                elif amount < 0:
                    self._cash_out = _money(self._cash_out - amount)
            else:
                remain.append(flow)
        self._cash_flows = remain

    def _apply_dividends(self, day: str) -> None:
        if not self._listed:
            return
        rows = self._dividends_by_ex_date.get(day) or []
        seen = set()
        for row in rows:
            ts_code = str(row.get("ts_code") or "")
            key = (
                ts_code,
                str(row.get("end_date") or ""),
                str(row.get("ann_date") or ""),
                str(row.get("ex_date") or ""),
            )
            if key in seen:
                continue
            seen.add(key)
            qty = self._listed.get(ts_code)
            if not qty:
                continue
            stk_div = _decimal_or_none(row.get("stk_div"))
            if stk_div is not None and stk_div > 0:
                added = int((Decimal(qty) * stk_div).to_integral_value(rounding=ROUND_DOWN))
                if added > 0:
                    self._listed[ts_code] = self._listed.get(ts_code, 0) + added
                    self._corporate_actions.append(
                        {
                            "date": day,
                            "tsCode": ts_code,
                            "side": "STK_DIV",
                            "qty": added,
                            "price": "0.00",
                            "commission": "0.00",
                            "note": "",
                        }
                    )
            cash_ps = _decimal_or_none(row.get("cash_div_tax"))
            if cash_ps is None:
                cash_ps = _decimal_or_none(row.get("cash_div"))
            if cash_ps is not None and cash_ps != 0:
                cash_amount = _money(Decimal(qty) * cash_ps)
                self._cash = _money(self._cash + cash_amount)
                self._cash_div_accum = _money(self._cash_div_accum + cash_amount)
                self._corporate_actions.append(
                    {
                        "date": day,
                        "tsCode": ts_code,
                        "side": "CASH_DIV",
                        "qty": qty,
                        "cash_ps": _rate_text(cash_ps),
                        "amount": _money_text(cash_amount),
                        "price": _rate_text(cash_ps),
                        "commission": "0.00",
                        "note": "",
                    }
                )

    def _record_close(self, day: str) -> None:
        if day in self._close_recorded:
            return
        v_close = self.get_total_value()
        denom = self._v_prev + self._external_cf_today
        if denom <= 0:
            r_t = Decimal("0")
        else:
            r_t = v_close / denom - 1
        self._twr_nav = self._twr_nav * (1 + r_t)
        if self._twr_nav > self._twr_peak:
            self._twr_peak = self._twr_nav
        if self._twr_peak > 0:
            draw = (self._twr_peak - self._twr_nav) / self._twr_peak
            if draw > self._max_dd:
                self._max_dd = draw
        self._v_prev = v_close
        self._external_cf_today = Decimal("0.00")
        self._close_recorded.add(day)

    def _atexit_guard(self) -> None:
        if self._aborted or self._exported:
            return
        if self._instantiated:
            print(
                "规则分仓回测记账辅助库已经创建，但进程正常退出时没有写出回测汇总，"
                "也不是手数规则拒绝。按约定以退出码 2 结束。",
                file=sys.stderr,
            )
            sys.stdout.flush()
            sys.stderr.flush()
            os._exit(2)


def _cli_export_for_tests() -> None:
    """单测入口：不作为用户脚本公开 API。"""
    BacktestLedger().export()
