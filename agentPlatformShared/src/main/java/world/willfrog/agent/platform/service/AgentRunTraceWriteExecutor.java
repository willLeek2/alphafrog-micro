package world.willfrog.agent.platform.service;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 运行轨迹长期明细写入服务专用的有界工作线程池。
 *
 * <p>设计目标与约束：</p>
 * <ul>
 *   <li>工作线程数量固定（默认 2），线程名形如 {@code run-trace-writer-1}，全部是守护线程；</li>
 *   <li>任务队列同时受<b>字节数上限</b>与<b>条数上限</b>控制：入队前检查加入后是否会超过任一上限，
 *       超过即拒绝（{@link #trySubmit} 返回 false），不阻塞调用线程、不淘汰已有任务；</li>
 *   <li>任务提交只在调用线程做一次非阻塞尝试；工作线程取出任务后在锁外执行，执行异常一律被捕获，
 *       不会导致工作线程退出；</li>
 *   <li>优雅停机：{@link #shutdown(long)} 先停止接收新任务，再等待已接受的任务（含运行中与排队中）
 *       完成，最多等待指定秒数；等待超时后清空仍未执行的排队任务并中断工作线程，由调用方记录丢弃数量。</li>
 * </ul>
 *
 * <p>不在工作线程中睡眠重试，也不做任何 I/O 之外的等待；队列字节只统计仍在排队的任务，
 * 正在执行的任务由调用方按在途数量另行计入最坏内存估算。</p>
 */
final class AgentRunTraceWriteExecutor {

    private final int threadCount;
    private final long maxBytes;
    private final int maxItems;
    private final String threadNamePrefix;

    private final ReentrantLock lock = new ReentrantLock();
    private final Condition notEmpty = lock.newCondition();
    private final Condition idle = lock.newCondition();
    private final Deque<QueuedTask> queue = new ArrayDeque<>();
    private final List<Thread> workers = new ArrayList<>();

    private long queuedBytes;
    private int running;
    private boolean started;
    private boolean shutdown;
    private long droppedOnShutdownCount;
    private long droppedOnShutdownBytes;

    AgentRunTraceWriteExecutor(int threadCount, long maxBytes, int maxItems, String threadNamePrefix) {
        this.threadCount = Math.max(1, threadCount);
        this.maxBytes = Math.max(0L, maxBytes);
        this.maxItems = Math.max(0, maxItems);
        this.threadNamePrefix = threadNamePrefix == null ? "run-trace-writer-" : threadNamePrefix;
    }

    /**
     * 非阻塞尝试提交一个任务。
     *
     * @param task           任务本身；为空返回 false
     * @param estimatedBytes 该任务按 UTF-8 字节加固定开销估算的排队占用
     * @return true 表示已接受并排队（或即将由工作线程取出）；false 表示已停机或队列满被拒绝
     */
    boolean trySubmit(Runnable task, long estimatedBytes) {
        if (task == null) {
            return false;
        }
        long bytes = Math.max(0L, estimatedBytes);
        lock.lock();
        try {
            if (shutdown) {
                return false;
            }
            if (maxItems <= 0 || maxBytes <= 0) {
                return false;
            }
            if (queue.size() >= maxItems || bytes > maxBytes - queuedBytes) {
                return false;
            }
            ensureStartedLocked();
            queue.addLast(new QueuedTask(task, bytes));
            queuedBytes += bytes;
            notEmpty.signal();
            return true;
        } finally {
            lock.unlock();
        }
    }

    /**
     * 优雅停机：停止接收新任务并等待已接受任务完成，最多等待 {@code awaitSeconds} 秒。
     *
     * <p>等待超时或线程被中断时，未执行的排队任务会被丢弃并计入
     * {@link #droppedOnShutdownCount()} / {@link #droppedOnShutdownBytes()}，随后中断工作线程。</p>
     */
    void shutdown(long awaitSeconds) {
        lock.lock();
        try {
            if (shutdown && workers.isEmpty()) {
                return;
            }
            shutdown = true;
            notEmpty.signalAll();
            long deadlineNanos = System.nanoTime() + TimeUnit.SECONDS.toNanos(Math.max(0L, awaitSeconds));
            while (!queue.isEmpty() || running > 0) {
                long remainingNanos = deadlineNanos - System.nanoTime();
                if (remainingNanos <= 0L) {
                    break;
                }
                try {
                    idle.awaitNanos(remainingNanos);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            if (!queue.isEmpty()) {
                droppedOnShutdownCount += queue.size();
                droppedOnShutdownBytes += queuedBytes;
                queue.clear();
                queuedBytes = 0L;
            }
            if (running > 0) {
                for (Thread worker : workers) {
                    worker.interrupt();
                }
            }
            notEmpty.signalAll();
            idle.signalAll();
        } finally {
            lock.unlock();
        }
    }

    int queuedCount() {
        lock.lock();
        try {
            return queue.size();
        } finally {
            lock.unlock();
        }
    }

    long queuedBytes() {
        lock.lock();
        try {
            return queuedBytes;
        } finally {
            lock.unlock();
        }
    }

    int runningCount() {
        lock.lock();
        try {
            return running;
        } finally {
            lock.unlock();
        }
    }

    long droppedOnShutdownCount() {
        lock.lock();
        try {
            return droppedOnShutdownCount;
        } finally {
            lock.unlock();
        }
    }

    long droppedOnShutdownBytes() {
        lock.lock();
        try {
            return droppedOnShutdownBytes;
        } finally {
            lock.unlock();
        }
    }

    private void ensureStartedLocked() {
        if (started) {
            return;
        }
        started = true;
        for (int i = 0; i < threadCount; i++) {
            Thread worker = new Thread(this::runWorker, threadNamePrefix + (i + 1));
            worker.setDaemon(true);
            workers.add(worker);
            worker.start();
        }
    }

    private void runWorker() {
        for (;;) {
            QueuedTask task;
            lock.lock();
            try {
                while (queue.isEmpty() && !shutdown) {
                    try {
                        notEmpty.await();
                    } catch (InterruptedException e) {
                        if (shutdown) {
                            idle.signalAll();
                            return;
                        }
                    }
                }
                if (queue.isEmpty() && shutdown) {
                    idle.signalAll();
                    return;
                }
                task = queue.pollFirst();
                queuedBytes -= task.estimatedBytes;
                running++;
            } finally {
                lock.unlock();
            }
            try {
                task.task.run();
            } catch (Throwable ignored) {
                // 任务内部已捕获全部异常；这里兜底保证工作线程不会因单个任务退出。
            } finally {
                lock.lock();
                try {
                    running--;
                    if (running == 0 && queue.isEmpty()) {
                        idle.signalAll();
                    }
                } finally {
                    lock.unlock();
                }
            }
        }
    }

    private static final class QueuedTask {
        private final Runnable task;
        private final long estimatedBytes;

        private QueuedTask(Runnable task, long estimatedBytes) {
            this.task = task;
            this.estimatedBytes = estimatedBytes;
        }
    }
}
