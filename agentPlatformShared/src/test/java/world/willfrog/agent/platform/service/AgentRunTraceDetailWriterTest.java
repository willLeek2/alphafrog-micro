package world.willfrog.agent.platform.service;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.spi.ILoggingEvent;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import world.willfrog.agent.platform.config.AgentRunTraceProperties;
import world.willfrog.agent.platform.config.AgentRunTraceSettings;
import world.willfrog.agent.platform.entity.AgentRunTraceContentType;
import world.willfrog.agent.platform.entity.AgentRunTraceDetail;
import world.willfrog.agent.platform.mapper.AgentRunTraceDetailMapper;
import world.willfrog.agent.platform.service.AgentRunTraceTestSupport.FakeClock;
import world.willfrog.agent.platform.service.AgentRunTraceTestSupport.LogCapture;
import world.willfrog.agent.platform.service.AgentRunTraceTestSupport.TrackingTransactionManager;
import world.willfrog.agent.platform.workitem.NodeWorkItemIdentity;

import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static world.willfrog.agent.platform.service.AgentRunTraceTestSupport.await;

/**
 * 长期明细写入服务单元测试：入口隔离与非阻塞、队列双上限、写入与事务、补写与过期、脱敏/截断/分片、
 * RAW_HTTP 后台组装、压缩工具输出后台读取、expires_at 热配置、call_seq 共用、停机与日志脱敏。
 */
class AgentRunTraceDetailWriterTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final OffsetDateTime OCCURRED = OffsetDateTime.of(2026, 12, 19, 10, 0, 0, 0, ZoneOffset.ofHours(8));
    private static final String WRITER_THREAD_PREFIX = "run-trace-writer-";

    private final List<Fixture> fixtures = new ArrayList<>();

    @AfterEach
    void tearDown() {
        for (Fixture fixture : fixtures) {
            try {
                fixture.close();
            } catch (Throwable ignored) {
                // 清理失败不掩盖测试结果。
            }
        }
        fixtures.clear();
    }

    // ==================== 基础写入、事务与结构 ====================

    @Test
    void modelCallWritesAllContentTypesInOneTransactionWithSharedSeqAndExpiry() throws Exception {
        Fixture f = fixture();
        f.snapshot = new AgentRunTraceSettings.Snapshot(7, false, 0, 1_572_864, 100_000, true);
        f.platformKeys = List.of("known-secret-value-1234");
        AgentRunTraceRawHttp rawHttp = new AgentRunTraceRawHttp(
                "https://api.example.com/v1/chat?api_key=url-secret-12345&x=1",
                "POST",
                Map.of("Authorization", "Bearer header-secret-999", "Content-Type", "application/json"),
                "{\"api_key\":\"body-secret-8888\",\"model\":\"m\",\"max_tokens\":100}",
                200,
                Map.of("Set-Cookie", "sid=cookie-secret-777", "Content-Type", "application/json"),
                "{\"id\":\"c1\",\"access_token\":\"tok-secret-999\",\"usage\":"
                        + "{\"prompt_tokens\":12,\"completion_tokens\":3,\"total_tokens\":15},\"choices\":[]}");

        f.writer.writeModelCall("run-1", "trace-1", OCCURRED,
                "{\"messages\":[{\"role\":\"user\",\"content\":\"hello known-secret-value-1234\"}]}",
                "thinking with known-secret-value-1234",
                "answer body",
                rawHttp);

        await("应写入四类内容四行", () -> f.written.size() == 4);
        assertEquals(1, f.tx.begins());
        assertEquals(1, f.tx.commits());
        assertEquals(0, f.tx.rollbacks());
        assertEquals(1, f.insertAttempts.size(), "整笔调用只应调用一次批量写入");
        assertEquals(List.of("run-1"), f.allocatorRuns);
        InOrder writeOrder = inOrder(f.mapper);
        writeOrder.verify(f.mapper).setLocalLockTimeout();
        writeOrder.verify(f.mapper).acquireRunWriteLock(AgentRunTraceDetailWriter.runWriteLockKey("run-1"));
        verify(f.mapper, times(1)).setLocalLockTimeout();
        assertEquals(4, f.maskerCalls.get(), "四类内容各脱敏一次");
        verify(f.settings, times(1)).snapshot();
        verify(f.settings, times(1)).platformModelApiKeys();
        verify(f.allocator, times(1)).next("run-1");

        for (AgentRunTraceDetail row : f.written) {
            assertEquals("run-1", row.getRunId());
            assertEquals("trace-1", row.getTraceId());
            assertEquals(1001L, row.getCallSeq());
            assertEquals(OCCURRED, row.getOccurredAt());
            assertEquals(OCCURRED.plusDays(7), row.getExpiresAt());
            assertEquals(0, row.getChunkNo());
            assertEquals(1, row.getChunkTotal());
            assertEquals(Boolean.FALSE, row.getContentTruncated());
        }
        assertEquals(EnumSet.of(AgentRunTraceContentType.PROMPT, AgentRunTraceContentType.REASONING,
                        AgentRunTraceContentType.MODEL_OUTPUT, AgentRunTraceContentType.RAW_HTTP),
                EnumSet.copyOf(f.writtenTypes()));
        assertTrue(f.insertThreads.get(0).startsWith(WRITER_THREAD_PREFIX), "写库应发生在后台写入线程");

        AgentRunTraceDetail prompt = f.writtenByType(AgentRunTraceContentType.PROMPT);
        AgentRunTraceDetail reasoning = f.writtenByType(AgentRunTraceContentType.REASONING);
        AgentRunTraceDetail output = f.writtenByType(AgentRunTraceContentType.MODEL_OUTPUT);
        AgentRunTraceDetail raw = f.writtenByType(AgentRunTraceContentType.RAW_HTTP);
        assertTrue(prompt.getContent().contains("[REDACTED]"));
        assertFalse(prompt.getContent().contains("known-secret-value-1234"));
        assertTrue(reasoning.getContent().contains("[REDACTED]"));
        assertFalse(reasoning.getContent().contains("known-secret-value-1234"));
        assertEquals("answer body", output.getContent());

        JsonNode root = JSON.readTree(raw.getContent());
        assertTrue(root.path("request").path("url").asText().startsWith("https://api.example.com/v1/chat?"));
        assertTrue(root.path("request").path("url").asText().contains("api_key=[REDACTED]"));
        assertTrue(root.path("request").path("url").asText().contains("x=1"));
        assertEquals("POST", root.path("request").path("method").asText());
        assertEquals("[REDACTED]", root.path("request").path("headers").path("Authorization").asText());
        assertEquals("application/json", root.path("request").path("headers").path("Content-Type").asText());
        JsonNode requestBody = JSON.readTree(root.path("request").path("body").asText());
        assertEquals("[REDACTED]", requestBody.path("api_key").asText());
        assertEquals("m", requestBody.path("model").asText());
        assertEquals(100, requestBody.path("max_tokens").asInt(), "模型用量配置字段不应被误遮");
        assertEquals(200, root.path("response").path("statusCode").asInt());
        assertEquals("[REDACTED]", root.path("response").path("headers").path("Set-Cookie").asText());
        assertEquals("application/json", root.path("response").path("headers").path("Content-Type").asText());
        JsonNode responseBody = JSON.readTree(root.path("response").path("body").asText());
        assertEquals("[REDACTED]", responseBody.path("access_token").asText());
        assertEquals(12, responseBody.path("usage").path("prompt_tokens").asInt());
        assertEquals(3, responseBody.path("usage").path("completion_tokens").asInt());
        assertEquals(15, responseBody.path("usage").path("total_tokens").asInt());
        for (String forbidden : List.of("body-secret-8888", "header-secret-999",
                "cookie-secret-777", "url-secret-12345", "tok-secret-999", "known-secret-value-1234")) {
            for (AgentRunTraceDetail row : f.written) {
                assertFalse(row.getContent().contains(forbidden), "落库内容不应包含凭据明文: " + forbidden);
            }
        }
    }

    @Test
    void emptyContentTypesAreSkippedAndInvalidIdentityOrEmptyCallsDoNotEnqueue() {
        Fixture f = fixture();
        f.writer.writeModelCall("run-e", "trace-p", OCCURRED, "prompt-only", "", null, null);
        await("只写非空的 PROMPT", () -> f.written.size() == 1);
        assertEquals(List.of(AgentRunTraceContentType.PROMPT), f.writtenTypes());
        verify(f.settings, times(1)).snapshot();
        verify(f.allocator, times(1)).next("run-e");

        // 全部为空的模型调用与空 RAW_HTTP 片段都在入口直接跳过，不入队也不申请序号。
        assertDoesNotThrow(() -> f.writer.writeModelCall("run-e", "trace-empty", OCCURRED,
                "", null, "", new AgentRunTraceRawHttp("", "", Map.of(), "", null, Map.of(), "")));
        assertEquals(1, f.insertAttempts.size());
        verify(f.allocator, times(1)).next("run-e");

        // 非法身份：空 runId / 空 traceId / 空 occurredAt / 超长 runId / 超长 traceId 都安全跳过并计失败。
        f.writer.writeModelCall(" ", "trace-x", OCCURRED, "x", null, null, null);
        f.writer.writeModelCall("run-e", "", OCCURRED, "x", null, null, null);
        f.writer.writeModelCall("run-e", "trace-x", null, "x", null, null, null);
        f.writer.writeModelCall("r".repeat(65), "trace-x", OCCURRED, "x", null, null, null);
        f.writer.writeModelCall("run-e", "t".repeat(257), OCCURRED, "x", null, null, null);
        assertEquals(5.0, f.count(AgentRunTraceMetrics.COUNTER_WRITE_FAILURE, "invalid_argument",
                AgentRunTraceMetrics.CONTENT_TYPE_UNKNOWN));
        assertEquals(1, f.insertAttempts.size());
        verify(f.allocator, times(1)).next("run-e");

        // 工具调用：参数与输出分别可缺省，两者都为空时跳过。
        f.writer.writeToolCallText("run-t", "trace-tp", OCCURRED, "{\"a\":1}", null);
        await("只写 TOOL_PARAMS", () -> f.written.size() == 2);
        assertEquals(AgentRunTraceContentType.TOOL_PARAMS, f.writtenTypes().get(1));
        f.writer.writeToolCallText("run-t", "trace-to", OCCURRED, null, "tool output");
        await("只写 TOOL_OUTPUT", () -> f.written.size() == 3);
        assertEquals(AgentRunTraceContentType.TOOL_OUTPUT, f.writtenTypes().get(2));
        f.writer.writeToolCallText("run-t", "trace-none", OCCURRED, "", "");
        f.writer.writeToolCall("run-t", "trace-none2", OCCURRED, null,
                AgentRunTraceDetailWriter.ToolOutputSource.ofCompressed("", "", null));
        verify(f.allocator, times(3)).next(anyString());
        assertEquals(3, f.insertAttempts.size());
    }

    @Test
    void entryReturnsImmediatelyAndAllHeavyWorkRunsOnWriterThread() throws Exception {
        RecordingMasker masker = new RecordingMasker();
        Fixture f = fixture(w -> { }, masker, 1);
        f.platformKeys = List.of("known-secret-value-1234");
        CountDownLatch mapperEntered = new CountDownLatch(1);
        CountDownLatch releaseMapper = new CountDownLatch(1);
        CountDownLatch processed = new CountDownLatch(1);
        f.setInsertHandler(rows -> {
            mapperEntered.countDown();
            releaseMapper.await(5, TimeUnit.SECONDS);
            f.written.addAll(rows);
            processed.countDown();
            return rows.size();
        });
        String callerThread = Thread.currentThread().getName();

        long begin = System.nanoTime();
        f.writer.writeModelCall("run-fast", "trace-fast", OCCURRED,
                "prompt known-secret-value-1234", null, "out",
                new AgentRunTraceRawHttp("https://h/p", "POST", Map.of(), "{}", 200, Map.of(), "{}"));
        long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - begin);

        assertTrue(elapsedMillis < 500L, "入口应只做估算与非阻塞入队，实际耗时 " + elapsedMillis + "ms");
        assertTrue(mapperEntered.await(5, TimeUnit.SECONDS), "后台线程应开始处理");
        assertTrue(f.written.isEmpty(), "数据库写入被阻塞时入口已经返回");
        StringBuilder offendingThreads = new StringBuilder();
        for (RecordingMasker.Call call : masker.calls) {
            if (callerThread.equals(call.threadName()) || !call.threadName().startsWith(WRITER_THREAD_PREFIX)) {
                offendingThreads.append(call.threadName()).append(' ');
            }
        }
        assertEquals("", offendingThreads.toString(), "脱敏与 RAW_HTTP 组装必须在后台写入线程");
        for (String thread : f.allocatorThreads) {
            assertTrue(thread.startsWith(WRITER_THREAD_PREFIX), "序号分配必须在后台写入线程");
        }
        for (String thread : f.insertThreads) {
            assertTrue(thread.startsWith(WRITER_THREAD_PREFIX), "写库必须在后台写入线程");
        }
        RecordingMasker.Call rawHttpCall = masker.callFor("RAW_HTTP");
        assertNotNull(rawHttpCall);
        assertTrue(rawHttpCall.content().startsWith("{\"request\":{\"url\":\"https://h/p\""),
                "RAW_HTTP JSON 由后台线程组装后再交给脱敏器");

        releaseMapper.countDown();
        assertTrue(processed.await(5, TimeUnit.SECONDS));
        await("写入完成", () -> f.written.size() == 3);
    }

    @Test
    void maskerReceivesContentTypesAndPlatformKeysOncePerPayloadAndHotConfigAppliesToNewPayloadsOnly() {
        RecordingMasker masker = new RecordingMasker();
        Fixture f = fixture(w -> { }, masker, 1);
        f.snapshot = new AgentRunTraceSettings.Snapshot(3, false, 0, 1_572_864, 100_000, true);
        f.platformKeys = List.of("plain-known-key-1234", "short");

        f.writer.writeModelCall("run-k", "trace-k1", OCCURRED,
                "prompt plain-known-key-1234 and short",
                "reasoning",
                "model output",
                new AgentRunTraceRawHttp("https://h/p", "POST",
                        Map.of("Accept", "application/json"), "{}", 200, Map.of(), "{}"));
        await("四类内容落库", () -> f.written.size() == 4);

        assertEquals(4, masker.calls.size());
        assertEquals(1, masker.callsFor("PROMPT").size());
        assertEquals(1, masker.callsFor("REASONING").size());
        assertEquals(1, masker.callsFor("MODEL_OUTPUT").size());
        assertEquals(1, masker.callsFor("RAW_HTTP").size());
        for (RecordingMasker.Call call : masker.calls) {
            assertEquals(f.platformKeys, call.knownSecretValues(), "每次脱敏都应传入 platformModelApiKeys() 的当前值");
        }
        assertEquals("prompt plain-known-key-1234 and short", masker.callFor("PROMPT").content(),
                "脱敏器应收到完整原文（先脱敏后截断）");
        AgentRunTraceDetail promptRow = f.writtenByType(AgentRunTraceContentType.PROMPT);
        assertTrue(promptRow.getContent().contains("[REDACTED]"));
        assertFalse(promptRow.getContent().contains("plain-known-key-1234"));
        assertTrue(promptRow.getContent().contains(" short"), "过短的已知密钥值由脱敏器跳过，不应误替换");
        verify(f.settings, times(1)).snapshot();
        verify(f.settings, times(1)).platformModelApiKeys();

        // 热配置改为 0 天并轮换密钥：仅影响下一次负载，旧行不变。
        f.snapshot = new AgentRunTraceSettings.Snapshot(0, false, 0, 1_572_864, 100_000, true);
        f.platformKeys = List.of("rotated-known-key-5678");
        OffsetDateTime secondOccurred = OCCURRED.plusHours(1);
        f.writer.writeModelCall("run-k", "trace-k2", secondOccurred,
                "rotated-known-key-5678 body", null, null, null);
        await("第二条负载落库", () -> f.written.size() == 5);

        AgentRunTraceDetail secondRow = f.written.get(4);
        assertEquals(secondOccurred, secondRow.getOccurredAt());
        assertEquals(secondOccurred, secondRow.getExpiresAt(), "0 天保留期时 expires_at 等于 occurred_at");
        assertEquals("[REDACTED] body", secondRow.getContent());
        assertEquals(OCCURRED.plusDays(3), promptRow.getExpiresAt(), "热配置改值不影响旧记录");
        assertEquals(List.of("rotated-known-key-5678"), masker.calls.get(4).knownSecretValues());
        verify(f.settings, times(2)).snapshot();
        verify(f.settings, times(2)).platformModelApiKeys();
        assertEquals(2, f.insertAttempts.size());
        verify(f.allocator, times(2)).next("run-k");
    }

    @Test
    void maskFailureWritesConservativePlaceholderNeverRawContentAndCountsFailure() {
        RecordingMasker throwing = new RecordingMasker(
                (contentType, content, keys) -> new AgentRunTraceCredentialMasker.MaskResult(
                        "SECRET-RAW-MARKER-NEVER-WRITE", true));
        Fixture f = fixture(w -> { }, throwing, 1);
        try (LogCapture metricsLogs = new LogCapture(AgentRunTraceMetrics.LOGGER_NAME);
             LogCapture rootLogs = new LogCapture(org.slf4j.Logger.ROOT_LOGGER_NAME)) {
            f.writer.writeModelCall("run-m", "trace-m", OCCURRED, "prompt-secret-abc", null,
                    "output-secret-def", null);
            await("两项内容都按占位符落库", () -> f.written.size() == 2);

            for (AgentRunTraceDetail row : f.written) {
                assertEquals("[REDACTED]", row.getContent(), "脱敏失败只写保守占位符");
                assertFalse(row.getContent().contains("SECRET-RAW-MARKER"));
            }
            assertEquals(1.0, f.count(AgentRunTraceMetrics.COUNTER_WRITE_FAILURE, "mask_failed", "PROMPT"));
            assertEquals(1.0, f.count(AgentRunTraceMetrics.COUNTER_WRITE_FAILURE, "mask_failed", "MODEL_OUTPUT"));
            String metricsLine = String.join("\n", metricsLogs.messages());
            assertTrue(metricsLine.contains("AF_TRAJECTORY_WRITE event=WRITE_FAILURE reason=mask_failed contentType=PROMPT"));
            for (ILoggingEvent event : rootLogs.events()) {
                String message = event.getFormattedMessage();
                if (message != null) {
                    assertFalse(message.contains("SECRET-RAW-MARKER"));
                    assertFalse(message.contains("prompt-secret-abc"));
                    assertFalse(message.contains("output-secret-def"));
                }
            }
        }

        // 脱敏器抛异常同样降级为占位符，不抛回调用链。
        RecordingMasker exploding = new RecordingMasker((contentType, content, keys) -> {
            throw new AssertionError("masker crashed");
        });
        Fixture f2 = fixture(w -> { }, exploding, 1);
        f2.writer.writeToolCallText("run-m2", "trace-m2", OCCURRED, "params-secret", "output-secret");
        await("两项工具内容都按占位符落库", () -> f2.written.size() == 2);
        for (AgentRunTraceDetail row : f2.written) {
            assertEquals("[REDACTED]", row.getContent());
        }
        assertEquals(1.0, f2.count(AgentRunTraceMetrics.COUNTER_WRITE_FAILURE, "mask_failed", "TOOL_PARAMS"));
        assertEquals(1.0, f2.count(AgentRunTraceMetrics.COUNTER_WRITE_FAILURE, "mask_failed", "TOOL_OUTPUT"));
    }

    // ==================== 截断与分片 ====================

    @Test
    void truncationAppliesPerTypeMarksAllChunksAndKeepsTruncatedMarker() {
        Fixture f = fixture();
        f.snapshot = new AgentRunTraceSettings.Snapshot(180, true, 10, 50, 20, true);
        AgentRunTraceRawHttp rawHttp = new AgentRunTraceRawHttp(
                "https://h/p", "POST", Map.of(), "B".repeat(200), 200, Map.of(), "ok");
        f.writer.writeModelCall("run-tr", "trace-tr1", OCCURRED,
                "P".repeat(30), "R".repeat(30), "0123456789ABCDEF", rawHttp);
        await("模型四类内容落库", () -> f.written.size() == 4);

        AgentRunTraceDetail prompt = f.writtenByType(AgentRunTraceContentType.PROMPT);
        AgentRunTraceDetail reasoning = f.writtenByType(AgentRunTraceContentType.REASONING);
        AgentRunTraceDetail output = f.writtenByType(AgentRunTraceContentType.MODEL_OUTPUT);
        AgentRunTraceDetail raw = f.writtenByType(AgentRunTraceContentType.RAW_HTTP);
        assertEquals("P".repeat(30), prompt.getContent());
        assertEquals(Boolean.FALSE, prompt.getContentTruncated());
        assertEquals("R".repeat(30), reasoning.getContent());
        assertEquals(Boolean.FALSE, reasoning.getContentTruncated());
        assertEquals("0123456789" + AgentRunTraceDetailWriter.TRUNCATED_SUFFIX, output.getContent());
        assertEquals(Boolean.TRUE, output.getContentTruncated());
        assertTrue(raw.getContent().endsWith(AgentRunTraceDetailWriter.TRUNCATED_SUFFIX));
        assertEquals(50 + AgentRunTraceDetailWriter.TRUNCATED_SUFFIX.length(), raw.getContent().length());
        assertEquals(Boolean.TRUE, raw.getContentTruncated());
        assertTrue(raw.getContent().startsWith("{\"request\":{\"url\":"));

        f.writer.writeToolCallText("run-tr", "trace-tr2", OCCURRED, "Q".repeat(50), "O".repeat(60));
        await("工具两项内容落库", () -> f.written.size() == 6);
        AgentRunTraceDetail params = f.writtenByType(AgentRunTraceContentType.TOOL_PARAMS);
        AgentRunTraceDetail toolOutput = f.writtenByType(AgentRunTraceContentType.TOOL_OUTPUT);
        assertEquals("Q".repeat(50), params.getContent());
        assertEquals(Boolean.FALSE, params.getContentTruncated());
        assertEquals("O".repeat(20) + AgentRunTraceDetailWriter.TRUNCATED_SUFFIX, toolOutput.getContent());
        assertEquals(Boolean.TRUE, toolOutput.getContentTruncated());
    }

    @Test
    void modelOutputTruncationOnlyWhenEnabledAndPositive() {
        Fixture f = fixture();
        String content20 = "0123456789ABCDEFGHIJ";

        f.snapshot = new AgentRunTraceSettings.Snapshot(180, false, 5, 1_572_864, 100_000, true);
        f.writer.writeModelCall("run-mo", "trace-mo1", OCCURRED, null, null, content20, null);
        await("第一条落库", () -> f.written.size() == 1);
        assertEquals(content20, f.written.get(0).getContent());
        assertEquals(Boolean.FALSE, f.written.get(0).getContentTruncated());

        f.snapshot = new AgentRunTraceSettings.Snapshot(180, true, 0, 1_572_864, 100_000, true);
        f.writer.writeModelCall("run-mo", "trace-mo2", OCCURRED, null, null, content20, null);
        await("第二条落库", () -> f.written.size() == 2);
        assertEquals(content20, f.written.get(1).getContent());
        assertEquals(Boolean.FALSE, f.written.get(1).getContentTruncated());

        f.snapshot = new AgentRunTraceSettings.Snapshot(180, true, 16, 1_572_864, 100_000, true);
        String exact16 = "0123456789ABCDEF";
        f.writer.writeModelCall("run-mo", "trace-mo3", OCCURRED, null, null, exact16, null);
        await("第三条落库", () -> f.written.size() == 3);
        assertEquals(exact16, f.written.get(2).getContent());
        assertEquals(Boolean.FALSE, f.written.get(2).getContentTruncated());

        f.writer.writeModelCall("run-mo", "trace-mo4", OCCURRED, null, null, exact16 + "G", null);
        await("第四条落库", () -> f.written.size() == 4);
        assertEquals(exact16 + AgentRunTraceDetailWriter.TRUNCATED_SUFFIX, f.written.get(3).getContent());
        assertEquals(Boolean.TRUE, f.written.get(3).getContentTruncated());
    }

    @Test
    void rawHttpIsMaskedBeforeTruncation() {
        RecordingMasker masker = new RecordingMasker();
        Fixture f = fixture(w -> { }, masker, 1);
        f.snapshot = new AgentRunTraceSettings.Snapshot(180, false, 0, 120, 100_000, true);
        AgentRunTraceRawHttp rawHttp = new AgentRunTraceRawHttp(
                "https://h/p", "POST",
                Map.of("Authorization", "Bearer raw-header-secret-abcdef"),
                "{\"a\":\"b\"}", 200, Map.of(), "resp");
        f.writer.writeModelCall("run-rm", "trace-rm", OCCURRED, null, null, null, rawHttp);
        await("RAW_HTTP 落库", () -> f.written.size() == 1);

        RecordingMasker.Call rawCall = masker.callFor("RAW_HTTP");
        assertNotNull(rawCall);
        assertTrue(rawCall.content().contains("raw-header-secret-abcdef"), "脱敏器应先收到完整未截断的组装原文");
        assertTrue(rawCall.content().length() > 120);
        AgentRunTraceDetail row = f.written.get(0);
        assertTrue(row.getContent().endsWith(AgentRunTraceDetailWriter.TRUNCATED_SUFFIX));
        assertEquals(120 + AgentRunTraceDetailWriter.TRUNCATED_SUFFIX.length(), row.getContent().length());
        assertEquals(Boolean.TRUE, row.getContentTruncated());
        assertFalse(row.getContent().contains("raw-header-secret"));
        assertFalse(row.getContent().contains("raw-header"));
    }

    @Test
    void splitIntoChunksNeverBreaksSurrogatePairsAndKeepsContent() {
        String boundary = "a".repeat(99_999) + "😀" + "b".repeat(10);
        List<String> boundaryChunks = AgentRunTraceDetailWriter.splitIntoChunks(boundary);
        assertEquals(2, boundaryChunks.size());
        assertEquals(99_999, boundaryChunks.get(0).length());
        assertFalse(Character.isHighSurrogate(boundaryChunks.get(0).charAt(boundaryChunks.get(0).length() - 1)));
        assertEquals("😀" + "b".repeat(10), boundaryChunks.get(1));
        assertEquals(boundary, String.join("", boundaryChunks));
        for (String chunk : boundaryChunks) {
            assertTrue(hasNoLoneSurrogate(chunk));
        }

        String emojiPair = "😀".repeat(60_000);
        List<String> emojiChunks = AgentRunTraceDetailWriter.splitIntoChunks(emojiPair);
        assertEquals(2, emojiChunks.size());
        assertEquals(100_000, emojiChunks.get(0).length());
        assertEquals(20_000, emojiChunks.get(1).length());
        assertEquals(emojiPair, String.join("", emojiChunks));
        for (String chunk : emojiChunks) {
            assertTrue(hasNoLoneSurrogate(chunk));
        }

        assertEquals(1, AgentRunTraceDetailWriter.splitIntoChunks("x".repeat(100_000)).size());
        List<String> overByOne = AgentRunTraceDetailWriter.splitIntoChunks("x".repeat(100_001));
        assertEquals(2, overByOne.size());
        assertEquals(100_000, overByOne.get(0).length());
        assertEquals(1, overByOne.get(1).length());
        assertTrue(AgentRunTraceDetailWriter.splitIntoChunks("").isEmpty());
        assertTrue(AgentRunTraceDetailWriter.splitIntoChunks(null).isEmpty());
    }

    @Test
    void longPromptIsChunkedEndToEndWithSharedMetadata() {
        Fixture f = fixture();
        String content = "a".repeat(99_999) + "😀" + "b".repeat(10);
        f.writer.writeModelCall("run-chunk", "trace-chunk", OCCURRED, content, null, null, null);
        await("两片落库", () -> f.written.size() == 2);

        AgentRunTraceDetail first = f.written.get(0);
        AgentRunTraceDetail second = f.written.get(1);
        assertEquals(AgentRunTraceContentType.PROMPT.code(), first.getContentType());
        assertEquals(0, first.getChunkNo());
        assertEquals(1, second.getChunkNo());
        assertEquals(2, first.getChunkTotal());
        assertEquals(2, second.getChunkTotal());
        assertEquals(1001L, first.getCallSeq());
        assertEquals(1001L, second.getCallSeq());
        assertEquals(first.getExpiresAt(), second.getExpiresAt());
        assertEquals(content, first.getContent() + second.getContent());
        assertEquals(Boolean.FALSE, first.getContentTruncated());
        assertEquals(Boolean.FALSE, second.getContentTruncated());
        verify(f.allocator, times(1)).next("run-chunk");
    }

    // ==================== 事务、失败与补写 ====================

    @Test
    void transactionRollbackQueuesSamePreparedPayloadAndBackfillSucceeds() {
        Fixture f = fixture();
        f.snapshot = new AgentRunTraceSettings.Snapshot(0, false, 0, 1_572_864, 100_000, true);
        AtomicInteger handlerCalls = new AtomicInteger();
        f.setInsertHandler(rows -> {
            if (handlerCalls.incrementAndGet() == 1) {
                throw new RuntimeException("db down");
            }
            f.written.addAll(rows);
            return rows.size();
        });
        try (LogCapture metricsLogs = new LogCapture(AgentRunTraceMetrics.LOGGER_NAME)) {
            f.writer.writeModelCall("run-bf", "trace-bf", OCCURRED, "prompt body", null, "model output", null);

            await("失败负载进入待写队列", () -> f.writer.pendingQueueSize() == 1
                    && f.writer.pendingInFlightCount() == 0 && f.writer.runningTaskCount() == 0);
            assertTrue(f.written.isEmpty());
            assertEquals(1, f.tx.begins());
            assertEquals(0, f.tx.commits());
            assertEquals(1, f.tx.rollbacks(), "整笔批量写入失败必须回滚");
            assertEquals(1, f.insertAttempts.size());
            assertTrue(f.writer.pendingQueueBytes() > 0L);
            assertEquals(1.0, f.count(AgentRunTraceMetrics.COUNTER_WRITE_FAILURE, "db_error", "MULTI"));
            assertEquals(0.0, f.countTotal(AgentRunTraceMetrics.COUNTER_WRITE_RETRY));

            f.writer.backfillDuePendingPayloads();
            await("补写成功后移除待写负载", () -> f.written.size() == 2 && f.writer.pendingQueueSize() == 0
                    && f.writer.runningTaskCount() == 0);

            assertEquals(2, f.insertAttempts.size());
            List<AgentRunTraceDetail> firstAttempt = f.insertAttempts.get(0);
            List<AgentRunTraceDetail> secondAttempt = f.insertAttempts.get(1);
            assertEquals(firstAttempt.size(), secondAttempt.size());
            for (int i = 0; i < firstAttempt.size(); i++) {
                AgentRunTraceDetail a = firstAttempt.get(i);
                AgentRunTraceDetail b = secondAttempt.get(i);
                assertEquals(a.getRunId(), b.getRunId());
                assertEquals(a.getTraceId(), b.getTraceId());
                assertEquals(a.getContentType(), b.getContentType());
                assertEquals(a.getChunkNo(), b.getChunkNo());
                assertEquals(a.getChunkTotal(), b.getChunkTotal());
                assertEquals(a.getContent(), b.getContent());
                assertEquals(a.getContentTruncated(), b.getContentTruncated());
                assertEquals(a.getCallSeq(), b.getCallSeq());
                assertEquals(a.getOccurredAt(), b.getOccurredAt());
                assertEquals(a.getExpiresAt(), b.getExpiresAt());
            }
            assertEquals(1001L, f.written.get(0).getCallSeq());
            assertEquals(OCCURRED, f.written.get(0).getExpiresAt(), "0 天保留期时 expires_at 等于 occurred_at");
            verify(f.allocator, times(1)).next("run-bf");
            verify(f.settings, times(1)).snapshot();
            verify(f.settings, times(1)).platformModelApiKeys();
            assertEquals(2, f.maskerCalls.get(), "补写复用已脱敏负载，不再重复脱敏");
            assertEquals(2, f.tx.begins());
            assertEquals(1, f.tx.commits());
            assertEquals(1, f.tx.rollbacks());

            assertEquals(1.0, f.count(AgentRunTraceMetrics.COUNTER_WRITE_RETRY, "db_error", "MULTI"));
            assertEquals(1.0, f.count(AgentRunTraceMetrics.COUNTER_BACKFILL_SUCCESS, "ok", "MULTI"));
            assertEquals(0.0, f.countTotal(AgentRunTraceMetrics.COUNTER_BACKFILL_FAILURE));
            String logs = String.join("\n", metricsLogs.messages());
            assertTrue(logs.contains("event=WRITE_FAILURE reason=db_error"));
            assertTrue(logs.contains("event=WRITE_RETRY reason=db_error"));
            assertTrue(logs.contains("event=BACKFILL_SUCCESS reason=ok"));
        }
    }

    @Test
    void duplicateConflictIsTreatedAsSuccessAndDuplicateHitIsLogged() {
        Fixture f = fixture();
        AtomicInteger calls = new AtomicInteger();
        f.setInsertHandler(rows -> {
            int call = calls.incrementAndGet();
            return call == 1 ? 0 : rows.size() - 1;
        });
        try (LogCapture rootLogs = new LogCapture(org.slf4j.Logger.ROOT_LOGGER_NAME)) {
            f.writer.writeModelCall("run-dup", "trace-dup1", OCCURRED, "p1", null, "o1", null);
            await("第一次到达处理完成", () -> f.insertAttempts.size() == 1
                    && f.writer.runningTaskCount() == 0 && f.writer.queuedTaskCount() == 0);
            assertEquals(0, f.writer.pendingQueueSize(), "全部重复命中视为成功，不进待写队列");
            assertEquals(0.0, f.countTotal(AgentRunTraceMetrics.COUNTER_WRITE_FAILURE));
            assertEquals(1, f.tx.commits());

            f.writer.writeModelCall("run-dup", "trace-dup2", OCCURRED, "p2", null, "o2", null);
            await("第二次到达处理完成", () -> f.insertAttempts.size() == 2
                    && f.writer.runningTaskCount() == 0 && f.writer.queuedTaskCount() == 0);
            assertEquals(0, f.writer.pendingQueueSize(), "部分重复命中同样视为成功");
            assertEquals(0.0, f.countTotal(AgentRunTraceMetrics.COUNTER_WRITE_FAILURE));
            String logs = String.join("\n", rootLogs.messages());
            assertTrue(logs.contains("重复到达"), "应记录重复命中日志");
            assertTrue(logs.contains("inserted=0 total=2"));
            assertTrue(logs.contains("inserted=1 total=2"));
        }
    }

    @Test
    void repeatedTraceIdArrivalWithDifferentContentIsIgnoredAsWholePayload() {
        Fixture f = fixture();
        f.setInsertHandler(rows -> {
            f.written.addAll(rows);
            return rows.size();
        });
        when(f.mapper.countByRunIdAndTraceId("run-dup-all", "trace-dup-all")).thenReturn(0, 1);
        try (LogCapture rootLogs = new LogCapture(org.slf4j.Logger.ROOT_LOGGER_NAME)) {
            // 首次到达：PROMPT + MODEL_OUTPUT 两行。
            f.writer.writeModelCall("run-dup-all", "trace-dup-all", OCCURRED,
                    "prompt-first", null, "output-first", null);
            await("第一次到达写入两行", () -> f.written.size() == 2
                    && f.writer.runningTaskCount() == 0 && f.writer.queuedTaskCount() == 0);

            // 二次到达：内容集合不同（多了 RAW_HTTP），按已有行整笔忽略，不调用批量插入也不拿新序号。
            AgentRunTraceRawHttp rawHttp = new AgentRunTraceRawHttp(
                    "https://h/p", "POST", Map.of(), "{}", 200, Map.of(), "resp");
            f.writer.writeModelCall("run-dup-all", "trace-dup-all", OCCURRED,
                    "prompt-second", null, "output-second", rawHttp);
            await("第二次到达整笔忽略并记录重复日志", () -> countLogsContaining(rootLogs, "重复到达") == 1
                    && f.writer.runningTaskCount() == 0 && f.writer.queuedTaskCount() == 0);

            assertEquals(2, f.written.size(), "第二次到达不应插入任何新类型或新分片");
            assertEquals(1, f.insertAttempts.size(), "已有行时不调用批量插入");
            assertEquals(0, f.writer.pendingQueueSize());
            assertEquals(0.0, f.countTotal(AgentRunTraceMetrics.COUNTER_WRITE_FAILURE));
            assertEquals(2, f.tx.commits(), "两次到达各执行一次写入事务");
            assertEquals(0, f.tx.rollbacks());
            verify(f.allocator, times(2)).next("run-dup-all");
            String logs = String.join("\n", rootLogs.messages());
            assertTrue(logs.contains("inserted=0 total=3"), "重复日志应记录本次负载行数与插入 0 行: " + logs);
        }
    }

    @Test
    void transactionLocksRunFirstThenChecksDuplicateTraceBeforeInsert() {
        Fixture f = fixture();
        when(f.mapper.countByRunIdAndTraceId("run-lock", "trace-lock")).thenReturn(1);
        try (LogCapture rootLogs = new LogCapture(org.slf4j.Logger.ROOT_LOGGER_NAME)) {
            f.writer.writeModelCall("run-lock", "trace-lock", OCCURRED, "prompt", null, "output", null);
            await("重复到达处理完成", () -> countLogsContaining(rootLogs, "重复到达") == 1
                    && f.writer.runningTaskCount() == 0 && f.writer.queuedTaskCount() == 0);

            long expectedLockKey = AgentRunTraceDetailWriter.runWriteLockKey("run-lock");
            InOrder order = inOrder(f.mapper);
            order.verify(f.mapper).setLocalLockTimeout();
            order.verify(f.mapper).acquireRunWriteLock(expectedLockKey);
            order.verify(f.mapper).countByRunIdAndTraceId("run-lock", "trace-lock");
            verify(f.mapper, never()).countByRunIdAndCallSeq(anyString(), anyLong());
            verify(f.mapper, never()).insertIgnoreBatch(anyList());
            assertEquals(0, f.insertAttempts.size());
            assertEquals(1, f.tx.begins());
            assertEquals(1, f.tx.commits());
            assertEquals(0, f.tx.rollbacks());
        }
    }

    @Test
    void callSeqCollisionReassignsOutsideTransactionAndRebuildsOnlyInsertedRows() {
        Fixture f = fixture();
        when(f.mapper.countByRunIdAndCallSeq("run-seq", 1001L)).thenReturn(1);
        when(f.mapper.countByRunIdAndCallSeq("run-seq", 1002L)).thenReturn(1);
        List<Boolean> allocatorActiveTx = new CopyOnWriteArrayList<>();
        List<Integer> allocatorCommittedTx = new CopyOnWriteArrayList<>();
        AtomicLong allocatorSeq = new AtomicLong(1000L);
        doAnswer(invocation -> {
            allocatorActiveTx.add(f.tx.isActive());
            allocatorCommittedTx.add(f.tx.commits());
            return allocatorSeq.incrementAndGet();
        }).when(f.allocator).next(anyString());

        f.writer.writeModelCall("run-seq", "trace-seq", OCCURRED, "prompt-body", null, "output-body", null);
        await("撞号后换号写入完成", () -> f.written.size() == 2
                && f.writer.runningTaskCount() == 0 && f.writer.queuedTaskCount() == 0);

        assertEquals(List.of(1003L, 1003L), List.of(f.written.get(0).getCallSeq(), f.written.get(1).getCallSeq()),
                "1001 与 1002 都被占用时应继续换到 1003");
        assertEquals(1, f.insertAttempts.size());
        for (AgentRunTraceDetail row : f.insertAttempts.get(0)) {
            assertEquals(1003L, row.getCallSeq());
        }
        verify(f.allocator, times(3)).next("run-seq");
        assertEquals(0.0, f.countTotal(AgentRunTraceMetrics.COUNTER_WRITE_FAILURE));

        // 每次 allocator.next 都不在事务内，且发生在收到撞号哨兵、事务提交返回之后：
        // 首次准备负载时提交数 0；第一次换号时提交数 1；第二次换号时提交数 2。
        assertEquals(List.of(false, false, false), allocatorActiveTx,
                "撞号换号不得在写入事务（持有咨询锁）内调用分配器");
        assertEquals(List.of(0, 1, 2), allocatorCommittedTx,
                "必须先由事务返回撞号哨兵并结束事务，再调用分配器换号");
        assertEquals(3, f.tx.begins(), "首次尝试 + 两次撞号重试各执行一次事务");
        assertEquals(3, f.tx.commits());
        assertEquals(0, f.tx.rollbacks());

        long lockKey = AgentRunTraceDetailWriter.runWriteLockKey("run-seq");
        InOrder order = inOrder(f.mapper);
        order.verify(f.mapper).setLocalLockTimeout();
        order.verify(f.mapper).acquireRunWriteLock(lockKey);
        order.verify(f.mapper).countByRunIdAndTraceId("run-seq", "trace-seq");
        order.verify(f.mapper).countByRunIdAndCallSeq("run-seq", 1001L);
        order.verify(f.mapper).setLocalLockTimeout();
        order.verify(f.mapper).acquireRunWriteLock(lockKey);
        order.verify(f.mapper).countByRunIdAndTraceId("run-seq", "trace-seq");
        order.verify(f.mapper).countByRunIdAndCallSeq("run-seq", 1002L);
        order.verify(f.mapper).setLocalLockTimeout();
        order.verify(f.mapper).acquireRunWriteLock(lockKey);
        order.verify(f.mapper).countByRunIdAndTraceId("run-seq", "trace-seq");
        order.verify(f.mapper).countByRunIdAndCallSeq("run-seq", 1003L);
        order.verify(f.mapper).insertIgnoreBatch(anyList());
        verify(f.mapper, times(1)).insertIgnoreBatch(anyList());
    }

    @Test
    void callSeqCollisionExceedingReassignLimitFailsIntoPendingQueue() {
        Fixture f = fixture();
        when(f.mapper.countByRunIdAndCallSeq(eq("run-cap"), anyLong())).thenReturn(1);
        when(f.allocator.next("run-cap")).thenReturn(7L);
        f.writer.writeModelCall("run-cap", "trace-cap", OCCURRED, "prompt", null, null, null);
        await("连续撞号超过上限后进入待写队列", () -> f.writer.pendingQueueSize() == 1
                && f.writer.runningTaskCount() == 0 && f.writer.pendingInFlightCount() == 0);

        verify(f.allocator, times(1 + AgentRunTraceDetailWriter.MAX_CALL_SEQ_REASSIGN_ATTEMPTS)).next("run-cap");
        assertEquals(0, f.insertAttempts.size(), "序号持续冲突时不应执行批量插入");
        assertEquals(1.0, f.count(AgentRunTraceMetrics.COUNTER_WRITE_FAILURE, "db_error", "PROMPT"));
        assertEquals(0.0, f.countTotal(AgentRunTraceMetrics.COUNTER_BACKFILL_FAILURE));
        // 首次尝试 + 64 次换号重试，每次撞号事务都正常提交（哨兵值不插入，不抛异常回滚）。
        int expectedTransactions = 1 + AgentRunTraceDetailWriter.MAX_CALL_SEQ_REASSIGN_ATTEMPTS;
        assertEquals(expectedTransactions, f.tx.begins());
        assertEquals(expectedTransactions, f.tx.commits());
        assertEquals(0, f.tx.rollbacks());
    }

    @Test
    void runWriteLockKeyIsDeterministicAndScopedByRunId() {
        long key = AgentRunTraceDetailWriter.runWriteLockKey("run-lock-a");
        String source = "agent-run-trace-write|run-lock-a";
        long expected = UUID.nameUUIDFromBytes(source.getBytes(StandardCharsets.UTF_8)).getMostSignificantBits();
        assertEquals(expected, key);
        assertEquals(key, AgentRunTraceDetailWriter.runWriteLockKey("run-lock-a"));
        assertNotEquals(key, AgentRunTraceDetailWriter.runWriteLockKey("run-lock-b"));
    }

    @Test
    void backfillRepeatedDbFailureCountsBackfillFailureInsteadOfWriteFailure() {
        Fixture f = fixture();
        f.setInsertHandler(rows -> {
            throw new RuntimeException("db down");
        });
        try (LogCapture metricsLogs = new LogCapture(AgentRunTraceMetrics.LOGGER_NAME)) {
            f.writer.writeModelCall("run-bff", "trace-bff", OCCURRED, "prompt", null, null, null);
            await("首次失败进入待写队列", () -> f.writer.pendingQueueSize() == 1
                    && f.writer.runningTaskCount() == 0 && f.writer.pendingInFlightCount() == 0);
            assertEquals(1.0, f.count(AgentRunTraceMetrics.COUNTER_WRITE_FAILURE, "db_error", "PROMPT"));
            assertEquals(0.0, f.countTotal(AgentRunTraceMetrics.COUNTER_BACKFILL_FAILURE));

            f.writer.backfillDuePendingPayloads();
            await("补写再次失败计入 backfill.failure", () -> f.countTotal(
                    AgentRunTraceMetrics.COUNTER_BACKFILL_FAILURE) == 1.0
                    && f.writer.pendingInFlightCount() == 0 && f.writer.runningTaskCount() == 0);

            assertEquals(1, f.writer.pendingQueueSize(), "补写失败保留在待写队列等待下一轮");
            assertEquals(1.0, f.count(AgentRunTraceMetrics.COUNTER_BACKFILL_FAILURE, "db_error", "PROMPT"));
            assertEquals(1.0, f.count(AgentRunTraceMetrics.COUNTER_WRITE_FAILURE, "db_error", "PROMPT"),
                    "补写再次失败不再重复计入 write.failure");
            assertEquals(1.0, f.countTotal(AgentRunTraceMetrics.COUNTER_WRITE_RETRY));
            String metricsText = String.join("\n", metricsLogs.messages());
            assertTrue(metricsText.contains("event=BACKFILL_FAILURE reason=db_error contentType=PROMPT"));
        }
    }

    @Test
    void directLogsAreRateLimitedPerEventWithInjectedClock() {
        Fixture f = fixture();
        for (int i = 0; i < AgentRunTraceDetailWriter.WRITER_MAX_LOGS_PER_WINDOW; i++) {
            assertTrue(f.writer.allowLog(AgentRunTraceDetailWriter.LOG_EVENT_PREPARE_ERROR),
                    "同一窗口内第 " + (i + 1) + " 条日志应允许输出");
        }
        assertFalse(f.writer.allowLog(AgentRunTraceDetailWriter.LOG_EVENT_PREPARE_ERROR),
                "同一事件超过每窗口上限后应被限频");
        assertTrue(f.writer.allowLog(AgentRunTraceDetailWriter.LOG_EVENT_DUPLICATE_ARRIVAL),
                "不同事件各自独立计数限频");

        f.clock.advance(AgentRunTraceDetailWriter.WRITER_LOG_WINDOW_MILLIS);
        assertTrue(f.writer.allowLog(AgentRunTraceDetailWriter.LOG_EVENT_PREPARE_ERROR),
                "进入下一个 60 秒窗口后恢复输出");
        assertTrue(f.writer.allowLog(AgentRunTraceDetailWriter.LOG_EVENT_PREPARE_ERROR),
                "新窗口重新开始计数");
    }

    @Test
    void repeatedDuplicateArrivalLogsAreCappedWithinOneWindow() {
        Fixture f = fixture();
        f.setInsertHandler(rows -> 0);
        try (LogCapture rootLogs = new LogCapture(org.slf4j.Logger.ROOT_LOGGER_NAME)) {
            for (int i = 0; i < 12; i++) {
                f.writer.writeModelCall("run-logcap", "trace-logcap-" + i, OCCURRED, "p", null, null, null);
            }
            await("12 条重复到达处理完成且日志限频为 10 条", () -> f.insertAttempts.size() == 12
                    && f.writer.runningTaskCount() == 0 && f.writer.queuedTaskCount() == 0
                    && countLogsContaining(rootLogs, "重复到达") == 10);
            assertEquals(10, countLogsContaining(rootLogs, "重复到达"));

            f.clock.advance(AgentRunTraceDetailWriter.WRITER_LOG_WINDOW_MILLIS);
            f.writer.writeModelCall("run-logcap", "trace-logcap-12", OCCURRED, "p", null, null, null);
            await("进入下一窗口后重复日志恢复输出", () -> f.insertAttempts.size() == 13
                    && f.writer.runningTaskCount() == 0 && f.writer.queuedTaskCount() == 0
                    && countLogsContaining(rootLogs, "重复到达") == 11);
            assertEquals(11, countLogsContaining(rootLogs, "重复到达"));
        }
    }

    @Test
    void workerFailsOnceMovesToPendingWithoutSleepingRetry() throws Exception {
        Fixture f = fixture();
        f.setInsertHandler(rows -> {
            throw new RuntimeException("db down");
        });
        f.writer.writeModelCall("run-once", "trace-once", OCCURRED, "prompt", null, null, null);
        await("第一次失败进入待写队列", () -> f.writer.pendingQueueSize() == 1
                && f.writer.runningTaskCount() == 0 && f.writer.pendingInFlightCount() == 0);
        assertEquals(1, f.insertAttempts.size());
        Thread.sleep(150L);
        assertEquals(1, f.insertAttempts.size(), "工作线程只尝试一次，不睡眠自动重试");
        assertEquals(1, f.writer.pendingQueueSize());
        assertEquals(1.0, f.count(AgentRunTraceMetrics.COUNTER_WRITE_FAILURE, "db_error", "PROMPT"));
        assertEquals(0.0, f.countTotal(AgentRunTraceMetrics.COUNTER_WRITE_RETRY));
        assertEquals(0.0, f.countTotal(AgentRunTraceMetrics.COUNTER_BACKFILL_FAILURE));
    }

    @Test
    void backfillExpiryUsesPerTypeRetentionWindowsAndRemovesExpiredPayloads() {
        Fixture f = fixture(w -> {
            w.setPendingRetentionHoursRawHttp(2);
            w.setPendingRetentionHoursOther(24);
        }, null, 1);
        f.setInsertHandler(rows -> {
            throw new RuntimeException("db down");
        });
        try (LogCapture metricsLogs = new LogCapture(AgentRunTraceMetrics.LOGGER_NAME)) {
            long t0 = f.clock.getAsLong();
            f.writer.writeModelCall("run-exp", "trace-raw", OCCURRED, null, null, null,
                    new AgentRunTraceRawHttp("https://h/p", "POST", Map.of(), "{}", 200, Map.of(), "{}"));
            f.writer.writeToolCallText("run-exp", "trace-tool", OCCURRED, null, "tool output");
            await("两条失败负载进入待写队列", () -> f.writer.pendingQueueSize() == 2
                    && f.writer.runningTaskCount() == 0 && f.writer.pendingInFlightCount() == 0);
            assertEquals(1.0, f.count(AgentRunTraceMetrics.COUNTER_WRITE_FAILURE, "db_error", "RAW_HTTP"));
            assertEquals(1.0, f.count(AgentRunTraceMetrics.COUNTER_WRITE_FAILURE, "db_error", "TOOL_OUTPUT"));

            // 2 小时差 1 毫秒：两条都未过期，补写会真正尝试（失败后继续留在待写队列）。
            f.clock.set(t0 + TimeUnit.HOURS.toMillis(2) - 1L);
            f.writer.backfillDuePendingPayloads();
            await("未到期负载都被尝试补写", () -> f.countTotal(AgentRunTraceMetrics.COUNTER_WRITE_RETRY) >= 2.0
                    && f.writer.pendingInFlightCount() == 0 && f.writer.runningTaskCount() == 0);
            assertEquals(2, f.writer.pendingQueueSize());
            assertEquals(1.0, f.count(AgentRunTraceMetrics.COUNTER_BACKFILL_FAILURE, "db_error", "RAW_HTTP"));
            assertEquals(1.0, f.count(AgentRunTraceMetrics.COUNTER_BACKFILL_FAILURE, "db_error", "TOOL_OUTPUT"));
            assertEquals(2.0, f.countTotal(AgentRunTraceMetrics.COUNTER_BACKFILL_FAILURE));
            assertEquals(2.0, f.countTotal(AgentRunTraceMetrics.COUNTER_WRITE_FAILURE),
                    "补写再次写入失败计 backfill.failure，不再放大 write.failure");

            // 到达 2 小时：含 RAW_HTTP 的负载过期被移除并计 backfill.failure；TOOL_OUTPUT 再次补写失败继续留在队列。
            f.clock.set(t0 + TimeUnit.HOURS.toMillis(2));
            f.writer.backfillDuePendingPayloads();
            await("RAW_HTTP 负载过期移除且 TOOL_OUTPUT 补写尝试完成",
                    () -> f.count(AgentRunTraceMetrics.COUNTER_BACKFILL_FAILURE, "expired", "RAW_HTTP") == 1.0
                            && f.writer.pendingInFlightCount() == 0 && f.writer.runningTaskCount() == 0);
            assertEquals(1, f.writer.pendingQueueSize());
            assertEquals(1.0, f.count(AgentRunTraceMetrics.COUNTER_BACKFILL_FAILURE, "expired", "RAW_HTTP"));
            assertEquals(2.0, f.count(AgentRunTraceMetrics.COUNTER_BACKFILL_FAILURE, "db_error", "TOOL_OUTPUT"));
            assertEquals(4.0, f.countTotal(AgentRunTraceMetrics.COUNTER_BACKFILL_FAILURE));
            assertEquals(2.0, f.countTotal(AgentRunTraceMetrics.COUNTER_WRITE_FAILURE));

            // 到达 24 小时：其余内容类型负载过期被移除。
            f.clock.set(t0 + TimeUnit.HOURS.toMillis(24) + 1L);
            f.writer.backfillDuePendingPayloads();
            await("TOOL_OUTPUT 负载过期移除", () -> f.writer.pendingQueueSize() == 0);
            assertEquals(1.0, f.count(AgentRunTraceMetrics.COUNTER_BACKFILL_FAILURE, "expired", "TOOL_OUTPUT"));
            assertEquals(5.0, f.countTotal(AgentRunTraceMetrics.COUNTER_BACKFILL_FAILURE));

            String logs = String.join("\n", metricsLogs.messages());
            assertTrue(logs.contains("event=BACKFILL_FAILURE reason=expired contentType=RAW_HTTP"));
            assertTrue(logs.contains("event=BACKFILL_FAILURE reason=expired contentType=TOOL_OUTPUT"));
        }
    }

    @Test
    void backfillSubmitRejectedLeavesPayloadWithoutDoubleFailureThenSucceedsNextScan() throws Exception {
        Fixture f = fixture(w -> {
            w.setQueueMaxItems(1);
            w.setShutdownAwaitSeconds(0);
        }, null, 1);
        CountDownLatch secondEntered = new CountDownLatch(1);
        CountDownLatch releaseSecond = new CountDownLatch(1);
        AtomicInteger handlerCalls = new AtomicInteger();
        f.setInsertHandler(rows -> {
            int call = handlerCalls.incrementAndGet();
            if (call == 1) {
                throw new RuntimeException("first failure");
            }
            if (call == 2) {
                secondEntered.countDown();
                releaseSecond.await(5, TimeUnit.SECONDS);
            }
            f.written.addAll(rows);
            return rows.size();
        });
        try (LogCapture metricsLogs = new LogCapture(AgentRunTraceMetrics.LOGGER_NAME)) {
            // 1) 第一次写入失败，进入待写队列。
            f.writer.writeModelCall("run-rej", "trace-A", OCCURRED, "task-A", null, null, null);
            await("A 进入待写队列", () -> f.writer.pendingQueueSize() == 1
                    && f.writer.runningTaskCount() == 0 && f.writer.pendingInFlightCount() == 0);

            // 2) 第二个任务占住唯一工作线程（阻塞在写库），第三个任务占满写入队列（queueMaxItems=1）。
            f.writer.writeModelCall("run-rej", "trace-B", OCCURRED, "task-B", null, null, null);
            assertTrue(secondEntered.await(5, TimeUnit.SECONDS));
            assertEquals(1, f.writer.runningTaskCount());
            f.writer.writeModelCall("run-rej", "trace-C", OCCURRED, "task-C", null, null, null);
            assertEquals(1, f.writer.queuedTaskCount());

            // 3) 扫描待写队列时提交被拒绝：负载留在待写队列，不丢失、不重复计补写失败。
            f.writer.backfillDuePendingPayloads();
            assertEquals(1, f.writer.pendingQueueSize());
            assertEquals(0, f.writer.pendingInFlightCount());
            assertEquals(0.0, f.countTotal(AgentRunTraceMetrics.COUNTER_WRITE_RETRY));
            assertEquals(0.0, f.countTotal(AgentRunTraceMetrics.COUNTER_BACKFILL_FAILURE));
            assertEquals(1, f.writer.queuedTaskCount());
            String logsAfterRejectedScan = String.join("\n", metricsLogs.messages());
            assertFalse(logsAfterRejectedScan.contains("WRITE_RETRY"));
            assertFalse(logsAfterRejectedScan.contains("BACKFILL_FAILURE"));

            // 4) 释放写入线程：B 与 C 依次成功，待写负载 A 仍在待写队列。
            releaseSecond.countDown();
            await("B 与 C 完成", () -> f.written.size() == 2
                    && f.writer.runningTaskCount() == 0 && f.writer.queuedTaskCount() == 0);
            assertEquals(1, f.writer.pendingQueueSize());

            // 5) 下一轮补写扫描成功提交 A 并写入，移除负载并计数。
            f.writer.backfillDuePendingPayloads();
            await("A 补写成功", () -> f.writer.pendingQueueSize() == 0
                    && f.written.size() == 3 && f.writer.runningTaskCount() == 0);
            assertEquals(1.0, f.countTotal(AgentRunTraceMetrics.COUNTER_WRITE_RETRY));
            assertEquals(1.0, f.countTotal(AgentRunTraceMetrics.COUNTER_BACKFILL_SUCCESS));
            assertEquals(0.0, f.countTotal(AgentRunTraceMetrics.COUNTER_BACKFILL_FAILURE));
            String logsAfterSuccess = String.join("\n", metricsLogs.messages());
            assertTrue(logsAfterSuccess.contains("event=WRITE_RETRY"));
            assertTrue(logsAfterSuccess.contains("event=BACKFILL_SUCCESS"));
        } finally {
            releaseSecond.countDown();
        }
    }

    @Test
    void pendingQueueItemLimitDropsNewFailedPayloadAndCountsBackfillFailure() {
        Fixture f = fixture(w -> w.setPendingMaxItems(1), null, 1);
        f.setInsertHandler(rows -> {
            throw new RuntimeException("db down");
        });
        try (LogCapture rootLogs = new LogCapture(org.slf4j.Logger.ROOT_LOGGER_NAME);
             LogCapture metricsLogs = new LogCapture(AgentRunTraceMetrics.LOGGER_NAME)) {
            f.writer.writeModelCall("run-pq", "trace-pq1", OCCURRED, "first payload", null, null, null);
            await("第一条失败负载进入待写队列", () -> f.writer.pendingQueueSize() == 1
                    && f.writer.runningTaskCount() == 0 && f.writer.pendingInFlightCount() == 0);
            long pendingBytesBefore = f.writer.pendingQueueBytes();

            f.writer.writeModelCall("run-pq", "trace-pq2", OCCURRED, "second-secret-marker", null, null, null);
            await("第二条失败负载被待写队列丢弃并计数", () -> f.count(
                    AgentRunTraceMetrics.COUNTER_BACKFILL_FAILURE, "queue_full", "PROMPT") == 1.0
                    && f.writer.runningTaskCount() == 0 && f.writer.queuedTaskCount() == 0);
            assertEquals(1, f.writer.pendingQueueSize(), "满时丢弃新负载，不淘汰已有负载");
            assertEquals(pendingBytesBefore, f.writer.pendingQueueBytes());
            assertEquals(2.0, f.count(AgentRunTraceMetrics.COUNTER_WRITE_FAILURE, "db_error", "PROMPT"));
            String metricsText = String.join("\n", metricsLogs.messages());
            assertTrue(metricsText.contains("AF_TRAJECTORY_WRITE event=BACKFILL_FAILURE reason=queue_full contentType=PROMPT"));
            for (ILoggingEvent event : rootLogs.events()) {
                String message = event.getFormattedMessage();
                if (message != null) {
                    assertFalse(message.contains("second-secret-marker"));
                }
            }
        }
    }

    @Test
    void pendingQueueByteLimitDropsNewFailedPayload() {
        Fixture f = fixture(w -> w.setPendingMaxBytes(1537L), null, 1);
        f.setInsertHandler(rows -> {
            throw new RuntimeException("db down");
        });
        f.writer.writeModelCall("run-pb", "trace-pb1", OCCURRED, "a", null, null, null);
        await("第一条失败负载进入待写队列", () -> f.writer.pendingQueueSize() == 1
                && f.writer.runningTaskCount() == 0 && f.writer.pendingInFlightCount() == 0);
        assertEquals(1537L, f.writer.pendingQueueBytes(), "1024 任务固定开销 + 512 行固定开销 + 1 字节内容");

        f.writer.writeModelCall("run-pb", "trace-pb2", OCCURRED, "b", null, null, null);
        await("第二条失败负载因字节上限被丢弃并计数", () -> f.count(
                AgentRunTraceMetrics.COUNTER_BACKFILL_FAILURE, "queue_full", "PROMPT") == 1.0
                && f.writer.runningTaskCount() == 0);
        assertEquals(1, f.writer.pendingQueueSize());
        assertEquals(1537L, f.writer.pendingQueueBytes());
        assertEquals(2.0, f.count(AgentRunTraceMetrics.COUNTER_WRITE_FAILURE, "db_error", "PROMPT"));
    }

    @Test
    void taskQueueItemLimitDropsNewTaskWithQueueFullMetricAndLog() throws Exception {
        Fixture f = fixture(w -> w.setQueueMaxItems(1), null, 1);
        CountDownLatch firstEntered = new CountDownLatch(1);
        CountDownLatch releaseFirst = new CountDownLatch(1);
        AtomicBoolean firstCall = new AtomicBoolean(true);
        f.setInsertHandler(rows -> {
            if (firstCall.compareAndSet(true, false)) {
                firstEntered.countDown();
                releaseFirst.await(5, TimeUnit.SECONDS);
            }
            f.written.addAll(rows);
            return rows.size();
        });
        try (LogCapture metricsLogs = new LogCapture(AgentRunTraceMetrics.LOGGER_NAME)) {
            f.writer.writeModelCall("run-q", "trace-A", OCCURRED, "content-A", null, null, null);
            assertTrue(firstEntered.await(5, TimeUnit.SECONDS));
            f.writer.writeModelCall("run-q", "trace-B", OCCURRED, "content-B", null, null, null);
            assertEquals(1, f.writer.queuedTaskCount());

            long begin = System.nanoTime();
            f.writer.writeModelCall("run-q", "trace-C", OCCURRED, "C-secret-marker", null, null, null);
            long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - begin);
            assertTrue(elapsedMillis < 500L, "队列满时入口应被拒绝返回而不是阻塞");
            assertEquals(1.0, f.count(AgentRunTraceMetrics.COUNTER_WRITE_FAILURE, "queue_full", "PROMPT"));
            String metricsText = String.join("\n", metricsLogs.messages());
            assertTrue(metricsText.contains("AF_TRAJECTORY_WRITE event=WRITE_FAILURE reason=queue_full contentType=PROMPT"));
            assertFalse(metricsText.contains("C-secret-marker"));
            assertEquals(1, f.allocatorRuns.size(), "被丢弃的任务不应进入准备负载");

            releaseFirst.countDown();
            await("A 与 B 写入完成", () -> f.written.size() == 2
                    && f.writer.runningTaskCount() == 0 && f.writer.queuedTaskCount() == 0);
            assertEquals(2, f.allocatorRuns.size());
            for (AgentRunTraceDetail row : f.written) {
                assertFalse(row.getContent().contains("C-secret-marker"));
            }
        } finally {
            releaseFirst.countDown();
        }
    }

    @Test
    void taskQueueByteLimitDropsOversizedTaskBeforeEnqueue() {
        Fixture f = fixture(w -> {
            w.setQueueMaxBytes(AgentRunTraceDetailWriter.TASK_FIXED_OVERHEAD_BYTES + 10L);
            w.setQueueMaxItems(100);
        }, null, 1);
        f.writer.writeModelCall("run-qb", "trace-big", OCCURRED, "12345678901", null, null, null);
        assertEquals(1.0, f.count(AgentRunTraceMetrics.COUNTER_WRITE_FAILURE, "queue_full", "PROMPT"));
        verify(f.allocator, never()).next(anyString());
        assertEquals(0, f.insertAttempts.size());

        f.writer.writeModelCall("run-qb", "trace-fit", OCCURRED, "1234567890", null, null, null);
        await("刚好等于字节上限的任务可入队并写入", () -> f.written.size() == 1);
        assertEquals("1234567890", f.written.get(0).getContent());
        verify(f.allocator, times(1)).next("run-qb");
    }

    // ==================== RAW_HTTP 与压缩工具输出 ====================

    @Test
    void compressedToolOutputReadsRawOnWriterThreadAndEntryDoesNotWait() throws Exception {
        Fixture f = fixture();
        f.platformKeys = List.of("known-secret-tool-1234");
        List<String> readerThreads = new CopyOnWriteArrayList<>();
        AtomicInteger receivedMaxChars = new AtomicInteger(-1);
        CountDownLatch readerStarted = new CountDownLatch(1);
        CountDownLatch releaseRead = new CountDownLatch(1);
        String rawText = "full-output known-secret-tool-1234 tail";
        String envelope = "{\"format\":\"tool_result truncated\",\"data\":{\"summary\":\"short\"}}";
        AgentRunTraceDetailWriter.ToolOutputSource source = AgentRunTraceDetailWriter.ToolOutputSource.ofCompressed(
                envelope, "raw-ref-1", maxChars -> {
                    receivedMaxChars.set(maxChars);
                    readerThreads.add(Thread.currentThread().getName());
                    readerStarted.countDown();
                    if (!releaseRead.await(5, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("release timeout");
                    }
                    return rawText;
                });
        String callerThread = Thread.currentThread().getName();

        long begin = System.nanoTime();
        f.writer.writeToolCall("run-tool", "trace-tool", OCCURRED, "{\"param\":1}", source);
        long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - begin);
        assertTrue(elapsedMillis < 500L, "入口不应等待 rawRef 读取，实际耗时 " + elapsedMillis + "ms");
        assertTrue(readerStarted.await(5, TimeUnit.SECONDS), "读取回调应在后台写入线程被调用");
        assertEquals(1, readerThreads.size());
        assertNotEquals(callerThread, readerThreads.get(0));
        assertTrue(readerThreads.get(0).startsWith(WRITER_THREAD_PREFIX));
        assertTrue(f.written.isEmpty(), "读取回调被阻塞时入口已经返回");

        releaseRead.countDown();
        await("工具参数与输出落库", () -> f.written.size() == 2);
        AgentRunTraceDetail params = f.writtenByType(AgentRunTraceContentType.TOOL_PARAMS);
        AgentRunTraceDetail output = f.writtenByType(AgentRunTraceContentType.TOOL_OUTPUT);
        assertEquals("{\"param\":1}", params.getContent());
        assertEquals("full-output [REDACTED] tail", output.getContent());
        assertFalse(output.getContent().contains("known-secret-tool-1234"));
        assertEquals(Boolean.FALSE, output.getContentTruncated());
        assertEquals(100_002, receivedMaxChars.get(), "读取回调收到的上限应为配置的 toolOutputMaxChars(100000) + 2");
        assertEquals(params.getCallSeq(), output.getCallSeq());
        assertEquals(params.getExpiresAt(), output.getExpiresAt());
        assertEquals("trace-tool", output.getTraceId());
        verify(f.allocator, times(1)).next("run-tool");
    }

    @Test
    void compressedToolOutputReadFailureSavesEnvelopeMarksTruncatedAndCountsDegraded() {
        Fixture f = fixture();
        String envelope = "{\"format\":\"tool_result truncated\",\"data\":{\"summary\":\"short-summary\"}}";
        try (LogCapture metricsLogs = new LogCapture(AgentRunTraceMetrics.LOGGER_NAME);
             LogCapture rootLogs = new LogCapture(org.slf4j.Logger.ROOT_LOGGER_NAME)) {
            f.writer.writeToolCall("run-tf", "trace-f1", OCCURRED, null,
                    AgentRunTraceDetailWriter.ToolOutputSource.ofCompressed(envelope, "raw-ref-secret-1", maxChars -> {
                        throw new IllegalStateException("raw-ref-secret-boom");
                    }));
            await("读取失败保存信封", () -> f.written.size() == 1);
            f.writer.writeToolCall("run-tf", "trace-f2", OCCURRED, null,
                    AgentRunTraceDetailWriter.ToolOutputSource.ofCompressed(envelope, "raw-ref-2", maxChars -> ""));
            await("读取为空保存信封", () -> f.written.size() == 2);
            f.writer.writeToolCall("run-tf", "trace-f3", OCCURRED, null,
                    AgentRunTraceDetailWriter.ToolOutputSource.ofCompressed(envelope, "raw-ref-3", null));
            await("缺少回调保存信封", () -> f.written.size() == 3);

            for (AgentRunTraceDetail row : f.written) {
                assertEquals(AgentRunTraceContentType.TOOL_OUTPUT.code(), row.getContentType());
                assertEquals(envelope, row.getContent());
                assertEquals(Boolean.TRUE, row.getContentTruncated(), "降级保存信封应标记完整内容未留存");
            }
            assertEquals(1.0, f.count(AgentRunTraceMetrics.COUNTER_TOOL_OUTPUT_DEGRADED,
                    "raw_read_failed", "TOOL_OUTPUT"));
            assertEquals(1.0, f.count(AgentRunTraceMetrics.COUNTER_TOOL_OUTPUT_DEGRADED,
                    "raw_read_empty", "TOOL_OUTPUT"));
            assertEquals(1.0, f.count(AgentRunTraceMetrics.COUNTER_TOOL_OUTPUT_DEGRADED,
                    "raw_reader_missing", "TOOL_OUTPUT"));
            assertEquals(0.0, f.countTotal(AgentRunTraceMetrics.COUNTER_WRITE_FAILURE));
            assertEquals(0.0, f.countTotal(AgentRunTraceMetrics.COUNTER_BACKFILL_FAILURE));

            String metricsText = String.join("\n", metricsLogs.messages());
            assertTrue(metricsText.contains("AF_TRAJECTORY_WRITE event=WRITE_DEGRADED reason=raw_read_failed contentType=TOOL_OUTPUT"));
            assertTrue(metricsText.contains("AF_TRAJECTORY_WRITE event=WRITE_DEGRADED reason=raw_read_empty contentType=TOOL_OUTPUT"));
            assertTrue(metricsText.contains("AF_TRAJECTORY_WRITE event=WRITE_DEGRADED reason=raw_reader_missing contentType=TOOL_OUTPUT"));
            for (ILoggingEvent event : rootLogs.events()) {
                String message = event.getFormattedMessage();
                if (message != null) {
                    assertFalse(message.contains("raw-ref-secret-boom"));
                    assertFalse(message.contains(envelope));
                }
            }
        }
    }

    @Test
    void compressedToolOutputReadLimitAddsMarginAndHandlesOverflow() {
        assertEquals(100_002, AgentRunTraceDetailWriter.toolOutputRawReadLimit(100_000),
                "正常配置上限应加 2 个字符，用于判断截断与代理对边界");
        assertEquals(102, AgentRunTraceDetailWriter.toolOutputRawReadLimit(100));
        assertEquals(Integer.MAX_VALUE, AgentRunTraceDetailWriter.toolOutputRawReadLimit(Integer.MAX_VALUE),
                "接近 int 上界时钳制为 Integer.MAX_VALUE，不发生溢出");
        assertEquals(Integer.MAX_VALUE, AgentRunTraceDetailWriter.toolOutputRawReadLimit(Integer.MAX_VALUE - 1));
        assertEquals(Integer.MAX_VALUE, AgentRunTraceDetailWriter.toolOutputRawReadLimit(0));
        assertEquals(Integer.MAX_VALUE, AgentRunTraceDetailWriter.toolOutputRawReadLimit(-1));
    }

    @Test
    void compressedToolOutputUsesSnapshotLimitAndTruncatesOnlyWhenLongerThanLimit() {
        Fixture f = fixture();
        f.snapshot = new AgentRunTraceSettings.Snapshot(180, false, 0, 1_572_864, 1000, true);
        String envelope = "{\"format\":\"tool_result truncated\",\"data\":{\"summary\":\"short\"}}";
        AtomicInteger shortLimit = new AtomicInteger(-1);
        AtomicInteger longLimit = new AtomicInteger(-1);
        AtomicInteger exactLimit = new AtomicInteger(-1);
        AtomicInteger updatedLimit = new AtomicInteger(-1);

        // 原文短于上限：完整读取、不截断、不标截断。
        f.writer.writeToolCall("run-lim", "trace-short", OCCURRED, null,
                AgentRunTraceDetailWriter.ToolOutputSource.ofCompressed(envelope, "raw-short", maxChars -> {
                    shortLimit.set(maxChars);
                    return "short-output";
                }));
        await("短原文落库", () -> f.written.size() == 1);
        assertEquals(1002, shortLimit.get());
        assertEquals("short-output", f.written.get(0).getContent());
        assertEquals(Boolean.FALSE, f.written.get(0).getContentTruncated());

        // 原文超过上限：读取回调按上限 1002 停止，写入服务截断到 1000 并标记 content_truncated=true。
        f.writer.writeToolCall("run-lim", "trace-long", OCCURRED, null,
                AgentRunTraceDetailWriter.ToolOutputSource.ofCompressed(envelope, "raw-long", maxChars -> {
                    longLimit.set(maxChars);
                    return "a".repeat(maxChars);
                }));
        await("长原文落库", () -> f.written.size() == 2);
        assertEquals(1002, longLimit.get());
        assertEquals("a".repeat(1000) + AgentRunTraceDetailWriter.TRUNCATED_SUFFIX,
                f.written.get(1).getContent());
        assertEquals(Boolean.TRUE, f.written.get(1).getContentTruncated());

        // 原文长度恰好等于上限：不应误标截断。
        f.writer.writeToolCall("run-lim", "trace-exact", OCCURRED, null,
                AgentRunTraceDetailWriter.ToolOutputSource.ofCompressed(envelope, "raw-exact", maxChars -> {
                    exactLimit.set(maxChars);
                    return "b".repeat(1000);
                }));
        await("等长原文落库", () -> f.written.size() == 3);
        assertEquals(1002, exactLimit.get());
        assertEquals("b".repeat(1000), f.written.get(2).getContent());
        assertEquals(Boolean.FALSE, f.written.get(2).getContentTruncated());

        // 热配置更新后，新负载按新快照的上限 + 2 传入读取回调。
        f.snapshot = new AgentRunTraceSettings.Snapshot(180, false, 0, 1_572_864, 500, true);
        f.writer.writeToolCall("run-lim", "trace-updated", OCCURRED, null,
                AgentRunTraceDetailWriter.ToolOutputSource.ofCompressed(envelope, "raw-updated", maxChars -> {
                    updatedLimit.set(maxChars);
                    return "c".repeat(maxChars);
                }));
        await("热配置调小后原文落库", () -> f.written.size() == 4);
        assertEquals(502, updatedLimit.get());
        assertEquals("c".repeat(500) + AgentRunTraceDetailWriter.TRUNCATED_SUFFIX,
                f.written.get(3).getContent());
        assertEquals(Boolean.TRUE, f.written.get(3).getContentTruncated());
    }

    @Test
    void compressedToolOutputTruncationDoesNotSplitSurrogatePairAtLimit() {
        Fixture f = fixture();
        f.snapshot = new AgentRunTraceSettings.Snapshot(180, false, 0, 1_572_864, 3, true);
        String envelope = "{\"format\":\"tool_result truncated\",\"data\":{\"summary\":\"short\"}}";
        AtomicInteger receivedLimit = new AtomicInteger(-1);
        f.writer.writeToolCall("run-sur", "trace-sur", OCCURRED, null,
                AgentRunTraceDetailWriter.ToolOutputSource.ofCompressed(envelope, "raw-sur", maxChars -> {
                    receivedLimit.set(maxChars);
                    return "ab😀x";
                }));
        await("代理对边界原文落库", () -> f.written.size() == 1);
        assertEquals(5, receivedLimit.get());
        String content = f.written.get(0).getContent();
        assertEquals("ab" + AgentRunTraceDetailWriter.TRUNCATED_SUFFIX, content,
                "截断边界不能拆开代理对，应向前退一格");
        assertTrue(hasNoLoneSurrogate(content));
        assertEquals(Boolean.TRUE, f.written.get(0).getContentTruncated());
    }

    // ==================== 稳定内联调用编号 ====================

    @Test
    void stableInlineTraceIdIsDeterministicDistinctAndValidatesInputs() {
        String source = "agent-run-trace-inline|run=run-x|planGeneration=2|nodeId=node-1|nodeAttempt=1"
                + "|segmentSequence=3|modelTurn=4|callIndex=5|toolName=spawnSubAgent";
        String expected = UUID.nameUUIDFromBytes(source.getBytes(StandardCharsets.UTF_8)).toString();
        String id = AgentRunTraceDetailWriter.stableInlineTraceId(
                "run-x", 2, "node-1", 1, 3, 4, 5, "spawnSubAgent");
        assertEquals(expected, id);
        assertEquals(36, id.length());
        assertEquals(id, AgentRunTraceDetailWriter.stableInlineTraceId(
                "run-x", 2, "node-1", 1, 3, 4, 5, "spawnSubAgent"), "同一输入重试得到同一编号");

        NodeWorkItemIdentity segment = new NodeWorkItemIdentity("run-x", 2, "node-1", 1, 3);
        assertEquals(id, AgentRunTraceDetailWriter.stableInlineTraceId(segment, 4, 5, "spawnSubAgent"));

        Set<String> variants = new HashSet<>();
        variants.add(AgentRunTraceDetailWriter.stableInlineTraceId("run-y", 2, "node-1", 1, 3, 4, 5, "spawnSubAgent"));
        variants.add(AgentRunTraceDetailWriter.stableInlineTraceId("run-x", 3, "node-1", 1, 3, 4, 5, "spawnSubAgent"));
        variants.add(AgentRunTraceDetailWriter.stableInlineTraceId("run-x", 2, "node-2", 1, 3, 4, 5, "spawnSubAgent"));
        variants.add(AgentRunTraceDetailWriter.stableInlineTraceId("run-x", 2, "node-1", 2, 3, 4, 5, "spawnSubAgent"));
        variants.add(AgentRunTraceDetailWriter.stableInlineTraceId("run-x", 2, "node-1", 1, 4, 4, 5, "spawnSubAgent"));
        variants.add(AgentRunTraceDetailWriter.stableInlineTraceId("run-x", 2, "node-1", 1, 3, 5, 5, "spawnSubAgent"));
        variants.add(AgentRunTraceDetailWriter.stableInlineTraceId("run-x", 2, "node-1", 1, 3, 4, 6, "spawnSubAgent"));
        variants.add(AgentRunTraceDetailWriter.stableInlineTraceId("run-x", 2, "node-1", 1, 3, 4, 5, "waitSubAgent"));
        variants.add(id);
        assertEquals(9, variants.size(), "任一身份字段变化都应生成不同编号");

        Set<String> combo = new HashSet<>();
        for (int segmentSeq = 0; segmentSeq < 5; segmentSeq++) {
            for (int turn = 0; turn < 5; turn++) {
                for (int callIndex = 0; callIndex < 4; callIndex++) {
                    combo.add(AgentRunTraceDetailWriter.stableInlineTraceId(
                            "run-combo", 0, "node", 0, segmentSeq, turn, callIndex, "spawnSubAgent"));
                }
            }
        }
        assertEquals(100, combo.size(), "同一运行内不同分段/回合/调用序号不重号");

        assertThrows(IllegalArgumentException.class,
                () -> AgentRunTraceDetailWriter.stableInlineTraceId(" ", 0, "n", 0, 0, 0, 0, "t"));
        assertThrows(IllegalArgumentException.class,
                () -> AgentRunTraceDetailWriter.stableInlineTraceId("r", 0, "", 0, 0, 0, 0, "t"));
        assertThrows(IllegalArgumentException.class,
                () -> AgentRunTraceDetailWriter.stableInlineTraceId("r", 0, "n", 0, 0, 0, 0, " "));
        assertThrows(IllegalArgumentException.class,
                () -> AgentRunTraceDetailWriter.stableInlineTraceId("r", -1, "n", 0, 0, 0, 0, "t"));
        assertThrows(IllegalArgumentException.class,
                () -> AgentRunTraceDetailWriter.stableInlineTraceId("r", 0, "n", 0, 0, -1, 0, "t"));
        assertThrows(IllegalArgumentException.class,
                () -> AgentRunTraceDetailWriter.stableInlineTraceId((NodeWorkItemIdentity) null, 0, 0, "t"));
    }

    // ==================== 异常隔离 ====================

    @Test
    void entrySwallowsThrowableWhenMetricsThrowsAndQueueIsFull() throws Exception {
        AgentRunTraceProperties props = new AgentRunTraceProperties();
        props.getWriter().setQueueMaxItems(1);
        props.getWriter().setShutdownAwaitSeconds(0);
        AgentRunTraceDetailMapper mapper = mock(AgentRunTraceDetailMapper.class);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        AtomicBoolean first = new AtomicBoolean(true);
        doAnswer(invocation -> {
            if (first.compareAndSet(true, false)) {
                entered.countDown();
                release.await(5, TimeUnit.SECONDS);
            }
            return ((List<?>) invocation.getArgument(0)).size();
        }).when(mapper).insertIgnoreBatch(anyList());
        AgentRunTraceSettings settings = mock(AgentRunTraceSettings.class);
        when(settings.snapshot()).thenReturn(defaultSnapshot());
        when(settings.platformModelApiKeys()).thenReturn(List.of());
        AgentRunTraceCallSeqAllocator allocator = mock(AgentRunTraceCallSeqAllocator.class);
        when(allocator.next(anyString())).thenReturn(1L);
        AgentRunTraceMetrics throwingMetrics = mock(AgentRunTraceMetrics.class);
        doThrow(new AssertionError("metrics explosion"))
                .when(throwingMetrics).recordWriteFailure(anyString(), anyString(), anyLong(), anyLong());
        TrackingTransactionManager tx = new TrackingTransactionManager();
        AgentRunTraceDetailWriter writer = new AgentRunTraceDetailWriter(mapper, settings, props, allocator,
                throwingMetrics, tx, AgentRunTraceCredentialMasker::maskWithResult, System::currentTimeMillis, 1);
        try {
            writer.writeModelCall("run-err", "trace-a", OCCURRED, "A", null, null, null);
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            writer.writeModelCall("run-err", "trace-b", OCCURRED, "B", null, null, null);
            assertDoesNotThrow(
                    () -> writer.writeModelCall("run-err", "trace-c", OCCURRED, "C", null, null, null),
                    "队列满路径中指标组件抛出 Error 也不能从入口逃逸");
            verify(throwingMetrics).recordWriteFailure(eq("queue_full"), anyString(), anyLong(), anyLong());
        } finally {
            release.countDown();
            writer.shutdown();
        }
    }

    @Test
    void workerPrepareErrorsAreCountedAndNeverEscape() {
        Fixture snapshotBoom = fixture();
        when(snapshotBoom.settings.snapshot()).thenThrow(new AssertionError("snapshot explosion"));
        assertDoesNotThrow(() -> snapshotBoom.writer.writeModelCall(
                "run-pe", "trace-pe1", OCCURRED, "prompt", null, null, null));
        await("快照异常计 prepare_error", () -> snapshotBoom.count(
                AgentRunTraceMetrics.COUNTER_WRITE_FAILURE, "prepare_error", "PROMPT") == 1.0);
        assertTrue(snapshotBoom.written.isEmpty());
        assertEquals(0, snapshotBoom.writer.pendingQueueSize());
        verify(snapshotBoom.allocator, never()).next(anyString());

        Fixture allocatorBoom = fixture();
        when(allocatorBoom.allocator.next(anyString())).thenThrow(new RuntimeException("allocator explosion"));
        assertDoesNotThrow(() -> allocatorBoom.writer.writeModelCall(
                "run-pe", "trace-pe2", OCCURRED, "prompt", null, null, null));
        await("序号分配异常计 prepare_error", () -> allocatorBoom.count(
                AgentRunTraceMetrics.COUNTER_WRITE_FAILURE, "prepare_error", "PROMPT") == 1.0);
        assertTrue(allocatorBoom.written.isEmpty());
        assertEquals(0, allocatorBoom.writer.pendingQueueSize());
        assertEquals(0, allocatorBoom.insertAttempts.size());

        Fixture keysBoom = fixture();
        when(keysBoom.settings.platformModelApiKeys()).thenThrow(new RuntimeException("keys explosion"));
        try (LogCapture rootLogs = new LogCapture(org.slf4j.Logger.ROOT_LOGGER_NAME)) {
            keysBoom.writer.writeModelCall("run-kb", "trace-kb", OCCURRED, "plain text", null, null, null);
            await("密钥读取异常不阻断写入", () -> keysBoom.written.size() == 1);
            assertEquals("plain text", keysBoom.written.get(0).getContent());
            assertEquals(0.0, keysBoom.countTotal(AgentRunTraceMetrics.COUNTER_WRITE_FAILURE));
            for (ILoggingEvent event : rootLogs.events()) {
                String message = event.getFormattedMessage();
                if (message != null) {
                    assertFalse(message.contains("keys explosion"));
                }
            }
        }
    }

    // ==================== 优雅停机 ====================

    @Test
    void gracefulShutdownWaitsForAcceptedTasksUpToConfiguredSeconds() throws Exception {
        Fixture f = fixture(w -> w.setShutdownAwaitSeconds(2), null, 1);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        f.setInsertHandler(rows -> {
            entered.countDown();
            release.await(5, TimeUnit.SECONDS);
            f.written.addAll(rows);
            return rows.size();
        });
        f.writer.writeModelCall("run-sd", "trace-sd", OCCURRED, "shutdown payload", null, null, null);
        assertTrue(entered.await(5, TimeUnit.SECONDS));
        try (LogCapture rootLogs = new LogCapture(org.slf4j.Logger.ROOT_LOGGER_NAME)) {
            Thread shutdownThread = new Thread(() -> f.writer.shutdown(), "shutdown-test");
            shutdownThread.start();
            Thread.sleep(120L);
            assertTrue(shutdownThread.isAlive(), "停机应等待已接受写入任务完成");
            release.countDown();
            shutdownThread.join(5_000L);
            assertFalse(shutdownThread.isAlive());
            await("已接受任务完成写入", () -> f.written.size() == 1);
            String logs = String.join("\n", rootLogs.messages());
            assertTrue(logs.contains("awaitSeconds=2"), "停机日志应体现配置的等待秒数");
        } finally {
            release.countDown();
        }
    }

    @Test
    void gracefulShutdownTimeoutHonorsConfiguredSecondsAndLogsDroppedTask() throws Exception {
        Fixture f = fixture(w -> w.setShutdownAwaitSeconds(1), null, 1);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        f.setInsertHandler(rows -> {
            entered.countDown();
            try {
                release.await(10, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new RuntimeException("interrupted");
            }
            f.written.addAll(rows);
            return rows.size();
        });
        try (LogCapture rootLogs = new LogCapture(org.slf4j.Logger.ROOT_LOGGER_NAME)) {
            f.writer.writeModelCall("run-to", "trace-to1", OCCURRED, "blocked", null, null, null);
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            f.writer.writeModelCall("run-to", "trace-to2", OCCURRED, "queued", null, null, null);
            long begin = System.nanoTime();
            f.writer.shutdown();
            long elapsedMillis = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - begin);
            assertTrue(elapsedMillis >= 850L, "应按配置等待约 1 秒，实际 " + elapsedMillis + "ms");
            assertTrue(elapsedMillis < 4_000L, "等待应有界，实际 " + elapsedMillis + "ms");
            String logs = String.join("\n", rootLogs.messages());
            assertTrue(logs.contains("awaitSeconds=1"));
            assertTrue(logs.contains("queuedTaskDropped=1"), "未执行的排队任务应被记录丢弃");

            // 被中断的运行中任务失败后不应再回填待写队列（停机时待写队列不持久化，统一丢弃）。
            await("被中断的工作线程退出", () -> f.writer.runningTaskCount() == 0);
            assertEquals(0, f.writer.pendingQueueSize(), "停机期间失败的任务不应重新进入待写队列");
            assertTrue(String.join("\n", rootLogs.messages()).contains("停机，丢弃未完成的失败负载"));
        } finally {
            release.countDown();
            await("工作线程退出", () -> f.writer.runningTaskCount() == 0);
        }
    }

    @Test
    void gracefulShutdownLogsDroppedPendingPayloads() {
        Fixture f = fixture(w -> w.setShutdownAwaitSeconds(1), null, 1);
        f.setInsertHandler(rows -> {
            throw new RuntimeException("db down");
        });
        f.writer.writeModelCall("run-sp", "trace-sp", OCCURRED, "pending payload", null, null, null);
        await("失败负载进入待写队列", () -> f.writer.pendingQueueSize() == 1
                && f.writer.runningTaskCount() == 0 && f.writer.pendingInFlightCount() == 0);
        try (LogCapture rootLogs = new LogCapture(org.slf4j.Logger.ROOT_LOGGER_NAME)) {
            f.writer.shutdown();
            assertEquals(0, f.writer.pendingQueueSize());
            String logs = String.join("\n", rootLogs.messages());
            assertTrue(logs.contains("pendingDropped=1"));
            assertTrue(logs.contains("awaitSeconds=1"));
        }
    }

    // ==================== 日志脱敏与限频率证据 ====================

    @Test
    void logsAndMetricsNeverContainContentSecretsOrJwt() {
        Fixture f = fixture();
        f.platformKeys = List.of("known-secret-12345678");
        f.snapshot = new AgentRunTraceSettings.Snapshot(180, true, 20, 100, 20, true);
        f.setInsertHandler(rows -> {
            throw new RuntimeException("db down");
        });
        String jwt = "eyJhbGciOiJIUzI1NiJ9.eyJzdWIiOiIxMjM0NTY3ODkwIn0.signature123";
        String prompt = "UNIQUE-CONTENT-MARKER known-secret-12345678 Bearer top-secret-bearer " + jwt;
        String output = "UNIQUE-OUTPUT-MARKER password=output-secret-password " + jwt;
        try (LogCapture rootLogs = new LogCapture(org.slf4j.Logger.ROOT_LOGGER_NAME);
             LogCapture metricsLogs = new LogCapture(AgentRunTraceMetrics.LOGGER_NAME)) {
            f.writer.writeModelCall("run-log", "trace-log", OCCURRED, prompt, null, output, null);
            await("失败负载进入待写队列", () -> f.writer.pendingQueueSize() == 1
                    && f.writer.runningTaskCount() == 0 && f.writer.pendingInFlightCount() == 0);
            f.writer.backfillDuePendingPayloads();
            await("补写尝试失败后保留", () -> f.countTotal(AgentRunTraceMetrics.COUNTER_WRITE_RETRY) >= 1.0
                    && f.writer.pendingInFlightCount() == 0 && f.writer.runningTaskCount() == 0);

            List<String> structured = metricsLogs.messages();
            assertFalse(structured.isEmpty());
            String regex = "^AF_TRAJECTORY_WRITE event=(WRITE_FAILURE|WRITE_RETRY|BACKFILL_SUCCESS"
                    + "|BACKFILL_FAILURE|WRITE_DEGRADED) reason=[a-z0-9_]+ contentType="
                    + "(PROMPT|REASONING|MODEL_OUTPUT|TOOL_PARAMS|TOOL_OUTPUT|RAW_HTTP|MULTI|UNKNOWN)"
                    + " bytes=[0-9]+ durationMs=[0-9]+$";
            for (String line : structured) {
                assertTrue(line.matches(regex), "结构化日志格式应固定: " + line);
            }
            List<String> forbidden = List.of("UNIQUE-CONTENT-MARKER", "UNIQUE-OUTPUT-MARKER",
                    "known-secret-12345678", "top-secret-bearer", jwt, "output-secret-password");
            for (ILoggingEvent event : rootLogs.events()) {
                String message = event.getFormattedMessage();
                if (message == null) {
                    continue;
                }
                for (String secret : forbidden) {
                    assertFalse(message.contains(secret), "日志不得包含内容原文或凭据: " + secret);
                }
            }
        }
    }

    @Test
    void rawHttpFailureLogsOnlyReasonsAndBytes() {
        Fixture f = fixture(w -> w.setQueueMaxItems(0), null, 1);
        try (LogCapture metricsLogs = new LogCapture(AgentRunTraceMetrics.LOGGER_NAME)) {
            AgentRunTraceRawHttp rawHttp = new AgentRunTraceRawHttp(
                    "https://h/p?api_key=url-secret-value", "POST",
                    Map.of("Authorization", "Bearer header-secret-value"),
                    "{\"password\":\"body-secret-value\"}", 200, Map.of(), "resp");
            f.writer.writeModelCall("run-rf", "trace-rf", OCCURRED, "prompt-secret-value", null, null, rawHttp);
            assertEquals(1.0, f.count(AgentRunTraceMetrics.COUNTER_WRITE_FAILURE, "queue_full", "MULTI"));
            String metricsText = String.join("\n", metricsLogs.messages());
            assertTrue(metricsText.contains("event=WRITE_FAILURE reason=queue_full contentType=MULTI"));
            for (String secret : List.of("url-secret-value", "header-secret-value", "body-secret-value",
                    "prompt-secret-value")) {
                assertFalse(metricsText.contains(secret));
            }
        }
    }

    // ==================== 辅助类与工具方法 ====================

    private AgentRunTraceSettings.Snapshot defaultSnapshot() {
        return new AgentRunTraceSettings.Snapshot(180, false, 0, 1_572_864, 100_000, true);
    }

    private Fixture fixture() {
        return fixture(w -> { }, null, 1);
    }

    private Fixture fixture(Consumer<AgentRunTraceProperties.Writer> customizer,
                            AgentRunTraceDetailWriter.ContentMasker masker,
                            int writerThreads) {
        Fixture fixture = new Fixture(customizer, masker, writerThreads, defaultSnapshot());
        fixtures.add(fixture);
        return fixture;
    }

    private static int countLogsContaining(LogCapture capture, String keyword) {
        int count = 0;
        for (String message : capture.messages()) {
            if (message != null && message.contains(keyword)) {
                count++;
            }
        }
        return count;
    }

    private static boolean hasNoLoneSurrogate(String text) {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (Character.isHighSurrogate(c)) {
                if (i + 1 >= text.length() || !Character.isLowSurrogate(text.charAt(i + 1))) {
                    return false;
                }
                i++;
            } else if (Character.isLowSurrogate(c)) {
                return false;
            }
        }
        return true;
    }

    @FunctionalInterface
    private interface InsertHandler {
        int handle(List<AgentRunTraceDetail> rows) throws Exception;
    }

    /** 测试夹具：可控时钟、替身 Mapper / 配置 / 序号分配器、指标注册表与写入服务。 */
    private static final class Fixture {
        final AgentRunTraceDetailMapper mapper = mock(AgentRunTraceDetailMapper.class);
        final AgentRunTraceSettings settings = mock(AgentRunTraceSettings.class);
        final AgentRunTraceCallSeqAllocator allocator = mock(AgentRunTraceCallSeqAllocator.class);
        final SimpleMeterRegistry registry = new SimpleMeterRegistry();
        final FakeClock clock = new FakeClock(1_700_000_000_000L);
        final TrackingTransactionManager tx = new TrackingTransactionManager();
        final AgentRunTraceProperties properties = new AgentRunTraceProperties();
        final List<AgentRunTraceDetail> written = Collections.synchronizedList(new ArrayList<>());
        final List<List<AgentRunTraceDetail>> insertAttempts = Collections.synchronizedList(new ArrayList<>());
        final List<String> insertThreads = Collections.synchronizedList(new ArrayList<>());
        final List<String> allocatorRuns = Collections.synchronizedList(new ArrayList<>());
        final List<String> allocatorThreads = Collections.synchronizedList(new ArrayList<>());
        final AtomicLong seqCounter = new AtomicLong(1000L);
        final AgentRunTraceMetrics metrics;
        final AgentRunTraceDetailWriter writer;
        volatile AgentRunTraceSettings.Snapshot snapshot;
        volatile List<String> platformKeys = List.of();
        volatile InsertHandler insertHandler;
        final AtomicInteger maskerCalls = new AtomicInteger();

        Fixture(Consumer<AgentRunTraceProperties.Writer> customizer,
                AgentRunTraceDetailWriter.ContentMasker masker,
                int writerThreads,
                AgentRunTraceSettings.Snapshot snapshot) {
            this.snapshot = snapshot;
            properties.getWriter().setShutdownAwaitSeconds(0);
            customizer.accept(properties.getWriter());
            insertHandler = rows -> {
                written.addAll(rows);
                return rows.size();
            };
            doAnswer(invocation -> {
                @SuppressWarnings("unchecked")
                List<AgentRunTraceDetail> rows = new ArrayList<>((List<AgentRunTraceDetail>) invocation.getArgument(0));
                insertAttempts.add(rows);
                insertThreads.add(Thread.currentThread().getName());
                return insertHandler.handle(rows);
            }).when(mapper).insertIgnoreBatch(anyList());
            when(settings.snapshot()).thenAnswer(invocation -> this.snapshot);
            when(settings.platformModelApiKeys()).thenAnswer(invocation -> platformKeys);
            when(allocator.next(anyString())).thenAnswer(invocation -> {
                allocatorRuns.add(invocation.getArgument(0));
                allocatorThreads.add(Thread.currentThread().getName());
                return seqCounter.incrementAndGet();
            });
            this.metrics = new AgentRunTraceMetrics(registry, clock::getAsLong, 60_000L, 1000);
            AgentRunTraceDetailWriter.ContentMasker effectiveMasker = masker == null
                    ? AgentRunTraceCredentialMasker::maskWithResult : masker;
            AgentRunTraceDetailWriter.ContentMasker counting = (contentType, content, keys) -> {
                maskerCalls.incrementAndGet();
                return effectiveMasker.mask(contentType, content, keys);
            };
            this.writer = new AgentRunTraceDetailWriter(mapper, settings, properties, allocator, metrics, tx,
                    counting, clock::getAsLong, writerThreads);
        }

        void setInsertHandler(InsertHandler handler) {
            this.insertHandler = handler;
        }

        double count(String name, String reason, String contentType) {
            Counter counter = registry.find(name)
                    .tag(AgentRunTraceMetrics.TAG_REASON, reason)
                    .tag(AgentRunTraceMetrics.TAG_CONTENT_TYPE, contentType)
                    .counter();
            return counter == null ? 0.0 : counter.count();
        }

        double countTotal(String name) {
            double sum = 0.0;
            for (Counter counter : registry.find(name).counters()) {
                sum += counter.count();
            }
            return sum;
        }

        List<AgentRunTraceContentType> writtenTypes() {
            List<AgentRunTraceContentType> types = new ArrayList<>();
            for (AgentRunTraceDetail row : written) {
                types.add(AgentRunTraceContentType.fromCode(row.getContentType()));
            }
            return types;
        }

        AgentRunTraceDetail writtenByType(AgentRunTraceContentType type) {
            for (AgentRunTraceDetail row : written) {
                if (type.code().equals(row.getContentType())) {
                    return row;
                }
            }
            throw new AssertionError("没有找到内容类型 " + type + " 的行，已写入：" + writtenTypes());
        }

        void close() {
            try {
                writer.shutdown();
            } finally {
                registry.close();
            }
        }
    }

    /** 记录每次脱敏调用的参数与线程名，默认委托真实脱敏器。 */
    private static final class RecordingMasker implements AgentRunTraceDetailWriter.ContentMasker {
        record Call(String contentType, String content, List<String> knownSecretValues, String threadName) {
        }

        private final AgentRunTraceDetailWriter.ContentMasker delegate;
        final List<Call> calls = new CopyOnWriteArrayList<>();

        RecordingMasker() {
            this(AgentRunTraceCredentialMasker::maskWithResult);
        }

        RecordingMasker(AgentRunTraceDetailWriter.ContentMasker delegate) {
            this.delegate = delegate;
        }

        @Override
        public AgentRunTraceCredentialMasker.MaskResult mask(String contentType,
                                                             String content,
                                                             Collection<String> knownSecretValues) {
            calls.add(new Call(contentType, content, List.copyOf(knownSecretValues),
                    Thread.currentThread().getName()));
            return delegate.mask(contentType, content, knownSecretValues);
        }

        List<Call> callsFor(String contentType) {
            List<Call> out = new ArrayList<>();
            for (Call call : calls) {
                if (contentType.equals(call.contentType())) {
                    out.add(call);
                }
            }
            return out;
        }

        Call callFor(String contentType) {
            List<Call> matched = callsFor(contentType);
            return matched.isEmpty() ? null : matched.get(0);
        }
    }
}
