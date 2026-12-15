package world.willfrog.agent.platform.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import world.willfrog.agent.platform.config.AgentLlmProperties;
import world.willfrog.agent.platform.prompt.AgentPromptTextReader;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.when;

/**
 * AgentPromptService 的 *Text() 组装与时间基准测试。
 */
class AgentPromptServiceCacheTest {

    private static final String GLOBAL_PROMPT = "你是专业金融分析代理。请只使用当前 User Message 与运行时 ToolSpecification 实际列出的工具获取数据并准确回答用户问题。";
    private static final DateTimeFormatter CN_DATE_FORMATTER = DateTimeFormatter.ofPattern("yyyy年MM月dd日");

    private VersionedModelTestFixture fixture;
    private AgentPromptService promptService;

    @BeforeEach
    void setUp() {
        fixture = new VersionedModelTestFixture();
        promptService = fixture.promptService();
    }

    @Test
    void reactSystemPromptText_shouldInjectTimeBaselineBeforeGlobal() {
        String prompt = promptService.reactSystemPromptText().text();
        LocalDate today = LocalDate.now();
        assertTrue(prompt.startsWith("当前时间：" + today.format(CN_DATE_FORMATTER)),
                "系统 Prompt 应以时间基准前缀开头");
        assertTrue(prompt.contains(today.getYear() + "年" + today.getMonthValue() + "月" + today.getDayOfMonth() + "日"),
                "时间基准应包含年月日");
        assertTrue(prompt.contains(GLOBAL_PROMPT), "时间基准后应拼接全局指令");
    }

    @Test
    void reactSystemPromptText_shouldRequireExplicitCalendarYearsInOutputs() {
        String prompt = promptService.reactSystemPromptText().text();
        assertTrue(prompt.contains("须标明具体公历年份"),
                "planning system prompt 应要求输出标明具体年份");
        assertTrue(prompt.contains("禁止使用仅含"),
                "planning system prompt 应禁止仅使用去年/明年等相对词");
    }

    @Test
    void reactSystemPromptText_shouldMapRelativeYearsFromToday() {
        String prompt = promptService.reactSystemPromptText().text();
        int thisYear = LocalDate.now().getYear();
        assertTrue(prompt.contains("说去年，指" + (thisYear - 1) + "年"),
                "时间基准应包含由当前年推算的去年示例");
        assertTrue(prompt.contains("说再上一年，指" + (thisYear - 2) + "年"),
                "时间基准应包含由当前年推算的再上一年示例");
    }

    @Test
    void reactSystemPromptText_shouldInjectRootDataFreshness() {
        when(fixture.root().freshness()).thenReturn(new AgentPromptTextReader.DataFreshnessFacts(
                "2020-01-01", "2026-05-25", "2026-05-25", "覆盖股票、指数、ETF、基金等本地已爬取数据"));

        String prompt = promptService.reactSystemPromptText().text();

        assertTrue(prompt.contains("范围：2020-01-01 至 2026-05-25"),
                "system prompt 应包含 YYYY-MM-DD 起止范围");
        assertTrue(prompt.contains("as-of 日期：2026-05-25"),
                "system prompt 应包含 as-of 日期");
        assertTrue(prompt.contains("说明：覆盖股票、指数、ETF、基金等本地已爬取数据"),
                "system prompt 应包含数据时效说明");
    }

    @Test
    void reactSystemPromptText_shouldBeIdenticalAcrossCalls() {
        String r1 = promptService.reactSystemPromptText().text();
        String r2 = promptService.reactSystemPromptText().text();
        assertEquals(r1, r2, "reactSystemPromptText 在不同时间调用应返回字节级一致的结果");
    }

    @Test
    void dynamicContextPrefixText_shouldContainTodayDateOnly() {
        String prefix = promptService.dynamicContextPrefixText().text();
        LocalDate today = LocalDate.now();
        String todayLine = "今天是" + today.format(CN_DATE_FORMATTER) + "。";
        assertEquals(todayLine, prefix, "动态上下文前缀应仅包含今天日期，不做短语级硬编码替换");
    }

    @Test
    void planningAnalysisStageInstructionText_shouldContainStageMarker() {
        String instruction = promptService.planningAnalysisStageInstructionText("searchIndex, queryFund", 5).text();
        assertTrue(instruction.contains("[Stage: PLANNING_ANALYSIS]"),
                "planning analysis 阶段指令应包含 Stage 标记");
    }

    @Test
    void planningStrategyStageInstructionText_shouldDescribeMarketDataBatchSyntax() {
        AgentLlmProperties properties = new AgentLlmProperties();
        AgentPromptService service = fixture.promptService(properties, org.mockito.Mockito.mock(AgentLlmLocalConfigLoader.class));

        String instruction = service.planningStrategyStageInstructionText(
                "searchIndex,getIndexDaily,searchStock,getStockDaily",
                5,
                500
        ).text();

        assertFalse(instruction.contains("checkParallelLimits"),
                "规划阶段不应再要求先调用限额查询工具");
        assertTrue(instruction.contains("keyword=\"沪深300|中证500\""),
                "规划阶段应提示 search 类工具使用 | 批量关键词");
        assertTrue(instruction.contains("tsCode=\"000300.SH|000905.SH\""),
                "规划阶段应提示日线工具使用 | 批量代码");
        assertTrue(instruction.contains("JSON 数组"),
                "规划阶段应提示可使用 JSON 数组批量参数");
        assertFalse(instruction.contains("默认最多"),
                "规划阶段不应硬编码批量上限");
        assertFalse(instruction.contains("ts_code 用逗号分隔"),
                "行情批量参数不应提示使用逗号分隔");
    }

    @Test
    void planningStructuredStageInstructionText_shouldContainStageMarker() {
        String instruction = promptService.planningStructuredStageInstructionText().text();
        assertTrue(instruction.contains("[Stage: PLANNING_STRUCTURED]"),
                "planning structured 阶段指令应包含 Stage 标记");
    }

    @Test
    void recoveryStageInstructionText_shouldContainStageMarker() {
        String instruction = promptService.recoveryStageInstructionText().text();
        assertTrue(instruction.contains("[Stage: TODO_RECOVERY]"),
                "recovery 阶段指令应包含 Stage 标记");
    }

    @Test
    void finalAnswerStageInstructionText_shouldContainStageMarker() {
        String instruction = promptService.finalAnswerStageInstructionText().text();
        assertTrue(instruction.contains("[Stage: FINAL_ANSWER]"),
                "final answer 阶段指令应包含 Stage 标记");
    }

    @Test
    void reactSystemPromptText_shouldNotContainTodoStageBody() {
        String prompt = promptService.reactSystemPromptText().text();
        assertFalse(prompt.contains("[Stage: TODO_EXECUTION]"),
                "稳定 System 不得包含 Todo 阶段正文");
        assertFalse(prompt.contains("## 本次 Run 实际开放的工具"),
                "稳定 System 不得包含本次 Run 动态工具清单");
    }

    @Test
    void dagReactStageInstructionText_shouldSuggestSoftBatchGuidanceInUserRole() {
        String prompt = promptService.dagReactStageInstructionText(
                promptService.renderToolCapabilitiesText(java.util.List.of("searchAssetInfo"))).text();
        assertFalse(prompt.contains("checkParallelLimits"),
                "ReAct User 阶段指令不应再要求先调用限额查询工具");
        assertTrue(prompt.contains("搜索股票、ETF、指数、场外基金、美股和美国基金"),
                "ReAct User 阶段指令应包含已开放发现能力的权威说明");
        assertTrue(prompt.contains("searchAssetInfo"),
                "ReAct User 阶段指令应只列举本次实际开放的工具名");
        assertFalse(prompt.contains("单次最多"),
                "ReAct User 阶段指令不应硬编码批量上限");
    }

    @Test
    void todoRetryContextInstructionText_shouldRenderAuthorityTemplate() {
        String instruction = promptService.todoRetryContextInstructionText(
                "searchWeb", "READ_ONLY", "TIMEOUT", "upstream timeout", "{\"query\":\"old\"}").text();
        assertTrue(instruction.contains("[TODO_RETRY_CONTEXT]"),
                "语义重试上下文应带标记");
        assertTrue(instruction.contains("这是本 Todo 唯一允许的一次语义重试"),
                "语义重试上下文应使用权威正文");
        assertTrue(instruction.contains("searchWeb"),
                "语义重试上下文应填入工具名");
        assertFalse(instruction.contains("{{toolName}}"),
                "语义重试上下文不应残留占位符");
    }

    @Test
    void pythonRepairContextInstructionText_shouldRenderAuthorityTemplate() {
        String instruction = promptService.pythonRepairContextInstructionText(
                "1", "FAILED", "NON_ZERO_EXIT", "E1", "false",
                "stdout", "stderr", "print(1)").text();
        assertTrue(instruction.contains("[PYTHON_REPAIR_CONTEXT]"),
                "代码修复上下文应带标记");
        assertTrue(instruction.contains("禁止原样重放失败请求"),
                "代码修复上下文应使用权威正文");
        assertTrue(instruction.contains("print(1)"),
                "代码修复上下文应填入失败代码预览");
    }

    @Test
    void toolSummaryPrompts_shouldComeFromSelectedVersions() {
        assertEquals("你是工具结果摘要助手，只输出简洁中文摘要。",
                promptService.toolSummarySystemPromptText().text());
        String user = promptService.toolSummaryUserPromptText("目标", "searchWeb", "原始输出").text();
        assertTrue(user.contains("当前任务目标：目标"),
                "工具摘要 User 应填入任务目标");
        assertTrue(user.contains("searchWeb"),
                "工具摘要 User 应填入工具名");
        assertTrue(user.contains("原始输出"),
                "工具摘要 User 应填入原始结果");
        assertTrue(user.contains("不要编造原始结果中没有的信息"),
                "工具摘要 User 应使用权威正文");
    }
}
