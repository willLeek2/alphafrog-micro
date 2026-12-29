"""平台 01 子项 A：受控单文件接口的权威执行逻辑（V1.8）。

全部路径解析、安全校验、大小与条目上限、分块暂存与原子提交、文本替换、删除、
列举、检索、技能目录摘要、占用槽与租约存储调用和过期暂存清理都在这里完成。
HTTP 路由见 ``app/file_ops_http.py``。

安全约定（方案第 4.2 节）：
- path 是唯一权威路径；root/input_root 只是冗余声明，在这里统一校验一致性；
- 所有路径访问都从配置根目录的目录 fd 出发，逐段 ``O_NOFOLLOW | O_DIRECTORY``
  步进，不按路径字符串打开、不跟随软链接；
- 目录遍历类操作同样基于目录 fd，符号链接条目不列出、不进入、不统计；
- 检查顺序固定为「云端同步排除名单 → 敏感名单 → 隐藏段」，并直接引用
  ``archive_pack`` 的同一份常量与 ``_is_excluded``；
- 单文件与工作区总量上限统一取 ``CloudSettings.upload_max_bytes``，条目上限取
  热配置 ``archiveMaxEntries``（与云端上传同一来源）；
- 写操作在服务端私有暂存目录（默认 <persistent_workspace_root>/.file-staging，
  与各工作区目录同级、同一文件系统）生成暂存并写 sidecar 元数据，经工作区占用槽
  与租约表互斥，``os.replace`` 原子提交；归属与权限规范化失败关闭。
"""
from __future__ import annotations

import base64
import binascii
import errno
import fnmatch
import hashlib
import json
import logging
import os
import re
import shutil
import stat
import time
import uuid
from contextlib import contextmanager
from dataclasses import dataclass
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Callable, Dict, Iterator, List, Mapping, Optional, Sequence, Tuple

from app.archive_pack import (
    DEFAULT_MAX_ENTRIES,
    EXCLUDED_NAMES,
    EXCLUDED_PREFIXES,
    EXCLUDED_SUFFIXES,
    _is_excluded,
)
from app.cloud.settings import CHILD_GID, CHILD_UID
from app.models import (
    AbortSandboxFileWriteReply,
    AbortSandboxFileWriteRequest,
    BeginSandboxFileWriteReply,
    BeginSandboxFileWriteRequest,
    DeleteSandboxFileReply,
    DeleteSandboxFileRequest,
    FinishSandboxFileWriteReply,
    FinishSandboxFileWriteRequest,
    GetSkillCatalogDigestReply,
    GetSkillCatalogDigestRequest,
    ListSandboxFilesReply,
    ListSandboxFilesRequest,
    ReadSandboxFileChunkReply,
    ReadSandboxFileChunkRequest,
    ReplaceSandboxFileTextReply,
    ReplaceSandboxFileTextRequest,
    SandboxFileEntry,
    SandboxFileError,
    SandboxFileMatch,
    SandboxSkippedReasons,
    SearchSandboxFilesReply,
    SearchSandboxFilesRequest,
    WriteSandboxFileChunkReply,
    WriteSandboxFileChunkRequest,
)

logger = logging.getLogger(__name__)

# 模型可见根前缀（方案 4.2）。
SANDBOX_PREFIX = "/sandbox/"
WORKSPACE_ROOT_MODEL = "/sandbox/workspace"
SKILLS_ROOT_MODEL = "/sandbox/skills"
INPUT_ROOT_MODEL = "/sandbox/input"

# 列举 / 读取 / 检索参数默认值与上限。
DEFAULT_LIST_MAX_ENTRIES = 200
LIST_MAX_ENTRIES_CAP = 2000
DEFAULT_READ_MAX_LINES = 200
READ_MAX_LINES_CAP = 2000
READ_MIN_MAX_BYTES = 4
DEFAULT_READ_MAX_BYTES = 1048576
DEFAULT_SEARCH_MAX_MATCHES = 100
SEARCH_MAX_MATCHES_CAP = 500
SEARCH_MAX_FILE_BYTES_CAP = 10 * 1024 * 1024
SEARCH_LINE_TEXT_MAX_CHARS = 500
MAX_EDIT_TEXT_BYTES = 1024 * 1024

# 暂存回收：无元数据的孤儿暂存按文件系统 mtime 超过 24 小时回收。
ORPHAN_STAGING_MAX_AGE_SECONDS = 24 * 3600
# 技能目录摘要缓存有效期（技能根为只读挂载）。
SKILL_DIGEST_CACHE_TTL_SECONDS = 300.0

# 归属与权限（与沙箱任务容器一致）：uid 10000 / gid 10001，目录 0755、文件 0644。
FILE_MODE = 0o644
DIR_MODE = 0o755
STAGING_DIR_MODE = 0o700
STAGING_FILE_MODE = 0o600
STAGING_DATA_FILE_NAME = "data"
STAGING_META_FILE_NAME = "meta.json"

# 敏感名单：按「相对路径任一段的基名」与「相对路径尾部两段」匹配（方案 4.2 规则 2）。
SENSITIVE_BASENAME_PATTERNS = (
    "*.pem",
    "*.key",
    "*.p12",
    "id_rsa*",
    "id_ed25519*",
    "credentials*",
    "secrets.*",
    "token.json",
    ".git-credentials",
)
SENSITIVE_TAIL_SEGMENTS = ((".docker", "config.json"),)

_SHA256_HEX_PATTERN = re.compile(r"^[0-9a-f]{64}$")

# 引用 archive_pack 的同一份常量（不复制、不重新定义，N-S-28）。
EXCLUDED_NAME_SOURCES = (EXCLUDED_NAMES, EXCLUDED_PREFIXES, EXCLUDED_SUFFIXES)


class FileOpError(Exception):
    """文件接口的业务拒绝：稳定错误码、中文消息与是否可重试。"""

    def __init__(self, code: str, message: str, *, retryable: bool = False):
        super().__init__(message)
        self.code = code
        self.message = message
        self.retryable = retryable

    def to_payload(self) -> SandboxFileError:
        return SandboxFileError(
            code=self.code, message=self.message, retryable=self.retryable
        )


@dataclass(frozen=True)
class ResolvedPath:
    """规范模型可见路径及其对应的宿主机根与相对段。"""

    canonical: str
    root: str  # "workspace" | "skills" | "input"
    input_root: str  # 仅 root == "input" 时为根名
    segments: Tuple[str, ...]
    read_only: bool


# ----------------------------------------------------------------------
# 路径解析与安全规则
# ----------------------------------------------------------------------
def _sensitive_hit(segments: Sequence[str]) -> Optional[str]:
    """返回命中的敏感项（段名或尾部两段），未命中返回 None。"""
    for seg in segments:
        for pattern in SENSITIVE_BASENAME_PATTERNS:
            if fnmatch.fnmatchcase(seg, pattern):
                return seg
    if len(segments) >= 2:
        tail = (segments[-2], segments[-1])
        for pair in SENSITIVE_TAIL_SEGMENTS:
            if tail == pair:
                return "/".join(pair)
    return None


def validate_path_segments(segments: Sequence[str]) -> None:
    """按固定顺序检查相对路径各段：云端排除名单 → 敏感名单 → 隐藏段（N-13、N-39）。"""
    for seg in segments:
        if _is_excluded(seg):
            raise FileOpError(
                "EXCLUDED_NAME",
                f"该名字在云端同步排除名单中，文件接口不允许创建：{seg}",
            )
    hit = _sensitive_hit(segments)
    if hit is not None:
        raise FileOpError("SENSITIVE_FILE_FORBIDDEN", f"命中敏感文件名单：{hit}")
    for seg in segments:
        if seg.startswith("."):
            raise FileOpError("HIDDEN_FILE_FORBIDDEN", f"不允许访问隐藏文件或目录：{seg}")


def _resolve_model_path(
    path: str,
    *,
    root: str,
    input_root: str,
    input_roots: Mapping[str, Path],
) -> ResolvedPath:
    raw = path if path is not None else ""
    if raw == "":
        raise FileOpError("INVALID_ARGUMENT", "路径不能为空")
    if "\x00" in raw:
        raise FileOpError("INVALID_ARGUMENT", "路径包含非法字符")
    if raw.startswith("/"):
        if not raw.startswith(SANDBOX_PREFIX):
            raise FileOpError("PATH_OUT_OF_SCOPE", "只能访问 /sandbox/ 下的路径")
        model_path = raw
    else:
        # 相对路径一律以工作区根为基准解析成规范模型可见路径。
        model_path = WORKSPACE_ROOT_MODEL + "/" + raw
    raw_segments = model_path[len(SANDBOX_PREFIX):].split("/")
    if any(part == ".." for part in raw_segments):
        raise FileOpError("PATH_TRAVERSAL", "不允许上级路径跳转")
    segments = [part for part in raw_segments if part not in ("", ".")]
    if not segments:
        raise FileOpError("PATH_OUT_OF_SCOPE", "只能访问 /sandbox/ 下的路径")
    head = segments[0]
    if head == "workspace":
        derived_root, derived_input = "workspace", ""
        rel = segments[1:]
    elif head == "skills":
        derived_root, derived_input = "skills", ""
        rel = segments[1:]
    elif head == "input":
        if len(segments) < 2:
            raise FileOpError(
                "INVALID_ARGUMENT", "输入路径缺少根名：/sandbox/input/<根名>/..."
            )
        root_name = segments[1]
        if root_name not in input_roots:
            raise FileOpError("INVALID_ARGUMENT", f"未知的输入根名：{root_name}")
        derived_root, derived_input = "input", root_name
        rel = segments[2:]
    else:
        raise FileOpError(
            "PATH_OUT_OF_SCOPE", "只能访问 /sandbox/ 下的工作区、技能与输入目录"
        )
    validate_path_segments(rel)

    # root / input_root 冗余声明的取值与一致性校验（只在本服务一处，S11）：
    # 空字符串等价于未提供；非空值必须与 path 推导出的根一致。
    root_value = (root or "").strip()
    if root_value and root_value not in ("workspace", "skills", "input"):
        raise FileOpError(
            "INVALID_ARGUMENT", "root 只接受 workspace、skills、input"
        )
    input_root_value = (input_root or "").strip()
    if input_root_value and input_root_value not in input_roots:
        raise FileOpError(
            "INVALID_ARGUMENT", f"input_root 不是已配置的输入根名：{input_root_value}"
        )
    if root_value and root_value != derived_root:
        raise FileOpError(
            "INVALID_ARGUMENT",
            f"root 与 path 不一致：root={root_value}，path 对应 {derived_root}",
        )
    if input_root_value and (
        derived_root != "input" or input_root_value != derived_input
    ):
        raise FileOpError(
            "INVALID_ARGUMENT",
            f"input_root 与 path 不一致：input_root={input_root_value}",
        )

    rel_tuple = tuple(rel)
    if derived_root == "workspace":
        base = WORKSPACE_ROOT_MODEL
    elif derived_root == "skills":
        base = SKILLS_ROOT_MODEL
    else:
        base = f"{INPUT_ROOT_MODEL}/{derived_input}"
    canonical = f"{base}/{'/'.join(rel_tuple)}" if rel_tuple else base
    return ResolvedPath(
        canonical=canonical,
        root=derived_root,
        input_root=derived_input,
        segments=rel_tuple,
        read_only=derived_root != "workspace",
    )


def resolve_model_path(
    path: str,
    *,
    root: str = "",
    input_root: str = "",
    input_roots: Optional[Mapping[str, Path]] = None,
) -> ResolvedPath:
    """公开入口：把模型可见 path 解析成规范路径并完成全部路径安全校验。"""
    roots: Mapping[str, Path] = input_roots if input_roots is not None else {}
    return _resolve_model_path(
        path, root=root, input_root=input_root, input_roots=roots
    )


# ----------------------------------------------------------------------
# 低层文件系统帮助：目录 fd 步进、类型判定、归属权限、文本读取
# ----------------------------------------------------------------------
def _normalize_fd_ownership(fd: int, *, directory: bool) -> None:
    """归属与权限规范化；任一步失败都失败关闭（N-S-17）。"""
    try:
        os.fchown(fd, CHILD_UID, CHILD_GID)
        os.fchmod(fd, DIR_MODE if directory else FILE_MODE)
    except OSError as error:
        raise FileOpError(
            "OWNERSHIP_NORMALIZATION_FAILED", "文件归属或权限设置失败"
        ) from error


def _lstat_name(parent_fd: int, name: str) -> Optional[os.stat_result]:
    try:
        return os.stat(name, dir_fd=parent_fd, follow_symlinks=False)
    except FileNotFoundError:
        return None


def _classify_stat(st: Optional[os.stat_result]) -> str:
    if st is None:
        return "missing"
    mode = st.st_mode
    if stat.S_ISLNK(mode):
        return "symlink"
    if stat.S_ISDIR(mode):
        return "dir"
    if stat.S_ISREG(mode):
        return "regular"
    return "special"


def _open_directory_root(path: Path) -> Iterator[int]:
    try:
        fd = os.open(str(path), os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
    except OSError as error:
        if error.errno == errno.ELOOP:
            raise FileOpError("SYMLINK_FORBIDDEN", "不允许通过软链接访问") from error
        if error.errno in (errno.ENOENT, errno.ENOTDIR):
            raise FileOpError("FILE_NOT_FOUND", "文件或目录不存在") from error
        raise
    return fd


@contextmanager
def _root_fd_context(path: Path) -> Iterator[int]:
    fd = _open_directory_root(path)
    try:
        yield fd
    finally:
        os.close(fd)


class _DirChain:
    """从根目录 fd 逐段 O_NOFOLLOW 步进的目录链，记录本次新建目录以便失败回滚。"""

    def __init__(self, root_fd: int):
        self._root_fd = root_fd
        self._opened: List[int] = []
        # (父目录 fd, 目录名, 该新建目录的 fd)
        self._created: List[Tuple[int, str, int]] = []
        self.committed = False

    def open_parent(self, segments: Sequence[str], *, create: bool) -> int:
        fd = self._root_fd
        for seg in segments:
            fd = self._step(fd, seg, create=create)
        return fd

    def _step(self, parent_fd: int, name: str, *, create: bool) -> int:
        # 先用 no-follow 的 lstat 分类，保证「父目录是符号链接」在 Linux 与
        # macOS 上口径一致（macOS 对 O_DIRECTORY|O_NOFOLLOW 打开软链接报
        # ENOTDIR 而非 ELOOP），再以 O_NOFOLLOW 打开目录做竞态防线。
        state = _classify_stat(_lstat_name(parent_fd, name))
        if state == "symlink":
            raise FileOpError("SYMLINK_FORBIDDEN", "不允许通过软链接访问")
        if state == "missing":
            if create:
                return self._create_dir(parent_fd, name)
            raise FileOpError("FILE_NOT_FOUND", "文件或目录不存在")
        if state != "dir":
            raise FileOpError("FILE_NOT_FOUND", "文件或目录不存在")
        try:
            child_fd = os.open(
                name,
                os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW,
                dir_fd=parent_fd,
            )
        except OSError as error:
            if error.errno == errno.ELOOP:
                raise FileOpError(
                    "SYMLINK_FORBIDDEN", "不允许通过软链接访问"
                ) from error
            if error.errno in (errno.ENOENT, errno.ENOTDIR):
                if _classify_stat(_lstat_name(parent_fd, name)) == "symlink":
                    raise FileOpError(
                        "SYMLINK_FORBIDDEN", "不允许通过软链接访问"
                    ) from error
                raise FileOpError("FILE_NOT_FOUND", "文件或目录不存在") from error
            raise
        self._opened.append(child_fd)
        return child_fd

    def _create_dir(self, parent_fd: int, name: str) -> int:
        created_by_us = False
        try:
            os.mkdir(name, DIR_MODE, dir_fd=parent_fd)
            created_by_us = True
        except FileExistsError:
            created_by_us = False
        except OSError as error:
            raise FileOpError(
                "OWNERSHIP_NORMALIZATION_FAILED", "文件归属或权限设置失败"
            ) from error
        try:
            child_fd = os.open(
                name,
                os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW,
                dir_fd=parent_fd,
            )
        except OSError as error:
            if created_by_us:
                try:
                    os.rmdir(name, dir_fd=parent_fd)
                except OSError:
                    pass
            if error.errno == errno.ELOOP:
                raise FileOpError(
                    "SYMLINK_FORBIDDEN", "不允许通过软链接访问"
                ) from error
            if error.errno in (errno.ENOENT, errno.ENOTDIR):
                if _classify_stat(_lstat_name(parent_fd, name)) == "symlink":
                    raise FileOpError(
                        "SYMLINK_FORBIDDEN", "不允许通过软链接访问"
                    ) from error
                raise FileOpError("FILE_NOT_FOUND", "文件或目录不存在") from error
            raise
        self._opened.append(child_fd)
        if created_by_us:
            self._created.append((parent_fd, name, child_fd))
            try:
                _normalize_fd_ownership(child_fd, directory=True)
            except FileOpError:
                raise
        return child_fd

    def cleanup_created(self) -> None:
        """删除本次新建的目录（自深向浅、只删空目录），失败的忽略。"""
        for parent_fd, name, child_fd in reversed(self._created):
            if child_fd in self._opened:
                self._opened.remove(child_fd)
                try:
                    os.close(child_fd)
                except OSError:
                    pass
            try:
                os.rmdir(name, dir_fd=parent_fd)
            except OSError:
                pass
        self._created.clear()

    def close(self) -> None:
        for fd in reversed(self._opened):
            try:
                os.close(fd)
            except OSError:
                pass
        self._opened.clear()


@contextmanager
def _dir_chain(root_fd: int) -> Iterator[_DirChain]:
    chain = _DirChain(root_fd)
    try:
        yield chain
    finally:
        if not chain.committed:
            chain.cleanup_created()
        chain.close()


def _open_regular_file_fd(parent_fd: int, name: str) -> int:
    """以 O_NOFOLLOW|O_NONBLOCK 打开常规文件并核对类型与 inode。"""
    st = _lstat_name(parent_fd, name)
    state = _classify_stat(st)
    if state == "missing":
        raise FileOpError("FILE_NOT_FOUND", "文件或目录不存在")
    if state == "symlink":
        raise FileOpError("SYMLINK_FORBIDDEN", "不允许通过软链接访问")
    if state == "dir":
        raise FileOpError("IS_DIRECTORY", "目标是一个目录")
    if state == "special":
        raise FileOpError("NOT_A_FILE", "只允许访问常规文件")
    try:
        fd = os.open(
            name,
            os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK,
            dir_fd=parent_fd,
        )
    except OSError as error:
        if error.errno == errno.ELOOP:
            raise FileOpError("SYMLINK_FORBIDDEN", "不允许通过软链接访问") from error
        if error.errno == errno.ENOENT:
            raise FileOpError("FILE_NOT_FOUND", "文件或目录不存在") from error
        raise
    try:
        fst = os.fstat(fd)
        if not stat.S_ISREG(fst.st_mode):
            if stat.S_ISDIR(fst.st_mode):
                raise FileOpError("IS_DIRECTORY", "目标是一个目录")
            raise FileOpError("NOT_A_FILE", "只允许访问常规文件")
        if (fst.st_dev, fst.st_ino) != (st.st_dev, st.st_ino):
            raise FileOpError("INVALID_ARGUMENT", "文件在校验后被替换，请重试")
    except BaseException:
        os.close(fd)
        raise
    return fd


def _read_all_fd(fd: int, *, limit: int, too_large_message: str) -> bytes:
    st = os.fstat(fd)
    if st.st_size > limit:
        raise FileOpError("FILE_TOO_LARGE", too_large_message)
    chunks: List[bytes] = []
    total = 0
    while True:
        chunk = os.read(fd, 1024 * 1024)
        if not chunk:
            break
        total += len(chunk)
        if total > limit:
            raise FileOpError("FILE_TOO_LARGE", too_large_message)
        chunks.append(chunk)
    return b"".join(chunks)


class _TooLargeDuringRead(Exception):
    """检索读取时文件超过 max_file_bytes（内部信号，转成 skipped_reasons）。"""


def _read_limited_fd(fd: int, *, limit: int) -> bytes:
    chunks: List[bytes] = []
    total = 0
    while True:
        chunk = os.read(fd, 1024 * 1024)
        if not chunk:
            break
        total += len(chunk)
        if total > limit:
            raise _TooLargeDuringRead()
        chunks.append(chunk)
    return b"".join(chunks)


def _write_all(fd: int, data: bytes) -> None:
    view = memoryview(data)
    written = 0
    while written < len(view):
        count = os.write(fd, view[written:])
        if count <= 0:
            raise OSError(errno.EIO, "short write")
        written += count


def _sorted_dir_entries(dir_fd: int) -> List[Tuple[str, os.stat_result]]:
    with os.scandir(dir_fd) as iterator:
        names = sorted(entry.name for entry in iterator)
    entries: List[Tuple[str, os.stat_result]] = []
    for name in names:
        try:
            st = os.stat(name, dir_fd=dir_fd, follow_symlinks=False)
        except OSError:
            continue
        entries.append((name, st))
    return entries


def _scan_workspace_stats(root_fd: int) -> Tuple[int, int]:
    """按云端 scan_workspace 口径统计工作区常规文件数与本区总字节数。

    目录名命中 archive_pack._is_excluded 的整棵子树剪枝不计入；符号链接、
    FIFO/套接字/设备等特殊文件跳过；不在排除名单里的点开头常规文件照常计入。
    """
    count = 0
    total = 0
    stack = [root_fd]
    opened: List[int] = []
    try:
        while stack:
            fd = stack.pop()
            for name, st in _sorted_dir_entries(fd):
                if _is_excluded(name):
                    continue
                mode = st.st_mode
                if stat.S_ISLNK(mode):
                    continue
                if stat.S_ISDIR(mode):
                    try:
                        child_fd = os.open(
                            name,
                            os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW,
                            dir_fd=fd,
                        )
                    except OSError:
                        continue
                    stack.append(child_fd)
                    opened.append(child_fd)
                elif stat.S_ISREG(mode):
                    count += 1
                    total += st.st_size
    finally:
        for fd in opened:
            try:
                os.close(fd)
            except OSError:
                pass
    return count, total


def _probe_target(root_fd: int, segments: Sequence[str]) -> Tuple[str, Optional[os.stat_result]]:
    """在给定根 fd 下探测目标条目（不创建任何东西）；父目录缺失视为目标缺失。"""
    if not segments:
        return "dir", None
    try:
        with _dir_chain(root_fd) as chain:
            parent_fd = chain.open_parent(segments[:-1], create=False)
            st = _lstat_name(parent_fd, segments[-1])
            return _classify_stat(st), st
    except FileOpError as error:
        if error.code == "FILE_NOT_FOUND":
            return "missing", None
        raise


def _decode_text(data: bytes) -> str:
    if b"\x00" in data:
        raise FileOpError("BINARY_FILE", "该文件不是文本文件，请用 executePython 处理")
    try:
        return data.decode("utf-8")
    except UnicodeDecodeError:
        raise FileOpError(
            "BINARY_FILE", "该文件不是文本文件，请用 executePython 处理"
        ) from None


def _split_lines_bytes(data: bytes) -> List[bytes]:
    """按 b"\\n" 切行并保留行尾字节（不做换行归一化，CRLF 的 \\r 留在行内）。"""
    if not data:
        return []
    parts = data.split(b"\n")
    lines = [part + b"\n" for part in parts[:-1]]
    if parts[-1]:
        lines.append(parts[-1])
    return lines


def _utf8_prefix_length(data: bytes, max_length: int) -> int:
    """取不超过 max_length 且结束于 UTF-8 码点边界的最长前缀长度（保证 >= 1）。"""
    if max_length >= len(data):
        return len(data)
    cut = max_length
    while cut > 0 and (data[cut] & 0xC0) == 0x80:
        cut -= 1
    return max(cut, 0)


def _split_text_lines(text: str) -> List[str]:
    if text == "":
        return []
    lines = text.split("\n")
    if lines and lines[-1] == "" and text.endswith("\n"):
        lines.pop()
    return lines


def _is_sensitive_name(name: str) -> bool:
    return any(fnmatch.fnmatchcase(name, pattern) for pattern in SENSITIVE_BASENAME_PATTERNS)


def _name_filtered_out(name: str) -> bool:
    """列举/检索遍历时的条目名过滤：排除名单、敏感名、隐藏名字一律不进入遍历。"""
    return _is_excluded(name) or _is_sensitive_name(name) or name.startswith(".")


def _normalize_sha256(value: Optional[str], *, field_name: str, allow_empty: bool) -> str:
    text = (value or "").strip().lower()
    if text.startswith("sha256:"):
        text = text[len("sha256:"):]
    if not text:
        if allow_empty:
            return ""
        raise FileOpError("INVALID_ARGUMENT", f"{field_name} 不能为空")
    if not _SHA256_HEX_PATTERN.fullmatch(text):
        raise FileOpError(
            "INVALID_ARGUMENT", f"{field_name} 必须是 64 位 SHA-256 十六进制"
        )
    return text


def _parse_upload_id(value: Optional[str]) -> Optional[str]:
    text = (value or "").strip()
    if not text:
        return None
    try:
        return str(uuid.UUID(text))
    except (ValueError, AttributeError, TypeError):
        return None


def _decode_base64_chunk(data: Optional[str]) -> bytes:
    text = data or ""
    if text == "":
        return b""
    padded = text + "=" * ((4 - len(text) % 4) % 4)
    try:
        return base64.b64decode(padded.encode("ascii"), validate=True)
    except (binascii.Error, ValueError, UnicodeEncodeError):
        raise FileOpError("INVALID_ARGUMENT", "分块数据不是合法的 Base64") from None


def _build_matcher(pattern: str, regex: bool, case_sensitive: bool) -> Callable[[str], bool]:
    if regex:
        flags = 0 if case_sensitive else re.IGNORECASE
        try:
            compiled = re.compile(pattern, flags)
        except re.error as error:
            raise FileOpError("SEARCH_PATTERN_INVALID", f"检索正则表达式无效：{error}") from None
        return lambda line: compiled.search(line) is not None
    needle = pattern if case_sensitive else pattern.lower()

    def _match(line: str) -> bool:
        haystack = line if case_sensitive else line.lower()
        return needle in haystack

    return _match


def _mib_label(limit_bytes: int) -> str:
    if limit_bytes % (1024 * 1024) == 0:
        return f"{limit_bytes // (1024 * 1024)} MiB"
    return f"{limit_bytes} 字节"


def _error_from_outcome(outcome: str) -> FileOpError:
    if outcome == "WORKSPACE_BUSY":
        return FileOpError(
            "WORKSPACE_BUSY",
            "工作区正在执行沙箱任务或另一个写操作，请稍后重试",
            retryable=True,
        )
    if outcome == "WORKSPACE_NOT_FOUND":
        return FileOpError("WORKSPACE_NOT_FOUND", "工作区不存在")
    if outcome == "WORKSPACE_DIRTY":
        return FileOpError(
            "WORKSPACE_DIRTY", "工作区处于 dirty 状态，暂时不能使用（当前状态：dirty）"
        )
    if outcome == "WORKSPACE_DELETING":
        return FileOpError("WORKSPACE_DELETING", "工作区正在删除或已封存")
    if outcome == "WORKSPACE_DELETED":
        return FileOpError("WORKSPACE_DELETED", "工作区已删除（当前状态：deleted）")
    return FileOpError(
        "WORKSPACE_BUSY",
        "工作区正在执行沙箱任务或另一个写操作，请稍后重试",
        retryable=True,
    )


def _error_from_recheck(recheck: Any) -> FileOpError:
    outcome = getattr(recheck, "outcome", "WORKSPACE_BUSY")
    status = getattr(recheck, "status", None)
    status_text = str(status).lower() if status else ""
    if outcome == "WORKSPACE_DELETING":
        if status_text:
            return FileOpError(
                "WORKSPACE_DELETING", f"工作区正在删除或已封存（当前状态：{status_text}）"
            )
        return FileOpError("WORKSPACE_DELETING", "工作区正在删除或已封存")
    if outcome == "WORKSPACE_DIRTY":
        suffix = f"（当前状态：{status_text}）" if status_text else ""
        return FileOpError("WORKSPACE_DIRTY", f"工作区处于 dirty 状态，暂时不能使用{suffix}")
    return _error_from_outcome(outcome)


# ----------------------------------------------------------------------
# 服务
# ----------------------------------------------------------------------
class FileOpsService:
    """受控单文件接口的服务对象：路由只做协议转换与错误映射。"""

    def __init__(
        self,
        *,
        persistent_workspace_root: Path,
        staging_root: Path,
        skill_root: Optional[Path],
        input_roots: Mapping[str, Path],
        upload_max_bytes: int,
        chunk_bytes: int,
        holder_ttl_seconds: float,
        archive_max_entries: Optional[Callable[[], int]] = None,
        store_provider: Optional[Callable[[], Any]] = None,
        wake: Optional[Callable[[str], None]] = None,
        clock: Callable[[], float] = time.time,
        monotonic_clock: Callable[[], float] = time.monotonic,
    ):
        if upload_max_bytes <= 0:
            raise ValueError("upload_max_bytes must be positive")
        if chunk_bytes < READ_MIN_MAX_BYTES:
            raise ValueError(f"chunk_bytes must be >= {READ_MIN_MAX_BYTES}")
        if holder_ttl_seconds <= 0:
            raise ValueError("holder_ttl_seconds must be positive")
        self._root = Path(os.path.realpath(str(persistent_workspace_root)))
        self._staging_root = Path(staging_root)
        self._skill_root = (
            Path(os.path.realpath(str(skill_root))) if skill_root is not None else None
        )
        self._input_roots = {
            name: Path(os.path.realpath(str(path)))
            for name, path in dict(input_roots).items()
        }
        self._upload_max_bytes = int(upload_max_bytes)
        self._chunk_bytes = int(chunk_bytes)
        self._holder_ttl_seconds = float(holder_ttl_seconds)
        self._archive_max_entries_provider = archive_max_entries
        self._store_provider = store_provider
        self._wake = wake
        self._clock = clock
        self._monotonic_clock = monotonic_clock
        self._skill_digest_cache: Optional[Dict[str, Any]] = None

    # ------------------------------------------------------------------ 基础访问

    @property
    def chunk_bytes(self) -> int:
        return self._chunk_bytes

    @property
    def upload_max_bytes(self) -> int:
        return self._upload_max_bytes

    @property
    def skill_root(self) -> Optional[Path]:
        return self._skill_root

    def _file_too_large_message(self) -> str:
        return f"文件大小超过 {_mib_label(self._upload_max_bytes)} 上限"

    def _workspace_too_large_message(self) -> str:
        return f"工作区总大小超过 {_mib_label(self._upload_max_bytes)} 上限"

    def _archive_max_entries(self) -> int:
        if self._archive_max_entries_provider is None:
            return DEFAULT_MAX_ENTRIES
        value = self._archive_max_entries_provider()
        if value is None:
            return DEFAULT_MAX_ENTRIES
        return int(value)

    def _require_store(self) -> Any:
        store = self._store_provider() if self._store_provider is not None else None
        if store is None:
            raise RuntimeError("存储数据库未配置，文件接口不可用")
        return store

    def _maybe_store(self) -> Optional[Any]:
        if self._store_provider is None:
            return None
        return self._store_provider()

    def _wake_safely(self, workspace_id: str) -> None:
        if self._wake is None:
            return
        try:
            self._wake(workspace_id)
        except Exception:
            logger.exception(
                "SANDBOX_FILE_WAKE_FAILED workspace=%s", workspace_id
            )

    def _workspace_host_dir(self, workspace_id: str) -> Path:
        if (
            not workspace_id
            or "/" in workspace_id
            or "\\" in workspace_id
            or "\x00" in workspace_id
            or workspace_id in (".", "..")
        ):
            raise FileOpError("WORKSPACE_NOT_FOUND", "工作区不存在")
        return self._root / workspace_id

    def _verify_workspace(self, request: Any) -> Any:
        run_id = (getattr(request, "run_id", "") or "").strip()
        workspace_id = (getattr(request, "workspace_id", "") or "").strip()
        if not workspace_id:
            raise FileOpError("INVALID_ARGUMENT", "缺少 workspace_id")
        if not run_id:
            raise FileOpError("INVALID_ARGUMENT", "缺少 run_id")
        record = self._require_store().get_workspace(workspace_id)
        if record is None:
            raise FileOpError("WORKSPACE_NOT_FOUND", "工作区不存在")
        if str(record.run_id) != run_id:
            raise FileOpError("WORKSPACE_OWNERSHIP_MISMATCH", "工作区归属与当前运行不符")
        generation = (getattr(request, "workspace_generation", "") or "").strip()
        record_generation = str(record.generation)
        if generation and generation != record_generation:
            raise FileOpError(
                "WORKSPACE_IDENTITY_CONFLICT",
                f"工作区身份（代际）冲突：实际代际 {record_generation}，请求代际 {generation}",
            )
        status = getattr(record.status, "value", str(record.status))
        status = str(status).lower()
        if status != "active":
            self._raise_workspace_status(status)
        self._ensure_workspace_host_dir(str(record.workspace_id))
        return record

    def _ensure_workspace_host_dir(self, workspace_id: str) -> Path:
        """确保工作区宿主机目录已存在并已规范化归属与权限。

        新运行的工作区记录在第一次 ``acquireWorkspace`` 时建立，但宿主机目录此前只在
        ``executePython`` 启动沙箱任务时才由 ``security/session.py`` 的
        ``_prepare_persistent_workspace_dir`` 创建；文件工具可能先于 ``executePython``
        使用工作区（例如先 ``writeFile`` 再执行 Python），所以这里在确认工作区记录为
        ACTIVE 后按同一归属（10000:10001）与权限（目录 0755）补建目录。目录已存在但
        归属或权限不一致时（例如被 Docker 以 root 自动创建）同样重新规范化，失败关闭。
        """
        host_dir = self._workspace_host_dir(workspace_id)
        created_by_us = False
        try:
            os.mkdir(host_dir, DIR_MODE)
            created_by_us = True
        except FileExistsError:
            pass
        except FileNotFoundError:
            # 持久工作区根目录尚未创建时与基线一样补建父目录。
            try:
                os.makedirs(host_dir, mode=DIR_MODE, exist_ok=True)
            except OSError as error:
                raise FileOpError(
                    "OWNERSHIP_NORMALIZATION_FAILED", "文件归属或权限设置失败"
                ) from error
        except OSError as error:
            raise FileOpError(
                "OWNERSHIP_NORMALIZATION_FAILED", "文件归属或权限设置失败"
            ) from error
        fd = _open_directory_root(host_dir)
        try:
            st = os.fstat(fd)
            if (
                st.st_uid != CHILD_UID
                or st.st_gid != CHILD_GID
                or stat.S_IMODE(st.st_mode) != DIR_MODE
            ):
                _normalize_fd_ownership(fd, directory=True)
        except BaseException:
            os.close(fd)
            if created_by_us:
                try:
                    os.rmdir(host_dir)
                except OSError:
                    pass
            raise
        os.close(fd)
        return host_dir

    @staticmethod
    def _raise_workspace_status(status: str) -> None:
        if status == "dirty":
            raise FileOpError(
                "WORKSPACE_DIRTY", "工作区处于 dirty 状态，暂时不能使用（当前状态：dirty）"
            )
        if status in ("deleting", "sealed"):
            raise FileOpError(
                "WORKSPACE_DELETING", f"工作区正在删除或已封存（当前状态：{status}）"
            )
        if status == "deleted":
            raise FileOpError(
                "WORKSPACE_DELETED", "工作区已删除（当前状态：deleted）"
            )
        raise FileOpError(
            "WORKSPACE_DELETING", f"工作区当前状态不可用：{status}"
        )

    def _resolve(self, request: Any) -> ResolvedPath:
        return _resolve_model_path(
            getattr(request, "path", ""),
            root=getattr(request, "root", ""),
            input_root=getattr(request, "input_root", ""),
            input_roots=self._input_roots,
        )

    def _resolve_read(self, request: Any) -> Tuple[ResolvedPath, Path]:
        resolved = self._resolve(request)
        record = self._verify_workspace(request) if resolved.root == "workspace" else None
        return resolved, self._host_root_for(resolved, record)

    def _resolve_write(self, request: Any) -> Tuple[ResolvedPath, Any]:
        resolved = self._resolve(request)
        if resolved.read_only:
            raise FileOpError("READ_ONLY_ROOT", "只读目录不允许写入、修改或删除")
        record = self._verify_workspace(request)
        return resolved, record

    def _host_root_for(self, resolved: ResolvedPath, record: Any) -> Path:
        if resolved.root == "workspace":
            return self._workspace_host_dir(str(record.workspace_id))
        if resolved.root == "skills":
            if self._skill_root is None:
                raise FileOpError("FILE_NOT_FOUND", "技能目录未配置或不存在")
            return self._skill_root
        return self._input_roots[resolved.input_root]

    @staticmethod
    def _canonical_entry_path(resolved: ResolvedPath, rel_segments: Sequence[str]) -> str:
        rel = "/".join(rel_segments)
        if resolved.root == "workspace":
            base = WORKSPACE_ROOT_MODEL
        elif resolved.root == "skills":
            base = SKILLS_ROOT_MODEL
        else:
            base = f"{INPUT_ROOT_MODEL}/{resolved.input_root}"
        return f"{base}/{rel}" if rel else base

    # ------------------------------------------------------------------ 列举

    def list_files(self, request: ListSandboxFilesRequest) -> ListSandboxFilesReply:
        resolved = self._resolve(request)
        max_entries = request.max_entries
        if max_entries is None:
            max_entries = DEFAULT_LIST_MAX_ENTRIES
        if max_entries < 0:
            raise FileOpError("INVALID_ARGUMENT", "max_entries 不能为负数")
        if max_entries == 0:
            max_entries = DEFAULT_LIST_MAX_ENTRIES
        if max_entries > LIST_MAX_ENTRIES_CAP:
            max_entries = LIST_MAX_ENTRIES_CAP
        pattern = request.pattern or ""
        record = self._verify_workspace(request) if resolved.root == "workspace" else None
        host_root = self._host_root_for(resolved, record)

        entries: List[SandboxFileEntry] = []
        truncated = False
        stop = False
        opened_fds: List[int] = []
        with _root_fd_context(host_root) as root_fd:
            with _dir_chain(root_fd) as chain:
                try:
                    if resolved.segments:
                        parent_fd = chain.open_parent(resolved.segments[:-1], create=False)
                        name = resolved.segments[-1]
                        state = _classify_stat(_lstat_name(parent_fd, name))
                        if state == "missing":
                            raise FileOpError("FILE_NOT_FOUND", "文件或目录不存在")
                        if state == "symlink":
                            raise FileOpError("SYMLINK_FORBIDDEN", "不允许通过软链接访问")
                        if state == "special":
                            raise FileOpError("NOT_A_FILE", "只允许访问常规文件")
                        if state != "dir":
                            raise FileOpError("INVALID_ARGUMENT", "路径不是目录")
                        try:
                            target_fd = os.open(
                                name,
                                os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW,
                                dir_fd=parent_fd,
                            )
                        except OSError as error:
                            if error.errno == errno.ELOOP:
                                raise FileOpError(
                                    "SYMLINK_FORBIDDEN", "不允许通过软链接访问"
                                ) from error
                            raise
                        opened_fds.append(target_fd)
                        base_dir: Tuple[str, ...] = tuple(resolved.segments)
                    else:
                        target_fd = root_fd
                        base_dir = ()
                    stack: List[Tuple[Tuple[str, ...], int]] = [(base_dir, target_fd)]
                    while stack and not stop:
                        base, fd = stack.pop()
                        pending_dirs: List[Tuple[Tuple[str, ...], int]] = []
                        for child_name, st in _sorted_dir_entries(fd):
                            if _name_filtered_out(child_name):
                                continue
                            mode = st.st_mode
                            if stat.S_ISLNK(mode):
                                continue
                            if stat.S_ISDIR(mode):
                                kind = "dir"
                                if request.recursive:
                                    try:
                                        child_fd = os.open(
                                            child_name,
                                            os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW,
                                            dir_fd=fd,
                                        )
                                    except OSError:
                                        continue
                                    opened_fds.append(child_fd)
                                    pending_dirs.append((base + (child_name,), child_fd))
                            elif stat.S_ISREG(mode):
                                kind = "file"
                            else:
                                continue
                            if pattern and not fnmatch.fnmatchcase(child_name, pattern):
                                continue
                            if len(entries) >= max_entries:
                                truncated = True
                                stop = True
                                break
                            entries.append(
                                SandboxFileEntry(
                                    name=child_name,
                                    type=kind,
                                    size=st.st_size,
                                    mtime=int(st.st_mtime),
                                    path=self._canonical_entry_path(
                                        resolved, base + (child_name,)
                                    ),
                                )
                            )
                        for item in reversed(pending_dirs):
                            stack.append(item)
                finally:
                    for fd in opened_fds:
                        try:
                            os.close(fd)
                        except OSError:
                            pass
        return ListSandboxFilesReply(entries=entries, truncated=truncated)

    # ------------------------------------------------------------------ 分块读

    def read_file_chunk(
        self, request: ReadSandboxFileChunkRequest
    ) -> ReadSandboxFileChunkReply:
        resolved = self._resolve(request)
        start_line = request.start_line
        start_byte_offset = request.start_byte_offset
        max_lines = request.max_lines
        max_bytes = request.max_bytes
        if start_line < 1:
            raise FileOpError("INVALID_ARGUMENT", "起始行号必须大于等于 1")
        if start_byte_offset < 0:
            raise FileOpError("INVALID_ARGUMENT", "起始字节偏移不能为负数")
        if max_lines < 1:
            raise FileOpError("INVALID_ARGUMENT", "max_lines 必须大于等于 1")
        if max_bytes < READ_MIN_MAX_BYTES:
            raise FileOpError("INVALID_ARGUMENT", "max_bytes 不能小于 4")
        if max_lines > READ_MAX_LINES_CAP:
            max_lines = READ_MAX_LINES_CAP
        byte_cap = max(READ_MIN_MAX_BYTES, self._chunk_bytes)
        if max_bytes > byte_cap:
            max_bytes = byte_cap
        record = self._verify_workspace(request) if resolved.root == "workspace" else None
        host_root = self._host_root_for(resolved, record)
        if not resolved.segments:
            raise FileOpError("IS_DIRECTORY", "目标是一个目录，不能作为文件读取")
        with _root_fd_context(host_root) as root_fd:
            with _dir_chain(root_fd) as chain:
                parent_fd = chain.open_parent(resolved.segments[:-1], create=False)
                fd = _open_regular_file_fd(parent_fd, resolved.segments[-1])
                try:
                    data = _read_all_fd(
                        fd,
                        limit=self._upload_max_bytes,
                        too_large_message=self._file_too_large_message(),
                    )
                finally:
                    os.close(fd)
        text = _decode_text(data)
        del text  # 只用于二进制判定；按行切分直接基于原始字节，保住 CRLF
        lines = _split_lines_bytes(data)
        total_lines = len(lines)
        total_bytes = len(data)
        if start_line > total_lines:
            return ReadSandboxFileChunkReply(
                text="",
                start_line=start_line,
                start_byte_offset=start_byte_offset,
                line_count=0,
                total_lines=total_lines,
                total_bytes=total_bytes,
                next_line=total_lines + 1,
                next_byte_offset=0,
                eof=True,
                truncated_by_bytes=False,
                line_truncated=False,
            )
        first_line = lines[start_line - 1]
        if start_byte_offset > len(first_line):
            raise FileOpError("INVALID_ARGUMENT", "起始偏移超过该行长度")
        if (
            start_byte_offset not in (0, len(first_line))
            and (first_line[start_byte_offset] & 0xC0) == 0x80
        ):
            raise FileOpError("INVALID_ARGUMENT", "起始偏移不在字符边界上")

        parts: List[str] = []
        budget = max_bytes
        line_index = start_line
        offset = start_byte_offset
        line_count = 0
        truncated_by_bytes = False
        line_truncated = False
        next_line = start_line
        next_byte_offset = start_byte_offset
        while line_index <= total_lines:
            if line_count >= max_lines:
                break
            if budget == 0:
                truncated_by_bytes = True
                break
            remaining = lines[line_index - 1][offset:]
            if not remaining:
                line_index += 1
                offset = 0
                next_line = line_index
                next_byte_offset = 0
                continue
            if len(remaining) > budget:
                cut = _utf8_prefix_length(remaining, budget)
                if cut <= 0:
                    # 前几行已把预算消耗到不足以容纳本行首个多字节字符：
                    # 停在本行行首，不输出空前缀、不把半行记入 line_count，
                    # 保证 next_line/next_byte_offset 下一次调用能继续推进。
                    truncated_by_bytes = True
                    next_line = line_index
                    next_byte_offset = offset
                    break
                parts.append(remaining[:cut].decode("utf-8"))
                line_count += 1
                truncated_by_bytes = True
                line_truncated = True
                next_line = line_index
                next_byte_offset = offset + cut
                break
            parts.append(remaining.decode("utf-8"))
            budget -= len(remaining)
            line_count += 1
            line_index += 1
            offset = 0
            next_line = line_index
            next_byte_offset = 0
        eof = next_line > total_lines
        return ReadSandboxFileChunkReply(
            text="".join(parts),
            start_line=start_line,
            start_byte_offset=start_byte_offset,
            line_count=line_count,
            total_lines=total_lines,
            total_bytes=total_bytes,
            next_line=next_line,
            next_byte_offset=next_byte_offset,
            eof=eof,
            truncated_by_bytes=truncated_by_bytes,
            line_truncated=line_truncated,
        )

    # ------------------------------------------------------------------ 检索

    def search_files(self, request: SearchSandboxFilesRequest) -> SearchSandboxFilesReply:
        resolved = self._resolve(request)
        pattern = request.pattern or ""
        if pattern == "":
            raise FileOpError("SEARCH_PATTERN_INVALID", "检索表达式不能为空")
        max_matches = request.max_matches
        if max_matches is None or max_matches < 0:
            raise FileOpError("INVALID_ARGUMENT", "max_matches 不能为负数")
        if max_matches == 0:
            max_matches = DEFAULT_SEARCH_MAX_MATCHES
        if max_matches > SEARCH_MAX_MATCHES_CAP:
            max_matches = SEARCH_MAX_MATCHES_CAP
        max_file_bytes = request.max_file_bytes
        if max_file_bytes is None or max_file_bytes < 0:
            raise FileOpError("INVALID_ARGUMENT", "max_file_bytes 不能为负数")
        if max_file_bytes == 0:
            max_file_bytes = SEARCH_MAX_FILE_BYTES_CAP
        if max_file_bytes > SEARCH_MAX_FILE_BYTES_CAP:
            max_file_bytes = SEARCH_MAX_FILE_BYTES_CAP
        matcher = _build_matcher(
            pattern, bool(request.regex), bool(request.case_sensitive)
        )
        record = self._verify_workspace(request) if resolved.root == "workspace" else None
        host_root = self._host_root_for(resolved, record)

        matches: List[SandboxFileMatch] = []
        truncated = False
        stop = False
        skipped = {"binary": 0, "too_large": 0, "symlink": 0, "special": 0}
        opened_fds: List[int] = []

        def process_file(
            parent_fd: int,
            name: str,
            rel_segments: Tuple[str, ...],
            st: os.stat_result,
        ) -> None:
            nonlocal truncated, stop
            if st.st_size > max_file_bytes:
                skipped["too_large"] += 1
                return
            try:
                fd = _open_regular_file_fd(parent_fd, name)
            except FileOpError as error:
                if error.code == "SYMLINK_FORBIDDEN":
                    skipped["symlink"] += 1
                elif error.code in ("NOT_A_FILE", "IS_DIRECTORY"):
                    skipped["special"] += 1
                return
            try:
                try:
                    data = _read_limited_fd(fd, limit=max_file_bytes)
                except _TooLargeDuringRead:
                    skipped["too_large"] += 1
                    return
            finally:
                os.close(fd)
            if b"\x00" in data:
                skipped["binary"] += 1
                return
            try:
                text = data.decode("utf-8")
            except UnicodeDecodeError:
                skipped["binary"] += 1
                return
            canonical = self._canonical_entry_path(resolved, rel_segments)
            for line_number, line in enumerate(_split_text_lines(text), 1):
                if matcher(line):
                    if len(matches) >= max_matches:
                        truncated = True
                        stop = True
                        return
                    matches.append(
                        SandboxFileMatch(
                            path=canonical,
                            line_number=line_number,
                            line_text=line[:SEARCH_LINE_TEXT_MAX_CHARS],
                        )
                    )

        with _root_fd_context(host_root) as root_fd:
            with _dir_chain(root_fd) as chain:
                try:
                    if resolved.segments:
                        parent_fd = chain.open_parent(resolved.segments[:-1], create=False)
                        name = resolved.segments[-1]
                        st = _lstat_name(parent_fd, name)
                        state = _classify_stat(st)
                        if state == "missing":
                            raise FileOpError("FILE_NOT_FOUND", "文件或目录不存在")
                        if state == "symlink":
                            raise FileOpError("SYMLINK_FORBIDDEN", "不允许通过软链接访问")
                        if state == "special":
                            raise FileOpError("NOT_A_FILE", "只允许访问常规文件")
                        if state == "regular":
                            process_file(parent_fd, name, tuple(resolved.segments), st)
                            target_fd = None
                            base_dir: Tuple[str, ...] = ()
                        else:
                            try:
                                target_fd = os.open(
                                    name,
                                    os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW,
                                    dir_fd=parent_fd,
                                )
                            except OSError as error:
                                if error.errno == errno.ELOOP:
                                    raise FileOpError(
                                        "SYMLINK_FORBIDDEN", "不允许通过软链接访问"
                                    ) from error
                                raise
                            opened_fds.append(target_fd)
                            base_dir = tuple(resolved.segments)
                    else:
                        target_fd = root_fd
                        base_dir = ()
                    if target_fd is not None:
                        stack: List[Tuple[Tuple[str, ...], int]] = [(base_dir, target_fd)]
                        while stack and not stop:
                            base, fd = stack.pop()
                            pending_dirs: List[Tuple[Tuple[str, ...], int]] = []
                            for child_name, st in _sorted_dir_entries(fd):
                                if _name_filtered_out(child_name):
                                    continue
                                mode = st.st_mode
                                if stat.S_ISLNK(mode):
                                    skipped["symlink"] += 1
                                    continue
                                if stat.S_ISDIR(mode):
                                    try:
                                        child_fd = os.open(
                                            child_name,
                                            os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW,
                                            dir_fd=fd,
                                        )
                                    except OSError as error:
                                        if error.errno == errno.ELOOP:
                                            skipped["symlink"] += 1
                                        continue
                                    opened_fds.append(child_fd)
                                    pending_dirs.append((base + (child_name,), child_fd))
                                    continue
                                if not stat.S_ISREG(mode):
                                    skipped["special"] += 1
                                    continue
                                process_file(fd, child_name, base + (child_name,), st)
                                if stop:
                                    break
                            for item in reversed(pending_dirs):
                                stack.append(item)
                finally:
                    for fd in opened_fds:
                        try:
                            os.close(fd)
                        except OSError:
                            pass
        skipped_total = sum(skipped.values())
        return SearchSandboxFilesReply(
            matches=matches,
            match_count=len(matches),
            truncated=truncated,
            skipped_files=skipped_total,
            skipped_reasons=SandboxSkippedReasons(
                binary=skipped["binary"],
                too_large=skipped["too_large"],
                symlink=skipped["symlink"],
                special=skipped["special"],
            ),
        )

    # ------------------------------------------------------------------ 技能目录摘要

    def invalidate_skill_digest_cache(self) -> None:
        self._skill_digest_cache = None

    def get_skill_catalog_digest(
        self, request: Optional[GetSkillCatalogDigestRequest] = None
    ) -> GetSkillCatalogDigestReply:
        del request
        now = self._monotonic_clock()
        cache = self._skill_digest_cache
        if (
            cache is not None
            and cache.get("root") == self._skill_root
            and now < cache.get("expires_at", 0.0)
        ):
            return GetSkillCatalogDigestReply(**cache["result"])
        result = self._compute_skill_digest()
        if result["configured"]:
            self._skill_digest_cache = {
                "root": self._skill_root,
                "expires_at": now + SKILL_DIGEST_CACHE_TTL_SECONDS,
                "result": result,
            }
        return GetSkillCatalogDigestReply(**result)

    def _compute_skill_digest(self) -> Dict[str, Any]:
        root = self._skill_root
        if root is None:
            return {"configured": False, "digest": "", "file_count": 0, "total_bytes": 0}
        try:
            root_fd = os.open(str(root), os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW)
        except OSError as error:
            if error.errno in (errno.ENOENT, errno.ENOTDIR, errno.ELOOP):
                return {
                    "configured": False,
                    "digest": "",
                    "file_count": 0,
                    "total_bytes": 0,
                }
            raise
        files: List[Tuple[Tuple[str, ...], int, str]] = []
        opened: List[int] = []
        try:
            stack: List[Tuple[Tuple[str, ...], int]] = [((), root_fd)]
            while stack:
                base, fd = stack.pop()
                for name, st in _sorted_dir_entries(fd):
                    mode = st.st_mode
                    if stat.S_ISLNK(mode):
                        continue
                    if stat.S_ISDIR(mode):
                        try:
                            child_fd = os.open(
                                name,
                                os.O_RDONLY | os.O_DIRECTORY | os.O_NOFOLLOW,
                                dir_fd=fd,
                            )
                        except OSError:
                            continue
                        opened.append(child_fd)
                        stack.append((base + (name,), child_fd))
                        continue
                    if not stat.S_ISREG(mode):
                        continue
                    try:
                        file_fd = os.open(
                            name,
                            os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK,
                            dir_fd=fd,
                        )
                    except OSError:
                        continue
                    try:
                        fst = os.fstat(file_fd)
                        if not stat.S_ISREG(fst.st_mode):
                            continue
                        digest = hashlib.sha256()
                        size = 0
                        while True:
                            chunk = os.read(file_fd, 1024 * 1024)
                            if not chunk:
                                break
                            size += len(chunk)
                            digest.update(chunk)
                        files.append((base + (name,), size, digest.hexdigest()))
                    finally:
                        os.close(file_fd)
        finally:
            for fd in opened:
                try:
                    os.close(fd)
                except OSError:
                    pass
            os.close(root_fd)
        files.sort(key=lambda item: item[0])
        overall = hashlib.sha256()
        total_bytes = 0
        for rel_segments, size, file_digest in files:
            rel_path = "/".join(rel_segments)
            overall.update(rel_path.encode("utf-8"))
            overall.update(b"\x00")
            overall.update(str(size).encode("ascii"))
            overall.update(b"\x00")
            overall.update(file_digest.encode("ascii"))
            overall.update(b"\n")
            total_bytes += size
        return {
            "configured": True,
            "digest": "sha256:" + overall.hexdigest(),
            "file_count": len(files),
            "total_bytes": total_bytes,
        }

    # ------------------------------------------------------------------ 暂存与租约帮助

    def _ensure_staging_root(self) -> None:
        self._staging_root.mkdir(parents=True, exist_ok=True)

    def _upload_dir(self, upload_id: str) -> Path:
        return self._staging_root / upload_id

    def _expires_to_epoch(self, value: Any) -> float:
        if isinstance(value, datetime):
            moment = value if value.tzinfo is not None else value.replace(tzinfo=timezone.utc)
            return moment.timestamp()
        if isinstance(value, (int, float)):
            return float(value)
        return self._clock() + self._holder_ttl_seconds

    @staticmethod
    def _write_meta(upload_dir: Path, meta: Dict[str, Any]) -> None:
        meta_path = upload_dir / STAGING_META_FILE_NAME
        tmp_path = upload_dir / f".meta-{uuid.uuid4().hex}.tmp"
        payload = json.dumps(meta, ensure_ascii=False, sort_keys=True).encode("utf-8")
        fd = os.open(
            str(tmp_path),
            os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW,
            STAGING_FILE_MODE,
        )
        try:
            _write_all(fd, payload)
        finally:
            os.close(fd)
        try:
            os.replace(str(tmp_path), str(meta_path))
        except BaseException:
            try:
                os.unlink(str(tmp_path))
            except OSError:
                pass
            raise

    @staticmethod
    def _read_meta(upload_dir: Path) -> Optional[Dict[str, Any]]:
        meta_path = upload_dir / STAGING_META_FILE_NAME
        try:
            raw = meta_path.read_text(encoding="utf-8")
        except (OSError, UnicodeDecodeError):
            return None
        try:
            value = json.loads(raw)
        except ValueError:
            return None
        if not isinstance(value, dict):
            return None
        return value

    def _try_load_upload(self, upload_id: Optional[str]) -> Tuple[Optional[Dict[str, Any]], Optional[Path]]:
        canonical = _parse_upload_id(upload_id)
        if canonical is None:
            return None, None
        upload_dir = self._upload_dir(canonical)
        meta = self._read_meta(upload_dir)
        if meta is None:
            return None, upload_dir
        if str(meta.get("upload_id") or "") != canonical:
            return None, upload_dir
        return meta, upload_dir

    def _load_upload(self, upload_id: Optional[str]) -> Tuple[Dict[str, Any], Path]:
        meta, upload_dir = self._try_load_upload(upload_id)
        if meta is None or upload_dir is None:
            raise FileOpError("UPLOAD_NOT_FOUND", "上传会话不存在或已过期")
        return meta, upload_dir

    def _remove_path_quietly(self, path: Path) -> None:
        try:
            if path.is_symlink() or path.is_file():
                path.unlink(missing_ok=True)
                return
            if path.is_dir():
                shutil.rmtree(path)
        except OSError:
            logger.warning("SANDBOX_FILE_STAGING_REMOVE_FAILED path=%s", path, exc_info=True)

    def _cleanup_upload_dir(self, upload_dir: Path) -> None:
        # 先删元数据，确保提交成功后重试同一 upload_id 得到 UPLOAD_NOT_FOUND。
        meta_path = upload_dir / STAGING_META_FILE_NAME
        try:
            meta_path.unlink(missing_ok=True)
        except OSError:
            logger.warning("SANDBOX_FILE_META_REMOVE_FAILED path=%s", meta_path, exc_info=True)
        self._remove_path_quietly(upload_dir)

    def _make_replace_staging_dir(self) -> Path:
        self._ensure_staging_root()
        staging_dir = self._staging_root / f"replace-{uuid.uuid4()}"
        os.mkdir(str(staging_dir), STAGING_DIR_MODE)
        return staging_dir

    def _acquire_holder(self, workspace_id: str) -> str:
        holder_id = str(uuid.uuid4())
        admission = self._require_store().begin_file_holder(
            workspace_id, holder_id, self._holder_ttl_seconds
        )
        outcome = getattr(admission, "outcome", "WORKSPACE_BUSY")
        if outcome != "OK":
            raise _error_from_outcome(outcome)
        return holder_id

    def _release_quietly(self, workspace_id: str, holder_id: str) -> None:
        try:
            result = self._require_store().release_file_holder(workspace_id, holder_id)
        except Exception:
            logger.exception(
                "SANDBOX_FILE_HOLDER_RELEASE_FAILED workspace=%s holder=%s",
                workspace_id,
                holder_id,
            )
            return
        released = bool(getattr(result, "released", False)) if result is not None else False
        if released:
            self._wake_safely(workspace_id)

    def _release_after_commit(self, workspace_id: str, holder_id: str) -> None:
        self._require_store().release_file_holder(workspace_id, holder_id)
        # 释放后唤醒一次延后任务（同一工作区下被延后的排队任务不必等满 5 秒清扫）。
        self._wake_safely(workspace_id)

    # ------------------------------------------------------------------ 分块写

    def begin_write(self, request: BeginSandboxFileWriteRequest) -> BeginSandboxFileWriteReply:
        resolved, record = self._resolve_write(request)
        total_size = request.total_size
        if total_size is None:
            total_size = 0
        if total_size < 0:
            raise FileOpError("INVALID_ARGUMENT", "total_size 必须为非负整数")
        if total_size > self._upload_max_bytes:
            raise FileOpError("FILE_TOO_LARGE", self._file_too_large_message())
        expected_sha256 = _normalize_sha256(
            request.expected_sha256, field_name="expected_sha256", allow_empty=True
        )
        workspace_id = str(record.workspace_id)
        host_root = self._workspace_host_dir(workspace_id)
        with _root_fd_context(host_root) as root_fd:
            state, st = _probe_target(root_fd, resolved.segments)
            old_size = st.st_size if state == "regular" and st is not None else 0
            entry_delta = 0 if state == "regular" else 1
            current_count, current_total = _scan_workspace_stats(root_fd)
        if current_total + total_size - old_size > self._upload_max_bytes:
            raise FileOpError("WORKSPACE_TOO_LARGE", self._workspace_too_large_message())
        max_entries = self._archive_max_entries()
        if current_count + entry_delta > max_entries:
            raise FileOpError(
                "WORKSPACE_TOO_MANY_ENTRIES",
                f"工作区同步条目数超过 {max_entries} 条上限",
            )
        holder_id = str(uuid.uuid4())
        admission = self._require_store().begin_file_holder(
            workspace_id, holder_id, self._holder_ttl_seconds
        )
        outcome = getattr(admission, "outcome", "WORKSPACE_BUSY")
        if outcome != "OK":
            raise _error_from_outcome(outcome)
        upload_id = str(uuid.uuid4())
        upload_dir = self._upload_dir(upload_id)
        try:
            self._ensure_staging_root()
            os.mkdir(str(upload_dir), STAGING_DIR_MODE)
            data_path = upload_dir / STAGING_DATA_FILE_NAME
            fd = os.open(
                str(data_path),
                os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW,
                STAGING_FILE_MODE,
            )
            os.close(fd)
            meta = {
                "upload_id": upload_id,
                "workspace_id": workspace_id,
                "run_id": str(record.run_id),
                "path": resolved.canonical,
                "segments": list(resolved.segments),
                "total_size": total_size,
                "expected_sha256": expected_sha256,
                "bytes_written": 0,
                "holder_id": holder_id,
                "expires_at": self._expires_to_epoch(
                    getattr(admission, "expires_at", None)
                ),
                "created_at": self._clock(),
            }
            self._write_meta(upload_dir, meta)
        except BaseException:
            self._cleanup_upload_dir(upload_dir)
            self._release_quietly(workspace_id, holder_id)
            raise
        return BeginSandboxFileWriteReply(upload_id=upload_id)

    def write_chunk(self, request: WriteSandboxFileChunkRequest) -> WriteSandboxFileChunkReply:
        upload_id = _parse_upload_id(request.upload_id)
        if upload_id is None:
            raise FileOpError("UPLOAD_NOT_FOUND", "上传会话不存在或已过期")
        raw = _decode_base64_chunk(request.data)
        if len(raw) > self._chunk_bytes:
            raise FileOpError(
                "CHUNK_TOO_LARGE",
                f"分块超过 {_mib_label(self._chunk_bytes)} 上限，请分块发送",
            )
        meta, upload_dir = self._load_upload(upload_id)
        offset = request.offset
        if offset is None:
            offset = 0
        bytes_written = int(meta.get("bytes_written", 0))
        if offset != bytes_written:
            raise FileOpError("CHUNK_OUT_OF_ORDER", "分块偏移与已写入字节数不一致")
        if bytes_written + len(raw) > int(meta.get("total_size", 0)):
            raise FileOpError("INVALID_ARGUMENT", "写入数据超过声明的文件大小")
        workspace_id = str(meta.get("workspace_id") or "")
        holder_id = str(meta.get("holder_id") or "")
        new_expires = self._require_store().renew_file_holder(
            workspace_id, holder_id, self._holder_ttl_seconds
        )
        if new_expires is None:
            raise FileOpError(
                "WORKSPACE_BUSY",
                "工作区正在执行沙箱任务或另一个写操作，请稍后重试",
                retryable=True,
            )
        data_path = upload_dir / STAGING_DATA_FILE_NAME
        try:
            fd = os.open(str(data_path), os.O_WRONLY | os.O_APPEND | os.O_NOFOLLOW)
        except FileNotFoundError:
            raise FileOpError("UPLOAD_NOT_FOUND", "上传会话不存在或已过期") from None
        try:
            fst = os.fstat(fd)
            if not stat.S_ISREG(fst.st_mode) or fst.st_size != bytes_written:
                raise FileOpError("UPLOAD_SIZE_MISMATCH", "上传大小与声明不一致")
            _write_all(fd, raw)
        finally:
            os.close(fd)
        meta["bytes_written"] = bytes_written + len(raw)
        meta["expires_at"] = self._expires_to_epoch(new_expires)
        self._write_meta(upload_dir, meta)
        return WriteSandboxFileChunkReply(bytes_written=meta["bytes_written"])

    def finish_write(
        self, request: FinishSandboxFileWriteRequest
    ) -> FinishSandboxFileWriteReply:
        upload_id = _parse_upload_id(request.upload_id)
        if upload_id is None:
            raise FileOpError("UPLOAD_NOT_FOUND", "上传会话不存在或已过期")
        meta, upload_dir = self._load_upload(upload_id)
        data_path = upload_dir / STAGING_DATA_FILE_NAME
        workspace_id = str(meta.get("workspace_id") or "")
        holder_id = str(meta.get("holder_id") or "")
        total_size = int(meta.get("total_size", 0))
        # 1) 大小与摘要校验（暂存仍在，失败时保留会话供调用方 Abort 或续传排查）
        if int(meta.get("bytes_written", 0)) != total_size:
            raise FileOpError("UPLOAD_SIZE_MISMATCH", "上传大小与声明不一致")
        try:
            st_data = os.lstat(data_path)
        except FileNotFoundError:
            raise FileOpError("UPLOAD_NOT_FOUND", "上传会话不存在或已过期") from None
        if not stat.S_ISREG(st_data.st_mode) or st_data.st_size != total_size:
            raise FileOpError("UPLOAD_SIZE_MISMATCH", "上传大小与声明不一致")
        actual_hex = self._sha256_staging_file(data_path)
        expected_hex = str(meta.get("expected_sha256") or "")
        finish_hex = _normalize_sha256(
            request.sha256, field_name="sha256", allow_empty=True
        )
        if not expected_hex and not finish_hex:
            raise FileOpError("INVALID_ARGUMENT", "缺少文件摘要")
        if expected_hex and expected_hex != actual_hex:
            raise FileOpError("CHECKSUM_MISMATCH", "文件摘要校验不一致")
        if finish_hex and finish_hex != actual_hex:
            raise FileOpError("CHECKSUM_MISMATCH", "文件摘要校验不一致")

        # 2) 第一个短事务复核：状态 ACTIVE、持有者一致、租约未过期
        recheck = self._require_store().recheck_file_holder(workspace_id, holder_id)
        if getattr(recheck, "outcome", "") != "OK":
            self._cleanup_upload_dir(upload_dir)
            self._release_quietly(workspace_id, holder_id)
            raise _error_from_recheck(recheck)

        segments_value = meta.get("segments")
        segments = tuple(segments_value) if isinstance(segments_value, list) else ()
        canonical_path = meta.get("path")
        if not isinstance(canonical_path, str) or not canonical_path:
            canonical_path = self._canonical_entry_path(
                ResolvedPath(
                    canonical="",
                    root="workspace",
                    input_root="",
                    segments=segments,
                    read_only=False,
                ),
                segments,
            )
        target_existed = False
        host_root = self._workspace_host_dir(workspace_id)
        try:
            validate_path_segments(segments)
            if not segments:
                raise FileOpError("IS_DIRECTORY", "目标是一个目录，不能作为文件写入")
            with _root_fd_context(host_root) as root_fd:
                with _dir_chain(root_fd) as chain:
                    parent_fd = chain.open_parent(segments[:-1], create=True)
                    name = segments[-1]
                    st_target = _lstat_name(parent_fd, name)
                    state = _classify_stat(st_target)
                    if state == "symlink":
                        raise FileOpError("SYMLINK_FORBIDDEN", "不允许通过软链接访问")
                    if state == "dir":
                        raise FileOpError("IS_DIRECTORY", "目标是一个目录，不能作为文件写入")
                    if state == "special":
                        raise FileOpError("NOT_A_FILE", "只允许访问常规文件")
                    target_existed = state == "regular"
                    old_size = st_target.st_size if target_existed and st_target else 0
                    # 再次校验工作区总量与条目上限（按云端 scan_workspace 口径）
                    current_count, current_total = _scan_workspace_stats(root_fd)
                    if current_total + total_size - old_size > self._upload_max_bytes:
                        raise FileOpError(
                            "WORKSPACE_TOO_LARGE", self._workspace_too_large_message()
                        )
                    max_entries = self._archive_max_entries()
                    if current_count + (0 if target_existed else 1) > max_entries:
                        raise FileOpError(
                            "WORKSPACE_TOO_MANY_ENTRIES",
                            f"工作区同步条目数超过 {max_entries} 条上限",
                        )
                    # 暂存文件在 os.replace 之前完成 chown/chmod（失败关闭）
                    staging_fd = os.open(
                        str(data_path), os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK
                    )
                    try:
                        fst = os.fstat(staging_fd)
                        if not stat.S_ISREG(fst.st_mode):
                            raise FileOpError("NOT_A_FILE", "只允许访问常规文件")
                        _normalize_fd_ownership(staging_fd, directory=False)
                    finally:
                        os.close(staging_fd)
                    try:
                        os.replace(str(data_path), name, dst_dir_fd=parent_fd)
                    except OSError as error:
                        raise FileOpError("FINISH_REPLACE_FAILED", "写入目标文件失败") from error
                    chain.committed = True
        except FileOpError:
            self._cleanup_upload_dir(upload_dir)
            self._release_quietly(workspace_id, holder_id)
            raise
        except BaseException:
            self._cleanup_upload_dir(upload_dir)
            self._release_quietly(workspace_id, holder_id)
            raise

        # 3) 提交成功：立即删除暂存（独立于第二个短事务成败）
        self._cleanup_upload_dir(upload_dir)
        try:
            self._release_after_commit(workspace_id, holder_id)
        except Exception as error:
            logger.warning(
                "SANDBOX_FILE_FINISH_RELEASE_FAILED workspace=%s holder=%s error=%s",
                workspace_id,
                holder_id,
                error,
            )
            raise FileOpError(
                "FINISH_RELEASE_FAILED",
                "文件已写入，但释放工作区占用失败，请稍后核对文件内容",
            ) from error
        return FinishSandboxFileWriteReply(
            path=canonical_path,
            size_bytes=total_size,
            created=not target_existed,
        )

    def _sha256_staging_file(self, path: Path) -> str:
        fd = os.open(str(path), os.O_RDONLY | os.O_NOFOLLOW | os.O_NONBLOCK)
        try:
            fst = os.fstat(fd)
            if not stat.S_ISREG(fst.st_mode):
                raise FileOpError("UPLOAD_NOT_FOUND", "上传会话不存在或已过期")
            digest = hashlib.sha256()
            while True:
                chunk = os.read(fd, 1024 * 1024)
                if not chunk:
                    break
                digest.update(chunk)
            return digest.hexdigest()
        finally:
            os.close(fd)

    def abort_write(
        self, request: AbortSandboxFileWriteRequest
    ) -> AbortSandboxFileWriteReply:
        meta, upload_dir = self._try_load_upload(request.upload_id)
        if meta is None or upload_dir is None:
            return AbortSandboxFileWriteReply()
        self._cleanup_upload_dir(upload_dir)
        workspace_id = str(meta.get("workspace_id") or "")
        holder_id = str(meta.get("holder_id") or "")
        if workspace_id and holder_id:
            self._release_quietly(workspace_id, holder_id)
        return AbortSandboxFileWriteReply()

    # ------------------------------------------------------------------ 文本替换

    def replace_text(
        self, request: ReplaceSandboxFileTextRequest
    ) -> ReplaceSandboxFileTextReply:
        resolved = self._resolve(request)
        if resolved.read_only:
            raise FileOpError("READ_ONLY_ROOT", "只读目录不允许写入、修改或删除")
        old_text = request.old_text
        if old_text is None or old_text == "":
            raise FileOpError("INVALID_ARGUMENT", "待替换的旧文本不能为空")
        new_text = request.new_text if request.new_text is not None else ""
        if len(old_text.encode("utf-8")) + len(new_text.encode("utf-8")) > MAX_EDIT_TEXT_BYTES:
            raise FileOpError(
                "INVALID_ARGUMENT", "待替换文本总长度超过 1 MiB 上限，请改用 executePython 或写文件接口"
            )
        expected_replacements = request.expected_replacements
        if expected_replacements is None:
            expected_replacements = 1
        if expected_replacements < 1:
            raise FileOpError("INVALID_ARGUMENT", "期望替换次数必须大于等于 1")
        if not resolved.segments:
            raise FileOpError("IS_DIRECTORY", "目标是一个目录，不能替换文本")
        record = self._verify_workspace(request)
        workspace_id = str(record.workspace_id)
        holder_id = self._acquire_holder(workspace_id)
        staging_dir: Optional[Path] = None
        replacements = 0
        new_size = 0
        try:
            recheck = self._require_store().recheck_file_holder(workspace_id, holder_id)
            if getattr(recheck, "outcome", "") != "OK":
                raise _error_from_recheck(recheck)
            host_root = self._workspace_host_dir(workspace_id)
            staging_dir = self._make_replace_staging_dir()
            with _root_fd_context(host_root) as root_fd:
                with _dir_chain(root_fd) as chain:
                    parent_fd = chain.open_parent(resolved.segments[:-1], create=False)
                    name = resolved.segments[-1]
                    st = _lstat_name(parent_fd, name)
                    state = _classify_stat(st)
                    if state == "missing":
                        raise FileOpError("FILE_NOT_FOUND", "文件或目录不存在")
                    if state == "symlink":
                        raise FileOpError("SYMLINK_FORBIDDEN", "不允许通过软链接访问")
                    if state == "dir":
                        raise FileOpError("IS_DIRECTORY", "目标是一个目录，不能替换文本")
                    if state == "special":
                        raise FileOpError("NOT_A_FILE", "只允许访问常规文件")
                    fd = _open_regular_file_fd(parent_fd, name)
                    try:
                        old_data = _read_all_fd(
                            fd,
                            limit=self._upload_max_bytes,
                            too_large_message=self._file_too_large_message(),
                        )
                    finally:
                        os.close(fd)
                    old_size = st.st_size if st is not None else len(old_data)
                    content = _decode_text(old_data)
                    occurrences = content.count(old_text)
                    if occurrences == 0:
                        raise FileOpError("EDIT_TARGET_NOT_FOUND", "未找到待替换的文本")
                    if occurrences != expected_replacements:
                        raise FileOpError(
                            "EDIT_TARGET_NOT_UNIQUE",
                            f"待替换文本出现 {occurrences} 次，与期望的 {expected_replacements} 次不一致",
                        )
                    new_content = content.replace(old_text, new_text)
                    new_data = new_content.encode("utf-8")
                    new_size = len(new_data)
                    if new_size > self._upload_max_bytes:
                        raise FileOpError("FILE_TOO_LARGE", self._file_too_large_message())
                    _, current_total = _scan_workspace_stats(root_fd)
                    if current_total + new_size - old_size > self._upload_max_bytes:
                        raise FileOpError(
                            "WORKSPACE_TOO_LARGE", self._workspace_too_large_message()
                        )
                    staging_data = staging_dir / STAGING_DATA_FILE_NAME
                    sfd = os.open(
                        str(staging_data),
                        os.O_WRONLY | os.O_CREAT | os.O_EXCL | os.O_NOFOLLOW,
                        STAGING_FILE_MODE,
                    )
                    try:
                        _write_all(sfd, new_data)
                        _normalize_fd_ownership(sfd, directory=False)
                    finally:
                        os.close(sfd)
                    # 提交前再次预检目标类型：目标是符号链接时预检拒绝，不依赖内核 rename 行为
                    st_again = _lstat_name(parent_fd, name)
                    state_again = _classify_stat(st_again)
                    if state_again == "missing":
                        raise FileOpError("FILE_NOT_FOUND", "文件或目录不存在")
                    if state_again == "symlink":
                        raise FileOpError("SYMLINK_FORBIDDEN", "不允许通过软链接访问")
                    if state_again == "dir":
                        raise FileOpError("IS_DIRECTORY", "目标是一个目录，不能替换文本")
                    if state_again == "special":
                        raise FileOpError("NOT_A_FILE", "只允许访问常规文件")
                    try:
                        os.replace(str(staging_data), name, dst_dir_fd=parent_fd)
                    except OSError as error:
                        raise FileOpError("FINISH_REPLACE_FAILED", "写入目标文件失败") from error
                    replacements = occurrences
        except BaseException:
            if staging_dir is not None:
                self._remove_path_quietly(staging_dir)
            self._release_quietly(workspace_id, holder_id)
            raise
        if staging_dir is not None:
            self._remove_path_quietly(staging_dir)
        try:
            self._release_after_commit(workspace_id, holder_id)
        except Exception as error:
            logger.warning(
                "SANDBOX_FILE_REPLACE_RELEASE_FAILED workspace=%s holder=%s error=%s",
                workspace_id,
                holder_id,
                error,
            )
            raise FileOpError(
                "FINISH_RELEASE_FAILED",
                "替换已生效，但释放工作区占用失败，请稍后核对文件内容",
            ) from error
        return ReplaceSandboxFileTextReply(replacements=replacements, size_bytes=new_size)

    # ------------------------------------------------------------------ 删除

    def delete_file(self, request: DeleteSandboxFileRequest) -> DeleteSandboxFileReply:
        resolved = self._resolve(request)
        if resolved.read_only:
            raise FileOpError("READ_ONLY_ROOT", "只读目录不允许写入、修改或删除")
        if resolved.root == "workspace" and not resolved.segments:
            raise FileOpError("INVALID_ARGUMENT", "不允许删除工作区根")
        record = self._verify_workspace(request)
        workspace_id = str(record.workspace_id)
        holder_id = self._acquire_holder(workspace_id)
        deleted = False
        try:
            recheck = self._require_store().recheck_file_holder(workspace_id, holder_id)
            if getattr(recheck, "outcome", "") != "OK":
                raise _error_from_recheck(recheck)
            host_root = self._workspace_host_dir(workspace_id)
            with _root_fd_context(host_root) as root_fd:
                with _dir_chain(root_fd) as chain:
                    try:
                        parent_fd = chain.open_parent(resolved.segments[:-1], create=False)
                    except FileOpError as error:
                        if error.code == "FILE_NOT_FOUND":
                            parent_fd = None
                        else:
                            raise
                    if parent_fd is None:
                        deleted = False
                    else:
                        name = resolved.segments[-1]
                        state = _classify_stat(_lstat_name(parent_fd, name))
                        if state == "missing":
                            deleted = False
                        elif state == "symlink":
                            raise FileOpError("SYMLINK_FORBIDDEN", "不允许通过软链接访问")
                        elif state == "dir":
                            raise FileOpError("IS_DIRECTORY", "目标是一个目录，不能删除")
                        elif state == "special":
                            raise FileOpError("NOT_A_FILE", "只允许访问常规文件")
                        else:
                            try:
                                os.unlink(name, dir_fd=parent_fd)
                            except FileNotFoundError:
                                deleted = False
                            else:
                                deleted = True
        except BaseException:
            self._release_quietly(workspace_id, holder_id)
            raise
        try:
            self._release_after_commit(workspace_id, holder_id)
        except Exception as error:
            logger.warning(
                "SANDBOX_FILE_DELETE_RELEASE_FAILED workspace=%s holder=%s error=%s",
                workspace_id,
                holder_id,
                error,
            )
            raise FileOpError(
                "FINISH_RELEASE_FAILED",
                "文件已删除，但释放工作区占用失败，请稍后重试",
            ) from error
        return DeleteSandboxFileReply(deleted=deleted, path=resolved.canonical)

    # ------------------------------------------------------------------ 过期暂存清理

    def cleanup_expired_staging(self, batch: int = 100) -> Dict[str, int]:
        """服务启动时与周期任务调用的两类过期清理（N-15）。

        1) 租约表过期：``expires_at <= now()`` 的租约在同一事务删除租约行并
           仅在仍持有槽且状态为 ACTIVE/DIRTY 时清空占用槽；再删除对应暂存
           文件与元数据；最后为每个工作区唤醒一次延后任务。
        2) 暂存目录扫描：有元数据的按元数据 ``expires_at`` 判定过期；无元数据
           （元数据写入前崩溃留下）按文件系统 mtime 超过 24 小时回收。
        两者都不按本实例内存中的会话判断，多实例安全。
        """
        store = self._maybe_store()
        expired_by_holder: Dict[str, Any] = {}
        if store is not None:
            try:
                for item in store.expire_file_holders(batch) or []:
                    expired_by_holder[str(item.holder_id)] = item
            except Exception:
                logger.exception("SANDBOX_FILE_HOLDER_EXPIRE_FAILED")
        now = self._clock()
        removed_uploads = 0
        removed_orphans = 0
        try:
            with os.scandir(self._staging_root) as scanner:
                staging_entries = list(scanner)
        except FileNotFoundError:
            staging_entries = []
        except OSError:
            logger.warning(
                "SANDBOX_FILE_STAGING_SCAN_FAILED path=%s", self._staging_root, exc_info=True
            )
            staging_entries = []
        for entry in staging_entries:
            path = Path(entry.path)
            try:
                entry_stat = entry.stat(follow_symlinks=False)
            except OSError:
                continue
            if stat.S_ISDIR(entry_stat.st_mode) and not stat.S_ISLNK(entry_stat.st_mode):
                meta = self._read_meta(path)
            else:
                meta = None
            if meta is not None:
                holder_id = str(meta.get("holder_id") or "")
                if holder_id and holder_id in expired_by_holder:
                    self._remove_path_quietly(path)
                    removed_uploads += 1
                    continue
                expires_at = meta.get("expires_at")
                if isinstance(expires_at, (int, float)) and float(expires_at) <= now:
                    self._remove_path_quietly(path)
                    removed_uploads += 1
                    continue
                continue
            if now - entry_stat.st_mtime > ORPHAN_STAGING_MAX_AGE_SECONDS:
                self._remove_path_quietly(path)
                removed_orphans += 1
        woken = set()
        for item in expired_by_holder.values():
            workspace_id = str(getattr(item, "workspace_id", "") or "")
            if workspace_id and workspace_id not in woken:
                woken.add(workspace_id)
                self._wake_safely(workspace_id)
        return {
            "expired_holders": len(expired_by_holder),
            "removed_uploads": removed_uploads,
            "removed_orphans": removed_orphans,
        }
