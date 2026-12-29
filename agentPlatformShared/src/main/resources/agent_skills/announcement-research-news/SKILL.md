# 公告研报知识库与美股新闻（announcement-research-news）

本技能说明三类能力：公告研报知识库检索、知识库原文读取，以及本地已入库的美股新闻查询。

## 只读与统一调用约定

- 技能目录 `/sandbox/skills` 只读：禁止写入、编辑或删除其中的任何文件。要保存中间结果或原文片段，只能写到 `/sandbox/workspace/...`。
- 业务数据统一调用 `queryBusinessData`，三个参数：
  - `capability`：能力名。本技能为 `announcement_research_search`、`load_document`、`us_market_news`。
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
- 先读本文档再查询，不凭记忆猜参数或字段名。需要 Python 处理数据时，参考 `/sandbox/skills/data-assets-transfer/references/python_sandbox.md`。

## 何时使用

- 查询上市公司公告原文、年报或半年报特定章节（如风险提示、业务展望、募集资金变更、股权质押、重大合同），以及券商研报观点和数据。
- 需要给出可追溯到公告或研报原文的引用（使用 `<rag-cite>` 引用格式）。
- 按股票代码或主题标签查询本地已入库的英文美股新闻。
- 需要精确的结构化财务数字（利润表、资产负债表、现金流量表、财务指标、盈利预测）时，改用 `financial_reports` 技能的 `financial_report`；只有问题要求公告原文或研报观点时才用本技能。
- 适合用本技能的问题示例：
  - 「贵州茅台最近一次募集资金变更公告说了什么，给出来源引用。」
  - 「找一篇近一年关于宁德时代海外产能的券商研报，并读取原文核心段落。」
  - 「特斯拉最近一个月有哪些本地已入库的美股新闻？」
- 不适合用本技能的问题示例：
  - 「贵州茅台 2025 年三季报营业收入和净利润是多少？」——属于结构化财务数据，用 `financial_report`。
  - 「帮我算一下沪深 300 近三年的最大回撤」——属于行情与指标计算，用对应的行情能力和 `finance-methods` 技能。
  - 「查一下今天的实时财经新闻」——内部知识库与本地表都不是实时新闻，用 `searchWeb`（需本次运行开放网页搜索能力）。

## 可用性声明

- 本技能仅在当前账号或本次运行具备知识库权限时可用。`announcement_research_search` 和 `load_document` 受智能检索开关与知识库来源控制；不满足时返回 `CAPABILITY_DISABLED`（「当前账号或本次运行未开通公告研报知识库」）。具体 `message` 可能是 `smartRetrieval is disabled for this run` 或 `本轮没有允许的知识库来源`，以实际返回为准；角色层被拒绝时也可能是 `TOOL_PERMISSION_DENIED`（以实际返回为准）。
- 遇到 `CAPABILITY_DISABLED` 不要反复重试。改用 `searchWeb` 做公开检索，并在回答中说明本次未能查询内部公告研报知识库，以及公开来源与内部来源的差异。
- `us_market_news` 查询本地已入库新闻表，不受知识库权限限制；权限仍按账号角色执行。

## 能力表

| 能力名 | 原工具名 | 用途 |
|---|---|---|
| `announcement_research_search` | `ragSearch` | 对公告、研报和年报原文做语义检索，返回摘要与带引用的片段 |
| `load_document` | `loadDocument` | 根据检索结果里的 `oss_url` 读取知识库文档原文（短文档给全文，长文档给预览） |
| `us_market_news` | `getUsMarketNews` | 按股票代码或标签查询本地已入库的英文美股新闻 |

## 参数与格式

三个能力都通过 `queryBusinessData` 调用，`params` 只写下面列出的键。

### announcement_research_search

| 键名 | 必填 | 类型 | 格式 | 默认值 | 可选值 | 说明 |
|---|---|---|---|---|---|---|
| `queryText` | 是 | 字符串 | 自然语言检索问题 | 无 | 无 | 检索内容，例如「贵州茅台募集资金变更公告」 |
| `docType` | 否 | 字符串 | 枚举或空字符串 | 空字符串（允许来源内全部） | `announcement`（公告）、`research_report`（研报）、空字符串 | 指定文档类型；传了本轮未允许的来源返回 `SOURCE_NOT_ALLOWED` |
| `tsCode` | 否 | 字符串 | 如 `600519.SH`、`300750.SZ` | 无 | 无 | 股票代码过滤；建议填写以提高准确度 |
| `indName` | 否 | 字符串 | 行业名称 | 无 | 如 `电子`、`电新` | 行业过滤，仅对研报有效 |
| `topK` | 否 | 整数 | 正整数 | 5 | 1~10 | 检索候选条数；`<=0` 或 `>10` 时按 5 处理（以实际返回为准） |

返回的业务结果写入 JSON 文件。以下用 `data.summary`、`data.top_refs`、`data.omitted_refs` 指代业务结果中的对应字段；写入 JSON 文件后它们位于文件顶层（文件内容就是原工具的 `data` 对象）。

- `data.summary`：包含 `hit_count`（命中总数）、`visible_count`（实际展示片段数）、`omitted_count`（未展示片段数）、`visible_chars`、`budget_hit`、`total_estimated_chars`、`retrieval_mode`。
- `data.top_refs[]`：每项包含 `ref_id`（如 `rag_ref_001`）、`source_key`（通常为 `oss_url#chunk=序号`）、`preview`（命中原文片段，不是模型总结）、`oss_url`、`chunk_index`、`score`、`doc_type`、`source_id`、`source_name`、`ts_code`、`ind_name`、`title`、`date` 等。同一文档默认最多展示 2 条片段，单条预览默认约 600 字符、总可见预算默认约 3000 字符；这些预算由运行配置决定，以实际返回为准。
- `data.omitted_refs[]`：因预算被省略的片段，含 `source_key`、`title`、`source_id`、`source_name`、`chunk_index`、`reason`，例如 `per_doc_snippet_cap_exceeded`（同一文档片段数达到上限）或 `answer_context_budget_exceeded`（可见字符预算已满）。注意 `omitted_refs` 没有 `ref_id`，不能直接用于引用；需要查看被省略的内容时，用同一文档的 `oss_url` 调 `load_document`。
- `data.top_refs[].preview` 是命中原文片段，不是模型总结；需要完整原文或跨章节核对时，继续用 `oss_url` 调 `load_document`。
- 命中判断：`hit_count=0` 或 `visible_count=0` 时表示没有命中或没有可见片段。此时在回答中说明没有检索到，不要编造内容；可以调整关键词、去掉过严的过滤条件或改用允许的 `docType` 再试。
- 检索结果的条数不等于最终要引用的条数：先读 `top_refs` 中的 `title`、`date`、`doc_type`、`ts_code`、`preview`，挑选与问题最相关且来源正确的片段引用，不要把不相关的片段硬塞进答案。
- 引用格式固定为 `<rag-cite ref="rag_ref_001" />`，其中 `rag_ref_001` 必须用 `top_refs` 返回的 `ref_id`。不要用 `source_key`、`oss_url` 或 `rawRef` 当作引用。
- `rawRef`、`read_hints`、`needs_raw_ref`、`raw_refs` 属于旧形态的续读或回读字段。技能形态没有 `rereadToolResult`，不要使用这些字段，也不要尝试把它们传给任何工具。需要读全文时，用 `top_refs` 里的 `oss_url` 调 `load_document`。

### load_document

| 键名 | 必填 | 类型 | 格式 | 默认值 | 可选值 | 说明 |
|---|---|---|---|---|---|---|
| `ossUrl` | 是 | 字符串 | 检索结果返回的 `oss_url` | 无 | 无 | 知识库文档地址；为空返回 `INVALID_ARGUMENT`；传 `ref_id` 不会被识别；传 `raw_ref_...` 或 `raw-ref:...` 返回 `INVALID_ARGUMENT` |

返回的业务结果写入 JSON 文件，字段包括：

- `oss_url`、`source_id`（来源类型，如 `announcement`、`research_report`）、`source_name`（如「上市公司公告」「券商研究报告」）、`content_length`、`preview_start`、`preview_length`、`preview`、`truncated`。
- 短文档会同时给出完整 `content`（默认约 6000 字符以内，以实际返回为准）；长文档 `truncated=true`，只给预览（默认约 1600 字符，以实际返回为准）。
- 若返回 `needs_raw_ref`、`rawRef`、`read_hints`，那是旧形态的续读提示。技能形态无法按 `rawRef` 回读原偏移，不要使用。拿到 `preview` 或 `content` 后如需保存或处理，用 `writeFile` 写到 `/sandbox/workspace/...`，再用 `readFile`、`grepFiles` 或 `executePython` 分析；不要写入 `/sandbox/skills`。
- `truncated=true` 时，回答中要说明只读到预览，不能把预览当作全文。
- 错误处理：空 `ossUrl` 返回 `INVALID_ARGUMENT`；传入本轮未授权来源或无法确认归属的文档返回 `SOURCE_NOT_ALLOWED`；HTTP 状态非 200 返回 `HTTP_ERROR`（其中 429 是上游限流，可稍后再试；其余按上游故障处理）；知识库文档不存在或请求不合法可能返回 `TOOL_ERROR`（以实际返回为准）。

### us_market_news

| 键名 | 必填 | 类型 | 格式 | 默认值 | 可选值 | 说明 |
|---|---|---|---|---|---|---|
| `tickers` | 否 | 字符串 | 如 `AAPL`、`AAPL.US`、`BRK-A.US` | 无 | 无 | 股票代码过滤；多个用竖线或逗号分隔，或传 JSON 数组字符串；与 `tags` 至少传一个 |
| `tags` | 否 | 字符串 | 标签文本 | 无 | 无 | 新闻标签过滤，大小写不敏感；多个用竖线或逗号分隔，或传 JSON 数组字符串；与 `tickers` 至少传一个 |
| `startDate` | 否 | 字符串 | `YYYYMMDD` 或 ISO-8601（UTC） | 无 | 无 | 起始日期，按 UTC 自然日解释，取当日 00:00:00 UTC；ISO 时间带时刻时按给定时刻解释（以实际返回为准） |
| `endDate` | 否 | 字符串 | `YYYYMMDD` 或 ISO-8601（UTC） | 无 | 无 | 结束日期，按 UTC 自然日解释，含当日最后时刻（23:59:59.999999999Z） |
| `limit` | 否 | 整数 | 正整数 | 20 | 1~100 | 最大返回条数；`<=0` 按 20 处理，超过 100 按 100 处理（以实际返回为准） |

说明：

- `tickers` 与 `tags` 至少传一个，两者都空返回 `INVALID_ARGUMENT`。
- 多个值可写成 `AAPL.US|MSFT.US`、`AAPL.US,MSFT.US`，或 JSON 数组字符串 `["AAPL.US","MSFT.US"]`；非 JSON 数组时按竖线或逗号拆分。
- 日期格式不合法返回 `INVALID_ARGUMENT`；`YYYYMMDD` 不要写成 `2024-6-1` 这类不规范写法；用 ISO-8601 时请写完整，例如 `2024-06-01` 或 `2024-06-01T00:00:00Z`。
- 数据来自本地表 `alphafrog_us_market_news`，是已入库的英文美股新闻，不是实时在线新闻；需要最新在线新闻时改用 `searchWeb`。
- 返回结构：原工具返回 JSON，字段为 `tickers`、`tags`、`start_date`、`end_date`、`limit`、`provider`、`updated_at`、`count`、`items[]`，每个 item 含 `id`、`timestamp`、`title`、`source`、`category`、`url`。经 `queryBusinessData` 落盘时按表格处理：`data.format=csv`，`data.columns` 为 `id`、`timestamp`、`title`、`source`、`category`、`url`，完整列表在 `data.path`，前几行见 `data.preview_rows`；请求回显与 `provider`、`updated_at`、`count` 等元数据是否保留在响应中以实际返回为准。

## 输出与后续处理

- `announcement_research_search`、`load_document` 的结果是 JSON 文件（`data.format=json`），完整内容在 `data.path`。响应的 `preview_text` 只有前 2000 字符，必须用 `readFile`、`grepFiles` 或 `executePython` 读取完整文件，再取 `summary`、`top_refs`、`preview`、`content` 等字段（文件较大时优先用 `executePython` 解析或 `grepFiles` 定位）。
- `us_market_news` 的新闻列表按表格写成 CSV 文件（`data.format=csv`，列 `id`、`timestamp`、`title`、`source`、`category`、`url`），完整内容在 `data.path`，前几行在 `data.preview_rows`。文件较大时用 `executePython` 读取筛选。
- 写引用时固定用 `<rag-cite ref="rag_ref_001" />` 形式，`ref` 填 `top_refs` 返回的 `ref_id`；引用必须来自本次返回，不要自造编号。
- 需要读原文时，把 `top_refs[].oss_url` 传给 `load_document`；不要把 `ref_id`、`source_key` 或 `rawRef` 传给 `load_document`。
- 需要把原文片段保存到工作区时，用 `writeFile` 写 `/sandbox/workspace/...`；不要写入 `/sandbox/skills`。工作区总量上限 30 MiB，必要时先清理不再需要的大文件。
- 如果 `data.truncated=true` 或响应带 `data.note`，说明结果被截断；回答中如实说明，不要当作完整结果。

### 推荐调用顺序

1. 明确问题：确定检索关键词、文档类型（公告还是研报）、股票代码或行业过滤条件。
2. 调 `announcement_research_search`，把结果写到工作区 JSON 文件。
3. 用 `readFile` 或 `executePython` 读 `data.path`，查看 `summary` 与 `top_refs`；确认命中来源与问题匹配。
4. 从 `top_refs` 取 `ref_id` 写 `<rag-cite ref="..." />` 引用，取 `preview` 作为概括依据。
5. 需要原文细节或确认上下文时，取 `oss_url` 调 `load_document`；短文档读 `content`，长文档读 `preview` 并注明只读到预览。
6. 若没有命中、来源不允许或能力未开通，在回答中如实说明原因与已尝试的办法，不编造原文或引用。

### 结果文件如何继续处理

- JSON 文件：用 `readFile` 读取，或用 `grepFiles` 搜索关键词，或用 `executePython` 的 `json` 模块解析后按 `summary`、`top_refs`、`preview` 等字段筛选。
- CSV 文件（`us_market_news`）：用 `executePython` 配合 `pandas.read_csv` 读取，按 `timestamp` 排序或按标题关键词筛选；注意不要用 `readFile` 一次性把大文件塞进上下文。
- 从检索结果到回答的链路：检索片段给出定位与引用，`load_document` 给出原文窗口；不要在回答中把 `preview` 扩写成原文没有的内容。
- `readFile` 读取 JSON 文件时如果只看到前几行，确认是否读全；不要根据 `preview_text` 的截断内容判断 `top_refs` 的完整列表。

### 引用与来源说明

- 回答中的每条引用都应对应本次 `announcement_research_search` 返回的 `ref_id`；同一文档的多个片段可能有不同的 `ref_id`，分别引用。
- 引用格式严格写成 `<rag-cite ref="rag_ref_001" />`（用实际 `ref_id` 替换示例编号），不要写成 markdown 链接、`[1]` 或裸 `rag_ref_001`。
- `omitted_refs` 中的条目没有 `ref_id`，不能作为引用；若要引用被省略的内容，先通过同一文档的 `oss_url` 调 `load_document` 读取原文。
- 回答中区分「公告」「研报」「本地美股新闻」三种来源；如果回答混用了公开检索结果，要明确说明哪些来自 `searchWeb`、哪些来自内部知识库或本地表。

## 与其它工具的分工

- 技能形态下，`searchWeb` 默认跳过内部知识库预查（强制 `skipRagPrefetch=true`，即使传入 `skipRagPrefetch=false` 也按跳过处理，以实际返回为准）。因此 `searchWeb` 不作为内部知识库入口；查公告、年报、研报必须显式调用 `announcement_research_search`。
- 没有按网址抓取网页正文的工具。公开网页只能用 `searchWeb` 返回的摘要与链接；`load_document` 只用于知识库检索结果返回的 `oss_url`，不能当通用网页抓取工具。
- 需要精确的结构化财务数字时，使用 `financial_reports` 技能的 `financial_report`（利润表、资产负债表、现金流量表、财务指标、盈利预测）；问题要求引用公告原文或研报观点时再用本技能。两者都涉及同一家公司时可以都调用，并在回答中注明哪些结论来自结构化财务数据、哪些来自公告研报原文。
- 查最新在线美股新闻用 `searchWeb`；查本地已入库的历史英文美股新闻用 `us_market_news`。两者来源与时效不同，回答中说明用的是哪一种。
- `searchWeb` 仅在本次运行开放网页搜索能力时可用；若返回 `CAPABILITY_DISABLED`，如实说明无法公开检索，不要反复重试。

| 需求 | 使用的工具或能力 | 说明 |
|---|---|---|
| 内部公告、年报章节、研报原文 | `announcement_research_search`，需要原文再调 `load_document` | 需要知识库权限；引用用 `<rag-cite ref="..." />` |
| 公开网页、最新资讯、在线新闻 | `searchWeb` | 技能形态默认不查内部知识库；只有摘要与链接，没有按网址抓正文的工具 |
| 精确财务报表与财务指标数字 | `financial_reports` 技能的 `financial_report` | 结构化数据，适合计算与核对 |
| 本地已入库的英文美股新闻 | `us_market_news` | 查 `alphafrog_us_market_news` 表，不是实时在线新闻 |
| 股票、指数、基金行情与交易日历 | 对应领域技能（如 `stock-index-market`、`fund-share-adj`） | 按对应技能文档调用 `queryBusinessData` |

## 常见坑

- `CAPABILITY_DISABLED` 不要反复重试：说明当前账号或本次运行未开通公告研报知识库，改用 `searchWeb` 公开检索，并在回答中明确说明未能查询内部知识库。
- `docType` 传入本轮未允许的来源会返回 `SOURCE_NOT_ALLOWED`；不要换着写法反复试同一个不允许的来源，应去掉 `docType` 或改用允许的来源。
- 引用必须用返回的 `ref_id` 写成 `<rag-cite ref="rag_ref_001" />`；不要用 `source_key`、`oss_url`、`rawRef` 或自行编号。
- `top_refs[].preview` 是命中原文片段，不是模型总结；引用或转述时要基于原文，不要把片段当成完整结论。
- `load_document` 只接受 `oss_url`，不接受 `ref_id`、`source_key` 或 `rawRef`；传 `raw_ref_...` 会被 `INVALID_ARGUMENT` 拒绝。
- 技能形态没有 `rereadToolResult`；响应里的 `rawRef`、`read_hints`、`needs_raw_ref`、`raw_refs` 是旧形态字段，不要使用，也不要指望能按偏移回读原文。
- `us_market_news` 不是实时在线新闻，只查本地已入库数据；`tickers` 和 `tags` 至少传一个，否则返回 `INVALID_ARGUMENT`。
- `us_market_news` 的 `startDate`、`endDate` 格式不对会返回 `INVALID_ARGUMENT`；日期按 UTC 自然日解释，跨日查询要核对时区与端点。
- `announcement_research_search` 的 `topK` 超出范围（`<=0` 或 `>10`）不会报错而是按 5 处理（以实际返回为准），不要依赖它做参数校验。
- JSON 结果响应只给前约 2000 字符的 `preview_text`，不要只看响应就下结论；完整内容要读 `data.path`。
- 没有命中（`hit_count=0` 或 `visible_count=0`）时如实说明，不要编造公告或研报内容。
- `outputFileName` 只写工作区相对文件名；不要试图写到 `/sandbox/skills` 或使用绝对路径。

## 调用示例

示例一：检索某公司海外产能相关的公告与研报（按需去掉 `docType` 或改成 `research_report`）。

```json
{
  "capability": "announcement_research_search",
  "params": {
    "queryText": "宁德时代海外产能 公告 研报",
    "docType": "announcement",
    "tsCode": "300750.SZ",
    "topK": 5
  },
  "outputFileName": "catl_overseas_announcement_search.json"
}
```

调用后读 `data.path` 指向的 JSON 文件，从 `top_refs` 取 `ref_id`、`preview`、`oss_url`；回答中引用写 `<rag-cite ref="rag_ref_001" />`（用实际返回的 `ref_id`）。如果文件里的 `summary.hit_count`（对应业务结果的 `data.summary.hit_count`）为 0 或 `summary.visible_count` 为 0，按「没有命中」处理，不要继续编造公告或研报内容。

如果收到的返回是 `CAPABILITY_DISABLED`，不要修改参数反复重试；改用 `searchWeb` 搜索公开资料，并在回答中说明内部知识库当前不可用。如果收到 `SOURCE_NOT_ALLOWED`，说明所传 `docType` 不在本轮允许来源内，去掉 `docType` 或改用允许的来源。

示例二：用示例一返回的 `oss_url` 读取原文。

```json
{
  "capability": "load_document",
  "params": {
    "ossUrl": "<示例一 top_refs 返回的 oss_url>"
  },
  "outputFileName": "catl_announcement_document.json"
}
```

`ossUrl` 必须替换为实际返回的 `oss_url`；输出为 JSON 文件，短文档含 `content`，长文档 `truncated=true` 只给 `preview`，回答中要说明只读到预览。若返回 `SOURCE_NOT_ALLOWED`，说明该文档来源不在本轮允许范围，不要换写法重试；若返回 `HTTP_ERROR`，查看 `message` 中的状态码，429 可稍后重试一次，其余按上游故障处理。

示例三：按股票代码查本地美股新闻。

```json
{
  "capability": "us_market_news",
  "params": {
    "tickers": "TSLA.US",
    "startDate": "20250101",
    "endDate": "20250131",
    "limit": 20
  },
  "outputFileName": "us_market_news_tsla.csv"
}
```

`us_market_news` 落盘为 CSV 表格（列 `id`、`timestamp`、`title`、`source`、`category`、`url`），所以文件名用 `.csv`；如果实际返回的 `format` 是 `json`，按返回的 `path` 读取即可。也可把 `tickers` 换成 `"AAPL.US|MSFT.US"` 或改用 `tags`。调用后用 `executePython` 读 CSV，按 `timestamp` 排序并核对 `title`、`source`，回答中说明这些是本地已入库新闻，不是实时行情新闻。

## 参考片段

- 本技能没有额外参考片段（没有 `references/` 目录），以上内容即完整说明。
- Python 处理工作区文件时，参考 `/sandbox/skills/data-assets-transfer/references/python_sandbox.md`。
- 需要结构化财务数据时，读 `/sandbox/skills/financial-reports/SKILL.md`；需要股票或指数日线时，读对应领域技能文档。
