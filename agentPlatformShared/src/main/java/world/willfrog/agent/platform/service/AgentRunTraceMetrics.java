package world.willfrog.agent.platform.service;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.LongAdder;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;

/**
 * 运行轨迹长期留存的写入指标与固定前缀结构化日志。
 *
 * <p>本组件提供四个必需计数：</p>
 * <ul>
 *   <li>{@code alphafrog.agent.run_trace.write.failure.total}：写入失败（含入口队列满、脱敏失败、
 *       准备失败、数据库写入失败等）</li>
 *   <li>{@code alphafrog.agent.run_trace.write.retry.total}：补写尝试次数（每次真正提交到写入线程
 *       并执行补写尝试时计一次）</li>
 *   <li>{@code alphafrog.agent.run_trace.backfill.success.total}：补写成功</li>
 *   <li>{@code alphafrog.agent.run_trace.backfill.failure.total}：补写失败（待写队列满丢弃新负载、
 *       负载超过保留窗口被移除、补写再次写入数据库失败）</li>
 * </ul>
 *
 * <p>另外提供一个低基数的工具输出降级计数 {@code alphafrog.agent.run_trace.tool_output.degraded.total}：
 * 压缩工具输出按 {@code rawRef} 读取原文失败、只能保存压缩信封时计一次，不影响写入成功计数。</p>
 *
 * <p>标签只使用固定低基数字段：{@code reason}（如 {@code queue_full}、{@code db_error}、
 * {@code mask_failed}、{@code expired} 等固定短码，非法取值归一成 {@code other}）与
 * {@code content_type}（六类内容类型之一，多类型合并时 {@code MULTI}，未知 {@code UNKNOWN}）；
 * 绝不把 {@code runId}、{@code traceId}、用户编号等高基数值放进标签。</p>
 *
 * <p>由于生产与测试环境都没有指标导出后端，本组件同时向固定名为 {@code AgentRunTraceMetrics}
 * 的日志器输出固定前缀的结构化日志，作为可检索证据：</p>
 * <pre>
 * AF_TRAJECTORY_WRITE event=WRITE_FAILURE reason=db_error contentType=MULTI bytes=2048 durationMs=13
 * AF_TRAJECTORY_WRITE event=WRITE_RETRY reason=db_error contentType=TOOL_OUTPUT bytes=512 durationMs=60000
 * AF_TRAJECTORY_WRITE event=BACKFILL_SUCCESS reason=ok contentType=TOOL_OUTPUT bytes=512 durationMs=8
 * AF_TRAJECTORY_WRITE event=BACKFILL_FAILURE reason=expired contentType=RAW_HTTP bytes=4096 durationMs=7200000
 * AF_TRAJECTORY_WRITE event=WRITE_DEGRADED reason=raw_read_failed contentType=TOOL_OUTPUT bytes=512 durationMs=3
 * </pre>
 *
 * <p>日志按事件与原因限频率（默认每 60 秒最多 10 条），计数不受频率限制影响。日志只输出上述固定
 * 字段，绝不输出内容原文、请求头、密钥值或异常消息。</p>
 *
 * <p>本类所有公开方法都吞掉内部异常，绝不向调用方抛出，避免指标或日志问题翻转一次成功调用。</p>
 *
 * <p>除 Micrometer 计数外，本类始终在进程内用线程安全累加器维护四个必需计数的本地累计值，
 * 通过 {@link #snapshot()} 提供给清理任务等读取；即使没有 {@link MeterRegistry} 或注册中心
 * 异常，本地累计值仍会正常递增。</p>
 */
@Component
public class AgentRunTraceMetrics {

    /** 固定 logger 名，便于运维按 logger 名或固定前缀检索。 */
    public static final String LOGGER_NAME = "AgentRunTraceMetrics";
    /** 结构化日志固定前缀。 */
    public static final String LOG_PREFIX = "AF_TRAJECTORY_WRITE";

    /** 写入失败计数。 */
    public static final String COUNTER_WRITE_FAILURE = "alphafrog.agent.run_trace.write.failure.total";
    /** 补写尝试计数。 */
    public static final String COUNTER_WRITE_RETRY = "alphafrog.agent.run_trace.write.retry.total";
    /** 补写成功计数。 */
    public static final String COUNTER_BACKFILL_SUCCESS = "alphafrog.agent.run_trace.backfill.success.total";
    /** 补写失败计数。 */
    public static final String COUNTER_BACKFILL_FAILURE = "alphafrog.agent.run_trace.backfill.failure.total";
    /** 工具输出降级保存计数（读取 rawRef 原文失败时使用）。 */
    public static final String COUNTER_TOOL_OUTPUT_DEGRADED =
            "alphafrog.agent.run_trace.tool_output.degraded.total";

    /** 低基数标签名。 */
    public static final String TAG_REASON = "reason";
    /** 低基数内容类型标签名。 */
    public static final String TAG_CONTENT_TYPE = "content_type";

    /** 多类内容合并在一笔写入里时的固定标签值。 */
    public static final String CONTENT_TYPE_MULTI = "MULTI";
    /** 未知内容类型时的固定标签值。 */
    public static final String CONTENT_TYPE_UNKNOWN = "UNKNOWN";

    /** 日志限频率默认窗口（毫秒）。 */
    static final long DEFAULT_LOG_WINDOW_MILLIS = 60_000L;
    /** 日志限频率默认每窗口最大条数。 */
    static final int DEFAULT_MAX_LOGS_PER_WINDOW = 10;

    private static final Logger STRUCTURED_LOG = LoggerFactory.getLogger(LOGGER_NAME);
    private static final Pattern REASON_PATTERN = Pattern.compile("[a-z0-9_]{1,32}");
    private static final Set<String> KNOWN_CONTENT_TYPES = Set.of(
            "PROMPT", "REASONING", "MODEL_OUTPUT", "TOOL_PARAMS", "TOOL_OUTPUT", "RAW_HTTP",
            CONTENT_TYPE_MULTI, CONTENT_TYPE_UNKNOWN);

    private final MeterRegistry meterRegistry;
    private final LongSupplier clockMillis;
    private final long logWindowMillis;
    private final int maxLogsPerWindow;
    private final ConcurrentMap<String, Counter> counterCache = new ConcurrentHashMap<>();
    private final ConcurrentMap<String, LogWindowState> logWindows = new ConcurrentHashMap<>();

    /** 四个必需计数的进程内累计值，不依赖 MeterRegistry，供清理汇总日志读取。 */
    private final LongAdder writeFailureCount = new LongAdder();
    private final LongAdder writeRetryCount = new LongAdder();
    private final LongAdder backfillSuccessCount = new LongAdder();
    private final LongAdder backfillFailureCount = new LongAdder();

    /**
     * Spring 注入构造：{@link MeterRegistry} 可缺失，缺失时只输出结构化日志、不注册计数。
     */
    @Autowired
    public AgentRunTraceMetrics(ObjectProvider<MeterRegistry> registryProvider) {
        this(registryProvider == null ? null : registryProvider.getIfAvailable(),
                System::currentTimeMillis, DEFAULT_LOG_WINDOW_MILLIS, DEFAULT_MAX_LOGS_PER_WINDOW);
    }

    /**
     * 直接传入 {@link MeterRegistry} 的构造，供单元测试与手动装配使用；可为 null。
     */
    public AgentRunTraceMetrics(MeterRegistry meterRegistry) {
        this(meterRegistry, System::currentTimeMillis, DEFAULT_LOG_WINDOW_MILLIS, DEFAULT_MAX_LOGS_PER_WINDOW);
    }

    /**
     * 测试用构造：可注入时钟与日志限频率窗口。
     */
    AgentRunTraceMetrics(MeterRegistry meterRegistry, LongSupplier clockMillis,
                         long logWindowMillis, int maxLogsPerWindow) {
        this.meterRegistry = meterRegistry;
        this.clockMillis = clockMillis == null ? System::currentTimeMillis : clockMillis;
        this.logWindowMillis = Math.max(1L, logWindowMillis);
        this.maxLogsPerWindow = Math.max(0, maxLogsPerWindow);
    }

    /** 记一次写入失败（入口队列满、脱敏失败、准备失败、数据库写入失败等）。 */
    public void recordWriteFailure(String reason, String contentType, long bytes, long durationMs) {
        record(Event.WRITE_FAILURE, reason, contentType, bytes, durationMs);
    }

    /** 记一次补写尝试（每次补写任务在写入线程真正开始执行时调用）。 */
    public void recordWriteRetry(String reason, String contentType, long bytes, long durationMs) {
        record(Event.WRITE_RETRY, reason, contentType, bytes, durationMs);
    }

    /** 记一次补写成功。 */
    public void recordBackfillSuccess(String reason, String contentType, long bytes, long durationMs) {
        record(Event.BACKFILL_SUCCESS, reason, contentType, bytes, durationMs);
    }

    /** 记一次补写失败（待写队列满丢弃新负载、超过保留窗口被移除、补写再次写入数据库失败）。 */
    public void recordBackfillFailure(String reason, String contentType, long bytes, long durationMs) {
        record(Event.BACKFILL_FAILURE, reason, contentType, bytes, durationMs);
    }

    /**
     * 记一次工具输出降级保存：压缩信封对应的原文读取失败，只能保存信封本身。
     *
     * @param reason      固定原因码，例如 {@code raw_read_failed}、{@code raw_ref_missing}
     * @param bytes       保存的压缩信封字节数
     * @param durationMs  读取原文耗时（毫秒）
     */
    public void recordToolOutputDegraded(String reason, long bytes, long durationMs) {
        record(Event.WRITE_DEGRADED, reason, "TOOL_OUTPUT", bytes, durationMs);
    }

    /**
     * 返回当前进程内累计计数快照，读取不依赖 {@link MeterRegistry}、不重置累计值。
     *
     * <p>字段对应关系：{@code writeFailures} 是写入失败累计，{@code writeRetries} 是补写尝试累计，
     * {@code backfillSuccesses} 是补写成功累计，{@code backfillFailures} 是补写失败累计。
     * 清理任务把它们写入汇总日志的 {@code writeFailures}、{@code retries}、{@code retrySuccess}、
     * {@code retryFailure} 四个字段。</p>
     */
    public MetricsSnapshot snapshot() {
        return new MetricsSnapshot(
                writeFailureCount.sum(),
                writeRetryCount.sum(),
                backfillSuccessCount.sum(),
                backfillFailureCount.sum());
    }

    private void record(Event event, String reason, String contentType, long bytes, long durationMs) {
        try {
            // 先维护本地累计值：后续注册中心或日志步骤即使异常，必需计数的本地累计也不丢。
            incrementLocalCount(event);
            String safeReason = normalizeReason(reason);
            String safeContentType = normalizeContentType(contentType);
            long safeBytes = Math.max(0L, bytes);
            long safeDurationMs = Math.max(0L, durationMs);
            incrementCounter(event.counterName, safeReason, safeContentType);
            if (allowLog(event, safeReason)) {
                String line = LOG_PREFIX
                        + " event=" + event.name()
                        + " reason=" + safeReason
                        + " contentType=" + safeContentType
                        + " bytes=" + safeBytes
                        + " durationMs=" + safeDurationMs;
                logLine(event, line);
            }
        } catch (Throwable ignored) {
            // 指标与日志永远不向调用方抛出，避免影响写入主路径。
        }
    }

    private void incrementLocalCount(Event event) {
        switch (event) {
            case WRITE_FAILURE -> writeFailureCount.increment();
            case WRITE_RETRY -> writeRetryCount.increment();
            case BACKFILL_SUCCESS -> backfillSuccessCount.increment();
            case BACKFILL_FAILURE -> backfillFailureCount.increment();
            case WRITE_DEGRADED -> {
                // 降级计数不属于四个必需写入计数，不计入快照。
            }
        }
    }

    private void incrementCounter(String counterName, String reason, String contentType) {
        MeterRegistry registry = meterRegistry;
        if (registry == null) {
            return;
        }
        try {
            String key = counterName + '|' + reason + '|' + contentType;
            Counter counter = counterCache.computeIfAbsent(key, ignored -> Counter.builder(counterName)
                    .description("运行轨迹长期留存写入事件计数")
                    .tag(TAG_REASON, reason)
                    .tag(TAG_CONTENT_TYPE, contentType)
                    .register(registry));
            counter.increment();
        } catch (Throwable ignored) {
            // 注册中心异常（例如重复注册/关闭）不影响主路径。
        }
    }

    private boolean allowLog(Event event, String reason) {
        if (maxLogsPerWindow <= 0) {
            return false;
        }
        long now = clockMillis.getAsLong();
        long window = Math.floorDiv(now, logWindowMillis);
        String key = event.name() + '|' + reason;
        LogWindowState state = logWindows.computeIfAbsent(key, ignored -> new LogWindowState());
        synchronized (state) {
            if (state.window != window) {
                state.window = window;
                state.count = 0;
            }
            if (state.count >= maxLogsPerWindow) {
                return false;
            }
            state.count++;
            return true;
        }
    }

    private void logLine(Event event, String line) {
        switch (event) {
            case WRITE_FAILURE, WRITE_RETRY, WRITE_DEGRADED -> STRUCTURED_LOG.warn(line);
            case BACKFILL_FAILURE -> STRUCTURED_LOG.error(line);
            case BACKFILL_SUCCESS -> STRUCTURED_LOG.info(line);
        }
    }

    /** 原因码白名单化：只保留小写字母、数字、下划线且长度不超过 32，其余归一成 {@code other}。 */
    static String normalizeReason(String raw) {
        if (raw == null) {
            return "unknown";
        }
        String lower = raw.trim().toLowerCase(Locale.ROOT);
        return REASON_PATTERN.matcher(lower).matches() ? lower : "other";
    }

    /** 内容类型归一：仅允许六类英文短码与 MULTI/UNKNOWN，未知值归一成 UNKNOWN。 */
    static String normalizeContentType(String raw) {
        if (raw == null) {
            return CONTENT_TYPE_UNKNOWN;
        }
        String upper = raw.trim().toUpperCase(Locale.ROOT);
        return KNOWN_CONTENT_TYPES.contains(upper) ? upper : CONTENT_TYPE_UNKNOWN;
    }

    private enum Event {
        WRITE_FAILURE(COUNTER_WRITE_FAILURE),
        WRITE_RETRY(COUNTER_WRITE_RETRY),
        BACKFILL_SUCCESS(COUNTER_BACKFILL_SUCCESS),
        BACKFILL_FAILURE(COUNTER_BACKFILL_FAILURE),
        WRITE_DEGRADED(COUNTER_TOOL_OUTPUT_DEGRADED);

        private final String counterName;

        Event(String counterName) {
            this.counterName = counterName;
        }
    }

    private static final class LogWindowState {
        long window = Long.MIN_VALUE;
        int count;
    }

    /**
     * 四个必需写入计数的进程内累计快照。
     *
     * @param writeFailures     写入失败累计（{@code alphafrog.agent.run_trace.write.failure.total}）
     * @param writeRetries      补写尝试累计（{@code alphafrog.agent.run_trace.write.retry.total}）
     * @param backfillSuccesses 补写成功累计（{@code alphafrog.agent.run_trace.backfill.success.total}）
     * @param backfillFailures  补写失败累计（{@code alphafrog.agent.run_trace.backfill.failure.total}）
     */
    public record MetricsSnapshot(long writeFailures,
                                  long writeRetries,
                                  long backfillSuccesses,
                                  long backfillFailures) {
        /** 全零快照，供没有累计值的历史读取方使用。 */
        public static final MetricsSnapshot ZERO = new MetricsSnapshot(0L, 0L, 0L, 0L);
    }
}
