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

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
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
        a.setCreatedAt(OffsetDateTime.now());
        a.setUpdatedAt(OffsetDateTime.now());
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
        return new FetchControlService(jobDao, taskDao, attemptDao, eventDao, eventRecorder, counterService,
                executionOptionsService, redis, config, rabbit, rabbitConfig, claimDao, statusService, audit,
                txManager, dispatchExecutor, coordinatorExecutor, scheduler);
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

        AdminFetchTaskDao taskDao() {
            AdminFetchTaskDao dao = mock(AdminFetchTaskDao.class);
            when(dao.listPendingByJobUuidAfterId(anyString(), anyLong(), anyInt())).thenAnswer(invocation -> {
                String jobUuid = invocation.getArgument(0);
                long afterId = invocation.getArgument(1);
                int limit = invocation.getArgument(2);
                keysetAfterIdCalls.add(afterId);
                List<AdminFetchTask> out = new ArrayList<>();
                List<Long> ids = new ArrayList<>(tasksById.keySet());
                Collections.sort(ids);
                for (Long id : ids) {
                    if (id <= afterId) {
                        continue;
                    }
                    AdminFetchTask t = tasksById.get(id);
                    if (jobUuid.equals(t.getJobUuid()) && "PENDING".equals(t.getStatus())) {
                        out.add(t);
                        if (out.size() >= limit) {
                            break;
                        }
                    }
                }
                return out;
            });
            when(dao.getByTaskUuid(anyString())).thenAnswer(inv -> tasksByUuid.get((String) inv.getArgument(0)));
            when(dao.getByTaskUuidForUpdate(anyString())).thenAnswer(inv -> tasksByUuid.get((String) inv.getArgument(0)));
            return dao;
        }

        AdminFetchAttemptDao attemptDao() {
            AdminFetchAttemptDao dao = mock(AdminFetchAttemptDao.class);
            when(dao.listActiveByTaskUuid(anyString())).thenReturn(List.of());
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
            when(dao.markRunningIfPending(anyString(), any())).thenAnswer(inv -> {
                if ("PENDING".equals(job.getStatus())) {
                    job.setStatus("RUNNING");
                    return 1;
                }
                return 0;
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
}
