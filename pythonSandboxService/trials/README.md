# 沙箱替换试验骨架（trials）

## 1. 用途

AlphaFrog 现在用本地 Docker 沙箱（`pythonSandboxService`）执行用户代码。团队准备评估把沙箱后端换成阿里云「Agent Sandbox」（对外接口与 e2b 兼容）是否可行。评估方式是：在一个与生产完全隔离的试验账号里跑六项测量，用数据决定要不要接：

| 场景 | 标识 | 测什么 |
| --- | --- | --- |
| 冷启动 | `cold_start` | 预热模板新建、显式暂停后恢复、1/3 GiB 自定义镜像无缓存首次新建的耗时与成功率 |
| 单次运行成本 | `cost` | 真实账单与估算的偏差、等待时段深休眠能省多少、单次典型 10 分钟费用 |
| 文件同步 | `file_sync` | 1 MiB / 50 MiB 上传下载的耗时、成功率、往返校验一致率 |
| 失败恢复 | `failure_recovery` | 配了外部持久存储后强杀，产物恢复成功率、恢复耗时、校验一致率 |
| 出口策略 | `egress` | 白名单域名可达率、名单外域名 / 数字 IP 直连 / 自定义解析的拦截率 |
| 并发配额 | `concurrency` | 同地域同时突发创建 50 / 100 个沙箱的成功率与耗时 |

**当前状态（2026-12-20 试验环境开通后更新）**：目录结构、命令行与安全守卫、原始记录和报告的数据模型、验收线常量、提供方抽象接口已经就位；提供方适配器（`providers/aliyun_agent_sandbox.py`）与冷启动、文件同步两个场景的真实采集已实现——创建/执行命令/查状态/销毁四个厂商调用由冒烟脚本在测试机对真实服务实测通过，暂停/恢复/文件读写三个调用由 2026-12-20 测试机小样本试跑（冷启动 6 次、文件同步 1 兆字节 2 轮）与正式采样（冷启动两组各 60 次、文件同步 1 兆字节 20 轮，全部成功）实测通过，签名链接的调用等对象存储桶就绪后再实现；其余四个场景（cost / failure_recovery / egress / concurrency）仍是"待试验环境"占位。1/3 GiB 自定义镜像与对象存储桶就绪之前，`cold_create_no_cache` 与 `presigned_url` 通道不采集，报告对相应验收线如实判"无法判定"。代码里凡是没有核实的地方都标了 `待核实`，对应关系见第 9 节。**2026-12-22 平台所有者决定：剩余试验本轮不做**——无缓存首次新建、50 兆字节文件同步、失败恢复、出口策略、并发配额、成本六项这一轮都不测，也不再申请环境（两档自定义镜像、专属镜像仓库、对象存储桶与卷工单、并发配额与预算告警）；已量过的三项结果定稿保留（预热模板新建达标、1 兆字节文件同步达标、显式暂停后恢复不达标）；平台 04 的方向改为把阿里云沙箱的最小可用路径接入生产。本目录的代码与原始记录保留：`acceptance.py` 的 13 条验收线不删，没量的仍如实判「无法判定」，日后要补测时直接可用。

## 2. 目录隔离（已核实，不需要再验证）

以下事实已经核实过，写在这里供后来人直接引用：

- `pythonSandboxService/` 是它自己的 Docker 构建上下文，而且**没有** `.dockerignore`——上下文就是整个目录；
- `Dockerfile` 只拷贝 `requirements.txt` 和 `app/`；`Dockerfile.runtime` 是白名单拷贝（`requirements-image.lock`、`runtime/`、`runtime-config/matplotlibrc`、`scripts/` 里两个文件、`app/` 下八个指名的 `.py`、`.runtime-build/*.json`）；
- 两个构建文件都**不会拷贝 `trials/`**，所以本目录天然不进任何生产镜像，不需要改任何构建文件；
- 因为构建上下文是整个目录，试验的任何运行期输出（样本文件、结果、venv）都**绝不能写进仓库**，否则会被一起发给 Docker 守护进程、甚至打进镜像。

一句话：本目录不注册为服务、不接网关、不改任何构建文件（不新增 `.dockerignore`，不动 `Dockerfile`/`Dockerfile.runtime`/`requirements.txt`/服务根 `README.md`/`pom.xml`）。它只是躺在构建上下文里但永远不会被拷贝的试验工具代码。

## 3. 运行环境要求

- Python 3.10 及以上都可以（在 3.13.18 与 3.10.22 下测试均通过；官方开发包要求 ≥ 3.10）。生产沙箱服务用 3.13，但试验脚本独立运行，不强求同版本——测试机的系统 Python 是 3.10.12、缺 ensurepip，建不了带 pip 的虚拟环境，可以用 `python3 -m pip install --target <仓库外目录>` 装依赖再设 `PYTHONPATH`。守卫、参数、报告、记录这些部分只用标准库；可选第三方依赖有两个：`nacos`（`nacos-sdk-python`，只在配置了 Nacos 地址时才延迟导入，测试永远不需要它，mock 掉）和 `e2b`（厂商开发包，官方文档指定 `e2b==2.31.0`、要求 Python ≥ 3.10；2026-12-20 起提供方在真的要操作沙箱时才延迟导入它，测试全部用假模块注入，不依赖安装）。
- **venv 必须建在仓库之外**，推荐位置：`/var/tmp/alphafrog-sandbox-trials/venv`。建在仓库里等于往构建上下文里塞几百兆垃圾。
- **结果根目录通过环境变量 `AF_TRIAL_RESULTS_ROOT` 指定，必须在仓库之外**，推荐：`/var/tmp/alphafrog-sandbox-trials/results/`。命令行会在任何写盘之前校验：输出目录不在结果根目录内、或在任何 Git 工作树里、或目录已存在且**非空**，都会直接拒绝执行。非空即拒绝（不再只看 `report.json` / `*.jsonl`）是因为运行在测量阶段中断时目录里可能只有 `header.json`，对同一目录再跑一次会静默覆盖上一次的运行头记录。
- **Nacos 缓存目录**（见第 5 节）也必须在仓库之外：默认落在结果根目录下的 `_cache/nacos`，可用 `AF_TRIAL_NACOS_CACHE_DIR` 显式指定，指定到仓库内会被拒绝。
- 文件同步的测试数据（含 50 兆字节档）在**系统临时目录**（`tempfile.mkdtemp()`）里生成，每轮下载的目标文件也写在那里，采集结束后在 `finally` 中整目录删除；既不进仓库，也不进结果根目录，结果目录里只有原始记录与报告。
- **不在生产机上跑（反向保护）**：命令行在任何写盘之前检查 `AF_ENV`、`APP_ENV`、`DEPLOY_ENV`、`ALPHAFROG_ENV`、`SPRING_PROFILES_ACTIVE`、`AF_TRIAL_PROVIDER_PROFILE` 六个环境变量，任一取值（不区分大小写）包含 `prod` 就拒绝执行（消息点名变量与取值）。它与提供方的正向检查（`AF_TRIAL_PROVIDER_PROFILE` 必须等于 `trial`）分工不同：正向证明"试验标记在"，反向证明"生产标识不在"，两层互相补位。
- **沙箱必须直连（不止控制面）**：机器上若设了 `http_proxy` / `https_proxy`，命令行会检查 `no_proxy` / `NO_PROXY` 是否覆盖**整个** `sandbox.aliyuncs.com` 后缀，没覆盖就在写盘之前拒绝执行。原因有二：其一，走代理时请求从代理的出口地址出去，而试验钥匙的「来源地址允许名单」按机器公网地址配置，走代理会被拒（403 `source IP is not allowed by API key policy`）；其二，试验要连的不只是控制面接入点（`api.<地域>.sandbox.aliyuncs.com`），执行命令与传文件还要连数据面域名（`<地域>.sandbox.aliyuncs.com`）与实例子域名——`NO_PROXY` 里只写某个具体接入点（比后缀更具体的条目）不算覆盖，数据面请求仍会走代理。两种处理任选：清掉代理变量，或把 `.sandbox.aliyuncs.com` 加进 `NO_PROXY`。**大小写两种写法同时非空时**（例如机器原本带小写 `no_proxy=localhost,127.0.0.1`，操作者只补了大写 `NO_PROXY`），请求库按环境变量顺序只采用其中一个，所以每个非空的写法都必须包含沙箱域名后缀；前置检查对没覆盖的写法逐个点名拒绝。
- **在测试机上跑真实测量（2026-12-20 起可用）**：除了上面的结果根目录与运行机地域，还要备齐五样——① 厂商钥匙放进环境变量 `E2B_API_KEY`（只放进进程环境，不写进任何文件或仓库；钥匙与地域绑定，当前地域 `cn-beijing`、可用模板 `ho5f4638c8aps8eddk8a`）；② `AF_TRIAL_PROVIDER_PROFILE=trial`（试验环境标记，缺了守卫直接拒绝）；③ `AF_TRIAL_RUNNER_REGION=cn-beijing`（运行机地域，报告要靠它解读耗时数字）；④ 代理：清掉 `http_proxy` / `https_proxy`，或把 `.sandbox.aliyuncs.com` 加进 `NO_PROXY`。提供方守卫还会用钥匙对该地域接入点做一次只读探测（GET `/sandboxes`，与 2026-12-20 冒烟脚本同形）：200 放行；401 说明钥匙与地域不匹配；403 说明本机公网地址不在钥匙的来源地址允许名单内（先按上一条处理代理）；⑤ `AF_TRIAL_SANDBOX_TEMPLATE=ho5f4638c8aps8eddk8a`：文件同步场景没有 `--image`，创建沙箱的模板从这个环境变量取（冷启动用 `--image`）。开发包对空模板会退回它自己的默认模板名 `base`，阿里云一侧没有这个名字，所以模板缺失时提供方在发任何请求之前就拒绝并点名这个变量。

## 4. 命令行用法

工作目录切到 `pythonSandboxService/`，然后：

```
python -m trials \
  --provider aliyun_agent_sandbox \
  --scenario cold_start \
  --output-dir /var/tmp/alphafrog-sandbox-trials/results/run-20261220-01 \
  --region cn-beijing \
  --image ho5f4638c8aps8eddk8a \
  --confirm-trial-only
```

（`--image` 填试验环境当前可用的预热模板 ID `ho5f4638c8aps8eddk8a`；1/3 GiB 自定义镜像构建推送后再换成对应镜像引用。预热模板新建与暂停恢复两种 case 与镜像体积无关，各采 `coldStartSampleCount` 次——采样计划按两个体积档各列了一组只是沿用同一张表，不会翻倍；无缓存首次新建才是两档各采一组，今日因镜像未就绪不采集。）

**在测试机上的推荐跑法：先小样本、再全量**。第一次上机先用小样本确认钥匙、模板、文件传输都通，再跑正式样本量：

```
# 第一步：小样本试跑（冷启动每组 3 次，几十秒级）
python -m trials --provider aliyun_agent_sandbox --scenario cold_start \
  --output-dir /var/tmp/alphafrog-sandbox-trials/results/run-20261220-smoke-cold \
  --region cn-beijing --image ho5f4638c8aps8eddk8a --sample-count 3 --confirm-trial-only

# 第一步（续）：文件同步小样本（2 轮；模板来自环境变量 AF_TRIAL_SANDBOX_TEMPLATE，见第 3 节 ⑤）
export AF_TRIAL_SANDBOX_TEMPLATE=ho5f4638c8aps8eddk8a
python -m trials --provider aliyun_agent_sandbox --scenario file_sync \
  --output-dir /var/tmp/alphafrog-sandbox-trials/results/run-20261220-smoke-fs \
  --region cn-beijing --data-size-mib 1 --rounds 2 --confirm-trial-only

# 第二步：全量（样本数与轮数回到试验配置的默认值，不带覆盖选项；换新输出目录）
python -m trials --provider aliyun_agent_sandbox --scenario cold_start \
  --output-dir /var/tmp/alphafrog-sandbox-trials/results/run-20261220-full-cold \
  --region cn-beijing --image ho5f4638c8aps8eddk8a --confirm-trial-only
```

小样本覆盖会写进运行头部：`params_snapshot` 记覆盖后的生效值，`param_overrides` 记哪些项被命令行覆盖（`source=cli_override`），报告因此能同时说清"用了哪套数值"和"这套数值里哪些不是配置给的"。

全部选项：

| 选项 | 必填 | 说明 |
| --- | --- | --- |
| `--provider` | 是 | 沙箱提供方，当前只允许 `aliyun_agent_sandbox` |
| `--scenario` | 是 | 六选一：`cold_start` / `cost` / `file_sync` / `failure_recovery` / `egress` / `concurrency` |
| `--output-dir` | 是 | 本次运行的输出目录，必须在 `AF_TRIAL_RESULTS_ROOT` 内且在仓库之外 |
| `--region` | 是 | 沙箱地域，需求文档定的是北京 `cn-beijing`；接入点按地域分开、钥匙与地域绑定，所以这个值必须和试验钥匙所在地域一致 |
| `--image` | 仅 `cold_start` 必填 | 自定义镜像引用（当前填预热模板 ID）；其他场景**禁止**携带 |
| `--data-size-mib` | 仅 `file_sync` 必填 | 只允许 `1` 或 `50`；其他场景**禁止**携带 |
| `--concurrency` | 仅 `concurrency` 必填 | 只允许 `50` 或 `100`；其他场景**禁止**携带 |
| `--sample-count` | 否 | 小样本试跑：覆盖冷启动每组采集次数（配置键 `coldStartSampleCount`），仅 `cold_start` 允许、必须 ≥ 1；正式测量不带 |
| `--rounds` | 否 | 小样本试跑：覆盖文件同步轮数（配置键 `fileSyncRounds`），仅 `file_sync` 允许、必须 ≥ 1；正式测量不带 |
| `--confirm-trial-only` | 是（标记） | 不带这个标记一律拒绝执行（试验会对厂商账号产生真实操作与费用） |

执行人不是命令行选项，来自环境变量 `AF_TRIAL_OPERATOR`（默认 `unknown`）。

跨字段规则的完整表述：`--image` 只在 `cold_start` 用且必填，出现在其他场景直接报错；`--data-size-mib` 只在 `file_sync` 用且必填；`--concurrency` 只在 `concurrency` 用且必填；`--sample-count` 只在 `cold_start` 用（可选）、`--rounds` 只在 `file_sync` 用（可选）。规则在参数解析之后、任何写盘之前用中文错误信息拦截。

退出码：

| 退出码 | 含义 | stderr 输出 |
| --- | --- | --- |
| `0` | 成功 | 无（汇总走 stdout） |
| `2` | 试验流程内可预期的错误：参数组合不对、守卫拦截、试验配置读取失败、提供方名不存在 | 一行 `{"error": "<中文消息>"}`，且保证没有任何文件被写出 |
| `3` | 其他异常（含测量桩的“待试验环境”占位 `NotImplementedError`） | 一行 `{"error": "<脱敏消息>", "error_type": "<异常类型>"}`；已写入的 `samples.jsonl` 原样保留 |

成功时 stdout 打印**一行**汇总 JSON：

```json
{"run_id": "20261220T083000Z-a1b2c3", "scenario": "cold_start", "success_count": 2, "failure_count": 0, "raw_record_path": "/var/tmp/alphafrog-sandbox-trials/results/run-1/samples.jsonl", "report_path": "/var/tmp/alphafrog-sandbox-trials/results/run-1/report.json"}
```

输出目录里会得到：`header.json`（运行头部，含参数快照）、`samples.jsonl`（逐条原始样本）、`report.json` + `report.md`（报告）。

## 5. 五项配置与 Nacos

五项试验参数放在**试验专用的 Nacos 配置**里（与生产服务的配置中心使用是两套：data-id 不同、键名不同、环境变量前缀 `AF_TRIAL_` 不同），data-id 固定 `sandbox-trial.json`。配置键是 camelCase，Python 字段是 snake_case，一一对应：

| JSON 键 | Python 字段 | 默认 | 含义 |
| --- | --- | --- | --- |
| `coldStartSampleCount` | `cold_start_sample_count` | `30` | 冷启动每种 case 采集多少次（预热模板新建、暂停恢复各这么多；无缓存首次新建 1 GiB / 3 GiB 两档各这么多） |
| `idleThresholdSeconds` | `idle_threshold_seconds` | `20` | **统计定义**：界定哪些空闲时段算“等待模型输出”，只用于事后统计归因；验收线“空闲超过 20 秒”是固定定义，不随此值变化 |
| `maxInstanceTtlSeconds` | `max_instance_ttl_seconds` | `60` | 单个测试实例最长存活秒数，到期自动销毁，防止试验实例泄漏持续计费 |
| `pauseThresholdSeconds` | `pause_threshold_seconds` | `20` | **执行规则**：预期等待超过这么多秒才真的发起显式深休眠调用；取文档区间 [20, 30] 的左端点作默认，恰好对齐验收场景；灵敏度试验可热改成 25 或 30，校验为闭区间，越界报错 |
| `fileSyncRounds` | `file_sync_rounds` | `20` | 文件同步每个分组跑多少轮 |

两个“20 秒”是刻意分开的（统计归因 vs 实际触发暂停），不要合并。

环境变量：

| 环境变量 | 默认 | 说明 |
| --- | --- | --- |
| `AF_TRIAL_NACOS_ADDRESS` | 空 | 为空则用内置默认值，不碰网络；配了才拉 Nacos |
| `AF_TRIAL_NACOS_DATA_ID` | `sandbox-trial.json` | 配置文件 ID。**禁止**填生产沙箱服务的配置标识 `python-sandbox.json`（含泳道候选链写法，如 `lane-x.python-sandbox.json`）：填了直接报错，试验不得读取生产配置 |
| `AF_TRIAL_NACOS_GROUP` | **无默认** | 配了地址但没配分组直接报错，避免误拉默认分组里碰巧同名的配置。**禁止**填生产环境与主测试环境的组 `alphafrog-config`、`alphafrog-beta-config`，以及 Nacos 默认组 `DEFAULT_GROUP`（不区分大小写）：填了直接报错 |
| `AF_TRIAL_NACOS_NAMESPACE` | 空 | 命名空间 |
| `AF_TRIAL_NACOS_USER` / `AF_TRIAL_NACOS_PASSWORD` | `nacos` / `nacos` | 试验专用账号，与生产账号无关 |
| `AF_TRIAL_NACOS_CACHE_DIR` | `AF_TRIAL_RESULTS_ROOT/_cache/nacos` | Nacos SDK 本地缓存与日志的根目录，必须在仓库之外。SDK 默认把日志写 `~/logs/nacos/`、把缓存写当前目录的 `nacos-data/`（可能落在仓库里），本试验显式改到这个目录之下（日志 `logs/`、failover `data/`、快照 `snapshot/`），并传 `no_snapshot=True` 让拉取不读旧快照、不写快照；两个环境变量都没有时直接报错，绝不退回 SDK 默认位置 |

拉取到的配置里如果**一个试验参数键都没有**（全是未知键，或干脆是空 dict），直接报错「配置里没有任何试验参数键，疑似拉错配置」——静默用内置默认值会伪装成配置成功，五项参数的真实来源就说不清了。

**为什么只读拉取、不监听**：试验是一次性短进程，只需要开始时的一个参数快照，所以运行开始时调一次 `get_config`（只读）就结束，不注册监听、不起后台线程。生产服务的监听器在 `app/nacos_config.py`，那套逻辑长期占用连接、配置变化时触发回调，是给生产进程用的；试验刻意不复用它，避免试验进程对生产配置中心产生任何写或订阅痕迹。拉取到的原始内容会算 sha256 前 16 位作为 `source_revision` 写进运行头部，事后能对上“这次跑的是哪一版配置”。SDK 报错时对外只说“读取试验配置失败（见部署配置）”，异常原文（可能含地址与凭据）绝不透出。

运行头部 `params_snapshot` 里保存的是这五项的 camelCase 快照（外加 `source` 与 `source_revision`），这样历史运行永远能说清当时用的参数值。小样本试跑的 `--sample-count` / `--rounds` 在读取配置之后、生成采样计划之前覆盖对应两项：`params_snapshot` 记录的是覆盖后的生效值，`param_overrides` 补充说明哪些项被命令行覆盖过；正式测量不带这两个选项，参数一律来自配置。

## 6. 原始记录字段

运行头部（`header.json`，一次成文不再修改，`RunHeader`）除 `run_id`、`scenario`、`provider`、`region`、`image`（命令行 `--image`；文件同步场景记环境变量 `AF_TRIAL_SANDBOX_TEMPLATE` 的值，事后能对上这次用的哪个模板）、`operator`、`environment`、`started_at`、`params_snapshot`、`results_root` 之外，还带：

| 字段 | 说明 |
| --- | --- |
| `param_warnings` | 读取试验参数时产生的警告列表（例如配置里出现未知键、被忽略）。只打在屏幕上进程一退出就丢了，所以随头部落盘；同时 stderr 会输出一行 `{"warnings": [...]}`（无警告时不输出） |
| `param_overrides` | 命令行小样本试跑覆盖的参数记录：键与 `params_snapshot` 一致（camelCase），值形如 `{"value": 生效值, "source": "cli_override"}`。`params_snapshot` 记的已经是生效值，这里补上"哪些项是命令行覆盖的、不是配置给的"；没有覆盖时为空 dict |
| `runner_region` | 试验**运行机**所在地域，来自环境变量 `AF_TRIAL_RUNNER_REGION`（如 `cn-beijing`），未设置记 `unknown`。它与 `region`（沙箱所在地域）不是一回事 |
| `runner_host` | 运行机主机名（`socket.gethostname()`） |

公共字段（所有场景每条样本都有，`RawSample`）：

| 字段 | 类型 | 说明 |
| --- | --- | --- |
| `run_id` | str | 本次运行标识（UTC 时间戳 + 6 位随机 hex） |
| `scenario` | str | 场景标识 |
| `sample_index` | int | 运行内从 1 开始的序号，必须连续 |
| `recorded_at` | str | ISO-8601 UTC 落盘时间 |
| `duration_ms` | int 或 null | 耗时（分位数只对成功样本计算） |
| `success` | bool | 这次采样成功与否 |
| `error_type` / `error_message` | str 或 null | 错误类型 / 中文消息；非 TrialError 一律脱敏为“见部署配置” |
| `raw_ref` | str 或 null | 原始证据文件位置（留在结果目录，报告只给摘要） |
| `extra` | dict | 场景专属字段（见下） |

场景专属字段（`extra`，六个场景各自固定一套）：

**冷启动 `ColdStartExtra`**：`case`（`warm_template_create` / `pause_resume` / `cold_create_no_cache`）、`image_ref`、`image_size_gib`（预热模板新建与暂停恢复两组记 `None`——它们不测镜像体积，报告按"体积未记录"归组，不会与 1/3 GiB 两档混淆）、`create_ms`、`ready_ms`、`sandbox_id`、`pause_ms` / `resume_ms` / `file_survived`（只有 `pause_resume` 组会填：暂停耗时、从发起恢复到恢复后第一条命令成功的耗时——不含随后核对标记文件的时间，暂停前写入的标记文件在恢复后是否还在且内容一致；标记文件读不回来或内容变了都记 `false` 并判恢复失败，不会停在空值；warm 组取默认值 `None`——不是"没测到"，是这组本来就不涉及暂停）。

**成本 `CostExtra`**：`billing_seconds`、`public_unit_price`、`estimated_amount`（金额一律字符串，十进制语义）、`actual_bill_amount`、`paused_seconds`、`paused_saving_amount`、`bill_source`、`pause_mode`（`explicit_deep_pause` / `no_pause`）。

**文件同步 `FileSyncExtra`**：`direction`（`upload` / `download`）、`size_mib`、`size_bytes`、`transfer_mode`（`native_api` / `presigned_url`）、`access_mode`（`read_only` / `write_only`）、`started_at`、`finished_at`、`sha256`、`round_index`。文件同步的计时是**一次传输一条原始记录**，起止时间或时长、传了多少字节、只读还是只写、成败、走哪条通道（沙箱原生文件接口还是云对象存储临时签名链接）都写在同一条记录里。这套字段刻意与平台 02（工作区归档）将来需要的形状保持一致——将来在同一个试验环境里测真实归档传输时可以直接用同样的字段对比；成功率与分位耗时由本试验的报告模块从这些原始记录自行计算，**不取平台 02 的聚合值**。

**失败恢复 `FailureRecoveryExtra`**：`scenario_kind`（`ephemeral_kill_control` 对照组 / `persistent_kill_recovery` 试验组）、`kill_at`、`artifact_name`、`sha256_before`、`sha256_after`、`recovered`、`consistent`、`incomplete_file_overwrote`（未写完的临时文件是否覆盖了已有产物，验收要求它不能是 True）。

**出口策略 `EgressExtra`**：`target`、`in_whitelist`、`reachable`、`blocked`、`bypass_attempt`（`none` / `direct_ip` / `dns_override`）。

**并发配额 `ConcurrencyExtra`**：`requested`、`succeeded`、`failed`、`quota_error_code`、`peak_created`。

JSONL 读写约定：一行一个 JSON 对象、`ensure_ascii=False`（中文原样可读）、UTF-8。样本**逐条追加**：测量每产出一条样本就通过回调写一行 `samples.jsonl`（序号必须连续，错位当场拦截；文件同步的上传记录在上传完成那一刻就写，不等下载结束），运行中途被打断（退出码 3 或被杀）时已写入的行保留，便于事后核对跑到哪一步；测量返回的样本数与落盘条数不一致（测量实现漏了回调）时拒绝生成报告。

## 7. 报告结构

`report.json` 顶层：`report_version`、`generated_at`、`operator`、`provider`、`region`（沙箱所在地域）、`runner_region`（试验运行机所在地域，来自 `AF_TRIAL_RUNNER_REGION`，未声明记 `unknown`）、`runner_host`（运行机主机名）、`environment`（固定 `trial`）、`test_data`（含 `description`、`size_mib`、`sensitive` 固定 False）、`acceptance_lines`（13 条验收线全文）、`measurements`、`cross_cutting_checks`、`conclusion`。

- **`measurements`**：每个场景一份汇总——样本数、成功/失败数、成功率、p50/p95（最近序位法，见 `raw_record.percentile` 的 docstring，保证可复现）、`acceptance_results`（逐条验收线的判定）、`sample_refs`、`extra_summary`（场景内分组概览）。零样本场景每条验收线都判“无法判定 / 无样本”。
- **`extra_summary`（文件同步）**：按（体积, 通道）分组，每组如实给出 `sample_count` / `success_count` / `failure_count` / `error_type_counts` / `p95_ms`。`p95_ms` 与判定用的第 95 百分位都把上传与下载记录合并计算（需求文档写的是「传输第 95 百分位」，不分方向）；要单看某个方向，从原始记录按 `extra.direction` 另算——2026-12-20 正式采样 1 兆字节：合并 335 毫秒，单看上传 373 毫秒、下载 66 毫秒。50 兆字节档的判定只取**可行通道**（`presigned_url`，常量 `LARGE_FILE_VIABLE_TRANSFER_MODES`）——原生文件接口对单次传输有体积上限（暂按 32 兆字节估计，真实上限待试验实测，见待核实清单），50 兆字节走原生接口本来就会全部失败，混算会把总成功率拖到 50%、把「签名链接通道完全可用」误判成不达标；原生接口在该档的样本不参与判定、只留在附加汇总里，判定通过时的说明文字会写出原生接口的样本数、成功数与失败类型分布，并指向附加汇总。1 兆字节档两条通道都可行，维持合并判定。往返一致率按 **（通道, 轮次）** 配对：两条通道的轮次序号各自从 1 开始，只按轮次配对会互相覆盖。配对时同一（通道, 轮次, 方向）出现重复记录、或某轮只有单方向记录，判「无法判定」并写明重复或残缺的数量；**内容损坏的轮次不豁免**：任一侧记了 `size_mismatch`、或上传与下载两侧 sha256 都有却不相等，这一轮直接判一致率不达标，不因它同时算失败轮次而排除出分母（否则轮数放大后会出现成功率 199/200 仍过 99%、一致率只看剩下 99 轮算出 100%，把真正的数据损坏误判成通过）；其余含失败记录的轮次（传输失败、沙箱没建出来）由成功率那条验收线约束，不计入一致率的分母；上传与下载都成功的轮次，两边的 sha256 必须非空且完全相等，缺一边判「无法判定」。成功率达标之后，成功样本里只要有缺有效耗时（为空或非正数）的，第 95 百分位判「无法判定」，不丢掉该样本硬算。文字版报告的场景抬头会说明「抬头的样本数与成功率是全部原始样本的统计，合格判定按各验收标准适用的分组或通道计算」，并把附加汇总渲染成表。
- **冷启动的失败处理**：预热模板新建与暂停后恢复两条线按固定顺序判定。第一步看失败数：失败数大于「总样本数减第 95 百分位名次」时，第 95 百分位必然落在失败样本上，判不达标（原因写明共 n 次、失败 m 次）——只拿成功样本算分位会把「30 次失败 29 次」误判成达标。第二步看成功样本的耗时完整性：失败数不越线时，成功样本里只要有缺有效耗时（为空或非正数）的，判「无法判定」并写明条数，既不丢掉它硬算，也不说成「落在失败样本上」。第三步才拿全部成功样本的耗时算第 95 百分位（最近秩法）与阈值比较。无缓存首次新建必须 1 GiB 与 3 GiB 两档样本齐备（缺任一档判「无法判定」），齐备后先查每档成功率（整档全部失败判不达标），再查成功样本的耗时完整性，最后查分位。文件同步、失败恢复、并发配额在成功率通过后同样检查成功样本的耗时完整性。
- **`acceptance_results`**：每条含 `key`、`metric`、`threshold`、`passed`（三态：`true` 达标 / `false` 不达标 / `null` 无法判定）、`blocking_reason`、`retest_conditions`。不达标或无法判定时，`blocking_reason` 必须引用实测值和阈值（例如“实测 6200 毫秒，高于阈值 1500 毫秒”）。阈值数值一律从 `acceptance.py` 的中文阈值文本现场解析，报告模块不复制任何数字。
- **`cross_cutting_checks`**：四个跨场景核查项——`billing_while_waiting`（等待时段仍计费，成本试验里对照）、`no_direct_db_access`（远程沙箱连不到本机数据库：数据经只读临时签名链接拉取、产物经只写临时签名链接回传）、`no_secrets_in_sandbox_env`（平台密钥与数据库口令不进沙箱环境变量）、`presigned_url_revocability`（临时签名链接能否提前作废：改用临时访问凭据签发后再吊销凭据，未到期链接是否立刻失效；这是试验阶段专项核实点，不作既定前提）。骨架阶段 `result` 全为 `null`（待核实）。
- **`conclusion`**：`overall`（`通过` / `不通过` / `受阻`）、`blocking_items`、`retest_conditions`、`production_cutover_recommended` **恒为 `False`**（这是硬约束：六项全部达标只说明具备接入条件，是否切换生产流量另行评审，报告无权替人决定，`build_report` 会忽略任何想把它置 True 的输入）、`production_cutover_note`、`overseas_sandbox_recommended` / `overseas_reason`（本版未覆盖，待核实）、`compliance_confirmation`（本版只用非敏感测试数据，不填写）、`runner_region_note`（运行机与沙箱的地域关系：未声明 → 耗时的地域背景无法判断；跨地域 → 耗时含跨地域网络、不能当作同地域内网耗时；同地域 → 写明同在哪个地域）。

`report.md` 是同一份报告的可读中文 Markdown（概要表、按场景的验收线判定表、跨场景核查项表、结论），给人工评审用。

## 8. 验收线来源

13 条验收线全部来自需求文档**细节页第三章**（每条 `AcceptanceLine.basis` 均为“细节页第三章”），集中在 `trials/acceptance.py`，数量与分组：冷启动 3 条、成本 3 条、文件同步 2 条、失败恢复 1 条、出口策略 2 条、并发配额 2 条。所有阈值数值只在这一处出现；报告判定时从中文阈值文本解析数值。每条 `calibrated_after_test=True`：这些阈值是试验前定的目标值，试验跑完后要用实测数据校准一次（阈值定得是否现实），不是既定结论。

## 9. 待核实清单

骨架里所有 `待核实` 标记的汇总。负责人：Cindy（试验负责人）、capri-codex-m5（沙箱代码 owner）、ccqwen-Max-mbp、试验环境（试验账号与环境准备方）。2026-12-22 起剩余试验本轮不做：下面各条按原样保留，只记录当时未核实的内容，不再等环境、不再回填。

| # | 位置 | 待核实内容 | 负责人 |
| --- | --- | --- | --- |
| 1 | `measure_file_sync.py` / `report.py` | 沙箱**原生文件接口的单次传输体积上限**：暂按 32 兆字节估计（据此 50 兆字节档只按可行通道 presigned_url 判定，原生接口样本只入附加汇总），真实上限值要等试验环境实测后回填 | capri-codex-m5 |
| 2 | `trial_params.py`（Nacos 拉取） | 试验环境 Nacos 是否改过端口（默认按 8848 拼）、是否要求 https | 试验环境 |
| 3 | `providers/base.py` 全部抽象方法 | 开发包真实方法名已按官方文档指定的 `e2b==2.31.0` 核对（2026-12-20，本机临时环境装包后用 `inspect` 读签名，未调用任何厂商接口）：创建 `Sandbox.create(template, timeout, allow_internet_access=True, network=SandboxNetworkOpts(allow_out, deny_out, rules, …), lifecycle=SandboxLifecycle(on_timeout='pause'\|'kill'))`，执行 `sbx.commands.run(cmd)` 返回 `CommandResult(stdout, stderr, exit_code, error)`，文件 `sbx.files` 与 `sbx.upload_url` / `sbx.download_url`，暂停 `sbx.pause(keep_memory=True)`，重连 `Sandbox.connect`，销毁 `sbx.kill()`，状态 `sbx.is_running()` / `sbx.get_info()`（`SandboxInfo` 含 `state`、`started_at`、`end_at`、`allow_internet_access`）。每个方法的说明里都写了对应关系。**2026-12-20 进展**：创建 / 执行命令 / 查状态 / 销毁四个调用已在测试机对真实服务实测通过（冒烟脚本：创建约 480~520 毫秒、执行约 100 毫秒）；暂停、重连恢复、文件读写（`files.write` / `files.read`）已按核对过的签名实现进适配器，并由 2026-12-20 测试机小样本试跑实测通过（暂停调用本身每次 14 到 15 秒、恢复 807 到 956 毫秒、1 兆字节上传 110 毫秒 / 下载 58 到 75 毫秒）；签名链接（`upload_url` / `download_url`）等对象存储桶就绪后再实现。对照 2.31.0 源码核实的三个事实已落进适配器：命令非零退出码时开发包抛 `CommandExitException` 而不是返回结果，`exec()` 把它还原成带退出码的执行结果；重连不传 `timeout` 会把存活上限重置成默认 300 秒，每次 `connect` 都显式传回实例的存活上限；厂商异常包装成 `TrialError` 时用 `from None`，不把原始异常对象挂在 `__cause__` 上。**仍待核实**：暂停是否真的休眠不计费、暂停 14 到 15 秒对「暂停省钱」这笔账的影响（成本试验核对）、签名链接有效期上限与能否提前作废、执行超时的真实语义、状态枚举取值 | capri-codex-m5 |
| 4 | `providers/aliyun_agent_sandbox.py::assert_trial_environment` | 接入形状已核实（官方文档 + 2026-12-20 只读请求）：接入点按地域分 `https://api.<地域>.sandbox.aliyuncs.com`，沙箱域名 `<地域>.sandbox.aliyuncs.com`，开发包用 `api_url` / `domain` / `api_key` 三个参数（或环境变量 `E2B_API_URL` / `E2B_DOMAIN` / `E2B_API_KEY`）；钥匙与地域绑定（拿去请求别的地域回 401 `api key is invalid`）；钥匙可配来源 IP 允许名单（不在名单内回 403 `source IP is not allowed by API key policy`）。**2026-12-20 进展**：真实校验已实现——试验标记与钥匙缺失/为空先拦；再用钥匙对该地域接入点做一次只读探测（GET `/sandboxes`，与冒烟脚本同形）：200 放行，401 判“钥匙与地域不匹配”，403 判“本机地址不在来源地址允许名单”并提示绕过代理。**仍待核实**：401/403 的中文结论是按当日冒烟实测的两种响应写的，服务端语义若变化再回填；钥匙在试验允许列表的核对以服务端为准 | capri-codex-m5 / 试验环境 |
| 5 | `providers/aliyun_agent_sandbox.py::pause` | 开发包有 `sbx.pause(keep_memory=True)` 和 `sbx.beta_pause`（都返回 bool），所以“显式暂停”在接口层是有方法可调的。**2026-12-20 进展**：适配器已按 `pause(keep_memory=True)` 实现，冷启动 `pause_resume` 场景会真的调用它并计时。2026-12-20 测试机小样本实测：调用成功，但每次 14 到 15 秒才返回（三次 15227 / 14241 / 14156 毫秒），恢复 807 到 956 毫秒、标记文件全部保留。**仍待核实**：阿里云这一侧暂停后是否真的不计费，以及暂停本身的 14 到 15 秒能不能被省下的钱抵掉——成本试验专门核对 | capri-codex-m5 |
| 6 | `measure_cold_start.py` | 1 GiB / 3 GiB 两档自定义镜像由试验环境构建并推送，`image_ref` 当前是占位。**2026-12-20 进展**：预热模板 `ho5f4638c8aps8eddk8a` 已就绪，冷启动采集只跑 `warm_template_create` 与 `pause_resume` 两 case；`cold_create_no_cache` 因两档镜像未就绪不采集、报告判“无法判定”，镜像就绪后放开 | 试验环境 |
| 7 | `measure_cold_start.py`（镜像档位注释） | 实际镜像体积与目标档位（1/3 GiB）的偏差要在测量时核实并回填 `image_size_gib` | 试验环境 |
| 8 | `measure_failure_recovery.py` | 失败恢复每组轮数暂定 10，是否要进 `sandbox-trial.json` 成为第六项参数，待确认 | Cindy |
| 9 | `measure_egress.py` | 白名单行情接口域名、名单外域名、公网数字 IP 的真实值由试验环境提供（当前全是占位字符串，不得当真） | 试验环境 |
| 10 | `measure_egress.py` | 出口策略每组探测次数暂定 10，是否要进试验配置，待确认 | Cindy |
| 11 | `measure_egress.py`（DNS 组） | 沙箱内能否自定义域名解析（改解析配置），决定 dns_override 组怎么实现 | capri-codex-m5 |
| 12 | `report.py`（成本判定） | 真实账单从厂商账单导出后导入，才能判定成本三条验收线；导入方式与账单字段映射待定 | 试验环境 |
| 13 | `report.py::build_report` | 海外沙箱可行性结论本版未覆盖，待试验环境就绪后另行测量 | Cindy |
| 14 | `providers/registry.py` | 是否增加第二家提供方作对照（当前只登记 aliyun_agent_sandbox） | capri-codex-m5 |
| 15 | `measure_file_sync.py` | **2026-12-20 进展**：`native_api` 通道（沙箱原生文件接口 `files.write` / `files.read`）已实现，1 兆字节档今日可采；`presigned_url` 通道因对象存储桶未就绪**今日不采集**，50 兆字节档判“没有可行通道的样本，无法判定”，桶就绪后放开 `run()` 里的跳过条件即可补测。1 兆字节档的调用已由 2026-12-20 测试机小样本试跑实测通过（上传 110 毫秒、下载 58 到 75 毫秒，字节数与 sha256 全部一致）；正式采样 1 兆字节 20 轮 40 条全部成功，第 95 百分位（上传与下载合并）335 毫秒——单看上传 373 毫秒、下载 66 毫秒——20 轮校验全部一致；300 秒传输超时常量 `TRANSFER_REQUEST_TIMEOUT_SECONDS` 在 1 兆字节档未触发，**待 50 兆字节档验证** | capri-codex-m5 |
| 16 | `providers/aliyun_agent_sandbox.py::create`（模板解析） | 文件同步场景没有 `--image` 选项：创建沙箱时 `image_ref=None`，提供方从环境变量 `AF_TRIAL_SANDBOX_TEMPLATE` 取模板（测试机填当前可用的预热模板）。已核实：开发包 `e2b==2.31.0` 对 `template=None` 会退回它自己的默认模板名 `base`（`Sandbox.default_template`），阿里云一侧没有这个名字，所以两者都空时提供方在发请求之前直接报错、不让空模板落到开发包。2026-12-20 测试机小样本试跑已验证：用预热模板做 1 兆字节文件传输正常；显式传入只有空白的 `image_ref` 会被拒绝、不悄悄退回环境变量 | capri-codex-m5 |

## 10. 如何运行测试

测试文件统一命名为 `check_*.py`（**不是** `test_*.py`），在 `trials/tests/` 下。原因：`pythonSandboxService/` 整个目录是服务的构建上下文，服务的单元测试也住在 `pythonSandboxService/tests/`；如果有人在服务根目录随手跑一次默认的 `pytest`，`test_*.py` 会被默认收集规则收走、混进服务的单元测试。`check_*.py` 在默认收集规则下不会被收集。因此运行本目录测试必须显式指定收集规则：

```
conda run -n af-sandbox-scratch python -m pytest -o 'python_files=check_*.py' pythonSandboxService/trials/tests -q
```

（在仓库根目录执行；通配符要加单引号，否则 zsh 会先把它展开成文件名；该环境为 Python 3.13.18 + pytest 9.2.0，233 项全部通过；Python 3.10.22 下同样 233 项全部通过。其中 28 项是执行阶段第一批实现时补充的：命令非零退出码还原成结果、输出脱敏、八个动作的厂商异常都不保留原始异常对象、重连显式传存活上限、空白镜像引用拒绝、就绪轮询对瞬时错误重试、恢复后标记文件读不回来记未保留、暂停恢复被中断仍销毁、文件同步上传记录先于下载落盘、内容损坏轮次不豁免一致率、模板环境变量检查先于读配置与探测，以及一条带敏感字样的假错误走完真实命令行后所有落盘内容只有星号的端到端检查。）

验证试验代码不会混进服务测试的收集检查（只收集、不执行；输出里不应出现任何 `trials/` 下的条目，服务自己 `tests/` 的收集报错与本目录无关）：

```
conda run -n af-sandbox-scratch python -m pytest pythonSandboxService --collect-only -q 2>&1 | tail -5
```

两条命令都不要用 Docker：本目录的测试全部进程内运行，不依赖容器与数据库。
