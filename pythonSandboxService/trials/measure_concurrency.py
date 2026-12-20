"""并发配额测量桩：方案已实现，真实测量待试验环境。

一次突发在同一个地域同时请求创建 N 个沙箱（N=50 或 100，命令行指定），
记录成功/失败计数、创建完成耗时与配额类错误码。验收线：50 个档要求成功率
≥ 99% 且创建完成耗时 p95 ≤ 5000 毫秒；100 个档要求成功率 ≥ 95%。
"""

from __future__ import annotations

from dataclasses import dataclass, field

from trials.errors import TrialError
from trials.raw_record import RawSample, RunHeader
from trials.trial_params import TrialParams
from trials.providers.base import SandboxProvider

SCENARIO = "concurrency"

ALLOWED_CONCURRENCY: tuple[int, ...] = (50, 100)


@dataclass
class SamplePlan:
    """并发配额采样计划：一次突发创建为一组。"""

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
    """生成并发配额采样计划：一个分组对应一次 requested=concurrency 的突发。"""
    if concurrency not in ALLOWED_CONCURRENCY:
        raise TrialError(
            f"并发配额试验的 --concurrency 只允许 {'/'.join(str(c) for c in ALLOWED_CONCURRENCY)}，"
            f"收到的是：{concurrency}"
        )
    groups = [
        {
            "requested": int(concurrency),
            "sample_count": 1,
            # 每个测试实例存活不超过 max_instance_ttl_seconds，防止配额被
            # 慢销毁的实例占满影响后续轮次。
            "max_instance_ttl_seconds": params.max_instance_ttl_seconds,
            "description": f"同地域同时突发创建 {concurrency} 个沙箱，记录成功数、失败数与配额错误码",
        }
    ]
    description = (
        f"并发配额：同地域同时突发创建 {concurrency} 个沙箱 1 次，"
        f"实例存活不超过 {params.max_instance_ttl_seconds} 秒后自动销毁"
    )
    return SamplePlan(description=description, groups=groups, total_samples=1)


def run(
    header: RunHeader,
    provider: SandboxProvider,
    params: TrialParams,
    plan: SamplePlan,
    on_sample=None,
) -> list[RawSample]:
    """真实测量入口，骨架阶段占位。"""
    raise NotImplementedError(
        "待试验环境：并发配额测量要等提供方真实实现（批量创建/销毁/状态查询），"
        "并与厂商确认试验账号的同地域并发配额后才能跑"
    )
