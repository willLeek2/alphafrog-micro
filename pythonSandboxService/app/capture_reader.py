# === work-package-C (ccqwen) ===
"""采集结果的信封编码：有界缓冲 -> base64 -> 单个 JSON 文档。

包装器（``app.bounded_exec_wrapper``）在进程启动时、用户子进程 spawn 之前
导入本模块；子进程退出、内存缓冲定稿之后，包装器在内存里调用
``encode_capture_envelope``，把最终结果编码成一个 JSON 文档打到自己的
stdout 上。用户代码退出之后，任务工作区里不再执行或导入任何东西，所以
用户代码无法劫持读回——本模块也不再有任何按路径读文件的入口。

信封之所以仍是 base64 + JSON：llm_sandbox 0.3.33 的 ``execute_command``
对返回值做严格 UTF-8 解码并全量留在内存（docker 后端
``_process_non_stream_output``），用户原始字节不能直接经它的返回值传输；
base64 是纯 ASCII，可以安全通过这条通道。

信封形状::

    {"files": {"capture-result.json": "<base64>", "stdout": "<base64>",
               "stderr": "<base64>"}}

``stdout`` 是按 ``stdoutMaxBytes`` 截过的原始用户/库打印字节（含
``report()`` 打出的 JSON 行）；``stderr`` 是有界的原始字节；
``capture-result.json`` 是包装器摘要。三项都必然在 ``files`` 里。

四个上限参数是执行器已经校验过的冻结快照，编码器用它们推导信封的
最坏序列化长度（``_envelope_ceiling``），并在真实文档上复核（双重保险）。
所有错误消息只带名字/大小/上限，绝不带采集内容。

只依赖标准库；本模块自身不写任何东西——信封由包装器发出（stdout 上恰好
一个 JSON 文档，前后零字节），失败时由包装器写一条短的诊断（只含类型与
消息，绝不含产物内容）到 stderr 并以非零码退出。
"""

from __future__ import annotations

import base64
import json
from typing import Dict

# 信封里三个固定条目名（与 app.bounded_exec_wrapper 的常量保持一致，
# 由 tests/test_bounded_wrapper_wiring.py 钉住两侧不能漂移）。
ENVELOPE_FILE_NAMES = (
    "capture-result.json",
    "stdout",
    "stderr",
)

# capture-result.json 是包装器产出的摘要（最多几百字节），合法情况下
# 不可能超过这个固定小上限；编码器用它兜底，不需要外部上限参数。
CAPTURE_SUMMARY_MAX_BYTES = 65536

# 信封文档的结构性 JSON 开销：用「三个条目全空」的精确序列化长度算一次。
# 真实文档的长度恰好等于这个开销加各条目 base64 后的长度（base64 是纯
# ASCII，JSON 转义不会改变长度）。
_ENVELOPE_OVERHEAD = len(
    json.dumps({"files": {name: "" for name in ENVELOPE_FILE_NAMES}})
)

# Wrapper summary keys. Record-channel counters stay in the document as
# empty-batch zeros so existing envelope readers keep a stable shape;
# the host never maps them onto ExecuteResult.finance_record_channel.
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

_SUMMARY_COUNT_KEYS = (
    "ordinaryStdoutBytes",
    "stderrBytes",
    "emittedRecordCount",
    "emittedRecordBytes",
    "unknownMarkerLines",
    "unknownMarkerBytes",
)
_SUMMARY_BOOL_KEYS = (
    "stdoutTruncated",
    "stderrTruncated",
    "recordSetComplete",
    "unknownMarkerTruncated",
    "cancelObserved",
)


def _base64_length(size: int) -> int:
    """base64 把 ``size`` 字节恰好膨胀到 ``4 * ceil(size / 3)``。"""
    return 4 * ((size + 2) // 3)


def _bounded_stdout_ceiling(
    stdout_max_bytes: int,
    record_channel_max_bytes: int,
    record_channel_max_records: int,
) -> int:
    """报告流最坏长度：有界普通 stdout。

    ``record_channel_max_*`` 仍从冻结快照传入（wrapper-input 形状不变），
    但 stdout 不再把记录行拆出去再拼回，上限就是 ``stdout_max_bytes``。
    多余参数保留是为了调用方签名稳定。
    """
    del record_channel_max_bytes, record_channel_max_records
    return stdout_max_bytes


def _envelope_ceiling(
    stdout_max_bytes: int,
    stderr_max_bytes: int,
    record_channel_max_bytes: int,
    record_channel_max_records: int,
) -> int:
    """信封 JSON 文档的最坏序列化长度。"""
    return (
        _ENVELOPE_OVERHEAD
        + _base64_length(CAPTURE_SUMMARY_MAX_BYTES)
        + _base64_length(
            _bounded_stdout_ceiling(
                stdout_max_bytes,
                record_channel_max_bytes,
                record_channel_max_records,
            )
        )
        + _base64_length(stderr_max_bytes)
    )


def _validate_limit(name: str, value) -> int:
    """拒绝一切不是 int >= 0 的值（bool 是 int 的子类，同样拒绝）。"""
    if isinstance(value, bool) or not isinstance(value, int):
        raise ValueError(
            f"{name} must be an integer, got {type(value).__name__}"
        )
    if value < 0:
        raise ValueError(f"{name} must be >= 0, got {value}")
    return value


def encode_capture_envelope(
    contents: dict,
    *,
    stdout_max_bytes: int,
    stderr_max_bytes: int,
    record_channel_max_bytes: int,
    record_channel_max_records: int,
) -> dict:
    """把包装器内存里的最终结果编码成 ``{"files": {name: base64}}`` 信封。

    ``contents`` 必须恰好携带 :data:`ENVELOPE_FILE_NAMES` 三个条目（字节
    值）：``capture-result.json``（摘要 JSON 文本）、``stdout``（有界原始
    打印字节）、``stderr``（有界原始字节）。
    """
    stdout_max_bytes = _validate_limit("stdout_max_bytes", stdout_max_bytes)
    stderr_max_bytes = _validate_limit("stderr_max_bytes", stderr_max_bytes)
    record_channel_max_bytes = _validate_limit(
        "record_channel_max_bytes", record_channel_max_bytes
    )
    record_channel_max_records = _validate_limit(
        "record_channel_max_records", record_channel_max_records
    )
    if not isinstance(contents, dict):
        raise ValueError("envelope contents must be a dict of name -> bytes")

    unknown = set(contents) - set(ENVELOPE_FILE_NAMES)
    if unknown:
        raise ValueError(
            "envelope contents hold unknown entry name(s): "
            + ", ".join(sorted(unknown))
        )
    missing = set(ENVELOPE_FILE_NAMES) - set(contents)
    if missing:
        raise ValueError(
            "envelope contents lack entry: " + ", ".join(sorted(missing))
        )
    for name, content in contents.items():
        if isinstance(content, str) or not isinstance(content, (bytes, bytearray)):
            raise ValueError(
                f"envelope entry {name} must be bytes, "
                f"got {type(content).__name__}"
            )
    if len(contents["capture-result.json"]) > CAPTURE_SUMMARY_MAX_BYTES:
        raise ValueError(
            "envelope entry capture-result.json is "
            f"{len(contents['capture-result.json'])} bytes, over cap "
            f"{CAPTURE_SUMMARY_MAX_BYTES}"
        )

    ceiling = _envelope_ceiling(
        stdout_max_bytes, stderr_max_bytes, record_channel_max_bytes,
        record_channel_max_records,
    )
    projected = _ENVELOPE_OVERHEAD + sum(
        _base64_length(len(content)) for content in contents.values()
    )
    if projected > ceiling:
        raise ValueError(
            f"capture envelope is {projected} bytes, over ceiling {ceiling}"
        )
    document = {
        "files": {
            name: base64.b64encode(bytes(contents[name])).decode("ascii")
            for name in ENVELOPE_FILE_NAMES
        }
    }
    serialized_length = len(json.dumps(document))
    if serialized_length > ceiling:
        raise ValueError(
            f"capture envelope is {serialized_length} bytes, over "
            f"ceiling {ceiling}"
        )
    return document


def decode_capture_text(data: bytes) -> str:
    """Decode captured bytes for the str-typed HTTP fields.

    Well-formed UTF-8 round-trips exactly; definitively invalid bytes become
    U+FFFD so a malformed user byte stream can never break the write path.
    """
    return bytes(data).decode("utf-8", errors="replace")


def _validate_summary_shape(summary: Dict) -> None:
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
    if not isinstance(summary["dropReason"], str):
        raise ValueError(
            f"dropReason must be a string, got {summary['dropReason']!r}"
        )
    digest = summary["recordDigest"]
    if (
        not isinstance(digest, str)
        or len(digest) != 64
        or any(c not in "0123456789abcdef" for c in digest)
    ):
        raise ValueError(
            f"recordDigest must be lowercase sha256 hex, got {digest!r}"
        )


def decode_capture_envelope(
    files,
    *,
    stdout_max_bytes: int,
    stderr_max_bytes: int,
    record_channel_max_bytes: int,
    record_channel_max_records: int,
) -> Dict:
    """Decode the wrapper envelope into stdout/stderr/summary (no record channel).

    ``record_channel_max_*`` stay in the signature because the frozen task
    snapshot still carries those keys; they are not used to split stdout.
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

    stdout_bytes = decoded["stdout"]
    stderr_bytes = decoded["stderr"]

    if summary["ordinaryStdoutBytes"] > stdout_max_bytes:
        raise ValueError(
            "capture inconsistent: summary declares ordinaryStdoutBytes="
            f"{summary['ordinaryStdoutBytes']}, over "
            f"stdout_max_bytes={stdout_max_bytes}"
        )
    if len(stdout_bytes) != summary["ordinaryStdoutBytes"]:
        raise ValueError(
            "capture inconsistent: stdout holds "
            f"{len(stdout_bytes)} bytes but the summary declares "
            f"ordinaryStdoutBytes={summary['ordinaryStdoutBytes']}"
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

    return {
        "exit_code": summary["exitCode"],
        "stdout_bytes": stdout_bytes,
        "stderr_bytes": stderr_bytes,
        "summary": summary,
    }
