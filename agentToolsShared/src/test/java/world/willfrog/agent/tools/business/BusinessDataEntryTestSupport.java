package world.willfrog.agent.tools.business;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.mockito.Mockito;
import world.willfrog.agent.platform.capability.RoleCapabilityDefaults;
import world.willfrog.agent.platform.config.AgentLlmProperties;
import world.willfrog.agent.platform.context.AgentContext;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.agent.platform.form.FormArchitecture;
import world.willfrog.agent.platform.mapper.AgentRunMapper;
import world.willfrog.agent.platform.treebudget.PerToolCallBudgetStore;
import world.willfrog.agent.tools.dataanalysis.DatasetQueryTools;
import world.willfrog.agent.tools.dataanalysis.MarketDbQueryTools;
import world.willfrog.agent.tools.dataset.ListMyDataTool;
import world.willfrog.agent.tools.dataset.PromoteDatasetTool;
import world.willfrog.agent.tools.docs.LoadToolGuideTool;
import world.willfrog.agent.tools.finance.FinanceMethodTools;
import world.willfrog.agent.tools.market.MarketDataTools;
import world.willfrog.agent.tools.python.SandboxFileTools;
import world.willfrog.agent.tools.rag.RagTools;
import world.willfrog.agent.tools.search.SearchTools;
import world.willfrog.agent.workflow.AgentRunDatasetRegistry;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 统一业务数据入口单元测试共用装配。 */
final class BusinessDataEntryTestSupport {

    static final ObjectMapper MAPPER = new ObjectMapper();
    static final String RUN_ID = "run-bd-1";
    static final String USER_ID = "user-bd-1";
    static final String ROOT_RUN_ID = "root-bd-1";
    static final String TOOL_CALL_ID = "tool-call-bd-1";

    private BusinessDataEntryTestSupport() {
    }

    static final class Harness {
        final MarketDataTools marketDataTools = mock(MarketDataTools.class);
        final RagTools ragTools = mock(RagTools.class);
        final SearchTools searchTools = mock(SearchTools.class);
        final FinanceMethodTools financeMethodTools = mock(FinanceMethodTools.class);
        final LoadToolGuideTool loadToolGuideTool = mock(LoadToolGuideTool.class);
        final ListMyDataTool listMyDataTool = mock(ListMyDataTool.class);
        final DatasetQueryTools datasetQueryTools = mock(DatasetQueryTools.class);
        final MarketDbQueryTools marketDbQueryTools = mock(MarketDbQueryTools.class);
        final PromoteDatasetTool promoteDatasetTool;
        final SandboxFileTools sandboxFileTools = mock(SandboxFileTools.class);
        final AgentRunMapper agentRunMapper = mock(AgentRunMapper.class);
        final PerToolCallBudgetStore budgetStore = mock(PerToolCallBudgetStore.class);
        final AgentRunDatasetRegistry datasetRegistry = mock(AgentRunDatasetRegistry.class);
        final AgentLlmProperties llmProperties = new AgentLlmProperties();
        final BusinessDataResultShaper shaper;
        final BusinessDataEntryTool entry;

        Harness() {
            this(mock(PromoteDatasetTool.class));
        }

        Harness(PromoteDatasetTool promoteDatasetTool) {
            this.promoteDatasetTool = promoteDatasetTool;
            AgentContext.clear();
            AgentContext.setRunId(RUN_ID);
            AgentContext.setUserId(USER_ID);
            AgentContext.setToolCallId(TOOL_CALL_ID);
            llmProperties.getRuntime().getExecution().setAdjFactorEnabled(true);
            shaper = new BusinessDataResultShaper(MAPPER, datasetRegistry);
            entry = new BusinessDataEntryTool(
                    marketDataTools, ragTools, searchTools, financeMethodTools,
                    loadToolGuideTool, listMyDataTool, datasetQueryTools, marketDbQueryTools,
                    promoteDatasetTool, sandboxFileTools, agentRunMapper, budgetStore,
                    shaper, llmProperties, MAPPER);
            when(budgetStore.tryConsume(anyString(), anyInt(), anyString(), anyString(), anyInt()))
                    .thenReturn(PerToolCallBudgetStore.Decision.CONFIRMED);
            stubWriteOk();
        }

        void stubRun(String runId, String userId, String ext) {
            AgentRun run = new AgentRun();
            run.setId(runId);
            run.setUserId(userId);
            run.setExt(ext);
            when(agentRunMapper.findById(runId)).thenReturn(run);
        }

        void stubSingleSkillRun() {
            stubRun(RUN_ID, USER_ID, skillExt(defaultBudgets(), List.of()));
        }

        void stubWriteOk() {
            Mockito.doAnswer(invocation -> {
                String tool = invocation.getArgument(0);
                String fileName = invocation.getArgument(1);
                byte[] bytes = invocation.getArgument(2);
                Map<String, Object> data = new LinkedHashMap<>();
                data.put("path", "/sandbox/workspace/" + fileName);
                data.put("size_bytes", bytes == null ? 0 : bytes.length);
                data.put("created", true);
                return MAPPER.writeValueAsString(Map.of(
                        "ok", true, "tool", tool, "data", data));
            }).when(sandboxFileTools).writeWorkspaceFileBytes(anyString(), anyString(), any());
        }

        void stubWriteError(String code, String message) {
            Mockito.doReturn(errorEnvelope("queryBusinessData", code, message, Map.of()))
                    .when(sandboxFileTools).writeWorkspaceFileBytes(anyString(), anyString(), any());
        }

        JsonNode execute(String capability, Object params, String outputFileName) {
            Map<String, Object> arguments = new LinkedHashMap<>();
            arguments.put("capability", capability);
            arguments.put("params", params);
            arguments.put("outputFileName", outputFileName);
            try {
                return MAPPER.readTree(entry.execute(arguments));
            } catch (Exception failure) {
                throw new AssertionError("返回不是合法 JSON", failure);
            }
        }
    }

    static Map<String, Integer> defaultBudgets() {
        Map<String, Integer> budgets = new LinkedHashMap<>();
        for (BusinessDataCapability capability : BusinessDataCapability.values()) {
            budgets.put(capability.originalTool(), 50);
        }
        budgets.put("queryBusinessData", 50);
        return budgets;
    }

    static String skillExt(Map<String, Integer> budgets, Collection<String> deniedTools) {
        Map<String, Object> ext = new LinkedHashMap<>();
        ext.put("form_experiment", Map.of("applied", Map.of("mode", FormArchitecture.MODE_SKILL_ON_DEMAND)));
        ext.put("allowed_tools", List.of("queryBusinessData"));
        ext.put("denied_tools", new ArrayList<>(deniedTools));
        ext.put("tool_call_budgets", new LinkedHashMap<>(budgets));
        ext.put("default_tool_call_budget", 50);
        ext.put("turn_generation", 1);
        ext.put("context_json", Map.of());
        return write(ext);
    }

    static String legacyExt() {
        Map<String, Object> ext = new LinkedHashMap<>();
        ext.put("form_experiment", Map.of("applied", Map.of("mode", FormArchitecture.MODE_LEGACY_ALL_TOOLS)));
        ext.put("allowed_tools", List.of("queryBusinessData"));
        ext.put("denied_tools", List.of());
        ext.put("tool_call_budgets", new LinkedHashMap<>(defaultBudgets()));
        ext.put("default_tool_call_budget", 50);
        ext.put("turn_generation", 1);
        return write(ext);
    }

    static Map<String, Integer> roleBudgets(String roleKey) {
        RoleCapabilityDefaults.RoleTemplate template = RoleCapabilityDefaults.roles().get(roleKey);
        Map<String, Integer> budgets = new LinkedHashMap<>(RoleCapabilityDefaults.globalToolCallBudgets());
        if (template != null) {
            budgets.putAll(template.toolCallBudgetOverlays());
        }
        return budgets;
    }

    static List<String> roleDenied(String roleKey) {
        Set<String> denied = new LinkedHashSet<>();
        RoleCapabilityDefaults.RoleTemplate template = RoleCapabilityDefaults.roles().get(roleKey);
        if (template != null && template.deniedTools() != null) {
            denied.addAll(template.deniedTools());
        }
        Map<String, Integer> budgets = roleBudgets(roleKey);
        for (String tool : RoleCapabilityDefaults.PLATFORM_TOOLS) {
            int budget = budgets.getOrDefault(tool, RoleCapabilityDefaults.DEFAULT_TOOL_CALL_BUDGET);
            if (budget <= 0) {
                denied.add(tool);
            }
        }
        return new ArrayList<>(denied);
    }

    static String roleExt(String roleKey) {
        return skillExt(roleBudgets(roleKey), roleDenied(roleKey));
    }

    static Map<String, Object> validParams(String capability) {
        Map<String, Object> params = new LinkedHashMap<>();
        switch (capability) {
            case "stock_info", "stock_sw_industry", "index_info" -> params.put("tsCode", "600519.SH");
            case "stock_daily", "index_daily" -> {
                params.put("tsCode", "600519.SH");
                params.put("startDateStr", "20260101");
                params.put("endDateStr", "20260131");
            }
            case "stock_search", "index_search", "fund_search" -> params.put("keyword", "茅台");
            case "asset_search" -> params.put("query", "茅台");
            case "trading_days_summary" -> {
                params.put("startDate", "20260101");
                params.put("endDate", "20260131");
            }
            case "is_trading_day" -> params.put("date", "20260105");
            case "market_db_query" -> params.put("sql", "SELECT 1");
            case "query_dataset" -> {
                params.put("sql", "SELECT 1");
                params.put("dataset_ids", "1");
            }
            case "exchange_asset_daily" -> {
                params.put("tsCode", "510300.SH");
                params.put("assetType", "etf");
                params.put("startDate", "20260101");
                params.put("endDate", "20260131");
            }
            case "off_exchange_asset_daily", "etf_adj", "listed_asset_share_size" -> {
                params.put("tsCode", "001186.OF");
                params.put("startDate", "20260101");
                params.put("endDate", "20260131");
            }
            case "special_asset_daily" -> {
                params.put("tsCode", "113050.SH");
                params.put("assetType", "cb");
                params.put("startDate", "20260101");
                params.put("endDate", "20260131");
            }
            case "financial_report" -> {
                params.put("tsCode", "600519.SH");
                params.put("reportType", "income");
                params.put("startPeriod", "20250101");
                params.put("endPeriod", "20251231");
            }
            case "announcement_research_search" -> params.put("queryText", "业绩预告");
            case "load_document" -> params.put("ossUrl", "oss://bucket/doc.pdf");
            case "us_market_news" -> params.put("tickers", "AAPL.US");
            case "resolve_finance_methods" -> params.put("query", "市盈率");
            case "load_tool_guide" -> params.put("topic", "python_sandbox");
            case "list_my_data" -> params.put("query_type", "dataset");
            case "promote_dataset" -> {
                params.put("dataset_id", "1");
                params.put("name", "测试对象");
                params.put("description", "统一入口测试");
            }
            default -> throw new IllegalArgumentException("未覆盖的能力参数: " + capability);
        }
        return params;
    }

    static String okEnvelope(String tool, Map<String, Object> data) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("ok", true);
        payload.put("tool", tool);
        payload.put("data", data);
        payload.put("error", null);
        return write(payload);
    }

    static String errorEnvelope(String tool, String code, String message, Map<String, Object> details) {
        Map<String, Object> error = new LinkedHashMap<>();
        error.put("code", code);
        error.put("message", message);
        error.put("details", details == null ? Map.of() : details);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("ok", false);
        payload.put("tool", tool);
        payload.put("data", Map.of());
        payload.put("error", error);
        return write(payload);
    }

    static String write(Object value) {
        try {
            return MAPPER.writeValueAsString(value);
        } catch (Exception failure) {
            throw new AssertionError("序列化失败", failure);
        }
    }

    static JsonNode parse(String text) {
        try {
            return MAPPER.readTree(text);
        } catch (Exception failure) {
            throw new AssertionError("解析 JSON 失败: " + text, failure);
        }
    }

    static void assertError(JsonNode body, String code) {
        assertFalse(body.path("ok").asBoolean(true), "应返回失败信封: " + body);
        assertEquals("queryBusinessData", body.path("tool").asText(), "统一入口工具名");
        assertEquals(code, body.path("error").path("code").asText(), "错误码: " + body);
        assertTrue(body.path("data").isObject(), "失败信封保留 data 对象");
    }

    static AgentRunDatasetRegistry unusedRegistry() {
        return Mockito.mock(AgentRunDatasetRegistry.class);
    }

    /** 构造透传缓存的 ToolRouter 替身缓存服务。 */
    static world.willfrog.agent.tools.router.ToolResultCacheService passthroughCache() {
        world.willfrog.agent.tools.router.ToolResultCacheService cacheService =
                mock(world.willfrog.agent.tools.router.ToolResultCacheService.class);
        when(cacheService.executeWithCache(anyString(), anyMap(), anyString(),
                any(java.util.function.Supplier.class)))
                .thenAnswer(inv -> {
                    java.util.function.Supplier<world.willfrog.agent.tools.router.ToolResultCacheService.ToolExecutionOutcome> supplier =
                            inv.getArgument(3);
                    world.willfrog.agent.tools.router.ToolResultCacheService.ToolExecutionOutcome outcome =
                            supplier.get();
                    return world.willfrog.agent.tools.router.ToolResultCacheService.CachedToolCallResult.builder()
                            .result(outcome.getResult())
                            .observabilityResult(outcome.getResult())
                            .durationMs(outcome.getDurationMs())
                            .success(outcome.isSuccess())
                            .build();
                });
        return cacheService;
    }

    /** 按现有构造参数装配 ToolRouter；可选依赖由调用方用 ReflectionTestUtils 注入。 */
    static world.willfrog.agent.tools.router.ToolRouter newToolRouter(
            world.willfrog.agent.tools.router.ToolResultCacheService cacheService,
            AgentLlmProperties llmProperties) {
        return new world.willfrog.agent.tools.router.ToolRouter(
                mock(MarketDataTools.class),
                mock(RagTools.class),
                mock(SearchTools.class),
                mock(world.willfrog.agent.tools.python.PythonSandboxTools.class),
                mock(DatasetQueryTools.class),
                mock(MarketDbQueryTools.class),
                mock(FinanceMethodTools.class),
                mock(LoadToolGuideTool.class),
                mock(ListMyDataTool.class),
                llmProperties,
                cacheService,
                mock(world.willfrog.agent.tools.compaction.RereadToolHandler.class),
                mock(world.willfrog.agent.platform.service.AgentRunObservabilityService.class),
                MAPPER,
                new io.micrometer.core.instrument.simple.SimpleMeterRegistry(),
                new world.willfrog.agent.platform.config.StressTestProperties());
    }

    /** 构造技能形态运行扩展信息：技能白名单工具与预算均可配置。 */
    static String skillExtWithAllowed(List<String> allowedTools, Map<String, Integer> budgets,
                                      int defaultBudget) {
        Map<String, Object> ext = new LinkedHashMap<>();
        ext.put("form_experiment", Map.of("applied", Map.of("mode", FormArchitecture.MODE_SKILL_ON_DEMAND)));
        ext.put("allowed_tools", new ArrayList<>(allowedTools));
        ext.put("denied_tools", List.of());
        ext.put("tool_call_budgets", new LinkedHashMap<>(budgets));
        ext.put("default_tool_call_budget", defaultBudget);
        ext.put("turn_generation", 1);
        ext.put("context_json", Map.of());
        return write(ext);
    }
}
