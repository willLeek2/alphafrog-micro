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
 * 测试线程往登记表追加一条声明后，五个消费方按工具名认出治理成员；测完还原。
 */
class ToolGovernanceMembersConsumerTest {

    @Test
    void appendedDeclaration_isRecognizedByNameByAllFiveConsumers() {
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
                .withWeightLimitExempt(true)
                .withCreditExempt(true);

        AgentToolRegistry.withTestDeclaration(synthetic, () -> {
            assertTrue(AgentToolRegistry.find("syntheticGovTool").isPresent());
            assertTrue(AgentToolRegistry.all().stream()
                    .anyMatch(declaration -> "syntheticGovTool".equals(declaration.name())));

            assertTrue(LangchainRepeatedToolCallGuard.isGuardedDatabaseTool("syntheticGovTool"));
            assertTrue(LangchainToolConcurrencyThrottle.isConcurrencyThrottled("syntheticGovTool"));
            assertEquals(ToolRetrySafety.IDEMPOTENT,
                    new ToolRetrySafetyCatalog().safetyOf("syntheticGovTool"));

            AgentCreditService credits = new AgentCreditService(
                    null, null, null, null, null, null, new ObjectMapper());
            ReflectionTestUtils.setField(credits, "defaultToolCost", 1);
            ReflectionTestUtils.setField(credits, "executePythonCost", 5);
            assertEquals(ToolCreditRuleLookup.EXECUTE_PYTHON, ToolCreditRuleLookup.of("syntheticGovTool"));
            assertTrue(ToolCreditRuleLookup.isCreditExempt("syntheticGovTool"));
            assertEquals(5, credits.calculateToolCredits("syntheticGovTool", false));

            assertTrue(ToolWeightedLimitService.isWeightLimitExempt("syntheticGovTool"));
            assertEquals(2, ToolWeightedLimitService.countBatchItems(
                    AgentToolRegistry.find("syntheticGovTool").orElseThrow().batchCountKeys(),
                    Map.of("keyword", "a|b"), new ObjectMapper()));
        });

        assertTrue(AgentToolRegistry.find("syntheticGovTool").isEmpty());
        assertFalse(LangchainRepeatedToolCallGuard.isGuardedDatabaseTool("syntheticGovTool"));
        assertFalse(LangchainToolConcurrencyThrottle.isConcurrencyThrottled("syntheticGovTool"));
        assertEquals(ToolRetrySafety.UNSAFE, new ToolRetrySafetyCatalog().safetyOf("syntheticGovTool"));
        assertEquals(ToolCreditRuleLookup.DEFAULT, ToolCreditRuleLookup.of("syntheticGovTool"));
        assertFalse(ToolCreditRuleLookup.isCreditExempt("syntheticGovTool"));
        assertFalse(ToolWeightedLimitService.isWeightLimitExempt("syntheticGovTool"));
    }

    @Test
    void productionTools_areRecognizedByConsumers() {
        assertTrue(LangchainRepeatedToolCallGuard.isGuardedDatabaseTool("getStockDaily"));
        assertTrue(LangchainRepeatedToolCallGuard.isGuardedDatabaseTool("queryDataset"));
        assertTrue(LangchainRepeatedToolCallGuard.isGuardedDatabaseTool("queryMarketDb"));
        assertTrue(LangchainRepeatedToolCallGuard.isGuardedDatabaseTool("queryBusinessData"));
        assertFalse(LangchainRepeatedToolCallGuard.isGuardedDatabaseTool("searchWeb"));
        assertFalse(LangchainRepeatedToolCallGuard.isGuardedDatabaseTool("futureWriteTool"));

        assertTrue(LangchainToolConcurrencyThrottle.isConcurrencyThrottled("executePython"));
        assertFalse(LangchainToolConcurrencyThrottle.isConcurrencyThrottled("searchAssetInfo"));
        assertFalse(LangchainToolConcurrencyThrottle.isConcurrencyThrottled("queryBusinessData"));

        ToolRetrySafetyCatalog catalog = new ToolRetrySafetyCatalog();
        assertThat(catalog.declaredSafety().keySet())
                .containsExactlyInAnyOrderElementsOf(AgentToolRegistry.declaredToolNames());
        assertEquals(ToolRetrySafety.IDEMPOTENT, catalog.safetyOf("queryDataset"));
        assertEquals(ToolRetrySafety.READ_ONLY, catalog.safetyOf("getSpecialAssetDaily"));
        assertEquals(ToolRetrySafety.UNSAFE, catalog.safetyOf("queryBusinessData"));
        assertEquals(ToolRetrySafety.UNSAFE, catalog.safetyOf("futureWriteTool"));

        assertEquals(ToolCreditRuleLookup.EXECUTE_PYTHON, ToolCreditRuleLookup.of("executePython"));
        assertEquals(ToolCreditRuleLookup.DEFAULT, ToolCreditRuleLookup.of("queryBusinessData"));
        assertFalse(ToolCreditRuleLookup.isCreditExempt("getStockDaily"));
        assertFalse(ToolCreditRuleLookup.isCreditExempt("queryBusinessData"));
        assertTrue(ToolWeightedLimitService.isWeightLimitExempt("searchWeb"));
        assertFalse(ToolWeightedLimitService.isWeightLimitExempt("getStockDaily"));
        assertFalse(ToolWeightedLimitService.isWeightLimitExempt("queryBusinessData"));
    }
}
