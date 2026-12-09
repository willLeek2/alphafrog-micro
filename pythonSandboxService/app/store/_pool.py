"""存储包内部用的 PostgreSQL 连接池。

一个很小的连接池：空闲连接列表加一个条件变量，不引入额外的池库。连接用完归还；
已关闭或已断开的连接直接丢弃，下次取用时重新建。每个存储包方法用一个连接跑一个事务。
"""
from __future__ import annotations

import threading
from contextlib import contextmanager
from typing import Callable, Iterator

import psycopg


class ConnectionPool:
    def __init__(self, connect: Callable[[], psycopg.Connection], *, max_size: int = 8):
        if max_size < 1:
            raise ValueError("max_size must be at least 1")
        self._connect = connect
        self._max_size = max_size
        self._idle: list[psycopg.Connection] = []
        self._created = 0
        self._closed = False
        self._cond = threading.Condition()

    @contextmanager
    def connection(self) -> Iterator[psycopg.Connection]:
        """借出一个连接；正常或异常退出都归还。借出期间归调用方独占。"""
        conn = self._acquire()
        try:
            yield conn
        finally:
            self._release(conn)

    def _acquire(self) -> psycopg.Connection:
        with self._cond:
            while True:
                # 等待中被关闭的池：回到循环开头就报错，不再新建连接
                if self._closed:
                    raise RuntimeError("connection pool is closed")
                while self._idle:
                    conn = self._idle.pop()
                    if self._healthy(conn):
                        return conn
                    self._discard(conn)
                if self._created < self._max_size:
                    self._created += 1
                    break
                self._cond.wait()
        try:
            return self._connect()
        except Exception:
            with self._cond:
                self._created -= 1
                self._cond.notify()
            raise

    def _release(self, conn: psycopg.Connection) -> None:
        with self._cond:
            if self._closed or not self._healthy(conn):
                self._discard(conn)
                self._cond.notify()
                return
        # 连接可能停在未提交的事务里（调用方异常退出）：回滚后再归还。
        # 回滚是一次数据库往返，放在锁外做，不挡住别的线程借还连接。
        healthy = True
        try:
            if conn.info.transaction_status is not psycopg.pq.TransactionStatus.IDLE:
                conn.rollback()
        except Exception:
            healthy = False
        with self._cond:
            if self._closed or not healthy or not self._healthy(conn):
                self._discard(conn)
            else:
                self._idle.append(conn)
            self._cond.notify()

    def close(self) -> None:
        with self._cond:
            self._closed = True
            while self._idle:
                self._discard(self._idle.pop())
            # 唤醒还在等连接的线程：它们回到循环开头会看到池已关闭并报错，而不是一直等下去
            self._cond.notify_all()

    def _discard(self, conn: psycopg.Connection) -> None:
        try:
            conn.close()
        except Exception:
            pass
        self._created = max(0, self._created - 1)

    @staticmethod
    def _healthy(conn: psycopg.Connection) -> bool:
        return not conn.closed and not conn.broken
