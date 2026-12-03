"""DurableTaskStore（PostgreSQL 版）登记去重与重启行为的对等测试。

本文件对应改造前的 tests/test_task_store.py（当时存储包是单个 state.json 文件）。
改造后任务状态持久在 PostgreSQL 主库里（表由 migrate/migrations/upgrades/v1.5/
027_sandbox_task_and_workspace.sql 建出，幂等），所以这里保留的是旧测试对可观察
行为（登记结论、返回的任务记录、抛出的异常）的断言，删掉的是只因旧实现存在的
断言（内存字典 store.tasks、state.json 重开模拟重启）。

需要环境变量 AF_SANDBOX_STORE_TEST_DSN 指向 PostgreSQL 测试库；没有设置时
整个模块跳过。
"""
from __future__ import annotations

import os
import unittest
import uuid

# 本模块经由 tests.store_test_base 间接导入 app.main，而 app.main 在配置加载
# 阶段就要求显式给出沙箱镜像引用与校验模式；沿用本目录其他测试文件的写法，
# 在任何 app/tests 导入之前先把环境变量设好。
os.environ.setdefault(
    "AF_SANDBOX_IMAGE",
    "registry.local/alphafrog/runtime@sha256:" + "a" * 64,
)
os.environ.setdefault("AF_SANDBOX_IMAGE_VERIFY_MODE", "strict-release")

from app.models import Task, TaskStatus  # noqa: E402
from app.store import DurableTaskStore, OperationConflictError  # noqa: E402
from tests.store_test_base import (  # noqa: E402
    DSN,
    FINGERPRINT_A,
    FINGERPRINT_B,
    StoreTestBase,
    ws_request,
)


def new_task(request) -> Task:
    """构造一个排队中的任务；任务号必须是 UUID（新存储包把非 UUID 号当作「不存在」）。"""
    return Task(task_id=str(uuid.uuid4()), status=TaskStatus.QUEUED, request=request)


class DurableTaskStoreTest(StoreTestBase):
    """改造前 4 条登记/重启测试的对等版本。"""

    def test_same_operation_fingerprint_and_payload_returns_same_task(self) -> None:
        """同操作号同指纹重复登记：返回已有任务（existing=True），库里只有一条记录。

        改造前还断言内存字典 store.tasks 只有一项；字典内部结构已删，这里改成
        查表计数，对等的是「重复提交不产生第二条任务记录」。
        """
        ws = self.new_workspace("run-dup").workspace_id
        first = self.store.create_with_admission(new_task(ws_request("run-dup", ws)))
        duplicate = self.store.create_with_admission(new_task(ws_request("run-dup", ws)))

        self.assertFalse(first.existing)
        self.assertTrue(duplicate.existing)
        self.assertEqual(duplicate.task.task_id, first.task.task_id)
        self.assertEqual(self.fetchone("SELECT count(*) FROM alphafrog_sandbox_task")[0], 1)

    def test_same_supplied_fingerprint_cannot_mask_a_different_payload(self) -> None:
        """同一操作号、同一指纹但请求体不同（代码不一样）：按冲突处理，不悄悄返回旧任务。

        与改造前一致：存储包按请求体现算摘要再比一遍（表里不存摘要），
        客户端算错指纹时拿不到旧任务的结果。
        """
        ws = self.new_workspace("run-mask").workspace_id
        first = self.store.create_with_admission(new_task(ws_request("run-mask", ws)))

        with self.assertRaises(OperationConflictError):
            self.store.create_with_admission(
                new_task(ws_request("run-mask", ws, code="print(2)"))
            )
        # 已有记录的请求体保持原样
        self.assertEqual(self.store.get(first.task.task_id).request.code, "print(1)")
        self.assertEqual(self.fetchone("SELECT count(*) FROM alphafrog_sandbox_task")[0], 1)

    def test_different_fingerprint_conflicts_and_operation_query_is_durable(self) -> None:
        """不同指纹登记同一操作号：冲突；操作号查询换一个存储包实例（重启后）仍可用。

        改造前靠重新打开同一个 state.json 验证「持久」；状态现在在数据库里，
        改用同库的第二个存储包实例模拟重启后的服务，对等断言查重结果与指纹、
        请求摘要都还在。
        """
        ws = self.new_workspace("run-dur").workspace_id
        request = ws_request("run-dur", ws)
        created = self.store.create_with_admission(new_task(request)).task
        with self.assertRaises(OperationConflictError):
            self.store.create_with_admission(new_task(ws_request("run-dur", ws, fingerprint=FINGERPRINT_B)))

        restored = DurableTaskStore(DSN, instance_id="inst-restored")
        self.addCleanup(restored.close)
        task = restored.get_by_operation_id("run-dur:call-1:1")
        self.assertIsNotNone(task)
        self.assertEqual(task.task_id, created.task_id)
        self.assertEqual(task.request_fingerprint, FINGERPRINT_A)
        # 请求摘要在读取时按请求体重算，仍是小写 sha256 前缀的摘要
        self.assertTrue(task.payload_digest.startswith("sha256:"))

    def test_running_task_is_failed_after_lease_expires_and_queue_is_requeued(self) -> None:
        """改造前的 recover_after_restart 已删除：排队任务由 list_queued_tasks 取回重新入队，
        失联（租约到期）的运行中任务由 expire_leases 扫描记失败，操作号索引不丢。

        对等关系：旧测试断言「重启后失联任务记失败（finished_at 落库）且操作号还能查到」，
        这里用同一个库上的第二个实例模拟重启后的服务，先取回排队任务，再把到期的
        运行中任务扫成失败。
        """
        ws = self.new_workspace("run-restart").workspace_id
        running = self.store.create_with_admission(new_task(ws_request("run-restart", ws))).task
        self.assertFalse(self.store.begin_execution_exclusive(running.task_id).busy)
        # 不带工作区的排队任务：失联扫描不会把它当同工作区的连带任务记失败
        queued = self.store.create_with_admission(new_task(ws_request(None, None, call="q1"))).task

        # 重启后的新存储包实例：运行中任务不在重新入队名单里，排队任务在
        restored = DurableTaskStore(DSN, instance_id="inst-restored")
        self.addCleanup(restored.close)
        self.assertEqual([task.task_id for task in restored.list_queued_tasks()], [queued.task_id])

        # 模拟持有实例失联：把租约到期时间改到过去，再跑清理扫描
        self.sql(
            "UPDATE alphafrog_sandbox_task SET lease_expires_at = now() - interval '1 second' WHERE task_id = %s",
            (running.task_id,),
        )
        self.assertEqual(restored.expire_leases(), (1, 1, 0))
        recovered = restored.get(running.task_id)
        self.assertEqual(recovered.status, TaskStatus.FAILED)
        self.assertEqual(recovered.error, "OWNER_LOST")
        self.assertIsNotNone(recovered.finished_at)
        # 排队任务不受失联扫描影响，仍可重新入队
        self.assertEqual(restored.get(queued.task_id).status, TaskStatus.QUEUED)
        # 操作号索引没有丢：重启后仍能按操作号查到这条记录
        self.assertEqual(restored.get_by_operation_id("run-restart:call-1:1").task_id, running.task_id)


if __name__ == "__main__":
    unittest.main()
