"""约定工作目录打包与解包：排除凭据类条目，拦住越界路径。"""

from __future__ import annotations

import hashlib
import io
import os
import tarfile
import tempfile
from dataclasses import dataclass
from pathlib import Path
from typing import Iterable

PERSISTENT_WORKSPACE_UID = 10000
PERSISTENT_WORKSPACE_GID = 10001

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
    payload: bytes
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


def iter_archive_entries(root: Path) -> Iterable[tuple[Path, str, list[str]]]:
    """Yield (path, archive_name, skipped_reasons) for files to include."""
    if not root.exists():
        return
    root = root.resolve()
    for dirpath, dirnames, filenames in os.walk(root, followlinks=False):
        current = Path(dirpath)
        kept_dirs = []
        for dirname in dirnames:
            if _is_excluded(dirname):
                continue
            child = current / dirname
            if child.is_symlink():
                continue
            if not _inside(root, child.resolve()):
                continue
            kept_dirs.append(dirname)
        dirnames[:] = kept_dirs
        for filename in filenames:
            if _is_excluded(filename):
                continue
            child = current / filename
            if child.is_symlink():
                target = child.resolve()
                if not _inside(root, target):
                    yield child, "", ["outbound-symlink"]
                    continue
            rel = child.relative_to(root).as_posix()
            yield child, rel, []


def pack_workspace(
    root: Path,
    *,
    soft_limit_bytes: int = 1 << 30,
    reject_limit_bytes: int = 2 << 30,
    max_entries: int = 10000,
) -> PackedArchive:
    """Pack the workspace directory. Missing directory is an empty archive."""
    skipped: list[str] = []
    names: list[tuple[Path, str]] = []
    if root.exists():
        for path, archive_name, reasons in iter_archive_entries(root):
            if reasons:
                skipped.extend(f"{path.name}:{reason}" for reason in reasons)
                continue
            names.append((path, archive_name))
            if len(names) > max_entries:
                raise ArchiveRejected(
                    f"文件数量至少 {len(names)}，超过默认上限 {max_entries}"
                )

    buffer = io.BytesIO()
    file_count = 0
    with tarfile.open(fileobj=buffer, mode="w:gz") as tar:
        for path, archive_name in names:
            tar.add(path, arcname=archive_name, recursive=False, filter=_regular_file_filter)
            file_count += 1
    payload = buffer.getvalue()
    size = len(payload)
    if size > reject_limit_bytes:
        raise ArchiveRejected(
            f"压缩包 {size} 字节，超过拒绝上限 {reject_limit_bytes}"
        )
    digest = hashlib.sha256(payload).hexdigest()
    return PackedArchive(
        sha256=digest,
        size_bytes=size,
        file_count=file_count,
        payload=payload,
        skipped=tuple(skipped),
        soft_limit_exceeded=size > soft_limit_bytes,
    )


def _regular_file_filter(tarinfo: tarfile.TarInfo) -> tarfile.TarInfo | None:
    if tarinfo.issym() or tarinfo.islnk():
        return None
    return tarinfo


def _reject_member(member: tarfile.TarInfo, dest: Path) -> None:
    name = member.name.replace("\\", "/")
    if name.startswith("/") or name.startswith("../") or "/../" in name or name == "..":
        raise ArchiveRejected(f"越界路径：{member.name}")
    target = (dest / name).resolve()
    if not _inside(dest.resolve(), target):
        raise ArchiveRejected(f"越界路径：{member.name}")
    if member.issym() or member.islnk():
        raise ArchiveRejected(f"链接不允许解包：{member.name}")


def unpack_workspace(
    payload: bytes,
    dest: Path,
    *,
    unpack_max_bytes: int = 4 << 30,
    max_entries: int = 10000,
) -> int:
    dest.mkdir(parents=True, exist_ok=True)
    try:
        os.chown(dest, PERSISTENT_WORKSPACE_UID, PERSISTENT_WORKSPACE_GID)
    except OSError:
        pass
    staging = Path(tempfile.mkdtemp(prefix="ws-restore-", dir=str(dest.parent)))
    try:
        extracted = 0
        total_bytes = 0
        with tarfile.open(fileobj=io.BytesIO(payload), mode="r:gz") as tar:
            members = tar.getmembers()
            if len(members) > max_entries:
                raise ArchiveRejected(
                    f"压缩包内 {len(members)} 项，超过上限 {max_entries}"
                )
            for member in members:
                _reject_member(member, staging)
                if member.isfile():
                    total_bytes += max(member.size, 0)
                    if total_bytes > unpack_max_bytes:
                        raise ArchiveRejected(
                            f"解包后至少 {total_bytes} 字节，超过上限 {unpack_max_bytes}"
                        )
                tar.extract(member, path=staging, set_attrs=False)
                extracted += 1
        # 原子改名：解包彻底完成后再替换目标目录内容。
        for child in dest.iterdir():
            if child.name.startswith("ws-restore-"):
                continue
            if child.is_dir() and not child.is_symlink():
                _rmtree(child)
            else:
                child.unlink(missing_ok=True)
        for child in staging.iterdir():
            child.rename(dest / child.name)
        return extracted
    finally:
        _rmtree(staging)


def _rmtree(path: Path) -> None:
    if not path.exists():
        return
    for child in path.iterdir():
        if child.is_dir() and not child.is_symlink():
            _rmtree(child)
        else:
            child.unlink(missing_ok=True)
    path.rmdir()
