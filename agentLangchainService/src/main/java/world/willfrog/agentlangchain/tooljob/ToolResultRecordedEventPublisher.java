package world.willfrog.agentlangchain.tooljob;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import world.willfrog.agent.platform.dataanalysis.ToolJobAnchor;
import world.willfrog.agent.platform.display.RuleBasedToolDisplaySummaryGenerator;
import world.willfrog.agent.platform.display.ToolDisplaySummaryContext;
import world.willfrog.agent.platform.display.ToolDisplaySummaryGenerator;
import world.willfrog.agent.platform.display.ToolDisplaySummaryResult;
import world.willfrog.agent.tools.registry.AgentToolRegistry;
import world.willfrog.agent.platform.service.AgentRunEventService;
import world.willfrog.agent.platform.service.AgentRunObservabilityService;
import world.willfrog.agent.platform.service.AgentRunTraceDetailWriter;
import world.willfrog.agent.platform.wait.WaitGroup;
import world.willfrog.agent.platform.wait.WaitGroupStore;
import world.willfrog.agent.platform.wait.WaitMember;
import world.willfrog.agent.platform.wait.WaitMemberDispatchProof;
import world.willfrog.agentlangchain.tools.DurableToolCallIds;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/** 在结果保存后发布安全的展示通知，不参与成员完成、恢复或计费。 */
@Component
@Slf4j
public class ToolResultRecordedEventPublisher {

    public static final String EVENT_TYPE = "TOOL_RESULT_RECORDED";
    /** 运行轨迹长期留存：异步执行 Python 工具名。 */
    private static final String EXECUTE_PYTHON_TOOL = "executePython";
    /** 运行轨迹长期留存：等待子运行工具名。 */
    private static final String WAIT_SUB_AGENT_TOOL = "waitForSubAgent";
    /** 工具参数缺失降级计数（低基数、仅按固定原因码区分）。 */
    static final String COUNTER_TOOL_PARAMS_DEGRADED = "alphafrog.agent.run_trace.tool_params.degraded.total";
    private static final Set<String> TEXT_KEYS = Set.of(
            "todo_id", "group_id", "member_id", "member_identity", "tool_name", "tool_call_id",
            "operation_id", "member_state", "task_status", "task_id",
            "tool_display_name", "display_summary");
    /** 中文短名与单行摘要使用面向用户文本的安全规则，不复用标识符正则。 */
    private static final Set<String> DISPLAY_TEXT_KEYS = Set.of("tool_display_name", "display_summary");
    private static final RuleBasedToolDisplaySummaryGenerator DISPLAY_SUMMARY_GENERATOR =
            new RuleBasedToolDisplaySummaryGenerator();
    private static final Set<String> NUMBER_KEYS = Set.of(
            "plan_generation", "node_attempt", "segment_sequence", "model_turn", "attempt");
    private static final Set<String> SOURCES = Set.of("wait_member", "tool_job_anchor", "synchronous");
    private static final Pattern IDENTIFIER = Pattern.compile("[\\p{L}\\p{N}._:@/\\-]{1,256}");
    private static final Pattern ERROR_CODE = Pattern.compile("[A-Za-z][A-Za-z0-9_.-]{0,95}");
    private static final Pattern CREDENTIAL = Pattern.compile(
            "(?i)(?:sk|ak|pk|rk|ghp|xox[baprs]|ya29)[_-][A-Za-z0-9._-]{12,}|AKIA[0-9A-Z]{16}");

    private final WaitGroupStore waitGroupStore;
    private final AgentRunEventService eventService;
    private final ObjectMapper objectMapper;
    private final TransactionTemplate notificationTransaction;

    /** 异步终态到达时把短名与摘要同步写入存储轨迹；纯单元测试环境可为空。 */
    @Autowired(required = false)
    private AgentRunObservabilityService observabilityService;

    /** 可替换的工具展示摘要生成器；未注入时退回纯规则实现。 */
    @Autowired(required = false)
    private ToolDisplaySummaryGenerator toolDisplaySummaryGenerator;

    /** 运行轨迹长期留存写入服务；纯单元测试或未装配时跳过长期明细写入。 */
    @Autowired(required = false)
    private AgentRunTraceDetailWriter runTraceDetailWriter;

    /** 低基数降级计数使用的指标注册中心；可为空。 */
    @Autowired(required = false)
    private MeterRegistry meterRegistry;

    /** 工具参数降级计数缓存（按原因码，基数有界）。 */
    private final ConcurrentHashMap<String, Counter> toolParamsDegradedCounters = new ConcurrentHashMap<>();

    public ToolResultRecordedEventPublisher(WaitGroupStore waitGroupStore,
                                            AgentRunEventService eventService,
                                            ObjectMapper objectMapper) {
        this(waitGroupStore, eventService, objectMapper, null);
    }

    @Autowired
    public ToolResultRecordedEventPublisher(WaitGroupStore waitGroupStore,
                                            AgentRunEventService eventService,
                                            ObjectMapper objectMapper,
                                            PlatformTransactionManager transactionManager) {
        this.waitGroupStore = waitGroupStore;
        this.eventService = eventService;
        this.objectMapper = objectMapper;
        this.notificationTransaction = transactionManager == null ? null : new TransactionTemplate(transactionManager);
        if (this.notificationTransaction != null) {
            this.notificationTransaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        }
    }

    /** 活动事务只登记提交后通知；回滚不发布，非事务调用直接重读成员。 */
    public void publishMemberAfterCommit(String runId, String userId, long groupId, String memberIdentity) {
        try {
            afterCommit(runId, () -> publishMember(runId, userId, groupId, memberIdentity));
        } catch (RuntimeException failure) {
            log.warn("成员结果已保存但展示通知未登记: runId={} groupId={} exception={}",
                    runId, groupId, failure.getClass().getSimpleName());
        }
    }

    private void afterCommit(String runId, Runnable notification) {
        if (!TransactionSynchronizationManager.isActualTransactionActive()) {
            notification.run();
            return;
        }
        if (!TransactionSynchronizationManager.isSynchronizationActive() || notificationTransaction == null) {
            log.warn("工具结果事务无法登记提交后展示通知，保留原结果: runId={}", runId);
            return;
        }
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCommit() {
                try {
                    // 原事务的连接和会话此时仍可能绑定在线程上，独立事务才能重读并提交通知。
                    notificationTransaction.executeWithoutResult(status -> notification.run());
                } catch (RuntimeException failure) {
                    log.warn("工具结果已提交但展示通知未保存: runId={} exception={}",
                            runId, failure.getClass().getSimpleName());
                }
            }
        });
    }

    /** completeMember 成功之后重新读取，避免把写入前或降级前的局部结果发给页面。 */
    public void publishMember(String runId, String userId, long groupId, String memberIdentity) {
        try {
            WaitGroup group = waitGroupStore.findGroup(groupId).orElse(null);
            WaitMember member = waitGroupStore.findMemberByIdentity(groupId, memberIdentity).orElse(null);
            if (group == null || member == null || member.getId() == null
                    || !same(runId, group.getRunId()) || !same(runId, member.getRunId())
                    || !Long.valueOf(groupId).equals(member.getGroupId()) || !member.terminal()) {
                return;
            }
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("source", "wait_member");
            payload.put("plan_generation", group.getPlanGeneration());
            payload.put("todo_id", group.getNodeId());
            payload.put("node_attempt", group.getNodeAttempt());
            payload.put("segment_sequence", group.getSegmentSequence());
            payload.put("model_turn", group.getModelTurn());
            payload.put("group_id", Long.toString(groupId));
            payload.put("member_id", member.getId().toString());
            payload.put("member_identity", member.getMemberIdentity());
            payload.put("tool_name", member.getToolName());
            String toolCallId = persistentCallId(group, member);
            payload.put("tool_call_id", toolCallId);
            payload.put("operation_id", member.getExternalOperationId());
            payload.put("member_state", member.getState());
            JsonNode result = readObject(member.getResultRefJson());
            if (result != null) {
                String status = text(result, "status");
                if ("SUCCEEDED".equals(status) && "SUCCEEDED".equals(member.getState())) {
                    payload.put("business_success", true);
                } else if ("FAILED".equals(status) && "FAILED".equals(member.getState())) {
                    payload.put("business_success", false);
                }
                payload.put("error_code", text(result, "errorCode"));
                payload.put("task_id", text(result, "taskId"));
            }
            WaitMemberDispatchProof proof = WaitMemberDispatchProof
                    .fromJson(objectMapper, member.getDispatchProofJson()).orElse(null);
            if (proof != null && proof.workspaceRefused()) {
                payload.put("executed", false);
                payload.remove("task_id");
            } else if (proof != null && proof.taskConfirmed()) {
                payload.put("task_id", proof.taskId());
            }
            String errorCode = result == null ? null : text(result, "errorCode");
            boolean stateSucceeded = "SUCCEEDED".equals(member.getState());
            boolean businessSuccess = Boolean.TRUE.equals(payload.get("business_success"));
            boolean displaySuccess = isDisplaySuccess(businessSuccess, stateSucceeded, errorCode);
            String errorDetail = result == null ? null : joinNonBlank(
                    text(result, "errorDetail"), text(result, "exit_reason"), text(result, "exitReason"));
            long durationMs = asyncDurationMillis(member, result);
            ToolDisplaySummaryResult display = attachDisplayFields(payload, member.getToolName(),
                    result == null ? null : text(result, "output"),
                    errorCode,
                    errorDetail,
                    durationMs >= 0 ? durationMs : null,
                    displaySuccess);
            persistAsyncTraceSummary(runId, toolCallId, member.getToolName(),
                    displaySuccess, durationMs, display,
                    new AgentRunObservabilityService.AsyncToolTraceAttribution(
                            group.getNodeId(), null, group.getPlanGeneration(),
                            group.getNodeAttempt(), group.getSegmentSequence(), group.getModelTurn()));
            // 成员终态统一写长期明细：TOOL_PARAMS 与 TOOL_OUTPUT 在同一次写入里提交，
            // 使用成员行上的 runId、持久化工具调用编号、result_ref_json 的完整 output；
            // 不修改成员派发证明，写入失败不影响上面的既有轨迹与事件。
            writeToolCallTraceDetail(runId, member, toolCallId, result, proof);
            eventService.appendOnce(runId, userId, EVENT_TYPE,
                    "tool_result_recorded:member:" + member.getId(), safeResult(payload));
        } catch (Exception e) {
            log.warn("工具成员展示通知未保存，保留原调度结果: runId={} groupId={} exception={}",
                    runId, groupId, e.getClass().getSimpleName());
        }
    }

    /** 只读取原锚点的身份，不能用当前 Run 的新计划代次替旧结果补归属。 */
    public void publishAnchor(String runId, String userId, ToolJobAnchor anchor) {
        if (anchor == null || anchor.getOperationId() == null || anchor.getOperationId().isBlank()) {
            return;
        }
        try {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("source", "tool_job_anchor");
            payload.put("plan_generation", anchor.getWorkItemPlanGeneration());
            payload.put("todo_id", anchor.getTodoId());
            payload.put("node_attempt", anchor.getWorkItemNodeAttempt());
            payload.put("segment_sequence", anchor.getWorkItemSegmentSequence());
            payload.put("tool_name", anchor.getToolName());
            payload.put("tool_call_id", anchor.getToolCallId());
            payload.put("operation_id", anchor.getOperationId());
            payload.put("attempt", anchor.getAttempt());
            payload.put("task_status", anchor.getTerminalStatus());
            payload.put("business_success", anchor.getTerminalBusinessSuccess());
            payload.put("error_code", anchor.getTerminalErrorCode());
            if (WaitMemberDispatchProof.isWorkspaceRefusalCode(anchor.getWorkspaceRefusalCode())) {
                payload.put("executed", false);
            } else {
                payload.put("task_id", anchor.getTaskId());
            }
            boolean anchorSuccess = anchor.getTerminalBusinessSuccess() != null
                    ? anchor.getTerminalBusinessSuccess()
                    : "SUCCEEDED".equals(anchor.getTerminalStatus());
            ToolDisplaySummaryResult display = attachDisplayFields(payload, anchor.getToolName(),
                    anchor.getTerminalResultPreview(), anchor.getTerminalErrorCode(), null, null,
                    anchorSuccess);
            persistAsyncTraceSummary(runId, anchor.getToolCallId(), anchor.getToolName(),
                    anchorSuccess, -1L, display,
                    new AgentRunObservabilityService.AsyncToolTraceAttribution(
                            anchor.getTodoId(), anchor.getSequence(), anchor.getWorkItemPlanGeneration(),
                            anchor.getWorkItemNodeAttempt(), anchor.getWorkItemSegmentSequence(), null));
            String dedupeKey = "tool_result_recorded:anchor:" + anchor.getOperationId() + ":" + anchor.getAttempt();
            Map<String, Object> savedResult = safeResult(payload);
            afterCommit(runId, () -> publishAnchorResult(runId, userId, dedupeKey, savedResult));
        } catch (Exception e) {
            log.warn("工具锚点展示通知未保存，保留原终态结果: runId={} exception={}",
                    runId, e.getClass().getSimpleName());
        }
    }

    private void publishAnchorResult(String runId, String userId, String dedupeKey,
                                     Map<String, Object> savedResult) {
        try {
            eventService.appendOnce(runId, userId, EVENT_TYPE, dedupeKey, savedResult);
        } catch (Exception failure) {
            log.warn("工具锚点展示通知未保存，保留原终态结果: runId={} exception={}",
                    runId, failure.getClass().getSimpleName());
        }
    }

    /** 通知和只读视图共用安全字段；不传递输出正文、参数、地址或配置。 */
    public static Map<String, Object> safeResult(Map<String, ?> input) {
        Map<String, Object> result = new LinkedHashMap<>();
        if (input == null) {
            return result;
        }
        if (input.get("source") instanceof String source && SOURCES.contains(source)) {
            result.put("source", source);
        }
        for (String key : TEXT_KEYS) {
            if (!(input.get(key) instanceof String value)) {
                continue;
            }
            if (DISPLAY_TEXT_KEYS.contains(key)) {
                String safe = RuleBasedToolDisplaySummaryGenerator.finishText(value);
                if (safe != null) {
                    result.put(key, safe);
                }
            } else if (safeIdentifier(value)) {
                result.put(key, value);
            }
        }
        for (String key : NUMBER_KEYS) {
            Object value = input.get(key);
            if (value instanceof Number number && number.longValue() >= 0
                    && number.doubleValue() == (double) number.longValue()) {
                result.put(key, number.longValue());
            }
        }
        if (input.get("business_success") instanceof Boolean success) {
            result.put("business_success", success);
        }
        if (Boolean.FALSE.equals(input.get("executed"))) {
            result.put("executed", false);
        }
        if (input.get("error_code") instanceof String code
                && ERROR_CODE.matcher(code).matches() && !CREDENTIAL.matcher(code).matches()) {
            result.put("error_code", code);
        }
        return result;
    }

    private static boolean isDisplaySuccess(boolean businessSuccess, boolean stateSucceeded, String errorCode) {
        return businessSuccess || (stateSucceeded && (errorCode == null || errorCode.isBlank()));
    }

    private ToolDisplaySummaryResult attachDisplayFields(Map<String, Object> payload,
                                                         String toolName,
                                                         String output,
                                                         String errorCode,
                                                         String errorDetail,
                                                         Long durationMillis,
                                                         boolean success) {
        String displayName = AgentToolRegistry.displayName(toolName);
        String errorMessage = success ? null : errorDetail;
        ToolDisplaySummaryContext summaryContext = ToolDisplaySummaryContext.forAsync(
                toolName, displayName, output, success, errorCode, errorMessage, durationMillis);
        ToolDisplaySummaryGenerator generator = toolDisplaySummaryGenerator != null
                ? toolDisplaySummaryGenerator : DISPLAY_SUMMARY_GENERATOR;
        ToolDisplaySummaryResult display = null;
        try {
            display = generator.generate(summaryContext);
        } catch (RuntimeException e) {
            log.warn("工具展示摘要生成失败，已回退规则摘要: tool={}, error={}", toolName, e.getMessage());
        }
        if (display == null) {
            display = DISPLAY_SUMMARY_GENERATOR.generate(summaryContext);
        }
        if (display == null) {
            display = new ToolDisplaySummaryResult(displayName, null);
        }
        if (display.displayName() != null) {
            payload.put("tool_display_name", display.displayName());
        }
        if (display.displaySummary() != null) {
            payload.put("display_summary", display.displaySummary());
        }
        return display;
    }

    /**
     * 异步等待成员终态的长期明细写入。
     *
     * <p>executePython 的参数取派发证明里的完整沙箱请求 {@code createRequestJson}；
     * waitForSubAgent 不修改等待成员派发证明，参数只取证明中已有的工具侧追加字段
     * （{@code requestedChildRunIds}、{@code timeoutMillis}、{@code deadlineAt}、{@code argumentsDigest}），
     * 模型完整参数已在上一条 MODEL_OUTPUT 的 tool_calls 中。参数缺失时只写输出并记录降级日志与计数。
     * 任何异常都在这里吞掉，不改变既有轨迹与事件；写入服务按唯一约束忽略重复到达。</p>
     */
    private void writeToolCallTraceDetail(String runId,
                                          WaitMember member,
                                          String persistentToolCallId,
                                          JsonNode result,
                                          WaitMemberDispatchProof sandboxProof) {
        AgentRunTraceDetailWriter writer = runTraceDetailWriter;
        if (writer == null) {
            return;
        }
        try {
            if (persistentToolCallId == null || persistentToolCallId.isBlank()) {
                log.warn("异步工具终态缺少持久化工具调用编号，跳过长期明细写入: runId={} groupId={} member={} tool={}",
                        runId, member.getGroupId(), member.getMemberIdentity(), member.getToolName());
                return;
            }
            String toolName = member.getToolName();
            String output = extractMemberOutput(result);
            String paramsJson = null;
            if (WAIT_SUB_AGENT_TOOL.equals(toolName)) {
                paramsJson = waitToolParams(member, runId);
            } else if (EXECUTE_PYTHON_TOOL.equals(toolName)) {
                paramsJson = executePythonToolParams(member, sandboxProof, runId);
            }
            if ((paramsJson == null || paramsJson.isEmpty())
                    && (output == null || output.isEmpty())) {
                return;
            }
            OffsetDateTime occurredAt = member.getFinishedAt() != null
                    ? member.getFinishedAt() : OffsetDateTime.now(ZoneOffset.UTC);
            writer.writeToolCallText(member.getRunId(), persistentToolCallId, occurredAt,
                    paramsJson, output);
        } catch (Throwable t) {
            log.warn("异步工具终态长期明细写入失败，保留原有轨迹与事件: runId={} groupId={} member={} error={}",
                    runId, member.getGroupId(), member.getMemberIdentity(), t.getClass().getSimpleName());
        }
    }

    /** 从成员结果载荷读取完整 output；失败载荷没有正文时退回错误文本，避免丢失败原因。 */
    private String extractMemberOutput(JsonNode result) {
        if (result == null) {
            return null;
        }
        String output = result.path("output").asText("");
        if (!output.isEmpty()) {
            return output;
        }
        String errorDetail = text(result, "errorDetail");
        if (errorDetail != null && !errorDetail.isEmpty()) {
            return errorDetail;
        }
        String errorCode = text(result, "errorCode");
        return errorCode == null || errorCode.isEmpty() ? null : errorCode;
    }

    /** executePython 参数取派发证明中的完整沙箱请求 JSON；缺失或已过期时只写输出并记降级。 */
    private String executePythonToolParams(WaitMember member,
                                           WaitMemberDispatchProof proof,
                                           String runId) {
        if (proof == null) {
            recordToolParamsDegraded("dispatch_proof_missing", member, runId);
            return null;
        }
        if (!proof.replayable()) {
            recordToolParamsDegraded("create_request_unavailable", member, runId);
            return null;
        }
        String createRequestJson = proof.createRequestJson();
        if (createRequestJson == null || createRequestJson.isBlank()) {
            recordToolParamsDegraded("create_request_missing", member, runId);
            return null;
        }
        return createRequestJson;
    }

    /**
     * waitForSubAgent 只读取现有派发证明里的工具侧追加字段，不读取也不回写模型完整参数，
     * 更不修改等待成员表的派发证明。
     */
    private String waitToolParams(WaitMember member, String runId) {
        JsonNode proof = readObject(member.getDispatchProofJson());
        if (proof == null) {
            recordToolParamsDegraded("wait_proof_missing", member, runId);
            return null;
        }
        ObjectNode params = objectMapper.createObjectNode();
        copyIfPresent(proof, params, "requestedChildRunIds");
        copyIfPresent(proof, params, "timeoutMillis");
        copyIfPresent(proof, params, "deadlineAt");
        copyIfPresent(proof, params, "argumentsDigest");
        if (params.isEmpty()) {
            recordToolParamsDegraded("wait_proof_fields_missing", member, runId);
            return null;
        }
        try {
            return objectMapper.writeValueAsString(params);
        } catch (Exception e) {
            recordToolParamsDegraded("tool_params_encode_failed", member, runId);
            return null;
        }
    }

    private static void copyIfPresent(JsonNode source, ObjectNode target, String field) {
        JsonNode value = source.get(field);
        if (value != null && !value.isNull()) {
            target.set(field, value);
        }
    }

    /** 记录工具参数缺失降级：固定前缀告警日志 + 低基数计数，不输出内容原文。 */
    private void recordToolParamsDegraded(String reason, WaitMember member, String runId) {
        try {
            MeterRegistry registry = meterRegistry;
            if (registry != null) {
                Counter counter = toolParamsDegradedCounters.computeIfAbsent(reason, key ->
                        Counter.builder(COUNTER_TOOL_PARAMS_DEGRADED)
                                .description("运行轨迹工具参数缺失降级计数")
                                .tag("reason", key)
                                .register(registry));
                counter.increment();
            }
        } catch (Throwable ignored) {
            // 指标异常不得影响原有事件与轨迹。
        }
        log.warn("异步工具终态参数缺失，仅保存工具输出: runId={} groupId={} member={} tool={} reason={}",
                runId, member == null ? null : member.getGroupId(),
                member == null ? null : member.getMemberIdentity(),
                member == null ? null : member.getToolName(), reason);
    }

    private void persistAsyncTraceSummary(String runId,
                                          String toolCallId,
                                          String toolName,
                                          boolean success,
                                          long durationMs,
                                          ToolDisplaySummaryResult display,
                                          AgentRunObservabilityService.AsyncToolTraceAttribution attribution) {
        if (observabilityService == null || display == null) {
            return;
        }
        try {
            observabilityService.upsertAsyncToolSummary(runId, toolCallId, toolName, success,
                    durationMs, display.displayName(), display.displaySummary(), attribution);
        } catch (Exception failure) {
            log.warn("异步工具轨迹摘要写入失败，保留原有事件: runId={} toolCallId={} exception={}",
                    runId, toolCallId, failure.getClass().getSimpleName());
        }
    }

    private static Long durationMillis(JsonNode result) {
        if (result == null) {
            return null;
        }
        for (String key : new String[]{"durationMs", "duration_ms", "elapsedMs"}) {
            JsonNode value = result.get(key);
            if (value != null && value.isNumber()) {
                return value.asLong();
            }
        }
        return null;
    }

    /** 异步成员的真实耗时：优先结果载荷自带字段，否则用成员行从创建到终态的时间差。 */
    private static long asyncDurationMillis(WaitMember member, JsonNode result) {
        Long fromResult = durationMillis(result);
        if (fromResult != null) {
            return fromResult;
        }
        if (member != null && member.getCreatedAt() != null && member.getFinishedAt() != null) {
            long millis = Duration.between(member.getCreatedAt(), member.getFinishedAt()).toMillis();
            if (millis >= 0) {
                return millis;
            }
        }
        return -1L;
    }

    private static String joinNonBlank(String... values) {
        StringBuilder builder = new StringBuilder();
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                if (builder.length() > 0) {
                    builder.append(' ');
                }
                builder.append(value);
            }
        }
        return builder.length() == 0 ? null : builder.toString();
    }

    private static String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value;
            }
        }
        return null;
    }

    private String persistentCallId(WaitGroup group, WaitMember member) {
        if (group.getPlanGeneration() == null || group.getNodeId() == null
                || group.getNodeAttempt() == null || group.getSegmentSequence() == null
                || group.getModelTurn() == null) {
            return null;
        }
        return DurableToolCallIds.forTool(member.getToolName(), member.getToolCallId(),
                group.identity().segment());
    }

    private JsonNode readObject(String json) {
        if (json == null || json.isBlank()) {
            return null;
        }
        try {
            JsonNode node = objectMapper.readTree(json);
            return node != null && node.isObject() ? node : null;
        } catch (Exception ignored) {
            return null;
        }
    }

    private static String text(JsonNode node, String key) {
        JsonNode value = node.get(key);
        return value != null && value.isTextual() ? value.textValue() : null;
    }

    private static boolean same(String expected, String actual) {
        return expected != null && expected.equals(actual);
    }

    private static boolean safeIdentifier(String value) {
        return IDENTIFIER.matcher(value).matches() && !value.contains("://")
                && !CREDENTIAL.matcher(value).matches();
    }
}
