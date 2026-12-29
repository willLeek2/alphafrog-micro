package world.willfrog.agent.tools.router;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;
import world.willfrog.agent.platform.config.AgentLlmProperties;
import world.willfrog.agent.platform.config.StressTestProperties;
import world.willfrog.agent.platform.context.AgentContext;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.agent.platform.exception.RunBudgetException;
import world.willfrog.agent.platform.mapper.AgentRunMapper;
import world.willfrog.agent.platform.service.AgentRunBudgetService;
import world.willfrog.agent.platform.service.AgentRunObservabilityService;
import world.willfrog.agent.platform.treebudget.PerToolCallBudgetStore;
import world.willfrog.agent.tools.compaction.RereadToolHandler;
import world.willfrog.agent.tools.dataanalysis.DatasetQueryTools;
import world.willfrog.agent.tools.dataanalysis.MarketDbQueryTools;
import world.willfrog.agent.tools.dataset.ListMyDataTool;
import world.willfrog.agent.tools.docs.LoadToolGuideTool;
import world.willfrog.agent.tools.finance.FinanceMethodTools;
import world.willfrog.agent.tools.market.MarketDataTools;
import world.willfrog.agent.tools.python.PythonSandboxTools;
import world.willfrog.agent.tools.python.SandboxFileTools;
import world.willfrog.agent.tools.rag.RagTools;
import world.willfrog.agent.tools.search.SearchTools;

import java.util.Map;
import java.util.function.Supplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * ToolRouter 的技能形态文件工具路由与权限二次校验：
 * 六项工具的路由与参数别名、文件工具实现缺失时的稳定不可用信封、权限校验先于预算检查、
 * 技能形态与旧形态（含历史运行）对 allowed_tools、白名单与锁定形态的判定，以及无法识别时失败关闭。
 */
class ToolRouterSkillFileToolsTest {

    private static final String RUN_ID = "run-skill";
    private static final String USER_ID = "user-skill";
    private static final String SKILL_EXT =
            "{\"form_experiment\":{\"applied\":{\"mode\":\"SKILL_ON_DEMAND\"}},"
                    + "\"allowed_tools\":[\"listFiles\",\"readFile\",\"writeFile\",\"editFile\","
                    + "\"deleteFile\",\"grepFiles\",\"executePython\",\"searchWeb\"]}";
    private static final String LEGACY_EXT = "{}";
    private static final String LEGACY_LOCKED_EXT =
            "{\"form_experiment\":{\"applied\":{\"mode\":\"LEGACY_ALL_TOOLS\"}}}";

    private final ObjectMapper objectMapper = new ObjectMapper();
    private AgentRunMapper runMapper;
    private SandboxFileTools sandboxFileTools;
    private AgentRunBudgetService budgetService;
    private ToolResultCacheService cacheService;
    private MarketDataTools marketDataTools;
    private ToolRouter router;

    @BeforeEach
    @SuppressWarnings({"unchecked", "rawtypes"})
    void setUp() {
        AgentContext.setRunId(RUN_ID);
        AgentContext.setUserId(USER_ID);
        runMapper = mock(AgentRunMapper.class);
        sandboxFileTools = mock(SandboxFileTools.class);
        budgetService = mock(AgentRunBudgetService.class);
        cacheService = mock(ToolResultCacheService.class);
        marketDataTools = mock(MarketDataTools.class);
        when(marketDataTools.getStockInfo(anyString()))
                .thenReturn("{\"ok\":true,\"tool\":\"getStockInfo\",\"data\":{},\"error\":null}");
        when(cacheService.executeWithCache(eq("listFiles"), anyMap(), anyString(), any(Supplier.class)))
                .thenAnswer(inv -> passthrough(inv.getArgument(3)));
        for (String tool : new String[] {"readFile", "writeFile", "editFile", "deleteFile", "grepFiles"}) {
            when(cacheService.executeWithCache(eq(tool), anyMap(), anyString(), any(Supplier.class)))
                    .thenAnswer(inv -> passthrough(inv.getArgument(3)));
        }
        when(cacheService.executeWithCache(eq("getStockInfo"), anyMap(), anyString(), any(Supplier.class)))
                .thenAnswer(inv -> passthrough(inv.getArgument(3)));

        router = new ToolRouter(
                marketDataTools,
                mock(RagTools.class),
                mock(SearchTools.class),
                mock(PythonSandboxTools.class),
                mock(DatasetQueryTools.class),
                mock(MarketDbQueryTools.class),
                mock(FinanceMethodTools.class),
                mock(LoadToolGuideTool.class),
                mock(ListMyDataTool.class),
                new AgentLlmProperties(),
                cacheService,
                mock(RereadToolHandler.class),
                mock(AgentRunObservabilityService.class),
                objectMapper,
                new SimpleMeterRegistry(),
                new StressTestProperties());
        ReflectionTestUtils.setField(router, "agentRunMapper", runMapper);
        ReflectionTestUtils.setField(router, "sandboxFileTools", sandboxFileTools);
        ReflectionTestUtils.setField(router, "budgetService", budgetService);
        ReflectionTestUtils.setField(router, "localConfigLoader", null);
        ReflectionTestUtils.setField(router, "toolWeightedLimitService", null);
        ReflectionTestUtils.setField(router, "perToolCallBudgetStore", null);
    }

    @AfterEach
    void tearDown() {
        AgentContext.clear();
    }

    // ------------------------------------------------------------------
    // 六项工具路由与参数别名
    // ------------------------------------------------------------------

    @Test
    void sixFileToolsRouteToSandboxFileToolsWithAliasesAndRawContent() throws Exception {
        stubRunExt(SKILL_EXT);
        stubOkSandboxResults();

        ToolRouter.ToolInvocationResult list = router.invokeWithMeta("listFiles", Map.of(
                "arg0", "notes", "glob", "*.md", "arg2", true, "maxEntries", 123,
                "root", "workspace", "inputRoot", "inpt"));
        assertTrue(list.isSuccess());
        assertTrue(list.isExecuted());
        verify(sandboxFileTools).listFiles("notes", "*.md", true, 123, "workspace", "inpt");

        ToolRouter.ToolInvocationResult read = router.invokeWithMeta("readFile", Map.of(
                "path", "a.txt", "start_line", 2, "byteOffset", 3, "max_lines", 4,
                "root", "workspace", "input_root", "inpt"));
        assertTrue(read.isSuccess());
        assertTrue(read.isExecuted());
        verify(sandboxFileTools).readFile("a.txt", 2, 3, 4, "workspace", "inpt");

        ToolRouter.ToolInvocationResult write = router.invokeWithMeta("writeFile", Map.of(
                "path", "a.txt", "text", "  保留空白\n", "root", "workspace"));
        assertTrue(write.isSuccess());
        assertTrue(write.isExecuted());
        verify(sandboxFileTools).writeFile("a.txt", "  保留空白\n", "workspace", "");

        ToolRouter.ToolInvocationResult edit = router.invokeWithMeta("editFile", Map.of(
                "arg0", "a.txt", "oldText", "旧", "newText", "新", "expectedReplacements", 2));
        assertTrue(edit.isSuccess());
        assertTrue(edit.isExecuted());
        verify(sandboxFileTools).editFile("a.txt", "旧", "新", 2, "", "");

        ToolRouter.ToolInvocationResult delete = router.invokeWithMeta("deleteFile", Map.of(
                "path", "a.txt"));
        assertTrue(delete.isSuccess());
        assertTrue(delete.isExecuted());
        verify(sandboxFileTools).deleteFile("a.txt", "", "");

        ToolRouter.ToolInvocationResult grep = router.invokeWithMeta("grepFiles", Map.of(
                "path", "notes", "query", "关键词", "regex", true,
                "caseSensitive", false, "maxMatches", 50, "inputRoot", "inpt"));
        assertTrue(grep.isSuccess());
        assertTrue(grep.isExecuted());
        verify(sandboxFileTools).grepFiles("notes", "关键词", true, false, 50, "", "inpt");
    }

    @Test
    void missingSandboxFileToolsReturnsWorkspaceAcquireUnavailableForAllSix() throws Exception {
        stubRunExt(SKILL_EXT);
        ReflectionTestUtils.setField(router, "sandboxFileTools", null);
        for (String tool : new String[] {"listFiles", "readFile", "writeFile", "editFile", "deleteFile", "grepFiles"}) {
            ToolRouter.ToolInvocationResult result = router.invokeWithMeta(tool, Map.of("path", "a.txt"));
            JsonNode body = objectMapper.readTree(result.getOutput());
            assertFalse(result.isSuccess(), tool);
            assertEquals(tool, body.path("tool").asText(), tool);
            assertEquals("WORKSPACE_ACQUIRE_UNAVAILABLE", body.path("error").path("code").asText(), tool);
            assertEquals("文件工具暂时不可用，请稍后重试", body.path("error").path("message").asText(), tool);
            assertTrue(body.path("error").path("details").path("retryable").asBoolean(), tool);
            assertFalse(body.path("error").has("retryable"), tool);
        }
    }

    // ------------------------------------------------------------------
    // 权限校验先于预算检查；预算用尽仍报预算错误
    // ------------------------------------------------------------------

    @Test
    void permissionCheckRunsBeforeBudgetAndPerToolConsumption() throws Exception {
        stubRunExt("{\"form_experiment\":{\"applied\":{\"mode\":\"LEGACY_ALL_TOOLS\"}},"
                + "\"tool_call_budgets\":{\"listFiles\":3}}");
        PerToolCallBudgetStore perToolStore = mock(PerToolCallBudgetStore.class);
        ReflectionTestUtils.setField(router, "perToolCallBudgetStore", perToolStore);
        doThrow(new RunBudgetException("tool_call", 10, 10, false))
                .when(budgetService).checkBeforeToolCall();

        ToolRouter.ToolInvocationResult result = router.invokeWithMeta("listFiles", Map.of("path", "a"));

        assertEquals("TOOL_PERMISSION_DENIED", errorCode(result));
        assertFalse(result.isExecuted());
        verify(budgetService, never()).checkBeforeToolCall();
        verify(perToolStore, never()).tryConsume(anyString(), anyInt(), anyString(), anyString(), anyInt());
        verify(sandboxFileTools, never()).listFiles(any(), any(), any(), any(), any(), any());
    }

    @Test
    void budgetExhaustedStillThrowsForPermittedSkillTool() throws Exception {
        stubRunExt(SKILL_EXT);
        doThrow(new RunBudgetException("tool_call", 10, 10, false))
                .when(budgetService).checkBeforeToolCall();

        RunBudgetException thrown = assertThrows(RunBudgetException.class,
                () -> router.invokeWithMeta("listFiles", Map.of("path", "a")));

        assertEquals("tool_call", thrown.getDimension());
        verify(budgetService).checkBeforeToolCall();
        verify(sandboxFileTools, never()).listFiles(any(), any(), any(), any(), any(), any());
    }

    // ------------------------------------------------------------------
    // 权限二次校验场景
    // ------------------------------------------------------------------

    @Test
    void legacyRootAndHistoricalRunWithoutAllowedToolsSkipCheck3ForOldTools() throws Exception {
        // 旧形态根（含空快照重载）缺 allowed_tools：旧工具放行
        stubRunExt(LEGACY_LOCKED_EXT);
        assertTrue(router.invokeWithMeta("getStockInfo", Map.of("tsCode", "000001.SZ")).isSuccess());

        // 历史运行（无 form_experiment）缺 allowed_tools：旧工具放行
        stubRunExt(LEGACY_EXT);
        assertTrue(router.invokeWithMeta("getStockInfo", Map.of("tsCode", "000001.SZ")).isSuccess());
    }

    @Test
    void historicalRunAndLegacyRootStillDenySixFileTools() throws Exception {
        stubRunExt(LEGACY_EXT);
        ToolRouter.ToolInvocationResult historical = router.invokeWithMeta("listFiles", Map.of("path", "a"));
        assertEquals("TOOL_PERMISSION_DENIED", errorCode(historical));
        assertFalse(historical.isExecuted());

        stubRunExt(LEGACY_LOCKED_EXT);
        ToolRouter.ToolInvocationResult legacy = router.invokeWithMeta("readFile", Map.of("path", "a"));
        assertEquals("TOOL_PERMISSION_DENIED", errorCode(legacy));
        assertFalse(legacy.isExecuted());
    }

    @Test
    void skillRootMissingAllowedToolsDeniesEvenWhitelistedFileTool() throws Exception {
        stubRunExt("{\"form_experiment\":{\"applied\":{\"mode\":\"SKILL_ON_DEMAND\"}}}");

        ToolRouter.ToolInvocationResult result = router.invokeWithMeta("listFiles", Map.of("path", "a"));

        assertEquals("TOOL_PERMISSION_DENIED", errorCode(result));
        assertFalse(result.isExecuted());
        verify(sandboxFileTools, never()).listFiles(any(), any(), any(), any(), any(), any());
    }

    @Test
    void skillRootAllowedToolsRestrictsToolsAndWhitelistStillApplies() throws Exception {
        stubRunExt("{\"form_experiment\":{\"applied\":{\"mode\":\"SKILL_ON_DEMAND\"}},"
                + "\"allowed_tools\":[\"listFiles\",\"getStockInfo\"]}");

        assertEquals("TOOL_PERMISSION_DENIED",
                errorCode(router.invokeWithMeta("writeFile", Map.of("path", "a", "content", "x"))));
        // 名单里包含旧工具，但技能形态白名单不允许，仍拒绝
        assertEquals("TOOL_PERMISSION_DENIED",
                errorCode(router.invokeWithMeta("getStockInfo", Map.of("tsCode", "000001.SZ"))));

        stubOkSandboxResults();
        ToolRouter.ToolInvocationResult allowed = router.invokeWithMeta("listFiles", Map.of("path", "a"));
        assertTrue(allowed.isSuccess());
        assertTrue(allowed.isExecuted());
    }

    @Test
    void unrecognizedLockedModeFailsClosedWithPermissionCheckUnavailable() throws Exception {
        stubRunExt("{\"form_experiment\":{\"applied\":{\"mode\":\"WEIRD_MODE\"}},\"allowed_tools\":[\"listFiles\"]}");

        ToolRouter.ToolInvocationResult result = router.invokeWithMeta("listFiles", Map.of("path", "a"));

        assertEquals("TOOL_PERMISSION_CHECK_UNAVAILABLE", errorCode(result));
        assertFalse(result.isExecuted());
        JsonNode body = objectMapper.readTree(result.getOutput());
        assertTrue(body.path("error").path("details").path("retryable").asBoolean());
        assertFalse(body.path("error").has("retryable"));
    }

    @Test
    void missingRunOrInvalidExtOrMissingMapperFailsClosed() throws Exception {
        when(runMapper.findById(RUN_ID)).thenReturn(null);
        ToolRouter.ToolInvocationResult missingRun = router.invokeWithMeta("listFiles", Map.of("path", "a"));
        assertEquals("TOOL_PERMISSION_CHECK_UNAVAILABLE", errorCode(missingRun));
        assertFalse(missingRun.isExecuted());

        AgentRun badExt = new AgentRun();
        badExt.setId(RUN_ID);
        badExt.setExt("not-json");
        when(runMapper.findById(RUN_ID)).thenReturn(badExt);
        ToolRouter.ToolInvocationResult invalidExt = router.invokeWithMeta("listFiles", Map.of("path", "a"));
        assertEquals("TOOL_PERMISSION_CHECK_UNAVAILABLE", errorCode(invalidExt));
        assertFalse(invalidExt.isExecuted());

        ReflectionTestUtils.setField(router, "agentRunMapper", null);
        ToolRouter.ToolInvocationResult noMapper = router.invokeWithMeta("listFiles", Map.of("path", "a"));
        assertEquals("TOOL_PERMISSION_CHECK_UNAVAILABLE", errorCode(noMapper));
        assertFalse(noMapper.isExecuted());
    }

    @Test
    void childRunReadsRootRunExtForLockedModeAndAllowedTools() throws Exception {
        AgentRun childRun = new AgentRun();
        childRun.setId(RUN_ID);
        childRun.setExt("{\"child_run\":true,\"root_run_id\":\"root-1\","
                + "\"allowed_tools\":[\"listFiles\"]}");
        AgentRun rootRun = new AgentRun();
        rootRun.setId("root-1");
        rootRun.setExt(SKILL_EXT);
        when(runMapper.findById(RUN_ID)).thenReturn(childRun);
        when(runMapper.findById("root-1")).thenReturn(rootRun);
        stubOkSandboxResults();

        ToolRouter.ToolInvocationResult result = router.invokeWithMeta("listFiles", Map.of("path", "a"));

        assertTrue(result.isSuccess());
        assertTrue(result.isExecuted());
        ArgumentCaptor<Map<String, Object>> ignored = ArgumentCaptor.forClass(Map.class);
        verify(sandboxFileTools).listFiles(eq("a"), any(), any(), any(), any(), any());
    }

    // ------------------------------------------------------------------
    // 辅助方法
    // ------------------------------------------------------------------

    private void stubRunExt(String ext) {
        AgentRun run = new AgentRun();
        run.setId(RUN_ID);
        run.setExt(ext);
        when(runMapper.findById(RUN_ID)).thenReturn(run);
    }

    private void stubOkSandboxResults() {
        String ok = "{\"ok\":true,\"tool\":\"file\",\"data\":{},\"error\":null}";
        when(sandboxFileTools.listFiles(any(), any(), any(), any(), any(), any())).thenReturn(ok);
        when(sandboxFileTools.readFile(any(), any(), any(), any(), any(), any())).thenReturn(ok);
        when(sandboxFileTools.writeFile(any(), any(), any(), any())).thenReturn(ok);
        when(sandboxFileTools.editFile(any(), any(), any(), any(), any(), any())).thenReturn(ok);
        when(sandboxFileTools.deleteFile(any(), any(), any())).thenReturn(ok);
        when(sandboxFileTools.grepFiles(any(), any(), any(), any(), any(), any(), any())).thenReturn(ok);
    }

    @SuppressWarnings("unchecked")
    private static ToolResultCacheService.CachedToolCallResult passthrough(Object supplier) {
        ToolResultCacheService.ToolExecutionOutcome outcome =
                ((Supplier<ToolResultCacheService.ToolExecutionOutcome>) supplier).get();
        return ToolResultCacheService.CachedToolCallResult.builder()
                .result(outcome.getResult())
                .observabilityResult(outcome.getResult())
                .durationMs(outcome.getDurationMs())
                .success(outcome.isSuccess())
                .build();
    }

    private static String errorCode(ToolRouter.ToolInvocationResult result) throws Exception {
        assertNotNull(result.getOutput());
        return new ObjectMapper().readTree(result.getOutput()).path("error").path("code").asText();
    }
}
