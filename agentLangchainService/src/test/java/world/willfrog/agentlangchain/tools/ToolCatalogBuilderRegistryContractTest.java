package world.willfrog.agentlangchain.tools;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.ToolSpecification;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import world.willfrog.agent.platform.artifact.ToolOutputRefService;
import world.willfrog.agent.platform.service.PromptAuthorityTestingExtension;
import world.willfrog.agent.platform.config.AgentLlmProperties;
import world.willfrog.agent.platform.service.ToolDescriptionTexts;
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

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * ToolCatalogBuilder 与 AgentToolRegistry 的契约测试。
 *
 * <p>保证：能力门控关闭时按注册表元数据精确移除；能力门控开启时目录与注册表声明一一对应；
 * 任何构建出来的工具名都必须是已声明的（fail-closed）。</p>
 */
@ExtendWith(PromptAuthorityTestingExtension.class)
class ToolCatalogBuilderRegistryContractTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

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
                null,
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
    }

    @Test
    void withAllGatesOn_catalogEqualsDeclaredToolNames() {
        Set<String> built = names(ToolCatalogBuilder.buildSpecifications(
                marketDataTools, ragTools, searchTools, pythonSandboxTools, datasetQueryTools, marketDbQueryTools, listMyDataTool, promoteDatasetTool,
                loadToolGuideTool, rereadToolHandler, true, true, true));

        assertEquals(AgentToolRegistry.declaredToolNames(), built,
                "两个门控都开启时，构建出的目录应与注册表声明完全一致");
        // 需求 06 拆 executeQuery 为 queryDataset + queryMarketDb，30 -> 31；
        // 需求 05 删 checkParallelLimits 后回到 30。
        assertEquals(30, built.size(), "注册表声明面应保持 30 个工具");
    }

    @Test
    void catalogDescriptionsMustMatchAuthorityFiles() {
        List<ToolSpecification> specs = ToolCatalogBuilder.buildSpecifications(
                marketDataTools, ragTools, searchTools, pythonSandboxTools, datasetQueryTools, marketDbQueryTools, listMyDataTool, promoteDatasetTool,
                loadToolGuideTool, rereadToolHandler, true, true, true);
        for (ToolSpecification spec : specs) {
            assertEquals(ToolDescriptionTexts.require(spec.name()), spec.description(),
                    spec.name() + " 的目录说明必须等于进程默认集合正文");
        }
    }

    @Test
    void withWebSearchOff_searchWebAbsentAndOthersPresent() {
        Set<String> built = names(ToolCatalogBuilder.buildSpecifications(
                marketDataTools, ragTools, searchTools, pythonSandboxTools, datasetQueryTools, marketDbQueryTools, listMyDataTool, promoteDatasetTool,
                loadToolGuideTool, rereadToolHandler, false, true, true));

        assertFalse(built.contains("searchWeb"), "webSearch 关闭时应移除 searchWeb");
        Set<String> expected = AgentToolRegistry.declaredToolNames().stream()
                .filter(n -> !"searchWeb".equals(n))
                .collect(Collectors.toSet());
        assertEquals(expected, built, "其余工具应保持不变");
    }

    @Test
    void withCodeInterpreterOff_executePythonAbsentAndOthersPresent() {
        Set<String> built = names(ToolCatalogBuilder.buildSpecifications(
                marketDataTools, ragTools, searchTools, pythonSandboxTools, datasetQueryTools, marketDbQueryTools, listMyDataTool, promoteDatasetTool,
                loadToolGuideTool, rereadToolHandler, true, false, true));

        assertFalse(built.contains("executePython"), "codeInterpreter 关闭时应移除 executePython");
        Set<String> expected = AgentToolRegistry.declaredToolNames().stream()
                .filter(n -> !"executePython".equals(n))
                .collect(Collectors.toSet());
        assertEquals(expected, built, "其余工具应保持不变");
    }

    @Test
    void withBothGatesOff_searchWebAndExecutePythonAbsentAndOthersPresent() {
        Set<String> built = names(ToolCatalogBuilder.buildSpecifications(
                marketDataTools, ragTools, searchTools, pythonSandboxTools, datasetQueryTools, marketDbQueryTools, listMyDataTool, promoteDatasetTool,
                loadToolGuideTool, rereadToolHandler, false, false, true));

        assertFalse(built.contains("searchWeb"), "webSearch 关闭时应移除 searchWeb");
        assertFalse(built.contains("executePython"), "codeInterpreter 关闭时应移除 executePython");
        Set<String> expected = AgentToolRegistry.declaredToolNames().stream()
                .filter(n -> !"searchWeb".equals(n) && !"executePython".equals(n))
                .collect(Collectors.toSet());
        assertEquals(expected, built, "其余工具应保持不变");
    }

    @Test
    void everyBuiltToolNameIsDeclared_failClosedProof() {
        for (boolean webSearch : List.of(true, false)) {
            for (boolean codeInterpreter : List.of(true, false)) {
                for (boolean smartRetrieval : List.of(true, false)) {
                    Set<String> built = names(ToolCatalogBuilder.buildSpecifications(
                            marketDataTools, ragTools, searchTools, pythonSandboxTools, datasetQueryTools, marketDbQueryTools, listMyDataTool, promoteDatasetTool,
                            loadToolGuideTool, rereadToolHandler, webSearch, codeInterpreter, smartRetrieval));

                    assertTrue(AgentToolRegistry.declaredToolNames().containsAll(built),
                            "任意门控组合下，构建出的名字都必须是注册表已声明的（fail-closed）");
                }
            }
        }
    }

    @Test
    void withSmartRetrievalOff_ragToolsAbsentAndOthersPresent() {
        Set<String> built = names(ToolCatalogBuilder.buildSpecifications(
                marketDataTools, ragTools, searchTools, pythonSandboxTools, datasetQueryTools, marketDbQueryTools, listMyDataTool, promoteDatasetTool,
                loadToolGuideTool, rereadToolHandler, true, true, false));

        assertFalse(built.contains("ragSearch"), "智能检索关闭时应移除 ragSearch");
        assertFalse(built.contains("loadDocument"), "智能检索关闭时应移除 loadDocument");
        Set<String> expected = AgentToolRegistry.declaredToolNames().stream()
                .filter(n -> !"ragSearch".equals(n) && !"loadDocument".equals(n))
                .collect(Collectors.toSet());
        assertEquals(expected, built, "其余工具应保持不变");
    }

    private Set<String> names(List<ToolSpecification> specifications) {
        return specifications.stream()
                .map(ToolSpecification::name)
                .collect(Collectors.toCollection(java.util.LinkedHashSet::new));
    }
}
