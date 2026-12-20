"""冷启动测量：方案（采样计划）与真实采集。

要测的三种 case：
- warm_template_create：用已预热模板新建沙箱，验收要求 p95 ≤ 1500 毫秒；
- pause_resume：显式暂停（深休眠）后恢复，验收要求 p95 ≤ 1000 毫秒；
- cold_create_no_cache：1/3 GiB 自定义镜像无缓存首次新建，验收要求
  p95 ≤ 15000 毫秒 且成功率 ≥ 99%。

采样计划仍是 2 个体积档 × 3 种 case × 每组 cold_start_sample_count 次。真实采集
时：warm_template_create 与 pause_resume 跟镜像体积无关，计划里按两个体积档
各列了一组只是沿用同一张表，run() 对这两种 case 只采第一组（各
cold_start_sample_count 次，不会翻倍）；cold_create_no_cache 才是两档各采一组，
但 1 GiB 与 3 GiB 自定义镜像还没有构建推送（见 README 待核实清单），**今日一条
样本都不产**，报告对这条验收线判"无法判定（待镜像就绪后补测）"，这是如实的
试验结果，不是遗漏。

image_size_gib 的取值选择（为什么要写 None）：报告按 image_size_gib 把样本
分进 1GiB / 3GiB / 体积未记录 三种桶，其中 1/3 GiB 两档只属于
cold_create_no_cache（无缓存新建才测镜像体积）。warm_template_create 与
pause_resume 测的是"模板预热后的新建"与"暂停后恢复"，与镜像体积无关，
所以这两组样本的 image_size_gib 记 None——落进"体积未记录"桶，既不与
1/3 GiB 两档混淆，也不虚构一个没测过的体积数字。

耗时字段的统计定义（与验收线一一对应）：
- warm_template_create 的 duration_ms = ready_ms：从发起创建（t0）到第一条
  命令成功（就绪）的毫秒数；create_ms 单独记录创建本身的耗时；
- pause_resume 的 duration_ms = resume_ms：从发起恢复（t1）到恢复后第一条
  命令成功的毫秒数；create_ms / ready_ms / pause_ms 单独记录各段耗时。
"""

from __future__ import annotations

import secrets
import time
from dataclasses import dataclass, field

from trials.errors import TrialError
from trials.raw_record import ColdStartExtra, RawSample, RunHeader, make_sample, safe_error
from trials.trial_params import TrialParams
from trials.providers.base import (
    CreateSandboxInput,
    ExecInput,
    SandboxIdInput,
    SandboxProvider,
)

SCENARIO = "cold_start"

# 镜像体积档位（GiB）。验收线只约束 1 至 3 GiB 区间，取两端点各测一组。
# 待核实：1 GiB 与 3 GiB 两档的自定义镜像要由试验环境提前构建并推送，
# image_ref 只是占位，实际镜像引用以试验环境准备结果为准。
IMAGE_BUCKETS_GIB: tuple[float, ...] = (1.0, 3.0)

# 三种采集 case（与验收线一一对应）。
CASES: tuple[str, ...] = ("warm_template_create", "pause_resume", "cold_create_no_cache")

# 跟镜像体积无关的 case：采样计划按两个体积档各列一组，run() 只采第一组。
# cold_create_no_cache 不在其中——它的两个体积档各是一组真实测量。
BUCKET_INDEPENDENT_CASES: tuple[str, ...] = ("warm_template_create", "pause_resume")

# 就绪探测：新建（或恢复）后的沙箱要等到命令通道可用才算"可用"。
# 最多探测 10 次、每次间隔 0.2 秒（约 2 秒封顶），探测命令是 true（不做事，
# 只验证命令通道）。两个值都是模块常量，测试里把间隔改成 0 即可免等待。
READYNESS_MAX_ATTEMPTS = 10
READYNESS_POLL_INTERVAL_SECONDS = 0.2
READYNESS_EXEC_TIMEOUT_SECONDS = 10
MARKER_EXEC_TIMEOUT_SECONDS = 10

# 暂停后故意停留 5 秒再恢复：给服务端留出真正休眠的时间；恢复计时的起点 t1
# 在停留结束之后，所以这 5 秒不会算进 resume_ms。测试里改成 0 免等待。
PAUSE_HOLD_SECONDS = 5


@dataclass
class SamplePlan:
    """冷启动采样计划：groups 描述每个分组采什么、采多少次。"""

    description: str
    groups: list[dict] = field(default_factory=list)
    total_samples: int = 0


def plan(
    params: TrialParams,
    *,
    image_ref: str | None = None,
    data_size_mib: int | None = None,
    concurrency: int | None = None,
) -> SamplePlan:
    """生成冷启动采样计划：2 个体积档 × 3 种 case × 每组 sample_count 次。"""
    if not image_ref:
        raise TrialError("冷启动试验必须提供 --image（自定义镜像引用），否则无法测无缓存新建")
    groups: list[dict] = []
    for size_gib in IMAGE_BUCKETS_GIB:
        for case in CASES:
            groups.append(
                {
                    "case": case,
                    "image_ref": image_ref,
                    "image_size_gib": size_gib,
                    "sample_count": params.cold_start_sample_count,
                    # 预热模板与暂停恢复场景复用同一个镜像引用；两档镜像的
                    # 真实引用待试验环境准备好后回填。
                    "note": "image_ref 为占位，1/3 GiB 两档镜像待试验环境构建",
                }
            )
    total = sum(group["sample_count"] for group in groups)
    description = (
        f"冷启动：{len(IMAGE_BUCKETS_GIB)} 个体积档（1/3 GiB）× {len(CASES)} 种 case"
        f"（预热模板新建、显式暂停后恢复、无缓存首次新建）× 每组 "
        f"{params.cold_start_sample_count} 次采集，共 {total} 个样本；"
        "今日实际采集 warm_template_create 与 pause_resume 各 "
        f"{params.cold_start_sample_count} 次（这两种 case 与镜像体积无关，只采一组），"
        "cold_create_no_cache 因 1/3 GiB 镜像尚未就绪不采集（报告判无法判定）"
    )
    return SamplePlan(description=description, groups=groups, total_samples=total)


def _ms(since: float) -> int:
    """从 since 起经过的毫秒数，至少记 1 毫秒。

    极快的操作按整毫秒截断会得到 0，报告把 0 毫秒的成功样本当成"缺少有效
    耗时"；实际发生的操作不可能没有耗时，所以成功耗时统一至少记 1。
    """
    return max(1, int((time.perf_counter() - since) * 1000))


def _wait_until_ready(provider: SandboxProvider, handle, *, since: float) -> int:
    """轮询沙箱命令通道直到可用，返回从 since 起经过的毫秒数。

    就绪的执行规则：探测命令 true 以退出码 0 结束。单次探测不成功有两种
    形状——命令通道还没起来时命令以非零退出码结束，或者执行调用本身抛出
    TrialError（连接被拒、超时等）——两种都只算这一次探测失败，记下最后一
    个错误继续重试；超过 READYNESS_MAX_ATTEMPTS 次仍未成功才抛 TrialError，
    消息带上最后一次的错误（已经过 safe_error 脱敏），调用方把它记成一条
    失败样本，而不是无限等，也不是第一次不成功就放弃。
    """
    spec = ExecInput(
        sandbox_id=handle.sandbox_id,
        command=["true"],
        timeout_seconds=READYNESS_EXEC_TIMEOUT_SECONDS,
    )
    last_error = "无探测记录"
    for _ in range(READYNESS_MAX_ATTEMPTS):
        try:
            result = provider.exec(spec)
        except TrialError as exc:
            # 单次探测的瞬时失败（连接被拒、超时等）：记下来，继续重试。
            _, last_error = safe_error(exc)
        else:
            if result.exit_code == 0:
                return _ms(since)
            last_error = f"命令退出码 {result.exit_code}"
        time.sleep(READYNESS_POLL_INTERVAL_SECONDS)
    raise TrialError(
        f"沙箱就绪探测 {READYNESS_MAX_ATTEMPTS} 次均未成功（最后一次：{last_error}）"
    )


def _write_marker(provider: SandboxProvider, handle, path: str, value: str) -> None:
    """在沙箱里写一个标记文件（printf 覆盖写，内容是随机十六进制串）。"""
    spec = ExecInput(
        sandbox_id=handle.sandbox_id,
        command=["sh", "-c", f"printf '%s' '{value}' > '{path}'"],
        timeout_seconds=MARKER_EXEC_TIMEOUT_SECONDS,
    )
    result = provider.exec(spec)
    if result.exit_code != 0:
        raise TrialError(f"写入标记文件失败（退出码 {result.exit_code}）")


def _read_marker(provider: SandboxProvider, handle, path: str) -> str:
    """读回沙箱里的标记文件；读不到（非零退出码）按失败处理。"""
    spec = ExecInput(
        sandbox_id=handle.sandbox_id,
        command=["cat", path],
        timeout_seconds=MARKER_EXEC_TIMEOUT_SECONDS,
    )
    result = provider.exec(spec)
    if result.exit_code != 0:
        raise TrialError(f"读取标记文件失败（退出码 {result.exit_code}）")
    return result.stdout


def _destroy_quietly(provider: SandboxProvider, sandbox_id: str | None) -> None:
    """样本收尾时销毁沙箱；销毁失败不再抛出（避免掩盖已经记录的样本结果）。

    试验参数 max_instance_ttl_seconds 到期自动销毁是最后一道保护：即使这里
    删除失败，实例也会在到期后被服务端杀掉，不会无限期泄漏计费。
    """
    if not sandbox_id:
        return
    try:
        provider.destroy(SandboxIdInput(sandbox_id=sandbox_id))
    except Exception:  # noqa: BLE001
        pass


def _create_for_case(
    provider: SandboxProvider, params: TrialParams, header: RunHeader, template: str
):
    """按 case 的公共参数创建沙箱（镜像引用、地域、最长存活秒数）。"""
    return provider.create(
        CreateSandboxInput(
            image_ref=template,
            region=header.region,
            timeout_seconds=params.max_instance_ttl_seconds,
        )
    )


def _warm_template_create_sample(
    header: RunHeader,
    provider: SandboxProvider,
    params: TrialParams,
    index: int,
    case: str,
    template: str,
) -> RawSample:
    """warm_template_create 采一个样本：新建计时，命令通道可用即成功。

    失败时按失败发生的位置给语义化的错误类型（create_failed /
    readiness_failed），消息经 safe_error 脱敏；耗时记录到失败那一刻为止，
    报告把失败样本按无穷大耗时计入第 95 百分位。
    """
    t0 = time.perf_counter()
    sandbox_id: str | None = None
    create_ms: int | None = None
    try:
        handle = _create_for_case(provider, params, header, template)
        create_ms = _ms(t0)
        sandbox_id = handle.sandbox_id
        ready_ms = _wait_until_ready(provider, handle, since=t0)
        extra = ColdStartExtra(
            case=case,
            image_ref=template,
            image_size_gib=None,  # warm/pause 两组与镜像体积无关，见模块 docstring
            create_ms=create_ms,
            ready_ms=ready_ms,
            sandbox_id=sandbox_id,
        )
        return make_sample(header, index, extra, duration_ms=ready_ms, success=True)
    except Exception as exc:  # noqa: BLE001
        elapsed = _ms(t0)
        error_type = "create_failed" if sandbox_id is None else "readiness_failed"
        _, message = safe_error(exc)
        extra = ColdStartExtra(
            case=case,
            image_ref=template,
            image_size_gib=None,
            create_ms=create_ms,
            ready_ms=None,
            sandbox_id=sandbox_id,
        )
        return make_sample(
            header,
            index,
            extra,
            duration_ms=elapsed,
            success=False,
            error_type=error_type,
            error_message=message,
        )
    finally:
        _destroy_quietly(provider, sandbox_id)


def _pause_resume_sample(
    header: RunHeader,
    provider: SandboxProvider,
    params: TrialParams,
    index: int,
    case: str,
    template: str,
) -> RawSample:
    """pause_resume 采一个样本：写标记 → 暂停 → 停留 → 恢复 → 验标记。

    失败按发生的位置记成语义化的错误类型（create_failed / readiness_failed /
    marker_failed / pause_failed / resume_failed），
    这就是要采集的真实结果，不绕过、不重试。恢复后标记文件内容不一致或
    读不回来同样记为恢复失败——提供方接口的约定是"恢复后的沙箱必须能继续
    执行命令与传输"，文件丢了说明恢复不完整。

    销毁放在 finally 里：无论样本成败、无论中途被键盘中断还是系统退出，都
    要销毁实例。已暂停实例的到期自动销毁计时在暂停期间是挂起的，漏掉一次
    销毁就会留下一个持续残留的实例。
    """
    t0 = time.perf_counter()
    sandbox_id: str | None = None
    create_ms: int | None = None
    ready_ms: int | None = None
    pause_ms: int | None = None
    resume_ms: int | None = None
    file_survived: bool | None = None
    error_type: str | None = None
    error_message: str | None = None
    success = True
    duration_ms: int | None = None
    resume_started: float | None = None
    marker_ok = False
    try:
        try:
            handle = _create_for_case(provider, params, header, template)
            sandbox_id = handle.sandbox_id
            create_ms = _ms(t0)
            ready_ms = _wait_until_ready(provider, handle, since=t0)

            marker_path = f"/tmp/p04-marker-{index}"
            marker_value = secrets.token_hex(16)
            _write_marker(provider, handle, marker_path, marker_value)
            if _read_marker(provider, handle, marker_path) != marker_value:
                raise TrialError("标记文件写入后立即读回不一致（沙箱文件系统不可用）")
            marker_ok = True

            pause_started = time.perf_counter()
            provider.pause(SandboxIdInput(sandbox_id=sandbox_id))
            pause_ms = _ms(pause_started)
            # 停留 5 秒让暂停真正生效；这 5 秒不在 resume_ms 的统计范围内。
            time.sleep(PAUSE_HOLD_SECONDS)

            resume_started = time.perf_counter()
            provider.resume(SandboxIdInput(sandbox_id=sandbox_id))
            resume_ms = _wait_until_ready(provider, handle, since=resume_started)
            duration_ms = resume_ms
        except Exception as exc:  # noqa: BLE001
            # 按失败发生的位置给语义化的错误类型，方便报告里归因：还没建出
            # 沙箱 → create_failed；沙箱在但命令通道没就绪 → readiness_failed；
            # 就绪了但标记文件写不进/读不回（暂停之前）→ marker_failed；就绪
            # 且标记正常、到暂停结束之间的失败 → pause_failed；其余（恢复
            # 阶段）→ resume_failed。
            _, message = safe_error(exc)
            if sandbox_id is None:
                error_type = "create_failed"
            elif ready_ms is None:
                error_type = "readiness_failed"
            elif not marker_ok:
                error_type = "marker_failed"
            elif pause_ms is None:
                error_type = "pause_failed"
            else:
                error_type = "resume_failed"
            error_message = message
            success = False
            # 失败耗时：恢复阶段从 t1（发起恢复）起算，其余从 t0 起算——
            # 与成功样本的耗时统计定义保持同一段。
            since = resume_started if resume_started is not None else t0
            duration_ms = _ms(since)
        else:
            # 恢复后的标记文件核对单独处理：读命令抛错（文件不存在时开发包
            # 对非零退出码抛异常、提供方还原成非零退出码后再由 _read_marker
            # 报错）或读回来内容变了，都记"未保留"并判恢复失败——不能让这个
            # 核对步骤的异常落到上面那个 except 里，否则 file_survived 会停在
            # 空值，事后分不清"没核对"和"核对过但不一致"。
            try:
                file_survived = _read_marker(provider, handle, marker_path) == marker_value
            except Exception as exc:  # noqa: BLE001
                _, message = safe_error(exc)
                error_type = "resume_failed"
                error_message = f"暂停恢复后读取标记文件失败（{message}）"
                file_survived = False
                success = False
            else:
                if not file_survived:
                    error_type = "resume_failed"
                    error_message = "暂停恢复后标记文件内容不一致（恢复后的沙箱文件不可用）"
                    success = False
    finally:
        _destroy_quietly(provider, sandbox_id)
    extra = ColdStartExtra(
        case=case,
        image_ref=template,
        image_size_gib=None,
        create_ms=create_ms,
        ready_ms=ready_ms,
        sandbox_id=sandbox_id,
        pause_ms=pause_ms,
        resume_ms=resume_ms,
        file_survived=file_survived,
    )
    return make_sample(
        header,
        index,
        extra,
        duration_ms=duration_ms,
        success=success,
        error_type=error_type,
        error_message=error_message,
    )


def run(
    header: RunHeader,
    provider: SandboxProvider,
    params: TrialParams,
    plan: SamplePlan,
    on_sample=None,
) -> list[RawSample]:
    """按采样计划逐组采集；返回按采集顺序排列的样本列表。

    分组顺序与 plan.groups 一致（1 GiB 档三种 case、3 GiB 档三种 case）。其中：
    - cold_create_no_cache 直接跳过、一条样本都不产（镜像未就绪，见模块 docstring）；
      镜像就绪后两档各采一组，所以对它不做去重。
    - warm_template_create 与 pause_resume 跟镜像体积无关，计划按两个体积档各列了
      一组只是沿用同一张表，这里同一 case 只采第一组——否则样本数会翻倍
      （每组 N 次变成 2N 次），既多花时间和费用，也对不上计划里写的数。

    on_sample 给了就每产出一条样本调用一次，命令行用它逐条写盘；返回值仍是
    完整的样本列表。样本序号 sample_index 连续编号，run_trial 落盘前会核对连续性。
    """
    samples: list[RawSample] = []
    index = 0
    seen_bucket_independent: set[str] = set()
    for group in plan.groups:
        case = group["case"]
        # cold_create_no_cache：跳过，等 1/3 GiB 镜像就绪后补测，报告判无法判定。
        if case == "cold_create_no_cache":
            continue
        if case in BUCKET_INDEPENDENT_CASES:
            if case in seen_bucket_independent:
                continue
            seen_bucket_independent.add(case)
        template = group.get("image_ref") or header.image
        if not template:
            raise TrialError(f"分组 {case} 缺少镜像引用（--image），无法创建沙箱")
        raw_count = group.get("sample_count")
        # 计划里写明 0 就是采 0 条；只有计划没写（缺键）才回退到参数默认值。
        count = params.cold_start_sample_count if raw_count is None else int(raw_count)
        for _ in range(count):
            index += 1
            if case == "warm_template_create":
                sample = _warm_template_create_sample(header, provider, params, index, case, template)
            elif case == "pause_resume":
                sample = _pause_resume_sample(header, provider, params, index, case, template)
            else:
                raise TrialError(f"未知的冷启动采集 case：{case}")
            samples.append(sample)
            if on_sample is not None:
                on_sample(sample)
    return samples
