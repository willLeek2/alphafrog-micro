"""Shared output-capture primitives for the bounded execution wrapper.

Finance results are ordinary stdout: ``report()`` prints compact JSON and
the agent reads executePython stdout. This module does not classify or
strip intercept prefixes. It keeps UTF-8 reassembly and a byte cap for
ordinary stdout/stderr size limits.

Everything here is a pure/stateful stdlib primitive with no I/O of its own;
the subprocess machinery lives in ``app.bounded_exec_wrapper``.  Importing
this module must never require third-party packages (no pydantic).
"""

from __future__ import annotations

import codecs
import hashlib
import struct

__all__ = [
    "IncrementalUtf8Decoder",
    "split_lines_keepends",
    "raw_digest",
    "record_batch_digest",
    "bounded_ordinary_stdout",
]


class IncrementalUtf8Decoder:
    """Incrementally decode UTF-8 chunks with byte-exact reassembly.

    Multi-byte codepoints split across ``feed()`` chunk boundaries are held in
    an internal buffer until complete; a partial tail is never replaced or
    corrupted between ``feed()`` calls.  Definitively invalid bytes decode to
    U+FFFD so a malformed user byte stream can never raise inside the capture
    path — well-formed streams reassemble bit-for-bit.
    """

    __slots__ = ("_decoder",)

    def __init__(self) -> None:
        # ``errors="replace"`` applies only to definitively invalid sequences;
        # an incomplete trailing sequence is retained by the incremental
        # decoder across feed() calls until it completes or flush() finalizes.
        self._decoder = codecs.getincrementaldecoder("utf-8")(errors="replace")

    def feed(self, chunk: bytes) -> str:
        """Decode the next chunk, buffering a trailing partial codepoint."""
        if not chunk:
            return ""
        return self._decoder.decode(bytes(chunk), False)

    def flush(self) -> str:
        """Finalize the stream; a dangling partial codepoint becomes U+FFFD."""
        return self._decoder.decode(b"", True)


def split_lines_keepends(raw: bytes) -> list[bytes]:
    """Split ``raw`` into lines, keeping each terminating ``b"\\n"``.

    Only ``b"\\n"`` terminates a line (never ``\\r``, ``\\x85`` etc.) so
    arbitrary binary-ish user output stays byte-exact.
    """
    if not raw:
        return []
    parts = raw.split(b"\n")
    lines = [part + b"\n" for part in parts[:-1]]
    if parts[-1]:
        lines.append(parts[-1])
    return lines


def raw_digest(payload: str | bytes) -> str:
    """SHA-256 over the UTF-8 bytes of ``payload``."""
    raw = payload.encode("utf-8") if isinstance(payload, str) else bytes(payload)
    return hashlib.sha256(raw).hexdigest()


def record_batch_digest(payloads) -> str:
    """SHA-256 of length-prefixed payloads in emission order.

    Input is the concatenation of ``uint32be(rawPayload.length) || rawPayload``
    for every record.  The empty batch digest is SHA-256 of the empty byte
    string.
    """
    hasher = hashlib.sha256()
    for payload in payloads:
        raw = payload.encode("utf-8") if isinstance(payload, str) else bytes(payload)
        hasher.update(struct.pack(">I", len(raw)))
        hasher.update(raw)
    return hasher.hexdigest()


def bounded_ordinary_stdout(raw: bytes, max_ordinary_bytes: int) -> tuple[bytes, bool]:
    """Cap stdout at ``max_ordinary_bytes`` without reordering or stripping.

    Returns ``(bounded_stream, truncated)``. All user/library print bytes
    stay in original order; bytes past the cap are dropped.
    """
    if max_ordinary_bytes < 0:
        raise ValueError("max_ordinary_bytes must be >= 0")
    raw = bytes(raw)
    if len(raw) <= max_ordinary_bytes:
        return raw, False
    return raw[:max_ordinary_bytes], True
