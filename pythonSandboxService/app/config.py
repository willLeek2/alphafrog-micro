from __future__ import annotations

import logging
import math
import os
import re
import socket
import uuid
from dataclasses import dataclass, field
from decimal import Decimal, InvalidOperation
from pathlib import Path


logger = logging.getLogger(__name__)


# --- MethodSpec V5 output limits (Spec §7.1/§7.2, frozen contract §13) -----
# Verbatim camelCase keys used in python-sandbox.json / Nacos payloads and in
# the per-task snapshot. Contract §13 fixes the exact spelling:
# recordChannelMaxRecords/recordChannelMaxBytes/stdoutMaxBytes/stderrMaxBytes.
OUTPUT_LIMIT_KEYS: tuple[str, ...] = (
    "stdoutMaxBytes",
    "stderrMaxBytes",
    "recordChannelMaxBytes",
    "recordChannelMaxRecords",
)

# Application defaults. These mirror the *shape* of the Spec §7.1 wrapper
# input example (numbers only denote shape, 数字只表示形状). The production
# numbers must be confirmed by the four-stage tests (subprocess / Python HTTP
# / Java gateway-Dubbo / Java parse-save, Spec §7.1 & contract §13: 生产默认
# 取四段最小已验证值并留余量；正式数字必须由工作包 C/D 的四段测试确认，本协议
# 不编造生产值). Do not raise them until those tests exist.
DEFAULT_OUTPUT_LIMITS: dict[str, int] = {
    "stdoutMaxBytes": 1048576,
    "stderrMaxBytes": 262144,
    "recordChannelMaxBytes": 262144,
    "recordChannelMaxRecords": 128,
}

# Static hard ceilings, written in code. Application defaults stay at 1x;
# the ceilings are 4x so Nacos can raise a limit up to the Java
# FinanceRecordChannelProperties hard caps (stdout 4194304, stderr 1048576,
# recordChannelMaxBytes 1048576, recordChannelMaxRecords 512). Dynamic config
# still cannot exceed these ceilings.
HARD_OUTPUT_LIMIT_CEILINGS: dict[str, int] = {
    "stdoutMaxBytes": 4194304,
    "stderrMaxBytes": 1048576,
    "recordChannelMaxBytes": 1048576,
    "recordChannelMaxRecords": 512,
}


# --- AF_SANDBOX_IMAGE reference policy (MethodSpec V5, Spec §12) -------------
# Production AF_SANDBOX_IMAGE must be a sha256 digest reference; a bare tag is
# permitted only behind the explicit, independent dev-allow switch
# AF_SANDBOX_IMAGE_ALLOW_DEV_TAG (accepted values: true/1). There is NO silent
# fallback to `latest`.
#
# These helpers mirror scripts/build_runtime_manifest.py's is_digest_reference /
# validate_af_sandbox_image with identical semantics. They are implemented here
# (plain stdlib, no pydantic) because scripts/ is not an importable package.
# The identical semantics are also pinned over the same accept/reject vectors
# (tests/digest_reference_vectors.py) for the shell entry point
# (docker_build.sh via scripts/af_digest_reference.sh).
#
# A pinned runtime image ref must be EXACTLY ``<repo>@sha256:<64 lowercase
# hex>``: anchored full match over the ENTIRE string (no leading/trailing
# content), lowercase-only hex. Grammar mirrors the Docker reference grammar
# (conservative lowercase-only form, see scripts/build_runtime_manifest.py).
_PATH_COMPONENT = r"[a-z0-9]+(?:[._-][a-z0-9]+)*"
_DIGEST_REFERENCE_RE = re.compile(
    # Optional leading registry host component (may carry a numeric port),
    # e.g. "registry.local/" or "registry.local:5000/". A port is only
    # accepted when a path component follows it ("host:5000" alone is not a
    # plausible repository).
    r"(?:%s(?::[0-9]+)?/)?" % _PATH_COMPONENT
    # At least one path component, then any number of further components.
    # Components are non-empty, so there can be no leading/trailing slash,
    # no empty "//" components, no whitespace and no control characters.
    + _PATH_COMPONENT
    + r"(?:/%s)*" % _PATH_COMPONENT
    # Digest: "@sha256:" + exactly 64 LOWERCASE hex chars; the fullmatch
    # anchors both ends (trailing hex chars or ":latest" are rejected).
    + r"@sha256:[0-9a-f]{64}"
)

# A syntactically VALID bare tag/reference (admitted ONLY under the explicit
# dev-allow switch; Spec §12 round-2 R2-4): ``<repo>[:<tag>]`` over the same
# conservative lowercase path grammar. No ``@`` anywhere -- anything
# digest-shaped must satisfy the anchored digest grammar EVEN UNDER the dev
# switch. Tag grammar per the conservative Docker reference form.
_BARE_TAG = r"[A-Za-z0-9_][A-Za-z0-9._-]{0,127}"
_DEV_TAG_REFERENCE_RE = re.compile(
    r"(?:%s(?::[0-9]+)?/)?" % _PATH_COMPONENT
    + _PATH_COMPONENT
    + r"(?:/%s)*" % _PATH_COMPONENT
    + r"(?::%s)?" % _BARE_TAG
)

# Exact accepted values for AF_SANDBOX_IMAGE_ALLOW_DEV_TAG (Spec §12: the
# dev-allow must be an independent, explicit switch -- never implicit).
_DEV_TAG_ALLOW_VALUES = {"true", "1"}


def is_digest_reference(value: str) -> bool:
    """Return True iff ``value`` is a complete sha256 digest reference.

    The ENTIRE string must be ``<repo>@sha256:<64 lowercase hex>`` (anchored
    full match, lowercase-only), e.g.
    ``registry.local/alphafrog/runtime@sha256:<64hex>``. Uppercase hex, a
    wrong hex length, or any leading/trailing content is rejected.
    """
    if not isinstance(value, str):
        return False
    return _DIGEST_REFERENCE_RE.fullmatch(value) is not None


def is_valid_dev_reference(value: str) -> bool:
    """Return True iff ``value`` is a syntactically VALID bare tag/reference.

    This is the ONLY shape the explicit dev-allow switch admits (Spec §12
    round-2 R2-4): ``<repo>[:<tag>]`` over the conservative lowercase path
    grammar, anchored full match. Empty values, whitespace or control
    characters, uppercase repositories and malformed tags are rejected;
    anything ``@``-bearing is digest-shaped and must satisfy the anchored
    lowercase digest grammar EVEN UNDER the dev switch (rejected here).
    """
    if not isinstance(value, str) or not value:
        return False
    return _DEV_TAG_REFERENCE_RE.fullmatch(value) is not None


def validate_sandbox_image(value: str, *, allow_dev_tag: bool) -> None:
    """Validate an ``AF_SANDBOX_IMAGE`` reference (Spec §12).

    Digest references are always accepted. The dev-allow switch admits ONLY a
    syntactically valid bare tag/reference (``is_valid_dev_reference``) -- it
    is NOT a blanket bypass (Spec §12 round-2 R2-4): empty values,
    whitespace/control characters, wrong digest lengths, uppercase digests
    and arbitrary garbage are ALWAYS rejected, and anything digest-shaped but
    not an anchored-lowercase-64hex digest reference is rejected EVEN UNDER
    the switch. Raises ``ValueError`` otherwise; never falls back silently to
    ``latest``.
    """
    if not isinstance(value, str) or not value.strip():
        raise ValueError(
            "AF_SANDBOX_IMAGE must be a non-empty image reference; got %r. "
            "There is no implicit default and no silent fallback to 'latest' "
            "(Spec §12)." % (value,)
        )
    if is_digest_reference(value):
        return
    if "@" in value:
        raise ValueError(
            "AF_SANDBOX_IMAGE %r is digest-shaped but is NOT a valid anchored "
            "sha256:<64 lowercase hex> digest reference; such values are "
            "rejected EVEN UNDER the dev-allow switch (Spec §12 R2-4)."
            % (value,)
        )
    if allow_dev_tag and is_valid_dev_reference(value):
        return
    raise ValueError(
        "AF_SANDBOX_IMAGE must be a sha256 digest reference "
        "(e.g. repo/name@sha256:<64hex>); got bare/undigested reference %r. "
        "Set AF_SANDBOX_IMAGE_ALLOW_DEV_TAG=true (or 1) to permit a development "
        "tag. Spec §12: production requires a digest reference and must never "
        "silently fall back to 'latest'." % (value,)
    )


# --- AF_SANDBOX_IMAGE_VERIFY_MODE (260814 scheduler-03, Spec §14.2) ----------
# Single-machine default mode: AF_SANDBOX_IMAGE must be a LOCAL immutable
# Image ID (``sha256:<64 lowercase hex>``, no repository prefix). The service
# refuses to start unless the configured ID exists on the host (verified via
# the mounted Docker socket at startup, see runtime_image_verify.py). A mutable
# tag is NEVER accepted in this mode -- there is no dev-allow escape, because
# local-image-id IS the officially supported single-machine mode.
#
# ``strict-release`` keeps the pre-existing Spec §12 digest-reference policy
# (including the independent AF_SANDBOX_IMAGE_ALLOW_DEV_TAG switch) for the
# future registry-based release chain. The two modes are independent: enabling
# strict-release must not silently re-enable tag acceptance in local mode and
# vice versa.
_VERIFY_MODE_LOCAL_IMAGE_ID = "local-image-id"
_VERIFY_MODE_STRICT_RELEASE = "strict-release"
_VERIFY_MODES = frozenset({_VERIFY_MODE_LOCAL_IMAGE_ID, _VERIFY_MODE_STRICT_RELEASE})

# A local Docker Image ID is EXACTLY ``sha256:`` + 64 lowercase hex chars.
# ``docker image inspect`` on the host returns this form; nothing shorter,
# longer, uppercase or repo-prefixed is a local Image ID.
_LOCAL_IMAGE_ID_RE = re.compile(r"sha256:[0-9a-f]{64}")


def validate_local_image_id(value: str) -> None:
    """Validate an ``AF_SANDBOX_IMAGE`` value in local-image-id mode.

    Only a complete local Image ID (``sha256:<64 lowercase hex>``) is
    accepted. Registry digest references (``repo@sha256:...``), bare tags and
    everything else are rejected -- in this mode the value must BE the local
    ID, not something that resolves to one.
    """
    if not isinstance(value, str) or not value.strip():
        raise ValueError(
            "AF_SANDBOX_IMAGE must be a local Image ID "
            "(sha256:<64 lowercase hex>) in local-image-id mode; got %r. "
            "There is no implicit default and no tag fallback." % (value,)
        )
    if _LOCAL_IMAGE_ID_RE.fullmatch(value):
        return
    if value.startswith("sha256:") or "@sha256:" in value:
        raise ValueError(
            "AF_SANDBOX_IMAGE %r is not a valid local Image ID: local-image-id "
            "mode requires exactly sha256:<64 lowercase hex> with no "
            "repository prefix. Registry digest references belong to "
            "strict-release mode (AF_SANDBOX_IMAGE_VERIFY_MODE=strict-release)."
            % (value,)
        )
    raise ValueError(
        "AF_SANDBOX_IMAGE %r is not a local Image ID and not a digest "
        "reference: local-image-id mode requires sha256:<64 lowercase hex>. "
        "Bare tags are never accepted in this mode." % (value,)
    )


def reject_root_container_user(user: str) -> None:
    """Reject any docker ``user[:group]`` spelling that still means root.

    260818 non-root simplification + grace review: docker accepts
    ``user[:group]`` where each side may be a name OR a numeric id, so the
    check must parse both sides independently — ``root:10001`` (uid 0) and
    ``alphafrog-sandbox:root`` (gid 0) are legal docker spellings that
    still produce root.  Rejected fail-fast: name ``root`` on either side
    (case-insensitive), numeric ``0`` on either side, empty fields, extra
    colons, or any other malformed shape.

    Public because app.security.container_copy reuses this exact parser for the
    runtime root-exec guard — one grammar, no drift between the startup
    config check and the runtime check (grace round-3 MUST-FIX 2).
    """

    def _reject_field(field: str, kind: str) -> None:
        if field == "":
            raise ValueError(
                f"AF_SANDBOX_CHILD_USER has an empty {kind} field: the "
                "sandbox container user must be a username or uid:gid pair"
            )
        if field.lower() == "root":
            raise ValueError(
                f"AF_SANDBOX_CHILD_USER must not name root as the {kind}: "
                "the sandbox container is always created as an unprivileged "
                "user"
            )
        if field.isdigit() and int(field) == 0:
            raise ValueError(
                f"AF_SANDBOX_CHILD_USER must not have a zero {kind}: the "
                "sandbox container is always created as an unprivileged user"
            )

    parts = user.split(":")
    if len(parts) > 2:
        raise ValueError(
            "AF_SANDBOX_CHILD_USER must be 'user' or 'user:group' — extra "
            "colons are malformed"
        )
    _reject_field(parts[0], "user")
    if len(parts) == 2:
        _reject_field(parts[1], "group")


DEFAULT_FILE_CHUNK_BYTES = 1048576
DEFAULT_SKILL_ROOT = "/data/agent_skills"
DEFAULT_INPUT_ROOTS = (
    "agent_datasets=/data/agent_datasets,"
    "database_fetched=/data/database_fetched,"
    "manifests=/data/manifests"
)
DEFAULT_FILE_HOLDER_TTL_SECONDS = 120.0

FILE_CHUNK_BYTES_ENV = "AF_SANDBOX_FILE_CHUNK_BYTES"
SKILL_ROOT_ENV = "AF_SANDBOX_SKILL_ROOT"
INPUT_ROOTS_ENV = "AF_SANDBOX_INPUT_ROOTS"
FILE_STAGING_ROOT_ENV = "AF_SANDBOX_FILE_STAGING_ROOT"


def parse_input_roots(raw: str | None) -> dict[str, Path]:
    """解析 AF_SANDBOX_INPUT_ROOTS：逗号分隔的「根名=宿主机目录」。

    未设置（None）时用默认映射；显式空串表示没有任何只读输入根。空项忽略；
    根名或路径为空、根名重复、根名含路径分隔符都是配置错误（启动时失败关闭）。
    """
    text = DEFAULT_INPUT_ROOTS if raw is None else raw
    roots: dict[str, Path] = {}
    for item in text.split(","):
        entry = item.strip()
        if not entry:
            continue
        name, sep, path_text = entry.partition("=")
        name = name.strip()
        path_text = path_text.strip()
        if not sep or not name or not path_text:
            raise ValueError(
                f"{INPUT_ROOTS_ENV} entry must be '<name>=<path>': {entry!r}"
            )
        if "/" in name or "\\" in name or name in (".", ".."):
            raise ValueError(f"{INPUT_ROOTS_ENV} root name is invalid: {name!r}")
        if name in roots:
            raise ValueError(f"{INPUT_ROOTS_ENV} root name is duplicated: {name!r}")
        roots[name] = Path(path_text).expanduser().resolve()
    return roots


DEFAULT_INPUT_ROOT_PATHS: dict[str, Path] = parse_input_roots(DEFAULT_INPUT_ROOTS)


@dataclass(frozen=True)
class SandboxConfig:
    data_dir: Path
    max_concurrency: int
    execution_timeout_seconds: float
    memory_limit: str
    memswap_limit: str
    docker_backend: str
    workdir: str
    log_level: str
    sandbox_image: str
    skip_environment_setup: bool
    preinstalled_libraries: frozenset[str]
    # Per-container concurrency: how many Python tasks may execute concurrently
    # inside a single container. Default 5; set to 1 for the legacy serial
    # behavior. Values >1 require compat_input_path_enabled=False (global symlink
    # would otherwise collide across concurrent tasks).
    container_max_concurrency: int
    workspace_root: str
    compat_input_path_enabled: bool
    standard_memory_limit_bytes: int = 512 * 1024 * 1024
    heavy_memory_limit_bytes: int = 1536 * 1024 * 1024
    queue_wait_timeout_seconds: float = 30.0
    # Read-back metadata for GET /health only: "env" when
    # AF_SANDBOX_QUEUE_WAIT_TIMEOUT was present at startup, "default"
    # otherwise. Purely informational — no execution logic branches on it.
    queue_wait_timeout_source: str = "default"
    usage_sampling_interval_millis: int = 200
    # D13 (26Q3): bounded acceptance queue. create rejects with HTTP 503
    # when the queue already holds queue_max_size waiting tasks, making
    # capacity exhaustion machine-observable (frozen D13 category
    # OVERLOADED_OR_UNAVAILABLE). The post-acceptance queue-wait timeout
    # (queue_wait_timeout_seconds) remains a 200-data terminal outcome.
    queue_max_size: int = 128
    # D13 (26Q3, Cindy 91490076 MUST-FIX 3 execution-entry side): hard
    # per-task timeout ceiling enforced at the execution entry. The value is
    # aligned with the Gateway-side platform max key
    # `sandbox.service.max-task-timeout-millis` (default 30min = 1800s,
    # ccmax ac601ddd); release config must lock both ends to the same value
    # to avoid runtime drift (Cindy 8e21955c). Rejection threshold is
    # `effective > max` — the Gateway long-read margin is NOT part of the
    # business limit (Cindy 6a6e6158). 请求里的 timeout_seconds 与补进来的
    # 配置默认值都受这条上限约束（请求体只有秒一个
    # 超时字段，毫秒只在网关侧与发布绑定层存在）；请求不带 timeout_seconds
    # 的任务在 create 时冻结成 execution_timeout_seconds，同样受上限约束
    # (codex 5457b713 MUST-FIX 2)。The ceiling
    # itself must be finite: load_config rejects inf/nan/<=0 (codex
    # 5457b713). Release binding uses the canonical companion key
    # AF_SANDBOX_MAX_TASK_TIMEOUT_MILLIS with fail-fast equivalence
    # checking in load_config (codex 5457b713 MUST-FIX 1).
    max_task_timeout_seconds: float = 1800.0
    # D14 (Q-14): production refuses create without operation_id by default.
    # Set AF_SANDBOX_ALLOW_CREATE_WITHOUT_OPERATION_ID=true only for explicitly
    # annotated non-production fixtures (no global capacity admission, no
    # idempotent recovery — must not be pointed at production clients).
    allow_create_without_operation_id: bool = False
    # MethodSpec V5 sandbox output limits (Spec §7.2 / contract §13).
    # Application defaults; the dynamic (Nacos) layer may only lower these or
    # clamp them down to HARD_OUTPUT_LIMIT_CEILINGS, never raise them.
    stdout_max_bytes: int = DEFAULT_OUTPUT_LIMITS["stdoutMaxBytes"]
    stderr_max_bytes: int = DEFAULT_OUTPUT_LIMITS["stderrMaxBytes"]
    record_channel_max_bytes: int = DEFAULT_OUTPUT_LIMITS["recordChannelMaxBytes"]
    record_channel_max_records: int = DEFAULT_OUTPUT_LIMITS["recordChannelMaxRecords"]
    # 260814 scheduler-03: which image reference policy validates and pins
    # sandbox_image at startup: local-image-id (default, single machine) or
    # strict-release (registry digest chain, Spec §12).
    verify_mode: str = _VERIFY_MODE_LOCAL_IMAGE_ID
    # 260817 non-root simplification: the sandbox container is CREATED as
    # this user (docker --user semantics; "alphafrog-sandbox" = uid 10000/
    # gid 10001 baked into the runtime image). Everything inside the
    # container — wrapper and user code alike — runs with this single
    # unprivileged identity; there is no in-container privilege drop.
    # load_config always passes the AF_SANDBOX_CHILD_USER-derived value
    # explicitly; the default only exists so test constructors stay small.
    container_user: str = "alphafrog-sandbox"
    # 容器网络策略开关（AF_SANDBOX_CONTAINER_NETWORK_DISABLED，默认关闭、保持现状）：
    # 打开后每个任务容器都创建成断网容器（docker 的 NetworkDisabled）。
    # 本轮只预留封装，启用留给后续安全专项（先定「运行期动态安装依赖」类任务如何联网）。
    container_network_disabled: bool = False
    # Optional cross-check (local-image-id mode only): a mutable tag that must
    # currently resolve to the SAME local Image ID at startup. Resolution
    # happens exactly once; task creation never re-resolves it.
    image_tag_check: str = ""
    # Persistent workspace feature (default off). The switch only controls
    # CREATING workspaces for Runs that have none; Runs whose workspace
    # already exists in the state document keep being served (execution
    # and deletion included) after the switch is turned off.
    persistent_workspace_enabled: bool = False
    # Trusted host-side root that the deployment mounts into the service
    # container at the SAME absolute path; per-workspace user directories
    # live directly under it, separate from the per-task control
    # directories. Stored in NORMALIZED (resolved) form.
    persistent_workspace_root: Path = Path("/sandbox/persistent_workspaces")
    # Deployment identity carried on every task container's labels so the
    # sweep and the delete flow only ever touch containers THIS deployment
    # started. A real deployment must set it explicitly when the workspace
    # feature is on; "stable" is a placeholder for feature-off deployments
    # unless AF_SANDBOX_PERSISTENT_WORKSPACE_ALLOW_STABLE is on.
    deployment_id: str = "stable"
    # When the persistent workspace feature is on, allow AF_DEPLOYMENT_ID to
    # stay at the "stable" placeholder. Default off: shared hosts and lanes
    # still reject that placeholder so sweep labels cannot collide. A
    # single-tenant host that already injects AF_DEPLOYMENT_ID=stable turns
    # this on explicitly.
    persistent_workspace_allow_stable: bool = False
    # --- PostgreSQL 存储包配置 ---
    # 命名暂定：AF_SANDBOX_STORE_* 这组环境变量的最终命名规范由需求 04 统一
    # 制定，规范确认后再整体改名，改动只发生在本文件。
    # libpq 连接串（例如 postgresql://user@127.0.0.1:5432/af_sandbox）。
    # 允许为空：导入配置时绝不连接数据库；为空时存储包实例不构造，
    # lifespan 启动阶段快速失败并给出中文报错。
    store_dsn: str = ""
    # 租约到期时长（秒）：运行中任务超过该时长没有续租，由到期扫描记为失败。
    store_lease_seconds: float = 90.0
    # 续租间隔（秒）：必须小于租约时长，否则正常运行中就会被误判失联。
    store_lease_renew_seconds: float = 30.0
    # 历史数据保留天数：终态任务与已删除的工作区行满该天数后由每日清理删除。
    store_retention_days: int = 30
    # 本实例身份（写进租约的持有实例字段）。默认「主机名-8 位随机串」，
    # 每次进程启动都是新身份——租约按进程生命周期计算，同机重启后旧进程
    # 名下的租约自然过期，不会把新进程误认成旧实例。环境变量主要给测试
    # 固定身份用。
    store_instance_id: str = ""
    # --- 平台 01 子项 A：受控单文件接口（V1.8）---
    # 分块读写单块字节上限（AF_SANDBOX_FILE_CHUNK_BYTES，默认 1 MiB）。
    # 单文件与工作区总量上限不在这里配置：统一取 CloudSettings.upload_max_bytes
    # （AF_SANDBOX_ALIYUN_UPLOAD_MAX_BYTES，默认 30 MiB），不新增文件上限变量。
    file_chunk_bytes: int = DEFAULT_FILE_CHUNK_BYTES
    # 只读技能根（AF_SANDBOX_SKILL_ROOT，默认 /data/agent_skills）。显式设成
    # 空串表示未配置（GetSkillCatalogDigest 返回 configured=false，读技能根返回不存在）。
    skill_root: Path | None = Path(DEFAULT_SKILL_ROOT)
    # 只读输入根映射：根名 -> 宿主机目录（AF_SANDBOX_INPUT_ROOTS，默认
    # agent_datasets=/data/agent_datasets,database_fetched=/data/database_fetched,manifests=/data/manifests）。
    input_roots: dict[str, Path] = field(
        default_factory=lambda: dict(DEFAULT_INPUT_ROOT_PATHS)
    )
    # 服务端私有暂存根（AF_SANDBOX_FILE_STAGING_ROOT），默认
    # <persistent_workspace_root>/.file-staging——位于持久工作区根目录之下、
    # 与各 <workspace_id> 目录同级，与工作区同一文件系统以保证 os.replace 原子提交。
    file_staging_root: Path | None = None
    # 文件写操作占用租约时长（秒），WriteChunk 续租刷新（默认 120）。
    file_holder_ttl_seconds: float = DEFAULT_FILE_HOLDER_TTL_SECONDS

    def __post_init__(self) -> None:
        if self.file_staging_root is None:
            # 默认暂存根在持久工作区根之下、与各工作区目录同级（N-S-23）。
            object.__setattr__(
                self,
                "file_staging_root",
                self.persistent_workspace_root / ".file-staging",
            )


# Canonical release timeout key is AF_SANDBOX_MAX_TASK_TIMEOUT_MILLIS
# (same substitution source as the Gateway key
# sandbox.service.max-task-timeout-millis). The seconds env is still
# accepted when present, so a mismatch with millis fails startup.
MAX_TASK_TIMEOUT_SECONDS_ENV = "AF_SANDBOX_MAX_TASK_TIMEOUT_SECONDS"
MAX_TASK_TIMEOUT_MILLIS_ENV = "AF_SANDBOX_MAX_TASK_TIMEOUT_MILLIS"
DEFAULT_MAX_TASK_TIMEOUT_SECONDS = "1800"


def validate_max_task_timeout_binding(
    seconds_raw: str | None,
    millis_raw: str | None,
) -> float:
    """Validate the timeout binding and return the ceiling in seconds.

    Canonical release key is ``AF_SANDBOX_MAX_TASK_TIMEOUT_MILLIS``. When
    only millis is set, convert it to seconds; do not fill missing seconds
    with 1800 and then lock millis to 1800000. When both keys are present
    they must be finite, positive and satisfy ``millis == seconds * 1000``.
    When neither is set, the code default 1800 seconds is used as the ceiling.
    """
    seconds_present = seconds_raw is not None and bool(seconds_raw.strip())
    millis_present = millis_raw is not None and bool(millis_raw.strip())

    if millis_present and not seconds_present:
        millis_dec = _parse_positive_decimal(millis_raw, MAX_TASK_TIMEOUT_MILLIS_ENV)
        return float(millis_dec / 1000)

    if seconds_present and not millis_present:
        seconds_dec = _parse_positive_decimal(seconds_raw, MAX_TASK_TIMEOUT_SECONDS_ENV)
        return float(seconds_dec)

    if seconds_present and millis_present:
        seconds_dec = _parse_positive_decimal(seconds_raw, MAX_TASK_TIMEOUT_SECONDS_ENV)
        millis_dec = _parse_positive_decimal(millis_raw, MAX_TASK_TIMEOUT_MILLIS_ENV)
        if millis_dec != seconds_dec * 1000:
            raise ValueError(
                "release timeout binding mismatch: "
                f"{MAX_TASK_TIMEOUT_MILLIS_ENV}={millis_raw!r} must equal "
                f"{MAX_TASK_TIMEOUT_SECONDS_ENV}={seconds_raw!r} * 1000 "
                f"(expected {seconds_dec * 1000})"
            )
        return float(seconds_dec)

    return float(Decimal(DEFAULT_MAX_TASK_TIMEOUT_SECONDS))


def _parse_positive_decimal(raw: str, env_name: str) -> Decimal:
    try:
        parsed = Decimal(raw.strip())
    except InvalidOperation as error:
        raise ValueError(f"{env_name} must be a number; got {raw!r}") from error
    value = float(parsed)
    if not parsed.is_finite() or not math.isfinite(value) or parsed <= 0:
        raise ValueError(
            f"{env_name} must be a finite positive number; got {raw!r}"
        )
    return parsed


def load_config() -> SandboxConfig:
    data_dir = Path(os.getenv("AF_SANDBOX_DATA_DIR", "data/agent_datasets"))
    max_concurrency = int(os.getenv("AF_SANDBOX_MAX_CONCURRENCY", "2"))
    execution_timeout = float(os.getenv("AF_SANDBOX_EXECUTION_TIMEOUT", "5"))
    memory_limit = os.getenv("AF_SANDBOX_MEMORY", "512m")
    memswap_limit = os.getenv("AF_SANDBOX_MEMSWAP", "512m")
    docker_backend = os.getenv("AF_SANDBOX_BACKEND", "docker")
    workdir = os.getenv("AF_SANDBOX_WORKDIR", "/sandbox")
    log_level = os.getenv("AF_SANDBOX_LOG_LEVEL", "INFO")
    # 260817 non-root simplification: container-level unprivileged user
    # (docker --user). Accepts a username or uid:gid pair, resolved by the
    # container runtime against the runtime image's passwd database.
    container_user = os.getenv("AF_SANDBOX_CHILD_USER", "alphafrog-sandbox").strip()
    if not container_user:
        raise ValueError(
            "AF_SANDBOX_CHILD_USER must not be empty: the sandbox container "
            "is always created as this unprivileged user (set it to "
            "'alphafrog-sandbox' or a uid:gid pair, or unset it for the "
            "default)"
        )
    reject_root_container_user(container_user)
    container_network_disabled = _parse_bool(
        os.getenv("AF_SANDBOX_CONTAINER_NETWORK_DISABLED"), default=False
    )
    # Spec §12: AF_SANDBOX_IMAGE has NO implicit default (the pre-§12 silent
    # fallback to "alphafrog-sandbox-runtime:latest" is removed).
    # 260814 scheduler-03: which reference grammar applies is selected by
    # AF_SANDBOX_IMAGE_VERIFY_MODE -- local-image-id (default) requires a bare
    # local Image ID; strict-release keeps the Spec §12 digest-reference policy
    # (with the independent AF_SANDBOX_IMAGE_ALLOW_DEV_TAG dev switch).
    sandbox_image = os.getenv("AF_SANDBOX_IMAGE", "").strip()
    verify_mode = (
        os.getenv("AF_SANDBOX_IMAGE_VERIFY_MODE", _VERIFY_MODE_LOCAL_IMAGE_ID)
        .strip()
        .lower()
    )
    image_tag_check = os.getenv("AF_SANDBOX_IMAGE_TAG_CHECK", "").strip()
    sandbox_image_allow_dev_tag = (
        os.getenv("AF_SANDBOX_IMAGE_ALLOW_DEV_TAG", "").strip().lower()
        in _DEV_TAG_ALLOW_VALUES
    )
    if verify_mode not in _VERIFY_MODES:
        raise ValueError(
            "AF_SANDBOX_IMAGE_VERIFY_MODE must be one of %s; got %r."
            % (sorted(_VERIFY_MODES), verify_mode)
        )
    if not sandbox_image:
        raise ValueError(
            "AF_SANDBOX_IMAGE must be set explicitly; there is no implicit "
            "default and no silent fallback to 'latest' (Spec §12). "
            "local-image-id mode requires a local Image ID "
            "(sha256:<64 lowercase hex>); strict-release requires a sha256 "
            "digest reference, e.g. registry.example/alphafrog/runtime@sha256:<64hex>."
        )
    if verify_mode == _VERIFY_MODE_LOCAL_IMAGE_ID:
        validate_local_image_id(sandbox_image)
        if image_tag_check and not is_valid_dev_reference(image_tag_check):
            raise ValueError(
                "AF_SANDBOX_IMAGE_TAG_CHECK must be a valid bare tag/reference "
                "(e.g. alphafrog-sandbox-runtime:latest); got %r."
                % (image_tag_check,)
            )
    else:
        validate_sandbox_image(sandbox_image, allow_dev_tag=sandbox_image_allow_dev_tag)
        if image_tag_check:
            raise ValueError(
                "AF_SANDBOX_IMAGE_TAG_CHECK is only supported in "
                "local-image-id mode; remove it or switch "
                "AF_SANDBOX_IMAGE_VERIFY_MODE. strict-release has its own "
                "digest verification chain (Spec §12) and does not resolve "
                "mutable tags."
            )
    skip_environment_setup = _parse_bool(os.getenv("AF_SANDBOX_SKIP_ENVIRONMENT_SETUP"), default=True)
    preinstalled_libraries = frozenset(
        _normalize_preinstalled_library(item)
        for item in os.getenv(
            "AF_SANDBOX_PREINSTALLED_LIBRARIES",
            "numpy,pandas,matplotlib,scipy,duckdb",
        ).split(",")
        if item.strip()
    )
    container_max_concurrency = int(os.getenv("AF_SANDBOX_CONTAINER_MAX_CONCURRENCY", "1"))
    if container_max_concurrency < 1:
        raise ValueError(
            f"Invalid container_max_concurrency ({container_max_concurrency}): must be >= 1."
        )
    workspace_root = os.getenv("AF_SANDBOX_WORKSPACE_ROOT", "/sandbox/runs")
    compat_input_path_enabled = _parse_bool(os.getenv("AF_SANDBOX_COMPAT_INPUT_PATH"), default=True)
    standard_memory_limit_bytes = int(os.getenv("AF_SANDBOX_STANDARD_MEMORY_BYTES", str(512 * 1024 * 1024)))
    heavy_memory_limit_bytes = int(os.getenv("AF_SANDBOX_HEAVY_MEMORY_BYTES", str(1536 * 1024 * 1024)))
    # The queue-wait timeout is frozen at startup either way; the source tag
    # only records whether the env variable was present, for /health read-back.
    queue_wait_timeout_env = os.getenv("AF_SANDBOX_QUEUE_WAIT_TIMEOUT")
    queue_wait_timeout_seconds = (
        float(queue_wait_timeout_env) if queue_wait_timeout_env is not None else 30.0
    )
    queue_wait_timeout_source = "env" if queue_wait_timeout_env is not None else "default"
    usage_sampling_interval_millis = int(os.getenv("AF_SANDBOX_USAGE_SAMPLE_MILLIS", "200"))
    queue_max_size = int(os.getenv("AF_SANDBOX_QUEUE_MAX_SIZE", "128"))
    # D14 (Q-14): default false = production refuse create without operation_id.
    # Explicit true only for annotated non-production fixtures.
    allow_create_without_operation_id = _parse_bool(
        os.getenv("AF_SANDBOX_ALLOW_CREATE_WITHOUT_OPERATION_ID"),
        default=False,
    )
    # D13 (26Q3, codex 5457b713): finite/positive ceiling + canonical
    # companion equivalence (MUST-FIX 1/2) are validated in the shared seam.
    max_task_timeout_seconds = validate_max_task_timeout_binding(
        os.getenv(MAX_TASK_TIMEOUT_SECONDS_ENV),
        os.getenv(MAX_TASK_TIMEOUT_MILLIS_ENV),
    )
    # Persistent workspace feature: default off. The root is a host-side
    # absolute directory the deployment mounts into the service container
    # at the same path; it must be explicit, absolute and distinct from the
    # control tree whenever the feature is on, and is always stored
    # normalized. The deployment identity distinguishes THIS deployment's
    # containers on a shared Docker host; with the feature on it must be
    # explicitly provided (never the "stable" placeholder), because the
    # sweep and delete flows stop/remove containers from it.
    persistent_workspace_enabled = _parse_bool(
        os.getenv("AF_SANDBOX_PERSISTENT_WORKSPACE_ENABLED"), default=False
    )
    persistent_workspace_allow_stable = _parse_bool(
        os.getenv("AF_SANDBOX_PERSISTENT_WORKSPACE_ALLOW_STABLE"), default=False
    )
    persistent_workspace_root_env = os.getenv("AF_SANDBOX_PERSISTENT_WORKSPACE_ROOT")
    if persistent_workspace_enabled:
        # The root is a deployment decision, never a fallback: with the
        # feature on, the variable itself must be present and non-blank
        # before any path validation runs, so a deployment that forgot to
        # set it fails startup instead of silently using a default
        # location it never mounted.
        if persistent_workspace_root_env is None or not persistent_workspace_root_env.strip():
            raise ValueError(
                "AF_SANDBOX_PERSISTENT_WORKSPACE_ROOT must be explicitly set"
                " to a non-empty value when the persistent workspace feature"
                " is enabled; there is no default location because each"
                " deployment must choose and mount the host directory itself"
            )
        root_candidate = persistent_workspace_root_env
        if root_candidate != root_candidate.strip():
            # The deployment mount substitutes this value VERBATIM into the
            # volume spec, so the service may not silently normalize it:
            # storing a stripped copy while the host mount keeps the padded
            # text would split the service root and the mounted directory
            # apart. Reject and let the deployment fix the value.
            raise ValueError(
                "AF_SANDBOX_PERSISTENT_WORKSPACE_ROOT must not carry leading"
                " or trailing whitespace when the persistent workspace"
                " feature is enabled; the compose volume mount uses the"
                " value verbatim, so any padding would make the service"
                " root and the mounted directory diverge"
            )
        if not Path(root_candidate).is_absolute():
            raise ValueError(
                "AF_SANDBOX_PERSISTENT_WORKSPACE_ROOT must be a non-empty"
                " absolute host path when the persistent workspace feature"
                " is enabled (relative paths resolve differently inside the"
                " service container and on the Docker host)"
            )
        persistent_workspace_root_raw = root_candidate
    else:
        persistent_workspace_root_raw = (
            persistent_workspace_root_env
            if persistent_workspace_root_env is not None
            else "/sandbox/persistent_workspaces"
        )
    persistent_workspace_root = Path(persistent_workspace_root_raw).expanduser().resolve()
    deployment_env = os.getenv("AF_DEPLOYMENT_ID")
    deployment_id = (deployment_env or "").strip() or "stable"
    placeholder_identity = (
        deployment_env is None or not deployment_id or deployment_id == "stable"
    )
    if (
        persistent_workspace_enabled
        and placeholder_identity
        and not persistent_workspace_allow_stable
    ):
        raise ValueError(
            "AF_DEPLOYMENT_ID must be explicitly set to a real deployment"
            " identity (non-blank, not the 'stable' placeholder) when the"
            " persistent workspace feature is enabled; container sweep and"
            " delete decisions rely on it. Set"
            " AF_SANDBOX_PERSISTENT_WORKSPACE_ALLOW_STABLE=true only on a"
            " host that already uses AF_DEPLOYMENT_ID=stable as its real"
            " identity."
        )

    # --- 平台 01 子项 A：受控单文件接口配置 ---
    raw_chunk_bytes = os.getenv(FILE_CHUNK_BYTES_ENV)
    if raw_chunk_bytes is None or not raw_chunk_bytes.strip():
        file_chunk_bytes = DEFAULT_FILE_CHUNK_BYTES
    else:
        try:
            file_chunk_bytes = int(raw_chunk_bytes.strip())
        except ValueError:
            raise ValueError(
                f"{FILE_CHUNK_BYTES_ENV} must be an integer; got {raw_chunk_bytes!r}"
            ) from None
        if file_chunk_bytes < 4:
            raise ValueError(
                f"{FILE_CHUNK_BYTES_ENV} must be >= 4; got {file_chunk_bytes}"
            )
    skill_root_env = os.getenv(SKILL_ROOT_ENV)
    if skill_root_env is None:
        skill_root = Path(DEFAULT_SKILL_ROOT)
    elif not skill_root_env.strip():
        # 显式空串表示未配置技能根。
        skill_root = None
    else:
        skill_root = Path(skill_root_env.strip()).expanduser().resolve()
    input_roots = parse_input_roots(os.getenv(INPUT_ROOTS_ENV))
    staging_root_env = os.getenv(FILE_STAGING_ROOT_ENV)
    if staging_root_env is None or not staging_root_env.strip():
        # 默认位于持久工作区根目录之下、与各 <workspace_id> 目录同级。
        file_staging_root = persistent_workspace_root / ".file-staging"
    else:
        file_staging_root = Path(staging_root_env.strip()).expanduser().resolve()

    # --- PostgreSQL 存储包配置（定稿口径，2026-12-03 认定）---
    # 配置项前缀沿用 AF_SANDBOX_STORE_*：需求 04 未下发前不空等，需求 04
    # 下发时以本前缀为既有基线衔接。
    # 连接串允许为空：导入配置阶段不连库，存储包实例由 main 在启动阶段
    # 构造，为空时 lifespan 快速失败。
    store_dsn = os.getenv("AF_SANDBOX_STORE_DSN", "").strip()
    if not store_dsn and os.getenv("AF_DB_MAIN_HOST", "").strip():
        # 没有单独的连接串时，按各服务共用的主库变量拼（与 docker-compose 里 Java 服务的
        # AF_DB_MAIN_* 同源）；make_conninfo 负责转义，密码里有特殊字符也不会拼坏。
        import psycopg.conninfo

        parts = {
            "host": os.getenv("AF_DB_MAIN_HOST", "").strip(),
            "port": os.getenv("AF_DB_MAIN_PORT", "5432").strip(),
            "dbname": os.getenv("AF_DB_MAIN_DATABASE", "").strip(),
            "user": os.getenv("AF_DB_MAIN_USER", "").strip(),
            "password": os.getenv("AF_DB_MAIN_PASSWORD", ""),
        }
        store_dsn = psycopg.conninfo.make_conninfo(**{k: v for k, v in parts.items() if v})
    store_lease_seconds = float(os.getenv("AF_SANDBOX_STORE_LEASE_SECONDS", "90"))
    store_lease_renew_seconds = float(
        os.getenv("AF_SANDBOX_STORE_LEASE_RENEW_SECONDS", "30")
    )
    store_retention_days = int(os.getenv("AF_SANDBOX_STORE_RETENTION_DAYS", "30"))
    # 排队等待上限沿用现有 AF_SANDBOX_QUEUE_WAIT_TIMEOUT（单一事实来源），
    # 存储包的排队超时扫描用同一个值。
    # 实例身份：默认「主机名-本次启动随机 8 位」。每次调用 load_config（即每次
    # 进程启动）都生成新身份；不取自进程号，避免同机重启后进程号复用认错实例。
    store_instance_id = (
        os.getenv("AF_SANDBOX_INSTANCE_ID", "").strip()
        or f"{socket.gethostname()}-{uuid.uuid4().hex[:8]}"
    )

    # Config validation
    if standard_memory_limit_bytes <= 0 or heavy_memory_limit_bytes <= standard_memory_limit_bytes:
        raise ValueError("Sandbox memory limits must be positive and HEAVY must exceed STANDARD")
    if queue_wait_timeout_seconds <= 0:
        raise ValueError("AF_SANDBOX_QUEUE_WAIT_TIMEOUT must be positive")
    if usage_sampling_interval_millis <= 0:
        raise ValueError("AF_SANDBOX_USAGE_SAMPLE_MILLIS must be positive")
    if queue_max_size < 1:
        raise ValueError("AF_SANDBOX_QUEUE_MAX_SIZE must be >= 1")
    # 租约与保留期配置快速失败：租约时长和续租间隔必须是正数，且续租间隔
    # 必须小于租约时长（否则正常运行中就会被到期扫描误判失联）；保留期至少
    # 一天。连接串的“必填”校验放在启动阶段（lifespan），这里允许为空。
    if store_lease_seconds <= 0 or store_lease_renew_seconds <= 0:
        raise ValueError(
            "AF_SANDBOX_STORE_LEASE_SECONDS and"
            " AF_SANDBOX_STORE_LEASE_RENEW_SECONDS must be positive"
        )
    if store_lease_renew_seconds >= store_lease_seconds:
        raise ValueError(
            f"AF_SANDBOX_STORE_LEASE_RENEW_SECONDS ({store_lease_renew_seconds})"
            " must be shorter than AF_SANDBOX_STORE_LEASE_SECONDS"
            f" ({store_lease_seconds}); otherwise running tasks would be"
            " declared lost between renewals"
        )
    if store_retention_days < 1:
        raise ValueError("AF_SANDBOX_STORE_RETENTION_DAYS must be >= 1")
    if persistent_workspace_enabled:
        control_root = Path(workdir).expanduser().resolve()
        if (
            persistent_workspace_root == control_root
            or persistent_workspace_root == control_root / "runs"
            or control_root in persistent_workspace_root.parents
        ):
            raise ValueError(
                "AF_SANDBOX_PERSISTENT_WORKSPACE_ROOT must not equal or sit"
                " inside the control directory tree; pick a dedicated root"
                " (compared on normalized paths)."
            )
    # D13 (26Q3, codex 5457b713 MUST-FIX 2): execution_timeout_seconds is
    # the FINAL effective timeout for tasks created with both timeout fields
    # absent (frozen at create time, see main.create_task). It must
    # therefore be finite, positive and within the hard ceiling; a
    # configured default above the ceiling is a startup-time contradiction,
    # not a per-request discovery.
    if not math.isfinite(execution_timeout) or execution_timeout <= 0:
        raise ValueError(
            "AF_SANDBOX_EXECUTION_TIMEOUT must be a finite positive number"
        )
    if execution_timeout > max_task_timeout_seconds:
        raise ValueError(
            f"AF_SANDBOX_EXECUTION_TIMEOUT ({execution_timeout}) must not exceed "
            f"{MAX_TASK_TIMEOUT_SECONDS_ENV} ({max_task_timeout_seconds}): the "
            "configured default execution timeout is the final effective timeout "
            "for tasks created without an explicit timeout."
        )
    if container_max_concurrency > 1 and compat_input_path_enabled:
        # The global /sandbox/input symlink would be overwritten by concurrent tasks.
        logger.warning(
            "container_max_concurrency=%s > 1 is incompatible with compat_input_path_enabled=True; "
            "disabling compat_input_path_enabled automatically.",
            container_max_concurrency,
        )
        compat_input_path_enabled = False
    return SandboxConfig(
        data_dir=data_dir,
        max_concurrency=max_concurrency,
        execution_timeout_seconds=execution_timeout,
        memory_limit=memory_limit,
        memswap_limit=memswap_limit,
        docker_backend=docker_backend,
        workdir=workdir,
        log_level=log_level,
        sandbox_image=sandbox_image,
        container_user=container_user,
        container_network_disabled=container_network_disabled,
        verify_mode=verify_mode,
        image_tag_check=image_tag_check,
        skip_environment_setup=skip_environment_setup,
        preinstalled_libraries=preinstalled_libraries,
        container_max_concurrency=container_max_concurrency,
        workspace_root=workspace_root,
        compat_input_path_enabled=compat_input_path_enabled,
        standard_memory_limit_bytes=standard_memory_limit_bytes,
        heavy_memory_limit_bytes=heavy_memory_limit_bytes,
        queue_wait_timeout_seconds=queue_wait_timeout_seconds,
        queue_wait_timeout_source=queue_wait_timeout_source,
        usage_sampling_interval_millis=usage_sampling_interval_millis,
        queue_max_size=queue_max_size,
        max_task_timeout_seconds=max_task_timeout_seconds,
        allow_create_without_operation_id=allow_create_without_operation_id,
        persistent_workspace_enabled=persistent_workspace_enabled,
        persistent_workspace_root=persistent_workspace_root,
        deployment_id=deployment_id,
        persistent_workspace_allow_stable=persistent_workspace_allow_stable,
        store_dsn=store_dsn,
        store_lease_seconds=store_lease_seconds,
        store_lease_renew_seconds=store_lease_renew_seconds,
        store_retention_days=store_retention_days,
        store_instance_id=store_instance_id,
        file_chunk_bytes=file_chunk_bytes,
        skill_root=skill_root,
        input_roots=input_roots,
        file_staging_root=file_staging_root,
    )


def _parse_bool(value: str | None, default: bool) -> bool:
    if value is None or value == "":
        return default
    return value.strip().lower() in {"1", "true", "yes", "y", "on"}


def _normalize_preinstalled_library(item: str) -> str:
    """预装库名归一：PEP 503 规则，与
    sandbox_runner 的请求库名归一共用同一实现（``-``/``_``/``.`` 等价再小写）。
    非法项（归一后为空）在启动配置阶段直接失败关闭。"""
    from .platform_manifest import normalize_package_name

    try:
        return normalize_package_name(item)
    except ValueError as exc:
        raise ValueError(
            "AF_SANDBOX_PREINSTALLED_LIBRARIES 含不可用的库名 %r：%s" % (item, exc)
        ) from exc
