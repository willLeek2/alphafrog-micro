from __future__ import annotations

import re
import uuid
from datetime import datetime, timezone
from enum import Enum
from typing import Dict, List, Optional

from pydantic import BaseModel, Field, model_validator

# D15 §4.2.3 round-4 (codex 56976668 MUST-FIX #3): single payload contract
# shared with bounded_exec_wrapper.parse_wrapper_input. Imported at top
# level — payload_contract.py is stdlib-only so this does NOT drag pydantic
# into the wrapper's import graph (the wrapper imports payload_contract
# directly, not via this module).
from app.payload_contract import (
    PayloadContractError,
    validate_payload_contract,
)

# 请求指纹的定稿格式：sha256: 前缀 + 64 位小写十六进制。
# 与存储包 contracts.normalize_identity 的 _SHA256_PATTERN 同一格式，那里是
# 第二道防线，这里是创建入口的参数校验。
_FINGERPRINT_PATTERN = re.compile(r"^sha256:[0-9a-f]{64}$")


class TaskStatus(str, Enum):
    QUEUED = "QUEUED"
    RUNNING = "RUNNING"
    SUCCEEDED = "SUCCEEDED"
    FAILED = "FAILED"
    CANCELED = "CANCELED"


# 改造前这里定义的「取消是怎么确认的」分级枚举（cancellation_evidence）已随
# 状态迁入 PostgreSQL 移除：执行器自己知道容器是被停掉的还是已经跑完，写终态
# 时直接给出 CANCELED／SUCCEEDED／FAILED（设计 3.3 节），分级字段不进接口，
# 存储包也不再保留这一列。


class ExecuteRequest(BaseModel):
    # 创建请求＝幂等键 + 核心运行参数，共 15 个字段。
    # 幂等键：operation_id（操作号）是任务表的唯一键，request_fingerprint 是它的
    # 内容校验分量（调用方按自己侧的固定规则算出并随派发证明持久化），两者同有
    # 同无。沙箱不再重算指纹、也不再核对任何「声明的摘要」——请求精简删掉了原来
    # 的 13 个规范/摘要/容量字段（canonical_spec_schema_version、code_hash、
    # immutable_dataset_snapshot_digest、runtime_environment_version、
    # libraries_digest、sandbox_options_digest、dataset_id、files、estimated_rows、
    # estimated_bytes、file_count、capacity_units、timeout_millis）。
    # 多余的键一律忽略（pydantic 默认 extra='ignore'，model_config 保持空）：
    # 老网关滚动发布期间还会发 28 字段的旧形态，旧形态是新形态的超集，
    # 13 个被删掉的旧键在这里直接丢弃，15 个保留字段的值一一对应。
    # 任何请求都可以不带数据集：带工作区身份的请求可能是同一 Run 里靠后的
    # 一次调用，只读先前调用留在持久工作区里的文件；不带工作区身份的请求
    # 也可能是纯计算任务（不再要求带数据集）。
    dataset_ids: Optional[List[str]] = Field(
        default=None,
        description="Dataset ids to mount; the first entry is the primary dataset",
    )
    code: str = Field(..., description="Python code to execute")
    libraries: Optional[List[str]] = Field(
        default=None, description="Python libraries to install (e.g. numpy)"
    )
    timeout_seconds: Optional[float] = Field(
        default=None, description="Execution timeout override"
    )
    # 260623-harness-optimization-02: agent run 级 dataset / manifest CSV 注入。
    # Java 端 AgentRunDatasetRegistry 生成这两份 CSV，sandbox 端负责：
    #   1. 替换 /__AF_INPUT__/ placeholder 为实际 task_input 路径
    #   2. 对 manifest_file_path = NONE 的行，物化临时 manifest.json
    #   3. 把 CSVs 写到 {workdir}/paths_dataset.csv + {workdir}/path_manifest.csv
    # 透传约定：未传等价于空字符串（Python 端按空字符串处理即可）。
    paths_dataset_csv: Optional[str] = Field(
        default=None,
        description="Agent run-level paths_dataset.csv content (with /__AF_INPUT__/ placeholder)"
    )
    path_manifest_csv: Optional[str] = Field(
        default=None,
        description="Agent run-level path_manifest.csv content (with /__AF_INPUT__/ or NONE marker)"
    )
    resource_class: str = Field(default="STANDARD", pattern="^(STANDARD|HEAVY)$")
    operation_id: Optional[str] = None
    request_fingerprint: Optional[str] = None
    memory_limit_bytes: Optional[int] = Field(
        default=None,
        gt=0,
        description=(
            "Container memory cap in bytes; default fills the per-class configured "
            "limit and an explicit value must equal it (400 otherwise)"
        ),
    )
    # Persistent workspace identity.
    # All-or-nothing: the three fields must be absent together (legacy
    # request, pre-upgrade digest bytes preserved) or present together
    # (workspace-enabled request, identity enters the payload digest).
    # Partial presence is a parameter error.
    run_id: Optional[str] = Field(default=None, description="Owning Agent Run identity")
    workspace_id: Optional[str] = Field(default=None, description="Workspace to mount")
    workspace_generation: Optional[str] = Field(
        default=None, description="Workspace generation at acquisition time"
    )
    # 014-new-03 产物收割请求开关。false/缺省 = 完全不收割（runner 不读
    # 产物目录、不产生回传字段，行为与今天一致，零开销）；true 时 runner
    # 在清理 task_workspace 前收割 AF_TASK_ARTIFACT_DIR 顶层常规文件，
    # gzip+base64 后随结果响应回传（collected_artifacts/skipped_artifacts）。
    collect_artifacts: bool = Field(
        default=False,
        description="Harvest AF_TASK_ARTIFACT_DIR top-level files into the task result",
    )
    collect_artifact_max_bytes: Optional[int] = Field(
        default=None,
        ge=1,
        description="Per-file raw byte cap for harvested artifacts (required when collect_artifacts is true)",
    )

    @property
    def primary_dataset_id(self) -> Optional[str]:
        """主数据集编号＝dataset_ids 的首项；不带数据集时为 None。

        旧请求体里的单独字段 dataset_id 恒等于列表首项（Java 侧一直这么设），
        单独字段删除后由这里推出来，主输出目录、执行日志里的数据集
        标识都从它取。
        """
        ids = self.dataset_ids or []
        return ids[0] if ids else None

    @model_validator(mode="after")
    def validate_idempotency_identity(self) -> "ExecuteRequest":
        # R1：幂等键成对出现——操作号与指纹同有同无。
        if bool(self.operation_id) != bool(self.request_fingerprint):
            raise ValueError("operation_id and request_fingerprint must be provided together")
        # 指纹是幂等键的内容校验分量，必须带 sha256: 前缀且是 64 位小写
        # 十六进制。大写、少一位、没前缀都是参数错误（pydantic 把它变成 422）；
        # 存储包 normalize_identity 用同一格式做第二道防线。
        if self.request_fingerprint is not None and not _FINGERPRINT_PATTERN.fullmatch(
            self.request_fingerprint
        ):
            raise ValueError(
                "request_fingerprint must be lowercase sha256:<64 hex>"
            )
        # R3/R4/R5：工作区身份三字段先去两端空白，再要求全有或全无，最后要求
        # 操作号以内嵌的 run id 开头。部分携带是参数错误——载荷摘要靠「旧式
        # 字节 / 带身份字节」两种稳定投影区分新旧请求，半拉子身份没法投影。
        for identity_field in ("run_id", "workspace_id", "workspace_generation"):
            value = getattr(self, identity_field)
            if value is not None:
                stripped = value.strip()
                if not stripped:
                    # A present-but-blank identity is a parameter error,
                    # never a silent fallback to the legacy projection.
                    raise ValueError(
                        f"{identity_field} must not be blank when provided"
                    )
                setattr(self, identity_field, stripped)
        identity_present = {
            bool(self.run_id),
            bool(self.workspace_id),
            bool(self.workspace_generation),
        }
        if len(identity_present) != 1:
            raise ValueError(
                "run_id, workspace_id and workspace_generation must be provided together or all absent"
            )
        if self.run_id and self.operation_id:
            # operationId embeds the Run identity (runId:toolCallId:attempt,
            # 存储包 normalize_identity 校验同一格式); a mismatched pair is
            # rejected before any state mutation.
            if not self.operation_id.startswith(self.run_id + ":"):
                raise ValueError("operation_id Run prefix does not match run_id")
        # R8：完全不带数据集的请求若只附了表头（没有数据行）的路径 CSV，
        # 归一化成缺席。这次调用没有任何东西可挂载，两种线上形态——缺席与
        # 只有表头——归到同一个载荷摘要投影（None）：幂等重放保持稳定，
        # 运行器也不会为合法的无数据集调用报「CSV 没拷到文件」。
        if not (self.dataset_ids or []):
            for csv_field in ("paths_dataset_csv", "path_manifest_csv"):
                value = getattr(self, csv_field)
                if value is not None and "\n" not in value.strip():
                    setattr(self, csv_field, None)
        # R9：014-new-03。开启收割时必须显式携带单文件字节上限。fail-closed
        # （出问题就拒绝继续）：无上限收割可能把超大文件塞进结果响应，
        # 撑爆 HTTP 响应体和网关→Java 的 Dubbo 报文，宁可在创建入口报
        # 参数错误也不让运行期爆。
        if self.collect_artifacts and self.collect_artifact_max_bytes is None:
            raise ValueError(
                "collect_artifact_max_bytes is required when collect_artifacts is true"
            )
        return self


class SandboxResourceUsage(BaseModel):
    resource_class: str
    cpu_millis: Optional[int] = None
    memory_peak_bytes: Optional[int] = None
    memory_byte_millis: Optional[int] = None
    logical_bytes_scanned: Optional[int] = None
    artifact_bytes_written: Optional[int] = None
    temporary_bytes_written: Optional[int] = None
    queue_wait_millis: Optional[int] = None
    prepare_millis: Optional[int] = None
    execution_wall_millis: Optional[int] = None
    cleanup_millis: Optional[int] = None
    dataset_open_count: Optional[int] = None
    exit_reason: str = "UNKNOWN"
    oom_killed: bool = False
    timed_out: bool = False
    attribution_complete: bool = False
    sampling_interval_millis: Optional[int] = None
    missing_fields: List[str] = Field(default_factory=list)


# ExecutionEnvironment / FinanceRecordChannel live on the HTTP ExecuteResult
# schema. gateway presence-aware mapping converts snake_case -> camelCase proto.
# runtime_environment.py is the single source for environmentId /
# runtime-environment.json. finance_record_channel is kept on ExecuteResult as
# an optional default-None field so the pydantic/HTTP shape stays stable; the
# sandbox never populates it (finance JSON stays on stdout).
# model_config: 调用方传 snake_case 字段（与现有 ExecuteRequest/ExecuteResult 风格一致），
# 不引入 alias，保持 Pydantic 内部表示 + JSON 序列化两端 snake_case 一致。
class SandboxPackageApi(BaseModel):
    name: str = Field(..., description="Package name (e.g. alphafrog_finance)")
    version: str = Field(..., description="Package version (e.g. 1.0.3)")
    api_version: str = Field(..., description="Package API version (e.g. 1.0)")


class FinanceRecordChannel(BaseModel):
    emitted_record_count: int = Field(
        default=0,
        description="Marker line count after bounded capture; 0 means no markers in this batch",
    )
    emitted_record_bytes: int = Field(
        default=0,
        description="Sum of rawPayload UTF-8 byte lengths for this batch",
    )
    record_set_complete: bool = Field(
        default=True,
        description="True iff the channel finished without dropping records; drops set record_set_complete=False",
    )
    drop_reason: str = Field(
        default="",
        description="Stable reason when record_set_complete=False; empty when complete",
    )
    record_digest: str = Field(
        default="e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
        description="SHA-256 of length-prefix concatenation; empty batch -> SHA-256 of empty bytes",
    )
    stdout_truncated: bool = Field(
        default=False,
        description="True iff ordinary stdout was clipped before the bounded file",
    )
    stderr_truncated: bool = Field(
        default=False,
        description="True iff stderr was clipped before the bounded file",
    )


class ExecutionEnvironment(BaseModel):
    environment_id: str = Field(..., description="SHA-256 of the runtime environment snapshot")
    image_digest: str = Field(..., description="SHA-256 of the immutable container image")
    library_set_digest: str = Field(
        ...,
        description="SHA-256 of canonical-encoded library-set.json (sorted packages)",
    )
    package_apis: List[SandboxPackageApi] = Field(
        default_factory=list,
        description="Snapshot of installed package APIs visible to user code",
    )
    inventory_complete: bool = Field(
        default=False,
        description="True iff the inventory is comprehensive; false means unknown hidden packages",
    )


class CollectedArtifact(BaseModel):
    """014-new-03: 收割成功的单个产物文件（容器内 AF_TASK_ARTIFACT_DIR 顶层常规文件）。"""

    filename: str = Field(
        ..., description="Top-level file name under AF_TASK_ARTIFACT_DIR"
    )
    sha256: str = Field(
        ..., description="SHA-256 hex digest of the RAW file bytes (pre-gzip)"
    )
    size_bytes: int = Field(
        ..., description="Raw file size in bytes (pre-gzip)"
    )
    gzip_data: str = Field(
        ...,
        description="gzip-compressed raw file bytes, then base64-encoded",
    )


class SkippedArtifact(BaseModel):
    """014-new-03: 未收割的产物目录顶层条目及稳定原因。"""

    filename: str = Field(
        ..., description="Top-level entry name under AF_TASK_ARTIFACT_DIR"
    )
    reason: str = Field(
        ...,
        description=(
            "subdirectory_ignored / not_regular_file / exceeds_max_bytes / read_failed"
        ),
    )


class ExecuteResult(BaseModel):
    exit_code: int
    stdout: str
    stderr: str
    dataset_dir: str
    artifacts: Optional[dict] = None
    resource_usage: Optional[SandboxResourceUsage] = None
    retryable: Optional[bool] = None
    # Optional default None so the HTTP/pydantic shape stays stable.
    # The sandbox does not populate this field; finance results stay on stdout.
    finance_record_channel: Optional[FinanceRecordChannel] = None
    execution_environment: Optional[ExecutionEnvironment] = None
    # 014-new-03 产物收割回传。Presence-aware（同上）：None = 本次任务没有
    # 运行收割（请求未开启 / 任务失败、取消或超时 / 收割整体异常）；
    # 非 None（包括空列表）= 收割已运行。runner 侧只在收割实际发生时
    # 填充，缺省请求零开销。
    collected_artifacts: Optional[List[CollectedArtifact]] = None
    skipped_artifacts: Optional[List[SkippedArtifact]] = None


# === work-package-C (ccqwen) ===
# Spec §7.2 / frozen contract §13: output-limit snapshot models.
# Contract §13 spells the four Python task snapshot keys VERBATIM in camelCase
# (recordChannelMaxRecords/recordChannelMaxBytes/stdoutMaxBytes/stderrMaxBytes)
# plus a source revision; the snapshot is frozen at create_task (idempotent
# create returns the original snapshot) and is the ONLY limit source execution
# may read — hot config is never re-read mid-run.
class EffectiveOutputLimits(BaseModel):
    """Frozen per-task output limit snapshot (§7.2, contract §13)."""

    stdoutMaxBytes: int = Field(..., ge=0)
    stderrMaxBytes: int = Field(..., ge=0)
    recordChannelMaxBytes: int = Field(..., ge=0)
    recordChannelMaxRecords: int = Field(..., ge=0)
    sourceRevision: str = Field(
        default="",
        description="Config generation this snapshot was frozen from",
    )


class BoundedExecRequest(BaseModel):
    """§7.1 wrapper input (wrapper-input.json) shape, camelCase keys."""

    scriptPath: str = Field(..., min_length=1)
    timeoutSeconds: float = Field(..., ge=0)
    effectiveOutputLimits: EffectiveOutputLimits
    runtimeEnvironmentPath: Optional[str] = None
    # D15 §4.2 (Scenario B) round-2 (codex fe54d9f0 MUST-FIX #3):
    # taskWorkspace + taskEnvironment + loaderPythonPath are REQUIRED. The
    # wrapper parser treats them as required (missing or empty is
    # fail-closed per D15 §4.2), so the schema MUST agree: a model that
    # could omit them while the parser rejects them would let callers
    # build payloads that fail at runtime instead of at validation time.
    # D15 is a new feature; there is no backwards-compat migration path.
    taskWorkspace: str = Field(..., min_length=1)
    # Persistent-workspace mode: the container-absolute mount point of the
    # Run's persistent user directory. Absent → legacy shape (child cwd =
    # taskWorkspace). Present → the child cwd AND AF_TASK_WORKSPACE switch
    # to this path while every control artifact stays under taskWorkspace;
    # the shared payload contract enforces the two trees stay disjoint.
    persistentWorkspace: Optional[str] = None
    taskEnvironment: dict[str, str]
    # D15 §4.2: workdir the user child needs on sys.path so it can import
    # af_dataset_loader etc. The wrapper stages a per-task bootstrap that
    # inserts this path AFTER Python site init (see bounded_exec_wrapper
    # _write_loader_bootstrap), so a stale sitecustomize in the loader
    # workdir is never auto-imported at startup.
    loaderPythonPath: str = Field(..., min_length=1)
    # 260809-26Q3-stage1-w2 D11 (task #108): the cancel marker file the
    # wrapper polls while the child runs — owned by the container's
    # unprivileged user (NOT root-protected: a same-uid user child can
    # delete it and suppress a cancel, the trade-off frog accepted
    # 2026-08-18). Optional for backward
    # compatibility with pre-D11 inputs; when present the wrapper validates
    # the EXACT task-local binding (<control_root>/<taskId>/cancel)
    # fail-closed.
    cancelMarkerPath: Optional[str] = None

    @model_validator(mode="after")
    def validate_d15_round4_payload_contract(self) -> "BoundedExecRequest":
        """D15 §4.2.3 round-4 (codex 56976668 MUST-FIX #3): pydantic-side
        mirror of the wrapper parser's payload contract. Calls the SAME
        ``validate_payload_contract`` function (single source of truth in
        ``app.payload_contract``) so a payload that passes pydantic
        cannot fail at the wrapper parser on field-level invariants.

        Filesystem-anchored checks (workspace == wrapper-input.json
        parent; scriptPath regular file; loaderPythonPath existing
        directory; ``_bootstrap`` symlink rejection) are NOT done here —
        pydantic has no filesystem context. The wrapper parser adds those
        on top when it has the wrapper-input.json path.

        Without this validator the model could construct objects the
        runtime would reject (smuggled PYTHONPATH, AF_TASK_WORKSPACE !=
        taskWorkspace, AF sub-path equal to workspace, etc.) — codex
        56976668 MUST-FIX #3 explicitly forbids that gap.
        """
        try:
            validate_payload_contract(
                self.wrapper_input_payload(), wrapper_input_path=None,
            )
        except PayloadContractError as exc:
            # pydantic's model_validator protocol: raise ValueError (or
            # AssertionError) to mark validation failure; pydantic then
            # converts it to ValidationError for the caller.
            raise ValueError(str(exc)) from exc
        return self

    def wrapper_input_payload(self) -> dict:
        """Serialize to the exact §7.1 input shape.

        The wrapper (bounded_exec_wrapper.parse_wrapper_input) requires the
        four §13 limit keys verbatim; the snapshot's sourceRevision is Task
        metadata and is NOT part of the wrapper input.
        """
        limits = self.effectiveOutputLimits.model_dump()
        limits.pop("sourceRevision", None)
        payload: dict = {
            "scriptPath": self.scriptPath,
            "timeoutSeconds": self.timeoutSeconds,
            "effectiveOutputLimits": limits,
            "taskWorkspace": self.taskWorkspace,
            "taskEnvironment": dict(self.taskEnvironment),
            "loaderPythonPath": self.loaderPythonPath,
        }
        if self.persistentWorkspace is not None:
            payload["persistentWorkspace"] = self.persistentWorkspace
        if self.runtimeEnvironmentPath is not None:
            payload["runtimeEnvironmentPath"] = self.runtimeEnvironmentPath
        if self.cancelMarkerPath is not None:
            payload["cancelMarkerPath"] = self.cancelMarkerPath
        return payload


class BoundedExecResult(BaseModel):
    """§7.1 capture-result.json summary shape (wrapper layer, camelCase).

    Wrapper-internal counters. Finance JSON is ordinary stdout; this summary
    is not mapped onto ExecuteResult.finance_record_channel.
    """

    exitCode: int
    ordinaryStdoutBytes: int = Field(..., ge=0)
    stderrBytes: int = Field(..., ge=0)
    stdoutTruncated: bool
    stderrTruncated: bool
    emittedRecordCount: int = Field(..., ge=0)
    emittedRecordBytes: int = Field(..., ge=0)
    recordSetComplete: bool
    dropReason: str
    recordDigest: str
    # 260809-26Q3-stage1-w2 D11 (task #108): True iff the wrapper OBSERVED
    # the cancel marker and, because of it, killed its own child process
    # group (d6841a2e rule 2). A child that finished before the marker was
    # observed keeps cancelObserved=False and its genuine result (rule 3).
    cancelObserved: bool = False
# === end work-package-C (ccqwen) ===


class PurgedRequestBinding(BaseModel):
    """Compact replacement for the full ExecuteRequest after workspace deletion.

    Once the workspace disk is confirmed gone, the full request body (user
    code, libraries, dataset CSVs) is no longer needed for any
    replay or audit decision: late operationId replays resolve through the
    operations table plus the Task top-level fingerprint/digest, and late
    old-identity calls are refused by the workspace DELETED audit row. Two
    shapes exist because the create contract allows workspace tasks without
    an operationId (such tasks were admitted without an operations index
    entry): shape A (operation_id present) carries the operation-id /
    fingerprint binding and cross-validates against the operations entry;
    shape B (no operation_id) carries only the values the original record
    actually had — a fingerprint or an operations entry is NEVER fabricated.
    """

    operation_id: Optional[str] = None
    request_fingerprint: Optional[str] = None
    payload_digest: Optional[str] = None
    run_id: str
    workspace_id: str
    workspace_generation: str


class Task(BaseModel):
    task_id: str
    status: TaskStatus
    # 260809-26Q3-stage1-w2 D11 (task #108, schema v3): request is None ONLY
    # for a pre-create cancel tombstone — a by_operation cancel that arrived
    # before any create payload was persisted, so there was never a request
    # to store.  A later create with the same operation_id returns this
    # canceled task as-is; the request body is never back-filled.  Every
    # other task always carries its request.
    request: Optional[ExecuteRequest] = None
    result: Optional[ExecuteResult] = None
    error: Optional[str] = None
    created_at: datetime = Field(default_factory=datetime.utcnow)
    started_at: Optional[datetime] = None
    finished_at: Optional[datetime] = None
    request_fingerprint: Optional[str] = None
    payload_digest: Optional[str] = None
    resource_usage: Optional[SandboxResourceUsage] = None
    retryable: Optional[bool] = None
    # === work-package-C (ccqwen) ===
    # §7.2/§13: the frozen output-limit snapshot, set once in create_task and
    # read-only for the whole execution (idempotent create returns the
    # original Task and snapshot). runtime_image_ref stores the digest
    # reference of the image the task runs on (H owns resolution rules; C
    # only stores). Both are backend facts, never model/user-visible.
    effective_output_limits: Optional[EffectiveOutputLimits] = None
    runtime_image_ref: Optional[str] = None
    # === end work-package-C (ccqwen) ===
    # === 260809-26Q3-stage1-w2 D11 (task #108): cancellation bookkeeping ===
    # cancel_requested is the durable audit flag that a cancel was asked for
    # a RUNNING task (the executor still decides the terminal state after it
    # stops the container).  cancel_reason carries the caller-supplied audit
    # reason (USER_REQUEST / QUEUE_TIMEOUT / RUN_CANCELED /
    # TOOLJOB_FINALIZER), never used for routing.  改造前的
    # cancellation_evidence 分级字段已删除：执行器写终态时直接定
    # CANCELED／SUCCEEDED／FAILED。
    cancel_reason: Optional[str] = None
    cancel_requested: bool = False
    # === end D11 (task #108) ===
    # === Persistent workspace: container identity bookkeeping ===
    # container_identity is persisted BEFORE the container is created: the
    # full label tuple (state-store instance UUID, taskId, workspaceId +
    # generation, deployment identity) the sweep later two-way-checks
    # against live containers.  container_id is written back after the
    # creation returns; the pre-persisted labels are the recovery path for
    # the "created but id not yet recorded" crash window.
    container_identity: Optional[Dict[str, str]] = None
    container_id: Optional[str] = None
    # === end container identity bookkeeping ===
    # Present iff the workspace deletion replaced the full request body with
    # its compact binding (request is then None). Only terminal tasks of a
    # DELETED workspace ever carry this; the operations table and the
    # top-level fingerprint/digest are kept alongside, so late replays and
    # audits resolve exactly as before.
    purged_request: Optional[PurgedRequestBinding] = None


class WorkspaceStatus(str, Enum):
    """Lifecycle states of a persistent workspace.

    ACTIVE covers both idle and occupied (occupancy is tracked by the
    holder task field, not a separate state — the transition stays atomic
    inside the single task state document). DELETING is the persistent
    "no new writer may acquire" state; DELETED is the irrevocable audit
    record that survives disk removal. SEALED is the durable "cleanup
    intent recorded" state: like DELETING it refuses every new acquire and
    task admission, but it is set by an explicit seal call before any
    deletion starts (a seal with no disk leaves only a Run-level record).
    A sealed workspace never returns to ACTIVE/DIRTY: a finishing holder
    only frees its slot, and the only way forward is deletion.
    """

    ACTIVE = "active"
    DIRTY = "dirty"
    DELETING = "deleting"
    DELETED = "deleted"
    SEALED = "sealed"


class WorkspaceResult(str, Enum):
    """Machine-determinable workspace business outcomes.
    Carried as an optional field on the normal 200 response —
    presence alone decides; the HTTP/gRPC error channel stays reserved for
    transport and system faults, never for business refusals.
    """

    WORKSPACE_DIRTY = "WORKSPACE_DIRTY"
    WORKSPACE_NOT_FOUND = "WORKSPACE_NOT_FOUND"
    WORKSPACE_OWNERSHIP_MISMATCH = "WORKSPACE_OWNERSHIP_MISMATCH"
    WORKSPACE_DELETED = "WORKSPACE_DELETED"
    WORKSPACE_DELETING = "WORKSPACE_DELETING"
    WORKSPACE_IDENTITY_CONFLICT = "WORKSPACE_IDENTITY_CONFLICT"
    WORKSPACE_UNSUPPORTED = "WORKSPACE_UNSUPPORTED"


class WorkspaceState(BaseModel):
    """The durable per-workspace record.

    Lives in the SAME atomic state document as the tasks (occupancy and
    the QUEUED→RUNNING transition commit in one persist).  holder_task_id is the single
    writer slot — ACTIVE with holder None means free.  DELETED is the
    irrevocable audit row that survives disk removal: it stays forever so
    late acquire/create calls with the dead identity get a stable
    "already deleted" answer instead of a silent re-creation.
    """

    workspace_id: str
    run_id: str
    generation: str
    status: WorkspaceStatus
    holder_task_id: Optional[str] = None
    created_at: datetime = Field(default_factory=datetime.utcnow)
    status_changed_at: Optional[datetime] = None
    dirtied_by_task_id: Optional[str] = None
    delete_idempotency_key: Optional[str] = None
    deleted_at: Optional[datetime] = None
    # Last business-activity moment (UTC): refreshed under the state lock at
    # workspace acquire/create, workspace-task admission, holder begin and
    # task completion. Frozen once the workspace leaves ACTIVE (deleting and
    # deleted keep the pre-delete value as audit). The expiry coordinator
    # re-computes due-ness from this value with its own current retention
    # configuration; the sandbox never precomputes expiry.
    last_active_at: Optional[datetime] = None
    # Seal bookkeeping, written by the idempotent seal transition. Sticky:
    # a workspace that later advances to DELETING/DELETED keeps the fields
    # as audit of WHEN the cleanup intent was first recorded.
    seal_idempotency_key: Optional[str] = None
    sealed_at: Optional[datetime] = None
    restored_version_id: Optional[str] = None
    restore_in_progress: bool = False


class RunSealRecord(BaseModel):
    """Run-level seal record for a Run that never had a workspace on disk.

    Permanent and terminal by itself: a diskless seal never advances to
    DELETED (there is no disk whose removal could be audited). Its presence
    is what a later acquire checks before creating a workspace — the create
    side must lose the eligibility-to-creation race against a persisted
    seal.
    """

    sealed_at: datetime
    seal_idempotency_key: str


class CreateTaskResponse(BaseModel):
    """Create answer; the optional workspace refusal shape.

    workspace_result is present iff the workspace refused the create: NO
    task was created, no admission was taken, no container started —
    task_id is then the empty-string placeholder and status is absent.
    Callers decide on workspace_result's presence, never on the HTTP
    status; the error channel stays reserved for transport faults.
    """

    task_id: str
    status: Optional[TaskStatus] = None
    existing: bool = False
    request_fingerprint: Optional[str] = None
    workspace_result: Optional[WorkspaceResult] = None


class AcquireWorkspaceRequest(BaseModel):
    """取得或创建工作区.

    First acquisition carries only run_id and returns the Run's active
    workspace. A recovery call may carry the known identity; on mismatch
    the answer is WORKSPACE_IDENTITY_CONFLICT with NO replaceable workspace
    identity attached (a Run must never be silently switched to another
    disk). Every identity field is stripped and must be non-blank: a
    whitespace-only run id would otherwise create a workspace owned by
    the empty string, collapsing unrelated invalid calls onto one disk.
    """

    run_id: str = Field(..., min_length=1)
    known_workspace_id: Optional[str] = None
    known_workspace_generation: Optional[str] = None

    @model_validator(mode="after")
    def validate_known_identity(self) -> "AcquireWorkspaceRequest":
        self.run_id = self.run_id.strip()
        if not self.run_id:
            raise ValueError("run_id must not be blank")
        if self.known_workspace_id is not None:
            self.known_workspace_id = self.known_workspace_id.strip()
        if self.known_workspace_generation is not None:
            self.known_workspace_generation = (
                self.known_workspace_generation.strip()
            )
        # The recovery pair is all-or-nothing: a half-known identity cannot
        # be verified and must be a parameter error, not a silent
        # first-acquisition.
        if bool(self.known_workspace_id) != bool(self.known_workspace_generation):
            raise ValueError(
                "known_workspace_id and known_workspace_generation must be"
                " provided together or all absent"
            )
        if self.known_workspace_id == "" or self.known_workspace_generation == "":
            raise ValueError(
                "known_workspace_id and known_workspace_generation must not"
                " be blank when provided"
            )
        return self


class WorkspaceInfo(BaseModel):
    workspace_id: str
    workspace_generation: str
    status: WorkspaceStatus
    owned_by_run_id: str


class AcquireWorkspaceResponse(BaseModel):
    workspace: Optional[WorkspaceInfo] = None
    workspace_result: Optional[WorkspaceResult] = None


def parse_rfc3339_utc(value: str) -> datetime:
    """Parse an RFC3339 timestamp into a naive UTC datetime.

    The conditional-delete comparison is a time-VALUE comparison: two
    spellings of the same moment (trailing fractional zeros trimmed or
    kept, ``Z`` versus ``+00:00``) must compare equal, so the caller's
    string is parsed and normalized instead of matched literally. A zone
    designator is required; anything unparseable raises ValueError.
    """
    text = value.strip()
    if text.endswith(("Z", "z")):
        text = text[:-1] + "+00:00"
    try:
        parsed = datetime.fromisoformat(text)
    except ValueError:
        raise ValueError(f"not a valid RFC3339 timestamp: {value!r}") from None
    if parsed.tzinfo is None:
        raise ValueError(f"RFC3339 timestamp must carry a timezone: {value!r}")
    return parsed.astimezone(timezone.utc).replace(tzinfo=None)


class DeleteWorkspaceRequest(BaseModel):
    """Explicit delete, shared by the manual path and the expiry coordinator.

    Stripped, non-blank identifiers: a blank key would make separate
    delete attempts share one idempotency binding. The coordinator's
    conditional delete carries expected_last_active_at (the activity moment
    observed at scan time); the store re-checks it under the state lock as a
    time value (spellings of the same moment compare equal) and refuses with
    WORKSPACE_DELETE_REVOKED_NEW_ACTIVITY when the workspace saw activity
    since. The manual path leaves it absent (unconditional).
    """

    workspace_id: str = Field(..., min_length=1)
    idempotency_key: str = Field(..., min_length=1)
    expected_last_active_at: Optional[str] = None

    @model_validator(mode="after")
    def validate_stripped_ids(self) -> "DeleteWorkspaceRequest":
        self.workspace_id = self.workspace_id.strip()
        self.idempotency_key = self.idempotency_key.strip()
        if not self.workspace_id or not self.idempotency_key:
            raise ValueError(
                "workspace_id and idempotency_key must not be blank"
            )
        if self.expected_last_active_at is not None:
            self.expected_last_active_at = self.expected_last_active_at.strip()
            if not self.expected_last_active_at:
                raise ValueError(
                    "expected_last_active_at must not be blank when provided"
                )
            # Format errors are input errors (rejected at the edge), never a
            # reason to compare or to delete.
            parse_rfc3339_utc(self.expected_last_active_at)
        return self


class WorkspaceDeleteOutcome(str, Enum):
    """Machine-readable three-way classification of a delete answer.

    Mirrors the two booleans one-to-one; callers that predate the field see
    unchanged deleted/retryable_failure values.
    """

    WORKSPACE_DELETE_DELETED = "WORKSPACE_DELETE_DELETED"
    WORKSPACE_DELETE_REVOKED_NEW_ACTIVITY = "WORKSPACE_DELETE_REVOKED_NEW_ACTIVITY"
    WORKSPACE_DELETE_TEMPORARILY_UNAVAILABLE = "WORKSPACE_DELETE_TEMPORARILY_UNAVAILABLE"


class DeleteWorkspaceResponse(BaseModel):
    # DELETED = disk confirmed gone, audit record persisted (the
    # audit row is written only after the directory removal is confirmed;
    # a failed removal keeps the retryable DELETING state and answers
    # RETRYABLE_FAILURE).
    deleted: bool = False
    retryable_failure: bool = False
    outcome: Optional[WorkspaceDeleteOutcome] = None


class SealWorkspaceRequest(BaseModel):
    """Idempotent seal: persist the cleanup intent for one Run.

    Sealing a Run that has a workspace flips the record to SEALED (refusing
    every new acquire and task admission); sealing a Run with no disk
    leaves only the Run-level record. Both are decided under the same state
    lock that arbitrates acquire and admission, so a create racing the seal
    always loses.
    """

    run_id: str = Field(..., min_length=1)
    idempotency_key: str = Field(..., min_length=1)

    @model_validator(mode="after")
    def validate_stripped_ids(self) -> "SealWorkspaceRequest":
        self.run_id = self.run_id.strip()
        self.idempotency_key = self.idempotency_key.strip()
        if not self.run_id or not self.idempotency_key:
            raise ValueError("run_id and idempotency_key must not be blank")
        return self


class SealWorkspaceResponse(BaseModel):
    # sealed=True: the seal record is durable. workspace is attached when
    # the Run has a workspace record (status as-is); a pure diskless seal
    # has no workspace identity to attach.
    sealed: bool = False
    workspace: Optional[WorkspaceInfo] = None


class WorkspaceQueryOutcome(str, Enum):
    """Three-way read-only answer for one Run. The query never creates."""

    WORKSPACE_QUERY_NOT_FOUND = "WORKSPACE_QUERY_NOT_FOUND"
    WORKSPACE_QUERY_FOUND = "WORKSPACE_QUERY_FOUND"
    WORKSPACE_QUERY_FOUND_DELETED = "WORKSPACE_QUERY_FOUND_DELETED"


class QueryWorkspaceRequest(BaseModel):
    run_id: str = Field(..., min_length=1)

    @model_validator(mode="after")
    def validate_stripped_ids(self) -> "QueryWorkspaceRequest":
        self.run_id = self.run_id.strip()
        if not self.run_id:
            raise ValueError("run_id must not be blank")
        return self


class QueryWorkspaceResponse(BaseModel):
    outcome: WorkspaceQueryOutcome
    # Attached for FOUND with disk and always for FOUND_DELETED (the deleted
    # audit still vouches the old identity); absent only for a FOUND
    # diskless seal.
    workspace: Optional[WorkspaceInfo] = None
    # RFC3339 UTC: the current activity moment (FOUND with disk), the seal
    # moment (FOUND diskless), or the frozen pre-delete activity moment
    # (FOUND_DELETED).
    last_active_at: Optional[str] = None
    # Deletion audit moment, RFC3339 UTC; FOUND_DELETED only.
    deleted_at: Optional[str] = None


class ListWorkspaceExpiryCandidatesRequest(BaseModel):
    """Bounded page over this instance's local non-DELETED workspaces.

    The token is the workspace_id of the previous page's last row (issued by
    the store); the store compares it as a UUID in SQL, so a token that is
    not a UUID is an input error rejected at the edge (400), never a
    database cast failure.
    """

    page_size: int = Field(..., gt=0)
    page_token: str = ""

    @model_validator(mode="after")
    def validate_page_token(self) -> "ListWorkspaceExpiryCandidatesRequest":
        self.page_token = self.page_token.strip()
        if self.page_token:
            try:
                uuid.UUID(self.page_token)
            except (ValueError, AttributeError, TypeError):
                raise ValueError("page_token must be a workspace_id issued by this endpoint") from None
        return self


class WorkspaceExpiryCandidate(BaseModel):
    run_id: str
    workspace_id: str
    workspace_generation: str
    status: WorkspaceStatus
    # RFC3339 UTC; the caller re-computes due-ness with its current
    # retention configuration and re-checks lane ownership per row.
    last_active_at: str


class ListWorkspaceExpiryCandidatesResponse(BaseModel):
    # Sorted by workspace_id; the token is the last row's workspace_id
    # (weak-consistency cursor — concurrent writes may repeat or skip a
    # row, every row carries its run_id for the caller's re-check).
    candidates: List[WorkspaceExpiryCandidate]
    next_page_token: str = ""


class WorkspaceVersionInfo(BaseModel):
    version_id: str
    logical_workspace_id: str = ""
    workspace_id: str = ""
    run_id: str = ""
    workspace_generation: str = ""
    parent_version_id: str = ""
    object_key: str = ""
    archive_sha256: str = ""
    archive_size_bytes: int = 0
    file_count: int = 0
    status: str = ""
    terminal_status: str = ""
    created_at: str = ""
    expires_at: str = ""
    reject_reason: str = ""


class PersistWorkspaceVersionRequest(BaseModel):
    run_id: str = Field(..., min_length=1)
    workspace_id: str = Field(..., min_length=1)
    workspace_generation: str = ""
    parent_version_id: str = ""
    terminal_status: str = ""
    source_task_id: str = ""
    idempotency_key: str = Field(..., min_length=1)
    upload_url: str = Field(..., min_length=1)
    object_key: str = Field(..., min_length=1)
    completed_at: str = Field(..., min_length=1)
    user_id: str = ""
    logical_workspace_id: str = ""
    # 编排侧可选附带同一对象的短期删除链接。上传后发现工作区又有活动时，
    # 有该字段则删除刚上传的对象；没有则留下对象并返回 BUSY，由编排侧重试。
    delete_url: str = ""

    @model_validator(mode="after")
    def validate_stripped_ids(self) -> "PersistWorkspaceVersionRequest":
        self.run_id = self.run_id.strip()
        self.workspace_id = self.workspace_id.strip()
        self.idempotency_key = self.idempotency_key.strip()
        self.upload_url = self.upload_url.strip()
        self.object_key = self.object_key.strip()
        self.completed_at = self.completed_at.strip()
        self.delete_url = self.delete_url.strip()
        if not self.run_id or not self.workspace_id or not self.idempotency_key:
            raise ValueError("run_id, workspace_id and idempotency_key must not be blank")
        if not self.upload_url or not self.object_key or not self.completed_at:
            raise ValueError("upload_url, object_key and completed_at must not be blank")
        return self


class PersistWorkspaceVersionResponse(BaseModel):
    version: Optional[WorkspaceVersionInfo] = None
    result: str = ""
    error: Optional[str] = None
    stale_versions: List[WorkspaceVersionInfo] = Field(default_factory=list)
    soft_limit_exceeded: bool = False
    skipped: List[str] = Field(default_factory=list)


class RestoreWorkspaceVersionRequest(BaseModel):
    run_id: str = Field(..., min_length=1)
    workspace_id: str = Field(..., min_length=1)
    workspace_generation: str = ""
    version_id: str = Field(..., min_length=1)
    target_sandbox_id: str = ""
    idempotency_key: str = Field(..., min_length=1)
    download_url: str = Field(..., min_length=1)

    @model_validator(mode="after")
    def validate_stripped_ids(self) -> "RestoreWorkspaceVersionRequest":
        self.run_id = self.run_id.strip()
        self.workspace_id = self.workspace_id.strip()
        self.version_id = self.version_id.strip()
        self.idempotency_key = self.idempotency_key.strip()
        self.download_url = self.download_url.strip()
        if not self.run_id or not self.workspace_id or not self.version_id:
            raise ValueError("run_id, workspace_id and version_id must not be blank")
        if not self.idempotency_key or not self.download_url:
            raise ValueError("idempotency_key and download_url must not be blank")
        return self


class RestoreWorkspaceVersionResponse(BaseModel):
    result: str = ""
    restored_version_id: str = ""
    target_sandbox_id: str = ""
    workspace_id: str = ""
    file_count: int = 0
    error: Optional[str] = None


class ListWorkspaceVersionsRequest(BaseModel):
    workspace_id: str = Field(..., min_length=1)
    page_size: int = Field(default=20, gt=0)
    page_token: str = ""

    @model_validator(mode="after")
    def validate_stripped_ids(self) -> "ListWorkspaceVersionsRequest":
        self.workspace_id = self.workspace_id.strip()
        self.page_token = self.page_token.strip()
        if not self.workspace_id:
            raise ValueError("workspace_id must not be blank")
        return self


class ListWorkspaceVersionsResponse(BaseModel):
    versions: List[WorkspaceVersionInfo] = Field(default_factory=list)
    next_page_token: str = ""
    error: Optional[str] = None


class ListExpiredWorkspaceVersionsRequest(BaseModel):
    page_size: int = Field(default=20, gt=0)
    page_token: str = ""

    @model_validator(mode="after")
    def validate_page_token(self) -> "ListExpiredWorkspaceVersionsRequest":
        self.page_token = self.page_token.strip()
        if self.page_token:
            from app.store.versions import decode_expired_page_token

            decode_expired_page_token(self.page_token)
        return self


class PruneWorkspaceVersionsRequest(BaseModel):
    workspace_id: str = Field(..., min_length=1)
    version_id: str = Field(..., min_length=1)
    idempotency_key: str = Field(..., min_length=1)
    delete_url: str = Field(..., min_length=1)
    logical_workspace_id: str = ""

    @model_validator(mode="after")
    def validate_stripped_ids(self) -> "PruneWorkspaceVersionsRequest":
        self.workspace_id = self.workspace_id.strip()
        self.version_id = self.version_id.strip()
        self.idempotency_key = self.idempotency_key.strip()
        self.delete_url = self.delete_url.strip()
        self.logical_workspace_id = self.logical_workspace_id.strip()
        if not self.workspace_id or not self.version_id or not self.idempotency_key:
            raise ValueError("workspace_id, version_id and idempotency_key must not be blank")
        if not self.delete_url:
            raise ValueError("delete_url must not be blank")
        return self


class PruneWorkspaceVersionsResponse(BaseModel):
    deleted: bool = False
    deleted_version_ids: List[str] = Field(default_factory=list)
    outcome: str = ""
    error: Optional[str] = None


class OperationLookupResponse(BaseModel):
    found: bool
    task_id: Optional[str] = None
    status: Optional[TaskStatus] = None
    request_fingerprint: Optional[str] = None
    error: Optional[str] = None


class InflightImageRefsResponse(BaseModel):
    """镜像清理脚本的只读接口的回答：排队中与运行中的任务正在引用的镜像，去重。"""

    refs: List[str] = Field(default_factory=list)


# === 260809-26Q3-stage1-w2 D11 (task #108): POST /tasks/cancel API ===
# HTTP mirror of the frozen proto CancelTaskRequest/CancelTaskResponse
# (pythonSandbox.proto, codex a3aee2ad v3).  The body is snake_case like the
# rest of this service; the Gateway owns the proto mapping.  Business
# outcomes answer 200 + body (including the business NOT_FOUND); failure
# outcomes follow the D13 status-code convention (409 CONFLICT / 400
# INVALID_ARGUMENT) because this service maps errors purely by HTTP status.
class TaskIdCancelTarget(BaseModel):
    task_id: Optional[str] = None


class OperationCancelTarget(BaseModel):
    operation_id: Optional[str] = None
    request_fingerprint: Optional[str] = None


class CancelTaskRequest(BaseModel):
    """POST /tasks/cancel body.

    Deliberately LOOSE at the pydantic layer: the endpoint validates the
    target exclusivity and the non-blank field rules itself and answers 400
    (the D13 INVALID_ARGUMENT surface) instead of FastAPI's default 422,
    which the frozen D13 status vocabulary does not cover.  proto3 oneof
    only guarantees compile-time mutual exclusion; the runtime checks here
    are the service-side equivalent (codex a3aee2ad section 二).
    """

    by_task_id: Optional[TaskIdCancelTarget] = None
    by_operation: Optional[OperationCancelTarget] = None
    # cancelRequestId is a DURABLE binding, not an optional cache (codex
    # a3aee2ad section 六 ruling 3): the same id must always carry the same
    # target identity (a rebind answers 409), and a same-target replay
    # returns the first recorded outcome.  The endpoint rejects an empty id.
    cancel_request_id: Optional[str] = None
    # Audit-only cancel reason; never influences routing or outcome.
    reason: Optional[str] = None


class CancelOutcome(str, Enum):
    """proto CancelOutcome names, verbatim (the Gateway maps body -> proto)."""

    UNSPECIFIED = "CANCEL_OUTCOME_UNSPECIFIED"
    CANCEL_INTENT_RECORDED = "CANCEL_INTENT_RECORDED"
    CANCELED = "CANCELED"
    ALREADY_TERMINAL = "ALREADY_TERMINAL"
    NOT_FOUND = "NOT_FOUND"


class CancelTaskResponse(BaseModel):
    """200-body of POST /tasks/cancel.

    outcome is the branch signal (never the error text); task_id is the
    stable taskId assigned when the cancel intent was persisted (absent for
    the business NOT_FOUND); status is the CURRENT sandbox-side durable
    state of that task — the same QUEUED/RUNNING/SUCCEEDED/FAILED/CANCELED
    vocabulary as getTaskStatus/getTaskResult, no second status word set
    (codex f25b394a section 2).  For CANCEL_INTENT_RECORDED the status
    still shows QUEUED/RUNNING and callers poll until it turns CANCELED —
    this service never reports a CANCELING intermediate state.
    """

    outcome: CancelOutcome
    task_id: Optional[str] = None
    status: Optional[TaskStatus] = None
    error: Optional[str] = None
# === end D11 (task #108) ===


# === V1.8 平台 01 子项 A：受控单文件接口（与 pythonSandbox.proto 新增消息对齐） ===
# HTTP JSON 键名与 proto 字段经 SandboxProtoJsonCodec 转 snake_case 后一致；
# 业务拒绝走 HTTP 200 + error（code/message/retryable），成功回复 error 为 None。


class SandboxFileError(BaseModel):
    """文件接口统一错误体：稳定错误码、中文消息、是否可重试。"""

    code: str
    message: str
    retryable: bool = False


class _SandboxFilePathRequest(BaseModel):
    """工作区类与只读根路径请求的公共字段（path 是唯一权威路径）。"""

    run_id: str = ""
    workspace_id: str = ""
    workspace_generation: Optional[str] = None
    path: str = ""
    root: str = ""
    input_root: str = ""


class ListSandboxFilesRequest(_SandboxFilePathRequest):
    pattern: str = ""
    recursive: bool = False
    max_entries: int = 200


class SandboxFileEntry(BaseModel):
    name: str = ""
    # file 或 dir；符号链接、FIFO 等特殊文件不列出。
    type: str = ""
    size: int = 0
    # Unix 秒。
    mtime: int = 0
    path: str = ""


class ListSandboxFilesReply(BaseModel):
    entries: List[SandboxFileEntry] = Field(default_factory=list)
    truncated: bool = False
    error: Optional[SandboxFileError] = None


class ReadSandboxFileChunkRequest(_SandboxFilePathRequest):
    start_line: int = 1
    start_byte_offset: int = 0
    max_lines: int = 200
    max_bytes: int = 1048576


class ReadSandboxFileChunkReply(BaseModel):
    text: str = ""
    start_line: int = 0
    start_byte_offset: int = 0
    line_count: int = 0
    total_lines: int = 0
    total_bytes: int = 0
    next_line: int = 0
    next_byte_offset: int = 0
    eof: bool = False
    truncated_by_bytes: bool = False
    line_truncated: bool = False
    error: Optional[SandboxFileError] = None


class BeginSandboxFileWriteRequest(_SandboxFilePathRequest):
    total_size: int = 0
    expected_sha256: str = ""


class BeginSandboxFileWriteReply(BaseModel):
    upload_id: str = ""
    error: Optional[SandboxFileError] = None


class WriteSandboxFileChunkRequest(BaseModel):
    upload_id: str = ""
    offset: int = 0
    # 原始字节的标准 Base64 文本（proto bytes 经 codec 进入 HTTP JSON 的形态）。
    data: str = ""


class WriteSandboxFileChunkReply(BaseModel):
    bytes_written: int = 0
    error: Optional[SandboxFileError] = None


class FinishSandboxFileWriteRequest(BaseModel):
    upload_id: str = ""
    sha256: str = ""


class FinishSandboxFileWriteReply(BaseModel):
    path: str = ""
    size_bytes: int = 0
    created: bool = False
    error: Optional[SandboxFileError] = None


class AbortSandboxFileWriteRequest(BaseModel):
    upload_id: str = ""


class AbortSandboxFileWriteReply(BaseModel):
    error: Optional[SandboxFileError] = None


class ReplaceSandboxFileTextRequest(_SandboxFilePathRequest):
    old_text: str = ""
    new_text: str = ""
    expected_replacements: int = 1


class ReplaceSandboxFileTextReply(BaseModel):
    replacements: int = 0
    size_bytes: int = 0
    error: Optional[SandboxFileError] = None


class DeleteSandboxFileRequest(_SandboxFilePathRequest):
    pass


class DeleteSandboxFileReply(BaseModel):
    deleted: bool = False
    path: str = ""
    error: Optional[SandboxFileError] = None


class SearchSandboxFilesRequest(_SandboxFilePathRequest):
    pattern: str = ""
    regex: bool = False
    case_sensitive: bool = True
    max_matches: int = 100
    max_file_bytes: int = 10485760


class SandboxFileMatch(BaseModel):
    path: str = ""
    line_number: int = 0
    line_text: str = ""


class SandboxSkippedReasons(BaseModel):
    binary: int = 0
    too_large: int = 0
    symlink: int = 0
    special: int = 0


class SearchSandboxFilesReply(BaseModel):
    matches: List[SandboxFileMatch] = Field(default_factory=list)
    match_count: int = 0
    truncated: bool = False
    skipped_files: int = 0
    skipped_reasons: Optional[SandboxSkippedReasons] = None
    error: Optional[SandboxFileError] = None


class GetSkillCatalogDigestRequest(BaseModel):
    pass


class GetSkillCatalogDigestReply(BaseModel):
    digest: str = ""
    file_count: int = 0
    total_bytes: int = 0
    configured: bool = False
    error: Optional[SandboxFileError] = None
