# 基金、份额与复权行情（fund-share-adj）

本技能文档及其所在目录 `/sandbox/skills/fund-share-adj` 只读，禁止写入、编辑或删除其中的文件，也不要把结果写回技能目录。

业务数据统一通过 `queryBusinessData` 调用：

- `capability`：能力名，取值见下方能力表；
- `params`：参数对象，键名严格按本文档；出现未声明的键返回 `INVALID_ARGUMENT`，必填键缺失或类型不对同样返回 `INVALID_ARGUMENT`；
- `outputFileName`：输出文件名，结果写到 `/sandbox/workspace/<outputFileName>`。文件名不能是绝对路径，不能含 `..` 或隐藏名，建议只用中文、字母、数字和 `._-`，长度不超过 120 个字符。

成功响应结构：

```json
{"ok": true, "tool": "queryBusinessData", "data": {
  "capability": "...", "path": "/sandbox/workspace/xxx.csv", "format": "csv",
  "columns": ["..."], "row_count": 240, "total_row_count": 240,
  "truncated": false, "size_bytes": 18532,
  "preview_rows": [{"列名": "值"}], "preview_text": null, "note": null,
  "meta": {"dataset_id": null, "dataset_number": null, "row_cap": null, "truncated_by_source": false}
}, "error": null}
```

- `format` 为 `csv`（UTF-8、无 BOM、首行表头加数据行、`\r\n` 换行）或 `json`（紧凑 JSON）。表格能力写 CSV，非表格能力写 JSON。
- 返回只有预览：`preview_rows` 是前几行样本（表格超过 100 行时来源侧只保留前 10 行样本，统一入口信封里 `preview_rows` 最多 5 行且字符串单元格会截断；JSON 结果给 `preview_text` 前 2000 字符）。完整数据在 `data.path` 指向的 `/sandbox/workspace/...` 文件里，用 `readFile`、`grepFiles` 或 `executePython` 继续处理。
- 单次结果软上限 16 MiB：CSV 超限按整行截断，`truncated=true`、`row_count` 为实际写入行数、`total_row_count` 为原行数，`note` 有中文提示；JSON 超限返回 `RESULT_TOO_LARGE`。工作区总量与单文件硬上限 30 MiB，超出返回 `WORKSPACE_TOO_LARGE` 或 `FILE_TOO_LARGE`。
- 失败响应为 `{"ok": false, "tool": "queryBusinessData", "data": {}, "error": {"code": "...", "message": "...", "details": {...}, "category": "..."}}`，`details.retryable` 表示可否重试。常见错误码：`INVALID_ARGUMENT`（参数非法或缺失，不要原样重试）、`NO_DATA`（区间内无数据，调整代码或日期后再试）、`CAPABILITY_DISABLED`（能力被服务端配置关闭，不要重试）、`SERVICE_UNAVAILABLE`（内部服务未就绪）、`UPSTREAM_ERROR`（上游取数失败）、`TOOL_ERROR`（其它执行错误）、`TOOL_PERMISSION_DENIED`（当前账号或运行无权限）、`TOOL_CALL_BUDGET_EXCEEDED`（本轮调用次数用完）。
- 先读本文档再查询，不要凭记忆猜参数名或字段名。需要 Python 计算参考 `/sandbox/skills/data-assets-transfer/references/python_sandbox.md`；指标口径见 `/sandbox/skills/finance-methods/SKILL.md`。

## 何时使用

- 按名称或代码搜索场外公募基金。
- 查场内资产日线：A 股股票、ETF、指数、美股、外汇、加密。
- 查场外基金净值序列（含美股基金）。
- 查 ETF 复权因子、ETF 上市份额规模。
- 查可转债日线、AH 比价等特殊品种数据。
- 不适用：上市公司财务报表看 `financial-reports`；股票/指数基本信息、交易日历、行情搜索看 `stock-index-market`。

## 能力表

| 能力名 | 原工具名 | 用途 |
|---|---|---|
| `fund_search` | `searchFund` | 按关键词搜索场外公募基金，返回代码与名称 |
| `exchange_asset_daily` | `getExchangeAssetDaily` | 场内资产日线：股票、ETF、指数、美股、外汇、加密；支持批量与高级模式 |
| `off_exchange_asset_daily` | `getOffExchangeAssetDaily` | 场外基金净值序列（含美股基金），可把整段序列写入数据集 |
| `etf_adj` | `getEtfAdj` | ETF 复权因子时序（受服务端复权开关控制） |
| `listed_asset_share_size` | `getListedAssetShareSize` | ETF 等上市资产的份额规模时序 |
| `special_asset_daily` | `getSpecialAssetDaily` | 可转债日线、AH 比价 |

## 参数与格式

### fund_search

| 键名 | 必填 | 类型 | 格式 | 默认值 | 可选值 | 说明 |
|---|---|---|---|---|---|---|
| keyword | 是 | 字符串 | 基金代码片段或名称关键词，建议长度 2~40；批量用 `\|` 分隔（如 `易方达蓝筹精选\|招商中证白酒`）或 JSON 数组字符串 | 无 | 无 | 只查场外公募基金，不查 ETF；空关键词不可用 |

- 用途：按关键词找场外公募基金，拿到 `ts_code` 和名称。ETF 请改用 `asset_search` 并传 `assetTypes=etf`。
- 结果：每条只有 `ts_code`、`name` 两个字段，单关键词最多返回 20 条。原结果是 JSON（`query`、`count`、`items`），统一入口把它写成 CSV（列 `ts_code,name`，最多 20 行）；`count` 可能大于 20，`total_row_count` 会给出总数，`meta.truncated_by_source` 标出还有更多结果。
- 批量关键词时原结果是汇总结构（`mode=batch`、`queries`、`results` 每项含 `query`/`ok`/`data`/`error`、`success_count`、`failure_count`），统一入口怎么写文件以实际返回为准；需要逐条结果时按单个关键词分别调用更稳。
- 无匹配返回 `NO_DATA`。

### exchange_asset_daily

| 键名 | 必填 | 类型 | 格式 | 默认值 | 可选值 | 说明 |
|---|---|---|---|---|---|---|
| tsCode | 是（入口必填） | 字符串 | TuShare 代码，如 `600519.SH`、`510300.SH`、`000300.SH`、`AAPL.US`、`USDCNH.FX`、`BTCUSD.CRYPTO`；批量用 `\|` 分隔或 JSON 数组 | 无 | 无 | 单个代码查单标的日线；多个代码走批量；高级模式也需传非空值（原工具高级模式不参与筛选，可传任意非空占位字符串） |
| assetType | 是（入口必填） | 字符串 | 枚举，小写 | 无 | `stock`、`etf`、`index`、`us_stock`、`fx`、`crypto` | 决定数据源与输出列；`.US` 结尾的股票必须传 `us_stock`；高级模式也需传非空值（原工具高级模式要求 advancedQuery.asset_type=stock，可传 `stock` 占位） |
| startDate | 是 | 字符串 | `YYYYMMDD` | 无 | 无 | 区间起点（含）；高级模式同样必填（入口不强制校验，但原能力缺失会返回 `INVALID_ARGUMENT`） |
| endDate | 是 | 字符串 | `YYYYMMDD` | 无 | 无 | 区间终点（含）；高级模式同样必填（入口不强制校验，但原能力缺失会返回 `INVALID_ARGUMENT`） |
| priceMode | 否 | 字符串 | 枚举，小写 | 空 | 空、`raw_ohlc`、`adjusted` | 仅 `us_stock` 可传 `adjusted`，空等同 `raw_ohlc`；其它资产只允许空或 `raw_ohlc`，传其它值返回 `INVALID_ARGUMENT` |
| mode | 否 | 字符串 | 枚举 | 空 | `advanced` | 传 `advanced` 进入高级模式 |
| advancedQuery | 否 | 字符串（JSON 对象文本） | JSON 字符串，如 `{"asset_type":"stock","conditions":[...]}` | 空 | 仅 `mode=advanced` 使用 | 高级模式的条件；JSON 非法返回 `INVALID_ARGUMENT` |

- 高级模式：`advancedQuery.asset_type` 必须为 `stock`；`conditions` 至少一项，支持 `index_component`（指数成分）、`sw_industry_l2_component`（申万二级行业成分）、`sw_industry_l3_component`（申万三级行业成分）；原工具高级模式不读取 `tsCode`/`assetType`，但统一入口会在调用前校验这两个键必填非空，因此仍需传占位值（例如 `tsCode` 传 `000300.SH`、`assetType` 传 `stock`）；`startDate`/`endDate` 是日线拉取区间，条件里的日期决定成分股快照区间。条件字段写法与示例见 `/sandbox/skills/stock-index-market/references/advanced_market_data.md`。
- 单标的日线的 CSV 表头（按 `assetType` 区分）：

| assetType | CSV 列 |
|---|---|
| `stock`、`index` | `ts_code, trade_date, open, high, low, close, pre_close, change, pct_chg, vol, amount` |
| `etf` | 基础列同上；单标的查 ETF 时若取到复权因子会在末尾追加 `adj_factor`，取不到就没有这一列，以返回的 `columns` 为准 |
| `us_stock` | `ts_code, trade_date, open, high, low, close, vol, adj_close, div_cash, split_factor` |
| `fx` | `ts_code, trade_date, open, high, low, close` |
| `crypto` | `ts_code, trade_date, open, high, low, close, volume` |

- 美股 `priceMode` 含义：`raw_ohlc`（默认）四价是未复权开高低收；`adjusted` 四价是 CRSP 调整后价格；两种模式都带 `adj_close`、`div_cash`、`split_factor`。
- `trade_date` 是 13 位毫秒时间戳，不是 `YYYYMMDD` 字符串：国内资产按 Asia/Shanghai 零点，美股按 America/New_York 零点，外汇与加密按 UTC，具体以实际返回为准。
- 批量（多个 tsCode）和高级模式返回的是汇总结果，不是单张明细表：批量含 `mode=batch`、`ts_codes`、`asset_type`、`start_date`、`end_date`、`results`（每项 `ts_code`、`ok`、`data`、`error`）、`success_count`、`failure_count`、`dataset_ids`（启用清单时可能带 `dataset_id`）；高级模式含 `mode=advanced`、`asset_type`、`row_count`、`matched_stocks`、`matched_stock_count`、`conditions_meta` 以及 `dataset_id`/`dataset_ids`/`rows`/`columns` 等。批量里每个标的的完整数据在各自的 `data` 或 dataset 中，需要逐标的算指标时优先逐个单标的调用；整体以实际返回为准。
- 单标的在数据集写入启用时整段写到工作区 CSV 并带 `meta.dataset_id`；数据集写入未启用时只返回预览（不超过 100 行给全部，超过 100 行只给前 10 行）。无数据返回 `NO_DATA`；成分股数量超过上限返回 `BATCH_LIMIT_EXCEEDED`；上游失败返回 `UPSTREAM_ERROR`。

### off_exchange_asset_daily

| 键名 | 必填 | 类型 | 格式 | 默认值 | 可选值 | 说明 |
|---|---|---|---|---|---|---|
| tsCode | 是 | 字符串 | 基金代码，如 `005827.OF`；美股基金用 `.US` 结尾或美股格式代码（如 `VTSAX`、`BRK.A.US`） | 无 | 无 | `.US` 结尾或美股格式按美国公募基金处理，其它按国内场外基金处理 |
| startDate | 是 | 字符串 | `YYYYMMDD` | 无 | 无 | 区间起点（含） |
| endDate | 是 | 字符串 | `YYYYMMDD` | 无 | 无 | 区间终点（含） |
| includeDataset | 否 | 字符串 | 布尔文本 | 空（等同 `false`） | 空、`false`、`true`（不区分大小写） | 只接受这三个值，其它值返回 `INVALID_ARGUMENT`；`true` 时尝试把整段序列写数据集 |

- 用途：查场外基金净值序列（含美股基金）；不用于 ETF 场内日线（ETF 用 `exchange_asset_daily` 且 `assetType=etf`）。
- 代码判定：`.US` 结尾，或不带 `.SH`/`.SZ`/`.OF`/`.HK`/`.FX`/`.CRYPTO` 等后缀的纯字母代码（如 `VTSAX`）按美国公募基金处理，否则按国内场外基金处理。美国基金按 America/New_York 零点解释日期，国内基金按 Asia/Shanghai 零点解释日期；美股基金代码会规范化为大写并补 `.US` 后缀。
- 默认（不传或 `false`）：原结果的 data 只有最多 20 行预览（`nav_date`、`unit_nav`、`accum_nav`、`adj_nav`；美股基金预览还带 `ts_code`），`accum_nav` 未披露时为 null 不是 0；统一入口把预览写成工作区 CSV，也只有这些行。`rows` 是整段总行数，`total_row_count` 与 `meta.truncated_by_source` 会提示还有更多数据。
- `includeDataset=true` 且数据集写入启用：把整段序列写成数据集，表头为 `ts_code,nav_date,unit_nav,accum_nav,adj_nav`；原结果返回 `dataset_id`、`dataset_ids`、`agent_run_dataset_id`（本次运行内的数据集编号）、`rows`、`preview_rows` 等，统一入口信封里 `meta.dataset_id`、`meta.dataset_number` 对应这两项，完整序列写到工作区 CSV（`data.path`）。数据集写入未启用时退回预览并在原结果里给出 `dataset_note`（提示写入未启用），以实际返回为准。
- 行序不保证，使用前按 `nav_date` 升序排序。无数据返回 `NO_DATA`；代码或日期为空/非法返回 `INVALID_ARGUMENT`（带日期格式提示）。
- 字段、时间口径与 Python 处理见 `references/fund_nav_fields.md`。

### etf_adj

| 键名 | 必填 | 类型 | 格式 | 默认值 | 可选值 | 说明 |
|---|---|---|---|---|---|---|
| tsCode | 是 | 字符串 | ETF 代码，如 `510300.SH` | 无 | 无 | 单个 ETF |
| startDate | 是 | 字符串 | `YYYYMMDD` | 无 | 无 | 区间起点（含） |
| endDate | 是 | 字符串 | `YYYYMMDD` | 无 | 无 | 区间终点（含） |

- 用途：单独取 ETF 复权因子（`adj_factor`）序列，配合收盘价计算复权收益。
- 服务端开关：`adjFactorEnabled=false` 时返回 `CAPABILITY_DISABLED`，message 为 `ETF adj factor is disabled (adjFactorEnabled=false)`，details 为 `{"adjFactorEnabled": false}`，`details.retryable=false`。这时不要重试，也不要换参数或改日期反复试，直接说明该能力当前未开启；需要复权收益时看 `exchange_asset_daily` 的 ETF 结果是否带 `adj_factor` 列。
- 当前实现返回 JSON 结构：`ts_code`、`start_date`、`end_date`、`asset_type=etf`、`rows`、`preview_rows`（最多 20 行，每行 `trade_date`、`adj_factor`）。统一入口把它写成 CSV（列 `trade_date,adj_factor`），只有前 20 行，`total_row_count` 是总行数。当前实现没有返回 `dataset_id`，拿不到整段序列；需要长区间时缩小日期区间分段查询，并通过 `total_row_count` 判断是否只拿到了预览。完整序列是否能落盘以实际返回为准。
- 无数据返回 `NO_DATA`。

### listed_asset_share_size

| 键名 | 必填 | 类型 | 格式 | 默认值 | 可选值 | 说明 |
|---|---|---|---|---|---|---|
| tsCode | 是 | 字符串 | ETF 代码，如 `510300.SH` | 无 | 无 | 单个 ETF |
| startDate | 是 | 字符串 | `YYYYMMDD` | 无 | 无 | 区间起点（含） |
| endDate | 是 | 字符串 | `YYYYMMDD` | 无 | 无 | 区间终点（含） |
| exchange | 否 | 字符串 | 大写枚举 | 空（不过滤） | `SSE`、`SZSE`、`BSE` | 其它值返回 `INVALID_ARGUMENT`；传了就按交易所过滤 |

- 用途：查 ETF 等上市资产的份额规模时序（`total_share` 总份额、`total_size` 总规模）。
- 当前实现返回 JSON 结构：`ts_code`、`start_date`、`end_date`、`asset_type=etf`、`exchange`（仅传入时回显）、`rows`、`preview_rows`（最多 20 行，每行 `trade_date`、`total_share`、`total_size`、`exchange`）。统一入口把它写成 CSV，只有前 20 行，`total_row_count` 是总行数。当前实现没有返回 `dataset_id`，完整序列以实际返回为准；长区间请分段查询。
- 传入 `exchange` 后过滤为空也返回 `NO_DATA`。

### special_asset_daily

| 键名 | 必填 | 类型 | 格式 | 默认值 | 可选值 | 说明 |
|---|---|---|---|---|---|---|
| tsCode | 是 | 字符串 | TuShare 代码 | 无 | 无 | 可转债如 `113050.SH`；AH 比价填 A 股代码如 `601318.SH` |
| assetType | 是 | 字符串 | 枚举（不区分大小写） | 无 | `cb`、`ah`；兼容别名 `convertible_bond`/`cb_daily` 归一到 `cb`，`stk_ah`/`stk_ah_comparison` 归一到 `ah` | 非法值返回 `INVALID_ARGUMENT`，details 含 `assetType` 与 `allowed=[cb, ah]` |
| startDate | 是 | 字符串 | `YYYYMMDD` | 无 | 无 | 区间起点（含） |
| endDate | 是 | 字符串 | `YYYYMMDD` | 无 | 无 | 区间终点（含） |

- 用途：只承载可转债日线和 AH 比价两类特殊品种，不用于股票、ETF、指数、场外基金的常规日线。
- `assetType=cb` 的 CSV 表头：`ts_code, trade_date, pre_close, open, high, low, close, change, pct_chg, vol, amount, premium`。`premium` 是 JSON 字符串，含 `bond_value`（纯债价值）、`bond_over_rate`（纯债溢价率）、`cb_value`（转股价值）、`cb_over_rate`（转股溢价率），溢价率是接口给出的百分比；写进 CSV 时整串带引号转义，读取后需自行解析 JSON。
- `assetType=ah` 的 CSV 表头：`ts_code, hk_code, trade_date, close, hk_close, pct_chg, hk_pct_chg, ah_comparison, ah_premium`。`hk_code` 是 H 股代码，`close` 是 A 股收盘价，`hk_close` 是 H 股收盘价，`ah_comparison` 是比价，`ah_premium` 是 A/H 溢价百分比（正值表示 A 股相对 H 股溢价）。只有 A+H 两地上市的股票才有 AH 数据，否则返回 `NO_DATA`。
- 缺失值是 null 不是 0（写进 CSV 后是空单元格，如 `premium` 缺失为空串）。
- 数据集写入启用时整段序列写数据集并返回 `dataset_id`（统一入口信封里是 `meta.dataset_id`，完整序列写到工作区 CSV）；未启用时原结果只带预览（不超过 100 行给全部，超过 100 行只给前 10 行），统一入口文件也只有这些预览行，以实际返回为准。
- 行序不保证，使用前按 `trade_date` 升序排序。无数据返回 `NO_DATA`。

## 口径与字段约定

- 复权收盘价：`adj_close = close × adj_factor`。这里 `adj_factor` 是当日累积复权因子（把分红、拆股等权益变动还原到价格上的乘数）。ETF 日线没有现成 `adj_close` 列时，用 `close` 乘同交易日 `adj_factor`；`us_stock` 输出自带 `adj_close` 列，直接使用并核对来源口径，不要重复相乘。
- ETF 复权区间收益：`复权收盘[t] / 复权收盘[t-N] - 1`，方法编号 `finance.return.etf_adj_return`，详见 `/sandbox/skills/finance-methods/references/methods/etf_adj_return.md`。
- 场外基金累计净值区间收益：`accum_nav[t] / accum_nav[t-N] - 1`，用累计净值 `accum_nav` 而不是单位净值 `unit_nav`，方法编号 `finance.return.fund_accum_nav_return`，详见 `/sandbox/skills/finance-methods/references/methods/fund_accum_nav_return.md`。
- 数据集复用命中时，结果里的 `start_date`/`end_date` 可能宽于请求窗口。做区间计算前先按请求窗口过滤并按日期升序排序，再取首尾，不要直接拿整个文件的首尾。
- 可转债日收益：`pct_chg / 100`；区间收益是区间内日收益连乘减一（`prod(1 + ret_d) - 1`），转债不做复权，方法编号 `finance.return.cb_daily_return`，详见 `cb_daily_return.md`。
- 可转债溢价率（`bond_over_rate`、`cb_over_rate`）与 AH 溢价（`ah_premium`）直接采用接口给出的百分比数值，不再乘 100 或除 100；方法编号 `finance.valuation.cb_premium`、`finance.crossover.ah_premium`，详见 `cb_premium.md`、`ah_premium.md`。
- 日期口径：`trade_date`、`nav_date` 都是 13 位毫秒时间戳。国内资产按 Asia/Shanghai 零点生成；美股日线与美股基金按 America/New_York 零点生成；外汇、加密按 UTC（以实际返回为准）。不要把它当秒级时间戳，也不要直接取前 8 位数字当日期。
- 停牌与缺数据四条规则（窗口类指标通用）：
  1. 窗口类指标按标的实际有行情的交易日取数，停牌日不计入窗口，停牌缺口要在回答里写明；
  2. 「连续 N 个交易日」指最近 N 个有行情的交易日，跨停牌段照常计算，停牌造成的间隔要在回答里说明；
  3. 问「今天」而当日没有行情（未抓到或停牌）时，改用最近一个有行情的交易日，并在回答里写明实际采用的日期；
  4. 历史窗口不足（如上市时间不够）时不产出记录，换较短窗口重试或说明无法计算。
- 缺失值为 null 不是 0（CSV 中为空单元格）；停牌缺口不填 0，也不默认当作 0 收益。
- 场外基金净值的字段字典、两种返回形态与 Python 示例见 `references/fund_nav_fields.md`。

## 输出与后续处理

- 表格能力写 CSV：UTF-8、无 BOM、首行表头加数据行、`\r\n` 换行；null 写空串，嵌套对象或数组（如 `premium` 列）写紧凑 JSON 字符串并做引号转义。非表格能力写紧凑 JSON 文件。
- 信封 `data.path` 指向 `/sandbox/workspace/<outputFileName>`，用 `readFile`（按行分页）、`grepFiles`（检索）或 `executePython`（读文件算指标）处理。读 CSV 时注意把日期列按整数读、把空单元格按缺失读，不要默认填 0。
- `meta.dataset_id` 是本次运行的运行数据集 id，`meta.dataset_number` 是运行内编号；需要 SQL 统计时可传给 `query_dataset` 的 `dataset_ids`（编号或 dataset_id），也可传给 `executePython` 的 `dataset_ids`（运行内编号）。工作区文件路径不是 dataset_id。
- 需要把结果转存为平台数据集时用 `promote_dataset`（写操作，只有用户明确要求时才调用）。
- 结果超过 16 MiB 时 CSV 会整行截断并置 `truncated=true`，此时处理 `data.path` 文件并注意 `total_row_count` 大于 `row_count`；JSON 超限返回 `RESULT_TOO_LARGE`，需缩小参数重试。

## 常见坑

- `fund_search` 只查场外公募基金，不查 ETF；ETF 走 `asset_search`（`assetTypes=etf`）拿代码，再用 `exchange_asset_daily` 查日线。
- ETF 是两跳：先搜索拿 `ts_code`，再查日线、份额或复权因子；不要拿基金搜索的结果当 ETF。
- `.US` 结尾的股票必须传 `assetType=us_stock`，不要用 `stock`（会按 A 股代码处理，查不到或报错）。
- `priceMode` 只有 `us_stock` 能选 `adjusted`；A 股、ETF、指数、外汇、加密传 `adjusted` 会返回 `INVALID_ARGUMENT`。
- `adjFactorEnabled=false` 时 `etf_adj` 直接返回 `CAPABILITY_DISABLED`（详情含 `adjFactorEnabled:false`），不要重试，也不要用别的日期反复试。
- `includeDataset` 只接受空、`false`、`true`（不区分大小写），传 `1`、`yes` 等其它值会被拒为 `INVALID_ARGUMENT`。
- `off_exchange_asset_daily` 默认只给最多 20 行预览；整段净值序列或区间收益必须传 `includeDataset=true`（且数据集写入启用），否则只有预览不能算整段收益。若返回里 `total_row_count` 大于 `row_count`，说明拿到的不是整段序列（原结果此时也会带 `dataset_note` 提示数据集写入未启用）。
- 累计净值区间收益必须用 `accum_nav`，不能用 `unit_nav` 替代：单位净值在分红日会跳降，会把分红算成亏损；也不要混用 A 类、C 类不同份额的净值。
- `accum_nav` 可能为 null（未披露），计算时跳过并在回答里说明，不要当 0。
- `off_exchange_asset_daily`、`special_asset_daily` 返回与数据集行序不保证，使用前按 `nav_date`/`trade_date` 升序排序。
- 停牌或缺失的交易日不能默认填 0 或当成 0 收益；按上面四条规则取实际有行情的交易日并在回答里写明。
- `special_asset_daily` 的 AH 只覆盖 A+H 两地上市的公司，`tsCode` 填 A 股代码；只在单地上市的股票查不到数据（`NO_DATA`）。
- 批量查询返回的是汇总结构，不是一张连续明细表；要逐标的算指标时改成单标的分别查询，避免把嵌套结构直接当行数据解析。
- 13 位毫秒时间戳转日期时必须指定时区（国内用 Asia/Shanghai，美股用 America/New_York）；用默认 UTC 转国内日期可能差一天。
- 同一组参数重复查询前先看工作区是否已有结果文件；已有可用文件时直接继续处理，避免重复消耗调用次数。

## 调用示例

以下示例展示 `queryBusinessData` 的三个参数（`capability`、`params`、`outputFileName`），调用时按工具要求传入。

1）场外基金 2024 年净值（整段序列，用于算累计净值区间收益）：

```json
{
  "capability": "off_exchange_asset_daily",
  "params": {"tsCode": "005827.OF", "startDate": "20240101", "endDate": "20241231", "includeDataset": "true"},
  "outputFileName": "fund_nav_005827_2024.csv"
}
```

读文件后按 `nav_date` 排序、跳过 `accum_nav` 为空的行，用首尾有效值算 `末值 / 首值 - 1`。如果返回只有预览（`total_row_count` 大于 `row_count`），不要用预览算整段收益。

2）沪深 300 ETF 2024 年日线（先 `asset_search` 拿代码，这里假设已知代码）：

```json
{
  "capability": "exchange_asset_daily",
  "params": {"tsCode": "510300.SH", "assetType": "etf", "startDate": "20240101", "endDate": "20241231"},
  "outputFileName": "etf_daily_510300_2024.csv"
}
```

返回列见上表；若 `columns` 末尾有 `adj_factor`，复权收益用 `close × adj_factor` 计算。

3）可转债日线与美股日线：

```json
{
  "capability": "special_asset_daily",
  "params": {"tsCode": "113050.SH", "assetType": "cb", "startDate": "20240101", "endDate": "20241231"},
  "outputFileName": "cb_daily_113050_2024.csv"
}
```

```json
{
  "capability": "exchange_asset_daily",
  "params": {"tsCode": "AAPL.US", "assetType": "us_stock", "startDate": "20240101", "endDate": "20241231", "priceMode": "raw_ohlc"},
  "outputFileName": "us_daily_AAPL_2024.csv"
}
```

## 参考片段

- `references/fund_nav_fields.md`（本技能）：场外基金净值字段字典、`nav_date` 时区口径、两种返回形态与 Python 处理示例。
- `/sandbox/skills/finance-methods/SKILL.md` 与 `references/methods/`：`etf_adj_return.md`、`fund_accum_nav_return.md`、`cb_daily_return.md`、`cb_premium.md`、`ah_premium.md`（口径与方法编号）。
- `/sandbox/skills/stock-index-market/references/advanced_market_data.md`：`exchange_asset_daily` 高级模式的 `advancedQuery` 写法与条件字段。
- `/sandbox/skills/data-assets-transfer/references/python_sandbox.md`：`executePython` 用法与读取工作区文件的注意事项。
- `/sandbox/skills/data-assets-transfer/SKILL.md`：`query_dataset`、`promote_dataset` 等数据资产能力说明。
