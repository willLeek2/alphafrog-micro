package world.willfrog.agent.platform.display;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import world.willfrog.agent.platform.service.AgentRunEventService;
import world.willfrog.agent.platform.service.AgentRunObservabilityService;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class ToolSummaryRefinerCoordinatorTest {

    private final ToolDisplaySummaryContext context =
            ToolDisplaySummaryContext.forFinish("searchWeb", "网页搜索", Map.of("query", "新能源"),
                    "{\"ok\":true,\"data\":{\"hits\":[{}]}}", true, false, false, null, null, 100L);
    private final ToolDisplaySummaryResult ruleResult =
            new ToolDisplaySummaryResult("网页搜索", "网页搜索「新能源」，命中 1 条外部资讯");

    @Test
    void defaultDisabledSwitch_neverCallsRefinerOrUpdatesTrace() {
        AsyncToolSummaryRefiner refiner = mock(AsyncToolSummaryRefiner.class);
        AgentRunObservabilityService observability = mock(AgentRunObservabilityService.class);
        AgentRunEventService eventService = mock(AgentRunEventService.class);
        ToolSummaryRefinerCoordinator coordinator =
                new ToolSummaryRefinerCoordinator(refiner, observability, eventService, false);
        assertFalse(coordinator.isEnabled());

        coordinator.refineAsync("run-1", "call-1", context, ruleResult);

        verifyNoInteractions(refiner);
        verifyNoInteractions(observability);
        verifyNoInteractions(eventService);
    }

    @Test
    void enabledRefiner_updatesTraceAndPublishesSummaryUpdatedLiveOnly() throws Exception {
        CountDownLatch refined = new CountDownLatch(1);
        AsyncToolSummaryRefiner refiner = (ctx, rule) -> {
            refined.countDown();
            return CompletableFuture.completedFuture(Optional.of(
                    new ToolDisplaySummaryResult("网页搜索", "已找到 1 条新能源相关资讯")));
        };
        AgentRunObservabilityService observability = mock(AgentRunObservabilityService.class);
        when(observability.updateToolDisplaySummary("run-1", "tool-call-9", "已找到 1 条新能源相关资讯"))
                .thenReturn(true);
        AgentRunEventService eventService = mock(AgentRunEventService.class);
        ToolSummaryRefinerCoordinator coordinator =
                new ToolSummaryRefinerCoordinator(refiner, observability, eventService, true);
        assertTrue(coordinator.isEnabled());

        coordinator.refineAsync("run-1", "tool-call-9", context, ruleResult);

        assertTrue(refined.await(2, TimeUnit.SECONDS));
        verify(observability, timeout(2000)).updateToolDisplaySummary("run-1", "tool-call-9", "已找到 1 条新能源相关资讯");
        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> payloadCaptor = ArgumentCaptor.forClass(Map.class);
        verify(eventService, timeout(2000)).publishLiveOnly(eq("run-1"), eq("TOOL_CALL_SUMMARY_UPDATED"),
                payloadCaptor.capture());
        Map<String, Object> payload = payloadCaptor.getValue();
        assertEquals("tool-call-9", payload.get("tool_call_id"));
        assertEquals("已找到 1 条新能源相关资讯", payload.get("display_summary"));
        assertEquals(2, payload.get("summary_version"));
    }

    @Test
    void noopRefinerReturnsEmptyWithoutSideEffects() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        AsyncToolSummaryRefiner noop = (ctx, rule) -> {
            calls.incrementAndGet();
            return new NoopAsyncToolSummaryRefiner().refineAsync(ctx, rule);
        };
        AgentRunObservabilityService observability = mock(AgentRunObservabilityService.class);
        AgentRunEventService eventService = mock(AgentRunEventService.class);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        ToolSummaryRefinerCoordinator coordinator =
                new ToolSummaryRefinerCoordinator(noop, observability, eventService, true, executor);
        coordinator.refineAsync("run-1", "call-1", context, ruleResult);
        executor.shutdown();
        assertTrue(executor.awaitTermination(2, TimeUnit.SECONDS));
        assertEquals(1, calls.get());
        verify(observability, never()).updateToolDisplaySummary(anyString(), anyString(), anyString());
        verify(eventService, never()).publishLiveOnly(anyString(), anyString(), any());
    }

    @Test
    void enabledRefiner_doesNotPublishWhenTraceUpdateFails() throws Exception {
        AsyncToolSummaryRefiner refiner = (ctx, rule) -> CompletableFuture.completedFuture(Optional.of(
                new ToolDisplaySummaryResult("网页搜索", "润色后的摘要")));
        AgentRunObservabilityService observability = mock(AgentRunObservabilityService.class);
        when(observability.updateToolDisplaySummary("run-1", "missing-call", "润色后的摘要")).thenReturn(false);
        AgentRunEventService eventService = mock(AgentRunEventService.class);
        ExecutorService executor = Executors.newSingleThreadExecutor();
        ToolSummaryRefinerCoordinator coordinator =
                new ToolSummaryRefinerCoordinator(refiner, observability, eventService, true, executor);
        coordinator.refineAsync("run-1", "missing-call", context, ruleResult);
        executor.shutdown();
        assertTrue(executor.awaitTermination(2, TimeUnit.SECONDS));
        verify(eventService, never()).publishLiveOnly(anyString(), anyString(), any());
    }
}
