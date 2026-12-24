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
import world.willfrog.alphafrogmicro.common.dao.agent.FetchAdvisoryLockDao;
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
import java.util.Date;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.locks.ReentrantLock;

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
 * 只有条件更新影响行数等于 1 才写事件；影响 0 行（迟到/重复结果）默认只记日志，不写事件表、不改任务与计数。
 * 唯一例外是「租约过期导致的拒绝」：尝试已经被租约过期扫描记为终态（message 或 error_summary 等于
 * {@value #LEASE_EXPIRED_SUMMARY}）后，执行侧迟到的 started/结果消息会被拒绝并写一条
 * {@code ATTEMPT_RESULT} 拒绝事件（payload 含 reportType/status=REJECTED/reason=lease_expired 等），
 * 同任务、同尝试、同 reportType 只写一次。</p>
 *
 * <p><b>限速（负责人 2026-12-19 裁定）：</b>本版新管理员批次派发不使用旧的 rateLimitingService 令牌桶；
 * 改用批次自己的 worker_threads（并发容量）和 task_interval_ms（整个批次共用的最小派发间隔）控制。
 * 每一轮派发都是非阻塞的：在事务内锁住批次行后，先检查「活跃尝试数」与「距上次派发的时间」，
 * 额度用完立刻结束本轮，不睡眠、不等待、不改剩余任务状态、不写失败、不计失败数；
 * 剩余任务由 fetchControlTaskScheduler 在允许的时间点触发下一轮，PENDING 补偿扫描和到期重试
 * 共用同一套额度检查，并作为进程重启/漏触发时的兜底。</p>
 */
@Service
@Slf4j
public class FetchControlService {

    public static final String IDEM_ACTION_FETCH_JOB_CREATE = "FETCH_JOB_CREATE";
    public static final String STOP_REASON_FAILURE_THRESHOLD = "FAILURE_THRESHOLD";
    public static final String STOP_TRIGGER_CONSECUTIVE = "CONSECUTIVE";
    public static final String STOP_TRIGGER_TOTAL = "TOTAL";
    /** 租约过期扫描写入尝试 message / error_summary 的固定文案，也用于识别租约过期后的迟到消息。 */
    public static final String LEASE_EXPIRED_SUMMARY = "心跳超时，租约过期";
    public static final String REJECTION_REASON_LEASE_EXPIRED = "lease_expired";
    public static final String REJECTION_REPORT_TYPE_STARTED = "started";
    public static final String REJECTION_REPORT_TYPE_RESULT = "result";

    private static final int DISPATCH_BATCH_SIZE = 200;
    private static final int RETRY_SCAN_LIMIT = 200;
    private static final int RECOVERY_SCAN_LIMIT = 200;
    private static final int RECOVERY_JOB_SCAN_LIMIT = 50;
    private static final long MIN_QUOTA_POLL_DELAY_MS = 1000L;
    private static final ZoneId ZONE_SHANGHAI = ZoneId.of("Asia/Shanghai");
    private static final int DEFAULT_TRADE_CALENDAR_LIMIT = 5000;

    private final AdminFetchJobDao jobDao;
    private final AdminFetchTaskDao taskDao;
    private final AdminFetchAttemptDao attemptDao;
    private final AdminFetchTaskEventDao eventDao;
    private final FetchAdvisoryLockDao fetchAdvisoryLockDao;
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

    /** 每个批次一把进程内互斥锁，防止同一进程里两个派发轮次同时跑。 */
    private final ConcurrentHashMap<String, ReentrantLock> dispatchRoundLocks = new ConcurrentHashMap<>();
    /** 某批次已有一个轮次在跑、又被请求再跑一轮时记一个标记，当前轮次结束后立刻补跑。 */
    private final ConcurrentHashMap<String, AtomicBoolean> dispatchRerunFlags = new ConcurrentHashMap<>();
    /** 待触发的下一轮派发任务（按批次去重，避免同一批次堆积大量重复调度任务）。 */
    private final Object dispatchScheduleMonitor = new Object();
    private final Map<String, ScheduledDispatchRound> scheduledDispatchRounds = new HashMap<>();

    @DubboReference
    private DomesticTradeCalendarFetchService domesticTradeCalendarFetchService;

    @org.springframework.beans.factory.annotation.Autowired
    public FetchControlService(
            AdminFetchJobDao jobDao,
            AdminFetchTaskDao taskDao,
            AdminFetchAttemptDao attemptDao,
            AdminFetchTaskEventDao eventDao,
            FetchAdvisoryLockDao fetchAdvisoryLockDao,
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
        this.fetchAdvisoryLockDao = fetchAdvisoryLockDao;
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

    /** 事务提交后才更新内存状态服务的一条待办记录。 */
    private record MemoryStatusUpdate(String taskUuid, String taskName, Integer taskSubType,
                                      String status, Integer fetchedItemsCount, String message) {
    }

    private void applyMemoryStatusUpdates(List<MemoryStatusUpdate> updates) {
        if (updates == null || updates.isEmpty()) {
            return;
        }
        for (MemoryStatusUpdate u : updates) {
            fetchTaskStatusService.updateStatus(u.taskUuid(), u.taskName(), u.taskSubType(),
                    u.status(), u.fetchedItemsCount(), u.message());
        }
    }

    /**
     * 尝试是否已被租约过期扫描记为终态（普通取消/失败的终态不算）。
     */
    static boolean isLeaseExpiredTerminalAttempt(AdminFetchAttempt attempt) {
        if (attempt == null || !FetchStatuses.isTerminalTaskStatus(attempt.getStatus())) {
            return false;
        }
        return LEASE_EXPIRED_SUMMARY.equals(attempt.getMessage())
                || LEASE_EXPIRED_SUMMARY.equals(attempt.getErrorSummary());
    }

    /**
     * 在已经锁住批次/任务行的事务里，处理租约过期后迟到的 started/结果消息。
     *
     * <p>只有尝试已经是租约过期终态（message 或 error_summary 等于固定文案
     * {@value #LEASE_EXPIRED_SUMMARY}）才写拒绝事件；普通迟到/重复消息不写。
     * 事件沿用 {@code ATTEMPT_RESULT}，payload 包含 reportType（started/result）、status=REJECTED、
     * reason=lease_expired、attemptUuid、attemptNo、attemptStatus、rejectedAt 等字段。
     * 同任务、同尝试、同 reportType、同 reason 已有事件时不再重复插入。</p>
     *
     * @return true 表示这条迟到消息属于租约过期拒绝（调用方不用再按普通迟到记录）
     */
    private boolean handleLateMessageForLeaseExpiredInTx(String jobUuid, String taskUuid,
                                                         AdminFetchAttempt attempt, String reportType,
                                                         JSONObject payload, String reportedStatus,
                                                         OffsetDateTime now) {
        if (!isLeaseExpiredTerminalAttempt(attempt)) {
            return false;
        }
        String resolvedTaskUuid = taskUuid != null ? taskUuid : attempt.getTaskUuid();
        String attemptUuid = attempt.getAttemptUuid();
        if (resolvedTaskUuid == null || attemptUuid == null) {
            log.info("租约过期迟到消息缺少任务或尝试标识，无法写拒绝事件 taskUuid={} attemptUuid={} attemptNo={} reason={}",
                    resolvedTaskUuid, attemptUuid, attempt.getAttemptNo(), REJECTION_REASON_LEASE_EXPIRED);
            return true;
        }
        String jobUuidForEvent = jobUuid != null ? jobUuid : null;
        int existing = eventDao.countRejectionEvent(resolvedTaskUuid, attemptUuid, reportType,
                REJECTION_REASON_LEASE_EXPIRED);
        if (existing > 0) {
            log.info("租约过期迟到消息的拒绝事件已存在，不重复写入 taskUuid={} attemptUuid={} attemptNo={} reason={} reportType={} attemptStatus={}",
                    resolvedTaskUuid, attemptUuid, attempt.getAttemptNo(), REJECTION_REASON_LEASE_EXPIRED,
                    reportType, attempt.getStatus());
            return true;
        }
        Map<String, Object> rejection = new LinkedHashMap<>();
        rejection.put("reportType", reportType);
        rejection.put("status", "REJECTED");
        rejection.put("reason", REJECTION_REASON_LEASE_EXPIRED);
        rejection.put("attemptUuid", attemptUuid);
        rejection.put("attemptNo", attempt.getAttemptNo());
        rejection.put("attemptStatus", attempt.getStatus());
        rejection.put("attemptMessage", attempt.getMessage());
        rejection.put("rejectedAt", now.toString());
        if (REJECTION_REPORT_TYPE_STARTED.equals(reportType)) {
            if (payload != null) {
                if (payload.get("heartbeat_at") != null) {
                    rejection.put("heartbeatAt", payload.get("heartbeat_at"));
                }
                if (payload.get("lease_expires_at") != null) {
                    rejection.put("leaseExpiresAt", payload.get("lease_expires_at"));
                }
                if (payload.get("event") != null) {
                    rejection.put("event", payload.get("event"));
                }
            }
        } else {
            if (reportedStatus != null) {
                rejection.put("reportedStatus", reportedStatus);
            }
            if (payload != null) {
                if (payload.get("fetched_items_count") != null) {
                    rejection.put("fetchedItemsCount", payload.get("fetched_items_count"));
                }
                if (payload.get("completion_status") != null) {
                    rejection.put("completionStatus", payload.get("completion_status"));
                }
            }
        }
        eventRecorder.record(jobUuidForEvent, resolvedTaskUuid, attempt.getAttemptNo(),
                FetchTaskEventType.ATTEMPT_RESULT, rejection, null);
        log.info("租约过期后收到迟到消息，已记录拒绝事件 taskUuid={} attemptUuid={} attemptNo={} reason={} reportType={} attemptStatus={}",
                resolvedTaskUuid, attemptUuid, attempt.getAttemptNo(), REJECTION_REASON_LEASE_EXPIRED,
                reportType, attempt.getStatus());
        return true;
    }

    // ==================== 批次派发 ====================

    /**
     * 异步启动一个批次的派发：把一轮派发提交到独立的协调线程池（fetchControlCoordinatorExecutor）。
     * 一轮派发内部只做「检查额度 → 认领 → 入队」，不做任何等待并发名额或睡眠的阻塞操作，
     * 因此不会出现旧实现那种协调线程等待自己提交任务而卡死的问题。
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
     * 批次派发入口：同步执行「一轮」非阻塞派发后立即返回。
     *
     * <p>一轮派发的规则：</p>
     * <ul>
     *   <li>worker_threads 限制的是该批次已经派发出去、还没结束的尝试数（尝试状态 PENDING/RUNNING/CANCELLING）；</li>
     *   <li>task_interval_ms 是整个批次共用的相邻两次派发最小间隔（取该批次最新一条已派发尝试的 dispatched_at 判断）；</li>
     *   <li>名额用完或间隔未到就立刻结束本轮，不睡眠、不等待、不改剩余任务状态、不写失败、不计失败数；</li>
     *   <li>如果因为名额或间隔提前结束，会用 fetchControlTaskScheduler 在允许的时间点安排下一轮；
     *       尝试结束等事件也会触发下一轮，后台 PENDING 补偿扫描作为重启和兜底入口。</li>
     * </ul>
     *
     * @param jobUuid        批次标识
     * @param workerThreads  并发容量（>=1，来自批次 execution_options 快照）
     * @param taskIntervalMs 整个批次共用的最小派发间隔毫秒（>=0）
     */
    public void dispatchJob(String jobUuid, int workerThreads, int taskIntervalMs) {
        runDispatchRound(jobUuid, workerThreads, taskIntervalMs, "initial");
    }

    private enum ClaimStatus {
        CLAIMED,
        SKIPPED,
        QUOTA_FULL,
        INTERVAL_NOT_ELAPSED,
        JOB_INACTIVE
    }

    private record ClaimOutcome(ClaimStatus status, ClaimedAttempt claimed, long waitMillis) {
        static ClaimOutcome of(ClaimStatus status, long waitMillis) {
            return new ClaimOutcome(status, null, waitMillis);
        }

        static ClaimOutcome skipped() {
            return new ClaimOutcome(ClaimStatus.SKIPPED, null, 0L);
        }

        static ClaimOutcome claimed(ClaimedAttempt claimed) {
            return new ClaimOutcome(ClaimStatus.CLAIMED, claimed, 0L);
        }
    }

    private enum DispatchStopReason {
        DONE,
        JOB_INACTIVE,
        QUOTA_FULL,
        INTERVAL_NOT_ELAPSED
    }

    private record DispatchRoundOutcome(DispatchStopReason stopReason, int dispatched, long waitMillis) {
    }

    private static final class ScheduledDispatchRound {
        ScheduledFuture<?> future;
        final long runAtMillis;

        ScheduledDispatchRound(long runAtMillis) {
            this.runAtMillis = runAtMillis;
        }
    }

    /**
     * 执行一轮派发。同一批次的多个入口（初始派发、补偿扫描、到期重试、定时补派、尝试结束触发）
     * 全部经过这里和非阻塞的 {@link #claimCandidateTask}，共享同一份并发与间隔额度。
     */
    void runDispatchRound(String jobUuid, int workerThreads, int taskIntervalMs, String trigger) {
        if (jobUuid == null || jobUuid.isBlank()) {
            return;
        }
        int concurrency = Math.max(1, workerThreads);
        int intervalMs = Math.max(0, taskIntervalMs);
        ReentrantLock lock = dispatchRoundLocks.computeIfAbsent(jobUuid, k -> new ReentrantLock());
        if (!lock.tryLock()) {
            // 同一批次已有轮次在跑：记一个补跑标记，当前轮次结束后会立刻再跑一轮，避免漏掉唤醒。
            dispatchRerunFlags.computeIfAbsent(jobUuid, k -> new AtomicBoolean(false)).set(true);
            return;
        }
        try {
            while (true) {
                AtomicBoolean rerun = dispatchRerunFlags.get(jobUuid);
                if (rerun != null) {
                    rerun.set(false);
                }
                DispatchRoundOutcome outcome = runDispatchRoundBody(jobUuid, concurrency, intervalMs, trigger);
                if (outcome.stopReason() == DispatchStopReason.QUOTA_FULL
                        || outcome.stopReason() == DispatchStopReason.INTERVAL_NOT_ELAPSED) {
                    long delayMillis = computeNextRoundDelay(outcome, intervalMs);
                    scheduleDispatchRound(jobUuid, delayMillis, concurrency, intervalMs);
                }
                AtomicBoolean flag = dispatchRerunFlags.get(jobUuid);
                if (flag == null || !flag.get()) {
                    break;
                }
            }
        } catch (Exception e) {
            log.error("批次派发轮次异常 jobUuid={} trigger={}", jobUuid, trigger, e);
        } finally {
            lock.unlock();
        }
    }

    private DispatchRoundOutcome runDispatchRoundBody(String jobUuid, int concurrency, int intervalMs, String trigger) {
        AdminFetchJob initialJob = jobDao.getByJobUuid(jobUuid);
        if (initialJob == null) {
            return new DispatchRoundOutcome(DispatchStopReason.JOB_INACTIVE, 0, 0L);
        }
        boolean activeJob = FetchStatuses.isActiveJobStatus(initialJob.getStatus());
        boolean terminalJob = FetchStatuses.isTerminalJobStatus(initialJob.getStatus());
        if (!activeJob && !terminalJob) {
            return new DispatchRoundOutcome(DispatchStopReason.JOB_INACTIVE, 0, 0L);
        }
        int dispatched = 0;

        // 先处理人工重试已经创建、但还没派发的 PENDING 尝试（dispatched_at 为 NULL）。
        // 它们和普通派发、到期重试共用同一份 worker_threads 并发名额与 task_interval_ms 间隔额度；
        // 终态批次（不恢复 RUNNING）也只补派这一类人工重试尝试，不重新派发普通 PENDING 任务。
        List<AdminFetchAttempt> pendingManualRetries;
        try {
            pendingManualRetries = attemptDao.listPendingUndispatchedByJobUuid(jobUuid, DISPATCH_BATCH_SIZE);
        } catch (Exception e) {
            log.error("查询待派发的人工重试尝试失败 jobUuid={}", jobUuid, e);
            pendingManualRetries = null;
        }
        if (pendingManualRetries != null) {
            for (AdminFetchAttempt pendingAttempt : pendingManualRetries) {
                if (pendingAttempt == null || pendingAttempt.getAttemptUuid() == null) {
                    continue;
                }
                if (pendingAttempt.getTaskUuid() != null
                        && redisStateService.getCancelFlag(pendingAttempt.getTaskUuid()) != null) {
                    // 任务已有取消标志：不再为它派发，交给取消流程收尾
                    continue;
                }
                ClaimOutcome claim = claimExistingAttempt(jobUuid, pendingAttempt.getAttemptUuid(),
                        concurrency, intervalMs);
                if (claim.status() == ClaimStatus.CLAIMED && claim.claimed() != null) {
                    executeClaimedAttempt(claim.claimed(), trigger);
                    dispatched++;
                    continue;
                }
                if (claim.status() == ClaimStatus.QUOTA_FULL) {
                    return new DispatchRoundOutcome(DispatchStopReason.QUOTA_FULL, dispatched, claim.waitMillis());
                }
                if (claim.status() == ClaimStatus.INTERVAL_NOT_ELAPSED) {
                    return new DispatchRoundOutcome(DispatchStopReason.INTERVAL_NOT_ELAPSED, dispatched, claim.waitMillis());
                }
                if (claim.status() == ClaimStatus.JOB_INACTIVE) {
                    return new DispatchRoundOutcome(DispatchStopReason.JOB_INACTIVE, dispatched, 0L);
                }
                // SKIPPED：尝试/任务状态已变化或已被其他实例处理，继续看下一条
            }
        }
        if (!activeJob) {
            // 终态批次只补派人工重试创建的未派发尝试，不自动重试、不重算终态、不重新派发普通 PENDING 任务
            return new DispatchRoundOutcome(DispatchStopReason.DONE, dispatched, 0L);
        }

        // 处理该批次已经到期、等待自动重试的失败尝试：和普通待派发任务共用同一份并发/间隔额度。
        List<AdminFetchAttempt> dueRetries;
        try {
            dueRetries = attemptDao.listDueRetriesByJobUuid(jobUuid, OffsetDateTime.now(), RETRY_SCAN_LIMIT);
        } catch (Exception e) {
            log.error("查询批次到期重试尝试失败 jobUuid={}", jobUuid, e);
            dueRetries = null;
        }
        if (dueRetries != null) {
            for (AdminFetchAttempt dueAttempt : dueRetries) {
                if (dueAttempt == null || dueAttempt.getAttemptUuid() == null || dueAttempt.getTaskUuid() == null) {
                    continue;
                }
                OffsetDateTime now = OffsetDateTime.now();
                if (redisStateService.getCancelFlag(dueAttempt.getTaskUuid()) != null) {
                    // 已有取消标志：任务不应再重试；清掉重试标记即可（任务状态由取消流程负责）
                    attemptDao.clearNextRetryAtIfSet(dueAttempt.getAttemptUuid(), now);
                    continue;
                }
                AdminFetchTask task = taskDao.getByTaskUuid(dueAttempt.getTaskUuid());
                if (task == null || !FetchStatuses.PENDING.equals(task.getStatus())
                        || (task.getJobUuid() != null && !jobUuid.equals(task.getJobUuid()))) {
                    attemptDao.clearNextRetryAtIfSet(dueAttempt.getAttemptUuid(), now);
                    continue;
                }
                ClaimOutcome claim = claimCandidateTask(jobUuid, task.getTaskUuid(), "retry",
                        concurrency, intervalMs, true, dueAttempt.getAttemptUuid());
                if (claim.status() == ClaimStatus.CLAIMED && claim.claimed() != null) {
                    executeClaimedAttempt(claim.claimed(), "retry");
                    dispatched++;
                    continue;
                }
                if (claim.status() == ClaimStatus.QUOTA_FULL) {
                    return new DispatchRoundOutcome(DispatchStopReason.QUOTA_FULL, dispatched, claim.waitMillis());
                }
                if (claim.status() == ClaimStatus.INTERVAL_NOT_ELAPSED) {
                    return new DispatchRoundOutcome(DispatchStopReason.INTERVAL_NOT_ELAPSED, dispatched, claim.waitMillis());
                }
                if (claim.status() == ClaimStatus.JOB_INACTIVE) {
                    return new DispatchRoundOutcome(DispatchStopReason.JOB_INACTIVE, dispatched, 0L);
                }
                // SKIPPED：任务被别的流程处理/锁冲突，继续看下一条
            }
        }

        // 再处理 PENDING 且没有活跃尝试、也不在等待自动重试的任务（键集分页 id > afterId，不漏不重）。
        long afterId = 0;
        while (true) {
            List<AdminFetchTask> pendingTasks = taskDao.listPendingByJobUuidAfterId(jobUuid, afterId, DISPATCH_BATCH_SIZE);
            if (pendingTasks == null || pendingTasks.isEmpty()) {
                break;
            }
            for (AdminFetchTask candidate : pendingTasks) {
                if (candidate.getId() != null) {
                    afterId = Math.max(afterId, candidate.getId());
                }
                if (redisStateService.getCancelFlag(candidate.getTaskUuid()) != null) {
                    // 取消标志预检查：已写取消标志的任务不再为它创建新尝试
                    continue;
                }
                List<AdminFetchAttempt> active = attemptDao.listActiveByTaskUuid(candidate.getTaskUuid());
                if (active != null && !active.isEmpty()) {
                    continue;
                }
                AdminFetchAttempt latest = attemptDao.getLatestByTaskUuid(candidate.getTaskUuid());
                if (latest != null && FetchStatuses.FAILURE.equals(latest.getStatus())
                        && latest.getNextRetryAt() != null) {
                    // 等待自动重试（未到期或已到期）由到期重试分支/RetryJob 负责，避免抢跑
                    continue;
                }
                ClaimOutcome claim = claimCandidateTask(jobUuid, candidate.getTaskUuid(), trigger,
                        concurrency, intervalMs, false, null);
                if (claim.status() == ClaimStatus.CLAIMED && claim.claimed() != null) {
                    executeClaimedAttempt(claim.claimed(), trigger);
                    dispatched++;
                    continue;
                }
                if (claim.status() == ClaimStatus.QUOTA_FULL) {
                    return new DispatchRoundOutcome(DispatchStopReason.QUOTA_FULL, dispatched, claim.waitMillis());
                }
                if (claim.status() == ClaimStatus.INTERVAL_NOT_ELAPSED) {
                    return new DispatchRoundOutcome(DispatchStopReason.INTERVAL_NOT_ELAPSED, dispatched, claim.waitMillis());
                }
                if (claim.status() == ClaimStatus.JOB_INACTIVE) {
                    return new DispatchRoundOutcome(DispatchStopReason.JOB_INACTIVE, dispatched, 0L);
                }
            }
        }
        return new DispatchRoundOutcome(DispatchStopReason.DONE, dispatched, 0L);
    }

    private long computeNextRoundDelay(DispatchRoundOutcome outcome, int intervalMs) {
        if (outcome.stopReason() == DispatchStopReason.INTERVAL_NOT_ELAPSED) {
            return Math.max(1L, outcome.waitMillis());
        }
        // 名额已满：间隔还没到就等到允许派发的时间点；间隔已到则用短轮询兜底
        //（正常情况下尝试结束时 triggerDispatchAfterAttemptTerminal 会立刻唤醒下一轮）。
        if (intervalMs > 0 && outcome.waitMillis() > 0) {
            return outcome.waitMillis();
        }
        return Math.max(MIN_QUOTA_POLL_DELAY_MS, intervalMs);
    }

    private void scheduleDispatchRound(String jobUuid, long delayMs, int workerThreads, int taskIntervalMs) {
        if (fetchControlTaskScheduler == null) {
            return;
        }
        long delay = Math.max(0L, delayMs);
        long runAtMillis = System.currentTimeMillis() + delay;
        synchronized (dispatchScheduleMonitor) {
            ScheduledDispatchRound existing = scheduledDispatchRounds.get(jobUuid);
            if (existing != null) {
                boolean existingPending = existing.future == null || !existing.future.isDone();
                if (existingPending) {
                    if (existing.runAtMillis <= runAtMillis) {
                        // 已经有更早（或同时）的下一轮在排队，不重复堆积任务
                        return;
                    }
                    if (existing.future != null) {
                        existing.future.cancel(false);
                    }
                }
            }
            ScheduledDispatchRound holder = new ScheduledDispatchRound(runAtMillis);
            scheduledDispatchRounds.put(jobUuid, holder);
            try {
                ScheduledFuture<?> future = fetchControlTaskScheduler.schedule(() -> {
                    synchronized (dispatchScheduleMonitor) {
                        if (scheduledDispatchRounds.get(jobUuid) == holder) {
                            scheduledDispatchRounds.remove(jobUuid);
                        }
                    }
                    runDispatchRound(jobUuid, workerThreads, taskIntervalMs, "scheduled");
                }, new Date(runAtMillis));
                if (future == null) {
                    if (scheduledDispatchRounds.get(jobUuid) == holder) {
                        scheduledDispatchRounds.remove(jobUuid);
                    }
                    return;
                }
                holder.future = future;
                if (future.isDone() && scheduledDispatchRounds.get(jobUuid) == holder) {
                    scheduledDispatchRounds.remove(jobUuid);
                }
            } catch (Exception e) {
                if (scheduledDispatchRounds.get(jobUuid) == holder) {
                    scheduledDispatchRounds.remove(jobUuid);
                }
                log.warn("调度下一轮批次派发失败 jobUuid={} delayMs={}", jobUuid, delay, e);
            }
        }
    }

    /**
     * 某次尝试进入终态（成功、失败、取消、超时、派发失败等）后，按允许的时间点安排下一轮派发：
     * 活跃批次及时补齐 worker_threads 容量（不需要等默认 30 秒一次的补偿扫描）；
     * 终态批次只有在还存在人工重试创建但尚未派发的 PENDING 尝试时，才继续补派下一批人工重试尝试。
     */
    void triggerDispatchAfterAttemptTerminal(String jobUuid) {
        if (jobUuid == null || jobUuid.isBlank()) {
            return;
        }
        try {
            AdminFetchJob job = jobDao.getByJobUuid(jobUuid);
            if (job == null) {
                return;
            }
            boolean activeJob = FetchStatuses.isActiveJobStatus(job.getStatus());
            boolean terminalJob = FetchStatuses.isTerminalJobStatus(job.getStatus());
            if (!activeJob && !terminalJob) {
                return;
            }
            if (terminalJob) {
                List<AdminFetchAttempt> pendingManualRetries =
                        attemptDao.listPendingUndispatchedByJobUuid(jobUuid, 1);
                if (pendingManualRetries == null || pendingManualRetries.isEmpty()) {
                    return;
                }
            }
            int workerThreads = Math.max(1, executionOptionsService.workerThreads(job));
            int intervalMs = Math.max(0, executionOptionsService.taskIntervalMs(job));
            long delayMillis = remainingIntervalDelay(jobUuid, intervalMs);
            scheduleDispatchRound(jobUuid, delayMillis, workerThreads, intervalMs);
        } catch (Exception e) {
            log.warn("尝试结束后触发下一轮派发失败 jobUuid={}", jobUuid, e);
        }
    }

    private long remainingIntervalDelay(String jobUuid, int intervalMs) {
        if (intervalMs <= 0) {
            return 0L;
        }
        try {
            OffsetDateTime latestAt = attemptDao.findLatestDispatchAtByJobUuid(jobUuid);
            if (latestAt == null) {
                return 0L;
            }
            long nextAllowedMillis = latestAt.toInstant().toEpochMilli() + intervalMs;
            long nowMillis = System.currentTimeMillis();
            if (nextAllowedMillis <= nowMillis) {
                return 0L;
            }
            return nextAllowedMillis - nowMillis + 1L;
        } catch (Exception e) {
            log.warn("计算下一轮派发等待时间失败 jobUuid={}，立即重试", jobUuid, e);
            return 0L;
        }
    }

    /**
     * 单任务认领 + 入队入口：在事务里用 SKIP LOCKED 锁住任务行，确认没有活跃尝试、批次额度允许后
     * 插入 PENDING 尝试，提交事务后再入队消息（或走 trade_calendar Dubbo 路径）。
     *
     * @return 认领并已提交的尝试；未认领（已超分批次数/间隔/任务已变化/被锁/等待重试）返回 null
     */
    public ClaimedAttempt claimAndDispatchCandidate(String jobUuid, String taskUuid, String trigger) {
        if (taskUuid == null || taskUuid.isBlank()) {
            return null;
        }
        if (redisStateService.getCancelFlag(taskUuid) != null) {
            return null;
        }
        int workerThreads = Integer.MAX_VALUE;
        int intervalMs = 0;
        if (jobUuid != null) {
            AdminFetchJob job = jobDao.getByJobUuid(jobUuid);
            if (job == null || !FetchStatuses.isActiveJobStatus(job.getStatus())) {
                return null;
            }
            workerThreads = Math.max(1, executionOptionsService.workerThreads(job));
            intervalMs = Math.max(0, executionOptionsService.taskIntervalMs(job));
        }
        ClaimOutcome outcome = claimCandidateTask(jobUuid, taskUuid, trigger, workerThreads, intervalMs, false, null);
        if (outcome.status() != ClaimStatus.CLAIMED || outcome.claimed() == null) {
            return null;
        }
        executeClaimedAttempt(outcome.claimed(), trigger);
        return outcome.claimed();
    }

    /**
     * 事务内认领一条任务并创建 PENDING 尝试。
     *
     * <p><b>并发与间隔检查放在同一个事务、并且先锁批次行（SELECT ... FOR UPDATE）：</b>
     * 同一批次的所有认领事务（初始派发、补偿扫描、到期重试、人工重试补派，以及多实例部署时的其他进程）
     * 都会在批次行锁上串行，后进入的事务能看到前一个已提交的新尝试/实际派发时间，所以活跃尝试数不会突破
     * worker_threads，相邻两次派发的 dispatched_at 间隔也不会小于 task_interval_ms。
     * 如果额度不够，这里直接返回 QUOTA_FULL / INTERVAL_NOT_ELAPSED，不修改任何任务状态。</p>
     *
     * <p><b>当前时间必须在拿到批次行锁之后才读取：</b>等待批次行锁可能阻塞很久；
     * 如果在拿锁前就取时间，等待期间的耗时不会计入 dispatched_at，记录下来的派发时间会早于真实派发时间，
     * 紧接着的下一次派发就会误以为 task_interval_ms 已经过去而提前派发。因此这里把
     * {@code OffsetDateTime.now()} 放到 {@code getByJobUuidForUpdate} 返回之后；
     * 旧 v1 单任务（jobUuid 为空）没有批次行锁，直接取当前时间。</p>
     */
    private ClaimOutcome claimCandidateTask(String jobUuid, String taskUuid, String trigger,
                                            int workerThreads, int taskIntervalMs,
                                            boolean fromDueRetry, String dueAttemptUuid) {
        if (taskUuid == null || taskUuid.isBlank()) {
            return ClaimOutcome.skipped();
        }
        int concurrency = Math.max(1, workerThreads);
        int intervalMs = Math.max(0, taskIntervalMs);
        ClaimOutcome outcome;
        try {
            outcome = txTemplate.execute(status -> {
                AdminFetchJob job = null;
                OffsetDateTime now;
                if (jobUuid != null) {
                    job = jobDao.getByJobUuidForUpdate(jobUuid);
                    if (job == null || !FetchStatuses.isActiveJobStatus(job.getStatus())) {
                        return ClaimOutcome.of(ClaimStatus.JOB_INACTIVE, 0L);
                    }
                    // 拿到批次行锁之后才取时间：等待锁的时间不能漏算，dispatched_at 才是实际派发时间
                    now = OffsetDateTime.now();
                    ClaimOutcome blocked = evaluateQuotaAndInterval(jobUuid, concurrency, intervalMs, now);
                    if (blocked != null) {
                        return blocked;
                    }
                } else {
                    // 旧 v1 单任务（不归属批次）没有批次行锁，直接取当前时间
                    now = OffsetDateTime.now();
                }
                // 原子认领：SELECT ... FOR UPDATE SKIP LOCKED 锁住 PENDING 任务行（已被别的派发事务锁住则跳过）
                if (!taskClaimDao.lockPendingTaskRowSkipLocked(taskUuid)) {
                    return ClaimOutcome.skipped();
                }
                AdminFetchTask task = taskDao.getByTaskUuid(taskUuid);
                if (task == null || !FetchStatuses.PENDING.equals(task.getStatus())) {
                    if (fromDueRetry && dueAttemptUuid != null) {
                        attemptDao.clearNextRetryAtIfSet(dueAttemptUuid, now);
                    }
                    return ClaimOutcome.skipped();
                }
                List<AdminFetchAttempt> activeAttempts = attemptDao.listActiveByTaskUuid(taskUuid);
                if (activeAttempts != null && !activeAttempts.isEmpty()) {
                    // 已经有活跃尝试（并发派发/人工重试/补偿扫描），不重复创建；陈旧的重试标记清掉
                    if (fromDueRetry && dueAttemptUuid != null) {
                        attemptDao.clearNextRetryAtIfSet(dueAttemptUuid, now);
                    }
                    return ClaimOutcome.skipped();
                }
                AdminFetchAttempt latest = attemptDao.getLatestByTaskUuid(taskUuid);
                if (latest != null && FetchStatuses.FAILURE.equals(latest.getStatus()) && latest.getNextRetryAt() != null) {
                    if (!fromDueRetry) {
                        // 正在等待自动重试或已到期等待 RetryJob 处理，避免抢跑
                        return ClaimOutcome.skipped();
                    }
                    if (dueAttemptUuid != null && !dueAttemptUuid.equals(latest.getAttemptUuid())) {
                        // 到期扫描给的是更旧的一次失败尝试，把陈旧标记清掉
                        attemptDao.clearNextRetryAtIfSet(dueAttemptUuid, now);
                        return ClaimOutcome.skipped();
                    }
                }
                // 到期重试：只有真正确认要占额度并创建新尝试时才清 next_retry_at；
                // 清空和插入新尝试在同一个事务里，任何异常回滚都会保留 next_retry_at，下一轮再来。
                if (fromDueRetry && dueAttemptUuid != null) {
                    int cleared = attemptDao.clearNextRetryAtIfSet(dueAttemptUuid, now);
                    if (cleared != 1) {
                        return ClaimOutcome.skipped();
                    }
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
                // 认领和实际派发在同一个事务/同一个入口里完成，dispatched_at 直接记为派发时间
                attempt.setDispatchedAt(now);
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
                return ClaimOutcome.claimed(new ClaimedAttempt(attempt, task, job));
            });
        } catch (org.springframework.dao.DuplicateKeyException dup) {
            // 唯一索引 (task_uuid, attempt_no) 兜底：另一个派发已为同号尝试认领成功
            log.info("创建尝试时命中唯一索引，跳过本次派发 taskUuid={}", taskUuid);
            return ClaimOutcome.skipped();
        }
        return outcome == null ? ClaimOutcome.skipped() : outcome;
    }

    /**
     * 检查批次的派发额度：worker_threads 并发名额和 task_interval_ms 相邻派发最小间隔。
     * 调用方必须已经锁住批次行（FOR UPDATE），保证并发判断在事务内串行、多实例一致。
     *
     * @return 额度不足或间隔未到时的 {@link ClaimOutcome}；允许继续派发时返回 null
     */
    private ClaimOutcome evaluateQuotaAndInterval(String jobUuid, int concurrency, int intervalMs, OffsetDateTime now) {
        // 活跃尝试数：已经派发出去但还没结束的尝试（RUNNING/CANCELLING，以及 dispatched_at 非空的 PENDING）
        int activeCount = attemptDao.countActiveByJobUuid(jobUuid);
        long waitMillis = 0L;
        if (intervalMs > 0) {
            OffsetDateTime latestAt = attemptDao.findLatestDispatchAtByJobUuid(jobUuid);
            if (latestAt != null) {
                long nextAllowedMillis = latestAt.toInstant().toEpochMilli() + intervalMs;
                long nowMillis = now.toInstant().toEpochMilli();
                if (nextAllowedMillis > nowMillis) {
                    // +1ms 抵消毫秒取整，保证调度器实际触发时与上次派发的间隔不小于 task_interval_ms
                    waitMillis = nextAllowedMillis - nowMillis + 1L;
                }
            }
        }
        if (activeCount >= concurrency) {
            return new ClaimOutcome(ClaimStatus.QUOTA_FULL, null, waitMillis);
        }
        if (waitMillis > 0) {
            return new ClaimOutcome(ClaimStatus.INTERVAL_NOT_ELAPSED, null, waitMillis);
        }
        return null;
    }

    /**
     * 认领一条已经由人工重试创建好、但尚未派发的 PENDING 尝试（dispatched_at 为 NULL）。
     *
     * <p>与 {@link #claimCandidateTask} 使用同一套批次额度和间隔检查：先锁批次行，再检查活跃尝试数
     * 与距上次实际派发的时间，满足条件才在同一事务里写入 dispatched_at（标记本次派发成功并记录时间），
     * 提交后再入队消息。活跃批次和终态批次都允许认领人工重试尝试；终态批次不会被改回 RUNNING。</p>
     *
     * <p>和 {@link #claimCandidateTask} 一样，当前时间在拿到批次行锁之后才读取：
     * 等待行锁的时间可能比 task_interval_ms 还长，如果拿锁前就取时间，写入的 dispatched_at
     * 会早于实际派发时间，下一次派发会误判间隔已过而提前派发。</p>
     */
    private ClaimOutcome claimExistingAttempt(String jobUuid, String attemptUuid,
                                              int workerThreads, int taskIntervalMs) {
        if (jobUuid == null || jobUuid.isBlank() || attemptUuid == null || attemptUuid.isBlank()) {
            return ClaimOutcome.skipped();
        }
        int concurrency = Math.max(1, workerThreads);
        int intervalMs = Math.max(0, taskIntervalMs);
        ClaimOutcome outcome = txTemplate.execute(status -> {
            AdminFetchJob job = jobDao.getByJobUuidForUpdate(jobUuid);
            if (job == null || (!FetchStatuses.isActiveJobStatus(job.getStatus())
                    && !FetchStatuses.isTerminalJobStatus(job.getStatus()))) {
                return ClaimOutcome.of(ClaimStatus.JOB_INACTIVE, 0L);
            }
            // 拿到批次行锁之后才取时间：dispatched_at 要表示实际派发时间，并用于下一次间隔判断
            OffsetDateTime now = OffsetDateTime.now();
            ClaimOutcome blocked = evaluateQuotaAndInterval(jobUuid, concurrency, intervalMs, now);
            if (blocked != null) {
                return blocked;
            }
            AdminFetchAttempt attempt = attemptDao.getByAttemptUuid(attemptUuid);
            if (attempt == null || !FetchStatuses.PENDING.equals(attempt.getStatus())
                    || attempt.getDispatchedAt() != null) {
                return ClaimOutcome.skipped();
            }
            AdminFetchTask task = taskDao.getByTaskUuidForUpdate(attempt.getTaskUuid());
            if (task == null || !FetchStatuses.PENDING.equals(task.getStatus())
                    || (task.getJobUuid() != null && !jobUuid.equals(task.getJobUuid()))) {
                return ClaimOutcome.skipped();
            }
            if (redisStateService.getCancelFlag(task.getTaskUuid()) != null) {
                return ClaimOutcome.skipped();
            }
            // 条件更新：只有仍是 PENDING 且尚未派发时才会写入 dispatched_at；多实例并发只有一个成功
            int marked = attemptDao.markDispatched(attemptUuid, now, now);
            if (marked != 1) {
                return ClaimOutcome.skipped();
            }
            attempt.setDispatchedAt(now);
            attempt.setUpdatedAt(now);
            if (FetchStatuses.PENDING.equals(job.getStatus())) {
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
            return ClaimOutcome.claimed(new ClaimedAttempt(attempt, task, job));
        });
        return outcome == null ? ClaimOutcome.skipped() : outcome;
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
        String jobUuidForTrigger = attempt.getJobUuid() != null ? attempt.getJobUuid() : claimed.task().getJobUuid();
        List<MemoryStatusUpdate> deferredUpdates = new ArrayList<>();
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
                        taskStatusBefore, null, true, trigger, now, deferredUpdates);
            });
            // 所有内存状态更新都在事务提交之后做
            applyMemoryStatusUpdates(deferredUpdates);
            if (outcome != null) {
                AdminFetchTask task = claimed.task();
                fetchTaskStatusService.updateStatus(task.getTaskUuid(), task.getTaskName(), task.getTaskSubType(),
                        FetchStatuses.toInMemoryStatus(outcome), 0, message);
            }
            triggerDispatchAfterAttemptTerminal(jobUuidForTrigger);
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
                if (job != null && !FetchStatuses.isActiveJobStatus(job.getStatus())
                        && !FetchStatuses.isTerminalJobStatus(job.getStatus())) {
                    // 活跃批次和终态批次（人工重试）都允许开始执行；仅拒绝 CANCELLING 等中间状态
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
            log.info("迟到/未知的开始消息：尝试不存在 taskUuid={} attemptUuid={} attemptNo={} reason={}",
                    null, attemptUuid, null, "attempt_not_found");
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
                log.info("迟到/重复的开始消息：尝试不存在，忽略 taskUuid={} attemptUuid={} attemptNo={} reason={}",
                        taskUuid, attemptUuid, null, "attempt_not_found");
                return false;
            }
            String attemptStatus = freshAttempt.getStatus();
            if (FetchStatuses.PENDING.equals(attemptStatus)) {
                int rows = attemptDao.markStarted(attemptUuid, now, now);
                if (rows != 1) {
                    log.info("迟到/重复的开始消息：尝试已不是 PENDING，忽略 taskUuid={} attemptUuid={} attemptNo={} reason={}",
                            taskUuid, attemptUuid, freshAttempt.getAttemptNo(), "attempt_status_changed");
                    return false;
                }
            } else if (!FetchStatuses.RUNNING.equals(attemptStatus)) {
                // 尝试已进入终态（取消、超时、租约过期）或 CANCELLING：迟到开始消息，忽略状态更新。
                // 其中「租约过期导致的终态」是事件写入规则的例外：写一条 ATTEMPT_RESULT 拒绝事件（同尝试同 reportType 只写一次）。
                if (!handleLateMessageForLeaseExpiredInTx(jobUuid, taskUuid, freshAttempt,
                        REJECTION_REPORT_TYPE_STARTED, payload, null, now)) {
                    log.info("迟到开始消息：尝试状态已不是 PENDING/RUNNING（{}），忽略 taskUuid={} attemptUuid={} attemptNo={} reason={}",
                            attemptStatus, taskUuid, attemptUuid, freshAttempt.getAttemptNo(), "attempt_not_running");
                }
                return false;
            }
            if (task == null) {
                log.info("开始消息对应任务不存在，忽略 taskUuid={} attemptUuid={} attemptNo={} reason={}",
                        taskUuid, attemptUuid, freshAttempt.getAttemptNo(), "task_not_found");
                return false;
            }
            if (heartbeatAtMillis != null) {
                attemptDao.updateHeartbeatIfRunning(attemptUuid, fromEpochMillis(heartbeatAtMillis), now);
            }
            // 任务 PENDING→RUNNING 的条件更新影响 1 行，才写 STARTED / STATUS_CHANGED 事件；
            // 重复的 started 消息或任务已终态时影响 0 行，只记日志。
            int taskRows = taskDao.markRunningIfPending(task.getTaskUuid(), now);
            if (taskRows != 1) {
                log.info("迟到/重复的开始消息：任务已不是 PENDING，忽略 taskUuid={} attemptUuid={} attemptNo={} reason={}",
                        taskUuid, attemptUuid, freshAttempt.getAttemptNo(), "task_not_pending");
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
        JSONObject errorDetailObj = payload.getJSONObject("error_detail");
        boolean preserveFullValidationMessage = errorDetailObj != null
                && FetchErrorCategory.INVALID_PARAM.name().equals(errorDetailObj.getString("errorCategory"))
                && "ts_codes".equals(errorDetailObj.getString("parameter"));
        // 名录外指数代码必须在任务详情中完整保留；其他任务消息仍按原上限截断。
        String message = preserveFullValidationMessage
                ? FetchTextSanitizer.redact(payload.getString("message"))
                : FetchTextSanitizer.sanitizeMessage(payload.getString("message"), settings.getLogMaxChars());
        String payloadCompletion = normalizeCompletion(payload.getString("completion_status"));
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
        List<MemoryStatusUpdate> deferredUpdates = new ArrayList<>();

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
                    return handleLateAttemptResultInTx(jobUuid, taskUuid, attemptUuid, attemptSnapshot,
                            reportedStatus, payload, now);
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
                        return handleLateAttemptResultInTx(jobUuid, taskUuid, attemptUuid, attemptSnapshot,
                                reportedStatus, payload, now);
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
                        return handleLateAttemptResultInTx(jobUuid, taskUuid, attemptUuid, attemptSnapshot,
                                reportedStatus, payload, now);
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
                        return handleLateAttemptResultInTx(jobUuid, taskUuid, attemptUuid, attemptSnapshot,
                                reportedStatus, payload, now);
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
                            taskStatusBefore, finalLimitDetail, true, "result_message", now, deferredUpdates);
                }
            }
        });

        // 所有内存状态更新都在事务提交之后执行
        applyMemoryStatusUpdates(deferredUpdates);
        if (inMemoryStatus != null) {
            AdminFetchTask t = taskDao.getByTaskUuid(taskUuid);
            String taskName = taskNameFromPayload != null ? taskNameFromPayload : (t != null ? t.getTaskName() : null);
            Integer subType = taskSubTypeFromPayload != null ? taskSubTypeFromPayload : (t != null ? t.getTaskSubType() : null);
            fetchTaskStatusService.updateStatus(taskUuid, taskName, subType,
                    FetchStatuses.toInMemoryStatus(inMemoryStatus), finalFetched, finalMessage);
        }
        if (inMemoryStatus != null) {
            // 一次尝试已结束（无论成功/失败/取消），若批次仍有名额且间隔已到，立刻补派下一轮。
            AdminFetchTask t = taskDao.getByTaskUuid(taskUuid);
            String jobUuidForTrigger = snapshotJobUuid != null ? snapshotJobUuid : (t != null ? t.getJobUuid() : null);
            triggerDispatchAfterAttemptTerminal(jobUuidForTrigger);
        }
    }

    /**
     * 旧 v1 结果消息（没有 attempt_uuid）兼容分支：按 taskUuid 条件更新任务；事件 job_uuid 允许为 null。
     */
    /**
     * 迟到结果（尝试条件更新影响 0 行）的统一处理：
     * 如果尝试是因为租约过期被标成终态，写一条拒绝事件（同任务/同尝试/同 reportType 只写一次）；
     * 普通迟到/重复结果只记日志（带 taskUuid、attemptUuid、attemptNo、reason 四个字段），不写事件。
     */
    private String handleLateAttemptResultInTx(String jobUuid, String taskUuid, String attemptUuid,
                                               AdminFetchAttempt attemptSnapshot, String reportedStatus,
                                               JSONObject payload, OffsetDateTime now) {
        AdminFetchAttempt fresh = attemptDao.getByAttemptUuid(attemptUuid);
        AdminFetchAttempt effective = fresh != null ? fresh : attemptSnapshot;
        if (handleLateMessageForLeaseExpiredInTx(jobUuid, taskUuid, effective, REJECTION_REPORT_TYPE_RESULT,
                payload, reportedStatus, now)) {
            return null;
        }
        log.info("迟到/重复结果：尝试状态已变化，丢弃 taskUuid={} attemptUuid={} attemptNo={} reportedStatus={} reason={}",
                taskUuid, attemptUuid,
                effective != null ? effective.getAttemptNo() : null,
                reportedStatus, "late_or_duplicate");
        return null;
    }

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
                                           String trigger, OffsetDateTime now,
                                           List<MemoryStatusUpdate> deferredUpdates) {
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
            onFinalTaskFailureInTx(job, attempt, errorSummary, message, now, deferredUpdates);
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
     *
     * <p><b>终态批次人工重试的既定行为：</b>终态批次（SUCCESS/FAILURE/PARTIAL_SUCCESS/CANCELLED/TIMEOUT）
     * 即使还有剩余自动重试次数，人工重试出来的新尝试再次遇到瞬时错误也会直接进入最终失败，
     * 不会自动重试。原因是终态批次不允许被改回 RUNNING，也不应该由后台扫描自动继续重试；
     * 需要再次重试时由管理员显式调用人工重试接口。</p>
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
                                        String errorSummary, String message, OffsetDateTime now,
                                        List<MemoryStatusUpdate> deferredUpdates) {
        if (job == null) {
            return;
        }
        String jobUuid = job.getJobUuid();
        // SQL 层用 status IN ('PENDING','RUNNING','CANCELLING') 保护：终态批次人工重试再次失败时
        // incrementFailureCounters 影响 0 行，这里直接返回，不改终态批次的失败计数/状态/停止字段。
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
                settings, failingAttempt, now, deferredUpdates);
    }

    /**
     * 执行失败阈值停止动作：把批次置为 CANCELLING/FAILURE_THRESHOLD，写批次级事件，
     * 把其余 PENDING 任务条件更新为 CANCELLED、RUNNING 任务条件更新为 CANCELLING，
     * 写 Redis 取消标志 GRACEFUL，并处理等待重试的尝试。
     */
    private void requestStopForFailureThresholdInTx(AdminFetchJob job, String stopTrigger, int consecutive, int total,
                                                    String firstErrorSummary, String lastErrorSummary,
                                                    AdminFetchSettings settings, AdminFetchAttempt failingAttempt,
                                                    OffsetDateTime now, List<MemoryStatusUpdate> deferredUpdates) {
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
                if (deferredUpdates != null) {
                    deferredUpdates.add(new MemoryStatusUpdate(pt.getTaskUuid(), pt.getTaskName(), pt.getTaskSubType(),
                            "cancelled", null, stopMessage));
                }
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
                if (deferredUpdates != null) {
                    deferredUpdates.add(new MemoryStatusUpdate(rt.getTaskUuid(), rt.getTaskName(), rt.getTaskSubType(),
                            "cancelling", null, stopMessage));
                }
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
        List<MemoryStatusUpdate> deferredUpdates = new ArrayList<>();
        Map<String, Object> result = txTemplate.execute(status ->
                cancelJobInTx(jobUuid, finalMode, finalReason, actor, deferredUpdates));
        // 只有事务提交成功后，才把任务状态写入内存状态服务
        applyMemoryStatusUpdates(deferredUpdates);
        return result;
    }

    private Map<String, Object> cancelJobInTx(String jobUuid, String mode, String reason, String actor,
                                              List<MemoryStatusUpdate> deferredUpdates) {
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
                            if (cancelPendingTaskInTx(task, FetchRedisStateService.MODE_FORCE, defaultCancelMessage(safeReason, false), actor, now, deferredUpdates)) {
                                cancelled++;
                            }
                        } else if (FetchStatuses.RUNNING.equals(task.getStatus())) {
                            if (forceCancelRunningTaskInTx(task, safeReason, actor, now, deferredUpdates)) {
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
                    if (cancelPendingTaskInTx(task, mode, defaultCancelMessage(safeReason, false), actor, now, deferredUpdates)) {
                        cancelledTasks++;
                    }
                } else if (FetchStatuses.RUNNING.equals(task.getStatus())) {
                    if (FetchRedisStateService.MODE_FORCE.equals(mode)) {
                        if (forceCancelRunningTaskInTx(task, safeReason, actor, now, deferredUpdates)) {
                            cancelledTasks++;
                        }
                    } else {
                        if (gracefulCancelRunningTaskInTx(task, actor, now, deferredUpdates)) {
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

    private boolean cancelPendingTaskInTx(AdminFetchTask task, String mode, String message, String actor, OffsetDateTime now,
                                          List<MemoryStatusUpdate> deferredUpdates) {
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
        if (deferredUpdates != null) {
            deferredUpdates.add(new MemoryStatusUpdate(task.getTaskUuid(), task.getTaskName(), task.getTaskSubType(),
                    "cancelled", null, message));
        }
        return true;
    }

    private boolean gracefulCancelRunningTaskInTx(AdminFetchTask task, String actor, OffsetDateTime now,
                                                  List<MemoryStatusUpdate> deferredUpdates) {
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
        if (deferredUpdates != null) {
            deferredUpdates.add(new MemoryStatusUpdate(task.getTaskUuid(), task.getTaskName(), task.getTaskSubType(),
                    "cancelling", null, null));
        }
        return true;
    }

    private boolean forceCancelRunningTaskInTx(AdminFetchTask task, String safeReason, String actor, OffsetDateTime now,
                                               List<MemoryStatusUpdate> deferredUpdates) {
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
        if (deferredUpdates != null) {
            deferredUpdates.add(new MemoryStatusUpdate(task.getTaskUuid(), task.getTaskName(), task.getTaskSubType(),
                    "cancelled", null, message));
        }
        return true;
    }

    // ==================== 人工重试（§4.5） ====================

    /**
     * 旧 v1 批量重试端点 {@code POST /admin/fetch-tasks:retry}：
     * 对每条任务在同一 task_uuid 下创建新尝试（不再新建任务行）。
     *
     * <p>异常传播：按管理员配额超限时抛出 {@link FetchApiException}（HTTP 429、错误码 QUOTA_EXCEEDED），
     * 它会直接向上抛给控制器，不再被包装成某一条任务的失败结果，这样控制器能返回 429。
     * 注意这里每条任务各自在独立事务里处理：如果一次传入跨批次的多个任务，可能出现前面的任务已经
     * 重试成功（它的状态更新和尝试插入已经提交）、后面的任务才触发配额 429 的情况。
     * 保持现有逐条处理语义，不回滚前面已成功的任务，调用方看到 429 时需要知道可能已经部分成功。</p>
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
            } catch (FetchApiException e) {
                // 配额超限等业务异常必须继续向上抛，控制器才能返回 429 / 对应错误码
                throw e;
            } catch (Exception e) {
                log.error("人工重试任务异常 sourceTaskUuid={}", sourceTaskUuid, e);
                results.add(retryErrorResult(sourceTaskUuid, "retry failed: " + e.getMessage()));
            }
        }
        return results;
    }

    /**
     * 批次失败任务重试端点 {@code POST /admin/fetch-jobs/{jobUuid}:retry-failures}。
     *
     * <p>配额超限时同样直接抛出 {@link FetchApiException}（HTTP 429、QUOTA_EXCEEDED）给控制器。
     * 该端点重试的都是同一个批次里的失败任务：第一条任务通过配额检查后，任务变回 PENDING，
     * 这个批次就占住了名额，后面同批次的任务看到批次已占名额就不会再重复检查配额，
     * 所以正常情况下不会出现「前面已重试成功、后面才 429」。只有极端情况下（例如第一条重试任务
     * 在后续循环开始前已经被执行侧快速结束、批次再次不再占名额），后面任务才可能再次检查配额并 429；
     * 这时同样按上面的异常传播规则返回 429，前面已成功的任务已经提交、不会回滚。</p>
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
            } catch (FetchApiException e) {
                // 配额超限等业务异常必须继续向上抛，控制器才能返回 429 / 对应错误码
                throw e;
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
        } catch (FetchApiException e) {
            // 配额超限等业务异常原样向上抛给控制器（HTTP 429 + QUOTA_EXCEEDED），
            // 不能像普通异常那样吞成单任务失败结果，否则控制器拿不到正确的状态码和错误码
            throw e;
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

        // 人工重试也受按管理员并发配额约束：终态批次不能靠反复人工重试绕过 user_running_job_limit。
        // 只在批次当前还没有占用名额时才检查配额；配额超限会抛 429 并让当前事务整体回滚，
        // 因此任务的 PENDING 更新和新尝试插入都不会发生。旧 v1 单任务（job == null）不做配额检查。
        if (job != null) {
            enforceQuotaForRetryIfBatchNotYetCounted(job, jobUuid);
        }

        // 负责人 2026-12-19 裁定：不批准终态批次恢复为 RUNNING。
        // 批次保持原终态与完成/停止/取消字段，人工重试只在这条任务下创建新尝试，
        // 计数刷新由 AdminFetchJobCounterService 的终态分支只更新计数字段完成。
        Integer maxNo = attemptDao.maxAttemptNoByTaskUuid(sourceTaskUuid);
        int nextNo = (maxNo == null ? 0 : maxNo) + 1;
        String attemptUuid = UUID.randomUUID().toString();

        // 任务改回 PENDING 时必须清掉上一次执行留下的 finished_at，否则页面上重试中的任务仍显示旧的结束时间
        int taskRows = taskDao.updateStatusAndClearFinishedAt(sourceTaskUuid, FetchStatuses.PENDING, now, List.of(status));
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
        // 人工重试先创建 PENDING 尝试，但此时还没拿到批次并发名额/没真正派发：
        // dispatched_at 保持 NULL，等统一派发入口检查额度通过后再写入实际派发时间。
        attempt.setDispatchedAt(null);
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

    /**
     * 人工重试的按管理员并发配额检查。
     *
     * <p>配额口径与创建路径完全一致：一个批次下只要还有 PENDING / RUNNING / CANCELLING 的任务，
     * 这个批次就占用一个名额。能走到这里的任务已经是可重试的终态（FAILURE / CANCELLED / TIMEOUT），
     * 不属于上面三种状态，所以：</p>
     * <ul>
     *   <li>批次里还有别的活跃任务（countByJobUuidAndStatuses &gt; 0）时，这个批次已经占着名额，
     *       同一批次内的重试不会增加占用，直接放行，不再检查管理员总配额；</li>
     *   <li>批次里没有任何活跃任务时（例如终态批次里的任务全部失败），这次重试会让批次重新占用一个名额，
     *       所以要先拿创建人对应的管理员配额咨询锁，再在同一事务里统计该管理员当前活跃批次数并和
     *       user_running_job_limit 比较；达到或超过上限就抛 429 QUOTA_EXCEEDED，事务回滚，
     *       任务状态和尝试表都不会被修改。</li>
     * </ul>
     *
     * <p><b>加锁顺序（为什么不会死锁）：</b>创建路径固定是「幂等键锁 → 管理员配额锁」，而且创建事务只插入
     * 新的批次/任务行，不会去锁已有的批次行或任务行；这里人工重试固定是
     * 「批次行锁 → 任务行锁 → 管理员配额锁」，也不拿幂等键锁。因此持有配额锁的创建事务不会反过来等待
     * 人工重试已经持有的批次行/任务行锁，两条路径之间不会形成循环等待。</p>
     */
    private void enforceQuotaForRetryIfBatchNotYetCounted(AdminFetchJob job, String jobUuid) {
        String createdBy = job.getCreatedBy();
        if (createdBy == null || createdBy.isBlank()) {
            // 早期历史批次可能没有创建人，没法归属到任何管理员；保持原有行为，不做配额检查
            log.info("批次缺少创建人，跳过人工重试的管理员配额检查 jobUuid={}", jobUuid);
            return;
        }
        int activeTaskCount = taskDao.countByJobUuidAndStatuses(jobUuid, FetchStatuses.NON_TERMINAL);
        if (activeTaskCount > 0) {
            // 批次已经占着名额（例如批次里还有另一个 PENDING/RUNNING/CANCELLING 任务），
            // 同一批次内的重试不重复占用名额，也不需要再检查管理员总配额
            return;
        }
        // 与创建路径使用同一把管理员配额咨询锁（命名空间和配额键算法都相同），
        // 保证人工重试和创建批次同时发生时，双方统计到的活跃批次数是串行且一致的
        fetchAdvisoryLockDao.acquireXactLock(FetchAdvisoryLockKeys.QUOTA_NAMESPACE,
                FetchAdvisoryLockKeys.quotaKey(createdBy));
        AdminFetchSettings settings = adminFetchConfig.current();
        int activeJobs = jobDao.countActiveByCreatedBy(createdBy);
        int quotaLimit = Math.max(1, settings.userRunningJobLimit());
        if (activeJobs >= quotaLimit) {
            throw FetchApiException.tooManyRequests("QUOTA_EXCEEDED",
                    "当前活跃批次数 " + activeJobs + " 已达到用户上限 " + quotaLimit + "，请等待现有批次结束后再重试");
        }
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

    /**
     * 把人工重试已经创建好、尚未派发的 PENDING 尝试交给统一派发入口异步处理。
     *
     * <p>不再直接调用 {@code executeClaimedAttempt} 绕过批次额度：改为按批次跑一轮
     * {@link #runDispatchRound}，由 {@link #claimExistingAttempt} 在事务里检查并占用
     * worker_threads 并发名额与 task_interval_ms 间隔，和其他派发入口共享同一份额度。
     * 额度不足或间隔未到时由调度器安全地安排下一轮。</p>
     */
    public void enqueueExistingAttemptAsync(String attemptUuid, String trigger) {
        Runnable runnable = () -> {
            try {
                AdminFetchAttempt attempt = attemptDao.getByAttemptUuid(attemptUuid);
                if (attempt == null || !FetchStatuses.PENDING.equals(attempt.getStatus())
                        || attempt.getDispatchedAt() != null) {
                    return;
                }
                String jobUuid = attempt.getJobUuid();
                AdminFetchTask task = taskDao.getByTaskUuid(attempt.getTaskUuid());
                if (jobUuid == null && task != null) {
                    jobUuid = task.getJobUuid();
                }
                if (jobUuid == null) {
                    // 旧 v1 单任务（不归属批次）：没有批次额度概念，保持原来的直接派发行为
                    dispatchLegacyExistingAttempt(attempt, task, trigger);
                    return;
                }
                AdminFetchJob job = jobDao.getByJobUuid(jobUuid);
                if (job == null) {
                    log.info("批次不存在，放弃派发已创建尝试 attemptUuid={} jobUuid={}", attemptUuid, jobUuid);
                    return;
                }
                int workerThreads = Math.max(1, executionOptionsService.workerThreads(job));
                int intervalMs = Math.max(0, executionOptionsService.taskIntervalMs(job));
                runDispatchRound(jobUuid, workerThreads, intervalMs, trigger);
            } catch (Exception e) {
                log.error("异步派发已创建尝试失败 attemptUuid={}", attemptUuid, e);
            }
        };
        fetchJobDispatchExecutor.execute(runnable);
    }

    /**
     * 旧 v1 单任务（不归属批次）的人工重试尝试：没有批次并发/间隔额度，保持原直接派发行为。
     */
    private void dispatchLegacyExistingAttempt(AdminFetchAttempt attempt, AdminFetchTask task, String trigger) {
        if (task == null || !FetchStatuses.PENDING.equals(task.getStatus())) {
            return;
        }
        OffsetDateTime now = OffsetDateTime.now();
        Integer marked = txTemplate.execute(status -> attemptDao.markDispatched(attempt.getAttemptUuid(), now, now));
        if (marked == null || marked != 1) {
            return;
        }
        attempt.setDispatchedAt(now);
        attempt.setUpdatedAt(now);
        executeClaimedAttempt(new ClaimedAttempt(attempt, task, null), trigger);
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
     * 扫描到期的自动重试：按批次分组，交给该批次的统一派发轮次处理。
     *
     * <p>到期重试和普通待派发任务共用同一份 worker_threads / task_interval_ms 额度：
     * 只有真正确认占用额度并创建新尝试时才清 next_retry_at；额度不够时保留到期状态，
     * 该批次本轮提前结束，由调度器触发下一轮再来。</p>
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
        Set<String> activeJobUuids = new LinkedHashSet<>();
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
                if (task.getJobUuid() == null) {
                    // 旧 v1 单任务（不归属批次）：保持旧行为，不受批次额度限制
                    ClaimOutcome claim = claimCandidateTask(null, task.getTaskUuid(), "retry",
                            Integer.MAX_VALUE, 0, true, attempt.getAttemptUuid());
                    if (claim.status() == ClaimStatus.CLAIMED && claim.claimed() != null) {
                        executeClaimedAttempt(claim.claimed(), "retry");
                    }
                    continue;
                }
                AdminFetchJob job = jobDao.getByJobUuid(task.getJobUuid());
                if (job == null || !FetchStatuses.isActiveJobStatus(job.getStatus())) {
                    attemptDao.clearNextRetryAtIfSet(attempt.getAttemptUuid(), now);
                    continue;
                }
                activeJobUuids.add(task.getJobUuid());
            } catch (Exception e) {
                log.error("处理到期重试异常 attemptUuid={}", attempt.getAttemptUuid(), e);
            }
        }
        for (String jobUuid : activeJobUuids) {
            try {
                AdminFetchJob job = jobDao.getByJobUuid(jobUuid);
                if (job == null || !FetchStatuses.isActiveJobStatus(job.getStatus())) {
                    continue;
                }
                int workerThreads = Math.max(1, executionOptionsService.workerThreads(job));
                int intervalMs = Math.max(0, executionOptionsService.taskIntervalMs(job));
                runDispatchRound(jobUuid, workerThreads, intervalMs, "retry");
            } catch (Exception e) {
                log.error("按批次处理到期重试异常 jobUuid={}", jobUuid, e);
            }
        }
    }

    // ==================== 后台扫描：PENDING 补偿派发（FetchLeaseRecoveryJob） ====================

    /**
     * 活跃批次（PENDING/RUNNING）下仍为 PENDING、且没有任何活跃尝试、也不在等待重试的任务，补做派发；
     * 同时补派终态批次里人工重试创建但尚未派发的 PENDING 尝试（例如进程重启前没来得及触发下一轮）。
     * 每个批次只跑一轮非阻塞派发，同样受 worker_threads / task_interval_ms 限制；
     * 额度不够或间隔未到时由调度器继续触发下一轮，本扫描作为进程重启/漏触发时的兜底入口。
     */
    public void runPendingCompensationScan() {
        Set<String> jobUuids = new LinkedHashSet<>();
        try {
            List<AdminFetchJob> jobs = jobDao.listByStatuses(FetchStatuses.ACTIVE_JOB_STATUSES, RECOVERY_JOB_SCAN_LIMIT);
            if (jobs != null) {
                for (AdminFetchJob job : jobs) {
                    if (job != null && job.getJobUuid() != null && !job.getJobUuid().isBlank()) {
                        jobUuids.add(job.getJobUuid());
                    }
                }
            }
        } catch (Exception e) {
            log.error("查询活跃批次失败", e);
        }
        try {
            List<String> pendingJobUuids = attemptDao.listPendingUndispatchedJobUuids(RECOVERY_JOB_SCAN_LIMIT);
            if (pendingJobUuids != null) {
                for (String jobUuid : pendingJobUuids) {
                    if (jobUuid != null && !jobUuid.isBlank()) {
                        jobUuids.add(jobUuid);
                    }
                }
            }
        } catch (Exception e) {
            log.error("查询待派发人工重试批次失败", e);
        }
        for (String jobUuid : jobUuids) {
            try {
                AdminFetchJob job = jobDao.getByJobUuid(jobUuid);
                if (job == null) {
                    continue;
                }
                boolean activeJob = FetchStatuses.isActiveJobStatus(job.getStatus());
                boolean terminalJob = FetchStatuses.isTerminalJobStatus(job.getStatus());
                if (!activeJob && !terminalJob) {
                    continue;
                }
                if (terminalJob) {
                    List<AdminFetchAttempt> pendingManualRetries =
                            attemptDao.listPendingUndispatchedByJobUuid(jobUuid, 1);
                    if (pendingManualRetries == null || pendingManualRetries.isEmpty()) {
                        continue;
                    }
                }
                int workerThreads = Math.max(1, executionOptionsService.workerThreads(job));
                int intervalMs = Math.max(0, executionOptionsService.taskIntervalMs(job));
                runDispatchRound(jobUuid, workerThreads, intervalMs, "pending_compensation");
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
                List<MemoryStatusUpdate> deferredUpdates = new ArrayList<>();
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
                            taskStatusBefore, null, true, "pending_timeout", nowTx, deferredUpdates);
                });
                // 事务提交后才写内存状态
                applyMemoryStatusUpdates(deferredUpdates);
                if (outcome != null) {
                    fetchTaskStatusService.updateStatus(attempt.getTaskUuid(),
                            taskSnapshot != null ? taskSnapshot.getTaskName() : null,
                            taskSnapshot != null ? taskSnapshot.getTaskSubType() : null,
                            FetchStatuses.toInMemoryStatus(outcome), null, "执行程序未确认开始（派发超时）");
                }
                triggerDispatchAfterAttemptTerminal(jobUuid);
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
                List<MemoryStatusUpdate> deferredUpdates = new ArrayList<>();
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
                            taskStatusBefore, null, true, "lease_expired", nowTx, deferredUpdates);
                });
                // 事务提交后才写内存状态
                applyMemoryStatusUpdates(deferredUpdates);
                if (outcome != null) {
                    fetchTaskStatusService.updateStatus(attempt.getTaskUuid(),
                            taskSnapshot != null ? taskSnapshot.getTaskName() : null,
                            taskSnapshot != null ? taskSnapshot.getTaskSubType() : null,
                            FetchStatuses.toInMemoryStatus(outcome), null, "心跳超时，租约过期");
                }
                triggerDispatchAfterAttemptTerminal(jobUuidSnapshot);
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
