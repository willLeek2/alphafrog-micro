# executePython 常见陷阱与模板

本文件整理 `executePython` 的高频坑、数据读取模板、日期解析与产物规则，直接读本文件即可。主说明见 `/sandbox/skills/data-assets-transfer/SKILL.md`，环境与参数细节见 `/sandbox/skills/data-assets-transfer/references/python_sandbox.md`。技能目录 `/sandbox/skills` 是只读的，禁止写入、编辑或删除其中的文件。

`executePython` 和沙箱文件工具（`listFiles`、`readFile`、`writeFile`、`editFile`、`deleteFile`、`grepFiles`）在技能形态下仍是独立工具，直接调用，不经过 `queryBusinessData`。

## 运行内编号（最重要）

- `dataset_ids` / `manifest_ids` 必须是当前运行的 **运行内整数编号**，不是原始 `dataset_id` / `manifest_id` 字符串，也不是文件路径或 scope hash。
- 数据集编号空间与 manifest 编号空间相互独立，均从 1 开始。
- 单数据集：`dataset_ids: "1"`；多数据集：`dataset_ids: "1,3"`。
- 数据已打包成 manifest 时，优先使用 `manifest_ids`，例如 `manifest_ids: "1"`。
- `dataset_ids` 可以混写 `ds_` 开头的平台对象编号（例如 `"1,ds_0123abcd"`）；`manifest_ids` 只接受运行内 manifest 编号。
- `dataset_ids` / `manifest_ids` 工具参数可以逗号分隔，也可以写成 JSON 数组字符串（如 `"[1,2]"`）；Python 代码里推荐每次向 `load_datasets` / `load_manifest` 传一个编号，多个编号用循环逐个加载后合并。
- 不确定编号时，先调用 `list_my_data`（`query_type: "dataset"` 或 `"manifest"`）；也可以看 `queryBusinessData` 返回的 `meta.dataset_number`。
- `executePython` 报错 `ILLEGAL_RUN_LEVEL_IDS` 时，用 `error.details` 里的 `legal_dataset_numbers` / `legal_manifest_numbers` 重试。

## 数据读取方式

**推荐**：使用沙箱预置 helper。

```python
import pandas as pd
from af_dataset_loader import load_datasets, load_manifest

# 按运行内 dataset 编号读取：返回 dict[from_ts_code, DataFrame]
by_ts_code = load_datasets("1")
if by_ts_code:
    df = list(by_ts_code.values())[0]

# 按运行内 manifest 编号读取
result = load_manifest("1")
df = result.frame
print(result.failed_members, result.skipped_members)

# 多数据集对比：工具参数传 dataset_ids="1,3"，代码里逐个加载更稳妥
datasets = {}
for ds_id in ["1", "3"]:
    datasets.update(load_datasets(ds_id))
```

**备用方式**：直接读取 CSV 索引。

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

**工作区文件**：`queryBusinessData` 写出的 CSV/JSON、以及 `writeFile` 写入的文本，都在 `/sandbox/workspace/...`。启用持久工作区时，`executePython` 的工作目录就是 `/sandbox/workspace`，可以直接用相对路径读取：

```python
import pandas as pd

df = pd.read_csv("query_result.csv")   # 对应 /sandbox/workspace/query_result.csv
print(df.shape)
print(df.columns.tolist())
print(df.head(3))
```

读之前如果不确定表头或分隔格式，先用 `readFile` 看前几行（`offset` 默认 1、`limit` 默认 200、上限 2000）；要定位某个内容用 `grepFiles`。`queryBusinessData` 的 `preview_rows` 只有最多 5 行，完整数据在 `data.path` 指向的文件里。

加载器的行为说明：

- 加载器支持登记的 JSON、CSV 和 Parquet；路径索引是 CSV，数据文件不一定是 CSV，不要对所有路径直接 `pd.read_csv`。
- JSON 记录位置由 `/sandbox/paths_dataset_meta.json` 的 `recordsPath` 指定（顶层对象数组）；没有此字段时，根对象作为一行、对象数组作为多行。嵌套列表和字典保持原样；其他 JSON 结构用解析后的路径配合 `json.load` 读取。
- `from_ts_code` 可能为 `UNCERTAIN`，仅表示系统无法从工具入参简单判定资产代码，不代表数据损坏；合并后以数据里的 `ts_code` 列为准（以实际返回为准）。

## 路径与文件名（旧契约已废弃）

| 旧写法（不要再用） | 新写法 |
|---|---|
| `/sandbox/input/{dataset_id}/{dataset_id}.csv` | `load_datasets("1")` 或读 `/sandbox/paths_dataset.csv` |
| `glob.glob('/sandbox/input/*')` | `load_manifest("1")` 或读 `/sandbox/path_manifest.csv` |
| `data.csv` | 通过 CSV 索引拿到真实路径，按格式读取或使用 `load_datasets("1")` |

补充约定：

- `/sandbox/paths_dataset.csv` 的列为 `agent_run_dataset_id`、`dataset_file_path`、`from_ts_code`。
- `/sandbox/path_manifest.csv` 的列为 `agent_run_manifest_id`、`manifest_file_path`、`related_dataset_ids`。
- 真实路径只从加载器或这两个索引来，不要自己拼路径，也不要把工作区文件名传给 `dataset_ids` / `manifest_ids`。

## trade_date 解析（极易出错）

`trade_date` 可能是 **8 位字符串**（`20250101`），也可能是 **13 位毫秒时间戳**（`1735660800000`）。先看样例再决定解析方式。

```python
import pandas as pd

sample = str(df["trade_date"].iloc[0])
if len(sample) == 13:
    # 13 位毫秒时间戳：必须带 unit="ms" 与 utc=True，再转到目标时区
    tz = "Asia/Shanghai"   # 国内资产用 Asia/Shanghai；美股基金等美国市场数据改为 America/New_York
    df["date"] = pd.to_datetime(df["trade_date"], unit="ms", utc=True).dt.tz_convert(tz)
elif len(sample) == 8:
    # 原始列已经是 8 位 YYYYMMDD 字符串时，按格式解析
    df["date"] = pd.to_datetime(df["trade_date"].astype(str), format="%Y%m%d")
else:
    df["date"] = pd.to_datetime(df["trade_date"])
df = df.sort_values("date")
```

必须遵守的口径：

- **禁止**对大整数使用不带 `unit` 的 `pd.to_datetime()`：会被当成纳秒，日期会错到 1970 年附近。
- 13 位毫秒时间戳必须写 `unit="ms", utc=True`，再用 `.dt.tz_convert(...)` 转到目标时区；不要直接用默认 UTC 当本地日期，可能差一天。
- 时区按市场选择：国内资产（A 股、指数、国内基金等）用 `Asia/Shanghai`；美股基金等美国市场数据用 `America/New_York`；具体以数据来源和实际返回为准。
- 8 位字符串不要当毫秒时间戳转，用 `format="%Y%m%d"`。
- 不要拿 13 位时间戳的前 8 位数字当日期。

## 收益率计算（ETF）

- 若数据里含 `adj_factor` 列（例如 `exchange_asset_daily` 单标的查 ETF 时，取到复权因子会在末尾追加 `adj_factor`，取不到就没有这一列），回测与收益计算优先用 `close * adj_factor` 作为复权价。
- 口径：`adj_close = close × adj_factor`；`adj_factor` 是当日累积复权因子。
- 若数据本身已经带 `adj_close` 列（例如部分美股结果），直接用 `adj_close`，不要重复相乘。
- 需要单独的复权因子序列时可用 `etf_adj`；若它返回 `CAPABILITY_DISABLED`，说明复权开关未开启，不要反复重试，改用 `exchange_asset_daily` 结果里是否带 `adj_factor` 列。

```python
import pandas as pd

df = df.sort_values("trade_date").copy()
if {"close", "adj_factor"}.issubset(df.columns):
    df["adj_close"] = df["close"] * df["adj_factor"]
    df["ret"] = df["adj_close"].pct_change()
elif "close" in df.columns:
    df["ret"] = df["close"].pct_change()
```

## 执行策略

- **大篇幅结构化数据**：遇到 JSON/CSV、数据集或 manifest 的筛选、聚合、排序、对比、收益率计算、回测等任务，优先把数据交给 `executePython` 确定性处理，不要把大量行直接贴进对话。
- 需要定位长输出中的内容时，用 `grepFiles` 在文件里检索，或用 `readFile` 按行分页读取；`queryBusinessData` 的响应只给预览，完整内容在 `data.path` 指向的工作区文件里。
- **简单任务**：一次 `executePython` 完成加载、计算和输出，只打印形状、列名、前几行或聚合结果，避免输出过大。
- **复杂多阶段任务**：可分次调用，每次输出明确的中间结果；启用持久工作区时，需要下一次调用读取的文件用相对路径写入当前工作目录（`/sandbox/workspace`）；临时沙箱的 `/tmp` 与当前目录文件不会跨调用保留。
- **写文件前先看**：在持久工作区里使用或覆盖已有文件前，先列目录并查看文件开头；跨调用需要保留的中间结果放到工作区，不要放 `/tmp`。
- **产物与工作区分开**：给用户看的图表和数据表写入 `AF_TASK_ARTIFACT_DIR` 顶层；给后续 Python 调用读取的中间文件写入工作区（相对路径）。

## 失败排查顺序

1. `dataset_ids` / `manifest_ids` 是否是运行内整数编号（不是原始 `dataset_id`、文件名或路径）。
2. 编号不确定时先调用 `list_my_data` 确认合法编号。
3. manifest 是否存在 failed / skipped members；`load_manifest` 结果要检查 `failed_members` / `skipped_members`。
4. `from af_dataset_loader import load_manifest` 是否报 ImportError；若失败说明沙箱加载器未挂载，改用手动 CSV 索引并说明情况。
5. 阅读 stderr 中的 Python traceback，不要重复提交相同错误代码。
6. 连续 2 次同类编号或路径失败后，停止重试，换用其他工具策略或先 `list_my_data`。

## 常见错误现象对照

| 现象 | 可能原因 | 处理 |
|---|---|---|
| 日期显示为 1970 年附近 | 大整数时间戳没有写 `unit="ms"` | 改用 `pd.to_datetime(col, unit="ms", utc=True)` 再转时区 |
| 日期差一天 | 13 位时间戳按 UTC 直接取日期 | 按市场时区转换：国内 `Asia/Shanghai`，美股基金 `America/New_York` |
| 8 位日期解析失败或错乱 | 当成了毫秒时间戳 | 用 `format="%Y%m%d"` 解析字符串 |
| 读到的 DataFrame 为空或报找不到编号 | 用了原始 `dataset_id`、文件名或过期编号 | 先用 `list_my_data` 取运行内编号；看 `failed_members` |
| 找不到列 | 列名与预期不同、成员缺失 | 先打印 `df.columns`，或看 `list_my_data` 的 `columns` |
| 下一次调用读不到上次写的文件 | 当前运行未启用持久工作区，或写到了 `/tmp` | 确认运行是否启用持久工作区；持久工作区下用相对路径写入工作区 |
| 输出太长、上下文被塞满 | 打印了整个 DataFrame | 只打印 `shape`、`columns`、`head()` 或聚合结果；完整内容留在文件里 |
| 写 `/sandbox/skills` 或 `/sandbox/input` 失败 | 这两个目录只读 | 把文件写到 `/sandbox/workspace/...` 或 `AF_TASK_ARTIFACT_DIR` |
| 图表中文显示成方块 | 字体配置被覆盖 | 直接用沙箱默认样式（已预装 Noto Sans CJK SC），不要随意清空 `plt.rcParams` |

## 一个完整模板（读工作区 CSV 并保存图表）

```python
import os
import pandas as pd
import matplotlib.pyplot as plt

df = pd.read_csv("query_result.csv")   # 换成实际工作区文件名
print(df.shape, df.columns.tolist())
print(df.head(3))

sample = str(df["trade_date"].iloc[0])
if len(sample) == 13:
    df["date"] = pd.to_datetime(df["trade_date"], unit="ms", utc=True).dt.tz_convert("Asia/Shanghai")
else:
    df["date"] = pd.to_datetime(df["trade_date"].astype(str), format="%Y%m%d")
df = df.sort_values("date")

daily = df.groupby("date", as_index=False)["close"].mean()

out_path = os.path.join(os.environ["AF_TASK_ARTIFACT_DIR"], "贵州茅台_收盘价_2025.png")  # 按实际对象与年份改名
fig, ax = plt.subplots(figsize=(10, 5))
ax.plot(daily["date"], daily["close"])
ax.set_title("收盘价走势（元）", loc="left")
ax.set_ylabel("收盘价（元）")
fig.savefig(out_path)
```

## 保存图表与数据文件

- 只把交给用户的图表和数据表写入环境变量 `AF_TASK_ARTIFACT_DIR` 的顶层目录，不要写入子目录。平台只收集该目录顶层文件。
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
