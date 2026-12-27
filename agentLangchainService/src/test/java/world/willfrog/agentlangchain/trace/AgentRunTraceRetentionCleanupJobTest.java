package world.willfrog.agentlangchain.trace;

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
import org.springframework.test.util.ReflectionTestUtils;
import world.willfrog.agent.platform.config.AgentRunTraceProperties;
import world.willfrog.agent.platform.config.AgentRunTraceSettings;
import world.willfrog.agent.platform.service.AgentRunTraceMetrics;
import world.willfrog.agentlangchain.AgentLangchainApplication;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 运行轨迹到期清理任务单元测试：用内存数据库端口和记录型停顿实现覆盖分批循环、批次上限与
 * 剩余到期行数统计、统计失败降级、删除失败日志、单实例锁跳过、热开关、汇总日志字段、
 * 写入累计指标快照接入及降级，调度参数注入与启动日志，以及调度触发只提交任务不阻塞。
 * 全程不连接真实 PostgreSQL。
 */
class AgentRunTraceRetentionCleanupJobTest {

    private static final String SUMMARY_PREFIX =
            "AF_TRAJECTORY_CLEANUP event=CLEANUP_SUMMARY scope=process_cumulative";
    private static final String FAILED_PREFIX =
            "AF_TRAJECTORY_CLEANUP event=CLEANUP_FAILED scope=process_cumulative";

    private final Logger jobLogger = (Logger) LoggerFactory.getLogger(AgentRunTraceRetentionCleanupJob.class);
    private final Logger metricsLogger = (Logger) LoggerFactory.getLogger("AgentRunTraceMetrics");
    private final ListAppender<ILoggingEvent> jobLogs = new ListAppender<>();
    private final ListAppender<ILoggingEvent> metricsLogs = new ListAppender<>();

    private final AgentRunTraceSettings settings = mock(AgentRunTraceSettings.class);
    private final AgentRunTraceProperties properties = new AgentRunTraceProperties();
    private final FakeCleanupDatabase database = new FakeCleanupDatabase();
    private final List<Long> pauses = new ArrayList<>();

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
    void defaultConfigurationDeletesBatchOfThousandWithPlanTimeoutValues() {
        database.session.deleteOutcomes(0L);

        jobWith(Runnable::run).cleanupOnce();

        assertThat(database.openCalls).isEqualTo(1);
        assertThat(database.lastLockKey)
                .isEqualTo(AgentRunTraceRetentionCleanupJob.CLEANUP_ADVISORY_LOCK_KEY);
        assertThat(AgentRunTraceRetentionCleanupJob.CLEANUP_ADVISORY_LOCK_KEY)
                .as("单实例咨询锁键固定为正的 64 位 bigint，重启与多实例之间不能变化")
                .isEqualTo(4703537382945934414L);
        assertThat(database.session.batchSizes).containsExactly(1000);
        assertThat(database.session.archiveBatchSizes).containsExactly(1000);
        assertThat(database.session.batchLockTimeouts).containsExactly(5000L);
        assertThat(database.session.batchStatementTimeouts).containsExactly(30000L);
        assertThat(pauses).containsExactly(100L, 100L);
        assertThat(database.session.countCalls()).isZero();
        assertThat(database.session.closeCalls).isEqualTo(1);
        assertThat(onlySummaryMessage()).matches(
                SUMMARY_PREFIX + " deleted=0 batches=2 remainingDueRows=0 writeFailures=0 retries=0 "
                        + "retrySuccess=0 retryFailure=0 durationMs=\\d+");
        assertThat(metricsAt(Level.ERROR)).isEmpty();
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

        assertThat(database.openCalls).isEqualTo(1);
        assertThat(database.session.batchSizes).containsExactly(3, 3, 3);
        assertThat(database.session.batchLockTimeouts).containsExactly(1234L, 1234L, 1234L);
        assertThat(database.session.batchStatementTimeouts).containsExactly(2345L, 2345L, 2345L);
        assertThat(pauses).containsExactly(7L, 7L, 7L, 7L);
        assertThat(database.session.countCalls()).as("少于批次大小说明已删完，不需要统计剩余行数").isZero();
        assertThat(database.session.closeCalls).isEqualTo(1);
        assertThat(onlySummaryMessage()).matches(
                SUMMARY_PREFIX + " deleted=8 batches=4 remainingDueRows=0 writeFailures=0 retries=0 "
                        + "retrySuccess=0 retryFailure=0 durationMs=\\d+");
        assertThat(metricsAt(Level.ERROR)).isEmpty();
    }

    @Test
    void stopsAtMaxBatchesAndRecordsRemainingDueRowsFromCountDue() {
        properties.getCleanup().setBatchSize(2);
        properties.getCleanup().setMaxBatchesPerRun(3);
        properties.getCleanup().setPauseMillis(5L);
        database.session.deleteOutcomes(2L, 2L, 2L);
        database.session.countOutcomes(17L);

        jobWith(Runnable::run).cleanupOnce();

        assertThat(database.session.batchSizes).containsExactly(2, 2, 2);
        assertThat(database.session.countCalls()).isEqualTo(1);
        assertThat(database.session.countLockTimeouts).containsExactly(5000L);
        assertThat(database.session.countStatementTimeouts).containsExactly(30000L);
        assertThat(pauses).containsExactly(5L, 5L, 5L, 5L);
        assertThat(database.session.closeCalls).isEqualTo(1);
        assertThat(onlySummaryMessage()).matches(
                SUMMARY_PREFIX + " deleted=6 batches=4 remainingDueRows=17 writeFailures=0 retries=0 "
                        + "retrySuccess=0 retryFailure=0 durationMs=\\d+");
        assertThat(metricsAt(Level.ERROR)).isEmpty();
    }

    @Test
    void endsNaturallyOnLastAllowedBatchWithoutCountingRemaining() {
        properties.getCleanup().setBatchSize(2);
        properties.getCleanup().setMaxBatchesPerRun(2);
        properties.getCleanup().setPauseMillis(0L);
        database.session.deleteOutcomes(2L, 1L);
        database.session.countOutcomes(new IllegalStateException("不应调用剩余行数统计"));

        jobWith(Runnable::run).cleanupOnce();

        assertThat(database.session.batchSizes).containsExactly(2, 2);
        assertThat(database.session.countCalls()).isZero();
        assertThat(onlySummaryMessage()).matches(
                SUMMARY_PREFIX + " deleted=3 batches=3 remainingDueRows=0 writeFailures=0 retries=0 "
                        + "retrySuccess=0 retryFailure=0 durationMs=\\d+");
        assertThat(metricsAt(Level.ERROR)).isEmpty();
    }

    @Test
    void countDueFailureLogsSeparateWarningAndUsesUnknownWithoutFailingRound() {
        properties.getCleanup().setBatchSize(2);
        properties.getCleanup().setMaxBatchesPerRun(1);
        properties.getCleanup().setPauseMillis(0L);
        database.session.deleteOutcomes(2L);
        database.session.countOutcomes(new IllegalStateException("canceling statement due to statement timeout"));

        jobWith(Runnable::run).cleanupOnce();

        assertThat(onlySummaryMessage()).matches(
                SUMMARY_PREFIX + " deleted=2 batches=2 remainingDueRows=unknown writeFailures=0 retries=0 "
                        + "retrySuccess=0 retryFailure=0 durationMs=\\d+");
        assertThat(metricsAt(Level.ERROR)).isEmpty();
        assertThat(metricsMessages()).noneMatch(message -> message.startsWith(FAILED_PREFIX));

        List<ILoggingEvent> warnings = jobLogs.list.stream()
                .filter(event -> event.getLevel() == Level.WARN)
                .toList();
        assertThat(warnings).hasSize(1);
        assertThat(warnings.get(0).getFormattedMessage())
                .contains("统计剩余到期行数失败")
                .contains("remainingDueRows 记为 unknown")
                .contains("不记为失败")
                .contains("deleted=2")
                .contains("batches=1");
        assertThat(warnings.get(0).getThrowableProxy()).isNotNull();
        assertThat(database.session.closeCalls).isEqualTo(1);
    }

    @Test
    void deleteFailureLogsCleanupFailedAndEndsRound() {
        properties.getCleanup().setBatchSize(2);
        properties.getCleanup().setMaxBatchesPerRun(10);
        properties.getCleanup().setPauseMillis(9L);
        database.session.deleteOutcomes(2L, new IllegalStateException("database unavailable"));

        jobWith(Runnable::run).cleanupOnce();

        assertThat(database.session.batchSizes).hasSize(2);
        assertThat(database.session.archiveBatchSizes).containsExactly(2);
        assertThat(database.session.countCalls()).isZero();
        assertThat(database.session.closeCalls).isEqualTo(1);
        assertThat(pauses).containsExactly(9L, 9L);

        List<ILoggingEvent> failedEvents = metricsLogs.list.stream()
                .filter(event -> event.getFormattedMessage().startsWith(FAILED_PREFIX))
                .toList();
        assertThat(failedEvents).hasSize(1);
        assertThat(failedEvents.get(0).getLevel()).isEqualTo(Level.ERROR);
        assertThat(failedEvents.get(0).getFormattedMessage()).matches(
                FAILED_PREFIX + " stage=delete_batch deleted=2 batches=2 remainingDueRows=unknown "
                        + "writeFailures=0 retries=0 retrySuccess=0 retryFailure=0 durationMs=\\d+ "
                        + "reason=IllegalStateException");
        assertThat(failedEvents.get(0).getThrowableProxy()).isNotNull();
        assertThat(onlySummaryMessage()).matches(
                SUMMARY_PREFIX + " deleted=2 batches=2 remainingDueRows=unknown writeFailures=0 retries=0 "
                        + "retrySuccess=0 retryFailure=0 durationMs=\\d+");
    }

    @Test
    void archiveDeleteFailureDoesNotStopDetailCleanup() {
        properties.getCleanup().setBatchSize(2);
        properties.getCleanup().setMaxBatchesPerRun(10);
        properties.getCleanup().setPauseMillis(0L);
        database.session.deleteOutcomes(1L);
        database.session.archiveDeleteOutcomes(new IllegalStateException("archive delete failed"));

        jobWith(Runnable::run).cleanupOnce();

        assertThat(database.session.batchSizes).containsExactly(2);
        assertThat(database.session.archiveBatchSizes).containsExactly(2);
        assertThat(database.session.closeCalls).isEqualTo(1);
        List<ILoggingEvent> failedEvents = metricsLogs.list.stream()
                .filter(event -> event.getFormattedMessage().startsWith(FAILED_PREFIX))
                .toList();
        assertThat(failedEvents).hasSize(1);
        assertThat(onlySummaryMessage()).matches(
                SUMMARY_PREFIX + " deleted=1 batches=1 remainingDueRows=unknown writeFailures=0 retries=0 "
                        + "retrySuccess=0 retryFailure=0 durationMs=\\d+");
    }

    @Test
    void lockAcquisitionFailureLogsCleanupFailedAndSummary() {
        database.openFailure = new IllegalStateException("database unreachable");

        jobWith(Runnable::run).cleanupOnce();

        assertThat(database.openCalls).isEqualTo(1);
        assertThat(database.session.batchSizes).isEmpty();
        assertThat(database.session.closeCalls).isZero();
        List<ILoggingEvent> failedEvents = metricsLogs.list.stream()
                .filter(event -> event.getFormattedMessage().startsWith(FAILED_PREFIX))
                .toList();
        assertThat(failedEvents).hasSize(1);
        assertThat(failedEvents.get(0).getLevel()).isEqualTo(Level.ERROR);
        assertThat(failedEvents.get(0).getFormattedMessage()).matches(
                FAILED_PREFIX + " stage=acquire_lock deleted=0 batches=0 remainingDueRows=unknown "
                        + "writeFailures=0 retries=0 retrySuccess=0 retryFailure=0 durationMs=\\d+ "
                        + "reason=IllegalStateException");
        assertThat(onlySummaryMessage()).matches(
                SUMMARY_PREFIX + " deleted=0 batches=0 remainingDueRows=unknown writeFailures=0 retries=0 "
                        + "retrySuccess=0 retryFailure=0 durationMs=\\d+");
    }

    @Test
    void skippedWhenAdvisoryLockIsHeldByAnotherInstance() {
        database.locked = false;
        jobLogger.setLevel(Level.DEBUG);

        jobWith(Runnable::run).cleanupOnce();

        assertThat(database.openCalls).isEqualTo(1);
        assertThat(database.lastLockKey)
                .isEqualTo(AgentRunTraceRetentionCleanupJob.CLEANUP_ADVISORY_LOCK_KEY);
        assertThat(database.session.batchSizes).isEmpty();
        assertThat(database.session.countCalls()).isZero();
        assertThat(database.session.closeCalls).isZero();
        assertThat(metricsLogs.list).isEmpty();
        assertThat(jobLogs.list.stream()
                .filter(event -> event.getLevel() == Level.DEBUG)
                .filter(event -> event.getFormattedMessage().contains("未取得运行轨迹到期清理单实例锁"))
                .count()).isEqualTo(1);
    }

    @Test
    void cleanupSwitchIsReadHotEachRoundAndDisabledRoundDoesNotTouchDatabase() {
        when(settings.cleanupEnabled()).thenReturn(false, true);
        database.session.deleteOutcomes(0L);
        AgentRunTraceRetentionCleanupJob job = jobWith(Runnable::run);

        job.cleanupOnce();
        assertThat(database.openCalls).isZero();
        assertThat(metricsLogs.list).isEmpty();

        job.cleanupOnce();
        assertThat(database.openCalls).isEqualTo(1);
        assertThat(onlySummaryMessage()).contains("deleted=0 batches=2 remainingDueRows=0");
        verify(settings, times(2)).cleanupEnabled();
    }

    @Test
    void summaryLogUsesInjectedWriteMetricsSnapshotValues() {
        AgentRunTraceMetrics metrics = mock(AgentRunTraceMetrics.class);
        when(metrics.snapshot()).thenReturn(new AgentRunTraceMetrics.MetricsSnapshot(2L, 3L, 4L, 5L));
        database.session.deleteOutcomes(0L);

        jobWith(Runnable::run, metrics).cleanupOnce();

        assertThat(onlySummaryMessage()).matches(
                SUMMARY_PREFIX + " deleted=0 batches=2 remainingDueRows=0 writeFailures=2 retries=3 "
                        + "retrySuccess=4 retryFailure=5 durationMs=\\d+");
        assertThat(metricsAt(Level.ERROR)).isEmpty();
        verify(metrics, times(1)).snapshot();
    }

    @Test
    void cleanupFailedLogAndSummaryUseInjectedWriteMetricsSnapshotValues() {
        AgentRunTraceMetrics metrics = mock(AgentRunTraceMetrics.class);
        when(metrics.snapshot()).thenReturn(new AgentRunTraceMetrics.MetricsSnapshot(7L, 8L, 9L, 10L));
        properties.getCleanup().setBatchSize(2);
        properties.getCleanup().setPauseMillis(0L);
        database.session.deleteOutcomes(2L, new IllegalStateException("database unavailable"));

        jobWith(Runnable::run, metrics).cleanupOnce();

        List<ILoggingEvent> failedEvents = metricsLogs.list.stream()
                .filter(event -> event.getFormattedMessage().startsWith(FAILED_PREFIX))
                .toList();
        assertThat(failedEvents).hasSize(1);
        assertThat(failedEvents.get(0).getFormattedMessage()).matches(
                FAILED_PREFIX + " stage=delete_batch deleted=2 batches=2 remainingDueRows=unknown "
                        + "writeFailures=7 retries=8 retrySuccess=9 retryFailure=10 durationMs=\\d+ "
                        + "reason=IllegalStateException");
        assertThat(onlySummaryMessage()).matches(
                SUMMARY_PREFIX + " deleted=2 batches=2 remainingDueRows=unknown writeFailures=7 retries=8 "
                        + "retrySuccess=9 retryFailure=10 durationMs=\\d+");
        verify(metrics, times(1)).snapshot();
    }

    @Test
    void metricsSnapshotFailureLogsWarningAndWritesUnknownWithoutFailingRound() {
        AgentRunTraceMetrics metrics = mock(AgentRunTraceMetrics.class);
        when(metrics.snapshot()).thenThrow(new IllegalStateException("metrics unavailable"));
        database.session.deleteOutcomes(0L);

        jobWith(Runnable::run, metrics).cleanupOnce();

        assertThat(onlySummaryMessage()).matches(
                SUMMARY_PREFIX + " deleted=0 batches=2 remainingDueRows=0 writeFailures=unknown "
                        + "retries=unknown retrySuccess=unknown retryFailure=unknown durationMs=\\d+");
        assertThat(metricsAt(Level.ERROR)).isEmpty();
        assertThat(metricsMessages()).noneMatch(message -> message.startsWith(FAILED_PREFIX));
        List<ILoggingEvent> warnings = jobLogs.list.stream()
                .filter(event -> event.getLevel() == Level.WARN)
                .filter(event -> event.getFormattedMessage().contains("读取运行轨迹写入累计指标快照失败"))
                .toList();
        assertThat(warnings).hasSize(1);
        assertThat(warnings.get(0).getFormattedMessage())
                .contains("记为 unknown")
                .contains("本轮清理结果不受影响");
        assertThat(warnings.get(0).getThrowableProxy()).isNotNull();
        assertThat(database.session.closeCalls).isEqualTo(1);
    }

    @Test
    void summaryReflectsCountersRecordedOnRealAgentRunTraceMetrics() {
        AgentRunTraceMetrics metrics = new AgentRunTraceMetrics((io.micrometer.core.instrument.MeterRegistry) null);
        metrics.recordWriteFailure("db_error", "MULTI", 10L, 1L);
        metrics.recordWriteFailure("queue_full", "MULTI", 10L, 1L);
        metrics.recordWriteRetry("db_error", "TOOL_OUTPUT", 10L, 1L);
        metrics.recordBackfillSuccess("ok", "TOOL_OUTPUT", 10L, 1L);
        metrics.recordBackfillSuccess("ok", "TOOL_OUTPUT", 10L, 1L);
        metrics.recordBackfillFailure("expired", "RAW_HTTP", 10L, 1L);
        database.session.deleteOutcomes(0L);

        jobWith(Runnable::run, metrics).cleanupOnce();

        assertThat(onlySummaryMessage()).matches(
                SUMMARY_PREFIX + " deleted=0 batches=2 remainingDueRows=0 writeFailures=2 retries=1 "
                        + "retrySuccess=2 retryFailure=1 durationMs=\\d+");
    }

    @Test
    void scheduledTriggerReadsHotSwitchAndOnlySubmitsTask() {
        when(settings.cleanupEnabled()).thenReturn(false, true, true);
        List<Runnable> submitted = new ArrayList<>();
        database.session.deleteOutcomes(0L);
        AgentRunTraceRetentionCleanupJob job = jobWith(submitted::add);

        job.scheduledTrigger();
        assertThat(submitted).isEmpty();
        assertThat(database.openCalls).isZero();

        job.scheduledTrigger();
        assertThat(submitted).hasSize(1);
        assertThat(database.openCalls).as("触发方法只提交任务，清理尚未在调用线程执行").isZero();
        assertThat(metricsLogs.list).isEmpty();

        job.scheduledTrigger();
        assertThat(submitted).as("上一轮还在途时再次触发不重复排队").hasSize(1);

        submitted.get(0).run();
        assertThat(database.openCalls).isEqualTo(1);
        assertThat(onlySummaryMessage()).startsWith(SUMMARY_PREFIX);

        job.scheduledTrigger();
        assertThat(submitted).as("上一轮结束后下一次调度可以继续提交").hasSize(2);
    }

    @Test
    void disablingSwitchBetweenSubmitAndExecutionSkipsCleanup() {
        when(settings.cleanupEnabled()).thenReturn(true, false);
        List<Runnable> submitted = new ArrayList<>();

        jobWith(submitted::add).scheduledTrigger();
        assertThat(submitted).hasSize(1);

        submitted.get(0).run();
        assertThat(database.openCalls).isZero();
        assertThat(metricsLogs.list).isEmpty();
    }

    @Test
    void scheduledTriggerReturnsImmediatelyAndCleansOnDedicatedSingleThread() throws Exception {
        properties.getCleanup().setPauseMillis(0L);
        BlockingCleanupDatabase blocking = new BlockingCleanupDatabase();
        AgentRunTraceRetentionCleanupJob job =
                new AgentRunTraceRetentionCleanupJob(settings, properties, blocking);
        try {
            long startedAtNanos = System.nanoTime();
            job.scheduledTrigger();
            long elapsedMs = (System.nanoTime() - startedAtNanos) / 1_000_000L;

            assertThat(elapsedMs).as("调度触发不应等待清理完成").isLessThan(1000L);
            assertThat(blocking.entered.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(blocking.workerThreadName).isEqualTo("agent-run-trace-cleanup");
            assertThat(blocking.workerThreadName).isNotEqualTo(Thread.currentThread().getName());
            assertThat(blocking.finished.getCount()).isEqualTo(1L);

            blocking.release.countDown();
            assertThat(blocking.finished.await(2, TimeUnit.SECONDS)).isTrue();
            // 等待任务在 finally 里清除在途标记，确保汇总日志已经落完再收尾。
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            while (job.isTaskInFlight() && System.nanoTime() < deadline) {
                Thread.sleep(5L);
            }
            assertThat(job.isTaskInFlight()).isFalse();
            assertThat(onlySummaryMessage()).matches(
                    SUMMARY_PREFIX + " deleted=0 batches=2 remainingDueRows=0 writeFailures=0 retries=0 "
                            + "retrySuccess=0 retryFailure=0 durationMs=\\d+");
        } finally {
            blocking.release.countDown();
            job.shutdown();
        }
    }

    @Test
    void nonPositiveCleanupParametersFallBackToPlanDefaults() {
        properties.getCleanup().setBatchSize(0);
        properties.getCleanup().setMaxBatchesPerRun(0);
        properties.getCleanup().setPauseMillis(-1L);
        properties.getCleanup().setLockTimeoutMs(0L);
        properties.getCleanup().setStatementTimeoutMs(-5L);
        database.session.deleteOutcomes(0L);

        jobWith(Runnable::run).cleanupOnce();

        assertThat(database.session.batchSizes).containsExactly(1000);
        assertThat(database.session.batchLockTimeouts).containsExactly(5000L);
        assertThat(database.session.batchStatementTimeouts).containsExactly(30000L);
        assertThat(pauses).containsExactly(100L, 100L);
        assertThat(onlySummaryMessage()).contains("deleted=0 batches=2 remainingDueRows=0");
    }

    @Test
    void effectiveScheduleFieldsDefaultAndInitLogsActualValuesWithoutThrowing() {
        jobLogger.setLevel(Level.INFO);
        AgentRunTraceRetentionCleanupJob job = jobWith(Runnable::run);

        assertThat(job.effectiveCleanupCron()).isEqualTo("0 0 3 * * *");
        assertThat(job.effectiveCleanupZone()).isEqualTo("Asia/Shanghai");

        job.logEffectiveSchedule();

        List<ILoggingEvent> infoLogs = jobLogs.list.stream()
                .filter(event -> event.getLevel() == Level.INFO)
                .filter(event -> event.getFormattedMessage().contains("调度参数已生效"))
                .toList();
        assertThat(infoLogs).hasSize(1);
        assertThat(infoLogs.get(0).getFormattedMessage())
                .contains("cron=0 0 3 * * *")
                .contains("zone=Asia/Shanghai")
                .contains("修改调度配置需重启服务");

        ReflectionTestUtils.setField(job, "effectiveCleanupCron", "0 15 4 * * *");
        ReflectionTestUtils.setField(job, "effectiveCleanupZone", "UTC");
        job.logEffectiveSchedule();

        List<ILoggingEvent> overriddenLogs = jobLogs.list.stream()
                .filter(event -> event.getLevel() == Level.INFO)
                .filter(event -> event.getFormattedMessage().contains("调度参数已生效"))
                .toList();
        assertThat(overriddenLogs).hasSize(2);
        assertThat(overriddenLogs.get(1).getFormattedMessage())
                .contains("cron=0 15 4 * * *")
                .contains("zone=UTC");
    }

    @Test
    void jobIsComponentScannedAndScheduledAnnotationUsesKebabCasePlaceholders() throws Exception {
        assertThat(AgentRunTraceRetentionCleanupJob.class.isAnnotationPresent(Component.class)).isTrue();
        Scheduled scheduled = AgentRunTraceRetentionCleanupJob.class
                .getMethod("scheduledTrigger")
                .getAnnotation(Scheduled.class);
        assertThat(scheduled).isNotNull();
        assertThat(scheduled.cron()).isEqualTo("${agent.run-trace.cleanup.cron:0 0 3 * * *}");
        assertThat(scheduled.zone()).isEqualTo("${agent.run-trace.cleanup.zone:Asia/Shanghai}");

        Field cronField = AgentRunTraceRetentionCleanupJob.class.getDeclaredField("effectiveCleanupCron");
        Value cronValue = cronField.getAnnotation(Value.class);
        assertThat(cronValue).isNotNull();
        assertThat(cronValue.value()).isEqualTo("${agent.run-trace.cleanup.cron:0 0 3 * * *}");
        Field zoneField = AgentRunTraceRetentionCleanupJob.class.getDeclaredField("effectiveCleanupZone");
        Value zoneValue = zoneField.getAnnotation(Value.class);
        assertThat(zoneValue).isNotNull();
        assertThat(zoneValue.value()).isEqualTo("${agent.run-trace.cleanup.zone:Asia/Shanghai}");

        Method initMethod = AgentRunTraceRetentionCleanupJob.class.getDeclaredMethod("logEffectiveSchedule");
        assertThat(initMethod.isAnnotationPresent(PostConstruct.class))
                .as("启动日志方法必须在 Spring 注入 @Value 字段后执行")
                .isTrue();

        var springConstructor = AgentRunTraceRetentionCleanupJob.class.getConstructor(
                AgentRunTraceSettings.class,
                AgentRunTraceProperties.class,
                AgentRunTraceCleanupDatabase.class,
                AgentRunTraceMetrics.class);
        assertThat(springConstructor.isAnnotationPresent(Autowired.class))
                .as("Spring 构造器注入必须包含写入指标组件")
                .isTrue();

        SpringBootApplication application = AgentLangchainApplication.class
                .getAnnotation(SpringBootApplication.class);
        assertThat(application).isNotNull();
        String jobPackage = AgentRunTraceRetentionCleanupJob.class.getPackageName();
        assertThat(application.scanBasePackages())
                .as("主启动类的组件扫描必须覆盖清理任务所在包")
                .anyMatch(jobPackage::startsWith);
    }

    private AgentRunTraceRetentionCleanupJob jobWith(Executor executor) {
        return jobWith(executor, null);
    }

    private AgentRunTraceRetentionCleanupJob jobWith(Executor executor, AgentRunTraceMetrics metrics) {
        return new AgentRunTraceRetentionCleanupJob(settings, properties, database, executor, millis -> {
            pauses.add(millis);
        }, metrics);
    }

    private List<String> metricsMessages() {
        return metricsLogs.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
    }

    private List<ILoggingEvent> metricsAt(Level level) {
        return metricsLogs.list.stream().filter(event -> event.getLevel() == level).toList();
    }

    private String onlySummaryMessage() {
        List<String> summaries = metricsMessages().stream()
                .filter(message -> message.startsWith(SUMMARY_PREFIX))
                .toList();
        assertThat(summaries).hasSize(1);
        return summaries.get(0);
    }

    private static final class FakeCleanupDatabase implements AgentRunTraceCleanupDatabase {
        private boolean locked = true;
        private RuntimeException openFailure;
        private int openCalls;
        private long lastLockKey;
        private final FakeSession session = new FakeSession();

        @Override
        public Session openLockedSession(long lockKey) {
            openCalls++;
            lastLockKey = lockKey;
            if (openFailure != null) {
                throw openFailure;
            }
            return locked ? session : null;
        }
    }

    private static final class FakeSession implements AgentRunTraceCleanupDatabase.Session {
        private final Deque<Object> deleteOutcomes = new ArrayDeque<>();
        private final Deque<Object> countOutcomes = new ArrayDeque<>();
        private final Deque<Object> archiveDeleteOutcomes = new ArrayDeque<>();
        private final Deque<Object> archiveCountOutcomes = new ArrayDeque<>();
        private final List<Integer> batchSizes = new ArrayList<>();
        private final List<Integer> archiveBatchSizes = new ArrayList<>();
        private final List<Long> batchLockTimeouts = new ArrayList<>();
        private final List<Long> batchStatementTimeouts = new ArrayList<>();
        private final List<Long> countLockTimeouts = new ArrayList<>();
        private final List<Long> countStatementTimeouts = new ArrayList<>();
        private int archiveCountCalls;
        private int closeCalls;

        FakeSession deleteOutcomes(Object... outcomes) {
            deleteOutcomes.addAll(Arrays.asList(outcomes));
            return this;
        }

        FakeSession countOutcomes(Object... outcomes) {
            countOutcomes.addAll(Arrays.asList(outcomes));
            return this;
        }

        FakeSession archiveDeleteOutcomes(Object... outcomes) {
            archiveDeleteOutcomes.addAll(Arrays.asList(outcomes));
            return this;
        }

        int countCalls() {
            return countLockTimeouts.size();
        }

        @Override
        public long deleteDueBatch(int batchSize, long lockTimeoutMs, long statementTimeoutMs) {
            batchSizes.add(batchSize);
            batchLockTimeouts.add(lockTimeoutMs);
            batchStatementTimeouts.add(statementTimeoutMs);
            return nextLong(deleteOutcomes, "deleteDueBatch");
        }

        @Override
        public long countDue(long lockTimeoutMs, long statementTimeoutMs) {
            countLockTimeouts.add(lockTimeoutMs);
            countStatementTimeouts.add(statementTimeoutMs);
            return nextLong(countOutcomes, "countDue");
        }

        @Override
        public long deleteArchiveEventDueBatch(int batchSize, long lockTimeoutMs, long statementTimeoutMs) {
            archiveBatchSizes.add(batchSize);
            return nextLong(archiveDeleteOutcomes, "deleteArchiveEventDueBatch");
        }

        @Override
        public long countArchiveEventDue(long lockTimeoutMs, long statementTimeoutMs) {
            archiveCountCalls++;
            return nextLong(archiveCountOutcomes, "countArchiveEventDue");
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

    /** 阻塞打开会话直到测试放行，用来证明调度触发方法不会阻塞在清理上。 */
    private static final class BlockingCleanupDatabase implements AgentRunTraceCleanupDatabase {
        private final CountDownLatch entered = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);
        private final CountDownLatch finished = new CountDownLatch(1);
        private volatile String workerThreadName;

        @Override
        public Session openLockedSession(long lockKey) {
            workerThreadName = Thread.currentThread().getName();
            entered.countDown();
            try {
                if (!release.await(5, TimeUnit.SECONDS)) {
                    throw new IllegalStateException("等待测试释放超时");
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException("等待测试释放被中断", interrupted);
            }
            return new Session() {
                @Override
                public long deleteDueBatch(int batchSize, long lockTimeoutMs, long statementTimeoutMs) {
                    return 0L;
                }

                @Override
                public long countDue(long lockTimeoutMs, long statementTimeoutMs) {
                    return 0L;
                }

                @Override
                public long deleteArchiveEventDueBatch(int batchSize, long lockTimeoutMs, long statementTimeoutMs) {
                    return 0L;
                }

                @Override
                public long countArchiveEventDue(long lockTimeoutMs, long statementTimeoutMs) {
                    return 0L;
                }

                @Override
                public void close() {
                    finished.countDown();
                }
            };
        }
    }
}
