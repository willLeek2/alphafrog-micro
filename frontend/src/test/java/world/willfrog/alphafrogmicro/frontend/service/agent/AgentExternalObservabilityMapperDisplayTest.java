package world.willfrog.alphafrogmicro.frontend.service.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;
import world.willfrog.agent.platform.capability.ObservabilityTier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AgentExternalObservabilityMapperDisplayTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void toolResultRecorded_allowsChineseDisplayFieldsWithSpacesAndPunctuation() {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("source", "wait_member");
        payload.put("todo_id", "todo_1");
        payload.put("tool_name", "executePython");
        payload.put("tool_call_id", "call-1");
        payload.put("tool_display_name", "Python 计算与绘图");
        payload.put("display_summary", "执行 Python 计算完成（生成 2 份图表/数据文件，耗时 1.8s）");
        payload.put("business_success", true);

        Object sanitized = AgentExternalObservabilityMapper.sanitizeDependencyEvent(
                payload, "TOOL_RESULT_RECORDED", ObservabilityTier.BASIC);

        Map<?, ?> map = (Map<?, ?>) sanitized;
        assertEquals("Python 计算与绘图", map.get("tool_display_name"));
        assertEquals("执行 Python 计算完成（生成 2 份图表/数据文件，耗时 1.8s）",
                map.get("display_summary"));
    }

    @Test
    void toolResultRecorded_dropsDisplayFieldLongerThan256AfterRedaction() {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("source", "wait_member");
        payload.put("tool_display_name", "网页搜索");
        payload.put("display_summary", "很长的摘要".repeat(100));

        Object sanitized = AgentExternalObservabilityMapper.sanitizeDependencyEvent(
                payload, "TOOL_RESULT_RECORDED", ObservabilityTier.BASIC);

        Map<?, ?> map = (Map<?, ?>) sanitized;
        assertFalse(map.containsKey("display_summary"));
        assertEquals("网页搜索", map.get("tool_display_name"));
    }

    @Test
    void answerDelta_basicTierKeepsFieldsAndScrubsCredentialWithoutTrim() {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("llm_call_id", "llm_09");
        payload.put("chunk_index", 3);
        payload.put("delta", "  凭证 Bearer test-secret-token-123456 后文\n");
        payload.put("content_chars", 72);
        payload.put("phase", "summarizing");
        payload.put("stage", "final_answer");
        payload.put("reasoning_content", "内部推理不应外泄");
        payload.put("model", "deepseek/deepseek-v4.1-flash-1017");

        Object sanitized = AgentExternalObservabilityMapper.sanitize(
                payload, AgentExternalObservabilityMapper.View.EVENT, ObservabilityTier.BASIC,
                "ANSWER_DELTA");

        Map<?, ?> map = (Map<?, ?>) sanitized;
        assertEquals("llm_09", map.get("llm_call_id"));
        assertEquals(3, map.get("chunk_index"));
        assertEquals(72, map.get("content_chars"));
        assertEquals("summarizing", map.get("phase"));
        assertEquals("final_answer", map.get("stage"));
        String delta = String.valueOf(map.get("delta"));
        assertTrue(delta.startsWith("  凭证 "));
        assertTrue(delta.endsWith(" 后文\n"));
        assertTrue(delta.contains("Bearer ***REDACTED***"));
        assertFalse(delta.contains("test-secret-token"));
        assertFalse(map.containsKey("reasoning_content"));
        assertFalse(map.containsKey("model"));
    }

    @Test
    void toolCallEventsKeepDisplayFieldsAtBasicTier() {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("tool_call_id", "call-2");
        payload.put("tool_name", "searchWeb");
        payload.put("tool_display_name", "网页搜索");
        payload.put("display_summary", "网页搜索「新能源」，命中 2 条外部资讯");
        payload.put("creditsConsumed", 0);

        Object sanitized = AgentExternalObservabilityMapper.parseEvent(
                objectMapper, toJson(payload), "TOOL_CALL_FINISHED", ObservabilityTier.BASIC);

        assertNotNull(sanitized);
        Map<?, ?> map = (Map<?, ?>) sanitized;
        assertEquals("网页搜索", map.get("tool_display_name"));
        assertEquals("网页搜索「新能源」，命中 2 条外部资讯", map.get("display_summary"));
    }

    @Test
    void toolCallSummaryUpdated_liveEventPassesThroughWithScrub() {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("tool_call_id", "call-2");
        payload.put("display_summary", "已找到 1 条 token=secret-value 相关资讯");
        payload.put("summary_version", 2);

        Map<String, Object> sanitized = (Map<String, Object>) AgentExternalObservabilityMapper.parseEvent(
                objectMapper, toJson(payload), "TOOL_CALL_SUMMARY_UPDATED", ObservabilityTier.BASIC);

        assertEquals("call-2", sanitized.get("tool_call_id"));
        assertEquals(2, sanitized.get("summary_version"));
        String summary = String.valueOf(sanitized.get("display_summary"));
        assertTrue(summary.contains("***REDACTED***"));
        assertFalse(summary.contains("secret-value"));
    }

    private String toJson(Map<String, Object> payload) {
        try {
            return objectMapper.writeValueAsString(payload);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
