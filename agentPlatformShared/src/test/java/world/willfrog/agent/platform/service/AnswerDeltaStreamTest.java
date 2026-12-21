package world.willfrog.agent.platform.service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AnswerDeltaStreamTest {

    private static List<Map<String, Object>> collect(long intervalMs,
                                                     int threshold,
                                                     AtomicLong clock,
                                                     ScheduledExecutorService scheduler,
                                                     java.util.function.Consumer<AnswerDeltaStream> driver) {
        List<Map<String, Object>> frames = new CopyOnWriteArrayList<>();
        AnswerDeltaStream stream = new AnswerDeltaStream(
                "run-1", "call-1", "summarizing", "final_answer",
                (runId, eventType, payload) -> {
                    assertEquals("run-1", runId);
                    assertEquals("ANSWER_DELTA", eventType);
                    frames.add(payload);
                },
                intervalMs, threshold, LoggerFactory.getLogger(AnswerDeltaStreamTest.class),
                clock == null ? System::currentTimeMillis : clock::get,
                scheduler);
        driver.accept(stream);
        return frames;
    }

    private static String concatDeltas(List<Map<String, Object>> frames) {
        StringBuilder builder = new StringBuilder();
        for (Map<String, Object> frame : frames) {
            builder.append(frame.get("delta"));
        }
        return builder.toString();
    }

    @Test
    void accept_mergesUntilCharThresholdAndKeepsFormattingUntrimmed() {
        AtomicLong clock = new AtomicLong(1000);
        List<Map<String, Object>> frames = collect(100, 24, clock, null, stream -> {
            stream.accept("  第一行\n\n");
            stream.accept("第二行  " + "abcdefghijkl");
            stream.finish();
        });
        assertFalse(frames.isEmpty());
        assertEquals("  第一行\n\n第二行  abcdefghijkl", concatDeltas(frames));
        Map<String, Object> first = frames.get(0);
        assertEquals("call-1", first.get("llm_call_id"));
        assertEquals(0, first.get("chunk_index"));
        assertEquals("summarizing", first.get("phase"));
        assertEquals("final_answer", first.get("stage"));
        assertEquals(("  第一行\n\n" + "第二行  abcdefghijkl").length(), first.get("content_chars"));
    }

    @Test
    void flushDue_emitsAfterIntervalAndKeepsChunkIndexMonotonic() {
        AtomicLong clock = new AtomicLong(0);
        List<Map<String, Object>> frames = collect(100, 100, clock, null, stream -> {
            stream.accept("甲乙丙");
            clock.set(100);
            stream.flushDue();
            stream.accept("丁戊己");
            clock.set(200);
            stream.flushDue();
            stream.finish();
        });
        assertEquals(2, frames.size());
        assertEquals("甲乙丙", frames.get(0).get("delta"));
        assertEquals(0, frames.get(0).get("chunk_index"));
        assertEquals(3, frames.get(0).get("content_chars"));
        assertEquals("丁戊己", frames.get(1).get("delta"));
        assertEquals(1, frames.get(1).get("chunk_index"));
        assertEquals(6, frames.get(1).get("content_chars"));
    }

    @Test
    void crossFrameCredentialIsHeldThenRedactedNeverLeaked() {
        AtomicLong clock = new AtomicLong(0);
        List<Map<String, Object>> frames = collect(100, 10, clock, null, stream -> {
            stream.accept("答案：Bearer test-sec");
            stream.accept("ret-token-123456 结束");
            stream.finish();
        });
        String all = concatDeltas(frames);
        assertTrue(all.contains("答案："));
        assertTrue(all.contains("Bearer ***REDACTED***"));
        assertFalse(all.contains("test-sec"));
        assertFalse(all.contains("test-secret"));
    }

    @Test
    void finish_masksUnclosedCredentialAndFlushesTail() {
        AtomicLong clock = new AtomicLong(0);
        List<Map<String, Object>> frames = collect(100, 1000, clock, null, stream -> {
            stream.accept("前缀 token=\"abc def");
            stream.finish();
        });
        assertEquals(1, frames.size());
        String delta = String.valueOf(frames.get(0).get("delta"));
        assertFalse(delta.contains("abc def"));
        assertTrue(delta.contains("***REDACTED***"));
    }

    @Test
    void abort_flushesRemainingBufferAndStopsFurtherInput() {
        AtomicLong clock = new AtomicLong(0);
        List<Map<String, Object>> frames = collect(100, 1000, clock, null, stream -> {
            stream.accept("中断前文字");
            stream.abort();
            stream.accept("中断后文字");
        });
        assertEquals(1, frames.size());
        assertEquals("中断前文字", frames.get(0).get("delta"));
    }

    @Test
    void contentCharsCountsRawCharsBeforeRedaction() {
        AtomicLong clock = new AtomicLong(0);
        String raw = "Bearer test-secret-token-123456";
        List<Map<String, Object>> frames = collect(100, 1000, clock, null, stream -> {
            stream.accept(raw);
            stream.finish();
        });
        assertEquals(1, frames.size());
        assertEquals(raw.length(), frames.get(0).get("content_chars"));
        assertTrue(raw.length() > String.valueOf(frames.get(0).get("delta")).length());
    }

    @Test
    void retryUsesNewCallIdAndResetsChunkIndex() {
        List<Map<String, Object>> first = collect(100, 1000, new AtomicLong(0), null, stream -> {
            stream.accept("失败残片");
            stream.abort();
        });
        List<Map<String, Object>> second = collect(100, 1000, new AtomicLong(0), null, stream -> {
            stream.accept("重新生成");
            stream.finish();
        });
        assertEquals("call-1", first.get(0).get("llm_call_id"));
        assertEquals(0, first.get(0).get("chunk_index"));
        assertEquals("call-1", second.get(0).get("llm_call_id"));
        assertEquals(0, second.get(0).get("chunk_index"));
        // 模型层重试会传入带后缀的新编号；这里验证同一实例语义之外的编号隔离约定。
        List<Map<String, Object>> retried = new CopyOnWriteArrayList<>();
        AnswerDeltaStream stream = new AnswerDeltaStream("run-1", "call-1-a2",
                "summarizing", "final_answer", (r, t, p) -> retried.add(p),
                100, 1000, LoggerFactory.getLogger(AnswerDeltaStreamTest.class),
                () -> 0L, null);
        stream.accept("重新生成");
        stream.finish();
        assertEquals("call-1-a2", retried.get(0).get("llm_call_id"));
        assertEquals(0, retried.get(0).get("chunk_index"));
    }

    @Test
    void timerFlushesOnSharedSchedulerAndCancelsAfterFinish() throws Exception {
        ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
        try {
            List<Map<String, Object>> frames = new CopyOnWriteArrayList<>();
            CountDownLatch delivered = new CountDownLatch(1);
            AnswerDeltaStream stream = new AnswerDeltaStream(
                    "run-1", "call-timer", "summarizing", "final_answer",
                    (runId, eventType, payload) -> {
                        frames.add(payload);
                        delivered.countDown();
                    },
                    30, 1000, LoggerFactory.getLogger(AnswerDeltaStreamTest.class),
                    System::currentTimeMillis, scheduler);
            stream.accept("定时冲刷");
            assertTrue(delivered.await(2, TimeUnit.SECONDS), "timer flush should deliver frame");
            stream.finish();
            int afterFinish = frames.size();
            Thread.sleep(120);
            assertEquals(afterFinish, frames.size(), "timer must be cancelled after finish");
        } finally {
            scheduler.shutdownNow();
        }
    }

    @Test
    void concurrentWriterAndTimerKeepChunkIndexOrdered() throws Exception {
        ScheduledExecutorService scheduler = Executors.newScheduledThreadPool(2);
        try {
            List<Map<String, Object>> frames = new CopyOnWriteArrayList<>();
            AnswerDeltaStream stream = new AnswerDeltaStream(
                    "run-1", "call-concurrent", "summarizing", "final_answer",
                    (runId, eventType, payload) -> frames.add(payload),
                    5, 24, LoggerFactory.getLogger(AnswerDeltaStreamTest.class),
                    System::currentTimeMillis, scheduler);
            StringBuilder expected = new StringBuilder();
            for (int i = 0; i < 200; i++) {
                String chunk = "片段" + i + "内容";
                expected.append(chunk);
                stream.accept(chunk);
            }
            stream.finish();
            List<Map<String, Object>> snapshot = new ArrayList<>(frames);
            for (int i = 0; i < snapshot.size(); i++) {
                assertEquals(i, snapshot.get(i).get("chunk_index"), "chunk_index must be contiguous");
            }
            assertEquals(expected.toString(), concatDeltas(snapshot));
            assertTrue(snapshot.size() > 0);
            assertTrue(snapshot.stream().allMatch(f -> ((Number) f.get("content_chars")).intValue() <= expected.length()));
        } finally {
            scheduler.shutdownNow();
        }
    }
}
