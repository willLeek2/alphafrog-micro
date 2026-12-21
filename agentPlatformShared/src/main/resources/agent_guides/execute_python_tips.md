# executePython 常见陷阱与模板

## run-level 编号（最重要）

- `dataset_ids` / `manifest_ids` 必须是当前 agent run 的 **run-level 整数编号**，不是原始 `dataset_id` / `manifest_id` 字符串，也不是文件路径或 scope hash。
- dataset 编号空间与 manifest 编号空间相互独立，均从 1 开始。
- 单数据集：`dataset_ids: "1"`；多数据集：`dataset_ids: "1,3"`。
- 数据已打包成 manifest 时，优先使用 `manifest_ids`，例如 `manifest_ids: "1"`。
- `dataset_ids` / `manifest_ids` 工具参数可以逗号分隔；Python 代码里推荐每次向 `load_datasets` / `load_manifest` 传一个编号，多个编号用循环逐个加载后合并。
- 不确定编号时，先调用 `listMyData(query_type="dataset")` 或 `listMyData(query_type="manifest")`。
- executePython 报错 `ILLEGAL_RUN_LEVEL_IDS` 时，用错误详情里的 `legal_dataset_numbers` / `legal_manifest_numbers` 重试。

## 数据读取方式

**推荐**：使用沙箱预置 helper。

```python
from af_dataset_loader import load_datasets, load_manifest

# run-level dataset 编号
result = load_datasets("1")
if result:
    df = list(result.values())[0]

# run-level manifest 编号
result = load_manifest("1")
df = result.frame
print(result.failed_members, result.skipped_members)

# 多 dataset 对比：工具参数传 dataset_ids="1,3"，代码里逐个加载更稳妥
datasets = {}
for ds_id in ["1", "3"]:
    datasets.update(load_datasets(ds_id))
```

**fallback**：读取 CSV 索引。

```python
import pandas as pd

# dataset 索引
ds_idx = pd.read_csv("/sandbox/paths_dataset.csv")
path = ds_idx[ds_idx["agent_run_dataset_id"] == 1].iloc[0]["dataset_file_path"]
import json
from pathlib import Path
from af_dataset_loader import read_dataset_file
with open("/sandbox/paths_dataset_meta.json", encoding="utf-8") as handle:
    metadata = json.load(handle)["datasets"]["1"]
df = read_dataset_file(Path(path), metadata)

# manifest 索引
mf_idx = pd.read_csv("/sandbox/path_manifest.csv")
manifest_path = mf_idx[mf_idx["agent_run_manifest_id"] == 1].iloc[0]["manifest_file_path"]
```

加载器支持登记的JSON、CSV和Parquet；路径索引是CSV，数据文件不一定是CSV。JSON记录位置由 `/sandbox/paths_dataset_meta.json` 的 `recordsPath` 指定；无此字段时，根对象作为一行、对象数组作为多行。嵌套列表和字典保持原样；其他JSON结构用解析后的路径及 `json.load` 读取。

`from_ts_code` 可能为 `UNCERTAIN`，仅表示系统无法从工具入参简单判定资产代码，不代表数据损坏。

## 路径与文件名（旧契约已废弃）

| 旧写法（不要再用） | 新写法 |
|------|------|
| `/sandbox/input/{dataset_id}/{dataset_id}.csv` | `load_datasets("1")` 或读 `/sandbox/paths_dataset.csv` |
| `glob.glob('/sandbox/input/*')` | `load_manifest("1")` 或读 `/sandbox/path_manifest.csv` |
| `data.csv` | 通过 CSV 索引拿到真实路径，按格式读取或使用 `load_datasets("1")` |

## trade_date 解析（极易出错）

`trade_date` 可能是 **8 位字符串**（`20250101`）或 **13 位毫秒时间戳**（`1735660800000`）。

```python
sample = str(df["trade_date"].iloc[0])
if len(sample) == 13:
    df["date"] = pd.to_datetime(df["trade_date"], unit="ms")
elif len(sample) == 8:
    df["date"] = pd.to_datetime(df["trade_date"], format="%Y%m%d")
else:
    df["date"] = pd.to_datetime(df["trade_date"])
df = df.sort_values("date")
```

**禁止**对大整数使用无 `unit` 的 `pd.to_datetime()`——会被当成纳秒，日期会错到 1970 年。

## 收益率计算（ETF）

若 `getExchangeAssetDaily(assetType=etf)` 返回含 `adj_factor` 列，回测优先用 `close * adj_factor`。

## 执行策略

- **大篇幅结构化数据**：遇到 JSON/CSV、dataset 或 manifest 的筛选、聚合、排序、对比、收益率/回测等任务时，优先把数据交给 `executePython` 确定性处理。不要为了浏览长输出而反复调用 `rereadToolResult` 翻页。需要定位长输出中的内容时，先用 `rereadToolResult` 的 keyword 拿命中窗口与段头偏移，再按偏移用去掉 keyword 的分段读取精读。
- **简单任务**：一次 `executePython` 完成加载 + 计算 + 输出。
- **复杂多阶段任务**：可分次调用，每次输出明确中间结果。当前 Run 启用持久工作区时，需要下一次调用读取的文件用相对路径写入当前工作目录；临时沙箱的 `/tmp` 文件不会跨调用保留。

## 失败排查顺序

1. `dataset_ids` / `manifest_ids` 是否是 run-level 整数编号（不是原始 dataset_id）。
2. 编号不确定时先调用 `listMyData` 确认。
3. manifest 是否存在 failed members；`load_manifest` 结果要检查 `failed_members` / `skipped_members`。
4. `from af_dataset_loader import load_manifest` 是否 ImportError（若失败说明沙箱 loader 未挂载，改用手动 CSV 索引并上报）。
5. 阅读 stderr 中的 Python traceback，不要重复提交相同错误代码。
6. 连续 2 次同类编号/路径失败后，停止重试，换用其他工具策略。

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
