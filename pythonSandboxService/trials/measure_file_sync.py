"""文件同步测量桩：方案已实现，真实测量待试验环境。

上传/下载两个方向都要测；1 兆字节档走沙箱原生文件接口（native_api），
50 兆字节档额外加测对象存储临时签名链接（presigned_url）流式传输通道。
每轮记录一条原始记录（起止时间、字节数、只读/只写、成败、通道、sha256），
往返一致率由报告按（通道, round_index）把同轮上传/下载配对后比对 sha256 得出。

判定规则（见 trials/report.py 的 LARGE_FILE_SIZE_MIB 注释）：1 兆字节档两条
通道都可行，报告合并判定；50 兆字节档原生接口预计因单次传输体积上限（暂按
32 兆字节估计，真实上限待试验实测）全部失败，所以报告只按可行通道 presigned_url 判定，
原生接口样本如实落盘、进报告的附加汇总。这里两条通道都测不是浪费——原生接口
在 50 兆字节档"全部失败"本身就是要留档的证据。
"""

from __future__ import annotations

from dataclasses import dataclass, field

from trials.errors import TrialError
from trials.raw_record import RawSample, RunHeader
from trials.trial_params import TrialParams
from trials.providers.base import SandboxProvider

SCENARIO = "file_sync"

# 命令行允许的两个样本体积（MiB），与验收线一一对应。
ALLOWED_SIZES_MIB: tuple[int, ...] = (1, 50)

DIRECTIONS: tuple[str, ...] = ("upload", "download")


@dataclass
class SamplePlan:
    """文件同步采样计划：每个分组是一个方向 × 通道 × 体积的组合，跑若干轮。"""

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
    """生成文件同步采样计划。

    - 1 兆字节档：2 个方向 × file_sync_rounds 轮，只走 native_api；
    - 50 兆字节档：2 个方向 × file_sync_rounds 轮，native_api 与 presigned_url
      两种通道都测（验收线明确要求覆盖临时签名链接流式传输）。
    """
    if data_size_mib not in ALLOWED_SIZES_MIB:
        raise TrialError(
            f"文件同步试验的 --data-size-mib 只允许 {'/'.join(str(s) for s in ALLOWED_SIZES_MIB)}，"
            f"收到的是：{data_size_mib}"
        )
    size_mib = int(data_size_mib)
    groups: list[dict] = []
    if size_mib == 1:
        modes: tuple[str, ...] = ("native_api",)
    else:
        modes = ("native_api", "presigned_url")
    for mode in modes:
        for direction in DIRECTIONS:
            groups.append(
                {
                    "direction": direction,
                    "size_mib": size_mib,
                    "size_bytes": size_mib * 1024 * 1024,
                    "transfer_mode": mode,
                    # 下载是只读（从沙箱往外拉），上传是只写（往沙箱里写），
                    # 对齐"只读临时签名链接拉取、只写临时签名链接回传"的约束。
                    "access_mode": "read_only" if direction == "download" else "write_only",
                    "rounds": params.file_sync_rounds,
                    "sample_count": params.file_sync_rounds,
                }
            )
    total = sum(group["sample_count"] for group in groups)
    description = (
        f"文件同步：{size_mib} 兆字节，{len(DIRECTIONS)} 个方向"
        f"（upload 写入 / download 读出）× {params.file_sync_rounds} 轮"
        + (f"，{len(modes)} 种传输通道（{'/'.join(modes)}）" if len(modes) > 1 else "，原生接口通道")
        + f"，共 {total} 个样本；每条记录含起止时间、实际字节数、只读/只写、成败与 sha256"
    )
    return SamplePlan(description=description, groups=groups, total_samples=total)


def run(
    header: RunHeader,
    provider: SandboxProvider,
    params: TrialParams,
    plan: SamplePlan,
) -> list[RawSample]:
    """真实测量入口，骨架阶段占位。"""
    raise NotImplementedError(
        "待试验环境：文件同步测量要等提供方真实实现（上传/下载含 presigned_url 通道），"
        "并在试验结果根目录内生成测试样本文件后才能跑"
    )
