"""试验专用参数（五项）及其读取逻辑。

这五项参数放在试验专用的 Nacos 配置里（data-id 默认 ``sandbox-trial.json``），
与生产服务的 Nacos 配置完全是两套：键名不同、data-id 不同、环境变量前缀不同
（AF_TRIAL_ 开头），生产服务不会读它，试验也不读生产配置。

两个"20 秒"阈值的分工（容易混淆，特意写清楚）：
- idle_threshold_seconds（JSON 键 idleThresholdSeconds）：统计定义。它界定
  哪些空闲时段算"等待模型输出"，只用于事后统计和归因，对齐验收场景里
  "空闲超过 20 秒"这一固定定义；验收线本身不随这个配置变化。
- pause_threshold_seconds（JSON 键 pauseThresholdSeconds）：执行规则。脚本
  预期还要等多久才真的发起显式深休眠调用。文档写"默认 20 到 30 秒"，本骨架
  取左端点 20 作为默认值，这样默认行为正好对齐验收场景"空闲超过 20 秒时
  显式深休眠"；灵敏度试验可以热改成 25 或 30，因此校验为 [20, 30] 闭区间。
两个参数保持独立、默认都是 20（已确认：试验负责人，2026-12-20）。

读取方式：运行开始时对 Nacos 做一次只读拉取（get_config），不注册监听、不启动
后台线程。生产服务的监听器在 app/nacos_config.py，那套逻辑会长期占用连接并在
配置变化时触发回调，是给生产进程用的；试验是一次性短进程，只需要开始时的一个
快照，所以刻意不复用生产监听器，避免试验进程对生产配置中心产生任何写或订阅痕迹。

SDK 的本地落盘（日志与配置缓存）必须指定到仓库之外：nacos-sdk-python==0.1.14
默认把日志写到 ~/logs/nacos/、把配置缓存写到当前目录的 nacos-data/（failover
与 snapshot 两个子目录）——当前目录常常就是代码仓库，缓存会污染 Docker 构建
上下文。所以构造客户端时用 logDir 指日志目录、构造后改 failover_base /
snapshot_base 两个实例属性指缓存目录，全部落在 AF_TRIAL_NACOS_CACHE_DIR（未
设置时用 AF_TRIAL_RESULTS_ROOT 下的 _cache/nacos）之下，并传 no_snapshot=True
让 get_config 不读旧快照、不写快照。缓存目录同样要在仓库之外（见
resolve_nacos_cache_dir 的校验）。
"""

from __future__ import annotations

import hashlib
import json
import os
import re
from dataclasses import asdict, dataclass, replace
from pathlib import Path

from trials.errors import TrialError

# JSON 配置键（camelCase，与 sandbox-trial.json 中的键严格一致）→ Python 字段名。
# 顺序固定，校验和快照都按这份映射走。
PARAM_JSON_KEYS: dict[str, str] = {
    "coldStartSampleCount": "cold_start_sample_count",
    "idleThresholdSeconds": "idle_threshold_seconds",
    "maxInstanceTtlSeconds": "max_instance_ttl_seconds",
    "pauseThresholdSeconds": "pause_threshold_seconds",
    "fileSyncRounds": "file_sync_rounds",
}

# pause_threshold_seconds 的合法闭区间（文档：默认 20 到 30 秒）。
PAUSE_THRESHOLD_MIN_SECONDS = 20
PAUSE_THRESHOLD_MAX_SECONDS = 30

# 禁止试验读取的 Nacos 配置标识与配置组。这些都是生产（或主测试环境）沙箱
# 服务在用的配置：试验读它们轻则把生产参数当成试验参数用，重则对生产配置
# 中心留下试验进程的读取痕迹，所以必须在发请求之前按名字拦下，不能指望
# "拉到了发现键不对"这种事后检查（生产配置里可能碰巧也有同名键）。
FORBIDDEN_NACOS_DATA_IDS: tuple[str, ...] = ("python-sandbox.json",)
# 泳道候选链写法：泳道配置是"泳道名.生产配置名"链起来的，例如
# lane-x.python-sandbox.json，同样属于生产沙箱服务的配置标识。
FORBIDDEN_NACOS_DATA_ID_SUFFIXES: tuple[str, ...] = (".python-sandbox.json",)
# 生产配置组（alphafrog-config）、主测试环境配置组（alphafrog-beta-config，由测试
# 环境控制器注入容器）与 Nacos 默认组（DEFAULT_GROUP）。试验分组必须是专门的
# 试验分组；按 Nacos 惯例组名不区分大小写，所以匹配时统一小写。
FORBIDDEN_NACOS_GROUPS: tuple[str, ...] = ("alphafrog-config", "alphafrog-beta-config", "DEFAULT_GROUP")


def is_forbidden_nacos_data_id(data_id: str) -> bool:
    """判断配置标识是不是生产沙箱服务的配置（本体或泳道候选链写法）。

    匹配规则：与 FORBIDDEN_NACOS_DATA_IDS 中的任一项相等，或以
    FORBIDDEN_NACOS_DATA_ID_SUFFIXES 中的任一后缀结尾（大小写不敏感）。
    """
    candidate = data_id.strip().lower()
    if not candidate:
        return False
    if any(candidate == name.lower() for name in FORBIDDEN_NACOS_DATA_IDS):
        return True
    return any(candidate.endswith(suffix.lower()) for suffix in FORBIDDEN_NACOS_DATA_ID_SUFFIXES)


def is_forbidden_nacos_group(group: str) -> bool:
    """判断配置组是不是生产/主测试环境的组或 Nacos 默认组（不区分大小写）。"""
    candidate = group.strip().lower()
    if not candidate:
        return False
    return any(candidate == name.lower() for name in FORBIDDEN_NACOS_GROUPS)


@dataclass(frozen=True)
class TrialParams:
    """五项试验参数的不可变快照。

    字段含义与默认值（JSON 键见 PARAM_JSON_KEYS）：
    - cold_start_sample_count：冷启动每个分组采集多少次。
    - idle_threshold_seconds：统计定义，界定哪些空闲时段算"等待模型输出"，
      只用于统计归因；验收线"空闲超过 20 秒"是固定定义，不随此值变化。
    - max_instance_ttl_seconds：单个测试实例最长存活秒数，到期自动销毁，
      防止试验实例泄漏在试验账号里持续计费。
    - pause_threshold_seconds：执行规则，预期等待超过这么多秒就真的发起
      显式深休眠；合法区间 [20, 30]。
    - file_sync_rounds：文件同步每个分组跑多少轮。

    source / source_revision 记录这份参数是内置默认值还是从 Nacos 拉的，以及
    拉到的原始内容指纹，便于事后审计某次运行当时用的到底是哪份配置。
    """

    cold_start_sample_count: int = 30
    idle_threshold_seconds: int = 20
    max_instance_ttl_seconds: int = 60
    pause_threshold_seconds: int = 20
    file_sync_rounds: int = 20
    source: str = "defaults"
    source_revision: str | None = None

    def to_snapshot_dict(self) -> dict:
        """把全部字段导出为可写入运行头部的快照。

        快照键用 Nacos 配置里的 camelCase 键名（而不是 Python 字段名），这样
        对照 sandbox-trial.json 或 Nacos 控制台的历史版本时一眼就能对上；
        另附 source 与 source_revision 说明来源。
        """
        snapshot = {
            json_key: getattr(self, field_name)
            for json_key, field_name in PARAM_JSON_KEYS.items()
        }
        snapshot["source"] = self.source
        snapshot["source_revision"] = self.source_revision
        return snapshot


# 内置默认参数。source 固定为 "defaults"：没配 AF_TRIAL_NACOS_ADDRESS 时就用它，
# 保证没有 Nacos 也能在本地跑通骨架流程。
DEFAULT_TRIAL_PARAMS = TrialParams(source="defaults")

_INT_RE = re.compile(r"^[0-9]+$")


def _coerce_positive_int(json_key: str, value) -> int:
    """把配置值强转为正整数；转不了或小于 1 就抛 TrialError（中文消息）。"""
    if isinstance(value, bool):
        raise TrialError(
            f"试验配置项 {json_key} 的值必须是正整数，不能是布尔值：{value!r}"
        )
    if isinstance(value, int):
        coerced = value
    elif isinstance(value, float) and value.is_integer():
        coerced = int(value)
    elif isinstance(value, str) and _INT_RE.match(value.strip()):
        coerced = int(value.strip())
    else:
        raise TrialError(
            f"试验配置项 {json_key} 的值必须是正整数，收到的是：{value!r}"
        )
    if coerced < 1:
        raise TrialError(
            f"试验配置项 {json_key} 的值必须 ≥ 1，收到的是：{coerced}"
        )
    return coerced


def validate_params_payload(payload: dict) -> tuple[TrialParams, list[str]]:
    """校验一份试验配置（已解析成 dict），返回 (TrialParams, 警告列表)。

    规则：
    - 只认 PARAM_JSON_KEYS 里的五个 camelCase 键；
    - 未知键不报错（不失败），把键名收集进返回的警告列表里，方便人去 Nacos
      控制台清理拼写错误；
    - 每一项都必须是正整数；pauseThresholdSeconds 额外要求落在 [20, 30]
      闭区间内，越界即 TrialError；
    - 缺项直接用内置默认值补上（配置文件允许只写要改的项）。

    说明：本函数返回值是二元组，比最初规格里写的"只返回 TrialParams"多带了
    警告列表——因为未知键警告必须能传给调用方（命令行会打印出来），塞进
    TrialParams 字段又会污染参数快照，所以选择改签名。这是相对原规格的一处
    已声明偏差。
    """
    warnings: list[str] = []
    known_keys = set(PARAM_JSON_KEYS)
    for key in payload:
        if key not in known_keys:
            warnings.append(f"忽略未知的试验配置项：{key}（sandbox-trial.json 只认 {sorted(known_keys)}）")

    values: dict[str, int] = {}
    for json_key, field_name in PARAM_JSON_KEYS.items():
        default = getattr(DEFAULT_TRIAL_PARAMS, field_name)
        raw = payload.get(json_key, default)
        values[field_name] = _coerce_positive_int(json_key, raw)

    pause_value = values["pause_threshold_seconds"]
    if not (PAUSE_THRESHOLD_MIN_SECONDS <= pause_value <= PAUSE_THRESHOLD_MAX_SECONDS):
        raise TrialError(
            f"试验配置项 pauseThresholdSeconds 的值必须在 "
            f"[{PAUSE_THRESHOLD_MIN_SECONDS}, {PAUSE_THRESHOLD_MAX_SECONDS}] 区间内"
            f"（文档：默认 20 到 30 秒），收到的是：{pause_value}"
        )

    params = TrialParams(
        cold_start_sample_count=values["cold_start_sample_count"],
        idle_threshold_seconds=values["idle_threshold_seconds"],
        max_instance_ttl_seconds=values["max_instance_ttl_seconds"],
        pause_threshold_seconds=values["pause_threshold_seconds"],
        file_sync_rounds=values["file_sync_rounds"],
        source="defaults",
        source_revision=None,
    )
    return params, warnings


def resolve_nacos_cache_dir(environ: dict | None = None) -> Path:
    """解析 Nacos 客户端的本地缓存根目录（日志与配置缓存都放在它下面）。

    来源优先级：
    1. 环境变量 AF_TRIAL_NACOS_CACHE_DIR（显式指定）；
    2. 否则用 AF_TRIAL_RESULTS_ROOT 下的 _cache/nacos——结果根目录本来就在
       仓库之外，把缓存放它下面不会污染构建上下文；
    3. 两者都没有 → TrialError，绝不退回 SDK 默认位置（当前目录的 nacos-data/
       与 ~/logs/nacos/），否则试验在仓库里跑一次就往构建上下文里塞缓存。

    解析出来的目录还要校验不在任何 Git 工作树里（复用 trial_env.
    inside_git_worktree）：哪怕有人把 AF_TRIAL_NACOS_CACHE_DIR 指进仓库，
    也在这里拦下。trial_env 在函数内部局部导入，避免把"环境守卫模块"变成
    本模块的模块级依赖（trial_params 会被各测量模块引用，导入面越窄越好）。
    """
    env = os.environ if environ is None else environ
    configured = env.get("AF_TRIAL_NACOS_CACHE_DIR", "").strip()
    if configured:
        cache_root = Path(configured).expanduser().resolve()
    else:
        results_root = env.get("AF_TRIAL_RESULTS_ROOT", "").strip()
        if not results_root:
            raise TrialError(
                "Nacos 缓存目录未指定：请设置 AF_TRIAL_NACOS_CACHE_DIR，"
                "或设置 AF_TRIAL_RESULTS_ROOT（缓存将放在其下 _cache/nacos）；"
                "SDK 默认会把缓存写进当前目录，可能落在代码仓库里，拒绝使用默认位置"
            )
        cache_root = Path(results_root).expanduser().resolve() / "_cache" / "nacos"

    from trials.trial_env import inside_git_worktree  # 局部导入，理由见 docstring

    if inside_git_worktree(cache_root):
        raise TrialError("Nacos 缓存目录位于代码仓库内，会污染构建上下文，拒绝执行")
    return cache_root


def load_trial_params() -> tuple[TrialParams, list[str]]:
    """按环境变量决定试验参数来源：内置默认值，或 Nacos 一次只读拉取。

    环境变量：
    - AF_TRIAL_NACOS_ADDRESS：Nacos 服务地址（host 或 host:port）。为空 →
      直接用内置默认值返回，不碰网络。
    - AF_TRIAL_NACOS_DATA_ID：默认 sandbox-trial.json。取值是生产沙箱服务的
      配置标识（python-sandbox.json 及其泳道候选链写法 *.python-sandbox.json）
      时直接拒绝。
    - AF_TRIAL_NACOS_GROUP：无默认值。配了地址但没配分组是配置错误，直接
      TrialError，避免误拉到默认分组里碰巧同名的配置；取值是生产/主测试环境
      的组（alphafrog-config、alphafrog-beta-config）或 Nacos 默认组（DEFAULT_GROUP，
      不区分大小写）
      时直接拒绝。
    - AF_TRIAL_NACOS_NAMESPACE：默认空串（公共命名空间）。
    - AF_TRIAL_NACOS_USER / AF_TRIAL_NACOS_PASSWORD：默认 nacos/nacos
      （试验专用账号，与生产账号无关）。
    - AF_TRIAL_NACOS_CACHE_DIR：SDK 本地缓存与日志的根目录；未设置时用
      AF_TRIAL_RESULTS_ROOT 下的 _cache/nacos（见 resolve_nacos_cache_dir）。

    拉取是运行开始时的一次 get_config（只读），不注册监听、不起后台线程，
    这一点与生产服务 app/nacos_config.py 的常驻监听刻意不同（见模块 docstring）。
    SDK 报错时抛出的 TrialError 消息固定为"读取试验配置失败（见部署配置）"，
    绝不把 SDK 异常原文透出——原文可能包含 Nacos 地址、账号或口令。
    """
    address = os.environ.get("AF_TRIAL_NACOS_ADDRESS", "").strip()
    if not address:
        return replace(DEFAULT_TRIAL_PARAMS), []

    data_id = os.environ.get("AF_TRIAL_NACOS_DATA_ID", "").strip() or "sandbox-trial.json"
    if is_forbidden_nacos_data_id(data_id):
        raise TrialError(
            f"AF_TRIAL_NACOS_DATA_ID={data_id} 是生产沙箱服务的配置标识，试验不得读取"
            f"（生产配置标识：{'、'.join(FORBIDDEN_NACOS_DATA_IDS)}，"
            f"含泳道候选链写法 *{''.join(FORBIDDEN_NACOS_DATA_ID_SUFFIXES)}）；"
            "请改用试验专用配置 sandbox-trial.json"
        )
    group = os.environ.get("AF_TRIAL_NACOS_GROUP", "").strip()
    if not group:
        raise TrialError(
            "已设置 AF_TRIAL_NACOS_ADDRESS 但未设置 AF_TRIAL_NACOS_GROUP，"
            "试验配置必须显式指定分组，拒绝使用默认分组"
        )
    if is_forbidden_nacos_group(group):
        raise TrialError(
            f"AF_TRIAL_NACOS_GROUP={group} 是生产/主测试环境的配置组或 Nacos 默认组，"
            f"试验不得使用（禁止的分组：{'、'.join(FORBIDDEN_NACOS_GROUPS)}）；"
            "请改用试验专用分组"
        )
    namespace = os.environ.get("AF_TRIAL_NACOS_NAMESPACE", "").strip()
    username = os.environ.get("AF_TRIAL_NACOS_USER", "").strip() or "nacos"
    password = os.environ.get("AF_TRIAL_NACOS_PASSWORD", "").strip() or "nacos"

    # 端口缺省 8848（Nacos 控制台默认端口）。待核实：试验环境 Nacos 是否改过端口、
    # 是否要求 https，待试验环境就绪后按实际接入信息调整。
    host_port = address if ":" in address else f"{address}:8848"
    server_addresses = f"http://{host_port}"

    # SDK 的日志与配置缓存必须落在仓库之外的缓存目录里（构造前先解析并校验）。
    cache_root = resolve_nacos_cache_dir()
    log_dir = cache_root / "logs"
    failover_dir = cache_root / "data"
    snapshot_dir = cache_root / "snapshot"
    for directory in (log_dir, failover_dir, snapshot_dir):
        directory.mkdir(parents=True, exist_ok=True)

    try:
        # 延迟导入：只有真的配了 Nacos 地址才加载 nacos-sdk-python。
        # 调用形状按锁定版本 nacos-sdk-python==0.1.14 核对过（2026-12-20 在本机
        # 3.10 环境装包核对）：构造函数签名 NacosClient(server_addresses=None,
        # endpoint=None, namespace=None, ak=None, sk=None, username=None,
        # password=None, logDir=None)——日志目录由 logDir 指定（SDK 默认
        # ~/logs/nacos/）；配置缓存在实例属性 failover_base / snapshot_base 上
        # （SDK 默认是相对当前目录的 nacos-data/data 与 nacos-data/snapshot，
        # 不改掉就会把缓存写进运行目录，可能正落在代码仓库里），所以构造后
        # 立即把这两个属性改成缓存目录下的绝对子目录。
        from nacos import NacosClient

        client = NacosClient(
            server_addresses=server_addresses,
            namespace=namespace,
            username=username,
            password=password,
            logDir=str(log_dir),
        )
        client.failover_base = str(failover_dir)
        client.snapshot_base = str(snapshot_dir)
        # no_snapshot=True：本次拉取不读旧快照回退、不写新快照，failover 目录
        # 为空时直接走服务端——试验每次都要拿到服务端当前内容，并避免在缓存
        # 目录里留快照文件。
        raw = client.get_config(data_id, group, no_snapshot=True)
    except TrialError:
        raise
    except Exception as exc:  # noqa: BLE001 - 必须吞掉 SDK 异常原文
        # 只记类型不记内容：SDK 异常文本可能携带地址与凭据，不得进入日志或消息；
        # from None 同理——不把原始异常对象挂在 __cause__ 上，外部打印堆栈时才不会带出。
        _suppressed_type = type(exc).__name__
        raise TrialError("读取试验配置失败（见部署配置）") from None

    if not isinstance(raw, str) or not raw.strip():
        # Nacos 上没有这份配置或内容为空时 SDK 通常返回 None，同样按失败处理。
        raise TrialError("读取试验配置失败（见部署配置）")

    try:
        payload = json.loads(raw)
    except json.JSONDecodeError as exc:
        raise TrialError("读取试验配置失败（见部署配置）") from exc
    if not isinstance(payload, dict):
        raise TrialError("读取试验配置失败（见部署配置）")

    if not (set(payload) & set(PARAM_JSON_KEYS)):
        # 一个已知键都没有：多半是拉错了配置（比如拉到了别的服务的配置）。
        # 此时静默用内置默认值会伪装成"配置成功"，五项参数的真实来源就说不清
        # 了，必须当场失败并提示去 Nacos 控制台核对。
        raise TrialError(
            "配置里没有任何试验参数键，疑似拉错配置："
            f"sandbox-trial.json 应包含 {sorted(PARAM_JSON_KEYS)}，"
            f"实际拉到的键是 {sorted(payload)}"
        )

    params, warnings = validate_params_payload(payload)
    # source_revision：原始内容（未经解析的 JSON 字符串）的 sha256 前 16 位，
    # 用来在报告里标出"这次跑的是哪一版配置"。
    revision = hashlib.sha256(raw.encode("utf-8")).hexdigest()[:16]
    return replace(params, source="nacos", source_revision=revision), warnings
