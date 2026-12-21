package world.willfrog.agentlangchain.control.dualpool;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import world.willfrog.agent.platform.context.AgentContext;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.agent.platform.service.AgentRunEventService;
import world.willfrog.agentlangchain.execution.LangchainLinearRunPipelineImpl;
import world.willfrog.agentlangchain.execution.LangchainTodoNodeExecutor;
import world.willfrog.agentlangchain.execution.LangchainWorkflowRequest;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DatabaseDualPoolWorkHandlerFinalAnswerClaimTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @AfterEach
    void clearContext() {
        AgentContext.clear();
    }

    private DatabaseDualPoolWorkHandler handler(LangchainLinearRunPipelineImpl runContext,
                                                LangchainTodoNodeExecutor todoNodeExecutor,
                                                AgentRunEventService eventService) {
        FrozenEffectiveSettings frozen = new FrozenEffectiveSettings();
        return new DatabaseDualPoolWorkHandler(
                null, runContext, null, null, todoNodeExecutor, eventService, objectMapper,
                null, null, null, null, null, null, null, null, null, null,
                300, 1000, 5000, 120, frozen);
    }

    private LangchainLinearRunPipelineImpl.DualPoolNodeContext rootContext(
            String runId, LangchainWorkflowRequest request) {
        AgentRun run = new AgentRun();
        run.setId(runId);
        run.setExt("{\"user_goal\":\"查询股价\"}");
        return new LangchainLinearRunPipelineImpl.DualPoolNodeContext(
                run, null, "查询股价", null, request);
    }

    @Test
    void claimRejected_skipsAnswerStreamScopeAndRenewalButStillReturnsAnswer() throws Exception {
        String runId = "run-claim-rejected";
        LangchainLinearRunPipelineImpl runContext = mock(LangchainLinearRunPipelineImpl.class);
        LangchainTodoNodeExecutor todoNodeExecutor = mock(LangchainTodoNodeExecutor.class);
        AgentRunEventService eventService = mock(AgentRunEventService.class);
        LangchainWorkflowRequest request = mock(LangchainWorkflowRequest.class);
        when(runContext.rebuildDualPoolNodeContext(runId)).thenReturn(rootContext(runId, request));
        when(eventService.tryClaimAnswerStream(runId)).thenReturn(null);
        when(todoNodeExecutor.writeFinalAnswer(eq(request), anyList())).thenAnswer(invocation -> {
            assertFalse(AgentContext.isAnswerStreamScopeOpen(),
                    "claim rejected must not open answer stream scope while writing final answer");
            return "完整回答";
        });

        Map<String, Object> result = ReflectionTestUtils.invokeMethod(
                handler(runContext, todoNodeExecutor, eventService),
                "executeFinalAnswer", runId, objectMapper.createObjectNode());

        assertEquals("完整回答", result.get("finalAnswer"));
        assertFalse(AgentContext.isAnswerStreamScopeOpen());
        verify(eventService, never()).startAnswerStreamClaimRenewal(anyString(), anyString());
        verify(eventService, never()).releaseAnswerStreamClaim(anyString(), anyString());
    }

    @Test
    void executeFinalAnswerSyncsSourceRestrictionsFromWorkflowRequest() throws Exception {
        String runId = "run-source-sync";
        LangchainLinearRunPipelineImpl runContext = mock(LangchainLinearRunPipelineImpl.class);
        LangchainTodoNodeExecutor todoNodeExecutor = mock(LangchainTodoNodeExecutor.class);
        AgentRunEventService eventService = mock(AgentRunEventService.class);
        LangchainWorkflowRequest request = mock(LangchainWorkflowRequest.class);
        when(request.getWebSearchEnabled()).thenReturn(true);
        when(request.getWebSearchSources()).thenReturn(List.of("external_info"));
        when(request.getSmartRetrievalEnabled()).thenReturn(true);
        when(request.getRetrievalSources()).thenReturn(List.of("announcement", "research_report"));
        when(runContext.rebuildDualPoolNodeContext(runId)).thenReturn(rootContext(runId, request));
        when(eventService.tryClaimAnswerStream(runId)).thenReturn(null);
        when(todoNodeExecutor.writeFinalAnswer(eq(request), anyList())).thenAnswer(invocation -> {
            assertTrue(AgentContext.isWebSearchEnabled());
            assertEquals(List.of("external_info"), AgentContext.getWebSearchSources());
            assertTrue(AgentContext.isSmartRetrievalEnabled());
            assertEquals(List.of("announcement", "research_report"), AgentContext.getRetrievalSources());
            return "完整回答";
        });

        Map<String, Object> result = ReflectionTestUtils.invokeMethod(
                handler(runContext, todoNodeExecutor, eventService),
                "executeFinalAnswer", runId, objectMapper.createObjectNode());

        assertEquals("完整回答", result.get("finalAnswer"));
        assertTrue(AgentContext.isSmartRetrievalEnabled());
        assertEquals(List.of("announcement", "research_report"), AgentContext.getRetrievalSources());
        assertEquals(List.of("external_info"), AgentContext.getWebSearchSources());
    }

    @Test
    void writeFinalAnswerFailure_stillClosesRenewalAndReleasesClaim() throws Exception {
        String runId = "run-claim-release";
        LangchainLinearRunPipelineImpl runContext = mock(LangchainLinearRunPipelineImpl.class);
        LangchainTodoNodeExecutor todoNodeExecutor = mock(LangchainTodoNodeExecutor.class);
        AgentRunEventService eventService = mock(AgentRunEventService.class);
        LangchainWorkflowRequest request = mock(LangchainWorkflowRequest.class);
        AutoCloseable renewal = mock(AutoCloseable.class);
        when(runContext.rebuildDualPoolNodeContext(runId)).thenReturn(rootContext(runId, request));
        when(eventService.tryClaimAnswerStream(runId)).thenReturn("token-1");
        when(eventService.startAnswerStreamClaimRenewal(runId, "token-1")).thenReturn(renewal);
        when(todoNodeExecutor.writeFinalAnswer(eq(request), anyList())).thenAnswer(invocation -> {
            assertTrue(AgentContext.isAnswerStreamScopeOpen(), "stream scope opens only after claim succeeds");
            throw new IllegalStateException("model crashed");
        });

        assertThrows(RuntimeException.class, () -> ReflectionTestUtils.invokeMethod(
                handler(runContext, todoNodeExecutor, eventService),
                "executeFinalAnswer", runId, objectMapper.createObjectNode()));

        assertFalse(AgentContext.isAnswerStreamScopeOpen());
        verify(renewal).close();
        verify(eventService).releaseAnswerStreamClaim(runId, "token-1");
    }
}
