"""试验专用参数（五项）及其读取逻辑。

这五项参数放在试验专用的 Nacos 配置里（data-id 默认 ``sandbox-trial.json``），
与生产服务的 Nacos 配置完全是两套：键名不同、data-id 不同、环境变量前缀不同
（AF_TRIAL_ 开头），生产服务不会读它，试验也不读生产配置。

两个"20 秒"阈值的分工（容易混淆，特意写清楚）：
- idle_threshold_seconds（JSON 键 idleThresholdSeconds）：统计口径。它界定
  哪些空闲时段算"等待模型输出"，只用于事后统计和归因，对齐验收场景里
  "空闲超过 20 秒"这一固定定义；验收线本身不随这个配置变化。
- pause_threshold_seconds（JSON 键 pauseThresholdSeconds）：执行口径。脚本
  预期还要等多久才真的发起显式深休眠调用。文档写"默认 20 到 30 秒"，本骨架
  取左端点 20 作为默认值，这样默认行为正好对齐验收场景"空闲超过 20 秒时
  显式深休眠"；灵敏度试验可以热改成 25 或 30，因此校验为 [20, 30] 闭区间。
两个参数保持独立、默认都是 20（该问题已由试验负责人 Cindy 拍板，不再挂待核实）。

读取方式：运行开始时对 Nacos 做一次只读拉取（get_config），不注册监听、不启动
后台线程。生产服务的监听器在 app/nacos_config.py，那套逻辑会长期占用连接并在
配置变化时触发回调，是给生产进程用的；试验是一次性短进程，只需要开始时的一个
快照，所以刻意不复用生产监听器，避免试验进程对生产配置中心产生任何写或订阅痕迹。
"""

from __future__ import annotations

import hashlib
import json
import os
import re
from dataclasses import asdict, dataclass, replace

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


@dataclass(frozen=True)
class TrialParams:
    """五项试验参数的不可变快照。

    字段含义与默认值（JSON 键见 PARAM_JSON_KEYS）：
    - cold_start_sample_count：冷启动每个分组采集多少次。
    - idle_threshold_seconds：统计口径，界定哪些空闲时段算"等待模型输出"，
      只用于统计归因；验收线"空闲超过 20 秒"是固定定义，不随此值变化。
    - max_instance_ttl_seconds：单个测试实例最长存活秒数，到期自动销毁，
      防止试验实例泄漏在试验账号里持续计费。
    - pause_threshold_seconds：执行口径，预期等待超过这么多秒就真的发起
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


def load_trial_params() -> tuple[TrialParams, list[str]]:
    """按环境变量决定试验参数来源：内置默认值，或 Nacos 一次只读拉取。

    环境变量：
    - AF_TRIAL_NACOS_ADDRESS：Nacos 服务地址（host 或 host:port）。为空 →
      直接用内置默认值返回，不碰网络。
    - AF_TRIAL_NACOS_DATA_ID：默认 sandbox-trial.json。
    - AF_TRIAL_NACOS_GROUP：无默认值。配了地址但没配分组是配置错误，直接
      TrialError，避免误拉到默认分组里碰巧同名的配置。
    - AF_TRIAL_NACOS_NAMESPACE：默认空串（公共命名空间）。
    - AF_TRIAL_NACOS_USER / AF_TRIAL_NACOS_PASSWORD：默认 nacos/nacos
      （试验专用账号，与生产账号无关）。

    拉取是运行开始时的一次 get_config（只读），不注册监听、不起后台线程，
    这一点与生产服务 app/nacos_config.py 的常驻监听刻意不同（见模块 docstring）。
    SDK 报错时抛出的 TrialError 消息固定为"读取试验配置失败（见部署配置）"，
    绝不把 SDK 异常原文透出——原文可能包含 Nacos 地址、账号或口令。
    """
    address = os.environ.get("AF_TRIAL_NACOS_ADDRESS", "").strip()
    if not address:
        return replace(DEFAULT_TRIAL_PARAMS), []

    data_id = os.environ.get("AF_TRIAL_NACOS_DATA_ID", "").strip() or "sandbox-trial.json"
    group = os.environ.get("AF_TRIAL_NACOS_GROUP", "").strip()
    if not group:
        raise TrialError(
            "已设置 AF_TRIAL_NACOS_ADDRESS 但未设置 AF_TRIAL_NACOS_GROUP，"
            "试验配置必须显式指定分组，拒绝使用默认分组"
        )
    namespace = os.environ.get("AF_TRIAL_NACOS_NAMESPACE", "").strip()
    username = os.environ.get("AF_TRIAL_NACOS_USER", "").strip() or "nacos"
    password = os.environ.get("AF_TRIAL_NACOS_PASSWORD", "").strip() or "nacos"

    # 端口缺省 8848（Nacos 控制台默认端口）。待核实：试验环境 Nacos 是否改过端口、
    # 是否要求 https，待试验环境就绪后按实际接入信息调整。
    host_port = address if ":" in address else f"{address}:8848"
    server_addresses = f"http://{host_port}"

    try:
        # 延迟导入：只有真的配了 Nacos 地址才加载 nacos-sdk-python。
        # 构造参数名与 get_config(data_id, group) 的调用形状，照抄生产服务
        # app/nacos_config.py 对同一个锁定版本 nacos-sdk-python==0.1.14 的用法
        # （start_nacos_listener 里构造 NacosClient、再调 get_config），那一套已在
        # 生产运行；这里待核实的只是试验环境的地址、端口、命名空间和分组取值。
        # 另有一点要注意：生产代码在每次 get_config 前会删掉 SDK 落在当前目录的
        # 本地缓存（nacos-data/），避免读到上一个进程留下的旧内容；试验脚本是
        # 短进程，若在同一目录反复运行也可能读到旧缓存，是否复用同样的清理逻辑
        # 留到试验阶段按实际运行目录决定（待核实）。
        from nacos import NacosClient

        client = NacosClient(
            server_addresses=server_addresses,
            namespace=namespace,
            username=username,
            password=password,
        )
        raw = client.get_config(data_id, group)
    except TrialError:
        raise
    except Exception as exc:  # noqa: BLE001 - 必须吞掉 SDK 异常原文
        # 只记类型不记内容：SDK 异常文本可能携带地址与凭据，不得进入日志或消息。
        _suppressed_type = type(exc).__name__
        raise TrialError("读取试验配置失败（见部署配置）") from exc

    if not isinstance(raw, str) or not raw.strip():
        # Nacos 上没有这份配置或内容为空时 SDK 通常返回 None，同样按失败处理。
        raise TrialError("读取试验配置失败（见部署配置）")

    try:
        payload = json.loads(raw)
    except json.JSONDecodeError as exc:
        raise TrialError("读取试验配置失败（见部署配置）") from exc
    if not isinstance(payload, dict):
        raise TrialError("读取试验配置失败（见部署配置）")

    params, warnings = validate_params_payload(payload)
    # source_revision：原始内容（未经解析的 JSON 字符串）的 sha256 前 16 位，
    # 用来在报告里标出"这次跑的是哪一版配置"。
    revision = hashlib.sha256(raw.encode("utf-8")).hexdigest()[:16]
    return replace(params, source="nacos", source_revision=revision), warnings
