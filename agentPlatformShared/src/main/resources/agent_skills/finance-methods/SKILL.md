# 金融指标计算方法（finance-methods）

本技能提供平台约定的金融指标标准方法、口径、默认参数，以及方法匹配与多轮出错排查指引。具体计算由 `executePython` 等工具完成，本技能负责告诉你怎么算、按什么口径算。

## 只读与统一调用约定

- 技能目录 `/sandbox/skills` 只读：禁止写入、编辑或删除其中的任何文件。要保存中间结果，只能写到 `/sandbox/workspace/...`。
- 业务数据统一调用 `queryBusinessData`，三个参数：
  - `capability`：能力名。本技能为 `resolve_finance_methods`、`load_tool_guide`。
  - `params`：参数对象。键名严格按本文档；未知键返回 `INVALID_ARGUMENT`，必填缺失或类型不符也返回 `INVALID_ARGUMENT`。
  - `outputFileName`：输出文件名，写到 `/sandbox/workspace/<outputFileName>`；同名文件会被覆盖。只能传工作区相对文件名，不要传绝对路径或指向 `/sandbox/skills` 的路径。
- 成功响应结构：

  `{ok:true, tool, data:{capability, path, format, columns, row_count, total_row_count, truncated, size_bytes, preview_rows, preview_text, meta:{dataset_id, dataset_number, row_cap, truncated_by_source, ...}}}`

  - `format` 为 `csv` 或 `json`。CSV 是 UTF-8，首行表头加数据行，`\r\n` 换行；JSON 写紧凑 JSON。
  - 响应只带预览：`preview_rows` 最多前几行；`preview_text` 是 JSON 文件前约 2000 字符。完整内容在 `data.path` 指向的 `/sandbox/workspace/...` 文件里，用 `readFile`、`grepFiles` 或 `executePython` 继续处理。
  - 单次结果软上限 16 MiB：CSV 超限按整行截断并标记 `truncated=true`；JSON 超限不写文件，返回 `RESULT_TOO_LARGE`。工作区总量与单文件硬上限 30 MiB。
- 失败响应结构：

  `{ok:false, tool, data:{}, error:{code, message, details, category}}`

  `details.retryable` 表示这次失败是否可以重试。常见错误码：`INVALID_ARGUMENT`、`CAPABILITY_DISABLED`、`SOURCE_NOT_ALLOWED`、`NO_DATA`、`NO_MATCH`、`INVALID_TOPIC`、`UPSTREAM_ERROR`、`HTTP_ERROR`、`TOOL_ERROR`。
- 先读文档再查询或计算，不凭记忆猜参数、字段名或公式。需要 Python 代码规范时，参考 `/sandbox/skills/data-assets-transfer/references/python_sandbox.md` 和 `/sandbox/skills/data-assets-transfer/references/execute_python_tips.md`。

## 何时使用

- 用户问某个指标的计算方法、口径或默认参数，例如年化波动率怎么算、夏普比率无风险利率怎么折算、最大回撤和 Calmar 的公式、移动平均的 EMA 种子怎么取。
- 需要按平台标准方法模板计算指标，避免自己另起口径。
- 多轮计算出错或结果与预期不一致，需要按症状排查（列名、日期格式、缺失值、停牌、复权、口径）。
- 需要用自然语言匹配平台已收录的标准方法（`resolve_finance_methods`），或确认某个问题是否有标准方法覆盖。
- 注意：`resolve_finance_methods` 只做只读匹配与建议，不执行计算、不授予权限、不阻止自定义计算；取数用其它领域能力，计算用 `executePython`。

## 能力表

| 能力名 | 原工具名 | 用途 |
|---|---|---|
| `resolve_finance_methods` | `resolveFinanceMethods` | 用自然语言匹配平台已收录的标准方法，返回建议卡；只做建议，不执行计算 |
| `load_tool_guide` | `loadToolGuide` | 按主题加载指南片段；技能形态下可能未装配，返回 `CAPABILITY_DISABLED` 时直接读本技能文档 |

## 标准方法清单

方法说明位于 `/sandbox/skills/finance-methods/references/methods/<文件名>`。完整定义、反例与来源讨论以该文件为准；下表是一句话摘要。

| methodId | 中文名 | 一句话定义 | 文件名 |
|---|---|---|---|
| `finance.crossover.ah_premium` | AH溢价 | 直接采用 AH 比价接口的溢价率（A/H）% 数值，接口已按当日汇率折算；无值不输出记录 | `ah_premium.md` |
| `finance.risk.annualized_volatility` | 年化波动率 | 周期收益率样本标准差（ddof=1）乘以 `sqrt(periodsPerYear)`；`periodsPerYear` 必填，`window` 可选（缺省全样本）；`returns` 序列长度至少 2 | `annualized_volatility.md` |
| `finance.growth.cagr` | 复合年均增长率 | `(期末值 / 期初值)^(1 / periods) - 1`；起止值非正时拒绝计算；期数由调用方按数据频率换算 | `cagr.md` |
| `finance.return.cb_daily_return` | 可转债日收益与区间收益 | 日收益 = `pct_chg / 100`，区间收益 = `prod(1 + 日收益) - 1`；双输出（最后有值日收益与区间收益）；转债无复权因子；缺值跳过并计入警告 | `cb_daily_return.md` |
| `finance.valuation.cb_premium` | 可转债转股与纯债溢价率 | 直接采用 `cb_over_rate`、`bond_over_rate` 百分比数值；无值的键不输出 | `cb_premium.md` |
| `finance.valuation.dividend_yield` | 股息率 | 直接采用 `dv_ttm` 百分比数值（不再乘 100）；无值不输出记录 | `dividend_yield.md` |
| `finance.risk.drawdown_sortino_calmar` | 最大回撤与Sortino与Calmar | 最大回撤取区间内相对历史峰值的最大跌幅（非正值）；Sortino 只对负超额收益取样本标准差（ddof=1）并年化；Calmar = 区间复合收益 ÷ 绝对最大回撤；不足 2 个负超额不输出 Sortino，最大回撤为 0 不输出 Calmar | `drawdown_sortino_calmar.md` |
| `finance.quality.dupont_roe` | 扣非净资产收益率与杜邦分解 | `roe_dt` 与净利率 × 总资产周转率 × 权益乘数互相核对；相对偏差不超过 5% 或绝对偏差不超过 0.5 个百分点视为一致 | `dupont_roe.md` |
| `finance.return.etf_adj_return` | ETF复权区间收益 | 复权收盘 = `close × adj_factor`，区间收益 = 末值 / 初值 - 1；`window` 可选；缺因子日与无行情日分开跳过 | `etf_adj_return.md` |
| `finance.forecast.forward_pe_peg` | 预测市盈率与PEG | 基于 `report_rc` 按机构分组、相邻预测期配对；`g = 本期 / 上期 - 1`（本期与上期每股收益），`PEG = 预测市盈率 / (g × 100)`；跨机构取中位数；null 不当作 0 | `forward_pe_peg.md` |
| `finance.valuation.free_float_turnover` | 自由流通换手率 | 直接采用 `turnover_rate_f` 百分比数值 | `free_float_turnover.md` |
| `finance.return.fund_accum_nav_return` | 公募累计净值区间收益 | 用累计净值 `accum_nav`（不是单位净值）计算末值 / 初值 - 1；`window` 可选；未披露净值日（null）跳过并计入警告 | `fund_accum_nav_return.md` |
| `finance.valuation.index_pe_pb` | 指数滚动市盈率与市净率 | 直接采用指数每日指标的 `pe_ttm`、`pb`（经指数日线估值列取得）；无值的键不输出，非正的 `pb` 只省略 `pb` | `index_pe_pb.md` |
| `finance.trend.moving_average` | 移动平均线 | 最近 N 个有效日的 SMA；EMA 以首个 N 日均值为种子、按 α = 2/(N+1) 迭代到最新值；`window` 必填且不小于 2；`adjFactors` 可选 | `moving_average.md` |
| `finance.momentum.price_momentum` | 价格动量 | N 日窗口两端复权收盘比较：`ret = adj_close[t] / adj_close[t-N] - 1`；`window` 枚举 63/126/252；`adjFactors` 可选 | `price_momentum.md` |
| `finance.valuation.price_to_book` | 市净率 | 直接采用每日指标 `pb`；无值或不大于 0 时不输出记录 | `price_to_book.md` |
| `finance.valuation.rolling_pe` | 滚动市盈率与历史分位 | 最后一个有效 `pe_ttm` 为滚动市盈率，E/P = 1/PE；历史分位为窗口内有值日中不高于当前值的占比（含当日）；当前亏损或不大于 0 时只输出市盈率，不输出 E/P 与分位；`window` 可选 | `rolling_pe.md` |
| `finance.risk.sharpe_ratio` | 夏普比率 | 平均超额收益 ÷ 样本标准差 × `sqrt(periodsPerYear)`；缺省规范路径为算术平均、`ddof=1`、年化无风险利率按 `periodsPerYear` 折算；参数 `riskFreeRate` 默认 0、`riskFreeRateConvention` 默认 `annual`、`periodsPerYear` 默认 252、`ddof` 默认 1、`returnConvention` 默认 `arithmetic` | `sharpe_ratio.md` |

输入数组按日期升序传入，方法计算不回写传入序列。以下参数与输出字段依据平台方法规格整理，完整含义见各方法说明文件：

| methodId | 输入参数（缺省或约束） | 输出字段 | 要点 |
|---|---|---|---|
| `finance.crossover.ah_premium` | `ahPremium`（必填，百分比数值，无值传 null） | `ahPremium` | 直接采用接口值，不再自行做汇率折算 |
| `finance.risk.annualized_volatility` | `returns`（收益率数组）、`periodsPerYear`（必填，≥1）、`window`（可选，≥2，缺省全样本） | `annualized_volatility` | 不是把价格直接当收益率 |
| `finance.growth.cagr` | `beginningValue`、`endingValue`、`periods`（均必填，`periods` ≥1） | `cagr` | 起止值为零或负数时拒绝计算 |
| `finance.return.cb_daily_return` | `pctChgs`（百分比数组）、`window`（可选，≥1） | `dailyReturn`、`intervalReturn` | 无复权因子；缺值跳过并计入警告 |
| `finance.valuation.cb_premium` | `cbOverRate`、`bondOverRate`（可选，百分比数值，无值传 null） | `cbOverRate`、`bondOverRate` | 无值的键不输出 |
| `finance.valuation.dividend_yield` | `dvTtm`（必填，百分比数值，无值传 null） | `dividendYield` | 接口已是百分比，不再乘 100 |
| `finance.risk.drawdown_sortino_calmar` | `prices`（价格或净值数组）、`riskFreeRate`（默认 0）、`riskFreeRateConvention`（默认 `annual`）、`periodsPerYear`（默认 252）、`adjFactors`（可选） | `maxDrawdown`、`sortino`、`calmar` | 负超额不足 2 期不输出 Sortino；最大回撤为 0 不输出 Calmar |
| `finance.quality.dupont_roe` | `roeDt`、`netprofitMargin`、`assetsTurn`、`assetsToEqt`（均可选，无值传 null） | `roeDt`、`netprofitMargin`、`assetsTurn`、`assetsToEqt`、`dupontApprox` | 四个值须同一报告期；偏差阈值见定义 |
| `finance.return.etf_adj_return` | `closes`（收盘数组）、`window`（可选，≥1）、`adjFactors`（可选） | `intervalReturn` | 复权收盘两端相除；缺因子日与无行情日分开跳过 |
| `finance.forecast.forward_pe_peg` | `rows`（`report_rc` 行列表，每行含 `org_name`、`quarter`、`pe`、`eps`） | `forwardPe`、`peg` | 同机构相邻预测期配对，跨机构取中位数；null 不当 0 |
| `finance.valuation.free_float_turnover` | `turnoverRateF`（必填，百分比数值，无值传 null） | `freeFloatTurnover` | 直接采用 `turnover_rate_f` |
| `finance.return.fund_accum_nav_return` | `accumNavs`（累计净值数组）、`window`（可选，≥1） | `intervalReturn` | 用累计净值，不用单位净值 |
| `finance.valuation.index_pe_pb` | `peTtm`、`pb`（可选，无值传 null） | `peTtm`、`pb` | 无值的键不输出；非正 `pb` 只省略 `pb` |
| `finance.trend.moving_average` | `closes`（收盘数组）、`window`（必填，≥2）、`adjFactors`（可选） | `sma`、`ema` | EMA 以首个 N 日 SMA 为种子，α = 2/(N+1) |
| `finance.momentum.price_momentum` | `closes`（收盘数组）、`window`（必填，枚举 63/126/252）、`adjFactors`（可选） | `momentum` | 缺因子日与无行情日分开计数并跳过 |
| `finance.valuation.price_to_book` | `pb`（必填，无值传 null） | `pb` | 无值或不大于 0 时不输出记录 |
| `finance.valuation.rolling_pe` | `peTtmSeries`（`pe_ttm` 数组）、`window`（可选，≥1） | `peTtm`、`ep`、`pePercentile` | 亏损或非正时不输出 `ep` 与 `pePercentile` |
| `finance.risk.sharpe_ratio` | `returns`（收益率数组）、`riskFreeRate`（默认 0）、`riskFreeRateConvention`（默认 `annual`）、`periodsPerYear`（默认 252）、`ddof`（默认 1）、`returnConvention`（默认 `arithmetic`） | `sharpe` | 缺省参数即规范路径 |

### 常见问题与对应方法

| 用户问题 | 对应方法 | 提醒 |
|---|---|---|
| 这只股票近三年波动大不大 | `finance.risk.annualized_volatility` | 传收益率序列，不是价格序列 |
| 每承担一份波动换来多少收益 | `finance.risk.sharpe_ratio` | 年化无风险利率需按 `periodsPerYear` 折算 |
| 最惨的时候跌多少、下行风险调整收益 | `finance.risk.drawdown_sortino_calmar` | 股票/ETF 用复权收盘；指数用收盘；公募用累计净值 |
| 一段时间平均每期涨多少 | `finance.growth.cagr` | 期数与数据频率一致；起止值需为正 |
| 50 日均线、EMA 是多少 | `finance.trend.moving_average` | `window` 必填且≥2；股票/ETF 需复权口径 |
| 过去 3/6/12 个月涨了多少 | `finance.momentum.price_momentum` | `window` 只取 63/126/252 |
| 现在市盈率在历史上处于什么位置 | `finance.valuation.rolling_pe` | 历史分位含当日；亏损时不输出 E/P 与分位 |
| 市净率、股息率、自由流通换手率 | `finance.valuation.price_to_book`、`finance.valuation.dividend_yield`、`finance.valuation.free_float_turnover` | 均为直接采用接口值，无值不输出 |
| 沪深 300 市盈率和市净率 | `finance.valuation.index_pe_pb` | 指数每日指标覆盖范围以接口为准 |
| 可转债涨了多少、转股/纯债溢价率 | `finance.return.cb_daily_return`、`finance.valuation.cb_premium` | 可转债无复权因子；入参 `pctChgs` 是百分比 |
| ETF 今年以来复权涨了多少 | `finance.return.etf_adj_return` | 用复权收盘或复权因子 |
| 公募基金这段时间赚了多少 | `finance.return.fund_accum_nav_return` | 用累计净值，不用单位净值 |
| 按券商预测算贵不贵、PEG | `finance.forecast.forward_pe_peg` | 同机构相邻预测期配对，null 不当 0 |
| 扣非 ROE 与杜邦分解 | `finance.quality.dupont_roe` | 四个值同一报告期；仅做机械核对 |
| A 股相对 H 股贵多少 | `finance.crossover.ah_premium` | 接口已按当日汇率折算，直接采用 |

## 怎么查与匹配

### 直接读方法文档（优先）

- 本技能 `references/methods/<文件名>` 是方法的权威说明，用 `readFile` 读 `/sandbox/skills/finance-methods/references/methods/<文件名>`。
- 先确认 `methodId`、中文名、定义、参数与默认值，再决定取哪些数据、用什么公式；不要只看上表的一句话摘要就计算。
- 方法文档里的「反例」与「来源讨论」也要看，常见错误多半在反例里已经点名。

### resolve_finance_methods（机器匹配与建议）

| 键名 | 必填 | 类型 | 格式 | 默认值 | 可选值 | 说明 |
|---|---|---|---|---|---|---|
| `query` | 是 | 字符串 | 自然语言问题 | 无 | 无 | 不超过 4096 字节；直接传用户原话，不要先改写成固定字段 |
| `context` | 否 | 字符串 | 自然语言上下文 | 无 | 无 | 不超过 4096 字节；可补充已取到的数据或缺失的边界信息 |

- 只做自然语言只读匹配与建议：在内存中对照方法别名（归一化后精确相等）与常用说法（归一化后包含）匹配；不计算、不授予权限、不阻止自定义计算。不要为了匹配把问题改写成固定字段。
- 返回 JSON（写入 JSON 文件）：
  - `status`：`MATCHED`（匹配到 1 个方法）、`NO_MATCH`（没有匹配）、`AMBIGUOUS`（匹配到多个方法）。
  - `suggestions[]`：每项包含 `methodId`、`version`、`specDigest`、`displayName`、`matchReason`、`definition`、`requiredExecutionInputs`、`sourceRefs`、`library`、`sample`、`unresolvedTerms`、`clarificationQuestions`。`library`、`sample` 只在目标环境清单可用且版本兼容时给出，可能是 `null`；当前内存匹配器下 `unresolvedTerms`、`clarificationQuestions` 可能是空列表（以实际返回为准）。
  - `clarificationQuestions[]`：无匹配或多匹配时的提示文本（例如提示改用指标常用名称或更具体的说法），当前实现可能返回固定中文提示（以实际返回为准）。
- `status` 为 `NO_MATCH` 或 `AMBIGUOUS` 时，根据 `clarificationQuestions` 向用户澄清，不要猜方法或硬凑结果。
- `query` 为空或 `query`/`context` 超过 4096 字节会返回参数错误（可能是入口的 `INVALID_ARGUMENT`，也可能是原能力的 `INVALID_INPUT`、`INPUT_TOO_LARGE`，以实际返回为准）。
- 匹配结果只是建议；实际计算仍按方法文档用 `executePython` 完成。

### 匹配与计算流程

1. 把用户的原始问题交给 `resolve_finance_methods`（必要时附上 `context`），不要先改写成固定字段。
2. 读结果文件的 `status`：`MATCHED` 时读出 `suggestions[0]` 的 `methodId`、`definition`、`requiredExecutionInputs`；`NO_MATCH` 或 `AMBIGUOUS` 时读 `clarificationQuestions` 向用户澄清。
3. 按 `methodId` 找到对应 `references/methods/<文件名>`，用 `readFile` 读完整定义、反例和口径。
4. 按方法要求准备输入：取数能力取得的数据要先按日期升序排序、过滤请求区间、检查缺失与复权口径。
5. 在 `executePython` 中按方法定义计算，并用 3~5 行小样本手算核对。
6. 若没有标准方法覆盖，可以参考方法文档中的通用公式自行实现，但要说明是自定义口径，不要冒充平台标准方法。

### load_tool_guide（指南片段加载）

| 键名 | 必填 | 类型 | 格式 | 默认值 | 可选值 | 说明 |
|---|---|---|---|---|---|---|
| `topic` | 是 | 字符串 | 枚举 | 无 | `python_sandbox`、`dataset_manifest`、`advanced_market_data`、`execute_python_tips`、`finance_method_knowledge` | 指南主题；未知值返回 `INVALID_TOPIC` |

- 返回 `{ok, data:{topic, content, source_path}, error}`（作为 JSON 文件落盘）。
- 技能形态下指南片段可能未装配；未装配时返回 `CAPABILITY_DISABLED`，并提示直接读取 `/sandbox/skills/finance-methods/SKILL.md` 或对应技能文档（以实际返回为准）。不要依赖 `load_tool_guide`，优先直接读技能文档。
- 未知 `topic` 返回 `INVALID_TOPIC`，不要反复重试。

### 输出与后续处理

- 两个能力都把结果写成工作区 JSON 文件（`/sandbox/workspace/<outputFileName>`），响应信封包含 `path`、`format`、`row_count`、`preview_text`、`size_bytes`、`meta` 等字段；JSON 没有表格预览，用 `preview_text` 看前约 2000 个字符，完整内容用 `readFile` 或 `executePython` 的 `json.load` 读取。
- 拿到 `resolve_finance_methods` 的建议后，按 `methodId` 找到并读取 `references/methods/<文件名>` 的完整定义，再用 `executePython` 按方法口径计算；方法建议本身不包含计算结果。
- `load_tool_guide` 返回的 `content` 是旧指南片段文本（写进 JSON 文件），技能形态优先直接读技能文档和 `references/`；不要依赖该能力提供本技能没有的指南。

## 必须遵守的共同口径

- 样本标准差固定 `ddof=1`（`n-1` 自由度）。不要用总体标准差 `ddof=0`。`sharpe_ratio` 的 `ddof` 参数缺省为 1，显式传其它值会偏离规范路径，需在回答中说明。
- 年化因子用 `periodsPerYear`：日频数据常用 252；周频、月频按实际频率填写，不要硬套 252。`riskFreeRate` 的折算也依赖 `periodsPerYear`。
- 无风险利率 `riskFreeRate` 要结合 `riskFreeRateConvention` 使用：`annual`（年化值）表示按 `periodsPerYear` 折算到每期后逐期相减；`period` 表示每期值直接使用。不要把年化利率直接按每期相减（日频下会造成数量级误差）。缺省 `riskFreeRate=0`（不扣无风险收益）。
- 收益率约定 `returnConvention`：`arithmetic`（缺省，规范路径）或 `geometric`。v1.0.0 规范路径是算术平均；几何口径属于库的灵活性，不与算术路径结果直接比较。
- 百分比与小数不要混用：接口列如 `pct_chg` 通常是百分比数值（`1.23` 表示 `1.23%`）；多数方法（年化波动率、夏普比率、动量、区间收益等）按小数收益理解（`0.0123` 表示 `1.23%`）。`cb_daily_return` 是例外，其 `pctChgs` 约定传百分比数值，方法内除以 100。传参前先看方法文档。
- 缺数据与停牌四条规则（各方法文档统一口径的要点）：
  1. 窗口类指标按标的实际有行情的交易日取数，停牌日不算进窗口；停牌缺口要在回答中写明。
  2. 「连续 N 个交易日」落实为最近 N 个有行情的交易日，跨停牌段照常计算；停牌造成的间隔要在回答中说明。
  3. 问「今天」而当日无行情（尚未抓到或当日停牌）时，改用最近一个有行情的交易日，并在回答中写明实际采用的日期。
  4. 历史窗口不足（如上市不足五年）时不产出记录（单输出方法无返回值、多输出方法返回空），改为换较短窗口重试。
- 缺失值 `null` 不是 0。不要用 `fillna(0)` 把缺值当 0 收益、0 估值或 0 因子；估算或沿用最近有效值必须有业务依据，并在回答中说明。
- 估值与财务类方法遇亏损或缺失时按各方法文档处理：`rolling_pe` 当前亏损或非正时不输出 E/P 与分位；`forward_pe_peg` 的 `pe`、`eps` 为 null 时不当作 0，只有单期预测或增速非正时只输出预测市盈率；`price_to_book` 无值或非正时不输出记录；`index_pe_pb` 非正 `pb` 只省略 `pb`；`dividend_yield`、`free_float_turnover`、`ah_premium`、`cb_premium` 无值不输出对应字段。
- 窗口端点要按方法文档：`window` 不传时多数区间方法按传入序列首尾计算；数据集复用命中时文件覆盖范围可能宽于请求区间，必须先按请求区间过滤、按日期升序排序后再传入。传入 `window` 时按文档取最后 N 或 N+1 个有效值（含两端）。
- 不要伪造数据、参数或结果；无法取得的数据要说明缺失范围与对结论的局限。
- 计算前自检：核对标的代码、日期区间、数据频率、样本数、复权口径与字段单位；在 `executePython` 中先打印前几行与缺失统计，再计算；不要直接假设列名或日期格式。
- 结果展示：收益率、波动率、回撤等比率类输出按实际口径说明是小数还是百分数；回答中给出关键中间量（样本数、实际起止日期、窗口、参数值），方便用户核对。
- 方法优先：用户问的是平台方法时按方法文档执行；用户明确要自定义口径时可以用不同公式，但要说明与平台标准方法的差异。

## 常见坑与多轮出错排查

- 第一次出现计算异常、结果为 NaN 或与预期不一致时，先读 `/sandbox/skills/finance-methods/references/troubleshooting.md`，按六类症状排查：列名、日期格式、缺失值、停牌、复权、口径。
- 排查顺序摘要：
  1. 核对实际列名与样例：用 `readFile` 看表头，或用 `executePython` 打印 `df.columns`、`df.head(3)`，与对应技能文档列名对照。
  2. 核对日期/类型转换：确认 `trade_date`、`nav_date` 等是 13 位毫秒时间戳还是 8 位 `YYYYMMDD`；按正确时区与 `unit="ms"` 转换，核对区间端点是否包含首尾。
  3. 核对缺失与停牌覆盖：统计每列缺失数和比例；确认停牌日、无行情日没有被当作 0 收益或被计入窗口。
  4. 核对复权方式：确认用的是复权收盘、复权净值还是累计净值；ETF 复权因子是否参与相乘；不同复权方式是否混用。
  5. 核对方法参数与口径：`ddof`、`periodsPerYear`、`riskFreeRate` 及约定、窗口端点、百分数/小数、累计与单季。
  6. 小样本复核：取 3~5 行手算核对，并在回答中写明实际采用的日期、窗口、样本数与缺失处理。
- 每次只修正一个环节，再重新计算；不要同时改多处，否则无法判断哪一处出错。

## 调用示例

示例一：用 `resolve_finance_methods` 匹配指标方法（输出 JSON 文件）。

```json
{
  "capability": "resolve_finance_methods",
  "params": {
    "query": "帮我算 600519.SH 近三年的年化波动率、夏普比率和最大回撤，按你们的标准口径",
    "context": "已取到 2023-01-01 至 2025-12-31 的日线复权收盘序列；无风险利率暂按年化 2%"
  },
  "outputFileName": "method_match_vol_sharpe_mdd.json"
}
```

调用后读 `data.path` 指向的 JSON 文件，看 `status` 与 `suggestions`。若 `status` 为 `NO_MATCH` 或 `AMBIGUOUS`，读 `clarificationQuestions` 后向用户澄清，不要猜。

示例二：按方法文档用 `executePython` 自行计算（不是 `queryBusinessData` 能力）。

先按示例一拿到方法建议，再用 `readFile` 读 `/sandbox/skills/finance-methods/references/methods/sharpe_ratio.md` 确认参数和口径。若尝试调用 `load_tool_guide` 返回 `CAPABILITY_DISABLED`（技能形态指南片段未装配），不要重试，直接读技能文档即可。

假设已经用数据能力取好日线并保存为 `/sandbox/workspace/stock_daily_600519.csv`，下面是 `executePython` 里的代码示意（缺省 `riskFreeRate=0`、日频 `periodsPerYear=252`、`ddof=1`、算术平均）：

```python
import pandas as pd
import numpy as np

df = pd.read_csv("/sandbox/workspace/stock_daily_600519.csv")
# trade_date 为 13 位毫秒时间戳时按 Asia/Shanghai 转换；若为 8 位字符串需先确认
df["dt"] = pd.to_datetime(df["trade_date"].astype("int64"), unit="ms", utc=True).dt.tz_convert("Asia/Shanghai")
df = df.sort_values("dt")

# 股票收益率应使用复权价格：若缺失 adj_factor，先按对应技能文档补取列
price = df["close"] * df["adj_factor"] if "adj_factor" in df.columns else df["close"]
r = price.pct_change().dropna().tail(750)  # 只保留有行情的交易日

if len(r) < 2:
    print("有效样本不足，无法计算")
else:
    sharpe = r.mean() / r.std(ddof=1) * np.sqrt(252)
    print("有效样本数", len(r), "夏普比率", sharpe)
    print("实际起止日期", df["dt"].iloc[0], df["dt"].iloc[-1])
```

如果用户给了无风险利率，先按方法文档的 `riskFreeRateConvention` 与 `periodsPerYear` 折算到每期再逐期相减，不要直接用年化利率逐期相减；最大回撤、Sortino、Calmar 等按 `references/methods/drawdown_sortino_calmar.md` 的定义分别实现。回答中写明实际采用的日期范围、窗口、样本数、无风险利率口径和缺失处理。

## 参考片段

- `/sandbox/skills/finance-methods/references/methods/` 下 18 篇方法说明，文件名见「标准方法清单」表格。
- `/sandbox/skills/finance-methods/references/troubleshooting.md`：多轮出错排查指引（列名、日期格式、缺失值、停牌、复权、口径）。
- 跨技能：`/sandbox/skills/data-assets-transfer/references/python_sandbox.md`（Python 沙箱与数据加载约定）、`/sandbox/skills/data-assets-transfer/references/execute_python_tips.md`（常见陷阱与模板）。
- 取数能力说明按领域读对应技能文档，例如 `/sandbox/skills/stock-index-market/SKILL.md`、`/sandbox/skills/fund-share-adj/SKILL.md`、`/sandbox/skills/financial-reports/SKILL.md`。
