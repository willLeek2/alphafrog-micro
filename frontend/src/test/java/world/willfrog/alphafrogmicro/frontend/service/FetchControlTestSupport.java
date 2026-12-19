package world.willfrog.alphafrogmicro.frontend.service;

import org.mockito.stubbing.Answer;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import world.willfrog.alphafrogmicro.common.dao.agent.AdminFetchAttemptDao;
import world.willfrog.alphafrogmicro.common.dao.agent.AdminFetchJobDao;
import world.willfrog.alphafrogmicro.common.dao.agent.AdminFetchTaskDao;
import world.willfrog.alphafrogmicro.common.dao.agent.AdminFetchTaskEventDao;
import world.willfrog.alphafrogmicro.common.dao.agent.FetchAdvisoryLockDao;
import world.willfrog.alphafrogmicro.common.fetchconfig.AdminFetchConfig;
import world.willfrog.alphafrogmicro.common.fetchconfig.AdminFetchSettings;
import world.willfrog.alphafrogmicro.common.fetchcontrol.FetchTaskEventType;
import world.willfrog.alphafrogmicro.common.pojo.agent.AdminFetchAttempt;
import world.willfrog.alphafrogmicro.common.pojo.agent.AdminFetchJob;
import world.willfrog.alphafrogmicro.common.pojo.agent.AdminFetchTask;
import world.willfrog.alphafrogmicro.frontend.config.TaskProducerRabbitConfig;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;

import java.util.Comparator;
import java.util.LinkedHashSet;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 控制面单元测试公共夹具：假事务管理器、内存任务/尝试状态、常用 mock 构造。
 */
final class FetchControlTestSupport {

    private FetchControlTestSupport() {
    }

    /** 不做任何实际事务提交/回滚的 PlatformTransactionManager，让 TransactionTemplate 可运行。 */
    static final class NoopTxManager extends AbstractPlatformTransactionManager {
        @Override
        protected Object doGetTransaction() {
            return new Object();
        }

        @Override
        protected void doBegin(Object transaction, TransactionDefinition definition) {
        }

        @Override
        protected void doCommit(DefaultTransactionStatus status) {
        }

        @Override
        protected void doRollback(DefaultTransactionStatus status) {
        }
    }

    static AdminFetchJob job(String jobUuid, String status) {
        AdminFetchJob job = new AdminFetchJob();
        job.setJobUuid(jobUuid);
        job.setStatus(status);
        job.setExpandedTaskCount(0);
        job.setPendingCount(0);
        job.setRunningCount(0);
        job.setSuccessCount(0);
        job.setFailureCount(0);
        job.setCancelledCount(0);
        job.setTimeoutCount(0);
        job.setConsecutiveFailures(0);
        job.setTotalFailures(0);
        job.setCreatedBy("admin");
        job.setCreatedAt(OffsetDateTime.now());
        job.setUpdatedAt(OffsetDateTime.now());
        return job;
    }

    static AdminFetchTask task(long id, String taskUuid, String jobUuid, String status) {
        AdminFetchTask task = new AdminFetchTask();
        task.setId(id);
        task.setTaskUuid(taskUuid);
        task.setJobUuid(jobUuid);
        task.setTemplateKey("stock_daily");
        task.setTaskName("stock_daily");
        task.setTaskSubType(1);
        task.setStatus(status);
        task.setFetchedItemsCount(0);
        task.setCreatedBy("admin");
        task.setCreatedAt(OffsetDateTime.now());
        task.setUpdatedAt(OffsetDateTime.now());
        task.setDispatchPayload("{\"task_type\":\"fetch\",\"task_name\":\"stock_daily\",\"task_sub_type\":1," +
                "\"task_uuid\":\"" + taskUuid + "\",\"task_params\":{\"trade_date\":\"20261219\"}," +
                "\"resolved_params\":{\"trade_date\":\"20261219\"}}");
        return task;
    }

    static AdminFetchAttempt attempt(String attemptUuid, String taskUuid, String jobUuid, int attemptNo, String status) {
        AdminFetchAttempt a = new AdminFetchAttempt();
        a.setAttemptUuid(attemptUuid);
        a.setTaskUuid(taskUuid);
        a.setJobUuid(jobUuid);
        a.setAttemptNo(attemptNo);
        a.setStatus(status);
        a.setFetchedItemsCount(0);
        OffsetDateTime now = OffsetDateTime.now();
        a.setCreatedAt(now);
        // 测试夹具里直接构造的尝试默认视为已经派发过（dispatched_at 与 created_at 相同）；
        // 人工重试新创建的未派发尝试由代码显式把 dispatched_at 置空。
        a.setDispatchedAt(now);
        a.setUpdatedAt(now);
        return a;
    }

    static AdminFetchConfig configMock() {
        AdminFetchConfig config = mock(AdminFetchConfig.class);
        when(config.current()).thenReturn(AdminFetchSettings.DEFAULT);
        return config;
    }

    static FetchRedisStateService redisMock() {
        FetchRedisStateService redis = mock(FetchRedisStateService.class);
        when(redis.getInstanceId()).thenReturn("test-instance#deadbeef");
        when(redis.getCancelFlag(anyString())).thenReturn(null);
        when(redis.setCancelFlag(anyString(), anyString())).thenReturn(true);
        when(redis.deleteCancelFlag(anyString())).thenReturn(true);
        when(redis.readLease(anyString())).thenReturn(FetchRedisStateService.LeaseReadResult.unavailable());
        return redis;
    }

    static RabbitTemplate rabbitMock(List<String> sentMessages) {
        RabbitTemplate rabbit = mock(RabbitTemplate.class);
        doAnswer(invocation -> {
            Object msg = invocation.getArgument(2);
            if (msg != null && sentMessages != null) {
                synchronized (sentMessages) {
                    sentMessages.add(String.valueOf(msg));
                }
            }
            return null;
        }).when(rabbit).convertAndSend(anyString(), anyString(), any(Object.class));
        return rabbit;
    }

    static FetchEventRecorder eventRecorderMock(List<String> recordedTypes) {
        FetchEventRecorder recorder = mock(FetchEventRecorder.class);
        doAnswer(invocation -> {
            Object type = invocation.getArgument(3);
            if (recordedTypes != null) {
                synchronized (recordedTypes) {
                    recordedTypes.add(type == null ? null : String.valueOf(type));
                }
            }
            return null;
        }).when(recorder).record(any(), any(), any(), any(String.class), any(), any());
        doAnswer(invocation -> {
            Object type = invocation.getArgument(3);
            if (recordedTypes != null) {
                synchronized (recordedTypes) {
                    recordedTypes.add(type == null ? null : String.valueOf(type));
                }
            }
            return null;
        }).when(recorder).record(any(), any(), any(), any(FetchTaskEventType.class), any(), any());
        return recorder;
    }

    static FetchControlService newService(AdminFetchJobDao jobDao, AdminFetchTaskDao taskDao,
                                          AdminFetchAttemptDao attemptDao, AdminFetchTaskEventDao eventDao,
                                          FetchEventRecorder eventRecorder, AdminFetchJobCounterService counterService,
                                          FetchExecutionOptionsService executionOptionsService,
                                          FetchRedisStateService redis, AdminFetchConfig config,
                                          RabbitTemplate rabbit, TaskProducerRabbitConfig rabbitConfig,
                                          FetchTaskClaimDao claimDao, FetchTaskStatusService statusService,
                                          FetchAuditRecorder audit, PlatformTransactionManager txManager,
                                          Executor dispatchExecutor, Executor coordinatorExecutor,
                                          ThreadPoolTaskScheduler scheduler) {
        // 默认给一个什么都不做的咨询锁 DAO，保持只关心其它逻辑的老用例不用改动；
        // 需要验证配额锁互斥/加锁次数的测试请用带 FetchAdvisoryLockDao 参数的重载传入 FakeAdvisoryLockDao。
        return newService(jobDao, taskDao, attemptDao, eventDao, eventRecorder, counterService,
                executionOptionsService, redis, config, rabbit, rabbitConfig, claimDao, statusService, audit,
                txManager, dispatchExecutor, coordinatorExecutor, scheduler, mock(FetchAdvisoryLockDao.class));
    }

    static FetchControlService newService(AdminFetchJobDao jobDao, AdminFetchTaskDao taskDao,
                                          AdminFetchAttemptDao attemptDao, AdminFetchTaskEventDao eventDao,
                                          FetchEventRecorder eventRecorder, AdminFetchJobCounterService counterService,
                                          FetchExecutionOptionsService executionOptionsService,
                                          FetchRedisStateService redis, AdminFetchConfig config,
                                          RabbitTemplate rabbit, TaskProducerRabbitConfig rabbitConfig,
                                          FetchTaskClaimDao claimDao, FetchTaskStatusService statusService,
                                          FetchAuditRecorder audit, PlatformTransactionManager txManager,
                                          Executor dispatchExecutor, Executor coordinatorExecutor,
                                          ThreadPoolTaskScheduler scheduler, FetchAdvisoryLockDao fetchAdvisoryLockDao) {
        return new FetchControlService(jobDao, taskDao, attemptDao, eventDao, fetchAdvisoryLockDao,
                eventRecorder, counterService, executionOptionsService, redis, config, rabbit, rabbitConfig,
                claimDao, statusService, audit, txManager, dispatchExecutor, coordinatorExecutor, scheduler);
    }

    /**
     * 批次派发测试用的内存状态：任务表按 id 排序、尝试表按唯一 (task_uuid, attempt_no) 记录、
     * 认领锁用集合模拟 SKIP LOCKED（每个任务只允许被认领一次）。
     */
    static final class InMemoryDispatchState {
        final AdminFetchJob job;
        final Map<Long, AdminFetchTask> tasksById = new ConcurrentHashMap<>();
        final Map<String, AdminFetchTask> tasksByUuid = new ConcurrentHashMap<>();
        final List<AdminFetchAttempt> attempts = Collections.synchronizedList(new ArrayList<>());
        final Map<String, AdminFetchAttempt> latestAttemptByTask = new ConcurrentHashMap<>();
        final Set<String> claimedTaskUuids = ConcurrentHashMap.newKeySet();
        final List<Long> keysetAfterIdCalls = Collections.synchronizedList(new ArrayList<>());
        /** 每次键集分页查询发生时，该批次实时处于 PENDING 的任务总数（用来验证翻页期间列表变短）。 */
        final List<Integer> keysetPendingCounts = Collections.synchronizedList(new ArrayList<>());
        final Map<String, Integer> maxAttemptNo = new ConcurrentHashMap<>();

        InMemoryDispatchState(String jobUuid, int taskCount) {
            this.job = job(jobUuid, "RUNNING");
            this.job.setExpandedTaskCount(taskCount);
            this.job.setPendingCount(taskCount);
            for (int i = 1; i <= taskCount; i++) {
                long id = i;
                String taskUuid = "task-" + i;
                AdminFetchTask t = task(id, taskUuid, jobUuid, "PENDING");
                tasksById.put(id, t);
                tasksByUuid.put(taskUuid, t);
            }
        }

        static final Set<String> ACTIVE_ATTEMPT_STATUSES = Set.of("PENDING", "RUNNING", "CANCELLING");

        void addExistingAttempt(AdminFetchAttempt attempt) {
            synchronized (this) {
                attempts.add(attempt);
                latestAttemptByTask.put(attempt.getTaskUuid(), attempt);
                maxAttemptNo.merge(attempt.getTaskUuid(), attempt.getAttemptNo(), Math::max);
            }
        }

        AdminFetchTask taskByUuid(String taskUuid) {
            return tasksByUuid.get(taskUuid);
        }

        AdminFetchTaskDao taskDao() {
            AdminFetchTaskDao dao = mock(AdminFetchTaskDao.class);
            when(dao.listByJobUuidAndStatuses(anyString(), anyList())).thenAnswer(invocation -> {
                String jobUuid = invocation.getArgument(0);
                List<String> statuses = invocation.getArgument(1);
                Set<String> statusSet = new LinkedHashSet<>(statuses == null ? List.of() : statuses);
                List<AdminFetchTask> out = new ArrayList<>();
                List<Long> ids = new ArrayList<>(tasksById.keySet());
                Collections.sort(ids);
                for (Long id : ids) {
                    AdminFetchTask t = tasksById.get(id);
                    if (jobUuid.equals(t.getJobUuid()) && statusSet.contains(t.getStatus())) {
                        out.add(t);
                    }
                }
                return out;
            });
            when(dao.listFailureTaskUuidsByJobUuid(anyString())).thenAnswer(invocation -> {
                String jobUuid = invocation.getArgument(0);
                List<String> out = new ArrayList<>();
                List<Long> ids = new ArrayList<>(tasksById.keySet());
                Collections.sort(ids);
                for (Long id : ids) {
                    AdminFetchTask t = tasksById.get(id);
                    if (jobUuid.equals(t.getJobUuid()) && "FAILURE".equals(t.getStatus())) {
                        out.add(t.getTaskUuid());
                    }
                }
                return out;
            });
            when(dao.markRunningIfPending(anyString(), any())).thenAnswer(invocation -> {
                AdminFetchTask t = tasksByUuid.get((String) invocation.getArgument(0));
                if (t != null && "PENDING".equals(t.getStatus())) {
                    t.setStatus("RUNNING");
                    t.setUpdatedAt(invocation.getArgument(1));
                    return 1;
                }
                return 0;
            });
            when(dao.updateStatusConditional(anyString(), anyString(), any(), anyList())).thenAnswer(invocation -> {
                AdminFetchTask t = tasksByUuid.get((String) invocation.getArgument(0));
                String newStatus = invocation.getArgument(1);
                List<String> expected = invocation.getArgument(3);
                if (t == null || expected == null || !expected.contains(t.getStatus())) {
                    return 0;
                }
                t.setStatus(newStatus);
                t.setUpdatedAt(invocation.getArgument(2));
                return 1;
            });
            when(dao.updateTerminalStatus(anyString(), anyString(), anyInt(), any(), any(), any(), anyList()))
                    .thenAnswer(invocation -> {
                        AdminFetchTask t = tasksByUuid.get((String) invocation.getArgument(0));
                        String newStatus = invocation.getArgument(1);
                        List<String> expected = invocation.getArgument(6);
                        if (t == null || expected == null || !expected.contains(t.getStatus())) {
                            return 0;
                        }
                        t.setStatus(newStatus);
                        t.setFetchedItemsCount(invocation.getArgument(2));
                        t.setMessage(invocation.getArgument(3));
                        t.setUpdatedAt(invocation.getArgument(4));
                        t.setFinishedAt(invocation.getArgument(5));
                        return 1;
                    });
            when(dao.updateStatusAndClearFinishedAt(anyString(), anyString(), any(), anyList())).thenAnswer(invocation -> {
                AdminFetchTask t = tasksByUuid.get((String) invocation.getArgument(0));
                String newStatus = invocation.getArgument(1);
                List<String> expected = invocation.getArgument(3);
                if (t == null || expected == null || !expected.contains(t.getStatus())) {
                    return 0;
                }
                t.setStatus(newStatus);
                t.setFinishedAt(null);
                t.setUpdatedAt(invocation.getArgument(2));
                return 1;
            });
            when(dao.resetToPending(anyString(), any())).thenAnswer(invocation -> {
                AdminFetchTask t = tasksByUuid.get((String) invocation.getArgument(0));
                if (t != null && ("RUNNING".equals(t.getStatus()) || "CANCELLING".equals(t.getStatus()))) {
                    t.setStatus("PENDING");
                    t.setUpdatedAt(invocation.getArgument(1));
                    return 1;
                }
                return 0;
            });
            when(dao.countStatusGroupByJobUuid(anyString())).thenAnswer(invocation -> {
                String jobUuid = invocation.getArgument(0);
                Map<String, Integer> counts = new LinkedHashMap<>();
                for (AdminFetchTask t : tasksByUuid.values()) {
                    if (jobUuid.equals(t.getJobUuid())) {
                        counts.merge(t.getStatus(), 1, Integer::sum);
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
            });
            when(dao.listPendingByJobUuidAfterId(anyString(), anyLong(), anyInt())).thenAnswer(invocation -> {
                String jobUuid = invocation.getArgument(0);
                long afterId = invocation.getArgument(1);
                int limit = invocation.getArgument(2);
                keysetAfterIdCalls.add(afterId);
                List<AdminFetchTask> out = new ArrayList<>();
                int pendingTotal = 0;
                List<Long> ids = new ArrayList<>(tasksById.keySet());
                Collections.sort(ids);
                for (Long id : ids) {
                    AdminFetchTask t = tasksById.get(id);
                    if (!jobUuid.equals(t.getJobUuid()) || !"PENDING".equals(t.getStatus())) {
                        continue;
                    }
                    pendingTotal++;
                    if (id <= afterId || out.size() >= limit) {
                        continue;
                    }
                    out.add(t);
                }
                keysetPendingCounts.add(pendingTotal);
                return out;
            });
            when(dao.getByTaskUuid(anyString())).thenAnswer(inv -> tasksByUuid.get((String) inv.getArgument(0)));
            when(dao.getByTaskUuidForUpdate(anyString())).thenAnswer(inv -> tasksByUuid.get((String) inv.getArgument(0)));
            when(dao.countByJobUuidAndStatuses(anyString(), anyList())).thenAnswer(invocation -> {
                String jobUuid = invocation.getArgument(0);
                List<String> statuses = invocation.getArgument(1);
                Set<String> statusSet = new LinkedHashSet<>(statuses == null ? List.of() : statuses);
                int count = 0;
                for (AdminFetchTask t : tasksByUuid.values()) {
                    if (jobUuid.equals(t.getJobUuid()) && statusSet.contains(t.getStatus())) {
                        count++;
                    }
                }
                return count;
            });
            return dao;
        }

        private String jobUuidOf(AdminFetchAttempt attempt) {
            if (attempt.getJobUuid() != null) {
                return attempt.getJobUuid();
            }
            AdminFetchTask t = tasksByUuid.get(attempt.getTaskUuid());
            return t != null ? t.getJobUuid() : null;
        }

        AdminFetchAttemptDao attemptDao() {
            AdminFetchAttemptDao dao = mock(AdminFetchAttemptDao.class);
            when(dao.listActiveByTaskUuid(anyString())).thenAnswer(inv -> {
                String taskUuid = inv.getArgument(0);
                List<AdminFetchAttempt> out = new ArrayList<>();
                synchronized (this) {
                    for (AdminFetchAttempt a : attempts) {
                        if (taskUuid.equals(a.getTaskUuid()) && ACTIVE_ATTEMPT_STATUSES.contains(a.getStatus())) {
                            out.add(a);
                        }
                    }
                }
                return out;
            });
            when(dao.countActiveByJobUuid(anyString())).thenAnswer(inv -> {
                String jobUuid = inv.getArgument(0);
                int count = 0;
                synchronized (this) {
                    for (AdminFetchAttempt a : attempts) {
                        if (!jobUuid.equals(jobUuidOf(a))) {
                            continue;
                        }
                        boolean activeDispatched = "RUNNING".equals(a.getStatus())
                                || "CANCELLING".equals(a.getStatus())
                                || ("PENDING".equals(a.getStatus()) && a.getDispatchedAt() != null);
                        if (activeDispatched) {
                            count++;
                        }
                    }
                }
                return count;
            });
            when(dao.findLatestDispatchAtByJobUuid(anyString())).thenAnswer(inv -> {
                String jobUuid = inv.getArgument(0);
                OffsetDateTime latest = null;
                synchronized (this) {
                    for (AdminFetchAttempt a : attempts) {
                        if (!jobUuid.equals(jobUuidOf(a)) || a.getDispatchedAt() == null) {
                            continue;
                        }
                        if (latest == null || a.getDispatchedAt().isAfter(latest)) {
                            latest = a.getDispatchedAt();
                        }
                    }
                }
                return latest;
            });
            when(dao.markDispatched(anyString(), any(), any())).thenAnswer(inv -> {
                String attemptUuid = inv.getArgument(0);
                synchronized (this) {
                    for (AdminFetchAttempt a : attempts) {
                        if (attemptUuid.equals(a.getAttemptUuid()) && "PENDING".equals(a.getStatus())
                                && a.getDispatchedAt() == null) {
                            a.setDispatchedAt(inv.getArgument(1));
                            a.setUpdatedAt(inv.getArgument(2));
                            return 1;
                        }
                    }
                }
                return 0;
            });
            when(dao.listPendingUndispatchedByJobUuid(anyString(), anyInt())).thenAnswer(inv -> {
                String jobUuid = inv.getArgument(0);
                int limit = inv.getArgument(1);
                List<AdminFetchAttempt> out = new ArrayList<>();
                synchronized (this) {
                    for (AdminFetchAttempt a : attempts) {
                        if (jobUuid.equals(jobUuidOf(a)) && "PENDING".equals(a.getStatus())
                                && a.getDispatchedAt() == null) {
                            out.add(a);
                        }
                    }
                }
                out.sort(Comparator.comparing(AdminFetchAttempt::getCreatedAt,
                        Comparator.nullsFirst(Comparator.naturalOrder())));
                return out.size() > limit ? new ArrayList<>(out.subList(0, limit)) : out;
            });
            when(dao.listPendingUndispatchedJobUuids(anyInt())).thenAnswer(inv -> {
                int limit = inv.getArgument(0);
                Set<String> jobUuids = new LinkedHashSet<>();
                synchronized (this) {
                    for (AdminFetchAttempt a : attempts) {
                        if ("PENDING".equals(a.getStatus()) && a.getDispatchedAt() == null) {
                            String jobUuid = jobUuidOf(a);
                            if (jobUuid != null) {
                                jobUuids.add(jobUuid);
                            }
                        }
                    }
                }
                List<String> out = new ArrayList<>(jobUuids);
                return out.size() > limit ? new ArrayList<>(out.subList(0, limit)) : out;
            });
            when(dao.listDueRetriesByJobUuid(anyString(), any(), anyInt())).thenAnswer(inv -> {
                String jobUuid = inv.getArgument(0);
                OffsetDateTime now = inv.getArgument(1);
                int limit = inv.getArgument(2);
                List<AdminFetchAttempt> out = new ArrayList<>();
                synchronized (this) {
                    for (AdminFetchAttempt a : attempts) {
                        if (jobUuid.equals(jobUuidOf(a)) && "FAILURE".equals(a.getStatus())
                                && a.getNextRetryAt() != null && !a.getNextRetryAt().isAfter(now)) {
                            out.add(a);
                        }
                    }
                }
                out.sort(Comparator.comparing(AdminFetchAttempt::getNextRetryAt));
                return out.size() > limit ? new ArrayList<>(out.subList(0, limit)) : out;
            });
            when(dao.getByAttemptUuid(anyString())).thenAnswer(inv -> {
                String attemptUuid = inv.getArgument(0);
                synchronized (this) {
                    for (AdminFetchAttempt a : attempts) {
                        if (attemptUuid.equals(a.getAttemptUuid())) {
                            return a;
                        }
                    }
                }
                return null;
            });
            when(dao.markStarted(anyString(), any(), any())).thenAnswer(inv -> {
                String attemptUuid = inv.getArgument(0);
                synchronized (this) {
                    for (AdminFetchAttempt a : attempts) {
                        if (attemptUuid.equals(a.getAttemptUuid()) && "PENDING".equals(a.getStatus())) {
                            a.setStatus("RUNNING");
                            a.setStartedAt(inv.getArgument(1));
                            a.setUpdatedAt(inv.getArgument(2));
                            return 1;
                        }
                    }
                }
                return 0;
            });
            when(dao.updateHeartbeatIfRunning(anyString(), any(), any())).thenAnswer(inv -> {
                String attemptUuid = inv.getArgument(0);
                synchronized (this) {
                    for (AdminFetchAttempt a : attempts) {
                        if (attemptUuid.equals(a.getAttemptUuid())
                                && ("RUNNING".equals(a.getStatus()) || "CANCELLING".equals(a.getStatus()))) {
                            a.setHeartbeatAt(inv.getArgument(1));
                            a.setUpdatedAt(inv.getArgument(2));
                            return 1;
                        }
                    }
                }
                return 0;
            });
            when(dao.updateStatusConditional(anyString(), anyString(), any(), anyList())).thenAnswer(inv -> {
                String attemptUuid = inv.getArgument(0);
                String newStatus = inv.getArgument(1);
                List<String> expected = inv.getArgument(3);
                synchronized (this) {
                    for (AdminFetchAttempt a : attempts) {
                        if (attemptUuid.equals(a.getAttemptUuid()) && expected != null && expected.contains(a.getStatus())) {
                            a.setStatus(newStatus);
                            a.setUpdatedAt(inv.getArgument(2));
                            return 1;
                        }
                    }
                }
                return 0;
            });
            when(dao.markTerminal(anyString(), anyString(), any(), any(), any(), any(), any(), any(),
                    any(), any(), any(), any(), any(), any(), any(), any(), anyList())).thenAnswer(inv -> {
                String attemptUuid = inv.getArgument(0);
                String newStatus = inv.getArgument(1);
                List<String> expected = inv.getArgument(16);
                synchronized (this) {
                    for (AdminFetchAttempt a : attempts) {
                        if (!attemptUuid.equals(a.getAttemptUuid()) || expected == null
                                || !expected.contains(a.getStatus())) {
                            continue;
                        }
                        a.setStatus(newStatus);
                        a.setFetchedItemsCount(inv.getArgument(2));
                        a.setMessage(inv.getArgument(3));
                        a.setCompletionStatus(inv.getArgument(4));
                        a.setErrorCategory(inv.getArgument(5));
                        a.setErrorSummary(inv.getArgument(6));
                        a.setFinishedAt(inv.getArgument(14));
                        a.setUpdatedAt(inv.getArgument(15));
                        return 1;
                    }
                }
                return 0;
            });
            when(dao.setNextRetryAt(anyString(), any(), any())).thenAnswer(inv -> {
                String attemptUuid = inv.getArgument(0);
                synchronized (this) {
                    for (AdminFetchAttempt a : attempts) {
                        if (attemptUuid.equals(a.getAttemptUuid()) && "FAILURE".equals(a.getStatus())) {
                            a.setNextRetryAt(inv.getArgument(1));
                            a.setUpdatedAt(inv.getArgument(2));
                            return 1;
                        }
                    }
                }
                return 0;
            });
            when(dao.clearNextRetryAtIfSet(anyString(), any())).thenAnswer(inv -> {
                String attemptUuid = inv.getArgument(0);
                synchronized (this) {
                    for (AdminFetchAttempt a : attempts) {
                        if (attemptUuid.equals(a.getAttemptUuid()) && a.getNextRetryAt() != null) {
                            a.setNextRetryAt(null);
                            a.setUpdatedAt(inv.getArgument(1));
                            return 1;
                        }
                    }
                }
                return 0;
            });
            when(dao.listStalePending(any(), anyInt())).thenAnswer(inv -> {
                OffsetDateTime cutoff = inv.getArgument(0);
                int limit = inv.getArgument(1);
                List<AdminFetchAttempt> out = new ArrayList<>();
                synchronized (this) {
                    for (AdminFetchAttempt a : attempts) {
                        if ("PENDING".equals(a.getStatus()) && a.getDispatchedAt() != null
                                && a.getDispatchedAt().isBefore(cutoff)) {
                            out.add(a);
                        }
                    }
                }
                return out.size() > limit ? new ArrayList<>(out.subList(0, limit)) : out;
            });
            when(dao.listStaleRunning(any(), anyInt())).thenAnswer(inv -> {
                OffsetDateTime cutoff = inv.getArgument(0);
                int limit = inv.getArgument(1);
                List<AdminFetchAttempt> out = new ArrayList<>();
                synchronized (this) {
                    for (AdminFetchAttempt a : attempts) {
                        if (("RUNNING".equals(a.getStatus()) || "CANCELLING".equals(a.getStatus()))
                                && a.getUpdatedAt() != null && a.getUpdatedAt().isBefore(cutoff)) {
                            out.add(a);
                        }
                    }
                }
                return out.size() > limit ? new ArrayList<>(out.subList(0, limit)) : out;
            });
            when(dao.listByJobUuidAndStatuses(anyString(), anyList())).thenAnswer(inv -> {
                String jobUuid = inv.getArgument(0);
                List<String> statuses = inv.getArgument(1);
                Set<String> statusSet = new LinkedHashSet<>(statuses == null ? List.of() : statuses);
                List<AdminFetchAttempt> out = new ArrayList<>();
                synchronized (this) {
                    for (AdminFetchAttempt a : attempts) {
                        if (jobUuid.equals(jobUuidOf(a)) && statusSet.contains(a.getStatus())) {
                            out.add(a);
                        }
                    }
                }
                return out;
            });
            when(dao.listDueRetries(any(), anyInt())).thenAnswer(inv -> {
                OffsetDateTime now = inv.getArgument(0);
                int limit = inv.getArgument(1);
                List<AdminFetchAttempt> out = new ArrayList<>();
                synchronized (this) {
                    for (AdminFetchAttempt a : attempts) {
                        if ("FAILURE".equals(a.getStatus()) && a.getNextRetryAt() != null
                                && !a.getNextRetryAt().isAfter(now)) {
                            out.add(a);
                        }
                    }
                }
                out.sort(Comparator.comparing(AdminFetchAttempt::getNextRetryAt));
                return out.size() > limit ? new ArrayList<>(out.subList(0, limit)) : out;
            });
            when(dao.listByTaskUuid(anyString())).thenAnswer(inv -> {
                String taskUuid = inv.getArgument(0);
                List<AdminFetchAttempt> out = new ArrayList<>();
                synchronized (this) {
                    for (AdminFetchAttempt a : attempts) {
                        if (taskUuid.equals(a.getTaskUuid())) {
                            out.add(a);
                        }
                    }
                }
                return out;
            });
            when(dao.getLatestByTaskUuid(anyString())).thenAnswer(inv -> latestAttemptByTask.get(inv.getArgument(0)));
            when(dao.maxAttemptNoByTaskUuid(anyString())).thenAnswer(inv -> {
                Integer n = maxAttemptNo.get(inv.getArgument(0));
                return n == null ? 0 : n;
            });
            when(dao.insert(any(AdminFetchAttempt.class))).thenAnswer(inv -> {
                AdminFetchAttempt a = inv.getArgument(0);
                synchronized (this) {
                    for (AdminFetchAttempt existing : attempts) {
                        if (existing.getTaskUuid().equals(a.getTaskUuid())
                                && existing.getAttemptNo().equals(a.getAttemptNo())) {
                            throw new org.springframework.dao.DuplicateKeyException("duplicate attempt_no");
                        }
                    }
                    attempts.add(a);
                    latestAttemptByTask.put(a.getTaskUuid(), a);
                    maxAttemptNo.put(a.getTaskUuid(), a.getAttemptNo());
                }
                return 1;
            });
            return dao;
        }

        AdminFetchJobDao jobDao() {
            AdminFetchJobDao dao = mock(AdminFetchJobDao.class);
            when(dao.getByJobUuid(job.getJobUuid())).thenAnswer(inv -> job);
            when(dao.getByJobUuidForUpdate(job.getJobUuid())).thenAnswer(inv -> job);
            when(dao.listByStatuses(anyList(), anyInt())).thenAnswer(inv -> {
                List<String> statuses = inv.getArgument(0);
                if (statuses != null && statuses.contains(job.getStatus())) {
                    return List.of(job);
                }
                return List.of();
            });
            when(dao.countActiveByCreatedBy(anyString())).thenAnswer(inv -> {
                String createdBy = inv.getArgument(0);
                if (createdBy == null || !createdBy.equals(job.getCreatedBy())) {
                    return 0;
                }
                for (AdminFetchTask t : tasksByUuid.values()) {
                    if (ACTIVE_ATTEMPT_STATUSES.contains(t.getStatus())) {
                        return 1;
                    }
                }
                return 0;
            });
            when(dao.markRunningIfPending(anyString(), any())).thenAnswer(inv -> {
                if ("PENDING".equals(job.getStatus())) {
                    job.setStatus("RUNNING");
                    return 1;
                }
                return 0;
            });
            when(dao.incrementFailureCounters(anyString(), any())).thenAnswer(inv -> {
                // 模拟 DAO SQL 的 status IN ('PENDING','RUNNING','CANCELLING') 保护：终态批次不更新失败计数
                if (!"PENDING".equals(job.getStatus()) && !"RUNNING".equals(job.getStatus())
                        && !"CANCELLING".equals(job.getStatus())) {
                    return 0;
                }
                if (job.getConsecutiveFailures() == null) {
                    job.setConsecutiveFailures(0);
                }
                if (job.getTotalFailures() == null) {
                    job.setTotalFailures(0);
                }
                job.setConsecutiveFailures(job.getConsecutiveFailures() + 1);
                job.setTotalFailures(job.getTotalFailures() + 1);
                job.setUpdatedAt(inv.getArgument(1));
                return 1;
            });
            when(dao.resetConsecutiveFailures(anyString(), any())).thenAnswer(inv -> {
                job.setConsecutiveFailures(0);
                job.setUpdatedAt(inv.getArgument(1));
                return 1;
            });
            when(dao.updateTerminalCounters(anyString(), anyInt(), anyInt(), anyInt(), anyInt(),
                    anyInt(), anyInt(), any())).thenAnswer(inv -> {
                if (!"SUCCESS".equals(job.getStatus()) && !"FAILURE".equals(job.getStatus())
                        && !"PARTIAL_SUCCESS".equals(job.getStatus()) && !"CANCELLED".equals(job.getStatus())
                        && !"TIMEOUT".equals(job.getStatus())) {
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
            });
            when(dao.updateCounters(anyString(), anyInt(), anyInt(), anyInt(), anyInt(), anyInt(), anyInt(),
                    any(), any(), any())).thenAnswer(inv -> {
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
            });
            return dao;
        }

        FetchTaskClaimDao claimDao() {
            FetchTaskClaimDao dao = mock(FetchTaskClaimDao.class);
            Answer<Boolean> answer = inv -> {
                String taskUuid = inv.getArgument(0);
                AdminFetchTask t = tasksByUuid.get(taskUuid);
                if (t == null || !"PENDING".equals(t.getStatus())) {
                    return false;
                }
                return claimedTaskUuids.add(taskUuid);
            };
            when(dao.lockPendingTaskRowSkipLocked(anyString())).thenAnswer(answer);
            return dao;
        }
    }

    static TaskProducerRabbitConfig rabbitConfig() {
        TaskProducerRabbitConfig cfg = mock(TaskProducerRabbitConfig.class);
        when(cfg.fetchTaskRoutingKey()).thenReturn("fetch.task");
        return cfg;
    }

    static AdminFetchTaskEventDao eventDaoMock() {
        return mock(AdminFetchTaskEventDao.class);
    }

    static FetchAuditRecorder auditMock() {
        return mock(FetchAuditRecorder.class);
    }

    static ThreadPoolTaskScheduler schedulerMock() {
        return mock(ThreadPoolTaskScheduler.class);
    }

    /** 真实线程池调度器（测试用），调用方负责 shutdown。 */
    static ThreadPoolTaskScheduler realScheduler(int poolSize) {
        ThreadPoolTaskScheduler scheduler = new ThreadPoolTaskScheduler();
        scheduler.setPoolSize(poolSize);
        scheduler.setThreadNamePrefix("fetch-control-test-scheduler-");
        scheduler.setRemoveOnCancelPolicy(true);
        scheduler.initialize();
        return scheduler;
    }
}
