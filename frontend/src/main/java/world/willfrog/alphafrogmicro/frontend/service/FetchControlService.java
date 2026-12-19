package world.willfrog.alphafrogmicro.frontend.service;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import lombok.extern.slf4j.Slf4j;
import org.apache.dubbo.config.annotation.DubboReference;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import world.willfrog.alphafrogmicro.common.dao.agent.AdminFetchAttemptDao;
import world.willfrog.alphafrogmicro.common.dao.agent.AdminFetchJobDao;
import world.willfrog.alphafrogmicro.common.dao.agent.AdminFetchTaskDao;
import world.willfrog.alphafrogmicro.common.dao.agent.AdminFetchTaskEventDao;
import world.willfrog.alphafrogmicro.common.fetchconfig.AdminFetchConfig;
import world.willfrog.alphafrogmicro.common.fetchconfig.AdminFetchSettings;
import world.willfrog.alphafrogmicro.common.fetchcontrol.FetchErrorCategory;
import world.willfrog.alphafrogmicro.common.fetchcontrol.FetchTaskEventType;
import world.willfrog.alphafrogmicro.common.pojo.agent.AdminFetchAttempt;
import world.willfrog.alphafrogmicro.common.pojo.agent.AdminFetchJob;
import world.willfrog.alphafrogmicro.common.pojo.agent.AdminFetchTask;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticTradeCalendarFetchByDateRangeRequest;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticTradeCalendarFetchService;
import world.willfrog.alphafrogmicro.frontend.config.TaskProducerRabbitConfig;

import java.time.Instant;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.Semaphore;

/**
 * 管理员抓取任务控制面的核心编排服务：派发、尝试/事件状态流转、自动重试、失败阈值停止、
 * 两步取消、人工重试、删除级联、租约/PENDING 恢复扫描。
 *
 * <p><b>锁顺序约定（避免死锁）：</b>所有需要同时锁多张表的事务都按
 * 「批次行（job，SELECT ... FOR UPDATE）→ 任务行（task）→ 尝试行（attempt，条件更新）」的顺序加锁。
 * 任务派发的认领在事务内先按锁顺序锁批次，再用 PostgreSQL
 * {@code SELECT id FROM alphafrog_admin_fetch_task WHERE task_uuid=? AND status='PENDING' FOR UPDATE SKIP LOCKED}
 * 锁住任务行（{@link FetchTaskClaimDao}），确认没有活跃尝试后插入 PENDING 尝试并提交事务，
 * 提交后才入队消息（{@code (task_uuid, attempt_no)} 唯一索引继续兜底防重）。</p>
 *
 * <p><b>事件写入规则（负责人 2026-12-19 硬要求）：</b>事件和带原状态条件的更新放在同一事务里；
 * 只有条件更新影响行数等于 1 才写事件；影响 0 行（迟到/重复结果）只记日志，不写事件表、不改任务与计数。</p>
 *
 * <p><b>限速（负责人 2026-12-19 裁定）：</b>本版新管理员批次派发不使用旧的 rateLimitingService 令牌桶；
 * 改用批次自己的 worker_threads（并发容量，信号量）和 task_interval_ms（提交间隔）控制，
 * 完成一轮后由后台 PENDING 补偿扫描继续处理剩余 PENDING 任务，不写失败、不计失败数。</p>
 */
@Service
@Slf4j
public class FetchControlService {

    public static final String IDEM_ACTION_FETCH_JOB_CREATE = "FETCH_JOB_CREATE";
    public static final String STOP_REASON_FAILURE_THRESHOLD = "FAILURE_THRESHOLD";
    public static final String STOP_TRIGGER_CONSECUTIVE = "CONSECUTIVE";
    public static final String STOP_TRIGGER_TOTAL = "TOTAL";

    private static final int DISPATCH_BATCH_SIZE = 200;
    private static final int RETRY_SCAN_LIMIT = 200;
    private static final int RECOVERY_SCAN_LIMIT = 200;
    private static final int RECOVERY_JOB_SCAN_LIMIT = 50;
    private static final ZoneId ZONE_SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final int DEFAULT_TRADE_CALENDAR_LIMIT = 5000;

    private final AdminFetchJobDao jobDao;
    private final AdminFetchTaskDao taskDao;
    private final AdminFetchAttemptDao attemptDao;
    private final AdminFetchTaskEventDao eventDao;
    private final FetchEventRecorder eventRecorder;
    private final AdminFetchJobCounterService counterService;
    private final FetchExecutionOptionsService executionOptionsService;
    private final FetchRedisStateService redisStateService;
    private final AdminFetchConfig adminFetchConfig;
    private final RabbitTemplate rabbitTemplate;
    private final TaskProducerRabbitConfig rabbitConfig;
    private final FetchTaskClaimDao taskClaimDao;
    private final FetchTaskStatusService fetchTaskStatusService;
    private final FetchAuditRecorder auditRecorder;
    private final PlatformTransactionManager transactionManager;
    private final TransactionTemplate txTemplate;
    private final Executor fetchJobDispatchExecutor;
    private final Executor fetchControlCoordinatorExecutor;
    private final ThreadPoolTaskScheduler fetchControlTaskScheduler;

    @DubboReference
    private DomesticTradeCalendarFetchService domesticTradeCalendarFetchService;

    @org.springframework.beans.factory.annotation.Autowired
    public FetchControlService(
            AdminFetchJobDao jobDao,
            AdminFetchTaskDao taskDao,
            AdminFetchAttemptDao attemptDao,
            AdminFetchTaskEventDao eventDao,
            FetchEventRecorder eventRecorder,
            AdminFetchJobCounterService counterService,
            FetchExecutionOptionsService executionOptionsService,
            FetchRedisStateService redisStateService,
            AdminFetchConfig adminFetchConfig,
            RabbitTemplate rabbitTemplate,
            TaskProducerRabbitConfig rabbitConfig,
            FetchTaskClaimDao taskClaimDao,
            FetchTaskStatusService fetchTaskStatusService,
            FetchAuditRecorder auditRecorder,
            PlatformTransactionManager transactionManager,
            @Qualifier("fetchJobDispatchExecutor") Executor fetchJobDispatchExecutor,
            @Qualifier("fetchControlCoordinatorExecutor") Executor fetchControlCoordinatorExecutor,
            @Qualifier("fetchControlTaskScheduler") ThreadPoolTaskScheduler fetchControlTaskScheduler) {
        this.jobDao = jobDao;
        this.taskDao = taskDao;
        this.attemptDao = attemptDao;
        this.eventDao = eventDao;
        this.eventRecorder = eventRecorder;
        this.counterService = counterService;
        this.executionOptionsService = executionOptionsService;
        this.redisStateService = redisStateService;
        this.adminFetchConfig = adminFetchConfig;
        this.rabbitTemplate = rabbitTemplate;
        this.rabbitConfig = rabbitConfig;
        this.taskClaimDao = taskClaimDao;
        this.fetchTaskStatusService = fetchTaskStatusService;
        this.auditRecorder = auditRecorder;
        this.transactionManager = transactionManager;
        this.txTemplate = new TransactionTemplate(transactionManager);
        this.fetchJobDispatchExecutor = fetchJobDispatchExecutor;
        this.fetchControlCoordinatorExecutor = fetchControlCoordinatorExecutor;
        this.fetchControlTaskScheduler = fetchControlTaskScheduler;
    }

    // ==================== 内部数据载体 ====================

    /** 原子认领成功后待执行的尝试：尝试行已提交，任务与批次是认领事务里的快照。 */
    public record ClaimedAttempt(AdminFetchAttempt attempt, AdminFetchTask task, AdminFetchJob job) {
    }

    /** 人工重试单条任务的结果。 */
    public record RetryOutcome(Map<String, Object> result, boolean created, String attemptUuid, String jobUuid) {
    }

    private static class SkipDispatchException extends RuntimeException {
        SkipDispatchException(String message) {
            super(message);
        }
    }

    // ==================== 批次派发 ====================

    /**
     * 异步启动一个批次的派发：把协调循环提交到独立的协调线程池（fetchControlCoordinatorExecutor），
     * 协调循环再把每个任务的「认领 + 入队」提交到 fetchJobDispatchExecutor。
     * 两个线程池分开，彻底避免旧实现在同一个线程池里等待自己提交的任务而卡死。
     */
    public void dispatchJobAsync(String jobUuid, int workerThreads, int taskIntervalMs) {
        fetchControlCoordinatorExecutor.execute(() -> {
            try {
                dispatchJob(jobUuid, workerThreads, taskIntervalMs);
            } catch (Exception e) {
                log.error("批次派发协调循环异常 jobUuid={}", jobUuid, e);
            }
        });
    }

    /**
     * 批次派发协调循环（键集分页 id > afterId + 并发容量信号量 + 任务间隔）。
     *
     * @param jobUuid        批次标识
     * @param workerThreads  并发容量（>=1，来自批次 execution_options 快照）
     * @param taskIntervalMs 两次提交之间的间隔毫秒（>=0）
     */
    public void dispatchJob(String jobUuid, int workerThreads, int taskIntervalMs) {
        AdminFetchJob initialJob = jobDao.getByJobUuid(jobUuid);
        if (initialJob == null) {
            return;
        }
        if (!FetchStatuses.isActiveJobStatus(initialJob.getStatus())) {
            log.info("批次状态不是 PENDING/RUNNING，跳过派发 jobUuid={} status={}", jobUuid, initialJob.getStatus());
            return;
        }
        int concurrency = Math.max(1, workerThreads);
        int intervalMs = Math.max(0, taskIntervalMs);
        Semaphore semaphore = new Semaphore(concurrency);
        long afterId = 0;

        while (true) {
            List<AdminFetchTask> pendingTasks = taskDao.listPendingByJobUuidAfterId(jobUuid, afterId, DISPATCH_BATCH_SIZE);
            if (pendingTasks == null || pendingTasks.isEmpty()) {
                break;
            }
            List<CompletableFuture<Void>> roundFutures = new ArrayList<>();
            for (AdminFetchTask candidate : pendingTasks) {
                if (candidate.getId() != null) {
                    afterId = Math.max(afterId, candidate.getId());
                }
                AdminFetchJob freshJob = jobDao.getByJobUuid(jobUuid);
                if (freshJob == null || !FetchStatuses.isActiveJobStatus(freshJob.getStatus())) {
                    log.info("批次在派发过程中进入非活跃状态，结束本轮派发 jobUuid={} status={}",
                            jobUuid, freshJob == null ? "DELETED" : freshJob.getStatus());
                    joinQuietly(roundFutures);
                    return;
                }
                // 取消标志预检查：已写取消标志的任务不再为它创建新尝试（保持状态，由取消流程/扫描收尾）
                if (redisStateService.getCancelFlag(candidate.getTaskUuid()) != null) {
                    continue;
                }
                try {
                    semaphore.acquire();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    log.info("批次派发被中断 jobUuid={}", jobUuid);
                    joinQuietly(roundFutures);
                    return;
                }
                if (intervalMs > 0) {
                    try {
                        Thread.sleep(intervalMs);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        semaphore.release();
                        joinQuietly(roundFutures);
                        return;
                    }
                }
                final String taskUuid = candidate.getTaskUuid();
                CompletableFuture<Void> future = CompletableFuture.runAsync(() -> {
                    try {
                        dispatchCandidateTask(jobUuid, taskUuid, "initial");
                    } catch (Exception e) {
                        log.error("派发任务失败 taskUuid={} jobUuid={}", taskUuid, jobUuid, e);
                    } finally {
                        semaphore.release();
                    }
                }, fetchJobDispatchExecutor);
                roundFutures.add(future);
            }
            joinQuietly(roundFutures);
        }
    }

    private void joinQuietly(List<CompletableFuture<Void>> futures) {
        if (futures == null || futures.isEmpty()) {
            return;
        }
        try {
            CompletableFuture.allOf(futures.toArray(new CompletableFuture[0])).join();
        } catch (Exception e) {
            log.warn("等待本轮派发任务完成时出现异常（后台任务自身已捕获异常）", e);
        }
    }

    /**
     * 单任务认领 + 入队入口：在事务里用 SKIP LOCKED 锁住任务行，确认没有活跃尝试后插入 PENDING 尝试，
     * 提交事务后再入队消息（或走 trade_calendar Dubbo 路径）。
     *
     * @return 认领并已提交的尝试；未认领（任务已变化/被锁/等待重试）返回 null
     */
    public ClaimedAttempt claimAndDispatchCandidate(String jobUuid, String taskUuid, String trigger) {
        return dispatchCandidateTask(jobUuid, taskUuid, trigger);
    }

    /**
     * 事务内认领一条任务并创建 PENDING 尝试；提交后执行入队。
     */
    private ClaimedAttempt dispatchCandidateTask(String jobUuid, String taskUuid, String trigger) {
        if (taskUuid == null || taskUuid.isBlank()) {
            return null;
        }
        if (redisStateService.getCancelFlag(taskUuid) != null) {
            return null;
        }
        ClaimedAttempt claimed;
        try {
            claimed = txTemplate.execute(status -> {
                OffsetDateTime now = OffsetDateTime.now();
                AdminFetchJob job = null;
                if (jobUuid != null) {
                    job = jobDao.getByJobUuidForUpdate(jobUuid);
                    if (job == null || !FetchStatuses.isActiveJobStatus(job.getStatus())) {
                        return null;
                    }
                }
                // 原子认领：SELECT ... FOR UPDATE SKIP LOCKED 锁住 PENDING 任务行（已被别的派发事务锁住则跳过）
                if (!taskClaimDao.lockPendingTaskRowSkipLocked(taskUuid)) {
                    return null;
                }
                AdminFetchTask task = taskDao.getByTaskUuid(taskUuid);
                if (task == null || !FetchStatuses.PENDING.equals(task.getStatus())) {
                    return null;
                }
                List<AdminFetchAttempt> activeAttempts = attemptDao.listActiveByTaskUuid(taskUuid);
                if (activeAttempts != null && !activeAttempts.isEmpty()) {
                    // 已经有活跃尝试（并发派发/人工重试/补偿扫描），不重复创建
                    return null;
                }
                AdminFetchAttempt latest = attemptDao.getLatestByTaskUuid(taskUuid);
                if (latest != null && FetchStatuses.FAILURE.equals(latest.getStatus()) && latest.getNextRetryAt() != null) {
                    // 正在等待自动重试或已到期等待 RetryJob 处理，避免抢跑
                    return null;
                }
                Integer maxNo = attemptDao.maxAttemptNoByTaskUuid(taskUuid);
                int nextNo = (maxNo == null ? 0 : maxNo) + 1;
                AdminFetchAttempt attempt = new AdminFetchAttempt();
                attempt.setAttemptUuid(UUID.randomUUID().toString());
                attempt.setTaskUuid(taskUuid);
                attempt.setJobUuid(jobUuid != null ? jobUuid : task.getJobUuid());
                attempt.setAttemptNo(nextNo);
                attempt.setStatus(FetchStatuses.PENDING);
                attempt.setSuspectDefinition(false);
                attempt.setCreatedAt(now);
                attempt.setUpdatedAt(now);
                attemptDao.insert(attempt);

                if (job != null && FetchStatuses.PENDING.equals(job.getStatus())) {
                    int row = jobDao.markRunningIfPending(job.getJobUuid(), now);
                    if (row == 1) {
                        Map<String, Object> payload = new LinkedHashMap<>();
                        payload.put("from", FetchStatuses.PENDING);
                        payload.put("to", FetchStatuses.RUNNING);
                        payload.put("reason", "dispatch");
                        eventRecorder.record(job.getJobUuid(), null, null, FetchTaskEventType.STATUS_CHANGED, payload, null);
                        job.setStatus(FetchStatuses.RUNNING);
                    }
                }
                return new ClaimedAttempt(attempt, task, job);
            });
        } catch (org.springframework.dao.DuplicateKeyException dup) {
            // 唯一索引 (task_uuid, attempt_no) 兜底：另一个派发已为同号尝试认领成功
            log.info("创建尝试时命中唯一索引，跳过本次派发 taskUuid={}", taskUuid);
            return null;
        }
        if (claimed == null) {
            return null;
        }
        executeClaimedAttempt(claimed, trigger);
        return claimed;
    }

    /**
     * 对已创建的尝试执行真正的派发（RabbitMQ 入队或 trade_calendar Dubbo 调用）。
     * 单任务、单尝试只走这一个入口。
     */
    private void executeClaimedAttempt(ClaimedAttempt claimed, String trigger) {
        try {
            if ("trade_calendar".equals(claimed.task().getTaskName())) {
                dispatchTradeCalendarAttempt(claimed, trigger);
            } else {
                dispatchRabbitAttempt(claimed, trigger);
            }
        } catch (Exception e) {
            log.error("执行尝试派发异常 attemptUuid={} taskUuid={}",
                    claimed.attempt().getAttemptUuid(), claimed.task().getTaskUuid(), e);
            handleDispatchFailure(claimed, e, trigger);
        }
    }

    // ==================== RabbitMQ 派发 ====================

    private void dispatchRabbitAttempt(ClaimedAttempt claimed, String trigger) {
        AdminFetchAttempt attempt = claimed.attempt();
        AdminFetchTask task = claimed.task();
        JSONObject payload = parseJsonObject(task.getDispatchPayload());
        payload.put("task_type", "fetch");
        if (payload.get("task_name") == null) {
            payload.put("task_name", task.getTaskName());
        }
        if (payload.get("task_sub_type") == null) {
            payload.put("task_sub_type", task.getTaskSubType());
        }
        payload.put("task_uuid", task.getTaskUuid());
        payload.put("attempt_uuid", attempt.getAttemptUuid());
        payload.put("attempt_no", attempt.getAttemptNo());
        String jobUuid = attempt.getJobUuid() != null ? attempt.getJobUuid() : task.getJobUuid();
        if (jobUuid != null) {
            payload.put("job_uuid", jobUuid);
        }
        Map<String, Object> resolved = extractResolvedParams(payload);
        payload.put("resolved_params", new JSONObject(resolved));
        payload.put("task_params", new JSONObject(resolved));

        AdminFetchJob jobForLimits = claimed.job();
        if (jobForLimits == null && jobUuid != null) {
            jobForLimits = jobDao.getByJobUuid(jobUuid);
        }
        FetchExecutionOptionsService.Limits limits = executionOptionsService.limitsFromJob(jobForLimits);
        payload.put("limits", new JSONObject(executionOptionsService.toLimitsPayload(limits)));

        try {
            rabbitTemplate.convertAndSend(
                    TaskProducerRabbitConfig.FETCH_EXCHANGE,
                    rabbitConfig.fetchTaskRoutingKey(),
                    payload.toJSONString());
        } catch (Exception e) {
            log.error("派发入队失败 attemptUuid={} taskUuid={}", attempt.getAttemptUuid(), task.getTaskUuid(), e);
            handleDispatchFailure(claimed, e, trigger);
            return;
        }
        Map<String, Object> eventPayload = new LinkedHashMap<>();
        eventPayload.put("attemptNo", attempt.getAttemptNo());
        eventPayload.put("attemptUuid", attempt.getAttemptUuid());
        eventPayload.put("trigger", trigger);
        try {
            txTemplate.executeWithoutResult(status ->
                    eventRecorder.record(jobUuid, task.getTaskUuid(), attempt.getAttemptNo(),
                            FetchTaskEventType.DISPATCHED, eventPayload, null));
        } catch (Exception e) {
            log.error("写入 DISPATCHED 事件失败（消息已入队）attemptUuid={}", attempt.getAttemptUuid(), e);
        }
    }

    /**
     * 入队异常处理：把尝试条件更新为 FAILURE（TRANSIENT_ERROR，摘要「派发入队失败」），
     * 再走同一套重试/最终失败逻辑。
     */
    public void handleDispatchFailure(ClaimedAttempt claimed, Exception exception, String trigger) {
        String rawMsg = exception == null ? null : exception.getMessage();
        AdminFetchSettings settings = adminFetchConfig.current();
        String summary = FetchTextSanitizer.sanitize(
                "派发入队失败" + (rawMsg == null || rawMsg.isBlank() ? "" : "：" + rawMsg),
                settings.getErrorSummaryMaxChars());
        String message = FetchTextSanitizer.sanitizeMessage(summary, settings.getLogMaxChars());
        AdminFetchAttempt attempt = claimed.attempt();
        try {
            String outcome = txTemplate.execute(status -> {
                String jobUuid = attempt.getJobUuid() != null ? attempt.getJobUuid() : claimed.task().getJobUuid();
                AdminFetchJob job = jobUuid != null ? jobDao.getByJobUuidForUpdate(jobUuid) : null;
                AdminFetchTask task = taskDao.getByTaskUuidForUpdate(attempt.getTaskUuid());
                OffsetDateTime now = OffsetDateTime.now();
                int rows = attemptDao.markTerminal(
                        attempt.getAttemptUuid(), FetchStatuses.FAILURE, 0, message, "NONE",
                        FetchErrorCategory.TRANSIENT_ERROR.name(), summary,
                        null, null, null, null, null, now, false, now, now,
                        List.of(FetchStatuses.PENDING));
                if (rows != 1) {
                    log.info("派发失败结果迟到/重复，尝试状态已变化，丢弃 attemptUuid={}", attempt.getAttemptUuid());
                    return null;
                }
                if (task == null) {
                    return null;
                }
                String taskStatusBefore = task.getStatus();
                if (!FetchStatuses.PENDING.equals(taskStatusBefore) && !FetchStatuses.RUNNING.equals(taskStatusBefore)
                        && !FetchStatuses.CANCELLING.equals(taskStatusBefore)) {
                    return null;
                }
                return applyFailureOutcomeInTx(job, task, attempt, FetchStatuses.FAILURE,
                        FetchErrorCategory.TRANSIENT_ERROR.name(), summary, message, 0,
                        taskStatusBefore, null, true, trigger, now);
            });
            if (outcome != null) {
                AdminFetchTask task = claimed.task();
                fetchTaskStatusService.updateStatus(task.getTaskUuid(), task.getTaskName(), task.getTaskSubType(),
                        FetchStatuses.toInMemoryStatus(outcome), 0, message);
            }
        } catch (Exception e) {
            log.error("处理派发失败状态时异常 attemptUuid={}", attempt.getAttemptUuid(), e);
        }
    }

    // ==================== trade_calendar Dubbo 路径 ====================

    private void dispatchTradeCalendarAttempt(ClaimedAttempt claimed, String trigger) {
        AdminFetchAttempt attempt = claimed.attempt();
        AdminFetchTask task = claimed.task();
        String taskUuid = task.getTaskUuid();
        String attemptUuid = attempt.getAttemptUuid();
        Integer attemptNo = attempt.getAttemptNo();
        AdminFetchSettings settings = adminFetchConfig.current();
        int ttlSeconds = Math.max(1, settings.getLeaseTtlSeconds());

        // 发起前取消检查：已有取消标志则不调用执行侧
        if (redisStateService.getCancelFlag(taskUuid) != null) {
            handleTradeCalendarCancelledBeforeStart(attempt, task, claimed.job(), trigger);
            return;
        }

        boolean started;
        try {
            Boolean result = txTemplate.execute(status -> {
                OffsetDateTime now = OffsetDateTime.now();
                String jobUuid = attempt.getJobUuid() != null ? attempt.getJobUuid() : task.getJobUuid();
                AdminFetchJob job = jobUuid != null ? jobDao.getByJobUuidForUpdate(jobUuid) : null;
                AdminFetchTask lockedTask = taskDao.getByTaskUuidForUpdate(taskUuid);
                if (lockedTask == null || !FetchStatuses.PENDING.equals(lockedTask.getStatus())) {
                    return false;
                }
                if (job != null && !FetchStatuses.isActiveJobStatus(job.getStatus())) {
                    return false;
                }
                int startedRows = attemptDao.markStarted(attemptUuid, now, now);
                if (startedRows != 1) {
                    return false;
                }
                int taskRows = taskDao.markRunningIfPending(taskUuid, now);
                if (taskRows != 1) {
                    throw new SkipDispatchException("任务状态已变化，放弃开始 trade_calendar 尝试");
                }
                Map<String, Object> startPayload = new LinkedHashMap<>();
                startPayload.put("attemptNo", attemptNo);
                startPayload.put("attemptUuid", attemptUuid);
                startPayload.put("trigger", trigger);
                eventRecorder.record(jobUuid, taskUuid, attemptNo, FetchTaskEventType.STARTED, startPayload, null);
                Map<String, Object> sc = new LinkedHashMap<>();
                sc.put("from", FetchStatuses.PENDING);
                sc.put("to", FetchStatuses.RUNNING);
                eventRecorder.record(jobUuid, taskUuid, attemptNo, FetchTaskEventType.STATUS_CHANGED, sc, null);
                if (job != null && FetchStatuses.PENDING.equals(job.getStatus())) {
                    int jobRows = jobDao.markRunningIfPending(jobUuid, now);
                    if (jobRows == 1) {
                        Map<String, Object> jobSc = new LinkedHashMap<>();
                        jobSc.put("from", FetchStatuses.PENDING);
                        jobSc.put("to", FetchStatuses.RUNNING);
                        jobSc.put("reason", "dispatch");
                        eventRecorder.record(jobUuid, null, null, FetchTaskEventType.STATUS_CHANGED, jobSc, null);
                    }
                }
                return true;
            });
            started = Boolean.TRUE.equals(result);
        } catch (SkipDispatchException e) {
            log.info("trade_calendar 开始前任务状态变化，放弃开始 taskUuid={} attemptUuid={}: {}", taskUuid, attemptUuid, e.getMessage());
            return;
        } catch (Exception e) {
            log.error("trade_calendar 开始事务失败 taskUuid={} attemptUuid={}", taskUuid, attemptUuid, e);
            return;
        }
        if (!started) {
            return;
        }

        fetchTaskStatusService.updateStatus(taskUuid, task.getTaskName(), task.getTaskSubType(), "running", null, null);

        LeaseWrite: {
            long expiresAt = System.currentTimeMillis() + ttlSeconds * 1000L;
            boolean written = redisStateService.writeLease(
                    taskUuid, new FetchRedisStateService.LeaseInfo(redisStateService.getInstanceId(), expiresAt, attemptUuid, attemptNo), ttlSeconds);
            if (!written) {
                log.error("trade_calendar 写入租约失败，租约扫描可能在 TTL 后误判超时 taskUuid={} attemptUuid={}", taskUuid, attemptUuid);
            }
        }

        // 分钟级续租：按 lease_renew_interval_seconds 周期续写租约，尝试进入终态或完成回调时停止
        int renewIntervalSeconds = Math.max(1, settings.getLeaseRenewIntervalSeconds());
        ScheduledFuture<?>[] renewalHolder = new ScheduledFuture<?>[1];
        Runnable renewal = () -> {
            try {
                AdminFetchAttempt fresh = attemptDao.getByAttemptUuid(attemptUuid);
                if (fresh == null || !(FetchStatuses.RUNNING.equals(fresh.getStatus()) || FetchStatuses.CANCELLING.equals(fresh.getStatus()))) {
                    cancelFuture(renewalHolder[0]);
                    return;
                }
                int ttl = Math.max(1, adminFetchConfig.current().getLeaseTtlSeconds());
                long expiresAt = System.currentTimeMillis() + ttl * 1000L;
                redisStateService.writeLease(taskUuid,
                        new FetchRedisStateService.LeaseInfo(redisStateService.getInstanceId(), expiresAt, attemptUuid, attemptNo), ttl);
            } catch (Exception e) {
                log.warn("trade_calendar 续租失败 taskUuid={} attemptUuid={}", taskUuid, attemptUuid, e);
            }
        };
        if (fetchControlTaskScheduler != null) {
            try {
                renewalHolder[0] = fetchControlTaskScheduler.scheduleAtFixedRate(renewal, renewIntervalSeconds * 1000L);
            } catch (Exception e) {
                log.warn("启动 trade_calendar 租约续期任务失败 taskUuid={}", taskUuid, e);
            }
        }

        DomesticTradeCalendarFetchByDateRangeRequest request;
        try {
            request = buildTradeCalendarRequest(task);
        } catch (Exception e) {
            cancelFuture(renewalHolder[0]);
            JSONObject synthetic = buildTradeCalendarFailurePayload(task, attempt, "调用交易日历抓取失败：" + e.getMessage(),
                    FetchErrorCategory.DETERMINISTIC_CONFIG_ERROR.name(), true);
            try {
                recordAttemptResult(synthetic);
            } finally {
                redisStateService.deleteLeaseIfAttemptMatches(taskUuid, attemptUuid);
            }
            return;
        }

        CompletableFuture<?> future;
        try {
            future = domesticTradeCalendarFetchService.fetchDomesticTradeCalendarByDateRangeAsync(request);
        } catch (Exception e) {
            cancelFuture(renewalHolder[0]);
            JSONObject synthetic = buildTradeCalendarFailurePayload(task, attempt, "调用交易日历抓取失败：" + e.getMessage(),
                    FetchErrorCategory.TRANSIENT_ERROR.name(), false);
            try {
                recordAttemptResult(synthetic);
            } finally {
                redisStateService.deleteLeaseIfAttemptMatches(taskUuid, attemptUuid);
            }
            return;
        }
        if (future == null) {
            cancelFuture(renewalHolder[0]);
            JSONObject synthetic = buildTradeCalendarFailurePayload(task, attempt, "交易日历抓取返回空 Future",
                    FetchErrorCategory.UNEXPECTED_EXTERNAL_RESPONSE.name(), true);
            try {
                recordAttemptResult(synthetic);
            } finally {
                redisStateService.deleteLeaseIfAttemptMatches(taskUuid, attemptUuid);
            }
            return;
        }
        final ScheduledFuture<?> renewalFuture = renewalHolder[0];
        future.whenComplete((responseObj, ex) -> {
            cancelFuture(renewalFuture);
            try {
                JSONObject resultPayload = buildTradeCalendarResultPayload(task, attempt, responseObj, ex);
                // 回调落库前检查取消：attempt/task 的条件更新会拒绝已取消/终态的旧结果（影响 0 行只记日志丢弃）
                recordAttemptResult(resultPayload);
            } catch (Exception e) {
                log.error("处理 trade_calendar 结果失败 taskUuid={} attemptUuid={}", taskUuid, attemptUuid, e);
            } finally {
                // 只删除仍属于本次尝试的租约，避免误删后续人工重试/新尝试写入的租约
                redisStateService.deleteLeaseIfAttemptMatches(taskUuid, attemptUuid);
            }
        });
    }

    private void handleTradeCalendarCancelledBeforeStart(AdminFetchAttempt attempt, AdminFetchTask task,
                                                         AdminFetchJob jobSnapshot, String trigger) {
        try {
            txTemplate.executeWithoutResult(status -> {
                OffsetDateTime now = OffsetDateTime.now();
                String jobUuid = attempt.getJobUuid() != null ? attempt.getJobUuid() : task.getJobUuid();
                AdminFetchJob job = jobUuid != null ? jobDao.getByJobUuidForUpdate(jobUuid) : null;
                AdminFetchTask lockedTask = taskDao.getByTaskUuidForUpdate(task.getTaskUuid());
                String message = "Cancelled before start";
                int rows = attemptDao.markTerminal(attempt.getAttemptUuid(), FetchStatuses.CANCELLED, 0, message, "NONE",
                        null, null, null, null, null, null, null, null, null, now, now, List.of(FetchStatuses.PENDING));
                if (rows != 1) {
                    return;
                }
                if (lockedTask == null) {
                    return;
                }
                String taskStatusBefore = lockedTask.getStatus();
                int taskRows = taskDao.updateTerminalStatus(lockedTask.getTaskUuid(), FetchStatuses.CANCELLED,
                        lockedTask.getFetchedItemsCount() != null ? lockedTask.getFetchedItemsCount() : 0,
                        message, now, now, FetchStatuses.NON_TERMINAL);
                if (taskRows != 1) {
                    return;
                }
                Map<String, Object> cancelledPayload = new LinkedHashMap<>();
                cancelledPayload.put("attemptNo", attempt.getAttemptNo());
                cancelledPayload.put("reason", "cancelled_before_dispatch");
                cancelledPayload.put("trigger", trigger);
                eventRecorder.record(jobUuid, task.getTaskUuid(), attempt.getAttemptNo(), FetchTaskEventType.CANCELLED, cancelledPayload, null);
                Map<String, Object> sc = new LinkedHashMap<>();
                sc.put("from", taskStatusBefore);
                sc.put("to", FetchStatuses.CANCELLED);
                eventRecorder.record(jobUuid, task.getTaskUuid(), attempt.getAttemptNo(), FetchTaskEventType.STATUS_CHANGED, sc, null);
                if (jobUuid != null) {
                    counterService.refreshJobCountersInTx(jobUuid);
                }
            });
            fetchTaskStatusService.updateStatus(task.getTaskUuid(), task.getTaskName(), task.getTaskSubType(), "cancelled", 0, "Cancelled before start");
        } catch (Exception e) {
            log.error("处理 trade_calendar 发起前取消失败 taskUuid={} attemptUuid={}", task.getTaskUuid(), attempt.getAttemptUuid(), e);
        }
    }

    private DomesticTradeCalendarFetchByDateRangeRequest buildTradeCalendarRequest(AdminFetchTask task) {
        JSONObject payload = parseJsonObject(task.getDispatchPayload());
        Map<String, Object> params = extractResolvedParams(payload);
        long startTs = 0L;
        long endTs = 0L;
        Object startDate = params.get("start_date");
        Object endDate = params.get("end_date");
        LocalDate start = parseFlexibleDate(startDate);
        LocalDate end = parseFlexibleDate(endDate);
        if (start != null) {
            startTs = start.atStartOfDay(ZONE_SHANGHAI).toInstant().toEpochMilli();
        }
        if (end != null) {
            endTs = end.atStartOfDay(ZONE_SHANGHAI).toInstant().toEpochMilli();
        }
        int offset = intParam(params.get("offset"), 0);
        int limit = intParam(params.get("limit"), DEFAULT_TRADE_CALENDAR_LIMIT);
        return DomesticTradeCalendarFetchByDateRangeRequest.newBuilder()
                .setStartDate(startTs)
                .setEndDate(endTs)
                .setOffset(offset)
                .setLimit(limit)
                .build();
    }

    private JSONObject buildTradeCalendarResultPayload(AdminFetchTask task, AdminFetchAttempt attempt, Object responseObj, Throwable ex) {
        Long fetched = null;
        String status;
        String message = null;
        JSONObject errorDetail = null;
        JSONObject limitDetail = null;
        String completionStatus;
        if (ex != null) {
            status = "failure";
            completionStatus = "NONE";
            String raw = ex.getMessage();
            message = "调用交易日历抓取失败" + (raw == null || raw.isBlank() ? "" : "：" + raw);
            errorDetail = buildErrorDetailObject(FetchErrorCategory.TRANSIENT_ERROR.name(),
                    "调用交易日历抓取失败" + (raw == null || raw.isBlank() ? "" : "：" + raw),
                    "tushare", "trade_cal", null, null, null, attempt.getAttemptNo(), false);
        } else if (responseObj == null) {
            status = "failure";
            completionStatus = "NONE";
            message = "交易日历抓取返回空响应";
            errorDetail = buildErrorDetailObject(FetchErrorCategory.UNEXPECTED_EXTERNAL_RESPONSE.name(),
                    message, "tushare", "trade_cal", null, null, null, attempt.getAttemptNo(), true);
        } else {
            String respStatus = readResponseStatus(responseObj);
            Integer count = readResponseFetchedItemsCount(responseObj);
            fetched = count == null ? 0L : count.longValue();
            if ("success".equalsIgnoreCase(respStatus)) {
                status = "success";
                completionStatus = "COMPLETE";
            } else {
                status = "failure";
                message = respStatus;
                completionStatus = fetched > 0 ? "PARTIAL" : "NONE";
                errorDetail = buildErrorDetailObject(FetchErrorCategory.UNEXPECTED_EXTERNAL_RESPONSE.name(),
                        "交易日历抓取返回非成功状态: " + respStatus,
                        "tushare", "trade_cal", null, null, null, attempt.getAttemptNo(), true);
            }
        }
        JSONObject out = new JSONObject();
        out.put("event", "result");
        out.put("task_uuid", task.getTaskUuid());
        out.put("task_name", task.getTaskName());
        out.put("task_sub_type", task.getTaskSubType());
        out.put("attempt_uuid", attempt.getAttemptUuid());
        out.put("attempt_no", attempt.getAttemptNo());
        out.put("status", status);
        if (fetched != null) {
            out.put("fetched_items_count", fetched);
        }
        out.put("completion_status", completionStatus);
        if (message != null) {
            out.put("message", message);
        }
        if (errorDetail != null) {
            out.put("error_detail", errorDetail);
        }
        if (limitDetail != null) {
            out.put("limit_detail", limitDetail);
        }
        return out;
    }

    private JSONObject buildTradeCalendarFailurePayload(AdminFetchTask task, AdminFetchAttempt attempt,
                                                         String message, String errorCategory, boolean suspectDefinition) {
        JSONObject out = new JSONObject();
        out.put("event", "result");
        out.put("task_uuid", task.getTaskUuid());
        out.put("task_name", task.getTaskName());
        out.put("task_sub_type", task.getTaskSubType());
        out.put("attempt_uuid", attempt.getAttemptUuid());
        out.put("attempt_no", attempt.getAttemptNo());
        out.put("status", "failure");
        out.put("fetched_items_count", 0);
        out.put("completion_status", "NONE");
        out.put("message", message);
        out.put("error_detail", buildErrorDetailObject(errorCategory, message, "tushare", "trade_cal",
                null, null, null, attempt.getAttemptNo(), suspectDefinition));
        return out;
    }

    private JSONObject buildErrorDetailObject(String category, String summary, String dataSource, String apiName,
                                              String requestParamsSummary, String upstreamCode, String upstreamMessage,
                                              Integer attemptNo, boolean suspectDefinition) {
        JSONObject ed = new JSONObject();
        ed.put("errorCategory", category);
        ed.put("errorSummary", summary);
        ed.put("dataSource", dataSource);
        ed.put("apiName", apiName);
        if (requestParamsSummary != null) {
            ed.put("requestParamsSummary", requestParamsSummary);
        }
        if (upstreamCode != null) {
            ed.put("upstreamErrorCode", upstreamCode);
        }
        if (upstreamMessage != null) {
            ed.put("upstreamErrorMessage", upstreamMessage);
        }
        ed.put("occurredAt", System.currentTimeMillis());
        ed.put("attemptNo", attemptNo);
        ed.put("suspectDefinition", suspectDefinition);
        return ed;
    }

    private static String readResponseStatus(Object responseObj) {
        try {
            java.lang.reflect.Method m = responseObj.getClass().getMethod("getStatus");
            Object v = m.invoke(responseObj);
            return v == null ? null : String.valueOf(v);
        } catch (Exception e) {
            return null;
        }
    }

    private static Integer readResponseFetchedItemsCount(Object responseObj) {
        try {
            java.lang.reflect.Method m = responseObj.getClass().getMethod("getFetchedItemsCount");
            Object v = m.invoke(responseObj);
            if (v instanceof Number n) {
                return n.intValue();
            }
            return null;
        } catch (Exception e) {
            return null;
        }
    }

    private static void cancelFuture(ScheduledFuture<?> future) {
        if (future != null) {
            try {
                future.cancel(false);
            } catch (Exception ignored) {
                // 忽略取消失败
            }
        }
    }

    // ==================== 结果/开始消息处理（供 FetchTaskStatusListener 调用） ====================

    /**
     * 处理结果队列消息（event=started → 开始；否则结果；无 attempt_uuid → 旧 v1 兼容分支）。
     */
    public void recordAttemptResult(JSONObject payload) {
        if (payload == null) {
            return;
        }
        String event = payload.getString("event");
        if ("started".equalsIgnoreCase(event)) {
            recordAttemptStarted(payload);
            return;
        }
        String attemptUuid = payload.getString("attempt_uuid");
        if (attemptUuid == null || attemptUuid.isBlank()) {
            handleLegacyResult(payload);
            return;
        }
        handleNewAttemptResult(payload);
    }

    /** 别名，语义同 {@link #recordAttemptResult(JSONObject)}。 */
    public void handleResultMessage(JSONObject payload) {
        recordAttemptResult(payload);
    }

    /**
     * 处理开始消息（event=started）：尝试 PENDING→RUNNING，任务 PENDING→RUNNING，写 STARTED 事件。
     * 状态条件更新影响 0 行（迟到开始）只记日志，不写事件。
     */
    public void recordAttemptStarted(JSONObject payload) {
        String attemptUuid = payload.getString("attempt_uuid");
        if (attemptUuid == null || attemptUuid.isBlank()) {
            log.warn("started 消息缺少 attempt_uuid，忽略");
            return;
        }
        AdminFetchAttempt attempt = attemptDao.getByAttemptUuid(attemptUuid);
        if (attempt == null) {
            log.info("迟到/未知的开始消息：尝试不存在 attemptUuid={}", attemptUuid);
            return;
        }
        String taskUuid = attempt.getTaskUuid();
        AdminFetchTask taskSnapshot = taskUuid != null ? taskDao.getByTaskUuid(taskUuid) : null;
        String jobUuid = attempt.getJobUuid() != null ? attempt.getJobUuid() : (taskSnapshot != null ? taskSnapshot.getJobUuid() : null);
        String taskName = payload.getString("task_name");
        if (taskName == null && taskSnapshot != null) {
            taskName = taskSnapshot.getTaskName();
        }
        Integer taskSubType = payload.getInteger("task_sub_type");
        if (taskSubType == null && taskSnapshot != null) {
            taskSubType = taskSnapshot.getTaskSubType();
        }
        final String finalTaskName = taskName;
        final Integer finalTaskSubType = taskSubType;
        Long heartbeatAtMillis = payload.getLong("heartbeat_at");
        Long leaseExpiresAtMillis = payload.getLong("lease_expires_at");

        Boolean started = txTemplate.execute(status -> {
            OffsetDateTime now = OffsetDateTime.now();
            AdminFetchJob job = jobUuid != null ? jobDao.getByJobUuidForUpdate(jobUuid) : null;
            AdminFetchTask task = taskUuid != null ? taskDao.getByTaskUuidForUpdate(taskUuid) : null;
            // 联调 W2 实际协议：执行侧领取任务时会先把尝试行条件更新为 RUNNING（自己库里直接改表），
            // 然后再发 started 消息；因此这里读到 RUNNING 是正常路径，不能用「markStarted 必须影响 1 行」来判定。
            AdminFetchAttempt freshAttempt = attemptDao.getByAttemptUuid(attemptUuid);
            if (freshAttempt == null) {
                log.info("迟到/重复的开始消息：尝试不存在，忽略 attemptUuid={}", attemptUuid);
                return false;
            }
            String attemptStatus = freshAttempt.getStatus();
            if (FetchStatuses.PENDING.equals(attemptStatus)) {
                int rows = attemptDao.markStarted(attemptUuid, now, now);
                if (rows != 1) {
                    log.info("迟到/重复的开始消息：尝试已不是 PENDING，忽略 attemptUuid={} taskUuid={}", attemptUuid, taskUuid);
                    return false;
                }
            } else if (!FetchStatuses.RUNNING.equals(attemptStatus)) {
                // 尝试已进入 CANCELLING 或终态（已取消/超时/换新）：迟到开始消息，忽略，不写事件
                log.info("迟到开始消息：尝试状态已不是 PENDING/RUNNING（{}），忽略 attemptUuid={} taskUuid={}",
                        attemptStatus, attemptUuid, taskUuid);
                return false;
            }
            if (task == null) {
                log.info("开始消息对应任务不存在，忽略 attemptUuid={} taskUuid={}", attemptUuid, taskUuid);
                return false;
            }
            if (heartbeatAtMillis != null) {
                attemptDao.updateHeartbeatIfRunning(attemptUuid, fromEpochMillis(heartbeatAtMillis), now);
            }
            // 任务 PENDING→RUNNING 的条件更新影响 1 行，才写 STARTED / STATUS_CHANGED 事件；
            // 重复的 started 消息或任务已终态时影响 0 行，只记日志。
            int taskRows = taskDao.markRunningIfPending(task.getTaskUuid(), now);
            if (taskRows != 1) {
                log.info("迟到/重复的开始消息：任务已不是 PENDING，忽略 attemptUuid={} taskUuid={}", attemptUuid, taskUuid);
                return false;
            }
            Map<String, Object> sc = new LinkedHashMap<>();
            sc.put("from", FetchStatuses.PENDING);
            sc.put("to", FetchStatuses.RUNNING);
            eventRecorder.record(jobUuid, task.getTaskUuid(), freshAttempt.getAttemptNo(),
                    FetchTaskEventType.STATUS_CHANGED, sc, null);
            Map<String, Object> startPayload = new LinkedHashMap<>();
            startPayload.put("attemptNo", freshAttempt.getAttemptNo());
            startPayload.put("attemptUuid", attemptUuid);
            if (leaseExpiresAtMillis != null) {
                startPayload.put("leaseExpiresAt", leaseExpiresAtMillis);
            }
            if (heartbeatAtMillis != null) {
                startPayload.put("heartbeatAt", heartbeatAtMillis);
            }
            eventRecorder.record(jobUuid, taskUuid, freshAttempt.getAttemptNo(), FetchTaskEventType.STARTED, startPayload, null);
            if (job != null && FetchStatuses.PENDING.equals(job.getStatus())) {
                int jobRows = jobDao.markRunningIfPending(jobUuid, now);
                if (jobRows == 1) {
                    Map<String, Object> jobSc = new LinkedHashMap<>();
                    jobSc.put("from", FetchStatuses.PENDING);
                    jobSc.put("to", FetchStatuses.RUNNING);
                    jobSc.put("reason", "task_started");
                    eventRecorder.record(jobUuid, null, null, FetchTaskEventType.STATUS_CHANGED, jobSc, null);
                }
            }
            return true;
        });
        if (Boolean.TRUE.equals(started)) {
            fetchTaskStatusService.updateStatus(taskUuid, finalTaskName, finalTaskSubType, "running", null, null);
        }
    }

    /**
     * 处理新模型结果消息（带 attempt_uuid）。
     */
    private void handleNewAttemptResult(JSONObject payload) {
        String attemptUuid = payload.getString("attempt_uuid");
        AdminFetchAttempt attemptSnapshot = attemptDao.getByAttemptUuid(attemptUuid);
        if (attemptSnapshot == null) {
            log.info("迟到/重复结果：尝试不存在，忽略 attemptUuid={}", attemptUuid);
            return;
        }
        String taskUuid = attemptSnapshot.getTaskUuid() != null ? attemptSnapshot.getTaskUuid() : payload.getString("task_uuid");
        if (taskUuid == null || taskUuid.isBlank()) {
            log.warn("结果消息缺少有效的 task_uuid/attempt 归属，忽略 attemptUuid={}", attemptUuid);
            return;
        }
        String rawStatus = payload.getString("status");
        String reportedStatus = FetchStatuses.normalizeResultStatus(rawStatus);
        if (reportedStatus == null) {
            log.warn("结果消息 status 无法识别，忽略 attemptUuid={} status={}", attemptUuid, rawStatus);
            return;
        }
        if (!FetchStatuses.SUCCESS.equals(reportedStatus) && !FetchStatuses.FAILURE.equals(reportedStatus)
                && !FetchStatuses.CANCELLED.equals(reportedStatus) && !FetchStatuses.TIMEOUT.equals(reportedStatus)) {
            log.warn("结果消息的 status 不是终态（{}），忽略 attemptUuid={}", rawStatus, attemptUuid);
            return;
        }

        AdminFetchSettings settings = adminFetchConfig.current();
        Integer fetched = payload.getInteger("fetched_items_count");
        String message = FetchTextSanitizer.sanitizeMessage(payload.getString("message"), settings.getLogMaxChars());
        String payloadCompletion = normalizeCompletion(payload.getString("completion_status"));
        JSONObject errorDetailObj = payload.getJSONObject("error_detail");
        JSONObject limitDetailObj = payload.getJSONObject("limit_detail");

        String category = null;
        String errorSummary = null;
        String dataSource = null;
        String apiName = null;
        String requestParamsSummary = null;
        String upstreamCode = null;
        String upstreamMessage = null;
        OffsetDateTime occurredAt = null;
        Boolean suspectDefinition = null;
        if (errorDetailObj != null) {
            String rawCategory = errorDetailObj.getString("errorCategory");
            FetchErrorCategory parsedCategory = FetchErrorCategory.fromStringOrNull(rawCategory);
            category = parsedCategory != null ? parsedCategory.name()
                    : (rawCategory == null || rawCategory.isBlank() ? null : rawCategory.trim().toUpperCase(Locale.ROOT));
            errorSummary = FetchTextSanitizer.sanitize(errorDetailObj.getString("errorSummary"), settings.getErrorSummaryMaxChars());
            dataSource = FetchTextSanitizer.truncate(errorDetailObj.getString("dataSource"), FetchTextSanitizer.DATA_SOURCE_MAX_CHARS);
            apiName = FetchTextSanitizer.truncate(errorDetailObj.getString("apiName"), FetchTextSanitizer.DATA_SOURCE_MAX_CHARS);
            requestParamsSummary = FetchTextSanitizer.sanitize(errorDetailObj.getString("requestParamsSummary"), settings.getRequestParamsSummaryMaxChars());
            upstreamCode = FetchTextSanitizer.truncate(errorDetailObj.getString("upstreamErrorCode"), FetchTextSanitizer.ERROR_CODE_MAX_CHARS);
            upstreamMessage = FetchTextSanitizer.sanitize(errorDetailObj.getString("upstreamErrorMessage"), settings.getUpstreamErrorMaxChars());
            Long occurredMillis = errorDetailObj.getLong("occurredAt");
            if (occurredMillis != null) {
                occurredAt = fromEpochMillis(occurredMillis);
            }
            suspectDefinition = errorDetailObj.getBoolean("suspectDefinition");
        }
        Map<String, Object> limitDetailMap = null;
        if (limitDetailObj != null) {
            limitDetailMap = new LinkedHashMap<>();
            limitDetailMap.put("limitName", limitDetailObj.get("limitName"));
            limitDetailMap.put("actualValue", limitDetailObj.get("actualValue"));
            limitDetailMap.put("limitValue", limitDetailObj.get("limitValue"));
        }
        if (FetchStatuses.TIMEOUT.equals(reportedStatus) && category == null) {
            category = FetchErrorCategory.LIMIT_EXCEEDED.name();
        }
        if ((FetchStatuses.FAILURE.equals(reportedStatus) || FetchStatuses.TIMEOUT.equals(reportedStatus))
                && (errorSummary == null || errorSummary.isBlank())) {
            errorSummary = FetchTextSanitizer.sanitize(message, settings.getErrorSummaryMaxChars());
        }
        if (occurredAt == null && (FetchStatuses.FAILURE.equals(reportedStatus) || FetchStatuses.TIMEOUT.equals(reportedStatus))) {
            occurredAt = OffsetDateTime.now();
        }
        String completionStatus = payloadCompletion != null ? payloadCompletion
                : deriveCompletion(reportedStatus, fetched);

        final String finalCategory = category;
        final String finalErrorSummary = errorSummary;
        final String finalDataSource = dataSource;
        final String finalApiName = apiName;
        final String finalRequestParamsSummary = requestParamsSummary;
        final String finalUpstreamCode = upstreamCode;
        final String finalUpstreamMessage = upstreamMessage;
        final OffsetDateTime finalOccurredAt = occurredAt;
        final Boolean finalSuspectDefinition = suspectDefinition;
        final Map<String, Object> finalLimitDetail = limitDetailMap;
        final String finalMessage = message;
        final Integer finalFetched = fetched;
        final String finalCompletion = completionStatus;

        String snapshotJobUuid = attemptSnapshot.getJobUuid();
        String taskNameFromPayload = payload.getString("task_name");
        Integer taskSubTypeFromPayload = payload.getInteger("task_sub_type");

        String inMemoryStatus = txTemplate.execute(status -> {
            OffsetDateTime now = OffsetDateTime.now();
            AdminFetchTask taskPre = taskDao.getByTaskUuid(taskUuid);
            String jobUuid = snapshotJobUuid != null ? snapshotJobUuid : (taskPre != null ? taskPre.getJobUuid() : null);
            AdminFetchJob job = jobUuid != null ? jobDao.getByJobUuidForUpdate(jobUuid) : null;
            AdminFetchTask task = taskDao.getByTaskUuidForUpdate(taskUuid);
            String taskStatusBefore = task != null ? task.getStatus() : null;
            int fetchedForTask = finalFetched != null ? finalFetched
                    : (task != null && task.getFetchedItemsCount() != null ? task.getFetchedItemsCount() : 0);

            // 情况 1：任务已进入 CANCELLING，而结果声称成功/失败/超时 → 按取消收尾（任务与尝试都记为 CANCELLED）
            if (FetchStatuses.CANCELLING.equals(taskStatusBefore)
                    && !FetchStatuses.CANCELLED.equals(reportedStatus)) {
                int attemptFetched = finalFetched != null ? finalFetched : 0;
                String cancelledCompletion = attemptFetched > 0 ? "PARTIAL" : "NONE";
                int rows = attemptDao.markTerminal(attemptUuid, FetchStatuses.CANCELLED, finalFetched,
                        finalMessage, cancelledCompletion, finalCategory, finalErrorSummary, finalDataSource, finalApiName,
                        finalRequestParamsSummary, finalUpstreamCode, finalUpstreamMessage, finalOccurredAt,
                        finalSuspectDefinition, now, now, FetchStatuses.NON_TERMINAL);
                if (rows != 1) {
                    log.info("迟到/重复结果：尝试状态已变化，丢弃 attemptUuid={} reportedStatus={}", attemptUuid, reportedStatus);
                    return null;
                }
                Map<String, Object> resultPayload = new LinkedHashMap<>();
                resultPayload.put("status", FetchStatuses.CANCELLED);
                resultPayload.put("reportedStatus", reportedStatus);
                resultPayload.put("attemptNo", attemptSnapshot.getAttemptNo());
                resultPayload.put("fetchedItemsCount", finalFetched);
                resultPayload.put("completionStatus", cancelledCompletion);
                resultPayload.put("errorSummary", finalErrorSummary);
                eventRecorder.record(jobUuid, taskUuid, attemptSnapshot.getAttemptNo(),
                        FetchTaskEventType.ATTEMPT_RESULT, resultPayload, null);
                String taskMessage = finalMessage != null && !finalMessage.isBlank() ? finalMessage : "Cancelled";
                int taskRows = taskDao.updateTerminalStatus(taskUuid, FetchStatuses.CANCELLED, fetchedForTask,
                        taskMessage, now, now, FetchStatuses.NON_TERMINAL);
                if (taskRows == 1) {
                    Map<String, Object> cancelPayload = new LinkedHashMap<>();
                    cancelPayload.put("attemptNo", attemptSnapshot.getAttemptNo());
                    cancelPayload.put("reason", "cancelled_during_cancelling");
                    cancelPayload.put("reportedStatus", reportedStatus);
                    eventRecorder.record(jobUuid, taskUuid, attemptSnapshot.getAttemptNo(),
                            FetchTaskEventType.CANCELLED, cancelPayload, null);
                    Map<String, Object> sc = new LinkedHashMap<>();
                    sc.put("from", FetchStatuses.CANCELLING);
                    sc.put("to", FetchStatuses.CANCELLED);
                    eventRecorder.record(jobUuid, taskUuid, attemptSnapshot.getAttemptNo(),
                            FetchTaskEventType.STATUS_CHANGED, sc, null);
                } else {
                    log.info("迟到/重复结果：任务已不在 CANCELLING，丢弃 taskUuid={}", taskUuid);
                }
                if (jobUuid != null && taskRows == 1) {
                    counterService.refreshJobCountersInTx(jobUuid);
                }
                return "cancelled";
            }

            switch (reportedStatus) {
                case FetchStatuses.SUCCESS -> {
                    int rows = attemptDao.markTerminal(attemptUuid, FetchStatuses.SUCCESS, finalFetched,
                            finalMessage, finalCompletion, null, null, null, null, null, null, null,
                            null, null, now, now, FetchStatuses.NON_TERMINAL);
                    if (rows != 1) {
                        log.info("迟到/重复结果：尝试状态已变化，丢弃 attemptUuid={} reportedStatus=SUCCESS", attemptUuid);
                        return null;
                    }
                    Map<String, Object> resultPayload = new LinkedHashMap<>();
                    resultPayload.put("status", FetchStatuses.SUCCESS);
                    resultPayload.put("attemptNo", attemptSnapshot.getAttemptNo());
                    resultPayload.put("fetchedItemsCount", finalFetched);
                    resultPayload.put("completionStatus", finalCompletion);
                    eventRecorder.record(jobUuid, taskUuid, attemptSnapshot.getAttemptNo(),
                            FetchTaskEventType.ATTEMPT_RESULT, resultPayload, null);
                    String out = null;
                    if (task != null) {
                        int taskRows = taskDao.updateTerminalStatus(taskUuid, FetchStatuses.SUCCESS, fetchedForTask,
                                null, now, now, FetchStatuses.NON_TERMINAL);
                        if (taskRows == 1) {
                            Map<String, Object> completedPayload = new LinkedHashMap<>();
                            completedPayload.put("attemptNo", attemptSnapshot.getAttemptNo());
                            completedPayload.put("fetchedItemsCount", fetchedForTask);
                            completedPayload.put("completionStatus", finalCompletion);
                            eventRecorder.record(jobUuid, taskUuid, attemptSnapshot.getAttemptNo(),
                                    FetchTaskEventType.COMPLETED, completedPayload, null);
                            Map<String, Object> sc = new LinkedHashMap<>();
                            sc.put("from", taskStatusBefore);
                            sc.put("to", FetchStatuses.SUCCESS);
                            eventRecorder.record(jobUuid, taskUuid, attemptSnapshot.getAttemptNo(),
                                    FetchTaskEventType.STATUS_CHANGED, sc, null);
                            if (job != null && FetchStatuses.isActiveJobStatus(job.getStatus())) {
                                jobDao.resetConsecutiveFailures(jobUuid, now);
                            }
                            out = "success";
                        } else {
                            log.info("迟到/重复结果：任务已不在可更新状态，只记录尝试结果 taskUuid={}", taskUuid);
                        }
                    }
                    if (jobUuid != null && out != null) {
                        counterService.refreshJobCountersInTx(jobUuid);
                    }
                    return out;
                }
                case FetchStatuses.CANCELLED -> {
                    int rows = attemptDao.markTerminal(attemptUuid, FetchStatuses.CANCELLED, finalFetched,
                            finalMessage, finalCompletion, finalCategory, finalErrorSummary, finalDataSource, finalApiName,
                            finalRequestParamsSummary, finalUpstreamCode, finalUpstreamMessage, finalOccurredAt,
                            finalSuspectDefinition, now, now, FetchStatuses.NON_TERMINAL);
                    if (rows != 1) {
                        log.info("迟到/重复结果：尝试状态已变化，丢弃 attemptUuid={} reportedStatus=CANCELLED", attemptUuid);
                        return null;
                    }
                    Map<String, Object> resultPayload = new LinkedHashMap<>();
                    resultPayload.put("status", FetchStatuses.CANCELLED);
                    resultPayload.put("attemptNo", attemptSnapshot.getAttemptNo());
                    resultPayload.put("fetchedItemsCount", finalFetched);
                    resultPayload.put("completionStatus", finalCompletion);
                    resultPayload.put("errorSummary", finalErrorSummary);
                    eventRecorder.record(jobUuid, taskUuid, attemptSnapshot.getAttemptNo(),
                            FetchTaskEventType.ATTEMPT_RESULT, resultPayload, null);
                    String out = null;
                    if (task != null) {
                        String taskMessage = finalMessage != null && !finalMessage.isBlank() ? finalMessage : "Cancelled";
                        int taskRows = taskDao.updateTerminalStatus(taskUuid, FetchStatuses.CANCELLED, fetchedForTask,
                                taskMessage, now, now, FetchStatuses.NON_TERMINAL);
                        if (taskRows == 1) {
                            Map<String, Object> cancelPayload = new LinkedHashMap<>();
                            cancelPayload.put("attemptNo", attemptSnapshot.getAttemptNo());
                            eventRecorder.record(jobUuid, taskUuid, attemptSnapshot.getAttemptNo(),
                                    FetchTaskEventType.CANCELLED, cancelPayload, null);
                            Map<String, Object> sc = new LinkedHashMap<>();
                            sc.put("from", taskStatusBefore);
                            sc.put("to", FetchStatuses.CANCELLED);
                            eventRecorder.record(jobUuid, taskUuid, attemptSnapshot.getAttemptNo(),
                                    FetchTaskEventType.STATUS_CHANGED, sc, null);
                            out = "cancelled";
                        } else {
                            log.info("迟到/重复结果：任务已不在可更新状态，只记录尝试结果 taskUuid={}", taskUuid);
                        }
                    }
                    if (jobUuid != null && out != null) {
                        counterService.refreshJobCountersInTx(jobUuid);
                    }
                    return out;
                }
                default -> { // FAILURE / TIMEOUT
                    int rows = attemptDao.markTerminal(attemptUuid, reportedStatus, finalFetched,
                            finalMessage, finalCompletion, finalCategory, finalErrorSummary, finalDataSource, finalApiName,
                            finalRequestParamsSummary, finalUpstreamCode, finalUpstreamMessage, finalOccurredAt,
                            finalSuspectDefinition, now, now, FetchStatuses.NON_TERMINAL);
                    if (rows != 1) {
                        log.info("迟到/重复结果：尝试状态已变化，丢弃 attemptUuid={} reportedStatus={}", attemptUuid, reportedStatus);
                        return null;
                    }
                    Map<String, Object> resultPayload = new LinkedHashMap<>();
                    resultPayload.put("status", reportedStatus);
                    resultPayload.put("attemptNo", attemptSnapshot.getAttemptNo());
                    resultPayload.put("fetchedItemsCount", finalFetched);
                    resultPayload.put("completionStatus", finalCompletion);
                    resultPayload.put("errorSummary", finalErrorSummary);
                    resultPayload.put("errorCategory", finalCategory);
                    eventRecorder.record(jobUuid, taskUuid, attemptSnapshot.getAttemptNo(),
                            FetchTaskEventType.ATTEMPT_RESULT, resultPayload, null);
                    if (task == null) {
                        return null;
                    }
                    if (!FetchStatuses.PENDING.equals(taskStatusBefore) && !FetchStatuses.RUNNING.equals(taskStatusBefore)
                            && !FetchStatuses.CANCELLING.equals(taskStatusBefore)) {
                        log.info("迟到/重复结果：任务已是终态（{}），只记录尝试结果 taskUuid={}", taskStatusBefore, taskUuid);
                        return null;
                    }
                    return applyFailureOutcomeInTx(job, task, attemptSnapshot, reportedStatus,
                            finalCategory, finalErrorSummary, finalMessage, finalFetched,
                            taskStatusBefore, finalLimitDetail, true, "result_message", now);
                }
            }
        });

        if (inMemoryStatus != null) {
            AdminFetchTask t = taskDao.getByTaskUuid(taskUuid);
            String taskName = taskNameFromPayload != null ? taskNameFromPayload : (t != null ? t.getTaskName() : null);
            Integer subType = taskSubTypeFromPayload != null ? taskSubTypeFromPayload : (t != null ? t.getTaskSubType() : null);
            fetchTaskStatusService.updateStatus(taskUuid, taskName, subType,
                    FetchStatuses.toInMemoryStatus(inMemoryStatus), finalFetched, finalMessage);
        }
    }

    /**
     * 旧 v1 结果消息（没有 attempt_uuid）兼容分支：按 taskUuid 条件更新任务；事件 job_uuid 允许为 null。
     */
    private void handleLegacyResult(JSONObject payload) {
        String taskUuid = payload.getString("task_uuid");
        if (taskUuid == null || taskUuid.isBlank()) {
            log.warn("旧格式结果消息缺少 task_uuid，忽略");
            return;
        }
        AdminFetchSettings settings = adminFetchConfig.current();
        String rawStatus = payload.getString("status");
        String normalized = FetchStatuses.normalizeResultStatus(rawStatus);
        boolean treatAsRunning = normalized == null || FetchStatuses.RUNNING.equals(normalized)
                || FetchStatuses.PENDING.equals(normalized) || FetchStatuses.CANCELLING.equals(normalized);
        Integer fetched = payload.getInteger("fetched_items_count");
        String message = FetchTextSanitizer.sanitizeMessage(payload.getString("message"), settings.getLogMaxChars());
        String taskName = payload.getString("task_name");
        Integer taskSubType = payload.getInteger("task_sub_type");
        JSONObject limitDetailObj = payload.getJSONObject("limit_detail");

        AdminFetchTask snapshot = taskDao.getByTaskUuid(taskUuid);
        if (snapshot == null) {
            log.info("旧格式结果消息：任务不存在，忽略 taskUuid={}", taskUuid);
            return;
        }
        final String finalTaskName = taskName != null ? taskName : snapshot.getTaskName();
        final Integer finalTaskSubType = taskSubType != null ? taskSubType : snapshot.getTaskSubType();

        String inMemory = txTemplate.execute(status -> {
            OffsetDateTime now = OffsetDateTime.now();
            AdminFetchTask pre = taskDao.getByTaskUuid(taskUuid);
            String jobUuid = pre != null ? pre.getJobUuid() : null;
            AdminFetchJob job = jobUuid != null ? jobDao.getByJobUuidForUpdate(jobUuid) : null;
            AdminFetchTask task = taskDao.getByTaskUuidForUpdate(taskUuid);
            if (task == null) {
                return null;
            }
            String taskStatusBefore = task.getStatus();
            int fetchedForTask = fetched != null ? fetched : (task.getFetchedItemsCount() != null ? task.getFetchedItemsCount() : 0);
            if (treatAsRunning) {
                int rows = taskDao.markRunningIfPending(taskUuid, now);
                if (rows == 1) {
                    Map<String, Object> sc = new LinkedHashMap<>();
                    sc.put("from", FetchStatuses.PENDING);
                    sc.put("to", FetchStatuses.RUNNING);
                    eventRecorder.record(jobUuid, taskUuid, null, FetchTaskEventType.STATUS_CHANGED, sc, null);
                    return "running";
                }
                return null;
            }
            String taskMessage = message;
            if (taskMessage == null || taskMessage.isBlank()) {
                taskMessage = switch (normalized) {
                    case FetchStatuses.FAILURE -> "Task failed";
                    case FetchStatuses.TIMEOUT -> "Task timeout";
                    case FetchStatuses.CANCELLED -> "Cancelled";
                    default -> null; // SUCCESS 不覆盖原 message
                };
            }
            int rows = taskDao.updateTerminalStatus(taskUuid, normalized, fetchedForTask, taskMessage, now, now, FetchStatuses.NON_TERMINAL);
            if (rows != 1) {
                log.info("旧格式结果迟到/重复：任务已不在可更新状态，丢弃 taskUuid={} status={}", taskUuid, normalized);
                return null;
            }
            switch (normalized) {
                case FetchStatuses.SUCCESS -> {
                    Map<String, Object> p = new LinkedHashMap<>();
                    p.put("fetchedItemsCount", fetchedForTask);
                    eventRecorder.record(jobUuid, taskUuid, null, FetchTaskEventType.COMPLETED, p, null);
                }
                case FetchStatuses.TIMEOUT -> {
                    Map<String, Object> p = new LinkedHashMap<>();
                    if (limitDetailObj != null) {
                        p.put("limitName", limitDetailObj.get("limitName"));
                        p.put("actualValue", limitDetailObj.get("actualValue"));
                        p.put("limitValue", limitDetailObj.get("limitValue"));
                    } else {
                        p.put("limitName", "unknown");
                        p.put("actualValue", null);
                        p.put("limitValue", null);
                    }
                    eventRecorder.record(jobUuid, taskUuid, null, FetchTaskEventType.LIMIT_EXCEEDED, p, null);
                }
                case FetchStatuses.CANCELLED -> {
                    Map<String, Object> p = new LinkedHashMap<>();
                    p.put("message", taskMessage);
                    eventRecorder.record(jobUuid, taskUuid, null, FetchTaskEventType.CANCELLED, p, null);
                }
                default -> {
                    Map<String, Object> p = new LinkedHashMap<>();
                    p.put("fetchedItemsCount", fetchedForTask);
                    p.put("message", taskMessage);
                    eventRecorder.record(jobUuid, taskUuid, null, FetchTaskEventType.FAILED, p, null);
                }
            }
            Map<String, Object> sc = new LinkedHashMap<>();
            sc.put("from", taskStatusBefore);
            sc.put("to", normalized);
            eventRecorder.record(jobUuid, taskUuid, null, FetchTaskEventType.STATUS_CHANGED, sc, null);
            if (jobUuid != null) {
                if (job != null && FetchStatuses.SUCCESS.equals(normalized) && FetchStatuses.isActiveJobStatus(job.getStatus())) {
                    jobDao.resetConsecutiveFailures(jobUuid, now);
                }
                counterService.refreshJobCountersInTx(jobUuid);
            }
            return normalized;
        });
        if (inMemory != null) {
            fetchTaskStatusService.updateStatus(taskUuid, finalTaskName, finalTaskSubType,
                    FetchStatuses.toInMemoryStatus(inMemory), fetched, message);
        }
    }

    /**
     * 失败/超时的最终处理或自动重试（调用方已锁 job 与 task，attempt 已条件更新为终态）。
     *
     * @return 内存状态服务应显示的状态字符串；任务无法更新（迟到）时返回 null
     */
    private String applyFailureOutcomeInTx(AdminFetchJob job, AdminFetchTask task, AdminFetchAttempt attempt,
                                           String attemptStatus, String errorCategory, String errorSummary,
                                           String message, Integer fetched, String taskStatusBefore,
                                           Map<String, Object> limitDetail, boolean writeFailureEvent,
                                           String trigger, OffsetDateTime now) {
        AdminFetchSettings settings = adminFetchConfig.current();
        String jobUuid = job != null ? job.getJobUuid()
                : (attempt.getJobUuid() != null ? attempt.getJobUuid() : task.getJobUuid());
        String taskUuid = task.getTaskUuid();

        Map<String, Object> failurePayload = new LinkedHashMap<>();
        failurePayload.put("attemptNo", attempt.getAttemptNo());
        failurePayload.put("attemptUuid", attempt.getAttemptUuid());
        if (errorCategory != null) {
            failurePayload.put("errorCategory", errorCategory);
        }
        if (errorSummary != null) {
            failurePayload.put("errorSummary", errorSummary);
        }
        if (fetched != null) {
            failurePayload.put("fetchedItemsCount", fetched);
        }
        failurePayload.put("trigger", trigger);

        String jobStatus = job == null ? null : job.getStatus();
        if (shouldAutoRetry(attemptStatus, errorCategory, attempt.getAttemptNo(),
                settings.getRetryMaxAttempts(), taskStatusBefore, jobStatus)) {
            long delaySeconds = computeRetryDelaySeconds(attempt.getAttemptNo(), settings.getRetryInitialDelaySeconds());
            OffsetDateTime nextRetryAt = now.plusSeconds(delaySeconds);
            int scheduled = attemptDao.setNextRetryAt(attempt.getAttemptUuid(), nextRetryAt, now);
            if (scheduled == 1) {
                // RUNNING/CANCELLING → PENDING；任务本来就是 PENDING（入队失败等）时 resetToPending 影响 0 行，
                // 此时任务没有真正发生状态变化，不写 STATUS_CHANGED 事件（只记录尝试失败事件）。
                int taskRows = taskDao.resetToPending(taskUuid, now);
                if (writeFailureEvent) {
                    eventRecorder.record(jobUuid, taskUuid, attempt.getAttemptNo(), FetchTaskEventType.FAILED, failurePayload, null);
                }
                if (taskRows == 1) {
                    Map<String, Object> sc = new LinkedHashMap<>();
                    sc.put("from", taskStatusBefore);
                    sc.put("to", FetchStatuses.PENDING);
                    sc.put("reason", "retry_scheduled");
                    sc.put("attemptNo", attempt.getAttemptNo());
                    sc.put("nextRetryAt", nextRetryAt.toString());
                    sc.put("errorCategory", errorCategory);
                    eventRecorder.record(jobUuid, taskUuid, attempt.getAttemptNo(), FetchTaskEventType.STATUS_CHANGED, sc, null);
                } else {
                    log.info("安排自动重试时任务已经是 PENDING，跳过 STATUS_CHANGED 事件 taskUuid={} attemptUuid={}",
                            taskUuid, attempt.getAttemptUuid());
                }
                if (jobUuid != null) {
                    counterService.refreshJobCountersInTx(jobUuid);
                }
                return FetchStatuses.PENDING;
            }
        }

        // 不可重试或重试次数用尽：任务进入终态
        int fetchedForTask = fetched != null ? fetched
                : (task.getFetchedItemsCount() != null ? task.getFetchedItemsCount() : 0);
        String taskMessage = (message != null && !message.isBlank()) ? message : errorSummary;
        int rows = taskDao.updateTerminalStatus(taskUuid, attemptStatus, fetchedForTask, taskMessage, now, now, FetchStatuses.NON_TERMINAL);
        if (rows != 1) {
            log.info("迟到/重复结果：任务已不在可更新状态，丢弃失败处理 taskUuid={} attemptUuid={} status={}",
                    taskUuid, attempt.getAttemptUuid(), attemptStatus);
            return null;
        }
        if (writeFailureEvent) {
            if (FetchStatuses.TIMEOUT.equals(attemptStatus)) {
                Map<String, Object> limitPayload = new LinkedHashMap<>();
                if (limitDetail != null) {
                    limitPayload.putAll(limitDetail);
                } else {
                    limitPayload.put("limitName", "unknown");
                    limitPayload.put("actualValue", null);
                    limitPayload.put("limitValue", null);
                }
                limitPayload.put("attemptNo", attempt.getAttemptNo());
                eventRecorder.record(jobUuid, taskUuid, attempt.getAttemptNo(),
                        FetchTaskEventType.LIMIT_EXCEEDED, limitPayload, null);
            } else {
                eventRecorder.record(jobUuid, taskUuid, attempt.getAttemptNo(), FetchTaskEventType.FAILED, failurePayload, null);
            }
        }
        Map<String, Object> sc = new LinkedHashMap<>();
        sc.put("from", taskStatusBefore);
        sc.put("to", attemptStatus);
        eventRecorder.record(jobUuid, taskUuid, attempt.getAttemptNo(), FetchTaskEventType.STATUS_CHANGED, sc, null);
        if (job != null) {
            onFinalTaskFailureInTx(job, attempt, errorSummary, message, now);
        }
        if (jobUuid != null) {
            counterService.refreshJobCountersInTx(jobUuid);
        }
        // 内存状态由调用方在事务提交后统一更新（避免事务未提交就写内存状态，也避免重复调用）
        return attemptStatus;
    }

    /**
     * 自动重试判定（纯函数，便于单测）：只有结果为 FAILURE、错误分类为 TRANSIENT_ERROR、
     * attempt_no <= retry_max_attempts、任务仍在 PENDING/RUNNING、批次仍活跃（或没有批次）时才自动重试。
     */
    public static boolean shouldAutoRetry(String attemptStatus, String errorCategory, Integer attemptNo,
                                          int retryMaxAttempts, String taskStatusBefore, String jobStatusOrNull) {
        if (!FetchStatuses.FAILURE.equals(attemptStatus)) {
            return false;
        }
        if (!FetchErrorCategory.TRANSIENT_ERROR.name().equals(errorCategory)) {
            return false;
        }
        if (attemptNo == null || attemptNo > retryMaxAttempts) {
            return false;
        }
        if (!FetchStatuses.PENDING.equals(taskStatusBefore) && !FetchStatuses.RUNNING.equals(taskStatusBefore)) {
            return false;
        }
        if (jobStatusOrNull != null && !FetchStatuses.isActiveJobStatus(jobStatusOrNull)) {
            return false;
        }
        return true;
    }

    /**
     * 自动重试延迟秒数：retry_initial_delay_seconds * 2^(attempt_no - 1)。
     * attempt_no=1 → initial；attempt_no=2 → initial*2；指数做了上限保护避免溢出。
     */
    public static long computeRetryDelaySeconds(int attemptNo, int initialDelaySeconds) {
        int base = Math.max(0, initialDelaySeconds);
        if (base == 0) {
            return 0L;
        }
        int exponent = Math.max(0, Math.min(attemptNo - 1, 30));
        long factor = 1L << exponent;
        return base * factor;
    }

    /**
     * 失败计数与阈值停止（调用方已在事务里锁住批次行）。
     */
    private void onFinalTaskFailureInTx(AdminFetchJob job, AdminFetchAttempt failingAttempt,
                                        String errorSummary, String message, OffsetDateTime now) {
        if (job == null) {
            return;
        }
        String jobUuid = job.getJobUuid();
        int incremented = jobDao.incrementFailureCounters(jobUuid, now);
        if (incremented != 1) {
            return;
        }
        AdminFetchJob fresh = jobDao.getByJobUuidForUpdate(jobUuid);
        if (fresh == null) {
            return;
        }
        AdminFetchSettings settings = adminFetchConfig.current();
        int consecutive = fresh.getConsecutiveFailures() != null ? fresh.getConsecutiveFailures() : 0;
        int total = fresh.getTotalFailures() != null ? fresh.getTotalFailures() : 0;
        boolean consecutiveHit = consecutive >= settings.getConsecutiveFailureThreshold();
        boolean totalHit = total >= settings.getTotalFailureThreshold();
        if (!FetchStatuses.isActiveJobStatus(fresh.getStatus())) {
            return;
        }
        if (!consecutiveHit && !totalHit) {
            return;
        }
        String stopTrigger = consecutiveHit ? STOP_TRIGGER_CONSECUTIVE : STOP_TRIGGER_TOTAL;
        String firstSummary = summarizeFailure(attemptDao.findFirstFailureByJobUuid(jobUuid), settings);
        String lastSummary = summarizeFailure(failingAttempt, settings);
        if ((lastSummary == null || lastSummary.isBlank()) && errorSummary != null) {
            lastSummary = FetchTextSanitizer.sanitize(errorSummary, settings.getErrorSummaryMaxChars());
        }
        if ((lastSummary == null || lastSummary.isBlank()) && message != null) {
            lastSummary = FetchTextSanitizer.sanitize(message, settings.getErrorSummaryMaxChars());
        }
        requestStopForFailureThresholdInTx(fresh, stopTrigger, consecutive, total, firstSummary, lastSummary,
                settings, failingAttempt, now);
    }

    /**
     * 执行失败阈值停止动作：把批次置为 CANCELLING/FAILURE_THRESHOLD，写批次级事件，
     * 把其余 PENDING 任务条件更新为 CANCELLED、RUNNING 任务条件更新为 CANCELLING，
     * 写 Redis 取消标志 GRACEFUL，并处理等待重试的尝试。
     */
    private void requestStopForFailureThresholdInTx(AdminFetchJob job, String stopTrigger, int consecutive, int total,
                                                    String firstErrorSummary, String lastErrorSummary,
                                                    AdminFetchSettings settings, AdminFetchAttempt failingAttempt,
                                                    OffsetDateTime now) {
        String jobUuid = job.getJobUuid();
        int updated = jobDao.markStoppedByFailureThreshold(jobUuid, stopTrigger, consecutive, total, now, now);
        if (updated != 1) {
            return;
        }
        Map<String, Object> stopPayload = new LinkedHashMap<>();
        stopPayload.put("stopReason", STOP_REASON_FAILURE_THRESHOLD);
        stopPayload.put("stopTrigger", stopTrigger);
        stopPayload.put("consecutiveFailures", consecutive);
        stopPayload.put("totalFailures", total);
        stopPayload.put("firstErrorSummary", firstErrorSummary);
        stopPayload.put("lastErrorSummary", lastErrorSummary);
        stopPayload.put("consecutiveFailureThreshold", settings.getConsecutiveFailureThreshold());
        stopPayload.put("totalFailureThreshold", settings.getTotalFailureThreshold());
        stopPayload.put("failingTaskUuid", failingAttempt != null ? failingAttempt.getTaskUuid() : null);
        stopPayload.put("failingAttemptNo", failingAttempt != null ? failingAttempt.getAttemptNo() : null);
        eventRecorder.record(jobUuid, null, null, FetchTaskEventType.STOPPED_BY_FAILURE_THRESHOLD, stopPayload, null);
        Map<String, Object> jobSc = new LinkedHashMap<>();
        jobSc.put("from", job.getStatus());
        jobSc.put("to", FetchStatuses.CANCELLING);
        jobSc.put("reason", STOP_REASON_FAILURE_THRESHOLD);
        eventRecorder.record(jobUuid, null, null, FetchTaskEventType.STATUS_CHANGED, jobSc, null);

        String stopMessage = "Stopped by failure threshold (consecutive=" + consecutive + ", total=" + total + ")";

        List<AdminFetchTask> pendingTasks = taskDao.listByJobUuidAndStatuses(jobUuid, List.of(FetchStatuses.PENDING));
        if (pendingTasks != null) {
            for (AdminFetchTask pt : pendingTasks) {
                redisStateService.setCancelFlag(pt.getTaskUuid(), FetchRedisStateService.MODE_GRACEFUL);
                int rows = taskDao.updateTerminalStatus(pt.getTaskUuid(), FetchStatuses.CANCELLED,
                        pt.getFetchedItemsCount() != null ? pt.getFetchedItemsCount() : 0,
                        stopMessage, now, now, List.of(FetchStatuses.PENDING));
                if (rows != 1) {
                    continue;
                }
                AdminFetchAttempt latest = attemptDao.getLatestByTaskUuid(pt.getTaskUuid());
                if (latest != null) {
                    if (FetchStatuses.PENDING.equals(latest.getStatus())) {
                        attemptDao.markTerminal(latest.getAttemptUuid(), FetchStatuses.CANCELLED, 0, stopMessage,
                                "NONE", null, null, null, null, null, null, null, null, null, now, now,
                                List.of(FetchStatuses.PENDING));
                    } else if (FetchStatuses.FAILURE.equals(latest.getStatus()) && latest.getNextRetryAt() != null) {
                        attemptDao.clearNextRetryAtIfSet(latest.getAttemptUuid(), now);
                    }
                }
                Map<String, Object> cancelPayload = new LinkedHashMap<>();
                cancelPayload.put("attemptNo", latest != null ? latest.getAttemptNo() : null);
                cancelPayload.put("reason", "failure_threshold_stop");
                cancelPayload.put("stopTrigger", stopTrigger);
                cancelPayload.put("consecutiveFailures", consecutive);
                cancelPayload.put("totalFailures", total);
                eventRecorder.record(jobUuid, pt.getTaskUuid(),
                        latest != null ? latest.getAttemptNo() : null,
                        FetchTaskEventType.CANCELLED, cancelPayload, null);
                Map<String, Object> sc = new LinkedHashMap<>();
                sc.put("from", FetchStatuses.PENDING);
                sc.put("to", FetchStatuses.CANCELLED);
                sc.put("reason", STOP_REASON_FAILURE_THRESHOLD);
                eventRecorder.record(jobUuid, pt.getTaskUuid(),
                        latest != null ? latest.getAttemptNo() : null,
                        FetchTaskEventType.STATUS_CHANGED, sc, null);
                fetchTaskStatusService.updateStatus(pt.getTaskUuid(), pt.getTaskName(), pt.getTaskSubType(), "cancelled", null, stopMessage);
            }
        }

        List<AdminFetchTask> runningTasks = taskDao.listByJobUuidAndStatuses(jobUuid, List.of(FetchStatuses.RUNNING));
        if (runningTasks != null) {
            for (AdminFetchTask rt : runningTasks) {
                redisStateService.setCancelFlag(rt.getTaskUuid(), FetchRedisStateService.MODE_GRACEFUL);
                int rows = taskDao.updateStatusConditional(rt.getTaskUuid(), FetchStatuses.CANCELLING, now,
                        List.of(FetchStatuses.RUNNING));
                if (rows != 1) {
                    continue;
                }
                AdminFetchAttempt latest = attemptDao.getLatestByTaskUuid(rt.getTaskUuid());
                if (latest != null && FetchStatuses.RUNNING.equals(latest.getStatus())) {
                    attemptDao.updateStatusConditional(latest.getAttemptUuid(), FetchStatuses.CANCELLING, now,
                            List.of(FetchStatuses.RUNNING));
                }
                Map<String, Object> sc = new LinkedHashMap<>();
                sc.put("from", FetchStatuses.RUNNING);
                sc.put("to", FetchStatuses.CANCELLING);
                sc.put("reason", STOP_REASON_FAILURE_THRESHOLD);
                eventRecorder.record(jobUuid, rt.getTaskUuid(),
                        latest != null ? latest.getAttemptNo() : null,
                        FetchTaskEventType.STATUS_CHANGED, sc, null);
                fetchTaskStatusService.updateStatus(rt.getTaskUuid(), rt.getTaskName(), rt.getTaskSubType(), "cancelling", null, stopMessage);
            }
        }
    }

    private String summarizeFailure(AdminFetchAttempt attempt, AdminFetchSettings settings) {
        if (attempt == null) {
            return null;
        }
        String summary = attempt.getErrorSummary();
        if (summary != null && !summary.isBlank()) {
            return FetchTextSanitizer.sanitize(summary, settings.getErrorSummaryMaxChars());
        }
        String message = attempt.getMessage();
        if (message != null && !message.isBlank()) {
            return FetchTextSanitizer.sanitize(message, settings.getErrorSummaryMaxChars());
        }
        return null;
    }

    // ==================== 取消（§4.4.1） ====================

    /**
     * 取消批次：首次取消（GRACEFUL/FORCE）、CANCELLING 下升级 FORCE、终态幂等或 409。
     *
     * @param jobUuid 批次标识
     * @param body    可选请求体 {mode, reason}
     * @param actor   管理员登录名
     */
    public Map<String, Object> cancelJob(String jobUuid, Map<String, Object> body, String actor) {
        String rawMode = body == null || body.get("mode") == null ? null : String.valueOf(body.get("mode")).trim();
        String mode = (rawMode == null || rawMode.isEmpty()) ? FetchRedisStateService.MODE_GRACEFUL : rawMode.toUpperCase(Locale.ROOT);
        if (!FetchRedisStateService.MODE_GRACEFUL.equals(mode) && !FetchRedisStateService.MODE_FORCE.equals(mode)) {
            throw FetchApiException.badRequest("INVALID_PARAM", "取消模式 mode 只能是 GRACEFUL 或 FORCE");
        }
        Object reasonRaw = body == null ? null : body.get("reason");
        String reason = reasonRaw == null ? null : String.valueOf(reasonRaw);
        if (reason != null && reason.length() > 256) {
            throw FetchApiException.badRequest("INVALID_PARAM", "取消原因 reason 不能超过 256 个字符");
        }
        final String finalMode = mode;
        final String finalReason = reason;
        return txTemplate.execute(status -> cancelJobInTx(jobUuid, finalMode, finalReason, actor));
    }

    private Map<String, Object> cancelJobInTx(String jobUuid, String mode, String reason, String actor) {
        OffsetDateTime now = OffsetDateTime.now();
        AdminFetchJob job = jobDao.getByJobUuidForUpdate(jobUuid);
        if (job == null) {
            throw FetchApiException.badRequest("JOB_NOT_FOUND", "Job not found");
        }
        String status = job.getStatus();
        if (FetchStatuses.CANCELLED.equals(status)) {
            Map<String, Object> res = new LinkedHashMap<>();
            res.put("jobUuid", jobUuid);
            res.put("status", FetchStatuses.CANCELLED);
            res.put("cancelledTasks", 0);
            res.put("cancellableTasks", 0);
            res.put("mode", job.getCancelMode() != null ? job.getCancelMode() : mode);
            return res;
        }
        if (FetchStatuses.isTerminalJobStatus(status)) {
            throw FetchApiException.conflict("INVALID_STATUS_TRANSITION", "批次已结束，不能取消");
        }
        String safeReason = reason != null && !reason.isBlank() ? FetchTextSanitizer.sanitize(reason, 256) : null;

        if (FetchStatuses.CANCELLING.equals(status)) {
            String existingMode = job.getCancelMode() != null ? job.getCancelMode() : FetchRedisStateService.MODE_GRACEFUL;
            if (FetchRedisStateService.MODE_FORCE.equals(mode) && !FetchRedisStateService.MODE_FORCE.equals(existingMode)) {
                jobDao.updateCancelMode(jobUuid, FetchRedisStateService.MODE_FORCE, now);
                List<AdminFetchTask> eligible = taskDao.listByJobUuidAndStatuses(jobUuid, FetchStatuses.NON_TERMINAL);
                int cancelled = 0;
                if (eligible != null) {
                    for (AdminFetchTask task : eligible) {
                        redisStateService.setCancelFlag(task.getTaskUuid(), FetchRedisStateService.MODE_FORCE);
                        if (FetchStatuses.PENDING.equals(task.getStatus())) {
                            if (cancelPendingTaskInTx(task, FetchRedisStateService.MODE_FORCE, defaultCancelMessage(safeReason, false), actor, now)) {
                                cancelled++;
                            }
                        } else if (FetchStatuses.RUNNING.equals(task.getStatus())) {
                            if (forceCancelRunningTaskInTx(task, safeReason, actor, now)) {
                                cancelled++;
                            }
                        }
                    }
                }
                Map<String, Object> auditDetail = new LinkedHashMap<>();
                auditDetail.put("mode", FetchRedisStateService.MODE_FORCE);
                auditDetail.put("upgraded", true);
                auditDetail.put("reason", safeReason);
                auditDetail.put("cancelledTasks", cancelled);
                auditRecorder.record(FetchAuditRecorder.ACTION_FETCH_JOB_CANCEL, FetchAuditRecorder.TARGET_FETCH_JOB,
                        jobUuid, actor, auditDetail);
                Map<String, Object> res = new LinkedHashMap<>();
                res.put("jobUuid", jobUuid);
                res.put("status", FetchStatuses.CANCELLING);
                res.put("cancelledTasks", cancelled);
                res.put("cancellableTasks", cancelled);
                res.put("mode", FetchRedisStateService.MODE_FORCE);
                return res;
            }
            Map<String, Object> res = new LinkedHashMap<>();
            res.put("jobUuid", jobUuid);
            res.put("status", FetchStatuses.CANCELLING);
            res.put("cancelledTasks", 0);
            res.put("cancellableTasks", 0);
            res.put("mode", existingMode);
            return res;
        }

        // PENDING / RUNNING：首次取消
        String oldStatus = status;
        int requested = jobDao.requestCancel(jobUuid, mode, actor, now, now);
        if (requested != 1) {
            throw FetchApiException.conflict("INVALID_STATUS_TRANSITION", "批次状态已变化，请刷新后重试");
        }
        Map<String, Object> jobSc = new LinkedHashMap<>();
        jobSc.put("from", oldStatus);
        jobSc.put("to", FetchStatuses.CANCELLING);
        jobSc.put("mode", mode);
        jobSc.put("reason", safeReason);
        jobSc.put("actor", actor);
        eventRecorder.record(jobUuid, null, null, FetchTaskEventType.STATUS_CHANGED, jobSc, null);

        List<AdminFetchTask> eligible = taskDao.listByJobUuidAndStatuses(jobUuid, FetchStatuses.NON_TERMINAL);
        int cancellable = eligible == null ? 0 : eligible.size();
        int cancelledTasks = 0;
        if (eligible != null) {
            for (AdminFetchTask task : eligible) {
                redisStateService.setCancelFlag(task.getTaskUuid(), mode);
            }
            for (AdminFetchTask task : eligible) {
                if (FetchStatuses.PENDING.equals(task.getStatus())) {
                    if (cancelPendingTaskInTx(task, mode, defaultCancelMessage(safeReason, false), actor, now)) {
                        cancelledTasks++;
                    }
                } else if (FetchStatuses.RUNNING.equals(task.getStatus())) {
                    if (FetchRedisStateService.MODE_FORCE.equals(mode)) {
                        if (forceCancelRunningTaskInTx(task, safeReason, actor, now)) {
                            cancelledTasks++;
                        }
                    } else {
                        if (gracefulCancelRunningTaskInTx(task, actor, now)) {
                            cancelledTasks++;
                        }
                    }
                }
                // CANCELLING 任务：只写取消标志，不重复改状态/写事件
            }
        }

        Map<String, Object> auditDetail = new LinkedHashMap<>();
        auditDetail.put("mode", mode);
        auditDetail.put("reason", safeReason);
        auditDetail.put("oldStatus", oldStatus);
        auditDetail.put("cancelledTasks", cancelledTasks);
        auditDetail.put("cancellableTasks", cancellable);
        auditRecorder.record(FetchAuditRecorder.ACTION_FETCH_JOB_CANCEL, FetchAuditRecorder.TARGET_FETCH_JOB,
                jobUuid, actor, auditDetail);

        Map<String, Object> res = new LinkedHashMap<>();
        res.put("jobUuid", jobUuid);
        res.put("status", FetchStatuses.CANCELLING);
        res.put("cancelledTasks", cancelledTasks);
        res.put("cancellableTasks", cancellable);
        res.put("mode", mode);
        return res;
    }

    private String defaultCancelMessage(String safeReason, boolean force) {
        if (safeReason != null && !safeReason.isBlank()) {
            return safeReason;
        }
        return force ? "Force cancelled by admin" : "Cancelled by admin";
    }

    private boolean cancelPendingTaskInTx(AdminFetchTask task, String mode, String message, String actor, OffsetDateTime now) {
        String jobUuid = task.getJobUuid();
        int rows = taskDao.updateTerminalStatus(task.getTaskUuid(), FetchStatuses.CANCELLED,
                task.getFetchedItemsCount() != null ? task.getFetchedItemsCount() : 0,
                message, now, now, List.of(FetchStatuses.PENDING));
        if (rows != 1) {
            return false;
        }
        AdminFetchAttempt latest = attemptDao.getLatestByTaskUuid(task.getTaskUuid());
        Integer attemptNo = null;
        if (latest != null) {
            attemptNo = latest.getAttemptNo();
            if (FetchStatuses.PENDING.equals(latest.getStatus())) {
                attemptDao.markTerminal(latest.getAttemptUuid(), FetchStatuses.CANCELLED, 0, message, "NONE",
                        null, null, null, null, null, null, null, null, null, now, now,
                        List.of(FetchStatuses.PENDING));
            } else if (FetchStatuses.FAILURE.equals(latest.getStatus()) && latest.getNextRetryAt() != null) {
                attemptDao.clearNextRetryAtIfSet(latest.getAttemptUuid(), now);
            }
        }
        Map<String, Object> cancelPayload = new LinkedHashMap<>();
        cancelPayload.put("attemptNo", attemptNo);
        cancelPayload.put("mode", mode);
        cancelPayload.put("message", message);
        eventRecorder.record(jobUuid, task.getTaskUuid(), attemptNo, FetchTaskEventType.CANCELLED, cancelPayload, actor);
        Map<String, Object> sc = new LinkedHashMap<>();
        sc.put("from", FetchStatuses.PENDING);
        sc.put("to", FetchStatuses.CANCELLED);
        eventRecorder.record(jobUuid, task.getTaskUuid(), attemptNo, FetchTaskEventType.STATUS_CHANGED, sc, actor);
        fetchTaskStatusService.updateStatus(task.getTaskUuid(), task.getTaskName(), task.getTaskSubType(), "cancelled", null, message);
        return true;
    }

    private boolean gracefulCancelRunningTaskInTx(AdminFetchTask task, String actor, OffsetDateTime now) {
        String jobUuid = task.getJobUuid();
        int rows = taskDao.updateStatusConditional(task.getTaskUuid(), FetchStatuses.CANCELLING, now,
                List.of(FetchStatuses.RUNNING));
        if (rows != 1) {
            return false;
        }
        AdminFetchAttempt latest = attemptDao.getLatestByTaskUuid(task.getTaskUuid());
        Integer attemptNo = latest != null ? latest.getAttemptNo() : null;
        if (latest != null && FetchStatuses.RUNNING.equals(latest.getStatus())) {
            attemptDao.updateStatusConditional(latest.getAttemptUuid(), FetchStatuses.CANCELLING, now,
                    List.of(FetchStatuses.RUNNING));
        }
        Map<String, Object> sc = new LinkedHashMap<>();
        sc.put("from", FetchStatuses.RUNNING);
        sc.put("to", FetchStatuses.CANCELLING);
        sc.put("mode", FetchRedisStateService.MODE_GRACEFUL);
        sc.put("actor", actor);
        eventRecorder.record(jobUuid, task.getTaskUuid(), attemptNo, FetchTaskEventType.STATUS_CHANGED, sc, actor);
        fetchTaskStatusService.updateStatus(task.getTaskUuid(), task.getTaskName(), task.getTaskSubType(), "cancelling", null, null);
        return true;
    }

    private boolean forceCancelRunningTaskInTx(AdminFetchTask task, String safeReason, String actor, OffsetDateTime now) {
        String jobUuid = task.getJobUuid();
        String oldStatus = task.getStatus();
        String message = defaultCancelMessage(safeReason, true);
        int fetchedForTask = task.getFetchedItemsCount() != null ? task.getFetchedItemsCount() : 0;
        int rows = taskDao.updateTerminalStatus(task.getTaskUuid(), FetchStatuses.CANCELLED, fetchedForTask,
                message, now, now, List.of(FetchStatuses.RUNNING, FetchStatuses.CANCELLING));
        if (rows != 1) {
            return false;
        }
        AdminFetchAttempt latest = attemptDao.getLatestByTaskUuid(task.getTaskUuid());
        Integer attemptNo = latest != null ? latest.getAttemptNo() : null;
        if (latest != null && (FetchStatuses.PENDING.equals(latest.getStatus())
                || FetchStatuses.RUNNING.equals(latest.getStatus())
                || FetchStatuses.CANCELLING.equals(latest.getStatus()))) {
            int attemptFetched = latest.getFetchedItemsCount() != null ? latest.getFetchedItemsCount() : fetchedForTask;
            String completion = attemptFetched > 0 ? "PARTIAL" : "NONE";
            attemptDao.markTerminal(latest.getAttemptUuid(), FetchStatuses.CANCELLED, attemptFetched, message, completion,
                    null, null, null, null, null, null, null, null, null, now, now, FetchStatuses.NON_TERMINAL);
        }
        redisStateService.deleteLease(task.getTaskUuid());
        Map<String, Object> cancelPayload = new LinkedHashMap<>();
        cancelPayload.put("attemptNo", attemptNo);
        cancelPayload.put("mode", FetchRedisStateService.MODE_FORCE);
        cancelPayload.put("reason", safeReason);
        eventRecorder.record(jobUuid, task.getTaskUuid(), attemptNo, FetchTaskEventType.CANCELLED, cancelPayload, actor);
        Map<String, Object> sc = new LinkedHashMap<>();
        sc.put("from", oldStatus);
        sc.put("to", FetchStatuses.CANCELLED);
        sc.put("mode", FetchRedisStateService.MODE_FORCE);
        eventRecorder.record(jobUuid, task.getTaskUuid(), attemptNo, FetchTaskEventType.STATUS_CHANGED, sc, actor);
        fetchTaskStatusService.updateStatus(task.getTaskUuid(), task.getTaskName(), task.getTaskSubType(), "cancelled", null, message);
        return true;
    }

    // ==================== 人工重试（§4.5） ====================

    /**
     * 旧 v1 批量重试端点 {@code POST /admin/fetch-tasks:retry}：
     * 对每条任务在同一 task_uuid 下创建新尝试（不再新建任务行）。
     */
    public List<Map<String, Object>> retryTasks(List<String> taskUuids, String operator) {
        List<Map<String, Object>> results = new ArrayList<>();
        if (taskUuids == null) {
            return results;
        }
        for (String sourceTaskUuid : taskUuids) {
            try {
                RetryOutcome outcome = retryOneTask(sourceTaskUuid, operator, FetchAuditRecorder.ACTION_FETCH_TASK_RETRY);
                results.add(outcome.result());
            } catch (Exception e) {
                log.error("人工重试任务异常 sourceTaskUuid={}", sourceTaskUuid, e);
                results.add(retryErrorResult(sourceTaskUuid, "retry failed: " + e.getMessage()));
            }
        }
        return results;
    }

    /**
     * 批次失败任务重试端点 {@code POST /admin/fetch-jobs/{jobUuid}:retry-failures}。
     */
    public Map<String, Object> retryJobFailures(String jobUuid, String operator) {
        AdminFetchJob job = jobDao.getByJobUuid(jobUuid);
        if (job == null) {
            throw FetchApiException.badRequest("JOB_NOT_FOUND", "Job not found");
        }
        List<String> failureUuids = taskDao.listFailureTaskUuidsByJobUuid(jobUuid);
        List<Map<String, Object>> results = new ArrayList<>();
        if (failureUuids == null || failureUuids.isEmpty()) {
            Map<String, Object> res = new LinkedHashMap<>();
            res.put("jobUuid", jobUuid);
            res.put("retriedCount", 0);
            res.put("results", results);
            res.put("message", "No failed tasks to retry");
            return res;
        }
        for (String sourceUuid : failureUuids) {
            try {
                RetryOutcome outcome = retryOneTask(sourceUuid, operator, FetchAuditRecorder.ACTION_FETCH_JOB_RETRY_FAILURES);
                results.add(outcome.result());
            } catch (Exception e) {
                log.error("重试批次失败任务异常 jobUuid={} sourceTaskUuid={}", jobUuid, sourceUuid, e);
                results.add(retryErrorResult(sourceUuid, "retry failed: " + e.getMessage()));
            }
        }
        long retriedCount = results.stream().filter(m -> Boolean.TRUE.equals(m.get("success"))).count();
        Map<String, Object> res = new LinkedHashMap<>();
        res.put("jobUuid", jobUuid);
        res.put("retriedCount", retriedCount);
        res.put("results", results);
        return res;
    }

    private Map<String, Object> retryErrorResult(String sourceTaskUuid, String message) {
        Map<String, Object> r = new LinkedHashMap<>();
        r.put("sourceTaskUuid", sourceTaskUuid);
        r.put("newTaskUuid", sourceTaskUuid);
        r.put("newAttemptUuid", "");
        r.put("success", false);
        r.put("message", message);
        return r;
    }

    /**
     * 对单条任务做人工重试：事务内锁批次→锁任务，按状态决定拒绝/幂等/创建新尝试；
     * 事务提交后清除旧取消标志并异步派发新尝试。
     */
    private RetryOutcome retryOneTask(String sourceTaskUuid, String operator, String auditAction) {
        if (sourceTaskUuid == null || sourceTaskUuid.isBlank()) {
            return new RetryOutcome(retryErrorResult(sourceTaskUuid, "source task not found"), false, null, null);
        }
        RetryOutcome outcome;
        try {
            outcome = txTemplate.execute(status -> retryOneTaskInTx(sourceTaskUuid, operator, auditAction));
        } catch (Exception e) {
            log.error("人工重试事务异常 sourceTaskUuid={}", sourceTaskUuid, e);
            return new RetryOutcome(retryErrorResult(sourceTaskUuid, "retry failed: " + e.getMessage()), false, null, null);
        }
        if (outcome == null) {
            return new RetryOutcome(retryErrorResult(sourceTaskUuid, "retry failed"), false, null, null);
        }
        if (outcome.created()) {
            // 清除此前取消/阈值停止/强制取消遗留的取消标志，避免执行侧一启动就取消
            redisStateService.deleteCancelFlag(sourceTaskUuid);
            enqueueExistingAttemptAsync(outcome.attemptUuid(), "manual_retry");
        }
        return outcome;
    }

    private RetryOutcome retryOneTaskInTx(String sourceTaskUuid, String operator, String auditAction) {
        OffsetDateTime now = OffsetDateTime.now();
        AdminFetchTask snapshot = taskDao.getByTaskUuid(sourceTaskUuid);
        if (snapshot == null) {
            return rejectedRetry(sourceTaskUuid, "source task not found");
        }
        String jobUuid = snapshot.getJobUuid();
        AdminFetchJob job = null;
        if (jobUuid != null) {
            job = jobDao.getByJobUuidForUpdate(jobUuid);
            if (job == null) {
                return rejectedRetry(sourceTaskUuid, "job not found");
            }
            if (FetchStatuses.CANCELLING.equals(job.getStatus())) {
                return rejectedRetry(sourceTaskUuid, "批次正在取消中，不能重试任务");
            }
        }
        AdminFetchTask task = taskDao.getByTaskUuidForUpdate(sourceTaskUuid);
        if (task == null) {
            return rejectedRetry(sourceTaskUuid, "source task not found");
        }
        String status = task.getStatus();
        if (FetchStatuses.SUCCESS.equals(status)) {
            return rejectedRetry(sourceTaskUuid, "task already succeeded, no retry needed");
        }
        if (FetchStatuses.RUNNING.equals(status) || FetchStatuses.CANCELLING.equals(status)) {
            return rejectedRetry(sourceTaskUuid, "任务仍在运行，请等待结束或先取消");
        }
        if (FetchStatuses.PENDING.equals(status)) {
            List<AdminFetchAttempt> active = attemptDao.listActiveByTaskUuid(sourceTaskUuid);
            if (active != null) {
                for (AdminFetchAttempt a : active) {
                    if (FetchStatuses.PENDING.equals(a.getStatus()) || FetchStatuses.RUNNING.equals(a.getStatus())) {
                        return idempotentRetry(sourceTaskUuid, a.getAttemptUuid(), "retry already in progress");
                    }
                }
            }
            AdminFetchAttempt latest = attemptDao.getLatestByTaskUuid(sourceTaskUuid);
            if (latest != null && FetchStatuses.FAILURE.equals(latest.getStatus()) && latest.getNextRetryAt() != null) {
                return idempotentRetry(sourceTaskUuid, latest.getAttemptUuid(), "retry already in progress");
            }
            return rejectedRetry(sourceTaskUuid, "任务当前为等待中状态，无法发起重试");
        }
        if (!FetchStatuses.RETRYABLE_TASK_STATUSES.contains(status)) {
            return rejectedRetry(sourceTaskUuid, "当前状态不允许重试: " + status);
        }

        String jobStatusBefore = job != null ? job.getStatus() : null;
        if (job != null && FetchStatuses.isTerminalJobStatus(jobStatusBefore)) {
            // 待确认设计点（impl-contract.md §4.5 与 §9）：人工重试终态批次的失败任务时，把批次恢复为 RUNNING，
            // 清空 finished_at 与 stop/cancel 字段，让计数刷新重新生效；若后续裁定不允许，删掉这一段即可。
            int reactivated = jobDao.reactivateJob(jobUuid, now);
            if (reactivated == 1) {
                Map<String, Object> jobSc = new LinkedHashMap<>();
                jobSc.put("from", jobStatusBefore);
                jobSc.put("to", FetchStatuses.RUNNING);
                jobSc.put("reason", "manual_retry");
                jobSc.put("actor", operator);
                eventRecorder.record(jobUuid, null, null, FetchTaskEventType.STATUS_CHANGED, jobSc, operator);
                job.setStatus(FetchStatuses.RUNNING);
            } else {
                log.warn("人工重试恢复终态批次为 RUNNING 影响 0 行 jobUuid={} status={}", jobUuid, jobStatusBefore);
            }
        }

        Integer maxNo = attemptDao.maxAttemptNoByTaskUuid(sourceTaskUuid);
        int nextNo = (maxNo == null ? 0 : maxNo) + 1;
        String attemptUuid = UUID.randomUUID().toString();

        int taskRows = taskDao.updateStatusConditional(sourceTaskUuid, FetchStatuses.PENDING, now, List.of(status));
        if (taskRows != 1) {
            return rejectedRetry(sourceTaskUuid, "任务状态已变化，重试失败");
        }
        AdminFetchAttempt attempt = new AdminFetchAttempt();
        attempt.setAttemptUuid(attemptUuid);
        attempt.setTaskUuid(sourceTaskUuid);
        attempt.setJobUuid(jobUuid);
        attempt.setAttemptNo(nextNo);
        attempt.setStatus(FetchStatuses.PENDING);
        attempt.setSuspectDefinition(false);
        attempt.setCreatedAt(now);
        attempt.setUpdatedAt(now);
        attemptDao.insert(attempt);

        Map<String, Object> sc = new LinkedHashMap<>();
        sc.put("from", status);
        sc.put("to", FetchStatuses.PENDING);
        sc.put("reason", "manual_retry");
        sc.put("attemptNo", nextNo);
        sc.put("attemptUuid", attemptUuid);
        eventRecorder.record(jobUuid, sourceTaskUuid, nextNo, FetchTaskEventType.STATUS_CHANGED, sc, operator);

        Map<String, Object> auditDetail = new LinkedHashMap<>();
        auditDetail.put("jobUuid", jobUuid);
        auditDetail.put("previousStatus", status);
        auditDetail.put("attemptNo", nextNo);
        auditDetail.put("attemptUuid", attemptUuid);
        auditRecorder.record(auditAction, FetchAuditRecorder.TARGET_FETCH_TASK, sourceTaskUuid, operator, auditDetail);

        if (job != null) {
            counterService.refreshJobCountersInTx(jobUuid);
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("sourceTaskUuid", sourceTaskUuid);
        result.put("newTaskUuid", sourceTaskUuid);
        result.put("newAttemptUuid", attemptUuid);
        result.put("success", true);
        result.put("message", "retry created");
        return new RetryOutcome(result, true, attemptUuid, jobUuid);
    }

    private RetryOutcome rejectedRetry(String sourceTaskUuid, String message) {
        return new RetryOutcome(retryErrorResult(sourceTaskUuid, message), false, null, null);
    }

    private RetryOutcome idempotentRetry(String sourceTaskUuid, String existingAttemptUuid, String message) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("sourceTaskUuid", sourceTaskUuid);
        result.put("newTaskUuid", sourceTaskUuid);
        result.put("newAttemptUuid", existingAttemptUuid);
        result.put("success", true);
        result.put("message", message);
        return new RetryOutcome(result, false, existingAttemptUuid, null);
    }

    /** 把已经创建好的 PENDING 尝试异步派发（人工重试、补偿等使用）。 */
    public void enqueueExistingAttemptAsync(String attemptUuid, String trigger) {
        Runnable runnable = () -> {
            try {
                executeExistingAttempt(attemptUuid, trigger);
            } catch (Exception e) {
                log.error("异步执行已创建尝试失败 attemptUuid={}", attemptUuid, e);
            }
        };
        fetchJobDispatchExecutor.execute(runnable);
    }

    private void executeExistingAttempt(String attemptUuid, String trigger) {
        AdminFetchAttempt attempt = attemptDao.getByAttemptUuid(attemptUuid);
        if (attempt == null || !FetchStatuses.PENDING.equals(attempt.getStatus())) {
            return;
        }
        AdminFetchTask task = taskDao.getByTaskUuid(attempt.getTaskUuid());
        if (task == null) {
            log.warn("尝试对应任务不存在，无法派发 attemptUuid={} taskUuid={}", attemptUuid, attempt.getTaskUuid());
            return;
        }
        AdminFetchJob job = null;
        String jobUuid = attempt.getJobUuid() != null ? attempt.getJobUuid() : task.getJobUuid();
        if (jobUuid != null) {
            job = jobDao.getByJobUuid(jobUuid);
            if (job == null || !FetchStatuses.isActiveJobStatus(job.getStatus())) {
                log.info("批次非活跃，放弃派发已创建尝试 attemptUuid={} jobUuid={}", attemptUuid, jobUuid);
                return;
            }
        }
        executeClaimedAttempt(new ClaimedAttempt(attempt, task, job), trigger);
    }

    // ==================== 删除级联 ====================

    /**
     * 删除批次：事务内级联删除尝试、事件、任务、批次；提交后删除各任务 Redis 租约与取消标志。
     */
    public void deleteJob(String jobUuid, String operator) {
        if (jobUuid == null || jobUuid.isBlank()) {
            throw FetchApiException.badRequest("INVALID_PARAM", "jobUuid is required");
        }
        List<String> taskUuids = txTemplate.execute(status -> {
            AdminFetchJob job = jobDao.getByJobUuidForUpdate(jobUuid);
            if (job == null) {
                throw FetchApiException.badRequest("JOB_NOT_FOUND", "Job not found");
            }
            List<AdminFetchTask> tasks = taskDao.listByJobUuid(jobUuid, 100000, 0);
            List<String> uuids = new ArrayList<>();
            if (tasks != null) {
                for (AdminFetchTask t : tasks) {
                    if (t.getTaskUuid() != null) {
                        uuids.add(t.getTaskUuid());
                    }
                }
            }
            attemptDao.deleteByJobUuid(jobUuid);
            eventDao.deleteByJobUuid(jobUuid);
            taskDao.deleteByJobUuid(jobUuid);
            jobDao.deleteByJobUuid(jobUuid);
            Map<String, Object> detail = new LinkedHashMap<>();
            detail.put("taskCount", uuids.size());
            auditRecorder.record(FetchAuditRecorder.ACTION_FETCH_JOB_DELETE, FetchAuditRecorder.TARGET_FETCH_JOB,
                    jobUuid, operator, detail);
            return uuids;
        });
        if (taskUuids != null) {
            for (String taskUuid : taskUuids) {
                redisStateService.deleteLease(taskUuid);
                redisStateService.deleteCancelFlag(taskUuid);
            }
        }
    }

    // ==================== 后台扫描：到期重试（FetchAttemptRetryJob） ====================

    /**
     * 扫描到期的自动重试：抢占 next_retry_at（清空），确认任务与批次仍可重试后按派发流程创建新尝试并入队。
     */
    public void runDueRetries() {
        OffsetDateTime now = OffsetDateTime.now();
        List<AdminFetchAttempt> due;
        try {
            due = attemptDao.listDueRetries(now, RETRY_SCAN_LIMIT);
        } catch (Exception e) {
            log.error("查询到期重试尝试失败", e);
            return;
        }
        if (due == null || due.isEmpty()) {
            return;
        }
        for (AdminFetchAttempt attempt : due) {
            try {
                if (attempt == null || attempt.getAttemptUuid() == null || attempt.getTaskUuid() == null) {
                    continue;
                }
                if (redisStateService.getCancelFlag(attempt.getTaskUuid()) != null) {
                    // 已有取消标志：任务不应再重试；清掉重试标记即可（任务状态由取消流程负责）
                    attemptDao.clearNextRetryAtIfSet(attempt.getAttemptUuid(), now);
                    continue;
                }
                AdminFetchTask task = taskDao.getByTaskUuid(attempt.getTaskUuid());
                if (task == null || !FetchStatuses.PENDING.equals(task.getStatus())) {
                    attemptDao.clearNextRetryAtIfSet(attempt.getAttemptUuid(), now);
                    continue;
                }
                if (task.getJobUuid() != null) {
                    AdminFetchJob job = jobDao.getByJobUuid(task.getJobUuid());
                    if (job == null || !FetchStatuses.isActiveJobStatus(job.getStatus())) {
                        attemptDao.clearNextRetryAtIfSet(attempt.getAttemptUuid(), now);
                        continue;
                    }
                }
                int claimed = attemptDao.clearNextRetryAtIfSet(attempt.getAttemptUuid(), now);
                if (claimed != 1) {
                    continue;
                }
                dispatchCandidateTask(task.getJobUuid(), task.getTaskUuid(), "retry");
            } catch (Exception e) {
                log.error("处理到期重试异常 attemptUuid={}", attempt.getAttemptUuid(), e);
            }
        }
    }

    // ==================== 后台扫描：PENDING 补偿派发（FetchLeaseRecoveryJob） ====================

    /**
     * 活跃批次（PENDING/RUNNING）下仍为 PENDING、且没有任何活跃尝试、也不在等待重试的任务，补做派发。
     */
    public void runPendingCompensationScan() {
        List<AdminFetchJob> jobs;
        try {
            jobs = jobDao.listByStatuses(FetchStatuses.ACTIVE_JOB_STATUSES, RECOVERY_JOB_SCAN_LIMIT);
        } catch (Exception e) {
            log.error("查询活跃批次失败", e);
            return;
        }
        if (jobs == null || jobs.isEmpty()) {
            return;
        }
        for (AdminFetchJob job : jobs) {
            String jobUuid = job.getJobUuid();
            try {
                long afterId = 0;
                while (true) {
                    List<AdminFetchTask> pending = taskDao.listPendingByJobUuidAfterId(jobUuid, afterId, DISPATCH_BATCH_SIZE);
                    if (pending == null || pending.isEmpty()) {
                        break;
                    }
                    for (AdminFetchTask task : pending) {
                        if (task.getId() != null) {
                            afterId = Math.max(afterId, task.getId());
                        }
                        if (redisStateService.getCancelFlag(task.getTaskUuid()) != null) {
                            continue;
                        }
                        List<AdminFetchAttempt> active = attemptDao.listActiveByTaskUuid(task.getTaskUuid());
                        if (active != null && !active.isEmpty()) {
                            continue;
                        }
                        AdminFetchAttempt latest = attemptDao.getLatestByTaskUuid(task.getTaskUuid());
                        if (latest != null && FetchStatuses.FAILURE.equals(latest.getStatus())
                                && latest.getNextRetryAt() != null) {
                            // 等待自动重试（未到期或已到期）由 RetryJob 负责，避免抢跑
                            continue;
                        }
                        dispatchCandidateTask(jobUuid, task.getTaskUuid(), "pending_compensation");
                    }
                }
            } catch (Exception e) {
                log.error("PENDING 补偿派发异常 jobUuid={}", jobUuid, e);
            }
        }
    }

    // ==================== 后台扫描：租约过期 / PENDING 超时 / CANCELLING 收尾（FetchLeaseRecoveryJob） ====================

    /**
     * 租约恢复扫描总入口：先扫派发超时（PENDING 超时），再扫租约过期（RUNNING/CANCELLING），
     * 最后对 CANCELLING 批次做计数收尾。
     */
    public void runLeaseRecoveryScan() {
        scanStalePendingAttempts();
        scanStaleRunningLeases();
        convergeCancellingJobs();
    }

    private void scanStalePendingAttempts() {
        OffsetDateTime now = OffsetDateTime.now();
        int ttl = Math.max(1, adminFetchConfig.current().getLeaseTtlSeconds());
        OffsetDateTime cutoff = now.minusSeconds(ttl);
        List<AdminFetchAttempt> stale;
        try {
            stale = attemptDao.listStalePending(cutoff, RECOVERY_SCAN_LIMIT);
        } catch (Exception e) {
            log.error("查询派发超时的 PENDING 尝试失败", e);
            return;
        }
        if (stale == null || stale.isEmpty()) {
            return;
        }
        for (AdminFetchAttempt attempt : stale) {
            try {
                AdminFetchTask taskSnapshot = taskDao.getByTaskUuid(attempt.getTaskUuid());
                String jobUuid = attempt.getJobUuid() != null ? attempt.getJobUuid()
                        : (taskSnapshot != null ? taskSnapshot.getJobUuid() : null);
                String outcome = txTemplate.execute(status -> {
                    OffsetDateTime nowTx = OffsetDateTime.now();
                    AdminFetchJob job = jobUuid != null ? jobDao.getByJobUuidForUpdate(jobUuid) : null;
                    AdminFetchTask task = taskDao.getByTaskUuidForUpdate(attempt.getTaskUuid());
                    String taskStatusBefore = task != null ? task.getStatus() : null;
                    String summary = "执行程序未确认开始（派发超时）";
                    int rows = attemptDao.markTerminal(attempt.getAttemptUuid(), FetchStatuses.FAILURE, null, summary,
                            "NONE", FetchErrorCategory.TRANSIENT_ERROR.name(), summary, null, null, null, null, null,
                            nowTx, false, nowTx, nowTx, List.of(FetchStatuses.PENDING));
                    if (rows != 1) {
                        log.info("迟到/重复的派发超时：尝试已不在 PENDING，跳过 attemptUuid={}", attempt.getAttemptUuid());
                        return null;
                    }
                    eventRecorder.record(jobUuid, attempt.getTaskUuid(), attempt.getAttemptNo(),
                            FetchTaskEventType.HEARTBEAT_TIMEOUT, heartbeatTimeoutPayload(attempt, "PENDING_TIMEOUT", null, null), null);
                    if (task == null) {
                        return null;
                    }
                    if (FetchStatuses.CANCELLING.equals(taskStatusBefore)) {
                        int tr = taskDao.updateTerminalStatus(task.getTaskUuid(), FetchStatuses.CANCELLED,
                                task.getFetchedItemsCount() != null ? task.getFetchedItemsCount() : 0,
                                "Cancelled", nowTx, nowTx, FetchStatuses.NON_TERMINAL);
                        if (tr != 1) {
                            return null;
                        }
                        Map<String, Object> cancelPayload = new LinkedHashMap<>();
                        cancelPayload.put("attemptNo", attempt.getAttemptNo());
                        cancelPayload.put("reason", "pending_timeout_during_cancelling");
                        eventRecorder.record(jobUuid, task.getTaskUuid(), attempt.getAttemptNo(), FetchTaskEventType.CANCELLED, cancelPayload, null);
                        Map<String, Object> sc = new LinkedHashMap<>();
                        sc.put("from", FetchStatuses.CANCELLING);
                        sc.put("to", FetchStatuses.CANCELLED);
                        eventRecorder.record(jobUuid, task.getTaskUuid(), attempt.getAttemptNo(), FetchTaskEventType.STATUS_CHANGED, sc, null);
                        if (jobUuid != null) {
                            counterService.refreshJobCountersInTx(jobUuid);
                        }
                        return FetchStatuses.CANCELLED;
                    }
                    if (!FetchStatuses.PENDING.equals(taskStatusBefore) && !FetchStatuses.RUNNING.equals(taskStatusBefore)) {
                        return null;
                    }
                    return applyFailureOutcomeInTx(job, task, attempt, FetchStatuses.FAILURE,
                            FetchErrorCategory.TRANSIENT_ERROR.name(), summary, summary, null,
                            taskStatusBefore, null, true, "pending_timeout", nowTx);
                });
                if (outcome != null) {
                    fetchTaskStatusService.updateStatus(attempt.getTaskUuid(),
                            taskSnapshot != null ? taskSnapshot.getTaskName() : null,
                            taskSnapshot != null ? taskSnapshot.getTaskSubType() : null,
                            FetchStatuses.toInMemoryStatus(outcome), null, "执行程序未确认开始（派发超时）");
                }
            } catch (Exception e) {
                log.error("处理派发超时尝试异常 attemptUuid={}", attempt.getAttemptUuid(), e);
            }
        }
    }

    private void scanStaleRunningLeases() {
        OffsetDateTime now = OffsetDateTime.now();
        int ttl = Math.max(1, adminFetchConfig.current().getLeaseTtlSeconds());
        OffsetDateTime cutoff = now.minusSeconds(ttl);
        List<AdminFetchAttempt> stale;
        try {
            stale = attemptDao.listStaleRunning(cutoff, RECOVERY_SCAN_LIMIT);
        } catch (Exception e) {
            log.error("查询租约可能过期的运行中尝试失败", e);
            return;
        }
        if (stale == null || stale.isEmpty()) {
            return;
        }
        for (AdminFetchAttempt attempt : stale) {
            try {
                FetchRedisStateService.LeaseReadResult leaseRead = redisStateService.readLease(attempt.getTaskUuid());
                if (!leaseRead.available()) {
                    // Redis 不可用：无法判断租约是否仍有效，宁可跳过也不要误判过期而重新派发
                    log.warn("Redis 不可用，跳过租约过期检查 taskUuid={} attemptUuid={}",
                            attempt.getTaskUuid(), attempt.getAttemptUuid());
                    continue;
                }
                FetchRedisStateService.LeaseInfo lease = leaseRead.lease();
                long nowMillis = System.currentTimeMillis();
                boolean leaseValid = lease != null
                        && lease.expiresAt() > nowMillis
                        && attempt.getAttemptUuid() != null
                        && attempt.getAttemptUuid().equals(lease.attemptUuid());
                if (leaseValid) {
                    continue;
                }
                final String leaseInstanceId = lease != null ? lease.instanceId() : null;
                final Long leaseExpiresAt = lease != null ? lease.expiresAt() : null;
                AdminFetchTask taskSnapshot = taskDao.getByTaskUuid(attempt.getTaskUuid());
                String jobUuidSnapshot = attempt.getJobUuid() != null ? attempt.getJobUuid()
                        : (taskSnapshot != null ? taskSnapshot.getJobUuid() : null);
                String outcome = txTemplate.execute(status -> {
                    OffsetDateTime nowTx = OffsetDateTime.now();
                    AdminFetchJob job = jobUuidSnapshot != null ? jobDao.getByJobUuidForUpdate(jobUuidSnapshot) : null;
                    AdminFetchTask task = taskDao.getByTaskUuidForUpdate(attempt.getTaskUuid());
                    String taskStatusBefore = task != null ? task.getStatus() : null;
                    String summary = "心跳超时，租约过期";
                    if (FetchStatuses.CANCELLING.equals(taskStatusBefore)) {
                        // 取消/停止收尾中租约过期：尝试与任务都按 CANCELLED 收尾
                        int attemptFetched = attempt.getFetchedItemsCount() != null ? attempt.getFetchedItemsCount() : 0;
                        String completion = attemptFetched > 0 ? "PARTIAL" : "NONE";
                        int rows = attemptDao.markTerminal(attempt.getAttemptUuid(), FetchStatuses.CANCELLED,
                                attempt.getFetchedItemsCount(), summary, completion, null, null, null, null, null,
                                null, null, null, null, nowTx, nowTx, List.of(FetchStatuses.RUNNING, FetchStatuses.CANCELLING));
                        if (rows != 1) {
                            log.info("迟到/重复的租约过期：尝试状态已变化，跳过 attemptUuid={}", attempt.getAttemptUuid());
                            return null;
                        }
                        eventRecorder.record(jobUuidSnapshot, attempt.getTaskUuid(), attempt.getAttemptNo(),
                                FetchTaskEventType.HEARTBEAT_TIMEOUT,
                                heartbeatTimeoutPayload(attempt, "LEASE_EXPIRED", leaseInstanceId, leaseExpiresAt), null);
                        redisStateService.deleteLeaseIfAttemptMatches(attempt.getTaskUuid(), attempt.getAttemptUuid());
                        int taskFetched = task.getFetchedItemsCount() != null ? task.getFetchedItemsCount() : 0;
                        int taskRows = taskDao.updateTerminalStatus(task.getTaskUuid(), FetchStatuses.CANCELLED, taskFetched,
                                summary, nowTx, nowTx, FetchStatuses.NON_TERMINAL);
                        if (taskRows != 1) {
                            log.info("迟到/重复的租约过期：任务已不在可更新状态，taskUuid={}", task.getTaskUuid());
                            return null;
                        }
                        Map<String, Object> cancelPayload = new LinkedHashMap<>();
                        cancelPayload.put("attemptNo", attempt.getAttemptNo());
                        cancelPayload.put("reason", "lease_expired");
                        eventRecorder.record(jobUuidSnapshot, attempt.getTaskUuid(), attempt.getAttemptNo(),
                                FetchTaskEventType.CANCELLED, cancelPayload, null);
                        Map<String, Object> sc = new LinkedHashMap<>();
                        sc.put("from", FetchStatuses.CANCELLING);
                        sc.put("to", FetchStatuses.CANCELLED);
                        eventRecorder.record(jobUuidSnapshot, attempt.getTaskUuid(), attempt.getAttemptNo(),
                                FetchTaskEventType.STATUS_CHANGED, sc, null);
                        if (jobUuidSnapshot != null) {
                            counterService.refreshJobCountersInTx(jobUuidSnapshot);
                        }
                        return FetchStatuses.CANCELLED;
                    }
                    int rows = attemptDao.markTerminal(attempt.getAttemptUuid(), FetchStatuses.FAILURE, null, summary,
                            "NONE", FetchErrorCategory.TRANSIENT_ERROR.name(), summary, null, null, null, null, null,
                            nowTx, false, nowTx, nowTx, List.of(FetchStatuses.RUNNING, FetchStatuses.CANCELLING));
                    if (rows != 1) {
                        log.info("迟到/重复的租约过期：尝试状态已变化，跳过 attemptUuid={}", attempt.getAttemptUuid());
                        return null;
                    }
                    eventRecorder.record(jobUuidSnapshot, attempt.getTaskUuid(), attempt.getAttemptNo(),
                            FetchTaskEventType.HEARTBEAT_TIMEOUT,
                            heartbeatTimeoutPayload(attempt, "LEASE_EXPIRED", leaseInstanceId, leaseExpiresAt), null);
                    redisStateService.deleteLeaseIfAttemptMatches(attempt.getTaskUuid(), attempt.getAttemptUuid());
                    if (task == null) {
                        return null;
                    }
                    if (!FetchStatuses.PENDING.equals(taskStatusBefore) && !FetchStatuses.RUNNING.equals(taskStatusBefore)
                            && !FetchStatuses.CANCELLING.equals(taskStatusBefore)) {
                        log.info("迟到/重复的租约过期：任务已是终态（{}），只更新尝试 taskUuid={}", taskStatusBefore, task.getTaskUuid());
                        return null;
                    }
                    return applyFailureOutcomeInTx(job, task, attempt, FetchStatuses.FAILURE,
                            FetchErrorCategory.TRANSIENT_ERROR.name(), summary, summary, null,
                            taskStatusBefore, null, true, "lease_expired", nowTx);
                });
                if (outcome != null) {
                    fetchTaskStatusService.updateStatus(attempt.getTaskUuid(),
                            taskSnapshot != null ? taskSnapshot.getTaskName() : null,
                            taskSnapshot != null ? taskSnapshot.getTaskSubType() : null,
                            FetchStatuses.toInMemoryStatus(outcome), null, "心跳超时，租约过期");
                }
            } catch (Exception e) {
                log.error("处理租约过期尝试异常 attemptUuid={}", attempt.getAttemptUuid(), e);
            }
        }
    }

    private void convergeCancellingJobs() {
        List<AdminFetchJob> cancelling;
        try {
            cancelling = jobDao.listByStatuses(List.of(FetchStatuses.CANCELLING), 100);
        } catch (Exception e) {
            log.error("查询 CANCELLING 批次失败", e);
            return;
        }
        if (cancelling == null) {
            return;
        }
        for (AdminFetchJob job : cancelling) {
            try {
                counterService.refreshJobCounters(job.getJobUuid());
            } catch (Exception e) {
                log.error("CANCELLING 批次计数收尾失败 jobUuid={}", job.getJobUuid(), e);
            }
        }
    }

    private Map<String, Object> heartbeatTimeoutPayload(AdminFetchAttempt attempt, String reason,
                                                        String leaseInstanceId, Long leaseExpiresAt) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("attemptNo", attempt.getAttemptNo());
        payload.put("attemptUuid", attempt.getAttemptUuid());
        payload.put("reason", reason);
        if (leaseInstanceId != null) {
            payload.put("leaseInstanceId", leaseInstanceId);
        }
        if (leaseExpiresAt != null) {
            payload.put("leaseExpiresAt", leaseExpiresAt);
        }
        return payload;
    }

    // ==================== 公共小工具 ====================

    private static JSONObject parseJsonObject(String json) {
        if (json == null || json.isBlank()) {
            return new JSONObject();
        }
        try {
            JSONObject obj = JSON.parseObject(json);
            return obj == null ? new JSONObject() : obj;
        } catch (Exception e) {
            return new JSONObject();
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> extractResolvedParams(JSONObject payload) {
        Object resolved = payload.get("resolved_params");
        if (resolved instanceof Map<?, ?> m && !m.isEmpty()) {
            Map<String, Object> copy = new LinkedHashMap<>();
            for (Map.Entry<?, ?> e : m.entrySet()) {
                copy.put(String.valueOf(e.getKey()), e.getValue());
            }
            return copy;
        }
        Object tp = payload.get("task_params");
        if (tp instanceof Map<?, ?> m) {
            Map<String, Object> copy = new LinkedHashMap<>();
            for (Map.Entry<?, ?> e : m.entrySet()) {
                copy.put(String.valueOf(e.getKey()), e.getValue());
            }
            return copy;
        }
        return new LinkedHashMap<>();
    }

    private static String normalizeCompletion(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String s = raw.trim().toUpperCase(Locale.ROOT);
        if ("COMPLETE".equals(s) || "PARTIAL".equals(s) || "NONE".equals(s)) {
            return s;
        }
        return null;
    }

    private static String deriveCompletion(String status, Integer fetched) {
        if (FetchStatuses.SUCCESS.equals(status)) {
            return "COMPLETE";
        }
        return fetched != null && fetched > 0 ? "PARTIAL" : "NONE";
    }

    private static OffsetDateTime fromEpochMillis(long millis) {
        return OffsetDateTime.ofInstant(Instant.ofEpochMilli(millis), ZoneOffset.UTC);
    }

    private static LocalDate parseFlexibleDate(Object value) {
        if (value == null) {
            return null;
        }
        String raw = value.toString().trim();
        if (raw.isEmpty()) {
            return null;
        }
        try {
            return LocalDate.parse(raw, DateTimeFormatter.BASIC_ISO_DATE);
        } catch (Exception ignored) {
            // 继续尝试 ISO 日期
        }
        try {
            return LocalDate.parse(raw, DateTimeFormatter.ISO_LOCAL_DATE);
        } catch (Exception e) {
            return null;
        }
    }

    private static int intParam(Object value, int defaultValue) {
        if (value == null) {
            return defaultValue;
        }
        if (value instanceof Number n) {
            return n.intValue();
        }
        try {
            return Integer.parseInt(value.toString().trim());
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }
}
