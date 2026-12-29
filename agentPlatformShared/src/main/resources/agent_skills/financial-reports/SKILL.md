# 上市公司财务报表（financial-reports）

本技能文档及其所在目录 `/sandbox/skills/financial-reports` 只读，禁止写入、编辑或删除其中的文件。业务数据统一通过 `queryBusinessData` 调用：`capability` 填能力名（见能力表），`params` 是参数对象（键名严格按本文档，未知键返回 `INVALID_ARGUMENT`），`outputFileName` 是输出文件名（结果写到 `/sandbox/workspace/<outputFileName>`，不能是绝对路径或含 `..`）。

成功响应：`{ok:true, tool, data:{capability, path, format, columns, row_count, total_row_count, truncated, size_bytes, preview_rows, preview_text, meta:{dataset_id, dataset_number, row_cap, truncated_by_source, ...}}}`。`format` 为 `csv`（UTF-8、表头加数据行、`\r\n`）或 `json`；本技能写 CSV。返回只有预览（`preview_rows` 最多 5 行样本，表格超过 100 行时来源侧只保留前 10 行样本），完整数据在 `data.path` 指向的 `/sandbox/workspace/...` 文件，用 `readFile`、`grepFiles` 或 `executePython` 继续处理。

单次结果软上限 16 MiB：CSV 超限按整行截断并置 `truncated=true`（`row_count` 为写入行数、`total_row_count` 为原行数，`note` 有提示）；JSON 超限返回 `RESULT_TOO_LARGE`。工作区总量与单文件硬上限 30 MiB，超出返回 `WORKSPACE_TOO_LARGE` 或 `FILE_TOO_LARGE`。

失败响应：`{ok:false, tool, data:{}, error:{code, message, details, category}}`，`details.retryable` 表示可否重试。常见错误码：`INVALID_ARGUMENT`（参数缺失或非法，不要原样重试）、`NO_DATA`（区间内无数据，调整区间或报告期后再试）、`CAPABILITY_DISABLED`、`SERVICE_UNAVAILABLE`、`UPSTREAM_ERROR`、`TOOL_ERROR`、`TOOL_PERMISSION_DENIED`、`TOOL_CALL_BUDGET_EXCEEDED`。先读本文档再查询，不要凭记忆猜参数或字段；需要 Python 计算参考 `/sandbox/skills/data-assets-transfer/references/python_sandbox.md`；指标口径见 `/sandbox/skills/finance-methods/SKILL.md`。

## 何时使用

- 查上市公司利润表、资产负债表、现金流量表。
- 查业绩快报（`express`）。
- 查财务指标（`fina_indicator`：盈利、每股、资本现金流、增长等）。
- 查券商盈利预测（`report_rc`：评级、目标价、预测 EPS/PE 等）。
- 不适用：公告原文检索用 `announcement-research-news`；股票基本信息、日线估值用 `stock-index-market`。

## 能力表

| 能力名 | 原工具名 | 用途 |
|---|---|---|
| `financial_report` | `getFinancialReport` | 按股票代码、报告类型与报告期区间查询上市公司财务数据 |

## 参数与格式

| 键名 | 必填 | 类型 | 格式 | 默认值 | 可选值 | 说明 |
|---|---|---|---|---|---|---|
| tsCode | 是 | 字符串 | 单个股票代码，TuShare 格式，如 `600519.SH` | 无 | 无 | 只支持单个代码，不支持 `\|` 批量 |
| reportType | 是 | 字符串 | 枚举，小写 | 无 | `income`、`balancesheet`、`cashflow`、`express`、`fina_indicator`、`report_rc` | 非法值或空返回 `INVALID_ARGUMENT` |
| startPeriod | 是 | 字符串 | `YYYYMMDD` | 无 | 无 | 过滤起点（含）；财报类过滤报告期 `end_date`，`report_rc` 过滤券商研报发布日 `report_date` |
| endPeriod | 是 | 字符串 | `YYYYMMDD` | 无 | 无 | 过滤终点（含） |

- 四个参数缺一不可。
- **禁止使用 `period`、`date`、`year`、`month`、`quarter` 等替代参数**：它们会被当作未知参数返回 `INVALID_ARGUMENT`。
- `reportType` 必须是上面六个英文枚举之一；拼错、用中文（如「利润表」）或传别的值返回 `INVALID_ARGUMENT`。

报告期对齐速查（`startPeriod` ~ `endPeriod`）：

| 报告 | startPeriod | endPeriod |
|---|---|---|
| 2024 年报 | `20240101` | `20241231` |
| 2024 半年报 | `20240101` | `20240630` |
| 2024 一季报 | `20240101` | `20240331` |
| 2024 三季报 | `20240101` | `20240930` |

区间内包含多个报告期的记录时（例如年报区间会带出一季报、半年报、三季报），按返回的 `end_date` 区分；只要某一期时按 `end_date` 自行筛选，或把起止日期收窄到该报告期（以实际返回为准）。`report_rc` 的区间过滤的是研报发布日 `report_date`，不是报告期末日。

六种 `reportType` 的 CSV 列（按顺序）：

| reportType | 中文 | CSV 列 |
|---|---|---|
| `income` | 利润表 | `ts_code, end_date, report_type, total_revenue, revenue, n_income, n_income_attr_p, basic_eps, ebit, ebitda, rd_exp` |
| `balancesheet` | 资产负债表 | `ts_code, end_date, report_type, total_assets, total_liab, total_cur_assets, total_cur_liab, total_hldr_eqy_exc_min_int, money_cap, inventories, lt_borr, st_borr` |
| `cashflow` | 现金流量表 | `ts_code, end_date, report_type, n_cashflow_act, n_cashflow_inv_act, n_cash_flows_fnc_act, free_cashflow, c_fr_sale_sg` |
| `express` | 业绩快报 | `ts_code, end_date, ann_date, revenue, operate_profit, n_income, total_assets, total_hldr_eqy_exc_min_int, diluted_eps, diluted_roe, yoy_net_profit, yoy_sales, perf_summary` |
| `fina_indicator` | 财务指标 | `ts_code, end_date, ann_date, profitability, per_share, capital_cash, growth, extended` |
| `report_rc` | 券商盈利预测 | `ts_code, name, report_date, org_name, author_name, quarter, rating, eps, np, pe, tp, max_price, min_price, roe, rd, ev_ebitda, op_rt, op_pr, report_title, classify` |

各类型要点：

- `income`、`balancesheet`、`cashflow`：报告期累计口径（例如三季报是前三季度累计，不是单季度数据）；跨年同比用同一报告期（如 2024 年报对 2023 年报），不要拿年报和季报比；单季度数据需自行用累计值相减并说明口径。
- `express`：业绩快报，`ann_date` 是公告日期，`yoy_net_profit`、`yoy_sales` 为快报给出的同比字段，`perf_summary` 为业绩摘要文本。
- `fina_indicator`：后五列 `profitability`（盈利与回报）、`per_share`（每股）、`capital_cash`（营运偿债现金流与资本结构）、`growth`（增长）、`extended`（未分类）都是原始 JSON 字符串，键名沿用 TuShare 字段名，指标值以字符串形式给出，缺键表示该项无数据；日期过滤的是报告期 `end_date`。
- `report_rc`：按券商研报发布日 `report_date` 过滤，不是报告期末日；`quarter` 是预测期，数值字段（`eps`、`np`、`pe`、`tp`、`max_price`、`min_price`、`roe`、`rd`、`ev_ebitda`、`op_rt`、`op_pr`）券商未给出时为 null 不是 0；接口不保证行序。

常用字段含义（细节与单位以实际返回为准）：

- `income`：`total_revenue` 营业总收入、`revenue` 营业收入、`n_income` 净利润、`n_income_attr_p` 归母净利润、`basic_eps` 基本每股收益、`ebit` 息税前利润、`ebitda` 息税折旧摊销前利润、`rd_exp` 研发费用。
- `balancesheet`：`total_assets` 总资产、`total_liab` 总负债、`total_cur_assets` 流动资产合计、`total_cur_liab` 流动负债合计、`total_hldr_eqy_exc_min_int` 归母股东权益、`money_cap` 货币资金、`inventories` 存货、`lt_borr` 长期借款、`st_borr` 短期借款。
- `cashflow`：`n_cashflow_act` 经营活动现金流量净额、`n_cashflow_inv_act` 投资活动现金流量净额、`n_cash_flows_fnc_act` 筹资活动现金流量净额、`free_cashflow` 自由现金流、`c_fr_sale_sg` 销售商品、提供劳务收到的现金。
- `express`：`revenue` 营业收入、`operate_profit` 营业利润、`n_income` 净利润、`diluted_eps` 稀释每股收益、`diluted_roe` 加权平均净资产收益率（稀释）、`yoy_net_profit` 净利润同比、`yoy_sales` 营业收入同比。
- `report_rc`：`org_name` 机构、`author_name` 分析师、`rating` 评级、`quarter` 预测期、`tp` 目标价、`eps` 预测每股收益、`np` 预测净利润、`pe` 预测市盈率、`report_title` 研报标题。

跨年同比的常规做法：用同一 `reportType`、同一报告期分别查本期和上期（如 2024 年报与 2023 年报都取 `end_date` 为 `20241231` 与 `20231231` 的行），按 `end_date` 对齐后算 `本期/上期 - 1`；上期缺失或为 0 时不计算同比并在回答中说明。单季度数据用同一年的累计值相减（如三季报累计减半年报累计），并在回答里注明算法。

## 输出与后续处理

- 结果写成工作区 CSV（`format=csv`），列顺序见上表或信封 `data.columns`；`row_count` 是写入行数，`total_row_count` 是完整结果行数。
- 数据集写入启用时返回 `meta.dataset_id`、`meta.dataset_number`（原工具结果里也有 `dataset_id`/`dataset_ids`，以实际返回为准）。后续可用 `query_dataset`（`dataset_ids` 传运行内编号或 dataset_id）做 SQL 统计，也可用 `executePython` 直接读工作区 CSV 继续计算。
- 返回体只有预览，不要凭 `preview_rows` 下结论；用 `readFile`、`grepFiles` 或 `executePython` 读完整文件。
- 一次查询只对应一个股票、一个 `reportType`、一段区间；需要多只股票时分别调用，各有自己的 `outputFileName`，不要把多个代码拼进 `tsCode`。
- 计算财务指标口径参考 `/sandbox/skills/finance-methods/SKILL.md`：如杜邦 ROE 见 `references/methods/dupont_roe.md`，PE/PB、股息率、PEG 见 `price_to_book.md`、`rolling_pe.md`、`dividend_yield.md`、`forward_pe_peg.md`。

## 常见坑

- 排查顺序先看错误码：`INVALID_ARGUMENT` 先核对四个参数、枚举值与日期格式；`NO_DATA` 再确认代码、报告期与区间。
- 四个必填参数缺一不可：`tsCode`、`reportType`、`startPeriod`、`endPeriod`；缺任何一个都会被拒为 `INVALID_ARGUMENT`。
- 日期用 `YYYYMMDD` 字符串，不要写 `2024-12-31`、年份或季度。
- `reportType` 拼错、用了中文或非法值返回 `INVALID_ARGUMENT`，按上表六个枚举逐个核对。
- 不要使用 `period`、`date`、`year`、`month`、`quarter` 等替代参数，会被当未知参数拒绝。
- 区间无数据返回 `NO_DATA`：先扩大区间、确认报告期或换 `reportType`，再检查代码是否写对。
- `fina_indicator` 的五个分类列是 JSON 字符串，必须自行 `json.loads` 后再取数值；缺键表示没有该项，不是 0。
- `report_rc` 按研报发布日过滤、缺失是 null；预测市盈率/PEG 计算把缺失当作缺失，不要填 0；接口不保证行序，按机构与预测期排序后再配对（见 `forward_pe_peg.md`）。
- `income`/`balancesheet`/`cashflow` 是累计口径，不能直接当单季度；跨年比较用同一报告期。
- 数值缺失在 CSV 中是空字符串，读入后按缺失处理，不要 `fillna(0)`。
- 同一组参数重复查询前先看工作区是否已有结果文件；已有可用文件时直接继续分析，避免重复消耗调用次数。

## 调用示例

以下示例展示 `queryBusinessData` 的三个参数（`capability`、`params`、`outputFileName`），调用时按工具要求传入。

1）查 2024 年年报利润表：

```json
{
  "capability": "financial_report",
  "params": {"tsCode": "600519.SH", "reportType": "income", "startPeriod": "20240101", "endPeriod": "20241231"},
  "outputFileName": "financial_income_600519_2024.csv"
}
```

2）查 2024 年各报告期财务指标：

```json
{
  "capability": "financial_report",
  "params": {"tsCode": "600519.SH", "reportType": "fina_indicator", "startPeriod": "20240101", "endPeriod": "20241231"},
  "outputFileName": "financial_indicator_600519_2024.csv"
}
```

拿到文件后用 `executePython` 读 CSV：按 `end_date` 区分报告期，财务指标五列用 `json.loads` 解析；需要跨年同比时用同一报告期的另一年数据再查一次。

补充用法：

- 查券商盈利预测：`reportType` 传 `report_rc`，`startPeriod`/`endPeriod` 填研报发布日区间（例如近一年），得到多机构、多预测期的行后按机构与预测期排序，再计算预测市盈率或 PEG。
- 查业绩快报：`reportType` 传 `express`，区间按报告期填，用 `end_date` 区分报告期、`ann_date` 区分公告时间。

## 参考片段

- 本技能没有额外 references 文件，六种 `reportType` 的列名都写在上面。
- 方法口径：`/sandbox/skills/finance-methods/SKILL.md` 与 `/sandbox/skills/finance-methods/references/methods/`（如 `dupont_roe.md`、`price_to_book.md`、`rolling_pe.md`、`dividend_yield.md`、`forward_pe_peg.md`）。
- 数据处理与 Python 沙箱：`/sandbox/skills/data-assets-transfer/references/python_sandbox.md`。
- 数据集查询与转存：`/sandbox/skills/data-assets-transfer/SKILL.md`（`query_dataset`、`promote_dataset`）。
