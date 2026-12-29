# 日线数据字段说明（dataset_fields）

本文件说明股票、指数等日线结果里常见字段的含义与格式。不同品种（A 股、指数、ETF、美股、场外基金、可转债、AH 比价）的列并不完全一样，**列名以实际 CSV 表头为准**：用 `readFile` 看前几行，或用 `executePython` 打印 `df.columns` 核对，不要凭记忆假设某一列一定存在。

本技能目录 `/sandbox/skills` 只读，不要写入、编辑或删除其中的文件。

## 基础日线字段（11 个）

`stock_daily`、`index_daily` 的基础列按以下顺序排列：

| 字段 | 类型 | 含义 | 格式 / 注意 |
|---|---|---|---|
| `ts_code` | 字符串 | 资产代码（股票、指数的唯一标识） | 交易所后缀代码，如 `000300.SH`、`600519.SH`、`000001.SZ`；美股代码可能以 `.US` 结尾（以实际返回为准） |
| `trade_date` | 整数（long） | 交易日期 | 13 位毫秒时间戳整数，按 Asia/Shanghai 零点生成；不是 `YYYYMMDD` 字符串，也不是 10 位秒级时间戳 |
| `open` | 浮点 | 当日开盘价 | 十进制数值 |
| `high` | 浮点 | 当日最高价 | 十进制数值 |
| `low` | 浮点 | 当日最低价 | 十进制数值 |
| `close` | 浮点 | 当日收盘价 | 十进制数值 |
| `pre_close` | 浮点 | 前一交易日收盘价 | 十进制数值 |
| `change` | 浮点 | 绝对涨跌额 | 当日收盘价减前收盘价（`close - pre_close`） |
| `pct_chg` | 浮点 | 涨跌幅百分比 | 百分比数值，`1.23` 表示 `1.23%`，不是 `0.0123` |
| `vol` | 浮点 | 成交量 | 原始成交量数值，单位依数据源定义 |
| `amount` | 浮点 | 成交额 | 原始成交额数值，单位依数据源定义 |

补充说明：

- 缺失值写为 null（CSV 里表现为空单元格或 `null` 文本，读入后是 `NaN`/`None`）；缺失值不是 0，也不要用 0 代替。
- `trade_date` 的时区口径：A 股与指数日线按 Asia/Shanghai 零点生成；不同市场的数据以实际返回为准。
- `pct_chg` 已经是百分比，做展示或计算时要留意不要再次乘 100。
- `vol`、`amount` 的计量单位（手、股、元、千元等）依数据源定义，需要精确单位时先核对来源或口径说明，不要凭空换算。

## 扩展列

### 股票日线可选列（`stock_daily` 的 `includeColumns`）

只有显式传 `includeColumns` 时才会追加以下列，不传则只返回基础 11 列；列顺序固定为 `adj_factor`、`valuation`、`share_turnover`：

| 字段 | 类型 | 含义 | 注意 |
|---|---|---|---|
| `adj_factor` | 浮点 | 复权因子 | 缺失时为 null；复权价按 `未复权价 × adj_factor` 计算，具体口径见 `/sandbox/skills/finance-methods/SKILL.md` |
| `valuation` | 字符串（JSON） | 估值指标 | 原始 JSON 字符串列，常见键为市盈率、市净率、市值等；缺值为 null；使用前用 `json.loads` 解析，键名以实际返回为准 |
| `share_turnover` | 字符串（JSON） | 股本与换手指标 | 原始 JSON 字符串列，常见键为流通市值、换手率等；缺值为 null；使用前用 `json.loads` 解析，键名以实际返回为准 |

### 指数日线可选列（`index_daily` 的 `includeColumns`）

| 字段 | 类型 | 含义 | 注意 |
|---|---|---|---|
| `pe_ttm` | 浮点 | 滚动市盈率 | 只有传 `includeColumns=pe_ttm` 才返回；缺失为 null |
| `pb` | 浮点 | 市净率 | 只有传 `includeColumns=pb` 才返回；缺失为 null |

- `index_daily` 不传 `includeColumns` 时不会返回 `pe_ttm`/`pb`。
- 部分交易日可能缺估值数据，业务结果可能带 `has_missing_values`、`missing_fields_summary`、`data_quality_note`（以实际返回为准）；缺值按 null 处理，不要当 0。
- 指数估值口径见 `finance-methods` 的指数估值相关方法说明。

### 美股日线列

`exchange_asset_daily` 的 `assetType=us_stock`（属于 `fund-share-adj` 技能）日线常见列为：

`ts_code, trade_date, open, high, low, close, vol, adj_close, div_cash, split_factor`

- `priceMode=raw_ohlc`（默认）时四价是未复权价；`priceMode=adjusted` 时四价是复权价；两种模式都会返回 `adj_close`、`div_cash`、`split_factor`（细节以实际返回为准）。
- 列与参数说明见 `/sandbox/skills/fund-share-adj/SKILL.md`。

### 场外基金与美股基金净值列

场外基金净值（`off_exchange_asset_daily`）常见列为：

`ts_code, nav_date, unit_nav, accum_nav, adj_nav`

- 字段含义、净值口径与收益计算方法见 `/sandbox/skills/fund-share-adj/references/fund_nav_fields.md` 和 `finance-methods` 的基金累计净值收益方法。
- `nav_date` 也是 13 位毫秒时间戳；查询起止日期按市场时区零点转换为毫秒（美股基金按 `America/New_York` 零点），`nav_date` 自身返回的时区以实际返回为准。
- 估值缺失或未披露时对应列为 null。

### 可转债与 AH 比价列（`special_asset_daily`）

- 可转债日线（`assetType=cb`）常见列：`ts_code, trade_date, pre_close, open, high, low, close, change, pct_chg, vol, amount, premium`。其中 `premium` 是可转债溢价相关的 JSON 字符串列，缺值为 null；口径见 `finance-methods` 的可转债溢价方法。
- AH 比价（`assetType=ah`）常见列：`ts_code, hk_code, trade_date, close, hk_close, pct_chg, hk_pct_chg, ah_comparison, ah_premium`。`ah_comparison`、`ah_premium` 是数值列，可为 null；口径见 `finance-methods` 的 AH 溢价方法。
- 这些能力属于 `fund-share-adj` 技能，参数见 `/sandbox/skills/fund-share-adj/SKILL.md`。

### ETF 复权相关列

- ETF 与场内资产的复权因子通常来自 `etf_adj`（属于 `fund-share-adj` 技能），列名与日期口径以实际返回为准。
- 复权收益口径为 `adj_close = close × adj_factor`（停牌、缺失值处理见 `finance-methods` 的 ETF 复权收益方法）。

## Python 读取与日期转换示例

在 `executePython` 中处理工作区 CSV 的最小示例：

```python
import pandas as pd

df = pd.read_csv("/sandbox/workspace/stock_daily_600519.csv")
print(df.columns.tolist())

# trade_date 是 13 位毫秒时间戳：必须带 unit="ms"，再转到上海时区
df["trade_date"] = pd.to_datetime(df["trade_date"], unit="ms", utc=True).dt.tz_convert("Asia/Shanghai")
df = df.sort_values("trade_date").reset_index(drop=True)
print(df.head())
```

注意事项：

- 不要对大整数时间戳直接写 `pd.to_datetime(df["trade_date"])`，否则会被当成纳秒时间戳，得到完全错误的日期。
- 不要用字符串截取或手工加减 8 小时来猜日期；需要本地日期时用 `dt.date` 或 `dt.strftime("%Y%m%d")`。
- 先确认表头列名再做计算；对表头不熟悉时先 `print(df.columns.tolist())` 或 `df.dtypes`。
- 如果数据在 JSON 文件里，用 `json.load` 读取后按字段构造 DataFrame，不要硬套 `pd.read_csv`。

## 缺失值检查与处理

```python
missing = df.isna().sum()
print(missing[missing > 0])
```

- 先统计每列缺失数量，再决定处理方式；缺失可能来自停牌、新上市、未回填或数据源本身，不要直接填 0。
- 缺失值可能成段出现；计算收益率、波动率前确认有效样本数，并在结论里说明缺失范围。
- 对 JSON 字符串列（`valuation`、`share_turnover`、`premium`），先判断是否为空或 null，再解析：

```python
import json

def parse_json_cell(value):
    if value is None or (isinstance(value, float) and pd.isna(value)):
        return None
    if isinstance(value, str):
        text = value.strip()
        if not text or text.lower() == "null":
            return None
        return json.loads(text)
    return value

parsed = df["valuation"].map(parse_json_cell)
```

- 若某个 JSON 列解析失败，先查看原始单元格内容，确认是否导出了带引号或转义的内容，不要静默丢弃整列。

## 复权收益用法

股票与 ETF 的复权价按 `复权价 = 未复权价 × adj_factor` 计算。以 ETF 为例，先拿到日线 `close` 与对应日期的 `adj_factor`，按交易日对齐后再计算复权收益：

```python
# 前提：daily 含 ts_code、trade_date、close；adj 含 trade_date、adj_factor
# ETF 复权因子的取数方式见 /sandbox/skills/fund-share-adj/SKILL.md
merged = daily.merge(adj[["trade_date", "adj_factor"]], on="trade_date", how="left")
merged["adj_close"] = merged["close"] * merged["adj_factor"]
merged = merged.sort_values("trade_date").reset_index(drop=True)

# 复权区间收益示例：首尾 adj_close 比值减 1
merged["adj_return"] = merged["adj_close"].pct_change()
```

- `adj_factor` 缺失时复权价也是缺失，不要用 1 或 0 补；`adj_factor` 的日期要与日线交易日一致。
- 收益率、年化波动、夏普、最大回撤、指数估值等标准算法与默认参数见 `/sandbox/skills/finance-methods/SKILL.md` 及对应方法说明。
- 停牌、缺数据、复权口径的常见出错排查顺序，见 `finance-methods` 的排查指引。

## 列名核对提醒

- 所有列名以实际 CSV 表头为准；本文件列的是常见列，搜索类、高级条件类、基金类结果可能带额外列（例如 `asset_type`、`index_code`、`index_name`、`match_conditions` 等）。
- 拿到新结果时，先看 `readFile` 的前几行或 `data.columns`，再用 `df.columns` 复核；不要凭记忆写列名。
- `valuation`、`share_turnover` 这类 JSON 列的内部键名可能随数据回填情况变化，以实际返回为准。
