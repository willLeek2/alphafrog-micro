package world.willfrog.alphafrogmicro.frontend.service.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import world.willfrog.agent.platform.capability.ObservabilityTier;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class AgentExternalObservabilityMapperTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void malformedJsonNeverEchoesRawInput() {
        assertNull(AgentExternalObservabilityMapper.parse(
                objectMapper,
                "{broken Cookie: sid=plain-business-secret",
                AgentExternalObservabilityMapper.View.EVENT));
    }

    @Test
    @SuppressWarnings("unchecked")
    void runSnapshotUsesTopLevelAndCompletedItemAllowlists() {
        String snapshot = """
                {
                  "answer":"ok",
                  "status":"COMPLETED",
                  "observability":{"diagnostics":{"httpRequest":{"Authorization":"Bearer secret-token-value"}}},
                  "internal_field":"must-not-leak",
                  "completed_items":[{
                    "todoId":"todo-1","sequence":1,"description":"step","summary":"done",
                    "output":"raw tool output","modelOutput":"raw model output"
                  }]
                }
                """;

        Map<String, Object> mapped = (Map<String, Object>) AgentExternalObservabilityMapper.parse(
                objectMapper, snapshot, AgentExternalObservabilityMapper.View.RUN_SNAPSHOT);

        assertEquals("ok", mapped.get("answer"));
        assertFalse(mapped.containsKey("observability"));
        assertFalse(mapped.containsKey("internal_field"));
        Map<String, Object> item = (Map<String, Object>) ((List<?>) mapped.get("completed_items")).get(0);
        assertEquals("done", item.get("summary"));
        assertFalse(item.containsKey("output"));
        assertFalse(item.containsKey("modelOutput"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void runSnapshotAllowsOnlyNamedRecoveryFields() {
        String snapshot = """
                {
                  "status":"PARTIAL",
                  "recovery_rationale":"safe rationale",
                  "recovery_judge_decision_id":"decision-1",
                  "recovery_raw_http":{"body":"ordinary private payload"},
                  "recovery_output":"full tool output"
                }
                """;

        Map<String, Object> basic = (Map<String, Object>) AgentExternalObservabilityMapper.parse(
                objectMapper, snapshot, AgentExternalObservabilityMapper.View.RUN_SNAPSHOT,
                ObservabilityTier.BASIC);
        assertEquals("PARTIAL", basic.get("status"));
        assertFalse(basic.containsKey("recovery_rationale"));
        assertFalse(basic.containsKey("recovery_judge_decision_id"));
        assertFalse(basic.containsKey("recovery_raw_http"));
        assertFalse(basic.containsKey("recovery_output"));
        assertFalse(basic.toString().contains("ordinary private payload"));
        assertFalse(basic.toString().contains("full tool output"));

        Map<String, Object> extended = (Map<String, Object>) AgentExternalObservabilityMapper.parse(
                objectMapper, snapshot, AgentExternalObservabilityMapper.View.RUN_SNAPSHOT,
                ObservabilityTier.EXTENDED);
        assertEquals("safe rationale", extended.get("recovery_rationale"));
        assertFalse(extended.containsKey("recovery_judge_decision_id"));

        Map<String, Object> admin = (Map<String, Object>) AgentExternalObservabilityMapper.parse(
                objectMapper, snapshot, AgentExternalObservabilityMapper.View.RUN_SNAPSHOT,
                ObservabilityTier.ADMIN);
        assertEquals("safe rationale", admin.get("recovery_rationale"));
        assertEquals("decision-1", admin.get("recovery_judge_decision_id"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void planViewUsesRootAndItemAllowlistsWithoutPlannerReasoningOrToolParameters() {
        Map<String, Object> mapped = (Map<String, Object>) AgentExternalObservabilityMapper.parse(
                objectMapper,
                """
                {
                  "analysis":"full planner reasoning",
                  "executionMode":"DAG",
                  "strategy":{"reasoning":"nested strategy reasoning"},
                  "extractedEntities":["沪深300",{"reasoning":"nested entity reasoning"}],
                  "internalPlannerState":"hidden state",
                  "items":[{
                    "id":"todo-1","sequence":1,"type":"TOOL_CALL","toolName":"searchIndex",
                    "description":"查询指数公开信息",
                    "dependsOn":["todo-0",{"params":{"keyword":"nested dependency query"}}],
                    "parallelizable":true,
                    "params":{"keyword":"private business query"},
                    "reasoning":"full todo reasoning","output":"full tool output"
                  }]
                }
                """,
                AgentExternalObservabilityMapper.View.PLAN);

        assertEquals("DAG", mapped.get("executionMode"));
        assertFalse(mapped.containsKey("strategy"));
        assertEquals(List.of("沪深300"), mapped.get("extractedEntities"));
        assertFalse(mapped.containsKey("analysis"));
        assertFalse(mapped.containsKey("internalPlannerState"));
        Map<String, Object> item = (Map<String, Object>) ((List<?>) mapped.get("items")).get(0);
        assertEquals("查询指数公开信息", item.get("description"));
        assertEquals("searchIndex", item.get("toolName"));
        assertEquals(List.of("todo-0"), item.get("dependsOn"));
        assertFalse(item.containsKey("params"));
        assertFalse(item.containsKey("reasoning"));
        assertFalse(item.containsKey("output"));
        assertFalse(mapped.toString().contains("private business query"));
        assertFalse(mapped.toString().contains("nested dependency query"));
        assertFalse(mapped.toString().contains("nested strategy reasoning"));
        assertFalse(mapped.toString().contains("nested entity reasoning"));
        assertFalse(mapped.toString().contains("full todo reasoning"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void eventViewDropsRawTraceFieldsAndCapsSafePreview() {
        String event = """
                {
                  "todo_id":"todo-1",
                  "params":{"password":"plain"},
                  "output":"raw output",
                  "httpRequest":{"url":"https://example.test/?api_key=secret-value"},
                  "result_preview":"%s"
                }
                """.formatted("x".repeat(AgentCallDetailMapper.PREVIEW_MAX_CHARS + 10));

        Map<String, Object> mapped = (Map<String, Object>) AgentExternalObservabilityMapper.parse(
                objectMapper, event, AgentExternalObservabilityMapper.View.EVENT);

        assertEquals("todo-1", mapped.get("todo_id"));
        assertFalse(mapped.containsKey("params"));
        assertFalse(mapped.containsKey("output"));
        assertFalse(mapped.containsKey("httpRequest"));
        assertEquals(AgentCallDetailMapper.PREVIEW_MAX_CHARS,
                String.valueOf(mapped.get("result_preview")).length());
    }

    @Test
    @SuppressWarnings("unchecked")
    void adminViewPreservesShapeButRedactsKeysAndCredentialValues() {
        Map<String, Object> mapped = (Map<String, Object>) AgentExternalObservabilityMapper.parse(
                objectMapper,
                """
                {"httpRequest":{"Authorization":"Bearer secret-value"},
                 "body":"api_key=secret-value AKIAIOSFODNN7EXAMPLE",
                 "inputTokens":123,"output_tokens":456,
                 "nested":{"openAiApiKey":"nested-secret","xAuthToken":"token-secret"}}
                """,
                AgentExternalObservabilityMapper.View.ADMIN);

        Map<String, Object> request = (Map<String, Object>) mapped.get("httpRequest");
        assertEquals(AgentExternalObservabilityMapper.REDACTION_TEXT, request.get("Authorization"));
        assertTrue(String.valueOf(mapped.get("body")).contains(AgentExternalObservabilityMapper.REDACTION_TEXT));
        assertFalse(mapped.toString().contains("secret-value"));
        assertFalse(mapped.toString().contains("AKIAIOSFODNN7EXAMPLE"));
        assertEquals(123, mapped.get("inputTokens"));
        assertEquals(456, mapped.get("output_tokens"));
        Map<String, Object> nested = (Map<String, Object>) mapped.get("nested");
        assertEquals(AgentExternalObservabilityMapper.REDACTION_TEXT, nested.get("openAiApiKey"));
        assertEquals(AgentExternalObservabilityMapper.REDACTION_TEXT, nested.get("xAuthToken"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void stringScrubRedactsWholeHeaderAndQuotedValuesAcrossDeepLists() {
        assertEquals("Cookie: " + AgentExternalObservabilityMapper.REDACTION_TEXT,
                AgentExternalObservabilityMapper.safePreview(
                        "Cookie: session=first-secret; refresh=second-secret", 10_000));
        assertEquals("body={\"password\":\"" + AgentExternalObservabilityMapper.REDACTION_TEXT + "\"}",
                AgentExternalObservabilityMapper.safePreview(
                        "body={\"password\":\"p@ss word!\"}", 10_000));
        assertEquals("X-Api-Key: " + AgentExternalObservabilityMapper.REDACTION_TEXT,
                AgentExternalObservabilityMapper.safePreview("X-Api-Key: alpha beta", 10_000));
        assertEquals("password=" + AgentExternalObservabilityMapper.REDACTION_TEXT,
                AgentExternalObservabilityMapper.safePreview("password=p@ss word!:", 10_000));

        Map<String, Object> mapped = (Map<String, Object>) AgentExternalObservabilityMapper.parse(
                objectMapper,
                """
                {"nested":[
                  {"openAiApiKey":"list-secret-one"},
                  {"deeper":{"xAuthToken":"list-secret-two"}}
                ]}
                """,
                AgentExternalObservabilityMapper.View.ADMIN);
        assertFalse(mapped.toString().contains("list-secret-one"));
        assertFalse(mapped.toString().contains("list-secret-two"));
        assertTrue(mapped.toString().contains(AgentExternalObservabilityMapper.REDACTION_TEXT));
    }

    @Test
    @SuppressWarnings("unchecked")
    void fourTiersDropFieldsAccordingToObservabilityTier() {
        String payload = """
                {
                  "tool_display_name":"searchWeb",
                  "display_summary":"ok",
                  "model":"qwen-plus",
                  "endpoint":"openrouter",
                  "duration_ms":42,
                  "input_tokens":10,
                  "estimated_output_tokens":8,
                  "params":{"query":"hello"},
                  "output":"long tool body",
                  "actualCost":0.012,
                  "costAmount":"0.012",
                  "recovery_rationale":"retry later",
                  "recovery_judge_decision_id":"decision-9",
                  "thinking":"secret thoughts",
                  "httpRequest":{"Authorization":"Bearer secret"}
                }
                """;

        Map<String, Object> basic = (Map<String, Object>) AgentExternalObservabilityMapper.parse(
                objectMapper, payload, AgentExternalObservabilityMapper.View.EVENT, ObservabilityTier.BASIC,
                "LLM_CALL_DELTA");
        assertEquals("searchWeb", basic.get("tool_display_name"));
        assertEquals("ok", basic.get("display_summary"));
        assertFalse(basic.containsKey("model"));
        assertFalse(basic.containsKey("endpoint"));
        assertFalse(basic.containsKey("duration_ms"));
        assertFalse(basic.containsKey("estimated_output_tokens"));
        assertFalse(basic.containsKey("params"));
        assertFalse(basic.containsKey("actualCost"));
        assertFalse(basic.containsKey("recovery_judge_decision_id"));
        assertFalse(basic.containsKey("thinking"));

        Map<String, Object> standard = (Map<String, Object>) AgentExternalObservabilityMapper.parse(
                objectMapper, payload, AgentExternalObservabilityMapper.View.EVENT, ObservabilityTier.STANDARD);
        assertEquals("qwen-plus", standard.get("model"));
        assertEquals(42, standard.get("duration_ms"));
        assertFalse(standard.containsKey("params"));
        assertFalse(standard.containsKey("actualCost"));
        assertFalse(standard.containsKey("thinking"));

        Map<String, Object> extended = (Map<String, Object>) AgentExternalObservabilityMapper.parse(
                objectMapper, payload, AgentExternalObservabilityMapper.View.EVENT, ObservabilityTier.EXTENDED);
        assertEquals(Map.of("query", "hello"), extended.get("params"));
        assertEquals("long tool body", extended.get("output"));
        assertEquals(0.012, extended.get("actualCost"));
        assertEquals("retry later", extended.get("recovery_rationale"));
        assertFalse(extended.containsKey("thinking"));
        assertFalse(extended.containsKey("httpRequest"));
        assertFalse(extended.containsKey("recovery_judge_decision_id"));

        Map<String, Object> admin = (Map<String, Object>) AgentExternalObservabilityMapper.parse(
                objectMapper, payload, AgentExternalObservabilityMapper.View.EVENT, ObservabilityTier.ADMIN);
        assertEquals("decision-9", admin.get("recovery_judge_decision_id"));
        assertEquals("secret thoughts", admin.get("thinking"));
        Map<String, Object> request = (Map<String, Object>) admin.get("httpRequest");
        assertEquals(AgentExternalObservabilityMapper.REDACTION_TEXT, request.get("Authorization"));
    }

    @Test
    void viewForMapsAdminTierToAdminView() {
        assertEquals(AgentExternalObservabilityMapper.View.ADMIN,
                AgentExternalObservabilityMapper.viewFor(ObservabilityTier.ADMIN,
                        AgentExternalObservabilityMapper.View.PLAN));
        assertEquals(AgentExternalObservabilityMapper.View.PLAN,
                AgentExternalObservabilityMapper.viewFor(ObservabilityTier.BASIC,
                        AgentExternalObservabilityMapper.View.PLAN));
    }

    @Test
    void parseToJsonSerializationFailureReturnsNullWithoutFallback() throws Exception {
        ObjectMapper failingMapper = mock(ObjectMapper.class);
        when(failingMapper.readValue("{\"safe\":true}", Object.class)).thenReturn(Map.of("safe", true));
        when(failingMapper.writeValueAsString(any())).thenThrow(new IllegalStateException("serializer failed"));

        assertNull(AgentExternalObservabilityMapper.parseToJson(
                failingMapper,
                "{\"safe\":true}",
                AgentExternalObservabilityMapper.View.ADMIN));
    }
}
