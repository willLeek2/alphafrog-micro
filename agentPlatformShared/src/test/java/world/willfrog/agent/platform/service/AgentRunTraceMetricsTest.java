package world.willfrog.agent.platform.service;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import world.willfrog.agent.platform.service.AgentRunTraceTestSupport.FakeClock;
import world.willfrog.agent.platform.service.AgentRunTraceTestSupport.LogCapture;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 写入指标与固定前缀结构化日志：四个必需计数、低基数标签、日志格式、限频率、不泄漏原文/密钥、异常不外抛。
 */
class AgentRunTraceMetricsTest {

    @Test
    void fourCountersAndStructuredLogLinesUseFixedFormatAndLevels() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        FakeClock clock = new FakeClock(1_000_000L);
        AgentRunTraceMetrics metrics = new AgentRunTraceMetrics(registry, clock::getAsLong, 60_000L, 100);
        try (LogCapture capture = new LogCapture(AgentRunTraceMetrics.LOGGER_NAME)) {
            metrics.recordWriteFailure("db_error", "MULTI", 2048L, 13L);
            metrics.recordWriteRetry("db_error", "TOOL_OUTPUT", 512L, 60_000L);
            metrics.recordBackfillSuccess("ok", "RAW_HTTP", 4096L, 8L);
            metrics.recordBackfillFailure("expired", "RAW_HTTP", 4096L, 7_200_000L);
            metrics.recordToolOutputDegraded("raw_read_failed", 512L, 3L);

            assertEquals(1.0, counter(registry, AgentRunTraceMetrics.COUNTER_WRITE_FAILURE, "db_error", "MULTI"));
            assertEquals(1.0, counter(registry, AgentRunTraceMetrics.COUNTER_WRITE_RETRY, "db_error", "TOOL_OUTPUT"));
            assertEquals(1.0, counter(registry, AgentRunTraceMetrics.COUNTER_BACKFILL_SUCCESS, "ok", "RAW_HTTP"));
            assertEquals(1.0, counter(registry, AgentRunTraceMetrics.COUNTER_BACKFILL_FAILURE, "expired", "RAW_HTTP"));
            assertEquals(1.0, counter(registry, AgentRunTraceMetrics.COUNTER_TOOL_OUTPUT_DEGRADED,
                    "raw_read_failed", "TOOL_OUTPUT"));

            List<ILoggingEvent> events = capture.events();
            assertEquals(5, events.size());
            assertLog(events.get(0), Level.WARN,
                    "AF_TRAJECTORY_WRITE event=WRITE_FAILURE reason=db_error contentType=MULTI bytes=2048 durationMs=13");
            assertLog(events.get(1), Level.WARN,
                    "AF_TRAJECTORY_WRITE event=WRITE_RETRY reason=db_error contentType=TOOL_OUTPUT bytes=512 durationMs=60000");
            assertLog(events.get(2), Level.INFO,
                    "AF_TRAJECTORY_WRITE event=BACKFILL_SUCCESS reason=ok contentType=RAW_HTTP bytes=4096 durationMs=8");
            assertLog(events.get(3), Level.ERROR,
                    "AF_TRAJECTORY_WRITE event=BACKFILL_FAILURE reason=expired contentType=RAW_HTTP bytes=4096 durationMs=7200000");
            assertLog(events.get(4), Level.WARN,
                    "AF_TRAJECTORY_WRITE event=WRITE_DEGRADED reason=raw_read_failed contentType=TOOL_OUTPUT bytes=512 durationMs=3");
        }
    }

    @Test
    void logsAreRateLimitedPerEventAndReasonWhileCountersStillIncrement() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        FakeClock clock = new FakeClock(10_000L);
        AgentRunTraceMetrics metrics = new AgentRunTraceMetrics(registry, clock::getAsLong, 1_000L, 2);
        try (LogCapture capture = new LogCapture(AgentRunTraceMetrics.LOGGER_NAME)) {
            for (int i = 0; i < 5; i++) {
                metrics.recordWriteFailure("db_error", "PROMPT", 10L, 1L);
            }
            assertEquals(5.0, counter(registry, AgentRunTraceMetrics.COUNTER_WRITE_FAILURE, "db_error", "PROMPT"));
            assertEquals(2, capture.messages().size(), "同一事件与原因在窗口内最多输出 2 条");

            metrics.recordWriteFailure("queue_full", "PROMPT", 10L, 1L);
            metrics.recordWriteFailure("queue_full", "PROMPT", 10L, 1L);
            assertEquals(4, capture.messages().size(), "不同原因各自计数限频窗口");

            clock.advance(1_000L);
            metrics.recordWriteFailure("db_error", "PROMPT", 10L, 1L);
            assertEquals(5, capture.messages().size(), "进入下一个时间窗口后恢复输出");
            assertEquals(6.0, counter(registry, AgentRunTraceMetrics.COUNTER_WRITE_FAILURE, "db_error", "PROMPT"));
        }
    }

    @Test
    void labelsAreNormalizedToLowCardinalitySoArbitraryTextNeverReachesLogsOrTags() {
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        AgentRunTraceMetrics metrics = new AgentRunTraceMetrics(registry, () -> 1_000L, 60_000L, 100);
        try (LogCapture capture = new LogCapture(AgentRunTraceMetrics.LOGGER_NAME)) {
            metrics.recordWriteFailure("Secret=should-not-appear value", "weird-type", -5L, -2L);
            assertEquals(1.0, counter(registry, AgentRunTraceMetrics.COUNTER_WRITE_FAILURE, "other", "UNKNOWN"));
            String line = capture.messages().get(0);
            assertEquals("AF_TRAJECTORY_WRITE event=WRITE_FAILURE reason=other contentType=UNKNOWN bytes=0 durationMs=0", line);
            assertFalse(line.contains("Secret"));
            assertFalse(line.contains("weird"));

            metrics.recordWriteFailure(null, "prompt", 1L, 1L);
            assertEquals(1.0, counter(registry, AgentRunTraceMetrics.COUNTER_WRITE_FAILURE, "unknown", "PROMPT"));
        }
    }

    @Test
    void missingMeterRegistryAndThrowingRegistryNeverBreakCallers() {
        AgentRunTraceMetrics noRegistry = new AgentRunTraceMetrics((MeterRegistry) null);
        try (LogCapture capture = new LogCapture(AgentRunTraceMetrics.LOGGER_NAME)) {
            assertDoesNotThrow(() -> {
                noRegistry.recordWriteFailure("db_error", "PROMPT", 1L, 1L);
                noRegistry.recordWriteRetry("db_error", "PROMPT", 1L, 1L);
                noRegistry.recordBackfillSuccess("ok", "PROMPT", 1L, 1L);
                noRegistry.recordBackfillFailure("expired", "PROMPT", 1L, 1L);
                noRegistry.recordToolOutputDegraded("raw_read_failed", 1L, 1L);
            });
            assertEquals(5, capture.messages().size(), "没有 MeterRegistry 时仍输出结构化日志");
        }

        MeterRegistry broken = new SimpleMeterRegistry() {
            @Override
            protected io.micrometer.core.instrument.Counter newCounter(
                    io.micrometer.core.instrument.Meter.Id id) {
                throw new IllegalStateException("registry closed");
            }
        };
        AgentRunTraceMetrics withBroken = new AgentRunTraceMetrics(broken, () -> 1_000L, 60_000L, 100);
        assertDoesNotThrow(() -> withBroken.recordWriteFailure("db_error", "PROMPT", 1L, 1L));
    }

    private static void assertLog(ILoggingEvent event, Level expectedLevel, String expectedMessage) {
        assertEquals(expectedLevel, event.getLevel());
        assertEquals(AgentRunTraceMetrics.LOGGER_NAME, event.getLoggerName());
        assertEquals(expectedMessage, event.getFormattedMessage());
    }

    private static double counter(SimpleMeterRegistry registry,
                                  String name,
                                  String reason,
                                  String contentType) {
        var counter = registry.find(name)
                .tag(AgentRunTraceMetrics.TAG_REASON, reason)
                .tag(AgentRunTraceMetrics.TAG_CONTENT_TYPE, contentType)
                .counter();
        return counter == null ? 0.0 : counter.count();
    }
}
