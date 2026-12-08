"""服务层测试的公共基类：给 app.main 注入一个连着测试数据库的存储包实例。

需要环境变量 AF_SANDBOX_STORE_TEST_DSN 指向一个 PostgreSQL 测试库；没有设置时
继承本基类的整个测试类跳过。建表迁移是 033 号脚本（幂等），统一由
tests/store_schema.py 的 ensure_store_schema() 执行：继承本基类的类由 setUpClass
调用它；不继承本基类、但直接读写任务表或工作区表的测试类，在自己的 setUpClass
里调用它——全量测试按文件名顺序执行，不能指望别的测试类先把表建好。
每个用例前清空两张表、把 main.task_store 换成本用例的存储包实例、清空 main 的
本地队列与延后表；用例结束后恢复原来的 main.task_store 并关闭连接池。
"""
from __future__ import annotations

import unittest
import uuid
from typing import List, Optional

import psycopg

from app import main as main_module
from app.models import ExecuteRequest
from app.store import DurableTaskStore
# 建表帮助在不依赖服务配置的 tests.store_schema 里；这里原样转出，
# 既有测试 `from tests.store_test_base import DSN, ensure_store_schema, needs_db`
# 的导入方式不变。
from tests.store_schema import (  # noqa: F401
    DSN,
    MIGRATION,
    ensure_store_schema,
    needs_db,
)

FINGERPRINT_A = "sha256:" + "a" * 64
FINGERPRINT_B = "sha256:" + "b" * 64


def ws_request(
    run_id: Optional[str],
    workspace_id: Optional[str],
    call: str = "call-1",
    fingerprint: str = FINGERPRINT_A,
    code: str = "print(1)",
) -> ExecuteRequest:
    """带工作区的执行请求（15 字段形态）；workspace_id 为 None 时三个身份字段
    一起缺省（不带工作区的请求，这里带一个数据集）。内存上限取当前配置里
    STANDARD 档位的默认值（显式内存值必须等于档位默认值才会被接受）。"""
    common = dict(
        code=code,
        operation_id=f"{run_id}:{call}:1" if run_id is not None else f"cap:{call}:1",
        request_fingerprint=fingerprint,
        resource_class="STANDARD",
        memory_limit_bytes=main_module.config.standard_memory_limit_bytes,
        timeout_seconds=60.0,
    )
    if workspace_id is None:
        common.update(dataset_ids=["ds"])
    else:
        common.update(run_id=run_id, workspace_id=workspace_id, workspace_generation="1")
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
        ensure_store_schema()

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
