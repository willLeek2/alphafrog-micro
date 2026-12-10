package world.willfrog.agentlangchain.facade;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.agent.platform.service.AgentRunObservabilityService;
import world.willfrog.agent.platform.service.AgentRunStateStore;
import world.willfrog.alphafrogmicro.agent.idl.GetAgentCallDetailRequest;

import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class LangchainCallDetailFacadeServiceTest {

    private final LangchainRunReadService readService = mock(LangchainRunReadService.class);
    private final AgentRunObservabilityService observabilityService = mock(AgentRunObservabilityService.class);
    private final AgentRunStateStore stateStore = mock(AgentRunStateStore.class);
    private final LangchainCallDetailFacadeService service = new LangchainCallDetailFacadeService(
            readService, observabilityService, stateStore, new ObjectMapper());

    @Test
    void missingRunReturnsStructuredCode() {
        when(readService.requireReadableRun("run-1", "u1"))
                .thenThrow(new IllegalArgumentException("run not found"));

        var response = service.getCallDetail(GetAgentCallDetailRequest.newBuilder()
                .setUserId("u1")
                .setRunId("run-1")
                .setCallId("llm-1")
                .setType("llm")
                .build());

        assertFalse(response.getSuccess());
        assertEquals("RUN_NOT_FOUND", response.getErrorCode());
        assertEquals("运行不存在", response.getMessage());
        assertEquals("", response.getDetailJson());
    }

    @Test
    void returnsBlobFromAgentServiceWithoutFrontendRedisKey() {
        AgentRun run = new AgentRun();
        run.setId("run-1");
        run.setSnapshotJson("{}");
        when(readService.requireReadableRun("run-1", "u1")).thenReturn(run);
        when(observabilityService.loadObservabilityJson("run-1", "{}")).thenReturn("""
                {"diagnostics":{"llmTraces":[{"traceId":"llm-1","model":"qwen-plus","hasError":false}],"toolTraces":[]}}
                """);
        when(stateStore.loadLlmCallDetail("run-1", "llm-1"))
                .thenReturn(Optional.of("{\"type\":\"llm\",\"traceId\":\"llm-1\",\"reasoningText\":\"think\"}"));

        var response = service.getCallDetail(GetAgentCallDetailRequest.newBuilder()
                .setUserId("u1")
                .setRunId("run-1")
                .setCallId("llm-1")
                .setType("llm")
                .build());

        assertTrue(response.getSuccess());
        assertEquals("OK", response.getErrorCode());
        assertEquals("llm", response.getType());
        assertTrue(response.getObservabilityTraceJson().contains("qwen-plus"));
        assertTrue(response.getDetailJson().contains("think"));
        assertEquals("", response.getRawContentJson());
    }

    @Test
    void includeRawLoadsRawContent() {
        AgentRun run = new AgentRun();
        run.setId("run-1");
        run.setSnapshotJson("{}");
        when(readService.requireReadableRunForAdmin("run-1")).thenReturn(run);
        when(observabilityService.loadObservabilityJson("run-1", "{}")).thenReturn("""
                {"diagnostics":{"llmTraces":[{"traceId":"llm-1","model":"qwen-plus"}],"toolTraces":[]}}
                """);
        when(stateStore.loadLlmCallDetail("run-1", "llm-1")).thenReturn(Optional.empty());
        when(stateStore.loadLlmCallRawContent("run-1", "llm-1")).thenReturn(Optional.of("{\"httpRequest\":{}}"));
        when(stateStore.loadLlmCallRawMeta("run-1", "llm-1")).thenReturn(Optional.of("{\"expiresAtMillis\":9}"));

        var response = service.getCallDetail(GetAgentCallDetailRequest.newBuilder()
                .setUserId("admin")
                .setRunId("run-1")
                .setCallId("llm-1")
                .setType("llm")
                .setIsAdmin(true)
                .setIncludeRaw(true)
                .build());

        assertTrue(response.getSuccess());
        assertEquals("{\"httpRequest\":{}}", response.getRawContentJson());
        assertEquals("{\"expiresAtMillis\":9}", response.getRawMetaJson());
    }
}
