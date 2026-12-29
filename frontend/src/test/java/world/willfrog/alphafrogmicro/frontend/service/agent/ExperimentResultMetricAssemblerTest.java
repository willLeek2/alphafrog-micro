package world.willfrog.alphafrogmicro.frontend.service.agent;

import java.util.List;
import java.util.Map;
import org.apache.dubbo.rpc.RpcException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import world.willfrog.alphafrogmicro.agent.idl.AgentDubboService;
import world.willfrog.alphafrogmicro.agent.idl.AgentRunMetricsItem;
import world.willfrog.alphafrogmicro.agent.idl.BatchGetRunMetricsRequest;
import world.willfrog.alphafrogmicro.agent.idl.BatchGetRunMetricsResponse;
import world.willfrog.alphafrogmicro.common.pojo.user.User;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ExperimentResultMetricAssemblerTest {

    private AgentDubboService runs;
    private AgentAuthSupport authSupport;
    private ExperimentResultMetricAssembler assembler;

    @BeforeEach
    void setUp() {
        runs = mock(AgentDubboService.class);
        authSupport = mock(AgentAuthSupport.class);
        assembler = new ExperimentResultMetricAssembler(authSupport);
        ReflectionTestUtils.setField(assembler, "runs", runs);
    }

    @Test
    void loadByRootsCallsBatchGetRunMetricsOnceAndDoesNotCallPerIdApis() {
        when(runs.batchGetRunMetrics(any(BatchGetRunMetricsRequest.class))).thenReturn(
                BatchGetRunMetricsResponse.newBuilder()
                        .addItems(foundItem("r1", "COMPLETED", "2026-12-01T01:00:00Z",
                                "2026-12-01T01:05:00Z", 0.25))
                        .addItems(AgentRunMetricsItem.newBuilder().setId("missing").setFound(false).build())
                        .build());

        Map<String, ExperimentResultMetricAssembler.RootRunMetrics> metrics =
                assembler.loadByRoots(caller("u1", false), List.of("r1", "missing", "r1", " "));

        assertEquals(2, metrics.size());
        ExperimentResultMetricAssembler.RootRunMetrics own = metrics.get("r1");
        assertEquals("COMPLETED", own.status());
        assertEquals("2026-12-01T01:00:00Z", own.startedAt());
        assertEquals("2026-12-01T01:05:00Z", own.completedAt());
        assertEquals(300_000L, own.durationMillis());
        assertEquals(0.25, own.totalCost());
        assertTrue(own.signedIn());
        assertNull(metrics.get("missing").status());
        assertTrue(metrics.get("missing").signedIn());

        var captor = org.mockito.ArgumentCaptor.forClass(BatchGetRunMetricsRequest.class);
        verify(runs, times(1)).batchGetRunMetrics(captor.capture());
        assertEquals("u1", captor.getValue().getUserId());
        assertEquals(List.of("r1", "missing"), captor.getValue().getIdsList());
        assertEquals(false, captor.getValue().getIsAdmin());
        verify(runs, never()).getRun(any());
        verify(runs, never()).getRunCost(any());
    }

    @Test
    void loadByRootsPassesAdminFlag() {
        when(runs.batchGetRunMetrics(any(BatchGetRunMetricsRequest.class)))
                .thenReturn(BatchGetRunMetricsResponse.getDefaultInstance());

        assembler.loadByRoots(caller("admin", true), List.of("foreign"));

        var captor = org.mockito.ArgumentCaptor.forClass(BatchGetRunMetricsRequest.class);
        verify(runs).batchGetRunMetrics(captor.capture());
        assertEquals(true, captor.getValue().getIsAdmin());
        assertEquals("admin", captor.getValue().getUserId());
    }

    @Test
    void loadByRootsMarksAllUnavailableWhenBatchRpcFails() {
        when(runs.batchGetRunMetrics(any(BatchGetRunMetricsRequest.class)))
                .thenThrow(new RpcException("unavailable"));

        Map<String, ExperimentResultMetricAssembler.RootRunMetrics> metrics =
                assembler.loadByRoots(caller("u1", false), List.of("r1", "r2"));

        assertTrue(metrics.get("r1").signedIn());
        assertNull(metrics.get("r1").status());
        assertTrue(metrics.get("r2").signedIn());
        assertNull(metrics.get("r2").status());
        verify(runs, never()).getRun(any());
        verify(runs, never()).getRunCost(any());
    }

    @Test
    void loadByRootsReturnsUnsignedWithoutCallingAgentWhenCallerHasNoUserId() {
        Map<String, ExperimentResultMetricAssembler.RootRunMetrics> metrics =
                assembler.loadByRoots(new AgentAuthSupport.AgentAuthContext(null, null, false, false, null),
                        List.of("r1"));

        assertEquals(1, metrics.size());
        assertEquals(false, metrics.get("r1").signedIn());
        verify(runs, never()).batchGetRunMetrics(any());
    }

    @Test
    void loadsNewMetricsFieldsAndScoreLabelFromBatchItem() {
        when(runs.batchGetRunMetrics(any(BatchGetRunMetricsRequest.class))).thenReturn(
                BatchGetRunMetricsResponse.newBuilder()
                        .addItems(AgentRunMetricsItem.newBuilder()
                                .setId("r1").setFound(true).setStatus("COMPLETED")
                                .setStartedAt("2026-12-01T01:00:00Z")
                                .setCompletedAt("2026-12-01T01:05:00Z")
                                .setTotalCost(0.12).setHasTotalCost(true)
                                .setInputTokens(100).setOutputTokens(50).setCachedTokens(20)
                                .setCostAmount(0.11).setProviderActualCost(0.10)
                                .setProviderCacheDiscount(0.01)
                                .setAbnormalBillingCount(2).setHasAbnormalBilling(true)
                                .setTurns(3).setCallFailureCount(4)
                                .setLlmCallFailureCount(1).setToolCallFailureCount(3)
                                .setJudgeScore(87.5).setHasJudgeScore(true)
                                .setJudgeMaxScore(100).setScoreLabel("87.5/100")
                                .build())
                        .build());

        ExperimentResultMetricAssembler.RootRunMetrics own =
                assembler.loadByRoots(caller("u1", false), List.of("r1")).get("r1");

        assertEquals(100L, own.inputTokens());
        assertEquals(50L, own.outputTokens());
        assertEquals(20L, own.cachedTokens());
        assertEquals(0.11, own.costAmount());
        assertEquals(0.10, own.providerActualCost());
        assertEquals(0.01, own.providerCacheDiscount());
        assertEquals(2, own.abnormalBillingCount());
        assertEquals(true, own.hasAbnormalBilling());
        assertEquals(3, own.turns());
        assertEquals(4, own.callFailureCount());
        assertEquals(1, own.llmCallFailureCount());
        assertEquals(3, own.toolCallFailureCount());
        assertEquals(87.5, own.judgeScore());
        assertEquals(100.0, own.judgeMaxScore());
        assertEquals("87.5/100", own.scoreLabel());
    }

    @Test
    void zeroTurnsLeavesNewCostFieldsNullAndFallsBackToUnrated() {
        when(runs.batchGetRunMetrics(any(BatchGetRunMetricsRequest.class))).thenReturn(
                BatchGetRunMetricsResponse.newBuilder()
                        .addItems(AgentRunMetricsItem.newBuilder()
                                .setId("r1").setFound(true).setStatus("COMPLETED")
                                .build())
                        .build());

        ExperimentResultMetricAssembler.RootRunMetrics own =
                assembler.loadByRoots(caller("u1", false), List.of("r1")).get("r1");

        assertEquals(ExperimentResultMetricAssembler.UNRATED, own.scoreLabel());
        assertNull(own.inputTokens());
        assertNull(own.outputTokens());
        assertNull(own.cachedTokens());
        assertNull(own.costAmount());
        assertNull(own.providerActualCost());
        assertNull(own.providerCacheDiscount());
        assertNull(own.abnormalBillingCount());
        assertNull(own.hasAbnormalBilling());
        assertNull(own.turns());
        assertNull(own.callFailureCount());
        assertNull(own.llmCallFailureCount());
        assertNull(own.toolCallFailureCount());
        assertNull(own.judgeScore());
        assertNull(own.judgeMaxScore());
    }

    @Test
    void readOneUsesBatchPathAndKeepsBlankAndUnsignedShortCircuits() {
        when(runs.batchGetRunMetrics(any(BatchGetRunMetricsRequest.class))).thenReturn(
                BatchGetRunMetricsResponse.newBuilder()
                        .addItems(foundItem("r1", "COMPLETED", "2026-12-01T01:00:00Z",
                                "2026-12-01T01:05:00Z", 0.25))
                        .build());
        when(authSupport.resolve(any())).thenReturn(caller("u1", false));

        ExperimentResultMetricAssembler.RootRunMetrics loaded =
                assembler.loadByRoot(mock(org.springframework.security.core.Authentication.class), "r1");
        assertEquals("COMPLETED", loaded.status());
        assertEquals(0.25, loaded.totalCost());
        assertTrue(loaded.signedIn());
        verify(runs, times(1)).batchGetRunMetrics(any(BatchGetRunMetricsRequest.class));
        verify(runs, never()).getRun(any());
        verify(runs, never()).getRunCost(any());

        ExperimentResultMetricAssembler.RootRunMetrics blank =
                assembler.loadByRoot(mock(org.springframework.security.core.Authentication.class), "  ");
        assertNull(blank.status());
        assertTrue(blank.signedIn());

        when(authSupport.resolve(any())).thenReturn(
                new AgentAuthSupport.AgentAuthContext(null, null, false, false, null));
        ExperimentResultMetricAssembler.RootRunMetrics unsigned =
                assembler.loadByRoot(mock(org.springframework.security.core.Authentication.class), "r1");
        assertNull(unsigned.status());
        assertTrue(!unsigned.signedIn());
        verify(runs, times(1)).batchGetRunMetrics(any(BatchGetRunMetricsRequest.class));
    }

    private static AgentAuthSupport.AgentAuthContext caller(String userId, boolean admin) {
        User user = new User();
        user.setUserId(Long.parseLong(userId.replaceAll("[^0-9]", "1")));
        return new AgentAuthSupport.AgentAuthContext(user, userId, admin, true, null);
    }

    private static AgentRunMetricsItem foundItem(
            String id, String status, String startedAt, String completedAt, double cost) {
        return AgentRunMetricsItem.newBuilder()
                .setId(id)
                .setFound(true)
                .setStatus(status)
                .setStartedAt(startedAt)
                .setCompletedAt(completedAt)
                .setTotalCost(cost)
                .setHasTotalCost(true)
                .build();
    }
}
