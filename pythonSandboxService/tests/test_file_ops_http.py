"""受控单文件接口 /workspace-files/* 的 HTTP 路由测试（4.6 Python 路由清单）。

测试把新路由挂到裸 FastAPI() 上，不导入 app.main、不触发全应用 lifespan；
文件系统与存储替身来自 test_file_ops（内存占用槽/租约替身，非真实 PostgreSQL）。
"""
from __future__ import annotations

import base64
import errno
import hashlib
import os
import stat
import uuid
from unittest import mock

from fastapi import FastAPI
from fastapi.testclient import TestClient

from app.file_ops_http import build_file_ops_router
from app.models import WorkspaceStatus
from tests.test_file_ops import FileOpsTestBase


class FileOpsHttpTestBase(FileOpsTestBase):
    def setUp(self) -> None:
        super().setUp()
        self.client = self.make_client(self.service)

    def make_client(self, service) -> TestClient:
        app = FastAPI()
        app.include_router(build_file_ops_router(service))
        return TestClient(app)

    def post(self, route: str, payload=None, *, client: TestClient | None = None) -> dict:
        target = client or self.client
        url = "/workspace-files/" + route
        if payload is None:
            response = target.post(url)
        else:
            response = target.post(url, json=payload)
        self.assertEqual(200, response.status_code, msg=response.text)
        body = response.json()
        self.assertIsInstance(body, dict)
        return body

    def assert_error(
        self,
        body: dict,
        code: str,
        *,
        retryable: bool | None = None,
        message_contains: str | None = None,
    ) -> dict:
        self.assertIn("error", body, msg=body)
        error = body["error"]
        self.assertIsInstance(error, dict)
        self.assertEqual({"code", "message", "retryable"}, set(error.keys()))
        self.assertEqual(code, error["code"])
        self.assertIsInstance(error["message"], str)
        self.assertTrue(error["message"])
        self.assertIsInstance(error["retryable"], bool)
        if retryable is not None:
            self.assertEqual(retryable, error["retryable"])
        if message_contains is not None:
            self.assertIn(message_contains, error["message"])
        return error

    def assert_no_error(self, body: dict) -> None:
        self.assertNotIn("error", body, msg=body)

    def begin_chunk(
        self,
        wid: str,
        path: str,
        content: bytes,
        *,
        client: TestClient | None = None,
    ) -> str:
        base = self.fields(wid, path=path)
        begin = self.post(
            "write/begin",
            {**base, "total_size": len(content)},
            client=client,
        )
        self.assert_no_error(begin)
        upload_id = begin["upload_id"]
        chunk = self.post(
            "write/chunk",
            {
                "upload_id": upload_id,
                "offset": 0,
                "data": base64.b64encode(content).decode("ascii"),
            },
            client=client,
        )
        self.assert_no_error(chunk)
        self.assertEqual(len(content), chunk["bytes_written"])
        return upload_id


class FileOpsHttpRoutesTest(FileOpsHttpTestBase):
    def test_all_routes_success_and_snake_case_reply_keys(self) -> None:
        wid = self.new_workspace()
        root = self.ws_dir(wid)
        (root / "a.txt").write_text("alpha\nneedle line\n", encoding="utf-8")
        (root / "sub").mkdir()
        (root / "sub" / "b.txt").write_text("beta\n", encoding="utf-8")
        (self.skills_root / "guide.md").write_text("skill guide\n", encoding="utf-8")

        # 列举
        listed = self.post("list", self.fields(wid, path="/sandbox/workspace"))
        self.assert_no_error(listed)
        self.assertEqual({"entries", "truncated"}, set(listed.keys()))
        self.assertNotIn("skipped_files", listed)
        self.assertEqual(["a.txt", "sub"], [entry["name"] for entry in listed["entries"]])
        self.assertEqual(
            {"name", "type", "size", "mtime", "path"}, set(listed["entries"][0].keys())
        )
        self.assertIsInstance(listed["entries"][0]["mtime"], int)
        self.assertEqual("file", listed["entries"][0]["type"])
        self.assertEqual("/sandbox/workspace/a.txt", listed["entries"][0]["path"])
        self.assertEqual("dir", listed["entries"][1]["type"])
        self.assertIsInstance(listed["truncated"], bool)

        # 读取
        read = self.post(
            "read", {**self.fields(wid, path="/sandbox/workspace/a.txt"), "max_lines": 10}
        )
        self.assert_no_error(read)
        self.assertEqual(
            {
                "text",
                "start_line",
                "start_byte_offset",
                "line_count",
                "total_lines",
                "total_bytes",
                "next_line",
                "next_byte_offset",
                "eof",
                "truncated_by_bytes",
                "line_truncated",
            },
            set(read.keys()),
        )
        self.assertEqual("alpha\nneedle line\n", read["text"])
        self.assertTrue(read["eof"])
        self.assertEqual(2, read["total_lines"])

        # 分块写 Begin / Chunk / Finish
        content = b"hello\n"
        base = self.fields(wid, path="/sandbox/workspace/nested/c.txt")
        begin = self.post("write/begin", {**base, "total_size": len(content)})
        self.assert_no_error(begin)
        self.assertEqual({"upload_id"}, set(begin.keys()))
        chunk = self.post(
            "write/chunk",
            {
                "upload_id": begin["upload_id"],
                "offset": 0,
                "data": base64.b64encode(content).decode("ascii"),
            },
        )
        self.assert_no_error(chunk)
        self.assertEqual({"bytes_written"}, set(chunk.keys()))
        self.assertEqual(len(content), chunk["bytes_written"])
        finish = self.post(
            "write/finish",
            {
                "upload_id": begin["upload_id"],
                "sha256": hashlib.sha256(content).hexdigest(),
            },
        )
        self.assert_no_error(finish)
        self.assertEqual({"path", "size_bytes", "created"}, set(finish.keys()))
        self.assertEqual("/sandbox/workspace/nested/c.txt", finish["path"])
        self.assertEqual(len(content), finish["size_bytes"])
        self.assertTrue(finish["created"])
        self.assertEqual(content, (root / "nested" / "c.txt").read_bytes())

        # 中止（成功体无 error、幂等）
        begin2 = self.post(
            "write/begin",
            {**self.fields(wid, path="/sandbox/workspace/aborted.txt"), "total_size": 0},
        )
        self.assert_no_error(begin2)
        aborted = self.post("write/abort", {"upload_id": begin2["upload_id"]})
        self.assertEqual({}, aborted)
        self.assert_no_error(aborted)
        self.assertEqual(
            {}, self.post("write/abort", {"upload_id": begin2["upload_id"]})
        )

        # 替换
        (root / "r.txt").write_text("one two two\n", encoding="utf-8")
        replaced = self.post(
            "replace",
            {
                **self.fields(wid, path="/sandbox/workspace/r.txt"),
                "old_text": "two",
                "new_text": "2",
                "expected_replacements": 2,
            },
        )
        self.assert_no_error(replaced)
        self.assertEqual({"replacements", "size_bytes"}, set(replaced.keys()))
        self.assertEqual(2, replaced["replacements"])
        self.assertEqual("one 2 2\n", (root / "r.txt").read_text(encoding="utf-8"))

        # 删除
        (root / "d.txt").write_text("bye", encoding="utf-8")
        deleted = self.post(
            "delete", self.fields(wid, path="/sandbox/workspace/d.txt")
        )
        self.assert_no_error(deleted)
        self.assertEqual({"deleted", "path"}, set(deleted.keys()))
        self.assertTrue(deleted["deleted"])
        self.assertEqual("/sandbox/workspace/d.txt", deleted["path"])
        deleted_again = self.post(
            "delete", self.fields(wid, path="/sandbox/workspace/d.txt")
        )
        self.assertFalse(deleted_again["deleted"])

        # 检索
        searched = self.post(
            "search",
            {
                **self.fields(wid, path="/sandbox/workspace"),
                "pattern": "needle",
                "regex": False,
                "case_sensitive": True,
            },
        )
        self.assert_no_error(searched)
        self.assertEqual(
            {"matches", "match_count", "truncated", "skipped_files", "skipped_reasons"},
            set(searched.keys()),
        )
        self.assertEqual(1, searched["match_count"])
        self.assertEqual(0, searched["skipped_files"])
        self.assertEqual(
            {"binary", "too_large", "symlink", "special"},
            set(searched["skipped_reasons"].keys()),
        )
        match = searched["matches"][0]
        self.assertEqual({"path", "line_number", "line_text"}, set(match.keys()))
        self.assertEqual("/sandbox/workspace/a.txt", match["path"])
        self.assertEqual(2, match["line_number"])
        self.assertEqual("needle line", match["line_text"])
        # 正则检索
        regexed = self.post(
            "search",
            {
                **self.fields(wid, path="/sandbox/workspace"),
                "pattern": r"needle\s+line",
                "regex": True,
                "case_sensitive": True,
            },
        )
        self.assertEqual(1, regexed["match_count"])
        # 显式文件路径
        single = self.post(
            "search",
            {
                **self.fields(wid, path="/sandbox/workspace/a.txt"),
                "pattern": "alpha",
                "regex": False,
                "case_sensitive": True,
            },
        )
        self.assertEqual(1, single["match_count"])

        # 技能目录摘要（带空对象与不带请求体都可调用）
        digest = self.post("skill-catalog-digest", {})
        self.assert_no_error(digest)
        self.assertEqual(
            {"digest", "file_count", "total_bytes", "configured"},
            set(digest.keys()),
        )
        self.assertTrue(digest["configured"])
        self.assertTrue(digest["digest"].startswith("sha256:"))
        self.assertEqual(1, digest["file_count"])
        self.assertEqual(len("skill guide\n".encode("utf-8")), digest["total_bytes"])
        digest_no_body = self.post("skill-catalog-digest")
        self.assertEqual(digest, digest_no_body)

    def test_root_and_input_root_validation_over_http(self) -> None:
        wid = self.new_workspace()
        (self.ws_dir(wid) / "rel.txt").write_text("rel\n", encoding="utf-8")
        (self.skills_root / "guide.md").write_text("skill\n", encoding="utf-8")
        (self.input_datasets / "data.csv").write_text("a,b\n1,2\n", encoding="utf-8")

        # 合法声明（含空串按未提供）
        skill_read = self.post(
            "read",
            {"path": "/sandbox/skills/guide.md", "root": "skills"},
        )
        self.assert_no_error(skill_read)
        self.assertEqual("skill\n", skill_read["text"])
        input_read = self.post(
            "read",
            {
                "path": "/sandbox/input/agent_datasets/data.csv",
                "root": "input",
                "input_root": "agent_datasets",
            },
        )
        self.assert_no_error(input_read)
        self.assertEqual("a,b\n1,2\n", input_read["text"])
        input_no_decl = self.post(
            "read", {"path": "/sandbox/input/agent_datasets/data.csv"}
        )
        self.assert_no_error(input_no_decl)
        relative = self.post(
            "read",
            {**self.fields(wid, path="rel.txt"), "root": "workspace"},
        )
        self.assert_no_error(relative)
        self.assertEqual("rel\n", relative["text"])
        empty_declarations = self.post(
            "read",
            {**self.fields(wid, path="/sandbox/workspace/rel.txt"), "root": "", "input_root": ""},
        )
        self.assert_no_error(empty_declarations)

        # 非法根名 / 不一致 → INVALID_ARGUMENT
        invalid_cases = (
            {"path": "/sandbox/workspace/rel.txt", "root": "bogus"},
            {"path": "/sandbox/skills/guide.md", "root": "workspace"},
            {"path": "/sandbox/workspace/rel.txt", "root": "skills"},
            {"path": "/sandbox/workspace/rel.txt", "input_root": "agent_datasets"},
            {"path": "/sandbox/input/agent_datasets/data.csv", "root": "workspace"},
            {
                "path": "/sandbox/input/agent_datasets/data.csv",
                "input_root": "manifests",
            },
            {
                "path": "/sandbox/skills/guide.md",
                "root": "skills",
                "input_root": "agent_datasets",
            },
            {"path": "/sandbox/input/agent_datasets/data.csv", "input_root": "unknown"},
        )
        for payload in invalid_cases:
            with self.subTest(payload=payload):
                body = self.post("read", payload)
                self.assert_error(body, "INVALID_ARGUMENT", retryable=False)

        # 列举同样执行一致性校验
        mismatch = self.post(
            "list", {"path": "/sandbox/skills", "root": "workspace"}
        )
        self.assert_error(mismatch, "INVALID_ARGUMENT", retryable=False)

    def test_error_body_shape_and_common_codes_over_http(self) -> None:
        wid = self.new_workspace()
        root = self.ws_dir(wid)
        (root / "a.txt").write_text("hello\n", encoding="utf-8")
        (root / "bin.dat").write_bytes(b"a\x00b")
        (root / "dir").mkdir()
        os.mkfifo(root / "pipe")
        (self.skills_root / "guide.md").write_text("skill\n", encoding="utf-8")

        # 空路径 / 越界 / 穿越
        self.assert_error(
            self.post("list", self.fields(wid, path="")),
            "INVALID_ARGUMENT",
            retryable=False,
            message_contains="路径不能为空",
        )
        self.assert_error(
            self.post("read", self.fields(wid, path="/etc/passwd")),
            "PATH_OUT_OF_SCOPE",
            retryable=False,
        )
        self.assert_error(
            self.post("read", self.fields(wid, path="/sandbox/workspace/../x")),
            "PATH_TRAVERSAL",
            retryable=False,
        )
        # 检查顺序：排除名单 → 敏感名单 → 隐藏段
        self.assert_error(
            self.post("read", self.fields(wid, path="/sandbox/workspace/.env")),
            "EXCLUDED_NAME",
            retryable=False,
            message_contains="排除名单",
        )
        self.assert_error(
            self.post("read", self.fields(wid, path="/sandbox/workspace/.git-credentials")),
            "SENSITIVE_FILE_FORBIDDEN",
            retryable=False,
        )
        self.assert_error(
            self.post("read", self.fields(wid, path="/sandbox/workspace/.hidden")),
            "HIDDEN_FILE_FORBIDDEN",
            retryable=False,
        )
        # 文件类型与存在性
        self.assert_error(
            self.post("read", self.fields(wid, path="/sandbox/workspace/nope.txt")),
            "FILE_NOT_FOUND",
            retryable=False,
        )
        self.assert_error(
            self.post("read", self.fields(wid, path="/sandbox/workspace/dir")),
            "IS_DIRECTORY",
            retryable=False,
        )
        self.assert_error(
            self.post("read", self.fields(wid, path="/sandbox/workspace/bin.dat")),
            "BINARY_FILE",
            retryable=False,
        )
        self.assert_error(
            self.post("read", self.fields(wid, path="/sandbox/workspace/pipe")),
            "NOT_A_FILE",
            retryable=False,
        )
        # 只读根写拒绝
        self.assert_error(
            self.post(
                "replace",
                {
                    "path": "/sandbox/skills/guide.md",
                    "old_text": "skill",
                    "new_text": "x",
                },
            ),
            "READ_ONLY_ROOT",
            retryable=False,
        )
        self.assert_error(
            self.post("delete", {"path": "/sandbox/skills/guide.md"}),
            "READ_ONLY_ROOT",
            retryable=False,
        )
        # 删除工作区根
        self.assert_error(
            self.post("delete", self.fields(wid, path="/sandbox/workspace")),
            "INVALID_ARGUMENT",
            retryable=False,
            message_contains="不允许删除工作区根",
        )
        # 工作区缺失 / 归属不符 / 代际不符
        self.assert_error(
            self.post("list", self.fields(str(uuid.uuid4()), path="/sandbox/workspace")),
            "WORKSPACE_NOT_FOUND",
            retryable=False,
        )
        self.assert_error(
            self.post(
                "list",
                self.fields(wid, run_id="other-run", path="/sandbox/workspace"),
            ),
            "WORKSPACE_OWNERSHIP_MISMATCH",
            retryable=False,
        )
        conflict = self.post(
            "list", self.fields(wid, generation="99", path="/sandbox/workspace")
        )
        error = self.assert_error(conflict, "WORKSPACE_IDENTITY_CONFLICT", retryable=False)
        self.assertIn("1", error["message"])
        self.assertIn("99", error["message"])
        # 各状态错误码（SEALED → WORKSPACE_DELETING）
        for status, code in (
            (WorkspaceStatus.DIRTY, "WORKSPACE_DIRTY"),
            (WorkspaceStatus.DELETING, "WORKSPACE_DELETING"),
            (WorkspaceStatus.DELETED, "WORKSPACE_DELETED"),
            (WorkspaceStatus.SEALED, "WORKSPACE_DELETING"),
        ):
            with self.subTest(status=status):
                self.store.set_status(wid, status)
                body = self.post("list", self.fields(wid, path="/sandbox/workspace"))
                self.assert_error(body, code, retryable=False)

        # 占用槽被任务持有：WORKSPACE_BUSY 可重试
        wid_busy = self.new_workspace()
        self.store.holds_holder(wid_busy, str(uuid.uuid4()))
        busy = self.post(
            "write/begin",
            {**self.fields(wid_busy, path="/sandbox/workspace/new.txt"), "total_size": 1},
        )
        error = self.assert_error(
            busy,
            "WORKSPACE_BUSY",
            retryable=True,
            message_contains="请稍后重试",
        )
        self.assertTrue(error["retryable"])
        # restore 锁未过期同样 BUSY 可重试
        wid_restore = self.new_workspace()
        self.store.workspaces[wid_restore]["restore_in_progress"] = True
        self.store.workspaces[wid_restore]["restore_lock_expires_at"] = (
            self.store.now + 60.0
        )
        restore_busy = self.post(
            "write/begin",
            {
                **self.fields(wid_restore, path="/sandbox/workspace/new.txt"),
                "total_size": 1,
            },
        )
        self.assert_error(restore_busy, "WORKSPACE_BUSY", retryable=True)

    def test_chunk_base64_utf8_chunk_too_large_and_upload_errors_over_http(self) -> None:
        service = self.make_service(chunk_bytes=8)
        client = self.make_client(service)
        wid = self.new_workspace()
        root = self.ws_dir(wid)

        payload = "中文".encode("utf-8")  # 6 字节
        base = self.fields(wid, path="/sandbox/workspace/utf8.txt")
        begin = self.post(
            "write/begin", {**base, "total_size": len(payload)}, client=client
        )
        self.assert_no_error(begin)
        upload_id = begin["upload_id"]
        offset = 0
        for piece in (payload[:2], payload[2:4], payload[4:]):
            chunk = self.post(
                "write/chunk",
                {
                    "upload_id": upload_id,
                    "offset": offset,
                    "data": base64.b64encode(piece).decode("ascii"),
                },
                client=client,
            )
            self.assert_no_error(chunk)
            offset += len(piece)
            self.assertEqual(offset, chunk["bytes_written"])
        finish = self.post(
            "write/finish",
            {"upload_id": upload_id, "sha256": hashlib.sha256(payload).hexdigest()},
            client=client,
        )
        self.assert_no_error(finish)
        self.assertEqual(payload, (root / "utf8.txt").read_bytes())

        # 分块超过 8 字节 → CHUNK_TOO_LARGE
        base2 = self.fields(wid, path="/sandbox/workspace/too_big.txt")
        begin2 = self.post("write/begin", {**base2, "total_size": 20}, client=client)
        self.assert_no_error(begin2)
        too_large = self.post(
            "write/chunk",
            {
                "upload_id": begin2["upload_id"],
                "offset": 0,
                "data": base64.b64encode(b"123456789").decode("ascii"),
            },
            client=client,
        )
        self.assert_no_error  # 仅占位，下面确认错误体
        self.assert_error(too_large, "CHUNK_TOO_LARGE", retryable=False)
        # 非法 Base64 → INVALID_ARGUMENT
        bad_b64 = self.post(
            "write/chunk",
            {"upload_id": begin2["upload_id"], "offset": 0, "data": "not-base64!!"},
            client=client,
        )
        self.assert_error(bad_b64, "INVALID_ARGUMENT", retryable=False)
        # 偏移不对 → CHUNK_OUT_OF_ORDER
        out_of_order = self.post(
            "write/chunk",
            {
                "upload_id": begin2["upload_id"],
                "offset": 1,
                "data": base64.b64encode(b"ab").decode("ascii"),
            },
            client=client,
        )
        self.assert_error(out_of_order, "CHUNK_OUT_OF_ORDER", retryable=False)
        # 释放 begin2 占用的槽，再开第三个上传验证声明大小与摘要校验
        self.assertEqual(
            {}, self.post("write/abort", {"upload_id": begin2["upload_id"]}, client=client)
        )
        base3 = self.fields(wid, path="/sandbox/workspace/declared.txt")
        begin3 = self.post("write/begin", {**base3, "total_size": 2}, client=client)
        self.assert_no_error(begin3)
        # 超过 Begin 声明大小 → INVALID_ARGUMENT
        exceed = self.post(
            "write/chunk",
            {
                "upload_id": begin3["upload_id"],
                "offset": 0,
                "data": base64.b64encode(b"abc").decode("ascii"),
            },
            client=client,
        )
        self.assert_error(exceed, "INVALID_ARGUMENT", retryable=False)
        ok_chunk = self.post(
            "write/chunk",
            {
                "upload_id": begin3["upload_id"],
                "offset": 0,
                "data": base64.b64encode(b"ab").decode("ascii"),
            },
            client=client,
        )
        self.assert_no_error(ok_chunk)
        self.assertEqual(2, ok_chunk["bytes_written"])

        # 校验和不符 / 缺摘要 / 未知 upload_id
        digest_ok = hashlib.sha256(b"ab").hexdigest()
        wrong_checksum = self.post(
            "write/finish",
            {"upload_id": begin3["upload_id"], "sha256": hashlib.sha256(b"wrong").hexdigest()},
            client=client,
        )
        self.assert_error(wrong_checksum, "CHECKSUM_MISMATCH", retryable=False)
        missing_sha = self.post(
            "write/finish",
            {"upload_id": begin3["upload_id"], "sha256": ""},
            client=client,
        )
        self.assert_error(missing_sha, "INVALID_ARGUMENT", retryable=False)
        unknown = self.post(
            "write/finish", {"upload_id": str(uuid.uuid4()), "sha256": digest_ok}, client=client
        )
        self.assert_error(unknown, "UPLOAD_NOT_FOUND", retryable=False)
        finished = self.post(
            "write/finish",
            {"upload_id": begin3["upload_id"], "sha256": digest_ok},
            client=client,
        )
        self.assert_no_error(finished)
        self.assertEqual(b"ab", (root / "declared.txt").read_bytes())
        # 未知 upload_id 的中止幂等成功
        self.assertEqual(
            {}, self.post("write/abort", {"upload_id": "bad"}, client=client)
        )

    def test_finish_recheck_after_delete_cleans_staging_over_http(self) -> None:
        wid = self.new_workspace()
        base = self.fields(wid, path="/sandbox/workspace/a.txt")
        begin = self.post("write/begin", {**base, "total_size": 1})
        upload_id = begin["upload_id"]
        self.post(
            "write/chunk",
            {
                "upload_id": upload_id,
                "offset": 0,
                "data": base64.b64encode(b"x").decode("ascii"),
            },
        )
        self.store.set_status(wid, WorkspaceStatus.DELETED)
        self.wake_calls.clear()
        body = self.post(
            "write/finish",
            {"upload_id": upload_id, "sha256": hashlib.sha256(b"x").hexdigest()},
        )
        self.assert_error(body, "WORKSPACE_DELETED", retryable=False)
        self.assertFalse((self.ws_dir(wid) / "a.txt").exists())
        self.assertFalse((self.staging_root / upload_id).exists())
        self.assertEqual({}, self.store.holders)
        self.assertIsNone(self.store.workspaces[wid]["state"].holder_task_id)
        self.assertEqual([wid], self.wake_calls)

    def test_skill_digest_cache_stability_and_unconfigured_over_http(self) -> None:
        skill_file = self.skills_root / "guide.md"
        skill_file.write_text("skill v1\n", encoding="utf-8")
        first = self.post("skill-catalog-digest", {})
        self.assert_no_error(first)
        self.assertTrue(first["configured"])
        self.assertEqual(1, first["file_count"])
        self.assertEqual(len(b"skill v1\n"), first["total_bytes"])

        # TTL 内修改文件内容：摘要走缓存保持稳定
        skill_file.write_text("skill v2 much longer\n", encoding="utf-8")
        cached = self.post("skill-catalog-digest", {})
        self.assertEqual(first, cached)

        # 缓存过期后重新计算，内容与大小都变化
        self.monotonic_now += 301.0
        refreshed = self.post("skill-catalog-digest", {})
        self.assert_no_error(refreshed)
        self.assertNotEqual(first["digest"], refreshed["digest"])
        self.assertEqual(len(b"skill v2 much longer\n"), refreshed["total_bytes"])

        # 手工失效缓存后立即重算
        skill_file.write_text("skill v3\n", encoding="utf-8")
        self.service.invalidate_skill_digest_cache()
        invalidated = self.post("skill-catalog-digest", {})
        self.assertNotEqual(refreshed["digest"], invalidated["digest"])
        self.assertEqual(len(b"skill v3\n"), invalidated["total_bytes"])

        # 未配置技能目录：configured=false，摘要为空但字段齐全
        service_none = self.make_service(skill_root=None)
        client_none = self.make_client(service_none)
        unconfigured = self.post("skill-catalog-digest", {}, client=client_none)
        self.assert_no_error(unconfigured)
        self.assertEqual(
            {"digest": "", "file_count": 0, "total_bytes": 0, "configured": False},
            unconfigured,
        )
        # 配置了但目录不存在：同样按未配置
        service_missing = self.make_service(skill_root=self.base / "missing-skills")
        client_missing = self.make_client(service_missing)
        missing = self.post("skill-catalog-digest", {}, client=client_missing)
        self.assertFalse(missing["configured"])
        self.assertEqual("", missing["digest"])


class FileOpsHttpFailurePathsTest(FileOpsHttpTestBase):
    def test_finish_replace_failure_over_http(self) -> None:
        wid = self.new_workspace()
        upload_id = self.begin_chunk(wid, "/sandbox/workspace/a.txt", b"x")
        real_replace = os.replace

        def failing_replace(src, dst, *args, **kwargs):
            if kwargs.get("dst_dir_fd") is not None:
                raise OSError(errno.EIO, "replace failed")
            return real_replace(src, dst, *args, **kwargs)

        with mock.patch("app.file_ops.os.replace", side_effect=failing_replace):
            body = self.post(
                "write/finish",
                {"upload_id": upload_id, "sha256": hashlib.sha256(b"x").hexdigest()},
            )
        error = self.assert_error(body, "FINISH_REPLACE_FAILED", retryable=False)
        self.assertIn("写入目标文件失败", error["message"])
        self.assertFalse((self.ws_dir(wid) / "a.txt").exists())
        self.assertFalse((self.staging_root / upload_id).exists())
        self.assertEqual({}, self.store.holders)
        self.assertIsNone(self.store.workspaces[wid]["state"].holder_task_id)
        self.assertEqual([wid], self.wake_calls)

    def test_finish_release_failure_deletes_staging_and_retry_not_found_over_http(self) -> None:
        wid = self.new_workspace()
        root = self.ws_dir(wid)
        upload_id = self.begin_chunk(wid, "/sandbox/workspace/a.txt", b"x")
        self.assertTrue((self.staging_root / upload_id).exists())
        self.wake_calls.clear()
        self.store.release_error = RuntimeError("release failed")
        finish_payload = {
            "upload_id": upload_id,
            "sha256": hashlib.sha256(b"x").hexdigest(),
        }
        body = self.post("write/finish", finish_payload)
        error = self.assert_error(body, "FINISH_RELEASE_FAILED", retryable=False)
        self.assertIn("文件已写入，但释放工作区占用失败", error["message"])
        # 文件已提交，暂存已在提交后立即删除（先删元数据），释放失败不唤醒、不清槽
        self.assertEqual(b"x", (root / "a.txt").read_bytes())
        self.assertFalse((self.staging_root / upload_id).exists())
        self.assertEqual([], self.wake_calls)
        self.assertEqual(1, len(self.store.holders))
        self.assertIsNotNone(self.store.workspaces[wid]["state"].holder_task_id)
        # 重试同一 upload_id：暂存元数据已删 → UPLOAD_NOT_FOUND
        self.store.release_error = None
        retry = self.post("write/finish", finish_payload)
        self.assert_error(retry, "UPLOAD_NOT_FOUND", retryable=False)
        self.assertEqual(b"x", (root / "a.txt").read_bytes())

    def test_finish_failure_after_ownership_error_releases_and_wakes_over_http(self) -> None:
        wid = self.new_workspace()
        upload_id = self.begin_chunk(wid, "/sandbox/workspace/newdir/a.txt", b"x")
        self.wake_calls.clear()
        with mock.patch("os.fchown", side_effect=OSError(errno.EPERM, "denied")):
            body = self.post(
                "write/finish",
                {"upload_id": upload_id, "sha256": hashlib.sha256(b"x").hexdigest()},
            )
        self.assert_error(body, "OWNERSHIP_NORMALIZATION_FAILED", retryable=False)
        self.assertFalse((self.ws_dir(wid) / "newdir").exists())
        self.assertFalse((self.staging_root / upload_id).exists())
        self.assertEqual({}, self.store.holders)
        self.assertIsNone(self.store.workspaces[wid]["state"].holder_task_id)
        self.assertEqual([wid], self.wake_calls)

    def test_replace_atomic_failure_over_http(self) -> None:
        wid = self.new_workspace()
        root = self.ws_dir(wid)
        (root / "a.txt").write_text("hello", encoding="utf-8")
        real_replace = os.replace

        def failing_replace(src, dst, *args, **kwargs):
            if kwargs.get("dst_dir_fd") is not None:
                raise OSError(errno.EIO, "replace failed")
            return real_replace(src, dst, *args, **kwargs)

        with mock.patch("app.file_ops.os.replace", side_effect=failing_replace):
            body = self.post(
                "replace",
                {
                    **self.fields(wid, path="/sandbox/workspace/a.txt"),
                    "old_text": "hello",
                    "new_text": "bye",
                },
            )
        error = self.assert_error(body, "FINISH_REPLACE_FAILED", retryable=False)
        self.assertIn("写入目标文件失败", error["message"])
        self.assertEqual("hello", (root / "a.txt").read_text(encoding="utf-8"))
        self.assertEqual({}, self.store.holders)
        self.assertIsNone(self.store.workspaces[wid]["state"].holder_task_id)
        self.assertEqual([wid], self.wake_calls)
        self.assertEqual([], list(self.staging_root.iterdir()))

    def test_replace_release_failure_over_http(self) -> None:
        wid = self.new_workspace()
        root = self.ws_dir(wid)
        (root / "a.txt").write_text("hello", encoding="utf-8")
        self.wake_calls.clear()
        self.store.release_error = RuntimeError("release failed")
        body = self.post(
            "replace",
            {
                **self.fields(wid, path="/sandbox/workspace/a.txt"),
                "old_text": "hello",
                "new_text": "bye",
            },
        )
        error = self.assert_error(body, "FINISH_RELEASE_FAILED", retryable=False)
        self.assertIn("替换已生效，但释放工作区占用失败", error["message"])
        self.assertEqual("bye", (root / "a.txt").read_text(encoding="utf-8"))
        self.assertEqual([], self.wake_calls)
        self.assertEqual([], list(self.staging_root.iterdir()))
        self.assertEqual(1, len(self.store.holders))

    def test_replace_recheck_failure_releases_and_wakes_over_http(self) -> None:
        wid = self.new_workspace()
        root = self.ws_dir(wid)
        (root / "a.txt").write_text("hello", encoding="utf-8")
        self.store.after_begin = lambda ws_id, holder: self.store.set_status(
            ws_id, WorkspaceStatus.SEALED
        )
        try:
            body = self.post(
                "replace",
                {
                    **self.fields(wid, path="/sandbox/workspace/a.txt"),
                    "old_text": "hello",
                    "new_text": "bye",
                },
            )
        finally:
            self.store.after_begin = None
        error = self.assert_error(body, "WORKSPACE_DELETING", retryable=False)
        self.assertIn("sealed", error["message"])
        self.assertEqual("hello", (root / "a.txt").read_text(encoding="utf-8"))
        self.assertEqual({}, self.store.holders)
        self.assertIsNone(self.store.workspaces[wid]["state"].holder_task_id)
        self.assertEqual([wid], self.wake_calls)
        if self.staging_root.exists():
            self.assertEqual([], list(self.staging_root.iterdir()))

    def test_replace_mid_failure_ownership_releases_and_wakes_over_http(self) -> None:
        wid = self.new_workspace()
        root = self.ws_dir(wid)
        (root / "a.txt").write_text("hello", encoding="utf-8")
        self.wake_calls.clear()
        real_fchown = os.fchown

        def fail_fchown_for_files_only(fd: int, uid: int, gid: int) -> None:
            if stat.S_ISDIR(os.fstat(fd).st_mode):
                real_fchown(fd, uid, gid)
                return
            raise OSError(errno.EPERM, "denied")

        with mock.patch("os.fchown", side_effect=fail_fchown_for_files_only):
            body = self.post(
                "replace",
                {
                    **self.fields(wid, path="/sandbox/workspace/a.txt"),
                    "old_text": "hello",
                    "new_text": "bye",
                },
            )
        self.assert_error(body, "OWNERSHIP_NORMALIZATION_FAILED", retryable=False)
        self.assertEqual("hello", (root / "a.txt").read_text(encoding="utf-8"))
        self.assertEqual({}, self.store.holders)
        self.assertIsNone(self.store.workspaces[wid]["state"].holder_task_id)
        self.assertEqual([wid], self.wake_calls)
        self.assertEqual([], list(self.staging_root.iterdir()))

    def test_delete_release_failure_over_http(self) -> None:
        wid = self.new_workspace()
        root = self.ws_dir(wid)
        (root / "a.txt").write_text("a", encoding="utf-8")
        self.wake_calls.clear()
        self.store.release_error = RuntimeError("release failed")
        body = self.post("delete", self.fields(wid, path="/sandbox/workspace/a.txt"))
        error = self.assert_error(body, "FINISH_RELEASE_FAILED", retryable=False)
        self.assertIn("文件已删除，但释放工作区占用失败", error["message"])
        self.assertFalse((root / "a.txt").exists())
        self.assertEqual([], self.wake_calls)
        self.assertEqual(1, len(self.store.holders))

    def test_delete_recheck_failure_releases_and_wakes_over_http(self) -> None:
        wid = self.new_workspace()
        root = self.ws_dir(wid)
        (root / "a.txt").write_text("a", encoding="utf-8")
        self.store.after_begin = lambda ws_id, holder: self.store.set_status(
            ws_id, WorkspaceStatus.DELETING
        )
        self.wake_calls.clear()
        try:
            body = self.post(
                "delete", self.fields(wid, path="/sandbox/workspace/a.txt")
            )
        finally:
            self.store.after_begin = None
        error = self.assert_error(body, "WORKSPACE_DELETING", retryable=False)
        self.assertIn("deleting", error["message"])
        self.assertTrue((root / "a.txt").exists())
        self.assertEqual({}, self.store.holders)
        self.assertIsNone(self.store.workspaces[wid]["state"].holder_task_id)
        self.assertEqual([wid], self.wake_calls)
