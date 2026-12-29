# 数据集 manifest 参考（dataset_manifest）

本文件说明数据集 manifest（把多个原子数据集聚合在一起的清单）的概念、`manifest.json` 字段、在 `executePython` 里的编号规则与读取方法。主说明见 `/sandbox/skills/data-assets-transfer/SKILL.md`。技能目录 `/sandbox/skills` 是只读的，不要修改本文件或其它技能文件。

## manifest 是什么、什么时候出现

- 批量日线类查询在服务端开启 manifest 落盘时，会把多个原子数据集（通常一个标的一个数据集）聚合成一个 manifest，并在本次运行内分配一个 **运行内 manifest 编号**（整数，从 1 开始，与数据集编号相互独立）。
- 可能产生 manifest 的典型场景是通过 `queryBusinessData` 调用批量日线类能力：`stock_daily`、`index_daily` 一次传入多只标的，以及 `exchange_asset_daily` 的 ETF、美股、外汇、加密批量查询（是否产生 manifest 取决于服务端配置与查询方式，以实际返回为准）。
- 通过 `queryBusinessData` 调用这些能力时，批量结果可能附带 `manifest_id`、`manifest` 等字段；manifest 也会登记到本次运行的登记表里（以实际返回为准）。
- manifest 自身是一个逻辑数据集：它描述一组成员（每个成员是一个原子数据集），不是另一份数据副本。把它加载出来，就是把所有 `status=ready` 的成员数据集按标的合并成一张表。
- 查看本次运行有哪些 manifest：用 `list_my_data`，传 `query_type: "manifest"`。返回的 `entries[]` 每项代表一个 manifest，`number` 是运行内 manifest 编号，`artifactType`、`rowCount`、`bytes`、`columns`、`relatedDatasetNumbers` 等字段说明它的组成。
- `list_my_data` 不返回 manifest 的文件路径，也不支持用 `grep` 查 manifest 内容（`grep` 只在 `query_type=dataset` 时生效）。要查 manifest 内容，可在 `executePython` 里读 `/sandbox/path_manifest.csv` 的 `manifest_file_path`，或用 `readFile`、`grepFiles` 读该只读路径（路径以实际注入内容为准）。
- 查看成员数据集：用 `list_my_data` 传 `query_type: "dataset"`；也可以用 manifest 条目的 `relatedDatasetNumbers` 找到关联的运行内数据集编号。

## `manifest.json` 关键字段

| 字段 | 说明 |
|---|---|
| `manifestId` | 原始 manifest 标识，形如 `manifest-<dataType>-<start>-<end>-<hash8>`；仅用于诊断，不要作为 `executePython` 的入参 |
| `kind` | 固定为 `dataset_manifest`，用来区分 manifest 与原子数据集 |
| `dataType` | 数据类型，例如 `stock_daily`、`index_daily`、`etf_daily`（以实际值为准） |
| `startDate` / `endDate` | 日期区间，`YYYYMMDD` |
| `memberCount` / `readyCount` / `failedCount` / `brokenCount` | 成员总数与各状态数量 |
| `totalRowCount` / `totalBytes` | 全部 ready 成员的总行数与总字节数 |
| `columns` / `columnsSignature` | 合并后的列名列表与列签名 |
| `recommendedUsecols` / `recommendedDtype` / `readProfiles` / `metadataStatus` | 读取建议与元数据状态，可供 `load_datasets`、`load_manifest` 的 `usecols`、`dtype` 参考 |
| `members[]` | 成员列表，按 `tsCode` 升序 |
| `members[].tsCode` | 成员标的代码 |
| `members[].datasetId` | 成员数据集标识或运行内成员编号（沙箱里物化后的 manifest 中通常是关联的运行内数据集编号）；不要直接拼文件路径，交给加载器或索引解析 |
| `members[].status` | `ready` / `failed` / `skipped` / `broken` |
| `members[].rowCount` / `bytes` | 该成员的行数与字节数 |
| `members[].errorCode` / `errorMessage` | 成员失败原因，失败时有值 |
| `createdAt` | 创建时间戳 |

说明：

- 只有 `status=ready` 的成员会被加载进主表；`failed`、`skipped`、`broken` 成员不会进入主 DataFrame，但可以在加载器结果的 `failed_members` / `skipped_members` 里查看。
- 具体字段以实际读到的 manifest 文件为准，缺字段时按缺失处理，不要假设一定有值。

## `executePython` 的编号规则

- `manifest_ids` 使用**运行内 manifest 编号（整数）**，例如 `"1"` 或 `"1,2"`。
- `dataset_ids` 使用**运行内数据集编号（整数）**，例如 `"1"` 或 `"1,3"`。
- 两套编号空间相互独立，都从 1 开始，同一个数字在两边可能指向不同对象。
- 不要把原始 `manifestId`、原始 `dataset_id`、文件路径传给 `manifest_ids`；`manifest_ids` 只接受运行内 manifest 编号。
- `dataset_ids` 除了运行内数据集编号，还接受本次运行登记过的原始 `dataset_id` 与 `ds_` 开头的平台对象编号；`manifest_ids` 不接受 `ds_` 平台对象。
- 编号参数可写逗号分隔的字符串，也可写 JSON 数组字符串（如 `"[1,2]"`）；工具参数会去重并保留首次出现顺序。Python 代码里推荐每次向 `load_datasets` / `load_manifest` 传一个编号，多个编号用循环逐个加载后合并。
- 不确定编号时，先调用 `list_my_data`（`query_type: "manifest"` 或 `"dataset"`）。
- `executePython` 报错 `ILLEGAL_RUN_LEVEL_IDS` 时，`error.details` 会给出 `legal_dataset_numbers` 与 `legal_manifest_numbers`，从这两个列表取值重试。

`executePython` 参数示例（`executePython` 是独立工具，直接调用，不经过 `queryBusinessData`）：

```json
{
  "code": "from af_dataset_loader import load_manifest\nresult = load_manifest('1')\nprint(result.frame.shape)",
  "manifest_ids": "1",
  "dataset_ids": "",
  "libraries": "pandas",
  "timeout_seconds": 30
}
```

## 推荐 API

沙箱已预置 `af_dataset_loader`，可直接导入 `load_manifest`、`load_datasets`、`read_dataset_file`。

```python
from af_dataset_loader import load_manifest

# 按运行内 manifest 编号合并为单表，含 ts_code 列
result = load_manifest("1")
df = result.frame

print(result.failed_members)
print(result.skipped_members)
```

多个 manifest 时，`executePython` 的工具参数可传 `manifest_ids: "1,2"`；Python 代码里推荐逐个读取后合并：

```python
from af_dataset_loader import load_manifest
import pandas as pd

results = [load_manifest(mid) for mid in ["1", "2"]]
frames = [item.frame for item in results if not item.frame.empty]
df = pd.concat(frames, ignore_index=True) if frames else pd.DataFrame()
failed_members = [member for item in results for member in item.failed_members]
skipped_members = [member for item in results for member in item.skipped_members]
```

如果只需要某个成员数据集，或想按 `from_ts_code` 分组查看，可用 `load_datasets` 按运行内数据集编号读取（返回 `dict[from_ts_code, DataFrame]`）：

```python
from af_dataset_loader import load_datasets

by_ts_code = load_datasets("3")
for from_ts_code, frame in by_ts_code.items():
    print(from_ts_code, frame.shape)
```

查看 manifest 文件内容（字段核对、诊断部分失败原因）：

```python
import json
import pandas as pd

mf_idx = pd.read_csv("/sandbox/path_manifest.csv")
manifest_path = mf_idx[mf_idx["agent_run_manifest_id"] == 1].iloc[0]["manifest_file_path"]
with open(manifest_path, encoding="utf-8") as handle:
    manifest = json.load(handle)

print(manifest.get("memberCount"), manifest.get("readyCount"), manifest.get("failedCount"))
print([(m.get("tsCode"), m.get("status")) for m in manifest.get("members", [])])
```

manifest 文件是只读输入文件，也可以用 `readFile` 分页读取，或用 `grepFiles` 按关键字定位；长 JSON 不要整段贴到对话里，先用 `readFile`（`offset`、`limit`、`byteOffset` 控制范围）或 `executePython` 打印摘要。

## 用 manifest_ids 还是 dataset_ids

- 需求是“把这一批标的合在一起看”：数据已经被批量查询聚合成 manifest 时，优先用 `manifest_ids`，一次加载全部 ready 成员并自动带上 `ts_code` 列。
- 需求是“只看其中某几只标的”或“自己控制加载哪些数据集”：用 `dataset_ids` 传成员数据集编号，逐个 `load_datasets` 后按需合并、筛选，避免把整批数据都读进内存。
- 想看 manifest 包含哪些成员数据集：先用 `list_my_data`（`query_type: "manifest"`）看 `relatedDatasetNumbers`，或用 `executePython` 读 `manifest.json` 的 `members[]`。
- 同时传 `manifest_ids` 和 `dataset_ids` 也可以，工具会把两者都挂载；同一数据集不会重复挂载。

## 部分失败检查

批量写入可能产生 `readyCount < memberCount` 的 manifest。务必检查：

- `result.failed_members`
- `result.skipped_members`

如果 `result.frame` 为空，或某些成员缺失：

- 不要假设字段一定存在；先判断 `df.empty` 与 `df.columns`，再做计算。
- 在最终回答中说明缺失成员与缺失原因（`errorCode`、`errorMessage`），不要把部分结果当作完整标的集合（完整 universe）。
- 需要看明细时，用 `readFile` 读 `manifest_path` 指向的 JSON，或用 `executePython` 打印每个成员的 `tsCode`、`status`、`errorMessage`。
- 如果选中的 manifest 在当前运行里找不到任何可解析的成员数据集，`executePython` 会返回 `MANIFEST_MEMBERS_UNAVAILABLE`（`details` 给 `manifest_numbers` 与 `legal_dataset_numbers`）；先用 `list_my_data` 核对 manifest 编号和成员是否还存在。
- `/sandbox/paths_dataset.csv` 里的 `from_ts_code` 可能是 `UNCERTAIN`，仅表示系统无法从工具入参简单判定资产代码，不代表数据损坏。加载器在 run-level 模式下会把空值或 `UNCERTAIN` 的键换成数据集编号；合并后请以数据里的 `ts_code` 列为准（以实际返回为准）。

## 常见问题

- `load_manifest("1")` 报找不到编号：确认 `1` 是运行内 manifest 编号而不是数据集编号；两套编号独立，先用 `list_my_data` 核对。
- `load_manifest` 返回空 DataFrame：先看 `failed_members` / `skipped_members`，再看 manifest 的 `readyCount` 是否为 0；不要把空表直接当成“没有数据”下结论。
- `from_ts_code` 是 `UNCERTAIN`：不代表数据损坏；用合并后的 `ts_code` 列或成员的 `tsCode` 判断标的。
- 想知道某个成员文件的实际格式：用 `load_datasets` 读取，或查看 `/sandbox/paths_dataset_meta.json` 里对应编号的 `format` 与 `recordsPath`；数据文件不一定是 CSV，不要对所有路径直接 `pd.read_csv`。
- `members[].datasetId` 看起来像数字：沙箱里物化后的 manifest 中通常是成员数据集的运行内编号，交给加载器或索引解析，不要自己拼路径。
- 连续两次因编号或路径失败：停止重试，先 `list_my_data` 或改用其他加载方式。

## 路径规则

不要直接构造旧输入目录模板、旧 task 运行目录或任何历史 task 的路径。每次 `executePython` 都是独立沙箱，真实路径只应来自：

- `load_manifest("<运行内 manifest 编号>")` 或 `load_datasets("<运行内数据集编号>")`
- `/sandbox/path_manifest.csv` 的 `manifest_file_path`
- `/sandbox/paths_dataset.csv` 的 `dataset_file_path`

自动注入的 CSV 索引：

- `/sandbox/paths_dataset.csv`：列为 `agent_run_dataset_id`、`dataset_file_path`、`from_ts_code`。
- `/sandbox/path_manifest.csv`：列为 `agent_run_manifest_id`、`manifest_file_path`、`related_dataset_ids`（`related_dataset_ids` 用 `#` 拼接关联的运行内数据集编号）。

其它路径注意事项：

- `/sandbox/paths_dataset_meta.json` 与 `/sandbox/path_manifest_meta.json` 存放按运行内编号索引的元数据（格式、`recordsPath`、列名、读取建议等），加载器会自动读取；也可以在 `executePython` 里打开查看。
- 沙箱会把每个 manifest 物化一份可用的 `manifest.json`（成员指向运行内数据集编号），并把路径写进 `/sandbox/path_manifest.csv` 的 `manifest_file_path`；无论原始 manifest 是否有落盘文件，都以 `/sandbox/path_manifest.csv` 里的实际路径为准。
- 这些索引文件和输入数据文件都在只读输入目录下；要写文件只能用工作区（`/sandbox/workspace/...`），不要尝试修改索引或输入文件。
- 需要预览工作区结果文件时，用 `readFile`；需要检索内容时，用 `grepFiles`；需要计算或画图时，用 `executePython`。这些工具在技能形态下都是独立工具，直接调用，不经过 `queryBusinessData`。
