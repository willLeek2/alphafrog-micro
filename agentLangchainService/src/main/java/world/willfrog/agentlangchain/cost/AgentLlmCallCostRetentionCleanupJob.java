package world.willfrog.agentlangchain.cost;

import jakarta.annotation.PostConstruct;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import world.willfrog.agent.platform.config.AgentLlmCallCostProperties;
import world.willfrog.agent.platform.config.AgentLlmCallCostSettings;
import world.willfrog.agent.platform.service.AgentLlmCallCostMetrics;

import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;

/**
 * 模型调用成本明细表的到期清理任务。
 *
 * <p>按清理时刻的 {@code retentionDays} 与 {@code called_at} 计算截止时间：
 * {@code cutoff = now - retentionDays}。运行中把保留天数改短后，下一批会把更早的行纳入归档。</p>
 *
 * <p>每批一个短事务：先 {@code INSERT} 归档表 {@code ON CONFLICT (record_id) DO NOTHING}，
 * 再按归档表已有相同 {@code record_id} 且 {@code called_at < cutoff} 删除原表行。
 * 插入失败则回滚本批，不删除原行。</p>
 *
 * <p>咨询锁键取 8 字节 ASCII {@code AFLLMCST} 对应的正 bigint，与运行轨迹清理锁分开。</p>
 */
@Component
public class AgentLlmCallCostRetentionCleanupJob {

    static final String METRICS_LOGGER_NAME = AgentLlmCallCostMetrics.LOGGER_NAME;

    /**
     * 单实例清理使用的固定会话级咨询锁键。
     *
     * <p>取 8 字节 ASCII {@code AFLLMCST} 对应的正 bigint（4703530751432545108）。</p>
     */
    static final long CLEANUP_ADVISORY_LOCK_KEY = 0x41464C4C4D435354L;

    private static final Logger log = LoggerFactory.getLogger(AgentLlmCallCostRetentionCleanupJob.class);
    private static final Logger METRICS_LOG = LoggerFactory.getLogger(METRICS_LOGGER_NAME);

    private static final String REMAINING_UNKNOWN = "unknown";
    private static final String REMAINING_ZERO = "0";
    private static final int DEFAULT_BATCH_SIZE = 1000;
    private static final int DEFAULT_MAX_BATCHES_PER_RUN = 2000;
    private static final long DEFAULT_PAUSE_MILLIS = 100L;
    private static final long DEFAULT_LOCK_TIMEOUT_MS = 5000L;
    private static final long DEFAULT_STATEMENT_TIMEOUT_MS = 30000L;
    private static final String THREAD_NAME = "agent-llm-call-cost-cleanup";
    private static final String DEFAULT_CLEANUP_CRON = "0 30 3 * * *";
    private static final String DEFAULT_CLEANUP_ZONE = "Asia/Shanghai";
    private static final ZoneId CLEANUP_ZONE = ZoneId.of(DEFAULT_CLEANUP_ZONE);

    @Value("${agent.llm-call-cost.cleanup.cron:0 30 3 * * *}")
    private String effectiveCleanupCron = DEFAULT_CLEANUP_CRON;

    @Value("${agent.llm-call-cost.cleanup.zone:Asia/Shanghai}")
    private String effectiveCleanupZone = DEFAULT_CLEANUP_ZONE;

    private final AgentLlmCallCostSettings settings;
    private final AgentLlmCallCostProperties properties;
    private final AgentLlmCallCostCleanupDatabase database;
    private final AgentLlmCallCostMetrics metrics;
    private final Executor cleanupExecutor;
    private final ExecutorService ownedExecutor;
    private final Sleeper sleeper;
    private final Supplier<OffsetDateTime> clock;

    private final AtomicBoolean taskInFlight = new AtomicBoolean(false);

    public AgentLlmCallCostRetentionCleanupJob(AgentLlmCallCostSettings settings,
                                               AgentLlmCallCostProperties properties,
                                               AgentLlmCallCostCleanupDatabase database) {
        this(settings, properties, database, (AgentLlmCallCostMetrics) null);
    }

    @Autowired
    public AgentLlmCallCostRetentionCleanupJob(AgentLlmCallCostSettings settings,
                                               AgentLlmCallCostProperties properties,
                                               AgentLlmCallCostCleanupDatabase database,
                                               AgentLlmCallCostMetrics metrics) {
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
        this.clock = () -> OffsetDateTime.now(CLEANUP_ZONE);
    }

    AgentLlmCallCostRetentionCleanupJob(AgentLlmCallCostSettings settings,
                                        AgentLlmCallCostProperties properties,
                                        AgentLlmCallCostCleanupDatabase database,
                                        Executor cleanupExecutor) {
        this(settings, properties, database, cleanupExecutor, Thread::sleep, null, null);
    }

    AgentLlmCallCostRetentionCleanupJob(AgentLlmCallCostSettings settings,
                                        AgentLlmCallCostProperties properties,
                                        AgentLlmCallCostCleanupDatabase database,
                                        Executor cleanupExecutor,
                                        Sleeper sleeper) {
        this(settings, properties, database, cleanupExecutor, sleeper, null, null);
    }

    AgentLlmCallCostRetentionCleanupJob(AgentLlmCallCostSettings settings,
                                        AgentLlmCallCostProperties properties,
                                        AgentLlmCallCostCleanupDatabase database,
                                        Executor cleanupExecutor,
                                        Sleeper sleeper,
                                        AgentLlmCallCostMetrics metrics) {
        this(settings, properties, database, cleanupExecutor, sleeper, metrics, null);
    }

    AgentLlmCallCostRetentionCleanupJob(AgentLlmCallCostSettings settings,
                                        AgentLlmCallCostProperties properties,
                                        AgentLlmCallCostCleanupDatabase database,
                                        Executor cleanupExecutor,
                                        Sleeper sleeper,
                                        AgentLlmCallCostMetrics metrics,
                                        Supplier<OffsetDateTime> clock) {
        this.settings = settings;
        this.properties = properties;
        this.database = database;
        this.metrics = metrics;
        this.cleanupExecutor = cleanupExecutor;
        this.ownedExecutor = null;
        this.sleeper = sleeper;
        this.clock = clock == null ? () -> OffsetDateTime.now(CLEANUP_ZONE) : clock;
    }

    @PostConstruct
    void logEffectiveSchedule() {
        log.info("模型调用成本到期清理调度参数已生效: cron={} zone={}；调度键只能写成短横线 "
                        + "agent.llm-call-cost.cleanup.cron 与 agent.llm-call-cost.cleanup.zone（@Scheduled 占位符不做"
                        + "宽松绑定，驼峰写法会静默回退默认值），修改调度配置需重启服务",
                effectiveCleanupCron, effectiveCleanupZone);
    }

    String effectiveCleanupCron() {
        return effectiveCleanupCron;
    }

    String effectiveCleanupZone() {
        return effectiveCleanupZone;
    }

    @Scheduled(cron = "${agent.llm-call-cost.cleanup.cron:0 30 3 * * *}",
            zone = "${agent.llm-call-cost.cleanup.zone:Asia/Shanghai}")
    public void scheduledTrigger() {
        if (!cleanupEnabled()) {
            log.debug("模型调用成本到期清理热开关已关闭，跳过本次调度");
            return;
        }
        if (!taskInFlight.compareAndSet(false, true)) {
            log.debug("上一轮模型调用成本到期清理尚未结束，跳过本次调度");
            return;
        }
        try {
            cleanupExecutor.execute(() -> {
                try {
                    cleanupOnce();
                } catch (Throwable failure) {
                    log.error("模型调用成本到期清理任务异常结束: error={}",
                            failure.getClass().getSimpleName(), failure);
                } finally {
                    taskInFlight.set(false);
                }
            });
        } catch (RuntimeException rejected) {
            taskInFlight.set(false);
            log.warn("提交模型调用成本到期清理任务失败，下一次调度继续: error={}",
                    rejected.getClass().getSimpleName(), rejected);
        }
    }

    void cleanupOnce() {
        if (!cleanupEnabled()) {
            log.debug("模型调用成本到期清理热开关已关闭，跳过本轮清理");
            return;
        }
        long startedAtNanos = System.nanoTime();
        CleanupConfig config = resolveCleanupConfig();
        RunStats stats = new RunStats();

        AgentLlmCallCostCleanupDatabase.Session session;
        try {
            session = database.openLockedSession(CLEANUP_ADVISORY_LOCK_KEY);
        } catch (RuntimeException failure) {
            stats.remainingDueRows = REMAINING_UNKNOWN;
            logCleanupFailed("acquire_lock", stats, startedAtNanos, failure);
            logSummary(stats, startedAtNanos);
            return;
        }
        if (session == null) {
            log.debug("未取得模型调用成本到期清理单实例锁，另一实例可能正在清理，跳过本轮: lockKey={}",
                    CLEANUP_ADVISORY_LOCK_KEY);
            return;
        }

        RuntimeException cleanupFailure = null;
        try {
            archiveAndDeleteDueRows(session, config, stats);
            if (stats.reachedMaxBatches) {
                recordRemainingDueRows(session, config, stats);
            }
        } catch (RuntimeException failure) {
            cleanupFailure = failure;
            stats.remainingDueRows = REMAINING_UNKNOWN;
        } finally {
            try {
                session.close();
            } catch (RuntimeException closeFailure) {
                log.warn("关闭模型调用成本到期清理专用会话失败: error={}",
                        closeFailure.getClass().getSimpleName(), closeFailure);
            }
        }
        if (cleanupFailure != null) {
            logCleanupFailed(archiveLoopFailureStage(cleanupFailure), stats, startedAtNanos, cleanupFailure);
        }
        logSummary(stats, startedAtNanos);
    }

    private void archiveAndDeleteDueRows(AgentLlmCallCostCleanupDatabase.Session session,
                                         CleanupConfig config,
                                         RunStats stats) {
        while (true) {
            OffsetDateTime cutoff = clock.get().minusDays(retentionDays());
            long affected = session.archiveAndDeleteDueBatch(
                    cutoff, config.batchSize(), config.lockTimeoutMs(), config.statementTimeoutMs());
            stats.batches++;
            stats.deleted += affected;
            pauseAfterBatch(config.pauseMillis());
            if (affected < config.batchSize()) {
                stats.remainingDueRows = REMAINING_ZERO;
                return;
            }
            if (stats.batches >= config.maxBatchesPerRun()) {
                stats.reachedMaxBatches = true;
                return;
            }
        }
    }

    private void recordRemainingDueRows(AgentLlmCallCostCleanupDatabase.Session session,
                                        CleanupConfig config,
                                        RunStats stats) {
        try {
            OffsetDateTime cutoff = clock.get().minusDays(retentionDays());
            long remaining = session.countDue(cutoff, config.lockTimeoutMs(), config.statementTimeoutMs());
            stats.remainingDueRows = Long.toString(remaining);
        } catch (RuntimeException countFailure) {
            stats.remainingDueRows = REMAINING_UNKNOWN;
            log.warn("模型调用成本到期清理达到批次上限后统计剩余到期行数失败，汇总日志 remainingDueRows 记为 unknown，"
                            + "本轮已删除批次有效、不记为失败: deleted={} batches={} error={}",
                    stats.deleted, stats.batches, countFailure.getClass().getSimpleName(), countFailure);
        }
    }

    private void pauseAfterBatch(long pauseMillis) {
        if (pauseMillis <= 0) {
            return;
        }
        try {
            sleeper.sleep(pauseMillis);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("模型调用成本到期清理在批次间停顿被中断", interrupted);
        }
    }

    private void logCleanupFailed(String stage,
                                  RunStats stats,
                                  long startedAtNanos,
                                  RuntimeException failure) {
        long durationMs = elapsedMillis(startedAtNanos);
        METRICS_LOG.error("AF_LLM_CALL_COST event=CLEANUP_FAILED stage={} deleted={} batches={} "
                        + "remainingDueRows=unknown durationMs={} reason={}",
                stage, stats.deleted, stats.batches,
                durationMs, failure.getClass().getSimpleName(), failure);
        AgentLlmCallCostMetrics captured = metrics;
        if (captured != null) {
            captured.recordCleanupFailure(stage);
        }
    }

    private static String archiveLoopFailureStage(RuntimeException failure) {
        if (failure instanceof IllegalStateException
                && failure.getCause() instanceof InterruptedException) {
            return "pause_interrupted";
        }
        return "archive_delete";
    }

    private void logSummary(RunStats stats, long startedAtNanos) {
        long durationMs = elapsedMillis(startedAtNanos);
        METRICS_LOG.info("AF_LLM_CALL_COST event=CLEANUP_SUMMARY deleted={} batches={} remainingDueRows={} "
                        + "durationMs={}",
                stats.deleted, stats.batches, stats.remainingDueRows, durationMs);
    }

    private boolean cleanupEnabled() {
        if (settings == null) {
            return AgentLlmCallCostSettings.DEFAULT_CLEANUP_ENABLED;
        }
        try {
            return settings.cleanupEnabled();
        } catch (RuntimeException failure) {
            log.warn("读取模型调用成本到期清理热开关失败，按停用处理: error={}",
                    failure.getClass().getSimpleName(), failure);
            return false;
        }
    }

    private int retentionDays() {
        if (settings == null) {
            return AgentLlmCallCostSettings.DEFAULT_RETENTION_DAYS;
        }
        try {
            return settings.retentionDays();
        } catch (RuntimeException failure) {
            log.warn("读取模型调用成本保留天数失败，回退默认值: error={}",
                    failure.getClass().getSimpleName(), failure);
            return AgentLlmCallCostSettings.DEFAULT_RETENTION_DAYS;
        }
    }

    private CleanupConfig resolveCleanupConfig() {
        AgentLlmCallCostProperties.Cleanup source = properties == null ? null : properties.getCleanup();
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

    boolean isTaskInFlight() {
        return taskInFlight.get();
    }

    @PreDestroy
    public void shutdown() {
        if (ownedExecutor != null) {
            ownedExecutor.shutdownNow();
        }
    }

    private static final class RunStats {
        private long deleted;
        private int batches;
        private boolean reachedMaxBatches;
        private String remainingDueRows = REMAINING_UNKNOWN;
    }

    private record CleanupConfig(int batchSize,
                                 int maxBatchesPerRun,
                                 long pauseMillis,
                                 long lockTimeoutMs,
                                 long statementTimeoutMs) {
    }

    @FunctionalInterface
    interface Sleeper {
        void sleep(long millis) throws InterruptedException;
    }
}
