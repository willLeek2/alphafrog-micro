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
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** ToolRouter 未执行结果码表与统一入口外层配额释放。 */
class ToolRouterUnexecutedCodesTest {

    @AfterEach
    void tearDown() {
        AgentContext.clear();
    }

    @Test
    void unexecutedResultCodesTableCoversWriteFailuresAndExcludesWrittenResults() throws Exception {
        ToolRouter router = BusinessDataEntryTestSupport.newToolRouter(
                BusinessDataEntryTestSupport.passthroughCache(), new AgentLlmProperties());

        List<String> unexecuted = List.of(
                "CAPABILITY_DISABLED", "MARKET_DB_UNAVAILABLE", "TOOL_CALL_BUDGET_EXCEEDED",
                "TOOL_PERMISSION_DENIED", "TOOL_PERMISSION_CHECK_UNAVAILABLE",
                "WRITE_PERMISSION_DENIED", "READ_ONLY_SCENARIO_FORBIDDEN", "RESULT_TOO_LARGE",
                "WORKSPACE_BUSY", "WORKSPACE_TOO_LARGE", "WORKSPACE_TOO_MANY_ENTRIES",
                "WORKSPACE_ACQUIRE_UNAVAILABLE", "FILE_TOO_LARGE", "WORKSPACE_DIRTY",
                "WORKSPACE_NOT_FOUND", "WORKSPACE_DELETING", "WORKSPACE_DELETED",
                "WORKSPACE_OWNERSHIP_MISMATCH", "WORKSPACE_IDENTITY_CONFLICT",
                "WORKSPACE_UNSUPPORTED", "WORKSPACE_RUN_INELIGIBLE", "SANDBOX_UNAVAILABLE",
                "PATH_TRAVERSAL", "PATH_OUT_OF_SCOPE", "EXCLUDED_NAME",
                "SENSITIVE_FILE_FORBIDDEN", "HIDDEN_FILE_FORBIDDEN", "READ_ONLY_ROOT",
                "IS_DIRECTORY", "SYMLINK_FORBIDDEN", "CHUNK_OUT_OF_ORDER", "CHUNK_TOO_LARGE",
                "UPLOAD_NOT_FOUND", "UPLOAD_SIZE_MISMATCH", "CHECKSUM_MISMATCH",
                "FINISH_REPLACE_FAILED", "OWNERSHIP_NORMALIZATION_FAILED");
        for (String code : unexecuted) {
            assertTrue(ToolRouter.UNEXECUTED_RESULT_CODES.contains(code), "未执行码表缺少 " + code);
            JsonNode envelope = BusinessDataEntryTestSupport.parse(
                    BusinessDataEntryTestSupport.errorEnvelope("queryBusinessData", code, "m", Map.of()));
            Boolean result = ReflectionTestUtils.invokeMethod(router, "isUnexecutedResult", envelope.toString());
            assertTrue(Boolean.TRUE.equals(result), code + " 应判定为未执行");
        }
        List<String> executed = List.of("FINISH_RELEASE_FAILED", "INVALID_ARGUMENT", "SQL_FAILED",
                "TOOL_ERROR", "NO_DATA", "TIMEOUT", "STATEMENT_TIMEOUT");
        for (String code : executed) {
            assertFalse(ToolRouter.UNEXECUTED_RESULT_CODES.contains(code), "不应列入未执行码表: " + code);
            JsonNode envelope = BusinessDataEntryTestSupport.parse(
                    BusinessDataEntryTestSupport.errorEnvelope("queryBusinessData", code, "m", Map.of()));
            Boolean result = ReflectionTestUtils.invokeMethod(router, "isUnexecutedResult", envelope.toString());
            assertFalse(Boolean.TRUE.equals(result), code + " 应判定为已执行");
        }
        assertFalse(Boolean.TRUE.equals(ReflectionTestUtils.invokeMethod(router, "isUnexecutedResult", "not-json")));
        assertFalse(Boolean.TRUE.equals(ReflectionTestUtils.invokeMethod(router, "isUnexecutedResult", "")));
    }

    @Test
    void queryBusinessDataWriteFailureReleasesOuterQuotaAndMarksNotExecuted() throws Exception {
        AgentContext.setRunId("run-x");
        AgentContext.setUserId("user-x");
        AgentContext.setToolCallId("call-1");
        ToolResultCacheService cache = BusinessDataEntryTestSupport.passthroughCache();
        BusinessDataEntryTool entry = mock(BusinessDataEntryTool.class);
        when(entry.execute(anyMap(), any())).thenReturn(BusinessDataEntryTestSupport.errorEnvelope(
                "queryBusinessData", "WORKSPACE_BUSY", "工作区忙", Map.of("retryable", true)));
        PerToolCallBudgetStore store = mock(PerToolCallBudgetStore.class);
        when(store.tryConsume(anyString(), anyInt(), anyString(), anyString(), anyInt()))
                .thenReturn(PerToolCallBudgetStore.Decision.CONFIRMED,
                        PerToolCallBudgetStore.Decision.ALREADY_COUNTED);
        AgentRunMapper mapper = mock(AgentRunMapper.class);
        AgentRun run = new AgentRun();
        run.setId("run-x");
        run.setUserId("user-x");
        run.setExt(BusinessDataEntryTestSupport.skillExtWithAllowed(
                List.of("queryBusinessData"), Map.of("queryBusinessData", 2), 50));
        when(mapper.findById("run-x")).thenReturn(run);

        ToolRouter router = BusinessDataEntryTestSupport.newToolRouter(cache, new AgentLlmProperties());
        ReflectionTestUtils.setField(router, "businessDataEntryTool", entry);
        ReflectionTestUtils.setField(router, "perToolCallBudgetStore", store);
        ReflectionTestUtils.setField(router, "agentRunMapper", mapper);

        ToolRouter.ToolInvocationResult result = router.invokeWithMeta("queryBusinessData",
                queryArgs());

        assertFalse(result.isExecuted());
        assertFalse(result.isSuccess());
        JsonNode body = BusinessDataEntryTestSupport.parse(result.getOutput());
        assertEquals("WORKSPACE_BUSY", body.path("error").path("code").asText());
        verify(store, times(1)).release(
                "run-x", 1, "queryBusinessData", "per-tool:run-x:1:queryBusinessData:call-1");
    }

    @Test
    void queryBusinessDataFinishReleaseFailedCountsAsExecuted() throws Exception {
        AgentContext.setRunId("run-y");
        AgentContext.setUserId("user-y");
        AgentContext.setToolCallId("call-2");
        ToolResultCacheService cache = BusinessDataEntryTestSupport.passthroughCache();
        BusinessDataEntryTool entry = mock(BusinessDataEntryTool.class);
        when(entry.execute(anyMap(), any())).thenReturn(BusinessDataEntryTestSupport.errorEnvelope(
                "queryBusinessData", "FINISH_RELEASE_FAILED", "文件已写入，但释放工作区占用失败", Map.of()));
        PerToolCallBudgetStore store = mock(PerToolCallBudgetStore.class);
        when(store.tryConsume(anyString(), anyInt(), anyString(), anyString(), anyInt()))
                .thenReturn(PerToolCallBudgetStore.Decision.CONFIRMED,
                        PerToolCallBudgetStore.Decision.ALREADY_COUNTED);
        AgentRunMapper mapper = mock(AgentRunMapper.class);
        AgentRun run = new AgentRun();
        run.setId("run-y");
        run.setUserId("user-y");
        run.setExt(BusinessDataEntryTestSupport.skillExtWithAllowed(
                List.of("queryBusinessData"), Map.of("queryBusinessData", 2), 50));
        when(mapper.findById("run-y")).thenReturn(run);

        ToolRouter router = BusinessDataEntryTestSupport.newToolRouter(cache, new AgentLlmProperties());
        ReflectionTestUtils.setField(router, "businessDataEntryTool", entry);
        ReflectionTestUtils.setField(router, "perToolCallBudgetStore", store);
        ReflectionTestUtils.setField(router, "agentRunMapper", mapper);

        ToolRouter.ToolInvocationResult result = router.invokeWithMeta("queryBusinessData", queryArgs());

        assertTrue(result.isExecuted());
        verify(store, never()).release(anyString(), anyInt(), anyString(), anyString());
    }

    @Test
    void queryBusinessDataBusinessFailureCountsAsExecuted() throws Exception {
        AgentContext.setRunId("run-z");
        AgentContext.setUserId("user-z");
        AgentContext.setToolCallId("call-3");
        ToolResultCacheService cache = BusinessDataEntryTestSupport.passthroughCache();
        BusinessDataEntryTool entry = mock(BusinessDataEntryTool.class);
        when(entry.execute(anyMap(), any())).thenReturn(BusinessDataEntryTestSupport.errorEnvelope(
                "queryBusinessData", "INVALID_ARGUMENT", "未知能力", Map.of()));
        PerToolCallBudgetStore store = mock(PerToolCallBudgetStore.class);
        when(store.tryConsume(anyString(), anyInt(), anyString(), anyString(), anyInt()))
                .thenReturn(PerToolCallBudgetStore.Decision.CONFIRMED,
                        PerToolCallBudgetStore.Decision.ALREADY_COUNTED);
        AgentRunMapper mapper = mock(AgentRunMapper.class);
        AgentRun run = new AgentRun();
        run.setId("run-z");
        run.setUserId("user-z");
        run.setExt(BusinessDataEntryTestSupport.skillExtWithAllowed(
                List.of("queryBusinessData"), Map.of("queryBusinessData", 2), 50));
        when(mapper.findById("run-z")).thenReturn(run);

        ToolRouter router = BusinessDataEntryTestSupport.newToolRouter(cache, new AgentLlmProperties());
        ReflectionTestUtils.setField(router, "businessDataEntryTool", entry);
        ReflectionTestUtils.setField(router, "perToolCallBudgetStore", store);
        ReflectionTestUtils.setField(router, "agentRunMapper", mapper);

        ToolRouter.ToolInvocationResult result = router.invokeWithMeta("queryBusinessData", queryArgs());

        assertTrue(result.isExecuted());
        verify(store, never()).release(anyString(), anyInt(), anyString(), anyString());
    }

    @Test
    void missingBusinessDataEntryToolReturnsUnavailableAndReleasesOuterQuota() throws Exception {
        AgentContext.setRunId("run-u");
        AgentContext.setUserId("user-u");
        AgentContext.setToolCallId("call-4");
        ToolResultCacheService cache = BusinessDataEntryTestSupport.passthroughCache();
        PerToolCallBudgetStore store = mock(PerToolCallBudgetStore.class);
        when(store.tryConsume(anyString(), anyInt(), anyString(), anyString(), anyInt()))
                .thenReturn(PerToolCallBudgetStore.Decision.CONFIRMED,
                        PerToolCallBudgetStore.Decision.ALREADY_COUNTED);
        AgentRunMapper mapper = mock(AgentRunMapper.class);
        AgentRun run = new AgentRun();
        run.setId("run-u");
        run.setUserId("user-u");
        run.setExt(BusinessDataEntryTestSupport.skillExtWithAllowed(
                List.of("queryBusinessData"), Map.of("queryBusinessData", 2), 50));
        when(mapper.findById("run-u")).thenReturn(run);

        ToolRouter router = BusinessDataEntryTestSupport.newToolRouter(cache, new AgentLlmProperties());
        ReflectionTestUtils.setField(router, "perToolCallBudgetStore", store);
        ReflectionTestUtils.setField(router, "agentRunMapper", mapper);

        ToolRouter.ToolInvocationResult result = router.invokeWithMeta("queryBusinessData", queryArgs());

        assertFalse(result.isExecuted());
        JsonNode body = BusinessDataEntryTestSupport.parse(result.getOutput());
        assertEquals("WORKSPACE_ACQUIRE_UNAVAILABLE", body.path("error").path("code").asText());
        assertTrue(body.path("error").path("details").path("retryable").asBoolean());
        verify(store, times(1)).release(
                "run-u", 1, "queryBusinessData", "per-tool:run-u:1:queryBusinessData:call-4");
    }

    @Test
    void queryBusinessDataOuterFiftyBudgetExceededDoesNotExecuteOrWrite() throws Exception {
        AgentContext.setRunId("run-budget");
        AgentContext.setUserId("user-budget");
        AgentContext.setToolCallId("call-budget");
        ToolResultCacheService cache = BusinessDataEntryTestSupport.passthroughCache();
        BusinessDataEntryTool entry = mock(BusinessDataEntryTool.class);
        PerToolCallBudgetStore store = mock(PerToolCallBudgetStore.class);
        when(store.tryConsume(anyString(), anyInt(), anyString(), anyString(), anyInt()))
                .thenReturn(PerToolCallBudgetStore.Decision.EXCEEDED);
        AgentRunMapper mapper = mock(AgentRunMapper.class);
        AgentRun run = new AgentRun();
        run.setId("run-budget");
        run.setUserId("user-budget");
        run.setExt(BusinessDataEntryTestSupport.skillExtWithAllowed(
                List.of("queryBusinessData"), Map.of("queryBusinessData", 50), 50));
        when(mapper.findById("run-budget")).thenReturn(run);

        ToolRouter router = BusinessDataEntryTestSupport.newToolRouter(cache, new AgentLlmProperties());
        ReflectionTestUtils.setField(router, "businessDataEntryTool", entry);
        ReflectionTestUtils.setField(router, "perToolCallBudgetStore", store);
        ReflectionTestUtils.setField(router, "agentRunMapper", mapper);

        ToolRouter.ToolInvocationResult result = router.invokeWithMeta("queryBusinessData", queryArgs());

        assertFalse(result.isExecuted());
        assertFalse(result.isSuccess());
        JsonNode body = BusinessDataEntryTestSupport.parse(result.getOutput());
        assertEquals("TOOL_CALL_BUDGET_EXCEEDED", body.path("error").path("code").asText());
        verify(store).tryConsume(
                "run-budget", 1, "queryBusinessData",
                "per-tool:run-budget:1:queryBusinessData:call-budget", 50);
        verify(entry, never()).execute(anyMap(), any());
        verify(store, never()).release(anyString(), anyInt(), anyString(), anyString());
    }

    @Test
    void queryBusinessDataSecondaryQuotaIsConsumedFromToolRouterBranch() throws Exception {
        BusinessDataEntryTestSupport.Harness h = new BusinessDataEntryTestSupport.Harness();
        h.stubSingleSkillRun();
        when(h.marketDataTools.getStockInfo("600519.SH"))
                .thenReturn(BusinessDataEntryTestSupport.okEnvelope("getStockInfo",
                        Map.of("ts_code", "600519.SH")));
        // 入口不注入配额存储，证明次级配额由 ToolRouter 分支传入的发放入口扣减
        ReflectionTestUtils.setField(h.entry, "perToolCallBudgetStore", null);

        PerToolCallBudgetStore routerStore = mock(PerToolCallBudgetStore.class);
        when(routerStore.tryConsume(anyString(), anyInt(), eq("queryBusinessData"), anyString(), anyInt()))
                .thenReturn(PerToolCallBudgetStore.Decision.CONFIRMED,
                        PerToolCallBudgetStore.Decision.ALREADY_COUNTED);
        when(routerStore.tryConsume(anyString(), anyInt(), eq("getStockInfo"), anyString(), anyInt()))
                .thenReturn(PerToolCallBudgetStore.Decision.CONFIRMED);

        ToolRouter router = BusinessDataEntryTestSupport.newToolRouter(
                BusinessDataEntryTestSupport.passthroughCache(), h.llmProperties);
        ReflectionTestUtils.setField(router, "businessDataEntryTool", h.entry);
        ReflectionTestUtils.setField(router, "perToolCallBudgetStore", routerStore);
        ReflectionTestUtils.setField(router, "agentRunMapper", h.agentRunMapper);

        ToolRouter.ToolInvocationResult result = router.invokeWithMeta("queryBusinessData", queryArgs());

        assertTrue(result.isSuccess(), result.getOutput());
        JsonNode body = BusinessDataEntryTestSupport.parse(result.getOutput());
        assertTrue(body.path("ok").asBoolean(), body.toString());
        verify(routerStore).tryConsume(
                BusinessDataEntryTestSupport.RUN_ID, 1, "getStockInfo",
                "per-tool:run-bd-1:1:getStockInfo:tool-call-bd-1", 50);
        verify(h.budgetStore, never()).tryConsume(
                anyString(), anyInt(), anyString(), anyString(), anyInt());
    }

    private static Map<String, Object> queryArgs() {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("tsCode", "600519.SH");
        Map<String, Object> args = new LinkedHashMap<>();
        args.put("capability", "stock_info");
        args.put("params", params);
        args.put("outputFileName", "stock_info.json");
        return args;
    }
}
