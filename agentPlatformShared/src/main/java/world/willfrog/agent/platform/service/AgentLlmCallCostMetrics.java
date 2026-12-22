package world.willfrog.agent.platform.service;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.atomic.LongAdder;

/**
 * 模型调用成本写入与清理的计数，以及固定前缀 {@code AF_LLM_CALL_COST} 结构化日志。
 *
 * <p>标签只使用固定低基数字段 {@code reason}。公开方法吞掉内部异常，不向调用方抛出。</p>
 */
@Component
public class AgentLlmCallCostMetrics {

    public static final String LOGGER_NAME = "AgentLlmCallCostMetrics";
    public static final String LOG_PREFIX = "AF_LLM_CALL_COST";

    public static final String COUNTER_WRITE_FAILURE = "alphafrog.agent.llm_call_cost.write.failure.total";
    public static final String COUNTER_UNPRICED = "alphafrog.agent.llm_call_cost.unpriced.total";
    public static final String COUNTER_TOKENS_MISSING = "alphafrog.agent.llm_call_cost.tokens_missing.total";
    public static final String COUNTER_DUPLICATE = "alphafrog.agent.llm_call_cost.duplicate.total";
    public static final String COUNTER_REQUEST_CONFLICT = "alphafrog.agent.llm_call_cost.request_conflict.total";
    public static final String COUNTER_CONTENT_CONFLICT = "alphafrog.agent.llm_call_cost.content_conflict.total";
    public static final String COUNTER_CLEANUP_FAILURE = "alphafrog.agent.llm_call_cost.cleanup.failure.total";

    public static final String TAG_REASON = "reason";

    private static final Logger STRUCTURED_LOG = LoggerFactory.getLogger(LOGGER_NAME);

    private final MeterRegistry meterRegistry;
    private final ConcurrentMap<String, Counter> counterCache = new ConcurrentHashMap<>();
    private final LongAdder writeFailureCount = new LongAdder();
    private final LongAdder unpricedCount = new LongAdder();
    private final LongAdder tokensMissingCount = new LongAdder();
    private final LongAdder duplicateCount = new LongAdder();
    private final LongAdder requestConflictCount = new LongAdder();
    private final LongAdder contentConflictCount = new LongAdder();
    private final LongAdder cleanupFailureCount = new LongAdder();

    @Autowired
    public AgentLlmCallCostMetrics(ObjectProvider<MeterRegistry> registryProvider) {
        this(registryProvider == null ? null : registryProvider.getIfAvailable());
    }

    public AgentLlmCallCostMetrics(MeterRegistry meterRegistry) {
        this.meterRegistry = meterRegistry;
    }

    public void recordWriteFailure(String reason) {
        record(Event.WRITE_FAILURE, reason);
    }

    public void recordUnpriced(String reason) {
        record(Event.UNPRICED, reason);
    }

    public void recordTokensMissing(String reason) {
        record(Event.TOKENS_MISSING, reason);
    }

    public void recordDuplicate(String reason) {
        record(Event.DUPLICATE, reason);
    }

    public void recordRequestConflict(String reason) {
        record(Event.REQUEST_CONFLICT, reason);
    }

    public void recordContentConflict(String reason) {
        record(Event.CONTENT_CONFLICT, reason);
    }

    public void recordCleanupFailure(String reason) {
        record(Event.CLEANUP_FAILURE, reason);
    }

    public MetricsSnapshot snapshot() {
        return new MetricsSnapshot(
                writeFailureCount.sum(),
                unpricedCount.sum(),
                tokensMissingCount.sum(),
                duplicateCount.sum(),
                requestConflictCount.sum(),
                contentConflictCount.sum(),
                cleanupFailureCount.sum());
    }

    private void record(Event event, String reason) {
        try {
            incrementLocal(event);
            String safeReason = reason == null || reason.isBlank() ? "other" : reason;
            incrementCounter(event.counterName, safeReason);
            STRUCTURED_LOG.info("{} event={} reason={}", LOG_PREFIX, event.name(), safeReason);
        } catch (Throwable ignored) {
            // 指标与日志不向调用方抛出。
        }
    }

    private void incrementLocal(Event event) {
        switch (event) {
            case WRITE_FAILURE -> writeFailureCount.increment();
            case UNPRICED -> unpricedCount.increment();
            case TOKENS_MISSING -> tokensMissingCount.increment();
            case DUPLICATE -> duplicateCount.increment();
            case REQUEST_CONFLICT -> requestConflictCount.increment();
            case CONTENT_CONFLICT -> contentConflictCount.increment();
            case CLEANUP_FAILURE -> cleanupFailureCount.increment();
        }
    }

    private void incrementCounter(String counterName, String reason) {
        MeterRegistry registry = meterRegistry;
        if (registry == null) {
            return;
        }
        try {
            String key = counterName + '|' + reason;
            counterCache.computeIfAbsent(key, ignored -> Counter.builder(counterName)
                            .tag(TAG_REASON, reason)
                            .register(registry))
                    .increment();
        } catch (RuntimeException ignored) {
            // 注册中心异常不影响本地累计。
        }
    }

    public record MetricsSnapshot(long writeFailures,
                                  long unpriced,
                                  long tokensMissing,
                                  long duplicates,
                                  long requestConflicts,
                                  long contentConflicts,
                                  long cleanupFailures) {
    }

    private enum Event {
        WRITE_FAILURE(COUNTER_WRITE_FAILURE),
        UNPRICED(COUNTER_UNPRICED),
        TOKENS_MISSING(COUNTER_TOKENS_MISSING),
        DUPLICATE(COUNTER_DUPLICATE),
        REQUEST_CONFLICT(COUNTER_REQUEST_CONFLICT),
        CONTENT_CONFLICT(COUNTER_CONTENT_CONFLICT),
        CLEANUP_FAILURE(COUNTER_CLEANUP_FAILURE);

        private final String counterName;

        Event(String counterName) {
            this.counterName = counterName;
        }
    }
}
