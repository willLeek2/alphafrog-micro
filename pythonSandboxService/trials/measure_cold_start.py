"""冷启动测量桩：方案（采样计划）已实现，真实测量待试验环境。

要测的三种 case：
- warm_template_create：用已预热模板新建沙箱，验收要求 p95 ≤ 1500 毫秒；
- pause_resume：显式暂停（深休眠）后恢复，验收要求 p95 ≤ 1000 毫秒；
- cold_create_no_cache：1/3 GiB 自定义镜像无缓存首次新建，验收要求
  p95 ≤ 15000 毫秒 且成功率 ≥ 99%。

采样计划是 2 个体积档 × 3 种 case × 每组 cold_start_sample_count 次。
"""

from __future__ import annotations

from dataclasses import dataclass, field

from trials.errors import TrialError
from trials.raw_record import RawSample, RunHeader
from trials.trial_params import TrialParams
from trials.providers.base import SandboxProvider

SCENARIO = "cold_start"

# 镜像体积档位（GiB）。验收线只约束 1 至 3 GiB 区间，取两端点各测一组。
# 待核实：1 GiB 与 3 GiB 两档的自定义镜像要由试验环境提前构建并推送，
# image_ref 只是占位，实际镜像引用以试验环境准备结果为准。
IMAGE_BUCKETS_GIB: tuple[float, ...] = (1.0, 3.0)

# 三种采集 case（与验收线一一对应）。
CASES: tuple[str, ...] = ("warm_template_create", "pause_resume", "cold_create_no_cache")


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
        f"{params.cold_start_sample_count} 次采集，共 {total} 个样本"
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
        "待试验环境：冷启动测量要等试验环境开通、提供方真实实现就绪"
        "（创建/暂停/恢复沙箱），并准备 1/3 GiB 自定义镜像后才能跑"
    )
