"""原始记录数据模型：运行头部、逐条样本、六个场景的专属字段、JSONL 读写。

试验的原则是"先存原始数据，再算汇总"。每跑一次试验：

- 产出一份运行头部（RunHeader）：这次是谁、在哪个提供方、哪个地域、用什么镜像、
  参数快照是什么，一次写入 header.json，事后不再改；
- 每采一个点就追加一行 JSON（JSONL，samples.jsonl）：公共字段描述"这次采样
  成没成功、花了多久"，场景专属字段放在 extra 里，六个场景各有各的字段集合，
  字段名在下面逐一定死，不许临时起名。

安全红线：错误信息落盘或输出前必须过 safe_error。原始异常文本可能包含数据库
连接串、密钥、内网地址，绝不落盘。
"""

from __future__ import annotations

import json
import math
from dataclasses import asdict, dataclass, field
from datetime import datetime, timezone
from pathlib import Path
from typing import Type

from trials.errors import TrialError, TrialEnvironmentError  # noqa: F401  (再导出，便于统一 import)

__all__ = [
    "TrialError",
    "TrialEnvironmentError",
    "RunHeader",
    "RawSample",
    "ColdStartExtra",
    "CostExtra",
    "FileSyncExtra",
    "FailureRecoveryExtra",
    "EgressExtra",
    "ConcurrencyExtra",
    "SCENARIO_EXTRA_CLASSES",
    "make_sample",
    "append_jsonl",
    "write_jsonl",
    "read_jsonl",
    "percentile",
    "safe_error",
    "utc_now_iso",
]


def utc_now_iso() -> str:
    """当前 UTC 时间的 ISO-8601 字符串（秒级精度，带 Z 后缀）。

    所有记录时间统一用 UTC，避免试验环境与本地时区混用导致对不上账。
    """
    return datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


@dataclass
class RunHeader:
    """一次试验运行的头部信息，写入 header.json，一次成文不再修改。

    params_snapshot 是运行开始时的试验参数快照（trials.trial_params.
    TrialParams.to_snapshot_dict() 的产物），这样即使后来有人改了 Nacos 里的
    配置，历史运行也能说清当时用的是哪套数值。

    param_warnings 是读取试验参数时产生的警告（例如配置里出现了未知键，被
    忽略后只给警告）。这些警告必须落进运行头部：配置拼写错误会影响"这次
    到底用了哪些参数"的追溯，只打印到标准错误上、进程一退出就丢了。

    runner_region / runner_host 记录这次测量是从哪台机器、哪个地域发起的
    （地域来自环境变量 AF_TRIAL_RUNNER_REGION，未声明记 unknown；主机名取
    socket.gethostname()）。冷启动与文件同步的耗时受运行机与沙箱之间的网络
    路径影响很大，没有这个信息，事后就无法解读这些耗时数字。
    """

    run_id: str
    scenario: str
    provider: str
    region: str
    image: str | None
    operator: str
    environment: str = "trial"
    started_at: str = ""  # ISO-8601 UTC；由调用方在构建时填 utc_now_iso()
    # params_snapshot：运行开始时的参数快照（ TrialParams.to_snapshot_dict() ），
    # 用默认值 None 只是为了让排在必填字段后面的字段可省略，构建时必须实传。
    params_snapshot: dict | None = None
    results_root: str = ""
    # 运行头部以下三个字段同样由调用方在构建时实传；给默认值只是为了保持
    # "必填字段在前、可省字段在后"的排列。
    param_warnings: list[str] = field(default_factory=list)
    # 命令行小样本试跑覆盖的参数记录：键与 params_snapshot 一致（camelCase），
    # 值形如 {"value": 生效值, "source": "cli_override"}。params_snapshot 记的
    # 已经是覆盖后的生效值，这里补上"哪些项是命令行覆盖的、不是配置给的"；
    # 没有覆盖时为空 dict。仅 --sample-count / --rounds 两个选项会写它。
    param_overrides: dict = field(default_factory=dict)
    runner_region: str = "unknown"
    runner_host: str = ""

    def to_dict(self) -> dict:
        """导出为可 JSON 序列化的 dict（写入 header.json 用）。"""
        return asdict(self)


@dataclass
class RawSample:
    """所有场景共用的原始样本骨架。

    每个场景的专属字段不直接加在本类上，而是放进 extra（dict），由各场景的
    Extra 数据类负责生成，字段名才不会漂移。raw_ref 指向这条样本对应的原始
    证据（例如结果目录里的某个文件路径），报告只给摘要，原始证据留在结果目录。
    """

    run_id: str
    scenario: str
    sample_index: int
    recorded_at: str  # ISO-8601 UTC
    duration_ms: int | None
    success: bool
    error_type: str | None
    error_message: str | None
    raw_ref: str | None
    extra: dict

    def to_dict(self) -> dict:
        """导出为可 JSON 序列化的 dict（追加进 samples.jsonl 用）。"""
        return asdict(self)


@dataclass
class ColdStartExtra:
    """冷启动场景专属字段。

    case 三种取值：
    - warm_template_create：用已预热模板新建沙箱；
    - pause_resume：显式暂停（深休眠）后恢复；
    - cold_create_no_cache：自定义镜像无缓存首次新建（对应 1/3 GiB 两档）。
    image_size_gib 是该档位的目标体积（1 或 3），实际镜像体积待核实；
    warm_template_create 与 pause_resume 两组不测镜像体积，记 None（报告
    按"体积未记录"归组，不会与 1/3 GiB 两档混淆）。

    pause_ms / resume_ms / file_survived 三个字段只有 pause_resume 组会填：
    暂停耗时、从发起恢复到恢复后第一条命令成功的耗时、暂停前写入的标记
    文件在恢复后是否还在。warm 组取默认值 None——不是"没测到"，是这组
    本来就不涉及暂停。
    """

    case: str
    image_ref: str
    image_size_gib: float | None
    create_ms: int | None
    ready_ms: int | None
    sandbox_id: str | None
    pause_ms: int | None = None
    resume_ms: int | None = None
    file_survived: bool | None = None

    def to_dict(self) -> dict:
        return asdict(self)


@dataclass
class CostExtra:
    """单次运行成本场景专属字段。

    金额一律用字符串存（decimal 语义），避免浮点误差。actual_bill_amount 等
    真实账单字段要等厂商账单导出后导入，骨架阶段是 None。
    pause_mode 取值 explicit_deep_pause（显式深休眠）或 no_pause（全程不暂停）。
    """

    billing_seconds: int | None
    public_unit_price: str | None
    estimated_amount: str | None
    actual_bill_amount: str | None
    paused_seconds: int | None
    paused_saving_amount: str | None
    bill_source: str | None
    pause_mode: str | None

    def to_dict(self) -> dict:
        return asdict(self)


@dataclass
class FileSyncExtra:
    """文件同步场景专属字段：一次传输一条原始记录。

    字段设计刻意与平台 02（工作区归档）将来需要的形状保持一致：一次传输要有
    起止时间或时长、传了多少字节、是只读还是只写、成败，以及走的是哪条通道
    （沙箱原生文件接口 native_api，还是云对象存储的临时签名链接 presigned_url）。
    这样将来在同一个试验环境里测真实归档传输时，可以直接用同样的字段对比。
    成功率与分位耗时由本试验的报告模块从这些原始记录自行计算，不取平台 02
    的聚合值。

    direction 取值 upload / download；size_bytes 是实际传输字节数（骨架阶段
    可为 None，真实测量时必须填）；access_mode 取值 read_only / write_only
    （下载是只读，上传是只写，对齐"只读临时签名链接拉取、只写临时签名链接
    回传"的约束）；round_index 是同一轮上传/下载的配对序号，往返一致率靠它
    把两方向记录配对后比对 sha256。
    """

    direction: str
    size_mib: int
    size_bytes: int | None
    transfer_mode: str
    access_mode: str
    started_at: str | None
    finished_at: str | None
    sha256: str | None
    round_index: int

    def to_dict(self) -> dict:
        return asdict(self)


@dataclass
class FailureRecoveryExtra:
    """失败恢复场景专属字段。

    scenario_kind 两种取值：
    - ephemeral_kill_control：对照组，无外部持久存储，直接强杀，用来证明
      不做持久化时产物确实会丢；
    - persistent_kill_recovery：试验组，配置外部持久存储或分阶段写入外部存储，
      强杀后恢复，验证验收线。
    incomplete_file_overwrote 专门记录"没写完的临时文件是否覆盖了已有产物"，
    验收要求它必须不是 True。
    """

    scenario_kind: str
    kill_at: str | None
    artifact_name: str | None
    sha256_before: str | None
    sha256_after: str | None
    recovered: bool | None
    consistent: bool | None
    incomplete_file_overwrote: bool | None

    def to_dict(self) -> dict:
        return asdict(self)


@dataclass
class EgressExtra:
    """出口策略场景专属字段。

    target 是探测目标（域名或数字 IP）；in_whitelist 标记它是否在白名单里；
    reachable 是"能不能连上"，blocked 是"是不是被拦了"。白名单目标期望
    reachable=True；名单外与绕过尝试期望 blocked=True。bypass_attempt 记录
    这条样本是正常访问还是绕过尝试：none / direct_ip（公网数字 IP 直连）/
    dns_override（自定义域名解析）。
    """

    target: str
    in_whitelist: bool
    reachable: bool
    blocked: bool
    bypass_attempt: str

    def to_dict(self) -> dict:
        return asdict(self)


@dataclass
class ConcurrencyExtra:
    """并发配额场景专属字段：一次突发创建一批沙箱记一条。

    requested 是这一批请求创建多少个；succeeded / failed 是结果计数；
    quota_error_code 记录配额类错误码（触发限流时的原始错误码，用于和厂商
    排查）；peak_created 记录这一批里实际同时存活的沙箱峰值。
    """

    requested: int
    succeeded: int
    failed: int
    quota_error_code: str | None
    peak_created: int | None

    def to_dict(self) -> dict:
        return asdict(self)


# 场景 → 专属字段类。make_sample 用它做"场景与 extra 是否匹配"的强校验。
SCENARIO_EXTRA_CLASSES: dict[str, Type] = {
    "cold_start": ColdStartExtra,
    "cost": CostExtra,
    "file_sync": FileSyncExtra,
    "failure_recovery": FailureRecoveryExtra,
    "egress": EgressExtra,
    "concurrency": ConcurrencyExtra,
}


def make_sample(
    header: RunHeader,
    index: int,
    extra,
    *,
    recorded_at: str | None = None,
    duration_ms: int | None = None,
    success: bool = True,
    error_type: str | None = None,
    error_message: str | None = None,
    raw_ref: str | None = None,
) -> RawSample:
    """把运行头部、样本序号和场景专属字段组装成一条 RawSample。

    校验点：extra 的类型必须与 header.scenario 对应的专属字段类完全一致——
    用错场景的字段类（比如给冷启动塞了成本字段）说明上游组装错了，当场报
    TrialError，不让脏数据流进 samples.jsonl。
    """
    expected_cls = SCENARIO_EXTRA_CLASSES.get(header.scenario)
    if expected_cls is None:
        raise TrialError(f"未知的试验场景：{header.scenario}")
    if type(extra) is not expected_cls:
        raise TrialError(
            f"样本 extra 类型与场景不匹配：场景 {header.scenario} 需要 "
            f"{expected_cls.__name__}，收到的是 {type(extra).__name__}"
        )
    return RawSample(
        run_id=header.run_id,
        scenario=header.scenario,
        sample_index=index,
        recorded_at=recorded_at or utc_now_iso(),
        duration_ms=duration_ms,
        success=success,
        error_type=error_type,
        error_message=error_message,
        raw_ref=raw_ref,
        extra=extra.to_dict(),
    )


def _dump_line(record_dict: dict) -> str:
    """一行 JSON：保证中文原样可读（ensure_ascii=False）、UTF-8 编码。"""
    return json.dumps(record_dict, ensure_ascii=False, sort_keys=False)


def append_jsonl(path: Path, record_dict: dict) -> None:
    """向 JSONL 文件追加一条记录（一行一个 JSON 对象）。

    样本是逐条追加的：中途失败时已写入的行仍然保留，便于事后核对跑到了哪一步。
    """
    path = Path(path)
    path.parent.mkdir(parents=True, exist_ok=True)
    with path.open("a", encoding="utf-8") as fh:
        fh.write(_dump_line(record_dict) + "\n")


def write_jsonl(path: Path, records: list[dict]) -> None:
    """整体写一个 JSONL 文件（覆盖式，主要用于测试与小规模重放）。"""
    path = Path(path)
    path.parent.mkdir(parents=True, exist_ok=True)
    with path.open("w", encoding="utf-8") as fh:
        for record in records:
            fh.write(_dump_line(record) + "\n")


def read_jsonl(path: Path) -> list[dict]:
    """读取 JSONL 文件为 dict 列表；空文件返回空列表；坏行直接报错不吞。"""
    path = Path(path)
    if not path.exists():
        return []
    records: list[dict] = []
    with path.open("r", encoding="utf-8") as fh:
        for line_no, line in enumerate(fh, start=1):
            stripped = line.strip()
            if not stripped:
                continue
            try:
                records.append(json.loads(stripped))
            except json.JSONDecodeError as exc:
                raise TrialError(
                    f"原始记录文件第 {line_no} 行不是合法 JSON，文件可能损坏：{path}"
                ) from exc
    return records


def percentile(values: list[float], p: float) -> float | None:
    """最近序位法（nearest-rank）分位数，保证 p50/p95 可复现。

    方法说明（写死在这里，报告里的分位数都出自它）：
    1. 把 values 升序排序；
    2. 计算名次 rank = ceil(p / 100 * n)，n 为样本数；
    3. 取排序后第 rank 个元素（下标 rank-1）。

    例：1..20 共 20 个数，p50 → ceil(0.5*20)=10 → 第 10 个 = 10；
    p95 → ceil(0.95*20)=19 → 第 19 个 = 19。
    空列表返回 None（没有数据就明说没有，不返回 0 冒充）。
    """
    if not values:
        return None
    ordered = sorted(values)
    n = len(ordered)
    rank = math.ceil(p / 100 * n)
    rank = min(max(rank, 1), n)
    return float(ordered[rank - 1])


def safe_error(exc: BaseException) -> tuple[str, str]:
    """把异常整理成可落盘/可输出的 (error_type, error_message)。

    规则：只有 TrialError（消息是人工整理的中文，不含敏感信息）才原样带出
    消息；其他任何异常一律只留异常类型名，消息固定为"见部署配置"——因为
    原始异常文本可能包含密钥、数据库连接串或内网地址，绝不外露。
    """
    if isinstance(exc, TrialError):
        return (type(exc).__name__, str(exc))
    return (type(exc).__name__, "见部署配置")
