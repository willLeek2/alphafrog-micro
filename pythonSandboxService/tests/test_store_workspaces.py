"""存储包工作区事务的集成测试（需要本地临时 PostgreSQL）。

运行条件：环境变量 AF_SANDBOX_STORE_TEST_DSN 指向一个测试库；setUpClass 会把
migrate/migrations/upgrades/v1.5/033_sandbox_task_and_workspace.sql 的建表语句在
库里执行一遍（全部 IF NOT EXISTS，可重复执行），setUp 把两张表清空。没设 DSN
时整类跳过，不影响其他测试。

每个用例对照改造前的本地文件存储（app/task_store.py）核对一条语义：申请的建行
与身份冲突、封存的两种行与幂等键、查询三态、到期候选的分页与排除、两阶段删除
（含条件删除的撤销、排队任务的记失败、忙与缺失）、保留期清理。
"""
from __future__ import annotations

import os
import sys
import unittest
import uuid
from pathlib import Path

import psycopg
from psycopg.rows import dict_row

from app.models import WorkspaceQueryOutcome, WorkspaceResult, WorkspaceStatus
from app.store import contracts
from app.store._rows import from_db_time
from app.store.contracts import (
    DELETE_BUSY,
    DELETE_DONE,
    DELETE_MISSING,
    DELETE_RETRYABLE,
    DELETE_REVOKED,
    DELETE_STARTED,
)
from app.store.workspaces import (
    acquire_workspace,
    delete_workspace_begin,
    delete_workspace_finish,
    get_workspace,
    list_workspace_expiry_candidates,
    query_workspace,
    seal_workspace,
    sweep_workspace_retention,
)

# 与其它存储包测试同一种导入方式：把服务根目录放进 sys.path 再导入公共帮助函数。
# 建表帮助在不依赖服务配置的 tests.store_schema 里（不经 app.main，所以单独运行
# 本文件不要求 AF_SANDBOX_IMAGE 之类的环境变量）。
sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
from tests.store_schema import ensure_store_schema  # noqa: E402

STORE_TEST_DSN = os.environ.get("AF_SANDBOX_STORE_TEST_DSN")


class StoreWorkspacesTest(unittest.TestCase):
    """app.store.workspaces 全部事务对改造前语义的逐条核对。"""

    conn = None

    @classmethod
    def setUpClass(cls):
        if not STORE_TEST_DSN:
            raise unittest.SkipTest(
                "AF_SANDBOX_STORE_TEST_DSN 未设置：跳过需要 PostgreSQL 的存储包测试"
            )
        # 表由本类自己执行 033 号建表迁移建出（幂等），不依赖别的测试类。
        ensure_store_schema()
        cls.conn = psycopg.connect(STORE_TEST_DSN, autocommit=True)

    @classmethod
    def tearDownClass(cls):
        if cls.conn is not None:
            cls.conn.close()

    def setUp(self):
        self.conn.execute(
            "TRUNCATE alphafrog_sandbox_task, alphafrog_sandbox_workspace"
        )

    # ---- 直连 SQL 的小工具：读表、插测试行，不绕开被测函数的行为 ----

    def ws_row(self, workspace_id):
        with self.conn.cursor(row_factory=dict_row) as cur:
            cur.execute(
                "SELECT * FROM alphafrog_sandbox_workspace WHERE workspace_id = %s",
                (workspace_id,),
            )
            return cur.fetchone()

    def task_row(self, task_id):
        with self.conn.cursor(row_factory=dict_row) as cur:
            cur.execute(
                "SELECT * FROM alphafrog_sandbox_task WHERE task_id = %s",
                (task_id,),
            )
            return cur.fetchone()

    def count_rows(self, sql):
        with self.conn.cursor() as cur:
            cur.execute(sql)
            return cur.fetchone()[0]

    def insert_task(self, *, workspace_id, status):
        """直接插一条最小任务行：任务号、状态、所属工作区（request 为 NULL）。"""
        task_id = str(uuid.uuid4())
        with self.conn.cursor() as cur:
            cur.execute(
                "INSERT INTO alphafrog_sandbox_task (task_id, status, workspace_id)"
                " VALUES (%s, %s, %s)",
                (task_id, status, workspace_id),
            )
        return task_id

    def acquire(self, run_id, *, known_workspace_id=None, known_generation=None, creation_enabled=True):
        return acquire_workspace(
            self.conn,
            workspace_id=str(uuid.uuid4()),
            run_id=run_id,
            known_workspace_id=known_workspace_id,
            known_generation=known_generation,
            creation_enabled=creation_enabled,
        )

    def delete_fully(self, workspace_id):
        """把一个工作区走到已删除终态，供已删除场景复用。"""
        delete_workspace_begin(
            self.conn, workspace_id=workspace_id, idempotency_key="del"
        )
        delete_workspace_finish(
            self.conn, workspace_id=workspace_id, disk_removed=True
        )

    # ---- 申请（acquire_workspace）----

    def test_first_acquire_creates_active_row(self):
        """第一次申请创建 ACTIVE 行：generation 固定 "1"，活动时刻已落库。"""
        ws_id = str(uuid.uuid4())
        resp = acquire_workspace(
            self.conn,
            workspace_id=ws_id,
            run_id="run-a",
            known_workspace_id=None,
            known_generation=None,
            creation_enabled=True,
        )
        self.assertIsNone(resp.workspace_result, "首次申请不应有拒绝原因")
        self.assertIsNotNone(resp.workspace)
        self.assertEqual(resp.workspace.workspace_id, ws_id)
        self.assertEqual(resp.workspace.status, WorkspaceStatus.ACTIVE)
        self.assertEqual(resp.workspace.workspace_generation, "1")
        self.assertEqual(resp.workspace.owned_by_run_id, "run-a")
        row = self.ws_row(ws_id)
        self.assertIsNotNone(row, "申请后应有工作区行")
        self.assertEqual(row["status"], "ACTIVE")
        self.assertEqual(row["generation"], "1")
        self.assertEqual(row["run_id"], "run-a")
        self.assertIsNotNone(row["last_active_at"])
        self.assertIsNone(row["holder_task_id"])
        state = get_workspace(self.conn, ws_id)
        self.assertIsNotNone(state, "get_workspace 应读到刚建的行")
        self.assertEqual(state.status, WorkspaceStatus.ACTIVE)
        self.assertEqual(state.run_id, "run-a")
        with self.assertRaises(ValueError, msg="空 run_id 与改造前一样报输入错误"):
            self.acquire("   ")

    def test_second_acquire_same_run_returns_same_id(self):
        """同一 run 的第二次申请返回同一个工作区，不会长出第二行。"""
        first = self.acquire("run-a")
        second = self.acquire("run-a")
        self.assertEqual(second.workspace.workspace_id, first.workspace.workspace_id)
        self.assertEqual(second.workspace.status, WorkspaceStatus.ACTIVE)
        self.assertEqual(
            self.count_rows("SELECT count(*) FROM alphafrog_sandbox_workspace"), 1
        )

    def test_known_identity_mismatch_answers_conflict_without_creating(self):
        """已知身份对不上：回答身份冲突且不附工作区，库里也不创建任何新行。"""
        real_id = self.acquire("run-a").workspace.workspace_id
        cases = {
            "身份不存在": (str(uuid.uuid4()), "1", "run-a"),
            "代次不一致": (real_id, "2", "run-a"),
            "运行号不一致": (real_id, "1", "run-other"),
        }
        for label, (known_id, generation, run_id) in cases.items():
            with self.subTest(case=label):
                resp = self.acquire(
                    run_id, known_workspace_id=known_id, known_generation=generation
                )
                self.assertIsNone(resp.workspace, "冲突回答绝不发第二个身份")
                self.assertEqual(
                    resp.workspace_result,
                    WorkspaceResult.WORKSPACE_IDENTITY_CONFLICT,
                )
        self.assertEqual(
            self.count_rows("SELECT count(*) FROM alphafrog_sandbox_workspace"),
            1,
            "冲突回答不创建新行",
        )

    def test_sealed_rows_answer_deleting_on_acquire(self):
        """已封存的两种行（有目录/没有目录）申请时都回答 WORKSPACE_DELETING。"""
        self.acquire("run-a")
        seal_workspace(self.conn, run_id="run-a", idempotency_key="seal-a")
        resp = self.acquire("run-a")
        self.assertIsNone(resp.workspace)
        self.assertEqual(resp.workspace_result, WorkspaceResult.WORKSPACE_DELETING)

        seal_workspace(self.conn, run_id="run-ghost", idempotency_key="seal-g")
        resp2 = self.acquire("run-ghost")
        self.assertIsNone(resp2.workspace)
        self.assertEqual(resp2.workspace_result, WorkspaceResult.WORKSPACE_DELETING)
        self.assertEqual(
            self.count_rows(
                "SELECT count(*) FROM alphafrog_sandbox_workspace"
                " WHERE run_id = 'run-ghost'"
            ),
            1,
            "没有目录的封存行不因申请再长出 ACTIVE 行",
        )

    def test_deleted_row_returned_as_is_and_unsupported_only_without_row(self):
        """已删除的行原样返回、绝不重建；创建开关只在无行时回答不支持。"""
        ws_id = self.acquire("run-a").workspace.workspace_id
        self.delete_fully(ws_id)

        resp = self.acquire("run-a", creation_enabled=True)
        self.assertIsNone(resp.workspace_result)
        self.assertEqual(resp.workspace.workspace_id, ws_id, "删除后返回原行，绝不发新身份")
        self.assertEqual(resp.workspace.status, WorkspaceStatus.DELETED)
        self.assertEqual(
            self.count_rows("SELECT count(*) FROM alphafrog_sandbox_workspace"), 1
        )

        missing = self.acquire("run-fresh", creation_enabled=False)
        self.assertIsNone(missing.workspace)
        self.assertEqual(
            missing.workspace_result, WorkspaceResult.WORKSPACE_UNSUPPORTED
        )
        self.assertEqual(
            self.count_rows(
                "SELECT count(*) FROM alphafrog_sandbox_workspace"
                " WHERE run_id = 'run-fresh'"
            ),
            0,
            "不支持创建时不落行",
        )

        existing = self.acquire("run-a", creation_enabled=False)
        self.assertIsNone(existing.workspace_result, "已有的行照常服务，不受创建开关影响")
        self.assertIsNotNone(existing.workspace)
        self.assertEqual(existing.workspace.status, WorkspaceStatus.DELETED)

    # ---- 封存（seal_workspace）----

    def test_seal_flips_active_to_sealed_and_keeps_first_key(self):
        """封存把 ACTIVE 翻成 SEALED；重复封存幂等，第一个键留在行上。"""
        ws_id = self.acquire("run-a").workspace.workspace_id
        first = seal_workspace(self.conn, run_id="run-a", idempotency_key="seal-1")
        self.assertTrue(first.sealed)
        self.assertEqual(first.workspace.workspace_id, ws_id)
        self.assertEqual(first.workspace.status, WorkspaceStatus.SEALED)
        row = self.ws_row(ws_id)
        self.assertEqual(row["status"], "SEALED")
        self.assertIsNotNone(row["sealed_at"])
        self.assertEqual(row["seal_idempotency_key"], "seal-1")

        second = seal_workspace(self.conn, run_id="run-a", idempotency_key="seal-2")
        self.assertTrue(second.sealed)
        self.assertEqual(second.workspace.status, WorkspaceStatus.SEALED)
        row = self.ws_row(ws_id)
        self.assertEqual(row["status"], "SEALED")
        self.assertEqual(row["seal_idempotency_key"], "seal-1", "重复封存时第一个键保持不动")

    def test_seal_without_row_inserts_diskless_sealed_row(self):
        """没有工作区行的 run 封存时落一行 SEALED、最后活跃时刻为 NULL 的行。"""
        decision = seal_workspace(
            self.conn, run_id="run-ghost", idempotency_key="seal-g"
        )
        self.assertTrue(decision.sealed)
        self.assertIsNotNone(decision.workspace, "没有目录的封存也返回工作区记录")
        ws_id = decision.workspace.workspace_id
        self.assertEqual(decision.workspace.status, WorkspaceStatus.SEALED)
        self.assertIsNone(decision.workspace.last_active_at, "没有目录的封存行没有活动时刻")
        row = self.ws_row(ws_id)
        self.assertEqual(row["status"], "SEALED")
        self.assertIsNone(row["last_active_at"])
        self.assertIsNotNone(row["sealed_at"])
        self.assertEqual(row["seal_idempotency_key"], "seal-g")

    # ---- 查询（query_workspace）----

    def test_query_outcomes_not_found_found_found_deleted(self):
        """查询三态：无记录 NOT_FOUND；有记录 FOUND（含没有目录的封存行）；已删除 FOUND_DELETED。"""
        missing = query_workspace(self.conn, "run-none")
        self.assertEqual(missing.outcome, WorkspaceQueryOutcome.WORKSPACE_QUERY_NOT_FOUND)
        self.assertIsNone(missing.workspace)

        created = self.acquire("run-a")
        found = query_workspace(self.conn, "run-a")
        self.assertEqual(found.outcome, WorkspaceQueryOutcome.WORKSPACE_QUERY_FOUND)
        self.assertEqual(found.workspace.workspace_id, created.workspace.workspace_id)
        self.assertEqual(found.workspace.status, WorkspaceStatus.ACTIVE)

        seal_workspace(self.conn, run_id="run-ghost", idempotency_key="seal-g")
        diskless = query_workspace(self.conn, "run-ghost")
        self.assertEqual(
            diskless.outcome, WorkspaceQueryOutcome.WORKSPACE_QUERY_FOUND,
            "没有目录的封存行也算 FOUND",
        )
        self.assertIsNotNone(diskless.workspace)
        self.assertEqual(diskless.workspace.status, WorkspaceStatus.SEALED)
        self.assertIsNone(diskless.workspace.last_active_at)

        ws_id = created.workspace.workspace_id
        self.delete_fully(ws_id)
        deleted = query_workspace(self.conn, "run-a")
        self.assertEqual(
            deleted.outcome, WorkspaceQueryOutcome.WORKSPACE_QUERY_FOUND_DELETED
        )
        self.assertIsNotNone(deleted.workspace)
        self.assertEqual(deleted.workspace.workspace_id, ws_id)
        self.assertEqual(deleted.workspace.status, WorkspaceStatus.DELETED)

    # ---- 到期候选（list_workspace_expiry_candidates）----

    def test_expiry_candidates_exclude_diskless_and_deleted_and_paginate(self):
        """到期候选只含未删除且有活动时刻的行；令牌按工作区号翻页。"""
        active_ids = sorted(
            self.acquire(f"run-{n}").workspace.workspace_id for n in "abc"
        )
        ghost = seal_workspace(
            self.conn, run_id="run-ghost", idempotency_key="seal-g"
        ).workspace.workspace_id
        doomed = self.acquire("run-doomed").workspace.workspace_id
        self.delete_fully(doomed)

        page, token = list_workspace_expiry_candidates(self.conn, page_size=10)
        self.assertEqual(
            [c.workspace_id for c in page], active_ids, "候选页按工作区号排序且只含活跃行"
        )
        self.assertEqual(token, "", "一页装下全部时没有下一页令牌")
        for candidate in page:
            self.assertEqual(candidate.workspace_generation, "1")
            self.assertEqual(candidate.status, WorkspaceStatus.ACTIVE)
            self.assertTrue(candidate.run_id.startswith("run-"))
            self.assertTrue(
                candidate.last_active_at.endswith("Z"), "活动时刻用 RFC3339 带 Z 输出"
            )
        self.assertNotIn(ghost, [c.workspace_id for c in page], "没有目录的封存行不进到期候选")
        self.assertNotIn(doomed, [c.workspace_id for c in page], "已删除行不进到期候选")

        first_page, token = list_workspace_expiry_candidates(self.conn, page_size=2)
        self.assertEqual([c.workspace_id for c in first_page], active_ids[:2])
        self.assertEqual(token, active_ids[1], "令牌是本页最后一行的工作区号")
        second_page, token = list_workspace_expiry_candidates(
            self.conn, page_size=2, page_token=token
        )
        self.assertEqual([c.workspace_id for c in second_page], active_ids[2:])
        self.assertEqual(token, "", "翻到底后令牌为空串")

        with self.assertRaises(ValueError, msg="page_size 必须为正"):
            list_workspace_expiry_candidates(self.conn, page_size=0)
        with self.assertRaises(ValueError, msg="令牌不是本方法发过的工作区号，按输入错误处理"):
            list_workspace_expiry_candidates(self.conn, page_size=2, page_token="not-a-token")

    # ---- 删除第一阶段（delete_workspace_begin）----

    def test_delete_begin_revoked_on_stale_moment_and_started_on_current(self):
        """条件删除：扫描时刻已过期回答 REVOKED；当前时刻通过并进入 DELETING。"""
        ws_id = self.acquire("run-a").workspace.workspace_id
        row = self.ws_row(ws_id)
        current = contracts.format_activity_utc(from_db_time(row["last_active_at"]))
        self.assertTrue(current.endswith("Z"), "活动时刻读回后应格式化成带 Z 的 RFC3339")

        revoked = delete_workspace_begin(
            self.conn,
            workspace_id=ws_id,
            idempotency_key="del-1",
            expected_last_active_at="2000-01-01T00:00:00Z",
        )
        self.assertEqual(revoked.outcome, DELETE_REVOKED)
        self.assertIsNotNone(revoked.workspace, "被撤销时附上工作区让调用方看到现状")
        self.assertEqual(revoked.workspace.status, WorkspaceStatus.ACTIVE)
        self.assertEqual(self.ws_row(ws_id)["status"], "ACTIVE", "撤销后什么都没删")

        with self.assertRaises(ValueError, msg="格式非法的期望时刻是输入错误"):
            delete_workspace_begin(
                self.conn,
                workspace_id=ws_id,
                idempotency_key="del-2",
                expected_last_active_at="not-a-time",
            )
        self.assertEqual(self.ws_row(ws_id)["status"], "ACTIVE", "解析失败不改变任何状态")

        started = delete_workspace_begin(
            self.conn,
            workspace_id=ws_id,
            idempotency_key="del-1",
            expected_last_active_at=current,
        )
        self.assertEqual(started.outcome, DELETE_STARTED)
        self.assertEqual(started.workspace.status, WorkspaceStatus.DELETING)
        row = self.ws_row(ws_id)
        self.assertEqual(row["status"], "DELETING")
        self.assertEqual(row["delete_idempotency_key"], "del-1")

    def test_delete_begin_fails_queued_sibling_tasks(self):
        """进入删除中时，同工作区还在排队的任务全部记失败（含没有请求体的行）。"""
        ws_id = self.acquire("run-a").workspace.workspace_id
        queued = self.insert_task(workspace_id=ws_id, status="QUEUED")
        decision = delete_workspace_begin(
            self.conn, workspace_id=ws_id, idempotency_key="del-1"
        )
        self.assertEqual(decision.outcome, DELETE_STARTED)
        self.assertEqual(decision.workspace.status, WorkspaceStatus.DELETING)
        task = self.task_row(queued)
        self.assertEqual(task["status"], "FAILED")
        self.assertEqual(
            task["error"],
            f"workspace {ws_id} entered deletion; task not re-admitted",
            "错误说明沿用改造前的写法",
        )
        self.assertFalse(task["retryable"], "工作区没了的排队失败不可重试")
        self.assertIsNotNone(task["finished_at"])
        self.assertIsNotNone(task["result"], "记失败要落与改造前同一构造器的合成结果")
        self.assertEqual(task["result"]["exit_code"], contracts.SYNTHETIC_EXIT_CODE)
        self.assertEqual(task["result"]["retryable"], False)
        self.assertEqual(
            task["result"]["resource_usage"]["exit_reason"], "WORKSPACE_DELETING"
        )
        self.assertEqual(
            task["result"]["resource_usage"]["resource_class"],
            "UNKNOWN",
            "没有请求体的排队任务按 UNKNOWN 资源档合成",
        )
        self.assertFalse(task["result"]["resource_usage"]["attribution_complete"])

    def test_delete_begin_retry_continues_and_keeps_first_key(self):
        """删除中重试继续 STARTED：第一个幂等键保持不动，排队任务不再被翻动。"""
        ws_id = self.acquire("run-a").workspace.workspace_id
        queued = self.insert_task(workspace_id=ws_id, status="QUEUED")
        delete_workspace_begin(self.conn, workspace_id=ws_id, idempotency_key="del-1")
        self.assertIn(
            "entered deletion", self.task_row(queued)["error"]
        )

        retry = delete_workspace_begin(
            self.conn, workspace_id=ws_id, idempotency_key="del-2"
        )
        self.assertEqual(retry.outcome, DELETE_STARTED)
        self.assertEqual(
            self.ws_row(ws_id)["delete_idempotency_key"], "del-1", "重试不覆盖第一个键"
        )

        later = self.insert_task(workspace_id=ws_id, status="QUEUED")
        again = delete_workspace_begin(
            self.conn, workspace_id=ws_id, idempotency_key="del-3"
        )
        self.assertEqual(again.outcome, DELETE_STARTED)
        self.assertEqual(
            self.task_row(later)["status"], "QUEUED", "删除中重试不再翻动排队任务"
        )

    def test_delete_begin_busy_while_holder_running(self):
        """持有者任务还在运行中时删除被拒 BUSY；第二阶段同样回答 BUSY。"""
        ws_id = self.acquire("run-a").workspace.workspace_id
        holder = self.insert_task(workspace_id=ws_id, status="RUNNING")
        with self.conn.cursor() as cur:
            cur.execute(
                "UPDATE alphafrog_sandbox_workspace SET holder_task_id = %s"
                " WHERE workspace_id = %s",
                (holder, ws_id),
            )
        busy = delete_workspace_begin(
            self.conn, workspace_id=ws_id, idempotency_key="del-1"
        )
        self.assertEqual(busy.outcome, DELETE_BUSY)
        self.assertIsNotNone(busy.workspace, "忙时附上工作区")
        self.assertEqual(busy.workspace.status, WorkspaceStatus.ACTIVE)
        self.assertEqual(self.ws_row(ws_id)["status"], "ACTIVE", "忙时不能进入删除中")
        finish_busy = delete_workspace_finish(
            self.conn, workspace_id=ws_id, disk_removed=True
        )
        self.assertEqual(finish_busy.outcome, DELETE_BUSY, "没有进行中的删除就没有第二阶段")

    def test_delete_missing_for_unknown_workspace(self):
        """未知工作区号：第一阶段和第二阶段都回答 MISSING 且不附工作区。"""
        missing_begin = delete_workspace_begin(
            self.conn, workspace_id=str(uuid.uuid4()), idempotency_key="del-x"
        )
        self.assertEqual(missing_begin.outcome, DELETE_MISSING)
        self.assertIsNone(missing_begin.workspace)
        missing_finish = delete_workspace_finish(
            self.conn, workspace_id=str(uuid.uuid4()), disk_removed=True
        )
        self.assertEqual(missing_finish.outcome, DELETE_MISSING)
        self.assertIsNone(missing_finish.workspace)

    # ---- 删除第二阶段（delete_workspace_finish）----

    def test_delete_finish_retryable_then_done_then_idempotent(self):
        """收尾：没删盘留在删除中可重试；删盘写成已删除；重复收尾幂等。"""
        ws_id = self.acquire("run-a").workspace.workspace_id
        delete_workspace_begin(self.conn, workspace_id=ws_id, idempotency_key="del-1")

        retryable = delete_workspace_finish(
            self.conn, workspace_id=ws_id, disk_removed=False
        )
        self.assertEqual(retryable.outcome, DELETE_RETRYABLE)
        self.assertIsNotNone(retryable.workspace)
        self.assertEqual(
            retryable.workspace.status, WorkspaceStatus.DELETING, "没删掉目录保持在删除中"
        )
        self.assertIsNone(self.ws_row(ws_id)["deleted_at"])

        done = delete_workspace_finish(self.conn, workspace_id=ws_id, disk_removed=True)
        self.assertEqual(done.outcome, DELETE_DONE)
        self.assertEqual(done.workspace.status, WorkspaceStatus.DELETED)
        deleted_first = self.ws_row(ws_id)["deleted_at"]
        self.assertIsNotNone(deleted_first)

        again = delete_workspace_finish(
            self.conn, workspace_id=ws_id, disk_removed=True
        )
        self.assertEqual(again.outcome, DELETE_DONE, "已删除后的重复收尾是稳定的幂等回答")
        self.assertEqual(self.ws_row(ws_id)["deleted_at"], deleted_first, "幂等回答不再改审计时刻")

    # ---- 保留期清理（sweep_workspace_retention）----

    def test_retention_deletes_only_old_deleted_and_old_diskless_sealed(self):
        """保留期只删过期的已删除行和过期的、没有目录的封存行；有目录的封存行保留。"""
        old_deleted = self.acquire("run-old-del").workspace.workspace_id
        new_deleted = self.acquire("run-new-del").workspace.workspace_id
        for ws_id in (old_deleted, new_deleted):
            self.delete_fully(ws_id)
        old_diskless = seal_workspace(
            self.conn, run_id="run-old-seal", idempotency_key="s1"
        ).workspace.workspace_id
        new_diskless = seal_workspace(
            self.conn, run_id="run-new-seal", idempotency_key="s2"
        ).workspace.workspace_id
        keep_sealed = self.acquire("run-keep").workspace.workspace_id
        seal_workspace(self.conn, run_id="run-keep", idempotency_key="s3")
        keep_active = self.acquire("run-alive").workspace.workspace_id

        with self.conn.cursor() as cur:
            # 手动把要过期的行拔老：已删除行按 deleted_at 计龄，没有目录的封存行按 sealed_at 计龄
            cur.execute(
                "UPDATE alphafrog_sandbox_workspace"
                " SET deleted_at = now() - interval '31 days' WHERE workspace_id = %s",
                (old_deleted,),
            )
            cur.execute(
                "UPDATE alphafrog_sandbox_workspace"
                " SET sealed_at = now() - interval '31 days' WHERE workspace_id = %s",
                (old_diskless,),
            )

        removed = sweep_workspace_retention(self.conn, retention_days=30)
        self.assertEqual(removed, 2, "只删两行：过期的已删除行和过期的、没有目录的封存行")
        for ws_id in (old_deleted, old_diskless):
            self.assertIsNone(self.ws_row(ws_id), "过期行应被删掉")
        for ws_id in (new_deleted, new_diskless, keep_sealed, keep_active):
            self.assertIsNotNone(self.ws_row(ws_id), "未到期或有目录的行都保留")
        self.assertEqual(self.ws_row(keep_sealed)["status"], "SEALED")
        self.assertIsNotNone(
            self.ws_row(keep_sealed)["last_active_at"], "有目录的封存行不走保留期删行"
        )


if __name__ == "__main__":
    unittest.main()
