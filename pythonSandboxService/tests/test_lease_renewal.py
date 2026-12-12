"""续租跟随任务的执行过程（设计 3.3 规则 3）：服务只给工作进程正在执行的任务续租。

需要环境变量 AF_SANDBOX_STORE_TEST_DSN 指向测试库；没有设置时整个测试类跳过。
执行过程异常退出——工作进程在任务还是运行中时就放弃——任务不再被续租，租约到期后记失败。
"""
from __future__ import annotations

import asyncio
import contextlib
import os
import sys
import types
import unittest
import uuid
from unittest import mock

os.environ.setdefault("AF_SANDBOX_IMAGE", "sha256:" + "a" * 64)
os.environ.setdefault("AF_SANDBOX_IMAGE_ALLOW_DEV_TAG", "true")

# 本模块不真连 llm_sandbox：用桩模块占位，让 app.main 可以无 Docker 地导入
llm_sandbox = types.ModuleType("llm_sandbox")
llm_sandbox.SandboxSession = object
llm_sandbox_exceptions = types.ModuleType("llm_sandbox.exceptions")
llm_sandbox_exceptions.SandboxTimeoutError = TimeoutError
sys.modules.setdefault("llm_sandbox", llm_sandbox)
sys.modules.setdefault("llm_sandbox.exceptions", llm_sandbox_exceptions)

from app import main as main_module  # noqa: E402
from app.models import Task, TaskStatus  # noqa: E402
from tests.store_test_base import StoreTestBase, ws_request  # noqa: E402


class LeaseRenewalFollowsExecutionTests(StoreTestBase):
    def setUp(self) -> None:
        super().setUp()
        main_module._executing_task_ids.clear()
        self.addCleanup(main_module._executing_task_ids.clear)

    def add_queued_task(self, call: str) -> Task:
        """直接经存储包登记一个排队中的任务（不进本地队列）。"""
        task = Task(task_id=str(uuid.uuid4()), status=TaskStatus.QUEUED, request=ws_request(None, None, call=call))
        decision = self.store.create_with_admission(task, admission=lambda: None)
        self.assertFalse(decision.existing)
        return decision.task

    def test_worker_registers_the_task_while_executing_and_forgets_it_afterwards(self) -> None:
        """工作进程执行期间任务在「正在执行」名单里；执行异常退出后不在名单里。"""
        task = self.add_queued_task("call-exec")
        seen: list = []

        async def fake_inner(executing_task, worker_id):
            seen.append(set(main_module._executing_task_ids))
            raise RuntimeError("执行过程异常退出")

        with mock.patch.object(main_module, "_process_task_inner", fake_inner):
            with self.assertRaises(RuntimeError):
                asyncio.run(main_module.process_task(task, worker_id=1))
        self.assertEqual(seen, [{task.task_id}])
        self.assertEqual(main_module._executing_task_ids, set())

    def test_only_named_running_tasks_are_renewed(self) -> None:
        """存储包只续点名的、本实例持有的运行中任务；没点名（工作进程已放弃）的任务原样到期。"""
        executing = self.add_queued_task("call-running")
        abandoned = self.add_queued_task("call-abandoned")
        for task in (executing, abandoned):
            self.assertIsNotNone(self.store.begin_execution_exclusive(task.task_id).task)

        self.assertEqual(self.store.renew_leases([executing.task_id]), 1)
        self.assertEqual(self.store.renew_leases([]), 0)
        self.assertEqual(self.store.renew_leases([abandoned.task_id, executing.task_id]), 2)

        # 工作进程放弃的任务：租约到期、没人续，到期扫描记失败；在执行的任务不受影响
        self.sql(
            "UPDATE alphafrog_sandbox_task SET lease_expires_at = now() - interval '1 second' WHERE task_id = %s",
            (abandoned.task_id,),
        )
        self.assertEqual(self.store.renew_leases([executing.task_id]), 1)
        self.assertEqual(self.store.expire_leases(), (1, 0, 0))
        self.assertEqual(self.store.get(abandoned.task_id).status, TaskStatus.FAILED)
        self.assertEqual(self.store.get(executing.task_id).status, TaskStatus.RUNNING)

    def test_renew_loop_names_exactly_the_executing_tasks_and_skips_the_database_when_idle(self) -> None:
        """续租循环：没有在执行的任务时不碰数据库；有则把名单原样交给存储包。"""
        previous_interval = main_module.config.store_lease_renew_seconds
        object.__setattr__(main_module.config, "store_lease_renew_seconds", 0.02)
        self.addCleanup(object.__setattr__, main_module.config, "store_lease_renew_seconds", previous_interval)

        calls: list = []

        def fake_renew(task_ids):
            calls.append(tuple(task_ids))
            return len(task_ids)

        async def run_loop_for(seconds: float) -> None:
            loop_task = asyncio.get_running_loop().create_task(main_module._lease_renew_loop())
            await asyncio.sleep(seconds)
            loop_task.cancel()
            with contextlib.suppress(asyncio.CancelledError):
                await loop_task

        with mock.patch.object(self.store, "renew_leases", fake_renew):
            asyncio.run(run_loop_for(0.1))
            self.assertEqual(calls, [], "空闲时续租循环不碰数据库")

            first, second = "11111111-1111-1111-1111-111111111111", "22222222-2222-2222-2222-222222222222"
            main_module._executing_task_ids.update({first, second})
            asyncio.run(run_loop_for(0.1))
        self.assertTrue(calls, "有在执行的任务时续租循环会调用存储包")
        for call in calls:
            self.assertEqual(sorted(call), [first, second])


if __name__ == "__main__":
    unittest.main()
