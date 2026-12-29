package world.willfrog.agent.tools.business;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import world.willfrog.agent.platform.capability.RoleCapabilityDefaults;
import world.willfrog.agent.platform.capability.RunCapabilitySnapshot;
import world.willfrog.agent.platform.config.AgentLlmProperties;
import world.willfrog.agent.platform.context.AgentContext;
import world.willfrog.agent.platform.service.AgentLlmLocalConfigLoader;
import world.willfrog.agent.platform.treebudget.PerToolCallBudgetStore;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 统一业务数据入口：角色权限矩阵、能力开关、次级配额与释放语义。 */
class BusinessDataEntryPermissionTest {

    @AfterEach
    void tearDown() {
        AgentContext.clear();
    }

    // ------------------------------------------------------------------
    // 角色权限矩阵
    // ------------------------------------------------------------------

    @Test
    void rolePermissionMatrixForAllRolesAndCapabilities() {
        List<String> roles = List.of("general_research", "strategy_backtest", "periodic_indicator",
                "chart_visualization", "info_collection", "internal_admin", "internal_admin_readonly");
        for (String role : roles) {
            assertEquals(roles.contains(role), true);
            BusinessDataEntryTestSupport.Harness h = new BusinessDataEntryTestSupport.Harness();
            String ext = BusinessDataEntryTestSupport.roleExt(role);
            h.stubRun(BusinessDataEntryTestSupport.RUN_ID, BusinessDataEntryTestSupport.USER_ID, ext);
            AgentContext.setSmartRetrievalEnabled(true);
            AgentContext.setRetrievalSources(List.of("announcement", "research_report"));
            List<String> denied = BusinessDataEntryTestSupport.roleDenied(role);
            for (BusinessDataCapability capability : BusinessDataCapability.values()) {
                JsonNode body = h.execute(capability.capability(),
                        BusinessDataEntryTestSupport.validParams(capability.capability()), "out.csv");
                boolean expectedDenied = denied.contains(capability.originalTool())
                        || RunCapabilitySnapshot.budgetFor(
                                RunCapabilitySnapshot.parseExtStrict(ext, BusinessDataEntryTestSupport.MAPPER),
                                capability.originalTool()) <= 0;
                if (expectedDenied) {
                    BusinessDataEntryTestSupport.assertError(body, "TOOL_PERMISSION_DENIED");
                    verify(h.budgetStore, never()).tryConsume(
                            anyString(), anyInt(), eq(capability.originalTool()), anyString(), anyInt());
                } else {
                    assertNotEquals("TOOL_PERMISSION_DENIED", body.path("error").path("code").asText(),
                            "角色 " + role + " 应允许能力 " + capability.capability());
                }
            }
        }
    }

    @Test
    void roleSpecificPermissionsMatchPlan() {
        assertTrue(BusinessDataEntryTestSupport.roleDenied("general_research").contains("queryMarketDb"));
        assertFalse(BusinessDataEntryTestSupport.roleDenied("general_research").contains("queryDataset"));

        assertEquals(50, BusinessDataEntryTestSupport.roleBudgets("strategy_backtest").get("queryMarketDb").intValue());
        assertEquals(80, BusinessDataEntryTestSupport.roleBudgets("strategy_backtest").get("queryDataset").intValue());
        assertEquals(100, BusinessDataEntryTestSupport.roleBudgets("strategy_backtest").get("getStockDaily").intValue());
        assertEquals(100, BusinessDataEntryTestSupport.roleBudgets("strategy_backtest").get("getExchangeAssetDaily").intValue());
        assertFalse(BusinessDataEntryTestSupport.roleDenied("strategy_backtest").contains("queryMarketDb"));

        assertFalse(BusinessDataEntryTestSupport.roleDenied("periodic_indicator").contains("queryMarketDb"));
        assertTrue(BusinessDataEntryTestSupport.roleDenied("chart_visualization").contains("queryMarketDb"));

        List<String> infoDenied = BusinessDataEntryTestSupport.roleDenied("info_collection");
        assertTrue(infoDenied.contains("queryMarketDb"));
        assertTrue(infoDenied.contains("queryDataset"));
        assertTrue(infoDenied.contains("listMyData"));
        assertTrue(infoDenied.contains("promoteDatasetToPlatform"));
        assertTrue(infoDenied.contains("executePython"));
        assertTrue(infoDenied.contains("spawnSubAgent"));
        assertEquals(30, BusinessDataEntryTestSupport.roleBudgets("info_collection").get("getUsMarketNews").intValue());
        assertFalse(infoDenied.contains("getUsMarketNews"));

        assertFalse(BusinessDataEntryTestSupport.roleDenied("internal_admin").contains("queryMarketDb"));
        assertFalse(BusinessDataEntryTestSupport.roleDenied("internal_admin_readonly").contains("queryMarketDb"));
    }

    @Test
    void infoCollectionDeniedCapabilitiesFailBeforeQuotaAndOriginalTool() {
        BusinessDataEntryTestSupport.Harness h = new BusinessDataEntryTestSupport.Harness();
        h.stubRun(BusinessDataEntryTestSupport.RUN_ID, BusinessDataEntryTestSupport.USER_ID,
                BusinessDataEntryTestSupport.roleExt("info_collection"));
        for (String capability : List.of("market_db_query", "query_dataset", "list_my_data", "promote_dataset")) {
            JsonNode body = h.execute(capability,
                    BusinessDataEntryTestSupport.validParams(capability), "out.json");
            BusinessDataEntryTestSupport.assertError(body, "TOOL_PERMISSION_DENIED");
            assertEquals(false, body.path("error").path("details").path("retryable").asBoolean(true));
        }
        verify(h.marketDbQueryTools, never()).queryMarketDb(anyString(), anyString());
        verify(h.datasetQueryTools, never()).queryDataset(anyString(), anyString(), anyString());
        verify(h.listMyDataTool, never()).listMyData(anyString(), anyString(), anyString(),
                any(), any(), any(), any(), anyString());
        verify(h.promoteDatasetTool, never()).promoteDatasetToPlatform(anyString(), anyString(), anyString());
        verify(h.budgetStore, never()).tryConsume(anyString(), anyInt(), anyString(), anyString(), anyInt());
    }

    @Test
    void missingRoleSnapshotFieldsFailClosed() {
        String base = BusinessDataEntryTestSupport.skillExt(
                BusinessDataEntryTestSupport.defaultBudgets(), List.of());
        Map<String, Object> parsed = parseMap(base);

        BusinessDataEntryTestSupport.Harness h = new BusinessDataEntryTestSupport.Harness();
        Map<String, Object> noDenied = new LinkedHashMap<>(parsed);
        noDenied.remove("denied_tools");
        h.stubRun(BusinessDataEntryTestSupport.RUN_ID, BusinessDataEntryTestSupport.USER_ID,
                BusinessDataEntryTestSupport.write(noDenied));
        JsonNode deniedBody = h.execute("stock_info", Map.of("tsCode", "600519.SH"), "x.json");
        BusinessDataEntryTestSupport.assertError(deniedBody, "TOOL_PERMISSION_DENIED");
        assertTrue(deniedBody.path("error").path("message").asText().contains("运行权限快照缺少必要字段"));

        Map<String, Object> noBudgets = new LinkedHashMap<>(parsed);
        noBudgets.remove("tool_call_budgets");
        noBudgets.remove("default_tool_call_budget");
        h.stubRun(BusinessDataEntryTestSupport.RUN_ID, BusinessDataEntryTestSupport.USER_ID,
                BusinessDataEntryTestSupport.write(noBudgets));
        JsonNode budgetBody = h.execute("stock_info", Map.of("tsCode", "600519.SH"), "x.json");
        BusinessDataEntryTestSupport.assertError(budgetBody, "TOOL_PERMISSION_DENIED");
        assertTrue(budgetBody.path("error").path("message").asText().contains("运行权限快照缺少必要字段"));

        Map<String, Object> malformed = new LinkedHashMap<>(parsed);
        malformed.put("denied_tools", "getStockInfo");
        h.stubRun(BusinessDataEntryTestSupport.RUN_ID, BusinessDataEntryTestSupport.USER_ID,
                BusinessDataEntryTestSupport.write(malformed));
        BusinessDataEntryTestSupport.assertError(
                h.execute("stock_info", Map.of("tsCode", "600519.SH"), "x.json"),
                "TOOL_PERMISSION_DENIED");
        verify(h.budgetStore, never()).tryConsume(anyString(), anyInt(), anyString(), anyString(), anyInt());
    }

    // ------------------------------------------------------------------
    // 能力开关
    // ------------------------------------------------------------------

    @Test
    void smartRetrievalGateRequiresEnabledFlagAndNonEmptySources() {
        BusinessDataEntryTestSupport.Harness h = new BusinessDataEntryTestSupport.Harness();
        h.stubSingleSkillRun();

        for (String capability : List.of("announcement_research_search", "load_document")) {
            JsonNode disabled = h.execute(capability,
                    BusinessDataEntryTestSupport.validParams(capability), "rag.json");
            BusinessDataEntryTestSupport.assertError(disabled, "CAPABILITY_DISABLED");
            assertEquals("smartRetrieval is disabled for this run or no retrieval sources are selected",
                    disabled.path("error").path("message").asText());
        }

        AgentContext.setSmartRetrievalEnabled(true);
        AgentContext.setRetrievalSources(List.of());
        BusinessDataEntryTestSupport.assertError(
                h.execute("announcement_research_search", Map.of("queryText", "q"), "rag.json"),
                "CAPABILITY_DISABLED");

        AgentContext.setSmartRetrievalEnabled(false);
        AgentContext.setRetrievalSources(List.of("announcement"));
        BusinessDataEntryTestSupport.assertError(
                h.execute("load_document", Map.of("ossUrl", "oss://b/d"), "doc.json"),
                "CAPABILITY_DISABLED");
        verify(h.ragTools, never()).ragSearch(anyString(), anyString(), anyString(), anyString(), anyInt());
        verify(h.ragTools, never()).loadDocument(anyString());
        verify(h.budgetStore, never()).tryConsume(anyString(), anyInt(), anyString(), anyString(), anyInt());

        AgentContext.setSmartRetrievalEnabled(true);
        AgentContext.setRetrievalSources(List.of("announcement"));
        when(h.ragTools.loadDocument("oss://b/d"))
                .thenReturn(BusinessDataEntryTestSupport.okEnvelope("loadDocument", Map.of("content", "ok")));
        JsonNode ok = h.execute("load_document", Map.of("ossUrl", "oss://b/d"), "doc.json");
        assertTrue(ok.path("ok").asBoolean(), ok.toString());
    }

    @Test
    void roleDeniedTakesPrecedenceOverCapabilityGate() {
        BusinessDataEntryTestSupport.Harness h = new BusinessDataEntryTestSupport.Harness();
        Map<String, Integer> budgets = BusinessDataEntryTestSupport.defaultBudgets();
        budgets.put("ragSearch", 0);
        h.stubRun(BusinessDataEntryTestSupport.RUN_ID, BusinessDataEntryTestSupport.USER_ID,
                BusinessDataEntryTestSupport.skillExt(budgets, List.of("ragSearch")));
        // 未开启智能检索，但角色层拒绝优先返回 TOOL_PERMISSION_DENIED
        JsonNode body = h.execute("announcement_research_search", Map.of("queryText", "q"), "rag.json");
        BusinessDataEntryTestSupport.assertError(body, "TOOL_PERMISSION_DENIED");
        verify(h.ragTools, never()).ragSearch(anyString(), anyString(), anyString(), anyString(), anyInt());
    }

    @Test
    void etfAdjDisabledReturnsOriginalCapabilityDisabledPayload() {
        BusinessDataEntryTestSupport.Harness h = new BusinessDataEntryTestSupport.Harness();
        h.stubSingleSkillRun();
        h.llmProperties.getRuntime().getExecution().setAdjFactorEnabled(false);

        JsonNode body = h.execute("etf_adj",
                Map.of("tsCode", "510300.SH", "startDate", "20260101", "endDate", "20260131"), "adj.csv");
        BusinessDataEntryTestSupport.assertError(body, "CAPABILITY_DISABLED");
        assertEquals("ETF adj factor is disabled (adjFactorEnabled=false)",
                body.path("error").path("message").asText());
        assertFalse(body.path("error").path("details").path("adjFactorEnabled").asBoolean(true));
        assertEquals("UNSUPPORTED", body.path("error").path("category").asText());
        verify(h.marketDataTools, never()).getEtfAdj(anyString(), anyString(), anyString());
        verify(h.budgetStore, never()).tryConsume(anyString(), anyInt(), anyString(), anyString(), anyInt());
    }

    @Test
    void etfAdjLocalConfigOverridesProperties() {
        BusinessDataEntryTestSupport.Harness h = new BusinessDataEntryTestSupport.Harness();
        h.stubSingleSkillRun();
        AgentLlmProperties local = new AgentLlmProperties();
        local.getRuntime().getExecution().setAdjFactorEnabled(false);
        AgentLlmLocalConfigLoader loader = mock(AgentLlmLocalConfigLoader.class);
        when(loader.current()).thenReturn(Optional.of(local));
        ReflectionTestUtils.setField(h.entry, "localConfigLoader", loader);

        JsonNode body = h.execute("etf_adj",
                Map.of("tsCode", "510300.SH", "startDate", "20260101", "endDate", "20260131"), "adj.csv");
        BusinessDataEntryTestSupport.assertError(body, "CAPABILITY_DISABLED");
        verify(h.marketDataTools, never()).getEtfAdj(anyString(), anyString(), anyString());
    }

    // ------------------------------------------------------------------
    // 配额
    // ------------------------------------------------------------------

    @Test
    void secondaryQuotaUsesOriginalToolNameBudgetAndOperationId() {
        BusinessDataEntryTestSupport.Harness h = new BusinessDataEntryTestSupport.Harness();
        Map<String, Integer> budgets = BusinessDataEntryTestSupport.defaultBudgets();
        budgets.put("getStockInfo", 7);
        h.stubRun(BusinessDataEntryTestSupport.RUN_ID, BusinessDataEntryTestSupport.USER_ID,
                BusinessDataEntryTestSupport.skillExt(budgets, List.of()));
        when(h.marketDataTools.getStockInfo("600519.SH"))
                .thenReturn(BusinessDataEntryTestSupport.okEnvelope("getStockInfo",
                        Map.of("ts_code", "600519.SH")));

        JsonNode body = h.execute("stock_info", Map.of("tsCode", "600519.SH"), "info.json");
        assertTrue(body.path("ok").asBoolean(), body.toString());
        verify(h.budgetStore).tryConsume(
                eq(BusinessDataEntryTestSupport.RUN_ID), eq(1), eq("getStockInfo"),
                eq("per-tool:run-bd-1:1:getStockInfo:tool-call-bd-1"), eq(7));
    }

    @Test
    void secondaryQuotaExceededDoesNotExecuteOrWrite() {
        BusinessDataEntryTestSupport.Harness h = new BusinessDataEntryTestSupport.Harness();
        Map<String, Integer> budgets = BusinessDataEntryTestSupport.defaultBudgets();
        budgets.put("getStockInfo", 4);
        h.stubRun(BusinessDataEntryTestSupport.RUN_ID, BusinessDataEntryTestSupport.USER_ID,
                BusinessDataEntryTestSupport.skillExt(budgets, List.of()));
        when(h.budgetStore.tryConsume(anyString(), anyInt(), anyString(), anyString(), anyInt()))
                .thenReturn(PerToolCallBudgetStore.Decision.EXCEEDED);

        JsonNode body = h.execute("stock_info", Map.of("tsCode", "600519.SH"), "info.json");
        BusinessDataEntryTestSupport.assertError(body, "TOOL_CALL_BUDGET_EXCEEDED");
        JsonNode details = body.path("error").path("details");
        assertEquals("stock_info", details.path("capability").asText());
        assertEquals("getStockInfo", details.path("original_tool").asText());
        assertEquals(4, details.path("limit").asInt());
        assertFalse(details.path("retryable").asBoolean(true));
        verify(h.marketDataTools, never()).getStockInfo(anyString());
        verify(h.sandboxFileTools, never()).writeWorkspaceFileBytes(anyString(), anyString(), any());
        verify(h.budgetStore, never()).release(anyString(), anyInt(), anyString(), anyString());
    }

    @Test
    void outerQueryBusinessDataBudgetUsesDefaultFiftyAndKeepsOriginalBudgets() {
        Map<String, Object> ext = RunCapabilitySnapshot.parseExtStrict(
                BusinessDataEntryTestSupport.roleExt("strategy_backtest"),
                BusinessDataEntryTestSupport.MAPPER);
        assertEquals(50, RunCapabilitySnapshot.budgetFor(ext, "queryBusinessData"));
        assertNotEquals(Integer.MAX_VALUE, RunCapabilitySnapshot.budgetFor(ext, "queryBusinessData"));
        assertEquals(100, RunCapabilitySnapshot.budgetFor(ext, "getStockDaily"));
        assertEquals(50, RunCapabilitySnapshot.budgetFor(ext, "queryMarketDb"));
        assertFalse(((Map<?, ?>) ext.get("tool_call_budgets")).containsKey("queryBusinessData"));
    }

    // ------------------------------------------------------------------
    // 写文件失败与释放次级配额
    // ------------------------------------------------------------------

    @Test
    void writeStageNotWrittenCodesReleaseSecondaryQuota() {
        BusinessDataEntryTestSupport.Harness h = new BusinessDataEntryTestSupport.Harness();
        h.stubSingleSkillRun();
        when(h.marketDataTools.getStockInfo("600519.SH"))
                .thenReturn(BusinessDataEntryTestSupport.okEnvelope("getStockInfo",
                        Map.of("ts_code", "600519.SH")));
        List<String> codes = List.of(
                "WORKSPACE_BUSY", "WORKSPACE_TOO_LARGE", "WORKSPACE_TOO_MANY_ENTRIES",
                "WORKSPACE_ACQUIRE_UNAVAILABLE", "FILE_TOO_LARGE", "WORKSPACE_DIRTY",
                "WORKSPACE_DELETING", "WORKSPACE_DELETED", "WORKSPACE_OWNERSHIP_MISMATCH",
                "WORKSPACE_IDENTITY_CONFLICT", "WORKSPACE_UNSUPPORTED", "WORKSPACE_RUN_INELIGIBLE",
                "WORKSPACE_NOT_FOUND", "SANDBOX_UNAVAILABLE", "PATH_TRAVERSAL", "EXCLUDED_NAME",
                "SENSITIVE_FILE_FORBIDDEN", "HIDDEN_FILE_FORBIDDEN", "READ_ONLY_ROOT",
                "IS_DIRECTORY", "FINISH_REPLACE_FAILED");
        for (String code : codes) {
            h.stubWriteError(code, "写文件失败：" + code);
            JsonNode body = h.execute("stock_info", Map.of("tsCode", "600519.SH"), "info.json");
            BusinessDataEntryTestSupport.assertError(body, code);
            assertEquals("stock_info", body.path("error").path("details").path("capability").asText());
        }
        verify(h.budgetStore, times(codes.size())).release(
                BusinessDataEntryTestSupport.RUN_ID, 1, "getStockInfo",
                "per-tool:run-bd-1:1:getStockInfo:tool-call-bd-1");
        verify(h.sandboxFileTools, times(codes.size())).writeWorkspaceFileBytes(
                anyString(), anyString(), any());
    }

    @Test
    void finishReleaseFailedCountsAsWrittenAndDoesNotReleaseQuota() {
        BusinessDataEntryTestSupport.Harness h = new BusinessDataEntryTestSupport.Harness();
        h.stubSingleSkillRun();
        when(h.marketDataTools.getStockInfo("600519.SH"))
                .thenReturn(BusinessDataEntryTestSupport.okEnvelope("getStockInfo",
                        Map.of("ts_code", "600519.SH")));
        h.stubWriteError("FINISH_RELEASE_FAILED", "文件已写入，但释放工作区占用失败，请稍后核对文件内容");

        JsonNode body = h.execute("stock_info", Map.of("tsCode", "600519.SH"), "info.json");
        BusinessDataEntryTestSupport.assertError(body, "FINISH_RELEASE_FAILED");
        assertTrue(body.path("error").path("message").asText().contains("文件已写入"));
        verify(h.budgetStore, never()).release(anyString(), anyInt(), anyString(), anyString());
    }

    @Test
    void shaperResultTooLargeReleasesQuotaAndDoesNotWrite() {
        BusinessDataEntryTestSupport.Harness h = new BusinessDataEntryTestSupport.Harness();
        h.stubSingleSkillRun();
        String huge = "a".repeat(BusinessDataResultShaper.RESULT_MAX_BYTES + 100);
        when(h.marketDataTools.getStockInfo("600519.SH"))
                .thenReturn("{\"ok\":true,\"tool\":\"getStockInfo\",\"data\":{\"blob\":\"" + huge + "\"}}");

        JsonNode body = h.execute("stock_info", Map.of("tsCode", "600519.SH"), "info.json");
        BusinessDataEntryTestSupport.assertError(body, "RESULT_TOO_LARGE");
        assertTrue(body.path("error").path("details").path("total_bytes").asLong()
                > BusinessDataResultShaper.RESULT_MAX_BYTES);
        assertTrue(body.path("error").path("details").path("preview_text").asText().length() > 0);
        verify(h.sandboxFileTools, never()).writeWorkspaceFileBytes(anyString(), anyString(), any());
        verify(h.budgetStore).release(
                BusinessDataEntryTestSupport.RUN_ID, 1, "getStockInfo",
                "per-tool:run-bd-1:1:getStockInfo:tool-call-bd-1");
    }

    @Test
    void dataSetResolveFailuresAreNotReleasedButNeverWrite() {
        BusinessDataEntryTestSupport.Harness h = new BusinessDataEntryTestSupport.Harness();
        h.stubSingleSkillRun();
        when(h.marketDataTools.getFinancialReport("600519.SH", "income", "20250101", "20251231"))
                .thenReturn(BusinessDataEntryTestSupport.okEnvelope("getFinancialReport",
                        Map.of("count", 2, "dataset_id", "ds-missing",
                                "rows", 2,
                                "preview_rows", List.of(Map.of("report_type", "income")))));

        JsonNode body = h.execute("financial_report", Map.of("tsCode", "600519.SH",
                "reportType", "income", "startPeriod", "20250101", "endPeriod", "20251231"),
                "report.csv");
        BusinessDataEntryTestSupport.assertError(body, "DATASET_RESOLVE_FAILED");
        verify(h.sandboxFileTools, never()).writeWorkspaceFileBytes(anyString(), anyString(), any());
        verify(h.budgetStore, never()).release(anyString(), anyInt(), anyString(), anyString());
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> parseMap(String json) {
        try {
            return BusinessDataEntryTestSupport.MAPPER.readValue(json, LinkedHashMap.class);
        } catch (Exception failure) {
            throw new AssertionError(failure);
        }
    }

    private static List<String> list(String... values) {
        return new ArrayList<>(List.of(values));
    }
}
