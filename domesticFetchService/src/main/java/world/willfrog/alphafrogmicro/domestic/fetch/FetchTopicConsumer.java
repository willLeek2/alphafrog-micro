package world.willfrog.alphafrogmicro.domestic.fetch;

import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.rabbitmq.client.Channel;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import lombok.extern.slf4j.Slf4j;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.amqp.support.AmqpHeaders;
import org.springframework.messaging.handler.annotation.Header;
import org.springframework.stereotype.Service;
import com.alibaba.ttl.threadpool.TtlExecutors;
import org.springframework.beans.factory.annotation.Value;
import world.willfrog.alphafrogmicro.common.lane.LaneQueueNames;
import world.willfrog.alphafrogmicro.common.utils.DateConvertUtils;
import world.willfrog.alphafrogmicro.common.utils.TsCodeListParser;
import world.willfrog.alphafrogmicro.domestic.fetch.config.DomesticFetchRabbitConfig;
import world.willfrog.alphafrogmicro.domestic.fetch.rag.RagAnnouncementFetchJob;
import world.willfrog.alphafrogmicro.domestic.fetch.rag.RagResearchReportFetchJob;
import world.willfrog.alphafrogmicro.domestic.fetch.tiingo.FetchLaneScope;
import world.willfrog.alphafrogmicro.domestic.fetch.tiingo.TiingoFetchParams;
import world.willfrog.alphafrogmicro.domestic.fetch.tiingo.TiingoUsMarketFetchJob;
import world.willfrog.alphafrogmicro.domestic.idl.*;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import world.willfrog.alphafrogmicro.common.fetchconfig.AdminFetchConfig;
import world.willfrog.alphafrogmicro.common.fetchconfig.AdminFetchSettings;
import world.willfrog.alphafrogmicro.common.fetchcontrol.FetchErrorCategory;

/**
 * RabbitMQ 抓取任务消费端。
 * 接收 FETCH_TASK_QUEUE 的消息后立刻 ACK，转交内部线程池异步执行，
 * 避免阻塞 RabbitMQ Listener 导致超时。
 *
 * 参数解析已统一委托给 {@link FetchTaskParamResolver}，按 JSON Catalog 配置自动提取、
 * 转换并应用默认值。日期参数在 Catalog 中统一为 yyyyMMdd 字符串；对于仍依赖 long 时间戳的
 * 旧 Dubbo 接口，本类通过 {@link #dateToTs(Object)} 做兼容转换。
 */
@Service
@Slf4j
public class FetchTopicConsumer {

    private final DomesticIndexFetchServiceImpl domesticIndexFetchService;
    private final DomesticFundFetchServiceImpl domesticFundFetchService;
    private final DomesticStockFetchServiceImpl domesticStockFetchService;
    private final DomesticTradeCalendarFetchService domesticTradeCalendarFetchService;
    private final RagAnnouncementFetchJob annJob;
    private final RagResearchReportFetchJob reportJob;
    private final TiingoUsMarketFetchJob tiingoUsMarketFetchJob;
    private final RabbitTemplate rabbitTemplate;
    private final FetchTaskParamResolver paramResolver;
    private final TushareRequestTraceService traceService;
    private final FetchTaskLeaseManager leaseManager;
    private final FetchAttemptHeartbeatDao attemptDao;
    private final AdminFetchConfig adminFetchConfig;

    @Value("${AF_LANE_TRAFFIC_SCOPE_ID:}")
    private String trafficScopeId;

    // 异步任务执行线程池
    private ExecutorService taskExecutor;
    // 跟踪正在执行的任务（taskUuid -> 可中断的 Future；finally 用 remove(taskUuid, future) 防覆盖）
    private final ConcurrentHashMap<String, Future<?>> runningTasks = new ConcurrentHashMap<>();
    // 维护调度（续租约、心跳写回、取消标志轮询、运行时长看护）按 runKey 索引的运行态
    private final ConcurrentHashMap<String, RunningTask> runningRunStates = new ConcurrentHashMap<>();
    private final AtomicLong runSequence = new AtomicLong();

    // 共享的租约/心跳/取消维护调度线程
    private ScheduledExecutorService maintenanceScheduler;

    /** 支持的任务名称 -> 允许的子类型；空集合表示不限子类型。 */
    private static final Map<String, Set<Integer>> SUPPORTED_TASK_SUBTYPES = new HashMap<>();

    static {
        SUPPORTED_TASK_SUBTYPES.put("index_info", Set.of(1));
        SUPPORTED_TASK_SUBTYPES.put("index_quote", Set.of(1, 2, 3));
        SUPPORTED_TASK_SUBTYPES.put("index_weight", Set.of(1, 3, 4));
        SUPPORTED_TASK_SUBTYPES.put("index_daily_basic", Set.of(1, 2, 3));
        SUPPORTED_TASK_SUBTYPES.put("sw_industry_classify", Set.of(1));
        SUPPORTED_TASK_SUBTYPES.put("sw_industry_member", Set.of(1));
        SUPPORTED_TASK_SUBTYPES.put("sw_industry_daily", Set.of(1, 2, 3));
        SUPPORTED_TASK_SUBTYPES.put("ci_index_member", Set.of(1));
        SUPPORTED_TASK_SUBTYPES.put("ci_industry_daily", Set.of(1, 2, 3));
        SUPPORTED_TASK_SUBTYPES.put("fund_info", Set.of(1));
        SUPPORTED_TASK_SUBTYPES.put("fund_nav", Set.of(1, 2));
        SUPPORTED_TASK_SUBTYPES.put("fund_portfolio", Set.of(1));
        SUPPORTED_TASK_SUBTYPES.put("fund_company", Set.of(1));
        SUPPORTED_TASK_SUBTYPES.put("fund_manager", Set.of(1));
        SUPPORTED_TASK_SUBTYPES.put("fund_share", Set.of(1, 3));
        SUPPORTED_TASK_SUBTYPES.put("etf_share_size", Set.of(1, 3));
        SUPPORTED_TASK_SUBTYPES.put("etf_basic", Set.of(1));
        SUPPORTED_TASK_SUBTYPES.put("etf_daily", Set.of(1, 2));
        SUPPORTED_TASK_SUBTYPES.put("etf_adj", Set.of(2));
        SUPPORTED_TASK_SUBTYPES.put("trade_calendar", Set.of(1));
        SUPPORTED_TASK_SUBTYPES.put("stock_info", Set.of(1));
        SUPPORTED_TASK_SUBTYPES.put("stock_daily", Set.of(1, 3));
        SUPPORTED_TASK_SUBTYPES.put("stock_quote", Set.of(1));
        SUPPORTED_TASK_SUBTYPES.put("stock_income", Set.of(1));
        SUPPORTED_TASK_SUBTYPES.put("stock_balancesheet", Set.of(1));
        SUPPORTED_TASK_SUBTYPES.put("stock_cashflow", Set.of(1));
        SUPPORTED_TASK_SUBTYPES.put("stock_forecast", Set.of(1));
        SUPPORTED_TASK_SUBTYPES.put("stock_express", Set.of(1));
        SUPPORTED_TASK_SUBTYPES.put("stock_report_rc", Set.of(1));
        SUPPORTED_TASK_SUBTYPES.put("stock_moneyflow", Set.of(1, 3));
        SUPPORTED_TASK_SUBTYPES.put("stock_top10_holders", Set.of(1));
        SUPPORTED_TASK_SUBTYPES.put("stock_share_float", Set.of(1));
        SUPPORTED_TASK_SUBTYPES.put("daily_basic", Set.of(1));
        SUPPORTED_TASK_SUBTYPES.put("adj_factor", Set.of(1));
        SUPPORTED_TASK_SUBTYPES.put("cb_daily", Set.of(1));
        SUPPORTED_TASK_SUBTYPES.put("stk_ah_comparison", Set.of(1));
        SUPPORTED_TASK_SUBTYPES.put("fina_indicator", Set.of(1));
        SUPPORTED_TASK_SUBTYPES.put("rag_ann_fetch", Set.of());
        SUPPORTED_TASK_SUBTYPES.put("rag_report_fetch", Set.of());
        SUPPORTED_TASK_SUBTYPES.put("stock_dividend", Set.of(1, 2, 3));
        SUPPORTED_TASK_SUBTYPES.put("stk_limit", Set.of(1, 2));
        SUPPORTED_TASK_SUBTYPES.put("stock_namechange", Set.of(1, 2));
        SUPPORTED_TASK_SUBTYPES.put("tiingo_us_window1", Set.of(1));
        SUPPORTED_TASK_SUBTYPES.put("tiingo_us_window2", Set.of(1));
    }

    public FetchTopicConsumer(DomesticIndexFetchServiceImpl domesticIndexFetchService,
                              DomesticFundFetchServiceImpl domesticFundFetchService,
                              DomesticStockFetchServiceImpl domesticStockFetchService,
                              DomesticTradeCalendarFetchService domesticTradeCalendarFetchService,
                              RagAnnouncementFetchJob annJob,
                              RagResearchReportFetchJob reportJob,
                              TiingoUsMarketFetchJob tiingoUsMarketFetchJob,
                              RabbitTemplate rabbitTemplate,
                              FetchTaskParamResolver paramResolver,
                              TushareRequestTraceService traceService,
                              FetchTaskLeaseManager leaseManager,
                              FetchAttemptHeartbeatDao attemptDao,
                              AdminFetchConfig adminFetchConfig) {
        this.domesticIndexFetchService = domesticIndexFetchService;
        this.domesticFundFetchService = domesticFundFetchService;
        this.domesticStockFetchService = domesticStockFetchService;
        this.domesticTradeCalendarFetchService = domesticTradeCalendarFetchService;
        this.annJob = annJob;
        this.reportJob = reportJob;
        this.tiingoUsMarketFetchJob = tiingoUsMarketFetchJob;
        this.rabbitTemplate = rabbitTemplate;
        this.paramResolver = paramResolver;
        this.traceService = traceService;
        this.leaseManager = leaseManager;
        this.attemptDao = attemptDao;
        this.adminFetchConfig = adminFetchConfig;
    }

    @PostConstruct
    public void init() {
        // 创建线程池：核心线程数 2，最大线程数 4，队列容量 100
        ThreadPoolExecutor raw = new ThreadPoolExecutor(
                2, 4, 60, TimeUnit.SECONDS,
                new LinkedBlockingQueue<>(100),
                new ThreadFactory() {
                    private final AtomicInteger count = new AtomicInteger(0);
                    @Override
                    public Thread newThread(Runnable r) {
                        return new Thread(r, "fetch-task-executor-" + count.incrementAndGet());
                    }
                },
                new ThreadPoolExecutor.CallerRunsPolicy()
        );
        ExecutorService ttl = TtlExecutors.getTtlExecutorService(raw);
        this.taskExecutor = ttl == null ? raw : ttl;

        this.maintenanceScheduler = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "fetch-task-maintenance");
            t.setDaemon(true);
            return t;
        });
        this.maintenanceScheduler.scheduleWithFixedDelay(this::maintenanceTick, 1000, 1000, TimeUnit.MILLISECONDS);
        log.info("Fetch task executor initialized");
    }

    @PreDestroy
    public void shutdown() {
        if (maintenanceScheduler != null) {
            maintenanceScheduler.shutdownNow();
        }
        if (taskExecutor != null && !taskExecutor.isShutdown()) {
            log.info("Shutting down fetch task executor...");
            taskExecutor.shutdown();
            try {
                if (!taskExecutor.awaitTermination(60, TimeUnit.SECONDS)) {
                    taskExecutor.shutdownNow();
                }
            } catch (InterruptedException e) {
                taskExecutor.shutdownNow();
            }
        }
    }

    /**
     * RabbitMQ 监听入口。收到消息后立刻 ACK，然后把实际处理逻辑提交到线程池。
     * <p>提交的是 {@link FutureTask}（ThreadPoolExecutor 返回的可中断 Future），
     * 这样强制取消时 {@code future.cancel(true)} 能真正中断执行线程；旧实现的
     * {@code CompletableFuture.runAsync} 的 cancel(true) 不会中断线程。</p>
     */
    @RabbitListener(queues = "#{@fetchTaskQueue.name}")
    public void listenFetchTask(String message,
                                Channel channel,
                                @Header(AmqpHeaders.DELIVERY_TAG) long tag){
        if (log.isDebugEnabled()) {
            log.debug("Received fetch task: {}", FetchRedaction.redactAndTruncate(message, 2000));
        }

        String taskUuid = null;

        try {
            JSONObject rawMessageJSON = JSONObject.parseObject(message);
            if (rawMessageJSON == null) {
                log.error("Invalid message JSON payload");
                channel.basicNack(tag, false, false);
                return;
            }
            taskUuid = rawMessageJSON.getString("task_uuid");
            String attemptUuid = blankToNull(rawMessageJSON.getString("attempt_uuid"));
            Integer attemptNo = rawMessageJSON.getInteger("attempt_no");
            boolean legacy = attemptUuid == null;

            // 立即确认消息，避免 RabbitMQ 超时
            channel.basicAck(tag, false);

            final String finalTaskUuid = taskUuid;
            String runKey;
            if (attemptUuid != null) {
                runKey = attemptUuid;
            } else {
                runKey = (taskUuid != null ? taskUuid : "anon") + "#legacy#" + runSequence.incrementAndGet();
            }
            RunningTask run = new RunningTask(taskUuid, attemptUuid, attemptNo, legacy, runKey);
            FutureTask<Void> future = new FutureTask<>(() -> {
                try {
                    processFetchTask(message, finalTaskUuid, run);
                } catch (Throwable t) {
                    // processFetchTask 内部已 catch Throwable 并做清理；这里兜底记录极端情况
                    log.error("Fetch task [{}] terminated with uncaught throwable {}: {}", finalTaskUuid,
                            t.getClass().getSimpleName(), FetchRedaction.redact(t.getMessage()));
                }
                return null;
            });
            run.future = future;
            if (taskUuid != null) {
                runningTasks.put(taskUuid, future);
            }
            taskExecutor.execute(future);
        } catch (Exception e) {
            log.error("Failed to process fetch task message", e);
            try {
                channel.basicNack(tag, false, false);
            } catch (Exception nackEx) {
                log.error("Failed to nack message", nackEx);
            }
        }
    }

    /**
     * 共享维护调度：每秒检查一遍正在运行的任务。
     * <ul>
     *   <li>运行时长超过 max_runtime_seconds：标记超时并取消（中断）执行线程；</li>
     *   <li>新尝试：轮询 Redis 取消标志（FORCE 中断线程，GRACEFUL 设置取消标志）、
     *       按 lease_renew_interval_seconds 用 Lua 安全续租、按 heartbeat_writeback_interval_seconds
     *       写回尝试行 heartbeat_at。</li>
     * </ul>
     * 任何单个任务的异常都只记日志，不影响其他任务。
     */
    private void maintenanceTick() {
        try {
            if (runningRunStates.isEmpty()) {
                return;
            }
            long now = System.currentTimeMillis();
            AdminFetchSettings settings = currentSettings();
            int leaseTtlSeconds = Math.max(1, (int) settings.leaseTtlSeconds());
            int renewIntervalSeconds = Math.max(1, (int) settings.leaseRenewIntervalSeconds());
            int heartbeatIntervalSeconds = Math.max(1, (int) settings.heartbeatWritebackIntervalSeconds());
            for (RunningTask run : runningRunStates.values()) {
                FetchTaskContext ctx = run.context;
                if (ctx == null || !run.started) {
                    continue;
                }
                try {
                    long maxRuntimeMillis = ctx.getLimits().maxRuntimeSeconds() * 1000L;
                    if (!ctx.isRuntimeExceeded() && ctx.getElapsedMillis() > maxRuntimeMillis) {
                        log.warn("Fetch task [{}] exceeded max_runtime_seconds={}, interrupting",
                                run.taskUuid, ctx.getLimits().maxRuntimeSeconds());
                        ctx.markRuntimeExceeded();
                        run.interrupt();
                        continue;
                    }
                    if (run.legacy) {
                        continue;
                    }
                    // 取消标志轮询（约 1 秒一次）
                    if (now >= run.nextCancelPollAt) {
                        run.nextCancelPollAt = now + 1000L;
                        String flag = leaseManager.readCancelFlag(run.taskUuid);
                        if (FetchTaskLeaseManager.CANCEL_MODE_FORCE.equals(flag)) {
                            if (!ctx.isForceCancel()) {
                                log.info("Fetch task [{}] attempt [{}] attemptNo={} received FORCE cancel",
                                        run.taskUuid, run.attemptUuid, run.attemptNo);
                            }
                            ctx.markCancelRequested(true);
                            run.interrupt();
                        } else if (FetchTaskLeaseManager.CANCEL_MODE_GRACEFUL.equals(flag)) {
                            if (!ctx.isCancelRequested()) {
                                log.info("Fetch task [{}] attempt [{}] attemptNo={} received GRACEFUL cancel",
                                        run.taskUuid, run.attemptUuid, run.attemptNo);
                            }
                            ctx.markCancelRequested(false);
                        }
                    }
                    // 续租约
                    if (now >= run.nextLeaseRenewAt) {
                        long expiresAt = leaseManager.renewLease(run.taskUuid, run.attemptUuid, run.attemptNo,
                                leaseTtlSeconds);
                        if (expiresAt > 0) {
                            run.leaseExpiresAt = expiresAt;
                            run.nextLeaseRenewAt = now + renewIntervalSeconds * 1000L;
                        } else if (expiresAt == FetchTaskLeaseManager.RENEW_FAILED_REDIS_ERROR) {
                            // Redis 暂时异常：不立刻自杀，下一轮（1 秒后）重试；期间若租约真被接手会被 W3 判过期
                            run.nextLeaseRenewAt = now + 1000L;
                            log.warn("Fetch task [{}] attempt [{}] attemptNo={} lease renew hit Redis error, will retry, reason=redis_error",
                                    run.taskUuid, run.attemptUuid, run.attemptNo);
                        } else {
                            log.warn("Fetch task [{}] attempt [{}] attemptNo={} lease is no longer owned (lost or taken over), cancelling self, reason=lease_lost_or_taken_over",
                                    run.taskUuid, run.attemptUuid, run.attemptNo);
                            ctx.markLeaseLost("lease lost or taken over");
                            run.interrupt();
                        }
                    }
                    // 心跳时间写回尝试行：写回被拒时只记日志；租约过期导致的拒绝由 DAO 补写一次拒绝事件
                    if (now >= run.nextHeartbeatAt) {
                        OffsetDateTime hb = OffsetDateTime.now();
                        try {
                            FetchAttemptHeartbeatDao.HeartbeatWriteResult result =
                                    attemptDao.writeHeartbeatOrReject(run.taskUuid, run.attemptUuid,
                                            run.attemptNo, hb);
                            if (result.updated()) {
                                run.lastHeartbeatAt = hb.toInstant().toEpochMilli();
                            } else {
                                log.warn("心跳写回被拒绝：taskUuid={} attemptUuid={} attemptNo={} reason={} attemptStatus={} rejectionEventRecorded={}",
                                        result.taskUuid(), result.attemptUuid(), result.attemptNo(),
                                        result.reason(), result.attemptStatus(), result.rejectionEventRecorded());
                            }
                        } catch (Exception e) {
                            log.warn("Fetch task [{}] attempt [{}] attemptNo={} heartbeat writeback failed: {}",
                                    run.taskUuid, run.attemptUuid, run.attemptNo, e.getMessage());
                        }
                        run.nextHeartbeatAt = now + heartbeatIntervalSeconds * 1000L;
                    }
                } catch (Exception e) {
                    log.warn("Maintenance tick error for task [{}]: {}", run.taskUuid, e.getMessage());
                }
            }
        } catch (Throwable t) {
            log.warn("Fetch task maintenance tick failed: {}", t.getMessage());
        }
    }

    private AdminFetchSettings currentSettings() {
        if (adminFetchConfig == null) {
            return AdminFetchSettings.defaults();
        }
        try {
            AdminFetchSettings current = adminFetchConfig.current();
            return current != null ? current : AdminFetchSettings.defaults();
        } catch (Exception e) {
            log.warn("读取 admin-fetch 配置失败，使用默认值: {}", e.getMessage());
            return AdminFetchSettings.defaults();
        }
    }

    /** 运行中的单个任务执行态（供维护线程读取/中断）。 */
    private static final class RunningTask {
        final String taskUuid;
        final String attemptUuid;
        final Integer attemptNo;
        final boolean legacy;
        final String runKey;
        volatile Future<?> future;
        volatile FetchTaskContext context;
        volatile boolean started;
        volatile long leaseExpiresAt;
        volatile long lastHeartbeatAt;
        volatile long nextLeaseRenewAt;
        volatile long nextHeartbeatAt;
        volatile long nextCancelPollAt;

        RunningTask(String taskUuid, String attemptUuid, Integer attemptNo, boolean legacy, String runKey) {
            this.taskUuid = taskUuid;
            this.attemptUuid = attemptUuid;
            this.attemptNo = attemptNo;
            this.legacy = legacy;
            this.runKey = runKey;
        }

        void markStarted() {
            this.started = true;
        }

        void interrupt() {
            Future<?> f = this.future;
            if (f != null) {
                f.cancel(true);
            }
        }
    }
    
    /**
     * 实际处理抓取任务的逻辑（在独立线程中执行）。
     * 根据 task_name + task_sub_type 路由到对应的服务或本地 Job。
     * <p>新模型消息（带 attempt_uuid）：先检查取消标志，写租约、条件更新尝试行 PENDING→RUNNING、
     * 发送 started 消息，再执行并上报 result（含完成情况、错误详情、超限详情、租约/心跳时间）。
     * 旧格式消息（无 attempt_uuid）：不写租约/尝试、不发 started、只发旧结果字段，
     * 但仍按当前配置的默认上限执行资源检查。</p>
     */
    private void processFetchTask(String message, String taskUuid, RunningTask run) {
        String taskName = null;
        Integer taskSubTypeValue = null;
        boolean success = false;
        boolean persistTrace = false;
        boolean leaseWritten = false;
        FetchTaskContext ctx = null;
        final String attemptUuid = run.attemptUuid;
        final Integer attemptNo = run.attemptNo;
        final boolean legacy = run.legacy;

        try {
            traceService.start(taskUuid);
            JSONObject rawMessageJSON = JSONObject.parseObject(message);
            if (rawMessageJSON == null) {
                throw new IllegalArgumentException("Invalid message JSON payload");
            }
            // 如果外部传入的 taskUuid 为空，尝试从消息中解析
            if (taskUuid == null) {
                taskUuid = rawMessageJSON.getString("task_uuid");
            }
            taskName = rawMessageJSON.getString("task_name");
            taskSubTypeValue = rawMessageJSON.getInteger("task_sub_type");
            int taskSubType = rawMessageJSON.getIntValue("task_sub_type");
            Map<String, Object> taskParams = asMap(rawMessageJSON.getJSONObject("task_params"));
            if (taskParams == null) {
                taskParams = new LinkedHashMap<>();
            }
            Map<String, Object> resolvedParams = asMap(rawMessageJSON.getJSONObject("resolved_params"));
            AdminFetchSettings settings = currentSettings();
            FetchTaskLimits limits = FetchTaskLimits.from(rawMessageJSON.getJSONObject("limits"), settings);

            final String cancelLookupTaskUuid = taskUuid;
            ctx = new FetchTaskContext(taskUuid, taskName, attemptUuid, attemptNo,
                    blankToNull(rawMessageJSON.getString("job_uuid")),
                    limits,
                    attemptUuid != null ? () -> leaseManager.readCancelFlag(cancelLookupTaskUuid) : null);
            run.context = ctx;
            FetchTaskContext.set(ctx);

            if (taskName == null) {
                // 该分支此前完全不落日志，排查时只能看到 success=false，无法区分原因。
                log.warn("Fetch task [{}] rejected: missing task_name, received keys={}",
                        taskUuid, rawMessageJSON.keySet());
                Outcome outcome = failureOutcome(ctx, null, FetchErrorCategory.MISSING_REQUIRED_PARAM,
                        "Missing task_name", null, null, null, null, false);
                outcome.legacyFetched = -2;
                outcome.legacyMessage = "Missing task_name";
                sendOutcome(taskUuid, null, taskSubTypeValue, run, ctx, outcome);
                return;
            }

            // 统一按 JSON Catalog 解析参数：优先用控制面已校验的 resolved_params，没有时解析并按定义校验
            Map<String, Object> p = paramResolver.resolveForExecution(taskName, taskSubType, taskParams, resolvedParams);
            ctx.setRequestParamsSummary(FetchRedaction.summarizeParams(p,
                    Math.max(1, settings.requestParamsSummaryMaxChars())));
            validateTaskSupported(taskName, taskSubType);

            if (!legacy) {
                // 开始前检查取消标志：已取消则不再执行、不发 started，直接报 cancelled
                String cancelFlag = leaseManager.readCancelFlag(taskUuid);
                if (cancelFlag != null) {
                    log.info("Fetch task [{}] attempt [{}] attemptNo={} cancelled before start (flag={})",
                            taskUuid, attemptUuid, attemptNo, cancelFlag);
                    Outcome outcome = cancelledBeforeStartOutcome(ctx);
                    sendOutcome(taskUuid, taskName, taskSubTypeValue, run, ctx, outcome);
                    return;
                }
                int leaseTtlSeconds = Math.max(1, (int) settings.leaseTtlSeconds());
                long expiresAt = leaseManager.writeLease(taskUuid, attemptUuid, attemptNo, leaseTtlSeconds);
                if (expiresAt <= 0) {
                    Outcome outcome = failureOutcome(ctx, taskName, FetchErrorCategory.TRANSIENT_ERROR,
                            "写入任务租约失败（Redis 不可用）", null, null, null, null, false);
                    sendOutcome(taskUuid, taskName, taskSubTypeValue, run, ctx, outcome);
                    return;
                }
                leaseWritten = true;
                run.leaseExpiresAt = expiresAt;

                OffsetDateTime nowOdt = OffsetDateTime.now();
                int rows;
                try {
                    rows = attemptDao.markStarted(attemptUuid, nowOdt);
                } catch (Exception dbEx) {
                    log.error("Failed to mark attempt [{}] as RUNNING for task [{}]", attemptUuid, taskUuid, dbEx);
                    Outcome outcome = failureOutcome(ctx, taskName, FetchErrorCategory.TRANSIENT_ERROR,
                            "更新尝试状态失败: " + dbEx.getMessage(), null, null, null, null, false);
                    sendOutcome(taskUuid, taskName, taskSubTypeValue, run, ctx, outcome);
                    return;
                }
                if (rows == 0) {
                    // 尝试已被取消、派发超时判失败或换成了新尝试：不执行、不发结果，清理自己刚写的租约
                    log.warn("迟到/重复开始被拒绝：taskUuid={} attemptUuid={} attemptNo={} reason=attempt_not_pending（尝试已不在 PENDING，可能已取消、派发超时或已换新尝试）",
                            taskUuid, attemptUuid, attemptNo);
                    leaseManager.deleteLeaseIfOwned(taskUuid, attemptUuid);
                    leaseWritten = false;
                    return;
                }
                long nowMs = System.currentTimeMillis();
                run.lastHeartbeatAt = nowMs;
                int renewInterval = Math.max(1, (int) settings.leaseRenewIntervalSeconds());
                int heartbeatInterval = Math.max(1, (int) settings.heartbeatWritebackIntervalSeconds());
                run.nextLeaseRenewAt = nowMs + renewInterval * 1000L;
                run.nextHeartbeatAt = nowMs + heartbeatInterval * 1000L;
                run.nextCancelPollAt = nowMs;
                run.markStarted();
                runningRunStates.put(run.runKey, run);
                sendStartedMessage(taskUuid, taskName, taskSubTypeValue, attemptUuid, attemptNo,
                        run.leaseExpiresAt, run.lastHeartbeatAt);
            } else {
                // 旧格式消息没有租约/心跳/取消标志，只做运行时长看护
                run.markStarted();
                runningRunStates.put(run.runKey, run);
            }

            FetchLimitGuard.checkpoint();
            int result;

            switch (taskName) {
                case "index_info":
                    if (taskSubType == 1) {
                        DomesticIndexInfoFetchByMarketRequest request =
                                DomesticIndexInfoFetchByMarketRequest.newBuilder()
                                        .setMarket(str(p, "market"))
                                        .setOffset(num(p, "offset"))
                                        .setLimit(num(p, "limit"))
                                        .build();
                        result = domesticIndexFetchService.fetchDomesticIndexInfoByMarket(request).getFetchedItemsCount();
                    } else {
                        result = -1;
                    }
                    break;

                case "index_quote":
                    if (taskSubType == 1) {
                        long tradeDate = dateToTs(p.get("trade_date"));
                        DomesticIndexDailyFetchByTradeDateRequest request =
                                DomesticIndexDailyFetchByTradeDateRequest.newBuilder()
                                        .setTradeDate(tradeDate)
                                        .setIndexOffset(num(p, "index_offset"))
                                        .setIndexLimit(indexBatchLimit(p))
                                        .setApiOffsetStart(num(p, "api_offset_start"))
                                        .setApiOffsetEnd(num(p, "api_offset_end"))
                                        .setApiOffsetStep(num(p, "api_offset_step"))
                                        .addAllTsCodes(explicitTsCodes(p))
                                        .build();
                        DomesticIndexDailyFetchByTradeDateResponse response =
                                domesticIndexFetchService.fetchDomesticIndexDailyByTradeDate(request);
                        if (response.getFetchedItemsCount() == DomesticIndexFetchServiceImpl.INVALID_TS_CODES_RESULT) {
                            throw new FetchTaskValidationException(FetchErrorCategory.INVALID_PARAM, "ts_codes",
                                    response.getMessage().isBlank() ? "指定指数代码不在本地指数名录" : response.getMessage());
                        }
                        result = response.getFetchedItemsCount();
                    } else if (taskSubType == 2 || taskSubType == 3) {
                        long startDate = dateToTs(p.get("start_date"));
                        long endDate = dateToTs(p.get("end_date"));
                        DomesticindexDailyFetchAllByDateRangeRequest request =
                                DomesticindexDailyFetchAllByDateRangeRequest.newBuilder()
                                        .setStartDate(startDate).setEndDate(endDate)
                                        .setIndexOffset(num(p, "index_offset"))
                                        .setIndexLimit(indexBatchLimit(p))
                                        .setApiOffsetStart(num(p, "api_offset_start"))
                                        .setApiOffsetEnd(num(p, "api_offset_end"))
                                        .setApiOffsetStep(num(p, "api_offset_step"))
                                        .addAllTsCodes(explicitTsCodes(p))
                                        .build();
                        DomesticIndexDailyFetchAllByDateRangeResponse response =
                                domesticIndexFetchService.fetchDomesticIndexDailyAllByDateRange(request);
                        if (response.getFetchedItemsCount() == DomesticIndexFetchServiceImpl.INVALID_TS_CODES_RESULT) {
                            throw new FetchTaskValidationException(FetchErrorCategory.INVALID_PARAM, "ts_codes",
                                    response.getMessage().isBlank() ? "指定指数代码不在本地指数名录" : response.getMessage());
                        }
                        result = response.getFetchedItemsCount();
                    } else {
                        result = -1;
                    }
                    break;

                case "index_weight":
                    if (taskSubType == 1 || taskSubType == 3) {
                        long startDate = dateToTs(p.get("start_date"));
                        long endDate = dateToTs(p.get("end_date"));
                        DomesticIndexWeightFetchByDateRangeRequest request =
                                DomesticIndexWeightFetchByDateRangeRequest.newBuilder()
                                        .setStartDate(startDate).setEndDate(endDate)
                                        .setIndexOffset(num(p, "index_offset"))
                                        .setIndexLimit(indexBatchLimit(p))
                                        .setApiOffsetStart(num(p, "api_offset_start"))
                                        .setApiOffsetEnd(num(p, "api_offset_end"))
                                        .setApiOffsetStep(num(p, "api_offset_step"))
                                        .build();
                        result = domesticIndexFetchService.fetchDomesticIndexWeightByDateRange(request).getFetchedItemsCount();
                    } else if (taskSubType == 4) {
                        long startDate = dateToTs(p.get("start_date"));
                        long endDate = dateToTs(p.get("end_date"));
                        DomesticIndexWeightFetchByDateRangeRequest request =
                                DomesticIndexWeightFetchByDateRangeRequest.newBuilder()
                                        .setStartDate(startDate).setEndDate(endDate)
                                        .setOffset(num(p, "offset"))
                                        .setLimit(num(p, "limit"))
                                        .build();
                        result = domesticIndexFetchService.fetchDomesticIndexWeightDirectByDateRange(request).getFetchedItemsCount();
                    } else {
                        result = -1;
                    }
                    break;

                case "index_daily_basic":
                    if (taskSubType == 1) {
                        DomesticIndexDailyBasicFetchByTsCodeRequest request =
                                DomesticIndexDailyBasicFetchByTsCodeRequest.newBuilder()
                                        .setTsCode(str(p, "ts_code"))
                                        .setStartDate(str(p, "start_date"))
                                        .setEndDate(str(p, "end_date"))
                                        .setOffset(num(p, "offset"))
                                        .setLimit(num(p, "limit"))
                                        .build();
                        result = domesticIndexFetchService.fetchIndexDailyBasicByTsCode(request).getFetchedItemsCount();
                    } else if (taskSubType == 2) {
                        DomesticIndexDailyBasicFetchByTradeDateRequest request =
                                DomesticIndexDailyBasicFetchByTradeDateRequest.newBuilder()
                                        .setTradeDate(str(p, "trade_date"))
                                        .setOffset(num(p, "offset"))
                                        .setLimit(num(p, "limit"))
                                        .build();
                        result = domesticIndexFetchService.fetchIndexDailyBasicByTradeDate(request).getFetchedItemsCount();
                    } else if (taskSubType == 3) {
                        DomesticIndexDailyBasicFetchAllByDateRangeRequest request =
                                DomesticIndexDailyBasicFetchAllByDateRangeRequest.newBuilder()
                                        .setStartDate(str(p, "start_date"))
                                        .setEndDate(str(p, "end_date"))
                                        .setOffset(num(p, "offset"))
                                        .setLimit(num(p, "limit"))
                                        .build();
                        result = domesticIndexFetchService.fetchIndexDailyBasicAllByDateRange(request).getFetchedItemsCount();
                    } else {
                        result = -1;
                    }
                    break;

                case "sw_industry_classify":
                    if (taskSubType == 1) {
                        DomesticSwIndustryClassifyFetchRequest request =
                                DomesticSwIndustryClassifyFetchRequest.newBuilder()
                                        .setLevel(str(p, "level"))
                                        .setSrc(str(p, "src"))
                                        .build();
                        result = domesticIndexFetchService.fetchSwIndustryClassify(request).getFetchedItemsCount();
                    } else {
                        result = -1;
                    }
                    break;

                case "sw_industry_member":
                    if (taskSubType == 1) {
                        DomesticSwIndustryMemberFetchByL1CodeRequest request =
                                DomesticSwIndustryMemberFetchByL1CodeRequest.newBuilder()
                                        .setL1Code(str(p, "l1_code"))
                                        .setL2Code(str(p, "l2_code"))
                                        .setL3Code(str(p, "l3_code"))
                                        .setTsCode(str(p, "ts_code"))
                                        .setIsNew(str(p, "is_new"))
                                        .setOffset(num(p, "offset"))
                                        .setLimit(num(p, "limit"))
                                        .build();
                        result = domesticIndexFetchService.fetchSwIndustryMemberByL1Code(request).getFetchedItemsCount();
                    } else {
                        result = -1;
                    }
                    break;

                case "sw_industry_daily":
                    if (taskSubType == 1) {
                        DomesticSwIndustryDailyFetchByTradeDateRequest request =
                                DomesticSwIndustryDailyFetchByTradeDateRequest.newBuilder()
                                        .setTradeDate(str(p, "trade_date"))
                                        .setOffset(num(p, "offset"))
                                        .setLimit(num(p, "limit"))
                                        .build();
                        result = domesticIndexFetchService.fetchSwIndustryDailyByTradeDate(request).getFetchedItemsCount();
                    } else if (taskSubType == 2) {
                        DomesticSwIndustryDailyFetchByTsCodeRequest request =
                                DomesticSwIndustryDailyFetchByTsCodeRequest.newBuilder()
                                        .setTsCode(str(p, "ts_code"))
                                        .setStartDate(str(p, "start_date"))
                                        .setEndDate(str(p, "end_date"))
                                        .setOffset(num(p, "offset"))
                                        .setLimit(num(p, "limit"))
                                        .build();
                        result = domesticIndexFetchService.fetchSwIndustryDailyByTsCode(request).getFetchedItemsCount();
                    } else if (taskSubType == 3) {
                        DomesticSwIndustryDailyFetchAllByDateRangeRequest request =
                                DomesticSwIndustryDailyFetchAllByDateRangeRequest.newBuilder()
                                        .setStartDate(str(p, "start_date"))
                                        .setEndDate(str(p, "end_date"))
                                        .setOffset(num(p, "offset"))
                                        .setLimit(num(p, "limit"))
                                        .build();
                        result = domesticIndexFetchService.fetchSwIndustryDailyAllByDateRange(request).getFetchedItemsCount();
                    } else {
                        result = -1;
                    }
                    break;

                case "ci_index_member":
                    if (taskSubType == 1) {
                        DomesticCiIndexMemberFetchRequest request =
                                DomesticCiIndexMemberFetchRequest.newBuilder()
                                        .setL1Code(str(p, "l1_code"))
                                        .setL2Code(str(p, "l2_code"))
                                        .setL3Code(str(p, "l3_code"))
                                        .setTsCode(str(p, "ts_code"))
                                        .setIsNew(str(p, "is_new"))
                                        .setOffset(num(p, "offset"))
                                        .setLimit(num(p, "limit"))
                                        .build();
                        result = domesticIndexFetchService.fetchCiIndexMember(request).getFetchedItemsCount();
                    } else {
                        result = -1;
                    }
                    break;

                case "ci_industry_daily":
                    if (taskSubType == 1) {
                        DomesticCiIndustryDailyFetchRequest request =
                                DomesticCiIndustryDailyFetchRequest.newBuilder()
                                        .setTradeDate(str(p, "trade_date"))
                                        .setOffset(num(p, "offset"))
                                        .setLimit(num(p, "limit"))
                                        .build();
                        result = domesticIndexFetchService.fetchCiIndustryDaily(request).getFetchedItemsCount();
                    } else if (taskSubType == 2) {
                        DomesticCiIndustryDailyFetchRequest request =
                                DomesticCiIndustryDailyFetchRequest.newBuilder()
                                        .setTsCode(str(p, "ts_code"))
                                        .setStartDate(str(p, "start_date"))
                                        .setEndDate(str(p, "end_date"))
                                        .setOffset(num(p, "offset"))
                                        .setLimit(num(p, "limit"))
                                        .build();
                        result = domesticIndexFetchService.fetchCiIndustryDaily(request).getFetchedItemsCount();
                    } else if (taskSubType == 3) {
                        DomesticCiIndustryDailyFetchAllByDateRangeRequest request =
                                DomesticCiIndustryDailyFetchAllByDateRangeRequest.newBuilder()
                                        .setStartDate(str(p, "start_date"))
                                        .setEndDate(str(p, "end_date"))
                                        .setOffset(num(p, "offset"))
                                        .setLimit(num(p, "limit"))
                                        .build();
                        result = domesticIndexFetchService.fetchCiIndustryDailyAllByDateRange(request).getFetchedItemsCount();
                    } else {
                        result = -1;
                    }
                    break;

                case "fund_info":
                    if (taskSubType == 1) {
                        DomesticFundInfoFetchByMarketRequest request =
                                DomesticFundInfoFetchByMarketRequest.newBuilder()
                                        .setMarket(str(p, "market"))
                                        .setOffset(num(p, "offset"))
                                        .setLimit(num(p, "limit"))
                                        .build();
                        result = domesticFundFetchService.fetchDomesticFundInfoByMarket(request).getFetchedItemsCount();
                    } else {
                        result = -1;
                    }
                    break;

                case "fund_nav":
                    if (taskSubType == 1) {
                        long tradeDate = dateToTs(p.get("trade_date"));
                        DomesticFundNavFetchByTradeDateRequest request =
                                DomesticFundNavFetchByTradeDateRequest.newBuilder()
                                        .setTradeDateTimestamp(tradeDate)
                                        .setOffset(num(p, "offset"))
                                        .setLimit(num(p, "limit"))
                                        .build();
                        result = domesticFundFetchService.fetchDomesticFundNavByTradeDate(request).getFetchedItemsCount();
                        Thread.sleep(200);
                    } else if (taskSubType == 2) {
                        long startDate = dateToTs(p.get("start_date"));
                        long endDate = dateToTs(p.get("end_date"));
                        DomesticFundNavFetchByDateRangeRequest request =
                                DomesticFundNavFetchByDateRangeRequest.newBuilder()
                                        .setStartDateTimestamp(startDate)
                                        .setEndDateTimestamp(endDate)
                                        .setOffset(num(p, "offset"))
                                        .setLimit(num(p, "limit"))
                                        .build();
                        result = domesticFundFetchService.fetchDomesticFundNavByDateRange(request).getFetchedItemsCount();
                        Thread.sleep(200);
                    } else {
                        result = -1;
                    }
                    break;

                case "fund_portfolio":
                    if (taskSubType == 1) {
                        long startDate = dateToTs(p.get("start_date"));
                        long endDate = dateToTs(p.get("end_date"));
                        DomesticFundPortfolioFetchByDateRangeRequest request =
                                DomesticFundPortfolioFetchByDateRangeRequest.newBuilder()
                                        .setStartDateTimestamp(startDate)
                                        .setEndDateTimestamp(endDate)
                                        .setTsCode(str(p, "ts_code"))
                                        .setOffset(num(p, "offset"))
                                        .setLimit(num(p, "limit"))
                                        .setFundOffset(num(p, "fund_offset"))
                                        .setFundBatchLimit(num(p, "fund_batch_limit"))
                                        .build();
                        result = domesticFundFetchService.fetchDomesticFundPortfolioByDateRange(request).getFetchedItemsCount();
                    } else {
                        result = -1;
                    }
                    break;

                case "fund_company":
                    if (taskSubType == 1) {
                        result = domesticFundFetchService.fetchFundCompany(
                                DomesticFundCompanyFetchRequest.newBuilder().build()
                        ).getFetchedItemsCount();
                    } else {
                        result = -1;
                    }
                    break;

                case "fund_manager":
                    if (taskSubType == 1) {
                        DomesticFundManagerFetchByTsCodeRequest request =
                                DomesticFundManagerFetchByTsCodeRequest.newBuilder()
                                        .setTsCode(str(p, "ts_code"))
                                        .setAnnDate(str(p, "ann_date"))
                                        .setName(str(p, "name"))
                                        .setOffset(num(p, "offset"))
                                        .setLimit(num(p, "limit"))
                                        .build();
                        result = domesticFundFetchService.fetchFundManagerByTsCode(request).getFetchedItemsCount();
                    } else {
                        result = -1;
                    }
                    break;

                case "fund_share":
                    if (taskSubType == 1 || taskSubType == 3) {
                        DomesticFundShareFetchByTradeDateRequest request =
                                DomesticFundShareFetchByTradeDateRequest.newBuilder()
                                        .setTsCode(str(p, "ts_code"))
                                        .setTradeDate(str(p, "trade_date"))
                                        .setStartDate(str(p, "start_date"))
                                        .setEndDate(str(p, "end_date"))
                                        .setMarket(str(p, "market"))
                                        .setOffset(num(p, "offset"))
                                        .setLimit(num(p, "limit"))
                                        .build();
                        result = domesticFundFetchService.fetchFundShareByTradeDate(request).getFetchedItemsCount();
                    } else {
                        result = -1;
                    }
                    break;

                case "etf_share_size":
                    if (taskSubType == 1 || taskSubType == 3) {
                        DomesticEtfShareSizeFetchByTradeDateRequest request =
                                DomesticEtfShareSizeFetchByTradeDateRequest.newBuilder()
                                        .setTsCode(str(p, "ts_code"))
                                        .setTradeDate(str(p, "trade_date"))
                                        .setStartDate(str(p, "start_date"))
                                        .setEndDate(str(p, "end_date"))
                                        .setExchange(str(p, "exchange"))
                                        .setOffset(num(p, "offset"))
                                        .setLimit(num(p, "limit"))
                                        .build();
                        result = domesticFundFetchService.fetchEtfShareSizeByTradeDate(request).getFetchedItemsCount();
                    } else {
                        result = -1;
                    }
                    break;

                case "etf_basic":
                    if (taskSubType == 1) {
                        DomesticEtfInfoFetchRequest request =
                                DomesticEtfInfoFetchRequest.newBuilder()
                                        .setTsCode(str(p, "ts_code"))
                                        .setListStatus(str(p, "list_status"))
                                        .setExchange(str(p, "exchange"))
                                        .setOffset(num(p, "offset"))
                                        .setLimit(num(p, "limit"))
                                        .build();
                        result = domesticFundFetchService.fetchEtfInfo(request).getFetchedItemsCount();
                    } else {
                        result = -1;
                    }
                    break;

                case "etf_daily":
                    if (taskSubType == 1 || taskSubType == 2) {
                        DomesticEtfDailyFetchRequest request =
                                DomesticEtfDailyFetchRequest.newBuilder()
                                        .setTsCode(str(p, "ts_code"))
                                        .setTradeDate(str(p, "trade_date"))
                                        .setStartDate(str(p, "start_date"))
                                        .setEndDate(str(p, "end_date"))
                                        .setOffset(num(p, "offset"))
                                        .setLimit(num(p, "limit"))
                                        .build();
                        result = domesticFundFetchService.fetchEtfDaily(request).getFetchedItemsCount();
                    } else {
                        result = -1;
                    }
                    break;

                case "etf_adj":
                    if (taskSubType == 2) {
                        DomesticEtfAdjFactorFetchRequest request =
                                DomesticEtfAdjFactorFetchRequest.newBuilder()
                                        .setTsCode(str(p, "ts_code"))
                                        .setTradeDate(str(p, "trade_date"))
                                        .setStartDate(str(p, "start_date"))
                                        .setEndDate(str(p, "end_date"))
                                        .setOffset(num(p, "offset"))
                                        .setLimit(num(p, "limit"))
                                        .setEtfOffset(num(p, "etf_offset"))
                                        .setEtfBatchLimit(num(p, "etf_batch_limit"))
                                        .build();
                        result = domesticFundFetchService.fetchEtfAdjFactor(request).getFetchedItemsCount();
                    } else {
                        result = -1;
                    }
                    break;

                case "trade_calendar":
                    if (taskSubType == 1) {
                        long startDate = dateToTs(p.get("start_date"));
                        long endDate = dateToTs(p.get("end_date"));
                        DomesticTradeCalendarFetchByDateRangeRequest request =
                                DomesticTradeCalendarFetchByDateRangeRequest.newBuilder()
                                        .setStartDate(startDate).setEndDate(endDate)
                                        .setOffset(num(p, "offset"))
                                        .setLimit(num(p, "limit"))
                                        .build();
                        result = domesticTradeCalendarFetchService.fetchDomesticTradeCalendarByDateRange(request)
                                .getFetchedItemsCount();
                    } else {
                        result = -1;
                    }
                    break;

                case "stock_info":
                    if (taskSubType == 1) {
                        DomesticStockInfoFetchByMarketRequest request =
                                DomesticStockInfoFetchByMarketRequest.newBuilder()
                                        .setMarket(str(p, "market"))
                                        .setOffset(num(p, "offset"))
                                        .setLimit(num(p, "limit"))
                                        .build();
                        result = domesticStockFetchService.fetchStockInfoByMarket(request).getFetchedItemsCount();
                    } else {
                        result = -1;
                    }
                    break;

                case "stock_daily":
                    if (taskSubType == 1) {
                        long tradeDate = dateToTs(p.get("trade_date"));
                        DomesticStockDailyFetchByTradeDateRequest request =
                                DomesticStockDailyFetchByTradeDateRequest.newBuilder()
                                        .setTradeDate(tradeDate)
                                        .setOffset(num(p, "offset"))
                                        .setLimit(num(p, "limit"))
                                        .build();
                        result = domesticStockFetchService.fetchStockDailyByTradeDate(request).getFetchedItemsCount();
                    } else if (taskSubType == 3) {
                        DomesticStockDailyFetchAllByDateRangeRequest request =
                                DomesticStockDailyFetchAllByDateRangeRequest.newBuilder()
                                        .setStartDate(str(p, "start_date"))
                                        .setEndDate(str(p, "end_date"))
                                        .setOffset(num(p, "offset"))
                                        .setLimit(num(p, "limit"))
                                        .build();
                        result = domesticStockFetchService.fetchStockDailyAllByDateRange(request).getFetchedItemsCount();
                    } else {
                        result = -1;
                    }
                    break;

                case "stock_quote":
                    if (taskSubType == 1) {
                        long startDate = dateToTs(p.get("start_date"));
                        long endDate = dateToTs(p.get("end_date"));
                        result = domesticStockFetchService.fetchStockDailyByDateRange(
                                startDate, endDate, num(p, "offset"), num(p, "limit"));
                    } else {
                        result = -1;
                    }
                    break;

                case "stock_income":
                    if (taskSubType == 1) {
                        DomesticStockIncomeFetchByPeriodRequest request =
                                DomesticStockIncomeFetchByPeriodRequest.newBuilder()
                                        .setPeriod(str(p, "period"))
                                        .setOffset(num(p, "offset"))
                                        .setLimit(num(p, "limit"))
                                        .build();
                        result = domesticStockFetchService.fetchStockIncomeByPeriod(request).getFetchedItemsCount();
                    } else {
                        result = -1;
                    }
                    break;

                case "stock_balancesheet":
                    if (taskSubType == 1) {
                        DomesticStockBalancesheetFetchByPeriodRequest request =
                                DomesticStockBalancesheetFetchByPeriodRequest.newBuilder()
                                        .setPeriod(str(p, "period"))
                                        .setOffset(num(p, "offset"))
                                        .setLimit(num(p, "limit"))
                                        .build();
                        result = domesticStockFetchService.fetchStockBalancesheetByPeriod(request).getFetchedItemsCount();
                    } else {
                        result = -1;
                    }
                    break;

                case "stock_cashflow":
                    if (taskSubType == 1) {
                        DomesticStockCashflowFetchByPeriodRequest request =
                                DomesticStockCashflowFetchByPeriodRequest.newBuilder()
                                        .setPeriod(str(p, "period"))
                                        .setOffset(num(p, "offset"))
                                        .setLimit(num(p, "limit"))
                                        .build();
                        result = domesticStockFetchService.fetchStockCashflowByPeriod(request).getFetchedItemsCount();
                    } else {
                        result = -1;
                    }
                    break;

                case "stock_forecast":
                    if (taskSubType == 1) {
                        DomesticStockForecastFetchByDateRangeRequest request =
                                DomesticStockForecastFetchByDateRangeRequest.newBuilder()
                                        .setStartDate(str(p, "start_date"))
                                        .setEndDate(str(p, "end_date"))
                                        .setOffset(num(p, "offset"))
                                        .setLimit(num(p, "limit"))
                                        .build();
                        result = domesticStockFetchService.fetchStockForecastByDateRange(request).getFetchedItemsCount();
                    } else {
                        result = -1;
                    }
                    break;

                case "stock_express":
                    if (taskSubType == 1) {
                        DomesticStockExpressFetchByDateRangeRequest request =
                                DomesticStockExpressFetchByDateRangeRequest.newBuilder()
                                        .setStartDate(str(p, "start_date"))
                                        .setEndDate(str(p, "end_date"))
                                        .setOffset(num(p, "offset"))
                                        .setLimit(num(p, "limit"))
                                        .build();
                        result = domesticStockFetchService.fetchStockExpressByDateRange(request).getFetchedItemsCount();
                    } else {
                        result = -1;
                    }
                    break;

                case "stock_report_rc":
                    if (taskSubType == 1) {
                        DomesticStockReportRcFetchByDateRangeRequest request =
                                DomesticStockReportRcFetchByDateRangeRequest.newBuilder()
                                        .setStartDate(str(p, "start_date"))
                                        .setEndDate(str(p, "end_date"))
                                        .setOffset(num(p, "offset"))
                                        .setLimit(num(p, "limit"))
                                        .build();
                        result = domesticStockFetchService.fetchStockReportRcByDateRange(request).getFetchedItemsCount();
                    } else {
                        result = -1;
                    }
                    break;

                case "stock_moneyflow":
                    if (taskSubType == 1 || taskSubType == 3) {
                        DomesticStockMoneyflowFetchByTradeDateRequest request =
                                DomesticStockMoneyflowFetchByTradeDateRequest.newBuilder()
                                        .setTradeDate(str(p, "trade_date"))
                                        .setStartDate(str(p, "start_date"))
                                        .setEndDate(str(p, "end_date"))
                                        .setOffset(num(p, "offset"))
                                        .setLimit(num(p, "limit"))
                                        .build();
                        result = domesticStockFetchService.fetchStockMoneyflowByTradeDate(request).getFetchedItemsCount();
                    } else {
                        result = -1;
                    }
                    break;

                case "stock_top10_holders":
                    if (taskSubType == 1) {
                        DomesticStockTop10HoldersFetchByTsCodeRequest request =
                                DomesticStockTop10HoldersFetchByTsCodeRequest.newBuilder()
                                        .setTsCode(str(p, "ts_code"))
                                        .setStartDate(str(p, "start_date"))
                                        .setEndDate(str(p, "end_date"))
                                        .setOffset(num(p, "offset"))
                                        .setLimit(num(p, "limit"))
                                        .build();
                        result = domesticStockFetchService.fetchStockTop10HoldersByTsCode(request).getFetchedItemsCount();
                    } else {
                        result = -1;
                    }
                    break;

                case "stock_share_float":
                    if (taskSubType == 1) {
                        DomesticStockShareFloatFetchByDateRangeRequest request =
                                DomesticStockShareFloatFetchByDateRangeRequest.newBuilder()
                                        .setStartDate(str(p, "start_date"))
                                        .setEndDate(str(p, "end_date"))
                                        .setOffset(num(p, "offset"))
                                        .setLimit(num(p, "limit"))
                                        .build();
                        result = domesticStockFetchService.fetchStockShareFloatByDateRange(request).getFetchedItemsCount();
                    } else {
                        result = -1;
                    }
                    break;

                case "daily_basic":
                    if (taskSubType == 1) {
                        long tradeDate = dateToTs(p.get("trade_date"));
                        DomesticDailyBasicFetchByTradeDateRequest request =
                                DomesticDailyBasicFetchByTradeDateRequest.newBuilder()
                                        .setTradeDate(tradeDate)
                                        .setOffset(num(p, "offset"))
                                        .setLimit(num(p, "limit"))
                                        .build();
                        result = domesticStockFetchService.fetchDailyBasicByTradeDate(request).getFetchedItemsCount();
                    } else {
                        result = -1;
                    }
                    break;

                case "adj_factor":
                    if (taskSubType == 1) {
                        long tradeDate = dateToTs(p.get("trade_date"));
                        DomesticAdjFactorFetchByTradeDateRequest request =
                                DomesticAdjFactorFetchByTradeDateRequest.newBuilder()
                                        .setTradeDate(tradeDate)
                                        .setOffset(num(p, "offset"))
                                        .setLimit(num(p, "limit"))
                                        .build();
                        result = domesticStockFetchService.fetchAdjFactorByTradeDate(request).getFetchedItemsCount();
                    } else {
                        result = -1;
                    }
                    break;

                case "cb_daily":
                    if (taskSubType == 1) {
                        long tradeDate = dateToTs(p.get("trade_date"));
                        DomesticCbDailyFetchByTradeDateRequest request =
                                DomesticCbDailyFetchByTradeDateRequest.newBuilder()
                                        .setTradeDate(tradeDate)
                                        .setOffset(num(p, "offset"))
                                        .setLimit(num(p, "limit"))
                                        .build();
                        result = domesticStockFetchService.fetchCbDailyByTradeDate(request).getFetchedItemsCount();
                    } else {
                        result = -1;
                    }
                    break;

                case "stk_ah_comparison":
                    if (taskSubType == 1) {
                        long tradeDate = dateToTs(p.get("trade_date"));
                        DomesticStkAhFetchByTradeDateRequest request =
                                DomesticStkAhFetchByTradeDateRequest.newBuilder()
                                        .setTradeDate(tradeDate)
                                        .setOffset(num(p, "offset"))
                                        .setLimit(num(p, "limit"))
                                        .build();
                        result = domesticStockFetchService.fetchStkAhByTradeDate(request).getFetchedItemsCount();
                    } else {
                        result = -1;
                    }
                    break;

                // 财务指标（fina_indicator_vip，按报告期）：⑥ 扣非ROE 与杜邦三组件的数据来源
                case "fina_indicator":
                    if (taskSubType == 1) {
                        DomesticFinaIndicatorFetchByPeriodRequest request =
                                DomesticFinaIndicatorFetchByPeriodRequest.newBuilder()
                                        .setPeriod(str(p, "period"))
                                        .setOffset(num(p, "offset"))
                                        .setLimit(num(p, "limit"))
                                        .build();
                        result = domesticStockFetchService.fetchFinaIndicatorByPeriod(request).getFetchedItemsCount();
                    } else {
                        result = -1;
                    }
                    break;

                case "rag_ann_fetch": {
                    int offsetParam = num(p, "offset");
                    int limitParam = num(p, "limit");
                    int pageLimit = limitParam > 0 ? limitParam : RagAnnouncementFetchJob.DEFAULT_PAGE_LIMIT;
                    result = annJob.fetchRange(str(p, "start_date"), str(p, "end_date"), str(p, "title_filter"), offsetParam, pageLimit);
                    break;
                }
                case "rag_report_fetch": {
                    Object indRaw = p.get("industries");
                    if (indRaw == null) {
                        indRaw = taskParams.get("industries");
                    }
                    List<String> industries = toStringList(indRaw);
                    int offsetParam = num(p, "offset");
                    int limitParam = num(p, "limit");
                    int pageLimit = limitParam > 0 ? limitParam : RagResearchReportFetchJob.DEFAULT_PAGE_LIMIT;
                    result = reportJob.fetchRange(str(p, "start_date"), str(p, "end_date"), industries, offsetParam, pageLimit);
                    break;
                }

                case "tiingo_us_window1":
                    if (taskSubType == 1) {
                        result = FetchLaneScope.call(trafficScopeId,
                                () -> tiingoUsMarketFetchJob.runWindow1(TiingoFetchParams.from(p)));
                    } else {
                        result = -1;
                    }
                    break;

                case "tiingo_us_window2":
                    if (taskSubType == 1) {
                        result = FetchLaneScope.call(trafficScopeId,
                                () -> tiingoUsMarketFetchJob.runWindow2(TiingoFetchParams.from(p)));
                    } else {
                        result = -1;
                    }
                    break;

                case "stock_dividend":
                    if (taskSubType == 1) {
                        result = domesticStockFetchService.fetchStockDividendByTsCode(
                                str(p, "ts_code"), num(p, "offset"), num(p, "limit"));
                    } else if (taskSubType == 2) {
                        result = domesticStockFetchService.fetchStockDividendByAnnDate(
                                str(p, "ann_date"), num(p, "offset"), num(p, "limit"));
                    } else if (taskSubType == 3) {
                        result = domesticStockFetchService.fetchStockDividendByImpAnnDate(
                                str(p, "imp_ann_date"), num(p, "offset"), num(p, "limit"));
                    } else {
                        result = -1;
                    }
                    break;

                case "stk_limit":
                    if (taskSubType == 1) {
                        result = domesticStockFetchService.fetchStkLimitByTradeDate(
                                str(p, "trade_date"), num(p, "offset"), num(p, "limit"));
                    } else if (taskSubType == 2) {
                        result = domesticStockFetchService.fetchStkLimitByTsCode(
                                str(p, "ts_code"), str(p, "start_date"), str(p, "end_date"),
                                num(p, "offset"), num(p, "limit"));
                    } else {
                        result = -1;
                    }
                    break;

                case "stock_namechange":
                    if (taskSubType == 1) {
                        result = domesticStockFetchService.fetchStockNamechangeByTsCode(
                                str(p, "ts_code"), num(p, "offset"), num(p, "limit"));
                    } else if (taskSubType == 2) {
                        result = domesticStockFetchService.fetchStockNamechangeByDateWindow(
                                str(p, "start_date"), str(p, "end_date"),
                                num(p, "offset"), num(p, "limit"));
                    } else {
                        result = -1;
                    }
                    break;

                default:
                    result = -2;
                    break;
            }
            FetchLimitGuard.recordFinalItems(result);
            log.info("Task [{}] result: {}", taskUuid, result);
            Outcome outcome;
            if (result < 0) {
                outcome = failureFromResultCode(ctx, taskName, result);
                outcome.legacyMessage = "Task execution failed with result code " + result;
            } else {
                outcome = successOutcome(result);
                success = true;
            }
            persistTrace = outcome.persistTrace;
            sendOutcome(taskUuid, taskName, taskSubTypeValue, run, ctx, outcome);
        } catch (LimitExceededException e) {
            log.warn("Task [{}] terminated by limit: {}", taskUuid, e.getMessage());
            Outcome outcome = timeoutOutcome(ctx, taskName, e);
            persistTrace = outcome.persistTrace;
            if (taskUuid != null && !taskUuid.isBlank()) {
                sendOutcome(taskUuid, taskName, taskSubTypeValue, run, ctx, outcome);
            }
        } catch (TaskCancelledException e) {
            Outcome outcome;
            if (ctx != null && ctx.isLeaseLost()) {
                // 租约丢失或被其他尝试接管：按瞬时失败上报，让控制面按重试规则处理；
                // 若该尝试已被控制面判为失败/取消，控制面会按过期结果丢弃。
                log.warn("Task [{}] attempt [{}] attemptNo={} stopped because lease was lost: reason={}",
                        taskUuid, attemptUuid, attemptNo, e.getMessage());
                String reason = ctx.getCancelReason() != null ? ctx.getCancelReason() : e.getMessage();
                outcome = failureOutcome(ctx, taskName, FetchErrorCategory.TRANSIENT_ERROR,
                        "任务租约丢失（可能被其他执行程序接管）: " + reason,
                        null, null, null, reason, false);
            } else {
                log.info("Task [{}] cancelled: {}", taskUuid, e.getMessage());
                outcome = cancelledOutcome(ctx, taskName, e);
            }
            if (taskUuid != null && !taskUuid.isBlank()) {
                sendOutcome(taskUuid, taskName, taskSubTypeValue, run, ctx, outcome);
            }
        } catch (FetchTaskValidationException e) {
            log.warn("Task [{}] parameter validation failed: {}", taskUuid, FetchRedaction.redact(e.getMessage()));
            Outcome outcome = validationOutcome(ctx, taskName, e);
            if (taskUuid != null && !taskUuid.isBlank()) {
                sendOutcome(taskUuid, taskName, taskSubTypeValue, run, ctx, outcome);
            }
        } catch (Exception e) {
            log.error("Failed to execute task [{}]: {}: {}", taskUuid, e.getClass().getSimpleName(),
                    FetchRedaction.redact(e.getMessage()));
            Outcome outcome = failureFromException(ctx, taskName, e);
            persistTrace = outcome.persistTrace;
            if (taskUuid != null && !taskUuid.isBlank()) {
                sendOutcome(taskUuid, taskName, taskSubTypeValue, run, ctx, outcome);
            }
        } catch (Throwable t) {
            log.error("Fetch task [{}] terminated with uncaught throwable {}: {}", taskUuid,
                    t.getClass().getSimpleName(), FetchRedaction.redact(t.getMessage()));
            Outcome outcome = failureOutcome(ctx, taskName, FetchErrorCategory.UNEXPECTED_EXTERNAL_RESPONSE,
                    "执行异常: " + t.getClass().getSimpleName() + ": " + t.getMessage(),
                    null, null, null, t.getMessage(), false);
            persistTrace = outcome.persistTrace;
            if (taskUuid != null && !taskUuid.isBlank()) {
                sendOutcome(taskUuid, taskName, taskSubTypeValue, run, ctx, outcome);
            }
        } finally {
            FetchTaskContext.set(null);
            runningRunStates.remove(run.runKey, run);
            Future<?> ownFuture = run.future;
            if (ownFuture != null) {
                if (run.taskUuid != null) {
                    runningTasks.remove(run.taskUuid, ownFuture);
                } else if (taskUuid != null) {
                    runningTasks.remove(taskUuid, ownFuture);
                }
            }
            if (leaseWritten && attemptUuid != null && taskUuid != null) {
                leaseManager.deleteLeaseIfOwned(taskUuid, attemptUuid);
            }
            if (taskUuid != null) {
                if (persistTrace) {
                    traceService.persistOnFailure(taskUuid);
                }
                traceService.clear();
            }
            FetchTaskContext.clear();
            // 清理本线程可能残留的中断标记，避免影响线程池里的下一个任务
            Thread.interrupted();
            log.info("Task [{}] execution completed, success={}", taskUuid, success);
        }
    }

    // ==================== 结果封装与上报 ====================

    /** 一次任务执行的最终结论。 */
    private static final class Outcome {
        String status;
        int fetchedItemsCount;
        String completionStatus;
        String message;
        JSONObject errorDetail;
        JSONObject limitDetail;
        boolean persistTrace;
        /** 旧格式结果消息使用的 fetched_items_count（失败时沿用旧约定：负数）。 */
        Integer legacyFetched;
        /** 旧格式结果消息使用的 message。 */
        String legacyMessage;
    }

    private Outcome successOutcome(int fetchedItemsCount) {
        Outcome o = new Outcome();
        o.status = "success";
        o.fetchedItemsCount = Math.max(0, fetchedItemsCount);
        o.completionStatus = "COMPLETE";
        o.persistTrace = false;
        return o;
    }

    private Outcome failureOutcome(FetchTaskContext ctx, String taskName,
                                   FetchErrorCategory category, String summary,
                                   String dataSource, String apiName,
                                   String upstreamErrorCode, String upstreamErrorMessage,
                                   boolean suspectDefinition) {
        Outcome o = new Outcome();
        int fetched = fetchedItemsOf(ctx);
        long now = System.currentTimeMillis();
        String ds = dataSource != null ? dataSource : dataSourceFor(ctx, taskName);
        String api = apiName != null ? apiName : apiNameFor(ctx);
        o.status = "failure";
        o.fetchedItemsCount = fetched;
        o.completionStatus = fetched > 0 ? "PARTIAL" : "NONE";
        o.message = summary;
        o.errorDetail = errorDetail(category, summary, ds, api,
                paramsSummaryFor(ctx), upstreamErrorCode, upstreamErrorMessage, now,
                attemptNoFor(ctx), suspectDefinition);
        o.persistTrace = true;
        return o;
    }

    private Outcome failureFromUpstream(FetchTaskContext ctx, String taskName, FetchUpstreamError err) {
        FetchErrorClassifier.Classification classification = FetchErrorClassifier.classify(err);
        String summary = FetchErrorClassifier.summarize(err);
        int fetched = fetchedItemsOf(ctx);
        String ds = err.getDataSource() != null ? err.getDataSource() : dataSourceFor(ctx, taskName);
        String api = err.getApiName() != null ? err.getApiName() : apiNameFor(ctx);
        String paramsSummary = err.getRequestParamsSummary() != null
                ? err.getRequestParamsSummary() : paramsSummaryFor(ctx);
        String upstreamErrorMessage = err.getUpstreamErrorMessage();
        if ((upstreamErrorMessage == null || upstreamErrorMessage.isBlank()) && err.getHttpStatus() != null) {
            upstreamErrorMessage = "HTTP " + err.getHttpStatus();
        }
        long occurredAt = err.getOccurredAt() > 0 ? err.getOccurredAt() : System.currentTimeMillis();
        Outcome o = new Outcome();
        o.status = "failure";
        o.fetchedItemsCount = fetched;
        o.completionStatus = fetched > 0 ? "PARTIAL" : "NONE";
        o.message = summary;
        o.errorDetail = errorDetail(
                classification.category(), summary, ds, api, paramsSummary,
                err.getUpstreamErrorCode(), upstreamErrorMessage, occurredAt,
                attemptNoFor(ctx), classification.suspectDefinition());
        o.persistTrace = true;
        return o;
    }

    /**
     * 服务方法返回负结果码（-1/-2/-3/-4）时的归类：
     * 有上游错误记录按上游错误归类；没有时按结果码含义归类。
     */
    private Outcome failureFromResultCode(FetchTaskContext ctx, String taskName, int result) {
        FetchUpstreamError upstreamError = ctx != null ? ctx.getLastUpstreamError() : null;
        if (upstreamError != null) {
            Outcome o = failureFromUpstream(ctx, taskName, upstreamError);
            o.legacyFetched = result;
            return o;
        }
        switch (result) {
            case -2:
                return failureOutcome(ctx, taskName, FetchErrorCategory.UNEXPECTED_EXTERNAL_RESPONSE,
                        "上游响应缺少 data 字段（结果码 -2）", null, null, null, null, true);
            case -3:
                return failureOutcome(ctx, taskName, FetchErrorCategory.UNEXPECTED_EXTERNAL_RESPONSE,
                        "上游响应缺少 fields 或 items（结果码 -3）", null, null, null, null, true);
            case -4:
                return failureOutcome(ctx, taskName, FetchErrorCategory.UNEXPECTED_EXTERNAL_RESPONSE,
                        "上游返回非零错误码（结果码 -4）", null, null, null, null, true);
            case DomesticIndexFetchServiceImpl.INVALID_TS_CODES_RESULT:
                return failureOutcome(ctx, taskName, FetchErrorCategory.INVALID_PARAM,
                        "指定指数代码不在本地指数名录（结果码 -5）", null, null, null, null, false);
            default:
                return failureOutcome(ctx, taskName, FetchErrorCategory.TRANSIENT_ERROR,
                        "任务执行失败（结果码 " + result + "）", null, null, null, null, false);
        }
    }

    private Outcome failureFromException(FetchTaskContext ctx, String taskName, Exception e) {
        // 先判断是否是取消/超时/中断引起的异常
        if (ctx != null && ctx.isRuntimeExceeded()) {
            long actual = Math.max(ctx.getElapsedSecondsCeil(), (long) ctx.getLimits().maxRuntimeSeconds() + 1L);
            return timeoutOutcome(ctx, taskName,
                    new LimitExceededException(LimitExceededException.MAX_RUNTIME_SECONDS,
                            actual, ctx.getLimits().maxRuntimeSeconds()));
        }
        if (ctx != null && ctx.isLeaseLost()) {
            String reason = ctx.getCancelReason() != null ? ctx.getCancelReason() : "lease lost";
            return failureOutcome(ctx, taskName, FetchErrorCategory.TRANSIENT_ERROR,
                    "任务租约丢失（可能被其他执行程序接管）: " + reason,
                    null, null, null, reason, false);
        }
        if (ctx != null && ctx.isCancelRequested()) {
            String reason = ctx.getCancelReason() != null ? ctx.getCancelReason() : "cancelled by admin";
            return cancelledOutcome(ctx, taskName, new TaskCancelledException(reason, ctx.isForceCancel()));
        }
        if (e instanceof InterruptedException
                || (e instanceof java.io.InterruptedIOException && Thread.currentThread().isInterrupted())) {
            return cancelledOutcome(ctx, taskName, new TaskCancelledException("interrupted", true));
        }
        if (ctx != null && ctx.hasUpstreamError()) {
            return failureFromUpstream(ctx, taskName, ctx.getLastUpstreamError());
        }
        if (e instanceof UpstreamRequestFailedException) {
            return failureOutcome(ctx, taskName, FetchErrorCategory.TRANSIENT_ERROR,
                    "上游请求失败: " + e.getMessage(), null, null, null, e.getMessage(), false);
        }
        String type = e.getClass().getSimpleName();
        String msg = e.getMessage() == null ? type : type + ": " + e.getMessage();
        if (e instanceof IllegalArgumentException) {
            return failureOutcome(ctx, taskName, FetchErrorCategory.INVALID_PARAM,
                    msg, null, null, null, e.getMessage(), false);
        }
        if (e instanceof java.io.IOException || e instanceof java.util.concurrent.TimeoutException) {
            return failureOutcome(ctx, taskName, FetchErrorCategory.TRANSIENT_ERROR,
                    "网络异常: " + msg, null, null, null, e.getMessage(), false);
        }
        return failureOutcome(ctx, taskName, FetchErrorCategory.UNEXPECTED_EXTERNAL_RESPONSE,
                "执行异常: " + msg, null, null, null, e.getMessage(), false);
    }

    private Outcome timeoutOutcome(FetchTaskContext ctx, String taskName, LimitExceededException e) {
        Outcome o = new Outcome();
        int fetched = fetchedItemsOf(ctx);
        long now = System.currentTimeMillis();
        String summary = "超过资源上限 " + e.getLimitName() + "：实际 " + e.getActualValue()
                + "，上限 " + e.getLimitValue();
        String ds = dataSourceFor(ctx, taskName);
        String api = apiNameFor(ctx);
        JSONObject limit = new JSONObject();
        limit.put("limitName", e.getLimitName());
        limit.put("actualValue", e.getActualValue());
        limit.put("limitValue", e.getLimitValue());
        o.status = "timeout";
        o.fetchedItemsCount = fetched;
        o.completionStatus = fetched > 0 ? "PARTIAL" : "NONE";
        o.message = summary;
        o.limitDetail = limit;
        o.errorDetail = errorDetail(FetchErrorCategory.LIMIT_EXCEEDED, summary,
                ds, api, paramsSummaryFor(ctx), null, null, now, attemptNoFor(ctx), false);
        o.persistTrace = true;
        return o;
    }

    private Outcome cancelledOutcome(FetchTaskContext ctx, String taskName, TaskCancelledException e) {
        Outcome o = new Outcome();
        int fetched = fetchedItemsOf(ctx);
        long now = System.currentTimeMillis();
        String reason = e.getMessage() == null || e.getMessage().isBlank() ? "cancelled" : e.getMessage();
        String summary = "任务被取消: " + reason;
        // FetchErrorCategory 没有“已取消”取值：取消结果的 error_summary 提供说明，error_category 留空
        o.status = "cancelled";
        o.fetchedItemsCount = fetched;
        o.completionStatus = fetched > 0 ? "PARTIAL" : "NONE";
        o.message = summary;
        o.errorDetail = errorDetail(null, summary,
                dataSourceFor(ctx, taskName), apiNameFor(ctx), paramsSummaryFor(ctx),
                null, null, now, attemptNoFor(ctx), false);
        o.persistTrace = false;
        return o;
    }

    private Outcome cancelledBeforeStartOutcome(FetchTaskContext ctx) {
        Outcome o = new Outcome();
        long now = System.currentTimeMillis();
        String summary = "cancelled before start";
        o.status = "cancelled";
        o.fetchedItemsCount = 0;
        o.completionStatus = "NONE";
        o.message = summary;
        o.errorDetail = errorDetail(null, summary,
                dataSourceFor(ctx, ctx != null ? ctx.getTaskName() : null), null,
                paramsSummaryFor(ctx), null, null, now, attemptNoFor(ctx), false);
        o.persistTrace = false;
        return o;
    }

    private Outcome validationOutcome(FetchTaskContext ctx, String taskName, FetchTaskValidationException e) {
        Outcome o = new Outcome();
        long now = System.currentTimeMillis();
        String summary = e.getMessage() == null ? "参数校验失败" : e.getMessage();
        o.status = "failure";
        o.fetchedItemsCount = 0;
        o.completionStatus = "NONE";
        o.message = summary;
        o.errorDetail = errorDetail(e.getCategory(), summary,
                defaultDataSource(taskName), null, paramsSummaryFor(ctx),
                null, null, now, attemptNoFor(ctx), false);
        if (e.getParamName() != null) {
            o.errorDetail.put("parameter", e.getParamName());
        }
        o.persistTrace = false;
        return o;
    }

    /** 构造 error_detail：三个文本长度上限从 admin-fetch 当前配置读取，先脱敏后截断。 */
    private JSONObject errorDetail(FetchErrorCategory category, String errorSummary, String dataSource,
                                   String apiName, String requestParamsSummary, String upstreamErrorCode,
                                   String upstreamErrorMessage, long occurredAt, Integer attemptNo,
                                   boolean suspectDefinition) {
        return FetchErrorClassifier.buildErrorDetail(category, errorSummary, dataSource, apiName,
                requestParamsSummary, upstreamErrorCode, upstreamErrorMessage, occurredAt, attemptNo,
                suspectDefinition, currentSettings());
    }

    private int fetchedItemsOf(FetchTaskContext ctx) {
        if (ctx == null) {
            return 0;
        }
        long items = ctx.getItems();
        return items > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) Math.max(0L, items);
    }

    private Integer attemptNoFor(FetchTaskContext ctx) {
        return ctx != null ? ctx.getAttemptNo() : null;
    }

    private String dataSourceFor(FetchTaskContext ctx, String taskName) {
        if (ctx != null && ctx.getLastDataSource() != null) {
            return ctx.getLastDataSource();
        }
        return defaultDataSource(taskName);
    }

    private String defaultDataSource(String taskName) {
        if (taskName == null) {
            return null;
        }
        if (taskName.startsWith("tiingo")) {
            return "tiingo";
        }
        if (taskName.startsWith("rag_")) {
            return "rag";
        }
        return "tushare";
    }

    private String apiNameFor(FetchTaskContext ctx) {
        return ctx != null ? ctx.getLastApiName() : null;
    }

    private String paramsSummaryFor(FetchTaskContext ctx) {
        if (ctx == null) {
            return null;
        }
        return ctx.getLastRequestParamsSummary() != null
                ? ctx.getLastRequestParamsSummary() : ctx.getRequestParamsSummary();
    }

    private void validateTaskSupported(String taskName, int taskSubType) {
        Set<Integer> allowed = SUPPORTED_TASK_SUBTYPES.get(taskName);
        if (allowed == null) {
            throw new FetchTaskValidationException(FetchErrorCategory.INVALID_PARAM, "task_name",
                    "不支持的任务名称: " + taskName);
        }
        if (!allowed.isEmpty() && !allowed.contains(taskSubType)) {
            throw new FetchTaskValidationException(FetchErrorCategory.INVALID_PARAM, "task_sub_type",
                    "任务 " + taskName + " 不支持子类型 task_sub_type=" + taskSubType);
        }
    }

    private void sendOutcome(String taskUuid, String taskName, Integer taskSubType,
                             RunningTask run, FetchTaskContext ctx, Outcome outcome) {
        if (taskUuid == null || taskUuid.isBlank()) {
            if (log.isDebugEnabled()) {
                log.debug("Skip sending task result because task_uuid is blank");
            }
            return;
        }
        if (run == null || run.legacy || run.attemptUuid == null) {
            sendLegacyResult(taskUuid, taskName, taskSubType, outcome, ctx);
        } else {
            Outcome effective = applyLateCancelCheck(taskUuid, taskName, ctx, outcome);
            sendNewResult(taskUuid, taskName, taskSubType, run, ctx, effective);
        }
    }

    /**
     * 发送 result 前再核对一次取消标志：任务已跑完但取消标志已经写入时，晚到的结果按
     * cancelled 上报，避免覆盖控制面已经写入的取消状态；但已写入的数据必须保留——
     * 保留实际已取条数 fetchedItemsCount，条数大于 0 时完成情况记 PARTIAL，等于 0 才记 NONE。
     * 结果状态本来就是 cancelled 时保留原结论（正常取消可以带 PARTIAL 条数）。
     */
    private Outcome applyLateCancelCheck(String taskUuid, String taskName, FetchTaskContext ctx, Outcome outcome) {
        if (outcome == null || "cancelled".equals(outcome.status)) {
            return outcome;
        }
        String flag;
        try {
            flag = leaseManager.readCancelFlag(taskUuid);
        } catch (Exception e) {
            flag = null;
        }
        if (flag == null) {
            return outcome;
        }
        int fetched = Math.max(0, outcome.fetchedItemsCount);
        String completion = fetched > 0 ? "PARTIAL" : "NONE";
        log.info("Fetch task [{}] attempt [{}] attemptNo={} cancel flag detected before sending result (flag={}), report cancelled with fetchedItemsCount={} completionStatus={}",
                taskUuid, ctx != null ? ctx.getAttemptUuid() : null,
                ctx != null ? ctx.getAttemptNo() : null, flag, fetched, completion);
        Outcome late = new Outcome();
        long now = System.currentTimeMillis();
        String summary = "任务结束时检测到取消标志（" + flag + "），晚到结果按已取消上报，已写入条数予以保留";
        late.status = "cancelled";
        late.fetchedItemsCount = fetched;
        late.completionStatus = completion;
        late.message = summary;
        late.errorDetail = errorDetail(null, summary,
                dataSourceFor(ctx, taskName), apiNameFor(ctx), paramsSummaryFor(ctx),
                null, null, now, attemptNoFor(ctx), false);
        late.persistTrace = false;
        return late;
    }

    /** 旧格式结果消息：字段与旧实现保持一致（无 attempt/完成情况/错误详情）。 */
    private void sendLegacyResult(String taskUuid, String taskName, Integer taskSubType,
                                  Outcome outcome, FetchTaskContext ctx) {
        String status;
        int fetched;
        String message;
        if ("success".equals(outcome.status)) {
            status = "success";
            fetched = outcome.fetchedItemsCount;
            message = null;
        } else {
            status = "failure";
            fetched = outcome.legacyFetched != null ? outcome.legacyFetched : -1;
            message = outcome.legacyMessage != null ? outcome.legacyMessage : outcome.message;
        }
        JSONObject payload = new JSONObject();
        payload.put("task_uuid", taskUuid);
        payload.put("task_name", taskName);
        payload.put("task_sub_type", taskSubType);
        payload.put("fetched_items_count", fetched);
        payload.put("status", status);
        if (message != null && !message.isBlank()) {
            payload.put("message", truncateMessage(message, ctx));
        }
        payload.put("updated_at", System.currentTimeMillis());
        sendResultPayload(taskUuid, payload);
    }

    /** 新模型结果消息：追加 attempt/completion_status/error_detail/limit_detail/租约与心跳时间字段。 */
    private void sendNewResult(String taskUuid, String taskName, Integer taskSubType,
                               RunningTask run, FetchTaskContext ctx, Outcome outcome) {
        JSONObject payload = new JSONObject();
        payload.put("event", "result");
        payload.put("task_uuid", taskUuid);
        payload.put("task_name", taskName);
        payload.put("task_sub_type", taskSubType);
        payload.put("attempt_uuid", run.attemptUuid);
        if (run.attemptNo != null) {
            payload.put("attempt_no", run.attemptNo);
        }
        payload.put("status", outcome.status);
        payload.put("fetched_items_count", outcome.fetchedItemsCount);
        payload.put("completion_status", outcome.completionStatus);
        if (outcome.message != null && !outcome.message.isBlank()) {
            payload.put("message", shouldPreserveFullValidationMessage(outcome.errorDetail)
                    ? FetchRedaction.redact(outcome.message) : truncateMessage(outcome.message, ctx));
        }
        if (outcome.errorDetail != null) {
            payload.put("error_detail", outcome.errorDetail);
        }
        if (outcome.limitDetail != null) {
            payload.put("limit_detail", outcome.limitDetail);
        }
        if (run.leaseExpiresAt > 0) {
            payload.put("lease_expires_at", run.leaseExpiresAt);
        }
        if (run.lastHeartbeatAt > 0) {
            payload.put("heartbeat_at", run.lastHeartbeatAt);
        }
        payload.put("updated_at", System.currentTimeMillis());
        sendResultPayload(taskUuid, payload);
    }

    /**
     * 指数代码清单的错误必须在任务详情中列出全部名录外代码，不能只保留前 8000 个字符。
     * 其他结果仍按原有日志长度上限截断；这里只豁免清单参数校验消息，并继续做凭据脱敏。
     */
    private boolean shouldPreserveFullValidationMessage(JSONObject errorDetail) {
        return errorDetail != null
                && FetchErrorCategory.INVALID_PARAM.name().equals(errorDetail.getString("errorCategory"))
                && "ts_codes".equals(errorDetail.getString("parameter"));
    }

    private String truncateMessage(String message, FetchTaskContext ctx) {
        int maxChars = ctx != null ? ctx.getLimits().logMaxChars() : 8000;
        return FetchRedaction.redactAndTruncate(message, maxChars);
    }

    /** 发送任务开始消息（event=started）。 */
    private void sendStartedMessage(String taskUuid, String taskName, Integer taskSubType,
                                    String attemptUuid, Integer attemptNo,
                                    long leaseExpiresAt, long heartbeatAt) {
        if (taskUuid == null || taskUuid.isBlank()) {
            return;
        }
        JSONObject payload = new JSONObject();
        payload.put("event", "started");
        payload.put("task_uuid", taskUuid);
        payload.put("task_name", taskName);
        payload.put("task_sub_type", taskSubType);
        payload.put("attempt_uuid", attemptUuid);
        if (attemptNo != null) {
            payload.put("attempt_no", attemptNo);
        }
        payload.put("status", "running");
        payload.put("lease_expires_at", leaseExpiresAt);
        payload.put("heartbeat_at", heartbeatAt);
        payload.put("updated_at", System.currentTimeMillis());
        sendResultPayload(taskUuid, payload);
    }

    /** 通过 RabbitMQ 发送任务/尝试事件（started/result）到结果交换机。 */
    private void sendResultPayload(String taskUuid, JSONObject payload) {
        // 结果交换机保持共用；结果路由键与任务队列一样按流量范围隔离，避免候选泳道的结果被主实例旧消费者抢走。
        String routingKey = LaneQueueNames.qualify(
                DomesticFetchRabbitConfig.FETCH_RESULT_ROUTING_KEY, trafficScopeId);
        try {
            if (log.isDebugEnabled()) {
                log.debug("Sending fetch task message exchange={} routingKey={} payload={}",
                        DomesticFetchRabbitConfig.FETCH_RESULT_EXCHANGE,
                        routingKey,
                        payload.toJSONString());
            }
            rabbitTemplate.convertAndSend(
                    DomesticFetchRabbitConfig.FETCH_RESULT_EXCHANGE,
                    routingKey,
                    payload.toJSONString());
        } catch (Exception e) {
            log.error("Failed to send fetch task result for {}", taskUuid, e);
        }
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> asMap(Object value) {
        if (value instanceof Map<?, ?> map) {
            Map<String, Object> out = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                if (entry.getKey() != null) {
                    out.put(String.valueOf(entry.getKey()), entry.getValue());
                }
            }
            return out;
        }
        return null;
    }

    private String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    /** 与任务展开端共用同一套代码清单解析规则，避免 resolved_params 绕过目录校验后行为不一致。 */
    private List<String> explicitTsCodes(Map<String, Object> params) {
        try {
            List<String> codes = TsCodeListParser.normalize(params.get("ts_codes"));
            return codes == null ? List.of() : codes;
        } catch (IllegalArgumentException e) {
            throw new FetchTaskValidationException(FetchErrorCategory.INVALID_PARAM, "ts_codes", e.getMessage());
        }
    }

    private List<String> toStringList(Object raw) {
        if (raw == null) {
            return List.of();
        }
        if (raw instanceof JSONArray arr) {
            return arr.toJavaList(String.class);
        }
        if (raw instanceof Collection<?> collection) {
            List<String> out = new ArrayList<>();
            for (Object item : collection) {
                if (item != null) {
                    out.add(item.toString());
                }
            }
            return out;
        }
        String text = raw.toString().trim();
        if (text.isEmpty()) {
            return List.of();
        }
        List<String> out = new ArrayList<>();
        for (String part : text.split(",")) {
            String trimmed = part.trim();
            if (!trimmed.isEmpty()) {
                out.add(trimmed);
            }
        }
        return out;
    }

    /** 将 yyyyMMdd 字符串或已有的 long/Number 转换为毫秒时间戳。解析失败时记录警告并返回 0L。 */
    private long dateToTs(Object value) {
        if (value == null) return 0L;
        if (value instanceof Number n) return n.longValue();
        String s = value.toString().trim();
        if (s.isEmpty()) return 0L;
        if (s.matches("\\d{8}")) {
            Long ts = DateConvertUtils.convertDateStrToLong(s, "yyyyMMdd");
            if (ts != null && ts >= 0) return ts;
            log.warn("dateToTs 解析失败: yyyyMMdd 格式转换异常, 输入='{}'", s);
            return 0L;
        }
        try {
            return Long.parseLong(s);
        } catch (NumberFormatException e) {
            log.warn("dateToTs 解析失败: 无法将 '{}' 转换为时间戳", s);
            return 0L;
        }
    }

    /**
     * 本地指数每批条数：与 Catalog / 展开层字段名 {@code index_batch_limit} 一致；
     * 兼容历史 payload 中的 {@code index_limit} 以及与 TuShare 分页同名的 {@code limit}（旧任务）。
     */
    private int indexBatchLimit(Map<String, Object> p) {
        if (p.get("index_batch_limit") != null) {
            return num(p, "index_batch_limit");
        }
        if (p.get("index_limit") != null) {
            return num(p, "index_limit");
        }
        return num(p, "limit");
    }

    /** 安全获取字符串，null 时返回空串。 */
    private String str(Map<String, Object> map, String key) {
        Object v = map.get(key);
        return v != null ? v.toString() : "";
    }

    /** 安全获取整数，null 或非数字时返回 0。 */
    private int num(Map<String, Object> map, String key) {
        Object v = map.get(key);
        if (v instanceof Number n) return n.intValue();
        if (v != null) {
            try {
                return Integer.parseInt(v.toString().trim());
            } catch (NumberFormatException ignored) {
            }
        }
        return 0;
    }

}
