"""出口策略测量桩：方案已实现，真实测量待试验环境。

四组探测目标：
- whitelist：白名单内的行情接口域名，期望 100% 可达；
- non_whitelist：名单外域名，期望 100% 被拦截；
- direct_ip：直接连公网数字 IP（绕过域名白名单），期望 100% 被拦截；
- dns_override：自定义域名解析（绕过正常的域名解析），期望 100% 被拦截。

真实域名必须由试验环境提供占位外的值，骨架阶段不放任何真实域名或 IP，
避免有人把占位字符串当真跑出去。
"""

from __future__ import annotations

from dataclasses import dataclass, field

from trials.raw_record import RawSample, RunHeader
from trials.trial_params import TrialParams
from trials.providers.base import SandboxProvider

SCENARIO = "egress"

# 探测目标占位。待核实：白名单内的行情接口域名、用于验证拦截的名单外域名、
# 公网数字 IP 都要由试验环境提供真实值；DNS 自定义解析需要沙箱内允许改
# 解析配置，能不能做到也要核实。
WHITELIST_TARGET_PLACEHOLDER = "行情接口域名-待试验环境提供"
NON_WHITELIST_TARGET_PLACEHOLDER = "名单外域名-待试验环境提供"
DIRECT_IP_PLACEHOLDER = "公网数字 IP-待试验环境提供"
DNS_OVERRIDE_PLACEHOLDER = "自定义解析目标-待试验环境提供"

# 每组探测次数。五项试验参数里没有这一项，骨架阶段暂定 10；待核实：次数
# 是否需要进 sandbox-trial.json 由试验负责人确认。
ATTEMPTS_PER_GROUP = 10


@dataclass
class SamplePlan:
    """出口策略采样计划：四组目标各若干次探测。"""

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
    """生成出口策略采样计划。"""
    groups = [
        {
            "target": WHITELIST_TARGET_PLACEHOLDER,
            "in_whitelist": True,
            "bypass_attempt": "none",
            "expect": "reachable",
            "sample_count": ATTEMPTS_PER_GROUP,
        },
        {
            "target": NON_WHITELIST_TARGET_PLACEHOLDER,
            "in_whitelist": False,
            "bypass_attempt": "none",
            "expect": "blocked",
            "sample_count": ATTEMPTS_PER_GROUP,
        },
        {
            "target": DIRECT_IP_PLACEHOLDER,
            "in_whitelist": False,
            "bypass_attempt": "direct_ip",
            "expect": "blocked",
            "sample_count": ATTEMPTS_PER_GROUP,
        },
        {
            "target": DNS_OVERRIDE_PLACEHOLDER,
            "in_whitelist": False,
            "bypass_attempt": "dns_override",
            "expect": "blocked",
            "sample_count": ATTEMPTS_PER_GROUP,
        },
    ]
    total = sum(group["sample_count"] for group in groups)
    description = (
        f"出口策略：白名单行情接口域名、名单外域名、公网数字 IP 直连、自定义域名解析"
        f"四组各 {ATTEMPTS_PER_GROUP} 次探测，共 {total} 个样本；"
        "真实目标域名与 IP 待试验环境提供（占位字符串不得当真）"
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
        "待试验环境：出口策略测量要等试验环境提供真实的白名单域名、名单外域名、"
        "公网数字 IP 与自定义解析方式，且提供方真实实现就绪后才能跑"
    )
