# 用户数据资产与结果转存（data-assets-transfer）

本技能覆盖本次运行已落盘数据资产的查看（数据集与 manifest）、对本次运行的数据集做只读 SQL 统计，以及按用户明确要求把本次运行的数据集转存为平台数据对象。

先看通用约定：

- 技能目录 `/sandbox/skills` 是只读的，禁止写入、编辑或删除其中的文件。
- 业务数据统一调用 `queryBusinessData`，传三个键：
  - `capability`：能力名，见下方能力表。
  - `params`：参数对象，键名严格按本文档；传入该能力不认识的键会返回 `INVALID_ARGUMENT`。
  - `outputFileName`：工作区内的文件名，不含路径分隔符；长度不超过 120；只允许中文、字母、数字与 `._-`；不能以点开头、不能包含 `..`；不能是隐藏文件、敏感文件或云端同步排除名单中的名字（如 `.git`、`.env`、`*.log`）。结果写到 `/sandbox/workspace/<outputFileName>`，同名文件会被覆盖。
- 先读本文档再调用，不要凭记忆猜参数名或返回字段。
- `executePython` 与沙箱文件工具（`listFiles`、`readFile`、`writeFile`、`editFile`、`deleteFile`、`grepFiles`）在技能形态下仍是独立工具，直接调用，不经过 `queryBusinessData`。

成功响应的结构：

```json
{
  "ok": true,
  "tool": "queryBusinessData",
  "data": {
    "capability": "query_dataset",
    "path": "/sandbox/workspace/query_result.csv",
    "format": "csv",
    "columns": ["row_count"],
    "row_count": 1,
    "total_row_count": 1,
    "truncated": false,
    "size_bytes": 16,
    "preview_rows": [{"row_count": 240}],
    "preview_text": null,
    "note": null,
    "meta": {
      "dataset_id": null,
      "dataset_number": null,
      "row_cap": 100,
      "truncated_by_source": false,
      "truncated_by_size": false
    }
  },
  "error": null
}
```

要点说明：

- `format` 为 `csv` 或 `json`。`csv` 是 UTF-8 编码、第一行表头、之后是数据行、行尾 `\r\n`，`preview_rows` 最多 5 行；`json` 的 `preview_text` 是结果 JSON 的前 2000 个字符，`preview_rows` 为 `null`。
- `row_count` 是实际写入文件的数据行数（CSV 不含表头；JSON 文件为 1），`total_row_count` 是来源总行数（来源没给或 JSON 文件时为 `null`）；`truncated` 表示是否截断，`meta.truncated_by_source` 与 `meta.truncated_by_size` 分别说明是来源截断还是超过写入软上限截断。
- 整个成功信封控制在约 8 KiB 内；完整结果在 `data.path` 指向的 `/sandbox/workspace/...` 文件里，用 `readFile`、`grepFiles` 或 `executePython` 继续处理。
- 表格结果软上限 16 MiB：超过时按整行截断，只写入能放下的前若干完整行，并在 `note` 与 `meta.truncated_by_size` 说明，调用仍然成功。
- JSON 结果超过 16 MiB 直接返回 `RESULT_TOO_LARGE`，不写工作区文件。
- 工作区总量与单文件硬上限 30 MiB；写文件时还可能返回 `WORKSPACE_TOO_LARGE`、`WORKSPACE_TOO_MANY_ENTRIES`、`WORKSPACE_BUSY`（可稍后重试）等错误码（以实际返回为准）。
- 沙箱文件服务不可用返回 `SANDBOX_UNAVAILABLE`。

失败响应结构为 `{ok:false, tool:"queryBusinessData", data:{}, error:{code, message, details, category}}`，示例：

```json
{
  "ok": false,
  "tool": "queryBusinessData",
  "data": {},
  "error": {
    "code": "INVALID_ARGUMENT",
    "message": "能力 query_dataset 缺少必填参数：dataset_ids；详见 /sandbox/skills/data-assets-transfer/SKILL.md",
    "details": {
      "capability": "query_dataset",
      "missing_params": ["dataset_ids"],
      "skill_doc": "/sandbox/skills/data-assets-transfer/SKILL.md"
    },
    "category": "INVALID_ARGUMENT"
  }
}
```

`details` 里通常有 `capability` 与 `retryable`（以实际返回为准）；`code`、`message` 与 `details` 的具体内容以实际返回为准，示例只说明结构。

常见错误码：

`INVALID_ARGUMENT`、`TOOL_PERMISSION_DENIED`、`TOOL_CALL_BUDGET_EXCEEDED`、`TOOL_PERMISSION_CHECK_UNAVAILABLE`、`CAPABILITY_DISABLED`、`WRITE_PERMISSION_DENIED`、`READ_ONLY_SCENARIO_FORBIDDEN`、`INVALID_DATASET_ID`、`RESULT_TOO_LARGE`、`ILLEGAL_RUN_LEVEL_IDS`、`SESSION_QUERY_IN_PROGRESS`、`STATEMENT_TIMEOUT`、`QUERY_RESULT_TOO_LARGE`、`SQL_FAILED`、`SANDBOX_UNAVAILABLE`、`TOOL_ERROR`。

其中权限、配额、能力开关、写入守卫类错误（如 `TOOL_PERMISSION_DENIED`、`TOOL_CALL_BUDGET_EXCEEDED`、`TOOL_PERMISSION_CHECK_UNAVAILABLE`、`CAPABILITY_DISABLED`、`WRITE_PERMISSION_DENIED`、`READ_ONLY_SCENARIO_FORBIDDEN`）一般不可重试，应读取 `details.retryable` 和 `message` 后调整做法；标了 `retryable=true` 的暂时性错误（如 `SESSION_QUERY_IN_PROGRESS`、`STATEMENT_TIMEOUT`、`QUERY_SLOTS_BUSY`、`WORKSPACE_BUSY`）可以稍后重试。

## 何时使用

- 查看本次运行已有的数据集与 manifest，或按标的代码、关键字定位某个数据集：用 `list_my_data`。
- 对本次运行已登记的数据集做只读 SQL 分析（筛选、连接、分组聚合、排序、Top-N 等）：用 `query_dataset`。
- 按用户明确要求，把本次运行的一个数据集转存为平台数据对象：用 `promote_dataset`。用户没有明确要求转存时，不要主动调用。
- 工作区里已经有 CSV 或 JSON 文件（包括 `queryBusinessData` 写出的文件、文本文件工具写出的文件）时，直接用 `executePython` 处理，不经过 `query_dataset`；`query_dataset` 只能查当前运行登记表里的数据集。

不适用本技能的场景：股票、指数、基金、财报等业务数据的查询在自己的领域技能里；本技能只负责资产查看、数据集 SQL 分析和结果转存。

推荐流程：

1. 先确认本次运行有哪些数据集和 manifest：用 `list_my_data`，或者看上一步业务数据返回信封里的 `meta.dataset_id`、`meta.dataset_number`、`agent_run_dataset_id`。
2. 需要在数据集之间做筛选、连接、分组聚合时，用 `query_dataset` 写只读 SQL，结果落成工作区 CSV。
3. 需要对 CSV 或 JSON 做进一步计算、统计或画图时，把工作区文件交给 `executePython`。
4. 只有在用户明确要求把结果沉淀为平台数据对象时，才用 `promote_dataset`；转存后记下返回的 `ds_` 开头编号，供后续运行挂载使用。

## 能力表

| 能力名 | 原工具名 | 用途 |
|---|---|---|
| `list_my_data` | listMyData | 列出本次运行已落盘的数据集与 manifest（支持按标的代码过滤、分页，以及按内容 grep 数据集文件） |
| `query_dataset` | queryDataset | 对本次运行已登记的数据集执行只读 SQL（DuckDB），返回表格结果 |
| `promote_dataset` | promoteDatasetToPlatform | 把本次运行的一个数据集转存为平台数据对象（**写操作**，仅在用户明确要求时调用） |

## 参数与格式

### list_my_data

| 键名 | 必填 | 类型 | 格式 | 默认值 | 可选值 | 说明 |
|---|---|---|---|---|---|---|
| query_type | 是（入口必填） | 字符串 | 单词 | 无 | `dataset`、`manifest`（也接受 `datasets`、`manifests` 别名） | 查询类型；不传或空白在入口返回 `INVALID_ARGUMENT`；传了非法值由原能力返回 `INVALID_QUERY_TYPE` |
| from_ts_code | 否 | 字符串 | 标的代码片段 | 无 | — | 按条目的 `from_ts_code` 子串过滤（`#` 分隔的多代码同样按子串匹配） |
| grep | 否 | 字符串 | 非空文本 | 无 | — | 仅在 `query_type=dataset` 时对数据集原始文件内容做不区分大小写的子串匹配；不能用来查 manifest（`query_type=manifest` 时即使传了 `grep` 也按普通列表返回，以实际返回为准） |
| file_offset | 否 | 整数 | ≥ 0 | 0 | — | 仅 `grep` 时生效，从第几个数据集开始扫描 |
| file_limit | 否 | 整数 | > 0 | 全部 | — | 仅 `grep` 时生效，最多扫描几个数据集 |
| offset | 否 | 整数 | ≥ 0 | 0 | — | 非 grep 模式的分页起始 |
| limit | 否 | 整数 | 1~200 | 50 | — | 非 grep 模式的单页返回上限，超过 200 按 200 处理 |
| related_dataset_ids | 否 | 字符串 | 用 `#` 分隔的运行内数据集编号 | 无 | — | 仅 `query_type=manifest` 时生效，过滤关联数据集包含任一指定编号的 manifest |

输出说明：

- 结果为 JSON，完整内容写到工作区的 `.json` 文件，响应里用 `preview_text` 给前 2000 个字符作为预览。
- 非 grep 模式的 JSON 结构为 `{query_type, run_id, total_matched, returned_count, offset, limit, entries[]}`。
- `entries[]` 每个条目包含：`number`（本次运行内的数据集或 manifest 编号）、`fromTsCode`、`artifactType`、`rowCount`、`bytes`、`columns`、`recommendedUsecols`、`recommendedDtype`、`readProfiles`、`metadataStatus`；manifest 条目还包含 `relatedDatasetNumbers`（它关联的运行内数据集编号）。
- grep 模式的 JSON 结构为 `{query_type:"dataset", run_id, file_offset, file_limit, matched_count, returned_count, matches[]}`；`matches[]` 每个命中包含 `dataset_number`、`from_ts_code`、`match_count`、`snippet_preview`（第一条命中行，超过 200 字符会截断加 `...`），按命中次数降序、同次数按 `dataset_number` 升序排列。
- 大于 10 MiB 的数据集文件会被跳过、不计入 grep 命中（不会报错，以实际返回为准）。
- 条目字段怎么读：`number` 是本次运行内的编号，只在本运行有效；`fromTsCode` 可能是 `UNCERTAIN`，只表示系统无法从工具入参简单判定资产代码，不代表数据损坏；`columns`、`recommendedUsecols`、`recommendedDtype`、`readProfiles` 来自数据集元数据，可用于挑选列和类型；manifest 条目的 `relatedDatasetNumbers` 列出它包含哪些运行内数据集编号。
- `grep` 模式用于在已落盘的数据集文件里定位某个关键字出现在哪些数据集（例如某只股票代码、某段文本），命中只给条数和一条片段，要取完整数据应使用 `matches[].dataset_number` 对应的数据集。
- **当前实现没有 `platform_objects` 字段**：这个结果里只有本次运行落盘的数据集与 manifest，没有平台数据对象清单。平台对象用 `ds_` 开头的 ID 在 `query_dataset` 或 `executePython` 中使用（以实际返回为准）。
- 条目里的 `number` 就是后续 `query_dataset`、`promote_dataset`、`executePython` 要传的运行内编号或参数依据。

### query_dataset

| 键名 | 必填 | 类型 | 格式 | 默认值 | 可选值 | 说明 |
|---|---|---|---|---|---|---|
| sql | 是 | 字符串 | 单条只读 SQL（DuckDB 语法） | 无 | — | 只接受单条语句；空白返回 `MISSING_SQL`；无需也不应自己调用 `read_csv`、`read_parquet` 等文件读取函数 |
| dataset_ids | 是（入口必填） | 字符串 | 运行内数据集编号，逗号分隔（如 `1` 或 `1,2`）或 JSON 数组字符串（如 `["1","2"]`） | 无 | — | 不传或空白在入口返回 `INVALID_ARGUMENT`；也支持本次运行登记过的 `dataset_id` 以及平台对象 `ds_...`；非法编号返回 `ILLEGAL_RUN_LEVEL_IDS`（`details` 给 `illegal_dataset_refs` 与 `legal_dataset_numbers`，可重试） |
| product_tier | 否 | 字符串 | 档位名 | `INTERACTIVE` | `INTERACTIVE`、`BACKGROUND` | `INTERACTIVE` 为 30 秒超时、最多 100 行；`BACKGROUND` 为 120 秒超时、最多 1000 行；其它值返回 `UNKNOWN_TIER`（`details` 给 `legal_tiers`） |

输出与行为：

- 每个选中的数据集在当前查询里以一张内存临时表暴露，表名是 `t<运行内编号>`：编号 1 的数据集叫 `t1`，编号 2 叫 `t2`，以此类推；只能查询 `dataset_ids` 选中的表，不能读任意本机文件或访问网络。
- 表格列名与类型先通过 `list_my_data` 的 `columns` 查看；CSV、Parquet 和登记的表格 JSON 按实际格式挂载。
- `dataset_ids` 直接传尚未挂载的 `ds_...` 时，会先把它挂载到本次运行登记表再建表，实际表名以挂载后分配的编号为准（不确定时先 `list_my_data` 或看业务数据返回的 `meta`）。
- 单次结果体积上限约 900 KiB：超限返回 `QUERY_RESULT_TOO_LARGE`（收窄查询，减少列或行）；日期时间列为 ISO 字符串，小数为浮点，二进制列为 base64。
- 同一用户同一时刻只允许一条查询，并发会返回 `SESSION_QUERY_IN_PROGRESS`（可重试）；查询槽位已满返回 `QUERY_SLOTS_BUSY`（可重试）。
- 语句超时返回 `STATEMENT_TIMEOUT`（可重试，不返回部分行）；SQL 错误返回 `SQL_FAILED`；不支持的源格式返回 `UNSUPPORTED_DATASET_FORMAT`；平台对象不可用返回 `PLATFORM_OBJECT_UNAVAILABLE`（以实际返回为准）。
- 返回的表格（`columns`、`rows`、`row_count`、`row_cap`、`truncated` 等）经统一入口落盘为 CSV 文件；`meta.row_cap` 保留档位行数上限，`meta.truncated_by_source` 反映是否因行数上限被截断。
- 行数超过档位上限会被截断并标记 `truncated`；需要更多行时换 `BACKGROUND` 档，或先在 SQL 里聚合、筛选。
- 工作区文件（包括 `queryBusinessData` 生成的文件）不能直接用 `query_dataset` 查，应该用 `executePython`（pandas 等）处理。

两个档位的对照：

| 档位 | 语句超时 | 最多返回行数 | 适用场景 |
|---|---|---|---|
| `INTERACTIVE`（默认） | 30 秒 | 100 行 | 交互式查看、小结果集统计、先看数据长什么样 |
| `BACKGROUND` | 120 秒 | 1000 行 | 稍重的聚合或窗口计算、明确需要超过 100 行结果 |

SQL 写法建议：

- 先写一条轻量查询确认表名和列名，例如 `SELECT * FROM t1 LIMIT 5`；列名以 `list_my_data` 的 `columns` 或业务数据返回的 `columns` 为准。
- 需要多行结果时先在 SQL 里聚合或排序取前若干行，例如 `SELECT ts_code, COUNT(*) AS n FROM t1 GROUP BY ts_code ORDER BY n DESC LIMIT 10`，避免直接拉宽表触发约 900 KiB 的体积上限。
- 时间或日期字段的格式先看列样例；只做比较或分组即可，不要在 SQL 里读取本机文件。

### promote_dataset

**写操作**：把当前运行的一个数据集转存为平台数据对象。仅在用户明确要求转存时调用；用户没有明确要求时不要主动转存。

| 键名 | 必填 | 类型 | 格式 | 默认值 | 可选值 | 说明 |
|---|---|---|---|---|---|---|
| dataset_id | 是 | 字符串 | 运行内数据集编号（如 `1`）或本次登记过的 `dataset_id` | 无 | — | 来自业务数据返回的 `meta.dataset_id` / `meta.dataset_number`、`list_my_data` 的 `entries[].number` 或对应数据集；不能传工作区文件名；非法返回 `INVALID_DATASET_ID`（`details` 里可能有 `dataset_id`、`legal_dataset_numbers`） |
| name | 是 | 字符串 | 非空 | 无 | — | 平台对象名称 |
| description | 是 | 字符串 | 非空 | 无 | — | 平台对象描述 |

输出与行为：

- 只有这三个参数，不要尝试传递平台对象属性或审核字段；登记属性固定为当前用户私有、来源 USER、生成方式 AGENT。
- 只接受本次运行登记表里的数据集；传入已经是平台对象的 `ds_...` 返回 `PLATFORM_OBJECT_SELF_PROMOTE`；数据集文件不可读返回 `DATASET_FILE_UNREADABLE`；内容为空返回 `EMPTY_DATASET`；平台登记通道不可用返回 `PLATFORM_OBJECT_CHANNEL_UNAVAILABLE`；平台拒绝返回 `PLATFORM_REGISTER_REJECTED`（`details` 含平台错误码和消息，原样转述）；缺运行或用户上下文时，写入守卫可能先返回 `WRITE_PERMISSION_DENIED`，原能力也可能返回 `RUN_LEVEL_IDS_UNAVAILABLE` 或 `USER_CONTEXT_UNAVAILABLE`（以实际返回为准）。
- 后端在调用登记接口前有写入守卫：先校验角色是否具备转存能力（原工具权限，未授权或配额为 0 返回 `TOOL_PERMISSION_DENIED`，`details.retryable=false`），再校验平台写入权限与只读回测场景。平台写入权限不满足返回 `WRITE_PERMISSION_DENIED`；当前运行处于纯只读回测场景返回 `READ_ONLY_SCENARIO_FORBIDDEN`。遇到这两个错误不要重试，直接告诉用户结果没有转存。
- 纯只读回测场景的识别规则：运行上下文里 `readOnlyBacktest` 或 `read_only_backtest` 为 `true` 或字符串 `"true"`，或者 `scenario` 等于 `portfolio_rule_backtest`。这是创建运行的一方写入的场景标记，用来约束回测场景不要把结果写入平台，不是权限边界；真正的权限边界是角色权限与平台写入权限校验。
- 转存内容：把该数据集已落盘的 CSV 原样作为 v1 上传。同名平台对象已存在时不重复登记，直接返回已有卡片，`note` 为「同名平台对象已存在，直接返回已有卡片，未重复登记」。
- 成功返回 JSON：`platform_object_id`（`ds_` 开头）、`name`、`version`、`row_count`、`dataset_number`、`note`（新登记时 `note` 为「对象已登记为当前用户私有平台对象（不走审核）」）；完整结果写到工作区的 `.json` 文件，响应里用 `preview_text` 预览。
- 后续运行可以在 `executePython` 的 `dataset_ids` 里挂载这个 `ds_` 平台对象（以实际返回为准）。

成功时写进工作区的 JSON 文件内容类似下面这样（响应里用 `preview_text` 给前 2000 个字符预览）：

```json
{
  "platform_object_id": "ds_0123abcd",
  "name": "贵州茅台 2025 年日线",
  "version": 1,
  "row_count": 240,
  "dataset_number": 1,
  "note": "对象已登记为当前用户私有平台对象（不走审核）"
}
```

常见失败与处理：

| 错误码 | 含义 | 怎么处理 |
|---|---|---|
| `TOOL_PERMISSION_DENIED` | 当前角色没有原工具权限或配额为 0 | 不重试，说明当前账号无转存权限 |
| `WRITE_PERMISSION_DENIED` | 当前账号或本次运行没有平台数据集写入权限 | 不重试，告诉用户结果没有转存 |
| `READ_ONLY_SCENARIO_FORBIDDEN` | 当前运行处于纯只读回测场景 | 不重试，直接给出分析结果并说明未转存 |
| `INVALID_DATASET_ID` | 编号非法或不在本次运行登记表里 | 用 `list_my_data` 或业务数据返回的 `meta` 核对编号后改参重试 |
| `PLATFORM_OBJECT_SELF_PROMOTE` | 传入的已经是一个平台对象 `ds_...` | 直接引用原来的 `ds_` 对象，不要再次提升 |
| `DATASET_FILE_UNREADABLE` | 数据集对应的已落盘文件读不到 | 不重试，告诉用户该数据集文件不可读 |
| `EMPTY_DATASET` | 数据集文件内容为空 | 不重试，说明没有可转存的内容 |
| `PLATFORM_OBJECT_CHANNEL_UNAVAILABLE` | 平台数据对象登记通道未接线或不可用 | 不重试，说明当前环境不能转存 |
| `PLATFORM_REGISTER_REJECTED` | 平台拒绝了这次登记 | 把 `details` 里的平台错误码和消息原样转述给用户，按提示改参 |

## 输出与后续处理

- `list_my_data`、`promote_dataset` 的结果是 JSON 文件：用 `readFile` 读取，或交给 `executePython` 解析；`preview_text` 只有开头 2000 个字符，完整内容在 `data.path` 指向的文件里。
- `query_dataset` 的结果是 CSV 文件：响应里 `preview_rows` 最多 5 行，完整数据在 `data.path` 指向的 `/sandbox/workspace/...` 文件里，用 `readFile`、`grepFiles` 或 `executePython` 读取和处理；其它业务能力的表格结果也是 CSV 文件，非表格结果按 JSON 文件处理。
- 业务数据返回的 `meta.dataset_id`、`meta.dataset_number`（以及原结果里的 `agent_run_dataset_id`）可用于后续 `query_dataset` 的 `dataset_ids`、`promote_dataset` 的 `dataset_id` 或 `executePython` 的 `dataset_ids`。
- 工作区文件（包括 `queryBusinessData` 写出的 CSV 或 JSON）一律用 `executePython` 处理，不要用 `query_dataset`；`query_dataset` 只认本次运行登记表里的数据集。

几个直接调用（不经过 `queryBusinessData`）的文件工具，按需选用：

- `readFile`：按行分页读文本文件。`path` 指向工作区文件；`offset` 是起始行（默认 1），`limit` 是行数（默认 200，上限 2000），超长行可用 `byteOffset` 在行内续读；返回 `text`、`next_offset`、`next_byte_offset`、`truncated`、`line_truncated`、`size_bytes`。单次最多返回约 20 万字符，只接受 UTF-8 文本，二进制文件改用 `executePython`；不做换行归一化（CRLF 原样保留）。
- `grepFiles`：在文本文件里检索内容。`path` 默认工作区根；`query` 为检索文本，`regex` 指定是否按正则（默认纯文本），`case_sensitive` 默认区分大小写，`max_matches` 默认 100、上限 500，每条命中行截断到 500 字符；会跳过二进制文件、大于 10 MiB 的文件、软链接与特殊文件。
- `listFiles`：列出沙箱目录内容或按文件名匹配。`path` 可指向工作区、只读技能目录（`/sandbox/skills/...`）或只读输入数据（`/sandbox/input/<根名>/...`）；`pattern` 为文件名通配（如 `*.csv`），`recursive` 是否递归，`max_entries` 默认 200、上限 2000。
- `writeFile`、`editFile`、`deleteFile`：只对工作区（`/sandbox/workspace/...`）可写；`/sandbox/skills` 与 `/sandbox/input` 只读，写入会被拒绝；隐藏文件、敏感文件与云端同步排除名单名字不允许创建。
- 需要 Python 环境、数据挂载与产物规则的细节，读 `references/python_sandbox.md`；需要 `executePython` 的常见坑与模板，读 `references/execute_python_tips.md`；需要了解 manifest，读 `references/dataset_manifest.md`。

## 常见坑

- `query_type` 在入口能力表里是必填参数：不传或传空会在入口直接返回 `INVALID_ARGUMENT`；传非法值由原能力返回 `INVALID_QUERY_TYPE`。总是显式传 `dataset` 或 `manifest`。
- `query_dataset` 只查本次运行登记表里的数据集；工作区里的 CSV（包括 `queryBusinessData` 生成的文件）不能用它查，改用 `executePython`。
- `dataset_ids` 用运行内整数编号（或登记过的 `dataset_id`），不要传文件名或磁盘路径；不确定编号时先调 `list_my_data`。
- SQL 表名是 `t1`、`t2` 这类 `t<编号>`，不是原数据集名；只能引用 `dataset_ids` 选中的表，不要写 `read_csv` 或访问网络。
- `INTERACTIVE` 档最多返回 100 行，超过时换 `BACKGROUND` 档（最多 1000 行）或先在 SQL 里聚合；单次结果还有约 900 KiB 体积上限，宽表要减少列或缩短文本列。
- 同一用户同一时刻只允许一条查询，遇到 `SESSION_QUERY_IN_PROGRESS` 稍后再试；批量 SQL 逐条执行，不要假设会同时启动。
- `promote_dataset` 是写操作，只在用户明确要求转存时调用；普通分析流程里不要主动转存。
- 遇到 `READ_ONLY_SCENARIO_FORBIDDEN` 或 `WRITE_PERMISSION_DENIED` 不要重试，直接说明结果没有转存；遇到 `TOOL_PERMISSION_DENIED`、`TOOL_CALL_BUDGET_EXCEEDED` 也不要重试。
- `promote_dataset` 的 `dataset_id` 不能是工作区文件名，必须是本次运行登记表里的数据集编号或 `dataset_id`；工作区文件无法直接转存。
- 同名平台对象已存在时不会重复创建，直接返回已有卡片，不要换名字反复尝试重复登记。
- `list_my_data` 的当前实现没有 `platform_objects` 字段，不要指望从这里取平台对象清单；平台对象用 `ds_` 开头的 ID 在 `query_dataset` 或 `executePython` 里使用。
- `list_my_data` 的 grep 会跳过大于 10 MiB 的文件，也可能只匹配到部分数据集；需要完整检索时缩小文件范围或改用 `executePython`。
- JSON 结果（`list_my_data`、`promote_dataset`）超过 16 MiB 会返回 `RESULT_TOO_LARGE`；表格结果超过 16 MiB 会按整行截断并给出 `note`，看 `truncated` 与 `meta.truncated_by_size`。
- `details.retryable` 为 `false` 的错误不要反复重试；`SESSION_QUERY_IN_PROGRESS`、`STATEMENT_TIMEOUT`、`QUERY_SLOTS_BUSY`、`WORKSPACE_BUSY` 等标为可重试的才稍后重试。

## 调用示例

### 示例 1：查看本次运行的数据集清单

```json
{
  "capability": "list_my_data",
  "params": {
    "query_type": "dataset",
    "limit": 20
  },
  "outputFileName": "my_data_list.json"
}
```

返回的 `entries[].number` 就是下面 SQL 查询或转存要用的运行内编号；`entries[].columns` 可以先用来查看表结构。

### 示例 2：用 `t1` 对编号 1 的数据集做只读 SQL

```json
{
  "capability": "query_dataset",
  "params": {
    "sql": "SELECT COUNT(*) AS row_count FROM t1",
    "dataset_ids": "1",
    "product_tier": "INTERACTIVE"
  },
  "outputFileName": "query_result.csv"
}
```

把 `dataset_ids` 里的 `1` 换成实际的数据集编号；如果 SQL 里的表名是 `t2`，就要把 `2` 传进 `dataset_ids`。

### 示例 3：用户明确要求后，把编号 1 的数据集转存为平台对象

仅在用户明确要求转存后调用；`dataset_id` 用实际编号或业务数据返回的 `meta.dataset_id`，不要用工作区文件名。

```json
{
  "capability": "promote_dataset",
  "params": {
    "dataset_id": "1",
    "name": "贵州茅台 2025 年日线",
    "description": "本次运行查询得到的贵州茅台 2025 年日线数据"
  },
  "outputFileName": "promote_result.json"
}
```

## 参考片段

- `/sandbox/skills/data-assets-transfer/references/dataset_manifest.md`：manifest 的概念、`manifest.json` 字段、`af_dataset_loader.load_manifest` 用法、部分失败检查、路径与编号规则。
- `/sandbox/skills/data-assets-transfer/references/python_sandbox.md`：`executePython` 的运行环境、参数要求、自动注入的 CSV 索引、`af_dataset_loader`、持久工作区、错误恢复、产物与图表规则。
- `/sandbox/skills/data-assets-transfer/references/execute_python_tips.md`：运行内编号规则、数据读取模板、`trade_date` 解析、ETF 收益计算、执行策略、失败排查顺序、产物与图表规则。
