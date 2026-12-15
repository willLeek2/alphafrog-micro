package world.willfrog.alphafrogmicro.frontend.service.agent;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import world.willfrog.alphafrogmicro.agent.idl.AgentDubboService;
import world.willfrog.alphafrogmicro.agent.idl.AgentRunResultMessage;
import world.willfrog.alphafrogmicro.agent.idl.GetAgentRunResultRequest;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AgentRunResultCacheServiceTest {

    private AgentDubboService agentDubboService;
    private AgentRunResultCacheService cacheService;

    @BeforeEach
    void setUp() {
        agentDubboService = mock(AgentDubboService.class);
        cacheService = new AgentRunResultCacheService();
        ReflectionTestUtils.setField(cacheService, "agentDubboService", agentDubboService);
        ReflectionTestUtils.setField(cacheService, "cacheTtlSeconds", 30L);
        when(agentDubboService.getResult(any(GetAgentRunResultRequest.class))).thenReturn(
                AgentRunResultMessage.newBuilder()
                        .setId("run-1")
                        .setStatus("COMPLETED")
                        .setObservabilityJson("{\"summary\":{}}")
                        .build()
        );
    }

    @Test
    void getRunResult_shouldCacheWithinTtl() {
        AgentRunResultMessage first = cacheService.getRunResult("u1", "run-1", false);
        AgentRunResultMessage second = cacheService.getRunResult("u1", "run-1", false);

        assertEquals(first, second);
        verify(agentDubboService, times(1)).getResult(any(GetAgentRunResultRequest.class));
    }

    @Test
    void getRunResult_shouldUseDifferentKeysPerUserOrRun() {
        cacheService.getRunResult("u1", "run-1", false);
        cacheService.getRunResult("u2", "run-1", false);
        cacheService.getRunResult("u1", "run-2", false);

        verify(agentDubboService, times(3)).getResult(any(GetAgentRunResultRequest.class));
    }

    @Test
    void getRunResult_shouldIsolateAdminAndNonAdminEntriesForSameRun() {
        cacheService.getRunResult("u1", "run-1", true);
        cacheService.getRunResult("u1", "run-1", false);
        cacheService.getRunResult("u1", "run-1", true);

        var captor = org.mockito.ArgumentCaptor.forClass(GetAgentRunResultRequest.class);
        verify(agentDubboService, times(2)).getResult(captor.capture());
        assertEquals(true, captor.getAllValues().get(0).getIsAdmin());
        assertEquals(false, captor.getAllValues().get(1).getIsAdmin());
    }

    @Test
    void getRunResult_shouldNotCacheNonTerminalResult() {
        AgentRunResultMessage running = AgentRunResultMessage.newBuilder()
                .setId("run-1")
                .setStatus("RECEIVED")
                .setAnswer("执行中")
                .build();
        when(agentDubboService.getResult(any(GetAgentRunResultRequest.class))).thenReturn(running);

        cacheService.getRunResult("u1", "run-1", false);
        cacheService.getRunResult("u1", "run-1", false);

        verify(agentDubboService, times(2)).getResult(any(GetAgentRunResultRequest.class));
    }

    @Test
    void getRunResult_shouldNotCacheTransitionalStatus() {
        AgentRunResultMessage canceling = AgentRunResultMessage.newBuilder()
                .setId("run-1")
                .setStatus("CANCELING")
                .build();
        when(agentDubboService.getResult(any(GetAgentRunResultRequest.class))).thenReturn(canceling);

        cacheService.getRunResult("u1", "run-1", false);
        cacheService.getRunResult("u1", "run-1", false);

        verify(agentDubboService, times(2)).getResult(any(GetAgentRunResultRequest.class));
    }

    @Test
    void getRunResult_shouldCacheTerminalStatuses() {
        List<String> terminalStatuses = List.of("COMPLETED", "PARTIAL", "FAILED", "CANCELED", "EXPIRED");
        for (String status : terminalStatuses) {
            String runId = "run-" + status;
            when(agentDubboService.getResult(any(GetAgentRunResultRequest.class))).thenReturn(
                    AgentRunResultMessage.newBuilder().setId(runId).setStatus(status).build());
            cacheService.getRunResult("u1", runId, false);
            cacheService.getRunResult("u1", runId, false);
        }

        verify(agentDubboService, times(terminalStatuses.size())).getResult(any(GetAgentRunResultRequest.class));
    }

    @Test
    void invalidateRunResult_shouldRemoveBothRoleViewsAndKeepOtherEntries() {
        cacheService.getRunResult("u1", "run-1", false);
        cacheService.getRunResult("u1", "run-1", true);
        cacheService.getRunResult("u1", "run-2", false);
        cacheService.getRunResult("u2", "run-1", false);

        cacheService.invalidateRunResult("u1", "run-1");

        cacheService.getRunResult("u1", "run-1", false);
        cacheService.getRunResult("u1", "run-1", true);
        cacheService.getRunResult("u1", "run-2", false);
        cacheService.getRunResult("u2", "run-1", false);

        verify(agentDubboService, times(6)).getResult(any(GetAgentRunResultRequest.class));
    }

    @Test
    void invalidateRunResult_shouldIgnoreBlankArguments() {
        cacheService.getRunResult("u1", "run-1", false);

        cacheService.invalidateRunResult(null, "run-1");
        cacheService.invalidateRunResult("u1", " ");
        cacheService.invalidateRunResult(null, null);

        cacheService.getRunResult("u1", "run-1", false);
        verify(agentDubboService, times(1)).getResult(any(GetAgentRunResultRequest.class));
    }

    @Test
    void getRunResult_inFlightFetchStartedBeforeInvalidationShouldNotWriteBackStaleTerminalResult() throws Exception {
        CountDownLatch upstreamStarted = new CountDownLatch(1);
        CountDownLatch invalidationDone = new CountDownLatch(1);
        AtomicInteger upstreamCalls = new AtomicInteger();
        when(agentDubboService.getResult(any(GetAgentRunResultRequest.class))).thenAnswer(invocation -> {
            int call = upstreamCalls.incrementAndGet();
            if (call == 1) {
                upstreamStarted.countDown();
                assertTrue(invalidationDone.await(5, TimeUnit.SECONDS));
                return AgentRunResultMessage.newBuilder()
                        .setId("run-1")
                        .setStatus("COMPLETED")
                        .setAnswer("上一轮旧结果")
                        .build();
            }
            return AgentRunResultMessage.newBuilder()
                    .setId("run-1")
                    .setStatus("COMPLETED")
                    .setAnswer("第二轮新结果")
                    .build();
        });

        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<AgentRunResultMessage> staleFetch =
                    executor.submit(() -> cacheService.getRunResult("u1", "run-1", false));
            assertTrue(upstreamStarted.await(5, TimeUnit.SECONDS));
            cacheService.invalidateRunResult("u1", "run-1");
            invalidationDone.countDown();
            assertEquals("上一轮旧结果", staleFetch.get(5, TimeUnit.SECONDS).getAnswer());

            AgentRunResultMessage fresh = cacheService.getRunResult("u1", "run-1", false);
            assertEquals("第二轮新结果", fresh.getAnswer());
            assertEquals(2, upstreamCalls.get());
        } finally {
            executor.shutdownNow();
        }
    }
}
