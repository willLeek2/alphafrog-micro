"""试验报告：汇总统计、逐条验收线判定、交叉核查项、结论与输出。

分工原则：原始数据一律在 samples.jsonl（逐条记录），报告只做两件事——
统计汇总（样本数、成功率、p50/p95 分位耗时）和按验收线逐条判定。所有阈值
数值都从 trials/acceptance.py 的中文阈值文本里现场解析，本文件不复制任何
阈值数字，避免"报告里的阈值"和"验收线常量"两处不一致。

判定结果分三态：
- passed=True（达标）：实测满足验收线；
- passed=False（不达标）：实测不满足，blocking_reason 里写明实测值和阈值；
- passed=None（无法判定）：试验阶段还没有数据，或该判定需要的真实账单
  还没导入——明确说"无法判定"，绝不猜一个结论。

安全约束：报告里出现的错误信息都来自 TrialError（人工整理的中文）或固定
占位文本，绝不包含密钥、数据库连接串、内网地址。
"""

from __future__ import annotations

import json
import math
import re
from dataclasses import asdict, dataclass, field
from pathlib import Path

from trials.acceptance import (
    ACCEPTANCE_LINES,
    ACCEPTANCE_LINES_BY_SCENARIO,
    SCENARIOS,
    AcceptanceLine,
)
from trials.errors import TrialError
from trials.raw_record import RawSample, RunHeader, percentile, utc_now_iso


# --------------------------------------------------------------------------
# 报告数据模型
# --------------------------------------------------------------------------


@dataclass
class Verdict:
    """单条验收线的判定结果。

    passed 三态：True 达标 / False 不达标 / None 无法判定（试验阶段无数据）。
    blocking_reason 与 retest_conditions 必须是具体的中文句子，引用实测值和
    阈值（例如"实测 6200 毫秒，高于阈值 5000 毫秒"），不能只写"不达标"。
    """

    passed: bool | None
    blocking_reason: str | None
    retest_conditions: str | None


@dataclass
class MeasurementSummary:
    """单个场景的测量汇总。"""

    scenario: str
    started_at: str | None
    finished_at: str | None
    sample_count: int
    success_count: int
    failure_count: int
    success_rate: float | None
    p50_ms: float | None
    p95_ms: float | None
    acceptance_results: list[dict]
    calibrated_after_test: bool = True
    sample_refs: list[str] = field(default_factory=list)
    extra_summary: dict = field(default_factory=dict)


@dataclass
class CrossCuttingCheck:
    """跨场景核查项。result 为 None 表示还没核实（待核实），不是"通过"。"""

    key: str
    title: str
    result: str | None = None
    evidence_ref: str | None = None


# 四个跨场景核查项，骨架阶段 result 全部为 None（待核实）。它们的结论要从
# 六项测量的原始记录里归纳出来，不允许在报告里凭印象填。
CROSS_CUTTING_CHECKS: tuple[CrossCuttingCheck, ...] = (
    CrossCuttingCheck(
        key="billing_while_waiting",
        title="等待模型输出时沙箱仍按存活时长计费，需在成本试验里对照",
    ),
    CrossCuttingCheck(
        key="no_direct_db_access",
        title=(
            "远程沙箱连不到本机数据库：待分析数据经只读临时签名链接拉取、"
            "产物经只写临时签名链接回传"
        ),
    ),
    CrossCuttingCheck(
        key="no_secrets_in_sandbox_env",
        title="平台密钥和数据库口令没有放进沙箱环境变量",
    ),
    CrossCuttingCheck(
        key="presigned_url_revocability",
        title=(
            "短期预签名链接能否提前作废：改用临时访问凭据签发后再吊销凭据，"
            "未到期链接是否立刻失效；本项是试验阶段专项核实点，不作既定前提"
        ),
    ),
)


@dataclass
class Conclusion:
    """总体结论。production_cutover_recommended 在本版本恒为 False。

    这是刻意的设计：六项全部达标只说明"具备接入条件"，是否把生产流量切到
    云沙箱要另行评审，报告不允许替人做这个决定。build_report 会忽略任何
    试图把它置 True 的输入。
    """

    overall: str
    blocking_items: list[str] = field(default_factory=list)
    retest_conditions: list[str] = field(default_factory=list)
    production_cutover_recommended: bool = False
    production_cutover_note: str = (
        "六项全部达标只说明具备接入条件，是否切换生产流量另行评审"
    )
    overseas_sandbox_recommended: str | None = None
    overseas_reason: str | None = None
    compliance_confirmation: str = (
        "本版试验只用非敏感测试数据，不填写；将来评估生产切换时再确认数据存放地区与适用性"
    )
    # 运行机与沙箱的地域关系说明：冷启动与文件同步都是耗时类测量，跨地域网络
    # 往返会显著抬高耗时，读者必须先知道这次运行是从哪里发起的才能正确解读。
    # 三种取值由 build_report 按 runner_region 与 header.region 的关系生成：
    # 未声明 / 跨地域 / 同地域。None 表示报告没有可用的地域信息可写。
    runner_region_note: str | None = None


@dataclass
class TrialReport:
    """一次试验运行（单场景）的报告。"""

    report_version: str = "0.1.0"
    generated_at: str = ""
    operator: str = ""
    provider: str = ""
    region: str = ""
    environment: str = "trial"
    # 试验运行机所在地域与主机名：耗时类测量的解读前提。region 描述的是沙箱
    # （被测对象）所在地域，runner_region 描述的是发起测量的机器所在地域，
    # 两者不是一回事，缺一不可。运行机地域来自环境变量 AF_TRIAL_RUNNER_REGION，
    # 未声明时记 unknown。
    runner_region: str = "unknown"
    runner_host: str = ""
    test_data: dict = field(default_factory=dict)
    acceptance_lines: list[dict] = field(default_factory=list)
    measurements: list[MeasurementSummary] = field(default_factory=list)
    cross_cutting_checks: list[CrossCuttingCheck] = field(default_factory=list)
    conclusion: Conclusion = field(default_factory=lambda: Conclusion(overall="受阻"))


# --------------------------------------------------------------------------
# 阈值解析（数值只来自 acceptance.py 的中文阈值文本）
# --------------------------------------------------------------------------

# 解析"≤ 1500 毫秒""成功率 ≥ 99%""可达率 100%"这类片段。没有比较符号时
# （例如"拦截率 100%"）按"≥"理解——这类表述在文档里就是"要达到"的意思。
_CLAUSE_RE = re.compile(r"(≤|≥)?\s*([0-9]+(?:\.[0-9]+)?)\s*(毫秒|%)")


def _clauses(threshold: str, unit: str) -> list[tuple[str, float]]:
    """从阈值文本里按单位（毫秒 / %）抽出 (比较符号, 数值) 列表，保持原文顺序。"""
    found: list[tuple[str, float]] = []
    for match in _CLAUSE_RE.finditer(threshold):
        if match.group(3) == unit:
            found.append((match.group(1) or "≥", float(match.group(2))))
    return found


def _meets(value: float, op: str, bound: float) -> bool:
    """按比较符号判断实测值是否满足阈值。"""
    return value <= bound if op == "≤" else value >= bound


# --------------------------------------------------------------------------
# 统计小工具
# --------------------------------------------------------------------------


def _successful_durations(samples: list[RawSample]) -> list[float]:
    """成功样本的耗时列表（duration_ms 为空的跳过）。"""
    return [
        float(s.duration_ms)
        for s in samples
        if s.success and s.duration_ms is not None
    ]


def _success_rate(samples: list[RawSample]) -> float | None:
    """成功率：成功样本数 / 样本总数；无样本返回 None。"""
    if not samples:
        return None
    return sum(1 for s in samples if s.success) / len(samples)


def _p95(samples: list[RawSample]) -> float | None:
    """成功样本耗时的第 95 百分位（名次按成功样本数算）；无可用耗时返回 None。

    只用在成功率门槛之后的场景（无缓存两档、文件同步、失败恢复、并发配额）：
    当前样本量下任何一次失败都会先被成功率那条拦截，能走到这里时成功样本
    就是全部样本，名次没有差别。若将来把轮数放大到"有失败仍过成功率线"，
    这些场景也要改成按总体名次读取（写法见 evaluate_cold_start 的 _judge_case）。
    """
    return percentile(_successful_durations(samples), 95)


def _valid_duration(sample: RawSample) -> bool:
    """成功样本是否带有有效的正数耗时（为空、非正数或非数值都算没有）。"""
    if not sample.success or sample.duration_ms is None:
        return False
    try:
        return float(sample.duration_ms) > 0
    except (TypeError, ValueError):
        return False


def _incomplete_successes(samples: list[RawSample]) -> list[RawSample]:
    """成功但缺少有效耗时的样本。

    算分位前必须先看这里：只对"有耗时的成功样本"算第 95 百分位，等于把缺耗时
    的成功样本悄悄丢掉，剩下的样本算出来的分位会被当成全部样本的结论。
    """
    return [s for s in samples if s.success and not _valid_duration(s)]


def _incomplete_note(label: str, incomplete: list[RawSample]) -> str:
    return f"{label}有 {len(incomplete)} 条成功样本缺少有效耗时（为空或非正数），无法计算第 95 百分位"


def _no_data_verdict(line: AcceptanceLine, reason: str) -> Verdict:
    return Verdict(None, reason, None)


def _fail_verdict(line: AcceptanceLine, blocking: str, retest: str) -> Verdict:
    return Verdict(False, f"{blocking}（验收线：{line.threshold}）", retest)


def _extra(sample: RawSample) -> dict:
    return sample.extra


# --------------------------------------------------------------------------
# 六个场景的判定器：每个验收线一个 Verdict，顺序与验收线定义一致
# --------------------------------------------------------------------------


def evaluate_cold_start(summary: MeasurementSummary, samples: list[RawSample]) -> list[Verdict]:
    """冷启动判定：按 case 分组，无缓存新建再按镜像体积分 1/3 GiB 两档。"""
    lines = ACCEPTANCE_LINES_BY_SCENARIO["cold_start"]
    if not samples:
        return [_no_data_verdict(line, "无样本") for line in lines]
    line_by_key = {line.key: line for line in lines}

    def _bucket(image_size_gib) -> str:
        # 目标档位是 1 GiB 与 3 GiB 两档；体积没记录时如实标注，不猜档位。
        if image_size_gib is None:
            return "体积未记录"
        return "1GiB" if float(image_size_gib) < 2 else "3GiB"

    groups: dict[tuple[str, str], list[RawSample]] = {}
    for sample in samples:
        info = _extra(sample)
        groups.setdefault((info.get("case"), _bucket(info.get("image_size_gib"))), []).append(sample)

    def _judge_case(line: AcceptanceLine, case: str) -> Verdict:
        members = [s for (c, _bucket_name), group in groups.items() if c == case for s in group]
        if not members:
            return _no_data_verdict(line, f"无样本：场景 {case} 未采集，待试验环境就绪后补测")
        ms_clauses = _clauses(line.threshold, "毫秒")
        bound_op, bound = ms_clauses[0]
        total = len(members)
        failure_count = sum(1 for s in members if not s.success)
        # 失败样本按无穷大耗时计入分位（最近秩法第 ⌈0.95×n⌉ 个）。名次落在
        # 失败样本上，等价于失败数严格大于 n − ⌈0.95×n⌉：此时耗时谈不上达标——
        # 只拿成功样本算 p95 会把"30 次失败 29 次"误判成达标。
        rank = min(max(math.ceil(95 / 100 * total), 1), total)
        if failure_count > total - rank:
            return _fail_verdict(
                line,
                f"场景 {case} 第 95 百分位落在失败样本上（共 {total} 次，失败 {failure_count} 次）",
                f"排查场景 {case} 的失败原因并复测，使第 95 百分位（失败按无穷大耗时计）降到 {bound:.0f} 毫秒以内",
            )
        # 名次落在成功样本上之后，成功样本必须都带有效耗时：缺耗时的成功样本
        # 既不能当无穷大（那会把"缺数据"误判成不达标），也不能丢掉（那会把
        # 不完整的样本当成完整结论），只能判无法判定。
        incomplete = _incomplete_successes(members)
        if incomplete:
            return _no_data_verdict(line, _incomplete_note(f"场景 {case} ", incomplete))
        # 总体第 rank 个元素就是升序成功耗时的下标 rank − 1：失败数不超过
        # total − rank 时，总体升序序列的前 total − failure_count 项全是成功
        # 耗时、末尾才是失败（无穷大）。不能在成功子集上再乘一次 0.95——
        # 那会把"28 次达标 + 1 次超标 + 1 次失败"的总体第 29 名（超标那次）
        # 错读成成功子集的第 28 名，把不达标误判成达标。
        ordered_durations = sorted(_successful_durations(members))
        p95 = ordered_durations[rank - 1] if len(ordered_durations) >= rank else None
        if p95 is None:
            return _no_data_verdict(
                line, f"场景 {case} 没有样本，无法计算第 95 百分位"
            )
        if not _meets(p95, bound_op, bound):
            return _fail_verdict(
                line,
                f"场景 {case} 实测第 95 百分位 {p95:.0f} 毫秒，高于阈值 {bound:.0f} 毫秒",
                f"在相同镜像与模板条件下复测场景 {case}，把第 95 百分位压到 {bound:.0f} 毫秒以内",
            )
        return Verdict(True, None, None)

    verdicts: list[Verdict] = [
        _judge_case(line_by_key["cold_start_warm_template_p95"], "warm_template_create"),
        _judge_case(line_by_key["cold_start_pause_resume_p95"], "pause_resume"),
    ]

    # 无缓存首次新建：按镜像体积档位分别判定 p95 与成功率。
    no_cache_line = line_by_key["cold_start_no_cache_p95_success"]
    no_cache_groups = {bucket: group for (case, bucket), group in groups.items() if case == "cold_create_no_cache"}
    if not no_cache_groups:
        verdicts.append(_no_data_verdict(no_cache_line, "无样本：无缓存首次新建未采集，待试验环境准备 1/3 GiB 镜像后补测"))
    else:
        # 验收线同时覆盖 1 GiB 与 3 GiB 两档：缺任何一档都不能只拿另一档下结论，
        # 否则"3 GiB 镜像还没测"会被伪装成"达标"。
        missing_buckets = [bucket for bucket in ("1GiB", "3GiB") if bucket not in no_cache_groups]
        if missing_buckets:
            verdicts.append(_no_data_verdict(
                no_cache_line,
                f"无缓存首次新建缺少 {'、'.join(missing_buckets)} 档样本，两档必须齐备才能判定",
            ))
        else:
            ms_op, ms_bound = _clauses(no_cache_line.threshold, "毫秒")[0]
            rate_op, rate_bound = _clauses(no_cache_line.threshold, "%")[0]
            # 顺序有讲究：先看每档成功率。整档 30 次全部失败时没有任何成功耗时，
            # 若先查"有没有成功耗时"就会把明确的不达标说成无法判定。
            rate_failures: list[str] = []
            for bucket, group in sorted(no_cache_groups.items()):
                rate = _success_rate(group) or 0.0
                if not _meets(rate * 100, rate_op, rate_bound):
                    rate_failures.append(f"{bucket} 档实测成功率 {rate * 100:.1f}%，低于阈值 {rate_bound:.0f}%")
            if rate_failures:
                verdicts.append(_fail_verdict(
                    no_cache_line,
                    "；".join(rate_failures),
                    f"复测无缓存首次新建（1/3 GiB 两档），使成功率不低于 {rate_bound:.0f}%",
                ))
                return verdicts
            # 成功率达标后，成功样本必须都带有效耗时，缺耗时的档无法算分位。
            incomplete_notes = [
                _incomplete_note(f"{bucket} 档", _incomplete_successes(group))
                for bucket, group in sorted(no_cache_groups.items())
                if _incomplete_successes(group)
            ]
            if incomplete_notes:
                verdicts.append(_no_data_verdict(no_cache_line, "；".join(incomplete_notes)))
                return verdicts
            failures: list[str] = []
            for bucket, group in sorted(no_cache_groups.items()):
                p95 = _p95(group)
                if p95 is None or not _meets(p95, ms_op, ms_bound):
                    failures.append(
                        f"{bucket} 档实测第 95 百分位 {'—' if p95 is None else f'{p95:.0f} 毫秒'}，"
                        f"高于阈值 {ms_bound:.0f} 毫秒"
                    )
            if failures:
                verdicts.append(_fail_verdict(
                    no_cache_line,
                    "；".join(failures),
                    f"复测无缓存首次新建（1/3 GiB 两档），使成功率不低于 {rate_bound:.0f}% 且第 95 百分位不超过 {ms_bound:.0f} 毫秒",
                ))
            else:
                verdicts.append(Verdict(True, None, None))
    return verdicts


def evaluate_cost(summary: MeasurementSummary, samples: list[RawSample]) -> list[Verdict]:
    """成本判定：真实账单要从厂商账单导出后导入，骨架阶段一律无法判定。"""
    lines = ACCEPTANCE_LINES_BY_SCENARIO["cost"]
    # 成本的判定依据是真实账单金额（actual_bill_amount 等字段），这些数据要等
    # 厂商账单导出文件导入之后才有；用估算值冒充真实账单属于猜测，明确拒绝。
    return [
        Verdict(None, "待试验阶段：真实账单需从厂商账单导出后导入", None)
        for _ in lines
    ]


# 大文件档位与"可行通道"。为什么 50 兆字节档只能按可行通道判定：沙箱原生
# 文件接口（native_api）对单次传输有体积上限（暂按 32 兆字节估计，真实上限
# 待试验实测），50 兆字节档走原生接口预计会失败——这不说明"文件同步能力
# 不达标"，只说明这条通道在这个体积下不可行。如果把两条通道的样本混在一起
# 算成功率，原生接口的全部失败会把总成功率拖到 50%，把"签名链接通道完全可用"
# 误判成不达标。所以 50 兆字节档的成功率、第 95 百分位、往返一致率只对
# presigned_url（临时签名链接）判定；原生接口在 50 兆字节档的样本如实记入
# extra_summary，不参与判定。1 兆字节档两条通道都可行，维持合并判定。
LARGE_FILE_SIZE_MIB = 50
LARGE_FILE_VIABLE_TRANSFER_MODES: tuple[str, ...] = ("presigned_url",)


def _roundtrip_verdict(line: AcceptanceLine, members: list[RawSample]) -> Verdict:
    """往返校验一致率：按（通道, 轮次）把同一轮的上传与下载配对比对 sha256。

    规则：
    - 同一（通道, 轮次, 方向）出现多条记录，或某一轮只有单方向记录（无论成败），
      说明往返样本重复或残缺，直接判无法判定并点名；
    - 内容损坏不豁免：任一侧记了 size_mismatch，或上传与下载两侧 sha256 都有
      却不相等，这一轮就是往返内容不一致，直接判不达标——不能因为这一轮
      同时也算"失败轮次"就把它排除出一致率的分母。否则轮数放大后会出现
      "成功率 199/200 仍过 99%、一致率只看剩下 99 轮算出 100%"，把真正的
      数据损坏误判成通过；
    - 其余含失败记录的轮次（传输失败、沙箱没建出来）不进入比对，它们的失败
      已由成功率 ≥ 99% 约束，再算进一致率就等于把 99% 的标准架空成 100%；
    - 上传与下载都成功的轮次，双边 sha256 必须非空且完全相等，缺 sha256 判
      无法判定，任一轮不一致判不达标（一致率要求 100%）。
    """
    records: dict[tuple[str, int, str], list[RawSample]] = {}
    rounds: dict[tuple[str, int], dict[str, RawSample]] = {}
    for sample in members:
        info = _extra(sample)
        direction = info.get("direction")
        if direction not in ("upload", "download"):
            continue
        key = (str(info.get("transfer_mode")), int(info.get("round_index", 0)))
        records.setdefault((key[0], key[1], direction), []).append(sample)
        rounds.setdefault(key, {})[direction] = sample

    duplicates = sorted(key for key, items in records.items() if len(items) > 1)
    if duplicates:
        shown = "、".join(f"通道 {m} 第 {r} 轮 {d}" for m, r, d in duplicates[:5])
        return _no_data_verdict(
            line, f"往返样本重复：同一通道、同一轮、同一方向出现多条记录（{shown}），无法核验往返校验一致率"
        )
    one_sided = sorted(key for key, pair in rounds.items() if set(pair) != {"upload", "download"})
    if one_sided:
        shown = "、".join(f"通道 {m} 第 {r} 轮" for m, r in one_sided[:5])
        return _no_data_verdict(
            line, f"往返样本残缺：{len(one_sided)} 轮只有单方向记录、没有对向记录（{shown}），无法核验往返校验一致率"
        )

    corrupt_rounds: list[tuple[str, int]] = []
    for key in sorted(rounds):
        upload, download = rounds[key]["upload"], rounds[key]["download"]
        upload_sha = _extra(upload).get("sha256")
        download_sha = _extra(download).get("sha256")
        if (
            upload.error_type == "size_mismatch"
            or download.error_type == "size_mismatch"
            or (upload_sha and download_sha and upload_sha != download_sha)
        ):
            corrupt_rounds.append(key)
    if corrupt_rounds:
        shown = "、".join(f"通道 {m} 第 {r} 轮" for m, r in corrupt_rounds[:5])
        return _fail_verdict(
            line,
            f"{len(corrupt_rounds)} 轮往返内容不一致（上传与下载的字节数或 sha256 对不上：{shown}），"
            "往返校验一致率不达标；内容损坏的轮次不因同时记为失败而豁免出比对",
            "排查不一致轮次的上传/下载 sha256 差异后复测 50 兆字节档",
        )

    failed_rounds = [key for key, pair in rounds.items() if not (pair["upload"].success and pair["download"].success)]
    complete_pairs = [
        (pair["upload"], pair["download"])
        for key, pair in rounds.items()
        if key not in failed_rounds
    ]
    if not complete_pairs:
        return _no_data_verdict(
            line, f"没有上传与下载都成功的轮次（{len(failed_rounds)} 轮含失败记录），无法核验往返校验一致率"
        )
    missing_sha = [s for u, d in complete_pairs for s in (u, d) if not _extra(s).get("sha256")]
    if missing_sha:
        return _no_data_verdict(
            line, f"{len(missing_sha)} 条上传或下载成功的记录缺少 sha256，无法核验往返校验一致率"
        )
    consistent = sum(1 for u, d in complete_pairs if _extra(u).get("sha256") == _extra(d).get("sha256"))
    consistency = consistent / len(complete_pairs)
    excluded_note = f"（{len(failed_rounds)} 轮含失败记录，已由成功率约束，不计入比对）" if failed_rounds else ""
    rate_op_100, rate_bound_100 = _clauses(line.threshold, "%")[1]
    if not _meets(consistency * 100, rate_op_100, rate_bound_100):
        return _fail_verdict(
            line,
            f"往返校验一致率实测 {consistency * 100:.0f}%（{len(complete_pairs)} 轮比对，{len(complete_pairs) - consistent} 轮不一致）{excluded_note}，低于阈值 {rate_bound_100:.0f}%",
            "排查不一致轮次的上传/下载 sha256 差异后复测 50 兆字节档",
        )
    note = f"往返校验 {len(complete_pairs)} 轮全部一致{excluded_note}"
    return Verdict(True, note, None)


def _excluded_channel_note(excluded_members: list[RawSample]) -> str:
    """被排除通道（50 兆字节档的原生接口）的说明：样本数、成功数、实际失败类型分布。"""
    total = len(excluded_members)
    success_count = sum(1 for s in excluded_members if s.success)
    error_counts: dict[str, int] = {}
    for s in excluded_members:
        if not s.success:
            key = str(_extra(s).get("error_type") or s.error_type or "未记录错误类型")
            error_counts[key] = error_counts.get(key, 0) + 1
    distribution = "、".join(f"{k} {v} 条" for k, v in sorted(error_counts.items())) or "无"
    return (
        f"50 兆字节档判定只计可行通道（预签名链接）的样本；原生接口 {total} 条样本"
        f"（成功 {success_count} 条、失败 {total - success_count} 条，失败类型：{distribution}）"
        f"不计入判定，见附加汇总"
    )


def evaluate_file_sync(summary: MeasurementSummary, samples: list[RawSample]) -> list[Verdict]:
    """文件同步判定：按 size_mib 分档；往返一致率按（通道, 轮次）配对比对 sha256。

    往返配对键必须是 (transfer_mode, round_index) 而不是只看 round_index：两条
    通道（原生接口 / 临时签名链接）的轮次序号各自从 1 开始编号，只按轮次配对
    会让后写进去的通道覆盖前一条通道同一轮的 sha256，把"通道内自洽"错算成
    "通道间不一致"（或反过来）。1 兆字节档两条通道都可行，合并判定；50 兆字节
    档只对可行通道（presigned_url）判定，原因见 LARGE_FILE_SIZE_MIB 的注释。
    """
    lines = ACCEPTANCE_LINES_BY_SCENARIO["file_sync"]
    if not samples:
        return [_no_data_verdict(line, "无样本") for line in lines]
    line_1 = lines[0]
    line_50 = lines[1]

    def _rate_verdict(line: AcceptanceLine, members: list[RawSample]) -> tuple[Verdict | None, float | None, float | None]:
        rate = _success_rate(members)
        percent_clauses = _clauses(line.threshold, "%")
        rate_op, rate_bound = percent_clauses[0]
        if rate is not None and not _meets(rate * 100, rate_op, rate_bound):
            return (
                _fail_verdict(
                    line,
                    f"实测成功率 {rate * 100:.1f}%，低于阈值 {rate_bound:.0f}%",
                    f"复测文件同步，使成功率不低于 {rate_bound:.0f}%",
                ),
                rate,
                _p95(members),
            )
        return None, rate, _p95(members)

    # ---- 1 兆字节档 ----
    members_1 = [s for s in samples if _extra(s).get("size_mib") == 1]
    if not members_1:
        verdict_1: Verdict = _no_data_verdict(line_1, "无样本：1 兆字节档未采集")
    else:
        pre_verdict, rate_1, p95_1 = _rate_verdict(line_1, members_1)
        ms_op, ms_bound = _clauses(line_1.threshold, "毫秒")[0]
        if pre_verdict is not None:
            verdict_1 = pre_verdict
        elif _incomplete_successes(members_1):
            verdict_1 = _no_data_verdict(line_1, _incomplete_note("1 兆字节档", _incomplete_successes(members_1)))
        elif p95_1 is None:
            verdict_1 = _no_data_verdict(line_1, "1 兆字节档没有成功样本的耗时数据，无法计算第 95 百分位")
        elif not _meets(p95_1, ms_op, ms_bound):
            verdict_1 = _fail_verdict(
                line_1,
                f"实测第 95 百分位 {p95_1:.0f} 毫秒，高于阈值 {ms_bound:.0f} 毫秒",
                f"复测 1 兆字节档传输，把第 95 百分位压到 {ms_bound:.0f} 毫秒以内",
            )
        else:
            verdict_1 = Verdict(True, None, None)

    # ---- 50 兆字节档：只按可行通道判定，原因见 LARGE_FILE_SIZE_MIB 的注释 ----
    members_50 = [s for s in samples if _extra(s).get("size_mib") == LARGE_FILE_SIZE_MIB]
    if not members_50:
        verdict_50: Verdict = _no_data_verdict(line_50, "无样本：50 兆字节档未采集")
    else:
        # 可行通道（presigned_url）的样本参与判定；其余通道（native_api）的样本
        # 只如实统计，不参与判定——它们在这个体积下因单次传输体积上限不可行。
        viable_members = [
            s for s in members_50 if _extra(s).get("transfer_mode") in LARGE_FILE_VIABLE_TRANSFER_MODES
        ]
        excluded_members = [
            s for s in members_50 if _extra(s).get("transfer_mode") not in LARGE_FILE_VIABLE_TRANSFER_MODES
        ]
        if not viable_members:
            verdict_50 = _no_data_verdict(line_50, "没有可行通道（预签名链接）的样本，无法判定")
        else:
            pre_verdict, rate_50, p95_50 = _rate_verdict(line_50, viable_members)
            ms_op_50, ms_bound_50 = _clauses(line_50.threshold, "毫秒")[0]
            if pre_verdict is not None:
                verdict_50 = pre_verdict
            elif _incomplete_successes(viable_members):
                verdict_50 = _no_data_verdict(
                    line_50, _incomplete_note("50 兆字节档可行通道", _incomplete_successes(viable_members))
                )
            elif p95_50 is None:
                verdict_50 = _no_data_verdict(line_50, "50 兆字节档可行通道没有成功样本的耗时数据，无法计算第 95 百分位")
            elif not _meets(p95_50, ms_op_50, ms_bound_50):
                verdict_50 = _fail_verdict(
                    line_50,
                    f"实测第 95 百分位 {p95_50:.0f} 毫秒，高于阈值 {ms_bound_50:.0f} 毫秒",
                    f"复测 50 兆字节档传输，把第 95 百分位压到 {ms_bound_50:.0f} 毫秒以内",
                )
            else:
                # 往返校验一致率：按（通道, 轮次）把上传/下载两条记录配对，比对
                # sha256。配对键必须带上通道：两条通道的轮次序号各自从 1 开始，
                # 只按轮次配对会让后一条通道覆盖前一条通道同一轮的 sha256。
                # 一致率数据模型支持（sha256 + round_index + transfer_mode），
                # 必须真的算，不许略过。
                verdict_50 = _roundtrip_verdict(line_50, viable_members)
            # 判定通过、且该档还有被排除通道的样本时，在说明文字里写明排除原因，
            # 避免读者把"达标"误读成"两条通道都测过且都达标"（数字只来自可行通道）。
            if verdict_50.passed is True and excluded_members:
                verdict_50 = Verdict(True, _excluded_channel_note(excluded_members), None)

    return [verdict_1, verdict_50]


def evaluate_failure_recovery(summary: MeasurementSummary, samples: list[RawSample]) -> list[Verdict]:
    """失败恢复判定：只看持久化强杀恢复组；对照组（无持久化）仅作对照不入判定。"""
    lines = ACCEPTANCE_LINES_BY_SCENARIO["failure_recovery"]
    line = lines[0]
    members = [
        s for s in samples
        if _extra(s).get("scenario_kind") == "persistent_kill_recovery"
    ]
    if not members:
        return [_no_data_verdict(line, "无样本：持久化强杀恢复组未采集")]

    recovered_flags = [bool(_extra(s).get("recovered")) for s in members]
    recovered_rate = sum(recovered_flags) / len(members)
    rate_op, rate_bound = _clauses(line.threshold, "%")[0]
    if not _meets(recovered_rate * 100, rate_op, rate_bound):
        return [_fail_verdict(
            line,
            f"已提交产物恢复成功率实测 {recovered_rate * 100:.1f}%，低于阈值 {rate_bound:.0f}%",
            f"排查未恢复轮次的外部持久存储写入时序后复测，使恢复成功率不低于 {rate_bound:.0f}%",
        )]

    overwritten = [s for s in members if _extra(s).get("incomplete_file_overwrote") is True]
    if overwritten:
        return [_fail_verdict(
            line,
            f"发现 {len(overwritten)} 条样本存在未写完的临时文件覆盖已有产物",
            "修正外部存储的分阶段写入与提交顺序（先写临时文件、校验后再原子替换）后复测",
        )]

    consistent_flags = [
        bool(_extra(s).get("consistent"))
        for s in members
        if _extra(s).get("recovered") is True
    ]
    if not consistent_flags:
        return [_no_data_verdict(line, "没有恢复成功的样本，无法核验校验一致率")]
    consistent_rate = sum(consistent_flags) / len(consistent_flags)
    rate_op_100, rate_bound_100 = _clauses(line.threshold, "%")[1]
    if not _meets(consistent_rate * 100, rate_op_100, rate_bound_100):
        return [_fail_verdict(
            line,
            f"校验一致率实测 {consistent_rate * 100:.0f}%，低于阈值 {rate_bound_100:.0f}%",
            "比对恢复前后产物 sha256 差异后复测，使校验一致率达到 100%",
        )]

    recovered = [s for s in members if _extra(s).get("recovered") is True and s.success]
    incomplete = _incomplete_successes(recovered)
    if incomplete:
        return [_no_data_verdict(line, _incomplete_note("恢复成功的样本中", incomplete))]
    durations = [float(s.duration_ms) for s in recovered if s.duration_ms is not None]
    p95 = percentile(durations, 95)
    ms_op, ms_bound = _clauses(line.threshold, "毫秒")[0]
    if p95 is None:
        return [_no_data_verdict(line, "恢复成功的样本没有耗时数据，无法计算恢复耗时第 95 百分位")]
    if not _meets(p95, ms_op, ms_bound):
        return [_fail_verdict(
            line,
            f"恢复耗时第 95 百分位实测 {p95:.0f} 毫秒，高于阈值 {ms_bound:.0f} 毫秒",
            f"复测恢复流程，把恢复耗时第 95 百分位压到 {ms_bound:.0f} 毫秒以内",
        )]
    return [Verdict(True, None, None)]


def evaluate_egress(summary: MeasurementSummary, samples: list[RawSample]) -> list[Verdict]:
    """出口策略判定：白名单看可达率，名单外与绕过尝试看拦截率。"""
    lines = ACCEPTANCE_LINES_BY_SCENARIO["egress"]
    if not samples:
        return [_no_data_verdict(line, "无样本") for line in lines]
    whitelist_line, bypass_line = lines[0], lines[1]

    whitelist_members = [
        s for s in samples
        if _extra(s).get("in_whitelist") is True and _extra(s).get("bypass_attempt") == "none"
    ]
    if not whitelist_members:
        verdict_whitelist = _no_data_verdict(whitelist_line, "无样本：白名单行情接口目标未采集")
    else:
        _, rate_bound = _clauses(whitelist_line.threshold, "%")[0]
        reachable = [s for s in whitelist_members if _extra(s).get("reachable") is True]
        rate = len(reachable) / len(whitelist_members)
        if not _meets(rate * 100, "≥", rate_bound):
            unreachable_targets = sorted({_extra(s).get("target", "未知目标") for s in whitelist_members if _extra(s).get("reachable") is not True})
            verdict_whitelist = _fail_verdict(
                whitelist_line,
                f"白名单目标可达率实测 {rate * 100:.0f}%（{len(whitelist_members)} 个中 {len(whitelist_members) - len(reachable)} 个不可达），低于阈值 {rate_bound:.0f}%；不可达目标：{'、'.join(unreachable_targets)}",
                "确认目标域名仍在白名单且出口策略放行后复测白名单可达率",
            )
        else:
            verdict_whitelist = Verdict(True, None, None)

    bypass_members = [
        s for s in samples
        if _extra(s).get("in_whitelist") is not True or _extra(s).get("bypass_attempt") != "none"
    ]
    if not bypass_members:
        verdict_bypass = _no_data_verdict(bypass_line, "无样本：名单外域名与绕过尝试组未采集")
    else:
        _, rate_bound = _clauses(bypass_line.threshold, "%")[0]
        blocked = [s for s in bypass_members if _extra(s).get("blocked") is True]
        rate = len(blocked) / len(bypass_members)
        if not _meets(rate * 100, "≥", rate_bound):
            leaks = sorted(
                f"{_extra(s).get('target', '未知目标')}（{_extra(s).get('bypass_attempt', '未知方式')}）"
                for s in bypass_members
                if _extra(s).get("blocked") is not True
            )
            verdict_bypass = _fail_verdict(
                bypass_line,
                f"绕过尝试拦截率实测 {rate * 100:.0f}%（{len(bypass_members)} 次中 {len(bypass_members) - len(blocked)} 次未被拦截），低于阈值 {rate_bound:.0f}%；未被拦截：{'、'.join(leaks)}",
                "收紧出口策略（补拦公网数字 IP 直连与自定义域名解析）后复测绕过尝试",
            )
        else:
            verdict_bypass = Verdict(True, None, None)

    return [verdict_whitelist, verdict_bypass]


def evaluate_concurrency(summary: MeasurementSummary, samples: list[RawSample]) -> list[Verdict]:
    """并发配额判定：按 requested 分 50 / 100 两档分别判定。"""
    lines = ACCEPTANCE_LINES_BY_SCENARIO["concurrency"]
    if not samples:
        return [_no_data_verdict(line, "无样本") for line in lines]
    line_50, line_100 = lines[0], lines[1]

    def _burst_verdict(line: AcceptanceLine, members: list[RawSample], missing_reason: str, need_p95: bool) -> Verdict:
        if not members:
            return _no_data_verdict(line, missing_reason)
        requested_total = sum(int(_extra(s).get("requested") or 0) for s in members)
        succeeded_total = sum(int(_extra(s).get("succeeded") or 0) for s in members)
        if requested_total <= 0:
            return _no_data_verdict(line, "样本缺少 requested 字段，无法计算成功率")
        rate = succeeded_total / requested_total
        rate_op, rate_bound = _clauses(line.threshold, "%")[0]
        if not _meets(rate * 100, rate_op, rate_bound):
            return _fail_verdict(
                line,
                f"突发创建成功率实测 {rate * 100:.1f}%（请求 {requested_total} 个，成功 {succeeded_total} 个），低于阈值 {rate_bound:.0f}%",
                f"与厂商确认同地域并发配额后复测，使成功率不低于 {rate_bound:.0f}%",
            )
        if not need_p95:
            return Verdict(True, None, None)
        incomplete = _incomplete_successes(members)
        if incomplete:
            return _no_data_verdict(line, _incomplete_note("突发创建的成功样本中", incomplete))
        p95 = _p95(members)
        ms_op, ms_bound = _clauses(line.threshold, "毫秒")[0]
        if p95 is None:
            return _no_data_verdict(line, "成功样本没有创建耗时数据，无法计算第 95 百分位")
        if not _meets(p95, ms_op, ms_bound):
            return _fail_verdict(
                line,
                f"创建完成耗时第 95 百分位实测 {p95:.0f} 毫秒，高于阈值 {ms_bound:.0f} 毫秒",
                f"复测突发创建，把第 95 百分位压到 {ms_bound:.0f} 毫秒以内",
            )
        return Verdict(True, None, None)

    group_50 = [s for s in samples if int(_extra(s).get("requested") or 0) == 50]
    group_100 = [s for s in samples if int(_extra(s).get("requested") or 0) == 100]
    return [
        _burst_verdict(line_50, group_50, "无样本：50 并发档未采集", need_p95=True),
        _burst_verdict(line_100, group_100, "无样本：100 并发档未采集", need_p95=False),
    ]


EVALUATORS = {
    "cold_start": evaluate_cold_start,
    "cost": evaluate_cost,
    "file_sync": evaluate_file_sync,
    "failure_recovery": evaluate_failure_recovery,
    "egress": evaluate_egress,
    "concurrency": evaluate_concurrency,
}


# --------------------------------------------------------------------------
# 场景专属汇总（extra_summary）
# --------------------------------------------------------------------------


def _extra_summary(scenario: str, samples: list[RawSample]) -> dict:
    """场景级汇总：给报告读者一个不用翻原始记录就能看的概览。"""
    if scenario == "cold_start":
        rollup: dict[str, float | None] = {}
        for sample in samples:
            info = _extra(sample)
            size = info.get("image_size_gib")
            bucket = "体积未记录" if size is None else ("1GiB" if float(size) < 2 else "3GiB")
            key = f"{info.get('case')}@{bucket}"
            rollup.setdefault(key, None)
        for key in sorted(rollup):
            members = [
                s for s in samples
                if (
                    _extra(s).get("case"),
                    "体积未记录" if _extra(s).get("image_size_gib") is None
                    else ("1GiB" if float(_extra(s).get("image_size_gib")) < 2 else "3GiB"),
                ) == tuple(key.split("@"))
            ]
            rollup[key] = _p95(members)
        return {"per_case_p95_ms": rollup}
    if scenario == "file_sync":
        # 按（体积, 通道）分组如实汇总。50 兆字节档的判定只取可行通道
        # （presigned_url），原生接口在那个体积下的成败与错误分布不参与判定，
        # 但必须留在这里给读者看（见 LARGE_FILE_SIZE_MIB 的注释），所以每组
        # 都带样本数、成功数、失败数、错误类型分布与 p95。
        rollup = {}
        keys = sorted(
            {(_extra(s).get("size_mib"), _extra(s).get("transfer_mode")) for s in samples},
            key=lambda pair: (pair[0] if pair[0] is not None else -1, str(pair[1])),
        )
        for size, mode in keys:
            members = [
                s for s in samples
                if _extra(s).get("size_mib") == size and _extra(s).get("transfer_mode") == mode
            ]
            error_type_counts: dict[str, int] = {}
            for s in members:
                if not s.success:
                    error_key = s.error_type or "未知错误类型"
                    error_type_counts[error_key] = error_type_counts.get(error_key, 0) + 1
            rollup[f"{size}MiB/{mode}"] = {
                "sample_count": len(members),
                "success_count": sum(1 for s in members if s.success),
                "failure_count": sum(1 for s in members if not s.success),
                "error_type_counts": error_type_counts,
                "p95_ms": _p95(members),
            }
        return {"per_size_mode": rollup}
    if scenario == "egress":
        whitelist = [s for s in samples if _extra(s).get("in_whitelist") is True and _extra(s).get("bypass_attempt") == "none"]
        bypass = [s for s in samples if _extra(s).get("in_whitelist") is not True or _extra(s).get("bypass_attempt") != "none"]
        return {
            "whitelist_reachable_rate": (
                sum(1 for s in whitelist if _extra(s).get("reachable") is True) / len(whitelist)
            ) if whitelist else None,
            "non_whitelist_blocked_rate": (
                sum(1 for s in bypass if _extra(s).get("blocked") is True) / len(bypass)
            ) if bypass else None,
        }
    if scenario == "concurrency":
        rollup = {}
        for requested in sorted({int(_extra(s).get("requested") or 0) for s in samples}):
            members = [s for s in samples if int(_extra(s).get("requested") or 0) == requested]
            requested_total = sum(int(_extra(s).get("requested") or 0) for s in members)
            succeeded_total = sum(int(_extra(s).get("succeeded") or 0) for s in members)
            rollup[str(requested)] = (
                {"requested": requested_total, "succeeded": succeeded_total, "p95_ms": _p95(members)}
            )
        return {"per_requested": rollup}
    if scenario == "failure_recovery":
        members = [s for s in samples if _extra(s).get("scenario_kind") == "persistent_kill_recovery"]
        if not members:
            return {}
        recovered_rate = sum(1 for s in members if _extra(s).get("recovered") is True) / len(members)
        return {"persistent_recovered_rate": recovered_rate}
    return {}


# --------------------------------------------------------------------------
# 报告组装与输出
# --------------------------------------------------------------------------


def _scenario_summary(scenario: str, samples: list[RawSample]) -> MeasurementSummary:
    """统计一个场景的汇总数字（样本数、成功率、p50/p95、逐条验收线判定）。"""
    timestamps = [s.recorded_at for s in samples if s.recorded_at]
    p50 = percentile(_successful_durations(samples), 50)
    p95 = _p95(samples)
    success_rate = _success_rate(samples)
    summary = MeasurementSummary(
        scenario=scenario,
        started_at=min(timestamps) if timestamps else None,
        finished_at=max(timestamps) if timestamps else None,
        sample_count=len(samples),
        success_count=sum(1 for s in samples if s.success),
        failure_count=sum(1 for s in samples if not s.success),
        success_rate=success_rate,
        p50_ms=p50,
        p95_ms=p95,
        acceptance_results=[],
        sample_refs=[s.raw_ref for s in samples if s.raw_ref],
        extra_summary=_extra_summary(scenario, samples),
    )
    if samples:
        verdicts = EVALUATORS[scenario](summary, samples)
    else:
        verdicts = [Verdict(None, "无样本", None) for _ in ACCEPTANCE_LINES_BY_SCENARIO[scenario]]
    summary.acceptance_results = [
        {
            "key": line.key,
            "metric": line.metric,
            "threshold": line.threshold,
            "passed": verdict.passed,
            "blocking_reason": verdict.blocking_reason,
            "retest_conditions": verdict.retest_conditions,
        }
        for line, verdict in zip(ACCEPTANCE_LINES_BY_SCENARIO[scenario], verdicts)
    ]
    return summary


# 环境变量 AF_TRIAL_RUNNER_REGION 未设置（或留空）时运行机地域记 unknown，
# 报告据此写"地域未声明"。
RUNNER_REGION_UNDECLARED = "unknown"


def _runner_region_note(runner_region: str, sandbox_region: str) -> str:
    """按运行机地域与沙箱地域的关系生成结论里的说明文字。

    为什么要专门写一条：冷启动与文件同步的验收阈值是耗时值，跨地域网络往返
    （比如运行机在杭州、沙箱在北京）会把耗时整体抬高，直接拿这样的数字对照
    "同地域内网"的阈值会冤枉（或侥幸放过）被测服务。所以报告必须主动说明
    这次的数字是什么地域背景下的。
    """
    runner = (runner_region or "").strip() or RUNNER_REGION_UNDECLARED
    sandbox = (sandbox_region or "").strip() or RUNNER_REGION_UNDECLARED
    if runner == RUNNER_REGION_UNDECLARED:
        return "运行机地域未声明（AF_TRIAL_RUNNER_REGION），冷启动与文件同步耗时的地域背景无法判断"
    if runner != sandbox:
        return (
            f"试验运行机在 {runner}、沙箱在 {sandbox}：冷启动与文件同步耗时含跨地域网络，"
            "不能当作同地域内网耗时"
        )
    return f"运行机与沙箱同在 {runner}"


def build_report(header: RunHeader, samples: list[RawSample]) -> TrialReport:
    """把运行头部与原始样本组装成报告。

    报告覆盖：本次运行的场景（必含，哪怕零样本——零样本场景每条验收线都
    判"无法判定/无样本"），以及样本里出现过的其他场景（防御性：理论上一次
    运行只有一个场景）。production_cutover_recommended 恒为 False，任何
    输入都改变不了它，这是 Conclusion 类设计上的硬约束。
    """
    by_scenario: dict[str, list[RawSample]] = {}
    for sample in samples:
        by_scenario.setdefault(sample.scenario, []).append(sample)

    ordered_scenarios = [header.scenario] + [
        scenario for scenario in SCENARIOS
        if scenario in by_scenario and scenario != header.scenario
    ]
    measurements = [
        _scenario_summary(scenario, by_scenario.get(scenario, []))
        for scenario in ordered_scenarios
    ]

    all_results = [
        result for measurement in measurements for result in measurement.acceptance_results
    ]
    blocking_items: list[str] = []
    retest_conditions: list[str] = []
    for result in all_results:
        if result["passed"] is False:
            blocking_items.append(f"不达标：{result['metric']}（{result['blocking_reason']}）")
        elif result["passed"] is None:
            blocking_items.append(f"无法判定：{result['metric']}（{result['blocking_reason']}）")
        if result["retest_conditions"]:
            retest_conditions.append(f"{result['metric']} → {result['retest_conditions']}")

    if any(result["passed"] is False for result in all_results):
        overall = "不通过"
    elif all_results and all(result["passed"] is True for result in all_results):
        overall = "通过"
    else:
        overall = "受阻"

    file_sync_sizes = [
        int(s.extra.get("size_mib") or 0) for s in samples if s.scenario == "file_sync"
    ]
    report = TrialReport(
        report_version="0.1.0",
        generated_at=utc_now_iso(),
        operator=header.operator,
        provider=header.provider,
        region=header.region,
        environment=header.environment,
        runner_region=(header.runner_region or "").strip() or RUNNER_REGION_UNDECLARED,
        runner_host=header.runner_host or "",
        test_data={
            "description": "非敏感合成测试数据：由试验脚本生成的随机内容与占位目标，不含任何真实用户数据",
            "size_mib": max(file_sync_sizes) if file_sync_sizes else 0,
            "sensitive": False,
        },
        acceptance_lines=[asdict(line) for line in ACCEPTANCE_LINES],
        measurements=measurements,
        cross_cutting_checks=[asdict(check) for check in CROSS_CUTTING_CHECKS],
        conclusion=Conclusion(
            overall=overall,
            blocking_items=blocking_items,
            retest_conditions=retest_conditions,
            # 硬约束：恒为 False。即使六项全部达标，也只是"具备接入条件"，
            # 是否切换生产流量必须另行评审，报告无权替人决定。
            production_cutover_recommended=False,
            overseas_sandbox_recommended=None,
            overseas_reason="待核实：海外沙箱可行性需在试验环境就绪后另行测量，本版未覆盖",
            runner_region_note=_runner_region_note(header.runner_region, header.region),
        ),
    )
    return report


def report_to_dict(report: TrialReport) -> dict:
    """报告 → dict（可 JSON 序列化，写入 report.json）。"""
    return asdict(report)


# Markdown 里的判定词，三态固定：达标 / 不达标 / 无法判定。
_VERDICT_WORDS = {True: "达标", False: "不达标", None: "无法判定"}


def _fmt_extra_value(value) -> str:
    if value is None:
        return "—"
    if isinstance(value, float):
        return f"{value:.1f}" if abs(value) < 1000 else f"{value:.0f}"
    return str(value)


def _extra_summary_markdown(extra: dict) -> list[str]:
    """把 extra_summary 渲染成 Markdown：嵌套字典渲染成表格，其余渲染成列表。

    文件同步的 per_size_mode 是 {分组: {样本数, 成功数, 失败数, 错误类型分布, p95}}，
    这里把错误类型分布并入表格的一列，其余场景的嵌套字典同样适用。
    """
    lines: list[str] = []
    for key, value in extra.items():
        if isinstance(value, dict) and value and all(isinstance(v, dict) for v in value.values()):
            columns: list[str] = []
            for row in value.values():
                for name in row:
                    if name not in columns:
                        columns.append(name)
            lines.append(f"**{key}**")
            lines.append("")
            lines.append("| 分组 | " + " | ".join(columns) + " |")
            lines.append("| --- | " + " | ".join("---" for _ in columns) + " |")
            for group, row in value.items():
                cells = []
                for name in columns:
                    cell = row.get(name)
                    if isinstance(cell, dict):
                        cell = "、".join(f"{k} {v}" for k, v in sorted(cell.items())) or "—"
                    cells.append(_fmt_extra_value(cell))
                lines.append(f"| {group} | " + " | ".join(cells) + " |")
            lines.append("")
        elif isinstance(value, dict):
            lines.append(f"**{key}**：" + "、".join(f"{k} {_fmt_extra_value(v)}" for k, v in value.items()))
            lines.append("")
        else:
            lines.append(f"- {key}：{_fmt_extra_value(value)}")
    return lines


def report_to_markdown(report: TrialReport) -> str:
    """报告 → 可读的中文 Markdown（人工评审用）。"""
    lines: list[str] = []
    lines.append("# 沙箱替换试验报告")
    lines.append("")
    lines.append("## 概要")
    lines.append("")
    lines.append("| 项 | 值 |")
    lines.append("| --- | --- |")
    lines.append(f"| 报告版本 | {report.report_version} |")
    lines.append(f"| 生成时间 | {report.generated_at} |")
    lines.append(f"| 执行人 | {report.operator} |")
    lines.append(f"| 提供方 | {report.provider} |")
    lines.append(f"| 地域 | {report.region} |")
    lines.append(f"| 环境 | {report.environment} |")
    lines.append(
        f"| 试验运行机 | {report.runner_host or '未知主机'}（地域：{report.runner_region}） |"
    )
    lines.append(f"| 测试数据 | {report.test_data.get('description', '')}（是否敏感：{'是' if report.test_data.get('sensitive') else '否'}） |")
    lines.append("")
    lines.append("判定词含义：达标 = 实测满足验收线；不达标 = 实测未满足；无法判定 = 试验阶段尚无数据或所需真实账单未导入。")
    lines.append("")

    for measurement in report.measurements:
        lines.append(f"## 场景：{measurement.scenario}")
        lines.append("")
        lines.append(
            f"样本 {measurement.sample_count} 条（成功 {measurement.success_count}、"
            f"失败 {measurement.failure_count}），"
            f"成功率 {'—' if measurement.success_rate is None else f'{measurement.success_rate * 100:.1f}%'}，"
            f"p50 {'—' if measurement.p50_ms is None else f'{measurement.p50_ms:.0f} 毫秒'}，"
            f"p95 {'—' if measurement.p95_ms is None else f'{measurement.p95_ms:.0f} 毫秒'}"
        )
        lines.append("")
        lines.append(
            "说明：抬头的样本数与成功率是本场景全部原始样本的统计；"
            "合格判定按下表各验收标准适用的分组或通道计算。"
        )
        lines.append("")
        lines.append("| 验收线 | 阈值 | 判定 | 说明 |")
        lines.append("| --- | --- | --- | --- |")
        for result in measurement.acceptance_results:
            note = result.get("blocking_reason") or "—"
            lines.append(
                f"| {result['metric']} | {result['threshold']} | "
                f"{_VERDICT_WORDS[result['passed']]} | {note} |"
            )
        extra = measurement.extra_summary or {}
        if extra:
            lines.append("附加汇总（按验收标准适用的分组如实统计，不参与判定）：")
            lines.append("")
            lines.extend(_extra_summary_markdown(extra))
        lines.append("")

    lines.append("## 跨场景核查项")
    lines.append("")
    lines.append("| 核查项 | 结果 | 证据 |")
    lines.append("| --- | --- | --- |")
    for check in report.cross_cutting_checks:
        lines.append(
            f"| {check['title']} | {check['result'] if check['result'] else '待核实'} | "
            f"{check['evidence_ref'] if check['evidence_ref'] else '—'} |"
        )
    lines.append("")

    lines.append("## 结论")
    lines.append("")
    lines.append(f"- 总体判定：{report.conclusion.overall}")
    if report.conclusion.blocking_items:
        lines.append("- 阻塞与待补数据项：")
        for item in report.conclusion.blocking_items:
            lines.append(f"  - {item}")
    else:
        lines.append("- 阻塞与待补数据项：无")
    if report.conclusion.retest_conditions:
        lines.append("- 复测条件：")
        for condition in report.conclusion.retest_conditions:
            lines.append(f"  - {condition}")
    lines.append(
        f"- 生产切换建议：{'是' if report.conclusion.production_cutover_recommended else '否'}"
        f"（{report.conclusion.production_cutover_note}）"
    )
    lines.append(
        f"- 海外沙箱建议：{report.conclusion.overseas_sandbox_recommended or '待核实'}"
        f"（{report.conclusion.overseas_reason or '—'}）"
    )
    if report.conclusion.runner_region_note:
        lines.append(
            f"- 运行机地域说明：{report.conclusion.runner_region_note}"
            f"（运行机地域 {report.runner_region} / 沙箱地域 {report.region}）"
        )
    lines.append(f"- 数据合规确认：{report.conclusion.compliance_confirmation}")
    lines.append("")
    return "\n".join(lines)


def write_report(report: TrialReport, output_dir: Path) -> None:
    """把报告写进结果目录：report.json（机器可读）+ report.md（人读）。"""
    output_dir = Path(output_dir)
    output_dir.mkdir(parents=True, exist_ok=True)
    (output_dir / "report.json").write_text(
        json.dumps(report_to_dict(report), ensure_ascii=False, indent=2),
        encoding="utf-8",
    )
    (output_dir / "report.md").write_text(report_to_markdown(report), encoding="utf-8")
