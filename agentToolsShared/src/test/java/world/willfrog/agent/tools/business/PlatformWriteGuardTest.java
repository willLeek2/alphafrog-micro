package world.willfrog.agent.tools.business;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import world.willfrog.agent.tools.business.PlatformWriteGuard.GuardDecision;
import world.willfrog.agent.tools.dataanalysis.MarketDbRunAccess;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 平台数据集写入守卫与行情库技能形态查询许可的单元测试。
 */
class PlatformWriteGuardTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String WRITE_TOOL = "promoteDatasetToPlatform";
    private static final String ROOT_USER = "root-user";
    private static final String RUN_ID = "run-1";
    private static final String USER_ID = "user-1";

    // ---------- isReadOnlyBacktest ----------

    @Test
    void isReadOnlyBacktestRecognizesExplicitFlagsInStringAndMapContext() {
        assertTrue(PlatformWriteGuard.isReadOnlyBacktest(contextJson("{\"readOnlyBacktest\":true}")));
        assertTrue(PlatformWriteGuard.isReadOnlyBacktest(contextJson("{\"readOnlyBacktest\":\"true\"}")));
        assertTrue(PlatformWriteGuard.isReadOnlyBacktest(contextJson("{\"readOnlyBacktest\":\" TRUE \"}")));
        assertTrue(PlatformWriteGuard.isReadOnlyBacktest(contextMap(Map.of("readOnlyBacktest", true))));
        assertTrue(PlatformWriteGuard.isReadOnlyBacktest(contextMap(Map.of("readOnlyBacktest", "true"))));

        assertTrue(PlatformWriteGuard.isReadOnlyBacktest(contextJson("{\"read_only_backtest\":true}")));
        assertTrue(PlatformWriteGuard.isReadOnlyBacktest(contextJson("{\"read_only_backtest\":\"true\"}")));
        assertTrue(PlatformWriteGuard.isReadOnlyBacktest(contextMap(Map.of("read_only_backtest", true))));
        assertTrue(PlatformWriteGuard.isReadOnlyBacktest(contextMap(Map.of("read_only_backtest", "TrUe"))));
    }

    @Test
    void isReadOnlyBacktestIgnoresFalseNullMissingAndBroadKeys() {
        assertFalse(PlatformWriteGuard.isReadOnlyBacktest(contextJson("{}")));
        assertFalse(PlatformWriteGuard.isReadOnlyBacktest(contextJson("{\"readOnlyBacktest\":false}")));
        assertFalse(PlatformWriteGuard.isReadOnlyBacktest(contextJson("{\"readOnlyBacktest\":\"false\"}")));
        assertFalse(PlatformWriteGuard.isReadOnlyBacktest(contextJson("{\"readOnlyBacktest\":\" FALSE \"}")));
        assertFalse(PlatformWriteGuard.isReadOnlyBacktest(contextJson("{\"readOnlyBacktest\":\"yes\"}")));
        assertFalse(PlatformWriteGuard.isReadOnlyBacktest(contextJson("{\"readOnlyBacktest\":1}")));
        assertFalse(PlatformWriteGuard.isReadOnlyBacktest(contextJson("{\"read_only_backtest\":false}")));
        assertFalse(PlatformWriteGuard.isReadOnlyBacktest(contextJson("{\"read_only_backtest\":\"false\"}")));

        Map<String, Object> withNull = new HashMap<>();
        withNull.put("readOnlyBacktest", null);
        withNull.put("read_only_backtest", null);
        assertFalse(PlatformWriteGuard.isReadOnlyBacktest(contextMap(withNull)));

        // 宽泛键不识别。
        assertFalse(PlatformWriteGuard.isReadOnlyBacktest(contextJson("{\"readonly\":true}")));
        assertFalse(PlatformWriteGuard.isReadOnlyBacktest(contextJson("{\"readonly\":\"true\"}")));
        assertFalse(PlatformWriteGuard.isReadOnlyBacktest(contextJson("{\"read_only\":true}")));
        assertFalse(PlatformWriteGuard.isReadOnlyBacktest(contextJson("{\"read_only\":\"true\"}")));
        assertFalse(PlatformWriteGuard.isReadOnlyBacktest(contextMap(Map.of("readonly", true))));
        assertFalse(PlatformWriteGuard.isReadOnlyBacktest(contextMap(Map.of("read_only", true))));
    }

    @Test
    void isReadOnlyBacktestRecognizesPortfolioRuleBacktestScenario() {
        assertTrue(PlatformWriteGuard.isReadOnlyBacktest(
                contextJson("{\"scenario\":\"portfolio_rule_backtest\"}")));
        assertTrue(PlatformWriteGuard.isReadOnlyBacktest(
                contextJson("{\"scenario\":\" portfolio_rule_backtest \"}")));
        assertTrue(PlatformWriteGuard.isReadOnlyBacktest(
                contextMap(Map.of("scenario", "portfolio_rule_backtest"))));

        assertFalse(PlatformWriteGuard.isReadOnlyBacktest(contextJson("{\"scenario\":\"backtest\"}")));
        assertFalse(PlatformWriteGuard.isReadOnlyBacktest(contextJson("{\"scenario\":\"\"}")));
        assertFalse(PlatformWriteGuard.isReadOnlyBacktest(contextJson("{\"scenario\":123}")));
        assertFalse(PlatformWriteGuard.isReadOnlyBacktest(contextMap(Map.of("scenario", "other"))));

        // 显式布尔标记与任意 scenario 同时成立时仍触发。
        assertTrue(PlatformWriteGuard.isReadOnlyBacktest(contextJson(
                "{\"readOnlyBacktest\":true,\"scenario\":\"any_other\"}")));
        assertTrue(PlatformWriteGuard.isReadOnlyBacktest(contextMap(
                Map.of("readOnlyBacktest", true, "scenario", "other"))));
    }

    @Test
    void isReadOnlyBacktestReturnsFalseForMissingOrInvalidContext() {
        assertFalse(PlatformWriteGuard.isReadOnlyBacktest(null));
        assertFalse(PlatformWriteGuard.isReadOnlyBacktest(Map.of()));
        assertFalse(PlatformWriteGuard.isReadOnlyBacktest("not-json"));

        Map<String, Object> nullContext = new HashMap<>();
        nullContext.put("context_json", null);
        assertFalse(PlatformWriteGuard.isReadOnlyBacktest(nullContext));

        assertFalse(PlatformWriteGuard.isReadOnlyBacktest(contextJson(null)));
        assertFalse(PlatformWriteGuard.isReadOnlyBacktest(contextJson("")));
        assertFalse(PlatformWriteGuard.isReadOnlyBacktest(contextJson("   ")));
        assertFalse(PlatformWriteGuard.isReadOnlyBacktest(contextJson("{broken-json")));
        assertFalse(PlatformWriteGuard.isReadOnlyBacktest(contextJson("[]")));
        assertFalse(PlatformWriteGuard.isReadOnlyBacktest(contextJson("123")));
        assertFalse(PlatformWriteGuard.isReadOnlyBacktest(contextJson("\"text\"")));
        assertFalse(PlatformWriteGuard.isReadOnlyBacktest(contextObject(123)));
        assertFalse(PlatformWriteGuard.isReadOnlyBacktest(contextObject(List.of("readOnlyBacktest"))));
    }

    // ---------- check ----------

    @Test
    void checkAllowsNormalRunAndDoesNotReadAllowAdminWrite() {
        Map<String, Object> roleExt = roleExt(List.of(), 3);
        roleExt.put("allow_admin_write", false);
        roleExt.put("allowAdminWrite", false);
        Map<String, Object> runExt = contextJson("{\"scenario\":\"normal\"}");

        GuardDecision decision = PlatformWriteGuard.check(
                runExt, ROOT_USER, RUN_ID, USER_ID, roleExt, WRITE_TOOL);

        assertTrue(decision.allowed());
        assertFalse(decision.denied());
        assertNull(decision.code());
        assertEquals("", decision.message());
        assertTrue(decision.details().isEmpty());
        assertNull(PlatformWriteGuard.errorCode(decision));

        // 根运行 userId 可为空，回退到当前 userId。
        assertTrue(PlatformWriteGuard.check(runExt, null, RUN_ID, USER_ID, roleExt, WRITE_TOOL).allowed());
        // 只带 default_tool_call_budget、没有 tool_call_budgets 的快照也能判定。
        Map<String, Object> defaultBudgetOnly = new LinkedHashMap<>();
        defaultBudgetOnly.put("denied_tools", List.of());
        defaultBudgetOnly.put("default_tool_call_budget", 5);
        assertTrue(PlatformWriteGuard.check(
                runExt, ROOT_USER, RUN_ID, USER_ID, defaultBudgetOnly, WRITE_TOOL).allowed());
    }

    @Test
    void checkForbidsReadOnlyBacktestScenario() {
        Map<String, Object> roleExt = roleExt(List.of(), 3);
        GuardDecision flagDecision = PlatformWriteGuard.check(
                contextJson("{\"readOnlyBacktest\":true}"), ROOT_USER, RUN_ID, USER_ID, roleExt, WRITE_TOOL);
        assertEquals(PlatformWriteGuard.READ_ONLY_SCENARIO_FORBIDDEN, flagDecision.code());
        assertEquals("纯只读回测场景不允许把结果转存为平台数据集", flagDecision.message());
        assertFalse(flagDecision.allowed());
        assertEquals(Boolean.FALSE, flagDecision.details().get("retryable"));
        assertEquals(PlatformWriteGuard.READ_ONLY_SCENARIO_FORBIDDEN,
                PlatformWriteGuard.errorCode(flagDecision));

        GuardDecision scenarioDecision = PlatformWriteGuard.check(
                contextMap(Map.of("scenario", "portfolio_rule_backtest")),
                ROOT_USER, RUN_ID, USER_ID, roleExt, WRITE_TOOL);
        assertFalse(scenarioDecision.allowed());
        assertEquals(PlatformWriteGuard.READ_ONLY_SCENARIO_FORBIDDEN, scenarioDecision.code());
        assertEquals(Boolean.FALSE, scenarioDecision.details().get("retryable"));
    }

    @Test
    void checkDeniesWhenRoleDeniedToolsContainsWriteTool() {
        Map<String, Object> roleExt = roleExt(List.of(WRITE_TOOL), 10);

        GuardDecision decision = PlatformWriteGuard.check(
                contextJson("{}"), ROOT_USER, RUN_ID, USER_ID, roleExt, WRITE_TOOL);

        assertFalse(decision.allowed());
        assertEquals(PlatformWriteGuard.WRITE_PERMISSION_DENIED, decision.code());
        assertEquals("当前账号或本次运行没有平台数据集写入权限", decision.message());
        assertEquals(Boolean.FALSE, decision.details().get("retryable"));

        // allowAdminWrite 标记不能绕过角色拒绝。
        roleExt.put("allow_admin_write", true);
        roleExt.put("allowAdminWrite", true);
        GuardDecision stillDenied = PlatformWriteGuard.check(
                contextJson("{}"), ROOT_USER, RUN_ID, USER_ID, roleExt, WRITE_TOOL);
        assertFalse(stillDenied.allowed());
        assertEquals(PlatformWriteGuard.WRITE_PERMISSION_DENIED, stillDenied.code());
    }

    @Test
    void checkDeniesWhenBudgetIsZero() {
        GuardDecision overrideZero = PlatformWriteGuard.check(
                contextJson("{}"), ROOT_USER, RUN_ID, USER_ID, roleExt(List.of(), 0), WRITE_TOOL);
        assertFalse(overrideZero.allowed());
        assertEquals(PlatformWriteGuard.WRITE_PERMISSION_DENIED, overrideZero.code());
        assertEquals("当前账号或本次运行没有平台数据集写入权限", overrideZero.message());
        assertEquals(Boolean.FALSE, overrideZero.details().get("retryable"));

        Map<String, Object> defaultZero = new LinkedHashMap<>();
        defaultZero.put("denied_tools", List.of());
        Map<String, Object> budgets = new LinkedHashMap<>();
        budgets.put(WRITE_TOOL, 5);
        defaultZero.put("tool_call_budgets", budgets);
        defaultZero.put("default_tool_call_budget", 0);
        Map<String, Object> otherToolOnly = new LinkedHashMap<>();
        otherToolOnly.put("denied_tools", List.of());
        otherToolOnly.put("tool_call_budgets", Map.of("searchWeb", 5));
        otherToolOnly.put("default_tool_call_budget", 0);

        assertFalse(PlatformWriteGuard.check(
                contextJson("{}"), ROOT_USER, RUN_ID, USER_ID, defaultZero, "queryMarketDb").allowed());
        assertFalse(PlatformWriteGuard.check(
                contextJson("{}"), ROOT_USER, RUN_ID, USER_ID, otherToolOnly, WRITE_TOOL).allowed());
    }

    @Test
    void checkFailsClosedWhenRoleSnapshotIsIncompleteOrMalformed() {
        Map<String, Object> missingDenied = new LinkedHashMap<>();
        missingDenied.put("tool_call_budgets", Map.of(WRITE_TOOL, 5));
        assertSnapshotIncomplete(missingDenied);

        Map<String, Object> missingBudget = new LinkedHashMap<>();
        missingBudget.put("denied_tools", List.of());
        assertSnapshotIncomplete(missingBudget);

        Map<String, Object> deniedWrongType = new LinkedHashMap<>();
        deniedWrongType.put("denied_tools", WRITE_TOOL);
        deniedWrongType.put("tool_call_budgets", Map.of(WRITE_TOOL, 5));
        assertSnapshotIncomplete(deniedWrongType);

        Map<String, Object> deniedNonString = new LinkedHashMap<>();
        deniedNonString.put("denied_tools", List.of(123));
        deniedNonString.put("tool_call_budgets", Map.of(WRITE_TOOL, 5));
        assertSnapshotIncomplete(deniedNonString);

        Map<String, Object> budgetsWrongType = new LinkedHashMap<>();
        budgetsWrongType.put("denied_tools", List.of());
        budgetsWrongType.put("tool_call_budgets", "not-a-map");
        assertSnapshotIncomplete(budgetsWrongType);

        assertSnapshotIncomplete(null);
    }

    @Test
    void checkRejectsMissingRunOrUserContext() {
        Map<String, Object> roleExt = roleExt(List.of(), 3);
        Map<String, Object> runExt = contextJson("{}");

        GuardDecision noRunId = PlatformWriteGuard.check(
                runExt, ROOT_USER, null, USER_ID, roleExt, WRITE_TOOL);
        assertFalse(noRunId.allowed());
        assertEquals(PlatformWriteGuard.WRITE_PERMISSION_DENIED, noRunId.code());
        assertEquals("缺少运行或用户上下文，无法写入平台数据集", noRunId.message());
        assertEquals(Boolean.FALSE, noRunId.details().get("retryable"));
        assertEquals(List.of("run_id"), noRunId.details().get("missing"));

        assertFalse(PlatformWriteGuard.check(
                runExt, ROOT_USER, "   ", USER_ID, roleExt, WRITE_TOOL).allowed());
        assertFalse(PlatformWriteGuard.check(
                runExt, ROOT_USER, RUN_ID, null, roleExt, WRITE_TOOL).allowed());
        assertFalse(PlatformWriteGuard.check(
                runExt, ROOT_USER, RUN_ID, " ", roleExt, WRITE_TOOL).allowed());
        assertFalse(PlatformWriteGuard.check(
                runExt, null, RUN_ID, null, roleExt, WRITE_TOOL).allowed());
    }

    // ---------- MarketDbRunAccess.allowedBySnapshot ----------

    @Test
    void allowedBySnapshotKeepsLegacyAllowedToolsBehavior() {
        assertTrue(MarketDbRunAccess.allowedBySnapshot(
                "{\"is_admin\":false,\"allowed_tools\":[\"queryMarketDb\"],"
                        + "\"tool_call_budgets\":{\"queryMarketDb\":5},\"default_tool_call_budget\":5}",
                JSON));
        assertFalse(MarketDbRunAccess.allowedBySnapshot(
                "{\"is_admin\":true,\"allowed_tools\":[\"searchWeb\"],"
                        + "\"tool_call_budgets\":{\"queryMarketDb\":5},\"default_tool_call_budget\":5}",
                JSON));
        assertFalse(MarketDbRunAccess.allowedBySnapshot(
                "{\"allowed_tools\":[\"queryMarketDb\"],"
                        + "\"tool_call_budgets\":{\"queryMarketDb\":0},\"default_tool_call_budget\":5}",
                JSON));
        assertTrue(MarketDbRunAccess.allowedBySnapshot(
                "{\"form_experiment\":{\"applied\":{\"mode\":\"LEGACY_ALL_TOOLS\"}},"
                        + "\"allowed_tools\":[\"queryMarketDb\"],"
                        + "\"tool_call_budgets\":{\"queryMarketDb\":5}}",
                JSON));
    }

    @Test
    void allowedBySnapshotFallsBackToAdminFlagWithoutAllowedTools() {
        assertTrue(MarketDbRunAccess.allowedBySnapshot("{\"is_admin\":true}", JSON));
        assertTrue(MarketDbRunAccess.allowedBySnapshot("{\"isAdmin\":true}", JSON));
        assertFalse(MarketDbRunAccess.allowedBySnapshot("{\"is_admin\":false}", JSON));
        assertFalse(MarketDbRunAccess.allowedBySnapshot("{}", JSON));
        assertFalse(MarketDbRunAccess.allowedBySnapshot(null, JSON));
        assertFalse(MarketDbRunAccess.allowedBySnapshot("not-json", JSON));
        assertTrue(MarketDbRunAccess.allowedBySnapshot(
                "{\"form_experiment\":{\"applied\":{\"mode\":\"LEGACY_ALL_TOOLS\"}},\"is_admin\":true}",
                JSON));
    }

    @Test
    void allowedBySnapshotUsesDeniedToolsAndBudgetInSkillMode() {
        // 技能形态下 allowed_tools 是技能白名单，不含 queryMarketDb，仍按 denied_tools 与预算判定。
        assertTrue(MarketDbRunAccess.allowedBySnapshot(
                "{\"form_experiment\":{\"applied\":{\"mode\":\"SKILL_ON_DEMAND\"}},"
                        + "\"allowed_tools\":[\"executePython\",\"searchWeb\",\"readFile\"],"
                        + "\"denied_tools\":[\"readFile\"],"
                        + "\"tool_call_budgets\":{\"queryMarketDb\":5}}",
                JSON));
        assertTrue(MarketDbRunAccess.allowedBySnapshot(
                "{\"form_experiment\":{\"applied\":{\"mode\":\"SKILL_ON_DEMAND\"}},"
                        + "\"denied_tools\":[],\"default_tool_call_budget\":3}",
                JSON));

        assertFalse(MarketDbRunAccess.allowedBySnapshot(
                "{\"form_experiment\":{\"applied\":{\"mode\":\"SKILL_ON_DEMAND\"}},"
                        + "\"denied_tools\":[],"
                        + "\"tool_call_budgets\":{\"queryMarketDb\":0},\"default_tool_call_budget\":5}",
                JSON));
        assertFalse(MarketDbRunAccess.allowedBySnapshot(
                "{\"form_experiment\":{\"applied\":{\"mode\":\"SKILL_ON_DEMAND\"}},"
                        + "\"denied_tools\":[\"queryMarketDb\"],"
                        + "\"tool_call_budgets\":{\"queryMarketDb\":5}}",
                JSON));
        // denied_tools 缺失或类型不对时失败关闭。
        assertFalse(MarketDbRunAccess.allowedBySnapshot(
                "{\"form_experiment\":{\"applied\":{\"mode\":\"SKILL_ON_DEMAND\"}},"
                        + "\"is_admin\":true,\"tool_call_budgets\":{\"queryMarketDb\":5}}",
                JSON));
        assertFalse(MarketDbRunAccess.allowedBySnapshot(
                "{\"form_experiment\":{\"applied\":{\"mode\":\"SKILL_ON_DEMAND\"}},"
                        + "\"denied_tools\":\"queryMarketDb\","
                        + "\"tool_call_budgets\":{\"queryMarketDb\":5}}",
                JSON));
        assertFalse(MarketDbRunAccess.allowedBySnapshot(
                "{\"form_experiment\":{\"applied\":{\"mode\":\"SKILL_ON_DEMAND\"}},"
                        + "\"denied_tools\":[123],"
                        + "\"tool_call_budgets\":{\"queryMarketDb\":5}}",
                JSON));
    }

    @Test
    void allowedBySnapshotFailsClosedForMalformedSkillFormExperiment() {
        List<String> malformedExts = List.of(
                "{\"form_experiment\":\"bad\",\"allowed_tools\":[\"queryMarketDb\"],"
                        + "\"tool_call_budgets\":{\"queryMarketDb\":5}}",
                "{\"form_experiment\":{\"applied\":{\"mode\":\"UNKNOWN\"}},\"is_admin\":true,"
                        + "\"allowed_tools\":[\"queryMarketDb\"],"
                        + "\"tool_call_budgets\":{\"queryMarketDb\":5}}",
                "{\"form_experiment\":{\"applied\":{\"mode\":\"skill_on_demand\"}},\"is_admin\":true,"
                        + "\"denied_tools\":[],\"tool_call_budgets\":{\"queryMarketDb\":5}}",
                "{\"form_experiment\":{\"applied\":{}},\"is_admin\":true,"
                        + "\"denied_tools\":[],\"tool_call_budgets\":{\"queryMarketDb\":5}}",
                "{\"form_experiment\":null,\"is_admin\":true,"
                        + "\"denied_tools\":[],\"tool_call_budgets\":{\"queryMarketDb\":5}}");
        for (String extJson : malformedExts) {
            assertFalse(MarketDbRunAccess.allowedBySnapshot(extJson, JSON), extJson);
        }
    }

    // ---------- 测试构造辅助 ----------

    private static void assertSnapshotIncomplete(Map<String, Object> roleExt) {
        GuardDecision decision = PlatformWriteGuard.check(
                contextJson("{}"), ROOT_USER, RUN_ID, USER_ID, roleExt, WRITE_TOOL);
        assertFalse(decision.allowed());
        assertEquals(PlatformWriteGuard.WRITE_PERMISSION_DENIED, decision.code());
        assertEquals("运行权限快照缺少必要字段", decision.message());
        assertEquals(Boolean.FALSE, decision.details().get("retryable"));
    }

    private static Map<String, Object> roleExt(List<String> deniedTools, int budget) {
        Map<String, Object> role = new LinkedHashMap<>();
        role.put("denied_tools", new ArrayList<>(deniedTools));
        Map<String, Object> budgets = new LinkedHashMap<>();
        budgets.put(WRITE_TOOL, budget);
        role.put("tool_call_budgets", budgets);
        role.put("default_tool_call_budget", 10);
        return role;
    }

    private static Map<String, Object> contextJson(String contextJson) {
        Map<String, Object> ext = new LinkedHashMap<>();
        ext.put("context_json", contextJson);
        return ext;
    }

    private static Map<String, Object> contextMap(Map<String, Object> context) {
        Map<String, Object> ext = new LinkedHashMap<>();
        ext.put("context_json", context);
        return ext;
    }

    private static Map<String, Object> contextObject(Object context) {
        Map<String, Object> ext = new LinkedHashMap<>();
        ext.put("context_json", context);
        return ext;
    }
}
