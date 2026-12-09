package world.willfrog.agentlangchain.execution;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import world.willfrog.agent.platform.service.AgentCreditService;
import world.willfrog.agent.platform.tools.ToolCreditRuleLookup;
import world.willfrog.agent.tools.registry.AgentToolRegistry;
import world.willfrog.agent.tools.registry.AgentToolRegistry.ToolDeclaration;
import world.willfrog.agent.tools.router.ToolWeightedLimitService;
import world.willfrog.agentlangchain.config.LangchainToolConcurrencyThrottle;
import world.willfrog.agentlangchain.tools.LangchainRepeatedToolCallGuard;

import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 一条独立的工具声明不必写入生产名单，五个消费方的纯函数按字段认出治理成员。
 */
class ToolGovernanceMembersConsumerTest {

    @Test
    void syntheticDeclaration_isRecognizedByAllFiveConsumers() {
        ToolDeclaration synthetic = new ToolDeclaration(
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

        assertTrue(LangchainRepeatedToolCallGuard.isGuarded(synthetic));
        assertTrue(LangchainToolConcurrencyThrottle.isConcurrencyThrottled(synthetic));
        assertEquals(ToolRetrySafety.IDEMPOTENT, ToolRetrySafetyCatalog.safetyOf(synthetic));

        AgentCreditService credits = new AgentCreditService(
                null, null, null, null, null, null, new ObjectMapper());
        ReflectionTestUtils.setField(credits, "defaultToolCost", 1);
        ReflectionTestUtils.setField(credits, "executePythonCost", 5);
        assertEquals(5, credits.calculateToolCreditsForRule(synthetic.creditRule().name(), false));

        assertTrue(ToolWeightedLimitService.isWeightLimitExempt(synthetic));
        assertEquals(2, ToolWeightedLimitService.countBatchItems(
                synthetic.batchCountKeys(), Map.of("keyword", "a|b"), new ObjectMapper()));
    }

    @Test
    void productionTools_areRecognizedByConsumers() {
        assertTrue(LangchainRepeatedToolCallGuard.isGuardedDatabaseTool("getStockDaily"));
        assertTrue(LangchainRepeatedToolCallGuard.isGuardedDatabaseTool("queryDataset"));
        assertTrue(LangchainRepeatedToolCallGuard.isGuardedDatabaseTool("queryMarketDb"));
        assertFalse(LangchainRepeatedToolCallGuard.isGuardedDatabaseTool("searchWeb"));
        assertFalse(LangchainRepeatedToolCallGuard.isGuardedDatabaseTool("futureWriteTool"));

        assertTrue(LangchainToolConcurrencyThrottle.isConcurrencyThrottled("executePython"));
        assertFalse(LangchainToolConcurrencyThrottle.isConcurrencyThrottled("searchAssetInfo"));

        ToolRetrySafetyCatalog catalog = new ToolRetrySafetyCatalog();
        assertThat(catalog.declaredSafety().keySet())
                .containsExactlyInAnyOrderElementsOf(AgentToolRegistry.declaredToolNames());
        assertEquals(ToolRetrySafety.IDEMPOTENT, catalog.safetyOf("queryDataset"));
        assertEquals(ToolRetrySafety.READ_ONLY, catalog.safetyOf("getSpecialAssetDaily"));
        assertEquals(ToolRetrySafety.UNSAFE, catalog.safetyOf("futureWriteTool"));

        assertEquals(ToolCreditRuleLookup.EXECUTE_PYTHON, ToolCreditRuleLookup.of("executePython"));
        assertTrue(ToolWeightedLimitService.isWeightLimitExempt("searchWeb"));
        assertTrue(ToolWeightedLimitService.isWeightLimitExempt("checkParallelLimits"));
        assertFalse(ToolWeightedLimitService.isWeightLimitExempt("getStockDaily"));
    }
}
