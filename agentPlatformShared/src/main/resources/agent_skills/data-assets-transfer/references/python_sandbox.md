# Python 沙箱执行参考（python_sandbox）

本文件是 `executePython` 的参考说明，直接读本文件即可（技能形态下没有单独的指南加载工具）。主说明见 `/sandbox/skills/data-assets-transfer/SKILL.md`。技能目录 `/sandbox/skills` 是只读的，禁止写入、编辑或删除其中的文件。

`executePython` 和沙箱文件工具（`listFiles`、`readFile`、`writeFile`、`editFile`、`deleteFile`、`grepFiles`）在技能形态下仍是独立工具，直接调用，不经过 `queryBusinessData`。

## 环境说明

- 每次 `executePython` 在全新的隔离容器中运行；Python 变量与内存中的中间状态不会保留到下一次调用，跨调用只能通过持久工作区里的文件传递（见下文“持久工作区”）。
- 不要直接构造 `/sandbox/input/...` 三层存储路径，也不要传入原始 `dataset_id`、原始 `manifest_id`、scope hash 或 runId 当编号。
- `executePython` 启动后，沙箱会自动注入两个 CSV 索引（绝对路径）：
  - `/sandbox/paths_dataset.csv`：列为 `agent_run_dataset_id`、`dataset_file_path`、`from_ts_code`。
  - `/sandbox/path_manifest.csv`：列为 `agent_run_manifest_id`、`manifest_file_path`、`related_dataset_ids`。
- 返回结构：成功时 `ok=true`，`data` 里有 `stdout`（按需可能还有 `results`、`warnings`）；失败时 `ok=false`，`data` 里有 `stdout`、`stderr`，`error` 里有 `code`、`message`、`retryable`、`action`（以实际返回为准）。
- 大文件不要整段 `print` 到输出里，只打印形状、列名、前几行或聚合结果。

## 快速开始

启用持久工作区时，常见写法是直接读取 `queryBusinessData` 写出的 CSV，再打印摘要：

```python
import pandas as pd

df = pd.read_csv("query_result.csv")
print(df.shape)
print(df.columns.tolist())
print(df.head(3))
```

如果数据来自数据集或 manifest，先用 `list_my_data` 确认编号，再挂载读取：

```python
from af_dataset_loader import load_datasets

by_code = load_datasets("1")
for from_ts_code, frame in by_code.items():
    print(from_ts_code, frame.shape, frame.columns.tolist())
```

注意：启用持久工作区时，相对路径对应 `/sandbox/workspace` 下的文件；未启用时，相对路径对应本次调用的临时目录，文件不会保留到下一次调用。

## 运行内编号规则

- `dataset_ids` 与 `manifest_ids` 都是当前运行的 **运行内整数编号**，不是原始 `dataset_id`、`manifest_id` 字符串，也不是文件路径或 scope hash。
- 数据集编号空间与 manifest 编号空间相互独立，均从 1 开始。
- 单数据集：`dataset_ids: "1"`；多数据集：`dataset_ids: "1,3"`。
- 数据已打包成 manifest 时，优先使用 `manifest_ids`，例如 `manifest_ids: "1"` 或 `"1,2"`。
- `dataset_ids` 还可以包含 `ds_` 开头的平台对象编号（例如 `"1,ds_0123abcd"`，运行内编号与 `ds_` 可以混写）；`manifest_ids` 只接受运行内 manifest 编号。
- `dataset_ids` / `manifest_ids` 工具参数可以逗号分隔，也可以写成 JSON 数组字符串（如 `"[1,2]"`）；Python 代码里推荐每次向 `load_datasets` / `load_manifest` 传一个编号，多个编号用循环逐个加载后合并。
- 不确定编号时，先调用 `list_my_data`（`query_type: "dataset"` 或 `"manifest"`）查询；也可以看 `queryBusinessData` 返回的 `meta.dataset_number`。
- `executePython` 报错 `ILLEGAL_RUN_LEVEL_IDS` 时，`error.details` 会给出 `legal_dataset_numbers` 与 `legal_manifest_numbers`，从这两个列表取值重试。

## af_dataset_loader（已预置）

沙箱执行环境已预置 `af_dataset_loader.py`（在沙箱的 Python 路径里），可以直接导入 `load_manifest`、`load_datasets`、`read_dataset_file`：

```python
from af_dataset_loader import load_manifest, load_datasets

# 按运行内 manifest 编号读取
result = load_manifest("1")
df = result.frame
print(result.failed_members, result.skipped_members)

# 按运行内 dataset 编号读取
dfs = load_datasets("1")
for from_ts_code, frame in dfs.items():
    print(from_ts_code, frame.shape)

# 多数据集：工具参数传 dataset_ids="1,3"，代码里逐个加载更稳妥
datasets = {}
for ds_id in ["1", "3"]:
    datasets.update(load_datasets(ds_id))
```

- `load_datasets("1")` 返回 `dict[from_ts_code, DataFrame]`；`load_manifest("1")` 返回带 `frame`、`failed_members`、`skipped_members` 的结果对象。
- 加载器支持登记的 JSON、CSV 和 Parquet；路径索引是 CSV，数据文件本身不一定是 CSV，不要对所有路径直接 `pd.read_csv`。
- JSON 记录的表格位置由 `/sandbox/paths_dataset_meta.json` 里的 `recordsPath` 指定（顶层对象数组）；没有 `recordsPath` 时，根对象作为一行、对象数组作为多行。嵌套列表和字典保持原样，不自动展开；空数组保留元数据里的列。其他 JSON 结构（不是对象也不是对象数组）需要用解析后的路径配合 `json.load` 读取。
- `from_ts_code` 可能是 `UNCERTAIN`，仅表示系统无法从工具入参简单判定资产代码，不代表数据损坏。加载器在运行内模式下会把空值或 `UNCERTAIN` 的键换成数据集编号，合并后以数据里的 `ts_code` 列为准（以实际返回为准）。
- 加载器还能接受 `usecols`、`dtype` 参数；大表只取需要的列时可以直接传，减少内存占用。

## 手动读取 CSV 索引

需要自行控制读取方式时，可以读这两个索引；要按实际格式读取文件，使用 `read_dataset_file`：

```python
import json
import pandas as pd
from pathlib import Path
from af_dataset_loader import read_dataset_file

# dataset 索引
ds_idx = pd.read_csv("/sandbox/paths_dataset.csv")
path = ds_idx[ds_idx["agent_run_dataset_id"] == 1].iloc[0]["dataset_file_path"]
with open("/sandbox/paths_dataset_meta.json", encoding="utf-8") as handle:
    metadata = json.load(handle)["datasets"]["1"]
df = read_dataset_file(Path(path), metadata)

# manifest 索引
mf_idx = pd.read_csv("/sandbox/path_manifest.csv")
manifest_path = mf_idx[mf_idx["agent_run_manifest_id"] == 1].iloc[0]["manifest_file_path"]
```

说明：

- `/sandbox/paths_dataset_meta.json` 与 `/sandbox/path_manifest_meta.json` 按运行内编号存放 `format`、`recordsPath`、`columns`、`readProfiles` 等元数据；缺少某个文件时按空元数据处理。
- 索引文件里 `agent_run_manifest_id == 1` 与 `agent_run_dataset_id == 1` 指向的是两个不同编号空间的对象，不要混用。
- `manifest_file_path` 可能是只读输入目录下的 `manifest.json` 路径；读它可以用 `readFile`、`grepFiles` 或 `executePython` 里的 `json.load`。

## 参数要求

- `code`：必填，要执行的 Python 源码字符串。
- 临时沙箱（当前运行未启用持久工作区）的 `dataset_ids` 与 `manifest_ids` 至少传一个；当前运行已启用持久工作区时，后续调用可以两个都不传，只读取前一次调用留在工作区的文件。
- `libraries`：可选，逗号分隔的额外 pip 包，例如 `"numpy,pandas"`；优先使用预装库，减少安装延迟。
- `timeout_seconds`：可选整数，默认 30；超时时间以实际配置为准。

参数示例（`executePython` 是独立工具，直接调用，不经过 `queryBusinessData`）：

```json
{
  "code": "import pandas as pd\nprint(pd.__version__)",
  "dataset_ids": "1",
  "manifest_ids": "",
  "libraries": "pandas",
  "timeout_seconds": 30
}
```

## 持久工作区

- 是否启用持久工作区由当前运行决定（运行创建时冻结在运行配置里）。启用时，`executePython` 子进程的工作目录是容器内的 `/sandbox/workspace`，也就是这次运行的工作区目录。
- 启用持久工作区时，同一运行内多次 `executePython` 调用共享当前工作目录里的文件；`queryBusinessData` 写出的 `/sandbox/workspace/<outputFileName>` 文件、`writeFile` 写入的文件，都可以在 Python 里用相对路径（或 `/sandbox/workspace/<文件名>`）直接读取。写文件也用相对路径，下一次调用才能读到。
- 启用持久工作区时，`dataset_ids` 与 `manifest_ids` 可以为空，只处理工作区已有文件；但仍可用 `dataset_ids`/`manifest_ids` 挂载新数据。工作区文件的大小同样受单文件与工作区总量 30 MiB 限制。
- 操作已有文件前，先列目录并查看相关文件开头（用 `listFiles`、`readFile`，或在 Python 里查看文件头），不要凭记忆覆盖；建议在工作区里维护一个小的 `WORKSPACE_FILES.md`，记录创建了哪些文件、各是什么内容、后续哪一步会用到（这是建议，不是成功执行的必要条件）。
- 一次失败的写入、超时或被取消的写入可能让工作区进入不可用状态；后续调用可能返回 `WORKSPACE_DIRTY`、`WORKSPACE_DELETING`、`WORKSPACE_DELETED`、`WORKSPACE_EXPIRED`、`WORKSPACE_CLEANUP_IN_PROGRESS`、`WORKSPACE_ACQUIRE_UNAVAILABLE`、`WORKSPACE_IDENTITY_CONFLICT` 等错误码（以实际返回为准），此时按错误消息处理或说明工作区不可用。
- 未启用持久工作区时，每次 `executePython` 使用独立的临时目录，`/tmp` 和当前工作目录里的文件不会保留到下一次调用，也看不到前一次调用的输出；每次调用需要重新通过 `dataset_ids`/`manifest_ids` 挂载所需数据。

## 预装库

`numpy`、`pandas`、`matplotlib`、`scipy` 已预装；优先使用预装库，减少安装延迟。确有需要时再通过 `libraries` 指定额外包。

## 错误恢复

- `MISSING_IDS`：当前运行未启用持久工作区，且 `dataset_ids` 与 `manifest_ids` 都为空；至少传一个。
- `ILLEGAL_RUN_LEVEL_IDS`：编号不在当前运行的合法集合；用 `error.details` 里的 `legal_dataset_numbers` / `legal_manifest_numbers` 重试，或先调用 `list_my_data`。
- `RUN_LEVEL_IDS_UNAVAILABLE`：当前没有活动运行或运行登记表未就绪；等待运行开始或检查运行上下文。
- `MANIFEST_MEMBERS_UNAVAILABLE`：选中的 manifest 在当前运行里没有可解析的成员数据集；先核对 manifest 编号与成员数据集。
- `PLATFORM_OBJECT_UNAVAILABLE` / `PLATFORM_OBJECT_CHECKSUM_MISMATCH`：`ds_` 平台对象读不到或内容完整性校验失败；不要盲目重试，向用户说明。
- `TASK_FAILED` / `NON_ZERO_EXIT`：代码抛异常或退出码非零；读 stderr 里的 Python traceback，修正后重试。
- 连续 2 次失败均与编号或路径有关时，停止重试，改为调用 `list_my_data` 或换用其他工具策略。

## 常见问题

- `ModuleNotFoundError: af_dataset_loader`：当前沙箱没有挂载加载器；改为直接读 `/sandbox/paths_dataset.csv` 或 `/sandbox/path_manifest.csv` 并自行按格式读取，或在最终回答里说明加载器不可用。
- 读到的 `df` 为空：先确认编号属于本次运行，再看 `load_manifest` 的 `failed_members` / `skipped_members`；不要把空表直接当成“没有数据”下结论。
- `KeyError` 或列不存在：先用 `list_my_data` 的 `columns` 或 `df.columns` 核对列名；不同数据集的列名和日期格式可能不同。
- 写 `/sandbox/skills/...` 或 `/sandbox/input/...` 报权限错误：这两个目录只读；中间文件写到工作区（`/sandbox/workspace/...`）或产物目录 `AF_TASK_ARTIFACT_DIR`。
- 下一次调用读不到上一次写的文件：确认当前运行是否启用持久工作区，以及写入的是相对路径还是 `/tmp`；`/tmp` 不会跨调用保留。
- `ILLEGAL_RUN_LEVEL_IDS` 反复出现：不要再猜编号，直接调用 `list_my_data` 取合法编号后重试。

## 保存图表与数据文件

- 只把交给用户的图表和数据表写入环境变量 `AF_TASK_ARTIFACT_DIR` 的顶层目录，不要写入子目录。平台只收集该目录的顶层文件。
- 单次任务全部产物压缩后不超过 4 兆字节。
- 使用有业务含义的中文或英文文件名，推荐 `<研究对象>_<指标或图表类型>_<日期>.png`，例如 `贵州茅台_近一年收盘价与均线_2025.png`。
- 不要使用 UUID、哈希、随机字符，也不要使用 `output.png`、`figure1.png`、`result.csv`、`tmp.png` 这类占位名。一次调用产出多份文件时，各自使用能区分的名字。
- 不要把当前这次执行的 `.py` 脚本再写入产物目录：平台已经从运行事件自动归档计算脚本。
- 沙箱已预装开源中文字体（Noto Sans CJK SC）和 240 DPI（每英寸像素点数）金融图表默认样式，直接调用 `savefig` 保存；需要定制时仍可使用 `plt.rcParams` 覆盖。

## 图内文字五条

1. 标题使用左对齐单行短标题，写明统计口径与单位，不要使用正副双行标题。
2. 横轴已是日期、月份或季度时，不要再把「日期」「时间」「季度」作为轴名。
3. 不要在图底或四角添加「数据来源：AlphaFrog」「仅供参考」「由 Python 自动生成」等注释。
4. 不要在每个柱顶或折线点标注数字；只标注 1 到 2 个关键极值或期末值。
5. 图例无边框，横排放在顶部。

## 与 queryBusinessData、文件工具的关系

- `queryBusinessData` 把完整结果写入 `/sandbox/workspace/<outputFileName>`，响应只给 `path`、`columns`、`row_count`、`truncated`、最多 5 行 `preview_rows` 或前 2000 字符 `preview_text`。后续读取完整文件用 `readFile`、`grepFiles` 或 `executePython`。
- 工作区里的 CSV/JSON 文件（包括 `queryBusinessData` 写出的文件）用 `executePython` 处理；`query_dataset` 只能查当前运行登记表里的数据集，不能查工作区文件。
- 启用持久工作区时，`executePython` 的工作目录就是 `/sandbox/workspace`，可以直接读工作区里的结果文件；未启用持久工作区时，`executePython` 是临时沙箱，不能依赖工作区文件，只能用 `dataset_ids`/`manifest_ids` 挂载的数据（以实际返回为准）。
- `listFiles`、`readFile`、`writeFile`、`editFile`、`deleteFile`、`grepFiles` 与 `executePython` 都是独立工具，直接调用，不经过 `queryBusinessData`；技能目录 `/sandbox/skills` 与输入目录 `/sandbox/input` 只读，不能写入。
