package world.willfrog.agentlangchain.execution;

import dev.langchain4j.agent.tool.ToolSpecification;
import org.junit.jupiter.api.Test;
import world.willfrog.agent.platform.service.AgentPromptService;
import world.willfrog.agentlangchain.support.LangchainTestFixtures;
import world.willfrog.alphafrogmicro.common.racing.prompt.PromptText;
import world.willfrog.alphafrogmicro.common.racing.prompt.PromptVersionSource;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.when;

class LangchainTodoUserMessageBuilderTest {

    @Test
    void buildTodoUserPrompt_withDatasetRefs_guidesModelToResolveRunLevelIds() {
        AgentPromptService promptService = mock(AgentPromptService.class);
        when(promptService.dynamicContextPrefixText()).thenReturn(PromptText.runtimeData("dynamic-context"));
        when(promptService.dagReactStageInstructionText(any()))
                .thenReturn(PromptText.runtimeData("[Stage: TODO_EXECUTION]"));
        Map<String, String> datasetRefs = new LinkedHashMap<>();
        datasetRefs.put("raw-dataset-abc", "previous tool output");

        String message = LangchainTodoUserMessageBuilder.buildTodoUserPrompt(
                promptService,
                "analyze market data",
                List.of(),
                datasetRefs,
                "run python analysis",
                List.of(),
                PromptText.runtimeData("")).text();

        // D10: Site A 常驻 executePython 提示已删除，只保留 ID 列表。
        // 运行时 hint 由 ToolRouterToolExecutor.appendDatasetRetryHintIfNeeded 承担。
        assertTrue(message.contains("已有原始数据引用"));
        assertTrue(message.contains("raw-dataset-abc"));
        // 以下 executePython 使用指导不再出现在 prompt 构建阶段
        assertFalse(message.contains("run-level dataset_ids/manifest_ids"));
        assertFalse(message.contains("listMyData"));
        assertFalse(message.contains("query_type=dataset"));
        assertFalse(message.contains("query_type=manifest"));
        assertFalse(message.contains("整数 dataset_ids / manifest_ids"));
        assertFalse(message.contains("已有数据集 (可用于 dataset_ids 参数)"));
        assertFalse(message.contains("必须将上述 dataset ID 通过 dataset_ids 参数传入"));
    }

    @Test
    void buildTodoUserPrompt_shouldPlaceActualToolCapabilitiesInUserStageOnly() {
        AgentPromptService promptService = mock(AgentPromptService.class);
        when(promptService.dynamicContextPrefixText()).thenReturn(PromptText.runtimeData("dynamic-context"));
        when(promptService.dagReactStageInstructionText(any()))
                .thenAnswer(invocation -> PromptText.concat(
                        PromptText.runtimeData("[Stage: TODO_EXECUTION]\n"),
                        invocation.getArgument(0)));

        String message = LangchainTodoUserMessageBuilder.buildTodoUserPrompt(
                promptService,
                "analyze market data",
                List.of(),
                Map.of(),
                "inspect available datasets",
                List.of(ToolSpecification.builder()
                        .name("listMyData")
                        .description("list current run data")
                        .build()),
                PromptText.runtimeData("- listMyData: list current run data")).text();

        assertTrue(message.startsWith("[Stage: TODO_EXECUTION]"));
        assertTrue(message.contains("- listMyData: list current run data"));
        assertTrue(message.contains("当前可用工具：listMyData"));
        assertFalse(message.contains("searchWeb"));
    }

    @Test
    void buildTodoUserPrompt_withClosedCapabilities_shouldNotLeakToolNamesAcrossSystemAndUser() {
        AgentPromptService promptService = new LangchainTestFixtures.VersionedNodeInputs().prompts();

        String fullPrompt = promptService.reactSystemPromptText().text() + "\n\n"
                + LangchainTodoUserMessageBuilder.buildTodoUserPrompt(
                promptService,
                "summarize the supplied facts",
                List.of(),
                Map.of(),
                "write the summary",
                List.of(),
                PromptText.runtimeData("")).text();

        for (String closedTool : List.of(
                "executePython", "listMyData", "searchWeb", "checkParallelLimits",
                "rereadToolResult", "loadDocument")) {
            assertFalse(fullPrompt.contains(closedTool),
                    () -> "closed capability leaked into complete prompt: " + closedTool);
        }
    }

    private static final String TODO_STAGE = "[Stage: TODO_EXECUTION]";
    private static final String FINAL_STAGE = "[Stage: FINAL_ANSWER]";
    private static final String HISTORY = "用户：查询沪深300日线\n助手：沪深300近5日上涨 2.1%";
    private static final String GOAL = "分析沪深300近期走势";
    private static final String TODO_DESCRIPTION = "总结近期走势";
    private static final String TOOL_CAPABILITIES = "- listMyData: list current run data";

    /** 首轮无历史摘要时子任务提示词的改前逐字输出，用作兼容基准。 */
    private static final String EXPECTED_TODO_NO_HISTORY =
            TODO_STAGE + "\n\ndynamic-context\n\n"
                    + "用户目标：分析沪深300近期走势\n\n"
                    + "当前可用工具：listMyData\n\n"
                    + "已完成: 查询日线数据\n摘要: 已取得日线数据\n输出: rows=5\n\n"
                    + "当前任务: 总结近期走势\n\n"
                    + "已有原始数据引用（来自前序工具输出，仅用于定位前序产出）:\n"
                    + "  - raw-dataset-abc\n\n";

    private static final String EXPECTED_TODO_WITH_HISTORY =
            TODO_STAGE + "\n\ndynamic-context\n\n"
                    + "用户目标：分析沪深300近期走势\n\n"
                    + "当前可用工具：listMyData\n\n"
                    + "历史对话压缩内容：\n" + HISTORY + "\n\n"
                    + "已完成: 查询日线数据\n摘要: 已取得日线数据\n输出: rows=5\n\n"
                    + "当前任务: 总结近期走势\n\n"
                    + "已有原始数据引用（来自前序工具输出，仅用于定位前序产出）:\n"
                    + "  - raw-dataset-abc\n\n";

    /** 首轮无历史摘要时总结提示词的改前逐字输出，用作兼容基准。 */
    private static final String EXPECTED_FINAL_NO_HISTORY =
            FINAL_STAGE + "\n\ndynamic-context\n\n"
                    + "用户问题：分析沪深300近期走势\n\n"
                    + "已完成的任务：\n"
                    + "- 查询日线数据: 已取得日线数据\n"
                    + "  输出: rows=5\n";

    private static final String EXPECTED_FINAL_WITH_HISTORY =
            FINAL_STAGE + "\n\ndynamic-context\n\n"
                    + "用户问题：分析沪深300近期走势\n\n"
                    + "历史对话压缩内容：\n" + HISTORY + "\n\n"
                    + "已完成的任务：\n"
                    + "- 查询日线数据: 已取得日线数据\n"
                    + "  输出: rows=5\n";

    private static AgentPromptService fixedPromptService() {
        AgentPromptService promptService = mock(AgentPromptService.class);
        when(promptService.dynamicContextPrefixText()).thenReturn(PromptText.runtimeData("dynamic-context"));
        when(promptService.dagReactStageInstructionText(any()))
                .thenReturn(PromptText.runtimeData(TODO_STAGE));
        when(promptService.finalAnswerStageInstructionText())
                .thenReturn(PromptText.runtimeData(FINAL_STAGE));
        return promptService;
    }

    private static List<LangchainCompletedTodo> fixedCompletedTodos() {
        return List.of(LangchainCompletedTodo.builder()
                .todoId("todo-1")
                .sequence(1)
                .description("查询日线数据")
                .summary("已取得日线数据")
                .output("rows=5")
                .build());
    }

    private static Map<String, String> fixedDatasetRefs() {
        Map<String, String> datasetRefs = new LinkedHashMap<>();
        datasetRefs.put("raw-dataset-abc", "previous tool output");
        return datasetRefs;
    }

    private static List<ToolSpecification> fixedTools() {
        return List.of(ToolSpecification.builder()
                .name("listMyData")
                .description("list current run data")
                .build());
    }

    @Test
    void buildTodoUserPrompt_withoutHistory_matchesBaselineTextExactly() {
        String message = LangchainTodoUserMessageBuilder.buildTodoUserPrompt(
                fixedPromptService(), GOAL, fixedCompletedTodos(), fixedDatasetRefs(),
                TODO_DESCRIPTION, fixedTools(), PromptText.runtimeData(TOOL_CAPABILITIES)).text();

        assertEquals(EXPECTED_TODO_NO_HISTORY, message);
    }

    @Test
    void buildTodoUserPrompt_withHistory_insertsHistoryBeforeCompletedAndCurrentTask() {
        String message = LangchainTodoUserMessageBuilder.buildTodoUserPrompt(
                fixedPromptService(), GOAL, PromptText.runtimeData(HISTORY), fixedCompletedTodos(),
                fixedDatasetRefs(), TODO_DESCRIPTION, fixedTools(),
                PromptText.runtimeData(TOOL_CAPABILITIES)).text();

        assertEquals(EXPECTED_TODO_WITH_HISTORY, message);
    }

    @Test
    void buildTodoUserPrompt_blankHistory_isSameAsNoHistory() {
        String withNull = LangchainTodoUserMessageBuilder.buildTodoUserPrompt(
                fixedPromptService(), GOAL, (PromptText) null, fixedCompletedTodos(),
                fixedDatasetRefs(), TODO_DESCRIPTION, fixedTools(),
                PromptText.runtimeData(TOOL_CAPABILITIES)).text();
        assertEquals(EXPECTED_TODO_NO_HISTORY, withNull);

        for (String blank : List.of("", "   ", " \n\t ")) {
            String message = LangchainTodoUserMessageBuilder.buildTodoUserPrompt(
                    fixedPromptService(), GOAL, PromptText.runtimeData(blank), fixedCompletedTodos(),
                    fixedDatasetRefs(), TODO_DESCRIPTION, fixedTools(),
                    PromptText.runtimeData(TOOL_CAPABILITIES)).text();
            assertEquals(EXPECTED_TODO_NO_HISTORY, message);
        }
    }

    @Test
    void buildTodoUserPrompt_withHistory_keepsHistoryPromptSources() {
        PromptVersionSource source = new PromptVersionSource(
                "env", "scope", "summary-prompt", 3, "summary", null, null, null, null, null, null, null);
        PromptText result = LangchainTodoUserMessageBuilder.buildTodoUserPrompt(
                fixedPromptService(), GOAL, PromptText.instruction(HISTORY, source), fixedCompletedTodos(),
                fixedDatasetRefs(), TODO_DESCRIPTION, fixedTools(),
                PromptText.runtimeData(TOOL_CAPABILITIES));

        assertEquals(EXPECTED_TODO_WITH_HISTORY, result.text());
        assertTrue(result.sources().contains(source));
    }

    @Test
    void buildFinalUserPrompt_withoutHistory_matchesBaselineTextExactly() {
        String message = LangchainTodoUserMessageBuilder.buildFinalUserPrompt(
                fixedPromptService(), GOAL, fixedCompletedTodos()).text();

        assertEquals(EXPECTED_FINAL_NO_HISTORY, message);
    }

    @Test
    void buildFinalUserPrompt_withHistory_insertsHistoryBeforeCompletedTasks() {
        String message = LangchainTodoUserMessageBuilder.buildFinalUserPrompt(
                fixedPromptService(), GOAL, PromptText.runtimeData(HISTORY), fixedCompletedTodos()).text();

        assertEquals(EXPECTED_FINAL_WITH_HISTORY, message);
    }

    @Test
    void buildFinalUserPrompt_blankHistory_isSameAsNoHistory() {
        String withNull = LangchainTodoUserMessageBuilder.buildFinalUserPrompt(
                fixedPromptService(), GOAL, (PromptText) null, fixedCompletedTodos()).text();
        assertEquals(EXPECTED_FINAL_NO_HISTORY, withNull);

        for (String blank : List.of("", "   ", " \n\t ")) {
            String message = LangchainTodoUserMessageBuilder.buildFinalUserPrompt(
                    fixedPromptService(), GOAL, PromptText.runtimeData(blank), fixedCompletedTodos()).text();
            assertEquals(EXPECTED_FINAL_NO_HISTORY, message);
        }
    }

    @Test
    void buildFinalUserPrompt_withHistory_keepsHistoryPromptSources() {
        PromptVersionSource source = new PromptVersionSource(
                "env", "scope", "summary-prompt", 3, "summary", null, null, null, null, null, null, null);
        PromptText result = LangchainTodoUserMessageBuilder.buildFinalUserPrompt(
                fixedPromptService(), GOAL, PromptText.instruction(HISTORY, source), fixedCompletedTodos());

        assertEquals(EXPECTED_FINAL_WITH_HISTORY, result.text());
        assertTrue(result.sources().contains(source));
    }
}
