"""数据库行与模型对象之间的转换。

时间：模型里的时间是不带时区的 UTC（datetime.utcnow 的习惯），表里是带时区的 timestamptz。
写入时补上 UTC，读出时换成不带时区的 UTC。状态：任务状态在表里和模型里都是大写；
工作区状态在模型里是小写，表里是大写。
"""
from __future__ import annotations

from datetime import datetime, timezone
from typing import Any, Dict, Optional

from psycopg.types.json import Jsonb

from app.models import (
    EffectiveOutputLimits,
    ExecuteRequest,
    ExecuteResult,
    SandboxResourceUsage,
    Task,
    TaskStatus,
    WorkspaceState,
    WorkspaceStatus,
)
from app.store.contracts import request_payload_digest


def to_db_time(value: Optional[datetime]) -> Optional[datetime]:
    if value is None:
        return None
    if value.tzinfo is None:
        return value.replace(tzinfo=timezone.utc)
    return value.astimezone(timezone.utc)


def from_db_time(value: Optional[datetime]) -> Optional[datetime]:
    if value is None:
        return None
    if value.tzinfo is None:
        return value
    return value.astimezone(timezone.utc).replace(tzinfo=None)


def jsonb(value: Any) -> Optional[Jsonb]:
    """把模型或普通对象包成 JSONB 参数；None 保持为 SQL 的 NULL。"""
    if value is None:
        return None
    if hasattr(value, "model_dump"):
        value = value.model_dump(mode="json")
    return Jsonb(value)


def model_json(value: Any) -> Optional[Dict[str, Any]]:
    if value is None:
        return None
    if hasattr(value, "model_dump"):
        return value.model_dump(mode="json")
    return value


def workspace_status_to_db(status: WorkspaceStatus) -> str:
    return status.value.upper()


def workspace_status_from_db(value: str) -> WorkspaceStatus:
    return WorkspaceStatus(value.lower())


def task_from_row(row: Dict[str, Any]) -> Task:
    """把任务表的一行转成 Task。请求摘要按请求体重新计算（表里不存）。"""
    request = ExecuteRequest.model_validate(row["request"]) if row["request"] is not None else None
    result = ExecuteResult.model_validate(row["result"]) if row["result"] is not None else None
    resource_usage = (
        SandboxResourceUsage.model_validate(row["resource_usage"])
        if row["resource_usage"] is not None
        else (result.resource_usage if result is not None else None)
    )
    return Task(
        task_id=str(row["task_id"]),
        status=TaskStatus(row["status"]),
        request=request,
        result=result,
        error=row["error"],
        created_at=from_db_time(row["created_at"]),
        started_at=from_db_time(row["started_at"]),
        finished_at=from_db_time(row["finished_at"]),
        request_fingerprint=row["request_fingerprint"],
        payload_digest=request_payload_digest(request) if request is not None else None,
        resource_usage=resource_usage,
        retryable=row["retryable"],
        effective_output_limits=(
            EffectiveOutputLimits.model_validate(row["effective_output_limits"])
            if row["effective_output_limits"] is not None
            else None
        ),
        runtime_image_ref=row["runtime_image_ref"],
        cancel_reason=row["cancel_reason"],
        cancel_requested=bool(row["cancel_requested"]),
        container_identity=row["container_identity"],
        container_id=row["container_id"],
    )


def workspace_from_row(row: Dict[str, Any]) -> WorkspaceState:
    return WorkspaceState(
        workspace_id=str(row["workspace_id"]),
        run_id=row["run_id"],
        generation=row["generation"],
        status=workspace_status_from_db(row["status"]),
        holder_task_id=str(row["holder_task_id"]) if row["holder_task_id"] is not None else None,
        created_at=from_db_time(row["created_at"]),
        status_changed_at=from_db_time(row["status_changed_at"]),
        dirtied_by_task_id=str(row["dirtied_by_task_id"]) if row["dirtied_by_task_id"] is not None else None,
        delete_idempotency_key=row["delete_idempotency_key"],
        deleted_at=from_db_time(row["deleted_at"]),
        last_active_at=from_db_time(row["last_active_at"]),
        seal_idempotency_key=row["seal_idempotency_key"],
        sealed_at=from_db_time(row["sealed_at"]),
        restored_version_id=(
            str(row["restored_version_id"]) if row.get("restored_version_id") is not None else None
        ),
        restore_in_progress=bool(row.get("restore_in_progress") or False),
    )
