package world.willfrog.agentlangchain.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import world.willfrog.agent.platform.capability.UserCapabilities;
import world.willfrog.agent.platform.config.AgentLlmProperties;
import world.willfrog.agent.platform.service.PromptAuthorityTestingExtension;
import world.willfrog.agent.platform.service.AgentLlmLocalConfigLoader;
import world.willfrog.agent.tools.dataset.DatasetRegistry;
import world.willfrog.agent.tools.dataset.DatasetWriter;
import world.willfrog.agent.tools.dataset.ListMyDataTool;
import world.willfrog.agent.tools.dataset.ManifestWriter;
import world.willfrog.agent.tools.market.MarketDataTools;
import world.willfrog.agent.tools.python.SandboxFileTools;
import world.willfrog.alphafrogmicro.agent.idl.AgentToolMessage;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

@ExtendWith(PromptAuthorityTestingExtension.class)
class LangchainToolCatalogServiceTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void listToolMessages_shouldExposeAdvancedMarketDataSchemasAndKeepSimpleFields() throws Exception {
        MarketDataTools marketDataTools = new MarketDataTools(
                mock(DatasetWriter.class),
                mock(DatasetRegistry.class),
                mock(ManifestWriter.class),
                mock(AgentLlmLocalConfigLoader.class),
                new AgentLlmProperties(),
                objectMapper
        );
        LangchainToolCatalogService service = new LangchainToolCatalogService(
                marketDataTools,
                null,
                null,
                null,
                null,
                null,
                new ListMyDataTool(objectMapper),
                null,
                null,
                null,
                objectMapper,
                null
        );

        List<AgentToolMessage> tools = service.listToolMessages();
        AgentToolMessage searchIndex = tools.stream()
                .filter(tool -> "searchIndex".equals(tool.getName()))
                .findFirst()
                .orElseThrow();
        JsonNode searchIndexProps = objectMapper.readTree(searchIndex.getParametersJson()).path("properties");
        assertTrue(searchIndexProps.has("keyword"));
        assertTrue(searchIndexProps.has("mode"));
        assertTrue(searchIndexProps.has("advancedQuery"));
        assertTrue(searchIndexProps.path("advancedQuery").path("properties").has("conditions"));

        AgentToolMessage searchAssetInfo = tools.stream()
                .filter(tool -> "searchAssetInfo".equals(tool.getName()))
                .findFirst()
                .orElseThrow();
        JsonNode searchAssetProps = objectMapper.readTree(searchAssetInfo.getParametersJson()).path("properties");
        assertTrue(searchAssetProps.has("query"));
        assertTrue(searchAssetProps.has("advancedQuery"));
        assertTrue(searchAssetProps.path("advancedQuery").path("properties").has("asset_type"));
        assertTrue(searchAssetProps.path("advancedQuery").path("properties").has("conditions"));
        assertTrue(searchAssetProps.has("assetTypes"));
        assertTrue(searchAssetProps.has("mode"));
    }

    @Test
    void listToolMessages_shouldExposeListMyData() throws Exception {
        LangchainToolCatalogService service = new LangchainToolCatalogService(
                null,
                null,
                null,
                null,
                null,
                null,
                new ListMyDataTool(objectMapper),
                null,
                null,
                null,
                objectMapper,
                null
        );

        AgentToolMessage listMyData = service.listToolMessages().stream()
                .filter(tool -> "listMyData".equals(tool.getName()))
                .findFirst()
                .orElseThrow();

        JsonNode props = objectMapper.readTree(listMyData.getParametersJson()).path("properties");
        assertTrue(props.has("query_type"));
        assertTrue(props.has("grep"));
        assertTrue(props.has("related_dataset_ids"));
    }

    @Test
    void listToolMessages_shouldExposeResolveFinanceMethodsAlways() throws Exception {
        LangchainToolCatalogService service = new LangchainToolCatalogService(
                null,
                null,
                null,
                null,
                null,
                null,
                new ListMyDataTool(objectMapper),
                null,
                null,
                null,
                objectMapper,
                null
        );

        AgentToolMessage resolve = service.listToolMessages().stream()
                .filter(tool -> "resolveFinanceMethods".equals(tool.getName()))
                .findFirst()
                .orElseThrow();

        JsonNode props = objectMapper.readTree(resolve.getParametersJson()).path("properties");
        assertTrue(props.has("query"));
        assertTrue(props.has("context"));
        assertTrue(resolve.getDescription().contains("raw natural-language"));
    }

    @Test
    void listAllowedFiltersToBudgetPositiveTools() {
        LangchainToolCatalogService service = new LangchainToolCatalogService(
                null,
                null,
                null,
                null,
                null,
                null,
                new ListMyDataTool(objectMapper),
                null,
                null,
                null,
                objectMapper,
                null
        );
        UserCapabilities caps = UserCapabilities.builder()
                .roleKey("info_collection")
                .allowedTools(List.of("listMyData"))
                .toolCallBudgets(java.util.Map.of("listMyData", 10, "executePython", 0))
                .build();

        List<String> names = service.listAllowed(caps).stream().map(AgentToolMessage::getName).toList();
        assertEquals(List.of("listMyData"), names);
        assertTrue(service.listAll().size() >= names.size());
    }

    @Test
    void listToolMessages_neverExposesSkillWorkspaceFileToolsEvenWhenSandboxFileToolsPresent() {
        LangchainToolCatalogService service = new LangchainToolCatalogService(
                null,
                null,
                null,
                null,
                null,
                null,
                new ListMyDataTool(objectMapper),
                null,
                null,
                null,
                objectMapper,
                new SandboxFileTools(objectMapper)
        );

        List<String> names = service.listToolMessages().stream().map(AgentToolMessage::getName).toList();
        for (String tool : List.of("listFiles", "readFile", "writeFile", "editFile", "deleteFile", "grepFiles",
                "queryBusinessData")) {
            org.junit.jupiter.api.Assertions.assertFalse(names.contains(tool),
                    "对外全量目录不传技能形态开关，技能形态专属新工具不应出现: " + tool);
        }
    }
}
