# 技能根目录说明（只读）

本目录是运行时使用的领域技能文档根，在沙箱内挂载为 `/sandbox/skills`，只读。根目录下只有这份 `README.md` 和六个领域目录；每个领域目录以 `SKILL.md` 为入口，`references/` 放字段说明、方法原文和补充材料。

## 使用方式

1. 先按问题所属领域读取 `/sandbox/skills/<目录>/SKILL.md`，再按文中指引读取对应的 `references/` 文件；不要凭记忆猜能力名、参数或字段。
2. 业务数据统一通过 `queryBusinessData` 查询：调用时传入能力名、参数对象和输出文件名。具体能力名、参数表、默认值、返回字段和错误码写在各自的 `SKILL.md` 中，本文不重复列具体参数，避免与技能文档不一致。
3. `queryBusinessData` 的表格结果写成工作区文件（CSV，UTF-8），非表格结果写成 JSON，路径通常为 `/sandbox/workspace/<输出文件名>`。响应只带预览（表格最多 5 行、JSON 前 2000 个字符）和元信息，完整数据用 `readFile`、`grepFiles` 或 `executePython` 从 `data.path` 指向的文件读取。
4. 输出文件一律写到 `/sandbox/workspace/` 下，不要写到 `/sandbox/skills/`。

## 六个领域目录

| 目录 | 覆盖内容 |
|---|---|
| `stock-index-market` | 股票与指数基础信息、搜索、日线、交易日历、高级条件筛选、股票所属行业；含管理员专属的行情库查询能力 |
| `fund-share-adj` | 基金搜索、场内资产日线（股票/ETF/美股/可转债/AH 等）、场外基金净值、ETF 复权因子、上市份额规模、可转债与 AH 比价 |
| `financial-reports` | 上市公司利润表、资产负债表、现金流量表、业绩快报、财务指标、券商盈利预测 |
| `announcement-research-news` | 公告与研报知识库检索、文档原文读取、本地美股新闻 |
| `finance-methods` | 18 个金融指标的标准方法原文、通用计算约定与出错排查顺序 |
| `data-assets-transfer` | 本次运行的数据资产列表、数据集只读 SQL 查询、数据集转存（写操作）；同时提供 Python 沙箱与数据处理说明 |

## 只读与安全约定

- 整个技能根及其子目录只读，禁止写入、编辑、删除、重命名或移动其中任何文件；把 `writeFile`、`editFile`、`deleteFile` 或 `executePython` 的写入目标指向 `/sandbox/skills` 会被拒绝。
- 需要保存中间结果、脚本或导出文件时，写到 `/sandbox/workspace/`。
- 目录之间可以交叉引用（例如在 `financial-reports` 中查完数据后参考 `finance-methods` 计算指标），引用时使用 `/sandbox/skills/<目录>/...` 路径。
- 技能文档描述的是平台部署后的能力与约定；如果文档与工具实际返回不一致，以工具实际返回为准，并在回答中说明差异。
- 本文只是目录说明，不能替代任何 `SKILL.md`；根目录下没有其他清单文件或技能入口。

## 阅读顺序建议

- 不确定问题属于哪个领域：先看上面的目录表，再读对应 `SKILL.md`。
- 需要计算指标、理解指标定义：读 `finance-methods/SKILL.md` 和 `finance-methods/references/methods/` 下的对应方法原文。
- 需要排查指标算不出来、列名对不上、日期异常等问题：读 `finance-methods/references/troubleshooting.md`。
- 需要条件筛选（指数成分、行业成分、股票属性组合）：读 `stock-index-market/references/advanced_market_data.md`。
- 需要查看或转存本次运行的数据集、用 SQL 查询数据集：读 `data-assets-transfer/SKILL.md` 及其 `references/dataset_manifest.md`。
- 需要用 Python 处理工作区文件：读 `data-assets-transfer/references/python_sandbox.md` 和 `execute_python_tips.md`。
