# 场外基金净值字段与时间口径（fund_nav_fields）

本文件是 `fund-share-adj` 技能的参考片段，说明场外基金净值（含美股基金）的字段、时间口径、两种返回形态、区间收益算法与 Python 处理方式。本文件位于只读技能目录 `/sandbox/skills/fund-share-adj/references/` 下，禁止写入、编辑或删除。数据仍然通过 `queryBusinessData` 的 `off_exchange_asset_daily` 能力查询。

## 1. 能力与调用参数

`capability` 为 `off_exchange_asset_daily`，参数如下：

| 键名 | 必填 | 类型 | 格式 | 默认值 | 可选值 | 说明 |
|---|---|---|---|---|---|---|
| tsCode | 是 | 字符串 | 基金代码，如 `005827.OF`、`VTSAX` | 无 | 无 | `.US` 结尾或美股格式代码按美国公募基金处理，其它按国内场外基金处理 |
| startDate | 是 | 字符串 | `YYYYMMDD` | 无 | 无 | 区间起点（含） |
| endDate | 是 | 字符串 | `YYYYMMDD` | 无 | 无 | 区间终点（含） |
| includeDataset | 否 | 字符串 | 布尔文本 | 空（等同 `false`） | 空、`false`、`true`（不区分大小写） | 只接受这三个值，其它值返回 `INVALID_ARGUMENT`；`true` 时尝试把整段序列写成数据集 |

基金类型判定规则：

- 代码以 `.US` 结尾，或是不带 `.SH`/`.SZ`/`.OF`/`.HK`/`.FX`/`.CRYPTO` 后缀的纯字母代码（如 `VTSAX`、`BRK.A`），按美国公募基金处理，查询前会规范化为大写并补 `.US` 后缀（如 `BRK-A.US`）。
- 其余代码按国内场外基金处理。
- 两类基金的日期解释时区不同：美国基金按 America/New_York 零点，国内基金按 Asia/Shanghai 零点（见下文 `nav_date`）。

返回字段中，`asset_type` 会标明是 `off_exchange_fund`（国内场外基金）还是 `us_fund`（美国公募基金）；统一入口信封的 `data` 不会原样保留这个字段，需要区分时按代码规则或文件内容判断，以实际返回为准。

## 2. 两种返回形态

### 2.1 默认形态：预览（最多 20 行）

不传 `includeDataset` 或传 `false` 时，原结果的 data 只带最多 20 行预览：

- 国内基金预览行字段：`nav_date`、`unit_nav`、`accum_nav`、`adj_nav`（不含 `ts_code` 列）。
- 美股基金预览行字段：`ts_code`、`nav_date`、`unit_nav`、`accum_nav`、`adj_nav`。
- 顶层字段：`ts_code`、`start_date`、`end_date`、`asset_type`、`rows`（整段总行数）、`preview_rows`。
- `accum_nav` 未披露时为 null 不是 0；写进 CSV 后该单元格为空。

统一入口把预览行写成工作区 CSV（`format=csv`），文件里只有这最多 20 行；`total_row_count` 等于原结果的 `rows`（整段行数）。如果 `total_row_count` 大于 `row_count` 或 `meta.truncated_by_source=true`，说明文件不完整，不能拿它计算整段区间收益。

### 2.2 数据集形态：整段序列（`includeDataset=true`）

传 `includeDataset=true` 且数据集写入启用时，服务端把整段净值序列写成运行数据集，表头固定为：

```
ts_code,nav_date,unit_nav,accum_nav,adj_nav
```

此时原结果的 data 返回 `dataset_id`、`dataset_ids`、`agent_run_dataset_id`（本次运行内的数据集编号）、`rows`、`preview_rows`、`fields` 等（复用已有数据集命中时 `source=reused`、`cache_hit=true`，结果覆盖的起止日期可能宽于请求区间）。统一入口把整段序列写到工作区 CSV（`data.path`），信封里用 `meta.dataset_id` 与 `meta.dataset_number` 对应 `dataset_id` 与运行内编号，`row_count` 为写入行数，`total_row_count` 为整段行数。

如果 `includeDataset=true` 但数据集写入未启用，原结果退回轻量预览并带 `dataset_note`（说明写入未启用），统一入口文件也只有预览行，以实际返回为准。

数据集行序和预览行序都不保证按日期排列；无论哪种形态，读取后都要按 `nav_date` 升序排序再计算。

## 3. 字段字典

| 字段 | 类型 | 含义 | 取值与时间口径 | 备注 |
|---|---|---|---|---|
| `ts_code` | 字符串 | 基金代码 | TuShare 风格，如 `005827.OF`、`VTSAX.US` | 预览形态下国内基金不含此列；数据集表头和美股基金预览行有 |
| `nav_date` | 13 位毫秒时间戳（整数） | 净值日期 | 国内基金按 Asia/Shanghai 零点生成；`.US`/美股基金按 America/New_York 零点生成 | 不是 `YYYYMMDD` 字符串，也不是秒级时间戳；转换日期必须指定对应时区 |
| `unit_nav` | 数值 | 单位净值 | 每份基金份额的净值 | 分红日会跳降，不能直接用来算区间收益；不要和累计净值混用 |
| `accum_nav` | 数值或 null | 累计净值 | 把历史分红加回后的可比净值口径 | 未披露时为 null 不是 0；写进 CSV 是空单元格；计算累计净值区间收益用这个字段 |
| `adj_nav` | 数值或 null | 复权净值 | 美股基金该字段如何计算、取值以实际返回为准；国内基金是否存在或口径同样以实际返回为准 | 不要自行把单位净值和分红拼成复权净值；区间收益方法只认 `accum_nav` |
| `rows` | 整数 | 整段序列总行数 | 原结果顶层字段 | 统一入口信封里对应 `total_row_count` |
| `preview_rows` | 数组 | 预览行数组 | 原结果字段，最多 20 行 | 统一入口信封里只保留写入文件的前几行样本 |
| `dataset_id` | 字符串 | 运行数据集 id | 数据集形态返回 | 统一入口信封里对应 `meta.dataset_id` |
| `dataset_ids` | 数组 | 本次涉及的数据集 id 列表 | 数据集形态返回 | 用于一次查询多个数据集时传递 |
| `agent_run_dataset_id` | 整数 | 本次运行内的数据集编号 | 数据集形态返回 | 统一入口信封里对应 `meta.dataset_number` |
| `fields` | 数组 | 数据集列名顺序 | 数据集形态返回 | 即 `ts_code, nav_date, unit_nav, accum_nav, adj_nav` |
| `dataset_note` | 字符串 | 数据集写入未启用的提示 | `includeDataset=true` 但写入未启用时出现在原结果里 | 出现它说明只拿到预览 |
| `start_date`、`end_date` | 字符串 | 结果覆盖的起止日期（`YYYYMMDD`） | 复用已有数据集时可能宽于请求区间 | 计算前按请求窗口再过滤一次 |

统一入口信封还会给出 `data.columns`（工作区 CSV 的列名顺序）和 `data.format`（此处为 `csv`），读取文件时以 `data.columns` 为准。

## 4. 区间收益算法与口径

累计净值区间收益的方法编号是 `finance.return.fund_accum_nav_return`，完整说明见 `/sandbox/skills/finance-methods/references/methods/fund_accum_nav_return.md`，要点：

- 公式：`区间收益 = accum_nav[末] / accum_nav[首] - 1`，必须用累计净值 `accum_nav`，不能用单位净值 `unit_nav`。单位净值在分红日跳降，会把分红算成亏损。
- 起止两端取窗口内有效（非 null）值：先按请求日期窗口过滤，按 `nav_date` 升序排序，再取第一个和最后一个 `accum_nav` 非空的行；空值行跳过并统计跳过数量，在回答里说明。
- 窗口类指标按实际有净值日的交易日取数：停牌/未披露日不计入窗口；问「今天」而无当日数据时用最近一个有数据的日期并写明；历史窗口不足时不产出记录，换较短窗口重试。
- 数据集复用命中时文件覆盖可能宽于请求窗口，不先过滤会算错区间。
- 不要混用同一基金不同份额（A 类、C 类）的净值序列。

ETF 复权区间收益的方法编号是 `finance.return.etf_adj_return`，见 `etf_adj_return.md`：

- 公式：`复权收盘[末] / 复权收盘[首] - 1`，其中 `复权收盘 = close × adj_factor`（当日累积复权因子）。
- 该口径用于 ETF 等场内资产的复权收盘序列，不要和场外基金的 `accum_nav` 混在一起用；也不要拿 `unit_nav` 去套 ETF 公式。

单位净值、累计净值、复权净值是三个不同口径：单位净值是份额净值本身，累计净值把历史分红加回，复权净值把分红再投资等因素还原。做收益计算时按方法要求选字段，不要互相替代或拼接。

## 5. Python 处理示例

下面的示例假设已经通过 `queryBusinessData` 拿到工作区 CSV（整段序列形态或预览形态均可），演示按毫秒时间戳解析 `nav_date`、指定时区、排序、跳过 null、取首尾有效值计算区间收益。

```python
import pandas as pd

FUND_CSV = "/sandbox/workspace/fund_nav_005827_2024.csv"


def load_fund_nav(path, tz="Asia/Shanghai"):
    """读取场外基金净值 CSV，把 13 位毫秒时间戳转成该基金所在时区的日期。"""
    df = pd.read_csv(path)
    # nav_date 是 13 位毫秒时间戳：必须带 unit="ms" 和 utc=True，再转目标时区
    df["nav_date"] = (
        pd.to_datetime(df["nav_date"], unit="ms", utc=True)
        .dt.tz_convert(tz)
        .dt.tz_localize(None)  # 转成不带时区的日期，便于按日期比较
    )
    # 统一转数值；空单元格和字符串中的空值都变成 NaN
    for col in ("unit_nav", "accum_nav", "adj_nav"):
        if col in df.columns:
            df[col] = pd.to_numeric(df[col], errors="coerce")
    # 行序不保证，先按 nav_date 升序排序
    return df.sort_values("nav_date").reset_index(drop=True)


def accum_nav_return(df, start_date, end_date):
    """按 finance.return.fund_accum_nav_return 口径计算累计净值区间收益。"""
    mask = (df["nav_date"] >= pd.Timestamp(start_date)) & (df["nav_date"] <= pd.Timestamp(end_date))
    window = df.loc[mask]
    null_count = int(window["accum_nav"].isna().sum())
    valid = window.dropna(subset=["accum_nav"])
    if len(valid) < 2:
        return None, {"reason": "有效净值不足两行", "null_count": null_count}
    first, last = valid.iloc[0], valid.iloc[-1]
    ret = float(last["accum_nav"]) / float(first["accum_nav"]) - 1
    return ret, {
        "start_nav_date": first["nav_date"].date().isoformat(),
        "end_nav_date": last["nav_date"].date().isoformat(),
        "skipped_null_rows": null_count,
    }


def check_completeness(path, expected_total):
    """先核对文件是否完整：返回行数必须等于整段总行数，否则只是预览。"""
    df = pd.read_csv(path)
    if expected_total is not None and len(df) < expected_total:
        raise ValueError(
            f"只有 {len(df)} 行，期望 {expected_total} 行：拿到的是预览，请传 includeDataset=true 后重新查询"
        )
    return df
```

使用要点：

- 美股基金读取时把 `tz` 换成 `"America/New_York"`；不要把国内和美国基金用同一个时区转换。
- 不要用无 `unit` 的 `pd.to_datetime(df["nav_date"])` 去转大整数：默认按纳秒解释，会得到 1970 年附近的错误日期；必须写 `unit="ms", utc=True` 再按时区转换。
- 预览形态的国内基金 CSV 没有 `ts_code` 列，不要写死这一列一定存在；用 `if "ts_code" in df.columns` 判断。
- 空值检查用 `df["accum_nav"].isna().sum()`；不要把 null 填成 0 再算收益。
- 如果 `total_row_count` 大于 `row_count` 或原结果带 `dataset_note`，说明文件只是预览，调用 `check_completeness` 或先重查，再决定是否计算。
- 需要把整段序列继续做 SQL 统计时，用信封里的 `meta.dataset_id` 或 `meta.dataset_number` 调用 `query_dataset`；不要传工作区文件路径。

## 6. 旧基金函数历史字段（仅作背景）

早期基金查询接口（声明式参数风格）返回过一组驼峰命名的历史字段，仅作背景参考：

| 历史字段 | 对应含义 | 与当前字段的关系 |
|---|---|---|
| `annDate` | 净值公告日期 | 当前净值表头没有该列，以实际返回为准 |
| `navDate` | 净值日期 | 对应现在的 `nav_date`，但当前是 13 位毫秒时间戳，不是 `YYYYMMDD` 字符串 |
| `unitNav` | 单位净值 | 对应现在的 `unit_nav` |
| `accumNav` | 累计净值 | 对应现在的 `accum_nav`，未披露为 null 不是 0 |
| `adjNav` | 复权净值 | 对应现在的 `adj_nav` |
| `foundDate` | 基金成立日期 | 属于基金基本信息字段，不在净值序列里 |

当前统一入口返回的是 snake_case 字段（`ts_code`、`nav_date`、`unit_nav`、`accum_nav`、`adj_nav`），字段是否存在、是否为空都以上方字段字典和实际返回为准。不要根据旧字段名去猜新参数或新列名，也不要把旧接口里可能是 `YYYYMMDD` 字符串的日期格式套到现在的毫秒时间戳上。

## 7. 读取文件时的检查清单

1. 先看信封：`data.format` 应为 `csv`，`data.columns` 是实际列顺序；`meta.truncated_by_source`、`total_row_count` 与 `row_count` 是否相等。
2. 如果 `row_count < total_row_count` 或原结果出现过 `dataset_note`，说明文件只是预览，不要用它对整段区间下结论。
3. `nav_date` 按 13 位毫秒时间戳解析并转换到正确时区：国内基金 Asia/Shanghai，美股基金 America/New_York。
4. 按 `nav_date` 升序排序，再去重、过滤请求窗口；不要假设接口返回顺序。
5. `accum_nav` 为空的日跳过并统计数量，在回答里说明跳过范围；不要填 0，也不要用 `unit_nav` 补。
6. 计算 ETF 复权收益时用 `close × adj_factor` 序列，不要把场外基金净值和 ETF 复权收盘混在同一张表里算。
7. 结果落盘后如需继续分析，可把 `meta.dataset_number` 或 `meta.dataset_id` 传给 `query_dataset`；工作区路径不是数据集标识。
