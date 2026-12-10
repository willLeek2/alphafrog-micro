"""存储包测试共用的建表帮助：执行 033 号建表迁移（幂等）。

单独成模块、不导入 app.main：只读写任务表与工作区表的测试（例如
test_store_workspaces）用不到服务配置，也就不该在读取测试列表时要求
AF_SANDBOX_IMAGE 这类环境变量。需要连着服务层的测试仍然从
tests.store_test_base 继承，那里再把本模块的名字原样转出。
"""
from __future__ import annotations

import os
import unittest
from pathlib import Path

import psycopg

DSN = os.environ.get("AF_SANDBOX_STORE_TEST_DSN", "")
# 033 建表迁移在仓库根目录下（tests/ 的上两级就是仓库根）
MIGRATION = (
    Path(__file__).resolve().parents[2]
    / "migrate"
    / "migrations"
    / "upgrades"
    / "v1.5"
    / "033_sandbox_task_and_workspace.sql"
)


def needs_db() -> None:
    if not DSN:
        raise unittest.SkipTest("AF_SANDBOX_STORE_TEST_DSN 未设置：跳过需要 PostgreSQL 的测试")


def ensure_store_schema() -> None:
    """执行 033 号建表迁移（幂等），保证任务表与工作区表存在。

    每个需要这两张表的测试类都在自己的 setUpClass 里调用一次：这样同一个提交
    在空数据库和已有测试库上得到相同的结果，不依赖测试类的执行顺序。
    """
    with psycopg.connect(DSN, autocommit=True) as conn:
        conn.execute(MIGRATION.read_text(encoding="utf-8"))
