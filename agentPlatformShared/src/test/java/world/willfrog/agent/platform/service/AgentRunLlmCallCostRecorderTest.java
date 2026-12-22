package world.willfrog.agent.platform.service;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;
import world.willfrog.agent.platform.context.AgentContext;
import world.willfrog.agent.platform.entity.AgentLlmCallBillingStatus;
import world.willfrog.agent.platform.entity.AgentModelPrice;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.agent.platform.entity.AgentRunLlmCallCost;
import world.willfrog.agent.platform.mapper.AgentRunLlmCallCostMapper;
import world.willfrog.agent.platform.mapper.AgentRunMapper;

import java.math.BigDecimal;
import java.net.http.HttpTimeoutException;
import java.sql.SQLException;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeoutException;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 成本记录器：公式、缓存截断、TIMEOUT 优先、幂等、标记设置。不连真实数据库。
 */
class AgentRunLlmCallCostRecorderTest {

    private final AgentRunMapper runMapper = mock(AgentRunMapper.class);
    private final AgentRunLlmCallCostMapper costMapper = mock(AgentRunLlmCallCostMapper.class);
    private final AgentModelPriceService priceService = mock(AgentModelPriceService.class);
    private final AgentLlmCallCostMetrics metrics = mock(AgentLlmCallCostMetrics.class);
    private final List<String> markedTraceIds = new ArrayList<>();
    private AgentRunLlmCallCostRecorder recorder;

    @BeforeEach
    void setUp() {
        AgentContext.clear();
        recorder = new AgentRunLlmCallCostRecorder(
                runMapper, costMapper, priceService, metrics, markedTraceIds::add);
        AgentRun run = new AgentRun();
        run.setId("run-1");
        run.setUserId("user-db");
        when(runMapper.findById("run-1")).thenReturn(run);
    }

    @AfterEach
    void tearDown() {
        AgentContext.clear();
    }

    @Test
    void calculatesCostAndSetsMarkerOnSuccess() {
        AgentModelPrice price = priced("20261222-1", "1.00000000", "2.00000000", "0.50000000");
        when(priceService.resolveEffectivePrice(any(), any()))
                .thenReturn(AgentModelPriceService.EffectivePrice.found(price));
        when(costMapper.insert(any())).thenReturn(1);

        AgentRunLlmCallCostRecordResult result = recorder.record(baseRequest()
                .inputTokens(1_000_000L)
                .outputTokens(0L)
                .cachedTokens(0L)
                .build());

        assertThat(result.written()).isTrue();
        assertThat(result.existingHit()).isFalse();
        assertThat(result.billingStatus()).isEqualTo(AgentLlmCallBillingStatus.OK);
        assertThat(result.costAmount()).isEqualByComparingTo("1.00000000");
        assertThat(result.priceVersion()).isEqualTo("20261222-1");
        assertThat(result.currency()).isEqualTo("USD");
        assertThat(markedTraceIds).containsExactly("trace-1");
        verify(costMapper).insert(any());
    }

    @Test
    void truncatesCachedTokensAboveInputAndStillPricesAsOk() {
        AgentModelPrice price = priced("20261222-1", "1.00000000", "2.00000000", "0.10000000");
        when(priceService.resolveEffectivePrice(any(), any()))
                .thenReturn(AgentModelPriceService.EffectivePrice.found(price));
        when(costMapper.insert(any())).thenAnswer(invocation -> {
            AgentRunLlmCallCost row = invocation.getArgument(0);
            assertThat(row.getCachedTokens()).isEqualTo(250L);
            assertThat(row.getBillingStatus()).isEqualTo(AgentLlmCallBillingStatus.OK);
            BigDecimal expected = AgentLlmCallCostCalculator.calculate(
                    100L, 10L, 100L,
                    price.getInputUnitPrice(), price.getOutputUnitPrice(), price.getCachedInputUnitPrice());
            assertThat(row.getCostAmount()).isEqualByComparingTo(expected);
            return 1;
        });

        AgentRunLlmCallCostRecordResult result = recorder.record(baseRequest()
                .inputTokens(100L)
                .outputTokens(10L)
                .cachedTokens(250L)
                .build());

        assertThat(result.billingStatus()).isEqualTo(AgentLlmCallBillingStatus.OK);
        assertThat(result.written()).isTrue();
        assertThat(markedTraceIds).containsExactly("trace-1");
    }

    @Test
    void providerErrorWithoutTimeoutLeavesCostEmpty() {
        AgentRunLlmCallCostRecordResult result = recorder.record(baseRequest()
                .providerFailed(true)
                .error(new IllegalStateException("HTTP 429 retry exhausted"))
                .errorMessage("HTTP 429 retry exhausted")
                .attemptCount(3)
                .inputTokens(10L)
                .outputTokens(2L)
                .build());

        assertThat(result.billingStatus()).isEqualTo(AgentLlmCallBillingStatus.PROVIDER_ERROR);
        assertThat(result.costAmount()).isNull();
        assertThat(result.written()).isTrue();
        verify(priceService, never()).resolveEffectivePrice(any(), any());
        verify(costMapper).insert(any());
        assertThat(markedTraceIds).containsExactly("trace-1");
    }

    @Test
    void missingRunSkipsWriteAndSetsMarker() {
        when(runMapper.findById("run-missing")).thenReturn(null);

        AgentRunLlmCallCostRecordResult result = recorder.record(baseRequest()
                .runId("run-missing")
                .inputTokens(1L)
                .outputTokens(1L)
                .build());

        assertThat(result.written()).isFalse();
        assertThat(result.recordId()).isNull();
        verify(costMapper, never()).insert(any());
        assertThat(markedTraceIds).containsExactly("trace-1");
    }

    @Test
    void successIgnoresAttemptTimeoutTextAndKeepsOkBilling() {
        AgentModelPrice price = priced("20261222-1", "1.00000000", "2.00000000", "0.50000000");
        when(priceService.resolveEffectivePrice(any(), any()))
                .thenReturn(AgentModelPriceService.EffectivePrice.found(price));
        when(costMapper.insert(any())).thenAnswer(invocation -> {
            AgentRunLlmCallCost row = invocation.getArgument(0);
            assertThat(row.getAttemptCount()).isEqualTo(2);
            assertThat(row.getBillingStatus()).isEqualTo(AgentLlmCallBillingStatus.OK);
            return 1;
        });

        AgentRunLlmCallCostRecordResult result = recorder.record(baseRequest()
                .inputTokens(1_000_000L)
                .outputTokens(0L)
                .cachedTokens(0L)
                .attemptCount(2)
                .attemptErrors(List.of("HttpTimeoutException: request timed out"))
                .build());

        assertThat(result.billingStatus()).isEqualTo(AgentLlmCallBillingStatus.OK);
        assertThat(result.costAmount()).isNotNull();
        assertThat(result.written()).isTrue();
        verify(costMapper).insert(any());
        assertThat(markedTraceIds).containsExactly("trace-1");
    }

    @Test
    void timeoutBeatsProviderErrorAndTokensMissing() {
        AgentRunLlmCallCostRecordResult result = recorder.record(baseRequest()
                .providerFailed(true)
                .error(new IllegalStateException("provider failed"))
                .attemptErrors(List.of("HttpTimeoutException: request timed out"))
                .inputTokens(null)
                .outputTokens(null)
                .errorMessage("status=-1")
                .build());

        assertThat(result.billingStatus()).isEqualTo(AgentLlmCallBillingStatus.TIMEOUT);
        assertThat(result.costAmount()).isNull();
        assertThat(result.written()).isTrue();
        verify(priceService, never()).resolveEffectivePrice(any(), any());
        verify(costMapper).insert(any());
        assertThat(markedTraceIds).containsExactly("trace-1");
    }

    @Test
    void timeoutDetectedFromCauseChainWithoutAttemptText() {
        TimeoutException timeout = new TimeoutException("SSE stream idle timeout");
        AgentRunLlmCallCostRecordResult result = recorder.record(baseRequest()
                .providerFailed(true)
                .error(new HttpTimeoutException("request timeout"))
                .inputTokens(10L)
                .outputTokens(2L)
                .build());

        assertThat(result.billingStatus()).isEqualTo(AgentLlmCallBillingStatus.TIMEOUT);
        assertThat(AgentRunLlmCallCostRecorder.isTimeoutCause(timeout)).isTrue();
        assertThat(markedTraceIds).containsExactly("trace-1");
    }

    @Test
    void skipsNegativeTokensButStillSetsMarker() {
        AgentRunLlmCallCostRecordResult result = recorder.record(baseRequest()
                .inputTokens(-1L)
                .outputTokens(2L)
                .build());

        assertThat(result.written()).isFalse();
        assertThat(result.recordId()).isNull();
        verify(costMapper, never()).insert(any());
        assertThat(markedTraceIds).containsExactly("trace-1");
    }

    @Test
    void skipsNegativeCachedTokensButStillSetsMarker() {
        AgentRunLlmCallCostRecordResult result = recorder.record(baseRequest()
                .inputTokens(10L)
                .outputTokens(2L)
                .cachedTokens(-1L)
                .build());

        assertThat(result.written()).isFalse();
        assertThat(result.recordId()).isNull();
        verify(costMapper, never()).insert(any());
        assertThat(markedTraceIds).containsExactly("trace-1");
    }

    @Test
    void idempotentRunAndTraceKeepsFirstRow() {
        AgentRunLlmCallCost existing = new AgentRunLlmCallCost();
        existing.setRecordId("first-record");
        existing.setPriceVersion("20261222-1");
        existing.setCostAmount(new BigDecimal("0.01000000"));
        existing.setCurrency("USD");
        existing.setBillingStatus(AgentLlmCallBillingStatus.OK);
        existing.setModelName("deepseek/deepseek-v4.1-flash-1214");
        existing.setInputTokens(10L);
        existing.setOutputTokens(2L);
        when(costMapper.selectByRunIdAndTraceId("run-1", "trace-1")).thenReturn(existing);

        AgentRunLlmCallCostRecordResult result = recorder.record(baseRequest()
                .inputTokens(99L)
                .outputTokens(99L)
                .build());

        assertThat(result.existingHit()).isTrue();
        assertThat(result.written()).isFalse();
        assertThat(result.recordId()).isEqualTo("first-record");
        assertThat(result.costAmount()).isEqualByComparingTo("0.01000000");
        verify(costMapper, never()).insert(any());
        verify(metrics).recordDuplicate("run_trace");
        verify(metrics).recordContentConflict("run_trace");
        assertThat(markedTraceIds).containsExactly("trace-1");
    }

    @Test
    void existingRowWithOriginalCachedTokensDoesNotRecordContentConflict() {
        AgentRunLlmCallCost existing = new AgentRunLlmCallCost();
        existing.setRecordId("first-record");
        existing.setPriceVersion("20261222-1");
        existing.setCostAmount(new BigDecimal("0.01000000"));
        existing.setCurrency("USD");
        existing.setBillingStatus(AgentLlmCallBillingStatus.OK);
        existing.setModelName("deepseek/deepseek-v4.1-flash-1214");
        existing.setInputTokens(100L);
        existing.setOutputTokens(10L);
        existing.setCachedTokens(250L);
        when(costMapper.selectByRunIdAndTraceId("run-1", "trace-1")).thenReturn(existing);

        AgentRunLlmCallCostRecordResult result = recorder.record(baseRequest()
                .inputTokens(100L)
                .outputTokens(10L)
                .cachedTokens(250L)
                .build());

        assertThat(result.existingHit()).isTrue();
        assertThat(result.written()).isFalse();
        assertThat(result.recordId()).isEqualTo("first-record");
        verify(costMapper, never()).insert(any());
        verify(metrics).recordDuplicate("run_trace");
        verify(metrics, never()).recordContentConflict(any());
        assertThat(markedTraceIds).containsExactly("trace-1");
    }

    @Test
    void requestIdConflictSkipsSecondRowAndSetsMarker() {
        when(costMapper.selectByRunIdAndTraceId("run-1", "trace-1")).thenReturn(null);
        SQLException sql = new SQLException(
                "duplicate key value violates unique constraint \"uq_agent_llm_call_cost_run_request\"",
                "23505");
        when(costMapper.insert(any())).thenThrow(new DuplicateKeyException("conflict", sql));
        when(priceService.resolveEffectivePrice(any(), any()))
                .thenReturn(AgentModelPriceService.EffectivePrice.found(
                        priced("20261222-1", "1", "2", "0.5")));

        AgentRunLlmCallCostRecordResult result = recorder.record(baseRequest()
                .requestId("req-1")
                .inputTokens(10L)
                .outputTokens(1L)
                .build());

        assertThat(result.written()).isFalse();
        assertThat(result.recordId()).isNull();
        verify(metrics).recordRequestConflict("run_request");
        assertThat(markedTraceIds).containsExactly("trace-1");
    }

    @Test
    void databaseFailureDoesNotThrowAndStillSetsMarker() {
        when(priceService.resolveEffectivePrice(any(), any()))
                .thenReturn(AgentModelPriceService.EffectivePrice.found(
                        priced("20261222-1", "1", "2", "0.5")));
        when(costMapper.insert(any())).thenThrow(new IllegalStateException("database unavailable"));

        AgentRunLlmCallCostRecordResult result = recorder.record(baseRequest()
                .inputTokens(10L)
                .outputTokens(1L)
                .build());

        assertThat(result.written()).isFalse();
        verify(metrics).recordWriteFailure("db_error");
        assertThat(markedTraceIds).containsExactly("trace-1");
    }

    @Test
    void missingRunIdSkipsWriteAndSetsMarker() {
        AgentRunLlmCallCostRecordResult result = recorder.record(baseRequest()
                .runId(" ")
                .build());

        assertThat(result.written()).isFalse();
        verify(runMapper, never()).findById(any());
        assertThat(markedTraceIds).containsExactly("trace-1");
    }

    @Test
    void usesRunTableUserIdWhenContextDiffers() {
        AgentContext.setUserId("user-context");
        AgentModelPrice price = priced("20261222-1", "1.00000000", "2.00000000", null);
        when(priceService.resolveEffectivePrice(any(), any()))
                .thenReturn(AgentModelPriceService.EffectivePrice.found(price));
        when(costMapper.insert(any())).thenAnswer(invocation -> {
            AgentRunLlmCallCost row = invocation.getArgument(0);
            assertThat(row.getUserId()).isEqualTo("user-db");
            return 1;
        });

        recorder.record(baseRequest().inputTokens(1L).outputTokens(1L).cachedTokens(0L).build());
        assertThat(markedTraceIds).containsExactly("trace-1");
    }

    @Test
    void tokensMissingDoesNotPriceAndSetsMarker() {
        AgentRunLlmCallCostRecordResult result = recorder.record(baseRequest()
                .inputTokens(null)
                .outputTokens(2L)
                .build());

        assertThat(result.billingStatus()).isEqualTo(AgentLlmCallBillingStatus.TOKENS_MISSING);
        assertThat(result.costAmount()).isNull();
        verify(priceService, never()).resolveEffectivePrice(any(), any());
        verify(metrics).recordTokensMissing("tokens_null");
        assertThat(markedTraceIds).containsExactly("trace-1");
    }

    @Test
    void blankRequestIdIsStoredAsNull() {
        when(priceService.resolveEffectivePrice(any(), any()))
                .thenReturn(AgentModelPriceService.EffectivePrice.missing());
        when(costMapper.insert(any())).thenAnswer(invocation -> {
            AgentRunLlmCallCost row = invocation.getArgument(0);
            assertThat(row.getRequestId()).isNull();
            assertThat(row.getBillingStatus()).isEqualTo(AgentLlmCallBillingStatus.UNPRICED);
            return 1;
        });

        AgentRunLlmCallCostRecordResult result = recorder.record(baseRequest()
                .requestId("  ")
                .inputTokens(1L)
                .outputTokens(1L)
                .build());
        assertThat(result.billingStatus()).isEqualTo(AgentLlmCallBillingStatus.UNPRICED);
        assertThat(markedTraceIds).containsExactly("trace-1");
    }

    private static AgentRunLlmCallCostRecordRequest.AgentRunLlmCallCostRecordRequestBuilder baseRequest() {
        return AgentRunLlmCallCostRecordRequest.builder()
                .runId("run-1")
                .traceId("trace-1")
                .modelName("deepseek/deepseek-v4.1-flash-1214")
                .calledAt(OffsetDateTime.parse("2026-12-22T12:00:00Z"))
                .attemptCount(1);
    }

    private static AgentModelPrice priced(String version, String input, String output, String cached) {
        AgentModelPrice price = new AgentModelPrice();
        price.setPriceVersion(version);
        price.setInputUnitPrice(new BigDecimal(input));
        price.setOutputUnitPrice(new BigDecimal(output));
        price.setCachedInputUnitPrice(cached == null ? null : new BigDecimal(cached));
        price.setPriceUnit(AgentModelPrice.UNIT_PER_MILLION_TOKENS);
        price.setCurrency(AgentModelPrice.CURRENCY_USD);
        return price;
    }
}
