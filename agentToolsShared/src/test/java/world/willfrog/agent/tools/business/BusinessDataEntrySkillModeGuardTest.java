package world.willfrog.agent.tools.business;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import world.willfrog.agent.platform.config.AgentLlmProperties;
import world.willfrog.agent.platform.context.AgentContext;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.agent.platform.mapper.AgentRunMapper;
import world.willfrog.agent.platform.treebudget.PerToolCallBudgetStore;
import world.willfrog.agent.tools.router.ToolResultCacheService;
import world.willfrog.agent.tools.router.ToolRouter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 统一业务数据入口的形态守卫：仅技能形态根运行可用、子运行继承根运行形态、失败关闭。 */
class BusinessDataEntrySkillModeGuardTest {

    @AfterEach
    void tearDown() {
        AgentContext.clear();
    }

    @Test
    void legacyRootRunIsRejectedWithPermissionDenied() {
        BusinessDataEntryTestSupport.Harness h = new BusinessDataEntryTestSupport.Harness();
        h.stubRun(BusinessDataEntryTestSupport.RUN_ID, BusinessDataEntryTestSupport.USER_ID,
                BusinessDataEntryTestSupport.legacyExt());
        JsonNode body = h.execute("stock_info", Map.of("tsCode", "600519.SH"), "x.json");
        BusinessDataEntryTestSupport.assertError(body, "TOOL_PERMISSION_DENIED");
        verify(h.marketDataTools, never()).getStockInfo(anyString());
        verify(h.budgetStore, never()).tryConsume(anyString(), anyInt(), anyString(), anyString(), anyInt());
    }

    @Test
    void rootRunWithoutFormExperimentIsRejected() {
        BusinessDataEntryTestSupport.Harness h = new BusinessDataEntryTestSupport.Harness();
        Map<String, Object> ext = new LinkedHashMap<>();
        ext.put("allowed_tools", List.of("queryBusinessData"));
        ext.put("denied_tools", List.of());
        ext.put("tool_call_budgets", BusinessDataEntryTestSupport.defaultBudgets());
        ext.put("default_tool_call_budget", 50);
        h.stubRun(BusinessDataEntryTestSupport.RUN_ID, BusinessDataEntryTestSupport.USER_ID,
                BusinessDataEntryTestSupport.write(ext));
        JsonNode body = h.execute("stock_info", Map.of("tsCode", "600519.SH"), "x.json");
        BusinessDataEntryTestSupport.assertError(body, "TOOL_PERMISSION_DENIED");
    }

    @Test
    void childRunInheritsSkillModeAndBudgetsFromRootRun() {
        BusinessDataEntryTestSupport.Harness h = new BusinessDataEntryTestSupport.Harness();
        String childRunId = "child-bd-1";
        AgentContext.setRunId(childRunId);
        AgentContext.setUserId("child-user");
        AgentContext.setToolCallId("child-call");

        Map<String, Object> childExt = new LinkedHashMap<>();
        childExt.put("root_run_id", BusinessDataEntryTestSupport.ROOT_RUN_ID);
        childExt.put("allowed_tools", List.of("queryBusinessData"));
        childExt.put("denied_tools", List.of());
        childExt.put("tool_call_budgets", Map.of("getStockInfo", 3));
        h.stubRun(childRunId, "child-user", BusinessDataEntryTestSupport.write(childExt));
        Map<String, Integer> rootBudgets = BusinessDataEntryTestSupport.defaultBudgets();
        rootBudgets.put("getStockInfo", 9);
        h.stubRun(BusinessDataEntryTestSupport.ROOT_RUN_ID, "root-user",
                BusinessDataEntryTestSupport.skillExt(rootBudgets, List.of()));

        when(h.sandboxFileTools.writeWorkspaceFileBytes(anyString(), anyString(), any()))
                .thenReturn(BusinessDataEntryTestSupport.write(Map.of("ok", true, "tool", "queryBusinessData",
                        "data", Map.of("path", "/sandbox/workspace/x.json", "size_bytes", 2, "created", true))));
        when(h.marketDataTools.getStockInfo("600519.SH"))
                .thenReturn(BusinessDataEntryTestSupport.okEnvelope("getStockInfo",
                        Map.of("ts_code", "600519.SH")));

        JsonNode body = h.execute("stock_info", Map.of("tsCode", "600519.SH"), "x.json");
        assertTrue(body.path("ok").asBoolean(), body.toString());
        // 次级配额按根运行编号与根运行预算扣减
        verify(h.budgetStore).tryConsume(
                eq(BusinessDataEntryTestSupport.ROOT_RUN_ID), eq(1), eq("getStockInfo"),
                eq("per-tool:" + BusinessDataEntryTestSupport.ROOT_RUN_ID
                        + ":1:getStockInfo:child-call"), eq(9));
    }

    @Test
    void debugOverrideSkillModeRunIsAllowed() {
        BusinessDataEntryTestSupport.Harness h = new BusinessDataEntryTestSupport.Harness();
        Map<String, Object> ext = parseMap(BusinessDataEntryTestSupport.skillExt(
                BusinessDataEntryTestSupport.defaultBudgets(), List.of()));
        @SuppressWarnings("unchecked")
        Map<String, Object> form = (Map<String, Object>) ext.get("form_experiment");
        form.put("debug_override", true);
        ext.put("form_experiment", form);
        ext.put("debug_override", true);
        h.stubRun(BusinessDataEntryTestSupport.RUN_ID, BusinessDataEntryTestSupport.USER_ID,
                BusinessDataEntryTestSupport.write(ext));
        when(h.marketDataTools.getStockInfo("600519.SH"))
                .thenReturn(BusinessDataEntryTestSupport.okEnvelope("getStockInfo",
                        Map.of("ts_code", "600519.SH")));

        JsonNode body = h.execute("stock_info", Map.of("tsCode", "600519.SH"), "x.json");
        assertTrue(body.path("ok").asBoolean(), body.toString());
        verify(h.marketDataTools).getStockInfo("600519.SH");
    }

    @Test
    void unreadableOrMissingRunExtFailsClosedAsPermissionCheckUnavailable() {
        BusinessDataEntryTestSupport.Harness h = new BusinessDataEntryTestSupport.Harness();

        h.stubRun(BusinessDataEntryTestSupport.RUN_ID, BusinessDataEntryTestSupport.USER_ID, "not-json");
        JsonNode invalidExt = h.execute("stock_info", Map.of("tsCode", "600519.SH"), "x.json");
        BusinessDataEntryTestSupport.assertError(invalidExt, "TOOL_PERMISSION_CHECK_UNAVAILABLE");
        assertTrue(invalidExt.path("error").path("details").path("retryable").asBoolean());

        h.stubRun(BusinessDataEntryTestSupport.RUN_ID, BusinessDataEntryTestSupport.USER_ID, "");
        JsonNode emptyExt = h.execute("stock_info", Map.of("tsCode", "600519.SH"), "x.json");
        BusinessDataEntryTestSupport.assertError(emptyExt, "TOOL_PERMISSION_CHECK_UNAVAILABLE");

        when(h.agentRunMapper.findById("missing-run")).thenReturn(null);
        AgentContext.setRunId("missing-run");
        JsonNode missingRun = h.execute("stock_info", Map.of("tsCode", "600519.SH"), "x.json");
        BusinessDataEntryTestSupport.assertError(missingRun, "TOOL_PERMISSION_CHECK_UNAVAILABLE");

        AgentContext.setRunId(BusinessDataEntryTestSupport.RUN_ID);
        Map<String, Object> malformedForm = parseMap(BusinessDataEntryTestSupport.skillExt(
                BusinessDataEntryTestSupport.defaultBudgets(), List.of()));
        malformedForm.put("form_experiment", Map.of("applied", Map.of("mode", "UNKNOWN_MODE")));
        h.stubRun(BusinessDataEntryTestSupport.RUN_ID, BusinessDataEntryTestSupport.USER_ID,
                BusinessDataEntryTestSupport.write(malformedForm));
        JsonNode malformed = h.execute("stock_info", Map.of("tsCode", "600519.SH"), "x.json");
        BusinessDataEntryTestSupport.assertError(malformed, "TOOL_PERMISSION_CHECK_UNAVAILABLE");
        verify(h.marketDataTools, never()).getStockInfo(anyString());
    }

    @Test
    void childRunWithMissingRootRunFailsClosed() {
        BusinessDataEntryTestSupport.Harness h = new BusinessDataEntryTestSupport.Harness();
        AgentContext.setRunId("child-orphan");
        Map<String, Object> childExt = new LinkedHashMap<>();
        childExt.put("root_run_id", "root-missing");
        childExt.put("allowed_tools", List.of("queryBusinessData"));
        h.stubRun("child-orphan", BusinessDataEntryTestSupport.USER_ID,
                BusinessDataEntryTestSupport.write(childExt));
        when(h.agentRunMapper.findById("root-missing")).thenReturn(null);

        JsonNode body = h.execute("stock_info", Map.of("tsCode", "600519.SH"), "x.json");
        BusinessDataEntryTestSupport.assertError(body, "TOOL_PERMISSION_CHECK_UNAVAILABLE");
    }

    @Test
    void toolRouterRejectsQueryBusinessDataWhenNotInAllowedTools() {
        AgentContext.setRunId("run-router-1");
        AgentContext.setUserId("user-router-1");
        AgentContext.setToolCallId("call-router-1");
        String ext = BusinessDataEntryTestSupport.skillExtWithAllowed(
                List.of("readFile"), Map.of("queryBusinessData", 2), 50);
        AgentRunMapper mapper = mock(AgentRunMapper.class);
        AgentRun run = new AgentRun();
        run.setId("run-router-1");
        run.setUserId("user-router-1");
        run.setExt(ext);
        when(mapper.findById("run-router-1")).thenReturn(run);
        BusinessDataEntryTool entry = mock(BusinessDataEntryTool.class);
        ToolResultCacheService cache = BusinessDataEntryTestSupport.passthroughCache();
        ToolRouter router = BusinessDataEntryTestSupport.newToolRouter(cache, new AgentLlmProperties());
        ReflectionTestUtils.setField(router, "agentRunMapper", mapper);
        ReflectionTestUtils.setField(router, "businessDataEntryTool", entry);

        ToolRouter.ToolInvocationResult result = router.invokeWithMeta("queryBusinessData",
                Map.of("capability", "stock_info", "params", Map.of("tsCode", "600519.SH"),
                        "outputFileName", "x.json"));

        JsonNode body = BusinessDataEntryTestSupport.parse(result.getOutput());
        assertEquals("TOOL_PERMISSION_DENIED", body.path("error").path("code").asText());
        assertFalse(result.isExecuted());
        verify(entry, never()).execute(any());
    }

    @Test
    void toolRouterRejectsQueryBusinessDataWhenAllowedToolsMissingInSkillMode() {
        AgentContext.setRunId("run-router-2");
        AgentContext.setUserId("user-router-2");
        AgentContext.setToolCallId("call-router-2");
        Map<String, Object> ext = parseMap(BusinessDataEntryTestSupport.skillExtWithAllowed(
                List.of("readFile"), Map.of("queryBusinessData", 2), 50));
        ext.remove("allowed_tools");
        AgentRunMapper mapper = mock(AgentRunMapper.class);
        AgentRun run = new AgentRun();
        run.setId("run-router-2");
        run.setUserId("user-router-2");
        run.setExt(BusinessDataEntryTestSupport.write(ext));
        when(mapper.findById("run-router-2")).thenReturn(run);
        BusinessDataEntryTool entry = mock(BusinessDataEntryTool.class);
        ToolResultCacheService cache = BusinessDataEntryTestSupport.passthroughCache();
        ToolRouter router = BusinessDataEntryTestSupport.newToolRouter(cache, new AgentLlmProperties());
        ReflectionTestUtils.setField(router, "agentRunMapper", mapper);
        ReflectionTestUtils.setField(router, "businessDataEntryTool", entry);

        ToolRouter.ToolInvocationResult result = router.invokeWithMeta("queryBusinessData",
                Map.of("capability", "stock_info", "params", Map.of("tsCode", "600519.SH"),
                        "outputFileName", "x.json"));

        JsonNode body = BusinessDataEntryTestSupport.parse(result.getOutput());
        assertEquals("TOOL_PERMISSION_DENIED", body.path("error").path("code").asText());
        verify(entry, never()).execute(any());
    }

    @Test
    void toolRouterRejectsQueryBusinessDataInLegacyMode() {
        AgentContext.setRunId("run-router-3");
        AgentContext.setUserId("user-router-3");
        AgentContext.setToolCallId("call-router-3");
        AgentRunMapper mapper = mock(AgentRunMapper.class);
        AgentRun run = new AgentRun();
        run.setId("run-router-3");
        run.setUserId("user-router-3");
        run.setExt(BusinessDataEntryTestSupport.legacyExt());
        when(mapper.findById("run-router-3")).thenReturn(run);
        BusinessDataEntryTool entry = mock(BusinessDataEntryTool.class);
        ToolResultCacheService cache = BusinessDataEntryTestSupport.passthroughCache();
        ToolRouter router = BusinessDataEntryTestSupport.newToolRouter(cache, new AgentLlmProperties());
        ReflectionTestUtils.setField(router, "agentRunMapper", mapper);
        ReflectionTestUtils.setField(router, "businessDataEntryTool", entry);

        ToolRouter.ToolInvocationResult result = router.invokeWithMeta("queryBusinessData",
                Map.of("capability", "stock_info", "params", Map.of("tsCode", "600519.SH"),
                        "outputFileName", "x.json"));

        JsonNode body = BusinessDataEntryTestSupport.parse(result.getOutput());
        assertEquals("TOOL_PERMISSION_DENIED", body.path("error").path("code").asText());
        verify(entry, never()).execute(any());
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> parseMap(String json) {
        try {
            return BusinessDataEntryTestSupport.MAPPER.readValue(json, LinkedHashMap.class);
        } catch (Exception failure) {
            throw new AssertionError(failure);
        }
    }
}
