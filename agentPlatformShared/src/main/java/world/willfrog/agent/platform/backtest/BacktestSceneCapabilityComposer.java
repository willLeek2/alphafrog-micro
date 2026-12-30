package world.willfrog.agent.platform.backtest;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import world.willfrog.agent.platform.capability.AgentPermissionDeniedException;
import world.willfrog.agent.platform.capability.RoleCapabilityDefaults;
import world.willfrog.agent.platform.capability.UserCapabilities;
import world.willfrog.agent.platform.form.FormExperimentCoordinator;

/**
 * 规则分仓回测场景的工具名单与次数合成。创建运行和追问刷新共用，不改角色默认模板。
 */
public final class BacktestSceneCapabilityComposer {

    public static final String SCENARIO = FormExperimentCoordinator.SCENARIO_PORTFOLIO_RULE_BACKTEST;
    public static final String EXECUTE_PYTHON = "executePython";
    public static final String EXPORT_MARKET_HISTORY = "exportMarketHistory";
    public static final String GET_PORTFOLIO_SILO_SNAPSHOT = "getPortfolioSiloSnapshot";

    public static final List<String> WHITELIST = List.of(
            EXECUTE_PYTHON,
            "queryDataset",
            EXPORT_MARKET_HISTORY,
            GET_PORTFOLIO_SILO_SNAPSHOT,
            "getStockInfo",
            "getStockDaily",
            "getStockSwIndustryInfo",
            "searchStock",
            "searchFund",
            "getIndexInfo",
            "getIndexDaily",
            "searchIndex",
            "searchAssetInfo",
            "getTradingDaysSummary",
            "isTradingDay",
            "getExchangeAssetDaily",
            "getOffExchangeAssetDaily",
            "getEtfAdj",
            "getListedAssetShareSize",
            "getSpecialAssetDaily",
            "loadToolGuide",
            "rereadToolResult",
            "listMyData"
    );

    public static final List<String> EXCLUDED = List.of(
            "searchWeb",
            "getUsMarketNews",
            "ragSearch",
            "loadDocument",
            "getFinancialReport",
            "promoteDatasetToPlatform",
            "resolveFinanceMethods",
            "queryMarketDb",
            "spawnSubAgent",
            "waitForSubAgent",
            "listFiles",
            "readFile",
            "writeFile",
            "editFile",
            "deleteFile",
            "grepFiles",
            "queryBusinessData"
    );

    public static final List<String> EXPORT_TOOLS = List.of(
            EXPORT_MARKET_HISTORY,
            GET_PORTFOLIO_SILO_SNAPSHOT
    );

    public static final List<String> PROMPT_FRAGMENTS = List.of(
            "agentRunSystemPrompt",
            "planningStrategyStage",
            "planningTodosStage",
            "dagReactSystemPrompt",
            "workflowFinalSystemPrompt"
    );

    public static final String PROMPT_RESOURCE_DIR = "prompts/scenarios/portfolio_rule_backtest/";

    private static final Map<String, Integer> SCENE_BUDGETS = sceneBudgets();
    private static final ObjectMapper JSON = new ObjectMapper();

    private BacktestSceneCapabilityComposer() {
    }

    /**
     * 按账号权限快照合成回测场景工具名单。账号不允许 {@code executePython} 时拒绝，不给已禁用沙箱的账号放权。
     */
    public static Map<String, Object> compose(UserCapabilities base) {
        Map<String, Object> snapshot = new LinkedHashMap<>(Objects.requireNonNull(base).toRunExtSnapshot());
        overlay(snapshot, base);
        return snapshot;
    }

    /**
     * 就地改写快照里的 {@code allowed_tools}、{@code denied_tools}、{@code tool_call_budgets}，保留其余键。
     */
    @SuppressWarnings("unchecked")
    public static void overlay(Map<String, Object> snapshot, UserCapabilities base) {
        Objects.requireNonNull(snapshot, "capability snapshot");
        Objects.requireNonNull(base, "user capabilities");
        if (!base.allowsTool(EXECUTE_PYTHON)) {
            throw new AgentPermissionDeniedException(
                    AgentPermissionDeniedException.ERROR_CODE
                            + ": 当前账号不允许 executePython，无法进行规则分仓回测",
                    List.of(EXECUTE_PYTHON),
                    base.roleKey());
        }
        List<String> allowed = new ArrayList<>();
        for (String tool : WHITELIST) {
            if (isExportTool(tool)) {
                if (grantExportTool(base, tool)) {
                    allowed.add(tool);
                }
            } else if (base.allowsTool(tool)) {
                allowed.add(tool);
            }
        }
        Set<String> allowedSet = new LinkedHashSet<>(allowed);
        LinkedHashSet<String> denied = new LinkedHashSet<>();
        for (String tool : base.deniedTools()) {
            if (!allowedSet.contains(tool)) {
                denied.add(tool);
            }
        }
        for (String tool : base.allowedTools()) {
            if (!allowedSet.contains(tool)) {
                denied.add(tool);
            }
        }
        for (String tool : EXCLUDED) {
            if (!allowedSet.contains(tool)) {
                denied.add(tool);
            }
        }
        Map<String, Integer> budgets = new LinkedHashMap<>();
        Object rawBudgets = snapshot.get("tool_call_budgets");
        if (rawBudgets instanceof Map<?, ?> existing) {
            for (Map.Entry<?, ?> entry : existing.entrySet()) {
                if (entry.getKey() == null) {
                    continue;
                }
                budgets.put(String.valueOf(entry.getKey()), toBudget(entry.getValue()));
            }
        } else {
            budgets.putAll(base.toolCallBudgets());
        }
        for (String tool : allowed) {
            budgets.put(tool, resolvedBudget(base, tool));
        }
        snapshot.put("allowed_tools", new ArrayList<>(allowed));
        snapshot.put("denied_tools", new ArrayList<>(denied));
        snapshot.put("tool_call_budgets", budgets);
    }

    public static boolean isBacktestContextJson(String contextJson) {
        if (contextJson == null || contextJson.isBlank()) {
            return false;
        }
        try {
            JsonNode node = JSON.readTree(contextJson);
            return scenarioEquals(node);
        } catch (Exception ignored) {
            return false;
        }
    }

    public static boolean isBacktestRunExt(String extJson) {
        if (extJson == null || extJson.isBlank()) {
            return false;
        }
        try {
            return isBacktestRunExt(JSON.readTree(extJson));
        } catch (Exception ignored) {
            return false;
        }
    }

    public static boolean isBacktestRunExt(JsonNode ext) {
        if (ext == null || ext.isNull() || !ext.isObject()) {
            return false;
        }
        JsonNode context = ext.get("context_json");
        if (context == null || context.isNull()) {
            return false;
        }
        if (context.isTextual()) {
            return isBacktestContextJson(context.asText());
        }
        return scenarioEquals(context);
    }

    public static String promptResourcePath(String fragment) {
        return PROMPT_RESOURCE_DIR + fragment + ".txt";
    }

    private static boolean scenarioEquals(JsonNode node) {
        if (node == null || !node.isObject()) {
            return false;
        }
        JsonNode scenario = node.get("scenario");
        return scenario != null && !scenario.isNull() && SCENARIO.equals(scenario.asText());
    }

    private static boolean isExportTool(String tool) {
        return EXPORT_MARKET_HISTORY.equals(tool) || GET_PORTFOLIO_SILO_SNAPSHOT.equals(tool);
    }

    /**
     * 角色模板默认拒绝的导出工具在回测场景开通；单账号显式拒绝或显式把配额写成 0 时保持拒绝。
     */
    static boolean grantExportTool(UserCapabilities base, String tool) {
        if (explicitlyDeniedExport(base, tool)) {
            return false;
        }
        if (explicitZeroBudget(base, tool)) {
            return false;
        }
        return true;
    }

    private static boolean explicitlyDeniedExport(UserCapabilities base, String tool) {
        if (!base.deniedTools().contains(tool)) {
            return false;
        }
        return !roleTemplateDeniesExport(base.roleKey(), tool);
    }

    private static boolean explicitZeroBudget(UserCapabilities base, String tool) {
        int budget = base.budgetFor(tool);
        if (budget > 0) {
            return false;
        }
        if (roleTemplateDeniesExport(base.roleKey(), tool)
                && Objects.equals(base.toolCallBudgets().get(tool), baselineBudget(base, tool))) {
            return false;
        }
        return true;
    }

    private static boolean roleTemplateDeniesExport(String roleKey, String tool) {
        RoleCapabilityDefaults.RoleTemplate template = RoleCapabilityDefaults.roles().get(roleKey);
        if (template == null || template.deniedTools() == null) {
            return false;
        }
        return template.deniedTools().contains(tool);
    }

    static int resolvedBudget(UserCapabilities base, String tool) {
        Integer scene = SCENE_BUDGETS.get(tool);
        int sceneBudget = scene == null ? base.budgetFor(tool) : scene;
        Integer actual = base.toolCallBudgets().get(tool);
        if (actual == null) {
            return sceneBudget;
        }
        int baseline = baselineBudget(base, tool);
        if (actual != baseline) {
            return actual;
        }
        return sceneBudget;
    }

    private static int baselineBudget(UserCapabilities base, String tool) {
        RoleCapabilityDefaults.RoleTemplate template = RoleCapabilityDefaults.roles().get(base.roleKey());
        if (template != null && template.toolCallBudgetOverlays() != null
                && template.toolCallBudgetOverlays().containsKey(tool)) {
            return template.toolCallBudgetOverlays().get(tool);
        }
        Integer global = RoleCapabilityDefaults.globalToolCallBudgets().get(tool);
        if (global != null) {
            return global;
        }
        return base.defaultToolCallBudget();
    }

    private static int toBudget(Object value) {
        if (value instanceof Number number) {
            return number.intValue();
        }
        if (value == null) {
            return 0;
        }
        try {
            return Integer.parseInt(String.valueOf(value));
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    private static Map<String, Integer> sceneBudgets() {
        Map<String, Integer> budgets = new LinkedHashMap<>();
        budgets.put(EXECUTE_PYTHON, 20);
        budgets.put("queryDataset", 80);
        budgets.put(EXPORT_MARKET_HISTORY, 5);
        budgets.put(GET_PORTFOLIO_SILO_SNAPSHOT, 10);
        for (String daily : RoleCapabilityDefaults.DAILY_MARKET_TOOLS) {
            budgets.put(daily, 100);
        }
        return Map.copyOf(budgets);
    }
}
