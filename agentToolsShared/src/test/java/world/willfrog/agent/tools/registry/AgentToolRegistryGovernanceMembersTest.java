package world.willfrog.agent.tools.registry;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import world.willfrog.agent.platform.service.AgentCreditService;
import world.willfrog.agent.platform.tools.ToolCreditRuleLookup;
import world.willfrog.agent.tools.router.ToolWeightedLimitService;

import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 治理成员登记即生效：一条独立声明不必写入生产名单，
 * 五个消费方里本模块能直接调用的纯函数按字段认出成员。
 */
class AgentToolRegistryGovernanceMembersTest {

    @Test
    void productionTools_carryExpectedGovernanceMembers() {
        assertTrue(AgentToolRegistry.require("executePython").concurrencyThrottled());
        assertTrue(AgentToolRegistry.require("getStockDaily").repeatGuarded());
        assertEquals(AgentToolRegistry.RetrySafety.IDEMPOTENT,
                AgentToolRegistry.require("queryDataset").retrySafety());
        assertEquals(AgentToolRegistry.CreditRule.EXECUTE_PYTHON,
                AgentToolRegistry.require("executePython").creditRule());
        assertTrue(AgentToolRegistry.require("searchWeb").weightLimitExempt());
        assertTrue(AgentToolRegistry.require("checkParallelLimits").weightLimitExempt());
        assertTrue(AgentToolRegistry.require("queryMarketDb").repeatGuarded());
        assertEquals(AgentToolRegistry.RetrySafety.READ_ONLY,
                AgentToolRegistry.require("getSpecialAssetDaily").retrySafety());
        assertEquals(AgentToolRegistry.RetrySafety.UNSAFE,
                AgentToolRegistry.require("spawnSubAgent").retrySafety());
    }

    @Test
    void syntheticDeclaration_isRecognizedByWeightedLimitAndCreditHelpers() {
        AgentToolRegistry.ToolDeclaration synthetic = new AgentToolRegistry.ToolDeclaration(
                "syntheticGovTool",
                AgentToolRegistry.Domain.META,
                AgentToolRegistry.CapabilityGate.NONE,
                AgentToolRegistry.Compression.ELIGIBLE,
                null,
                AgentToolRegistry.CacheFamily.NONE,
                Set.of(),
                AgentToolRegistry.BatchCountKeys.QUERY,
                AgentToolRegistry.CanonicalSpec.NONE,
                "SyntheticTools")
                .withConcurrencyThrottled(true)
                .withRepeatGuarded(true)
                .withRetrySafety(AgentToolRegistry.RetrySafety.IDEMPOTENT)
                .withCreditRule(AgentToolRegistry.CreditRule.EXECUTE_PYTHON)
                .withWeightLimitExempt(true);

        assertTrue(synthetic.concurrencyThrottled());
        assertTrue(synthetic.repeatGuarded());
        assertEquals(AgentToolRegistry.RetrySafety.IDEMPOTENT, synthetic.retrySafety());
        assertEquals(AgentToolRegistry.CreditRule.EXECUTE_PYTHON, synthetic.creditRule());
        assertTrue(ToolWeightedLimitService.isWeightLimitExempt(synthetic));
        assertEquals(2, ToolWeightedLimitService.countBatchItems(
                synthetic.batchCountKeys(), Map.of("query", "a|b"), new ObjectMapper()));

        AgentCreditService credits = new AgentCreditService(
                null, null, null, null, null, null, new ObjectMapper());
        ReflectionTestUtils.setField(credits, "defaultToolCost", 1);
        ReflectionTestUtils.setField(credits, "executePythonCost", 5);
        assertEquals(5, credits.calculateToolCreditsForRule(synthetic.creditRule().name(), false));
        assertEquals(1, credits.calculateToolCreditsForRule(
                AgentToolRegistry.CreditRule.DEFAULT.name(), false));
    }

    @Test
    void unregisteredTool_isNotAGovernanceMember() {
        assertTrue(AgentToolRegistry.find("futureWriteTool").isEmpty());
        assertFalse(ToolWeightedLimitService.isWeightLimitExempt("futureWriteTool"));
        assertEquals(ToolCreditRuleLookup.DEFAULT, ToolCreditRuleLookup.of("futureWriteTool"));
        assertEquals(1, ToolWeightedLimitService.countBatchItems(
                AgentToolRegistry.BatchCountKeys.NONE, Map.of("query", "a|b"), new ObjectMapper()));
    }

    @Test
    void registryBind_exposesExecutePythonCreditRuleByName() {
        assertEquals(ToolCreditRuleLookup.EXECUTE_PYTHON, ToolCreditRuleLookup.of("executePython"));
        assertEquals(ToolCreditRuleLookup.DEFAULT, ToolCreditRuleLookup.of("getStockDaily"));
    }
}
