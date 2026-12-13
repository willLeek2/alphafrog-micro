# Python 沙箱执行指南（executePython）

## 环境说明

- 每次 `executePython` 在**全新隔离容器**中运行；变量与中间状态不会保留到下一次调用。
- 不要直接构造 `/sandbox/input/...` 三层存储路径，也不要传入原始 `dataset_id` / `manifest_id` / scope hash / runId。
- executePython 启动后，沙箱会自动注入两个 CSV 索引（绝对路径）：
  - `/sandbox/paths_dataset.csv`：`agent_run_dataset_id, dataset_file_path, from_ts_code`
  - `/sandbox/path_manifest.csv`：`agent_run_manifest_id, manifest_file_path, related_dataset_ids`

## run-level 编号规则

- `dataset_ids` 与 `manifest_ids` 都是当前 agent run 的 **run-level 整数编号**，不是原始 ID。
- dataset 编号空间与 manifest 编号空间相互独立，均从 1 开始。
- 单数据集：`dataset_ids: "1"`；多数据集：`dataset_ids: "1,3"`。
- 数据已打包成 manifest 时，优先使用 `manifest_ids`，例如 `manifest_ids: "1"` 或 `"1,2"`。
- `dataset_ids` / `manifest_ids` 工具参数可以逗号分隔；Python 代码里推荐每次向 `load_datasets` / `load_manifest` 传一个编号，多个编号用循环逐个加载后合并。
- 不确定编号时，先调用 `listMyData(query_type="dataset")` 或 `listMyData(query_type="manifest")` 查询。
- executePython 报错 `ILLEGAL_RUN_LEVEL_IDS` 时，错误详情会给出 `legal_dataset_numbers` / `legal_manifest_numbers`，从这两个列表取值重试。

## af_dataset_loader（已预置）

沙箱执行环境已复制 `af_dataset_loader.py` 到 `/sandbox/`，可直接：

```python
from af_dataset_loader import load_manifest, load_datasets

# 按 run-level manifest 编号读取
result = load_manifest("1")
df = result.frame
print(result.failed_members, result.skipped_members)

# 按 run-level dataset 编号读取
dfs = load_datasets("1")
for ts_code, df in dfs.items():
    print(ts_code, df.shape)

# 多 dataset 对比：工具参数传 dataset_ids="1,3"，代码里逐个加载更稳妥
datasets = {}
for ds_id in ["1", "3"]:
    datasets.update(load_datasets(ds_id))
```

`load_datasets("1")` 返回 `dict[from_ts_code, DataFrame]`。

加载器支持登记的JSON、CSV和Parquet；路径索引是CSV，数据文件不一定是CSV。JSON记录位置由 `/sandbox/paths_dataset_meta.json` 的 `recordsPath` 指定；无此字段时，根对象作为一行、对象数组作为多行。嵌套列表和字典保持原样；其他JSON结构用解析后的路径及 `json.load` 读取。

`from_ts_code` 可能为 `UNCERTAIN`，仅表示系统无法从工具入参简单判定资产代码，不代表数据损坏。

## 手动读取 CSV 索引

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

## 参数要求

- `code` 必填。
- 临时沙箱的 `dataset_ids` 与 `manifest_ids` 至少传一个。当前 Run 已启用持久工作区时，后续调用可以都不传，直接读取前一次调用留在工作区的文件。
- `libraries` 可选，逗号分隔，例如 `"numpy,pandas"`；优先使用预装库。
- `timeout_seconds` 可选，默认 30。

## 预装库

numpy、pandas、matplotlib、scipy 已预装；优先使用预装库，减少安装延迟。

## 错误恢复

- `MISSING_IDS`：当前 Run 未启用持久工作区，且 dataset_ids 与 manifest_ids 都为空 → 至少传一个。
- `ILLEGAL_RUN_LEVEL_IDS`：编号不在当前 run 合法集合 → 用错误详情中的 legal lists 重试，或先调用 listMyData。
- 连续 2 次失败均与编号/路径有关时，停止重试，改为调用 listMyData 或换用其他工具策略。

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
