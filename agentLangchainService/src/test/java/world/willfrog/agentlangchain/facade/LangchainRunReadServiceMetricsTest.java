package world.willfrog.agentlangchain.facade;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import world.willfrog.agent.platform.capability.UserCapabilityResolver;
import world.willfrog.agent.platform.dataanalysis.DataAnalysisObservabilityQuery;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.agent.platform.entity.AgentRunLlmCallCostTreeAggregate;
import world.willfrog.agent.platform.event.AgentRunFinalizationService;
import world.willfrog.agent.platform.experiment.AgentExperimentClient;
import world.willfrog.agent.platform.mapper.AgentRunEventMapper;
import world.willfrog.agent.platform.mapper.AgentRunLlmCallCostMapper;
import world.willfrog.agent.platform.mapper.AgentRunMapper;
import world.willfrog.agent.platform.model.AgentRunStatus;
import world.willfrog.agent.platform.service.AgentArtifactService;
import world.willfrog.agent.platform.service.AgentCreditService;
import world.willfrog.agent.platform.service.AgentMessageService;
import world.willfrog.agent.platform.service.AgentModelCatalogService;
import world.willfrog.agent.platform.service.AgentRunCostService;
import world.willfrog.agent.platform.service.AgentRunCreditQueryService;
import world.willfrog.agent.platform.service.AgentRunCreditSettlementService;
import world.willfrog.agent.platform.service.AgentRunEventService;
import world.willfrog.agent.platform.service.AgentRunObservabilityService;
import world.willfrog.agent.platform.service.AgentRunStateStore;
import world.willfrog.agent.platform.service.SnapshotPartService;
import world.willfrog.agentlangchain.tools.LangchainToolCatalogService;
import world.willfrog.alphafrogmicro.agent.idl.AgentRunCostMessage;
import world.willfrog.alphafrogmicro.agent.idl.AgentRunMetricsItem;
import world.willfrog.alphafrogmicro.agent.idl.BatchGetRunMetricsRequest;
import world.willfrog.alphafrogmicro.agent.idl.BatchGetRunMetricsResponse;
import world.willfrog.alphafrogmicro.common.dao.user.UserDao;
import world.willfrog.alphafrogmicro.common.racing.RacingCallException;
import world.willfrog.racing.idl.ExperimentResultRow;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 批量运行指标的新增字段：根树模型调用聚合、工具调用失败次数与评委分数。
 */
class LangchainRunReadServiceMetricsTest {

    private AgentRunMapper runMapper;
    private AgentRunObservabilityService observabilityService;
    private AgentRunCostService runCostService;
    private AgentRunLlmCallCostMapper llmCallCostMapper;
    private AgentRunEventMapper runEventMapper;
    private AgentExperimentClient experimentClient;
    private LangchainRunReadService service;

    @BeforeEach
    @SuppressWarnings({"unchecked", "rawtypes"})
    void setUp() {
        runMapper = mock(AgentRunMapper.class);
        observabilityService = mock(AgentRunObservabilityService.class);
        runCostService = mock(AgentRunCostService.class);
        llmCallCostMapper = mock(AgentRunLlmCallCostMapper.class);
        runEventMapper = mock(AgentRunEventMapper.class);
        experimentClient = mock(AgentExperimentClient.class,
                org.mockito.Mockito.withSettings().mockMaker("mock-maker-inline"));
        service = new LangchainRunReadService(
                runMapper,
                mock(AgentRunEventService.class),
                mock(AgentRunStateStore.class),
                observabilityService,
                mock(AgentCreditService.class),
                runCostService,
                mock(AgentRunCreditQueryService.class),
                mock(AgentRunCreditSettlementService.class),
                mock(AgentModelCatalogService.class),
                mock(AgentMessageService.class),
                mock(SnapshotPartService.class),
                mock(LangchainToolCatalogService.class),
                mock(AgentArtifactService.class),
                new ObjectMapper(),
                mock(DataAnalysisObservabilityQuery.class),
                new DataAnalysisReadResponseSerializer(new ObjectMapper()),
                mock(AgentRunFinalizationService.class),
                mock(UserDao.class),
                mock(UserCapabilityResolver.class),
                llmCallCostMapper,
                runEventMapper,
                experimentClient);
    }

    @Test
    void batchMetricsAggregatesRootTreeCostAndFailures() {
        stubRun("{}");
        when(llmCallCostMapper.sumCostByRunTree("r1")).thenReturn(aggregate(3L, 100L, 50L, 20L,
                "0.12", "0.10", "0.01", 1L, 1L));
        when(runEventMapper.countToolFailuresByRunIds("r1")).thenReturn(2);

        AgentRunMetricsItem item = batchItem();

        assertTrue(item.getFound());
        assertEquals(100L, item.getInputTokens());
        assertEquals(50L, item.getOutputTokens());
        assertEquals(20L, item.getCachedTokens());
        assertEquals(0.12, item.getCostAmount(), 1e-9);
        assertEquals(0.10, item.getProviderActualCost(), 1e-9);
        assertEquals(0.01, item.getProviderCacheDiscount(), 1e-9);
        assertEquals(1, item.getAbnormalBillingCount());
        assertTrue(item.getHasAbnormalBilling());
        assertEquals(3, item.getTurns());
        assertEquals(1, item.getLlmCallFailureCount());
        assertEquals(2, item.getToolCallFailureCount());
        assertEquals(3, item.getCallFailureCount());
        assertEquals("", item.getScoreLabel());
        assertFalse(item.getHasJudgeScore());
        verify(llmCallCostMapper).sumCostByRunTree("r1");
        verify(runEventMapper).countToolFailuresByRunIds("r1");
    }

    @Test
    void batchMetricsZeroTurnsLeavesCostFieldDefaults() {
        stubRun("{}");
        when(llmCallCostMapper.sumCostByRunTree("r1")).thenReturn(aggregate(0L, 0L, 0L, 0L,
                "0", "0", "0", 0L, 0L));
        when(runEventMapper.countToolFailuresByRunIds("r1")).thenReturn(0);

        AgentRunMetricsItem item = batchItem();

        assertEquals(0, item.getTurns());
        assertEquals(0L, item.getInputTokens());
        assertEquals(0.0, item.getCostAmount(), 1e-9);
        assertFalse(item.getHasAbnormalBilling());
        assertEquals(0, item.getCallFailureCount());
    }

    @Test
    void batchMetricsCostAggregateFailureKeepsStatusTimeAndToolFailures() {
        stubRun("{}");
        when(llmCallCostMapper.sumCostByRunTree("r1")).thenThrow(new IllegalStateException("数据库暂时不可用"));
        when(runEventMapper.countToolFailuresByRunIds("r1")).thenReturn(1);

        AgentRunMetricsItem item = batchItem();

        assertTrue(item.getFound());
        assertEquals("COMPLETED", item.getStatus());
        assertFalse(item.getStartedAt().isBlank());
        assertEquals(0, item.getTurns());
        assertEquals(0.0, item.getCostAmount(), 1e-9);
        assertEquals(0, item.getLlmCallFailureCount());
        assertEquals(1, item.getToolCallFailureCount());
        assertEquals(0, item.getCallFailureCount());
    }

    @Test
    void batchMetricsToolFailureQueryFailureKeepsCostAggregate() {
        stubRun("{}");
        when(llmCallCostMapper.sumCostByRunTree("r1")).thenReturn(aggregate(2L, 10L, 5L, 0L,
                "0.02", "0.02", "0", 0L, 0L));
        when(runEventMapper.countToolFailuresByRunIds("r1")).thenThrow(new IllegalStateException("事件表暂时不可用"));

        AgentRunMetricsItem item = batchItem();

        assertTrue(item.getFound());
        assertEquals(2, item.getTurns());
        assertEquals(10L, item.getInputTokens());
        assertEquals(0.02, item.getCostAmount(), 1e-9);
        assertEquals(0, item.getToolCallFailureCount());
        assertEquals(0, item.getCallFailureCount());
    }

    @Test
    void batchMetricsReadsJudgeScoreForRecordedUsage() {
        stubRun("{\"form_experiment\":{\"usage_status\":\"RECORDED\",\"usage_id\":\"usage-1\"}}");
        when(experimentClient.readFeedback("usage-1")).thenReturn(List.of(
                ExperimentResultRow.newBuilder()
                        .setUsageId("usage-1")
                        .setResultJson("{\"judge_score\":87.5,\"judge_max_score\":100}")
                        .build()));

        AgentRunMetricsItem item = batchItem();

        assertTrue(item.getHasJudgeScore());
        assertEquals(87.5, item.getJudgeScore(), 1e-9);
        assertEquals(100.0, item.getJudgeMaxScore(), 1e-9);
        assertEquals("87.5/100", item.getScoreLabel());
    }

    @Test
    void batchMetricsAcceptsNestedJudgeScoreAndDefaultMax() {
        stubRun("{\"form_experiment\":{\"usage_status\":\"RECORDED\",\"usage_id\":\"usage-2\"}}");
        when(experimentClient.readFeedback("usage-2")).thenReturn(List.of(
                ExperimentResultRow.newBuilder()
                        .setUsageId("usage-2")
                        .setResultJson("{\"judge\":{\"score\":88}}")
                        .build()));

        AgentRunMetricsItem item = batchItem();

        assertTrue(item.getHasJudgeScore());
        assertEquals(88.0, item.getJudgeScore(), 1e-9);
        assertEquals(100.0, item.getJudgeMaxScore(), 1e-9);
        assertEquals("88/100", item.getScoreLabel());
    }

    @Test
    void batchMetricsSkipsJudgeScoreUnlessUsageRecordedWithUsageId() {
        stubRun("{\"form_experiment\":{\"usage_status\":\"SKIPPED\",\"usage_id\":\"usage-1\"}}");

        AgentRunMetricsItem skipped = batchItem();
        assertFalse(skipped.getHasJudgeScore());
        assertEquals("", skipped.getScoreLabel());
        verify(experimentClient, never()).readFeedback(anyString());

        stubRun("{\"form_experiment\":{\"usage_status\":\"RECORDED\"}}");
        AgentRunMetricsItem noUsageId = batchItem();
        assertFalse(noUsageId.getHasJudgeScore());
        verify(experimentClient, never()).readFeedback(anyString());
    }

    @Test
    void batchMetricsJudgeFeedbackErrorLeavesScoreEmpty() {
        stubRun("{\"form_experiment\":{\"usage_status\":\"RECORDED\",\"usage_id\":\"usage-1\"}}");
        when(experimentClient.readFeedback("usage-1"))
                .thenThrow(RacingCallException.failure("FORBIDDEN", "无权读取"));

        AgentRunMetricsItem item = batchItem();

        assertFalse(item.getHasJudgeScore());
        assertEquals("", item.getScoreLabel());
        assertTrue(item.getFound());
    }

    @Test
    void batchMetricsJudgeNoRowsOrInvalidScoreLeavesScoreEmpty() {
        stubRun("{\"form_experiment\":{\"usage_status\":\"RECORDED\",\"usage_id\":\"usage-1\"}}");
        when(experimentClient.readFeedback("usage-1")).thenReturn(List.of());
        AgentRunMetricsItem noRows = batchItem();
        assertFalse(noRows.getHasJudgeScore());
        assertEquals("", noRows.getScoreLabel());

        for (String invalid : List.of(
                "{\"judge_score\":120,\"judge_max_score\":100}",
                "{\"judge_score\":-1}",
                "{\"judge_score\":80,\"judge_max_score\":0}",
                "{\"judge_score\":\"88\"}",
                "{\"judge_score\":80,\"judge_max_score\":\"100\"}",
                "not-json")) {
            when(experimentClient.readFeedback("usage-1")).thenReturn(List.of(
                    ExperimentResultRow.newBuilder().setUsageId("usage-1").setResultJson(invalid).build()));
            AgentRunMetricsItem item = batchItem();
            assertFalse(item.getHasJudgeScore(), invalid);
            assertEquals("", item.getScoreLabel(), invalid);
        }
    }

    private void stubRun(String ext) {
        AgentRun run = new AgentRun();
        run.setId("r1");
        run.setUserId("u1");
        run.setStatus(AgentRunStatus.COMPLETED);
        run.setExt(ext);
        run.setStartedAt(OffsetDateTime.parse("2026-12-01T01:00:00Z"));
        run.setCompletedAt(OffsetDateTime.parse("2026-12-01T01:05:00Z"));
        when(runMapper.findByIdAndUser("r1", "u1")).thenReturn(run);
        when(observabilityService.loadObservabilityJson(anyString(), any())).thenReturn("{}");
        when(runCostService.buildAndPersist(any(AgentRun.class), anyString(), anyBoolean()))
                .thenReturn(AgentRunCostMessage.newBuilder().setId("r1").build());
    }

    private AgentRunMetricsItem batchItem() {
        BatchGetRunMetricsResponse response = service.batchGetRunMetrics(BatchGetRunMetricsRequest.newBuilder()
                .setUserId("u1").addIds("r1").build());
        return response.getItems(0);
    }

    private static AgentRunLlmCallCostTreeAggregate aggregate(long turns, long input, long output, long cached,
                                                              String cost, String providerActual,
                                                              String cacheDiscount, long abnormal, long llmFailures) {
        return AgentRunLlmCallCostTreeAggregate.builder()
                .turns(turns)
                .inputTokens(input)
                .outputTokens(output)
                .cachedTokens(cached)
                .costAmount(new BigDecimal(cost))
                .providerActualCost(new BigDecimal(providerActual))
                .providerCacheDiscount(new BigDecimal(cacheDiscount))
                .abnormalBillingCount(abnormal)
                .llmCallFailureCount(llmFailures)
                .build();
    }
}
