"""六项试验的验收线（判定标准）常量。

这些验收线来自需求文档细节页第三章，是试验做完之后判断"能不能接入"的依据。
所有数值只在本文件出现一次；报告模块（trials/report.py）判定时从这里读取并
解析数值，绝不在别处复制一份数字，避免两处不一致。

每条线包含：
- key：稳定的英文标识（key 一旦发布就不要改，报告和原始记录都用它对齐）；
- scenario：所属场景（六选一，见 SCENARIOS）；
- metric：验收线的完整中文表述（照抄文档，不改写）；
- threshold：中文阈值描述，报告模块用正则从中解析"毫秒 / %"数值；
- unit：主要计量单位（毫秒 / % / 美元），只是给人看的摘要；
- basis：出处，固定为"细节页第三章"；
- calibrated_after_test：True 表示该阈值是试验前定的目标值，试验跑完后还要
  用实测数据校准一次（例如阈值定得是否现实）。目前 13 条全部为 True。
"""

from dataclasses import dataclass


@dataclass(frozen=True)
class AcceptanceLine:
    """一条验收线。frozen 保证阈值在运行期不被改掉。"""

    key: str
    scenario: str
    metric: str
    threshold: str
    unit: str
    basis: str = "细节页第三章"
    calibrated_after_test: bool = True


# 六个场景的稳定标识。命令行 --scenario、原始记录 scenario 字段、报告分组都用它。
SCENARIOS: tuple[str, ...] = (
    "cold_start",
    "cost",
    "file_sync",
    "failure_recovery",
    "egress",
    "concurrency",
)


ACCEPTANCE_LINES: tuple[AcceptanceLine, ...] = (
    # ---------- 冷启动（cold_start）：3 条 ----------
    AcceptanceLine(
        key="cold_start_warm_template_p95",
        scenario="cold_start",
        metric="预热模板新建：第 95 百分位耗时 ≤ 1500 毫秒",
        threshold="第 95 百分位耗时 ≤ 1500 毫秒",
        unit="毫秒",
    ),
    AcceptanceLine(
        key="cold_start_pause_resume_p95",
        scenario="cold_start",
        metric="显式暂停（深休眠）后恢复：第 95 百分位耗时 ≤ 1000 毫秒",
        threshold="第 95 百分位耗时 ≤ 1000 毫秒",
        unit="毫秒",
    ),
    AcceptanceLine(
        key="cold_start_no_cache_p95_success",
        scenario="cold_start",
        metric="1 至 3 GiB 自定义镜像无缓存首次新建：第 95 百分位耗时 ≤ 15000 毫秒 且 成功率 ≥ 99%",
        threshold="第 95 百分位耗时 ≤ 15000 毫秒 且 成功率 ≥ 99%",
        unit="毫秒",
    ),
    # ---------- 单次运行成本（cost）：3 条 ----------
    AcceptanceLine(
        key="cost_bill_estimate_deviation",
        scenario="cost",
        metric="真实账单与「公开按秒单价 × 实际计费秒数 + 存储费」估算的偏差 ≤ 5%",
        threshold="偏差 ≤ 5%",
        unit="%",
    ),
    AcceptanceLine(
        key="cost_pause_saving_ratio",
        scenario="cost",
        metric=(
            "模拟总跨度 10 分钟（3 分钟计算、7 分钟等待并在空闲超过 20 秒时显式深休眠）"
            "相比全程不暂停的费用下降 ≥ 40%"
        ),
        threshold="费用下降 ≥ 40%",
        unit="%",
    ),
    AcceptanceLine(
        key="cost_single_run_amount",
        scenario="cost",
        metric="单次典型 10 分钟费用 ≤ 0.005 美元",
        threshold="费用 ≤ 0.005 美元",
        unit="美元",
    ),
    # ---------- 文件同步（file_sync）：2 条 ----------
    AcceptanceLine(
        key="file_sync_1mib_success_p95",
        scenario="file_sync",
        metric="1 兆字节：成功率 100% 且 第 95 百分位耗时 ≤ 500 毫秒",
        threshold="成功率 100% 且 第 95 百分位耗时 ≤ 500 毫秒",
        unit="毫秒",
    ),
    AcceptanceLine(
        key="file_sync_50mib_success_p95_roundtrip",
        scenario="file_sync",
        metric=(
            "50 兆字节（含对象存储临时签名链接流式传输）：成功率 ≥ 99% 且 "
            "第 95 百分位耗时 ≤ 5000 毫秒 且 往返校验一致率 100%"
        ),
        threshold="成功率 ≥ 99% 且 第 95 百分位耗时 ≤ 5000 毫秒 且 往返校验一致率 100%",
        unit="毫秒",
    ),
    # ---------- 失败恢复（failure_recovery）：1 条 ----------
    AcceptanceLine(
        key="failure_recovery_persistent_restore",
        scenario="failure_recovery",
        metric=(
            "在配置了外部持久存储或分阶段写入外部存储的前提下模拟强制终止或断连："
            "已提交产物恢复成功率 100% 且 恢复耗时第 95 百分位 ≤ 5000 毫秒 且 "
            "校验一致率 100%，未写完的临时文件不覆盖已有产物"
        ),
        threshold=(
            "已提交产物恢复成功率 100% 且 恢复耗时第 95 百分位 ≤ 5000 毫秒 且 "
            "校验一致率 100%，未写完的临时文件不覆盖已有产物"
        ),
        unit="毫秒",
    ),
    # ---------- 出口策略（egress）：2 条 ----------
    AcceptanceLine(
        key="egress_whitelist_reachable",
        scenario="egress",
        metric="白名单内行情接口域名可达率 100%",
        threshold="白名单内行情接口域名可达率 100%",
        unit="%",
    ),
    AcceptanceLine(
        key="egress_bypass_blocked",
        scenario="egress",
        metric="名单外域名、公网数字 IP 直接连接、自定义域名解析等绕过尝试的拦截率 100%",
        threshold="绕过尝试的拦截率 100%",
        unit="%",
    ),
    # ---------- 并发配额（concurrency）：2 条 ----------
    AcceptanceLine(
        key="concurrency_burst_50",
        scenario="concurrency",
        metric="同地域同时突发创建 50 个沙箱：成功率 ≥ 99% 且 创建完成耗时第 95 百分位 ≤ 5000 毫秒",
        threshold="成功率 ≥ 99% 且 创建完成耗时第 95 百分位 ≤ 5000 毫秒",
        unit="毫秒",
    ),
    AcceptanceLine(
        key="concurrency_burst_100",
        scenario="concurrency",
        metric="同地域同时突发创建 100 个沙箱：成功率 ≥ 95%",
        threshold="成功率 ≥ 95%",
        unit="%",
    ),
)


# 按场景索引的验收线集合。顺序与 ACCEPTANCE_LINES 中该场景各条出现的顺序一致；
# 报告模块按这个顺序为每条线给出一个判定（Verdict）。
ACCEPTANCE_LINES_BY_SCENARIO: dict[str, tuple[AcceptanceLine, ...]] = {
    scenario: tuple(line for line in ACCEPTANCE_LINES if line.scenario == scenario)
    for scenario in SCENARIOS
}
