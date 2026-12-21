package world.willfrog.alphafrogmicro.frontend.service;

import org.junit.jupiter.api.Test;
import world.willfrog.alphafrogmicro.common.dao.agent.AdminFetchAttemptDao;
import world.willfrog.alphafrogmicro.common.dao.agent.AdminFetchJobDao;
import world.willfrog.alphafrogmicro.common.dao.agent.AdminFetchTaskDao;
import world.willfrog.alphafrogmicro.common.fetchconfig.AdminFetchConfig;
import world.willfrog.alphafrogmicro.common.fetchconfig.AdminFetchSettings;
import world.willfrog.alphafrogmicro.common.pojo.agent.AdminFetchAttempt;
import world.willfrog.alphafrogmicro.common.pojo.agent.AdminFetchJob;
import world.willfrog.alphafrogmicro.common.pojo.agent.AdminFetchTask;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 第二轮独立复核问题 2：人工重试也必须检查按管理员并发配额（user_running_job_limit）。
 *
 * <p>负责人裁定：人工重试受按管理员并发配额约束，不允许靠反复人工重试绕过上限；配额按严格上限执行；
 * 占用口径与创建路径一致：批次下只要还有 PENDING / RUNNING / CANCELLING 任务，这个批次就算占用一个名额。</p>
 *
 * <p>验证点：</p>
 * <ul>
 *   <li>管理员活跃批次数已经达到上限时，对未占名额的终态批次人工重试抛
 *       {@link FetchApiException}（HTTP 429、错误码 QUOTA_EXCEEDED），任务保持原状态、不新增尝试；</li>
 *   <li>未达上限时人工重试成功；成功后该批次占住名额，再重试另一个终态批次就会达到上限并返回 429；</li>
 *   <li>批次已经占着名额（批次里还有别的 PENDING / RUNNING / CANCELLING 任务）时，
 *       即使管理员活跃批次数已经等于上限，同批次重试也正常成功，不重复占用、不再检查配额；</li>
 *   <li>并发场景：上限只够一个时，同一管理员两个未占名额的终态批次同时人工重试，只能成功一个，另一个 429；</li>
 *   <li>旧 v1 单任务（jobUuid 为空）不受管理员配额限制；</li>
 *   <li>{@code retryTasks} 跨批次传入多条任务时，可能第一条已成功提交、第二条才触发 429（保持逐条处理的明确行为）。</li>
 * </ul>
 *
 * <p><b>验证边界：</b>本地用 {@link FetchControlFakeInfrastructure.FakeAdvisoryLockDao} 模拟 PostgreSQL
 * 事务级咨询锁的互斥和事务结束释放语义，用内存批次/任务/尝试表模拟数据库事务内的读写。
 * 真实 PostgreSQL 上的 SQL 执行、锁等待以及跨进程锁互斥仍需在 PostgreSQL 集成环境验证。</p>
 */
class FetchManualRetryAdminQuotaTest {

    private static final Set<String> ACTIVE_TASK_STATUSES = Set.of("PENDING", "RUNNING", "CANCELLING");
    private static final Set<String> TERMINAL_JOB_STATUSES =
            Set.of("SUCCESS", "FAILURE", "PARTIAL_SUCCESS", "CANCELLED", "TIMEOUT");

    /**
     * 多批次内存状态：支持同一管理员名下多个批次，模拟 {@code countActiveByCreatedBy} 的
     * 「批次下只要有 PENDING/RUNNING/CANCELLING 任务就算占用一个名额」口径。
     */
    private static final class MultiJobHarness {
        final Object storeLock = new Object();
        final Map<String, AdminFetchJob> jobs = new LinkedHashMap<>();
        final Map<String, AdminFetchTask> tasksByUuid = new LinkedHashMap<>();
        final List<AdminFetchAttempt> attempts = new ArrayList<>();
        final Map<String, AdminFetchAttempt> latestAttemptByTask = new LinkedHashMap<>();

        final FetchControlFakeInfrastructure.FakeAdvisoryLockDao lockDao =
                new FetchControlFakeInfrastructure.FakeAdvisoryLockDao();
        final AdminFetchJobDao jobDao;
        final AdminFetchTaskDao taskDao;
        final AdminFetchAttemptDao attemptDao;
        final List<String> sent = Collections.synchronizedList(new ArrayList<>());
        final List<String> events = Collections.synchronizedList(new ArrayList<>());
        final FetchControlService service;

        final AtomicInteger countActiveCalls = new AtomicInteger();
        /** 并发用例：每个线程第一次调用 getByJobUuidForUpdate 时先在这里对齐，模拟两个请求同时到达配额检查前。 */
        volatile CyclicBarrier firstLockBarrier;
        final Set<Thread> barrierUsedThreads = ConcurrentHashMap.newKeySet();
        /** 模拟 countActiveByCreatedBy 查询耗时，放大没有配额锁时的竞态窗口。 */
        volatile long countActiveDelayMs = 0L;

        long nextTaskId = 1L;

        MultiJobHarness(int quotaLimit) {
            AdminFetchSettings settings = FetchControlFakeInfrastructure.settingsWithUserQuota(quotaLimit);
            AdminFetchConfig config = mock(AdminFetchConfig.class);
            when(config.current()).thenReturn(settings);
            this.jobDao = buildJobDao();
            this.taskDao = buildTaskDao();
            this.attemptDao = buildAttemptDao();
            FetchEventRecorder eventRecorder = FetchControlTestSupport.eventRecorderMock(events);
            FetchControlTestSupport.NoopTxManager txManager = new FetchControlTestSupport.NoopTxManager();
            AdminFetchJobCounterService counterService =
                    new AdminFetchJobCounterService(jobDao, taskDao, eventRecorder, txManager);
            this.service = FetchControlTestSupport.newService(
                    jobDao, taskDao, attemptDao, FetchControlTestSupport.eventDaoMock(), eventRecorder,
                    counterService, new FetchExecutionOptionsService(config),
                    FetchControlTestSupport.redisMock(), config,
                    FetchControlTestSupport.rabbitMock(sent), FetchControlTestSupport.rabbitConfig(),
                    mock(FetchTaskClaimDao.class), mock(FetchTaskStatusService.class),
                    FetchControlTestSupport.auditMock(), txManager,
                    Runnable::run, Runnable::run, FetchControlTestSupport.schedulerMock(), lockDao);
        }

        /** 新增一个终态（FAILURE）批次；taskStatuses 依次决定批次下每条任务的初始状态。 */
        AdminFetchJob addJob(String jobUuid, String createdBy, String... taskStatuses) {
            synchronized (storeLock) {
                OffsetDateTime past = OffsetDateTime.now().minusMinutes(5);
                AdminFetchJob job = FetchControlTestSupport.job(jobUuid, "FAILURE");
                job.setCreatedBy(createdBy);
                job.setFinishedAt(past);
                job.setExecutionOptions("{\"workerThreads\":4,\"taskIntervalMs\":0}");
                job.setExpandedTaskCount(taskStatuses.length);
                jobs.put(jobUuid, job);
                int failureCount = 0;
                for (int i = 0; i < taskStatuses.length; i++) {
                    String taskUuid = taskUuid(jobUuid, i + 1);
                    String status = taskStatuses[i];
                    AdminFetchTask task = FetchControlTestSupport.task(nextTaskId++, taskUuid, jobUuid, status);
                    task.setJobUuid(jobUuid);
                    if (FetchStatuses.isTerminalTaskStatus(status)) {
                        task.setFinishedAt(past);
                    }
                    tasksByUuid.put(taskUuid, task);
                    if (FetchStatuses.FAILURE.equals(status)) {
                        failureCount++;
                        addAttemptLocked(oldFailureAttempt(taskUuid, jobUuid, past));
                    }
                }
                job.setFailureCount(failureCount);
                return job;
            }
        }

        /** 新增一条旧 v1 单任务（不归属任何批次）。 */
        AdminFetchTask addLegacyTask(String taskUuid, String status) {
            synchronized (storeLock) {
                OffsetDateTime past = OffsetDateTime.now().minusMinutes(5);
                AdminFetchTask task = FetchControlTestSupport.task(nextTaskId++, taskUuid, null, status);
                task.setJobUuid(null);
                if (FetchStatuses.isTerminalTaskStatus(status)) {
                    task.setFinishedAt(past);
                }
                tasksByUuid.put(taskUuid, task);
                if (FetchStatuses.FAILURE.equals(status)) {
                    addAttemptLocked(oldFailureAttempt(taskUuid, null, past));
                }
                return task;
            }
        }

        static String taskUuid(String jobUuid, int index) {
            return jobUuid + "-task-" + index;
        }

        AdminFetchTask task(String taskUuid) {
            synchronized (storeLock) {
                return tasksByUuid.get(taskUuid);
            }
        }

        List<AdminFetchAttempt> attemptsForTask(String taskUuid) {
            synchronized (storeLock) {
                List<AdminFetchAttempt> out = new ArrayList<>();
                for (AdminFetchAttempt a : attempts) {
                    if (taskUuid.equals(a.getTaskUuid())) {
                        out.add(a);
                    }
                }
                return out;
            }
        }

        private AdminFetchAttempt oldFailureAttempt(String taskUuid, String jobUuid, OffsetDateTime past) {
            AdminFetchAttempt old = FetchControlTestSupport.attempt("old-" + taskUuid, taskUuid, jobUuid, 1, "FAILURE");
            old.setCreatedAt(past);
            old.setDispatchedAt(past);
            old.setFinishedAt(past);
            return old;
        }

        private void addAttemptLocked(AdminFetchAttempt attempt) {
            attempts.add(attempt);
            latestAttemptByTask.put(attempt.getTaskUuid(), attempt);
        }

        private AdminFetchJob findJob(String jobUuid) {
            synchronized (storeLock) {
                return jobs.get(jobUuid);
            }
        }

        private int countActiveJobs(String createdBy) {
            synchronized (storeLock) {
                int active = 0;
                for (AdminFetchJob job : jobs.values()) {
                    if (createdBy == null || !createdBy.equals(job.getCreatedBy())) {
                        continue;
                    }
                    for (AdminFetchTask task : tasksByUuid.values()) {
                        if (job.getJobUuid().equals(task.getJobUuid())
                                && ACTIVE_TASK_STATUSES.contains(task.getStatus())) {
                            active++;
                            break;
                        }
                    }
                }
                return active;
            }
        }

        private AdminFetchJobDao buildJobDao() {
            AdminFetchJobDao dao = mock(AdminFetchJobDao.class);
            when(dao.getByJobUuid(anyString())).thenAnswer(inv -> findJob(inv.getArgument(0)));
            when(dao.getByJobUuidForUpdate(anyString())).thenAnswer(inv -> {
                String jobUuid = inv.getArgument(0);
                CyclicBarrier barrier = firstLockBarrier;
                if (barrier != null && barrierUsedThreads.add(Thread.currentThread())) {
                    // 每个线程只在第一次锁批次行时对齐，相当于两个并发重试请求同时开始抢批次行锁
                    barrier.await(5, TimeUnit.SECONDS);
                }
                return findJob(jobUuid);
            });
            when(dao.countActiveByCreatedBy(anyString())).thenAnswer(inv -> {
                String createdBy = inv.getArgument(0);
                countActiveCalls.incrementAndGet();
                long delay = countActiveDelayMs;
                if (delay > 0) {
                    // 故意不拿内存状态锁，让没有配额咨询锁时两个线程可以同时读到同一个旧值
                    Thread.sleep(delay);
                }
                return countActiveJobs(createdBy);
            });
            when(dao.markRunningIfPending(anyString(), any())).thenAnswer(inv -> {
                String jobUuid = inv.getArgument(0);
                synchronized (storeLock) {
                    AdminFetchJob job = jobs.get(jobUuid);
                    if (job != null && FetchStatuses.PENDING.equals(job.getStatus())) {
                        job.setStatus(FetchStatuses.RUNNING);
                        job.setUpdatedAt(inv.getArgument(1));
                        return 1;
                    }
                    return 0;
                }
            });
            when(dao.updateTerminalCounters(anyString(), anyInt(), anyInt(), anyInt(), anyInt(),
                    anyInt(), anyInt(), any())).thenAnswer(inv -> {
                String jobUuid = inv.getArgument(0);
                synchronized (storeLock) {
                    AdminFetchJob job = jobs.get(jobUuid);
                    if (job == null || !TERMINAL_JOB_STATUSES.contains(job.getStatus())) {
                        return 0;
                    }
                    job.setPendingCount(inv.getArgument(1));
                    job.setRunningCount(inv.getArgument(2));
                    job.setSuccessCount(inv.getArgument(3));
                    job.setFailureCount(inv.getArgument(4));
                    job.setCancelledCount(inv.getArgument(5));
                    job.setTimeoutCount(inv.getArgument(6));
                    job.setUpdatedAt(inv.getArgument(7));
                    return 1;
                }
            });
            when(dao.updateCounters(anyString(), anyInt(), anyInt(), anyInt(), anyInt(), anyInt(), anyInt(),
                    any(), any(), any())).thenAnswer(inv -> {
                String jobUuid = inv.getArgument(0);
                synchronized (storeLock) {
                    AdminFetchJob job = jobs.get(jobUuid);
                    if (job == null) {
                        return 0;
                    }
                    job.setPendingCount(inv.getArgument(1));
                    job.setRunningCount(inv.getArgument(2));
                    job.setSuccessCount(inv.getArgument(3));
                    job.setFailureCount(inv.getArgument(4));
                    job.setCancelledCount(inv.getArgument(5));
                    job.setTimeoutCount(inv.getArgument(6));
                    if (inv.getArgument(7) != null) {
                        job.setStatus(inv.getArgument(7));
                    }
                    job.setUpdatedAt(inv.getArgument(8));
                    if (inv.getArgument(9) != null) {
                        job.setFinishedAt(inv.getArgument(9));
                    }
                    return 1;
                }
            });
            return dao;
        }

        private AdminFetchTaskDao buildTaskDao() {
            AdminFetchTaskDao dao = mock(AdminFetchTaskDao.class);
            when(dao.getByTaskUuid(anyString())).thenAnswer(inv -> {
                synchronized (storeLock) {
                    return tasksByUuid.get(inv.getArgument(0));
                }
            });
            when(dao.getByTaskUuidForUpdate(anyString())).thenAnswer(inv -> {
                synchronized (storeLock) {
                    return tasksByUuid.get(inv.getArgument(0));
                }
            });
            when(dao.listFailureTaskUuidsByJobUuid(anyString())).thenAnswer(inv -> {
                String jobUuid = inv.getArgument(0);
                synchronized (storeLock) {
                    List<AdminFetchTask> matched = new ArrayList<>();
                    for (AdminFetchTask task : tasksByUuid.values()) {
                        if (jobUuid.equals(task.getJobUuid()) && FetchStatuses.FAILURE.equals(task.getStatus())) {
                            matched.add(task);
                        }
                    }
                    matched.sort(Comparator.comparing(AdminFetchTask::getId));
                    List<String> out = new ArrayList<>();
                    for (AdminFetchTask task : matched) {
                        out.add(task.getTaskUuid());
                    }
                    return out;
                }
            });
            when(dao.countByJobUuidAndStatuses(anyString(), anyList())).thenAnswer(inv -> {
                String jobUuid = inv.getArgument(0);
                List<String> statuses = inv.getArgument(1);
                Set<String> statusSet = Set.copyOf(statuses == null ? List.of() : statuses);
                synchronized (storeLock) {
                    int count = 0;
                    for (AdminFetchTask task : tasksByUuid.values()) {
                        if (jobUuid.equals(task.getJobUuid()) && statusSet.contains(task.getStatus())) {
                            count++;
                        }
                    }
                    return count;
                }
            });
            when(dao.updateStatusAndClearFinishedAt(anyString(), anyString(), any(), anyList())).thenAnswer(inv -> {
                String taskUuid = inv.getArgument(0);
                String newStatus = inv.getArgument(1);
                OffsetDateTime updatedAt = inv.getArgument(2);
                List<String> expected = inv.getArgument(3);
                synchronized (storeLock) {
                    AdminFetchTask task = tasksByUuid.get(taskUuid);
                    if (task == null || expected == null || !expected.contains(task.getStatus())) {
                        return 0;
                    }
                    task.setStatus(newStatus);
                    task.setFinishedAt(null);
                    task.setUpdatedAt(updatedAt);
                    return 1;
                }
            });
            when(dao.countStatusGroupByJobUuid(anyString())).thenAnswer(inv -> {
                String jobUuid = inv.getArgument(0);
                synchronized (storeLock) {
                    Map<String, Integer> counts = new LinkedHashMap<>();
                    for (AdminFetchTask task : tasksByUuid.values()) {
                        if (jobUuid.equals(task.getJobUuid())) {
                            counts.merge(task.getStatus(), 1, Integer::sum);
                        }
                    }
                    List<Map<String, Object>> rows = new ArrayList<>();
                    for (Map.Entry<String, Integer> e : counts.entrySet()) {
                        Map<String, Object> row = new LinkedHashMap<>();
                        row.put("status", e.getKey());
                        row.put("count", e.getValue());
                        rows.add(row);
                    }
                    return rows;
                }
            });
            return dao;
        }

        private AdminFetchAttemptDao buildAttemptDao() {
            AdminFetchAttemptDao dao = mock(AdminFetchAttemptDao.class);
            when(dao.maxAttemptNoByTaskUuid(anyString())).thenAnswer(inv -> {
                String taskUuid = inv.getArgument(0);
                synchronized (storeLock) {
                    int max = 0;
                    for (AdminFetchAttempt a : attempts) {
                        if (taskUuid.equals(a.getTaskUuid()) && a.getAttemptNo() != null) {
                            max = Math.max(max, a.getAttemptNo());
                        }
                    }
                    return max;
                }
            });
            when(dao.insert(any(AdminFetchAttempt.class))).thenAnswer(inv -> {
                AdminFetchAttempt a = inv.getArgument(0);
                synchronized (storeLock) {
                    for (AdminFetchAttempt existing : attempts) {
                        if (existing.getTaskUuid().equals(a.getTaskUuid())
                                && existing.getAttemptNo().equals(a.getAttemptNo())) {
                            return 0;
                        }
                    }
                    addAttemptLocked(a);
                    return 1;
                }
            });
            when(dao.getLatestByTaskUuid(anyString())).thenAnswer(inv -> {
                synchronized (storeLock) {
                    return latestAttemptByTask.get(inv.getArgument(0));
                }
            });
            when(dao.listActiveByTaskUuid(anyString())).thenAnswer(inv -> {
                String taskUuid = inv.getArgument(0);
                synchronized (storeLock) {
                    List<AdminFetchAttempt> out = new ArrayList<>();
                    for (AdminFetchAttempt a : attempts) {
                        if (taskUuid.equals(a.getTaskUuid()) && ACTIVE_TASK_STATUSES.contains(a.getStatus())) {
                            out.add(a);
                        }
                    }
                    return out;
                }
            });
            when(dao.getByAttemptUuid(anyString())).thenAnswer(inv -> {
                String attemptUuid = inv.getArgument(0);
                synchronized (storeLock) {
                    for (AdminFetchAttempt a : attempts) {
                        if (attemptUuid.equals(a.getAttemptUuid())) {
                            return a;
                        }
                    }
                    return null;
                }
            });
            when(dao.listPendingUndispatchedByJobUuid(anyString(), anyInt())).thenAnswer(inv -> {
                String jobUuid = inv.getArgument(0);
                int limit = inv.getArgument(1);
                synchronized (storeLock) {
                    List<AdminFetchAttempt> out = new ArrayList<>();
                    for (AdminFetchAttempt a : attempts) {
                        if (jobUuid.equals(a.getJobUuid()) && FetchStatuses.PENDING.equals(a.getStatus())
                                && a.getDispatchedAt() == null) {
                            out.add(a);
                        }
                    }
                    out.sort(Comparator.comparing(AdminFetchAttempt::getCreatedAt,
                            Comparator.nullsFirst(Comparator.naturalOrder())));
                    if (out.size() <= limit) {
                        return out;
                    }
                    return new ArrayList<>(out.subList(0, limit));
                }
            });
            when(dao.countActiveByJobUuid(anyString())).thenAnswer(inv -> {
                String jobUuid = inv.getArgument(0);
                synchronized (storeLock) {
                    int count = 0;
                    for (AdminFetchAttempt a : attempts) {
                        if (!jobUuid.equals(a.getJobUuid())) {
                            continue;
                        }
                        boolean active = FetchStatuses.RUNNING.equals(a.getStatus())
                                || FetchStatuses.CANCELLING.equals(a.getStatus())
                                || (FetchStatuses.PENDING.equals(a.getStatus()) && a.getDispatchedAt() != null);
                        if (active) {
                            count++;
                        }
                    }
                    return count;
                }
            });
            when(dao.findLatestDispatchAtByJobUuid(anyString())).thenAnswer(inv -> {
                String jobUuid = inv.getArgument(0);
                synchronized (storeLock) {
                    OffsetDateTime latest = null;
                    for (AdminFetchAttempt a : attempts) {
                        if (!jobUuid.equals(a.getJobUuid()) || a.getDispatchedAt() == null) {
                            continue;
                        }
                        if (latest == null || a.getDispatchedAt().isAfter(latest)) {
                            latest = a.getDispatchedAt();
                        }
                    }
                    return latest;
                }
            });
            when(dao.markDispatched(anyString(), any(), any())).thenAnswer(inv -> {
                String attemptUuid = inv.getArgument(0);
                synchronized (storeLock) {
                    for (AdminFetchAttempt a : attempts) {
                        if (attemptUuid.equals(a.getAttemptUuid()) && FetchStatuses.PENDING.equals(a.getStatus())
                                && a.getDispatchedAt() == null) {
                            a.setDispatchedAt(inv.getArgument(1));
                            a.setUpdatedAt(inv.getArgument(2));
                            return 1;
                        }
                    }
                    return 0;
                }
            });
            return dao;
        }
    }

    private static FetchApiException assertQuotaExceeded(Runnable action) {
        FetchApiException ex = assertThrows(FetchApiException.class, action::run);
        assertEquals(429, ex.getHttpStatus(), "配额超限必须返回 HTTP 429");
        assertEquals("QUOTA_EXCEEDED", ex.getErrorCode(), "配额超限错误码必须是 QUOTA_EXCEEDED");
        return ex;
    }

    @Test
    void retryOnTerminalJobIsRejectedWith429WhenAdminAlreadyAtQuotaLimit() {
        MultiJobHarness h = new MultiJobHarness(1);
        h.addJob("job-busy", "admin", "RUNNING");
        h.addJob("job-target", "admin", "FAILURE");
        AdminFetchTask target = h.task(MultiJobHarness.taskUuid("job-target", 1));
        OffsetDateTime originalFinishedAt = target.getFinishedAt();

        FetchApiException ex = assertQuotaExceeded(() -> h.service.retryJobFailures("job-target", "admin"));

        assertTrue(ex.getMessage().contains("当前活跃批次数 1 已达到用户上限 1"),
                "429 提示应包含当前活跃数和上限，实际：" + ex.getMessage());
        assertTrue(ex.getMessage().contains("请等待现有批次结束后再重试"),
                "429 提示应告诉用户稍后再试，实际：" + ex.getMessage());
        assertEquals("FAILURE", target.getStatus(), "配额不足时任务必须保持原状态");
        assertEquals(originalFinishedAt, target.getFinishedAt(), "任务结束时间不能被改动");
        assertEquals(1, h.attemptsForTask(MultiJobHarness.taskUuid("job-target", 1)).size(),
                "配额不足时不应新增尝试");
        assertEquals(1, h.lockDao.acquireCount(), "未占名额的终态批次重试应先拿一次管理员配额锁");
        assertFalse(h.lockDao.anyLockHeld(), "事务回滚后配额锁必须已经释放");
    }

    @Test
    void retrySucceedsBelowLimitThenCountsTowardQuotaSoSecondTerminalJobGets429() {
        MultiJobHarness h = new MultiJobHarness(1);
        h.addJob("job-a", "admin", "FAILURE");
        h.addJob("job-b", "admin", "FAILURE");

        Map<String, Object> result = h.service.retryJobFailures("job-a", "admin");

        assertEquals(1L, result.get("retriedCount"), "管理员未满时第一个终态批次的重试应成功");
        assertEquals("PENDING", h.task(MultiJobHarness.taskUuid("job-a", 1)).getStatus(),
                "成功后任务进入 PENDING，这个批次从此占用一个名额");
        assertEquals(1, h.lockDao.acquireCount(), "第一个批次未占名额，应检查一次管理员配额");
        assertFalse(h.lockDao.anyLockHeld(), "事务提交后配额锁必须已经释放");

        FetchApiException ex = assertQuotaExceeded(() -> h.service.retryJobFailures("job-b", "admin"));

        assertTrue(ex.getMessage().contains("当前活跃批次数 1 已达到用户上限 1"),
                "第二个批次应看到第一个批次已经占着名额，实际提示：" + ex.getMessage());
        assertEquals("FAILURE", h.task(MultiJobHarness.taskUuid("job-b", 1)).getStatus(),
                "被 429 拒绝的任务必须保持 FAILURE");
        assertEquals(1, h.attemptsForTask(MultiJobHarness.taskUuid("job-b", 1)).size(),
                "被 429 拒绝的批次不应新增尝试");
        assertEquals(2, h.lockDao.acquireCount(), "第二个批次也拿了同一把配额锁后才判定超限");
        assertFalse(h.lockDao.anyLockHeld(), "事务结束后不应残留配额锁");
    }

    @Test
    void retryJobFailuresWithMultipleFailedTasksUnderQuotaOneSucceedsForWholeBatch() {
        MultiJobHarness h = new MultiJobHarness(1);
        h.addJob("job-multi", "admin", "FAILURE", "FAILURE");

        Map<String, Object> result = h.service.retryJobFailures("job-multi", "admin");

        assertEquals(2L, result.get("retriedCount"),
                "同一批次的失败任务第一条占住名额后，后续任务不应再触发 429，整批重试都应成功");
        assertEquals("PENDING", h.task(MultiJobHarness.taskUuid("job-multi", 1)).getStatus());
        assertEquals("PENDING", h.task(MultiJobHarness.taskUuid("job-multi", 2)).getStatus());
        assertEquals(1, h.lockDao.acquireCount(), "只有第一条任务拿配额锁检查了一次");
        assertEquals(1, h.countActiveCalls.get(), "后续同批次任务不再重复统计管理员活跃批次数");
        assertEquals(2, h.sent.size(), "两条新人工重试尝试都应通过统一派发入口入队");
        assertFalse(h.lockDao.anyLockHeld());
    }

    @Test
    void retryInBatchThatAlreadyOccupiesQuotaSkipsQuotaCheckEvenWhenAdminAtLimit() {
        for (String activeStatus : List.of("PENDING", "RUNNING", "CANCELLING")) {
            MultiJobHarness h = new MultiJobHarness(1);
            h.addJob("job-occupied", "admin", "FAILURE", activeStatus);

            Map<String, Object> result = h.service.retryJobFailures("job-occupied", "admin");

            assertEquals(1L, result.get("retriedCount"),
                    "批次里已有 " + activeStatus + " 任务时，同批次重试应正常成功");
            assertEquals("PENDING", h.task(MultiJobHarness.taskUuid("job-occupied", 1)).getStatus());
            assertNotNull(h.attemptsForTask(MultiJobHarness.taskUuid("job-occupied", 1)).stream()
                    .filter(a -> a.getAttemptNo() == 2).findFirst().orElse(null),
                    "应创建新的 attempt_no=2 尝试");
            assertEquals(0, h.lockDao.acquireCount(),
                    "批次已经占着名额（存在 " + activeStatus + " 任务），不应再拿配额锁");
            assertEquals(0, h.countActiveCalls.get(),
                    "批次已经占着名额，不应再统计管理员活跃批次数，也不重复占用名额");
        }
    }

    @Test
    void concurrentRetriesOfTwoTerminalJobsUnderQuotaOneAllowExactlyOne() throws Exception {
        MultiJobHarness h = new MultiJobHarness(1);
        h.addJob("job-c1", "admin", "FAILURE");
        h.addJob("job-c2", "admin", "FAILURE");
        h.firstLockBarrier = new CyclicBarrier(2);
        h.countActiveDelayMs = 80L;
        CountDownLatch startGate = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2, r -> {
            Thread t = new Thread(r, "retry-admin-quota-test");
            t.setDaemon(true);
            return t;
        });
        try {
            Callable<Object> retryC1 = () -> {
                startGate.await(3, TimeUnit.SECONDS);
                try {
                    return h.service.retryJobFailures("job-c1", "admin");
                } catch (FetchApiException e) {
                    return e;
                }
            };
            Callable<Object> retryC2 = () -> {
                startGate.await(3, TimeUnit.SECONDS);
                try {
                    return h.service.retryJobFailures("job-c2", "admin");
                } catch (FetchApiException e) {
                    return e;
                }
            };
            Future<Object> f1 = pool.submit(retryC1);
            Future<Object> f2 = pool.submit(retryC2);
            startGate.countDown();
            Object r1 = f1.get(10, TimeUnit.SECONDS);
            Object r2 = f2.get(10, TimeUnit.SECONDS);

            int success = 0;
            int quotaExceeded = 0;
            for (Object r : List.of(r1, r2)) {
                if (r instanceof FetchApiException e) {
                    assertEquals(429, e.getHttpStatus());
                    assertEquals("QUOTA_EXCEEDED", e.getErrorCode());
                    quotaExceeded++;
                } else {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> result = (Map<String, Object>) r;
                    assertEquals(1L, result.get("retriedCount"));
                    success++;
                }
            }
            assertEquals(1, success, "配额上限 1 时两个并发人工重试只能有一个成功");
            assertEquals(1, quotaExceeded, "另一个并发重试应收到 QUOTA_EXCEEDED（429）");
            int pendingTasks = 0;
            int newAttempts = 0;
            for (String jobUuid : List.of("job-c1", "job-c2")) {
                String taskUuid = MultiJobHarness.taskUuid(jobUuid, 1);
                if ("PENDING".equals(h.task(taskUuid).getStatus())) {
                    pendingTasks++;
                }
                for (AdminFetchAttempt a : h.attemptsForTask(taskUuid)) {
                    if (a.getAttemptNo() != null && a.getAttemptNo() == 2) {
                        newAttempts++;
                    }
                }
            }
            assertEquals(1, pendingTasks, "只能有一个批次里任务变成 PENDING 并占用名额");
            assertEquals(1, newAttempts, "只能新增一条人工重试尝试");
            assertEquals(2, h.lockDao.acquireCount(), "两个线程都拿了同一把管理员配额锁，被互斥串行执行");
            assertFalse(h.lockDao.anyLockHeld(), "两个事务结束后配额锁必须都已释放");
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void legacyV1SingleTaskRetryIsNotLimitedByAdminQuota() {
        MultiJobHarness h = new MultiJobHarness(1);
        // 管理员配额已经用满（有一个活跃批次）
        h.addJob("job-busy", "admin", "PENDING");
        AdminFetchTask legacy = h.addLegacyTask("legacy-task-1", "FAILURE");

        List<Map<String, Object>> results = h.service.retryTasks(List.of("legacy-task-1"), "admin");

        assertEquals(1, results.size());
        assertEquals(Boolean.TRUE, results.get(0).get("success"), "旧 v1 单任务不受管理员配额限制");
        assertEquals("PENDING", legacy.getStatus());
        AdminFetchAttempt newAttempt = h.attemptsForTask("legacy-task-1").stream()
                .filter(a -> a.getAttemptNo() != null && a.getAttemptNo() == 2).findFirst().orElse(null);
        assertNotNull(newAttempt);
        assertNotNull(newAttempt.getDispatchedAt(), "旧 v1 单任务保持原来的直接派发行为");
        assertEquals(1, h.sent.size());
        assertEquals(0, h.lockDao.acquireCount(), "旧 v1 单任务不应获取管理员配额锁");
        assertEquals(0, h.countActiveCalls.get(), "旧 v1 单任务不应统计管理员活跃批次数");
    }

    @Test
    void retryTasksPropagatesQuotaExceededInsteadOfPerTaskErrorResult() {
        MultiJobHarness h = new MultiJobHarness(1);
        h.addJob("job-busy", "admin", "RUNNING");
        h.addJob("job-target", "admin", "FAILURE");

        FetchApiException ex = assertQuotaExceeded(
                () -> h.service.retryTasks(List.of(MultiJobHarness.taskUuid("job-target", 1)), "admin"));

        assertTrue(ex.getMessage().contains("当前活跃批次数 1 已达到用户上限 1"),
                "实际提示：" + ex.getMessage());
        assertEquals("FAILURE", h.task(MultiJobHarness.taskUuid("job-target", 1)).getStatus());
        assertEquals(1, h.attemptsForTask(MultiJobHarness.taskUuid("job-target", 1)).size());
    }

    @Test
    void retryTasksAcrossBatchesMaySucceedFirstThenThrowQuotaExceededForSecond() {
        MultiJobHarness h = new MultiJobHarness(1);
        h.addJob("job-a", "admin", "FAILURE");
        h.addJob("job-b", "admin", "FAILURE");

        FetchApiException ex = assertQuotaExceeded(() -> h.service.retryTasks(
                List.of(MultiJobHarness.taskUuid("job-a", 1), MultiJobHarness.taskUuid("job-b", 1)), "admin"));

        assertTrue(ex.getMessage().contains("当前活跃批次数 1 已达到用户上限 1"),
                "实际提示：" + ex.getMessage());
        // 旧 retryTasks 是逐条独立事务：第一条已成功提交（保持 PENDING），后面的任务才 429。
        // 这是有意保留的现状行为，调用方看到 429 时需要知道前面可能已经部分成功。
        assertEquals("PENDING", h.task(MultiJobHarness.taskUuid("job-a", 1)).getStatus());
        assertEquals("FAILURE", h.task(MultiJobHarness.taskUuid("job-b", 1)).getStatus());
        assertEquals(2, h.attemptsForTask(MultiJobHarness.taskUuid("job-a", 1)).size(),
                "第一条任务已有旧尝试 + 新人工重试尝试");
        assertEquals(1, h.attemptsForTask(MultiJobHarness.taskUuid("job-b", 1)).size(),
                "第二条任务被 429 拒绝，没有新增尝试");
    }
}
