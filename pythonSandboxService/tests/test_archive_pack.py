from __future__ import annotations

import io
import os
import tarfile
import tempfile
import unittest
from pathlib import Path
from unittest import mock

from app.archive_pack import (
    PERSISTENT_WORKSPACE_GID,
    PERSISTENT_WORKSPACE_UID,
    ArchiveRejected,
    pack_workspace,
    reap_restore_staging_dirs,
    unpack_workspace,
)


class ArchivePackTest(unittest.TestCase):
    def _pack(self, root: Path, **kwargs):
        packed = pack_workspace(root, **kwargs)
        self.addCleanup(packed.path.unlink, missing_ok=True)
        return packed

    def test_missing_directory_is_empty_archive(self) -> None:
        packed = self._pack(Path("/tmp/does-not-exist-workspace-archive"))
        self.assertEqual(0, packed.file_count)
        self.assertGreater(packed.size_bytes, 0)
        self.assertTrue(packed.path.exists())

    def test_excludes_credentials_and_keeps_user_files(self) -> None:
        with tempfile.TemporaryDirectory() as raw:
            root = Path(raw)
            (root / "notes.txt").write_text("ok", encoding="utf-8")
            (root / ".env").write_text("SECRET=1", encoding="utf-8")
            (root / ".env.local").write_text("SECRET=2", encoding="utf-8")
            (root / "trace.log").write_text("log", encoding="utf-8")
            (root / ".git").mkdir()
            (root / ".git" / "config").write_text("x", encoding="utf-8")
            packed = self._pack(root)
            self.assertEqual(1, packed.file_count)
            restored = Path(tempfile.mkdtemp())
            unpack_workspace(packed.path, restored)
            self.assertTrue((restored / "notes.txt").exists())
            self.assertFalse((restored / ".env").exists())
            self.assertFalse((restored / ".git").exists())

    def test_counts_empty_directories(self) -> None:
        with tempfile.TemporaryDirectory() as raw:
            root = Path(raw)
            (root / "keep.txt").write_text("x", encoding="utf-8")
            (root / "empty").mkdir()
            packed = self._pack(root)
            self.assertEqual(2, packed.file_count)
            restored = Path(tempfile.mkdtemp())
            unpack_workspace(packed.path, restored)
            self.assertTrue((restored / "empty").is_dir())
            self.assertTrue((restored / "keep.txt").exists())

    def test_internal_symlink_is_dropped_without_counting(self) -> None:
        with tempfile.TemporaryDirectory() as raw:
            root = Path(raw)
            (root / "real.txt").write_text("hello", encoding="utf-8")
            (root / "link.txt").symlink_to("real.txt")
            packed = self._pack(root)
            self.assertEqual(1, packed.file_count)
            restored = Path(tempfile.mkdtemp())
            unpack_workspace(packed.path, restored)
            self.assertTrue((restored / "real.txt").exists())
            self.assertFalse((restored / "link.txt").exists())

    def test_circular_symlink_is_skipped(self) -> None:
        with tempfile.TemporaryDirectory() as raw:
            root = Path(raw)
            (root / "keep.txt").write_text("ok", encoding="utf-8")
            nested = root / "cycle"
            nested.mkdir()
            left = nested / "left"
            right = nested / "right"
            left.symlink_to(right)
            right.symlink_to(left)
            packed = self._pack(root)
            self.assertEqual(2, packed.file_count)
            self.assertIn("cycle/left:circular-symlink", packed.skipped)
            self.assertIn("cycle/right:circular-symlink", packed.skipped)

    def test_internal_symlinks_do_not_consume_entry_quota(self) -> None:
        with tempfile.TemporaryDirectory() as raw:
            root = Path(raw)
            (root / "real.txt").write_text("hello", encoding="utf-8")
            for index in range(20):
                (root / f"link{index}.txt").symlink_to("real.txt")
            packed = self._pack(root, max_entries=3)
            self.assertEqual(1, packed.file_count)

    def test_fifo_is_skipped_and_not_packed(self) -> None:
        with tempfile.TemporaryDirectory() as raw:
            root = Path(raw)
            (root / "keep.txt").write_text("ok", encoding="utf-8")
            nested = root / "devices"
            nested.mkdir()
            os.mkfifo(nested / "pipe")
            packed = self._pack(root)
            self.assertEqual(2, packed.file_count)
            self.assertIn("devices/pipe:fifo", packed.skipped)
            with tarfile.open(packed.path, "r:gz") as tar:
                names = [member.name for member in tar.getmembers()]
                types = [member.type for member in tar.getmembers()]
            self.assertNotIn("pipe", names)
            self.assertNotIn("devices/pipe", names)
            self.assertNotIn(tarfile.FIFOTYPE, types)

    def test_hardlink_is_packed_as_regular_file(self) -> None:
        with tempfile.TemporaryDirectory() as raw:
            root = Path(raw)
            src = root / "a.txt"
            src.write_text("hello", encoding="utf-8")
            os.link(src, root / "b.txt")
            packed = self._pack(root)
            self.assertEqual(2, packed.file_count)
            with tarfile.open(packed.path, "r:gz") as tar:
                members = {member.name: member for member in tar.getmembers()}
            self.assertTrue(members["a.txt"].isreg())
            self.assertTrue(members["b.txt"].isreg())
            self.assertFalse(members["a.txt"].islnk())
            self.assertFalse(members["b.txt"].islnk())

    def test_outbound_dir_symlink_is_skipped(self) -> None:
        with tempfile.TemporaryDirectory() as raw:
            root = Path(raw)
            outside = Path(tempfile.mkdtemp())
            (outside / "secret.txt").write_text("no", encoding="utf-8")
            (root / "keep.txt").write_text("ok", encoding="utf-8")
            nested = root / "links"
            nested.mkdir()
            (nested / "out").symlink_to(outside)
            packed = self._pack(root)
            self.assertEqual(2, packed.file_count)
            self.assertIn("links/out:outbound-symlink", packed.skipped)

    def test_pack_aborts_when_raw_bytes_exceed_unpack_max(self) -> None:
        with tempfile.TemporaryDirectory() as raw:
            root = Path(raw)
            (root / "big.txt").write_bytes(b"x" * 100)
            with self.assertRaises(ArchiveRejected):
                pack_workspace(root, unpack_max_bytes=10)

    def test_pack_aborts_when_compressed_size_exceeds_reject_limit(self) -> None:
        with tempfile.TemporaryDirectory() as raw:
            root = Path(raw)
            (root / "big.txt").write_bytes(os.urandom(64 * 1024))
            with self.assertRaises(ArchiveRejected):
                pack_workspace(root, reject_limit_bytes=32)

    def test_rejects_too_many_entries(self) -> None:
        with tempfile.TemporaryDirectory() as raw:
            root = Path(raw)
            for index in range(5):
                (root / f"f{index}.txt").write_text("x", encoding="utf-8")
            with self.assertRaises(ArchiveRejected):
                pack_workspace(root, max_entries=3)

    def test_rejects_escape_path_on_unpack(self) -> None:
        buffer = Path(tempfile.mkstemp(suffix=".tgz")[1])
        self.addCleanup(buffer.unlink, missing_ok=True)
        with tarfile.open(buffer, "w:gz") as tar:
            info = tarfile.TarInfo(name="../escape.txt")
            payload = b"no"
            info.size = len(payload)
            tar.addfile(info, fileobj=io.BytesIO(payload))
        dest = Path(tempfile.mkdtemp())
        with self.assertRaises(ArchiveRejected):
            unpack_workspace(buffer, dest)

    def test_rejects_fifo_on_unpack(self) -> None:
        buffer = Path(tempfile.mkstemp(suffix=".tgz")[1])
        self.addCleanup(buffer.unlink, missing_ok=True)
        with tarfile.open(buffer, "w:gz") as tar:
            info = tarfile.TarInfo(name="pipe")
            info.type = tarfile.FIFOTYPE
            tar.addfile(info)
        dest = Path(tempfile.mkdtemp())
        with self.assertRaises(ArchiveRejected):
            unpack_workspace(buffer, dest)

    def test_unpack_counts_written_bytes(self) -> None:
        buffer = Path(tempfile.mkstemp(suffix=".tgz")[1])
        self.addCleanup(buffer.unlink, missing_ok=True)
        payload = b"abcdef"
        with tarfile.open(buffer, "w:gz") as tar:
            info = tarfile.TarInfo(name="big.txt")
            info.size = len(payload)
            tar.addfile(info, fileobj=io.BytesIO(payload))
        dest = Path(tempfile.mkdtemp())
        with self.assertRaises(ArchiveRejected):
            unpack_workspace(buffer, dest, unpack_max_bytes=3)

    def test_unpack_chowns_extracted_tree(self) -> None:
        with tempfile.TemporaryDirectory() as raw:
            root = Path(raw)
            (root / "notes.txt").write_text("ok", encoding="utf-8")
            packed = self._pack(root)
            restored = Path(tempfile.mkdtemp())
            with mock.patch("app.archive_pack.os.chown") as chown:
                unpack_workspace(packed.path, restored)
            ids = {(uid, gid) for _path, uid, gid in (call.args for call in chown.call_args_list)}
            self.assertIn((PERSISTENT_WORKSPACE_UID, PERSISTENT_WORKSPACE_GID), ids)

    def test_reaps_leftover_staging_dirs(self) -> None:
        with tempfile.TemporaryDirectory() as raw:
            root = Path(raw)
            leftover = root / "ws-restore-abc"
            leftover.mkdir()
            (leftover / "stale.txt").write_text("x", encoding="utf-8")
            keep = root / "workspace-keep"
            keep.mkdir()
            removed = reap_restore_staging_dirs(root)
            self.assertEqual(1, removed)
            self.assertFalse(leftover.exists())
            self.assertTrue(keep.exists())


if __name__ == "__main__":
    unittest.main()
