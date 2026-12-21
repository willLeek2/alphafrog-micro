package world.willfrog.agent.platform.service;

import java.util.ArrayDeque;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Deque;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.LongSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import world.willfrog.agent.platform.display.CredentialRedactor;

/**
 * 最终回答正文的逐字实时推送缓冲器。
 *
 * <p>只处理模型流式返回的正文增量（不含深度推理字段）。每次累积约 24 个字符，或距离上次发送
 * 约 100 毫秒时，把可安全脱敏的前缀合并成一帧 {@code ANSWER_DELTA}，经纯内存实时通道发给页面。
 * 结尾可能与后续字符拼成凭证的片段会留在缓冲里等下一块文字，结束时统一脱敏后强制冲刷剩余内容。
 * 本类不写数据库、不占用持久化事件序号。</p>
 */
public final class AnswerDeltaStream {

    public static final long FLUSH_INTERVAL_MS = 100L;
    public static final int FLUSH_CHAR_THRESHOLD = 24;
    public static final String EVENT_TYPE = "ANSWER_DELTA";

    private static final Logger DEFAULT_LOG = LoggerFactory.getLogger(AnswerDeltaStream.class);
    /** 固定四线程的定时冲刷池：单个流发布变慢时不会挡住其他运行的定时冲刷。 */
    private static final ScheduledExecutorService SHARED_TIMER = Executors.newScheduledThreadPool(4,
            new ThreadFactory() {
                private final AtomicInteger sequence = new AtomicInteger();

                @Override
                public Thread newThread(Runnable runnable) {
                    Thread thread = new Thread(runnable,
                            "answer-delta-flush-" + sequence.incrementAndGet());
                    thread.setDaemon(true);
                    return thread;
                }
            });

    @FunctionalInterface
    public interface LivePublisher {
        void publishLiveOnly(String runId, String eventType, Map<String, Object> payload);
    }

    private final Object lock = new Object();
    private final Object publishLock = new Object();
    private final Deque<Map<String, Object>> outbox = new ArrayDeque<>();
    private final String runId;
    private final String llmCallId;
    private final String phase;
    private final String stage;
    private final LivePublisher publisher;
    private final long flushIntervalMs;
    private final int flushCharThreshold;
    private final Logger log;
    private final LongSupplier clock;
    private final ScheduledExecutorService scheduler;

    private final StringBuilder pending = new StringBuilder();
    private int contentChars = 0;
    private int chunkIndex = 0;
    private long lastFlushAtMillis;
    private boolean closed = false;
    private ScheduledFuture<?> timerFuture;

    public AnswerDeltaStream(String runId,
                             String llmCallId,
                             String phase,
                             String stage,
                             LivePublisher publisher) {
        this(runId, llmCallId, phase, stage, publisher,
                FLUSH_INTERVAL_MS, FLUSH_CHAR_THRESHOLD, DEFAULT_LOG,
                System::currentTimeMillis, SHARED_TIMER);
    }

    AnswerDeltaStream(String runId,
                      String llmCallId,
                      String phase,
                      String stage,
                      LivePublisher publisher,
                      long flushIntervalMs,
                      int flushCharThreshold,
                      Logger log) {
        this(runId, llmCallId, phase, stage, publisher,
                flushIntervalMs, flushCharThreshold, log,
                System::currentTimeMillis, SHARED_TIMER);
    }

    /**
     * 可注入时钟与调度器的完整构造器：生产走系统时钟与共享守护定时器，单测可手动推进时钟、
     * 控制定时线程与模型读取线程的交错顺序。
     */
    AnswerDeltaStream(String runId,
                      String llmCallId,
                      String phase,
                      String stage,
                      LivePublisher publisher,
                      long flushIntervalMs,
                      int flushCharThreshold,
                      Logger log,
                      LongSupplier clock,
                      ScheduledExecutorService scheduler) {
        this.runId = runId;
        this.llmCallId = llmCallId;
        this.phase = phase == null || phase.isBlank() ? "summarizing" : phase;
        this.stage = stage == null || stage.isBlank() ? "final_answer" : stage;
        this.publisher = publisher;
        this.flushIntervalMs = Math.max(1L, flushIntervalMs);
        this.flushCharThreshold = Math.max(1, flushCharThreshold);
        this.log = log == null ? DEFAULT_LOG : log;
        this.clock = clock == null ? System::currentTimeMillis : clock;
        this.scheduler = scheduler;
        this.lastFlushAtMillis = this.clock.getAsLong();
        if (scheduler != null) {
            this.timerFuture = scheduler.scheduleAtFixedRate(
                    this::flushDueOnTimer,
                    this.flushIntervalMs,
                    this.flushIntervalMs,
                    TimeUnit.MILLISECONDS);
        }
    }

    /** 接收一段正文增量（仅正文，不含 reasoning_content / reasoning）。 */
    public void accept(String delta) {
        if (delta == null || delta.isEmpty()) {
            return;
        }
        synchronized (lock) {
            if (closed) {
                return;
            }
            contentChars += delta.length();
            pending.append(delta);
            long now = clock.getAsLong();
            if (codePointCount(pending) >= flushCharThreshold
                    || now - lastFlushAtMillis >= flushIntervalMs) {
                flushLocked(now, false);
            }
        }
        drainOutbox();
    }

    /** 强制冲刷剩余缓冲并停止定时发送（用于流正常结束，包括空结束块）。 */
    public void finish() {
        close(true);
    }

    /**
     * 上游读流异常或中断时调用：同样冲刷缓冲，随后新的重试尝试会使用新的 llm_call_id
     * 和从 0 开始的 chunk_index，前端据此丢掉失败残片。
     */
    public void abort() {
        close(true);
    }

    private void close(boolean flushRemaining) {
        synchronized (lock) {
            if (closed) {
                return;
            }
            closed = true;
            cancelTimerLocked();
            if (flushRemaining) {
                flushLocked(clock.getAsLong(), true);
            }
        }
        drainOutbox();
    }

    /** 供定时器与测试显式触发的到期冲刷。 */
    void flushDue() {
        synchronized (lock) {
            if (closed) {
                return;
            }
            long now = clock.getAsLong();
            if (pending.length() > 0 && now - lastFlushAtMillis >= flushIntervalMs) {
                flushLocked(now, false);
            }
        }
        drainOutbox();
    }

    private void flushDueOnTimer() {
        try {
            flushDue();
        } catch (Exception e) {
            log.warn("[AnswerDeltaStream] timer flush failed: runId={}, error={}", runId, e.getMessage());
        }
    }

    private void flushLocked(long now, boolean finalFlush) {
        if (pending.length() == 0) {
            return;
        }
        String current = pending.toString();
        int cut = finalFlush ? current.length() : CredentialRedactor.safePrefixLength(current);
        if (cut <= 0) {
            lastFlushAtMillis = now;
            return;
        }
        String part = current.substring(0, cut);
        pending.delete(0, cut);
        lastFlushAtMillis = now;
        String scrubbed = finalFlush
                ? CredentialRedactor.scrubFinal(part)
                : CredentialRedactor.scrub(part);
        if (scrubbed == null || scrubbed.isEmpty()) {
            return;
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("llm_call_id", llmCallId);
        payload.put("chunk_index", chunkIndex++);
        payload.put("delta", scrubbed);
        payload.put("content_chars", contentChars);
        payload.put("phase", phase);
        payload.put("stage", stage);
        outbox.addLast(payload);
        // 如果结尾留住了可能不完整的凭证片段，后续定时器会继续检查剩余缓冲。
    }

    /**
     * 在状态锁之外按入队顺序发送已生成的帧。发布锁保证 chunk_index 与发送顺序一致；
     * 慢速的 Redis 发布不会占用状态锁，缓冲仍可由其他线程更新，但等待发布的调用线程会在发布锁上排队。
     */
    private void drainOutbox() {
        while (true) {
            Map<String, Object> payload;
            synchronized (publishLock) {
                synchronized (lock) {
                    payload = outbox.pollFirst();
                }
                if (payload == null) {
                    return;
                }
                try {
                    publisher.publishLiveOnly(runId, EVENT_TYPE, payload);
                } catch (Exception e) {
                    log.warn("[AnswerDeltaStream] live publish failed: runId={}, error={}",
                            runId, e.getMessage());
                }
            }
        }
    }

    private void cancelTimerLocked() {
        if (timerFuture != null) {
            timerFuture.cancel(false);
            timerFuture = null;
        }
    }

    private static int codePointCount(CharSequence text) {
        return Character.codePointCount(text, 0, text.length());
    }
}
