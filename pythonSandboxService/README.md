# Python 沙箱服务（FastAPI + llm-sandbox）

## 作用
为 agent 提供 Python 代码执行能力，支持通过 `dataset_ids`（首项是主数据集）将 Java 侧落盘的数据复制进容器执行环境。

## 启动
```bash
pip install -r requirements.txt
uvicorn app.main:app --host 0.0.0.0 --port 8095
```

## 环境变量
- `AF_SANDBOX_DATA_DIR`：数据集基目录（默认 `data/agent_datasets`）
- `AF_SANDBOX_MAX_CONCURRENCY`：最大并行数（默认 `2`）
- `AF_SANDBOX_EXECUTION_TIMEOUT`：执行超时秒数（默认 `5`）
- `AF_SANDBOX_MEMORY`：容器内存限制（默认 `512m`）
- `AF_SANDBOX_MEMSWAP`：内存+swap 限制（默认 `512m`）
- `AF_SANDBOX_BACKEND`：容器后端（默认 `docker`）
- `AF_SANDBOX_WORKDIR`：容器工作目录（默认 `/sandbox`）
- `AF_SANDBOX_SKIP_ENVIRONMENT_SETUP`：是否跳过 llm-sandbox 每次创建 venv/升级 pip 的环境初始化。当前非 root 容器模式**只支持 `true`（默认）**：`false` 会启动失败关闭——该路径依赖 llm-sandbox 以 root 执行 chown，且运行时镜像的 venv 是构建期 root 属主，与非 root 容器合同不相容（260818）。
- `AF_SANDBOX_CHILD_USER`：沙箱容器以哪个用户运行（docker `--user` 语义，默认 `alphafrog-sandbox` = uid 10000/gid 10001，等价写法 `10000:10001`）。容器内不存在任何 root 进程；启动后服务会实际校验容器内 uid/gid 非零、数字形式与配置精确一致，任一失败即关闭容器并拒绝服务。root 的任何写法（`root`、`0`、`root:10001` 等）启动即拒。
- `AF_SANDBOX_PREINSTALLED_LIBRARIES`：运行时镜像已预装、无需每次 pip install 的库（默认 `numpy,pandas,matplotlib,scipy,duckdb`；名字按 PEP 503 规则归一后比较）
- `AF_SANDBOX_ALLOW_CREATE_WITHOUT_OPERATION_ID`：是否允许无 `operation_id` 的旧创建路径（默认 `false`，生产失败关闭）

### D14 非生产兼容开关（必须成组启用）

生产 create 默认要求非空 `operation_id` 与完整 canonical 身份字段，并写入 operation 索引。

若开发/单测需要无键 Legacy 夹具，必须**同时**显式打开两层开关（只开一层会在下一层失败）。Java 工具侧原先还有第三层 `sandbox.create.allow-legacy-without-capacity`，它的读取方已随异步工具任务改造删除，配置键也一并清掉，不再列出：

| 层 | 开关 | 默认 |
|---|---|---|
| Gateway | `sandbox.gateway.allow-create-without-operation-id` / `AF_SANDBOX_GATEWAY_ALLOW_CREATE_WITHOUT_OPERATION_ID` | `false` |
| Python | `AF_SANDBOX_ALLOW_CREATE_WITHOUT_OPERATION_ID` | `false` |

约束（违反即不可接生产）：

- 无 `operationId` 幂等恢复
- 不可把启用了上述开关的进程指向生产 Gateway/Python

请求不要求带数据集：`dataset_ids` 可以为空（纯计算任务）。

## 数据约定
Java 侧建议将数据落盘：
```
<data_dir>/<dataset_id>/data.parquet
<data_dir>/<dataset_id>/meta.json
```

## 接口
### POST /tasks（创建任务）

请求体＝幂等键 + 核心运行参数，共 15 个蛇形命名字段：

```json
{
  "operation_id": "run-1:toolcall-1:1",
  "request_fingerprint": "sha256:64位小写十六进制",
  "code": "print('hello')",
  "libraries": ["numpy"],
  "timeout_seconds": 5,
  "dataset_ids": ["ds_20240101_abc"],
  "paths_dataset_csv": "",
  "path_manifest_csv": "",
  "resource_class": "STANDARD",
  "memory_limit_bytes": 536870912,
  "run_id": "run-1",
  "workspace_id": "0e8f...-uuid",
  "workspace_generation": "1",
  "collect_artifacts": false,
  "collect_artifact_max_bytes": 1048576
}
```

字段说明：

- 幂等键：`operation_id`（操作号，形如 `runId:toolCallId:attempt`，生产必填）与
  `request_fingerprint` 同有同无；指纹必须带 `sha256:` 前缀且是 64 位小写十六进制，
  由调用方按 Java 侧 CanonicalSandboxCreateSpec 的固定规则算出。沙箱不重算指纹、
  不核对任何摘要，指纹与内容是否一致由调用方负责。
- `dataset_ids` 首项是主数据集（结果里的 `dataset_dir` 按它拼 `<workdir>/input/<主数据集>`，
  不带数据集时为空串）；请求可以完全不带数据集（纯计算或只读工作区）。
- `memory_limit_bytes` 可选：内存上限由资源档位决定。缺省时按 STANDARD／HEAVY 档位补各自的
  配置默认值；显式给出时必须等于该档位的默认值，否则返回 400（模型层只校验大于 0，
  档位比对在服务层）。
- 工作区身份三字段（`run_id`/`workspace_id`/`workspace_generation`）必须同时提供或同时缺省。
- `collect_artifacts=true` 时必须带正的 `collect_artifact_max_bytes`。

幂等与冲突规则（存储包把守）：

- 同操作号 + 同指纹 + 同请求内容 → 返回原任务（不重复入队）。
- 同操作号但指纹不同 → 409 冲突；同操作号同指纹但请求体不同 → 也是 409。
- 按操作号取消先到 → 登记一条没有请求体的已取消任务（墓碑），迟到的创建按原样
  返回这条已取消任务，不会执行。
- 兼容：老网关滚动发布期间发的 28 字段旧形态请求被接受——多余键一律忽略
  （旧形态是新形态的超集，15 个保留字段的值一一对应）。主环境三个服务
  （沙箱、网关、智能体服务）都升级之后，对多余键的容忍保留（零成本），不需要
  专门删除。

发布顺序（必须遵守）：

- 沙箱、网关、智能体服务三个服务用**同一个版本批次**（同一提交构建）发布，主环境
  手动滚动时严格按「**沙箱 → 网关 → 智能体服务**」的顺序逐个升级，每一步确认
  服务健康、再进行下一步。
- 原因：新网关不再发送那 13 个已删除的字段，而**老沙箱**在请求带操作号时仍然
  要求必须有其中的六个规范身份字段（`canonical_spec_schema_version`、`code_hash`、
  `immutable_dataset_snapshot_digest`、`runtime_environment_version`、
  `libraries_digest`、`sandbox_options_digest`），缺失时请求体校验不过。所以如果
  先升级网关、沙箱还是旧版（顺序反了），网关发出的新形态创建请求会被旧沙箱以
  422 拒绝，在沙箱升级完成之前工具调用全部失败。反过来（沙箱先升级、网关还是
  旧版）没有影响：新沙箱对旧形态请求照常处理。
- 沙箱服务自身还有一层顺序：先构建运行镜像并把 Image ID 配进 `AF_SANDBOX_IMAGE`，
  再升级沙箱服务（见下方「部署顺序」）。

返回：
```json
{
  "task_id": "uuid",
  "status": "QUEUED",
  "existing": false,
  "request_fingerprint": "sha256:64位小写十六进制"
}
```

## 说明
- 非根拷贝通道（`container_copy`，现位于 `app/security/container_copy` → docker `put_archive`，tar 条目属主=容器用户）：请求时将数据文件复制到容器内的 `dataset_dir`；llm-sandbox 的 `copy_to_runtime`（内部以 root 执行 chown）已从所有生产路径移除。
- 默认会安装 numpy（可通过 `libraries` 覆盖）。
- **预装平台脚本**：数据集装载器（`af_dataset_loader.py`、`dataset_manifest.py`）与有界包装器五个模块（`__init__.py`、`output_capture.py`、`bounded_exec_wrapper.py`、`capture_reader.py`、`payload_contract.py`）构建期预装进运行镜像 `/opt/alphafrog/sandbox-platform/`（装载器在顶层、包装器在 `app/` 子目录，root 所有、文件 0444），任务期不再逐任务拷入；包装器以 `PYTHONPATH=/opt/alphafrog/sandbox-platform python -m app.bounded_exec_wrapper` 运行，用户代码经 `loaderPythonPath`（即该预装目录）导入装载器，导入名不变。任务期也不再执行 `pip list` 包列表扫描与 `import alphafrog_finance` 探针——`execution_environment` 的 `library_set_digest`/`package_apis`/`inventory_complete` 取自启动期核对并缓存的镜像标签。
- **部署顺序（必须）**：先构建运行镜像（`docker_build.sh runtime`）并把产出的 Image ID 配进 `AF_SANDBOX_IMAGE`，再升级本服务。老服务＋新镜像安全（老服务仍拷任务本地副本且 sys.path 优先）；新服务＋老镜像会被启动期核对拒绝——服务启动时比对镜像标签 `com.alphafrog.runtime.platformScriptsDigest` 与自身七个平台脚本（`app/platform_manifest.py` 同一实现），缺失或不一致即拒绝启动，错误信息提示「运行镜像与服务版本不匹配，请用同一提交重建运行镜像」。每次改动包装器/装载器/服务端契约都要重建运行镜像并按上述顺序切换。运行镜像阶段 2 另有可读版本号标签 `alphafrog-sandbox-runtime:<git 短号 12 位>`（部署仍绑定不可变 Image ID）。更换运行镜像之后，智能体服务的 Nacos 配置 `finance-record-channel` 里的 `targetEnvironment`（`environmentId`、`imageDigest`、`librarySetDigest`、`packageApis`）要按新镜像同步（`environmentId` 随镜像变，取新镜像上任意一个任务的 `execution_environment`）；不同步时新镜像上产生的金融记录会被判为跨环境（证据级别 `CUSTOM_UNVERIFIED`，触发 `FINANCE_CROSS_ENVIRONMENT` 指标），记录仍然落库，任务成败不受影响。

## 输出上限与 Nacos 配置快照（MethodSpec V5 §7.2）

`python-sandbox.json`（Nacos data id）使用四个 camelCase 键：`stdoutMaxBytes`、
`stderrMaxBytes`、`recordChannelMaxBytes`、`recordChannelMaxRecords`
（示例见 `config/python-sandbox.example.json`）。

- **应用默认值**：`app/config.py` 的 `DEFAULT_OUTPUT_LIMITS`，取自 Spec §7.1
  包装器输入示例的形状值；正式生产数字必须由工作包 C/D 的四段测试确认后更新。
- **静态硬上限**：`app/config.py` 的 `HARD_OUTPUT_LIMIT_CEILINGS`，写在代码里。
  Nacos 只能把值调低或调到硬上限，超过硬上限的值会被钳制到硬上限并记录事件，
  动态配置永远不能提高硬上限。
- **整份校验 + last-known-good**：`DynamicSandboxConfig` 保存一份完整、不可变
  的上一已知可用配置快照。整份 payload 校验通过（JSON 对象、每个已知键类型/
  范围合法）才原子替换；任何非法 payload（坏 JSON、非对象、类型错误、负值）
  整体拒绝并继续使用上一已知可用配置，不做部分应用。未知键忽略并告警。
- **任务快照冻结**：`output_limits_snapshot()` 返回四个上限加 `sourceRevision`
  共五个键；`create_task()` 创建任务时冻结该快照（幂等重复创建返回原快照），
  执行中只读任务快照，不得重新读取热配置。
- **Nacos 默认关闭**：`AF_CONFIG_NACOS_ENABLED` 缺省不为 `true` 即不启动监听；
  生产发布时显式打开。四段测试未完成前，金融计算结果通道保持关闭。
