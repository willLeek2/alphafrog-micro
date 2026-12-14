package world.willfrog.alphafrogmicro.frontend.service.agent;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import world.willfrog.agent.platform.capability.ObservabilityTier;
import world.willfrog.alphafrogmicro.frontend.model.agent.AgentCallDetailResponse;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

class AgentCallDetailMapperDisplayTest {

    @Test
    void availableDetail_returnsDisplayFieldsAndPrefersDisplaySummary() throws Exception {
        Map<String, Object> trace = new LinkedHashMap<>();
        trace.put("traceId", "call-1");
        trace.put("toolName", "searchWeb");
        trace.put("success", true);
        trace.put("toolDisplayName", "网页搜索");
        trace.put("displaySummary", "网页搜索「新能源」，命中 2 条外部资讯");
        String blobJson = "{\"type\":\"tool\",\"traceId\":\"call-1\","
                + "\"params\":{\"query\":\"新能源\"},\"output\":\"{\\\"ok\\\":true}\"}";
        AgentCallDetailResponse response = AgentCallDetailMapper.resolveToolDetail(
                trace, "call-1", "run-1", Optional.of(blobJson), ObservabilityTier.STANDARD);
        assertNotNull(response.getTool());
        assertEquals("网页搜索", response.getTool().getDisplayName());
        assertEquals("网页搜索「新能源」，命中 2 条外部资讯", response.getTool().getDisplaySummary());
        assertEquals("Tool searchWeb completed", response.getSummary());
        assertEquals("query=新能源", response.getTool().getParamsSummary());
    }

    @Test
    void blobFallback_suppliesDisplayFieldsWhenTraceLacksThem() {
        Map<String, Object> trace = new LinkedHashMap<>();
        trace.put("traceId", "call-blob");
        trace.put("toolName", "executePython");
        trace.put("success", true);
        trace.put("detailBlobStored", true);
        String blobJson = "{\"type\":\"tool\",\"traceId\":\"call-blob\","
                + "\"params\":{},\"output\":\"{}\","
                + "\"toolDisplayName\":\"Python 计算与绘图\","
                + "\"displaySummary\":\"执行 Python 计算完成（耗时 1.2s）\"}";

        AgentCallDetailResponse response = AgentCallDetailMapper.resolveToolDetail(
                trace, "call-blob", "run-1", Optional.of(blobJson), ObservabilityTier.BASIC);

        assertEquals("Python 计算与绘图", response.getTool().getDisplayName());
        assertEquals("执行 Python 计算完成（耗时 1.2s）", response.getTool().getDisplaySummary());
        assertEquals("Tool executePython completed", response.getSummary());
    }

    @Test
    void expiredDetail_keepsToolDisplayFieldsWithoutRawParamsOrOutput() {
        Map<String, Object> trace = new LinkedHashMap<>();
        trace.put("traceId", "call-2");
        trace.put("toolName", "executePython");
        trace.put("toolDisplayName", "Python 计算与绘图");
        trace.put("displaySummary", "执行 Python 计算完成（生成 2 份图表/数据文件，耗时 1.8s）");
        trace.put("detailBlobStored", true);
        trace.put("phase", "execution");

        AgentCallDetailResponse response = AgentCallDetailMapper.resolveToolDetail(
                trace, "call-2", "run-1", Optional.empty(), ObservabilityTier.BASIC);

        assertEquals(AgentCallDetailResponse.KIND_EXPIRED, response.getDetailKind());
        assertNotNull(response.getTool());
        assertEquals("executePython", response.getTool().getName());
        assertEquals("Python 计算与绘图", response.getTool().getDisplayName());
        assertEquals("执行 Python 计算完成（生成 2 份图表/数据文件，耗时 1.8s）",
                response.getTool().getDisplaySummary());
        assertNull(response.getTool().getParamsSummary());
        assertNull(response.getTool().getOutputPreview());
    }

    @Test
    void displayFields_areScrubbedAndBounded() {
        Map<String, Object> trace = new LinkedHashMap<>();
        trace.put("traceId", "call-3");
        trace.put("toolName", "searchWeb");
        trace.put("success", true);
        trace.put("toolDisplayName", "网页搜索");
        trace.put("displaySummary", "Bearer test-secret-token-123456");
        trace.put("detailBlobStored", false);

        AgentCallDetailResponse response = AgentCallDetailMapper.fromToolTrace(
                trace, "call-3", "run-1", ObservabilityTier.BASIC);

        String summary = response.getTool().getDisplaySummary();
        assertNotNull(summary);
        assertFalse(summary.contains("test-secret-token"));
        assertEquals("Bearer ***REDACTED***", summary);
    }

    @Test
    void basicTierFailure_keepsFailureReasonInTopLevelSummary() {
        Map<String, Object> trace = new LinkedHashMap<>();
        trace.put("traceId", "call-fail");
        trace.put("toolName", "searchWeb");
        trace.put("success", false);
        trace.put("error", "upstream timeout after 10s");
        trace.put("toolDisplayName", "网页搜索");
        trace.put("displaySummary", "外部接口超时，未获取到有效结果");
        trace.put("detailBlobStored", false);

        AgentCallDetailResponse response = AgentCallDetailMapper.fromToolTrace(
                trace, "call-fail", "run-1", ObservabilityTier.BASIC);

        assertEquals("Tool searchWeb failed: upstream timeout after 10s", response.getSummary());
        assertEquals("网页搜索", response.getTool().getDisplayName());
        assertEquals("外部接口超时，未获取到有效结果", response.getTool().getDisplaySummary());
        assertNull(response.getTool().getParamsSummary());
        assertNull(response.getTool().getOutputPreview());
    }

    @Test
    void historicalTraceWithoutDisplayFields_returnsNullAndFallbackSummary() {
        Map<String, Object> trace = new LinkedHashMap<>();
        trace.put("traceId", "call-old");
        trace.put("toolName", "searchWeb");
        trace.put("success", true);
        trace.put("detailBlobStored", false);

        AgentCallDetailResponse response = AgentCallDetailMapper.fromToolTrace(
                trace, "call-old", "run-1", ObservabilityTier.BASIC);

        assertNull(response.getTool().getDisplayName());
        assertNull(response.getTool().getDisplaySummary());
        assertEquals("Tool searchWeb completed", response.getSummary());
    }

    @Test
    void paramsSummary_keepsLegacy120CharTruncation() {
        String longQuery = "q".repeat(200);
        String rendered = AgentCallDetailMapper.summarizeParams("searchWeb", Map.of("query", longQuery));
        assertEquals("query=" + "q".repeat(120) + "...", rendered);
    }
}
