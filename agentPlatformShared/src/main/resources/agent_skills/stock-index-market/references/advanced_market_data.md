# 高级市场数据查询（advanced 模式）

本文件说明股票、指数、ETF 高级查询的共用结构：`advancedQuery` 怎么写、条件和日期怎么填、返回什么、有哪些上限和错误码。所有调用都通过 `queryBusinessData`，把能力名放进 `capability`，把参数（含 `mode="advanced"` 与 `advancedQuery`）放进 `params`，把工作区文件名放进 `outputFileName`。

`advancedQuery` 在统一入口里按字符串传递，内容是 JSON 对象序列化后的文本（例如 `"{\"asset_type\":\"stock\",\"conditions\":[...]}"`），不是直接传 JSON 对象。

## 适用能力与触发方式

| 能力 | 简单模式必填 | 高级模式必填 | 说明 |
|---|---|---|---|
| `asset_search` | `query` | `query` + `mode=advanced` + `advancedQuery` | 高级条件支持股票（`stock`）与 ETF（`etf`）；高级模式下 `query` 仍须传非空字符串（可传 `全部` 等占位值），原工具高级模式不使用 `query`、`assetTypes`，名称过滤由 `advancedQuery.name`/`keyword` 控制 |
| `index_search` | `keyword` | `keyword` + `mode=advanced` + `advancedQuery` | 高级条件只支持 `has_stock`；高级模式下入口仍要求 `keyword` 非空，当前实现会把它作为指数名称候选过滤词（`advancedQuery.name` 若提供则优先），请传指数名称类关键词 |
| `exchange_asset_daily` | `tsCode`、`assetType`、`startDate`、`endDate` | `tsCode`、`assetType` + `mode=advanced` + `advancedQuery` + `startDate` + `endDate` | 属于 `fund-share-adj` 技能的场内资产日线能力；高级条件只支持 `asset_type=stock`，通过 `conditions` 批量拉取成分股日线；`tsCode`/`assetType` 在高级模式仍需传非空占位值（原工具不使用）。详细参数表见 `/sandbox/skills/fund-share-adj/SKILL.md` |

简单模式补充（`asset_search`）：

- `assetTypes` 可包含 `stock`、`etf`、`index`、`off_exchange_fund`、`us_stock`、`us_fund`、`fx`、`crypto`；`marketScope` 取 `cn`（默认，返回里写 `domestic`）、`us`、`all`、`domestic`（等同 `cn`）。
- `us_fund` 需要 `marketScope=us` 或 `all`；`fx`、`crypto` 不支持关键字简单搜索，会写入 `partial_errors`，不要当成无数据。
- 搜索结果 `asset_type=stock` 且 `ts_code` 以 `.US` 结尾时，后续日线要用 `exchange_asset_daily` 且 `assetType=us_stock`（详见 `fund-share-adj` 技能）。

## advancedQuery 结构

`advancedQuery` 是一个 JSON 对象，常用顶层字段如下：

| 字段 | 必填 | 用途 |
|---|---|---|
| `asset_type` | `asset_search`、`exchange_asset_daily` 必填；`index_search` 忽略 | 资产类型：`asset_search` 只接受 `stock` 或 `etf`；`exchange_asset_daily` 只接受 `stock`；别名 `assetType`、`assetTypes`、`asset_types` 也接受 |
| `name` | 否 | 资产名称搜索词；与 `conditions` 同时存在时取交集。`asset_search`、`index_search` 可用 `name` 或 `keyword`；`name` 与 `conditions` 至少要有一个 |
| `conditions` | 视能力而定 | 条件数组。`asset_search`、`index_search` 与 `name` 至少其一；`exchange_asset_daily` 必填且至少 1 条；多条条件之间是 AND 关系 |

`asset_type` 与 `condition.type` 必须匹配，否则返回 `INVALID_ARGUMENT`：

| 能力 | asset_type | 支持的 condition.type |
|---|---|---|
| `asset_search` | `stock` | `index_component` / `sw_industry_l2_component` / `sw_industry_l3_component` |
| `asset_search` | `etf` | `has_stock` |
| `index_search` | —（忽略，可不传） | `has_stock` |
| `exchange_asset_daily` | `stock`（高级模式唯一支持） | `index_component` / `sw_industry_l2_component` / `sw_industry_l3_component` |

## Condition 字段

`conditions` 数组里每一项是一个条件对象，字段如下：

| 字段 | 必填 | 适用 type | 用途 |
|---|---|---|---|
| `type` | 是 | — | `index_component` / `has_stock` / `sw_industry_l2_component` / `sw_industry_l3_component` |
| `index_code` | `index_component` 必填 | `index_component` | 指数代码（TuShare 格式，如 `000300.SH`）；支持 `\|` 分隔多值 |
| `stock_code` | `has_stock` 必填 | `has_stock` | 股票代码（如 `000001.SZ`）；支持 `\|` 分隔多值 |
| `industry_code` | 申万行业条件必填 | `sw_industry_l2_component` / `sw_industry_l3_component` | 申万行业代码；支持 `\|` 分隔多值 |
| `start_date` | 否 | `index_component` / `has_stock` | `YYYYMMDD` 或字面量 `NONE`；不传等同 `NONE` |
| `end_date` | 否 | `index_component` / `has_stock` | `YYYYMMDD` 或字面量 `NONE`；不传等同 `NONE` |
| `min_weight` | 否 | `index_component` | 权重下限（数值）；不传表示不设下限；当前实现不限制负值 |
| `max_weight` | 否 | `index_component` | 权重上限（数值）；不传表示不设上限；当前实现不限制负值 |

字段名也接受 camelCase 写法（`indexCode`、`stockCode`、`industryCode`、`startDate`、`endDate`、`minWeight`、`maxWeight`），文档统一用 snake_case。

### 日期语义与校验

- `index_component` / `has_stock`：`start_date`、`end_date` 控制指数成分权重快照的日期区间。
  - 两端都是 `NONE` 时，取该指数最新公告期的单日快照（`index_component` 取最新公告日再查当日权重；`has_stock` 在全部历史里取每只股票所在指数的最新一条记录），不是全历史扫描。
  - 只有一端是 `NONE` 时，表示这一端不设边界：`NONE` 作为起始端时下界为最早日期，作为结束端时上界为最晚日期。
  - `start_date > end_date` 返回 `INVALID_ARGUMENT`。
  - 日期只接受 8 位合法 `YYYYMMDD` 或 `NONE`，其它写法返回 `INVALID_ARGUMENT`。
- `sw_industry_l2_component` / `sw_industry_l3_component`：当前只取 `is_new='Y'` 的最新行业成员；`start_date`、`end_date` 会被解析校验，但不参与过滤（保留字段，后续可能扩展）。
- 同时传 `min_weight` 与 `max_weight` 且 `min_weight > max_weight` 时返回 `INVALID_ARGUMENT`；权重不是数值也返回 `INVALID_ARGUMENT`。
- 权重上下限在 `has_stock` 路径也会做过滤（代码对命中记录同样应用权重判断）；以实际返回为准。

## 组合语义

- 单个条件内多个值用 `|` 分隔，按 OR 拆开逐个查询再合并，结果去重并尽量保持顺序。
- 多条 `conditions` 之间是 AND：每条求结果后做集合交，只保留在所有条件里都出现的 `ts_code`。
- `name`/`keyword` 与 `conditions` 也是 AND：先按名称搜出候选，再与条件结果取交集。
- 单条件内 `|` 拆分出的值数量不能超过运行时上限（默认 3，可调范围 1~20，以实际配置为准），超出返回 `BATCH_LIMIT_EXCEEDED`。由能力内部处理，不要先调用限额查询工具。
- 同一资产命中多条条件时，`match_conditions` 按条件顺序给出每条条件的命中记录。

## 返回结构与落盘

通过 `queryBusinessData` 调用时，返回信封只包含通用字段：`data.path`、`data.format`、`data.columns`、`data.row_count`、`data.total_row_count`、`data.truncated`、`data.preview_rows`/`preview_text`、`data.note`、`data.meta`（含 `dataset_id`、`dataset_number` 等）。完整结果在 `data.path` 指向的 `/sandbox/workspace/...` 文件里；`meta.dataset_id`、`meta.dataset_number` 可继续给 `query_dataset` 或 `executePython` 使用。实际列名与文件格式以返回为准。下面是高级查询业务结果本身的结构，便于理解落盘内容。

### asset_search / index_search 高级模式

业务结果字段：

| 字段 | 含义 |
|---|---|
| `mode` | 固定 `"advanced"` |
| `asset_type` | 与请求一致（`index_search` 为 `index`） |
| `row_count` | 命中的资产条数 |
| `dataset_id` / `dataset_status` / `reused` | 结果数据集标识、状态（`created`/`reused`/`inline`）、是否命中复用 |
| `preview_rows` / `preview_limit` | 预览行与预览上限（默认 10，可调范围 0~100） |
| `conditions_meta` | 每条条件的执行统计：`condition_index`、`type`、`slot_type`、`start_date`、`end_date`、`min_weight`、`max_weight` |
| `empty_reason` | 仅 0 行时出现，例如 `no_matching_index_weights` |
| `upstream_error` | 上游数据服务失败时出现 |

结果行字段：

| 字段 | 含义 |
|---|---|
| `ts_code` | 命中的资产代码 |
| `name` | 资产名称 |
| `asset_type` | 资产类型 |
| `index_code` / `index_name` | ETF 两跳场景下回填跟踪的指数；申万行业条件回填行业代码/名称 |
| `match_conditions` | 每条条件的命中记录数组，第 i 个元素对应第 i 条 condition |

`match_conditions` 中每条记录的结构因条件类型而异：

- `index_component` / `has_stock`：`[trade_date, weight]`
- `sw_industry_l2_component` / `sw_industry_l3_component`：`[industry_code, industry_name, "l1_code|l1_name"]`

### exchange_asset_daily 高级模式

返回的是成分股日线数据集，不是搜索列表：

| 字段 | 含义 |
|---|---|
| `mode` | 固定 `"advanced"` |
| `asset_type` | 固定 `"stock"` |
| `row_count` | 实际拉到的日线行数（不是股票只数） |
| `dataset_id` / `dataset_ids` | 日线数据集标识（`dataset_ids` 是单元素数组，便于下游统一消费） |
| `matched_stocks` / `matched_stock_count` | 命中条件的成分股代码列表与只数 |
| `start_date` / `end_date` | 日线起止日期 |
| `conditions_meta` | 请求的条件回显 |

日线列与 `stock_daily` 基础列相同（`ts_code,trade_date,open,high,low,close,pre_close,change,pct_chg,vol,amount`）；经统一入口写入工作区文件后，列名以 `data.columns` 与文件表头为准。该能力的完整参数（`tsCode`、`assetType`、`startDate`、`endDate`、`priceMode`、`mode`、`advancedQuery`）见 `/sandbox/skills/fund-share-adj/SKILL.md`。

## ETF 两跳链

ETF 不属于指数成分股表，查“跟踪某指数的 ETF”要两步：

1. 先确定指数：用 `index_search` 或 `asset_search` 找到目标指数代码（名称或代码，`index_search` 可参考 `has_daily=1`）。
2. 再查 ETF：
   - 高级模式：`asset_search`，`asset_type=etf` + `has_stock` 条件。第一跳用 `has_stock` 反向查包含某只股票的指数，第二跳按这些指数代码查 `assetType=etf` 的 ETF，并把跟踪指数回填到 `index_code` / `index_name`。
   - 简单模式：已知指数名称或指数代码时，也可以直接用 `asset_search`（`query` 填指数名称/代码，`assetTypes=etf`）按关键词搜索 ETF。

拿到 ETF 代码后，取日线或复权数据用 `fund-share-adj` 技能的能力（`exchange_asset_daily` 的 `assetType=etf`、`etf_adj` 等）。

## 相关能力：stock_sw_industry

`stock_sw_industry` 查询单只或多只股票的申万一、二、三级行业信息：

- 参数：`tsCode`（必填，支持 `|` 或 JSON 数组批量；批量上限默认 3，超限 `BATCH_LIMIT_EXCEEDED`）。
- 业务结果：`ts_code`、`count`、`items`；`items` 每项含 `l1_code`/`l1_name`、`l2_code`/`l2_name`、`l3_code`/`l3_name`、`in_date`、`out_date`、`is_new`；没有行业数据时 `items` 为空数组。

配合方式：先用 `stock_sw_industry` 确认某只股票所在的二级/三级行业代码，再把这个 `l2_code`/`l3_code` 填进高级条件的 `industry_code`，用 `sw_industry_l2_component` 或 `sw_industry_l3_component` 批量筛同行业股票或拉同行业日线。

## 并行与批量上限

高级组与各能力的批量限制来自运行时配置，由能力内部读取和校验，调用前不需要也不能先查限额：

| 场景 | 默认值 | 可调范围 | 超限行为 |
|---|---|---|---|
| 搜索类批量：`stock_info`、`stock_search`、`index_info`、`index_search`、`asset_search`、`stock_sw_industry` | 3 | 1~20 | `BATCH_LIMIT_EXCEEDED` |
| 日线类批量：`stock_daily`、`index_daily` | 2 | 1~20 | `BATCH_LIMIT_EXCEEDED` |
| 日历批量：`is_trading_day` 的日期个数 | 50 | 1~100 | `BATCH_LIMIT_EXCEEDED` |
| 高级模式单条件 `|` 拆分的值个数 | 3 | 1~20 | `BATCH_LIMIT_EXCEEDED` |
| `exchange_asset_daily` 高级模式匹配到的成分股只数 | 500 | 1~1000 | `BATCH_LIMIT_EXCEEDED` |
| 高级搜索业务结果的预览条数 | 10 | 0~100 | 仅影响预览 |

以上默认值与范围以实际配置为准。

## 错误码

| 错误码 | 常见触发 |
|---|---|
| `INVALID_ARGUMENT` | 缺少 `mode=advanced`；`advancedQuery` 不是合法 JSON 字符串或不是对象；`asset_type` 与 `condition.type` 不匹配；条件缺少 `type` 或必填代码字段；日期不是 `YYYYMMDD`/`NONE` 或 `start_date > end_date`；`min_weight > max_weight` 或权重不是数值；`exchange_asset_daily` 高级模式传了非 `stock` 的 `asset_type` 或不支持的条件类型 |
| `BATCH_LIMIT_EXCEEDED` | 单条件 `|` 拆分的值个数超过上限；`exchange_asset_daily` 高级模式匹配到的成分股只数超过上限 |
| `UPSTREAM_ERROR` | 上游数据服务调用失败（业务数据可能同时带 `upstream_error`、`matched_stocks` 等上下文） |
| `NO_DATA` | 没有匹配到任何结果 |
| `TOOL_ERROR` | 内部异常 |

失败响应为 `{ok:false, tool, data:{}, error:{code, message, details, category}}`，`error.details.retryable` 表示是否可重试；以实际返回为准。

## 示例

以下示例的 `advancedQuery` 都按“JSON 字符串”展示（换行只为阅读，实际传参是一个字符串）。

### 示例 1：`asset_search`（stock）+ `index_component`，按沪深300成分与权重筛选

```json
{
  "capability": "asset_search",
  "params": {
    "query": "银行",
    "mode": "advanced",
    "advancedQuery": "{\"asset_type\":\"stock\",\"name\":\"银行\",\"conditions\":[{\"type\":\"index_component\",\"index_code\":\"000300.SH\",\"start_date\":\"20240101\",\"end_date\":\"20241231\",\"min_weight\":0.01}]}"
  },
  "outputFileName": "advanced_hs300_bank.csv"
}
```

期望：返回 000300.SH 在 2024 年期间、名称含“银行”、权重不低于 1% 的成分股；`match_conditions[0]` 是每只股票在区间内的 `[trade_date, weight]` 列表。

### 示例 2：`asset_search`（etf）+ `has_stock`，反查包含某股票的指数所对应的 ETF

```json
{
  "capability": "asset_search",
  "params": {
    "query": "沪深300",
    "mode": "advanced",
    "advancedQuery": "{\"asset_type\":\"etf\",\"name\":\"沪深300\",\"conditions\":[{\"type\":\"has_stock\",\"stock_code\":\"000001.SZ\",\"start_date\":\"20240101\",\"end_date\":\"20241231\"}]}"
  },
  "outputFileName": "advanced_etf_has_stock.csv"
}
```

期望：先反查 000001.SZ 在 2024 年属于哪些指数（例如 000300.SH），再列出名称含“沪深300”、跟踪 000300.SH 的 ETF（如 `510300.SH`）；结果行的 `index_code`/`index_name` 是回填的跟踪指数。

### 示例 3：`index_search` + `has_stock`，在名称匹配的指数里筛选同时包含两只股票的指数（AND）

```json
{
  "capability": "index_search",
  "params": {
    "keyword": "沪深300",
    "mode": "advanced",
    "advancedQuery": "{\"conditions\":[{\"type\":\"has_stock\",\"stock_code\":\"000001.SZ\"},{\"type\":\"has_stock\",\"stock_code\":\"600519.SH\"}]}"
  },
  "outputFileName": "advanced_index_and.csv"
}
```

期望：先按入口必填的 `keyword`（这里是「沪深300」）找名称候选指数，再筛选其中同时包含 000001.SZ 和 600519.SH 的指数；`match_conditions` 是 2 元素数组，第 0 项是 000001.SZ 的命中，第 1 项是 600519.SH 的命中。当前实现下 `keyword` 不传或传空会被入口判为缺少必填参数，传不匹配任何指数名称的关键词则不会有结果，关键词选择要按实际返回调整。

### 示例 4：`asset_search`（stock）+ `sw_industry_l3_component`

```json
{
  "capability": "asset_search",
  "params": {
    "query": "国有大型银行",
    "mode": "advanced",
    "advancedQuery": "{\"asset_type\":\"stock\",\"conditions\":[{\"type\":\"sw_industry_l3_component\",\"industry_code\":\"430101\"}]}"
  },
  "outputFileName": "advanced_sw_l3_430101.csv"
}
```

期望：返回申万三级行业代码 `430101`（国有大型银行）下的最新成分股；`match_conditions[0]` 形如 `["430101", "国有大型银行", "430000|金融"]`。

### 示例 5：`exchange_asset_daily` 高级模式，拉取沪深300成分股 2024 年 1 月日线

```json
{
  "capability": "exchange_asset_daily",
  "params": {
    "tsCode": "000300.SH",
    "assetType": "stock",
    "startDate": "20240101",
    "endDate": "20240131",
    "priceMode": "raw_ohlc",
    "mode": "advanced",
    "advancedQuery": "{\"asset_type\":\"stock\",\"conditions\":[{\"type\":\"index_component\",\"index_code\":\"000300.SH\",\"start_date\":\"20240101\",\"end_date\":\"20241231\"}]}"
  },
  "outputFileName": "advanced_hs300_constituents_daily.csv"
}
```

期望：先按条件解析出 000300.SH 在 2024 年的成分股，再批量拉取这些股票 2024-01-01 至 2024-01-31 的未复权日线；高级模式下 `tsCode`、`assetType` 不参与筛选，但统一入口要求这两个键必填非空，所以仍需保留占位值。该能力的完整参数说明见 `/sandbox/skills/fund-share-adj/SKILL.md`。

### 示例 6：单条件 `|` 拆分超限（默认 3）

```json
{
  "capability": "asset_search",
  "params": {
    "query": "银行",
    "mode": "advanced",
    "advancedQuery": "{\"asset_type\":\"stock\",\"conditions\":[{\"type\":\"index_component\",\"index_code\":\"000001.SZ|000002.SZ|000003.SZ|000004.SZ\"}]}"
  },
  "outputFileName": "advanced_limit.csv"
}
```

期望：返回 `BATCH_LIMIT_EXCEEDED`（4 > 3）。要么减少 `|` 的数量，要么确认运行时上限是否已被运维调大。

### 示例 7：`index_component` 两端都是 `NONE`，取最新公告期快照

```json
{
  "capability": "asset_search",
  "params": {
    "query": "沪深300",
    "mode": "advanced",
    "advancedQuery": "{\"asset_type\":\"stock\",\"conditions\":[{\"type\":\"index_component\",\"index_code\":\"000300.SH\"}]}"
  },
  "outputFileName": "advanced_latest_snapshot.csv"
}
```

期望：不传 `start_date`/`end_date` 时按两端 `NONE` 处理，只取 000300.SH 最新公告期的成分股快照；`match_conditions[0]` 通常只有 1 个 `[trade_date, weight]` 元素。
