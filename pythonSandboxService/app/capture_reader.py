# === work-package-C (ccqwen) ===
"""采集结果的信封编码：有界缓冲 -> base64 -> 单个 JSON 文档。

包装器（``app.bounded_exec_wrapper``）在进程启动时、用户子进程 spawn 之前
导入本模块；子进程退出、三类内存缓冲定稿之后，包装器在内存里调用
``encode_capture_envelope``，把最终结果编码成一个 JSON 文档打到自己的
stdout 上。用户代码退出之后，任务工作区里不再执行或导入任何东西，所以
用户代码无法劫持读回——本模块也不再有任何按路径读文件的入口（历史上的
CLI 与逐文件核验读回已随「采集落文件」一起退役）。

信封之所以仍是 base64 + JSON：llm_sandbox 0.3.33 的 ``execute_command``
对返回值做严格 UTF-8 解码并全量留在内存（docker 后端
``_process_non_stream_output``），用户原始字节不能直接经它的返回值传输；
base64 是纯 ASCII，可以安全通过这条通道。

信封形状::

    {"files": {"capture-result.json": "<base64>", "stdout": "<base64>",
               "stderr": "<base64>"}}

``stdout`` 是已经按金融方法规范 V5 契约 §4.2 拼回的报告流（有界的普通段
在前、完整记录行加 v1 标记在后、未知版本审计行原样在后）；``stderr`` 是
有界的原始字节；``capture-result.json`` 是 14 个固定键的摘要。三项都必然
在 ``files`` 里——记录通道与审计通道的内容已经并入 ``stdout``，不再单独
成文件。

四个上限参数是执行器已经校验过的 §13 冻结快照，编码器用它们推导信封的
最坏序列化长度（``_envelope_ceiling``），并在真实文档上复核（双重保险）。
所有错误消息只带名字/大小/上限，绝不带采集内容。

只依赖标准库；本模块自身不写任何东西——信封由包装器发出（stdout 上恰好
一个 JSON 文档，前后零字节），失败时由包装器写一条短的诊断（只含类型与
消息，绝不含产物内容）到 stderr 并以非零码退出。
"""

from __future__ import annotations

import base64
import json

from app.output_capture import MARKER_V1_PREFIX_BYTES

# 信封里三个固定条目名（与 app.bounded_exec_wrapper 的常量保持一致，
# 由 tests/test_bounded_wrapper_wiring.py 钉住两侧不能漂移）。
ENVELOPE_FILE_NAMES = (
    "capture-result.json",
    "stdout",
    "stderr",
)

# capture-result.json 是包装器产出的 14 键摘要（最多几百字节），合法情况下
# 不可能超过这个固定小上限；编码器用它兜底，不需要外部上限参数。
CAPTURE_SUMMARY_MAX_BYTES = 65536

# 拼回 stdout 的框架开销：每条已知记录行在原始 payload 之外多带
# v1 标记（24 字节）与换行（1 字节）。
_RECORD_LINE_FRAMING_BYTES = len(MARKER_V1_PREFIX_BYTES) + 1

# 信封文档的结构性 JSON 开销：用「三个条目全空」的精确序列化长度算一次。
# 真实文档的长度恰好等于这个开销加各条目 base64 后的长度（base64 是纯
# ASCII，JSON 转义不会改变长度）。
_ENVELOPE_OVERHEAD = len(
    json.dumps({"files": {name: "" for name in ENVELOPE_FILE_NAMES}})
)


def _base64_length(size: int) -> int:
    """base64 把 ``size`` 字节恰好膨胀到 ``4 * ceil(size / 3)``。"""
    return 4 * ((size + 2) // 3)


def _reassembled_stdout_ceiling(
    stdout_max_bytes: int,
    record_channel_max_bytes: int,
    record_channel_max_records: int,
) -> int:
    """拼回报告流的最坏长度。

    组成：有界普通段（上限 ``stdout_max_bytes``）＋ 普通段与标记行之间的
    一个换行分隔 ＋ 记录通道两个类别的行字节（已知记录的 payload+换行与
    审计行的行+换行共同占 ``record_channel_max_bytes`` 预算）＋ 每条已知
    记录行重新加上的 v1 标记（条数受 ``record_channel_max_records`` 约束）。
    对每个参数都单调。
    """
    return (
        stdout_max_bytes
        + 1
        + record_channel_max_bytes
        + _RECORD_LINE_FRAMING_BYTES * record_channel_max_records
    )


def _envelope_ceiling(
    stdout_max_bytes: int,
    stderr_max_bytes: int,
    record_channel_max_bytes: int,
    record_channel_max_records: int,
) -> int:
    """信封 JSON 文档的最坏序列化长度。

    摘要按固定小上限计、stderr 按冻结上限计、拼回 stdout 按
    ``_reassembled_stdout_ceiling`` 计，各贡献自己的 base64 膨胀。对每个
    参数都单调。
    """
    return (
        _ENVELOPE_OVERHEAD
        + _base64_length(CAPTURE_SUMMARY_MAX_BYTES)
        + _base64_length(
            _reassembled_stdout_ceiling(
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
    值）：``capture-result.json``（14 键摘要的 JSON 文本）、``stdout``
    （已按契约 §4.2 拼回的报告流）、``stderr``（有界原始字节）。三项缺一
    不可——记录通道与审计通道已经并入 ``stdout``，信封里没有独立条目。

    失败关闭的上限纪律：摘要字节数受固定小上限约束；整份文档先按条目
    长度投影信封上限、再在真实序列化结果上复核，任何超限都抛
    ``ValueError``（包装器据此走非零退出、不发信封的失败路径）。四个上限
    是关键字必填、必须是非负 int（否则 ``ValueError``）。错误消息只带
    名字/大小/上限，绝不含产物内容。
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
        # 只报告名字集合，不回显任何内容。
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
