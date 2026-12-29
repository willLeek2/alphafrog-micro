package world.willfrog.agent.platform.capability;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 六类预置业务角色的默认权限。配置中心有覆盖时只填写与这里不同的条目。
 */
public final class RoleCapabilityDefaults {

    public static final int DEFAULT_TOOL_CALL_BUDGET = 50;

    /** 未在角色模板或单账号覆盖中配置来源时，默认允许的搜索渠道与知识库文档类型。 */
    public static final List<String> DEFAULT_SEARCH_SOURCES = List.of("external_info");
    public static final List<String> DEFAULT_RETRIEVAL_SOURCES = List.of("announcement", "research_report");

    public static final String SECTION_RUN_TRACE = "run_trace";
    public static final String SECTION_FETCH_TASK = "fetch_task";
    public static final String SECTION_COST_AUDIT = "cost_audit";
    public static final String SECTION_OPS_OVERVIEW = "ops_overview";
    public static final List<String> ALL_ADMIN_CONSOLE_SECTIONS = List.of(
            SECTION_RUN_TRACE, SECTION_FETCH_TASK, SECTION_COST_AUDIT, SECTION_OPS_OVERVIEW);
    /** 内置只读管理员默认可打开运行轨迹和抓取任务，不能写入。 */
    public static final List<String> READONLY_ADMIN_CONSOLE_SECTIONS = List.of(
            SECTION_RUN_TRACE, SECTION_FETCH_TASK);

    public static final List<String> PLATFORM_TOOLS = List.of(
            "getStockInfo",
            "getStockDaily",
            "getStockSwIndustryInfo",
            "searchStock",
            "searchFund",
            "getIndexInfo",
            "getIndexDaily",
            "searchIndex",
            "searchAssetInfo",
            "getUsMarketNews",
            "getTradingDaysSummary",
            "isTradingDay",
            "getExchangeAssetDaily",
            "getOffExchangeAssetDaily",
            "getEtfAdj",
            "getListedAssetShareSize",
            "getFinancialReport",
            "getSpecialAssetDaily",
            "ragSearch",
            "loadDocument",
            "searchWeb",
            "executePython",
            "queryDataset",
            "queryMarketDb",
            "resolveFinanceMethods",
            "loadToolGuide",
            "rereadToolResult",
            "listMyData",
            "promoteDatasetToPlatform",
            "exportMarketHistory",
            "getPortfolioSiloSnapshot",
            "spawnSubAgent",
            "waitForSubAgent"
    );

    public static final List<String> DAILY_MARKET_TOOLS = List.of(
            "getStockDaily",
            "getIndexDaily",
            "getExchangeAssetDaily",
            "getOffExchangeAssetDaily",
            "getSpecialAssetDaily"
    );

    /** 非回测、非管理角色不开放行情批量导出与分仓快照。 */
    public static final List<String> NON_BACKTEST_DENIED_EXPORT_TOOLS = List.of(
            "exportMarketHistory",
            "getPortfolioSiloSnapshot"
    );

    private RoleCapabilityDefaults() {
    }

    public static Map<String, Integer> globalToolCallBudgets() {
        Map<String, Integer> budgets = new LinkedHashMap<>();
        for (String tool : PLATFORM_TOOLS) {
            budgets.put(tool, DEFAULT_TOOL_CALL_BUDGET);
        }
        budgets.put("queryMarketDb", 0);
        budgets.put("exportMarketHistory", 0);
        budgets.put("getPortfolioSiloSnapshot", 0);
        budgets.put("searchWeb", 10);
        budgets.put("executePython", 10);
        budgets.put("spawnSubAgent", 3);
        budgets.put("waitForSubAgent", 10);
        return budgets;
    }

    public static Map<String, RoleTemplate> roles() {
        Map<String, RoleTemplate> roles = new LinkedHashMap<>();
        roles.put("general_research", new RoleTemplate(
                "综合投研",
                ObservabilityTier.BASIC,
                Map.of(),
                List.of("standard"),
                NON_BACKTEST_DENIED_EXPORT_TOOLS,
                false));
        roles.put("info_collection", new RoleTemplate(
                "互联网信息收集",
                ObservabilityTier.BASIC,
                Map.of(
                        "searchWeb", 30,
                        "getUsMarketNews", 30,
                        "loadDocument", 80,
                        "queryMarketDb", 0,
                        "executePython", 0,
                        "queryDataset", 0,
                        "listMyData", 0,
                        "promoteDatasetToPlatform", 0,
                        "spawnSubAgent", 0,
                        "waitForSubAgent", 0
                ),
                List.of("standard"),
                NON_BACKTEST_DENIED_EXPORT_TOOLS,
                false));
        Map<String, Integer> backtestBudgets = new LinkedHashMap<>();
        backtestBudgets.put("queryMarketDb", 50);
        backtestBudgets.put("queryDataset", 80);
        backtestBudgets.put("executePython", 20);
        backtestBudgets.put("exportMarketHistory", 5);
        backtestBudgets.put("getPortfolioSiloSnapshot", 10);
        for (String daily : DAILY_MARKET_TOOLS) {
            backtestBudgets.put(daily, 100);
        }
        roles.put("strategy_backtest", new RoleTemplate(
                "策略回测研究",
                ObservabilityTier.STANDARD,
                backtestBudgets,
                List.of("standard", "advanced"),
                false));
        roles.put("periodic_indicator", new RoleTemplate(
                "定期指标计算",
                ObservabilityTier.BASIC,
                Map.of(
                        "queryMarketDb", 50,
                        "searchWeb", 0
                ),
                List.of("standard"),
                NON_BACKTEST_DENIED_EXPORT_TOOLS,
                false));
        roles.put("chart_visualization", new RoleTemplate(
                "图表与可视化",
                ObservabilityTier.BASIC,
                Map.of(
                        "queryMarketDb", 0,
                        "executePython", 15,
                        "spawnSubAgent", 1
                ),
                List.of("standard"),
                NON_BACKTEST_DENIED_EXPORT_TOOLS,
                false));
        roles.put("internal_admin", new RoleTemplate(
                "内部管理与研发",
                ObservabilityTier.ADMIN,
                Map.of(
                        "queryMarketDb", 100,
                        "exportMarketHistory", 5,
                        "getPortfolioSiloSnapshot", 10),
                List.of("standard", "advanced"),
                true,
                ALL_ADMIN_CONSOLE_SECTIONS,
                true));
        roles.put("internal_admin_readonly", new RoleTemplate(
                "只读管理员",
                ObservabilityTier.ADMIN,
                Map.of(
                        "queryMarketDb", 100,
                        "exportMarketHistory", 5,
                        "getPortfolioSiloSnapshot", 10),
                List.of("standard", "advanced"),
                true,
                READONLY_ADMIN_CONSOLE_SECTIONS,
                false));
        return roles;
    }

    public record RoleTemplate(
            String displayName,
            ObservabilityTier observabilityTier,
            Map<String, Integer> toolCallBudgetOverlays,
            List<String> allowedModelTiers,
            List<String> deniedTools,
            Boolean allowStageConfigOverride,
            Boolean allowDebugMode,
            Boolean allowCaptureLlmRequests,
            Boolean allowPlannerCandidateCount,
            Boolean allowContextOverride,
            Boolean allowCustomProvider,
            Boolean allowAdminDiagnostics,
            List<String> allowedSearchSources,
            List<String> allowedRetrievalSources,
            List<String> adminConsoleSections,
            boolean allowAdminWrite
    ) {
        public RoleTemplate(
                String displayName,
                ObservabilityTier observabilityTier,
                Map<String, Integer> toolCallBudgetOverlays,
                List<String> allowedModelTiers,
                boolean allowDebug
        ) {
            this(displayName, observabilityTier, toolCallBudgetOverlays, allowedModelTiers, allowDebug,
                    List.of(), false);
        }

        public RoleTemplate(
                String displayName,
                ObservabilityTier observabilityTier,
                Map<String, Integer> toolCallBudgetOverlays,
                List<String> allowedModelTiers,
                List<String> deniedTools,
                boolean allowDebug
        ) {
            this(displayName, observabilityTier, toolCallBudgetOverlays, allowedModelTiers, deniedTools,
                    allowDebug, allowDebug, allowDebug, allowDebug, allowDebug, allowDebug, allowDebug);
        }

        public RoleTemplate(
                String displayName,
                ObservabilityTier observabilityTier,
                Map<String, Integer> toolCallBudgetOverlays,
                List<String> allowedModelTiers,
                boolean allowDebug,
                List<String> adminConsoleSections,
                boolean allowAdminWrite
        ) {
            this(displayName, observabilityTier, toolCallBudgetOverlays, allowedModelTiers, List.of(),
                    allowDebug, allowDebug, allowDebug, allowDebug, allowDebug, allowDebug, allowDebug,
                    null, null, adminConsoleSections, allowAdminWrite);
        }

        public RoleTemplate(
                String displayName,
                ObservabilityTier observabilityTier,
                Map<String, Integer> toolCallBudgetOverlays,
                List<String> allowedModelTiers,
                List<String> deniedTools,
                Boolean allowStageConfigOverride,
                Boolean allowDebugMode,
                Boolean allowCaptureLlmRequests,
                Boolean allowPlannerCandidateCount,
                Boolean allowContextOverride,
                Boolean allowCustomProvider,
                Boolean allowAdminDiagnostics
        ) {
            this(displayName, observabilityTier, toolCallBudgetOverlays, allowedModelTiers, deniedTools,
                    allowStageConfigOverride, allowDebugMode, allowCaptureLlmRequests,
                    allowPlannerCandidateCount, allowContextOverride, allowCustomProvider,
                    allowAdminDiagnostics, null, null, List.of(), false);
        }

        /** 空值表示沿用默认来源清单；显式空数组表示该角色不允许任何对应来源。 */
        public List<String> allowedSearchSources() {
            return allowedSearchSources == null ? DEFAULT_SEARCH_SOURCES : allowedSearchSources;
        }

        public List<String> allowedRetrievalSources() {
            return allowedRetrievalSources == null ? DEFAULT_RETRIEVAL_SOURCES : allowedRetrievalSources;
        }

        /** 空值或未配置表示没有统一入口可见板块。 */
        public List<String> adminConsoleSections() {
            return adminConsoleSections == null ? List.of() : adminConsoleSections;
        }

        public boolean allowDebug() {
            return Boolean.TRUE.equals(allowDebugMode)
                    || Boolean.TRUE.equals(allowStageConfigOverride)
                    || Boolean.TRUE.equals(allowCustomProvider);
        }
    }
}
