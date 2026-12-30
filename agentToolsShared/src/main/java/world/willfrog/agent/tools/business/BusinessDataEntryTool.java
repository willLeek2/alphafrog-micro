package world.willfrog.agent.tools.business;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import world.willfrog.agent.platform.capability.RunCapabilitySnapshot;
import world.willfrog.agent.platform.capability.UserCapabilities;
import world.willfrog.agent.platform.config.AgentLlmProperties;
import world.willfrog.agent.platform.context.AgentContext;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.agent.platform.failure.ToolFailureCategory;
import world.willfrog.agent.platform.form.FormArchitecture;
import world.willfrog.agent.platform.form.RootFormLock;
import world.willfrog.agent.platform.mapper.AgentRunMapper;
import world.willfrog.agent.platform.service.AgentLlmLocalConfigLoader;
import world.willfrog.agent.platform.treebudget.PerToolCallBudgetStore;
import world.willfrog.agent.tools.dataanalysis.DatasetQueryTools;
import world.willfrog.agent.tools.dataanalysis.MarketDbQueryTools;
import world.willfrog.agent.tools.dataset.ListMyDataTool;
import world.willfrog.agent.tools.dataset.PromoteDatasetTool;
import world.willfrog.agent.tools.docs.LoadToolGuideTool;
import world.willfrog.agent.tools.finance.FinanceMethodTools;
import world.willfrog.agent.tools.market.MarketDataTools;
import world.willfrog.agent.tools.market.advanced.AdvancedSearchRequest;
import world.willfrog.agent.tools.python.SandboxFileTools;
import world.willfrog.agent.tools.rag.RagTools;
import world.willfrog.agent.tools.router.ToolRouter;
import world.willfrog.agent.tools.sandboxjob.SandboxJobResponses;
import world.willfrog.agent.tools.search.SearchTools;
import world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlocks;

/**
 * 统一业务数据入口：模型只调用 {@code queryBusinessData}，按能力名分发到原工具实现，
 * 继承原工具的角色权限、配额与能力开关，并把结果整形后写入当前运行工作区文件。
 */
@Component
@Slf4j
public class BusinessDataEntryTool {

    public static final String TOOL_NAME = "queryBusinessData";

    /**
     * 次级配额发放入口：由 {@code ToolRouter} 的 {@code queryBusinessData} 分支提供，
     * 统一入口在权限校验通过后、调用业务执行前按原工具名调用 {@link #consume}，
     * 并在未写入/未执行错误返回前调用 {@link #release}。
     */
    public interface SecondaryQuota {
        PerToolCallBudgetStore.Decision consume(String rootRunId, int turnGeneration,
                                                String originalTool, String operationId, int limit);

        void release(String rootRunId, int turnGeneration, String originalTool, String operationId);
    }

    private static final int MAX_OUTPUT_FILE_NAME_LENGTH = 120;
    private static final Set<String> EXCLUDED_NAMES = Set.of(
            ".git", ".svn", ".hg", ".ssh", ".aws", ".netrc", ".env",
            ".bash_history", ".python_history", "__pycache__", ".cache", ".pip",
            "node_modules", ".ipython", "tmp");
    private static final List<String> SENSITIVE_BASENAME_PATTERNS = List.of(
            "*.pem", "*.key", "*.p12", "id_rsa*", "id_ed25519*",
            "credentials*", "secrets.*", "token.json", ".git-credentials");

    private final MarketDataTools marketDataTools;
    private final RagTools ragTools;
    private final SearchTools searchTools;
    private final FinanceMethodTools financeMethodTools;
    private final LoadToolGuideTool loadToolGuideTool;
    private final ListMyDataTool listMyDataTool;
    private final DatasetQueryTools datasetQueryTools;
    private final MarketDbQueryTools marketDbQueryTools;
    private final PromoteDatasetTool promoteDatasetTool;
    private final SandboxFileTools sandboxFileTools;
    private final AgentRunMapper agentRunMapper;
    private final PerToolCallBudgetStore perToolCallBudgetStore;
    private final BusinessDataResultShaper resultShaper;
    private final AgentLlmProperties llmProperties;
    private final ObjectMapper objectMapper;

    @Autowired(required = false)
    private AgentLlmLocalConfigLoader localConfigLoader;

    public BusinessDataEntryTool(MarketDataTools marketDataTools,
                                 RagTools ragTools,
                                 SearchTools searchTools,
                                 FinanceMethodTools financeMethodTools,
                                 LoadToolGuideTool loadToolGuideTool,
                                 ListMyDataTool listMyDataTool,
                                 DatasetQueryTools datasetQueryTools,
                                 MarketDbQueryTools marketDbQueryTools,
                                 PromoteDatasetTool promoteDatasetTool,
                                 SandboxFileTools sandboxFileTools,
                                 AgentRunMapper agentRunMapper,
                                 PerToolCallBudgetStore perToolCallBudgetStore,
                                 BusinessDataResultShaper resultShaper,
                                 AgentLlmProperties llmProperties,
                                 ObjectMapper objectMapper) {
        this.marketDataTools = marketDataTools;
        this.ragTools = ragTools;
        this.searchTools = searchTools;
        this.financeMethodTools = financeMethodTools;
        this.loadToolGuideTool = loadToolGuideTool;
        this.listMyDataTool = listMyDataTool;
        this.datasetQueryTools = datasetQueryTools;
        this.marketDbQueryTools = marketDbQueryTools;
        this.promoteDatasetTool = promoteDatasetTool;
        this.sandboxFileTools = sandboxFileTools;
        this.agentRunMapper = agentRunMapper;
        this.perToolCallBudgetStore = perToolCallBudgetStore;
        this.resultShaper = resultShaper;
        this.llmProperties = llmProperties;
        this.objectMapper = objectMapper;
    }

    /** ToolRouter 分发的原始参数 Map：capability、params、outputFileName。 */
    public String execute(Map<String, Object> arguments) {
        return execute(arguments, defaultSecondaryQuota());
    }

    /**
     * ToolRouter 分支入口：次级配额由 {@code ToolRouter} 传入的 {@link SecondaryQuota} 扣减与释放。
     */
    public String execute(Map<String, Object> arguments, SecondaryQuota secondaryQuota) {
        Map<String, Object> args = arguments == null ? Map.of() : arguments;
        return run(args.get("capability"), args.get("params"), args.get("outputFileName"), secondaryQuota);
    }

    /** 直接调用的便捷入口。 */
    public String queryBusinessData(String capability, Object params, String outputFileName) {
        return run(capability, params, outputFileName, defaultSecondaryQuota());
    }

    private SecondaryQuota defaultSecondaryQuota() {
        return new SecondaryQuota() {
            @Override
            public PerToolCallBudgetStore.Decision consume(String rootRunId, int turnGeneration,
                                                           String originalTool, String operationId, int limit) {
                if (perToolCallBudgetStore == null) {
                    return PerToolCallBudgetStore.Decision.ALREADY_COUNTED;
                }
                return perToolCallBudgetStore.tryConsume(
                        rootRunId, turnGeneration, originalTool, operationId, limit);
            }

            @Override
            public void release(String rootRunId, int turnGeneration, String originalTool, String operationId) {
                if (perToolCallBudgetStore == null) {
                    return;
                }
                try {
                    perToolCallBudgetStore.release(rootRunId, turnGeneration, originalTool, operationId);
                } catch (RuntimeException failure) {
                    log.warn("统一业务数据入口释放次级配额失败: tool={}, op={}, error={}",
                            originalTool, operationId, failure.getMessage());
                }
            }
        };
    }

    private String run(Object capabilityObj, Object paramsObj, Object outputFileNameObj,
                       SecondaryQuota secondaryQuota) {
        // 1. 运行与形态
        RuntimeContext context = loadRuntimeContext();
        if (context.error != null) {
            return context.error;
        }
        // 2. 参数形状
        ShapeValidation validation = validateShape(capabilityObj, paramsObj, outputFileNameObj);
        if (validation.error != null) {
            return validation.error;
        }
        BusinessDataCapability capability = validation.capability;
        Map<String, Object> params = validation.params;
        String outputFileName = validation.outputFileName;
        Map<String, Object> rootExt = context.rootExt;

        // 3. 角色权限与能力开关
        String permissionError = checkRolePermission(rootExt, capability);
        if (permissionError != null) {
            return permissionError;
        }
        String gateError = checkCapabilityGate(capability);
        if (gateError != null) {
            return gateError;
        }
        // 4. 写入守卫（仅 promote_dataset）
        if (capability.writeOperation()) {
            PlatformWriteGuard.GuardDecision guard = PlatformWriteGuard.check(
                    rootExt, context.rootUserId, context.currentRunId, context.currentUserId,
                    rootExt, capability.originalTool());
            if (guard.denied()) {
                Map<String, Object> details = new LinkedHashMap<>(guard.details());
                details.put("capability", capability.capability());
                return fail(guard.code(), guard.message(), details, ToolFailureCategory.UNSUPPORTED);
            }
        }
        // 5. 次级配额：按原工具名在根运行 + 回合代次上扣 1 次
        int budget = RunCapabilitySnapshot.budgetFor(rootExt, capability.originalTool());
        int turnGeneration = RunCapabilitySnapshot.turnGeneration(rootExt);
        String rootRunId = context.rootRunId;
        String operationId = RunCapabilitySnapshot.operationId(
                rootRunId, turnGeneration, capability.originalTool(), AgentContext.getToolCallId());
        boolean secondaryConsumed = false;
        if (secondaryQuota != null) {
            PerToolCallBudgetStore.Decision decision = secondaryQuota.consume(
                    rootRunId, turnGeneration, capability.originalTool(), operationId, budget);
            if (decision == PerToolCallBudgetStore.Decision.EXCEEDED) {
                Map<String, Object> details = new LinkedHashMap<>();
                details.put("capability", capability.capability());
                details.put("original_tool", capability.originalTool());
                details.put("limit", budget);
                details.put("turn_generation", turnGeneration);
                details.put("retryable", false);
                return fail(UserCapabilities.TOOL_CALL_BUDGET_EXCEEDED,
                        "本轮该能力的调用次数已经用完：" + capability.capability(),
                        details, ToolFailureCategory.RATE_LIMITED_OR_CAPACITY);
            }
            secondaryConsumed = decision == PerToolCallBudgetStore.Decision.CONFIRMED;
        }

        // 6. 调用原工具
        String originalOutput;
        try {
            originalOutput = invokeOriginal(capability, params);
        } catch (RuntimeException failure) {
            if (ModelSendBlocks.isBlocked(failure)) {
                if (secondaryConsumed) {
                    releaseSecondary(secondaryQuota, rootRunId, turnGeneration, capability.originalTool(), operationId);
                }
                if (capability == BusinessDataCapability.LOAD_TOOL_GUIDE) {
                    Map<String, Object> details = new LinkedHashMap<>();
                    details.put("capability", capability.capability());
                    details.put("retryable", false);
                    return fail("CAPABILITY_DISABLED",
                            "技能形态请直接读取 /sandbox/skills/finance-methods/SKILL.md 及其参考片段",
                            details, ToolFailureCategory.UNSUPPORTED);
                }
                // 原工具读取提示词被阻止时，保持与旧路由一致的发送阻止异常类型向上抛出
                ModelSendBlocks.rethrowIfBlocked(failure);
            }
            log.warn("统一业务数据入口调用原工具异常: capability={}, tool={}, error={}",
                    capability.capability(), capability.originalTool(), failure.getMessage());
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("capability", capability.capability());
            details.put("original_tool", capability.originalTool());
            details.put("retryable", false);
            return fail("TOOL_ERROR", "工具执行失败，请稍后重试", details, ToolFailureCategory.UPSTREAM_OR_SYSTEM);
        }

        JsonNode rootNode;
        try {
            rootNode = originalOutput == null || originalOutput.isBlank()
                    ? null : objectMapper.readTree(originalOutput);
        } catch (Exception parseFailure) {
            rootNode = null;
        }
        if (rootNode == null || rootNode.isNull()) {
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("capability", capability.capability());
            details.put("original_tool", capability.originalTool());
            details.put("retryable", false);
            return fail("TOOL_ERROR", "工具返回结果无法解析", details, ToolFailureCategory.UPSTREAM_OR_SYSTEM);
        }
        if (rootNode.isObject() && rootNode.has("ok") && !rootNode.path("ok").asBoolean(true)) {
            // 业务执行后返回 ok:false（含参数错误、SQL 失败、超时等）不退还次级配额，与旧形态一致
            return forwardBusinessError(rootNode, capability);
        }

        JsonNode dataNode = rootNode.isObject() && rootNode.has("data") && rootNode.get("data").isObject()
                ? rootNode.get("data") : rootNode;
        // 6b. 结果整形
        BusinessDataResultShaper.ShapeOutcome outcome = resultShaper.shape(
                new BusinessDataResultShaper.ShapeRequest(capability.capability(), dataNode,
                        context.currentRunId, capability.rowArrayKey(), capability.tableResult()));
        if (!outcome.ok()) {
            if (secondaryConsumed && isUnexecutedCode(outcome.errorCode())) {
                releaseSecondary(secondaryQuota, rootRunId, turnGeneration, capability.originalTool(), operationId);
            }
            Map<String, Object> details = new LinkedHashMap<>(outcome.errorDetails());
            details.put("capability", capability.capability());
            return fail(outcome.errorCode(), outcome.errorMessage(), details,
                    categoryForCode(outcome.errorCode()));
        }
        // 7-8. 取工作区并写文件（由 SandboxFileTools 复用同一套获取与上传流程）
        String writeOutput;
        try {
            writeOutput = sandboxFileTools == null ? null
                    : sandboxFileTools.writeWorkspaceFileBytes(TOOL_NAME, outputFileName, outcome.fileBytes());
        } catch (RuntimeException writeFailure) {
            log.warn("统一业务数据入口写工作区异常: capability={}, file={}, error={}",
                    capability.capability(), outputFileName, writeFailure.getMessage());
            writeOutput = null;
        }
        if (writeOutput == null) {
            if (secondaryConsumed) {
                releaseSecondary(secondaryQuota, rootRunId, turnGeneration, capability.originalTool(), operationId);
            }
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("capability", capability.capability());
            details.put("retryable", true);
            return fail("SANDBOX_UNAVAILABLE", "沙箱文件服务暂时不可用，请稍后重试",
                    details, ToolFailureCategory.UPSTREAM_OR_SYSTEM);
        }
        JsonNode writeNode;
        try {
            writeNode = objectMapper.readTree(writeOutput);
        } catch (Exception parseFailure) {
            writeNode = null;
        }
        if (writeNode != null && writeNode.path("ok").asBoolean(false)) {
            JsonNode writeData = writeNode.path("data");
            String writtenPath = writeData.has("path") && writeData.get("path").isTextual()
                    ? writeData.get("path").asText() : null;
            Integer writtenSize = writeData.has("size_bytes") && writeData.get("size_bytes").isNumber()
                    ? writeData.get("size_bytes").asInt() : outcome.sizeBytes();
            return resultShaper.buildSuccessEnvelope(outcome, capability.capability(),
                    outputFileName, writtenPath, writtenSize);
        }
        String writeCode = writeNode != null && writeNode.path("error").has("code")
                ? writeNode.path("error").path("code").asText("SANDBOX_UNAVAILABLE")
                : "SANDBOX_UNAVAILABLE";
        String writeMessage = writeNode != null && writeNode.path("error").has("message")
                ? writeNode.path("error").path("message").asText("沙箱文件服务暂时不可用，请稍后重试")
                : "沙箱文件服务暂时不可用，请稍后重试";
        Map<String, Object> details = nodeToMap(
                writeNode == null ? null : writeNode.path("error").path("details"));
        details.put("capability", capability.capability());
        if (secondaryConsumed && isUnexecutedCode(writeCode)) {
            releaseSecondary(secondaryQuota, rootRunId, turnGeneration, capability.originalTool(), operationId);
        }
        ToolFailureCategory explicitCategory = parseCategory(
                writeNode == null ? null : writeNode.path("error").path("category").asText(null));
        return fail(writeCode, writeMessage, details, explicitCategory);
    }

    // ------------------------------------------------------------------
    // 运行时与形态
    // ------------------------------------------------------------------

    private record RuntimeContext(Map<String, Object> rootExt, String rootRunId, String rootUserId,
                                  String currentRunId, String currentUserId, String error) {
    }

    private RuntimeContext loadRuntimeContext() {
        String runId = AgentContext.getRunId();
        if (agentRunMapper == null || runId == null || runId.isBlank()) {
            return new RuntimeContext(null, null, null, runId, AgentContext.getUserId(),
                    permissionCheckUnavailable());
        }
        try {
            AgentRun current = agentRunMapper.findById(runId);
            if (current == null) {
                return new RuntimeContext(null, null, null, runId, AgentContext.getUserId(),
                        permissionCheckUnavailable());
            }
            Map<String, Object> currentExt = RunCapabilitySnapshot.parseExtStrict(current.getExt(), objectMapper);
            JsonNode currentExtNode = RootFormLock.parseExtNode(objectMapper, current.getExt());
            String rootRunId = RootFormLock.resolveRootRunId(currentExtNode, runId);
            AgentRun rootRun = current;
            Map<String, Object> rootExt = currentExt;
            if (!rootRunId.equals(runId)) {
                rootRun = agentRunMapper.findById(rootRunId);
                if (rootRun == null) {
                    return new RuntimeContext(null, null, null, runId, current.getUserId(),
                            permissionCheckUnavailable());
                }
                rootExt = RunCapabilitySnapshot.parseExtStrict(rootRun.getExt(), objectMapper);
            }
            String lockedMode = RootFormLock.lockedModeStrict(rootExt);
            if (!FormArchitecture.MODE_SKILL_ON_DEMAND.equals(lockedMode)) {
                Map<String, Object> details = new LinkedHashMap<>();
                details.put("retryable", false);
                return new RuntimeContext(null, null, null, runId, current.getUserId(),
                        fail(UserCapabilities.TOOL_PERMISSION_DENIED,
                                "当前运行未处于技能形态，不能调用统一业务数据入口",
                                details, ToolFailureCategory.UNSUPPORTED));
            }
            String currentUserId = AgentContext.getUserId();
            if (currentUserId == null || currentUserId.isBlank()) {
                currentUserId = current.getUserId();
            }
            return new RuntimeContext(rootExt, rootRunId, rootRun.getUserId(), runId, currentUserId, null);
        } catch (RuntimeException failure) {
            log.warn("统一业务数据入口读取运行权限信息失败: runId={}, error={}", runId, failure.getMessage());
            return new RuntimeContext(null, null, null, runId, AgentContext.getUserId(),
                    permissionCheckUnavailable());
        }
    }

    private String permissionCheckUnavailable() {
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("retryable", true);
        return fail(UserCapabilities.TOOL_PERMISSION_CHECK_UNAVAILABLE,
                "当前运行权限信息暂时读取失败，请稍后重试", details, ToolFailureCategory.UPSTREAM_OR_SYSTEM);
    }

    // ------------------------------------------------------------------
    // 参数形状校验
    // ------------------------------------------------------------------

    private record ShapeValidation(BusinessDataCapability capability, Map<String, Object> params,
                                   String outputFileName, String error) {
    }

    private ShapeValidation validateShape(Object capabilityObj, Object paramsObj, Object outputFileNameObj) {
        if (!(capabilityObj instanceof String capabilityText) || capabilityText.isBlank()) {
            return invalidShape("未知能力：" + (capabilityObj == null ? "" : String.valueOf(capabilityObj))
                    + "。请传入合法的能力名，各能力参数见 /sandbox/skills/<领域>/SKILL.md",
                    Map.of("valid_capabilities", BusinessDataCapability.allCapabilityNames()));
        }
        BusinessDataCapability capability = BusinessDataCapability.find(capabilityText).orElse(null);
        if (capability == null) {
            List<String> suggestions = BusinessDataCapability.suggestions(capabilityText);
            StringBuilder message = new StringBuilder("未知能力：").append(capabilityText.trim());
            if (!suggestions.isEmpty()) {
                message.append("。相近能力：").append(String.join("、", suggestions));
            }
            message.append("。合法能力名：")
                    .append(String.join("、", BusinessDataCapability.allCapabilityNames()));
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("valid_capabilities", BusinessDataCapability.allCapabilityNames());
            details.put("suggestions", suggestions);
            details.put("skill_docs", List.of("/sandbox/skills/stock-index-market/SKILL.md",
                    "/sandbox/skills/fund-share-adj/SKILL.md",
                    "/sandbox/skills/financial-reports/SKILL.md",
                    "/sandbox/skills/announcement-research-news/SKILL.md",
                    "/sandbox/skills/finance-methods/SKILL.md",
                    "/sandbox/skills/data-assets-transfer/SKILL.md"));
            return invalidShape(message.toString(), details);
        }
        if (!(paramsObj instanceof Map<?, ?> rawParams)) {
            return invalidShape("能力 " + capability.capability()
                            + " 的 params 必须是 JSON 对象；参数表见 " + capability.skillDocPath(),
                    Map.of("capability", capability.capability(), "skill_doc", capability.skillDocPath()));
        }
        Map<String, Object> params = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : rawParams.entrySet()) {
            if (entry.getKey() == null) {
                continue;
            }
            params.put(String.valueOf(entry.getKey()), entry.getValue());
        }
        List<String> unknown = new ArrayList<>();
        for (String key : params.keySet()) {
            if (capability.param(key).isEmpty()) {
                unknown.add(key);
            }
        }
        if (!unknown.isEmpty()) {
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("capability", capability.capability());
            details.put("unknown_params", unknown);
            details.put("allowed_params", capability.paramNames());
            details.put("skill_doc", capability.skillDocPath());
            return invalidShape("能力 " + capability.capability() + " 不支持参数："
                    + String.join("、", unknown) + "；允许的参数：" + capability.paramNames()
                    + "；详见 " + capability.skillDocPath(), details);
        }
        List<String> missing = new ArrayList<>();
        for (BusinessDataCapability.ParamSpec spec : capability.params()) {
            if (!spec.required()) {
                continue;
            }
            Object value = params.get(spec.name());
            if (value == null || (value instanceof String text && text.isBlank())) {
                missing.add(spec.name());
            }
        }
        if (!missing.isEmpty()) {
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("capability", capability.capability());
            details.put("missing_params", missing);
            details.put("skill_doc", capability.skillDocPath());
            return invalidShape("能力 " + capability.capability() + " 缺少必填参数："
                    + String.join("、", missing) + "；详见 " + capability.skillDocPath(), details);
        }
        for (BusinessDataCapability.ParamSpec spec : capability.params()) {
            Object value = params.get(spec.name());
            if (value == null) {
                continue;
            }
            if (spec.type() == BusinessDataCapability.ParamType.STRING && !(value instanceof String)) {
                Map<String, Object> details = new LinkedHashMap<>();
                details.put("capability", capability.capability());
                details.put("param", spec.name());
                details.put("expected_type", "string");
                return invalidShape("能力 " + capability.capability() + " 的参数 " + spec.name()
                        + " 必须是字符串；详见 " + capability.skillDocPath(), details);
            }
            if (spec.type() == BusinessDataCapability.ParamType.INTEGER && !isIntegerValue(value)) {
                Map<String, Object> details = new LinkedHashMap<>();
                details.put("capability", capability.capability());
                details.put("param", spec.name());
                details.put("expected_type", "integer");
                return invalidShape("能力 " + capability.capability() + " 的参数 " + spec.name()
                        + " 必须是整数；详见 " + capability.skillDocPath(), details);
            }
            if (spec.type() == BusinessDataCapability.ParamType.JSON
                    && !(value instanceof Map<?, ?> || value instanceof String)) {
                Map<String, Object> details = new LinkedHashMap<>();
                details.put("capability", capability.capability());
                details.put("param", spec.name());
                details.put("expected_type", "object");
                return invalidShape("能力 " + capability.capability() + " 的参数 " + spec.name()
                        + " 必须是 JSON 对象或对象字符串；详见 " + capability.skillDocPath(), details);
            }
        }
        if (!(outputFileNameObj instanceof String outputFileName) || outputFileName.isBlank()) {
            return invalidShape("outputFileName 不能为空，且必须是工作区内的相对文件名",
                    Map.of("capability", capability.capability()));
        }
        String fileNameError = validateOutputFileName(outputFileName);
        if (fileNameError != null) {
            return invalidShape(fileNameError, Map.of("capability", capability.capability(),
                    "outputFileName", outputFileName));
        }
        return new ShapeValidation(capability, params, outputFileName, null);
    }

    private ShapeValidation invalidShape(String message, Map<String, Object> details) {
        return new ShapeValidation(null, null, null, fail("INVALID_ARGUMENT", message, details,
                ToolFailureCategory.INVALID_ARGUMENT));
    }

    private boolean isIntegerValue(Object value) {
        if (value instanceof Integer || value instanceof Long || value instanceof Short || value instanceof Byte) {
            return true;
        }
        if (value instanceof BigInteger bigInteger) {
            return bigInteger.bitLength() <= 31;
        }
        if (value instanceof Number number) {
            double d = number.doubleValue();
            return d == Math.rint(d) && d >= Integer.MIN_VALUE && d <= Integer.MAX_VALUE;
        }
        if (value instanceof String text) {
            try {
                Integer.parseInt(text.trim());
                return true;
            } catch (NumberFormatException ignored) {
                return false;
            }
        }
        return false;
    }

    /** 输出文件名前置校验：与沙箱路径规则保持同一口径，最终仍由沙箱校验为准。 */
    private String validateOutputFileName(String rawName) {
        String name = rawName;
        if (name.length() > MAX_OUTPUT_FILE_NAME_LENGTH) {
            return "outputFileName 长度不能超过 " + MAX_OUTPUT_FILE_NAME_LENGTH + " 个字符";
        }
        if (name.indexOf('/') >= 0 || name.indexOf('\\') >= 0 || name.startsWith("/")) {
            return "outputFileName 只能是工作区内的文件名，不允许绝对路径或路径分隔符";
        }
        if (name.contains("..")) {
            return "outputFileName 不能包含上级路径跳转 ..";
        }
        String lower = name.toLowerCase(Locale.ROOT);
        if (lower.equals("tmp") || EXCLUDED_NAMES.contains(lower)
                || lower.startsWith(".env.") || lower.endsWith(".log")) {
            return "该名字在云端同步排除名单中，文件接口不允许创建：" + name;
        }
        for (String pattern : SENSITIVE_BASENAME_PATTERNS) {
            if (globMatch(lower, pattern)) {
                return "命中敏感文件名单：" + name;
            }
        }
        if (name.startsWith(".")) {
            return "不允许访问隐藏文件或目录：" + name;
        }
        for (int i = 0; i < name.length(); ) {
            int cp = name.codePointAt(i);
            boolean allowed = Character.isLetterOrDigit(cp) || cp == '.' || cp == '_' || cp == '-';
            if (!allowed) {
                return "outputFileName 只能包含中文、字母、数字与 ._-：" + name;
            }
            i += Character.charCount(cp);
        }
        return null;
    }

    private static boolean globMatch(String name, String pattern) {
        StringBuilder regex = new StringBuilder("^");
        for (int i = 0; i < pattern.length(); i++) {
            char ch = pattern.charAt(i);
            if (ch == '*') {
                regex.append(".*");
            } else if (ch == '.') {
                regex.append("\\.");
            } else {
                regex.append(ch);
            }
        }
        regex.append('$');
        return name.matches(regex.toString());
    }

    // ------------------------------------------------------------------
    // 权限与能力开关
    // ------------------------------------------------------------------

    private String checkRolePermission(Map<String, Object> rootExt, BusinessDataCapability capability) {
        String snapshotError = validateRoleSnapshot(rootExt);
        if (snapshotError != null) {
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("capability", capability.capability());
            details.put("original_tool", capability.originalTool());
            details.put("retryable", false);
            return fail(UserCapabilities.TOOL_PERMISSION_DENIED, snapshotError, details,
                    ToolFailureCategory.UNSUPPORTED);
        }
        boolean denied = parseDeniedTools(rootExt.get("denied_tools")).contains(capability.originalTool());
        int budget = RunCapabilitySnapshot.budgetFor(rootExt, capability.originalTool());
        if (denied || budget <= 0) {
            Map<String, Object> details = new LinkedHashMap<>();
            details.put("capability", capability.capability());
            details.put("original_tool", capability.originalTool());
            details.put("retryable", false);
            return fail(UserCapabilities.TOOL_PERMISSION_DENIED,
                    "当前账号的角色没有该能力权限：" + capability.capability()
                            + "（原工具 " + capability.originalTool() + " 未授权）",
                    details, ToolFailureCategory.UNSUPPORTED);
        }
        return null;
    }

    private String validateRoleSnapshot(Map<String, Object> rootExt) {
        if (rootExt == null) {
            return "运行权限快照缺少必要字段";
        }
        if (!rootExt.containsKey("denied_tools") || parseDeniedTools(rootExt.get("denied_tools")) == null) {
            return "运行权限快照缺少必要字段";
        }
        if (!rootExt.containsKey("tool_call_budgets")
                || !(rootExt.get("tool_call_budgets") instanceof Map<?, ?>)) {
            return "运行权限快照缺少必要字段";
        }
        return null;
    }

    private List<String> parseDeniedTools(Object raw) {
        if (!(raw instanceof Collection<?> collection)) {
            return null;
        }
        List<String> values = new ArrayList<>();
        for (Object item : collection) {
            if (!(item instanceof String text)) {
                return null;
            }
            values.add(text);
        }
        return values;
    }

    private String checkCapabilityGate(BusinessDataCapability capability) {
        if (capability.smartRetrievalGate()) {
            if (!AgentContext.isSmartRetrievalEnabled() || AgentContext.getRetrievalSources().isEmpty()) {
                Map<String, Object> details = new LinkedHashMap<>();
                details.put("capability", capability.capability());
                details.put("original_tool", capability.originalTool());
                details.put("retryable", false);
                return fail("CAPABILITY_DISABLED",
                        "smartRetrieval is disabled for this run or no retrieval sources are selected",
                        details, ToolFailureCategory.UNSUPPORTED);
            }
        }
        if (capability.adjFactorGate() && !isAdjFactorEnabled()) {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("ok", false);
            payload.put("tool", TOOL_NAME);
            payload.put("data", Map.of());
            Map<String, Object> error = new LinkedHashMap<>();
            error.put("code", "CAPABILITY_DISABLED");
            error.put("message", "ETF adj factor is disabled (adjFactorEnabled=false)");
            error.put("details", Map.of("adjFactorEnabled", false));
            error.put("category", ToolFailureCategory.UNSUPPORTED.name());
            payload.put("error", error);
            try {
                return objectMapper.writeValueAsString(payload);
            } catch (Exception serializeFailure) {
                return fail("CAPABILITY_DISABLED",
                        "ETF adj factor is disabled (adjFactorEnabled=false)",
                        Map.of("adjFactorEnabled", false), ToolFailureCategory.UNSUPPORTED);
            }
        }
        return null;
    }

    private boolean isAdjFactorEnabled() {
        if (localConfigLoader != null) {
            Boolean local = localConfigLoader.current()
                    .map(AgentLlmProperties::getRuntime)
                    .map(AgentLlmProperties.Runtime::getExecution)
                    .map(AgentLlmProperties.Execution::getAdjFactorEnabled)
                    .orElse(null);
            if (local != null) {
                return local;
            }
        }
        if (llmProperties != null && llmProperties.getRuntime() != null
                && llmProperties.getRuntime().getExecution() != null) {
            Boolean enabled = llmProperties.getRuntime().getExecution().getAdjFactorEnabled();
            if (enabled != null) {
                return enabled;
            }
        }
        return false;
    }

    // ------------------------------------------------------------------
    // 调用原工具
    // ------------------------------------------------------------------

    private String invokeOriginal(BusinessDataCapability capability, Map<String, Object> params) {
        return switch (capability) {
            case STOCK_INFO -> marketDataTools.getStockInfo(str(params, "tsCode"));
            case STOCK_DAILY -> marketDataTools.getStockDaily(
                    str(params, "tsCode"), str(params, "startDateStr"),
                    str(params, "endDateStr"), str(params, "includeColumns"));
            case STOCK_SW_INDUSTRY -> marketDataTools.getStockSwIndustryInfo(str(params, "tsCode"));
            case STOCK_SEARCH -> marketDataTools.searchStock(str(params, "keyword"));
            case INDEX_SEARCH -> AdvancedSearchRequest.isAdvancedMap(params)
                    ? marketDataTools.searchIndexAdvanced(params)
                    : marketDataTools.searchIndex(str(params, "keyword"), null, null);
            case INDEX_INFO -> marketDataTools.getIndexInfo(str(params, "tsCode"));
            case INDEX_DAILY -> marketDataTools.getIndexDaily(
                    str(params, "tsCode"), str(params, "startDateStr"),
                    str(params, "endDateStr"), str(params, "includeColumns"));
            case ASSET_SEARCH -> AdvancedSearchRequest.isAdvancedMap(params)
                    ? marketDataTools.searchAssetInfoAdvanced(params)
                    : marketDataTools.searchAssetInfo(
                            str(params, "query"), str(params, "assetTypes"),
                            defaultIfBlank(str(params, "marketScope"), "domestic"), null, null);
            case TRADING_DAYS_SUMMARY -> marketDataTools.getTradingDaysSummary(
                    str(params, "startDate"), str(params, "endDate"),
                    defaultIfBlank(str(params, "exchange"), "SSE"));
            case IS_TRADING_DAY -> marketDataTools.isTradingDay(
                    str(params, "date"), defaultIfBlank(str(params, "exchange"), "SSE"));
            case MARKET_DB_QUERY -> marketDbQueryTools.queryMarketDb(
                    str(params, "sql"), str(params, "product_tier"));

            case FUND_SEARCH -> marketDataTools.searchFund(str(params, "keyword"));
            case EXCHANGE_ASSET_DAILY -> invokeExchangeAssetDaily(params);
            case OFF_EXCHANGE_ASSET_DAILY -> marketDataTools.getOffExchangeAssetDaily(
                    str(params, "tsCode"), str(params, "startDate"),
                    str(params, "endDate"), str(params, "includeDataset"));
            case ETF_ADJ -> marketDataTools.getEtfAdj(
                    str(params, "tsCode"), str(params, "startDate"), str(params, "endDate"));
            case LISTED_ASSET_SHARE_SIZE -> marketDataTools.getListedAssetShareSize(
                    str(params, "tsCode"), str(params, "startDate"),
                    str(params, "endDate"), str(params, "exchange"));
            case SPECIAL_ASSET_DAILY -> marketDataTools.getSpecialAssetDaily(
                    str(params, "tsCode"), str(params, "assetType"),
                    str(params, "startDate"), str(params, "endDate"));

            case FINANCIAL_REPORT -> marketDataTools.getFinancialReport(
                    str(params, "tsCode"), str(params, "reportType"),
                    str(params, "startPeriod"), str(params, "endPeriod"));

            case ANNOUNCEMENT_RESEARCH_SEARCH -> ragTools.ragSearch(
                    str(params, "queryText"), str(params, "docType"), str(params, "tsCode"),
                    str(params, "indName"), intOrDefault(params, "topK", 5));
            case LOAD_DOCUMENT -> ragTools.loadDocument(str(params, "ossUrl"));
            case US_MARKET_NEWS -> searchTools.getUsMarketNews(
                    str(params, "tickers"), str(params, "tags"),
                    str(params, "startDate"), str(params, "endDate"), intOrNull(params, "limit"));

            case RESOLVE_FINANCE_METHODS -> financeMethodTools.resolveFinanceMethods(
                    str(params, "query"), str(params, "context"));
            case LOAD_TOOL_GUIDE -> loadToolGuideTool.loadToolGuide(str(params, "topic"));

            case LIST_MY_DATA -> listMyDataTool.listMyData(
                    str(params, "query_type"), str(params, "from_ts_code"), str(params, "grep"),
                    intOrNull(params, "file_offset"), intOrNull(params, "file_limit"),
                    intOrNull(params, "offset"), intOrNull(params, "limit"),
                    str(params, "related_dataset_ids"));
            case QUERY_DATASET -> datasetQueryTools.queryDataset(
                    str(params, "sql"), str(params, "dataset_ids"), str(params, "product_tier"));
            case PROMOTE_DATASET -> promoteDatasetTool.promoteDatasetToPlatform(
                    str(params, "dataset_id"), str(params, "name"), str(params, "description"));
        };
    }

    private String invokeExchangeAssetDaily(Map<String, Object> params) {
        String assetType = str(params, "assetType");
        String startDate = str(params, "startDate");
        String endDate = str(params, "endDate");
        String priceMode = defaultIfBlank(str(params, "priceMode"), "raw_ohlc");
        if (AdvancedSearchRequest.isAdvancedMap(params)) {
            return marketDataTools.getExchangeAssetDailyAdvanced(
                    params, assetType, startDate, endDate, priceMode);
        }
        return marketDataTools.getExchangeAssetDaily(
                str(params, "tsCode"), assetType, startDate, endDate, priceMode, null, null);
    }

    private static String str(Map<String, Object> params, String name) {
        Object value = params == null ? null : params.get(name);
        if (value == null) {
            return "";
        }
        return String.valueOf(value).trim();
    }

    private static String defaultIfBlank(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value;
    }

    private static Integer intOrNull(Map<String, Object> params, String name) {
        Object value = params == null ? null : params.get(name);
        if (value == null) {
            return null;
        }
        if (value instanceof Number number) {
            return number.intValue();
        }
        String text = String.valueOf(value).trim();
        if (text.isEmpty()) {
            return null;
        }
        return Integer.parseInt(text);
    }

    private static int intOrDefault(Map<String, Object> params, String name, int defaultValue) {
        Integer value = intOrNull(params, name);
        return value == null ? defaultValue : value;
    }

    // ------------------------------------------------------------------
    // 错误与配额释放
    // ------------------------------------------------------------------

    private String forwardBusinessError(JsonNode rootNode, BusinessDataCapability capability) {
        JsonNode errorNode = rootNode.path("error");
        String code = errorNode.path("code").asText("TOOL_ERROR");
        if (code.isBlank()) {
            code = "TOOL_ERROR";
        }
        String message = errorNode.path("message").asText("工具执行失败");
        Map<String, Object> details = nodeToMap(errorNode.path("details"));
        details.put("capability", capability.capability());
        ToolFailureCategory explicitCategory = parseCategory(errorNode.path("category").asText(null));
        return fail(code, message, details, explicitCategory);
    }

    private Map<String, Object> nodeToMap(JsonNode node) {
        Map<String, Object> map = new LinkedHashMap<>();
        if (node == null || !node.isObject()) {
            return map;
        }
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> converted = objectMapper.convertValue(node, LinkedHashMap.class);
            if (converted != null) {
                map.putAll(converted);
            }
        } catch (Exception ignored) {
            // 转换失败时保留空 details，不影响错误返回
        }
        return map;
    }

    private ToolFailureCategory parseCategory(String name) {
        if (name == null || name.isBlank()) {
            return null;
        }
        try {
            return ToolFailureCategory.valueOf(name.trim());
        } catch (IllegalArgumentException ignored) {
            return null;
        }
    }

    private ToolFailureCategory categoryForCode(String code) {
        if (code == null) {
            return null;
        }
        return switch (code) {
            case "RESULT_TOO_LARGE" -> ToolFailureCategory.RATE_LIMITED_OR_CAPACITY;
            case "WRITE_PERMISSION_DENIED", "READ_ONLY_SCENARIO_FORBIDDEN" -> ToolFailureCategory.UNSUPPORTED;
            default -> null;
        };
    }

    private boolean isUnexecutedCode(String code) {
        return code != null && ToolRouter.UNEXECUTED_RESULT_CODES.contains(code);
    }

    private void releaseSecondary(SecondaryQuota secondaryQuota, String rootRunId, int turnGeneration,
                                  String originalTool, String operationId) {
        if (secondaryQuota == null) {
            return;
        }
        try {
            secondaryQuota.release(rootRunId, turnGeneration, originalTool, operationId);
        } catch (RuntimeException failure) {
            log.warn("统一业务数据入口释放次级配额失败: tool={}, op={}, error={}",
                    originalTool, operationId, failure.getMessage());
        }
    }

    private String fail(String code, String message, Map<String, Object> details, ToolFailureCategory category) {
        return SandboxJobResponses.fail(objectMapper, TOOL_NAME, code, message,
                details == null ? Map.of() : details, category);
    }
}
