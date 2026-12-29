package world.willfrog.agentlangchain.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import world.willfrog.agent.platform.service.PromptAuthorityTestingExtension;
import world.willfrog.agent.platform.artifact.ToolOutputRefService;
import world.willfrog.agent.platform.config.AgentLlmProperties;
import world.willfrog.agent.platform.form.FormToolPolicy;
import world.willfrog.agent.platform.service.AgentLlmLocalConfigLoader;
import world.willfrog.agent.tools.compaction.RereadToolHandler;
import world.willfrog.agent.tools.dataset.DatasetRegistry;
import world.willfrog.agent.tools.dataset.DatasetWriter;
import world.willfrog.agent.tools.dataset.ListMyDataTool;
import world.willfrog.agent.tools.dataset.ManifestWriter;
import world.willfrog.agent.tools.dataset.PromoteDatasetTool;
import world.willfrog.agent.tools.docs.LoadToolGuideTool;
import world.willfrog.agent.tools.market.MarketDataTools;
import world.willfrog.agent.tools.dataanalysis.DatasetQueryTools;
import world.willfrog.agent.tools.dataanalysis.MarketDbQueryTools;
import world.willfrog.agent.tools.python.PythonSandboxTools;
import world.willfrog.agent.tools.rag.RagTools;
import world.willfrog.agent.tools.registry.AgentToolRegistry;
import world.willfrog.agent.tools.search.SearchTools;
import world.willfrog.alphafrogmicro.agent.idl.AgentToolMessage;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * 对外 API 目录（LangchainToolCatalogService）与运行时共享构建路径的一致性契约测试。
 */
@ExtendWith(PromptAuthorityTestingExtension.class)
class LangchainToolCatalogServiceConsistencyTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    private LangchainToolCatalogService service;
    private MarketDataTools marketDataTools;
    private RagTools ragTools;
    private SearchTools searchTools;
    private PythonSandboxTools pythonSandboxTools;
    private DatasetQueryTools datasetQueryTools;
    private MarketDbQueryTools marketDbQueryTools;
    private ListMyDataTool listMyDataTool;
    private PromoteDatasetTool promoteDatasetTool;
    private LoadToolGuideTool loadToolGuideTool;
    private RereadToolHandler rereadToolHandler;

    @BeforeEach
    void setUp() {
        marketDataTools = new MarketDataTools(
                mock(DatasetWriter.class),
                mock(DatasetRegistry.class),
                mock(ManifestWriter.class),
                mock(AgentLlmLocalConfigLoader.class),
                new AgentLlmProperties(),
                objectMapper
        );
        ragTools = new RagTools(objectMapper);
        searchTools = new SearchTools(objectMapper);
        pythonSandboxTools = new PythonSandboxTools(objectMapper);
        datasetQueryTools = new DatasetQueryTools(objectMapper);
        marketDbQueryTools = new MarketDbQueryTools(objectMapper);
        listMyDataTool = new ListMyDataTool(objectMapper);
        promoteDatasetTool = new PromoteDatasetTool(objectMapper);
        loadToolGuideTool = new LoadToolGuideTool(objectMapper);
        rereadToolHandler = new RereadToolHandler(mock(ToolOutputRefService.class), objectMapper);

        service = new LangchainToolCatalogService(
                marketDataTools,
                ragTools,
                searchTools,
                pythonSandboxTools,
                datasetQueryTools,
                marketDbQueryTools,
                listMyDataTool,
                promoteDatasetTool,
                loadToolGuideTool,
                rereadToolHandler,
                objectMapper,
                null
        );
    }

    @Test
    void apiCatalogNamesEqualRuntimeBuilderWithAllGatesOn() {
        Set<String> apiNames = service.listToolMessages().stream()
                .map(AgentToolMessage::getName)
                .collect(Collectors.toSet());

        Set<String> runtimeNames = ToolCatalogBuilder.buildSpecifications(
                marketDataTools,
                ragTools,
                searchTools,
                pythonSandboxTools,
                datasetQueryTools,
                marketDbQueryTools,
                listMyDataTool,
                promoteDatasetTool,
                loadToolGuideTool,
                rereadToolHandler,
                true,
                true,
                true,
                null,
                false
        ).stream()
                .map(dev.langchain4j.agent.tool.ToolSpecification::name)
                .collect(Collectors.toSet());

        assertEquals(runtimeNames, apiNames,
                "API 目录应与运行时 builder 在能力门控全开时的结果一致");
        Set<String> expected = AgentToolRegistry.declaredToolNames().stream()
                .filter(name -> !FormToolPolicy.SKILL_EXCLUSIVE_TOOLS.contains(name))
                .collect(Collectors.toSet());
        assertEquals(expected, apiNames,
                "API 全量视图应包含旧形态 33 个声明，不包含技能形态专属新工具（六项文件工具与统一业务数据入口）");
        assertFalse(apiNames.contains("queryBusinessData"),
                "API 全量视图不应包含统一业务数据入口");
    }

    @Test
    void apiCatalogContainsLoadToolGuideAndRereadToolResult() {
        Set<String> apiNames = service.listToolMessages().stream()
                .map(AgentToolMessage::getName)
                .collect(Collectors.toSet());

        assertTrue(apiNames.contains("loadToolGuide"),
                "D05 后 API 目录应包含 loadToolGuide");
        assertTrue(apiNames.contains("rereadToolResult"),
                "D05 后 API 目录应包含 rereadToolResult");
    }

    @Test
    void apiCatalogKeepsCanonicalMergedAdvancedSchemas() throws Exception {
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

        AgentToolMessage getExchangeAssetDaily = tools.stream()
                .filter(tool -> "getExchangeAssetDaily".equals(tool.getName()))
                .findFirst()
                .orElseThrow();
        JsonNode exchangeProps = objectMapper.readTree(getExchangeAssetDaily.getParametersJson()).path("properties");
        assertTrue(exchangeProps.has("tsCode"));
        assertTrue(exchangeProps.has("advancedQuery"));
    }

    @Test
    void apiCatalogContainsResolveFinanceMethodsAndCheckParallelLimits() {
        Set<String> apiNames = service.listToolMessages().stream()
                .map(AgentToolMessage::getName)
                .collect(Collectors.toSet());

        assertTrue(apiNames.contains("resolveFinanceMethods"),
                "API 目录应始终包含 resolveFinanceMethods");
        assertFalse(apiNames.contains("checkParallelLimits"),
                "API 目录不应再包含已删除的 checkParallelLimits");
    }
}
