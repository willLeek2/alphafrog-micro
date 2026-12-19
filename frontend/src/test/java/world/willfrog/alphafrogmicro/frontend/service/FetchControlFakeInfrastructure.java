package world.willfrog.alphafrogmicro.frontend.service;

import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import world.willfrog.alphafrogmicro.common.dao.agent.AdminIdempotencyDao;
import world.willfrog.alphafrogmicro.common.dao.agent.FetchAdvisoryLockDao;
import world.willfrog.alphafrogmicro.common.fetchconfig.AdminFetchSettings;
import world.willfrog.alphafrogmicro.common.pojo.agent.AdminIdempotency;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;

/**
 * 幂等 / 配额并发测试用的本地假实现（不连真实 PostgreSQL）。
 *
 * <p>重要边界：真实 PostgreSQL 的 {@code pg_advisory_xact_lock} 是在数据库服务端按事务持有、
 * 提交/回滚自动释放的互斥锁；本地单元测试用 {@link ReentrantLock} + Spring 事务同步回调
 * 模拟同样的语义：同一个 (namespace, key) 同一时刻只允许一个事务进入，事务提交或回滚后释放。
 * 这能验证控制面代码的事务边界、加锁顺序和去重逻辑；但真实数据库上的 SQL 执行、锁等待
 * 和跨进程（多实例）互斥仍需要在 PostgreSQL 环境做集成验证。</p>
 */
final class FetchControlFakeInfrastructure {

    private FetchControlFakeInfrastructure() {
    }

    /** 事务级咨询锁的本地模拟：用公平 ReentrantLock 互斥，事务完成（提交或回滚）自动释放。 */
    static final class FakeAdvisoryLockDao implements FetchAdvisoryLockDao {
        private final ConcurrentHashMap<Long, ReentrantLock> locks = new ConcurrentHashMap<>();
        private final ConcurrentHashMap<String, List<Integer>> namespacesByThread = new ConcurrentHashMap<>();
        private final AtomicInteger acquireCount = new AtomicInteger();

        @Override
        public Integer acquireXactLock(int namespace, int key) {
            if (!TransactionSynchronizationManager.isSynchronizationActive()) {
                throw new IllegalStateException("FakeAdvisoryLockDao 必须在 Spring 事务同步激活时调用");
            }
            long lockId = (((long) namespace) << 32) | (key & 0xffffffffL);
            ReentrantLock lock = locks.computeIfAbsent(lockId, k -> new ReentrantLock(true));
            lock.lock();
            acquireCount.incrementAndGet();
            namespacesByThread.computeIfAbsent(Thread.currentThread().getName(), k -> new ArrayList<>()).add(namespace);
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCompletion(int status) {
                    lock.unlock();
                }
            });
            // 和真实 DAO 的 SQL 一样固定返回 1，表示锁已拿到
            return 1;
        }

        int acquireCount() {
            return acquireCount.get();
        }

        boolean isHeld(int namespace, int key) {
            long lockId = (((long) namespace) << 32) | (key & 0xffffffffL);
            ReentrantLock lock = locks.get(lockId);
            return lock != null && lock.isLocked();
        }

        boolean anyLockHeld() {
            for (ReentrantLock lock : locks.values()) {
                if (lock.isLocked()) {
                    return true;
                }
            }
            return false;
        }

        List<Integer> namespacesAcquiredByThread(String threadName) {
            List<Integer> list = namespacesByThread.get(threadName);
            return list == null ? List.of() : new ArrayList<>(list);
        }
    }

    /**
     * 内存版幂等记录表：支持并发读写；每次写操作登记一个「事务回滚时撤销」的回调，
     * 事务提交则保留改动（模拟数据库事务的提交/回滚效果）。
     */
    static final class FakeIdempotencyDao implements AdminIdempotencyDao {
        private final Map<Long, AdminIdempotency> rows = new LinkedHashMap<>();
        private final AtomicLong idSeq = new AtomicLong(1);

        @Override
        public synchronized int insertProcessing(String operatorId, String action, String targetId,
                                                 String idempotencyKey, String requestHash,
                                                 String status, String responseJson) {
            for (AdminIdempotency row : rows.values()) {
                if (row.getOperatorId().equals(operatorId) && row.getAction().equals(action)
                        && row.getTargetId().equals(targetId) && row.getIdempotencyKey().equals(idempotencyKey)) {
                    return 0;
                }
            }
            long id = idSeq.getAndIncrement();
            AdminIdempotency row = new AdminIdempotency();
            row.setId(id);
            row.setOperatorId(operatorId);
            row.setAction(action);
            row.setTargetId(targetId);
            row.setIdempotencyKey(idempotencyKey);
            row.setRequestHash(requestHash);
            row.setStatus(status);
            row.setResponseJson(responseJson);
            OffsetDateTime now = OffsetDateTime.now();
            row.setCreatedAt(now);
            row.setUpdatedAt(now);
            rows.put(id, row);
            undoOnRollback(() -> rows.remove(id));
            return 1;
        }

        @Override
        public synchronized AdminIdempotency find(String operatorId, String action, String targetId,
                                                  String idempotencyKey) {
            for (AdminIdempotency row : rows.values()) {
                if (row.getOperatorId().equals(operatorId) && row.getAction().equals(action)
                        && row.getTargetId().equals(targetId)
                        && row.getIdempotencyKey().equals(idempotencyKey)) {
                    return copy(row);
                }
            }
            return null;
        }

        @Override
        public synchronized int markCompleted(Long id, String status, String responseJson) {
            AdminIdempotency row = rows.get(id);
            if (row == null) {
                return 0;
            }
            AdminIdempotency before = copy(row);
            row.setStatus(status);
            row.setResponseJson(responseJson);
            row.setUpdatedAt(OffsetDateTime.now());
            undoOnRollback(() -> rows.put(id, before));
            return 1;
        }

        @Override
        public synchronized AdminIdempotency findByKey(String operatorId, String action, String idempotencyKey) {
            AdminIdempotency latest = null;
            for (AdminIdempotency row : rows.values()) {
                if (row.getOperatorId().equals(operatorId) && row.getAction().equals(action)
                        && row.getIdempotencyKey().equals(idempotencyKey)) {
                    if (latest == null || row.getId() > latest.getId()) {
                        latest = row;
                    }
                }
            }
            return latest == null ? null : copy(latest);
        }

        @Override
        public synchronized int completePlaceholder(Long id, String targetId, String status, String responseJson) {
            AdminIdempotency row = rows.get(id);
            if (row == null) {
                return 0;
            }
            AdminIdempotency before = copy(row);
            row.setTargetId(targetId);
            row.setStatus(status);
            row.setResponseJson(responseJson);
            row.setUpdatedAt(OffsetDateTime.now());
            undoOnRollback(() -> rows.put(id, before));
            return 1;
        }

        @Override
        public synchronized int deleteById(Long id) {
            AdminIdempotency removed = rows.remove(id);
            if (removed == null) {
                return 0;
            }
            undoOnRollback(() -> rows.put(id, removed));
            return 1;
        }

        @Override
        public synchronized AdminIdempotency findById(Long id) {
            AdminIdempotency row = rows.get(id);
            return row == null ? null : copy(row);
        }

        @Override
        public synchronized int deleteStaleProcessing(OffsetDateTime cutoff) {
            List<Long> toRemove = new ArrayList<>();
            for (AdminIdempotency row : rows.values()) {
                if ("PROCESSING".equalsIgnoreCase(row.getStatus()) && row.getUpdatedAt() != null
                        && row.getUpdatedAt().isBefore(cutoff)) {
                    toRemove.add(row.getId());
                }
            }
            for (Long id : toRemove) {
                AdminIdempotency removed = rows.remove(id);
                undoOnRollback(() -> rows.put(id, removed));
            }
            return toRemove.size();
        }

        synchronized void seed(AdminIdempotency row) {
            if (row.getId() == null) {
                row.setId(idSeq.getAndIncrement());
            } else {
                idSeq.updateAndGet(current -> Math.max(current, row.getId() + 1));
            }
            rows.put(row.getId(), row);
        }

        synchronized int rowCount() {
            return rows.size();
        }

        private final ThreadLocal<List<Runnable>> transactionUndoLog = new ThreadLocal<>();

        private static AdminIdempotency copy(AdminIdempotency source) {
            AdminIdempotency copy = new AdminIdempotency();
            copy.setId(source.getId());
            copy.setOperatorId(source.getOperatorId());
            copy.setAction(source.getAction());
            copy.setTargetId(source.getTargetId());
            copy.setIdempotencyKey(source.getIdempotencyKey());
            copy.setRequestHash(source.getRequestHash());
            copy.setStatus(source.getStatus());
            copy.setResponseJson(source.getResponseJson());
            copy.setCreatedAt(source.getCreatedAt());
            copy.setUpdatedAt(source.getUpdatedAt());
            return copy;
        }

        private void undoOnRollback(Runnable undo) {
            if (!TransactionSynchronizationManager.isSynchronizationActive()) {
                return;
            }
            List<Runnable> undoLog = transactionUndoLog.get();
            if (undoLog == null) {
                undoLog = new ArrayList<>();
                transactionUndoLog.set(undoLog);
                List<Runnable> captured = undoLog;
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void afterCompletion(int status) {
                        try {
                            if (status != TransactionSynchronization.STATUS_COMMITTED) {
                                synchronized (FakeIdempotencyDao.this) {
                                    for (int i = captured.size() - 1; i >= 0; i--) {
                                        captured.get(i).run();
                                    }
                                }
                            }
                        } finally {
                            transactionUndoLog.remove();
                        }
                    }
                });
            }
            undoLog.add(undo);
        }
    }

    /** 复制 {@link AdminFetchSettings#DEFAULT} 并只改失败阈值，方便测试阈值停止分支。 */
    static AdminFetchSettings settingsWithFailureThresholds(int consecutiveThreshold, int totalThreshold) {
        AdminFetchSettings d = AdminFetchSettings.DEFAULT;
        return new AdminFetchSettings(
                d.workerThreads(), d.taskIntervalMs(), d.maxLeafTasks(), d.maxRuntimeSeconds(),
                d.maxPages(), d.maxItems(), d.maxConcurrentRequests(), d.maxResponseBytes(),
                d.logMaxChars(), d.retryMaxAttempts(), d.retryInitialDelaySeconds(),
                consecutiveThreshold, totalThreshold, d.userRunningJobLimit(),
                d.debugRequestTtlHours(), d.debugRequestMaxEntries(), d.debugRequestMaxBytes(),
                d.previewLimit(), d.leaseTtlSeconds(), d.leaseRenewIntervalSeconds(),
                d.heartbeatWritebackIntervalSeconds(), d.leaseScanIntervalSeconds(),
                d.pendingScanIntervalSeconds(), d.retryScanIntervalSeconds(), d.requestTimeoutSeconds(),
                d.upstreamErrorMaxChars(), d.errorSummaryMaxChars(), d.requestParamsSummaryMaxChars());
    }

    /** 复制 {@link AdminFetchSettings#DEFAULT} 并只改按用户并发配额上限，方便测试配额边界。 */
    static AdminFetchSettings settingsWithUserQuota(int quotaLimit) {
        AdminFetchSettings d = AdminFetchSettings.DEFAULT;
        return new AdminFetchSettings(
                d.workerThreads(), d.taskIntervalMs(), d.maxLeafTasks(), d.maxRuntimeSeconds(),
                d.maxPages(), d.maxItems(), d.maxConcurrentRequests(), d.maxResponseBytes(),
                d.logMaxChars(), d.retryMaxAttempts(), d.retryInitialDelaySeconds(),
                d.consecutiveFailureThreshold(), d.totalFailureThreshold(), quotaLimit,
                d.debugRequestTtlHours(), d.debugRequestMaxEntries(), d.debugRequestMaxBytes(),
                d.previewLimit(), d.leaseTtlSeconds(), d.leaseRenewIntervalSeconds(),
                d.heartbeatWritebackIntervalSeconds(), d.leaseScanIntervalSeconds(),
                d.pendingScanIntervalSeconds(), d.retryScanIntervalSeconds(), d.requestTimeoutSeconds(),
                d.upstreamErrorMaxChars(), d.errorSummaryMaxChars(), d.requestParamsSummaryMaxChars());
    }
}
