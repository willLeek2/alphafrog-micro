"""任务创建时的执行后端判定（阿里云沙箱接入生产最小路径）。

判定只做一次、结果冻结进 ``Task.runtime_image_ref``：本地任务是 Docker 镜像摘要，
云端任务是 ``aliyun:<地域>:<模板>``。任务执行期间不再读热配置，所以改配置只影响
之后新建的任务，已经在排队的任务按冻结值执行。

四步顺序：
1. 总开关 ``executionBackend`` 不是 ``aliyun``，或服务进程缺少钥匙、地域、模板
   三项机器配置中的任何一项 → 本地 Docker。紧急回退只需要把开关改回 ``docker``，
   允许名单与放量比例都不用清。
2. 允许名单命中（运行编号名单匹配 ``request.run_id``；运行编号为空时按操作编号的
   ``<运行编号>:`` 前缀兼容匹配；操作编号名单按精确或前缀匹配，只给单元测试用）
   → 云端。允许名单是显式指定，所以命中后不去本地；输入超限时任务照常登记，
   由执行器在创建云沙箱之前复核并以任务失败结束（见 ``cloud.executor``），
   这样上游按任务编号立刻拿到明确的失败原因。
3. 没命中允许名单、准备抽签之前，先在宿主机量本次要上传的内容：单个数据集文件、
   单个工作区文件、工作区累计字节、工作区文件总数，任一超限就留在本地 Docker。
   这样开启小比例放量后，原本本地能成功的大数据集任务不会被随机抽到云端后失败。
4. 其余任务按 ``aliyunRolloutPercent`` 对操作编号做稳定抽签：比例内云端，比例外本地。

体积统计要在 ``asyncio.to_thread`` 里做（走宿主机磁盘），由调用方负责。
"""

from __future__ import annotations

import hashlib
import logging
from dataclasses import asdict, dataclass, field
from pathlib import Path
from typing import Any, Dict, List, Optional, Sequence, Tuple

from .cloud.executor import InputTooLargeForCloudError, dataset_source_paths, scan_workspace
from .cloud.settings import CloudSettings
from .nacos_config import (
    KEY_ALIYUN_OPERATION_ALLOWLIST,
    KEY_ALIYUN_ROLLOUT_PERCENT,
    KEY_ALIYUN_RUN_ID_ALLOWLIST,
    KEY_EXECUTION_BACKEND,
)

logger = logging.getLogger(__name__)

BACKEND_DOCKER = "docker"
BACKEND_ALIYUN = "aliyun"


@dataclass(frozen=True)
class InputStats:
    """本次要上传到云端的内容体积（字节）。"""

    dataset_file_count: int = 0
    dataset_total_bytes: int = 0
    dataset_max_file_bytes: int = 0
    workspace_file_count: int = 0
    workspace_total_bytes: int = 0
    workspace_max_file_bytes: int = 0


@dataclass(frozen=True)
class BackendDecision:
    backend: str
    runtime_image_ref: str
    reason: str
    routing_source_revision: str
    stats: InputStats
    # 允许名单命中但输入超限时的违反项说明：任务仍去云端并登记，执行器在创建
    # 沙箱之前复核后以任务失败结束。
    limit_violations: Tuple[str, ...] = field(default_factory=tuple)


# ----------------------------------------------------------------------
# input measurement
# ----------------------------------------------------------------------
def measure_inputs(config, dataset_ids: Optional[Sequence[str]], paths_dataset_csv: Optional[str], host_dir: Optional[str]) -> InputStats:
    """只读统计；任何一个文件取不到大小就按 0 计，不影响判定方向。"""
    dataset_total = 0
    dataset_max = 0
    count = 0
    for path in dataset_source_paths(config, list(dataset_ids or []), paths_dataset_csv):
        try:
            size = path.stat().st_size
        except OSError:
            continue
        count += 1
        dataset_total += size
        dataset_max = max(dataset_max, size)
    workspace_total = 0
    workspace_max = 0
    workspace_count = 0
    if host_dir:
        for full, _relative in scan_workspace(Path(host_dir)):
            try:
                size = full.stat().st_size
            except OSError:
                continue
            workspace_count += 1
            workspace_total += size
            workspace_max = max(workspace_max, size)
    return InputStats(
        dataset_file_count=count,
        dataset_total_bytes=dataset_total,
        dataset_max_file_bytes=dataset_max,
        workspace_file_count=workspace_count,
        workspace_total_bytes=workspace_total,
        workspace_max_file_bytes=workspace_max,
    )


def input_limit_violations(stats: InputStats, *, max_file_bytes: int, max_total_bytes: int, max_entries: int) -> List[str]:
    """四项预检条件；返回违反项的说明，空列表表示全部通过。"""
    violations: List[str] = []
    if stats.dataset_max_file_bytes > max_file_bytes:
        violations.append(f"single dataset file {stats.dataset_max_file_bytes} bytes > limit {max_file_bytes}")
    if stats.workspace_max_file_bytes > max_file_bytes:
        violations.append(f"single workspace file {stats.workspace_max_file_bytes} bytes > limit {max_file_bytes}")
    if stats.workspace_total_bytes > max_total_bytes:
        violations.append(f"workspace total {stats.workspace_total_bytes} bytes > limit {max_total_bytes}")
    if stats.workspace_file_count > max_entries:
        violations.append(f"workspace file count {stats.workspace_file_count} > limit {max_entries}")
    return violations


# ----------------------------------------------------------------------
# matching
# ----------------------------------------------------------------------
def allowlist_hit(entries: Sequence[str], *, run_id: Optional[str], operation_id: Optional[str]) -> Optional[str]:
    """Return the matching allowlist entry, or None."""
    run_id = (run_id or "").strip()
    operation_id = (operation_id or "").strip()
    for entry in entries:
        text = entry.strip()
        if not text:
            continue
        if run_id and text == run_id:
            return text
        if operation_id and text == operation_id:
            return text
        if operation_id and text.endswith(":") and operation_id.startswith(text):
            return text
        # 运行编号为空时的兼容：操作编号形如 <运行编号>:<工具调用编号>:<尝试次数>。
        if not run_id and operation_id and operation_id.startswith(text + ":"):
            return text
    return None


def lottery_hit(operation_id: str, percent: int) -> bool:
    """对操作编号做稳定抽签：同一个操作编号每次结果相同。

    取操作编号 SHA-256 摘要的前 8 字节转成整数，对 100 取模，小于放量比例即命中。
    """
    if percent <= 0:
        return False
    if percent >= 100:
        return True
    digest = hashlib.sha256(operation_id.encode("utf-8")).digest()
    return int.from_bytes(digest[:8], "big") % 100 < percent


# ----------------------------------------------------------------------
# decision
# ----------------------------------------------------------------------
def decide_backend(
    routing: Dict[str, Any],
    cloud_settings: CloudSettings,
    *,
    run_id: Optional[str],
    operation_id: Optional[str],
    stats: InputStats,
    max_entries: int,
) -> BackendDecision:
    """Apply the four steps to one task."""
    revision = str(routing.get("sourceRevision", "static-default"))
    if routing.get(KEY_EXECUTION_BACKEND) != BACKEND_ALIYUN:
        return BackendDecision(BACKEND_DOCKER, "", "backend-off", revision, stats)
    if not cloud_settings.available:
        return BackendDecision(BACKEND_DOCKER, "", "cloud-unconfigured", revision, stats)
    run_allowlist = [str(item) for item in routing.get(KEY_ALIYUN_RUN_ID_ALLOWLIST, [])]
    operation_allowlist = [str(item) for item in routing.get(KEY_ALIYUN_OPERATION_ALLOWLIST, [])]
    percent = int(routing.get(KEY_ALIYUN_ROLLOUT_PERCENT, 0))
    violations = input_limit_violations(
        stats,
        max_file_bytes=cloud_settings.upload_max_bytes,
        max_total_bytes=cloud_settings.upload_max_bytes,
        max_entries=max_entries,
    )
    hit = allowlist_hit(run_allowlist, run_id=run_id, operation_id=operation_id)
    if hit is None:
        hit = allowlist_hit(operation_allowlist, run_id=None, operation_id=operation_id)
    if hit is not None:
        if violations:
            logger.warning(
                "CLOUD_ALLOWLIST_INPUT_OVER_LIMIT entry=%s violations=%s",
                hit, "; ".join(violations),
            )
        return BackendDecision(
            BACKEND_ALIYUN, cloud_settings.image_ref, f"allowlist:{hit}", revision, stats,
            limit_violations=tuple(violations),
        )
    if violations:
        return BackendDecision(BACKEND_DOCKER, "", "input-too-large", revision, stats, limit_violations=tuple(violations))
    if lottery_hit(operation_id or "", percent):
        return BackendDecision(BACKEND_ALIYUN, cloud_settings.image_ref, "lottery-hit", revision, stats)
    return BackendDecision(BACKEND_DOCKER, "", "lottery-miss", revision, stats)


def decision_log_fields(decision: BackendDecision) -> Dict[str, Any]:
    """Fields for the TASK_BACKEND_SELECTED log line."""
    payload = asdict(decision.stats)
    payload.update(
        {
            "backend": decision.backend,
            "reason": decision.reason,
            "runtime_image_ref": decision.runtime_image_ref or "-",
            "routing_source_revision": decision.routing_source_revision,
            "limit_violations": list(decision.limit_violations),
        }
    )
    return payload


__all__ = [
    "BACKEND_ALIYUN",
    "BACKEND_DOCKER",
    "BackendDecision",
    "InputStats",
    "InputTooLargeForCloudError",
    "allowlist_hit",
    "dataset_source_paths",
    "decide_backend",
    "decision_log_fields",
    "input_limit_violations",
    "lottery_hit",
    "measure_inputs",
]
