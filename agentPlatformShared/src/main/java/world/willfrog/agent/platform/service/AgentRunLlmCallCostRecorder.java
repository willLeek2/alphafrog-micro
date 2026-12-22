package world.willfrog.agent.platform.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import world.willfrog.agent.platform.context.AgentContext;
import world.willfrog.agent.platform.entity.AgentLlmCallBillingStatus;
import world.willfrog.agent.platform.entity.AgentModelPrice;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.agent.platform.entity.AgentRunLlmCallCost;
import world.willfrog.agent.platform.mapper.AgentRunLlmCallCostMapper;
import world.willfrog.agent.platform.mapper.AgentRunMapper;

import java.math.BigDecimal;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpTimeoutException;
import java.net.SocketTimeoutException;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;

/**
 * 逻辑模型调用结束时写入一行成本明细。
 *
 * <p>按 {@code run_id} 查询运行表取得 {@code user_id}。计费状态互斥，判定顺序为
 * {@code TIMEOUT} &gt; {@code PROVIDER_ERROR} &gt; {@code TOKENS_MISSING} &gt; {@code UNPRICED}
 * &gt; {@code OK}。写库异常捕获后不打断模型回复。返回前调用
 * {@code AgentContext.setLastRecordedCostTraceId(traceId)}：成功、失败、超时、词元缺失、
 * 数据库插入失败、命中已有记录都要设置。</p>
 */
@Component
public class AgentRunLlmCallCostRecorder {

    static final String CURRENCY_USD = "USD";
    static final int ERROR_MESSAGE_MAX_CHARS = 1000;
    private static final Logger log = LoggerFactory.getLogger(AgentRunLlmCallCostRecorder.class);
    private static final String[] TIMEOUT_TEXT_MARKERS = {
            "httptimeoutexception",
            "httpconnecttimeoutexception",
            "sockettimeoutexception",
            "timeoutexception",
            "timed out",
            "timeout",
            "sse stream idle timeout"
    };

    private final AgentRunMapper runMapper;
    private final AgentRunLlmCallCostMapper costMapper;
    private final AgentModelPriceService priceService;
    private final AgentLlmCallCostMetrics metrics;
    private final Consumer<String> costTraceIdSink;

    @Autowired
    public AgentRunLlmCallCostRecorder(AgentRunMapper runMapper,
                                       AgentRunLlmCallCostMapper costMapper,
                                       AgentModelPriceService priceService,
                                       AgentLlmCallCostMetrics metrics) {
        this(runMapper, costMapper, priceService, metrics, AgentContext::setLastRecordedCostTraceId);
    }

    AgentRunLlmCallCostRecorder(AgentRunMapper runMapper,
                                AgentRunLlmCallCostMapper costMapper,
                                AgentModelPriceService priceService,
                                AgentLlmCallCostMetrics metrics,
                                Consumer<String> costTraceIdSink) {
        this.runMapper = Objects.requireNonNull(runMapper, "runMapper");
        this.costMapper = Objects.requireNonNull(costMapper, "costMapper");
        this.priceService = Objects.requireNonNull(priceService, "priceService");
        this.metrics = metrics;
        this.costTraceIdSink = costTraceIdSink == null
                ? AgentContext::setLastRecordedCostTraceId
                : costTraceIdSink;
    }

    /**
     * 写入一行成本明细。任何路径都在返回前设置 {@code lastRecordedCostTraceId}。
     */
    public AgentRunLlmCallCostRecordResult record(AgentRunLlmCallCostRecordRequest request) {
        String traceId = request == null ? null : request.getTraceId();
        try {
            return recordInternal(request);
        } catch (RuntimeException failure) {
            log.warn("AF_LLM_CALL_COST event=WRITE_FAILURE reason=unexpected error={}",
                    failure.getClass().getSimpleName(), failure);
            recordMetric(m -> m.recordWriteFailure("unexpected"));
            return AgentRunLlmCallCostRecordResult.skipped();
        } finally {
            markLastRecordedCostTraceId(traceId);
        }
    }

    private AgentRunLlmCallCostRecordResult recordInternal(AgentRunLlmCallCostRecordRequest request) {
        if (request == null) {
            log.warn("AF_LLM_CALL_COST event=SKIP reason=null_request");
            return AgentRunLlmCallCostRecordResult.skipped();
        }
        String runId = firstNonBlank(request.getRunId(), AgentContext.getRunId());
        String traceId = blankToNull(request.getTraceId());
        if (runId == null) {
            log.warn("AF_LLM_CALL_COST event=SKIP reason=missing_run_id traceId={}", traceId);
            return AgentRunLlmCallCostRecordResult.skipped();
        }
        if (traceId == null) {
            log.warn("AF_LLM_CALL_COST event=SKIP reason=missing_trace_id runId={}", runId);
            return AgentRunLlmCallCostRecordResult.skipped();
        }
        if (negativeTokens(request.getInputTokens())
                || negativeTokens(request.getOutputTokens())
                || negativeTokens(request.getCachedTokens())) {
            log.warn("AF_LLM_CALL_COST event=SKIP reason=negative_tokens runId={} traceId={}", runId, traceId);
            return AgentRunLlmCallCostRecordResult.skipped();
        }

        AgentRun run = runMapper.findById(runId);
        if (run == null || blankToNull(run.getUserId()) == null) {
            log.warn("AF_LLM_CALL_COST event=SKIP reason=run_not_found runId={} traceId={}", runId, traceId);
            return AgentRunLlmCallCostRecordResult.skipped();
        }
        String userId = run.getUserId();
        String contextUserId = AgentContext.getUserId();
        if (contextUserId != null && !contextUserId.isBlank() && !contextUserId.equals(userId)) {
            log.warn("AF_LLM_CALL_COST event=USER_MISMATCH runId={} runUserId={} contextUserId={}",
                    runId, userId, contextUserId);
        }

        AgentRunLlmCallCost existing = costMapper.selectByRunIdAndTraceId(runId, traceId);
        if (existing != null) {
            recordMetric(m -> m.recordDuplicate("run_trace"));
            if (contentDiffers(existing, request)) {
                log.warn("AF_LLM_CALL_COST event=CONTENT_CONFLICT runId={} traceId={} recordId={}",
                        runId, traceId, existing.getRecordId());
                recordMetric(m -> m.recordContentConflict("run_trace"));
            }
            return toExistingResult(existing);
        }

        PreparedRow prepared = prepareRow(request, runId, userId, traceId);
        try {
            costMapper.insert(prepared.row);
            return toWrittenResult(prepared.row);
        } catch (RuntimeException failure) {
            if (AgentLlmCallCostUniqueViolations.isRunTraceConflict(failure)) {
                AgentRunLlmCallCost raced = costMapper.selectByRunIdAndTraceId(runId, traceId);
                recordMetric(m -> m.recordDuplicate("run_trace"));
                if (raced != null) {
                    if (contentDiffers(raced, request)) {
                        log.warn("AF_LLM_CALL_COST event=CONTENT_CONFLICT runId={} traceId={} recordId={}",
                                runId, traceId, raced.getRecordId());
                        recordMetric(m -> m.recordContentConflict("run_trace"));
                    }
                    return toExistingResult(raced);
                }
                log.warn("AF_LLM_CALL_COST event=WRITE_FAILURE reason=run_trace_conflict_missing_row runId={} traceId={}",
                        runId, traceId);
                recordMetric(m -> m.recordWriteFailure("run_trace_conflict"));
                return AgentRunLlmCallCostRecordResult.skipped();
            }
            if (AgentLlmCallCostUniqueViolations.isRequestConflict(failure)) {
                log.warn("AF_LLM_CALL_COST event=REQUEST_ID_CONFLICT runId={} traceId={}", runId, traceId);
                recordMetric(m -> m.recordRequestConflict("run_request"));
                return AgentRunLlmCallCostRecordResult.skipped();
            }
            log.warn("AF_LLM_CALL_COST event=WRITE_FAILURE reason=db_error runId={} traceId={} error={}",
                    runId, traceId, failure.getClass().getSimpleName(), failure);
            recordMetric(m -> m.recordWriteFailure("db_error"));
            return AgentRunLlmCallCostRecordResult.skipped();
        }
    }

    private PreparedRow prepareRow(AgentRunLlmCallCostRecordRequest request,
                                   String runId,
                                   String userId,
                                   String traceId) {
        boolean timeout = isTimeout(request);
        boolean providerFailed = request.isProviderFailed() || request.getError() != null;
        Long inputTokens = request.getInputTokens();
        Long outputTokens = request.getOutputTokens();
        Long cachedTokens = request.getCachedTokens();
        boolean tokensMissing = inputTokens == null || outputTokens == null;

        AgentModelPriceService.EffectivePrice resolved = null;
        if (!timeout && !providerFailed && !tokensMissing) {
            resolved = priceService.resolveEffectivePrice(request.getModelName(), calledAtOf(request));
        }

        String billingStatus;
        if (timeout) {
            billingStatus = AgentLlmCallBillingStatus.TIMEOUT;
        } else if (providerFailed) {
            billingStatus = AgentLlmCallBillingStatus.PROVIDER_ERROR;
        } else if (tokensMissing) {
            billingStatus = AgentLlmCallBillingStatus.TOKENS_MISSING;
            recordMetric(m -> m.recordTokensMissing("tokens_null"));
            log.warn("AF_LLM_CALL_COST event=TOKENS_MISSING runId={} traceId={}", runId, traceId);
        } else if (resolved == null || resolved.isConflict() || !resolved.found()) {
            billingStatus = AgentLlmCallBillingStatus.UNPRICED;
            String reason = resolved != null && resolved.isConflict() ? "price_conflict" : "price_missing";
            recordMetric(m -> m.recordUnpriced(reason));
            log.warn("AF_LLM_CALL_COST event=UNPRICED reason={} runId={} traceId={} modelName={}",
                    reason, runId, traceId, request.getModelName());
        } else {
            billingStatus = AgentLlmCallBillingStatus.OK;
        }

        boolean truncated = false;
        boolean cachePriceFallback = false;
        BigDecimal costAmount = null;
        AgentModelPrice price = resolved == null ? null : resolved.price();
        if (AgentLlmCallBillingStatus.OK.equals(billingStatus) && price != null) {
            long cached = cachedTokens == null ? 0L : cachedTokens;
            if (cached > inputTokens) {
                log.warn("AF_LLM_CALL_COST event=CACHED_TRUNCATED runId={} traceId={} inputTokens={} cachedTokens={}",
                        runId, traceId, inputTokens, cachedTokens);
                cached = inputTokens;
                truncated = true;
            }
            BigDecimal cachedPrice = price.getCachedInputUnitPrice();
            if (cached > 0L && cachedPrice == null) {
                log.warn("AF_LLM_CALL_COST event=CACHE_PRICE_FALLBACK runId={} traceId={}", runId, traceId);
                cachedPrice = price.getInputUnitPrice();
                cachePriceFallback = true;
            }
            costAmount = AgentLlmCallCostCalculator.calculate(
                    inputTokens, outputTokens, cached,
                    price.getInputUnitPrice(), price.getOutputUnitPrice(), cachedPrice);
        }

        AgentRunLlmCallCost row = new AgentRunLlmCallCost();
        row.setRecordId(newRecordId());
        row.setRunId(runId);
        row.setUserId(userId);
        row.setTraceId(traceId);
        row.setRequestId(normalizeRequestId(request.getRequestId()));
        row.setEndpointName(blankToNull(request.getEndpointName()));
        row.setModelName(request.getModelName());
        row.setPhase(firstNonBlank(request.getPhase(), AgentContext.getPhase()));
        row.setTodoId(firstNonBlank(request.getTodoId(), AgentContext.getTodoId()));
        row.setInputTokens(inputTokens);
        row.setOutputTokens(outputTokens);
        row.setCachedTokens(cachedTokens);
        if (AgentLlmCallBillingStatus.OK.equals(billingStatus) && price != null) {
            row.setPriceVersion(price.getPriceVersion());
            row.setPriceUnit(AgentModelPrice.UNIT_PER_MILLION_TOKENS);
            row.setInputUnitPrice(price.getInputUnitPrice());
            row.setOutputUnitPrice(price.getOutputUnitPrice());
            row.setCachedInputUnitPrice(price.getCachedInputUnitPrice());
            row.setCostAmount(costAmount);
            row.setCostSource(AgentLlmCallCostCalculator.COST_SOURCE_PRICE_TABLE);
        }
        row.setProviderActualCost(request.getProviderActualCost());
        row.setProviderUpstreamCost(request.getProviderUpstreamCost());
        row.setProviderCacheDiscount(request.getProviderCacheDiscount());
        row.setByok(request.getByok());
        row.setBillingStatus(billingStatus);
        row.setCurrency(CURRENCY_USD);
        row.setCalledAt(calledAtOf(request));
        row.setAttemptCount(normalizeAttemptCount(request.getAttemptCount()));
        row.setErrorMessage(truncateError(request.getErrorMessage(), request.getError()));
        row.setExt(extJson(request.getDurationMs()));
        return new PreparedRow(row, truncated, cachePriceFallback);
    }

    static boolean isTimeout(AgentRunLlmCallCostRecordRequest request) {
        if (request == null) {
            return false;
        }
        if (matchesTimeoutText(request.getErrorMessage())) {
            return true;
        }
        if (logicalCallFailed(request)) {
            List<String> attemptErrors = request.getAttemptErrors();
            if (attemptErrors != null) {
                for (String attemptError : attemptErrors) {
                    if (matchesTimeoutText(attemptError)) {
                        return true;
                    }
                }
            }
        }
        return isTimeoutCause(request.getError());
    }

    private static boolean logicalCallFailed(AgentRunLlmCallCostRecordRequest request) {
        if (request == null) {
            return false;
        }
        String errorMessage = request.getErrorMessage();
        return request.isProviderFailed()
                || request.getError() != null
                || (errorMessage != null && !errorMessage.isBlank());
    }

    static boolean isTimeoutCause(Throwable error) {
        Throwable current = error;
        while (current != null) {
            if (current instanceof SocketTimeoutException
                    || current instanceof TimeoutException
                    || current instanceof HttpTimeoutException
                    || current instanceof HttpConnectTimeoutException) {
                return true;
            }
            if (matchesTimeoutText(current.getClass().getSimpleName())
                    || matchesTimeoutText(current.getMessage())) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    static boolean matchesTimeoutText(String text) {
        if (text == null || text.isBlank()) {
            return false;
        }
        String lowered = text.toLowerCase(Locale.ROOT);
        for (String marker : TIMEOUT_TEXT_MARKERS) {
            if (lowered.contains(marker)) {
                return true;
            }
        }
        return false;
    }

    static String newRecordId() {
        return UUID.randomUUID().toString().replace("-", "");
    }

    static String normalizeRequestId(String requestId) {
        if (requestId == null) {
            return null;
        }
        String trimmed = requestId.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    static int normalizeAttemptCount(Integer attemptCount) {
        return attemptCount == null || attemptCount < 1 ? 1 : attemptCount;
    }

    private static OffsetDateTime calledAtOf(AgentRunLlmCallCostRecordRequest request) {
        return request.getCalledAt() == null ? OffsetDateTime.now() : request.getCalledAt();
    }

    private static boolean negativeTokens(Long tokens) {
        return tokens != null && tokens < 0L;
    }

    private static boolean contentDiffers(AgentRunLlmCallCost existing, AgentRunLlmCallCostRecordRequest request) {
        if (existing == null || request == null) {
            return false;
        }
        return !Objects.equals(existing.getModelName(), request.getModelName())
                || !Objects.equals(existing.getInputTokens(), request.getInputTokens())
                || !Objects.equals(existing.getOutputTokens(), request.getOutputTokens())
                || !Objects.equals(existing.getCachedTokens(), request.getCachedTokens())
                || !Objects.equals(existing.getRequestId(), normalizeRequestId(request.getRequestId()));
    }

    private static AgentRunLlmCallCostRecordResult toExistingResult(AgentRunLlmCallCost existing) {
        return new AgentRunLlmCallCostRecordResult(
                existing.getRecordId(),
                existing.getPriceVersion(),
                existing.getCostAmount(),
                existing.getCurrency(),
                true,
                existing.getBillingStatus(),
                false);
    }

    private static AgentRunLlmCallCostRecordResult toWrittenResult(AgentRunLlmCallCost row) {
        return new AgentRunLlmCallCostRecordResult(
                row.getRecordId(),
                row.getPriceVersion(),
                row.getCostAmount(),
                row.getCurrency(),
                false,
                row.getBillingStatus(),
                true);
    }

    private static String truncateError(String errorMessage, Throwable error) {
        String text = firstNonBlank(errorMessage, error == null ? null : error.getMessage());
        if (text == null) {
            return null;
        }
        return text.length() <= ERROR_MESSAGE_MAX_CHARS ? text : text.substring(0, ERROR_MESSAGE_MAX_CHARS);
    }

    private static String extJson(Long durationMs) {
        if (durationMs == null) {
            return null;
        }
        return "{\"durationMs\":" + durationMs + "}";
    }

    private static String firstNonBlank(String first, String second) {
        String normalized = blankToNull(first);
        return normalized != null ? normalized : blankToNull(second);
    }

    private static String blankToNull(String value) {
        if (value == null) {
            return null;
        }
        String trimmed = value.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

    private void recordMetric(Consumer<AgentLlmCallCostMetrics> action) {
        if (metrics == null) {
            return;
        }
        try {
            action.accept(metrics);
        } catch (RuntimeException ignored) {
            // 指标失败不影响写入主路径。
        }
    }

    void markLastRecordedCostTraceId(String traceId) {
        if (traceId == null || traceId.isBlank()) {
            return;
        }
        try {
            costTraceIdSink.accept(traceId);
        } catch (RuntimeException failure) {
            log.warn("AF_LLM_CALL_COST event=MARK_TRACE_FAILED error={}",
                    failure.getClass().getSimpleName(), failure);
        }
    }

    private record PreparedRow(AgentRunLlmCallCost row, boolean truncated, boolean cachePriceFallback) {
    }
}
