package world.willfrog.agent.platform.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import world.willfrog.agent.platform.config.AgentLlmProperties;
import world.willfrog.agent.platform.context.AgentContext;
import world.willfrog.agent.platform.prompt.DefaultPromptVariantSelector;
import world.willfrog.agent.platform.prompt.PromptRunSelection;
import world.willfrog.agent.platform.prompt.PromptSelectionContext;
import world.willfrog.agent.platform.prompt.PromptVariantSelector;
import world.willfrog.agent.platform.prompt.AgentPromptTextReader;
import world.willfrog.agent.platform.prompt.AgentPromptTextReader.RootPrompts;
import world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlocked;
import world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlockedException;
import world.willfrog.alphafrogmicro.common.racing.prompt.PromptText;
import world.willfrog.alphafrogmicro.common.racing.prompt.PromptVersionBody;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.time.format.TextStyle;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Locale;

/**
 * 准备各模型阶段的正文、时间基准、工具说明及版本来源。
 * <p>根运行通过返回 PromptText 的方法读取持久根集合，同时取得根记录的日期和数据时效。</p>
 * <p>系统消息包含时间基准、数据时效和全局指令；阶段专属指令放在用户消息中，保持系统正文稳定。
 * 缺少所需正文或选择时，准备过程返回配置错误。</p>
 *
 * @see AgentLlmLocalConfigLoader
 * @see AgentLlmProperties
 */
@Component
@Slf4j
public class AgentPromptService {

    /** 中文日期格式化器，"yyyy年MM月dd日"，如 "2026年05月25日"。
     *  用于 {@link #dynamicContextPrefixText()} 中的日期展示。 */
    private static final DateTimeFormatter CN_DATE_FORMATTER = DateTimeFormatter.ofPattern("yyyy年MM月dd日");
    /** Spring Boot 其他 LLM 配置。prompts 整节已不再作为运行时正文来源。 */
    private final AgentLlmProperties properties;
    /** Nacos 热加载配置（agent-llm.local.json），10s 轮询。
     *  Prompt 部分只用于忽略本地文件引用；其他运行时配置仍按各自契约热更新。 */
    private final AgentLlmLocalConfigLoader localConfigLoader;
    private final PromptAuthority promptAuthority;
    private final PromptVariantSelector promptVariantSelector;
    private final AgentPromptTextReader promptTexts;

    @Autowired
    public AgentPromptService(AgentLlmProperties properties,
                              AgentLlmLocalConfigLoader localConfigLoader,
                              PromptVariantSelector promptVariantSelector,
                              AgentPromptTextReader promptTexts) {
        this(properties, localConfigLoader, PromptAuthority.shared(), promptVariantSelector, promptTexts);
    }

    public AgentPromptService(AgentLlmProperties properties,
                              AgentLlmLocalConfigLoader localConfigLoader,
                              PromptVariantSelector promptVariantSelector) {
        this(properties, localConfigLoader, PromptAuthority.shared(), promptVariantSelector);
    }

    public AgentPromptService(AgentLlmProperties properties,
                              AgentLlmLocalConfigLoader localConfigLoader) {
        this(properties, localConfigLoader, PromptAuthority.shared(), new DefaultPromptVariantSelector());
    }

    AgentPromptService(AgentLlmProperties properties,
                       AgentLlmLocalConfigLoader localConfigLoader,
                       PromptAuthority promptAuthority) {
        this(properties, localConfigLoader, promptAuthority, new DefaultPromptVariantSelector());
    }

    AgentPromptService(AgentLlmProperties properties,
                       AgentLlmLocalConfigLoader localConfigLoader,
                       PromptAuthority promptAuthority,
                       PromptVariantSelector promptVariantSelector) {
        this(properties, localConfigLoader, promptAuthority, promptVariantSelector, null);
    }

    private AgentPromptService(AgentLlmProperties properties,
                       AgentLlmLocalConfigLoader localConfigLoader,
                       PromptAuthority promptAuthority,
                       PromptVariantSelector promptVariantSelector,
                       AgentPromptTextReader promptTexts) {
        this.properties = properties;
        this.localConfigLoader = localConfigLoader;
        this.promptAuthority = promptAuthority;
        this.promptVariantSelector = promptVariantSelector;
        this.promptTexts = promptTexts;
    }

    /** 为兼容路径生成摘要；托管根集合由PromptSelectionCoordinator确认并保存。 */
    public PromptRunSelection snapshotPromptSelection(String runId, String userId, String experimentContext) {
        PromptVariantSelector.SelectedVariant selected = promptVariantSelector.select(
                new PromptSelectionContext(runId, userId, experimentContext));
        if (!DefaultPromptVariantSelector.BUNDLE_VERSION.equals(selected.bundleVersion())
                || !DefaultPromptVariantSelector.VARIANT.equals(selected.variant())) {
            throw new PromptConfigurationException(
                    "unsupported_prompt_variant",
                    "当前构建未登记 Prompt 版本 " + selected.bundleVersion() + "/" + selected.variant());
        }
        return new PromptRunSelection(
                PromptRunSelection.SCHEMA_VERSION,
                selected.bundleVersion(),
                selected.variant(),
                promptAuthority.bundleDigest(),
                promptAuthority.capabilityCatalogDigest(),
                LocalDate.now());
    }

    /**
     * schema2核对选择结构后，由带来源的正文入口检查持久根、用途与授权。
     * schema1兼容路径校验当前或近期保留的摘要。
     */
    public void validatePromptSelection(PromptRunSelection selection) {
        if (selection == null) {
            return;
        }
        if (selection.schemaVersion() == PromptRunSelection.RACING_SCHEMA_VERSION) {
            // 带来源的正文入口继续核对持久根、用途和当前授权。
            selection.racingSelection();
            return;
        }
        boolean current = DefaultPromptVariantSelector.BUNDLE_VERSION.equals(selection.bundleVersion())
                && DefaultPromptVariantSelector.VARIANT.equals(selection.variant())
                && promptAuthority.bundleDigest().equals(selection.bundleDigest())
                && promptAuthority.capabilityCatalogDigest().equals(selection.capabilityCatalogDigest());
        if (current) {
            return;
        }
        if (DefaultPromptVariantSelector.BUNDLE_VERSION.equals(selection.bundleVersion())
                && DefaultPromptVariantSelector.VARIANT.equals(selection.variant())
                && promptAuthority.retainsSelection(selection.bundleDigest(), selection.capabilityCatalogDigest())) {
            log.warn("Prompt selection digest is retained but not current; run continues on current effective texts");
            return;
        }
        throw new PromptConfigurationException(
                "prompt_selection_mismatch",
                "Run 冻结的 Prompt 版本或摘要与当前权威资源不一致");
    }

    /** 从原根集合准备日期政策、数据时效政策与全局正文。 */
    public PromptText reactSystemPromptText() {
        RootPrompts root = textReader().current();
        String freshness = freshnessClauses(root.freshness());
        Map<String, String> expected = new LinkedHashMap<>();
        expected.put("agentTimeReferenceSystemPrompt", "agentTimeReferenceSystemPrompt");
        expected.put("agentRunSystemPrompt", "agentRunSystemPrompt");
        if (!freshness.isEmpty()) expected.put("dataFreshnessInstruction", "dataFreshnessInstruction");
        Map<String, PromptVersionBody> bodies = textReader().read(root, expected);
        LocalDate date = root.referenceDate();
        List<PromptText> parts = new ArrayList<>();
        parts.add(textReader().render(bodies.get("agentTimeReferenceSystemPrompt"), data(
                "date", date.format(CN_DATE_FORMATTER),
                "weekday", date.getDayOfWeek().getDisplayName(TextStyle.FULL, Locale.CHINESE),
                "thisYear", String.valueOf(date.getYear()), "month", String.valueOf(date.getMonthValue()),
                "day", String.valueOf(date.getDayOfMonth()), "lastYear", String.valueOf(date.getYear() - 1),
                "yearBeforeLast", String.valueOf(date.getYear() - 2)), Map.of()));
        if (!freshness.isEmpty()) {
            parts.add(textReader().render(bodies.get("dataFreshnessInstruction"), data("clauses", freshness), Map.of()));
        }
        parts.add(textReader().render(bodies.get("agentRunSystemPrompt"), Map.of(), Map.of()));
        return joinTexts(parts, "\n");
    }

    public PromptText dynamicContextPrefixText() {
        RootPrompts root = textReader().current();
        return renderText(root, "dynamicContextPrefix", data("date", root.referenceDate().format(CN_DATE_FORMATTER)), Map.of());
    }

    @Deprecated
    public PromptText planningAnalysisStageInstructionText(String toolWhitelist, int maxTodos) {
        return renderText("planningAnalysisStage", data("toolWhitelist", toolWhitelist, "maxTodos", String.valueOf(maxTodos)));
    }

    public PromptText planningStrategyStageInstructionText(String toolWhitelist, int maxTodos, int maxDetailLength) {
        RootPrompts root = textReader().current();
        PromptVersionBody body = readBody(root, "planningStrategyStage");
        PromptText capabilities = usesVariable(body, "toolCapabilities")
                ? capabilityCatalogText(root, splitToolNames(toolWhitelist)) : PromptText.runtimeData("");
        return renderStrategy(body, toolWhitelist, maxTodos, maxDetailLength, capabilities);
    }

    public PromptText planningStrategyStageInstructionText(String toolWhitelist, int maxTodos, int maxDetailLength,
                                                           PromptText capabilities) {
        RootPrompts root = textReader().current();
        return renderStrategy(readBody(root, "planningStrategyStage"), toolWhitelist, maxTodos, maxDetailLength, capabilities);
    }

    private PromptText renderStrategy(PromptVersionBody body, String toolWhitelist, int maxTodos, int maxDetailLength,
                                       PromptText capabilities) {
        return textReader().render(body, data("toolWhitelist", toolWhitelist, "maxTodos", String.valueOf(maxTodos),
                "strategyMaxDetailLength", String.valueOf(maxDetailLength)), instructions("toolCapabilities", capabilities));
    }

    public PromptText renderToolCapabilitiesText(Collection<String> toolNames) {
        if (toolNames == null || toolNames.isEmpty()) return PromptText.runtimeData("");
        return capabilityCatalogText(textReader().current(), toolNames);
    }

    private static boolean visibleCapability(String name) {
        return name != null && !name.isBlank()
                && !(AgentContext.isMarketQueryHidden() && MarketQueryTexts.omitted(name));
    }

    private PromptText capabilityCatalogText(RootPrompts root, Collection<String> toolNames) {
        List<String> ordered = new ArrayList<>();
        toolNames.stream().filter(AgentPromptService::visibleCapability)
                .distinct().sorted().forEach(ordered::add);
        if (ordered.isEmpty()) return PromptText.runtimeData("");
        Map<String, String> expected = new LinkedHashMap<>();
        for (String name : ordered) {
            if (AgentContext.isMarketQueryHidden() && MarketQueryTexts.rewrites(name)) {
                expected.put("tool.marketQueryHidden.capability." + name, "TOOL_CAPABILITY");
            } else {
                expected.put("tool.capability." + name, "TOOL_CAPABILITY");
            }
        }
        Map<String, PromptVersionBody> bodies = textReader().read(root, expected);
        List<PromptText> lines = new ArrayList<>();
        for (String name : ordered) {
            String fragment = AgentContext.isMarketQueryHidden() && MarketQueryTexts.rewrites(name)
                    ? "tool.marketQueryHidden.capability." + name
                    : "tool.capability." + name;
            PromptText capability = textReader().render(bodies.get(fragment), Map.of(), Map.of());
            lines.add(PromptText.concat(PromptText.runtimeData("- " + name + ": "), capability));
        }
        return joinTexts(lines, "\n");
    }

    public PromptText planningTodosStageInstructionText(String mode, String detail, String toolWhitelist, int maxTodos) {
        RootPrompts root = textReader().current();
        PromptVersionBody body = readBody(root, "planningTodosStage");
        PromptText guidance = usesVariable(body, "modeGuidance") ? renderText(root,
                "DAG".equalsIgnoreCase(mode) ? "planningDagModeGuidance" : "planningLinearModeGuidance",
                Map.of(), Map.of()) : PromptText.runtimeData("");
        return textReader().render(body, data("mode", mode, "detail", detail, "toolWhitelist", toolWhitelist,
                "maxTodos", String.valueOf(maxTodos)), instructions("modeGuidance", guidance));
    }

    public PromptText dagReactStageInstructionText(PromptText capabilities) {
        RootPrompts root = textReader().current();
        Map<String, PromptVersionBody> bodies = textReader().read(root, Map.of(
                "dagReactSystemPrompt", "dagReactSystemPrompt",
                "dagReactToolCapabilitiesSection", "dagReactToolCapabilitiesSection"));
        return PromptText.concat(textReader().render(bodies.get("dagReactSystemPrompt"), Map.of(), Map.of()),
                textReader().render(bodies.get("dagReactToolCapabilitiesSection"), Map.of(),
                        instructions("toolCapabilities", capabilities)));
    }

    public List<PromptText> pythonRefineRequirementsTexts() {
        return requirementTexts(textReader().current());
    }

    private List<PromptText> requirementTexts(RootPrompts root) {
        return textReader().requirements(root).stream()
                .map(body -> textReader().render(body, Map.of(), Map.of())).toList();
    }

    public PromptText pythonRefineOutputInstructionText() {
        return renderText("pythonRefineOutputInstruction", Map.of());
    }

    public PromptText financeMethodResolverSystemPromptText(String resolverCatalog) {
        return renderText("financeMethodResolverSystemPrompt", data("RESOLVER_CATALOG", resolverCatalog));
    }

    /** 返回实际版本，供模板摘要计算与单次渲染使用。 */
    public PromptVersionBody financeMethodResolverSystemPromptVersion() {
        return readBody(textReader().current(), "financeMethodResolverSystemPrompt");
    }

    /** 字段规格及展示标签是结构事实；调用方明确提供本次使用的数据。 */
    public PromptText pythonRefineDatasetFieldGuideText(List<AgentLlmProperties.DatasetFieldSpec> facts) {
        return PromptText.runtimeData(datasetFieldFacts(facts));
    }

    public PromptText dagModeGuidancePromptText() { return renderText("dagModeGuidancePrompt", Map.of()); }
    public PromptText dagRecoveryJudgeStageInstructionText() { return renderText("dagRecoveryJudgeSystemPromptTemplate", Map.of()); }
    public PromptText planningStructuredStageInstructionText() { return renderText("planningStructuredStage", Map.of()); }
    public PromptText planningLinearConstraintText() { return renderText("planningLinearConstraint", Map.of()); }

    public PromptText pythonRepairStageInstructionText() {
        RootPrompts root = textReader().current();
        PromptVersionBody body = readBody(root, "pythonRepairStageInstruction");
        List<PromptText> requirements = new ArrayList<>();
        if (usesVariable(body, "requirements")) {
            for (PromptText item : requirementTexts(root)) {
                requirements.add(PromptText.concat(PromptText.runtimeData("- "), item));
            }
        }
        return textReader().render(body, Map.of(), instructions("requirements", joinTexts(requirements, "\n")));
    }

    public PromptText todoRetryContextInstructionText(String toolName, String toolSafety, String failureCategory,
                                                       String failureSummary, String previousArguments) {
        return renderText("todoRetryContextInstruction", data("toolName", toolName, "toolSafety", toolSafety,
                "failureCategory", failureCategory, "failureSummary", failureSummary, "previousArguments", previousArguments));
    }

    public PromptText pythonRepairContextInstructionText(String repairAttempt, String terminalStatus, String exitReason,
            String errorCode, String retryable, String stdoutPreview, String stderrPreview, String failedCodePreview) {
        return renderText("pythonRepairContextInstruction", data("repairAttempt", repairAttempt,
                "terminalStatus", terminalStatus, "exitReason", exitReason, "errorCode", errorCode,
                "retryable", retryable, "stdoutPreview", stdoutPreview, "stderrPreview", stderrPreview,
                "failedCodePreview", failedCodePreview));
    }

    public PromptText toolSummarySystemPromptText() { return renderText("toolSummarySystemPrompt", Map.of()); }

    /** 普通集合正文；实验版选择由工具总结的专用准备组件提供。 */
    public PromptText toolSummaryUserPromptText(String todoGoal, String toolName, String rawOutput) {
        return renderText("toolSummaryUserPromptTemplate", data("todoGoal", todoGoal, "toolName", toolName, "rawOutput", rawOutput));
    }

    public PromptText emptyOutputRecoveryStageInstructionText() { return renderText("emptyOutputRecoveryStageInstruction", Map.of()); }

    public PromptText budgetLastMileStageInstructionText(String dimension, long actual, long limit, long ratioPct) {
        return renderText("budgetLastMileStageInstruction", data("dimension", dimension, "actual", String.valueOf(actual),
                "limit", String.valueOf(limit), "ratioPct", String.valueOf(ratioPct)));
    }

    public PromptText recoveryStageInstructionText() { return renderText("workflowTodoRecoverySystemPrompt", Map.of()); }
    public PromptText finalAnswerStageInstructionText() { return renderText("workflowFinalSystemPrompt", Map.of()); }
    public PromptText planJudgeStageInstructionText() { return renderText("planJudgeRuntimeSystemPromptTemplate", Map.of()); }
    public PromptText patchPlannerStageInstructionText() { return renderText("parallelPatchPlannerSystemPromptTemplate", Map.of()); }

    private AgentPromptTextReader textReader() {
        if (promptTexts == null) {
            throw new ModelSendBlockedException(ModelSendBlocked.PROMPT_UNREADABLE, "托管正文读取组件未配置");
        }
        return promptTexts;
    }

    private PromptVersionBody readBody(RootPrompts root, String fragment) {
        return textReader().read(root, Map.of(fragment, fragment)).get(fragment);
    }

    private PromptText renderText(String fragment, Map<String, String> values) {
        return renderText(textReader().current(), fragment, values, Map.of());
    }

    private PromptText renderText(RootPrompts root, String fragment, Map<String, String> values,
                                    Map<String, PromptText> instructionValues) {
        return textReader().render(readBody(root, fragment), values, instructionValues);
    }

    private static boolean usesVariable(PromptVersionBody body, String name) {
        return body.variables().stream().anyMatch(variable -> variable.name().equals(name));
    }

    private static Map<String, String> data(String... pairs) {
        Map<String, String> values = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) values.put(pairs[i], pairs[i + 1]);
        return values;
    }

    private static Map<String, PromptText> instructions(String name, PromptText value) {
        Map<String, PromptText> values = new LinkedHashMap<>();
        values.put(name, value);
        return values;
    }

    private static PromptText joinTexts(List<PromptText> parts, String separator) {
        List<PromptText> joined = new ArrayList<>();
        for (PromptText part : parts) {
            if (!joined.isEmpty()) joined.add(PromptText.runtimeData(separator));
            joined.add(part);
        }
        return PromptText.concat(joined);
    }

    private String freshnessClauses(AgentPromptTextReader.DataFreshnessFacts freshness) {
        if (freshness == null) return "";
        String start = firstNonBlank(freshness.startDate()), end = firstNonBlank(freshness.endDate());
        String asOf = firstNonBlank(freshness.asOfDate()), description = firstNonBlank(freshness.description());
        List<String> clauses = new ArrayList<>();
        if (!start.isEmpty() || !end.isEmpty()) clauses.add("范围：" + firstNonBlank(start, "未指定") + " 至 " + firstNonBlank(end, "未指定"));
        if (!asOf.isEmpty()) clauses.add("as-of 日期：" + asOf);
        if (!description.isEmpty()) clauses.add("说明：" + description);
        return String.join("；", clauses);
    }
    private String datasetFieldFacts(List<AgentLlmProperties.DatasetFieldSpec> fields) {
        if (fields == null || fields.isEmpty()) {
            return "";
        }
        List<String> lines = new ArrayList<>();
        for (AgentLlmProperties.DatasetFieldSpec field : fields) {
            if (field == null) {
                continue;
            }
            String name = safe(field.getName());
            if (name.isBlank()) {
                continue;
            }
            String line = "- " + name
                    + " | 含义: " + firstNonBlank(field.getMeaning(), "未说明")
                    + " | 类型: " + firstNonBlank(field.getDataType(), "未说明")
                    + " | 格式: " + firstNonBlank(field.getDataFormat(), "未说明");
            lines.add(line);
        }
        return String.join("\n", lines);
    }
    /**
     * 返回配置的最大并行 Sub-Agent 数量。
     *
     * <p>从 {@code agent.llm.runtime.subAgent.maxCount} 读取，支持热加载。
     * 默认值 3。用于限制一次 agent run 中同时运行的 Sub-Agent 数量上限。</p>
     *
     * @return 最大 Sub-Agent 并行数（≥1）
     */
    public int maxSubAgentCount() {
        try {
            AgentLlmProperties.SubAgent subAgent = currentSubAgentConfig();
            if (subAgent != null && subAgent.getMaxCount() != null && subAgent.getMaxCount() > 0) {
                return subAgent.getMaxCount();
            }
        } catch (Exception e) {
            log.warn("Failed to read maxSubAgentCount from config, using default 3: {}", e.getMessage());
        }
        return 3;
    }

    /** 返回单个子代理允许的最大逻辑步骤数；缺省为 6。 */
    public int maxSubAgentSteps() {
        try {
            AgentLlmProperties.SubAgent subAgent = currentSubAgentConfig();
            if (subAgent != null && subAgent.getMaxSteps() != null && subAgent.getMaxSteps() > 0) {
                return subAgent.getMaxSteps();
            }
        } catch (Exception e) {
            log.warn("Failed to read maxSubAgentSteps from config, using default 6: {}", e.getMessage());
        }
        return 6;
    }

    /** 子代理能力是否开启；缺省关闭以避免残缺配置意外暴露执行入口。 */
    public boolean subAgentEnabled() {
        AgentLlmProperties.SubAgent subAgent = currentSubAgentConfig();
        return subAgent != null && Boolean.TRUE.equals(subAgent.getEnabled());
    }

    /**
     * Sub-Agent 的 LLM endpoint 名称。
     * 为空时表示沿用主 Agent 的 endpoint（即不单独指定）。
     *
     * @return endpoint 名称或空串
     */
    public String subAgentEndpointName() {
        AgentLlmProperties.SubAgent cfg = currentSubAgentConfig();
        return cfg == null ? "" : firstNonBlank(cfg.getEndpointName(), "");
    }

    /**
     * 根据任务目标复杂度选择 Sub-Agent 的模型名称。
     *
     * <p><b>为什么需要这个</b>：Sub-Agent 处理的任务复杂度差异很大——
     * 简单的如"搜一个股票代码"用便宜的模型（如 Qwen 122B），
     * 复杂的如"分析多资产回测结果"用强模型（如 GPT-5.4），
     * 通过启发式估算自动选择可以兼顾效果和成本。</p>
     *
     * <p>选择流程：</p>
     * <ol>
     *   <li>{@link #estimateComplexity(String, String)} 根据文本长度 + 关键词特征估算 LOW / MEDIUM / HIGH</li>
     *   <li>按估算结果取对应级别的模型名</li>
     *   <li>若对应级别未配置，按 HIGH → MEDIUM → LOW → fallback（兜底模型）顺序逐级回退，确保最终返回非空</li>
     * </ol>
     *
     * @param goal    Sub-Agent 的任务目标描述
     * @param context 补充上下文（如依赖 todo 的输出摘要）
     * @return 选定的模型名称（可能为空串表示沿用主 Agent 模型）
     */
    public String selectSubAgentModelName(String goal, String context) {
        AgentLlmProperties.SubAgent cfg = currentSubAgentConfig();
        if (cfg == null) {
            return "";
        }
        String low = firstNonBlank(cfg.getLowComplexityModelName(), "");
        String medium = firstNonBlank(cfg.getMediumComplexityModelName(), "");
        String high = firstNonBlank(cfg.getHighComplexityModelName(), "");
        String fallback = firstNonBlank(cfg.getModelName(), "");

        Complexity complexity = estimateComplexity(goal, context);
        return switch (complexity) {
            // HIGH: 优先 high → 回退 medium → low → fallback（一次性找最强可用模型）
            case HIGH -> firstNonBlank(high, medium, low, fallback);
            // MEDIUM: 优先 medium → 回退 high（贵但强）→ low → fallback
            case MEDIUM -> firstNonBlank(medium, high, low, fallback);
            // LOW: 优先 low（便宜）→ 回退 medium → high → fallback
            case LOW -> firstNonBlank(low, medium, high, fallback);
        };
    }
    private List<String> splitToolNames(String toolWhitelist) {
        if (toolWhitelist == null || toolWhitelist.isBlank()) {
            return List.of();
        }
        return java.util.Arrays.stream(toolWhitelist.split(","))
                .map(String::trim)
                .filter(name -> !name.isBlank())
                .toList();
    }
    private AgentLlmProperties.DataFreshness currentDataFreshness() {
        AgentLlmProperties.DataFreshness base = properties.getDataFreshness();
        AgentLlmProperties.DataFreshness local = localConfigLoader.current()
                .map(AgentLlmProperties::getDataFreshness)
                .orElse(null);
        if (local == null) {
            return base;
        }
        AgentLlmProperties.DataFreshness merged = new AgentLlmProperties.DataFreshness();
        merged.setStartDate(firstNonBlank(local.getStartDate(), base == null ? null : base.getStartDate()));
        merged.setEndDate(firstNonBlank(local.getEndDate(), base == null ? null : base.getEndDate()));
        merged.setAsOfDate(firstNonBlank(local.getAsOfDate(), base == null ? null : base.getAsOfDate()));
        merged.setDescription(firstNonBlank(local.getDescription(), base == null ? null : base.getDescription()));
        return merged;
    }

    /**
     * 公开的快照方法：返回当前生效的合并后 DataFreshness 的防御性副本。
     * 调用方（如 {@code AgentRunEventService.createRun()}）在 run 创建时调用一次，
     * 写入 ext JSON 作为该 run 的不可变快照，保证 run 生命周期内数据时效语义稳定。
     *
     * @return 合并后的 DataFreshness 副本，不会随后续 Nacos 热加载变化
     */
    public AgentLlmProperties.DataFreshness snapshotDataFreshness() {
        return currentDataFreshness();
    }

    /**
     * 合并热加载与静态的 SubAgent（子代理）配置。
     *
     * <p>SubAgent 运行参数仍按字段级合并：本地非空则覆盖静态。
     * 支持的字段包括：enabled（是否启用）、complexityThreshold（复杂度阈值）、
     * maxSteps（最大步骤数）、maxCount（最大并行数）、endpointName（LLM 端点）、
     * modelName 及各复杂度等级的模型名。</p>
     *
     * @return 合并后的 SubAgent 配置，静态配置全部为空时返回 null
     */
    private AgentLlmProperties.SubAgent currentSubAgentConfig() {
        AgentLlmProperties.SubAgent base = properties.getRuntime() == null
                ? null
                : properties.getRuntime().getSubAgent();
        AgentLlmProperties.SubAgent local = localConfigLoader.current()
                .map(AgentLlmProperties::getRuntime)
                .map(AgentLlmProperties.Runtime::getSubAgent)
                .orElse(null);
        if (local == null) {
            return base;
        }
        AgentLlmProperties.SubAgent merged = new AgentLlmProperties.SubAgent();
        merged.setEnabled(firstNonNull(local.getEnabled(), base == null ? null : base.getEnabled()));
        merged.setComplexityThreshold(firstNonBlank(local.getComplexityThreshold(), base == null ? null : base.getComplexityThreshold()));
        merged.setMaxSteps(firstNonNull(local.getMaxSteps(), base == null ? null : base.getMaxSteps()));
        merged.setMaxCount(firstNonNull(local.getMaxCount(), base == null ? null : base.getMaxCount()));
        merged.setEndpointName(firstNonBlank(local.getEndpointName(), base == null ? null : base.getEndpointName()));
        merged.setModelName(firstNonBlank(local.getModelName(), base == null ? null : base.getModelName()));
        merged.setLowComplexityModelName(firstNonBlank(local.getLowComplexityModelName(), base == null ? null : base.getLowComplexityModelName()));
        merged.setMediumComplexityModelName(firstNonBlank(local.getMediumComplexityModelName(), base == null ? null : base.getMediumComplexityModelName()));
        merged.setHighComplexityModelName(firstNonBlank(local.getHighComplexityModelName(), base == null ? null : base.getHighComplexityModelName()));
        return merged;
    }

    /**
     * 基于启发式特征估算 Sub-Agent 任务的复杂度，用于自动选择合适的模型档位。
     *
     * <p><b>评分规则</b>（每命中一项 +1 分）：</p>
     * <ul>
     *   <li>文本长度 ＞ 180：score +1（描述越长通常越复杂）</li>
     *   <li>文本长度 ＞ 360：score 再 +1（超长文本累计 +2）</li>
     *   <li>包含"并行 / parallel / 多个 / multi"等并行关键词：score +1</li>
     *   <li>包含"组合 / 回测 / 夏普 / 最大回撤"等量化分析关键词：score +1</li>
     *   <li>包含"并且 / 同时 / 另外 / 此外"等多任务连接词：score +1</li>
     * </ul>
     *
     * <p>注意：goal 和 context 合并后计算长度和关键词匹配，
     * 因此短 goal + 长 context 的场景也可能被判为高复杂度。</p>
     *
     * <p><b>阈值</b>：</p>
     * <ul>
     *   <li>score ≥ 4 → {@link Complexity#HIGH}（高强度，如多资产回测 + 市场分析）→ 选最强模型（如 GPT-5.4）</li>
     *   <li>score ≥ 2 → {@link Complexity#MEDIUM}（中等，如单资产数据查询 + 简单计算）→ 选中档模型（如 Kimi K2.5）</li>
     *   <li>score ＜ 2 → {@link Complexity#LOW}（简单，如搜索一个代码）→ 选便宜模型（如 Qwen 122B）</li>
     * </ul>
     *
     * <p>这是一个简单但有效的启发式方法。不需要真正"理解"任务语义，
     * 只需要看文本长度和关键词就能做出合理的复杂度判断。比所有子代理共用同一个模型更经济。</p>
     *
     * @param goal    Sub-Agent 的任务目标文本
     * @param context 补充上下文文本
     * @return 复杂度枚举值
     */
    private Complexity estimateComplexity(String goal, String context) {
        String text = (safe(goal) + "\n" + safe(context)).toLowerCase(Locale.ROOT);
        int score = 0;
        if (text.length() > 180) {
            score++;
        }
        if (text.length() > 360) {
            score++;
        }
        if (text.contains("并行") || text.contains("parallel") || text.contains("多个") || text.contains("multi")) {
            score++;
        }
        if (text.contains("组合") || text.contains("回测") || text.contains("夏普") || text.contains("最大回撤")) {
            score++;
        }
        if (text.contains("并且") || text.contains("同时") || text.contains("另外") || text.contains("此外")) {
            score++;
        }
        if (score >= 4) {
            return Complexity.HIGH;
        }
        if (score >= 2) {
            return Complexity.MEDIUM;
        }
        return Complexity.LOW;
    }

    /**
     * 返回 first 非空时取 first，否则取 second。
     * 用于配置字段级合并时热加载值覆盖静态值。
     */
    private <T> T firstNonNull(T first, T second) {
        return first != null ? first : second;
    }

    /** Sub-Agent 任务复杂度三档，驱动模型自动选择。 */
    private enum Complexity {
        /** 简单任务——如搜索单个代码、获取单只股票信息，用最便宜的模型即可 */
        LOW,
        /** 中等任务——如批量数据查询 + 简单计算，用中档模型 */
        MEDIUM,
        /** 高强度任务——如多资产回测 + 市场分析 + Python 计算，需要最强模型 */
        HIGH
    }
    /**
     * 取第一个非空白（非 null 且 trim 后非空）的字符串值。
     * 全部为空时返回空串。可用于配置字段多级 fallback 等场景。
     */
    private String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.trim().isEmpty()) {
                return value.trim();
            }
        }
        return "";
    }

    /** 空安全工具方法：null 转空串，避免 NullPointerException。 */
    private String safe(String text) {
        return text == null ? "" : text;
    }
}
