package world.willfrog.agent.platform.backtest;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import world.willfrog.agent.platform.capability.AgentPermissionDeniedException;
import world.willfrog.agent.platform.capability.UserCapabilities;
import world.willfrog.agent.platform.capability.UserCapabilityResolver;
import world.willfrog.alphafrogmicro.common.pojo.user.User;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BacktestSceneCapabilityComposerTest {

    private final UserCapabilityResolver resolver =
            new UserCapabilityResolver(new ObjectMapper(), null, true, "");

    @Test
    void generalResearchUserGetsExportToolsWithSceneBudgets() {
        UserCapabilities caps = resolver.resolve(new User());
        assertEquals("general_research", caps.roleKey());
        assertFalse(caps.allowsTool("exportMarketHistory"));
        assertFalse(caps.allowsTool("getPortfolioSiloSnapshot"));
        assertTrue(caps.deniedTools().contains("exportMarketHistory"));

        Map<String, Object> snapshot = BacktestSceneCapabilityComposer.compose(caps);

        List<String> allowed = stringList(snapshot.get("allowed_tools"));
        List<String> denied = stringList(snapshot.get("denied_tools"));
        Map<String, Integer> budgets = intMap(snapshot.get("tool_call_budgets"));
        assertTrue(allowed.contains("exportMarketHistory"));
        assertTrue(allowed.contains("getPortfolioSiloSnapshot"));
        assertTrue(allowed.contains("executePython"));
        assertTrue(allowed.contains("queryDataset"));
        assertTrue(allowed.contains("getStockDaily"));
        assertFalse(denied.contains("exportMarketHistory"));
        assertFalse(denied.contains("getPortfolioSiloSnapshot"));
        assertEquals(5, budgets.get("exportMarketHistory"));
        assertEquals(10, budgets.get("getPortfolioSiloSnapshot"));
        assertEquals(20, budgets.get("executePython"));
        assertEquals(80, budgets.get("queryDataset"));
        assertEquals(100, budgets.get("getStockDaily"));
        assertEquals(100, budgets.get("getIndexDaily"));
        assertEquals(100, budgets.get("getExchangeAssetDaily"));
        assertEquals(100, budgets.get("getOffExchangeAssetDaily"));
        assertEquals(100, budgets.get("getSpecialAssetDaily"));
    }

    @Test
    void executePythonDeniedAccountIsRejected() {
        User user = new User();
        user.setRoleKey("info_collection");
        UserCapabilities caps = resolver.resolve(user);
        assertFalse(caps.allowsTool("executePython"));

        AgentPermissionDeniedException thrown = assertThrows(
                AgentPermissionDeniedException.class,
                () -> BacktestSceneCapabilityComposer.compose(caps));
        assertTrue(thrown.getMessage().contains("executePython"));
        assertTrue(thrown.deniedFields().contains("executePython"));
    }

    @Test
    void explicitExportMarketHistoryBudgetZeroStaysDenied() {
        User user = new User();
        user.setRoleKey("strategy_backtest");
        user.setPermissionOverridesJson("{\"toolCallBudgets\":{\"exportMarketHistory\":0}}");
        UserCapabilities caps = resolver.resolve(user);
        assertEquals(0, caps.budgetFor("exportMarketHistory"));
        assertTrue(caps.allowsTool("getPortfolioSiloSnapshot"));

        Map<String, Object> snapshot = BacktestSceneCapabilityComposer.compose(caps);

        List<String> allowed = stringList(snapshot.get("allowed_tools"));
        List<String> denied = stringList(snapshot.get("denied_tools"));
        assertFalse(allowed.contains("exportMarketHistory"));
        assertTrue(denied.contains("exportMarketHistory"));
        assertTrue(allowed.contains("getPortfolioSiloSnapshot"));
        assertEquals(10, intMap(snapshot.get("tool_call_budgets")).get("getPortfolioSiloSnapshot"));
    }

    @Test
    void intersectionDropsSearchWeb() {
        UserCapabilities caps = resolver.resolve(new User());
        assertTrue(caps.allowsTool("searchWeb"));

        Map<String, Object> snapshot = BacktestSceneCapabilityComposer.compose(caps);

        List<String> allowed = stringList(snapshot.get("allowed_tools"));
        List<String> denied = stringList(snapshot.get("denied_tools"));
        assertFalse(allowed.contains("searchWeb"));
        assertTrue(denied.contains("searchWeb"));
        assertFalse(allowed.contains("getUsMarketNews"));
        assertFalse(allowed.contains("ragSearch"));
        assertFalse(allowed.contains("spawnSubAgent"));
        assertFalse(allowed.contains("queryMarketDb"));
        assertFalse(allowed.contains("queryBusinessData"));
    }

    @Test
    void isBacktestContextReadsScenarioFromJsonObjectOrExtString() {
        assertTrue(BacktestSceneCapabilityComposer.isBacktestContextJson(
                "{\"scenario\":\"portfolio_rule_backtest\",\"readOnlyBacktest\":true}"));
        assertFalse(BacktestSceneCapabilityComposer.isBacktestContextJson(
                "{\"scenario\":\"general_research\"}"));
        assertTrue(BacktestSceneCapabilityComposer.isBacktestRunExt(
                "{\"context_json\":\"{\\\"scenario\\\":\\\"portfolio_rule_backtest\\\"}\"}"));
        assertTrue(BacktestSceneCapabilityComposer.isBacktestRunExt(
                "{\"context_json\":{\"scenario\":\"portfolio_rule_backtest\"}}"));
        assertFalse(BacktestSceneCapabilityComposer.isBacktestRunExt("{\"context_json\":{}}"));
    }

    @SuppressWarnings("unchecked")
    private static List<String> stringList(Object value) {
        return (List<String>) value;
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Integer> intMap(Object value) {
        return (Map<String, Integer>) value;
    }
}
