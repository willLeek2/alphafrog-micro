"""约定工作目录打包与解包：排除凭据类条目，拦住越界路径。"""

from __future__ import annotations

import errno
import hashlib
import os
import stat
import tarfile
import tempfile
from dataclasses import dataclass
from pathlib import Path
from typing import Iterable

PERSISTENT_WORKSPACE_UID = 10000
PERSISTENT_WORKSPACE_GID = 10001

DEFAULT_SOFT_LIMIT_BYTES = 1 << 30
DEFAULT_REJECT_LIMIT_BYTES = 2 << 30
DEFAULT_UNPACK_MAX_BYTES = 4 << 30
DEFAULT_MAX_ENTRIES = 10000
STREAM_CHUNK_BYTES = 1024 * 1024
STAGING_PREFIX = "ws-restore-"

EXCLUDED_NAMES = frozenset(
    {
        ".git",
        ".svn",
        ".hg",
        ".ssh",
        ".aws",
        ".netrc",
        ".env",
        ".bash_history",
        ".python_history",
        "__pycache__",
        ".cache",
        ".pip",
        "node_modules",
        ".ipython",
        "tmp",
    }
)
EXCLUDED_PREFIXES = (".env.",)
EXCLUDED_SUFFIXES = (".log",)


class ArchiveRejected(Exception):
    def __init__(self, reason: str):
        super().__init__(reason)
        self.reason = reason


@dataclass(frozen=True)
class PackedArchive:
    sha256: str
    size_bytes: int
    file_count: int
    path: Path
    skipped: tuple[str, ...]
    soft_limit_exceeded: bool


def _is_excluded(name: str) -> bool:
    if name in EXCLUDED_NAMES:
        return True
    if name.endswith(EXCLUDED_SUFFIXES):
        return True
    return any(name.startswith(prefix) for prefix in EXCLUDED_PREFIXES)


def _inside(root: Path, candidate: Path) -> bool:
    try:
        candidate.relative_to(root)
        return True
    except ValueError:
        return False


def _symlink_skip_reason(root: Path, child: Path) -> str | None:
    """Classify a symlink: circular, outbound, or internal (None = drop silently).

    Path.resolve() on 3.13+ does not raise on a circular symlink, so loop
    detection uses os.stat() / errno.ELOOP. In-workspace checks use
    os.path.realpath after the loop check.
    """
    try:
        os.stat(child)
    except OSError as error:
        if error.errno == errno.ELOOP:
            return "circular-symlink"
    real = Path(os.path.realpath(str(child)))
    if not _inside(root, real):
        return "outbound-symlink"
    return None


def _special_skip_reason(mode: int) -> str | None:
    if stat.S_ISFIFO(mode):
        return "fifo"
    if stat.S_ISSOCK(mode):
        return "socket"
    if stat.S_ISCHR(mode) or stat.S_ISBLK(mode):
        return "device"
    return None


def _entry_decision(root: Path, child: Path) -> tuple[str, list[str]]:
    """Return ('pack' | 'drop' | 'skip', skip reasons)."""
    try:
        info = os.lstat(child)
    except OSError:
        return "drop", []
    mode = info.st_mode
    if stat.S_ISLNK(mode):
        reason = _symlink_skip_reason(root, child)
        if reason:
            return "skip", [reason]
        return "drop", []
    if stat.S_ISDIR(mode) or stat.S_ISREG(mode):
        return "pack", []
    special = _special_skip_reason(mode)
    if special:
        return "skip", [special]
    return "drop", []


def iter_archive_entries(root: Path) -> Iterable[tuple[Path, str, list[str]]]:
    """Yield (path, archive_name, skipped_reasons) for files and directories to include."""
    if not root.exists():
        return
    root = Path(os.path.realpath(str(root)))
    for dirpath, dirnames, filenames in os.walk(root, followlinks=False):
        current = Path(dirpath)
        kept_dirs = []
        for dirname in dirnames:
            if _is_excluded(dirname):
                continue
            child = current / dirname
            kind, reasons = _entry_decision(root, child)
            if kind == "skip":
                yield child, "", reasons
                continue
            if kind != "pack":
                continue
            kept_dirs.append(dirname)
        dirnames[:] = kept_dirs
        if current != root:
            rel_dir = current.relative_to(root).as_posix()
            yield current, rel_dir, []
        for filename in filenames:
            if _is_excluded(filename):
                continue
            child = current / filename
            kind, reasons = _entry_decision(root, child)
            if kind == "skip":
                yield child, "", reasons
                continue
            if kind != "pack":
                continue
            rel = child.relative_to(root).as_posix()
            yield child, rel, []


class _LimitedWriter:
    """Count compressed bytes written to the packed file and abort past reject_limit_bytes.

    Overflow is recorded here and raised after the gzip/tar context exits, so the
    compressor can finish closing without writing a truncated gzip trailer into
    an exception path.
    """

    def __init__(self, raw, reject_limit_bytes: int):
        self._raw = raw
        self._reject_limit_bytes = reject_limit_bytes
        self.written = 0
        self.overflow = False

    def write(self, data) -> int:
        n = len(data)
        if self.overflow:
            return n
        next_size = self.written + n
        if next_size > self._reject_limit_bytes:
            self.overflow = True
            self.written = next_size
            return n
        self.written = next_size
        return self._raw.write(data)

    def flush(self):
        flush = getattr(self._raw, "flush", None)
        if flush is not None:
            return flush()
        return None

    def close(self):
        close = getattr(self._raw, "close", None)
        if close is not None:
            return close()
        return None

    def writable(self) -> bool:
        return True

    def readable(self) -> bool:
        return False

    def seekable(self) -> bool:
        return False


def pack_workspace(
    root: Path,
    *,
    soft_limit_bytes: int = DEFAULT_SOFT_LIMIT_BYTES,
    reject_limit_bytes: int = DEFAULT_REJECT_LIMIT_BYTES,
    max_entries: int = DEFAULT_MAX_ENTRIES,
    unpack_max_bytes: int = DEFAULT_UNPACK_MAX_BYTES,
) -> PackedArchive:
    """Pack the workspace directory to a temp file. Missing directory is an empty archive."""
    skipped: list[str] = []
    names: list[tuple[Path, str]] = []
    if root.exists():
        resolved_root = Path(os.path.realpath(str(root)))
        for path, archive_name, reasons in iter_archive_entries(root):
            if reasons:
                skipped.extend(
                    f"{path.relative_to(resolved_root).as_posix()}:{reason}"
                    for reason in reasons
                )
                continue
            names.append((path, archive_name))
            if len(names) > max_entries:
                raise ArchiveRejected(
                    f"文件数量至少 {len(names)}，超过默认上限 {max_entries}"
                )

    fd, raw_path = tempfile.mkstemp(prefix="ws-archive-", suffix=".tgz")
    os.close(fd)
    tmp_path = Path(raw_path)
    try:
        file_count = 0
        raw_total = 0
        limiter: _LimitedWriter | None = None
        with tmp_path.open("wb") as raw:
            limiter = _LimitedWriter(raw, reject_limit_bytes)
            with tarfile.open(fileobj=limiter, mode="w:gz") as tar:
                for path, archive_name in names:
                    try:
                        info = os.lstat(path)
                    except OSError:
                        continue
                    if stat.S_ISREG(info.st_mode):
                        raw_total += info.st_size
                        if raw_total > unpack_max_bytes:
                            raise ArchiveRejected(
                                f"解包后至少 {raw_total} 字节，超过上限 {unpack_max_bytes}"
                            )
                    tar.inodes.clear()
                    before = len(tar.members)
                    tar.add(
                        path,
                        arcname=archive_name,
                        recursive=False,
                        filter=_regular_file_filter,
                    )
                    file_count += len(tar.members) - before
                    if limiter.overflow:
                        break
        if limiter is not None and limiter.overflow:
            raise ArchiveRejected(
                f"压缩包 {limiter.written} 字节，超过拒绝上限 {reject_limit_bytes}"
            )
        size = tmp_path.stat().st_size
        if size > reject_limit_bytes:
            raise ArchiveRejected(
                f"压缩包 {size} 字节，超过拒绝上限 {reject_limit_bytes}"
            )
        digest = hashlib.sha256()
        with tmp_path.open("rb") as handle:
            while True:
                chunk = handle.read(STREAM_CHUNK_BYTES)
                if not chunk:
                    break
                digest.update(chunk)
        return PackedArchive(
            sha256=digest.hexdigest(),
            size_bytes=size,
            file_count=file_count,
            path=tmp_path,
            skipped=tuple(skipped),
            soft_limit_exceeded=size > soft_limit_bytes,
        )
    except Exception:
        tmp_path.unlink(missing_ok=True)
        raise


def _regular_file_filter(tarinfo: tarfile.TarInfo) -> tarfile.TarInfo | None:
    if tarinfo.issym() or tarinfo.islnk():
        return None
    return tarinfo


def _reject_member(member: tarfile.TarInfo, dest: Path) -> None:
    name = member.name.replace("\\", "/")
    if name.startswith("/") or name.startswith("../") or "/../" in name or name == "..":
        raise ArchiveRejected(f"越界路径：{member.name}")
    try:
        target = (dest / name).resolve()
    except (OSError, RuntimeError) as error:
        raise ArchiveRejected(f"无法解析路径：{member.name}") from error
    if not _inside(dest.resolve(), target):
        raise ArchiveRejected(f"越界路径：{member.name}")
    if member.issym() or member.islnk():
        raise ArchiveRejected(f"链接不允许解包：{member.name}")
    if not (member.isreg() or member.isdir()):
        raise ArchiveRejected(f"条目类型不允许解包：{member.name}")


def unpack_workspace(
    archive_path: Path,
    dest: Path,
    *,
    unpack_max_bytes: int = DEFAULT_UNPACK_MAX_BYTES,
    max_entries: int = DEFAULT_MAX_ENTRIES,
) -> int:
    dest.parent.mkdir(parents=True, exist_ok=True)
    staging = Path(tempfile.mkdtemp(prefix=STAGING_PREFIX, dir=str(dest.parent)))
    retired: Path | None = None
    try:
        extracted = _extract_to_staging(
            archive_path,
            staging,
            unpack_max_bytes=unpack_max_bytes,
            max_entries=max_entries,
        )
        _normalize_ownership(staging)
        if dest.exists():
            # 旧目录不用 ws-restore- 前缀：启动清扫会删除该前缀，崩溃窗口里会把原工作区清掉。
            retired = dest.parent / f".ws-prev-{dest.name}-{os.urandom(8).hex()}"
            os.rename(dest, retired)
        os.replace(staging, dest)
        if retired is not None:
            _rmtree(retired)
            retired = None
        return extracted
    finally:
        if staging.exists():
            _rmtree(staging)
        if retired is not None and retired.exists():
            if not dest.exists():
                try:
                    os.rename(retired, dest)
                except OSError:
                    _rmtree(retired)
            else:
                _rmtree(retired)


def _extract_to_staging(
    archive_path: Path,
    staging: Path,
    *,
    unpack_max_bytes: int,
    max_entries: int,
) -> int:
    extracted = 0
    total_bytes = 0
    with tarfile.open(archive_path, mode="r:gz") as tar:
        for member in tar:
            extracted += 1
            if extracted > max_entries:
                raise ArchiveRejected(
                    f"压缩包内至少 {extracted} 项，超过上限 {max_entries}"
                )
            _reject_member(member, staging)
            if member.isdir():
                target = staging / member.name
                target.mkdir(parents=True, exist_ok=True)
                continue
            source = tar.extractfile(member)
            if source is None:
                raise ArchiveRejected(f"无法读取文件：{member.name}")
            target = staging / member.name
            target.parent.mkdir(parents=True, exist_ok=True)
            with source, target.open("wb") as out:
                while True:
                    chunk = source.read(STREAM_CHUNK_BYTES)
                    if not chunk:
                        break
                    total_bytes += len(chunk)
                    if total_bytes > unpack_max_bytes:
                        raise ArchiveRejected(
                            f"解包后至少 {total_bytes} 字节，超过上限 {unpack_max_bytes}"
                        )
                    out.write(chunk)
    return extracted


def _try_chown_chmod(path: Path, *, directory: bool) -> None:
    try:
        os.chown(path, PERSISTENT_WORKSPACE_UID, PERSISTENT_WORKSPACE_GID)
    except OSError:
        pass
    try:
        os.chmod(path, 0o755 if directory else 0o644)
    except OSError:
        pass


def _normalize_ownership(root: Path) -> None:
    _try_chown_chmod(root, directory=True)
    for dirpath, dirnames, filenames in os.walk(root, followlinks=False):
        current = Path(dirpath)
        if current != root:
            _try_chown_chmod(current, directory=True)
        for name in filenames:
            child = current / name
            if child.is_symlink():
                continue
            _try_chown_chmod(child, directory=False)


def reap_restore_staging_dirs(root: Path) -> int:
    """删除工作区挂载根下残留的 ws-restore-* 暂存目录。"""
    if not root.exists() or not root.is_dir():
        return 0
    removed = 0
    for child in root.iterdir():
        if child.is_dir() and not child.is_symlink() and child.name.startswith(STAGING_PREFIX):
            _rmtree(child)
            removed += 1
    return removed


def _rmtree(path: Path) -> None:
    if not path.exists():
        return
    for child in path.iterdir():
        if child.is_dir() and not child.is_symlink():
            _rmtree(child)
        else:
            child.unlink(missing_ok=True)
    path.rmdir()
