"""存储包连接池的单元测试：用假的连接对象，不需要数据库。"""
from __future__ import annotations

import threading
import unittest

import psycopg.pq

from app.store._pool import ConnectionPool


class FakeConnection:
    """只带连接池会碰的几个属性和方法。"""

    def __init__(self):
        self.closed = False
        self.broken = False
        self.status = psycopg.pq.TransactionStatus.IDLE
        self.rollbacks = 0

    @property
    def info(self):
        return self

    @property
    def transaction_status(self):
        return self.status

    def rollback(self):
        self.rollbacks += 1
        self.status = psycopg.pq.TransactionStatus.IDLE

    def close(self):
        self.closed = True


class ConnectionPoolTests(unittest.TestCase):
    def test_reuse_and_rollback_before_return(self):
        created = []

        def connect():
            conn = FakeConnection()
            created.append(conn)
            return conn

        pool = ConnectionPool(connect, max_size=1)
        with pool.connection() as conn:
            conn.status = psycopg.pq.TransactionStatus.INTRANS  # 调用方异常退出，事务没提交
        self.assertEqual(len(created), 1)
        self.assertEqual(conn.rollbacks, 1, "归还前把没提交的事务回滚掉")
        with pool.connection() as again:
            self.assertIs(again, conn, "同一个连接被复用")
        self.assertEqual(len(created), 1)
        pool.close()
        self.assertTrue(conn.closed)

    def test_broken_connection_is_discarded_and_replaced(self):
        created = []

        def connect():
            conn = FakeConnection()
            created.append(conn)
            return conn

        pool = ConnectionPool(connect, max_size=1)
        with pool.connection() as conn:
            conn.broken = True
        self.assertEqual(conn.rollbacks, 0, "已断开的连接直接丢弃，不再对它回滚")
        with pool.connection() as fresh:
            self.assertIsNot(fresh, conn)
        self.assertEqual(len(created), 2)
        pool.close()

    def test_close_wakes_up_waiters(self):
        pool = ConnectionPool(FakeConnection, max_size=1)
        held = pool._acquire()
        errors = []

        def waiter():
            try:
                pool._acquire()
            except RuntimeError as exc:
                errors.append(str(exc))

        thread = threading.Thread(target=waiter)
        thread.start()
        # 先给等待线程一点时间进入等待（池里唯一的连接被占着，它只能等），再关闭连接池
        thread.join(timeout=0.3)
        pool.close()
        thread.join(timeout=5)
        self.assertFalse(thread.is_alive(), "关闭后等待的线程必须被唤醒并退出，不能一直挂着")
        self.assertEqual(errors, ["connection pool is closed"])
        pool._release(held)
        with self.assertRaises(RuntimeError):
            pool._acquire()


if __name__ == "__main__":
    unittest.main()
