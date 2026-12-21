package world.willfrog.alphafrogmicro.frontend.service.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import world.willfrog.agent.platform.capability.ObservabilityTier;
import world.willfrog.alphafrogmicro.agent.idl.AgentRunEventMessage;
import world.willfrog.alphafrogmicro.frontend.model.agent.AgentRunEventResponse;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

class AgentEventEnvelopeMapperTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    @SuppressWarnings("unchecked")
    void basicLlmCallDeltaDropsModelEndpointAndEstimatedTokens() {
        AgentRunEventMessage event = AgentRunEventMessage.newBuilder()
                .setRunId("run-1")
                .setSeq(3)
                .setEventType("LLM_CALL_DELTA")
                .setPayloadJson("""
                        {
                          "model":"qwen-plus",
                          "endpoint":"openrouter",
                          "estimated_output_tokens":16,
                          "display_summary":"delta",
                          "tool_display_name":"searchWeb"
                        }
                        """)
                .build();

        AgentRunEventResponse mapped = AgentEventEnvelopeMapper.fromEventMessage(
                objectMapper, event, ObservabilityTier.BASIC);
        Map<String, Object> payload = mapped.payload();

        assertEquals("delta", payload.get("display_summary"));
        assertEquals("searchWeb", payload.get("tool_display_name"));
        assertFalse(payload.containsKey("model"));
        assertFalse(payload.containsKey("endpoint"));
        assertFalse(payload.containsKey("estimated_output_tokens"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void standardLlmCallDeltaKeepsModelAndTokens() {
        AgentRunEventMessage event = AgentRunEventMessage.newBuilder()
                .setRunId("run-1")
                .setSeq(3)
                .setEventType("LLM_CALL_DELTA")
                .setPayloadJson("""
                        {"model":"qwen-plus","endpoint":"openrouter","estimated_output_tokens":16}
                        """)
                .build();

        Map<String, Object> payload = AgentEventEnvelopeMapper.fromEventMessage(
                objectMapper, event, ObservabilityTier.STANDARD).payload();

        assertEquals("qwen-plus", payload.get("model"));
        assertEquals("openrouter", payload.get("endpoint"));
        assertEquals(16, payload.get("estimated_output_tokens"));
    }
}
