package world.willfrog.agentlangchain.trace;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import world.willfrog.agent.platform.config.AgentRunTraceProperties;
import world.willfrog.agent.platform.config.AgentRunTraceSettings;
import world.willfrog.agent.platform.service.AgentRunTraceMetrics;

import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 运行轨迹到期清理任务。
 *
 * <p>职责边界：删除 {@code alphafrog_agent_run_trace_detail} 与
 * {@code alphafrog_agent_run_trace_event} 中 {@code expires_at < CURRENT_TIMESTAMP}
 * 的行，不修改运行表，不清除轨迹不完整标记，不按当前保留天数重算旧记录。每条记录写入时已经按当时保留天数算好
 * {@code expires_at}，所以热改保留天数只影响之后新写入的记录。两张表共用一次锁会话，各自独立批次预算；
 * 一张表的批次失败后跳过该表剩余批次，另一张表继续。</p>
 *
 * <p>调度与执行分离：{@link #scheduledTrigger()} 只检查热开关
 * {@code agent.runTrace.cleanup.enabled} 并把一轮清理提交到专用单线程执行器后立即返回，
 * 不占用 Spring 默认的单线程调度器。</p>
 *
 * <p>单实例与分批：每轮在一条专用数据库连接上尝试 {@code pg_try_advisory_lock}，拿不到锁说明
 * 另一个实例正在清理，直接记 debug 并跳过；每批一个独立短事务（先设本地锁等待与语句超时，
 * 再按 {@code (expires_at, id)} 索引删除，每批最多 {@code batchSize} 行），批间停顿
 * {@code pauseMillis}，直到某批少于 {@code batchSize} 行或达到 {@code maxBatchesPerRun} 批。
 * 达到批次上限时用同一连接统计剩余到期行数写进 {@code remainingDueRows}；统计失败单独记录日志，
 * 汇总字段写 {@code unknown}，已删除批次仍然有效，本轮不记为失败。一张表的删除失败记录
 * {@code CLEANUP_FAILED}，跳过该表剩余批次，另一张表继续；剩余记录等下一次调度继续，不另设重试队列。
 * 每轮先清理归档表，再清理长期明细表。</p>
 *
 * <p>每轮执行结束（拿到清理会话后）固定输出一条 {@code AF_TRAJECTORY_CLEANUP event=CLEANUP_SUMMARY}
 * 结构化日志；结构化日志统一走固定 logger 名 {@code AgentRunTraceMetrics}，日志里不出现内容原文
 * 或凭据。汇总日志的 {@code writeFailures}、{@code retries}、{@code retrySuccess}、
 * {@code retryFailure} 四个字段读取 {@link AgentRunTraceMetrics#snapshot()} 的进程内写入累计值；
 * 快照获取异常时单独记告警、四个字段写 {@code unknown}，不把本轮清理记为失败。</p>
 *
 * <p>指标口径：{@code CLEANUP_SUMMARY} 与 {@code CLEANUP_FAILED} 两条日志都固定带
 * {@code scope=process_cumulative}，表示 {@code writeFailures}、{@code retries}、
 * {@code retrySuccess}、{@code retryFailure} 四个字段是本进程启动以来的累计快照值：既不是本轮
 * 清理的增量，也不是多实例/全集群合计（每个实例各自上报自己的累计值，跨实例不自动相加）。
 * 其余字段（{@code deleted}、{@code batches}、{@code remainingDueRows}、{@code durationMs}）
 * 描述本轮清理本身。</p>
 *
 * <p>调度参数来源：{@code @Scheduled} 的 cron 与 zone 占位符直接按环境属性解析，Spring 占位符
 * 不做宽松绑定，因此只能配置为短横线键名 {@code agent.run-trace.cleanup.cron} 与
 * {@code agent.run-trace.cleanup.zone}；写成驼峰 {@code agent.runTrace.cleanup.cron} 会静默
 * 回退到默认值。本类用 {@code @Value} 注入同一组占位符，在 {@link #logEffectiveSchedule()}
 * 启动时打印实际生效值，修改需重启服务。清理调优字段（batchSize、maxBatchesPerRun、
 * pauseMillis、lockTimeoutMs、statementTimeoutMs）仍由 {@link AgentRunTraceProperties} 绑定。</p>
 */
@Component
public class AgentRunTraceRetentionCleanupJob {

    /** 清理结构化日志的固定 logger 名，便于集中日志按 {@code AF_TRAJECTORY_CLEANUP} 检索。 */
    static final String METRICS_LOGGER_NAME = "AgentRunTraceMetrics";

    /**
     * 单实例清理使用的固定会话级咨询锁键。
     *
     * <p>取 8 字节 ASCII {@code AFRTRCLN} 对应的正 bigint（4703537382945934414），
     * 语义上标识「运行轨迹长期明细表到期清理」，避免与其他咨询锁撞键；固定不变才能保证
     * 多实例、重启前后争的是同一把锁。</p>
     */
    static final long CLEANUP_ADVISORY_LOCK_KEY = 0x4146525452434C4EL;

    private static final Logger log = LoggerFactory.getLogger(AgentRunTraceRetentionCleanupJob.class);
    private static final Logger METRICS_LOG = LoggerFactory.getLogger(METRICS_LOGGER_NAME);

    private static final String REMAINING_UNKNOWN = "unknown";
    private static final String REMAINING_ZERO = "0";
    private static final int DEFAULT_BATCH_SIZE = 1000;
    private static final int DEFAULT_MAX_BATCHES_PER_RUN = 2000;
    private static final long DEFAULT_PAUSE_MILLIS = 100L;
    private static final long DEFAULT_LOCK_TIMEOUT_MS = 5000L;
    private static final long DEFAULT_STATEMENT_TIMEOUT_MS = 30000L;
    private static final String THREAD_NAME = "agent-run-trace-cleanup";
    private static final String DEFAULT_CLEANUP_CRON = "0 0 3 * * *";
    private static final String DEFAULT_CLEANUP_ZONE = "Asia/Shanghai";

    /**
     * 实际生效的调度 cron，与 {@link #scheduledTrigger()} 上 {@code @Scheduled} 占位符使用同一键名与默认值。
     *
     * <p>字段初始值即默认值，保证直接 new 出来的测试对象也可读取；Spring 注入时会按环境属性覆盖。</p>
     */
    @Value("${agent.run-trace.cleanup.cron:0 0 3 * * *}")
    private String effectiveCleanupCron = DEFAULT_CLEANUP_CRON;

    /**
     * 实际生效的调度时区，与 {@link #scheduledTrigger()} 上 {@code @Scheduled} 占位符使用同一键名与默认值。
     *
     * <p>字段初始值即默认值，保证直接 new 出来的测试对象也可读取；Spring 注入时会按环境属性覆盖。</p>
     */
    @Value("${agent.run-trace.cleanup.zone:Asia/Shanghai}")
    private String effectiveCleanupZone = DEFAULT_CLEANUP_ZONE;

    private final AgentRunTraceSettings settings;
    private final AgentRunTraceProperties properties;
    private final AgentRunTraceCleanupDatabase database;
    private final AgentRunTraceMetrics metrics;
    private final Executor cleanupExecutor;
    private final ExecutorService ownedExecutor;
    private final Sleeper sleeper;

    /** 防止上一轮还没结束又排队提交下一轮；一次只允许一个清理任务在途或排队。 */
    private final AtomicBoolean taskInFlight = new AtomicBoolean(false);

    /** 兼容旧调用方的构造器：不注入写入指标，汇总四个写入指标字段按 0 输出。 */
    public AgentRunTraceRetentionCleanupJob(AgentRunTraceSettings settings,
                                            AgentRunTraceProperties properties,
                                            AgentRunTraceCleanupDatabase database) {
        this(settings, properties, database, (AgentRunTraceMetrics) null);
    }

    /** Spring 使用的构造器：创建本任务专属的单线程守护执行器并注入写入服务指标组件。 */
    @Autowired
    public AgentRunTraceRetentionCleanupJob(AgentRunTraceSettings settings,
                                            AgentRunTraceProperties properties,
                                            AgentRunTraceCleanupDatabase database,
                                            AgentRunTraceMetrics metrics) {
        this.settings = settings;
        this.properties = properties;
        this.database = database;
        this.metrics = metrics;
        this.ownedExecutor = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, THREAD_NAME);
            thread.setDaemon(true);
            return thread;
        });
        this.cleanupExecutor = ownedExecutor;
        this.sleeper = Thread::sleep;
    }

    /** 测试使用的构造器：注入执行器，避免测试依赖真实后台线程；写入指标按 0 输出。 */
    AgentRunTraceRetentionCleanupJob(AgentRunTraceSettings settings,
                                     AgentRunTraceProperties properties,
                                     AgentRunTraceCleanupDatabase database,
                                     Executor cleanupExecutor) {
        this(settings, properties, database, cleanupExecutor, Thread::sleep, null);
    }

    /** 测试使用的构造器：注入执行器与批间停顿实现；写入指标按 0 输出。 */
    AgentRunTraceRetentionCleanupJob(AgentRunTraceSettings settings,
                                     AgentRunTraceProperties properties,
                                     AgentRunTraceCleanupDatabase database,
                                     Executor cleanupExecutor,
                                     Sleeper sleeper) {
        this(settings, properties, database, cleanupExecutor, sleeper, null);
    }

    /** 测试使用的完整构造器：注入执行器、批间停顿实现与写入指标 mock/spy。 */
    AgentRunTraceRetentionCleanupJob(AgentRunTraceSettings settings,
                                     AgentRunTraceProperties properties,
                                     AgentRunTraceCleanupDatabase database,
                                     Executor cleanupExecutor,
                                     Sleeper sleeper,
                                     AgentRunTraceMetrics metrics) {
        this.settings = settings;
        this.properties = properties;
        this.database = database;
        this.metrics = metrics;
        this.cleanupExecutor = cleanupExecutor;
        this.ownedExecutor = null;
        this.sleeper = sleeper;
    }

    /**
     * 启动后打印一次实际生效的调度参数，便于确认环境属性是否按预期覆盖默认值。
     *
     * <p>只打印 cron 与 zone，不打印任何凭据或密钥。Spring 注入完 {@code @Value} 字段后执行；
     * 直接 new 出来的测试对象也可手动调用，字段为默认值。</p>
     */
    @PostConstruct
    void logEffectiveSchedule() {
        log.info("运行轨迹到期清理调度参数已生效: cron={} zone={}；调度键只能写成短横线 "
                        + "agent.run-trace.cleanup.cron 与 agent.run-trace.cleanup.zone（@Scheduled 占位符不做"
                        + "宽松绑定，驼峰写法会静默回退默认值），修改调度配置需重启服务",
                effectiveCleanupCron, effectiveCleanupZone);
    }

    /** 测试与诊断观察用：返回实际生效的清理调度 cron 配置值。 */
    String effectiveCleanupCron() {
        return effectiveCleanupCron;
    }

    /** 测试与诊断观察用：返回实际生效的清理调度时区配置值。 */
    String effectiveCleanupZone() {
        return effectiveCleanupZone;
    }

    /**
     * 调度入口：只读热开关并提交到专用单线程执行器，立即返回。
     *
     * <p>cron 与 zone 使用 kebab-case 占位符并在启动时固定，改值需重启；是否执行每轮重新读热开关，
     * 停用后不删除，重新打开后下一次调度继续。实际清理前在任务线程里还会再读一次热开关，
     * 避免提交后、执行前开关被关闭。提交失败只告警，不抛给调度线程。</p>
     */
    @Scheduled(cron = "${agent.run-trace.cleanup.cron:0 0 3 * * *}",
            zone = "${agent.run-trace.cleanup.zone:Asia/Shanghai}")
    public void scheduledTrigger() {
        if (!cleanupEnabled()) {
            log.debug("运行轨迹到期清理热开关已关闭，跳过本次调度");
            return;
        }
        if (!taskInFlight.compareAndSet(false, true)) {
            log.debug("上一轮运行轨迹到期清理尚未结束，跳过本次调度");
            return;
        }
        try {
            cleanupExecutor.execute(() -> {
                try {
                    cleanupOnce();
                } catch (Throwable failure) {
                    // 数据库失败等预期异常已在 cleanupOnce 内记录结构化失败日志，这里兜底意外错误。
                    log.error("运行轨迹到期清理任务异常结束: error={}",
                            failure.getClass().getSimpleName(), failure);
                } finally {
                    taskInFlight.set(false);
                }
            });
        } catch (RuntimeException rejected) {
            taskInFlight.set(false);
            log.warn("提交运行轨迹到期清理任务失败，下一次调度继续: error={}",
                    rejected.getClass().getSimpleName(), rejected);
        }
    }

    /**
     * 在当前线程执行一轮清理；由 {@link #scheduledTrigger()} 提交到专用线程后调用，
     * 单元测试也可直接调用它验证循环、锁、开关与日志。
     */
    void cleanupOnce() {
        if (!cleanupEnabled()) {
            log.debug("运行轨迹到期清理热开关已关闭，跳过本轮清理");
            return;
        }
        long startedAtNanos = System.nanoTime();
        CleanupConfig config = resolveCleanupConfig();
        RunStats stats = new RunStats();

        AgentRunTraceCleanupDatabase.Session session;
        try {
            session = database.openLockedSession(CLEANUP_ADVISORY_LOCK_KEY);
        } catch (RuntimeException failure) {
            stats.remainingDueRows = REMAINING_UNKNOWN;
            WriteMetrics write = currentWriteMetrics();
            logCleanupFailed("acquire_lock", stats, startedAtNanos, failure, write);
            logSummary(stats, startedAtNanos, write);
            return;
        }
        if (session == null) {
            log.debug("未取得运行轨迹到期清理单实例锁，另一实例可能正在清理，跳过本轮: lockKey={}",
                    CLEANUP_ADVISORY_LOCK_KEY);
            return;
        }

        TableRun archive = new TableRun("archive");
        TableRun detail = new TableRun("detail");
        try {
            cleanupOneTable(session, config, archive);
            cleanupOneTable(session, config, detail);
        } finally {
            try {
                session.close();
            } catch (RuntimeException closeFailure) {
                log.warn("关闭运行轨迹到期清理专用会话失败: error={}",
                        closeFailure.getClass().getSimpleName(), closeFailure);
            }
        }
        stats.deleted = detail.deleted + archive.deleted;
        stats.batches = detail.batches + archive.batches;
        stats.remainingDueRows = combineRemaining(detail, archive);
        WriteMetrics write = currentWriteMetrics();
        RuntimeException cleanupFailure = firstFailure(detail, archive);
        if (cleanupFailure != null) {
            logCleanupFailed("delete_batch", stats, startedAtNanos, cleanupFailure, write);
        }
        logSummary(stats, startedAtNanos, write);
    }

    /**
     * 单张表独立批次循环。计数或任一批次失败时回滚该批次、跳过本表剩余批次，不重试到耗尽预算。
     */
    private void cleanupOneTable(AgentRunTraceCleanupDatabase.Session session,
                                 CleanupConfig config,
                                 TableRun table) {
        try {
            deleteDueRows(session, config, table);
            if (table.reachedMaxBatches) {
                recordRemainingDueRows(session, config, table);
            }
        } catch (RuntimeException failure) {
            table.failure = failure;
            table.remainingDueRows = REMAINING_UNKNOWN;
            log.warn("运行轨迹到期清理跳过该表本轮剩余批次: table={} deleted={} batches={} error={}",
                    table.name, table.deleted, table.batches, failure.getClass().getSimpleName(), failure);
        }
    }

    /** 循环分批删除，直到某批少于批次大小（正常删完）或达到该表单次批次上限。 */
    private void deleteDueRows(AgentRunTraceCleanupDatabase.Session session,
                               CleanupConfig config,
                               TableRun table) {
        while (true) {
            long affected = table.name.equals("archive")
                    ? session.deleteArchiveEventDueBatch(
                            config.batchSize(), config.lockTimeoutMs(), config.statementTimeoutMs())
                    : session.deleteDueBatch(
                            config.batchSize(), config.lockTimeoutMs(), config.statementTimeoutMs());
            table.batches++;
            table.deleted += affected;
            pauseAfterBatch(config.pauseMillis());
            if (affected < config.batchSize()) {
                table.remainingDueRows = REMAINING_ZERO;
                return;
            }
            if (table.batches >= config.maxBatchesPerRun()) {
                table.reachedMaxBatches = true;
                return;
            }
        }
    }

    /**
     * 达到批次上限后统计该表剩余到期行数。
     *
     * <p>该统计只是给运维观察「清理是否追得上」，失败时单独记一条告警，该表 remaining 写
     * {@code unknown}，已删批次有效，本轮不把该表记为删除失败。</p>
     */
    private void recordRemainingDueRows(AgentRunTraceCleanupDatabase.Session session,
                                        CleanupConfig config,
                                        TableRun table) {
        try {
            long remaining = table.name.equals("archive")
                    ? session.countArchiveEventDue(config.lockTimeoutMs(), config.statementTimeoutMs())
                    : session.countDue(config.lockTimeoutMs(), config.statementTimeoutMs());
            table.remainingDueRows = Long.toString(remaining);
        } catch (RuntimeException countFailure) {
            table.remainingDueRows = REMAINING_UNKNOWN;
            log.warn("运行轨迹到期清理达到批次上限后统计剩余到期行数失败，汇总日志 remainingDueRows 记为 unknown，"
                            + "本轮已删除批次有效、不记为失败: table={} deleted={} batches={} error={}",
                    table.name, table.deleted, table.batches, countFailure.getClass().getSimpleName(),
                    countFailure);
        }
    }

    private static String combineRemaining(TableRun detail, TableRun archive) {
        if (detail.failure != null || archive.failure != null) {
            return REMAINING_UNKNOWN;
        }
        if (REMAINING_UNKNOWN.equals(detail.remainingDueRows)
                || REMAINING_UNKNOWN.equals(archive.remainingDueRows)) {
            return REMAINING_UNKNOWN;
        }
        long detailRemaining = parseRemaining(detail.remainingDueRows);
        long archiveRemaining = parseRemaining(archive.remainingDueRows);
        return Long.toString(detailRemaining + archiveRemaining);
    }

    private static long parseRemaining(String remaining) {
        if (remaining == null || remaining.isBlank() || REMAINING_UNKNOWN.equals(remaining)) {
            return 0L;
        }
        return Long.parseLong(remaining);
    }

    private static RuntimeException firstFailure(TableRun detail, TableRun archive) {
        if (detail.failure != null) {
            return detail.failure;
        }
        return archive.failure;
    }

    private void pauseAfterBatch(long pauseMillis) {
        if (pauseMillis <= 0) {
            return;
        }
        try {
            sleeper.sleep(pauseMillis);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("运行轨迹到期清理在批次间停顿被中断", interrupted);
        }
    }

    private void logCleanupFailed(String stage,
                                  RunStats stats,
                                  long startedAtNanos,
                                  RuntimeException failure,
                                  WriteMetrics write) {
        long durationMs = elapsedMillis(startedAtNanos);
        // 固定带 scope=process_cumulative：四个写入指标字段是本进程启动以来的累计快照值，
        // 既不是本轮增量，也不是多实例/全集群合计，跨实例不自动相加。
        METRICS_LOG.error("AF_TRAJECTORY_CLEANUP event=CLEANUP_FAILED scope=process_cumulative stage={} "
                        + "deleted={} batches={} remainingDueRows=unknown writeFailures={} retries={} "
                        + "retrySuccess={} retryFailure={} durationMs={} reason={}",
                stage, stats.deleted, stats.batches,
                write.writeFailures(), write.retries(), write.retrySuccess(), write.retryFailure(),
                durationMs, failure.getClass().getSimpleName(), failure);
    }

    private void logSummary(RunStats stats, long startedAtNanos, WriteMetrics write) {
        long durationMs = elapsedMillis(startedAtNanos);
        // 固定带 scope=process_cumulative：四个写入指标字段是本进程启动以来的累计快照值，
        // 既不是本轮增量，也不是多实例/全集群合计，跨实例不自动相加。
        METRICS_LOG.info("AF_TRAJECTORY_CLEANUP event=CLEANUP_SUMMARY scope=process_cumulative deleted={} "
                        + "batches={} remainingDueRows={} writeFailures={} retries={} retrySuccess={} "
                        + "retryFailure={} durationMs={}",
                stats.deleted, stats.batches, stats.remainingDueRows,
                write.writeFailures(), write.retries(), write.retrySuccess(), write.retryFailure(), durationMs);
    }

    /**
     * 读取写入服务的进程内累计指标快照并映射到清理汇总字段。
     *
     * <p>字段对应：{@code writeFailures ← snapshot.writeFailures()}、
     * {@code retries ← snapshot.writeRetries()}、{@code retrySuccess ← snapshot.backfillSuccesses()}、
     * {@code retryFailure ← snapshot.backfillFailures()}。这四个值都是本进程启动以来的累计快照，
     * 不是本轮清理增量，也不是全集群合计；对应日志固定带 {@code scope=process_cumulative} 标明口径。
     * 未注入指标组件（兼容构造器）时按 0 输出；读取异常或快照为空时单独记告警、四个字段统一写
     * {@code unknown}，不把本轮清理记为失败。</p>
     */
    private WriteMetrics currentWriteMetrics() {
        if (metrics == null) {
            return WriteMetrics.ZERO;
        }
        try {
            AgentRunTraceMetrics.MetricsSnapshot snapshot = metrics.snapshot();
            if (snapshot == null) {
                log.warn("运行轨迹写入累计指标快照为空，清理汇总四个写入指标字段记为 unknown，本轮清理结果不受影响");
                return WriteMetrics.UNKNOWN;
            }
            return new WriteMetrics(
                    Long.toString(snapshot.writeFailures()),
                    Long.toString(snapshot.writeRetries()),
                    Long.toString(snapshot.backfillSuccesses()),
                    Long.toString(snapshot.backfillFailures()));
        } catch (RuntimeException failure) {
            log.warn("读取运行轨迹写入累计指标快照失败，清理汇总四个写入指标字段记为 unknown，"
                            + "本轮清理结果不受影响: error={}",
                    failure.getClass().getSimpleName(), failure);
            return WriteMetrics.UNKNOWN;
        }
    }

    /** 读取热开关；配置读取本身异常时按关闭处理，不向调度器抛出。 */
    private boolean cleanupEnabled() {
        if (settings == null) {
            return AgentRunTraceSettings.DEFAULT_CLEANUP_ENABLED;
        }
        try {
            return settings.cleanupEnabled();
        } catch (RuntimeException failure) {
            log.warn("读取运行轨迹到期清理热开关失败，按停用处理: error={}",
                    failure.getClass().getSimpleName(), failure);
            return false;
        }
    }

    /** 每轮开始时解析一次启动绑定参数，数值非法时回退到方案默认值，避免死循环或零超时。 */
    private CleanupConfig resolveCleanupConfig() {
        AgentRunTraceProperties.Cleanup source = properties == null ? null : properties.getCleanup();
        if (source == null) {
            return new CleanupConfig(DEFAULT_BATCH_SIZE, DEFAULT_MAX_BATCHES_PER_RUN,
                    DEFAULT_PAUSE_MILLIS, DEFAULT_LOCK_TIMEOUT_MS, DEFAULT_STATEMENT_TIMEOUT_MS);
        }
        int batchSize = source.getBatchSize() > 0 ? source.getBatchSize() : DEFAULT_BATCH_SIZE;
        int maxBatchesPerRun = source.getMaxBatchesPerRun() > 0
                ? source.getMaxBatchesPerRun() : DEFAULT_MAX_BATCHES_PER_RUN;
        long pauseMillis = source.getPauseMillis() >= 0 ? source.getPauseMillis() : DEFAULT_PAUSE_MILLIS;
        long lockTimeoutMs = source.getLockTimeoutMs() > 0
                ? source.getLockTimeoutMs() : DEFAULT_LOCK_TIMEOUT_MS;
        long statementTimeoutMs = source.getStatementTimeoutMs() > 0
                ? source.getStatementTimeoutMs() : DEFAULT_STATEMENT_TIMEOUT_MS;
        return new CleanupConfig(batchSize, maxBatchesPerRun, pauseMillis, lockTimeoutMs, statementTimeoutMs);
    }

    private static long elapsedMillis(long startedAtNanos) {
        return Math.max(0L, (System.nanoTime() - startedAtNanos) / 1_000_000L);
    }

    /** 测试与诊断观察用：当前是否有一轮清理在途或排队。 */
    boolean isTaskInFlight() {
        return taskInFlight.get();
    }

    /** 容器关闭时停止专用执行器；守护线程即使来不及结束也不会阻止 JVM 退出。 */
    @PreDestroy
    public void shutdown() {
        if (ownedExecutor != null) {
            ownedExecutor.shutdownNow();
        }
    }

    /** 一轮清理的合计计数与剩余行数字段。 */
    private static final class RunStats {
        private long deleted;
        private int batches;
        private String remainingDueRows = REMAINING_UNKNOWN;
    }

    /** 单张表本轮的独立批次预算与结果。 */
    private static final class TableRun {
        private final String name;
        private long deleted;
        private int batches;
        private boolean reachedMaxBatches;
        private String remainingDueRows = REMAINING_UNKNOWN;
        private RuntimeException failure;

        private TableRun(String name) {
            this.name = name;
        }
    }

    /** 启动绑定的清理参数快照；非正数已回退默认值，避免批大小为零导致无限循环。 */
    private record CleanupConfig(int batchSize,
                                 int maxBatchesPerRun,
                                 long pauseMillis,
                                 long lockTimeoutMs,
                                 long statementTimeoutMs) {
    }

    /**
     * 写入/补写侧累计计数在汇总日志里的四个字段。
     *
     * <p>值来自 {@link AgentRunTraceMetrics#snapshot()} 的当前进程内累计值（不是本轮增量，
     * 也不是跨实例合计，日志里用 {@code scope=process_cumulative} 标明）；未注入指标组件时用
     * 字符串 {@code "0"}，快照读取异常时四个字段统一用字符串 {@code "unknown"}。</p>
     */
    private record WriteMetrics(String writeFailures,
                                String retries,
                                String retrySuccess,
                                String retryFailure) {
        private static final WriteMetrics ZERO = new WriteMetrics("0", "0", "0", "0");
        private static final WriteMetrics UNKNOWN =
                new WriteMetrics("unknown", "unknown", "unknown", "unknown");
    }

    /** 批间停顿抽象，便于单元测试用记录器替换真实休眠。 */
    @FunctionalInterface
    interface Sleeper {
        void sleep(long millis) throws InterruptedException;
    }
}
