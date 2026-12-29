package world.willfrog.agentlangchain.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.internal.JsonSchemaElementJsonUtils;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import dev.langchain4j.model.chat.request.json.JsonStringSchema;
import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import world.willfrog.agent.platform.config.AgentLlmProperties;
import world.willfrog.agent.tools.registry.AgentToolRegistry;
import world.willfrog.agent.tools.registry.AgentToolRegistry.BatchCountKeys;
import world.willfrog.agent.tools.registry.AgentToolRegistry.CacheFamily;
import world.willfrog.agent.tools.registry.AgentToolRegistry.CanonicalSpec;
import world.willfrog.agent.tools.registry.AgentToolRegistry.CapabilityGate;
import world.willfrog.agent.tools.registry.AgentToolRegistry.Compression;
import world.willfrog.agent.tools.registry.AgentToolRegistry.CreditRule;
import world.willfrog.agent.tools.registry.AgentToolRegistry.Dependency;
import world.willfrog.agent.tools.registry.AgentToolRegistry.Domain;
import world.willfrog.agent.tools.registry.AgentToolRegistry.ExecutionMode;
import world.willfrog.agent.tools.registry.AgentToolRegistry.ParallelGroup;
import world.willfrog.agent.tools.registry.AgentToolRegistry.RetrySafety;
import world.willfrog.agent.tools.router.ToolWeightedLimitService;
import world.willfrog.agentlangchain.execution.ToolPromptCatalog;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.Semaphore;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 统一业务数据入口的登记、工具规格、治理权重配置与限流行为契约测试。
 */
class BusinessDataRegistrationContractTest {

    private static final Map<String, Object> SAMPLE_PARAMS = Map.of(
            "capability", "stock_info",
            "params", Map.of("tsCode", "000001.SZ"),
            "outputFileName", "stock_info.csv");

    @Test
    void registryDeclaration_hasExpectedGovernanceMetadata() {
        AgentToolRegistry.ToolDeclaration declaration = AgentToolRegistry.require("queryBusinessData");

        assertEquals(Domain.META, declaration.domain());
        assertEquals(CapabilityGate.SKILL_WORKSPACE, declaration.capabilityGate());
        assertEquals(Compression.EXEMPT, declaration.compression());
        assertNotNull(declaration.compressionExemptionReason());
        assertFalse(declaration.compressionExemptionReason().isBlank());
        assertEquals(CacheFamily.NONE, declaration.cacheFamily());
        assertEquals(Set.of(ParallelGroup.SEARCH, ParallelGroup.DAILY,
                        ParallelGroup.CALENDAR, ParallelGroup.ADVANCED),
                declaration.parallelGroups());
        assertEquals(BatchCountKeys.NONE, declaration.batchCountKeys());
        assertEquals(CanonicalSpec.NONE, declaration.canonicalSpec());
        assertEquals("BusinessDataEntryTool", declaration.beanClassName());
        assertEquals(Set.of(Dependency.SANDBOX_GATEWAY), declaration.dependencies());
        assertEquals(ExecutionMode.INLINE, declaration.executionMode());
        assertFalse(declaration.concurrencyThrottled());
        assertTrue(declaration.repeatGuarded());
        assertEquals(RetrySafety.UNSAFE, declaration.retrySafety());
        assertEquals(CreditRule.DEFAULT, declaration.creditRule());
        assertFalse(declaration.weightLimitExempt());
        assertFalse(declaration.creditExempt());
        assertEquals("业务数据入口", declaration.displayName());
    }

    @Test
    void manualSpecification_hasOpaqueParamsWithoutDescriptionTexts() {
        ToolSpecification specification = BusinessDataToolCatalog.specification();

        assertEquals("queryBusinessData", specification.name());
        JsonObjectSchema schema = specification.parameters();
        assertInstanceOf(JsonObjectSchema.class, schema);
        assertEquals(Set.of("capability", "params", "outputFileName"), schema.properties().keySet());
        assertInstanceOf(JsonStringSchema.class, schema.properties().get("capability"));
        assertInstanceOf(JsonStringSchema.class, schema.properties().get("outputFileName"));
        JsonObjectSchema paramsSchema = assertInstanceOf(JsonObjectSchema.class,
                schema.properties().get("params"));
        assertEquals(Boolean.TRUE, paramsSchema.additionalProperties());
        assertTrue(paramsSchema.properties() == null || paramsSchema.properties().isEmpty());
        assertEquals(List.of("capability", "params", "outputFileName"), schema.required());
        assertEquals(Boolean.FALSE, schema.additionalProperties());
        assertNull(schema.description());

        Map<String, Object> schemaJson = JsonSchemaElementJsonUtils.toMap(schema);
        assertTrue(ToolPromptCatalog.descriptionTexts(schemaJson).isEmpty(),
                "三个属性都不带参数描述，不应要求 tool.parameters.queryBusinessData 片段");
    }

    @Test
    void exampleConfig_registersGovernanceWeightEntry() throws Exception {
        JsonNode root = new ObjectMapper().readTree(Files.readString(exampleConfigPath()));
        JsonNode tools = root.path("runtime").path("parallel").path("toolWeightedLimit").path("tools");
        JsonNode entry = tools.path("queryBusinessData");

        assertFalse(entry.isMissingNode(), "示例治理配置应包含 queryBusinessData 条目");
        assertEquals(4, entry.path("weight").asInt());
        assertEquals(1, entry.path("maxBatchItems").asInt());
        assertFalse(entry.path("requiresAdjFactorEnabled").asBoolean(false));

        int maxEncapsulatedWeight = 0;
        var fields = tools.fields();
        while (fields.hasNext()) {
            Map.Entry<String, JsonNode> tool = fields.next();
            if ("queryBusinessData".equals(tool.getKey())) {
                continue;
            }
            maxEncapsulatedWeight = Math.max(maxEncapsulatedWeight, tool.getValue().path("weight").asInt());
        }
        assertTrue(entry.path("weight").asInt() >= maxEncapsulatedWeight,
                "统一入口权重应不低于被封装工具的最大权重");
    }

    @Test
    void weightedLimitService_appliesConfiguredWeightAndNoopsWithoutEntry() {
        ToolWeightedLimitService configured = new ToolWeightedLimitService(
                propertiesWithEntry(Map.of("queryBusinessData", weightEntry(4, 1))), new ObjectMapper());
        assertEquals(4, configured.previewEffectiveWeight("queryBusinessData", SAMPLE_PARAMS));

        Optional<ToolWeightedLimitService.WeightLease> lease =
                configured.tryAcquire("queryBusinessData", SAMPLE_PARAMS);
        assertTrue(lease.isPresent());
        Semaphore semaphore = (Semaphore) ReflectionTestUtils.getField(configured, "semaphore");
        assertNotNull(semaphore, "有配置条目时应创建进程内权重信号量");
        assertEquals(8, semaphore.availablePermits(), "maxWeight=12 取得权重 4 后剩余 8");
        lease.get().release();
        assertEquals(12, semaphore.availablePermits(), "释放租约后许可恢复");

        ToolWeightedLimitService withoutEntry = new ToolWeightedLimitService(
                propertiesWithEntry(Map.of("queryDataset", weightEntry(4, 1))), new ObjectMapper());
        assertEquals(0, withoutEntry.previewEffectiveWeight("queryBusinessData", SAMPLE_PARAMS));
        Optional<ToolWeightedLimitService.WeightLease> noopLease =
                withoutEntry.tryAcquire("queryBusinessData", SAMPLE_PARAMS);
        assertTrue(noopLease.isPresent(), "未配置条目时直接放行");
        noopLease.get().release();
        assertNull(ReflectionTestUtils.getField(withoutEntry, "semaphore"),
                "未配置条目时不应创建权重信号量");
    }

    private static AgentLlmProperties propertiesWithEntry(
            Map<String, AgentLlmProperties.ToolWeightEntry> entries) {
        AgentLlmProperties.ToolWeightedLimit limit = new AgentLlmProperties.ToolWeightedLimit();
        limit.setEnabled(true);
        limit.setMaxWeight(12);
        limit.setDefaultWeight(2);
        limit.setTools(new LinkedHashMap<>(entries));
        AgentLlmProperties.Parallel parallel = new AgentLlmProperties.Parallel();
        parallel.setToolWeightedLimit(limit);
        AgentLlmProperties.Runtime runtime = new AgentLlmProperties.Runtime();
        runtime.setParallel(parallel);
        AgentLlmProperties properties = new AgentLlmProperties();
        properties.setRuntime(runtime);
        return properties;
    }

    private static AgentLlmProperties.ToolWeightEntry weightEntry(int weight, int maxBatchItems) {
        AgentLlmProperties.ToolWeightEntry entry = new AgentLlmProperties.ToolWeightEntry();
        entry.setWeight(weight);
        entry.setMaxBatchItems(maxBatchItems);
        entry.setRequiresAdjFactorEnabled(false);
        return entry;
    }

    private static Path exampleConfigPath() {
        Path moduleRelative = Path.of("config/agent-llm.local.example.json");
        if (Files.exists(moduleRelative)) {
            return moduleRelative;
        }
        return Path.of("agentLangchainService/config/agent-llm.local.example.json");
    }
}
