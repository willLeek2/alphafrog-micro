"""服务层测试的公共基类：给 app.main 注入一个连着测试数据库的存储包实例。

需要环境变量 AF_SANDBOX_STORE_TEST_DSN 指向一个 PostgreSQL 测试库；没有设置时
继承本基类的整个测试类跳过。setUpClass 执行 026 号迁移脚本建表（幂等），
每个用例前清空两张表、把 main.task_store 换成本用例的存储包实例、清空 main 的
本地队列与延后表；用例结束后恢复原来的 main.task_store 并关闭连接池。
"""
from __future__ import annotations

import hashlib
import os
import unittest
import uuid
from pathlib import Path
from typing import List, Optional

import psycopg

from app import main as main_module
from app.models import ExecuteRequest
from app.store import DurableTaskStore

DSN = os.environ.get("AF_SANDBOX_STORE_TEST_DSN", "")
# 026 建表迁移在仓库根目录下（tests/ 的上两级就是仓库根）
MIGRATION = (
    Path(__file__).resolve().parents[2]
    / "migrate"
    / "migrations"
    / "upgrades"
    / "v1.5"
    / "033_sandbox_task_and_workspace.sql"
)
FINGERPRINT_A = "sha256:" + "a" * 64
FINGERPRINT_B = "sha256:" + "b" * 64


def needs_db() -> None:
    if not DSN:
        raise unittest.SkipTest("AF_SANDBOX_STORE_TEST_DSN 未设置：跳过需要 PostgreSQL 的测试")


def ws_request(
    run_id: Optional[str],
    workspace_id: Optional[str],
    call: str = "call-1",
    fingerprint: str = FINGERPRINT_A,
    code: str = "print(1)",
) -> ExecuteRequest:
    """带工作区的执行请求；workspace_id 为 None 时三个身份字段一起缺省（旧式请求，这里带一个 dataset_id）。"""
    common = dict(
        code=code,
        operation_id=f"{run_id}:{call}:1" if run_id is not None else f"cap:{call}:1",
        request_fingerprint=fingerprint,
        resource_class="STANDARD",
        memory_limit_bytes=512 * 1024 * 1024,
        timeout_millis=60_000,
        runtime_environment_version="python-runtime-v1",
        canonical_spec_schema_version="sandbox_create_v1",
        code_hash="sha256:" + hashlib.sha256(code.encode("utf-8")).hexdigest(),
        immutable_dataset_snapshot_digest="sha256:" + "c" * 64,
        libraries_digest="sha256:" + "d" * 64,
        sandbox_options_digest="sha256:" + "e" * 64,
    )
    if workspace_id is None:
        common.update(dataset_id="ds")
    else:
        common.update(dataset_id=None, run_id=run_id, workspace_id=workspace_id, workspace_generation="1")
    return ExecuteRequest(**common)


class StoreTestBase(unittest.TestCase):
    """每个用例一个新的存储包实例（实例身份 inst-test），main.task_store 指向它。"""

    INSTANCE_ID = "inst-test"
    # 子类可以覆盖：构造存储包时用的排队上限、工作区创建开关、租约时长
    QUEUE_CAP: Optional[int] = 128
    WORKSPACE_CREATION_ENABLED = True
    LEASE_SECONDS = 90.0

    store: DurableTaskStore

    @classmethod
    def setUpClass(cls) -> None:
        needs_db()
        with psycopg.connect(DSN, autocommit=True) as conn:
            conn.execute(MIGRATION.read_text(encoding="utf-8"))

    def setUp(self) -> None:
        self.admin = psycopg.connect(DSN, autocommit=True)
        self.addCleanup(self.admin.close)
        self.store = DurableTaskStore(
            DSN,
            instance_id=self.INSTANCE_ID,
            queue_cap=self.QUEUE_CAP,
            workspace_creation_enabled=self.WORKSPACE_CREATION_ENABLED,
            lease_seconds=self.LEASE_SECONDS,
        )
        self.addCleanup(self.store.close)
        self._previous_store = main_module.task_store
        main_module.task_store = self.store
        self.addCleanup(self._restore_main_store)
        self.reset_main_state()
        self.addCleanup(self.reset_main_state)
        self.truncate_tables()

    def _restore_main_store(self) -> None:
        main_module.task_store = self._previous_store

    def truncate_tables(self) -> None:
        self.admin.execute("TRUNCATE alphafrog_sandbox_task, alphafrog_sandbox_workspace")

    def reset_main_state(self) -> None:
        """清空 main 的本地队列与延后表（它们是进程级对象，会跨用例残留）。"""
        while not main_module.task_queue.empty():
            main_module.task_queue.get_nowait()
            main_module.task_queue.task_done()
        main_module.workspace_deferrals = main_module._WorkspaceDeferralRegistry()

    def sql(self, statement: str, params=()) -> None:
        self.admin.execute(statement, params)

    def fetchone(self, statement: str, params=()):
        return self.admin.execute(statement, params).fetchone()

    def new_workspace(self, run_id: str):
        """申请一个工作区，返回 WorkspaceInfo（workspace_id 在 .workspace_id）。"""
        from app.models import AcquireWorkspaceRequest

        response = self.store.acquire_workspace(AcquireWorkspaceRequest(run_id=run_id))
        self.assertIsNone(response.workspace_result)
        return response.workspace

    def queue_ids(self) -> List[str]:
        return list(main_module.task_queue._queue)  # noqa: SLF001 - 测试读取队列内容的唯一办法

    def new_task_id(self) -> str:
        return str(uuid.uuid4())
