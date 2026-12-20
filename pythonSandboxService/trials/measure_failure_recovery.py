"""失败恢复测量桩：方案已实现，真实测量待试验环境。

两组设计：
- ephemeral_kill_control：对照组，不配外部持久存储直接强杀，证明产物会丢，
  是"恢复能力确实来自持久化配置"的证据；
- persistent_kill_recovery：试验组，配置外部持久存储或分阶段写入外部存储，
  强杀（或断连）后恢复，验证验收线（恢复成功率 100%、恢复耗时 p95 ≤ 5000
  毫秒、校验一致率 100%、未写完的临时文件不覆盖已有产物）。

产物校验用 sha256：强杀前算一次（sha256_before），恢复后算一次
（sha256_after），两者一致才算 consistent。
"""

from __future__ import annotations

from dataclasses import dataclass, field

from trials.raw_record import RawSample, RunHeader
from trials.trial_params import TrialParams
from trials.providers.base import SandboxProvider

SCENARIO = "failure_recovery"

SCENARIO_KINDS: tuple[str, ...] = ("ephemeral_kill_control", "persistent_kill_recovery")

# 每组轮数。五项试验参数里没有这一项，骨架阶段暂定 10；待核实：失败恢复的
# 轮数要不要进 sandbox-trial.json，由试验负责人确认后要么加参数要么定死。
ROUNDS_PER_GROUP = 10


@dataclass
class SamplePlan:
    """失败恢复采样计划：对照组与试验组各若干轮。"""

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
    """生成失败恢复采样计划：两种 scenario_kind 各 ROUNDS_PER_GROUP 轮。"""
    groups = [
        {
            "scenario_kind": kind,
            "sample_count": ROUNDS_PER_GROUP,
            "max_instance_ttl_seconds": params.max_instance_ttl_seconds,
            "description": (
                "对照组：不配外部持久存储直接强杀"
                if kind == "ephemeral_kill_control"
                else "试验组：配置外部持久存储，强杀后恢复并校验产物 sha256"
            ),
        }
        for kind in SCENARIO_KINDS
    ]
    total = sum(group["sample_count"] for group in groups)
    description = (
        f"失败恢复：对照组（无持久化强杀）与试验组（持久化后强杀恢复）各 "
        f"{ROUNDS_PER_GROUP} 轮，共 {total} 个样本；实例存活不超过 "
        f"max_instance_ttl_seconds={params.max_instance_ttl_seconds} 秒"
    )
    return SamplePlan(description=description, groups=groups, total_samples=total)


def run(
    header: RunHeader,
    provider: SandboxProvider,
    params: TrialParams,
    plan: SamplePlan,
    on_sample=None,
) -> list[RawSample]:
    """真实测量入口，骨架阶段占位。"""
    raise NotImplementedError(
        "待试验环境：失败恢复测量要等提供方真实实现（执行/销毁/状态查询）、"
        "外部持久存储配置方案确认，才能模拟强杀并校验产物恢复"
    )
