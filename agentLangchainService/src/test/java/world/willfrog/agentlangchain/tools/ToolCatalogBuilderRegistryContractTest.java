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
import world.willfrog.agent.tools.python.SandboxFileTools;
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
    private SandboxFileTools sandboxFileTools;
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
        sandboxFileTools = new SandboxFileTools(objectMapper);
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
                loadToolGuideTool, rereadToolHandler, true, true, true, sandboxFileTools, true));

        assertEquals(AgentToolRegistry.declaredToolNames(), built,
                "两个门控都开启时，构建出的目录应与注册表声明完全一致");
        // 声明面含 getUsMarketNews（本地英文美股新闻查询）。
        assertEquals(40, built.size(), "注册表声明面应保持 40 个工具（含技能形态专属新工具、统一业务数据入口与导出快照两项工具）");
    }

    @Test
    void catalogDescriptionsMustMatchAuthorityFiles() {
        List<ToolSpecification> specs = ToolCatalogBuilder.buildSpecifications(
                marketDataTools, ragTools, searchTools, pythonSandboxTools, datasetQueryTools, marketDbQueryTools, listMyDataTool, promoteDatasetTool,
                loadToolGuideTool, rereadToolHandler, true, true, true, sandboxFileTools, true);
        for (ToolSpecification spec : specs) {
            assertEquals(ToolDescriptionTexts.require(spec.name()), spec.description(),
                    spec.name() + " 的目录说明必须等于进程默认集合正文");
        }
    }

    @Test
    void withWebSearchOff_searchWebAbsentAndOthersPresent() {
        Set<String> built = names(ToolCatalogBuilder.buildSpecifications(
                marketDataTools, ragTools, searchTools, pythonSandboxTools, datasetQueryTools, marketDbQueryTools, listMyDataTool, promoteDatasetTool,
                loadToolGuideTool, rereadToolHandler, false, true, true, sandboxFileTools, true));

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
                loadToolGuideTool, rereadToolHandler, true, false, true, sandboxFileTools, true));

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
                loadToolGuideTool, rereadToolHandler, false, false, true, sandboxFileTools, true));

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
                            loadToolGuideTool, rereadToolHandler, webSearch, codeInterpreter, smartRetrieval, sandboxFileTools, true));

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
                loadToolGuideTool, rereadToolHandler, true, true, false, sandboxFileTools, true));

        assertFalse(built.contains("ragSearch"), "智能检索关闭时应移除 ragSearch");
        assertFalse(built.contains("loadDocument"), "智能检索关闭时应移除 loadDocument");
        Set<String> expected = AgentToolRegistry.declaredToolNames().stream()
                .filter(n -> !"ragSearch".equals(n) && !"loadDocument".equals(n))
                .collect(Collectors.toSet());
        assertEquals(expected, built, "其余工具应保持不变");
    }

    @Test
    void withSkillWorkspaceOff_skillExclusiveToolsAbsentAndOthersPresent() {
        Set<String> built = names(ToolCatalogBuilder.buildSpecifications(
                marketDataTools, ragTools, searchTools, pythonSandboxTools, datasetQueryTools, marketDbQueryTools, listMyDataTool, promoteDatasetTool,
                loadToolGuideTool, rereadToolHandler, true, true, true, sandboxFileTools, false));

        assertFalse(built.contains("listFiles"), "技能形态开关关闭时应移除 listFiles");
        assertFalse(built.contains("grepFiles"), "技能形态开关关闭时应移除 grepFiles");
        assertFalse(built.contains("queryBusinessData"), "技能形态开关关闭时应移除 queryBusinessData");
        Set<String> expected = AgentToolRegistry.declaredToolNames().stream()
                .filter(n -> !world.willfrog.agent.platform.form.FormToolPolicy.SKILL_EXCLUSIVE_TOOLS.contains(n))
                .collect(Collectors.toSet());
        assertEquals(expected, built, "非技能形态只包含旧形态 33 个工具");
    }

    @Test
    void withSkillWorkspaceOnButSandboxFileToolsNull_fileToolsAbsentButBusinessDataPresent() {
        Set<String> built = names(ToolCatalogBuilder.buildSpecifications(
                marketDataTools, ragTools, searchTools, pythonSandboxTools, datasetQueryTools, marketDbQueryTools, listMyDataTool, promoteDatasetTool,
                loadToolGuideTool, rereadToolHandler, true, true, true, null, true));

        assertFalse(built.contains("readFile"), "文件工具 Bean 为空时不应出现 readFile");
        assertTrue(built.contains("queryBusinessData"), "统一业务数据入口不依赖文件工具 Bean，技能形态下应进入目录");
        assertEquals(34, built.size(), "文件工具 Bean 为空时应构建旧形态 33 个工具加统一业务数据入口");
    }

    @Test
    void withSkillWorkspaceOnAndSandboxFileToolsPresent_skillExclusiveToolsPresentWithAuthorityDescriptions() {
        List<ToolSpecification> specs = ToolCatalogBuilder.buildSpecifications(
                marketDataTools, ragTools, searchTools, pythonSandboxTools, datasetQueryTools, marketDbQueryTools, listMyDataTool, promoteDatasetTool,
                loadToolGuideTool, rereadToolHandler, true, true, true, sandboxFileTools, true);

        Set<String> built = names(specs);
        assertTrue(built.containsAll(world.willfrog.agent.platform.form.FormToolPolicy.SKILL_EXCLUSIVE_TOOLS),
                "技能形态开关打开且文件工具 Bean 存在时，六项文件工具与统一业务数据入口必须进入目录");
        for (ToolSpecification spec : specs) {
            if (world.willfrog.agent.platform.form.FormToolPolicy.SKILL_EXCLUSIVE_TOOLS.contains(spec.name())) {
                assertEquals(ToolDescriptionTexts.require(spec.name()), spec.description(),
                        spec.name() + " 的目录说明必须来自提示词集合权威正文");
            }
        }
    }

    private Set<String> names(List<ToolSpecification> specifications) {
        return specifications.stream()
                .map(ToolSpecification::name)
                .collect(Collectors.toCollection(java.util.LinkedHashSet::new));
    }
}
