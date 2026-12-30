# 股票、指数、日历与行情库（stock-index-market）

本技能覆盖 A 股股票、指数的基本信息与区间日线，股票/指数/ETF 等资产的搜索，A 股申万行业，交易日历，以及管理员专属的行情库查询能力。

先看两条通用约定：

- 本技能目录 `/sandbox/skills` 是只读的，禁止写入、编辑或删除其中的文件，不要向 `/sandbox/skills` 写文件。
- 业务数据统一调用 `queryBusinessData`，传三个键：`capability`（能力名）、`params`（参数对象，键名严格按下文，未知键返回 `INVALID_ARGUMENT`）、`outputFileName`（输出文件名，结果写到 `/sandbox/workspace/<outputFileName>`）。

成功响应的结构如下：

```json
{
  "ok": true,
  "tool": "queryBusinessData",
  "data": {
    "capability": "stock_daily",
    "path": "/sandbox/workspace/stock_daily_600519.csv",
    "format": "csv",
    "columns": ["ts_code", "trade_date", "open", "..."],
    "row_count": 242,
    "total_row_count": 242,
    "truncated": false,
    "size_bytes": 34567,
    "preview_rows": [{"ts_code": "600519.SH", "trade_date": 1735660800000}],
    "preview_text": null,
    "meta": {"dataset_id": "...", "dataset_number": 1, "row_cap": 500000, "truncated_by_source": false}
  },
  "error": null
}
```

要点说明：

- `format` 为 `csv`（UTF-8 编码，第一行表头，之后是数据行，换行符 `\r\n`）或 `json`。
- 成功返回里只有预览，完整数据在 `data.path` 指向的 `/sandbox/workspace/...` 文件里，用 `readFile`、`grepFiles` 或 `executePython` 继续处理。
- 表格结果只在响应里给预览：`preview_rows` 最多 5 行（返回信封超过约 8 KiB 时还会进一步缩减，可能少于 5 行）；JSON 结果用 `preview_text` 给出前 2000 个字符。完整数据必须读 `data.path` 指向的文件。
- 单次结果软上限 16 MiB：CSV 超限时按整行截断，并在 `truncated`、`note`、`meta` 里标记；JSON 超限直接返回 `RESULT_TOO_LARGE`。工作区与单文件硬上限 30 MiB。
- 失败响应为 `{ok:false, tool, data:{}, error:{code, message, details, category}}`；`details.retryable` 表示这次失败是否值得重试。
- 常见错误码：`INVALID_ARGUMENT`、`NO_DATA`、`BATCH_LIMIT_EXCEEDED`、`UPSTREAM_ERROR`、`TOOL_ERROR`、`ASSET_NOT_FOUND`、`TIME_SERIES_EMPTY`、`RESULT_TOO_LARGE`（以实际返回为准）。
- 先读本文档再查询，不要凭记忆猜参数名或返回字段；需要 Python 计算时参考 `/sandbox/skills/data-assets-transfer/references/python_sandbox.md`；金融指标计算口径见 `/sandbox/skills/finance-methods/SKILL.md`。

## 何时使用

- 选股：按名称、代码片段或拼音找股票代码（`stock_search`）；按指数成分股或申万二级/三级行业筛出一批股票（`asset_search` 高级模式）。
- 选指数：按名称或代码搜指数（`index_search`）；按包含的股票反查指数；按行业或成分股条件筛 ETF。
- 查证券与指数基本信息：`stock_info`、`index_info`、`stock_sw_industry`。
- 查日线：股票区间日线（`stock_daily`）、指数区间日线（`index_daily`），可按需追加复权因子、估值、换手列。
- 查交易日历：判断某天是否交易日（`is_trading_day`），查询区间交易日数量与首尾交易日（`trading_days_summary`）。
- 查交易日汇总：用 `trading_days_summary` 获取区间交易日数量、首个交易日、最后交易日。
- 管理员查行情库：`market_db_query`，管理员专属能力，无权限时返回拒绝。

不适用本技能的场景：ETF 场内日线、ETF 复权因子、场外基金净值、可转债与 AH 比价在 `fund-share-adj` 技能；上市公司财务报表在 `financial-reports` 技能。

## 能力表

| 能力名 | 原工具名 | 用途 |
|---|---|---|
| `stock_info` | getStockInfo | 查询 A 股股票基本信息，支持单只与批量 |
| `stock_daily` | getStockDaily | 查询股票区间日线，可追加复权因子、估值、股本换手列 |
| `stock_sw_industry` | getStockSwIndustryInfo | 查询股票所属申万一、二、三级行业 |
| `stock_search` | searchStock | 按关键词搜索股票代码 |
| `index_search` | searchIndex | 按关键词搜索指数；支持高级模式按成分股条件筛选指数 |
| `index_info` | getIndexInfo | 查询指数基本信息，支持单只与批量 |
| `index_daily` | getIndexDaily | 查询指数区间日线，可追加 `pe_ttm`、`pb` |
| `asset_search` | searchAssetInfo | 统一搜索股票、ETF、指数、场外基金、美股等；支持高级模式条件筛选 |
| `trading_days_summary` | getTradingDaysSummary | 查询区间交易日数量与首尾交易日 |
| `is_trading_day` | isTradingDay | 判断单个或多个日期是否交易日 |
| `market_db_query` | queryMarketDb | 管理员专属能力，无权限时返回拒绝 |

## 参数与格式

### stock_info

| 键名 | 必填 | 类型 | 格式 | 默认值 | 可选值 | 说明 |
|---|---|---|---|---|---|---|
| tsCode | 是 | 字符串 | TuShare 交易所后缀代码，如 `000001.SZ`；批量用 `\|` 分隔或 JSON 数组，如 `["000001.SZ","600519.SH"]` | 无 | — | 股票代码；批量由内部并发执行，搜索类默认上限 3 只（可调范围 1~20），超限返回 `BATCH_LIMIT_EXCEEDED` |

输出为 JSON 文件：

- 单条：`data.ts_code`、`data.item`、`data.item_text`（`item_text` 是 `item` 的 JSON 文本）。
- `item` 为 camelCase 字段：`tsCode`、`symbol`、`name`、`area`、`industry`、`fullName`、`enName`、`cnspell`、`market`、`exchange`、`currType`、`listStatus`、`listDate`、`delistDate`、`isHs`、`actName`、`actEntType`；没有值的字段可能不出现或为 null（以实际返回为准）。
- 批量：`data.mode=batch`、`data.queries`、`data.results`（每项含 `query`、`ok`、`data`、`error`）、`data.success_count`、`data.failure_count`。
- 查询不存在的代码返回 `ASSET_NOT_FOUND`；空结果或非法参数的具体返回以实际为准。

### stock_daily

| 键名 | 必填 | 类型 | 格式 | 默认值 | 可选值 | 说明 |
|---|---|---|---|---|---|---|
| tsCode | 是 | 字符串 | TuShare 代码，如 `600519.SH`；批量用 `\|` 分隔或 JSON 数组 | 无 | — | 股票代码；批量默认上限 2 只（可调范围 1~20），超限返回 `BATCH_LIMIT_EXCEEDED` |
| startDateStr | 是 | 字符串 | 严格 `YYYYMMDD`，如 `20250101` | 无 | — | 起始日期，必须早于或等于 `endDateStr` |
| endDateStr | 是 | 字符串 | 严格 `YYYYMMDD`，如 `20251231` | 无 | — | 结束日期，不能早于 `startDateStr` |
| includeColumns | 否 | 字符串 | 逗号分隔的列名 | 空（只返回基础列） | `adj_factor`、`valuation`、`share_turnover` | 追加扩展列；只接受这三个值，传入其它值整体返回 `INVALID_ARGUMENT` |

输出说明：

- 单只查询输出 CSV：基础列为 `ts_code,trade_date,open,high,low,close,pre_close,change,pct_chg,vol,amount`，之后按 `includeColumns` 追加列（固定顺序 `adj_factor`、`valuation`、`share_turnover`）。
- `trade_date` 是 13 位毫秒时间戳；`valuation`、`share_turnover` 以原始 JSON 字符串列落盘，缺失值可能为 null；`adj_factor` 缺值也为 null。
- 批量请求返回 JSON 汇总：`data.mode=batch`、`data.ts_codes`、`data.start_date`、`data.end_date`、`data.results`（每项含 `ts_code`、`ok`、`data`、`error`）、`data.success_count`、`data.failure_count`、`data.dataset_ids`，可能附带 `dataset_id`/`manifest_id`/`manifest`。
- 常见错误：日期格式错误或 `includeColumns` 非法返回 `INVALID_ARGUMENT`；代码不存在返回 `ASSET_NOT_FOUND`；代码存在但区间内无日线返回 `TIME_SERIES_EMPTY`；内部异常返回 `TOOL_ERROR`。

### stock_sw_industry

| 键名 | 必填 | 类型 | 格式 | 默认值 | 可选值 | 说明 |
|---|---|---|---|---|---|---|
| tsCode | 是 | 字符串 | TuShare 代码，如 `000001.SZ`；批量用 `\|` 分隔或 JSON 数组 | 无 | — | 股票代码；批量默认上限 3 只，超限返回 `BATCH_LIMIT_EXCEEDED` |

输出说明：

- 业务数据为 JSON 结构：`ts_code`、`count`、`items`。`items` 每项含 `l1_code`、`l1_name`、`l2_code`、`l2_name`、`l3_code`、`l3_name`、`in_date`、`out_date`、`is_new`，其中 `in_date`/`out_date` 可为 null。
- 某只股票没有申万行业数据时，对应结果的 `items` 为空数组（不报错）。
- 统一入口会把 `items` 当表格落盘（通常是 CSV，列名以返回的 `columns` 与文件表头为准）；批量返回 `mode=batch`、`results`、`success_count`、`failure_count`。
- `l2_code`、`l3_code` 可直接作为高级查询的 `industry_code`（见 `references/advanced_market_data.md`）。

### stock_search

| 键名 | 必填 | 类型 | 格式 | 默认值 | 可选值 | 说明 |
|---|---|---|---|---|---|---|
| keyword | 是 | 字符串 | 非空，建议 2~40 字；可以是代码片段、简称、全称或拼音片段，如 `平安银行`、`000001`、`pingan`；批量用 `\|` 分隔或 JSON 数组 | 无 | — | 搜索关键词；批量默认上限 3 个，超限返回 `BATCH_LIMIT_EXCEEDED` |

输出说明：

- 业务数据为 JSON：`query`、`count`、`items`，`items` 最多 20 条，每条含 `ts_code`、`name`、`industry`。统一入口按表格落盘（通常是 CSV）。
- 没有匹配结果返回 `NO_DATA`；内部异常返回 `TOOL_ERROR`；批量返回 `mode=batch`、`results`、`success_count`、`failure_count`。
- 用户没有给出匹配词（名称、代码片段或拼音）时不要瞎猜代码，也不要默认取第一条；先按名称搜索，再从可见结果里按名称和市场选匹配项。

### index_search

| 键名 | 必填 | 类型 | 格式 | 默认值 | 可选值 | 说明 |
|---|---|---|---|---|---|---|
| keyword | 是（入口必填） | 字符串 | 关键词，如 `沪深300`；简单模式批量用 `\|` 分隔或 JSON 数组 | 无 | — | 简单模式按关键词搜索；高级模式入口也要求非空，当前实现会把它作为指数名称候选过滤词（`advancedQuery.name` 若提供则优先），高级模式请传指数名称类关键词（如 `沪深300`） |
| mode | 否 | 字符串 | 固定值 | 无（简单模式） | `advanced` | 传 `advanced` 进入高级条件模式 |
| advancedQuery | 否（高级模式必填） | 字符串 | JSON 字符串，含 `conditions` 数组（可带 `name`/`keyword`） | 无 | — | 高级条件，结构见 `references/advanced_market_data.md`；`index_search` 高级条件仅支持 `has_stock`，`asset_type` 对 `index_search` 不参与筛选 |

输出说明：

- 简单模式业务数据为 JSON：`query`、`count`、`returned`、`items`；`items` 最多 20 条，每条含 `ts_code`、`name`、`full_name`、`market`、`has_daily`（本地库存在该指数行情时 `has_daily=1`）。统一入口按表格落盘（通常是 CSV）。
- 高级模式命中行含 `ts_code`、`name`、`asset_type`、`index_code`、`index_name`、`match_conditions`。日期字段可写 `YYYYMMDD` 或字面量 `NONE`：两端都 `NONE` 取最新公告期快照，单端 `NONE` 表示该端不设边界。入口必填的 `keyword` 会参与名称候选筛选，结果通常只剩名称匹配该关键词的指数。
- 多个候选指数都符合意图时，优先选择名称匹配且 `has_daily=1` 的（不要默认取第一条）。
- 无匹配返回 `NO_DATA`；非法参数返回 `INVALID_ARGUMENT`；批量返回 `mode=batch`、`results`、`success_count`、`failure_count`。

### index_info

| 键名 | 必填 | 类型 | 格式 | 默认值 | 可选值 | 说明 |
|---|---|---|---|---|---|---|
| tsCode | 是 | 字符串 | TuShare 指数代码，如 `000300.SH`；批量用 `\|` 分隔或 JSON 数组 | 无 | — | 指数代码；批量默认上限 3 只，超限返回 `BATCH_LIMIT_EXCEEDED` |

输出说明：

- 输出为 JSON 文件：单条含 `data.ts_code`、`data.item`、`data.item_text`；常见字段有 `tsCode`、`name`、`fullname`、`market`、`publisher`、`indexType`、`category`、`baseDate`、`basePoint`、`listDate`、`weightRule`、`desc`、`expDate`（以实际返回为准）。
- 批量：`data.mode=batch`、`data.queries`、`data.results`（含 `query`、`ok`、`data`、`error`）、`success_count`、`failure_count`。
- 查不到代码返回 `ASSET_NOT_FOUND`。

### index_daily

| 键名 | 必填 | 类型 | 格式 | 默认值 | 可选值 | 说明 |
|---|---|---|---|---|---|---|
| tsCode | 是 | 字符串 | TuShare 指数代码，如 `000300.SH`；批量用 `\|` 分隔或 JSON 数组 | 无 | — | 指数代码；批量默认上限 2 只（可调范围 1~20），超限返回 `BATCH_LIMIT_EXCEEDED` |
| startDateStr | 是 | 字符串 | 严格 `YYYYMMDD` | 无 | — | 起始日期，必须早于或等于 `endDateStr` |
| endDateStr | 是 | 字符串 | 严格 `YYYYMMDD` | 无 | — | 结束日期 |
| includeColumns | 否 | 字符串 | 逗号分隔的列名 | 空（只返回基础列） | `pe_ttm`、`pb` | 追加指数估值列；只接受这两个值，传入其它值整体返回 `INVALID_ARGUMENT`；不传就不会返回这两列 |

输出说明：

- 单只查询输出 CSV：基础列与 `stock_daily` 相同（`ts_code,trade_date,open,high,low,close,pre_close,change,pct_chg,vol,amount`），之后追加 `pe_ttm`、`pb`。
- 缺失值为 null；出现缺值时业务结果可能带 `has_missing_values`、`missing_fields_summary`、`data_quality_note`（以实际返回为准）。
- 批量请求返回 JSON 汇总：`mode=batch`、`ts_codes`、`start_date`、`end_date`、`results`、`success_count`、`failure_count`、`dataset_ids` 等。
- 常见错误同 `stock_daily`：`INVALID_ARGUMENT`、`ASSET_NOT_FOUND`、`TIME_SERIES_EMPTY`、`BATCH_LIMIT_EXCEEDED`、`TOOL_ERROR`。

### asset_search

| 键名 | 必填 | 类型 | 格式 | 默认值 | 可选值 | 说明 |
|---|---|---|---|---|---|---|
| query | 是（入口必填） | 字符串 | 搜索词；简单模式支持 `\|` 分隔或 JSON 数组批量 | 无 | — | 搜索关键词；高级模式入口也要求非空（可传 `全部` 等占位字符串），原工具高级模式不使用该键，名称过滤改由 `advancedQuery.name`/`keyword` 控制 |
| assetTypes | 否 | 字符串 | 逗号或 `\|` 分隔 | `stock,etf,index,off_exchange_fund` | `stock`、`etf`、`index`、`off_exchange_fund`、`us_stock`、`us_fund`、`fx`、`crypto`（`fund`、`off_exchange` 等价于 `off_exchange_fund`） | 要搜索的资产类型 |
| marketScope | 否 | 字符串 | 单个枚举 | `cn`（返回里的 `market_scope` 为 `domestic`） | `cn`、`us`、`all`、`domestic`（`domestic` 等同 `cn`） | 市场范围 |
| mode | 否 | 字符串 | 固定值 | 无（简单模式） | `advanced` | 传 `advanced` 进入高级条件模式 |
| advancedQuery | 否（高级模式必填） | 字符串 | JSON 字符串 | 无 | — | 高级条件：`asset_type` 仅支持 `stock` 或 `etf`；`stock` 支持 `index_component`、`sw_industry_l2_component`、`sw_industry_l3_component`，`etf` 支持 `has_stock`；结构见 `references/advanced_market_data.md` |

输出说明（简单模式）：

- 业务数据为 JSON：`query`、`asset_types`、`market_scope`、`count`、`items`，部分资产失败时带 `partial_errors`（每条含 `asset_type`、`query`、`code`、`message`）；`returned` 等其它字段以实际返回为准。`items` 常见字段：`ts_code`、`name`、`asset_type`，以及 `exchange`、`index_code`、`index_name`、`etf_type`、`manager_name` 等（按资产类型返回）。统一入口按表格落盘（通常是 CSV）。
- 已知限制：
  - `us_fund` 需要 `marketScope=us` 或 `all`，否则该子类型记入 `partial_errors`（提示 `us_fund requires marketScope=us or all`）。
  - `fx`、`crypto` 不支持关键字简单搜索，会进入 `partial_errors`（提示不支持对应 assetType），不要当成无数据。
  - 股票结果 `asset_type=stock` 且 `ts_code` 以 `.US` 结尾时，后续日线要用 `exchange_asset_daily` 且 `assetType=us_stock`（该能力属于 `fund-share-adj` 技能）。
- 部分子类型失败时仍会返回已查到的 `items` 和 `partial_errors`；全部失败或全部无结果时返回 `INVALID_ARGUMENT` 或 `NO_DATA`（以实际返回为准）。批量返回 `mode=batch`、`results`、`success_count`、`failure_count`。

### trading_days_summary

| 键名 | 必填 | 类型 | 格式 | 默认值 | 可选值 | 说明 |
|---|---|---|---|---|---|---|
| startDate | 是 | 字符串 | 严格 `YYYYMMDD` | 无 | — | 区间起始日期，必须早于或等于 `endDate` |
| endDate | 是 | 字符串 | 严格 `YYYYMMDD` | 无 | — | 区间结束日期 |
| exchange | 否 | 字符串 | 交易所代码 | `SSE` | `SSE`、`SZSE`、`BSE`、`NYSE`、`NASDAQ` | 使用哪个交易所的交易日历 |

输出说明：

- 输出为 JSON 文件：`exchange`、`start_date`、`end_date`、`trading_days_count`、`first_trading_date`、`last_trading_date`、`calendar_source`（如 `alphafrog_trade_calendar`）。
- `first_trading_date`、`last_trading_date` 是 13 位毫秒时间戳；区间内没有交易日时为 0。
- `NYSE`、`NASDAQ` 的日期按纽约零点转毫秒；A 股交易所按上海时区。
- 日期格式错误或 `startDate` 晚于 `endDate` 返回 `INVALID_ARGUMENT`。

### is_trading_day

| 键名 | 必填 | 类型 | 格式 | 默认值 | 可选值 | 说明 |
|---|---|---|---|---|---|---|
| date | 是 | 字符串 | 单个 `YYYYMMDD`，或多个用 `\|` 分隔，或 JSON 数组 | 无 | — | 要判断的日期；批量默认上限 50 个（可调范围 1~100），超限返回 `BATCH_LIMIT_EXCEEDED` |
| exchange | 否 | 字符串 | 交易所代码 | `SSE` | `SSE`、`SZSE`、`BSE`、`NYSE`、`NASDAQ` | 使用哪个交易所的交易日历 |

输出说明：

- 输出为 JSON 文件。单日：`is_trading_day`、`calendar_record_found`、`calendar_source`、`exchange`、`date`。
- 批量：`mode=batch`、`dates`、`exchange`、`results`（每项含 `date`、`ok`、`data`、`error`）、`success_count`、`failure_count`。
- `calendar_record_found=false` 表示日历表里没有该日期的记录，不能直接当成休市；缺少日历记录时不得直接判为非交易日。
- 日期格式错误返回 `INVALID_ARGUMENT`；批量时个别日期失败会记在该项的 `error` 里。

### market_db_query

管理员专属能力，无权限时返回拒绝

## 输出与后续处理

- CSV 结果：`data.columns` 给出列名与顺序，`data.path` 指向 `/sandbox/workspace/...` 文件。日线基础列含义与格式见 `references/dataset_fields.md`；搜索类结果每行对应一条资产记录（字段以实际表头为准）。
- JSON 结果：`stock_info`、`index_info`、`trading_days_summary`、`is_trading_day` 等写为 JSON 文件，`data.preview_text` 是文件内容的前几千个字符，完整内容用 `readFile` 读取或 `executePython` 的 `json.load` 处理。
- 预览与完整数据：`preview_rows` 是表格前几行样本，`preview_text` 是 JSON 文本预览，都不是完整数据；`row_count` 是本次写入文件的行数，`total_row_count` 是来源总行数，`truncated` 标记是否被截断，`note` 说明截断原因，`size_bytes` 是文件大小。
- 继续处理：`meta.dataset_id` 与 `meta.dataset_number` 是本次运行的数据集标识与运行内编号，可传给 `query_dataset`（按运行内编号 `t<编号>` 引用）或 `executePython`（`dataset_ids` 传运行内编号）；也可以直接对 `data.path` 指向的工作区文件用 `readFile`、`grepFiles`、`executePython` 处理。
- 需要指标计算（收益率、年化波动、夏普、回撤、指数估值等）时，先读 `/sandbox/skills/finance-methods/SKILL.md` 对应方法说明，按统一口径计算。

## 常见坑

- 日期禁止猜测。某天是否交易日必须用 `is_trading_day`；区间交易日数量、首个/最后交易日必须用 `trading_days_summary`，不要按周末或节假日经验推断。`calendar_record_found=false` 不等于休市。
- `startDateStr`/`endDateStr` 以及日历类 `startDate`/`endDate` 严格写 `YYYYMMDD`，不能写 `2025-01-01`，也不要传毫秒时间戳；开始日期不能晚于结束日期。
- 日线里的 `trade_date` 是 13 位毫秒时间戳（不是 `YYYYMMDD` 字符串，也不是 10 位秒级时间戳），Python 转换要带 `unit="ms"`，具体写法见 `references/dataset_fields.md`。
- 缺失值是 null，不是 0。`adj_factor`、`valuation`、`share_turnover`、`pe_ttm`、`pb` 都可能为空；不要把空值填成 0 后参与计算，先用 `df.isna().sum()` 统计并说明缺失范围。
- `pe_ttm`/`pb` 只有 `index_daily` 显式传 `includeColumns` 才返回；`adj_factor`/`valuation`/`share_turnover` 只有 `stock_daily` 显式传 `includeColumns` 才返回；传了不认识的列名会整体报 `INVALID_ARGUMENT`。
- `valuation`、`share_turnover` 是 JSON 字符串列，取值前先用 `json.loads` 解析；解析失败或为空时按缺失处理。
- 查询尽量控制日期范围。单次结果软上限 16 MiB，日线区间过长会被截断或返回 `RESULT_TOO_LARGE`；需要长时间序列时按年份分批查询。
- ETF 两跳：ETF 不在 `stock_daily` 里。先用 `asset_search`（`assetTypes=etf`）或用高级模式 `has_stock` 找到 ETF 代码，再取 ETF 日线或复权数据（`exchange_asset_daily`、`etf_adj`，属于 `fund-share-adj` 技能）。
- 批量超过并行上限会返回 `BATCH_LIMIT_EXCEEDED`：搜索类默认每次 3 只/个，日线类默认 2 只，`is_trading_day` 默认 50 个日期；拆成多次调用即可，不要先调用限额查询工具。多个日期是否交易日应合并成一次批量调用。
- 批量结果可能部分成功：看 `success_count`/`failure_count`，并逐个 `results` 项的 `ok`，不要把失败项当作有数据。
- 用户只给名称或模糊描述时，先用 `stock_search`、`index_search`、`asset_search` 找候选，按名称、市场、`has_daily` 等可见字段选匹配项，不要默认取第一条，也不要凭空猜代码。
- 高级模式（`mode=advanced` + `advancedQuery`）中 `asset_type` 与条件 `type` 必须匹配，日期只能写 `YYYYMMDD` 或 `NONE`，否则返回 `INVALID_ARGUMENT`；入口仍要求必填键 `query`（或 `index_search` 的 `keyword`）非空，注意 `index_search` 的 `keyword` 会作为名称候选筛选词；细节见 `references/advanced_market_data.md`。

## 调用示例

### 示例 1：查贵州茅台 2025 年日线，并带复权因子与估值列

```json
{
  "capability": "stock_daily",
  "params": {
    "tsCode": "600519.SH",
    "startDateStr": "20250101",
    "endDateStr": "20251231",
    "includeColumns": "adj_factor,valuation"
  },
  "outputFileName": "stock_daily_600519.csv"
}
```

### 示例 2：查 2025 年 SSE 交易日汇总，并判断某天是否交易日

```json
{
  "capability": "trading_days_summary",
  "params": {"startDate": "20250101", "endDate": "20251231", "exchange": "SSE"},
  "outputFileName": "trading_days_2025_sse.json"
}
```

```json
{
  "capability": "is_trading_day",
  "params": {"date": "20250102|20250103|20251001", "exchange": "SSE"},
  "outputFileName": "is_trading_day_202501.json"
}
```

### 示例 3：先找沪深300指数，再取指数日线（含 pe_ttm、pb）

```json
{
  "capability": "asset_search",
  "params": {"query": "沪深300", "assetTypes": "index", "marketScope": "cn"},
  "outputFileName": "asset_search_hs300.csv"
}
```

从上一个结果中按名称选择代码（例如 `000300.SH`），再取日线：

```json
{
  "capability": "index_daily",
  "params": {
    "tsCode": "000300.SH",
    "startDateStr": "20250101",
    "endDateStr": "20251231",
    "includeColumns": "pe_ttm,pb"
  },
  "outputFileName": "index_daily_000300.csv"
}
```

## 参考片段

- `/sandbox/skills/stock-index-market/references/advanced_market_data.md`：高级查询的 `advancedQuery` 结构、条件类型与匹配表、日期 `NONE` 语义、ETF 两跳、并行上限、错误码与示例。
- `/sandbox/skills/stock-index-market/references/dataset_fields.md`：日线字段字典（`ts_code`、`trade_date`、`pct_chg`、`vol`、`amount` 等）、扩展列说明、Python 读取与日期转换示例。
- `/sandbox/skills/data-assets-transfer/references/python_sandbox.md`：Python 沙箱环境与数据集加载方式。
- `/sandbox/skills/finance-methods/SKILL.md`：金融指标标准算法与口径（复权收益、指数估值、换手率等）。
- `/sandbox/skills/fund-share-adj/SKILL.md`：ETF/美股/场外基金日线、复权因子与特殊品种数据的参数与口径。
