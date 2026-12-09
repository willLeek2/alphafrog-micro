"""存储包对外的数据形状：返回给服务层的决定对象、异常与合成结果的构造函数。

存储包（本包）负责把沙箱任务与工作区的状态写进 PostgreSQL 主库；服务层只认这里定义的
决定对象和异常，不接触数据库语句。决定对象的字段名与改造前保持一致，去掉的两项是
「取消是怎么确认的」分级（执行器写终态时直接定）和「同一取消请求号重复提交」的重放标记。
"""
from __future__ import annotations

import hashlib
import json
import re
from dataclasses import dataclass
from datetime import datetime
from typing import Optional

from app.models import (
    ExecuteRequest,
    ExecuteResult,
    SandboxResourceUsage,
    Task,
    TaskStatus,
    WorkspaceInfo,
    WorkspaceQueryOutcome,
    WorkspaceResult,
    WorkspaceState,
)

# 到期扫描一页最多返回的工作区数
EXPIRY_CANDIDATES_PAGE_CAP = 500

# 没有产生过子进程退出码的任务（取消、排队超时、失联）统一用这个合成退出码
SYNTHETIC_EXIT_CODE = -1

# SandboxResourceUsage 的十二个可选测量字段，proto 字段名写法。没量过的字段全部列进
# missing_fields：合成结果不编造数字。
_MISSING_MEASUREMENT_FIELDS = (
    "cpuMillis",
    "memoryPeakBytes",
    "memoryByteMillis",
    "logicalBytesScanned",
    "artifactBytesWritten",
    "temporaryBytesWritten",
    "queueWaitMillis",
    "prepareMillis",
    "executionWallMillis",
    "cleanupMillis",
    "datasetOpenCount",
    "samplingIntervalMillis",
)


class OperationConflictError(RuntimeError):
    """同一操作号重复提交时请求内容（指纹）不同。服务层回答 409。"""


class AdmissionExhaustedError(RuntimeError):
    """排队中的任务已到上限，登记被拒且不留任何记录。服务层回答 503。"""


# delete_workspace 两阶段的结果：第一阶段写入删除中，第二阶段写目录是否已删。只有 deleted 是终态。
DELETE_STARTED = "started"
DELETE_DONE = "deleted"
DELETE_MISSING = "missing"
DELETE_BUSY = "busy"
DELETE_RETRYABLE = "retryable_failure"
# 条件删除被拒绝：调用方扫描时看到的活跃时刻已不是当前值（工作区此后又有活动），什么都没删。
DELETE_REVOKED = "revoked_new_activity"


@dataclass(frozen=True)
class CreateDecision:
    """登记任务的结论。

    workspace_result 只在工作区准入拒绝时出现，此时 task 为 None：没有任务被登记，
    不占排队名额，不会有容器启动。existing 为 True 表示同一操作号重复提交，返回的是已有任务。
    """

    task: Optional[Task]
    existing: bool
    workspace_result: Optional[WorkspaceResult] = None


@dataclass(frozen=True)
class ExclusiveBegin:
    """开始执行的结论。

    task：任务从排队改为运行中（带工作区的任务同时占住工作区的单写者名额）后返回的执行快照。
    busy 为 True：工作区活跃但被另一个任务占着，调用方把任务留在排队、稍后再试，不能记失败。
    task 为 None 且 busy 为 False：任务不能再开始（已是终态、刚被取消、被别的实例开始，
    或工作区已不可用、任务已被记失败），调用方不要碰它。
    """

    task: Optional[Task]
    busy: bool = False


@dataclass(frozen=True)
class CompletionCandidate:
    """执行器对一次执行的终态报告。

    status 可以是成功、失败或已取消：容器是被停掉的还是已经跑完，执行器自己知道，
    由它直接定终态。只有本实例持有、且仍在运行中的任务能写入；迟到的写回被丢弃并原样返回当前记录。
    """

    status: TaskStatus
    result: ExecuteResult
    error: Optional[str] = None


@dataclass(frozen=True)
class DeleteDecision:
    outcome: str
    workspace: Optional[WorkspaceState] = None


@dataclass(frozen=True)
class SealDecision:
    """封存的结论：sealed 恒为 True；workspace 是封存后的工作区记录。

    从未申请过目录的 run 也会有一行已封存记录（最近活跃时间为空），所以 workspace 总不为 None。
    """

    sealed: bool
    workspace: Optional[WorkspaceState] = None


@dataclass(frozen=True)
class QueryDecision:
    """查询一个 run 的工作区的结论。

    FOUND_DELETED 只在已删除的记录上回答；FOUND 附带记录本身（含没有目录的封存行）。
    """

    outcome: WorkspaceQueryOutcome
    workspace: Optional[WorkspaceState] = None


@dataclass(frozen=True)
class CancelDecision:
    """取消的结论。

    outcome 取 CancelOutcome 的值；task_id 是任务的稳定编号（只有「未找到」时为 None）；
    status 是任务当前的状态。同一个取消请求重复提交时返回任务当前记录，不再记录取消请求号。
    """

    outcome: str
    task_id: Optional[str]
    status: Optional[TaskStatus]
    replayed: bool = False


# 启动对账对「判定为本部署遗留」容器的三种裁决值：在途（任务运行中且租约有效，
# 不论容器是否还在运行都不停不删）、可回收（照旧停止删除）、不碰（查无任务行，
# 和分类阶段的「身份不符」同口径，绝不触碰）。默认值取「不碰」：查询半途出问题时
# 宁可少回收一个容器，也不误删一个可能仍在服务的容器。
RECLAIM_IN_FLIGHT = "in_flight"
RECLAIM_RECLAIMABLE = "reclaimable"
RECLAIM_UNTOUCHED = "untouched"


@dataclass(frozen=True)
class ContainerReclaimVerdict:
    """启动对账的只读裁决：一个活容器对应的任务行还担不担得起它。

    found 表示任务行是否存在；status、owner_instance_id 是行里的原值，lease_expires_at
    已换成本地无时区 UTC；lease_alive 是用数据库时钟算出的租约是否仍有效。
    verdict 取上面 RECLAIM_* 的值：只有「运行中且租约仍有效」判在途（清扫放行）；
    查不到行判不碰（found=False，即使分类阶段行还在、裁决前刚被删掉也绝不触碰）；
    其余——已终态、租约为空或已到期、排队中——判可回收。
    """

    found: bool
    status: Optional[str] = None
    owner_instance_id: Optional[str] = None
    lease_expires_at: Optional[datetime] = None
    lease_alive: bool = False
    verdict: str = RECLAIM_UNTOUCHED


def request_payload_digest(request: ExecuteRequest) -> str:
    """把请求体（去掉指纹字段）按固定顺序序列化后求 sha256。

    带工作区的请求多算 run_id、workspace_id、workspace_generation 三个键；旧式请求不算，
    保持升级前的字节布局。存储包不再持久化这个值，读取任务时按请求体重新计算。
    """
    exclude = {"request_fingerprint"}
    if request.run_id is None:
        exclude |= {"run_id", "workspace_id", "workspace_generation"}
    payload = request.model_dump(mode="json", exclude=exclude)
    encoded = json.dumps(payload, ensure_ascii=False, sort_keys=True, separators=(",", ":")).encode("utf-8")
    return "sha256:" + hashlib.sha256(encoded).hexdigest()


def _synthetic_result(request: Optional[ExecuteRequest], *, exit_reason: str, retryable: Optional[bool]) -> ExecuteResult:
    usage = SandboxResourceUsage(
        resource_class=request.resource_class if request is not None else "UNKNOWN",
        exit_reason=exit_reason,
        attribution_complete=False,
        missing_fields=list(_MISSING_MEASUREMENT_FIELDS),
    )
    return ExecuteResult(
        exit_code=SYNTHETIC_EXIT_CODE,
        stdout="",
        stderr="",
        dataset_dir="",
        resource_usage=usage,
        retryable=retryable,
    )


def build_canceled_result(request: Optional[ExecuteRequest]) -> ExecuteResult:
    """已取消任务的合成结果：没有退出码、没有测量值、不可重试、没有输出目录。"""
    return _synthetic_result(request, exit_reason="CANCELED", retryable=False)


def build_restart_failed_result(request: Optional[ExecuteRequest]) -> ExecuteResult:
    """持有实例失联（租约到期）后任务被记失败的合成结果：退出原因未知，是否可重试不作判断。"""
    return _synthetic_result(request, exit_reason="UNKNOWN", retryable=None)


def build_workspace_unavailable_result(request: Optional[ExecuteRequest], exit_reason: str) -> ExecuteResult:
    """任务没有执行就被记失败的合成结果（工作区已标脏、进入删除或不存在）。"""
    return _synthetic_result(request, exit_reason=exit_reason, retryable=False)


def build_queue_timeout_result(request: ExecuteRequest, queued_ms: int) -> ExecuteResult:
    """排队超过等待上限的合成结果：记录实际排了多少毫秒，退出原因为排队超时。

    退出原因、可重试标记与输出字段沿用改造前 main.py 的同名函数，网关与编排侧按 exit_reason 识别。
    dataset_dir 这里留空：存储包不知道服务的沙箱工作目录，服务层要保持改造前的目录路径，
    就把自己的构造函数传给 fail_queue_timeouts。
    """
    resource_usage = SandboxResourceUsage(
        resource_class=request.resource_class,
        queue_wait_millis=queued_ms,
        exit_reason="QUEUE_TIMEOUT",
        attribution_complete=False,
        missing_fields=[
            "cpuMillis",
            "memoryPeakBytes",
            "logicalBytesScanned",
            "prepareMillis",
            "executionWallMillis",
            "cleanupMillis",
            "datasetOpenCount",
        ],
    )
    return ExecuteResult(
        exit_code=SYNTHETIC_EXIT_CODE,
        stdout="",
        stderr="sandbox queue wait timeout",
        dataset_dir="",
        resource_usage=resource_usage,
        retryable=True,
    )


_SHA256_PATTERN = re.compile(r"^sha256:[0-9a-f]{64}$")
_OPERATION_ID_PATTERN = re.compile(r"^[^:\s]+:[^:\s]+:[1-9][0-9]*$")


def normalize_identity(operation_id: str, fingerprint: Optional[str]) -> tuple[str, str]:
    """校验并规范化操作号与指纹：操作号形如 runId:toolCallId:attempt，指纹是小写的 sha256:<64 位十六进制>。

    不合格式抛 ValueError（服务层回答 400）。
    """
    operation_id = operation_id.strip()
    fingerprint = (fingerprint or "").strip().lower()
    if not _OPERATION_ID_PATTERN.fullmatch(operation_id):
        raise ValueError("operation_id must be runId:toolCallId:attempt")
    if not _SHA256_PATTERN.fullmatch(fingerprint):
        raise ValueError("request_fingerprint must be lowercase sha256:<64 hex>")
    return operation_id, fingerprint


def format_activity_utc(value: datetime) -> str:
    """把存储包里的时间（不带时区的 UTC）输出成带 Z 后缀的 RFC3339 字符串。"""
    if value.tzinfo is None:
        return value.isoformat() + "Z"
    return value.isoformat()


def workspace_info(workspace: WorkspaceState) -> WorkspaceInfo:
    return WorkspaceInfo(
        workspace_id=workspace.workspace_id,
        workspace_generation=workspace.generation,
        status=workspace.status,
        owned_by_run_id=workspace.run_id,
    )
