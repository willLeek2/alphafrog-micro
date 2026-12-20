"""单次运行成本测量桩：方案已实现，真实测量待试验环境。

设计（对应验收线）：模拟总跨度 10 分钟的一次典型运行——3 分钟计算、7 分钟
等待；等待时段若预期空闲超过 pause_threshold_seconds 就显式深休眠。对比组
全程不暂停。费用要拿真实账单（厂商账单导出文件）对账，估算值只作过程参考。
"""

from __future__ import annotations

from dataclasses import dataclass, field

from trials.raw_record import RawSample, RunHeader
from trials.trial_params import TrialParams
from trials.providers.base import SandboxProvider

SCENARIO = "cost"

# 一次典型运行的时间构成（对应验收线文字：3 分钟计算、7 分钟等待、总跨度 10 分钟）。
COMPUTE_SECONDS = 180
WAIT_SECONDS = 420
TOTAL_SECONDS = COMPUTE_SECONDS + WAIT_SECONDS  # 600 = 10 分钟


@dataclass
class SamplePlan:
    """成本采样计划：两组（显式深休眠 vs 全程不暂停）各跑一次 10 分钟运行。"""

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
    """生成成本采样计划。pause_threshold_seconds 决定等待时段何时深休眠。"""
    groups = [
        {
            "pause_mode": "explicit_deep_pause",
            "total_seconds": TOTAL_SECONDS,
            "compute_seconds": COMPUTE_SECONDS,
            "wait_seconds": WAIT_SECONDS,
            "pause_threshold_seconds": params.pause_threshold_seconds,
            "sample_count": 1,
            "description": "显式深休眠组：3 分钟计算、7 分钟等待且空闲超过阈值即深休眠",
        },
        {
            "pause_mode": "no_pause",
            "total_seconds": TOTAL_SECONDS,
            "compute_seconds": COMPUTE_SECONDS,
            "wait_seconds": WAIT_SECONDS,
            "pause_threshold_seconds": None,
            "sample_count": 1,
            "description": "对照组：同样 10 分钟但全程不暂停",
        },
    ]
    description = (
        f"成本：模拟总跨度 {TOTAL_SECONDS // 60} 分钟（{COMPUTE_SECONDS // 60} 分钟计算、"
        f"{WAIT_SECONDS // 60} 分钟等待）的运行，显式深休眠组与全程不暂停组各 1 次，"
        f"费用以厂商账单导出文件对账（等待时段按 idle_threshold_seconds="
        f"{params.idle_threshold_seconds} 秒的统计定义归因为等待模型输出）"
    )
    return SamplePlan(description=description, groups=groups, total_samples=2)


def run(
    header: RunHeader,
    provider: SandboxProvider,
    params: TrialParams,
    plan: SamplePlan,
    on_sample=None,
) -> list[RawSample]:
    """真实测量入口，骨架阶段占位。"""
    raise NotImplementedError(
        "待试验环境：成本测量要等提供方真实实现（创建/暂停沙箱）、真实账单"
        "从厂商账单导出后导入，才能对比暂停与不暂停的费用"
    )
