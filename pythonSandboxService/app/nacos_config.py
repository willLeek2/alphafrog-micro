from __future__ import annotations

import hashlib
import json
import logging
import os
import threading
from dataclasses import dataclass, replace
from pathlib import Path
from typing import Callable, Mapping

from .config import HARD_OUTPUT_LIMIT_CEILINGS, OUTPUT_LIMIT_KEYS, SandboxConfig

logger = logging.getLogger(__name__)


# Verbatim dynamic keys accepted in python-sandbox.json / Nacos payloads
# (Spec §7.2, frozen contract §13).
KEY_CONTAINER_MAX_CONCURRENCY = "containerMaxConcurrency"
ARCHIVE_DYNAMIC_KEYS = frozenset({
    "archiveSoftLimitBytes",
    "archiveRejectLimitBytes",
    "archiveUnpackMaxBytes",
    "archiveMaxEntries",
    "workspaceVersionMaxCount",
    "archiveRetentionDays",
    "archiveSignedUrlTtlSeconds",
})
# 阿里云沙箱分流（平台 04 生产最小路径）的四个动态键。
# - executionBackend：总开关，"docker" 或 "aliyun"；只有 "aliyun" 时才继续看后面三项。
# - aliyunRolloutPercent：放量比例，0 到 100 的整数；按任务创建时的 operation_id 做稳定抽签。
# - aliyunRunIdAllowlist：运行编号允许名单；名单里的运行在抽签前就命中云端。
#   条目可以写成 "<runId>"（该运行的全部任务）或 "<runId>:"（同义）。
# - aliyunOperationAllowlist：操作编号允许名单，只给单元测试与人工验证用；
#   条目可以写成 "<operationId>"（精确）或 "<operationId>:"（前缀）。
KEY_EXECUTION_BACKEND = "executionBackend"
KEY_ALIYUN_ROLLOUT_PERCENT = "aliyunRolloutPercent"
KEY_ALIYUN_RUN_ID_ALLOWLIST = "aliyunRunIdAllowlist"
KEY_ALIYUN_OPERATION_ALLOWLIST = "aliyunOperationAllowlist"
CLOUD_ROUTING_KEYS = frozenset({
    KEY_EXECUTION_BACKEND,
    KEY_ALIYUN_ROLLOUT_PERCENT,
    KEY_ALIYUN_RUN_ID_ALLOWLIST,
    KEY_ALIYUN_OPERATION_ALLOWLIST,
})
EXECUTION_BACKENDS = ("docker", "aliyun")

KNOWN_DYNAMIC_KEYS = frozenset({
    KEY_CONTAINER_MAX_CONCURRENCY,
    *OUTPUT_LIMIT_KEYS,
    *ARCHIVE_DYNAMIC_KEYS,
    *CLOUD_ROUTING_KEYS,
})

DEFAULT_ARCHIVE_LIMITS: dict[str, int] = {
    "archiveSoftLimitBytes": 1 << 30,
    "archiveRejectLimitBytes": 2 << 30,
    "archiveUnpackMaxBytes": 4 << 30,
    "archiveMaxEntries": 10000,
    "workspaceVersionMaxCount": 3,
    "archiveRetentionDays": 30,
    "archiveSignedUrlTtlSeconds": 900,
}

_ARCHIVE_FIELD_BY_KEY: dict[str, str] = {
    "archiveSoftLimitBytes": "archive_soft_limit_bytes",
    "archiveRejectLimitBytes": "archive_reject_limit_bytes",
    "archiveUnpackMaxBytes": "archive_unpack_max_bytes",
    "archiveMaxEntries": "archive_max_entries",
    "workspaceVersionMaxCount": "workspace_version_max_count",
    "archiveRetentionDays": "archive_retention_days",
    "archiveSignedUrlTtlSeconds": "archive_signed_url_ttl_seconds",
}

# Source revision of the effective dynamic config before any Nacos payload has
# been applied (contract §13: the task snapshot fixes the source revision).
STATIC_DEFAULT_SOURCE_REVISION = "static-default"

# JSON key -> _DynamicConfigSnapshot field for the four output limits.
_LIMIT_FIELD_BY_KEY: dict[str, str] = {
    "stdoutMaxBytes": "stdout_max_bytes",
    "stderrMaxBytes": "stderr_max_bytes",
    "recordChannelMaxBytes": "record_channel_max_bytes",
    "recordChannelMaxRecords": "record_channel_max_records",
}


@dataclass(frozen=True)
class _DynamicConfigSnapshot:
    """Complete, immutable last-known-good dynamic config state.

    One instance holds every dynamically tunable value plus the source
    revision. Updates build a new instance and swap it atomically under
    ``DynamicSandboxConfig._lock``, so readers never observe a half-applied
    config. Instances are never mutated after creation; handed-out snapshots
    (``output_limits_snapshot()``) are fresh plain dicts of immutable values.
    """

    container_max_concurrency: int
    stdout_max_bytes: int
    stderr_max_bytes: int
    record_channel_max_bytes: int
    record_channel_max_records: int
    archive_soft_limit_bytes: int
    archive_reject_limit_bytes: int
    archive_unpack_max_bytes: int
    archive_max_entries: int
    workspace_version_max_count: int
    archive_retention_days: int
    archive_signed_url_ttl_seconds: int
    source_revision: str
    # 阿里云沙箱分流（见 CLOUD_ROUTING_KEYS 的说明）。静态默认值就是「全部走本地
    # Docker、放量比例 0、两份允许名单为空」，所以老版本发布过的 Nacos 内容里没有这四个键
    # 也合法，语义等于不放开云端。
    execution_backend: str = "docker"
    aliyun_rollout_percent: int = 0
    aliyun_run_id_allowlist: tuple[str, ...] = ()
    aliyun_operation_allowlist: tuple[str, ...] = ()


def _is_plain_int(value: object) -> bool:
    # bool is a subclass of int in Python; true/false are not valid limits.
    return isinstance(value, int) and not isinstance(value, bool)


def _normalize_allowlist(value: object) -> tuple[str, ...]:
    """Strip entries and drop empties; order is preserved, duplicates collapse."""
    if not isinstance(value, list):
        return ()
    seen: dict[str, None] = {}
    for item in value:
        if isinstance(item, str):
            text = item.strip()
            if text:
                seen.setdefault(text, None)
    return tuple(seen)


def _invalid_allowlist_reason(value: object) -> str | None:
    """Return why ``value`` is not a valid allowlist, or None when it is valid.

    一份允许名单必须是 JSON 数组，每一项都是非空字符串（首尾空白允许，会被去掉）。
    """
    if not isinstance(value, list):
        return f"must be a JSON array of non-empty strings (got {type(value).__name__})"
    for index, item in enumerate(value):
        if not isinstance(item, str):
            return f"item {index} must be a string (got {type(item).__name__})"
        if not item.strip():
            return f"item {index} must not be empty"
    return None


def _derive_source_revision(payload: Mapping[str, object]) -> str:
    """Revision of an applied payload: short sha256 of its canonical JSON.

    Derived from the validated payload as published (not from the clamped
    effective values), so the same Nacos content always maps to the same
    revision; clamping is this service's code-side policy, not part of the
    published content identity.
    """
    canonical = json.dumps(payload, sort_keys=True, separators=(",", ":"), ensure_ascii=False)
    digest = hashlib.sha256(canonical.encode("utf-8")).hexdigest()[:12]
    return f"nacos-sha256:{digest}"


class DynamicSandboxConfig:
    """运行时可变配置的持有者。

    基础 ``SandboxConfig`` 数据类在启动时加载一次后冻结；需要从 Nacos
    热加载的值镜像在这里。

    需求 02 合入后，每个任务都会新建一次性容器，代码里没有池化工作单元
    （pool worker）；工作协程只在启动时创建一次，实际并发由启动环境变量
    ``AF_SANDBOX_MAX_CONCURRENCY`` 决定。``containerMaxConcurrency``
    动态配置项目前只参与整包配置校验（类型、范围，以及动态安装开启时
    只接受 1），运行时没有代码读取它的生效值。

    整份对象语义（Spec §7.2，冻结契约 §13）：
      - 始终保留一份完整、不可变的 last-known-good 快照。
      - 只有整份 payload 通过校验（JSON 对象；每个出现的已知键类型和范围
        合法）才会应用；任何非法 payload 都整份保留 last-known-good。
      - 高于静态硬上限（``HARD_OUTPUT_LIMIT_CEILINGS``）的值会被下调到
        上限并记录日志；动态配置永远不能把上限抬高到硬上限之上。
      - 配置加载顺序：应用默认值 -> 整份合法动态值 -> 按代码硬上限缩小。
      - 任务在创建时冻结 ``output_limits_snapshot()``，执行期间不得重新
        读取这份热配置。
    """

    def __init__(self, config: SandboxConfig) -> None:
        self._lock = threading.Lock()
        self._skip_environment_setup = config.skip_environment_setup
        if config.container_max_concurrency < 1:
            raise ValueError(
                f"container_max_concurrency must be >= 1, got {config.container_max_concurrency}"
            )
        if (
            config.container_max_concurrency > 1
            and not config.skip_environment_setup
        ):
            raise ValueError(
                "container_max_concurrency must be 1 while dynamic install "
                "is on (skip_environment_setup=False): the historical "
                "contract range keeps this value at 1; actual concurrency "
                "is set by AF_SANDBOX_MAX_CONCURRENCY"
            )
        self._snapshot = self._initial_snapshot(config)

    def _allows_concurrency_above_one(self) -> bool:
        return self._skip_environment_setup

    # ------------------------------------------------------------------
    # construction
    # ------------------------------------------------------------------

    @staticmethod
    def _initial_snapshot(config: SandboxConfig) -> _DynamicConfigSnapshot:
        values: dict[str, int] = {}
        for key, field in _LIMIT_FIELD_BY_KEY.items():
            value = getattr(config, field)
            ceiling = HARD_OUTPUT_LIMIT_CEILINGS[key]
            if not _is_plain_int(value) or value < 0:
                raise ValueError(f"Invalid {field}={value!r}: must be an int >= 0.")
            if value > ceiling:
                logger.warning(
                    "DYNAMIC_CONFIG_CLAMPED %s: application default %s -> ceiling %s "
                    "(static hard ceilings can only shrink values)",
                    key,
                    value,
                    ceiling,
                )
                value = ceiling
            values[field] = value
        archive_values = {
            field: DEFAULT_ARCHIVE_LIMITS[key]
            for key, field in _ARCHIVE_FIELD_BY_KEY.items()
        }
        return _DynamicConfigSnapshot(
            container_max_concurrency=config.container_max_concurrency,
            source_revision=STATIC_DEFAULT_SOURCE_REVISION,
            **values,
            **archive_values,
        )

    # ------------------------------------------------------------------
    # readers
    # ------------------------------------------------------------------

    @property
    def container_max_concurrency(self) -> int:
        with self._lock:
            return self._snapshot.container_max_concurrency

    @property
    def source_revision(self) -> str:
        """Source revision of the currently effective dynamic config."""
        with self._lock:
            return self._snapshot.source_revision

    def output_limits_snapshot(self) -> dict[str, object]:
        """Freeze the four output limits plus the source revision.

        Returns a fresh dict with exactly the contract §13 keys
        ``stdoutMaxBytes`` / ``stderrMaxBytes`` / ``recordChannelMaxBytes`` /
        ``recordChannelMaxRecords`` / ``sourceRevision`` at their current
        effective (default -> dynamic -> clamp-resolved) values. The dict is a
        copy: later Nacos updates never mutate previously returned snapshots.
        ``main.py`` freezes this into ``Task.effective_output_limits`` at
        create_task; idempotent re-create returns the original snapshot.
        """
        with self._lock:
            snapshot = self._snapshot
        return {
            "stdoutMaxBytes": snapshot.stdout_max_bytes,
            "stderrMaxBytes": snapshot.stderr_max_bytes,
            "recordChannelMaxBytes": snapshot.record_channel_max_bytes,
            "recordChannelMaxRecords": snapshot.record_channel_max_records,
            "sourceRevision": snapshot.source_revision,
        }

    def archive_snapshot(self) -> dict[str, int]:
        """Return the live archive limits from the last-known-good snapshot."""
        with self._lock:
            snapshot = self._snapshot
        return {
            "archiveSoftLimitBytes": snapshot.archive_soft_limit_bytes,
            "archiveRejectLimitBytes": snapshot.archive_reject_limit_bytes,
            "archiveUnpackMaxBytes": snapshot.archive_unpack_max_bytes,
            "archiveMaxEntries": snapshot.archive_max_entries,
            "workspaceVersionMaxCount": snapshot.workspace_version_max_count,
            "archiveRetentionDays": snapshot.archive_retention_days,
            "archiveSignedUrlTtlSeconds": snapshot.archive_signed_url_ttl_seconds,
        }

    def cloud_routing_snapshot(self) -> dict[str, object]:
        """Return the cloud-routing values from the last-known-good snapshot.

        返回的是新的字典与新的名单副本，任务创建时冻结进 ``Task``，执行期间不再读热配置。
        """
        with self._lock:
            snapshot = self._snapshot
        return {
            "executionBackend": snapshot.execution_backend,
            "aliyunRolloutPercent": snapshot.aliyun_rollout_percent,
            "aliyunRunIdAllowlist": list(snapshot.aliyun_run_id_allowlist),
            "aliyunOperationAllowlist": list(snapshot.aliyun_operation_allowlist),
            "sourceRevision": snapshot.source_revision,
        }

    # ------------------------------------------------------------------
    # writers
    # ------------------------------------------------------------------

    def update_container_max_concurrency(self, value: int) -> None:
        if not _is_plain_int(value) or value < 1:
            logger.warning("Ignoring invalid container_max_concurrency=%s (must be >= 1)", value)
            return
        with self._lock:
            old = self._snapshot.container_max_concurrency
            if value > 1 and not self._allows_concurrency_above_one():
                logger.warning(
                    "DYNAMIC_CONFIG_REJECTED container_max_concurrency=%s: "
                    "dynamic install is on, the historical contract range "
                    "only accepts 1; the dynamic value is not read at "
                    "runtime; keeping %s",
                    value,
                    old,
                )
                return
            self._snapshot = replace(self._snapshot, container_max_concurrency=value)
        logger.info("DYNAMIC_CONFIG container_max_concurrency %s -> %s", old, value)

    def apply_dynamic_content(self, content: str) -> bool:
        """Parse Nacos ``python-sandbox.json`` content and whole-object apply.

        Returns True only if the entire payload validated and replaced the
        last-known-good snapshot. Invalid JSON / non-object content keeps the
        last-known-good wholesale and logs a warning.
        """
        if content is None or not content.strip():
            return False
        try:
            payload = json.loads(content)
        except ValueError as exc:  # includes json.JSONDecodeError
            logger.warning(
                "DYNAMIC_CONFIG_REJECTED content is not valid JSON (%s); "
                "keeping last-known-good (sourceRevision=%s)",
                exc,
                self.source_revision,
            )
            return False
        return self.apply_dynamic_payload(payload)

    def apply_dynamic_payload(self, payload: object) -> bool:
        """Whole-object validation + atomic replacement (contract §13).

        The payload is applied only if it is a JSON object and EVERY present
        known key validates; otherwise the last-known-good snapshot is kept
        wholesale (no partial application). Unknown keys are ignored with a
        warning (forward compatibility; the data id is service-specific).
        Present output-limit values above the static hard ceilings are clamped
        down to the ceiling and each clamp is logged. An empty payload (no
        known keys) is a no-op that keeps the current revision.
        """
        warnings: list[str] = []
        infos: list[str] = []
        if not isinstance(payload, dict):
            logger.warning(
                "DYNAMIC_CONFIG_REJECTED payload is not a JSON object (got %s); "
                "keeping last-known-good (sourceRevision=%s)",
                type(payload).__name__,
                self.source_revision,
            )
            return False

        unknown_keys = sorted(set(payload) - KNOWN_DYNAMIC_KEYS)
        if unknown_keys:
            warnings.append(f"DYNAMIC_CONFIG ignored unknown keys: {unknown_keys}")

        # Phase 1: validate every present known key. Any failure rejects the
        # WHOLE payload (last-known-good retained, nothing partially applied).
        # 需求 02 合入后每个任务新建一次性容器，运行时没有代码读取
        # containerMaxConcurrency 的生效值；下面保留的取值域校验只决定
        # 发布值是否被接受，不影响实际并发（实际并发由启动环境变量
        # AF_SANDBOX_MAX_CONCURRENCY 决定）。
        errors: list[str] = []
        if KEY_CONTAINER_MAX_CONCURRENCY in payload:
            raw = payload[KEY_CONTAINER_MAX_CONCURRENCY]
            if not _is_plain_int(raw) or raw < 1:
                errors.append(f"containerMaxConcurrency={raw!r} must be an int >= 1")
            elif raw > 1 and not self._allows_concurrency_above_one():
                errors.append(
                    f"containerMaxConcurrency={raw!r} must be 1 while "
                    "dynamic install is on (skip_environment_setup=False): "
                    "the historical contract range keeps this value at 1 "
                    "and the dynamic value is not read at runtime"
                )
        for key in OUTPUT_LIMIT_KEYS:
            if key in payload:
                raw = payload[key]
                if not _is_plain_int(raw) or raw < 0:
                    errors.append(f"{key}={raw!r} must be an int >= 0")
        for key in ARCHIVE_DYNAMIC_KEYS:
            if key in payload:
                raw = payload[key]
                if not _is_plain_int(raw) or raw < 0:
                    errors.append(f"{key}={raw!r} must be an int >= 0")
        if KEY_EXECUTION_BACKEND in payload:
            raw = payload[KEY_EXECUTION_BACKEND]
            if raw not in EXECUTION_BACKENDS:
                errors.append(
                    f"executionBackend={raw!r} must be one of {list(EXECUTION_BACKENDS)}"
                )
        if KEY_ALIYUN_ROLLOUT_PERCENT in payload:
            raw = payload[KEY_ALIYUN_ROLLOUT_PERCENT]
            if not _is_plain_int(raw) or not 0 <= raw <= 100:
                errors.append(
                    f"aliyunRolloutPercent={raw!r} must be an int between 0 and 100"
                )
        for key in (KEY_ALIYUN_RUN_ID_ALLOWLIST, KEY_ALIYUN_OPERATION_ALLOWLIST):
            if key in payload:
                reason = _invalid_allowlist_reason(payload[key])
                if reason:
                    errors.append(f"{key} {reason}")
        if errors:
            logger.warning(
                "DYNAMIC_CONFIG_REJECTED whole payload, %d invalid key(s): %s; "
                "keeping last-known-good (sourceRevision=%s)",
                len(errors),
                "; ".join(errors),
                self.source_revision,
            )
            for message in warnings:
                logger.warning("%s", message)
            return False

        # Phase 2: merge over last-known-good, clamp down to hard ceilings,
        # swap atomically under the lock.
        changes: dict[str, object] = {}
        clamps: list[tuple[str, int, int, int]] = []  # (key, payload, previous, ceiling)
        with self._lock:
            base = self._snapshot
            if KEY_CONTAINER_MAX_CONCURRENCY in payload:
                changes["container_max_concurrency"] = payload[KEY_CONTAINER_MAX_CONCURRENCY]
            for key, field in _LIMIT_FIELD_BY_KEY.items():
                if key in payload:
                    value = payload[key]
                    ceiling = HARD_OUTPUT_LIMIT_CEILINGS[key]
                    if value > ceiling:
                        clamps.append((key, value, getattr(base, field), ceiling))
                        value = ceiling
                    changes[field] = value
            for key, field in _ARCHIVE_FIELD_BY_KEY.items():
                if key in payload:
                    changes[field] = payload[key]
            if KEY_EXECUTION_BACKEND in payload:
                changes["execution_backend"] = payload[KEY_EXECUTION_BACKEND]
            if KEY_ALIYUN_ROLLOUT_PERCENT in payload:
                changes["aliyun_rollout_percent"] = payload[KEY_ALIYUN_ROLLOUT_PERCENT]
            if KEY_ALIYUN_RUN_ID_ALLOWLIST in payload:
                changes["aliyun_run_id_allowlist"] = _normalize_allowlist(
                    payload[KEY_ALIYUN_RUN_ID_ALLOWLIST]
                )
            if KEY_ALIYUN_OPERATION_ALLOWLIST in payload:
                changes["aliyun_operation_allowlist"] = _normalize_allowlist(
                    payload[KEY_ALIYUN_OPERATION_ALLOWLIST]
                )
            if not changes:
                # No known keys present (empty or unknown-only payload): keep
                # the last-known-good snapshot including its revision.
                infos.append(
                    "DYNAMIC_CONFIG payload has no known keys; keeping last-known-good "
                    f"(sourceRevision={base.source_revision})"
                )
                new_snapshot = base
            else:
                new_snapshot = replace(
                    base, source_revision=_derive_source_revision(payload), **changes
                )
                self._snapshot = new_snapshot

        for message in warnings:
            logger.warning("%s", message)
        for key, raw_value, previous, ceiling in clamps:
            logger.warning(
                "DYNAMIC_CONFIG_CLAMPED %s: payload value %s -> %s (static ceiling; previous effective %s)",
                key,
                raw_value,
                ceiling,
                previous,
            )
        for message in infos:
            logger.info("%s", message)
        if changes:
            if "container_max_concurrency" in changes and new_snapshot.container_max_concurrency != base.container_max_concurrency:
                logger.info(
                    "DYNAMIC_CONFIG container_max_concurrency %s -> %s",
                    base.container_max_concurrency,
                    new_snapshot.container_max_concurrency,
                )
            logger.info(
                "DYNAMIC_CONFIG_APPLIED whole payload; sourceRevision %s -> %s",
                base.source_revision,
                new_snapshot.source_revision,
            )
        return bool(changes)

    def apply_to(self, config: SandboxConfig) -> SandboxConfig:
        """Return a copy of `config` with current dynamic values applied."""
        with self._lock:
            snapshot = self._snapshot
        new_config = config
        if snapshot.container_max_concurrency != config.container_max_concurrency:
            new_config = replace(new_config, container_max_concurrency=snapshot.container_max_concurrency)
        for key, field in _LIMIT_FIELD_BY_KEY.items():
            if getattr(new_config, field) != getattr(snapshot, field):
                new_config = replace(new_config, **{field: getattr(snapshot, field)})
        # container_max_concurrency > 1 is incompatible with the global input symlink.
        if new_config.container_max_concurrency > 1 and new_config.compat_input_path_enabled:
            new_config = replace(new_config, compat_input_path_enabled=False)
        return new_config


_NacosClient = Callable[..., object] | None


def _get_nacos_client() -> _NacosClient:
    try:
        from nacos import NacosClient

        return NacosClient
    except Exception as exc:
        logger.warning("Nacos SDK not available: %s", exc)
        return None


def _candidate_data_ids(data_id: str, lane: str) -> list[str]:
    """Data-id resolution chain for one logical data-id (lane -> main Beta).

    A non-blank lane scope id prefixes the logical data-id
    (``lane-demo.python-sandbox.json``) and that candidate is tried FIRST;
    the plain data-id (main Beta) is always the last candidate. An absent /
    empty / whitespace-only lane collapses the chain to ``[data_id]`` (main
    Beta containers have no lane env var). Mirrors the Java
    ``NacosConfigBridge`` lane chain. Note there is deliberately NO group
    fallback anywhere: the group comes from ``AF_CONFIG_NACOS_GROUP`` only
    (production default ``alphafrog-config``; Beta containers get
    ``alphafrog-beta-config`` injected by the beta controller).
    """
    lane = lane.strip()
    if lane:
        return [f"{lane}.{data_id}", data_id]
    return [data_id]


def resolve_config_chain(
    get_config: Callable[[str, str], str | None],
    data_ids: list[str],
    group: str,
) -> tuple[str | None, str | None]:
    """Pure lane -> main data-id chain resolution (no SDK / network / state).

    Calls ``get_config(candidate, group)`` for each candidate data-id in
    order; the first response that is non-None and non-blank (``.strip()``
    non-empty) wins and resolution short-circuits (later candidates are not
    fetched). Returns ``(content, winner_data_id)``; ``(None, None)`` when
    every candidate on the chain resolves empty. Exceptions from
    ``get_config`` propagate to the caller: a transient fetch error must
    keep the last-known-good config, not silently fall through to the next
    candidate.

    Kept as a pure function with all I/O injected (the client is passed in
    as a ``get_config`` callable) so the fallback chain is unit-testable
    without the Nacos SDK, a server, or listener threads.
    """
    for candidate in data_ids:
        content = get_config(candidate, group)
        if content is not None and content.strip():
            return content, candidate
    return None, None


def _apply_resolved_chain_content(
    dynamic_config: DynamicSandboxConfig,
    get_config: Callable[[str, str], str | None],
    data_ids: list[str],
    group: str,
) -> str | None:
    """Resolve the data-id chain, apply the winning content, log the outcome.

    The winner (first candidate with non-blank content) is applied
    whole-object via ``apply_dynamic_content`` and logged as
    ``NACOS_CONFIG_RESOLVED``. When the WHOLE chain resolves empty, logs
    ``NACOS_CONFIG_CHAIN_EMPTY`` at ERROR and applies nothing —
    ``DynamicSandboxConfig`` keeps its default or last-known-good snapshot
    (this layer never tries to reset it). Returns the winning data-id, or
    None for an empty chain.
    """
    content, winner = resolve_config_chain(get_config, data_ids, group)
    if content is None:
        logger.error(
            "NACOS_CONFIG_CHAIN_EMPTY chain=%s group=%s: no candidate data-id "
            "returned non-blank content; keeping current dynamic config "
            "(default or last-known-good)",
            data_ids,
            group,
        )
        return None
    dynamic_config.apply_dynamic_content(content)
    logger.info(
        "NACOS_CONFIG_RESOLVED data_id=%s chain=%s group=%s",
        winner,
        data_ids,
        group,
    )
    return winner


def _make_chain_config_watcher(
    dynamic_config: DynamicSandboxConfig,
    get_config: Callable[[str, str], str | None],
    data_ids: list[str],
    group: str,
) -> Callable[[object], None]:
    """Build the ``add_config_watcher`` callback for a lane -> main chain.

    The pushed payload is deliberately NOT trusted or applied directly: any
    push on ANY chain member re-runs the FULL chain resolution and applies
    whatever wins at that moment. That is what makes a lane item deleted or
    blanked in Nacos fall back to the main Beta data-id automatically. If
    re-resolution comes back empty (or raises), nothing is applied and the
    last-known-good snapshot is kept; the callback never lets an exception
    escape into the SDK's watcher thread.
    """

    def _on_config_change(config_response: object) -> None:
        # config_response (the pushed body) is intentionally unused.
        try:
            _apply_resolved_chain_content(dynamic_config, get_config, data_ids, group)
        except Exception:
            logger.exception(
                "NACOS_CONFIG_WATCHER_FAILED chain=%s group=%s: chain "
                "re-resolution failed; keeping current dynamic config "
                "(last-known-good)",
                data_ids,
                group,
            )

    return _on_config_change


_LISTENER_RETRY_SECONDS = 30.0
_LISTENER_THREAD_NAME = "sandbox-nacos-config-listener"
_listener_stop = threading.Event()
_listener_thread: threading.Thread | None = None
_listener_client_lock = threading.Lock()
_listener_client: object | None = None
_listener_watcher: Callable | None = None
_listener_watch_data_ids: tuple[str, ...] = ()
_listener_watch_group: str = ""


def _nacos_sdk_cache_file_name(data_id: str, group: str, namespace: str = "") -> str:
    """本次候选在 Python Nacos SDK 本地缓存里的文件名。

    ``nacos-sdk-python`` 0.1.14 用 ``"+".join([data_id, group, namespace])``
    生成缓存键，再把它直接当文件名使用。
    """
    return "+".join((data_id, group, namespace))


def _delete_cwd_nacos_sdk_cache(
    data_id: str,
    group: str,
    namespace: str = "",
) -> None:
    """只删除本次候选在 Python Nacos SDK 本地缓存里的文件。

    ``nacos-sdk-python`` 0.1.14 的 ``get_config`` 会先读
    ``nacos-data/data/<data_id>+<group>+<namespace>``（故障转移目录），
    再读 ``nacos-data/snapshot`` 下的同名缓存；构造函数没有
    ``no_snapshot=True`` 参数。因此每次 ``get_config`` 前删掉这个候选
    自己的两份缓存文件，避免读到上次进程留下的旧内容。其它候选（不同
    data id、group 或 namespace）的缓存文件保持不动，不再整目录删除。
    """
    cache_key = _nacos_sdk_cache_file_name(data_id, group, namespace)
    cwd = Path.cwd()
    for name in ("snapshot", "data"):
        path = cwd / "nacos-data" / name / cache_key
        try:
            path.unlink(missing_ok=True)
        except OSError:
            logger.warning("NACOS_SDK_CACHE_DELETE_FAILED path=%s", path)


def _get_config_clearing_sdk_cache(
    get_config: Callable[[str, str], str | None],
    namespace: str = "",
) -> Callable[[str, str], str | None]:
    def wrapped(data_id: str, group: str) -> str | None:
        _delete_cwd_nacos_sdk_cache(data_id, group, namespace)
        return get_config(data_id, group)

    return wrapped


def _close_nacos_client(
    client: object | None,
    data_ids: tuple[str, ...] | list[str],
    group: str,
    watcher: Callable | None,
) -> None:
    """Drop watchers and close one Nacos client before replacing it.

    ``nacos-sdk-python`` 0.1.14 exposes ``remove_config_watcher`` and has
    no ``stop``. ``close`` is also absent on that version; it is called
    only when the object provides it (tests use a fake that records the
    call). ``stop_subscribe`` belongs to naming and is not used here.
    """
    if client is None:
        return
    remover = getattr(client, "remove_config_watcher", None)
    if callable(remover) and watcher is not None:
        for candidate in data_ids:
            try:
                remover(candidate, group, watcher)
            except Exception:
                logger.exception(
                    "Nacos listener failed to remove watcher data_id=%s group=%s",
                    candidate,
                    group,
                )
    for method_name in ("stop", "close"):
        method = getattr(client, method_name, None)
        if not callable(method):
            continue
        try:
            method()
        except Exception:
            logger.exception(
                "Nacos listener failed to close client via %s", method_name
            )
        else:
            break


def _drop_listener_client() -> None:
    global _listener_client, _listener_watcher
    global _listener_watch_data_ids, _listener_watch_group
    with _listener_client_lock:
        client = _listener_client
        watcher = _listener_watcher
        data_ids = _listener_watch_data_ids
        group = _listener_watch_group
        _listener_client = None
        _listener_watcher = None
        _listener_watch_data_ids = ()
        _listener_watch_group = ""
    _close_nacos_client(client, data_ids, group, watcher)


def _hold_listener_client(
    client: object,
    data_ids: list[str],
    group: str,
    watcher: Callable | None,
) -> None:
    global _listener_client, _listener_watcher
    global _listener_watch_data_ids, _listener_watch_group
    with _listener_client_lock:
        _listener_client = client
        _listener_watcher = watcher
        _listener_watch_data_ids = tuple(data_ids)
        _listener_watch_group = group


def _join_listener_thread(*, timeout_seconds: float | None) -> None:
    """Join the supervisor thread. Clear the handle only after it has exited."""
    global _listener_thread
    thread = _listener_thread
    if (
        thread is not None
        and thread.is_alive()
        and thread is not threading.current_thread()
    ):
        thread.join(timeout=timeout_seconds)
    if thread is None or not thread.is_alive():
        _listener_thread = None


def stop_nacos_listener(*, timeout_seconds: float | None = 5.0) -> None:
    """Signal the supervisor thread to exit and join it.

    Process shutdown passes a finite timeout so a stuck SDK call cannot
    hang forever. ``start_nacos_listener`` passes ``timeout_seconds=None``
    so it waits until the previous supervisor has actually exited before
    clearing the stop flag and starting a new thread.
    """
    _listener_stop.set()
    _drop_listener_client()
    _join_listener_thread(timeout_seconds=timeout_seconds)


def start_nacos_listener(
    base_config: SandboxConfig,
    dynamic_config: DynamicSandboxConfig,
) -> None:
    """Start a background Nacos config listener if Nacos is configured.

    Environment variables (mirroring the Java services):
      - AF_CONFIG_NACOS_ENABLED: "true" to enable
      - NACOS_ADDRESS: host or host:port (default "nacos:8848")
      - NACOS_USER / NACOS_PASSWORD
      - AF_CONFIG_NACOS_NAMESPACE: namespace id (default "")
      - AF_CONFIG_NACOS_GROUP: group (default "alphafrog-config" — the
        production default; Beta containers get "alphafrog-beta-config"
        injected by the beta controller. There is deliberately NO group
        fallback to production.)
      - AF_CONFIG_NACOS_DATA_ID: data id (default "python-sandbox.json")
      - AF_LANE_TRAFFIC_SCOPE_ID: lane scope id (e.g. "lane-demo"). When
        non-blank, the data-id chain becomes
        ["{lane}.{data_id}", data_id] — lane override first, main Beta
        second — matching the Java NacosConfigBridge. Absent / blank
        collapses the chain to [data_id] (main Beta only).

    Expected config content is a single JSON object, e.g.
    {"containerMaxConcurrency": 1, "stdoutMaxBytes": 1048576,
     "stderrMaxBytes": 262144, "recordChannelMaxBytes": 262144,
     "recordChannelMaxRecords": 128}. The whole object must validate before
    any of it is applied (contract §13 whole-object semantics).
    """
    global _listener_thread
    if os.getenv("AF_CONFIG_NACOS_ENABLED", "").lower() != "true":
        logger.info("Nacos config listener disabled (AF_CONFIG_NACOS_ENABLED != true)")
        return

    NacosClient = _get_nacos_client()
    if NacosClient is None:
        logger.warning("Nacos listener not started: nacos-sdk-python unavailable")
        return

    # Join the previous supervisor until it exits. Do not clear the stop
    # flag after a one-second wait: that lets a blocked old thread resume
    # and leaves two threads named sandbox-nacos-config-listener.
    stop_nacos_listener(timeout_seconds=None)
    _listener_stop.clear()

    address = os.getenv("NACOS_ADDRESS", "nacos:8848")
    if ":" not in address:
        address = f"{address}:8848"
    server_addresses = f"http://{address}"

    user = os.getenv("NACOS_USER", "nacos")
    password = os.getenv("NACOS_PASSWORD", "nacos")
    namespace = os.getenv("AF_CONFIG_NACOS_NAMESPACE", "")
    group = os.getenv("AF_CONFIG_NACOS_GROUP", "alphafrog-config")
    data_id = os.getenv("AF_CONFIG_NACOS_DATA_ID", "python-sandbox.json")
    lane = os.getenv("AF_LANE_TRAFFIC_SCOPE_ID", "")
    data_ids = _candidate_data_ids(data_id, lane)

    def _supervise() -> None:
        try:
            while not _listener_stop.is_set():
                _drop_listener_client()
                try:
                    client = NacosClient(
                        server_addresses=server_addresses,
                        namespace=namespace,
                        username=user,
                        password=password,
                    )
                    _hold_listener_client(client, data_ids, group, None)
                    safe_get = _get_config_clearing_sdk_cache(client.get_config, namespace)
                    _apply_resolved_chain_content(
                        dynamic_config, safe_get, data_ids, group
                    )
                    on_config_change = _make_chain_config_watcher(
                        dynamic_config, safe_get, data_ids, group
                    )
                    for candidate in data_ids:
                        client.add_config_watcher(candidate, group, on_config_change)
                    _hold_listener_client(client, data_ids, group, on_config_change)
                    logger.info(
                        "NACOS_LISTENER_STARTED server=%s data_id=%s chain=%s group=%s namespace=%s",
                        server_addresses,
                        data_id,
                        data_ids,
                        group,
                        namespace,
                    )
                    while not _listener_stop.wait(timeout=_LISTENER_RETRY_SECONDS):
                        try:
                            _apply_resolved_chain_content(
                                dynamic_config, safe_get, data_ids, group
                            )
                        except Exception:
                            logger.exception(
                                "Nacos listener disconnected; retrying full chain pull"
                            )
                            break
                except Exception:
                    logger.exception("Nacos listener failed to start")
                    if _listener_stop.wait(timeout=_LISTENER_RETRY_SECONDS):
                        return
        finally:
            _drop_listener_client()

    thread = threading.Thread(
        target=_supervise, name=_LISTENER_THREAD_NAME, daemon=True
    )
    _listener_thread = thread
    thread.start()
