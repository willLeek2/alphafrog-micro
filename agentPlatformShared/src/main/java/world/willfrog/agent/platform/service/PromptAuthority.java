package world.willfrog.agent.platform.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import world.willfrog.agent.platform.config.AgentLlmProperties;
import world.willfrog.agent.platform.util.PromptFileLoader;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.HashSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.function.Function;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;

/**
 * 进程内提示词生效视图：基线来自实验平台环境默认集合，覆盖叠在这份基线之上。
 *
 * <p>运行时不从仓库批次清单加载正文。批次清单只给评审、发布和单元测试使用。
 * 进程默认集合由 {@link ProcessDefaultPromptCatalog} 懒加载后写入本类；
 * {@link #applyOverlay} 在已加载的默认集合之上叠加覆盖。</p>
 *
 * <p>YAML 和外置目录可以填写与基线不同的合法正文。空白正文、未解析的 file 引用
 * 和未知字段仍会失败。</p>
 */
final class PromptAuthority {

    private static final Map<String, String> TEXT_FIELDS = Map.ofEntries(
            Map.entry("agentRunSystemPrompt", "prompts/agent/agent_run_system.txt"),
            Map.entry("followUpSummarySystemPrompt", "prompts/agent/follow_up_summary_system.txt"),
            Map.entry("todoPlannerSystemPromptTemplate", "prompts/todo/todo_planner_system.txt"),
            Map.entry("workflowFinalSystemPrompt", "prompts/workflow/workflow_final_system.txt"),
            Map.entry("workflowTodoRecoverySystemPrompt", "prompts/workflow/workflow_todo_recovery_system.txt"),
            Map.entry("parallelPlannerSystemPromptTemplate", "prompts/parallel/parallel_planner_system.txt"),
            Map.entry("parallelFinalSystemPrompt", "prompts/parallel/parallel_final_system.txt"),
            Map.entry("parallelPatchPlannerSystemPromptTemplate", "prompts/parallel/parallel_patch_planner_system.txt"),
            Map.entry("planJudgeSystemPromptTemplate", "prompts/plan/plan_judge_system.txt"),
            Map.entry("planJudgeRuntimeSystemPromptTemplate", "prompts/plan/plan_judge_runtime_system.txt"),
            Map.entry("semanticJudgeSystemPromptTemplate", "prompts/judge/semantic_judge_system.txt"),
            Map.entry("subAgentPlannerSystemPromptTemplate", "prompts/sub_agent/sub_agent_planner_system.txt"),
            Map.entry("subAgentSummarySystemPrompt", "prompts/sub_agent/sub_agent_summary_system.txt"),
            Map.entry("pythonRefineSystemPrompt", "prompts/python/python_refine_system.txt"),
            Map.entry("pythonRefineOutputInstruction", "prompts/python/python_refine_output_instruction.txt"),
            Map.entry("financeMethodResolverSystemPrompt", "prompts/finance/finance_method_resolver_system.txt"),
            Map.entry("orchestratorPlanningSystemPrompt", "prompts/orchestrator/orchestrator_planning_system.txt"),
            Map.entry("orchestratorSummarySystemPrompt", "prompts/orchestrator/orchestrator_summary_system.txt"),
            Map.entry("dagReactSystemPrompt", "prompts/todo/dag_react_system.txt"),
            Map.entry("dagModeGuidancePrompt", "prompts/todo/dag_mode_guidance.txt"),
            Map.entry("planningStrategyStage", "prompts/todo/planning_strategy_stage.txt"),
            Map.entry("planningTodosStage", "prompts/todo/planning_todos_stage.txt"),
            Map.entry("dagRecoveryJudgeSystemPromptTemplate", "prompts/judge/dag_recovery_judge_system.txt"),
            Map.entry("planningAnalysisStage", "prompts/todo/planning_analysis_stage.txt"),
            Map.entry("planningStructuredStage", "prompts/todo/planning_structured_stage.txt"),
            Map.entry("planningLinearModeGuidance", "prompts/todo/planning_linear_mode_guidance.txt"),
            Map.entry("planningDagModeGuidance", "prompts/todo/planning_dag_mode_guidance.txt"),
            Map.entry("planningLinearConstraint", "prompts/todo/planning_linear_constraint.txt"),
            Map.entry("pythonRepairStageInstruction", "prompts/python/python_repair_stage.txt"),
            Map.entry("emptyOutputRecoveryStageInstruction", "prompts/todo/empty_output_recovery_stage.txt"),
            Map.entry("budgetLastMileStageInstruction", "prompts/agent/budget_last_mile_stage.txt"),
            Map.entry("todoRetryContextInstruction", "prompts/todo/todo_retry_context.txt"),
            Map.entry("pythonRepairContextInstruction", "prompts/python/python_repair_context.txt"),
            Map.entry("toolSummarySystemPrompt", "prompts/tools/tool_summary_system.txt"),
            Map.entry("toolSummaryUserPromptTemplate", "prompts/tools/tool_summary_user.txt"),
            Map.entry("toolCapabilityCatalog", "prompts/tools/tool_capability_catalog.json")
    );

    private static final String REQUIREMENTS_RESOURCE = "prompts/python/python_refine_requirements.txt";
    private static final String DATASET_SPECS_RESOURCE = "prompts/python/dataset_field_specs.json";
    private static final String TOOL_DESCRIPTION_INDEX = "prompts/tools/tool_description_index.json";
    private static final String EXECUTE_PYTHON_DESCRIPTION = "prompts/python/execute_python_tool_description.txt";
    private static final PromptAuthority SHARED = new PromptAuthority(PromptFileLoader::load, new ObjectMapper());

    private Function<String, String> resourceLoader;
    private final ObjectMapper objectMapper;
    /** 生效快照：默认版本叠加运行时覆盖后的结果；未叠加时等于默认快照。 */
    private volatile AuthoritySnapshot cached;
    /** 默认快照：环境默认集合正文，是覆盖叠加的基线。 */
    private volatile AuthoritySnapshot base;
    private Map<String, String> overlayTexts = Map.of();
    private Map<String, String> overlayTools = Map.of();
    /** 近期生效版本的指纹留存：推送新覆盖后，在途 Run 冻结的旧指纹仍可通过一致性校验。 */
    private final ArrayDeque<SelectionDigest> digestHistory = new ArrayDeque<>();
    private static final int DIGEST_HISTORY_LIMIT = 8;
    private static final Pattern PLACEHOLDER_PATTERN = Pattern.compile("\\{\\{([A-Za-z0-9_]+)\\}\\}");

    private PromptAuthority(Function<String, String> resourceLoader, ObjectMapper objectMapper) {
        this.resourceLoader = resourceLoader;
        this.objectMapper = objectMapper;
    }

    static PromptAuthority shared() {
        return SHARED;
    }

    static Map<String, String> textFieldResources() {
        return TEXT_FIELDS;
    }

    /** 捕获生效正文及classpath辅助资源，供只读导出使用。 */
    PromptBootstrapExporter.CapturedAuthority captureForExport() {
        AuthoritySnapshot effective = snapshot();
        AuthoritySnapshot baseline = baseSnapshot();
        return new PromptBootstrapExporter.CapturedAuthority(
                TEXT_FIELDS, effective.texts(), effective.toolDescriptions(),
                baseline.texts(), baseline.toolDescriptions(),
                Map.of(REQUIREMENTS_RESOURCE, requireResource(REQUIREMENTS_RESOURCE),
                        DATASET_SPECS_RESOURCE, requireResource(DATASET_SPECS_RESOURCE),
                        TOOL_DESCRIPTION_INDEX, requireResource(TOOL_DESCRIPTION_INDEX)),
                List.copyOf(effective.prompts().getPythonRefineRequirements()),
                List.copyOf(baseline.prompts().getPythonRefineRequirements()),
                objectMapper.valueToTree(effective.prompts().getDatasetFieldSpecs()).toString(),
                objectMapper.valueToTree(baseline.prompts().getDatasetFieldSpecs()).toString());
    }

    /** 仅供同包测试注入受控 classpath 读取行为。 */
    static PromptAuthority forTesting(Function<String, String> resourceLoader) {
        return new PromptAuthority(resourceLoader, new ObjectMapper());
    }

    /** 单测把 SHARED 基线换成测试加载器；生产代码不得调用。 */
    public static void installSharedTestingLoader(Function<String, String> loader) {
        SHARED.resetLoader(loader);
    }

    boolean hasLoadedBase() {
        return base != null;
    }

    void ensureBaseFromLoader() {
        baseSnapshot();
    }

    private void resetLoader(Function<String, String> loader) {
        synchronized (this) {
            this.resourceLoader = loader;
            this.base = null;
            this.cached = null;
            this.overlayTexts = Map.of();
            this.overlayTools = Map.of();
            this.digestHistory.clear();
        }
    }

    /**
     * 用环境默认集合成员正文替换基线。已叠加的覆盖会按字段重新应用到新基线。
     */
    void replaceBaseFromMembers(Map<String, String> fragmentBodies) {
        if (fragmentBodies == null || fragmentBodies.isEmpty()) {
            throw new PromptConfigurationException("authority_blank", "默认集合没有成员正文");
        }
        Map<String, String> texts = new LinkedHashMap<>();
        TEXT_FIELDS.forEach((field, resource) -> {
            if ("toolCapabilityCatalog".equals(field)) {
                return;
            }
            String body = fragmentBodies.get(field);
            if (body == null || body.isBlank()) {
                throw new PromptConfigurationException("authority_missing_or_blank", "默认集合缺少 " + field);
            }
            texts.put(field, body);
        });
        Map<String, String> capabilities = new LinkedHashMap<>();
        Map<String, String> tools = new LinkedHashMap<>();
        List<String> requirementLines = new ArrayList<>();
        fragmentBodies.forEach((key, body) -> {
            if (key.startsWith("tool.capability.")) {
                capabilities.put(key.substring("tool.capability.".length()), body);
            } else if (key.startsWith("tool.description.")) {
                tools.put(key.substring("tool.description.".length()), body);
            } else if (key.startsWith("pythonRefineRequirements.")) {
                requirementLines.add(body);
            }
        });
        if (tools.isEmpty()) {
            throw new PromptConfigurationException("authority_blank", "默认集合没有工具说明");
        }
        if (requirementLines.isEmpty()) {
            throw new PromptConfigurationException("authority_blank", "默认集合没有 pythonRefineRequirements");
        }
        try {
            texts.put("toolCapabilityCatalog", objectMapper.writeValueAsString(capabilities) + "\n");
        } catch (Exception e) {
            throw new PromptConfigurationException("authority_parse_failed", "默认集合能力目录无法写成 JSON");
        }
        AgentLlmProperties.Prompts prompts = new AgentLlmProperties.Prompts();
        prompts.setPythonRefineRequirements(List.copyOf(requirementLines));
        prompts.setDatasetFieldSpecs(readDatasetSpecs(datasetSpecsText()));
        applyTexts(prompts, texts);
        AuthoritySnapshot snapshot = new AuthoritySnapshot(Map.copyOf(texts), prompts, Map.copyOf(tools));
        synchronized (this) {
            this.base = snapshot;
            if (overlayTexts.isEmpty() && overlayTools.isEmpty()) {
                this.cached = snapshot;
            } else {
                installEffective(snapshot, overlayTexts, overlayTools);
            }
        }
    }

    AgentLlmProperties.Prompts prompts() {
        return copyPrompts(snapshot().prompts());
    }

    Set<String> textFieldNames() {
        return TEXT_FIELDS.keySet();
    }

    Set<String> toolDescriptionNames() {
        return snapshot().toolDescriptions().keySet();
    }

    String expectedText(String fieldName) {
        String expected = baseSnapshot().texts().get(fieldName);
        if (expected == null) {
            throw new PromptConfigurationException("unknown_field", "未知 Prompt 字段 " + fieldName);
        }
        return expected;
    }

    List<String> expectedRequirements() {
        return new ArrayList<>(baseSnapshot().prompts().getPythonRefineRequirements());
    }

    List<AgentLlmProperties.DatasetFieldSpec> expectedDatasetFieldSpecs() {
        return copyPrompts(baseSnapshot().prompts()).getDatasetFieldSpecs();
    }

    String bundleDigest() {
        return digestOf(snapshot());
    }

    String capabilityCatalogDigest() {
        return sha256(snapshot().texts().get("toolCapabilityCatalog"));
    }

    /** 默认版本（未叠加覆盖）的整体指纹，供覆盖文档溯源比对与审计。 */
    String baseBundleDigest() {
        return digestOf(baseSnapshot());
    }

    /**
     * 指纹是否属于当前生效版本或近期留存的生效版本。
     * 推送新覆盖后，在途 Run 冻结的旧指纹靠这里继续通过消费前校验，不被推送打断。
     */
    boolean retainsSelection(String bundleDigest, String capabilityCatalogDigest) {
        synchronized (this) {
            for (SelectionDigest entry : digestHistory) {
                if (entry.bundleDigest().equals(bundleDigest)
                        && entry.capabilityCatalogDigest().equals(capabilityCatalogDigest)) {
                    return true;
                }
            }
            return false;
        }
    }

    void validateText(String fieldName, String text, String source) {
        if (text == null || text.isBlank()) {
            throw new PromptConfigurationException("blank", source + " 的 " + fieldName + " 为空");
        }
        if (looksLikeFileReference(text)) {
            throw new PromptConfigurationException(
                    "unresolved_file_reference", source + " 的 " + fieldName + " 仍是未解析的 file 引用");
        }
        expectedText(fieldName);
    }

    void validateRequirements(List<String> requirements, String source) {
        if (requirements == null || requirements.isEmpty()) {
            throw new PromptConfigurationException("blank", source + " 的 pythonRefineRequirements 为空");
        }
    }

    void validateDatasetFieldSpecs(List<AgentLlmProperties.DatasetFieldSpec> specs, String source) {
        if (specs == null || specs.isEmpty()) {
            throw new PromptConfigurationException("blank", source + " 的 datasetFieldSpecs 为空");
        }
    }

    /**
     * 校验 Spring 或热加载对象中已经出现的正文。未配置字段允许回退到权威正文；
     * 已经出现的非空白字段仍检查空白、未解析的 file 引用和未知字段。
     */
    void validateProjection(AgentLlmProperties.Prompts prompts, String source) {
        if (prompts == null) {
            return;
        }
        validateIfPresent("agentRunSystemPrompt", prompts.getAgentRunSystemPrompt(), source);
        validateIfPresent("followUpSummarySystemPrompt", prompts.getFollowUpSummarySystemPrompt(), source);
        validateIfPresent("todoPlannerSystemPromptTemplate", prompts.getTodoPlannerSystemPromptTemplate(), source);
        validateIfPresent("workflowFinalSystemPrompt", prompts.getWorkflowFinalSystemPrompt(), source);
        validateIfPresent("workflowTodoRecoverySystemPrompt", prompts.getWorkflowTodoRecoverySystemPrompt(), source);
        validateIfPresent("parallelPlannerSystemPromptTemplate", prompts.getParallelPlannerSystemPromptTemplate(), source);
        validateIfPresent("parallelFinalSystemPrompt", prompts.getParallelFinalSystemPrompt(), source);
        validateIfPresent("parallelPatchPlannerSystemPromptTemplate", prompts.getParallelPatchPlannerSystemPromptTemplate(), source);
        validateIfPresent("planJudgeSystemPromptTemplate", prompts.getPlanJudgeSystemPromptTemplate(), source);
        validateIfPresent("planJudgeRuntimeSystemPromptTemplate", prompts.getPlanJudgeRuntimeSystemPromptTemplate(), source);
        validateIfPresent("semanticJudgeSystemPromptTemplate", prompts.getSemanticJudgeSystemPromptTemplate(), source);
        validateIfPresent("subAgentPlannerSystemPromptTemplate", prompts.getSubAgentPlannerSystemPromptTemplate(), source);
        validateIfPresent("subAgentSummarySystemPrompt", prompts.getSubAgentSummarySystemPrompt(), source);
        validateIfPresent("pythonRefineSystemPrompt", prompts.getPythonRefineSystemPrompt(), source);
        validateIfPresent("pythonRefineOutputInstruction", prompts.getPythonRefineOutputInstruction(), source);
        validateIfPresent("financeMethodResolverSystemPrompt", prompts.getFinanceMethodResolverSystemPrompt(), source);
        validateIfPresent("orchestratorPlanningSystemPrompt", prompts.getOrchestratorPlanningSystemPrompt(), source);
        validateIfPresent("orchestratorSummarySystemPrompt", prompts.getOrchestratorSummarySystemPrompt(), source);
        validateIfPresent("dagReactSystemPrompt", prompts.getDagReactSystemPrompt(), source);
        validateIfPresent("dagModeGuidancePrompt", prompts.getDagModeGuidancePrompt(), source);
        validateIfPresent("planningStrategyStage", prompts.getPlanningStrategyStage(), source);
        validateIfPresent("planningTodosStage", prompts.getPlanningTodosStage(), source);
        validateIfPresent("dagRecoveryJudgeSystemPromptTemplate", prompts.getDagRecoveryJudgeSystemPromptTemplate(), source);
        validateIfPresent("planningAnalysisStage", prompts.getPlanningAnalysisStage(), source);
        validateIfPresent("planningStructuredStage", prompts.getPlanningStructuredStage(), source);
        validateIfPresent("planningLinearModeGuidance", prompts.getPlanningLinearModeGuidance(), source);
        validateIfPresent("planningDagModeGuidance", prompts.getPlanningDagModeGuidance(), source);
        validateIfPresent("planningLinearConstraint", prompts.getPlanningLinearConstraint(), source);
        validateIfPresent("pythonRepairStageInstruction", prompts.getPythonRepairStageInstruction(), source);
        validateIfPresent("emptyOutputRecoveryStageInstruction", prompts.getEmptyOutputRecoveryStageInstruction(), source);
        validateIfPresent("budgetLastMileStageInstruction", prompts.getBudgetLastMileStageInstruction(), source);
        validateIfPresent("todoRetryContextInstruction", prompts.getTodoRetryContextInstruction(), source);
        validateIfPresent("pythonRepairContextInstruction", prompts.getPythonRepairContextInstruction(), source);
        validateIfPresent("toolSummarySystemPrompt", prompts.getToolSummarySystemPrompt(), source);
        validateIfPresent("toolSummaryUserPromptTemplate", prompts.getToolSummaryUserPromptTemplate(), source);
        validateIfPresent("toolCapabilityCatalog", prompts.getToolCapabilityCatalog(), source);
        if (prompts.getPythonRefineRequirements() != null && !prompts.getPythonRefineRequirements().isEmpty()) {
            validateRequirements(prompts.getPythonRefineRequirements(), source);
        }
        if (prompts.getDatasetFieldSpecs() != null && !prompts.getDatasetFieldSpecs().isEmpty()) {
            validateDatasetFieldSpecs(prompts.getDatasetFieldSpecs(), source);
        }
    }

    private void validateIfPresent(String fieldName, String value, String source) {
        if (value != null && !value.isBlank()) {
            validateText(fieldName, value, source);
        }
    }

    private AuthoritySnapshot snapshot() {
        AuthoritySnapshot current = cached;
        if (current != null) {
            return current;
        }
        synchronized (this) {
            if (cached == null) {
                cached = baseSnapshot();
            }
            return cached;
        }
    }

    private AuthoritySnapshot baseSnapshot() {
        AuthoritySnapshot current = base;
        if (current != null) {
            return current;
        }
        synchronized (this) {
            if (base == null) {
                base = loadSnapshot();
            }
            return base;
        }
    }

    private AuthoritySnapshot loadSnapshot() {
        Map<String, String> texts = new LinkedHashMap<>();
        TEXT_FIELDS.forEach((field, resource) -> texts.put(field, requireResource(resource)));

        AgentLlmProperties.Prompts prompts = new AgentLlmProperties.Prompts();
        prompts.setPythonRefineRequirements(readRequirements(requireResource(REQUIREMENTS_RESOURCE)));
        prompts.setDatasetFieldSpecs(readDatasetSpecs(requireResource(DATASET_SPECS_RESOURCE)));
        applyTexts(prompts, texts);
        return new AuthoritySnapshot(Map.copyOf(texts), prompts, loadToolDescriptions());
    }

    /** 把文本字段集装进 Prompts 对象；结构化字段（需求清单/字段规格）由调用方继承基线。 */
    private static void applyTexts(AgentLlmProperties.Prompts prompts, Map<String, String> texts) {
        prompts.setAgentRunSystemPrompt(texts.get("agentRunSystemPrompt"));
        prompts.setFollowUpSummarySystemPrompt(texts.get("followUpSummarySystemPrompt"));
        prompts.setTodoPlannerSystemPromptTemplate(texts.get("todoPlannerSystemPromptTemplate"));
        prompts.setWorkflowFinalSystemPrompt(texts.get("workflowFinalSystemPrompt"));
        prompts.setWorkflowTodoRecoverySystemPrompt(texts.get("workflowTodoRecoverySystemPrompt"));
        prompts.setParallelPlannerSystemPromptTemplate(texts.get("parallelPlannerSystemPromptTemplate"));
        prompts.setParallelFinalSystemPrompt(texts.get("parallelFinalSystemPrompt"));
        prompts.setParallelPatchPlannerSystemPromptTemplate(texts.get("parallelPatchPlannerSystemPromptTemplate"));
        prompts.setPlanJudgeSystemPromptTemplate(texts.get("planJudgeSystemPromptTemplate"));
        prompts.setPlanJudgeRuntimeSystemPromptTemplate(texts.get("planJudgeRuntimeSystemPromptTemplate"));
        prompts.setSemanticJudgeSystemPromptTemplate(texts.get("semanticJudgeSystemPromptTemplate"));
        prompts.setSubAgentPlannerSystemPromptTemplate(texts.get("subAgentPlannerSystemPromptTemplate"));
        prompts.setSubAgentSummarySystemPrompt(texts.get("subAgentSummarySystemPrompt"));
        prompts.setPythonRefineSystemPrompt(texts.get("pythonRefineSystemPrompt"));
        prompts.setPythonRefineOutputInstruction(texts.get("pythonRefineOutputInstruction"));
        prompts.setFinanceMethodResolverSystemPrompt(texts.get("financeMethodResolverSystemPrompt"));
        prompts.setOrchestratorPlanningSystemPrompt(texts.get("orchestratorPlanningSystemPrompt"));
        prompts.setOrchestratorSummarySystemPrompt(texts.get("orchestratorSummarySystemPrompt"));
        prompts.setDagReactSystemPrompt(texts.get("dagReactSystemPrompt"));
        prompts.setDagModeGuidancePrompt(texts.get("dagModeGuidancePrompt"));
        prompts.setPlanningStrategyStage(texts.get("planningStrategyStage"));
        prompts.setPlanningTodosStage(texts.get("planningTodosStage"));
        prompts.setDagRecoveryJudgeSystemPromptTemplate(texts.get("dagRecoveryJudgeSystemPromptTemplate"));
        prompts.setPlanningAnalysisStage(texts.get("planningAnalysisStage"));
        prompts.setPlanningStructuredStage(texts.get("planningStructuredStage"));
        prompts.setPlanningLinearModeGuidance(texts.get("planningLinearModeGuidance"));
        prompts.setPlanningDagModeGuidance(texts.get("planningDagModeGuidance"));
        prompts.setPlanningLinearConstraint(texts.get("planningLinearConstraint"));
        prompts.setPythonRepairStageInstruction(texts.get("pythonRepairStageInstruction"));
        prompts.setEmptyOutputRecoveryStageInstruction(texts.get("emptyOutputRecoveryStageInstruction"));
        prompts.setBudgetLastMileStageInstruction(texts.get("budgetLastMileStageInstruction"));
        prompts.setTodoRetryContextInstruction(texts.get("todoRetryContextInstruction"));
        prompts.setPythonRepairContextInstruction(texts.get("pythonRepairContextInstruction"));
        prompts.setToolSummarySystemPrompt(texts.get("toolSummarySystemPrompt"));
        prompts.setToolSummaryUserPromptTemplate(texts.get("toolSummaryUserPromptTemplate"));
        prompts.setToolCapabilityCatalog(texts.get("toolCapabilityCatalog"));
    }

    /**
     * 应用一份运行时覆盖并原子替换生效快照。覆盖内容先整体通过加载校验，
     * 任一校验不过即抛出且不改变当前生效版本。空覆盖等同于清除。
     */
    void applyOverlay(Map<String, String> promptTexts, Map<String, String> toolDescriptions) {
        Map<String, String> overlayTexts = promptTexts == null ? Map.of() : promptTexts;
        Map<String, String> overlayTools = toolDescriptions == null ? Map.of() : toolDescriptions;
        if (overlayTexts.isEmpty() && overlayTools.isEmpty()) {
            clearOverlay();
            return;
        }
        validateOverlay(overlayTexts, overlayTools);
        synchronized (this) {
            this.overlayTexts = Map.copyOf(overlayTexts);
            this.overlayTools = Map.copyOf(overlayTools);
            installEffective(baseSnapshot(), this.overlayTexts, this.overlayTools);
        }
    }

    /** 清除覆盖，回到进程默认集合；此前生效版本的指纹进入留存历史。 */
    void clearOverlay() {
        synchronized (this) {
            this.overlayTexts = Map.of();
            this.overlayTools = Map.of();
            if (base == null) {
                cached = null;
                return;
            }
            swapEffective(base);
        }
    }

    private void installEffective(AuthoritySnapshot baseSnap, Map<String, String> promptTexts,
                                  Map<String, String> toolDescriptions) {
        Map<String, String> texts = new LinkedHashMap<>(baseSnap.texts());
        texts.putAll(promptTexts);
        Map<String, String> tools = new LinkedHashMap<>(baseSnap.toolDescriptions());
        tools.putAll(toolDescriptions);
        AgentLlmProperties.Prompts prompts = copyPrompts(baseSnap.prompts());
        applyTexts(prompts, texts);
        swapEffective(new AuthoritySnapshot(Map.copyOf(texts), prompts, Map.copyOf(tools)));
    }

    private void swapEffective(AuthoritySnapshot next) {
        AuthoritySnapshot current = cached;
        if (current == null || !digestOf(current).equals(digestOf(next))) {
            if (current != null) {
                rememberSelection(current);
            }
            cached = next;
        }
    }

    private void rememberSelection(AuthoritySnapshot snapshot) {
        SelectionDigest entry = new SelectionDigest(
                digestOf(snapshot), sha256(snapshot.texts().get("toolCapabilityCatalog")));
        digestHistory.addLast(entry);
        while (digestHistory.size() > DIGEST_HISTORY_LIMIT) {
            digestHistory.removeFirst();
        }
    }

    /**
     * 覆盖内容的加载校验：字段名必须在基线词表内、正文非空且不是未解析的 file 引用、
     * 模板必须保留基线模板的全部占位符（否则渲染时占位符静默丢失）、工具能力目录必须是
     * 非空 JSON 对象、工具说明的工具名必须已在基线索引登记（覆盖不能引入新工具）。
     */
    private void validateOverlay(Map<String, String> promptTexts, Map<String, String> toolDescriptions) {
        AuthoritySnapshot baseSnap = baseSnapshot();
        for (Map.Entry<String, String> entry : promptTexts.entrySet()) {
            String field = entry.getKey();
            String baseText = baseSnap.texts().get(field);
            if (baseText == null) {
                throw new PromptConfigurationException("unknown_field", "覆盖包含未知 Prompt 字段: " + field);
            }
            String text = entry.getValue();
            if (text == null || text.isBlank()) {
                throw new PromptConfigurationException("blank", "覆盖的 " + field + " 为空");
            }
            if (looksLikeFileReference(text)) {
                throw new PromptConfigurationException(
                        "unresolved_file_reference", "覆盖的 " + field + " 仍是未解析的 file 引用");
            }
            Set<String> missing = placeholders(baseText);
            missing.removeAll(placeholders(text));
            if (!missing.isEmpty()) {
                throw new PromptConfigurationException(
                        "overlay_placeholder_missing",
                        "覆盖的 " + field + " 缺少基线模板占位符: " + String.join(", ", missing));
            }
            if ("toolCapabilityCatalog".equals(field)) {
                validateCatalogJson(field, text);
            }
        }
        for (Map.Entry<String, String> entry : toolDescriptions.entrySet()) {
            String toolName = entry.getKey();
            if (!baseSnap.toolDescriptions().containsKey(toolName)) {
                throw new PromptConfigurationException(
                        "tool_description_unknown", "覆盖包含基线索引之外的工具名: " + toolName);
            }
            String text = entry.getValue();
            if (text == null || text.isBlank()) {
                throw new PromptConfigurationException("blank", "覆盖的工具 " + toolName + " 说明为空");
            }
            if (looksLikeFileReference(text)) {
                throw new PromptConfigurationException(
                        "unresolved_file_reference", "覆盖的工具 " + toolName + " 说明仍是未解析的 file 引用");
            }
        }
    }

    private void validateCatalogJson(String field, String text) {
        try {
            Map<?, ?> parsed = objectMapper.readValue(text, new TypeReference<LinkedHashMap<String, Object>>() { });
            if (parsed == null || parsed.isEmpty()) {
                throw new PromptConfigurationException("blank", "覆盖的 " + field + " 不是非空 JSON 对象");
            }
        } catch (PromptConfigurationException e) {
            throw e;
        } catch (Exception e) {
            throw new PromptConfigurationException(
                    "overlay_catalog_invalid", "覆盖的 " + field + " 不是合法 JSON 对象: " + e.getMessage());
        }
    }

    private static Set<String> placeholders(String text) {
        Set<String> found = new HashSet<>();
        Matcher matcher = PLACEHOLDER_PATTERN.matcher(text == null ? "" : text);
        while (matcher.find()) {
            found.add(matcher.group(1));
        }
        return found;
    }

    String readAuthorityText(String resource) {
        return stripTrailingNewlines(requireResource(resource));
    }

    String requireToolDescription(String toolName) {
        if (toolName == null || toolName.isBlank()) {
            throw new PromptConfigurationException("tool_description_missing", "工具名为空，无法读取权威说明");
        }
        String text = snapshot().toolDescriptions().get(toolName);
        if (text == null || text.isBlank()) {
            throw new PromptConfigurationException(
                    "tool_description_missing", "工具 " + toolName + " 缺少权威说明");
        }
        return stripTrailingNewlines(text);
    }

    private Map<String, String> loadToolDescriptions() {
        List<String> names;
        try {
            names = objectMapper.readValue(requireResource(TOOL_DESCRIPTION_INDEX), new TypeReference<List<String>>() { });
        } catch (PromptConfigurationException e) {
            throw e;
        } catch (Exception e) {
            throw new PromptConfigurationException(
                    "authority_parse_failed", TOOL_DESCRIPTION_INDEX + " 不是合法工具名列表: " + e.getMessage());
        }
        if (names == null || names.isEmpty()) {
            throw new PromptConfigurationException("authority_blank", TOOL_DESCRIPTION_INDEX + " 没有工具名");
        }
        Map<String, String> descriptions = new LinkedHashMap<>();
        for (String name : names) {
            if (!isSafeToolName(name)) {
                throw new PromptConfigurationException(
                        "authority_parse_failed", TOOL_DESCRIPTION_INDEX + " 含非法工具名: " + name);
            }
            descriptions.put(name, requireResource(toolDescriptionResource(name)));
        }
        return Map.copyOf(descriptions);
    }

    private static boolean isSafeToolName(String name) {
        return name != null && name.matches("[A-Za-z][A-Za-z0-9]*");
    }

    private static String toolDescriptionResource(String name) {
        if ("executePython".equals(name)) {
            return EXECUTE_PYTHON_DESCRIPTION;
        }
        return "prompts/tools/descriptions/" + name + ".txt";
    }

    private static String stripTrailingNewlines(String text) {
        int end = text.length();
        while (end > 0 && text.charAt(end - 1) == '\n') {
            end--;
        }
        return text.substring(0, end);
    }

    private String datasetSpecsText() {
        String imported = PromptFileLoader.load("prompt-import/dataset_field_specs.json");
        if (imported != null && !imported.isBlank()) {
            return imported;
        }
        return requireResource(DATASET_SPECS_RESOURCE);
    }

    private String requireResource(String resource) {
        String text = resourceLoader.apply(resource);
        if (text == null || text.isBlank()) {
            throw new PromptConfigurationException(
                    "authority_missing_or_blank", "classpath 权威资源不可用: " + resource);
        }
        if (looksLikeFileReference(text)) {
            throw new PromptConfigurationException(
                    "authority_unresolved_file_reference", "classpath 权威资源仍是未解析的 file 引用: " + resource);
        }
        return text;
    }

    private List<String> readRequirements(String text) {
        List<String> requirements = text.lines()
                .map(String::trim)
                .filter(line -> !line.isEmpty() && !line.startsWith("#"))
                .toList();
        if (requirements.isEmpty()) {
            throw new PromptConfigurationException("authority_blank", REQUIREMENTS_RESOURCE + " 没有有效条目");
        }
        return requirements;
    }

    private List<AgentLlmProperties.DatasetFieldSpec> readDatasetSpecs(String text) {
        try {
            List<AgentLlmProperties.DatasetFieldSpec> specs = objectMapper.readValue(
                    text, new TypeReference<List<AgentLlmProperties.DatasetFieldSpec>>() { });
            if (specs == null || specs.isEmpty()) {
                throw new PromptConfigurationException("authority_blank", DATASET_SPECS_RESOURCE + " 没有字段定义");
            }
            return specs;
        } catch (PromptConfigurationException e) {
            throw e;
        } catch (Exception e) {
            throw new PromptConfigurationException(
                    "authority_parse_failed", DATASET_SPECS_RESOURCE + " 不是合法字段定义: " + e.getMessage());
        }
    }

    private boolean looksLikeFileReference(String text) {
        String value = text.trim();
        return value.startsWith("file:") || value.startsWith("file://") || value.startsWith("@file:");
    }

    private AgentLlmProperties.Prompts copyPrompts(AgentLlmProperties.Prompts source) {
        AgentLlmProperties.Prompts copy = new AgentLlmProperties.Prompts();
        copy.setAgentRunSystemPrompt(source.getAgentRunSystemPrompt());
        copy.setFollowUpSummarySystemPrompt(source.getFollowUpSummarySystemPrompt());
        copy.setTodoPlannerSystemPromptTemplate(source.getTodoPlannerSystemPromptTemplate());
        copy.setWorkflowFinalSystemPrompt(source.getWorkflowFinalSystemPrompt());
        copy.setWorkflowTodoRecoverySystemPrompt(source.getWorkflowTodoRecoverySystemPrompt());
        copy.setParallelPlannerSystemPromptTemplate(source.getParallelPlannerSystemPromptTemplate());
        copy.setParallelFinalSystemPrompt(source.getParallelFinalSystemPrompt());
        copy.setParallelPatchPlannerSystemPromptTemplate(source.getParallelPatchPlannerSystemPromptTemplate());
        copy.setPlanJudgeSystemPromptTemplate(source.getPlanJudgeSystemPromptTemplate());
        copy.setPlanJudgeRuntimeSystemPromptTemplate(source.getPlanJudgeRuntimeSystemPromptTemplate());
        copy.setSemanticJudgeSystemPromptTemplate(source.getSemanticJudgeSystemPromptTemplate());
        copy.setSubAgentPlannerSystemPromptTemplate(source.getSubAgentPlannerSystemPromptTemplate());
        copy.setSubAgentSummarySystemPrompt(source.getSubAgentSummarySystemPrompt());
        copy.setPythonRefineSystemPrompt(source.getPythonRefineSystemPrompt());
        copy.setPythonRefineRequirements(new ArrayList<>(source.getPythonRefineRequirements()));
        copy.setPythonRefineOutputInstruction(source.getPythonRefineOutputInstruction());
        copy.setDatasetFieldSpecs(objectMapper.convertValue(
                source.getDatasetFieldSpecs(), new TypeReference<List<AgentLlmProperties.DatasetFieldSpec>>() { }));
        copy.setFinanceMethodResolverSystemPrompt(source.getFinanceMethodResolverSystemPrompt());
        copy.setOrchestratorPlanningSystemPrompt(source.getOrchestratorPlanningSystemPrompt());
        copy.setOrchestratorSummarySystemPrompt(source.getOrchestratorSummarySystemPrompt());
        copy.setDagReactSystemPrompt(source.getDagReactSystemPrompt());
        copy.setDagModeGuidancePrompt(source.getDagModeGuidancePrompt());
        copy.setPlanningStrategyStage(source.getPlanningStrategyStage());
        copy.setPlanningTodosStage(source.getPlanningTodosStage());
        copy.setDagRecoveryJudgeSystemPromptTemplate(source.getDagRecoveryJudgeSystemPromptTemplate());
        copy.setPlanningAnalysisStage(source.getPlanningAnalysisStage());
        copy.setPlanningStructuredStage(source.getPlanningStructuredStage());
        copy.setPlanningLinearModeGuidance(source.getPlanningLinearModeGuidance());
        copy.setPlanningDagModeGuidance(source.getPlanningDagModeGuidance());
        copy.setPlanningLinearConstraint(source.getPlanningLinearConstraint());
        copy.setPythonRepairStageInstruction(source.getPythonRepairStageInstruction());
        copy.setEmptyOutputRecoveryStageInstruction(source.getEmptyOutputRecoveryStageInstruction());
        copy.setBudgetLastMileStageInstruction(source.getBudgetLastMileStageInstruction());
        copy.setTodoRetryContextInstruction(source.getTodoRetryContextInstruction());
        copy.setPythonRepairContextInstruction(source.getPythonRepairContextInstruction());
        copy.setToolSummarySystemPrompt(source.getToolSummarySystemPrompt());
        copy.setToolSummaryUserPromptTemplate(source.getToolSummaryUserPromptTemplate());
        copy.setToolCapabilityCatalog(source.getToolCapabilityCatalog());
        return copy;
    }

    private String digestOf(AuthoritySnapshot snapshot) {
        StringBuilder canonical = new StringBuilder();
        snapshot.texts().entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .forEach(entry -> canonical.append(entry.getKey()).append('\n')
                        .append(entry.getValue()).append('\n'));
        canonical.append(REQUIREMENTS_RESOURCE).append('\n')
                .append(String.join("\n", snapshot.prompts().getPythonRefineRequirements())).append('\n')
                .append(DATASET_SPECS_RESOURCE).append('\n')
                .append(datasetSpecsText());
        snapshot.toolDescriptions().entrySet().stream()
                .sorted(Map.Entry.comparingByKey())
                .forEach(entry -> canonical.append("toolDescription:").append(entry.getKey()).append('\n')
                        .append(entry.getValue()).append('\n'));
        return sha256(canonical.toString());
    }

    private String sha256(String value) {
        try {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            return "sha256:" + HexFormat.of().formatHex(md.digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new PromptConfigurationException("digest_failed", "Prompt 权威正文摘要计算失败");
        }
    }

    private record AuthoritySnapshot(
            Map<String, String> texts,
            AgentLlmProperties.Prompts prompts,
            Map<String, String> toolDescriptions) {
    }

    /** 一个生效版本的整体指纹与工具能力目录指纹，Run 创建时冻结的就是这对值。 */
    private record SelectionDigest(String bundleDigest, String capabilityCatalogDigest) {
    }
}
