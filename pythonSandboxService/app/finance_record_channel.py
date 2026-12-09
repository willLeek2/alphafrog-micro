# === work-package-C (ccqwen) ===
"""金融记录通道的读回组装：信封 -> HTTP DTO 形态（契约 §4.2/§5.1）。

有界包装器（``app.bounded_exec_wrapper``）在容器内把子进程输出分成三类
内存缓冲：去掉标记行的普通 stdout、stderr、v1 记录行（超限整批放弃），
外加未知版本标记的审计行；退出前在内存里按契约 §4.2 拼回报告流，并把
三项结果（``capture-result.json`` 摘要、拼回后的 ``stdout``、``stderr``）
base64 编码成单个 JSON 信封打到自己的 stdout 上。本模块是宿主机侧把信封
还原成冻结消费面所需形态的唯一入口：

* ``finance_channel_from_envelope`` 解码信封的三个条目，做严格校验（摘要
  的 14 键形状、字节上限的宿主机侧复核、摘要计数器与报告流长度互相
  印证），返回 ``main.py`` 组装 ``ExecuteResult`` 所需的
  ``{exit_code, stdout_bytes, stderr_bytes, channel, summary}``。信封解
  码后直接在内存组装——宿主机不再落任何 ``af-capture-*`` 临时目录。任何
  不一致都抛 ``ValueError`` 让任务失败，绝不把半成形的通道转发给下游。

* ``finance_channel_from_capture`` 把摘要（camelCase，包装器层）映射成契
  约 §5.1 的 snake_case ``finance_record_channel`` 七字段——presence 感知：
  没有摘要就意味着字段整体缺席（``None``），§5.1/§5.2 把这定义为「生产方
  尚未实现协议」，与「空但激活的批次」不同。

* ``reassemble_bounded_stdout``（实现在 ``app.output_capture``，此处仅再
  导出）是契约 §4.2 允许的唯一重排：有界的普通段在前、完整记录行加 v1
  标记在后、未知版本审计行原样在后。它已经改由包装器在容器内、信封编码
  之前在内存里调用；宿主机不再二次拼回。这里保留再导出是为了让纯函数
  语义继续可测、调用方导入路径不漂移。

* ``decode_capture_text`` 把捕获字节解码成 HTTP 的 str 字段：合法 UTF-8
  精确往返，确定非法的字节变成 U+FFFD，坏字节流永远不打断写回路径。

只依赖标准库（无 pydantic），让映射与校验语义在任何环境都可测；Pydantic
DTO 的赋值在调用方（``app.models`` 拥有 ``FinanceRecordChannel`` 定义）。
"""

from __future__ import annotations

import base64
import json
from typing import Dict, Optional

from app.capture_reader import (
    CAPTURE_SUMMARY_MAX_BYTES,
    ENVELOPE_FILE_NAMES,
)
from app.output_capture import (
    MARKER_V1_PREFIX_BYTES,
    reassemble_bounded_stdout,
)

__all__ = [
    "CHANNEL_FIELD_ORDER",
    "finance_channel_from_capture",
    "finance_channel_from_envelope",
    "reassemble_bounded_stdout",
    "decode_capture_text",
]

# Contract §5.1 field order (example block, lines 293-301).
CHANNEL_FIELD_ORDER = (
    "emitted_record_count",
    "emitted_record_bytes",
    "record_set_complete",
    "drop_reason",
    "record_digest",
    "stdout_truncated",
    "stderr_truncated",
)

# capture-result.json (camelCase, §7.1) -> §5.1 snake_case, in §5.1 order.
_CAPTURE_TO_CHANNEL = (
    ("emittedRecordCount", "emitted_record_count"),
    ("emittedRecordBytes", "emitted_record_bytes"),
    ("recordSetComplete", "record_set_complete"),
    ("dropReason", "drop_reason"),
    ("recordDigest", "record_digest"),
    ("stdoutTruncated", "stdout_truncated"),
    ("stderrTruncated", "stderr_truncated"),
)

_INT_FIELDS = ("emitted_record_count", "emitted_record_bytes")
_BOOL_FIELDS = ("record_set_complete", "stdout_truncated", "stderr_truncated")
_STR_FIELDS = ("drop_reason", "record_digest")

# §4.2: the empty batch digest is SHA-256 of the empty byte string.
EMPTY_BATCH_DIGEST = (
    "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855"
)

# 拼回报告流时每条已知记录行的框架开销：重新加上的 v1 标记（24 字节）加
# 换行（1 字节）。与包装器内部 _expected_reportable_stdout_length 用的
# 同一数值，由 tests/test_bounded_wrapper_wiring.py 钉住两侧一致。
_RECORD_LINE_FRAMING_BYTES = len(MARKER_V1_PREFIX_BYTES) + 1


def finance_channel_from_capture(capture_summary: Optional[dict]) -> Optional[Dict]:
    """Build the §5.1 snake_case ``finance_record_channel`` dict.

    Returns ``None`` when ``capture_summary`` is ``None`` (execution did not
    go through the bounded wrapper -> the DTO field stays absent; §5.1
    presence semantics).  A summary that exists must carry all seven source
    fields with correct types — the wrapper always writes them, so anything
    less is a malformed capture and raises ``ValueError`` rather than
    emitting a half-formed channel.
    """
    if capture_summary is None:
        return None
    if not isinstance(capture_summary, dict):
        raise ValueError("capture summary must be a JSON object")

    channel: Dict = {}
    for camel_key, snake_key in _CAPTURE_TO_CHANNEL:
        if camel_key not in capture_summary:
            raise ValueError(f"capture summary lacks {camel_key!r}")
        channel[snake_key] = capture_summary[camel_key]

    for key in _INT_FIELDS:
        value = channel[key]
        if isinstance(value, bool) or not isinstance(value, int) or value < 0:
            raise ValueError(f"{key} must be a non-negative integer, got {value!r}")
    for key in _BOOL_FIELDS:
        if not isinstance(channel[key], bool):
            raise ValueError(f"{key} must be a boolean, got {channel[key]!r}")
    for key in _STR_FIELDS:
        if not isinstance(channel[key], str):
            raise ValueError(f"{key} must be a string, got {channel[key]!r}")
    digest = channel["record_digest"]
    if len(digest) != 64 or any(c not in "0123456789abcdef" for c in digest):
        raise ValueError(f"record_digest must be lowercase sha256 hex, got {digest!r}")
    if channel["emitted_record_count"] == 0 and digest != EMPTY_BATCH_DIGEST:
        # §4.2/§5.2: an empty batch digests to SHA-256 of the empty bytes.
        raise ValueError("empty batch must carry the empty-bytes record digest")
    return channel


def decode_capture_text(data: bytes) -> str:
    """Decode captured bytes for the str-typed HTTP fields.

    Well-formed UTF-8 (the contract case) round-trips exactly; definitively
    invalid bytes become U+FFFD, mirroring the wrapper-side
    IncrementalUtf8Decoder policy so a malformed user byte stream can never
    break the write path.
    """
    return bytes(data).decode("utf-8", errors="replace")


# capture-result.json is wrapper-produced and frozen at exactly these keys:
# the ten §7.1 summary fields, the D11 cancelObserved cancellation-evidence
# flag (260809-26Q3 task #108), plus the three internal unknown-marker audit
# counters (§4.1/§4.2).  The reader is fail-closed: missing OR extra keys are
# corruption, never silently tolerated.  NOTE: the wrapper (producer) and
# this key set (reader) must change TOGETHER in one commit — a wrapper that
# emits cancelObserved against a reader that does not expect it would fail
# EVERY task's readback as "unknown key".
_SUMMARY_KEYS = frozenset(
    (
        "exitCode",
        "ordinaryStdoutBytes",
        "stderrBytes",
        "stdoutTruncated",
        "stderrTruncated",
        "emittedRecordCount",
        "emittedRecordBytes",
        "recordSetComplete",
        "dropReason",
        "recordDigest",
        "unknownMarkerLines",
        "unknownMarkerBytes",
        "unknownMarkerTruncated",
        "cancelObserved",
    )
)

# Non-negative counters; bool is rejected (bool is an int subclass in Python).
_SUMMARY_COUNT_KEYS = (
    "ordinaryStdoutBytes",
    "stderrBytes",
    "unknownMarkerLines",
    "unknownMarkerBytes",
)
_SUMMARY_BOOL_KEYS = (
    "stdoutTruncated",
    "stderrTruncated",
    "recordSetComplete",
    "unknownMarkerTruncated",
    # D11: strictly boolean — an int here would be a corrupt capture.
    "cancelObserved",
)


def _validate_summary_shape(summary: Dict) -> None:
    """Strict typed validation of the WHOLE capture-result.json summary.

    Not just key presence: every field must carry its exact type (bool is
    rejected where an int is declared, since ``isinstance(True, int)``),
    unknown/extra keys are rejected, and missing keys are rejected.  The
    wrapper is the sole producer, so any deviation means a corrupt capture.
    (The seven channel fields get their own strict check inside
    ``finance_channel_from_capture``.)
    """
    keys = set(summary)
    missing = _SUMMARY_KEYS - keys
    if missing:
        raise ValueError(
            f"capture summary lacks key(s): {', '.join(sorted(missing))}"
        )
    extra = keys - _SUMMARY_KEYS
    if extra:
        raise ValueError(
            f"capture summary has unknown key(s): {', '.join(sorted(extra))}"
        )
    exit_code = summary["exitCode"]
    if isinstance(exit_code, bool) or not isinstance(exit_code, int):
        raise ValueError(f"exitCode must be an integer, got {exit_code!r}")
    for key in _SUMMARY_COUNT_KEYS:
        value = summary[key]
        if isinstance(value, bool) or not isinstance(value, int) or value < 0:
            raise ValueError(
                f"{key} must be a non-negative integer, got {value!r}"
            )
    for key in _SUMMARY_BOOL_KEYS:
        if not isinstance(summary[key], bool):
            raise ValueError(f"{key} must be a boolean, got {summary[key]!r}")


def _verify_summary_internal_consistency(summary: Dict) -> None:
    """摘要自身的完成/放弃一致性（不需要任何文件或字节）。

    ``recordSetComplete=true`` 时不允许出现非空 ``dropReason``；
    ``recordSetComplete=false`` 时必须有非空 ``dropReason`` 解释整批放弃，
    且 ``unknownMarkerLines=0`` 与 ``unknownMarkerBytes>0`` 不能并存。
    下游 Java 依赖这组语义（``FINANCE_RECORD_SET_INCOMPLETE`` 依赖非空
    dropReason），所以除了包装器内部断言之外，宿主机对摘要自身仍然复核。
    """
    complete = summary["recordSetComplete"]
    drop_reason = summary["dropReason"]
    if complete:
        if drop_reason != "":
            raise ValueError(
                "capture inconsistent: recordSetComplete=true but dropReason "
                f"is non-empty ({drop_reason!r})"
            )
    else:
        if not drop_reason:
            raise ValueError(
                "capture inconsistent: recordSetComplete=false requires a "
                "non-empty dropReason"
            )
    if summary["unknownMarkerLines"] == 0 and summary["unknownMarkerBytes"] != 0:
        raise ValueError(
            "capture inconsistent: unknownMarkerLines=0 but "
            f"unknownMarkerBytes={summary['unknownMarkerBytes']}"
        )


def _expected_reportable_stdout_length(summary: Dict, stdout_bytes: bytes) -> int:
    """从摘要计数器推出 §4.2 报告流的期望长度。

    报告流布局（契约 §4.2 允许的唯一重排）：有界普通段在前，完整记录行加
    v1 标记在后，未知版本审计行原样在后；普通段不以换行结尾且后面还有标
    记行时补一个换行分隔符。整批放弃时被丢弃的批次不进报告流（计数器仍
    报告丢弃前的存量），与旧的「删除批次文件」行为逐字节一致。长度对不上
    就意味着信封与摘要互相矛盾——按失败关闭处理。
    """
    ordinary = summary["ordinaryStdoutBytes"]
    complete = summary["recordSetComplete"]
    known_lines = summary["emittedRecordCount"] if complete else 0
    known_bytes = summary["emittedRecordBytes"] if complete else 0
    audit_lines = summary["unknownMarkerLines"]
    separator = 0
    if (known_lines or audit_lines) and ordinary > 0:
        # 分隔符是否需要由普通段的最后一个字节决定：只有它不以换行结尾时
        # 才补分隔符（与 reassemble_bounded_stdout 的规则一致）。
        if stdout_bytes[ordinary - 1:ordinary] != b"\n":
            separator = 1
    return (
        ordinary
        + separator
        + known_bytes
        + _RECORD_LINE_FRAMING_BYTES * known_lines
        + summary["unknownMarkerBytes"]
    )


def finance_channel_from_envelope(
    files,
    *,
    stdout_max_bytes: int,
    stderr_max_bytes: int,
    record_channel_max_bytes: int,
    record_channel_max_records: int,
) -> Dict:
    """把包装器信封的三个条目组装成宿主机所需的结果字典（内存里完成）。

    ``files`` 是信封的 ``files`` 映射（条目名 -> base64 文本），必须恰好
    携带 :data:`app.capture_reader.ENVELOPE_FILE_NAMES` 三项：
    ``capture-result.json``（14 键摘要）、``stdout``（包装器已按 §4.2 拼
    回的报告流）、``stderr``（有界原始字节）。

    返回::

        {
          "exit_code":    摘要里的子进程退出码
          "stdout_bytes": 拼回后的报告流（原样字节，不做二次重排）
          "stderr_bytes": 有界 stderr 原始字节
          "channel":      §5.1 snake_case 七字段字典
          "summary":      原始 camelCase 摘要
        }

    失败关闭的校验（任何一条不过都抛 ``ValueError``，任务失败，绝不转发
    半成形的通道）：

    * 信封结构：条目名白名单、三项齐全、base64 严格解码；
    * 摘要字节数不超过固定小上限，14 键形状严格校验
      （``_validate_summary_shape``），七通道字段由
      ``finance_channel_from_capture`` 再校验；
    * 摘要自身一致性（完成/放弃与 dropReason、审计计数器）；
    * 冻结上限的宿主机侧复核（绝不信任容器侧自报）：普通段与 stderr 不超
      各自上限、记录条数不超过 ``recordChannelMaxRecords``、已知记录行与
      审计行的行字节合计不超过 ``recordChannelMaxBytes`` 联合预算；
    * 报告流长度与摘要计数器逐字节对齐（含分隔符规则），stderr 长度必须
      与 ``stderrBytes`` 相等——信封与摘要互相矛盾即失败。
    """
    if stdout_max_bytes < 0:
        raise ValueError("stdout_max_bytes must be >= 0")
    if stderr_max_bytes < 0:
        raise ValueError("stderr_max_bytes must be >= 0")
    if record_channel_max_bytes < 0:
        raise ValueError("record_channel_max_bytes must be >= 0")
    if record_channel_max_records < 0:
        raise ValueError("record_channel_max_records must be >= 0")
    if not isinstance(files, dict):
        raise ValueError("capture envelope must carry a files object")

    unknown = set(files) - set(ENVELOPE_FILE_NAMES)
    if unknown:
        raise ValueError(
            "capture envelope holds unknown artifact(s): "
            + ", ".join(sorted(str(name) for name in unknown))
        )
    missing = set(ENVELOPE_FILE_NAMES) - set(files)
    if missing:
        raise ValueError(
            "capture envelope lacks artifact(s): "
            + ", ".join(sorted(str(name) for name in missing))
        )

    decoded: Dict[str, bytes] = {}
    for name, encoded in files.items():
        if not isinstance(encoded, str):
            raise ValueError(f"capture artifact {name!r} is not base64 text")
        try:
            decoded[name] = base64.b64decode(encoded.encode("ascii"), validate=True)
        except (ValueError, UnicodeEncodeError) as exc:
            raise ValueError(
                f"capture artifact {name!r} is not valid base64: {exc}"
            ) from exc
    if len(decoded["capture-result.json"]) > CAPTURE_SUMMARY_MAX_BYTES:
        raise ValueError(
            "capture artifact capture-result.json is "
            f"{len(decoded['capture-result.json'])} bytes, over cap "
            f"{CAPTURE_SUMMARY_MAX_BYTES}"
        )

    try:
        summary = json.loads(decoded["capture-result.json"].decode("utf-8"))
    except (ValueError, UnicodeDecodeError) as exc:
        raise ValueError(f"capture summary is not valid JSON: {exc}") from exc
    if not isinstance(summary, dict):
        raise ValueError("capture summary must be a JSON object")

    _validate_summary_shape(summary)
    _verify_summary_internal_consistency(summary)
    # §5.1 通道字段：严格的存在性与类型校验（任何畸形字段都抛错）。
    channel = finance_channel_from_capture(summary)

    stdout_bytes = decoded["stdout"]
    stderr_bytes = decoded["stderr"]

    # 冻结上限的宿主机侧复核：普通段、stderr、记录条数、联合字节预算全部
    # 从摘要计数器与信封字节重算，绝不信任容器侧的自报值。
    if summary["ordinaryStdoutBytes"] > stdout_max_bytes:
        raise ValueError(
            "capture inconsistent: summary declares ordinaryStdoutBytes="
            f"{summary['ordinaryStdoutBytes']}, over "
            f"stdout_max_bytes={stdout_max_bytes}"
        )
    if len(stderr_bytes) != summary["stderrBytes"]:
        raise ValueError(
            "capture inconsistent: stderr holds "
            f"{len(stderr_bytes)} bytes but the summary declares "
            f"stderrBytes={summary['stderrBytes']}"
        )
    if len(stderr_bytes) > stderr_max_bytes:
        raise ValueError(
            f"capture inconsistent: stderr holds {len(stderr_bytes)} "
            f"bytes, over stderr_max_bytes={stderr_max_bytes}"
        )
    if summary["emittedRecordCount"] > record_channel_max_records:
        raise ValueError(
            "capture inconsistent: summary declares emittedRecordCount="
            f"{summary['emittedRecordCount']}, over "
            f"record_channel_max_records={record_channel_max_records}"
        )
    # 联合预算（§4.1/§4.2）：已知记录行按 payload+换行 计（整批放弃时该批
    # 不再出现在报告流里，计 0），审计行按 行+换行 计（unknownMarkerBytes
    # 本就含换行），合计不得超过 recordChannelMaxBytes。
    joint_bytes = (
        (
            summary["emittedRecordBytes"]
            + summary["emittedRecordCount"]
        )
        if summary["recordSetComplete"]
        else 0
    ) + summary["unknownMarkerBytes"]
    if joint_bytes > record_channel_max_bytes:
        raise ValueError(
            "capture inconsistent: record-channel lines hold "
            f"{joint_bytes} bytes jointly, over "
            f"record_channel_max_bytes={record_channel_max_bytes}"
        )

    # 报告流与摘要计数器互相印证：总长度（含分隔符规则）必须精确相等。
    expected_length = _expected_reportable_stdout_length(summary, stdout_bytes)
    if len(stdout_bytes) != expected_length:
        raise ValueError(
            "capture inconsistent: stdout holds "
            f"{len(stdout_bytes)} bytes but the summary counters imply "
            f"{expected_length} (§4.2 reassembled layout)"
        )

    return {
        "exit_code": summary["exitCode"],
        "stdout_bytes": stdout_bytes,
        "stderr_bytes": stderr_bytes,
        "channel": channel,
        "summary": summary,
    }
