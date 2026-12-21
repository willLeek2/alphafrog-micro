package world.willfrog.agent.platform.service;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static world.willfrog.agent.platform.service.AgentRunTraceTestSupport.await;

/**
 * 写入线程池：字节/条数双上限拒绝不阻塞、优雅停机等待已接受任务、超时丢弃并中断、单任务异常不影响工作线程。
 */
class AgentRunTraceWriteExecutorTest {

    @Test
    void rejectsTasksWhenItemOrByteLimitWouldBeExceededWithoutBlocking() throws Exception {
        AgentRunTraceWriteExecutor executor = new AgentRunTraceWriteExecutor(1, 100L, 2, "test-writer-");
        CountDownLatch firstStarted = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        List<Integer> executed = new CopyOnWriteArrayList<>();
        try {
            assertTrue(executor.trySubmit(() -> {
                firstStarted.countDown();
                try {
                    releaseFirst.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                executed.add(1);
            }, 10L));
            assertTrue(firstStarted.await(5, TimeUnit.SECONDS));
            await("工作线程占用", () -> executor.runningCount() == 1);

            assertTrue(executor.trySubmit(() -> executed.add(2), 60L), "队列 1 条 60 字节可接受");
            assertFalse(executor.trySubmit(() -> executed.add(3), 50L), "60+50 超过字节上限 100 应被拒绝");
            assertTrue(executor.trySubmit(() -> executed.add(4), 40L), "60+40 正好等于字节上限可接受");
            assertFalse(executor.trySubmit(() -> executed.add(5), 0L), "队列已有 2 条达到条数上限应被拒绝");

            assertEquals(2, executor.queuedCount());
            assertEquals(100L, executor.queuedBytes());
            releaseFirst.countDown();
            await("排队任务按序执行", () -> executed.size() == 3);
            assertEquals(List.of(1, 2, 4), executed);
        } finally {
            releaseFirst.countDown();
            executor.shutdown(1);
        }
    }

    @Test
    void gracefulShutdownWaitsForAcceptedTasksAndRejectsNewOnes() throws Exception {
        AgentRunTraceWriteExecutor executor = new AgentRunTraceWriteExecutor(1, 10_000L, 10, "test-writer-");
        CountDownLatch firstStarted = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        AtomicInteger completed = new AtomicInteger();
        try {
            assertTrue(executor.trySubmit(() -> {
                firstStarted.countDown();
                try {
                    releaseFirst.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                completed.incrementAndGet();
            }, 10L));
            assertTrue(firstStarted.await(5, TimeUnit.SECONDS));
            assertTrue(executor.trySubmit(completed::incrementAndGet, 10L));
            assertEquals(1, executor.queuedCount());

            Thread shutdownThread = new Thread(() -> executor.shutdown(3), "shutdown-caller");
            shutdownThread.start();
            Thread.sleep(120L);
            assertTrue(shutdownThread.isAlive(), "停机应等待已接受任务完成而不是立即返回");
            assertFalse(executor.trySubmit(() -> completed.incrementAndGet(), 1L), "停机后不再接收新任务");
            assertTrue(completed.get() < 2);

            releaseFirst.countDown();
            shutdownThread.join(5_000L);
            assertFalse(shutdownThread.isAlive());
            assertEquals(2, completed.get(), "已接受的运行中与排队任务都应执行完成");
            assertEquals(0L, executor.droppedOnShutdownCount());
            assertEquals(0, executor.queuedCount());
            assertEquals(0, executor.runningCount());
        } finally {
            releaseFirst.countDown();
        }
    }

    @Test
    void shutdownTimeoutDropsQueuedTasksAndInterruptsRunningTask() throws Exception {
        AgentRunTraceWriteExecutor executor = new AgentRunTraceWriteExecutor(1, 10_000L, 10, "test-writer-");
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean interrupted = new AtomicBoolean(false);
        AtomicInteger queuedRuns = new AtomicInteger();
        try {
            assertTrue(executor.trySubmit(() -> {
                started.countDown();
                try {
                    release.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    interrupted.set(true);
                    Thread.currentThread().interrupt();
                }
            }, 10L));
            assertTrue(started.await(5, TimeUnit.SECONDS));
            assertTrue(executor.trySubmit(queuedRuns::incrementAndGet, 30L));
            assertEquals(1, executor.queuedCount());

            long begin = System.nanoTime();
            executor.shutdown(0);
            long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - begin);

            assertTrue(elapsedMillis < 1_000L, "awaitSeconds=0 时应立即结束等待");
            assertEquals(1L, executor.droppedOnShutdownCount(), "未执行的排队任务被丢弃并计数");
            assertEquals(30L, executor.droppedOnShutdownBytes());
            assertEquals(0, executor.queuedCount());
            assertEquals(0, queuedRuns.get());
            await("停机超时后中断工作线程", interrupted::get);
        } finally {
            release.countDown();
        }
    }

    @Test
    void shutdownWaitsConfiguredSecondsBeforeGivingUp() throws Exception {
        AgentRunTraceWriteExecutor executor = new AgentRunTraceWriteExecutor(1, 10_000L, 10, "test-writer-");
        CountDownLatch started = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        try {
            assertTrue(executor.trySubmit(() -> {
                started.countDown();
                try {
                    release.await(10, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            }, 10L));
            assertTrue(started.await(5, TimeUnit.SECONDS));
            long begin = System.nanoTime();
            executor.shutdown(1);
            long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - begin);
            assertTrue(elapsedMillis >= 850L, "应至少等待接近配置的 1 秒，实际 " + elapsedMillis + "ms");
            assertTrue(elapsedMillis < 4_000L, "应在有界时间内返回，实际 " + elapsedMillis + "ms");
        } finally {
            release.countDown();
        }
    }

    @Test
    void taskExceptionDoesNotKillWorkerThread() throws Exception {
        AgentRunTraceWriteExecutor executor = new AgentRunTraceWriteExecutor(1, 10_000L, 10, "test-writer-");
        CountDownLatch secondRan = new CountDownLatch(1);
        try {
            assertTrue(executor.trySubmit(() -> {
                throw new IllegalStateException("任务自身异常");
            }, 1L));
            assertTrue(executor.trySubmit(secondRan::countDown, 1L));
            assertTrue(secondRan.await(5, TimeUnit.SECONDS), "前一个任务抛异常后工作线程仍应继续执行后续任务");
        } finally {
            executor.shutdown(1);
        }
    }
}
