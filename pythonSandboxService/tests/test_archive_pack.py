from __future__ import annotations

import tarfile
import tempfile
import unittest
from pathlib import Path

from app.archive_pack import ArchiveRejected, pack_workspace, unpack_workspace


class ArchivePackTest(unittest.TestCase):
    def test_missing_directory_is_empty_archive(self) -> None:
        packed = pack_workspace(Path("/tmp/does-not-exist-workspace-archive"))
        self.assertEqual(0, packed.file_count)
        self.assertGreater(packed.size_bytes, 0)

    def test_excludes_credentials_and_keeps_user_files(self) -> None:
        with tempfile.TemporaryDirectory() as raw:
            root = Path(raw)
            (root / "notes.txt").write_text("ok", encoding="utf-8")
            (root / ".env").write_text("SECRET=1", encoding="utf-8")
            (root / ".env.local").write_text("SECRET=2", encoding="utf-8")
            (root / "trace.log").write_text("log", encoding="utf-8")
            (root / ".git").mkdir()
            (root / ".git" / "config").write_text("x", encoding="utf-8")
            packed = pack_workspace(root)
            self.assertEqual(1, packed.file_count)
            restored = Path(tempfile.mkdtemp())
            unpack_workspace(packed.payload, restored)
            self.assertTrue((restored / "notes.txt").exists())
            self.assertFalse((restored / ".env").exists())
            self.assertFalse((restored / ".git").exists())

    def test_rejects_too_many_entries(self) -> None:
        with tempfile.TemporaryDirectory() as raw:
            root = Path(raw)
            for index in range(5):
                (root / f"f{index}.txt").write_text("x", encoding="utf-8")
            with self.assertRaises(ArchiveRejected):
                pack_workspace(root, max_entries=3)

    def test_rejects_escape_path_on_unpack(self) -> None:
        buffer = Path(tempfile.mkstemp(suffix=".tgz")[1])
        with tarfile.open(buffer, "w:gz") as tar:
            info = tarfile.TarInfo(name="../escape.txt")
            payload = b"no"
            info.size = len(payload)
            tar.addfile(info, fileobj=__import__("io").BytesIO(payload))
        dest = Path(tempfile.mkdtemp())
        with self.assertRaises(ArchiveRejected):
            unpack_workspace(buffer.read_bytes(), dest)


if __name__ == "__main__":
    unittest.main()
