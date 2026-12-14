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
    private ExperimentResultMetricAssembler assembler;

    @BeforeEach
    void setUp() {
        runs = mock(AgentDubboService.class);
        assembler = new ExperimentResultMetricAssembler(mock(AgentAuthSupport.class));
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
