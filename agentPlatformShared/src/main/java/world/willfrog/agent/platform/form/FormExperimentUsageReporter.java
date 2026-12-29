package world.willfrog.agent.platform.form;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import java.time.Clock;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.context.event.EventListener;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.agent.platform.entity.AgentRunEvent;
import world.willfrog.agent.platform.event.AgentRunFinalizedEvent;
import world.willfrog.agent.platform.mapper.AgentRunEventMapper;
import world.willfrog.agent.platform.mapper.AgentRunMapper;
import world.willfrog.agent.platform.model.AgentRunStatus;
import world.willfrog.alphafrogmicro.common.racing.RacingCallException;
import world.willfrog.alphafrogmicro.common.racing.RacingExperimentClient;
import world.willfrog.agent.platform.experiment.AgentExperimentClient;
import world.willfrog.racing.idl.EvaluationValue;
import world.willfrog.racing.idl.ExperimentUsageReceipt;
import world.willfrog.racing.idl.RecordExperimentUsageRequest;
import world.willfrog.racing.idl.ValueSource;

/**
 * 顶层主运行结束后的幂等使用上报（方案 3.6）。
 *
 * <p>入口有四类：终态事件异步触发、创建失败关闭路径同步触发、内存重载（冻结记录未能写库时）、
 * 周期补偿任务（每 2 分钟一批、每批最多 20 条、7 天窗口）。所有入口最终走同一套判断：
 * 根运行过滤 → 跳过条件 → 入口第一步固化首次尝试时间 → 评估未确认时补偿重评 → 上报内容冻结 →
 * 语义比较采用值与分配值 → 单次最多 3 次尝试上报 → 写回 RECORDED / UNCONFIRMED。</p>
 *
 * <p>本类不依赖 {@code AgentRunEventService}：事件读取直接走 {@code AgentRunEventMapper}，
 * 运行与冻结记录读写走 {@code AgentRunMapper}，Racing 调用走 {@code AgentExperimentClient}。</p>
 */
@Component
public class FormExperimentUsageReporter {

    private static final Logger log = LoggerFactory.getLogger(FormExperimentUsageReporter.class);

    public static final String EVENT_SKILL_DOCUMENT_READ = "SKILL_DOCUMENT_READ";
    public static final String EVENT_TOOL_CALL_FINISHED = "TOOL_CALL_FINISHED";
    /** 评估未确认期间按旧形态执行时的固定差异原因（方案 3.6）。 */
    public static final String DIFFERENCE_UNCONFIRMED_ADOPTED = "评估结果未确认期间按旧形态执行";

    private static final int MAX_ATTEMPTS = 3;
    private static final int COMPENSATION_BATCH = 20;
    private static final int USAGE_WINDOW_DAYS = 7;
    private static final Set<String> TERMINAL_STATUSES =
            Set.of("COMPLETED", "PARTIAL", "FAILED", "CANCELED", "EXPIRED");
    private static final Set<String> RETRYABLE_CODES =
            Set.of("PERSISTENCE_UNCONFIRMED", "UNAVAILABLE", "DEADLINE_EXCEEDED");

    private final AgentRunMapper runMapper;
    private final AgentRunEventMapper eventMapper;
    private final AgentExperimentClient experimentClient;
    private final ObjectProvider<SkillCatalogDigestProvider> skillDigestProvider;
    private final ObjectMapper objectMapper;
    private final ThreadPoolExecutor asyncExecutor;

    private Clock clock = Clock.systemUTC();
    private long retryBackoffMillis = 50L;

    public FormExperimentUsageReporter(AgentRunMapper runMapper,
                                       AgentRunEventMapper eventMapper,
                                       AgentExperimentClient experimentClient,
                                       ObjectProvider<SkillCatalogDigestProvider> skillDigestProvider,
                                       ObjectMapper objectMapper) {
        this.runMapper = runMapper;
        this.eventMapper = eventMapper;
        this.experimentClient = experimentClient;
        this.skillDigestProvider = skillDigestProvider;
        this.objectMapper = objectMapper;
        this.asyncExecutor = new ThreadPoolExecutor(2, 2, 60L, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(200), runnable -> {
                    Thread thread = new Thread(runnable, "form-usage-report");
                    thread.setDaemon(true);
                    return thread;
                }, (runnable, executor) ->
                log.warn("[FormExperimentUsageReporter] 异步上报队列已满，丢弃本次触发，交由补偿任务处理"));
    }

    @PreDestroy
    public void shutdown() {
        asyncExecutor.shutdownNow();
    }

    void setClock(Clock clock) {
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    void setRetryBackoffMillis(long retryBackoffMillis) {
        this.retryBackoffMillis = retryBackoffMillis;
    }

    // ------------------------------------------------------------------
    // 触发入口
    // ------------------------------------------------------------------

    /** 终态事件入口：提交到自有有界线程池异步执行，不阻塞终态写入线程。 */
    @EventListener
    public void onRunFinalized(AgentRunFinalizedEvent event) {
        if (event == null || event.runId() == null || event.runId().isBlank()) {
            return;
        }
        String runId = event.runId();
        try {
            asyncExecutor.execute(() -> {
                try {
                    reportRootSync(runId);
                } catch (RuntimeException failure) {
                    log.warn("[FormExperimentUsageReporter] 终态事件异步上报异常: runId={}, error={}",
                            runId, failure.getMessage(), failure);
                }
            });
        } catch (RuntimeException rejected) {
            log.warn("[FormExperimentUsageReporter] 终态事件提交异步执行失败: runId={}, error={}",
                    runId, rejected.getMessage());
        }
    }

    /** 周期补偿任务：每 2 分钟一批，每批最多 20 条，按首次尝试时间做 7 天窗口。 */
    @Scheduled(fixedDelayString = "${agent.form-usage.compensation-fixed-delay-ms:120000}",
            initialDelayString = "${agent.form-usage.compensation-initial-delay-ms:60000}")
    public void compensatePending() {
        try {
            String windowStart = OffsetDateTime.now(clock).minusDays(USAGE_WINDOW_DAYS)
                    .withOffsetSameInstant(ZoneOffset.UTC).toString();
            int expired = runMapper.countExpiredPendingFormUsage(windowStart);
            if (expired > 0) {
                log.warn("[FormExperimentUsageReporter] 存在 {} 条已超过 {} 天窗口仍未完成使用上报的根运行",
                        expired, USAGE_WINDOW_DAYS);
            }
            List<AgentRun> roots = runMapper.selectRootsWithPendingFormUsage(COMPENSATION_BATCH, windowStart);
            if (roots == null || roots.isEmpty()) {
                return;
            }
            for (AgentRun root : roots) {
                if (root == null || root.getId() == null || root.getId().isBlank()) {
                    continue;
                }
                try {
                    reportRootSync(root.getId());
                } catch (RuntimeException failure) {
                    log.warn("[FormExperimentUsageReporter] 补偿处理根运行异常: runId={}, error={}",
                            root.getId(), failure.getMessage(), failure);
                }
            }
        } catch (RuntimeException failure) {
            log.warn("[FormExperimentUsageReporter] 补偿任务扫描失败: error={}", failure.getMessage(), failure);
        }
    }

    /** 同步上报：读库里的根运行 ext.form_experiment，或按其记录执行补偿重评。 */
    public boolean reportRootSync(String rootRunId) {
        if (rootRunId == null || rootRunId.isBlank()) {
            return false;
        }
        AgentRun run;
        try {
            run = runMapper.findById(rootRunId);
        } catch (RuntimeException failure) {
            log.warn("[FormExperimentUsageReporter] 读取根运行失败: runId={}, error={}", rootRunId, failure.getMessage());
            return false;
        }
        if (run == null) {
            log.warn("[FormExperimentUsageReporter] 根运行不存在，跳过使用上报: runId={}", rootRunId);
            return false;
        }
        JsonNode ext;
        try {
            ext = RootFormLock.parseExtNode(objectMapper, run.getExt());
        } catch (IllegalArgumentException failure) {
            log.warn("[FormExperimentUsageReporter] 根运行扩展信息无法解析，跳过使用上报: runId={}, error={}",
                    rootRunId, failure.getMessage());
            return false;
        }
        if (!RootFormLock.isRootRun(ext, rootRunId)) {
            return false;
        }
        if (!RootFormLock.hasFormExperiment(ext)) {
            return false;
        }
        JsonNode formNode = RootFormLock.formExperiment(ext);
        if (formNode == null || !formNode.isObject()) {
            log.warn("[FormExperimentUsageReporter] form_experiment 结构无效，跳过使用上报: runId={}", rootRunId);
            return false;
        }
        FormExperimentRecord record;
        try {
            Map<String, Object> raw = objectMapper.convertValue(formNode, new TypeReference<Map<String, Object>>() { });
            record = FormExperimentRecord.fromMap(raw);
        } catch (RuntimeException failure) {
            log.warn("[FormExperimentUsageReporter] form_experiment 解析失败，跳过使用上报: runId={}, error={}",
                    rootRunId, failure.getMessage());
            return false;
        }
        String terminalStatus = resolveTerminalStatus(null, run.getStatus());
        return processDatabaseRecord(rootRunId, run.getUserId(), run.getLaneTag(), record, terminalStatus);
    }

    /**
     * 内存重载：冻结记录未能写库（或写库结果未知）时，直接用内存里的冻结结果上报一次。
     * 不读 ext 的 form_experiment，不写回 ext，成功与否不落库。
     */
    public boolean reportRootSync(String rootRunId, FreezeOutcome outcome) {
        if (rootRunId == null || rootRunId.isBlank() || outcome == null || outcome.formExperiment() == null) {
            return false;
        }
        FormExperimentRecord record = outcome.formExperiment().copy();
        if (record.debugOverride
                || record.experimentId == null || record.experimentId.isBlank()
                || FormExperimentRecord.USAGE_RECORDED.equals(record.usageStatus)
                || FormExperimentRecord.USAGE_SKIPPED.equals(record.usageStatus)) {
            return false;
        }
        if (!record.evaluationUnconfirmed && nvl(record.assignmentId).isBlank()) {
            return false;
        }
        if (record.evaluationUnconfirmed) {
            log.warn("[FormExperimentUsageReporter] 内存重载无法执行评估未确认收口，跳过: runId={}", rootRunId);
            return false;
        }
        if (nvl(record.usageAttemptId).isBlank()) {
            computeUsageIds(rootRunId, record);
        }
        AgentRun run = null;
        try {
            run = runMapper.findById(rootRunId);
        } catch (RuntimeException ignored) {
            // 内存重载不依赖读库成功，读不到时按失败终态上报。
        }
        String terminalStatus = resolveTerminalStatus(null, run == null ? null : run.getStatus());
        return reportWithPayload(rootRunId, run == null ? null : run.getUserId(),
                run == null ? null : run.getLaneTag(), record, terminalStatus, null, false);
    }

    // ------------------------------------------------------------------
    // 主流程
    // ------------------------------------------------------------------

    private boolean processDatabaseRecord(String runId, String userId, String laneTag, FormExperimentRecord record,
                                          String terminalStatus) {
        if (FormExperimentRecord.USAGE_RECORDED.equals(record.usageStatus)
                || FormExperimentRecord.USAGE_SKIPPED.equals(record.usageStatus)) {
            return false;
        }
        if (record.debugOverride) {
            markSkipped(runId, userId, record, FormExperimentCoordinator.SKIPPED_DEBUG_OVERRIDE);
            return false;
        }
        if (record.experimentId == null || record.experimentId.isBlank()) {
            markSkipped(runId, userId, record, FormExperimentCoordinator.SKIPPED_NO_EXPERIMENT);
            return false;
        }
        if (!record.evaluationUnconfirmed && nvl(record.assignmentId).isBlank()) {
            markSkipped(runId, userId, record, FormExperimentCoordinator.SKIPPED_NO_ASSIGNMENT);
            return false;
        }
        if (nvl(record.usageAttemptId).isBlank()) {
            computeUsageIds(runId, record);
        }
        fixUsageFirstAttempt(runId, userId, record);
        if (record.evaluationUnconfirmed) {
            return compensateUnconfirmed(runId, userId, laneTag, record, terminalStatus);
        }
        return reportWithPayload(runId, userId, laneTag, record, terminalStatus, null, true);
    }

    /** 入口第一步固化首次尝试时间；0 行时按方案区分已固化与异常，两种情况都不阻断后续步骤。 */
    private void fixUsageFirstAttempt(String runId, String userId, FormExperimentRecord record) {
        String now = nowIso();
        int rows;
        try {
            rows = runMapper.markUsageFirstAttempt(runId, userId, record.usageAttemptId, now);
        } catch (RuntimeException failure) {
            log.warn("[FormExperimentUsageReporter] 固化首次尝试时间失败: runId={}, error={}",
                    runId, failure.getMessage());
            return;
        }
        if (rows > 0) {
            if (nvl(record.usageFirstAttemptAt).isBlank()) {
                record.usageFirstAttemptAt = now;
            }
            return;
        }
        try {
            AgentRun refreshed = runMapper.findByIdAndUser(runId, userId);
            if (refreshed == null) {
                log.warn("[FormExperimentUsageReporter] 首次尝试时间写入 0 行且根运行不存在: runId={}", runId);
                return;
            }
            JsonNode ext = RootFormLock.parseExtNode(objectMapper, refreshed.getExt());
            if (!RootFormLock.isRootRun(ext, runId)) {
                log.warn("[FormExperimentUsageReporter] 首次尝试时间写入 0 行且当前运行不是根运行: runId={}", runId);
                return;
            }
            JsonNode form = RootFormLock.formExperiment(ext);
            Map<String, Object> raw = form == null || !form.isObject()
                    ? Map.of()
                    : objectMapper.convertValue(form, new TypeReference<Map<String, Object>>() { });
            FormExperimentRecord latest = FormExperimentRecord.fromMap(raw);
            if (!nvl(latest.usageFirstAttemptAt).isBlank()
                    || FormExperimentRecord.USAGE_RECORDED.equals(latest.usageStatus)) {
                return;
            }
            if (record.usageAttemptId.equals(latest.usageAttemptId)) {
                log.warn("[FormExperimentUsageReporter] 首次尝试时间为空但固化语句未命中，条件异常: runId={}", runId);
            }
        } catch (RuntimeException failure) {
            log.warn("[FormExperimentUsageReporter] 重读首次尝试时间状态失败: runId={}, error={}",
                    runId, failure.getMessage());
        }
    }

    /** 评估未确认的补偿重评：同一根、同一实验、同一个指定候选重评，再按结果收口。 */
    private boolean compensateUnconfirmed(String runId, String userId, String laneTag, FormExperimentRecord record,
                                          String terminalStatus) {
        String pinned = nvl(record.pinnedCandidateId);
        EvaluationValue value;
        try {
            value = experimentClient.evaluate(runId, record.experimentId,
                    FormArchitecture.legacy().toJson(),
                    FormExperimentCoordinator.ordinaryDefaultSourceJson(), pinned);
        } catch (RacingCallException failure) {
            String code = failureCode(failure);
            if ("CONFLICT".equals(code)) {
                if (pinned.isBlank()) {
                    log.warn("[FormExperimentUsageReporter] 未携带指定候选的重评返回冲突，保持未确认: runId={}, experimentId={}",
                            runId, record.experimentId);
                    return false;
                }
                return readbackConflictAssignment(runId, userId, laneTag, record, terminalStatus);
            }
            if (RETRYABLE_CODES.contains(code)) {
                log.warn("[FormExperimentUsageReporter] 补偿重评无结论，保持未确认: runId={}, experimentId={}, code={}",
                        runId, record.experimentId, code);
                return false;
            }
            log.warn("[FormExperimentUsageReporter] 补偿重评被明确拒绝，保持未确认: runId={}, experimentId={}, code={}, message={}",
                    runId, record.experimentId, code, failure.error() == null ? "" : failure.error().getMessage());
            return false;
        } catch (RuntimeException transportFailure) {
            log.warn("[FormExperimentUsageReporter] 补偿重评传输无结论，保持未确认: runId={}, experimentId={}, error={}",
                    runId, record.experimentId, transportFailure.getMessage());
            return false;
        }
        return closeUnconfirmedWithValue(runId, userId, laneTag, record, terminalStatus, value);
    }

    /** 指定候选重评返回冲突：用不带指定候选的普通取值读回既有分配并收口。 */
    private boolean readbackConflictAssignment(String runId, String userId, String laneTag, FormExperimentRecord record,
                                              String terminalStatus) {
        EvaluationValue readback;
        try {
            readback = experimentClient.evaluate(runId, record.experimentId,
                    FormArchitecture.legacy().toJson(),
                    FormExperimentCoordinator.ordinaryDefaultSourceJson());
        } catch (RacingCallException failure) {
            log.warn("[FormExperimentUsageReporter] 冲突读回既有分配失败，保持未确认: runId={}, experimentId={}, code={}, message={}",
                    runId, record.experimentId, failureCode(failure),
                    failure.error() == null ? "" : failure.error().getMessage());
            return false;
        } catch (RuntimeException transportFailure) {
            log.warn("[FormExperimentUsageReporter] 冲突读回既有分配传输无结论，保持未确认: runId={}, experimentId={}, error={}",
                    runId, record.experimentId, transportFailure.getMessage());
            return false;
        }
        return closeUnconfirmedWithValue(runId, userId, laneTag, record, terminalStatus, readback);
    }

    private boolean closeUnconfirmedWithValue(String runId, String userId, String laneTag, FormExperimentRecord record,
                                              String terminalStatus, EvaluationValue value) {
        ValueSource source = value.getSource();
        String sourceKind = source.getKind().name();
        String candidateId = source.hasCandidateId() ? source.getCandidateId() : "";
        long configurationVersion = source.hasConfigurationVersion() ? source.getConfigurationVersion() : 0L;
        String assignmentId = nvl(value.getAssignmentId());
        String valueJson = nvl(value.getValueJson());
        FormArchitectureValidator.ValidationResult validation = FormArchitectureValidator.validate(valueJson);
        boolean valid = validation.valid();
        String differenceReasonHint = valid
                ? DIFFERENCE_UNCONFIRMED_ADOPTED
                : FormExperimentCoordinator.FALLBACK_REASON_INVALID_CANDIDATE;
        Map<String, Object> patch = new LinkedHashMap<>();
        patch.put("assignment_id", assignmentId);
        patch.put("candidate_id", candidateId);
        patch.put("configuration_version", configurationVersion);
        patch.put("value_json", valueJson);
        patch.put("source_kind", sourceKind);
        patch.put("evaluation_unconfirmed", false);
        if (!valid) {
            patch.put("fallback_reason", FormExperimentCoordinator.FALLBACK_REASON_INVALID_CANDIDATE);
        }
        if (assignmentId.isBlank()) {
            patch.put("usage_status", FormExperimentRecord.USAGE_SKIPPED);
            patch.put("skipped_reason", FormExperimentCoordinator.SKIPPED_NO_ASSIGNMENT);
        }
        if (!writePatch(runId, userId, record.usageAttemptId, patch)) {
            return false;
        }
        record.assignmentId = assignmentId;
        record.candidateId = candidateId;
        record.configurationVersion = configurationVersion;
        record.valueJson = valueJson;
        record.sourceKind = sourceKind;
        record.evaluationUnconfirmed = false;
        record.fallback = true;
        if (!valid) {
            record.fallbackReason = FormExperimentCoordinator.FALLBACK_REASON_INVALID_CANDIDATE;
        }
        if (assignmentId.isBlank()) {
            record.usageStatus = FormExperimentRecord.USAGE_SKIPPED;
            record.skippedReason = FormExperimentCoordinator.SKIPPED_NO_ASSIGNMENT;
            return false;
        }
        return reportWithPayload(runId, userId, laneTag, record, terminalStatus, differenceReasonHint, true);
    }

    /**
     * 上报内容冻结与发送。
     *
     * @param laneTag                  根运行持久化的泳道标签；后台线程没有入站泳道上下文，读技能目录摘要时显式带上
     * @param differenceReasonOverride 补偿重评收口时明确给出的差异原因；普通路径传 null 由冻结记录推导
     * @param persist                  true 表示带库路径（冻结内容、RECORDED/UNCONFIRMED 要写回 ext）
     */
    private boolean reportWithPayload(String runId, String userId, String laneTag, FormExperimentRecord record,
                                      String terminalStatus, String differenceReasonOverride, boolean persist) {
        Map<String, Object> payload = record.usagePayload;
        if (payload == null) {
            payload = collectPayload(runId, record, terminalStatus, laneTag);
            if (persist) {
                Map<String, Object> patch = new LinkedHashMap<>();
                patch.put("usage_payload_json", payload);
                if (!writePatch(runId, userId, record.usageAttemptId, patch)) {
                    log.warn("[FormExperimentUsageReporter] 冻结上报内容写入失败，放弃本次上报: runId={}", runId);
                    return false;
                }
            }
            record.usagePayload = payload;
        }
        return sendUsage(runId, userId, record, terminalStatus, payload, differenceReasonOverride, persist);
    }

    @SuppressWarnings("unchecked")
    private boolean sendUsage(String runId, String userId, FormExperimentRecord record, String terminalStatus,
                              Map<String, Object> payload, String differenceReasonOverride, boolean persist) {
        String appliedJson = record.applied.toJson();
        boolean differs = !sameJsonText(appliedJson, nvl(record.valueJson));
        String adoptedValueJson;
        boolean safetyDefault;
        String differenceReason;
        String safetyDefaultReason;
        if (!differs) {
            adoptedValueJson = nvl(record.valueJson);
            safetyDefault = false;
            differenceReason = "";
            safetyDefaultReason = "";
        } else {
            adoptedValueJson = appliedJson;
            safetyDefault = true;
            safetyDefaultReason = FormExperimentCoordinator.SAFETY_DEFAULT_REASON;
            differenceReason = differenceReasonOverride != null
                    ? differenceReasonOverride
                    : differenceReasonFromRecord(record);
        }
        String resultJson;
        try {
            resultJson = objectMapper.writeValueAsString(payload);
        } catch (Exception failure) {
            log.error("[FormExperimentUsageReporter] 上报内容无法序列化: runId={}", runId, failure);
            if (persist) {
                markUnconfirmed(runId, userId, record);
            }
            return false;
        }
        String attemptId = nvl(record.usageAttemptId);
        String callId = nvl(record.usageCallId).isBlank()
                ? "form-usage:" + runId + ":" + record.experimentId
                : record.usageCallId;
        String occurredAt = nowIso();
        RecordExperimentUsageRequest request = RecordExperimentUsageRequest.newBuilder()
                .setExperimentId(nvl(record.experimentId))
                .setUsageAttemptId(attemptId)
                .setAssignmentId(nvl(record.assignmentId))
                .setAdoptedValueJson(adoptedValueJson)
                .setDifferenceReason(differenceReason)
                .setSafetyDefault(safetyDefault)
                .setSafetyDefaultReason(safetyDefaultReason)
                .setResultJson(resultJson)
                .setOccurredAt(occurredAt)
                .build();
        log.info("[FormExperimentUsageReporter] 开始使用上报: runId={}, experimentId={}, attemptId={}, differs={}, terminalStatus={}",
                runId, record.experimentId, attemptId, differs, terminalStatus);
        for (int attempt = 0; attempt < MAX_ATTEMPTS; attempt++) {
            try {
                ExperimentUsageReceipt receipt = experimentClient.recordUsage(runId, callId, request);
                String usageId = receipt == null ? "" : receipt.getUsageId();
                if (persist) {
                    Map<String, Object> patch = new LinkedHashMap<>();
                    patch.put("usage_status", FormExperimentRecord.USAGE_RECORDED);
                    patch.put("usage_id", nvl(usageId));
                    patch.put("reported_at", nowIso());
                    patch.put("skipped_reason", "");
                    writePatch(runId, userId, record.usageAttemptId, patch);
                }
                record.usageStatus = FormExperimentRecord.USAGE_RECORDED;
                record.usageId = nvl(usageId);
                log.info("[FormExperimentUsageReporter] 使用上报成功: runId={}, experimentId={}, usageId={}, attempt={}",
                        runId, record.experimentId, usageId, attempt + 1);
                return true;
            } catch (RacingCallException failure) {
                String code = failureCode(failure);
                if (!RETRYABLE_CODES.contains(code)) {
                    log.error("[FormExperimentUsageReporter] 使用上报被明确拒绝: runId={}, experimentId={}, code={}, message={}",
                            runId, record.experimentId, code,
                            failure.error() == null ? "" : failure.error().getMessage());
                    if (persist) {
                        markUnconfirmed(runId, userId, record);
                    }
                    return false;
                }
                log.warn("[FormExperimentUsageReporter] 使用上报无结论，准备重试: runId={}, attempt={}, code={}",
                        runId, attempt + 1, code);
            } catch (RuntimeException transportFailure) {
                log.warn("[FormExperimentUsageReporter] 使用上报传输异常，准备重试: runId={}, attempt={}, error={}",
                        runId, attempt + 1, transportFailure.getMessage());
            }
            if (attempt < MAX_ATTEMPTS - 1) {
                backoff(attempt);
            }
        }
        if (persist) {
            markUnconfirmed(runId, userId, record);
        }
        log.error("[FormExperimentUsageReporter] 使用上报重试后仍未确认，状态记为未确认: runId={}, experimentId={}",
                runId, record.experimentId);
        return false;
    }

    // ------------------------------------------------------------------
    // 上报内容采集
    // ------------------------------------------------------------------

    private Map<String, Object> collectPayload(String runId, FormExperimentRecord record, String terminalStatus,
                                               String laneTag) {
        String digest = "";
        String digestError = "";
        try {
            SkillCatalogDigestProvider provider = skillDigestProvider == null ? null : skillDigestProvider.getIfAvailable();
            if (provider == null) {
                digestError = "skill_catalog_digest_provider_unavailable";
            } else {
                SkillCatalogDigestProvider.Digest result = provider.currentDigest(laneTag);
                if (result == null) {
                    digestError = "skill_catalog_digest_provider_empty";
                } else {
                    digest = nvl(result.digest());
                    digestError = nvl(result.error());
                }
            }
        } catch (RuntimeException failure) {
            digest = "";
            digestError = "skill_catalog_digest_provider_error:" + nvl(failure.getMessage());
            log.warn("[FormExperimentUsageReporter] 读取技能目录摘要失败: runId={}, error={}", runId, failure.getMessage());
        }
        List<String> skillsRead = new ArrayList<>();
        try {
            List<AgentRunEvent> events = eventMapper.listByRunIdAndType(runId, EVENT_SKILL_DOCUMENT_READ);
            LinkedHashSet<String> distinct = new LinkedHashSet<>();
            if (events != null) {
                for (AgentRunEvent event : events) {
                    String skill = skillFromPayload(event == null ? null : event.getPayloadJson());
                    if (skill != null && !skill.isBlank()) {
                        distinct.add(skill);
                    }
                }
            }
            skillsRead = new ArrayList<>(distinct);
        } catch (RuntimeException failure) {
            log.warn("[FormExperimentUsageReporter] 读取已读技能事件失败: runId={}, error={}", runId, failure.getMessage());
        }
        int toolCallsUsed = 0;
        try {
            toolCallsUsed = eventMapper.countEventsByTypeForRootTree(runId, EVENT_TOOL_CALL_FINISHED);
        } catch (RuntimeException failure) {
            log.warn("[FormExperimentUsageReporter] 统计工具调用次数失败: runId={}, error={}", runId, failure.getMessage());
        }
        String toolProfileId = nvl(record.toolProfileId).isBlank()
                ? record.applied.toolProfileId()
                : record.toolProfileId;
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("platform", "alphafrog");
        payload.put("schema_version", 1);
        payload.put("run_status", terminalStatus);
        payload.put("tool_profile_id", toolProfileId);
        payload.put("skill_catalog_digest", digest);
        payload.put("skill_catalog_digest_error", digestError);
        payload.put("skills_read", skillsRead);
        payload.put("tool_calls_used", toolCallsUsed);
        return payload;
    }

    private String skillFromPayload(String payloadJson) {
        if (payloadJson == null || payloadJson.isBlank()) {
            return null;
        }
        try {
            JsonNode node = objectMapper.readTree(payloadJson);
            if (node == null || !node.isObject()) {
                return null;
            }
            JsonNode skill = node.get("skill");
            return skill != null && skill.isTextual() ? skill.textValue() : null;
        } catch (Exception failure) {
            return null;
        }
    }

    // ------------------------------------------------------------------
    // 写库辅助
    // ------------------------------------------------------------------

    private void markSkipped(String runId, String userId, FormExperimentRecord record, String reason) {
        if (FormExperimentRecord.USAGE_SKIPPED.equals(record.usageStatus)
                && reason.equals(nvl(record.skippedReason))) {
            return;
        }
        Map<String, Object> patch = new LinkedHashMap<>();
        patch.put("usage_status", FormExperimentRecord.USAGE_SKIPPED);
        patch.put("skipped_reason", reason);
        writePatch(runId, userId, record.usageAttemptId, patch);
        record.usageStatus = FormExperimentRecord.USAGE_SKIPPED;
        record.skippedReason = reason;
    }

    private void markUnconfirmed(String runId, String userId, FormExperimentRecord record) {
        Map<String, Object> patch = new LinkedHashMap<>();
        patch.put("usage_status", FormExperimentRecord.USAGE_UNCONFIRMED);
        writePatch(runId, userId, record.usageAttemptId, patch);
        record.usageStatus = FormExperimentRecord.USAGE_UNCONFIRMED;
    }

    /** 写入使用上报补丁；受影响行数为 0 按写失败处理并记录告警，返回是否写入成功。 */
    private boolean writePatch(String runId, String userId, String usageAttemptId, Map<String, Object> patch) {
        if (runId == null || runId.isBlank() || userId == null || usageAttemptId == null || usageAttemptId.isBlank()) {
            log.warn("[FormExperimentUsageReporter] 写库参数不完整，放弃写入: runId={}, attemptId={}", runId, usageAttemptId);
            return false;
        }
        String formPatchJson;
        try {
            formPatchJson = objectMapper.writeValueAsString(patch);
        } catch (Exception failure) {
            log.error("[FormExperimentUsageReporter] 上报补丁无法序列化: runId={}", runId, failure);
            return false;
        }
        try {
            int rows = runMapper.confirmFormExperimentUsage(runId, userId, usageAttemptId, formPatchJson, nowIso());
            if (rows <= 0) {
                log.warn("[FormExperimentUsageReporter] 使用上报补丁写入 0 行，按写失败处理: runId={}, attemptId={}, patchKeys={}",
                        runId, usageAttemptId, patch.keySet());
                return false;
            }
            return true;
        } catch (RuntimeException failure) {
            log.warn("[FormExperimentUsageReporter] 使用上报补丁写入异常: runId={}, attemptId={}, error={}",
                    runId, usageAttemptId, failure.getMessage());
            return false;
        }
    }

    // ------------------------------------------------------------------
    // 纯函数辅助
    // ------------------------------------------------------------------

    private String differenceReasonFromRecord(FormExperimentRecord record) {
        String fallbackReason = nvl(record.fallbackReason);
        if (FormExperimentCoordinator.FALLBACK_REASON_INVALID_CANDIDATE.equals(fallbackReason)
                || FormExperimentCoordinator.FALLBACK_REASON_PINNED_INVALID.equals(fallbackReason)
                || FormExperimentCoordinator.FALLBACK_REASON_PINNED_CONFLICT.equals(fallbackReason)) {
            return fallbackReason;
        }
        if (FormExperimentCoordinator.FALLBACK_REASON_UNCONFIRMED.equals(fallbackReason)
                || record.evaluationUnconfirmed) {
            return DIFFERENCE_UNCONFIRMED_ADOPTED;
        }
        log.warn("[FormExperimentUsageReporter] 冻结记录缺少可识别的回退原因，差异原因按候选值非法处理: fallbackReason={}",
                fallbackReason);
        return FormExperimentCoordinator.FALLBACK_REASON_INVALID_CANDIDATE;
    }

    private static void computeUsageIds(String runId, FormExperimentRecord record) {
        if (record.experimentId == null || record.experimentId.isBlank()) {
            return;
        }
        record.usageAttemptId = UUID.nameUUIDFromBytes(
                ("alphafrog-form-usage:" + runId + ":" + record.experimentId)
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8)).toString();
        record.usageCallId = "form-usage:" + runId + ":" + record.experimentId;
    }

    private boolean sameJsonText(String left, String right) {
        if (left == null || left.isBlank() || right == null || right.isBlank()) {
            return false;
        }
        try (com.fasterxml.jackson.core.JsonParser leftParser = objectMapper.getFactory().createParser(left);
             com.fasterxml.jackson.core.JsonParser rightParser = objectMapper.getFactory().createParser(right)) {
            JsonNode leftNode = objectMapper.readTree(leftParser);
            if (leftNode == null || leftParser.nextToken() != null) {
                return false;
            }
            JsonNode rightNode = objectMapper.readTree(rightParser);
            if (rightNode == null || rightParser.nextToken() != null) {
                return false;
            }
            return sameJson(leftNode, rightNode);
        } catch (Exception failure) {
            return false;
        }
    }

    /** 与 Racing ExperimentUsageService.sameJson 相同的语义比较：忽略空白与键序，数字按数值比较。 */
    static boolean sameJson(JsonNode left, JsonNode right) {
        if (left == null || right == null) {
            return left == right;
        }
        if (left.isNumber() && right.isNumber()) {
            return left.decimalValue().compareTo(right.decimalValue()) == 0;
        }
        if (left.getNodeType() != right.getNodeType()) {
            return false;
        }
        if (left.isObject()) {
            if (left.size() != right.size()) {
                return false;
            }
            var names = left.fieldNames();
            while (names.hasNext()) {
                String name = names.next();
                if (!right.has(name) || !sameJson(left.get(name), right.get(name))) {
                    return false;
                }
            }
            return true;
        }
        if (left.isArray()) {
            if (left.size() != right.size()) {
                return false;
            }
            for (int index = 0; index < left.size(); index++) {
                if (!sameJson(left.get(index), right.get(index))) {
                    return false;
                }
            }
            return true;
        }
        return left.equals(right);
    }

    private static String resolveTerminalStatus(String preferred, AgentRunStatus status) {
        if (preferred != null && TERMINAL_STATUSES.contains(preferred)) {
            return preferred;
        }
        String fromRow = status == null ? "" : status.name();
        if (TERMINAL_STATUSES.contains(fromRow)) {
            return fromRow;
        }
        return "FAILED";
    }

    private static String failureCode(RacingCallException failure) {
        return failure == null || failure.error() == null ? "" : failure.error().getCode();
    }

    private String nowIso() {
        return OffsetDateTime.now(clock).withOffsetSameInstant(ZoneOffset.UTC).toString();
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

    private static String nvl(String value) {
        return value == null ? "" : value;
    }

    /** 仅供测试读取时钟当前时刻。 */
    OffsetDateTime now() {
        return OffsetDateTime.now(clock).withOffsetSameInstant(ZoneOffset.UTC);
    }
}
