package world.willfrog.agentlangchain.cost;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import jakarta.annotation.PostConstruct;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import world.willfrog.agent.platform.config.AgentLlmCallCostProperties;
import world.willfrog.agent.platform.config.AgentLlmCallCostSettings;
import world.willfrog.agent.platform.service.AgentLlmCallCostMetrics;
import world.willfrog.agentlangchain.AgentLangchainApplication;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.time.OffsetDateTime;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.Executor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 模型调用成本到期清理任务单元测试。全程不连接真实 PostgreSQL。
 */
class AgentLlmCallCostRetentionCleanupJobTest {

    private static final String SUMMARY_PREFIX = "AF_LLM_CALL_COST event=CLEANUP_SUMMARY";
    private static final String FAILED_PREFIX = "AF_LLM_CALL_COST event=CLEANUP_FAILED";
    private static final OffsetDateTime NOW = OffsetDateTime.parse("2026-12-22T03:30:00+08:00");

    private final Logger jobLogger = (Logger) LoggerFactory.getLogger(AgentLlmCallCostRetentionCleanupJob.class);
    private final Logger metricsLogger = (Logger) LoggerFactory.getLogger(AgentLlmCallCostMetrics.LOGGER_NAME);
    private final ListAppender<ILoggingEvent> jobLogs = new ListAppender<>();
    private final ListAppender<ILoggingEvent> metricsLogs = new ListAppender<>();

    private final AgentLlmCallCostSettings settings = mock(AgentLlmCallCostSettings.class);
    private final AgentLlmCallCostProperties properties = new AgentLlmCallCostProperties();
    private final FakeCleanupDatabase database = new FakeCleanupDatabase();
    private final List<Long> pauses = new ArrayList<>();
    private final AgentLlmCallCostMetrics metrics =
            new AgentLlmCallCostMetrics((io.micrometer.core.instrument.MeterRegistry) null);

    private Level savedJobLevel;
    private Level savedMetricsLevel;

    @BeforeEach
    void attachLogCapture() {
        savedJobLevel = jobLogger.getLevel();
        savedMetricsLevel = metricsLogger.getLevel();
        metricsLogger.setLevel(Level.INFO);
        jobLogs.start();
        metricsLogs.start();
        jobLogger.addAppender(jobLogs);
        metricsLogger.addAppender(metricsLogs);
        when(settings.cleanupEnabled()).thenReturn(true);
        when(settings.retentionDays()).thenReturn(365);
    }

    @AfterEach
    void detachLogCapture() {
        jobLogger.detachAppender(jobLogs);
        metricsLogger.detachAppender(metricsLogs);
        jobLogs.stop();
        metricsLogs.stop();
        jobLogs.list.clear();
        metricsLogs.list.clear();
        jobLogger.setLevel(savedJobLevel);
        metricsLogger.setLevel(savedMetricsLevel);
    }

    @Test
    void advisoryLockKeyIsPositiveBigintOfAfllmcst() {
        assertThat(AgentLlmCallCostRetentionCleanupJob.CLEANUP_ADVISORY_LOCK_KEY)
                .isEqualTo(0x41464C4C4D435354L)
                .isEqualTo(4703530751432545108L)
                .isPositive();
    }

    @Test
    void defaultConfigurationArchivesBatchOfThousandWithPlanTimeoutValues() {
        database.session.deleteOutcomes(0L);

        jobWith(Runnable::run).cleanupOnce();

        assertThat(database.openCalls).isEqualTo(1);
        assertThat(database.lastLockKey)
                .isEqualTo(AgentLlmCallCostRetentionCleanupJob.CLEANUP_ADVISORY_LOCK_KEY);
        assertThat(database.session.batchSizes).containsExactly(1000);
        assertThat(database.session.batchLockTimeouts).containsExactly(5000L);
        assertThat(database.session.batchStatementTimeouts).containsExactly(30000L);
        assertThat(database.session.cutoffs).containsExactly(NOW.minusDays(365));
        assertThat(pauses).containsExactly(100L);
        assertThat(database.session.closeCalls).isEqualTo(1);
        assertThat(onlySummaryMessage()).matches(
                SUMMARY_PREFIX + " deleted=0 batches=1 remainingDueRows=0 durationMs=\\d+");
        assertThat(metricsAt(Level.ERROR)).isEmpty();
    }

    @Test
    void cutoffUsesCurrentRetentionDays() {
        when(settings.retentionDays()).thenReturn(0);
        database.session.deleteOutcomes(0L);

        jobWith(Runnable::run).cleanupOnce();

        assertThat(database.session.cutoffs).containsExactly(NOW);
    }

    @Test
    void deletesDueRowsInBatchesUntilAffectedBelowBatchSize() {
        properties.getCleanup().setBatchSize(3);
        properties.getCleanup().setMaxBatchesPerRun(10);
        properties.getCleanup().setPauseMillis(7L);
        properties.getCleanup().setLockTimeoutMs(1234L);
        properties.getCleanup().setStatementTimeoutMs(2345L);
        database.session.deleteOutcomes(3L, 3L, 2L);

        jobWith(Runnable::run).cleanupOnce();

        assertThat(database.session.batchSizes).containsExactly(3, 3, 3);
        assertThat(pauses).containsExactly(7L, 7L, 7L);
        assertThat(database.session.countCalls()).isZero();
        assertThat(onlySummaryMessage()).matches(
                SUMMARY_PREFIX + " deleted=8 batches=3 remainingDueRows=0 durationMs=\\d+");
    }

    @Test
    void stopsAtMaxBatchesAndRecordsRemainingDueRows() {
        properties.getCleanup().setBatchSize(2);
        properties.getCleanup().setMaxBatchesPerRun(3);
        properties.getCleanup().setPauseMillis(0L);
        database.session.deleteOutcomes(2L, 2L, 2L);
        database.session.countOutcomes(17L);

        jobWith(Runnable::run).cleanupOnce();

        assertThat(database.session.countCalls()).isEqualTo(1);
        assertThat(onlySummaryMessage()).matches(
                SUMMARY_PREFIX + " deleted=6 batches=3 remainingDueRows=17 durationMs=\\d+");
    }

    @Test
    void deleteFailureLogsCleanupFailedAndEndsRound() {
        properties.getCleanup().setBatchSize(2);
        properties.getCleanup().setPauseMillis(0L);
        database.session.deleteOutcomes(2L, new IllegalStateException("database unavailable"));

        jobWith(Runnable::run).cleanupOnce();

        List<ILoggingEvent> failedEvents = metricsLogs.list.stream()
                .filter(event -> event.getFormattedMessage().startsWith(FAILED_PREFIX))
                .toList();
        assertThat(failedEvents).hasSize(1);
        assertThat(failedEvents.get(0).getFormattedMessage()).matches(
                FAILED_PREFIX + " stage=archive_delete deleted=2 batches=1 remainingDueRows=unknown "
                        + "durationMs=\\d+ reason=IllegalStateException");
        assertThat(onlySummaryMessage()).contains("remainingDueRows=unknown");
        assertThat(metrics.snapshot().cleanupFailures()).isEqualTo(1);
    }

    @Test
    void recomputesCutoffFromCurrentRetentionDaysEachBatch() {
        properties.getCleanup().setBatchSize(2);
        properties.getCleanup().setPauseMillis(0L);
        when(settings.retentionDays()).thenReturn(365, 30);
        database.session.deleteOutcomes(2L, 0L);

        jobWith(Runnable::run).cleanupOnce();

        assertThat(database.session.cutoffs).containsExactly(NOW.minusDays(365), NOW.minusDays(30));
        assertThat(onlySummaryMessage()).matches(
                SUMMARY_PREFIX + " deleted=2 batches=2 remainingDueRows=0 durationMs=\\d+");
    }

    @Test
    void skippedWhenCleanupDisabled() {
        when(settings.cleanupEnabled()).thenReturn(false);

        jobWith(Runnable::run).cleanupOnce();

        assertThat(database.openCalls).isZero();
        assertThat(database.session.batchSizes).isEmpty();
        assertThat(metricsLogs.list).isEmpty();
    }

    @Test
    void skippedWhenAdvisoryLockIsHeldByAnotherInstance() {
        database.locked = false;
        jobLogger.setLevel(Level.DEBUG);

        jobWith(Runnable::run).cleanupOnce();

        assertThat(database.session.batchSizes).isEmpty();
        assertThat(metricsLogs.list).isEmpty();
    }

    @Test
    void scheduledAnnotationUsesKebabCasePlaceholders() throws Exception {
        assertThat(AgentLlmCallCostRetentionCleanupJob.class.isAnnotationPresent(Component.class)).isTrue();
        Scheduled scheduled = AgentLlmCallCostRetentionCleanupJob.class
                .getMethod("scheduledTrigger")
                .getAnnotation(Scheduled.class);
        assertThat(scheduled.cron()).isEqualTo("${agent.llm-call-cost.cleanup.cron:0 30 3 * * *}");
        assertThat(scheduled.zone()).isEqualTo("${agent.llm-call-cost.cleanup.zone:Asia/Shanghai}");

        Field cronField = AgentLlmCallCostRetentionCleanupJob.class.getDeclaredField("effectiveCleanupCron");
        assertThat(cronField.getAnnotation(Value.class).value())
                .isEqualTo("${agent.llm-call-cost.cleanup.cron:0 30 3 * * *}");
        Field zoneField = AgentLlmCallCostRetentionCleanupJob.class.getDeclaredField("effectiveCleanupZone");
        assertThat(zoneField.getAnnotation(Value.class).value())
                .isEqualTo("${agent.llm-call-cost.cleanup.zone:Asia/Shanghai}");

        Method initMethod = AgentLlmCallCostRetentionCleanupJob.class.getDeclaredMethod("logEffectiveSchedule");
        assertThat(initMethod.isAnnotationPresent(PostConstruct.class)).isTrue();

        var springConstructor = AgentLlmCallCostRetentionCleanupJob.class.getConstructor(
                AgentLlmCallCostSettings.class,
                AgentLlmCallCostProperties.class,
                AgentLlmCallCostCleanupDatabase.class,
                AgentLlmCallCostMetrics.class);
        assertThat(springConstructor.isAnnotationPresent(Autowired.class)).isTrue();

        SpringBootApplication application = AgentLangchainApplication.class
                .getAnnotation(SpringBootApplication.class);
        String jobPackage = AgentLlmCallCostRetentionCleanupJob.class.getPackageName();
        assertThat(application.scanBasePackages()).anyMatch(jobPackage::startsWith);
    }

    private AgentLlmCallCostRetentionCleanupJob jobWith(Executor executor) {
        return new AgentLlmCallCostRetentionCleanupJob(
                settings, properties, database, executor, pauses::add, metrics, () -> NOW);
    }

    private List<ILoggingEvent> metricsAt(Level level) {
        return metricsLogs.list.stream().filter(event -> event.getLevel() == level).toList();
    }

    private String onlySummaryMessage() {
        List<String> summaries = metricsLogs.list.stream()
                .map(ILoggingEvent::getFormattedMessage)
                .filter(message -> message.startsWith(SUMMARY_PREFIX))
                .toList();
        assertThat(summaries).hasSize(1);
        return summaries.get(0);
    }

    private static final class FakeCleanupDatabase implements AgentLlmCallCostCleanupDatabase {
        private boolean locked = true;
        private int openCalls;
        private long lastLockKey;
        private final FakeSession session = new FakeSession();

        @Override
        public Session openLockedSession(long lockKey) {
            openCalls++;
            lastLockKey = lockKey;
            return locked ? session : null;
        }
    }

    private static final class FakeSession implements AgentLlmCallCostCleanupDatabase.Session {
        private final Deque<Object> deleteOutcomes = new ArrayDeque<>();
        private final Deque<Object> countOutcomes = new ArrayDeque<>();
        private final List<Integer> batchSizes = new ArrayList<>();
        private final List<Long> batchLockTimeouts = new ArrayList<>();
        private final List<Long> batchStatementTimeouts = new ArrayList<>();
        private final List<OffsetDateTime> cutoffs = new ArrayList<>();
        private final List<Long> countLockTimeouts = new ArrayList<>();
        private int closeCalls;

        FakeSession deleteOutcomes(Object... outcomes) {
            deleteOutcomes.addAll(Arrays.asList(outcomes));
            return this;
        }

        FakeSession countOutcomes(Object... outcomes) {
            countOutcomes.addAll(Arrays.asList(outcomes));
            return this;
        }

        int countCalls() {
            return countLockTimeouts.size();
        }

        @Override
        public long archiveAndDeleteDueBatch(OffsetDateTime cutoff,
                                             int batchSize,
                                             long lockTimeoutMs,
                                             long statementTimeoutMs) {
            cutoffs.add(cutoff);
            batchSizes.add(batchSize);
            batchLockTimeouts.add(lockTimeoutMs);
            batchStatementTimeouts.add(statementTimeoutMs);
            return nextLong(deleteOutcomes, "archiveAndDeleteDueBatch");
        }

        @Override
        public long countDue(OffsetDateTime cutoff, long lockTimeoutMs, long statementTimeoutMs) {
            countLockTimeouts.add(lockTimeoutMs);
            return nextLong(countOutcomes, "countDue");
        }

        @Override
        public void close() {
            closeCalls++;
        }

        private static long nextLong(Deque<Object> outcomes, String operation) {
            Object next = outcomes.isEmpty() ? 0L : outcomes.removeFirst();
            if (next instanceof RuntimeException failure) {
                throw failure;
            }
            if (next instanceof Long value) {
                return value;
            }
            if (next instanceof Integer value) {
                return value.longValue();
            }
            throw new IllegalStateException(operation + " 未预期的返回值: " + next);
        }
    }
}
