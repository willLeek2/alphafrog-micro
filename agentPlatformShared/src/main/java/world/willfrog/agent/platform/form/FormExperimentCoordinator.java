package world.willfrog.agent.platform.form;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import world.willfrog.agent.platform.config.AgentLlmProperties;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.agent.platform.experiment.AgentExperimentClient;
import world.willfrog.agent.platform.mapper.AgentRunMapper;
import world.willfrog.agent.platform.service.AgentLlmLocalConfigLoader;
import world.willfrog.alphafrogmicro.common.racing.RacingCallException;
import world.willfrog.racing.idl.EvaluationValue;
import world.willfrog.racing.idl.ValueSource;
import world.willfrog.racing.idl.ValueSourceKind;

/**
 * 根运行创建时的形态冻结（方案 1.4 步骤 1 与步骤 4）。
 *
 * <p>职责边界：本组件只读取根运行、调用 Racing 取值、计算冻结记录与待追加事件；不依赖
 * {@code AgentRunEventService}、不写运行事件、不关闭运行。事件由 {@code AgentRunEventService.createRun}
 * 统一用幂等写入追加；冻结记录由创建主流程用专属语句 {@code confirmFormExperiment} 写入。业务拒绝时
 * 抛 {@link FormExperimentException}，其中「可上报」的两类拒绝挂上 {@link FreezeOutcome} 供失败收尾
 * 第 3 段同步上报一次；Racing 明确拒绝类分支不挂该字段。</p>
 */
@Component
public class FormExperimentCoordinator {

    private static final Logger log = LoggerFactory.getLogger(FormExperimentCoordinator.class);

    public static final String EVENT_FORM_FALLBACK = "FORM_EXPERIMENT_FALLBACK";
    public static final String EVENT_EVALUATE_FAILED = "FORM_EXPERIMENT_EVALUATE_FAILED";
    public static final String EVENT_EVALUATE_UNCONFIRMED = "FORM_EXPERIMENT_EVALUATE_UNCONFIRMED";

    /** 四句固定差异原因（方案 3.6）；其中两句同时用作 fallback_reason。 */
    public static final String FALLBACK_REASON_INVALID_CANDIDATE = "候选方案值非法，回退旧形态";
    public static final String FALLBACK_REASON_UNCONFIRMED = "评估结果未确认，先按旧形态执行";
    public static final String FALLBACK_REASON_PINNED_INVALID = "指定候选方案值非法，创建被拒绝";
    public static final String FALLBACK_REASON_PINNED_CONFLICT = "指定候选与既有分配冲突，创建被拒绝";
    public static final String FALLBACK_REASON_EVALUATE_UNAVAILABLE = "评估不可用，回退旧形态";

    /** 使用上报差异说明的固定安全默认原因。 */
    public static final String SAFETY_DEFAULT_REASON = "候选方案不可用，按安全默认（旧形态）执行";

    public static final String FORM_CANDIDATE_INVALID = "FORM_CANDIDATE_INVALID";
    public static final String PINNED_CANDIDATE_CONFLICT = "PINNED_CANDIDATE_CONFLICT";

    /** 未受理创建被关闭时 last_error 的固定前缀（幂等判据只认这个前缀）。 */
    public static final String UNACCEPTED_CREATE_CLOSED_PREFIX = "unaccepted_create_closed:";

    public static final String SKIPPED_NO_EXPERIMENT = "no_experiment";
    public static final String SKIPPED_NO_ASSIGNMENT = "no_assignment";
    public static final String SKIPPED_DEBUG_OVERRIDE = "debug_override";
    public static final String SKIPPED_EVALUATE_UNAVAILABLE = "evaluate_unavailable";
    public static final String SKIPPED_SCENARIO_FIXED_LEGACY = "scenario_fixed_legacy";
    public static final String SCENARIO_PORTFOLIO_RULE_BACKTEST = "portfolio_rule_backtest";

    private static final int MAX_EVALUATE_ATTEMPTS = 3;

    private final AgentRunMapper runMapper;
    private final AgentExperimentClient experimentClient;
    private final AgentLlmLocalConfigLoader llmLocalConfigLoader;
    private final ObjectMapper objectMapper;

    /** 热配置不可读时的静态兜底；读取优先级与 resolvePromptSetExperimentId 一致。 */
    @Value("${agent.llm.architecture-experiment-id:}")
    private String architectureExperimentIdFallback = "";

    /** 重试前的短退避（毫秒），测试可调小或调成 0。 */
    private long retryBackoffMillis = 50L;

    public FormExperimentCoordinator(AgentRunMapper runMapper,
                                     AgentExperimentClient experimentClient,
                                     AgentLlmLocalConfigLoader llmLocalConfigLoader,
                                     ObjectMapper objectMapper) {
        this.runMapper = runMapper;
        this.experimentClient = experimentClient;
        this.llmLocalConfigLoader = llmLocalConfigLoader;
        this.objectMapper = objectMapper;
    }

    void setRetryBackoffMillis(long retryBackoffMillis) {
        this.retryBackoffMillis = retryBackoffMillis;
    }

    void setArchitectureExperimentIdFallback(String architectureExperimentIdFallback) {
        this.architectureExperimentIdFallback = architectureExperimentIdFallback == null ? "" : architectureExperimentIdFallback;
    }

    /** 当前生效的形态实验编号：热配置优先，其次静态配置，空白视为旧形态。 */
    public String resolveArchitectureExperimentId() {
        String configured = Optional.ofNullable(llmLocalConfigLoader == null ? null : llmLocalConfigLoader.current())
                .flatMap(value -> value)
                .map(AgentLlmProperties::getArchitectureExperimentId)
                .orElse(architectureExperimentIdFallback);
        return configured == null ? "" : configured.trim();
    }

    /**
     * 步骤 1：插入之前的纯本地参数校验，不写任何库。
     *
     * <p>三个调试参数出现时只能取两种合法组合：只有 {@code architectureOverride}，或
     * {@code architectureExperimentId} 与 {@code pinnedCandidateId} 同时出现；其余组合抛中文参数错误。
     * 给出覆盖值时用共享校验函数校验三元组。</p>
     */
    public static void validateCreateParams(String contextJson, ObjectMapper objectMapper) {
        FormDebugParams.Params params = FormDebugParams.extract(parseContextMap(contextJson, objectMapper));
        if (params.overridePresent()) {
            if (params.experimentIdPresent() || params.pinnedPresent()) {
                throw new IllegalArgumentException(
                        "架构调试参数组合无效：architectureOverride 不能与 architectureExperimentId、pinnedCandidateId 同时使用");
            }
            validateOverrideValue(params.overrideValue(), objectMapper);
            return;
        }
        if (params.experimentIdPresent() != params.pinnedPresent()) {
            throw new IllegalArgumentException(
                    "离线指定候选需要同时提供 architectureExperimentId 与 pinnedCandidateId");
        }
    }

    /**
     * 步骤 4：冻结根运行的形态。
     *
     * @return 冻结记录 + 三个可空参数 + 待追加事件
     * @throws FormExperimentException 业务拒绝（指定候选值非法、指定候选冲突、Racing 明确拒绝）
     */
    public FreezeOutcome freezeForm(String runId, String userId) {
        AgentRun run = runMapper.findByIdAndUser(runId, userId);
        if (run == null) {
            throw new FormExperimentException("RUN_NOT_FOUND", "运行不存在，无法冻结形态");
        }
        JsonNode ext = parseExt(run.getExt());
        Map<String, Object> snapshot = extToMap(ext);
        FormDebugParams.Params params;
        try {
            params = FormDebugParams.extract(parseContextMap(contextJsonOf(ext), objectMapper));
        } catch (IllegalArgumentException invalid) {
            throw new FormExperimentException("INVALID_ARGUMENT", invalid.getMessage());
        }
        if (params.overridePresent()) {
            return freezeDebugOverride(runId, ext, snapshot, params);
        }
        if (isPortfolioRuleBacktest(ext)) {
            return freezeBacktestScene(snapshot);
        }
        if (params.experimentIdPresent() && params.pinnedPresent()) {
            return freezePinned(runId, userId, ext, snapshot, params);
        }
        return freezeOrdinary(runId, userId, ext, snapshot);
    }

    // ------------------------------------------------------------------
    // 分支 a：管理员本地调试覆盖
    // ------------------------------------------------------------------

    private FreezeOutcome freezeDebugOverride(String runId, JsonNode ext, Map<String, Object> snapshot,
                                              FormDebugParams.Params params) {
        FormArchitectureValidator.ValidationResult validation =
                FormArchitectureValidator.validateNode(overrideNode(params.overrideValue(), objectMapper));
        if (!validation.valid()) {
            throw new FormExperimentException("INVALID_ARGUMENT", "架构调试覆盖取值非法：" + validation.reason());
        }
        FormArchitecture architecture = validation.architecture();
        FormExperimentRecord record = new FormExperimentRecord();
        record.sourceKind = FormExperimentRecord.SOURCE_DEBUG_OVERRIDE;
        record.debugOverride = true;
        record.usageStatus = FormExperimentRecord.USAGE_SKIPPED;
        record.skippedReason = SKIPPED_DEBUG_OVERRIDE;
        return buildOutcome(architecture, record, List.of(), snapshot);
    }

    // ------------------------------------------------------------------
    // 分支 b：离线指定候选
    // ------------------------------------------------------------------

    private FreezeOutcome freezePinned(String runId, String userId, JsonNode ext, Map<String, Object> snapshot,
                                       FormDebugParams.Params params) {
        String experimentId = params.experimentId();
        String pinned = params.pinnedCandidateId();
        EvaluationValue value = null;
        for (int attempt = 0; attempt < MAX_EVALUATE_ATTEMPTS && value == null; attempt++) {
            try {
                value = experimentClient.evaluate(runId, experimentId, legacyJson(), ordinaryDefaultSourceJson(), pinned);
            } catch (RacingCallException failure) {
                if (!isRetryable(failure)) {
                    if ("CONFLICT".equals(failureCode(failure))) {
                        return rejectPinnedConflict(runId, userId, ext, snapshot, experimentId, pinned);
                    }
                    log.warn("[FormExperimentCoordinator] 离线指定候选被 Racing 拒绝: runId={}, experimentId={}, code={}, message={}",
                            runId, experimentId, failureCode(failure), failure.error().getMessage());
                    throw new FormExperimentException(failureCode(failure), rejectionMessage(failure));
                }
                if (attempt < MAX_EVALUATE_ATTEMPTS - 1) {
                    backoff(attempt);
                }
            } catch (RuntimeException transportFailure) {
                // 传输没有给出业务结论：同一根、同一实验编号、同一个指定候选重试。
                log.warn("[FormExperimentCoordinator] 离线指定候选评估无结论，准备重试: runId={}, experimentId={}, attempt={}, error={}",
                        runId, experimentId, attempt + 1, transportFailure.getMessage());
                if (attempt < MAX_EVALUATE_ATTEMPTS - 1) {
                    backoff(attempt);
                }
            }
        }
        if (value == null) {
            log.warn("[FormExperimentCoordinator] 离线指定候选评估重试后仍未确认，先按旧形态执行: runId={}, experimentId={}, pinnedCandidateId={}",
                    runId, experimentId, pinned);
            return freezeEvaluationUnconfirmed(runId, experimentId, pinned, snapshot);
        }
        ValueSource source = value.getSource();
        FormArchitectureValidator.ValidationResult validation = FormArchitectureValidator.validate(value.getValueJson());
        if (!validation.valid()) {
            FormExperimentRecord record = new FormExperimentRecord();
            record.experimentId = experimentId;
            record.sourceKind = FormExperimentRecord.SOURCE_EXPERIMENT;
            record.assignmentId = value.getAssignmentId();
            record.candidateId = source.hasCandidateId() ? source.getCandidateId() : "";
            record.configurationVersion = source.hasConfigurationVersion() ? source.getConfigurationVersion() : 0L;
            record.valueJson = value.getValueJson();
            record.pinnedCandidateId = pinned;
            record.fallback = true;
            record.fallbackReason = FALLBACK_REASON_PINNED_INVALID;
            applyUsageStatusAndIds(runId, record);
            FreezeOutcome outcome = buildOutcome(FormArchitecture.legacy(), record, List.of(), snapshot);
            log.warn("[FormExperimentCoordinator] 指定候选方案值非法，拒绝创建: runId={}, experimentId={}, reason={}",
                    runId, experimentId, validation.reason());
            writeEarlyConfirm(runId, userId, ext, outcome);
            throw new FormExperimentException(FORM_CANDIDATE_INVALID,
                    "指定候选方案值非法，创建被拒绝：" + validation.reason(), outcome);
        }
        FormArchitecture architecture = validation.architecture();
        FormExperimentRecord record = new FormExperimentRecord();
        record.experimentId = experimentId;
        record.sourceKind = FormExperimentRecord.SOURCE_EXPERIMENT;
        record.assignmentId = value.getAssignmentId();
        record.candidateId = candidateIdOf(source);
        record.configurationVersion = configurationVersionOf(source);
        record.valueJson = value.getValueJson();
        record.pinnedCandidateId = pinned;
        applyUsageStatusAndIds(runId, record);
        return buildOutcome(architecture, record, List.of(), snapshot);
    }

    /** Racing 返回 CONFLICT：读回既有分配写冻结记录并同步上报，再拒绝创建。 */
    private FreezeOutcome rejectPinnedConflict(String runId, String userId, JsonNode ext,
                                               Map<String, Object> snapshot, String experimentId, String pinned) {
        EvaluationValue readback;
        try {
            readback = experimentClient.evaluate(runId, experimentId, legacyJson(), ordinaryDefaultSourceJson());
        } catch (RuntimeException readFailure) {
            log.warn("[FormExperimentCoordinator] 指定候选冲突后读回既有分配失败，不写冻结记录直接关闭: runId={}, experimentId={}, error={}",
                    runId, experimentId, readFailure.getMessage());
            throw new FormExperimentException(PINNED_CANDIDATE_CONFLICT, "该运行已分配到其他候选方案，与指定的候选冲突");
        }
        ValueSource source = readback.getSource();
        FormExperimentRecord record = new FormExperimentRecord();
        record.experimentId = experimentId;
        record.sourceKind = source.getKind().name();
        record.assignmentId = readback.getAssignmentId();
        record.candidateId = candidateIdOf(source);
        record.configurationVersion = configurationVersionOf(source);
        record.valueJson = readback.getValueJson();
        record.pinnedCandidateId = pinned;
        record.fallback = true;
        record.fallbackReason = FALLBACK_REASON_PINNED_CONFLICT;
        applyUsageStatusAndIds(runId, record);
        FreezeOutcome outcome = buildOutcome(FormArchitecture.legacy(), record, List.of(), snapshot);
        log.warn("[FormExperimentCoordinator] 指定候选与既有分配冲突，拒绝创建: runId={}, experimentId={}, assignmentId={}",
                runId, experimentId, readback.getAssignmentId());
        writeEarlyConfirm(runId, userId, ext, outcome);
        throw new FormExperimentException(PINNED_CANDIDATE_CONFLICT, "该运行已分配到其他候选方案，与指定的候选冲突", outcome);
    }

    // ------------------------------------------------------------------
    // 分支 c：普通路径（热配置实验编号）
    // ------------------------------------------------------------------

    private FreezeOutcome freezeOrdinary(String runId, String userId, JsonNode ext, Map<String, Object> snapshot) {
        String experimentId = resolveArchitectureExperimentId();
        if (experimentId.isBlank()) {
            FormExperimentRecord record = new FormExperimentRecord();
            record.sourceKind = FormExperimentRecord.SOURCE_HOT_DEFAULT;
            record.usageStatus = FormExperimentRecord.USAGE_SKIPPED;
            record.skippedReason = SKIPPED_NO_EXPERIMENT;
            return buildOutcome(FormArchitecture.legacy(), record, List.of(), snapshot);
        }
        EvaluationValue value = null;
        for (int attempt = 0; attempt < MAX_EVALUATE_ATTEMPTS && value == null; attempt++) {
            try {
                value = experimentClient.evaluate(runId, experimentId, legacyJson(), ordinaryDefaultSourceJson());
            } catch (RacingCallException failure) {
                if (!isRetryable(failure)) {
                    return fallbackEvaluateUnavailable(runId, experimentId, snapshot, failure);
                }
                log.warn("[FormExperimentCoordinator] 形态实验评估无结论，准备重试: runId={}, experimentId={}, attempt={}, code={}",
                        runId, experimentId, attempt + 1, failureCode(failure));
                if (attempt < MAX_EVALUATE_ATTEMPTS - 1) {
                    backoff(attempt);
                }
            } catch (RuntimeException transportFailure) {
                log.warn("[FormExperimentCoordinator] 形态实验评估无结论，准备重试: runId={}, experimentId={}, attempt={}, error={}",
                        runId, experimentId, attempt + 1, transportFailure.getMessage());
                if (attempt < MAX_EVALUATE_ATTEMPTS - 1) {
                    backoff(attempt);
                }
            }
        }
        if (value == null) {
            log.warn("[FormExperimentCoordinator] 形态实验评估重试后仍未确认，先按旧形态执行: runId={}, experimentId={}",
                    runId, experimentId);
            return freezeEvaluationUnconfirmed(runId, experimentId, "", snapshot);
        }
        ValueSource source = value.getSource();
        FormArchitectureValidator.ValidationResult validation = FormArchitectureValidator.validate(value.getValueJson());
        if (validation.valid()) {
            FormArchitecture architecture = validation.architecture();
            FormExperimentRecord record = new FormExperimentRecord();
            record.experimentId = experimentId;
            record.sourceKind = source.getKind().name();
            record.assignmentId = value.getAssignmentId();
            record.candidateId = candidateIdOf(source);
            record.configurationVersion = configurationVersionOf(source);
            record.valueJson = value.getValueJson();
            applyUsageStatusAndIds(runId, record);
            return buildOutcome(architecture, record, List.of(), snapshot);
        }
        // 候选值非法：回退旧形态并追加 FORM_EXPERIMENT_FALLBACK 事件。
        FormExperimentRecord record = new FormExperimentRecord();
        record.experimentId = experimentId;
        record.sourceKind = source.getKind().name();
        record.assignmentId = value.getAssignmentId();
        record.candidateId = candidateIdOf(source);
        record.configurationVersion = configurationVersionOf(source);
        record.valueJson = value.getValueJson();
        record.fallback = true;
        record.fallbackReason = FALLBACK_REASON_INVALID_CANDIDATE;
        applyUsageStatusAndIds(runId, record);
        Map<String, Object> payload = eventPayload(runId, experimentId);
        payload.put("reason", FALLBACK_REASON_INVALID_CANDIDATE);
        payload.put("source_kind", record.sourceKind);
        payload.put("assignment_id", nvl(record.assignmentId));
        payload.put("candidate_id", nvl(record.candidateId));
        payload.put("value_json", nvl(record.valueJson));
        payload.put("applied", FormArchitecture.legacy().toJson());
        log.warn("[FormExperimentCoordinator] 形态实验候选值非法，回退旧形态: runId={}, experimentId={}, reason={}",
                runId, experimentId, validation.reason());
        return buildOutcome(FormArchitecture.legacy(), record,
                List.of(PendingRunEvent.of(runId, EVENT_FORM_FALLBACK, payload)), snapshot);
    }

    /** Racing 明确答复无分配（或业务错误）：回退旧形态，不参与上报（assignment_id 为空 → SKIPPED）。 */
    private FreezeOutcome fallbackEvaluateUnavailable(String runId, String experimentId,
                                                      Map<String, Object> snapshot, RacingCallException failure) {
        FormExperimentRecord record = new FormExperimentRecord();
        record.experimentId = experimentId;
        record.sourceKind = FormExperimentRecord.SOURCE_HOT_DEFAULT;
        record.fallback = true;
        record.fallbackReason = FALLBACK_REASON_EVALUATE_UNAVAILABLE;
        record.usageStatus = FormExperimentRecord.USAGE_SKIPPED;
        record.skippedReason = SKIPPED_EVALUATE_UNAVAILABLE;
        computeUsageIds(runId, record);
        Map<String, Object> payload = eventPayload(runId, experimentId);
        payload.put("code", failureCode(failure));
        payload.put("message", failure.error().getMessage());
        log.warn("[FormExperimentCoordinator] 形态实验评估不可用，回退旧形态: runId={}, experimentId={}, code={}, message={}",
                runId, experimentId, failureCode(failure), failure.error().getMessage());
        return buildOutcome(FormArchitecture.legacy(), record,
                List.of(PendingRunEvent.of(runId, EVENT_EVALUATE_FAILED, payload)), snapshot);
    }

    /** 评估结果未确认：冻结 EVALUATION_UNCONFIRMED，先按旧形态执行，交补偿任务收口。 */
    private FreezeOutcome freezeEvaluationUnconfirmed(String runId, String experimentId, String pinned,
                                                      Map<String, Object> snapshot) {
        FormExperimentRecord record = new FormExperimentRecord();
        record.experimentId = experimentId;
        record.sourceKind = FormExperimentRecord.SOURCE_EVALUATION_UNCONFIRMED;
        record.pinnedCandidateId = pinned == null ? "" : pinned;
        record.evaluationUnconfirmed = true;
        record.fallback = true;
        record.fallbackReason = FALLBACK_REASON_UNCONFIRMED;
        record.usageStatus = FormExperimentRecord.USAGE_UNCONFIRMED;
        record.usageFirstAttemptAt = OffsetDateTime.now(ZoneOffset.UTC).toString();
        computeUsageIds(runId, record);
        Map<String, Object> payload = eventPayload(runId, experimentId);
        payload.put("reason", FALLBACK_REASON_UNCONFIRMED);
        payload.put("pinned_candidate_id", nvl(record.pinnedCandidateId));
        return buildOutcome(FormArchitecture.legacy(), record,
                List.of(PendingRunEvent.of(runId, EVENT_EVALUATE_UNCONFIRMED, payload)), snapshot);
    }

    // ------------------------------------------------------------------
    // 公共辅助
    // ------------------------------------------------------------------

    private FreezeOutcome buildOutcome(FormArchitecture applied, FormExperimentRecord record,
                                       List<PendingRunEvent> pendingEvents, Map<String, Object> snapshot) {
        record.schemaVersion = FormExperimentRecord.SCHEMA_VERSION;
        record.applied = applied;
        record.appliedJson = applied.toJson();
        record.toolProfileId = applied.toolProfileId();
        String promptBusinessName = null;
        if (applied.promptBusinessName() != null
                && !applied.promptBusinessName().isBlank()
                && !FormArchitecture.DEFAULT_PROMPT_BUSINESS_NAME.equals(applied.promptBusinessName())) {
            promptBusinessName = applied.promptBusinessName();
        }
        String debugOverrideJson = record.debugOverride ? "\"true\"" : null;
        String allowedToolsJson = null;
        if (FormArchitecture.MODE_SKILL_ON_DEMAND.equals(applied.mode())) {
            List<String> tools = FormToolPolicy.intersectAllowedTools(applied.mode(), snapshot);
            try {
                allowedToolsJson = objectMapper.writeValueAsString(tools == null ? List.of() : tools);
            } catch (Exception failure) {
                throw new IllegalStateException("允许工具清单无法序列化", failure);
            }
        }
        return new FreezeOutcome(record, promptBusinessName, debugOverrideJson, allowedToolsJson,
                pendingEvents == null ? List.of() : pendingEvents);
    }

    private void applyUsageStatusAndIds(String runId, FormExperimentRecord record) {
        if (record.assignmentId != null && !record.assignmentId.isBlank()) {
            record.usageStatus = FormExperimentRecord.USAGE_PENDING;
            record.skippedReason = "";
        } else {
            record.usageStatus = FormExperimentRecord.USAGE_SKIPPED;
            record.skippedReason = SKIPPED_NO_ASSIGNMENT;
        }
        computeUsageIds(runId, record);
    }

    private static void computeUsageIds(String runId, FormExperimentRecord record) {
        if (record.experimentId == null || record.experimentId.isBlank()) {
            record.usageAttemptId = "";
            record.usageCallId = "";
            return;
        }
        record.usageAttemptId = UUID.nameUUIDFromBytes(
                ("alphafrog-form-usage:" + runId + ":" + record.experimentId).getBytes(StandardCharsets.UTF_8)).toString();
        record.usageCallId = "form-usage:" + runId + ":" + record.experimentId;
    }

    /**
     * 提前写入冻结记录（只用于拒绝创建前写冻结记录、让关闭后能同步上报）。
     *
     * <p>受影响行数为 0 也算写失败：重试一次，仍失败返回 false 并记录告警，由调用方按
     * 「业务异常携带 FreezeOutcome 走内存重载尽量上报」处理。</p>
     */
    private boolean writeEarlyConfirm(String runId, String userId, JsonNode ext, FreezeOutcome outcome) {
        boolean written = confirmFormExperiment(runId, userId, ext, outcome);
        if (!written) {
            log.warn("[FormExperimentCoordinator] 提前写入冻结记录失败，将走内存重载同步上报: runId={}", runId);
        }
        return written;
    }

    /** 用专属语句 confirmFormExperiment 写入冻结记录（绑定取自 ext.experiment_context）；失败重试一次。 */
    public boolean confirmFormExperiment(String runId, String userId, JsonNode ext, FreezeOutcome outcome) {
        return confirmFormExperiment(runId, userId, bindingJsonOf(ext), outcome);
    }

    /** 用专属语句 confirmFormExperiment 写入冻结记录；绑定 JSON 由调用方给出，任何失败重试一次。 */
    public boolean confirmFormExperiment(String runId, String userId, String bindingJson, FreezeOutcome outcome) {
        if (bindingJson == null || bindingJson.isBlank()) {
            log.warn("[FormExperimentCoordinator] 根运行缺少 experiment_context，无法写入冻结记录: runId={}", runId);
            return false;
        }
        String formExperimentJson;
        try {
            formExperimentJson = objectMapper.writeValueAsString(outcome.formExperiment().toMap());
        } catch (Exception failure) {
            log.error("[FormExperimentCoordinator] 冻结记录无法序列化: runId={}", runId, failure);
            return false;
        }
        for (int attempt = 0; attempt < 2; attempt++) {
            try {
                int rows = runMapper.confirmFormExperiment(runId, userId, bindingJson, formExperimentJson,
                        blankToNull(outcome.promptBusinessNameParam()),
                        blankToNull(outcome.debugOverrideJsonParam()),
                        blankToNull(outcome.allowedToolsJson()));
                if (rows > 0) {
                    return true;
                }
                log.warn("[FormExperimentCoordinator] confirmFormExperiment 受影响 0 行: runId={}, attempt={}",
                        runId, attempt + 1);
            } catch (RuntimeException failure) {
                log.warn("[FormExperimentCoordinator] confirmFormExperiment 写入异常: runId={}, attempt={}, error={}",
                        runId, attempt + 1, failure.getMessage());
            }
        }
        return false;
    }

    private String bindingJsonOf(JsonNode ext) {
        JsonNode binding = ext == null ? null : ext.get("experiment_context");
        if (binding == null || binding.isNull()) {
            return null;
        }
        return binding.toString();
    }

    private String contextJsonOf(JsonNode ext) {
        JsonNode context = ext == null ? null : ext.get("context_json");
        if (context == null || context.isNull()) {
            return "";
        }
        return context.isTextual() ? context.textValue() : context.toString();
    }

    private JsonNode parseExt(String extJson) {
        try {
            return RootFormLock.parseExtNode(objectMapper, extJson);
        } catch (IllegalArgumentException failure) {
            throw new FormExperimentException("INVALID_ARGUMENT", "根运行扩展信息无法读取");
        }
    }

    private Map<String, Object> extToMap(JsonNode ext) {
        try {
            Map<String, Object> map = objectMapper.convertValue(ext, new TypeReference<Map<String, Object>>() { });
            return map == null ? Map.of() : map;
        } catch (Exception failure) {
            return Map.of();
        }
    }

    private static Map<String, Object> eventPayload(String runId, String experimentId) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("run_id", runId);
        payload.put("experiment_id", experimentId);
        return payload;
    }

    private boolean isPortfolioRuleBacktest(JsonNode ext) {
        Map<String, Object> context = parseContextMap(contextJsonOf(ext), objectMapper);
        Object scenario = context.get("scenario");
        return scenario != null && SCENARIO_PORTFOLIO_RULE_BACKTEST.equals(String.valueOf(scenario));
    }

    private FreezeOutcome freezeBacktestScene(Map<String, Object> snapshot) {
        FormExperimentRecord record = new FormExperimentRecord();
        record.sourceKind = FormExperimentRecord.SOURCE_HOT_DEFAULT;
        record.usageStatus = FormExperimentRecord.USAGE_SKIPPED;
        record.skippedReason = SKIPPED_SCENARIO_FIXED_LEGACY;
        return buildOutcome(FormArchitecture.legacy(), record, List.of(), snapshot);
    }

    static Map<String, Object> parseContextMap(String contextJson, ObjectMapper objectMapper) {
        if (contextJson == null || contextJson.isBlank()) {
            return Map.of();
        }
        try {
            JsonNode node = objectMapper.readTree(contextJson);
            if (node == null || !node.isObject()) {
                return Map.of();
            }
            Map<String, Object> map = objectMapper.convertValue(node, new TypeReference<Map<String, Object>>() { });
            return map == null ? Map.of() : map;
        } catch (Exception ignored) {
            return Map.of();
        }
    }

    /** 把调试覆盖值（Map 或 JSON 文本）转成校验用的 JsonNode。 */
    static JsonNode overrideNode(Object overrideValue, ObjectMapper objectMapper) {
        if (overrideValue == null) {
            return null;
        }
        if (overrideValue instanceof String text) {
            try {
                return objectMapper.readTree(text);
            } catch (Exception failure) {
                return null;
            }
        }
        return objectMapper.valueToTree(overrideValue);
    }

    private static void validateOverrideValue(Object overrideValue, ObjectMapper objectMapper) {
        FormArchitectureValidator.ValidationResult validation =
                FormArchitectureValidator.validateNode(overrideNode(overrideValue, objectMapper));
        if (!validation.valid()) {
            throw new IllegalArgumentException("架构调试覆盖取值非法：" + validation.reason());
        }
    }

    private static String legacyJson() {
        return FormArchitecture.legacy().toJson();
    }

    /** 普通默认来源 JSON：说明安全默认（旧形态）三元组来自业务默认。 */
    static String ordinaryDefaultSourceJson() {
        return "{\"business_position\":\"form_experiment.architecture\",\"source\":\"legacy_default\","
                + "\"source_revision\":\"v1.8\",\"ordinary_value\":" + FormArchitecture.legacy().toJson() + "}";
    }

    private static String candidateIdOf(ValueSource source) {
        return source.hasCandidateId() ? source.getCandidateId() : "";
    }

    private static long configurationVersionOf(ValueSource source) {
        return source.hasConfigurationVersion() ? source.getConfigurationVersion() : 0L;
    }

    private static boolean isRetryable(RacingCallException failure) {
        String code = failureCode(failure);
        return "PERSISTENCE_UNCONFIRMED".equals(code)
                || "UNAVAILABLE".equals(code)
                || "DEADLINE_EXCEEDED".equals(code);
    }

    private static String failureCode(RacingCallException failure) {
        return failure.error() == null ? "" : failure.error().getCode();
    }

    private static String rejectionMessage(RacingCallException failure) {
        String message = failure.error() == null ? "" : failure.error().getMessage();
        if (message != null && !message.isBlank()) {
            return message;
        }
        return switch (failureCode(failure)) {
            case "PINNED_CANDIDATE_NOT_ALLOWED" -> "当前调用身份未获准指定候选方案";
            case "PINNED_CANDIDATE_NOT_ELIGIBLE" -> "当前环境不允许写入新分配";
            case "NOT_FOUND" -> "实验不存在或已经删除，不能建立新分配";
            case "INVALID_ARGUMENT" -> "指定的候选方案不存在或候选值为空";
            default -> "指定候选方案被实验平台拒绝：" + failureCode(failure);
        };
    }

    private void backoff(int attempt) {
        long millis = retryBackoffMillis * (attempt + 1);
        if (millis <= 0) {
            return;
        }
        try {
            Thread.sleep(millis);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private static String blankToNull(String value) {
        return value == null || value.isBlank() ? null : value;
    }

    private static String nvl(String value) {
        return value == null ? "" : value;
    }

    /** 当前形态实验编号对应记录是否属于技能形态等判断的辅助入口（供测试与调用方读取）。 */
    public static boolean isSkillArchitecture(FormArchitecture architecture) {
        return architecture != null && architecture.skillMode();
    }

    /** 枚举值来源判断：是否为普通默认来源（用于测试）。 */
    public static boolean isOrdinaryDefault(ValueSource source) {
        return source != null && source.getKind() == ValueSourceKind.ORDINARY_DEFAULT;
    }
}
