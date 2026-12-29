package world.willfrog.alphafrogmicro.common.racing;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.List;
import java.util.Objects;
import world.willfrog.racing.idl.EvaluateReply;
import world.willfrog.racing.idl.EvaluateRequest;
import world.willfrog.racing.idl.EvaluationValue;
import world.willfrog.racing.idl.ExperimentResultRow;
import world.willfrog.racing.idl.ExperimentUsageReceipt;
import world.willfrog.racing.idl.QueryExperimentResultReply;
import world.willfrog.racing.idl.QueryExperimentResultRequest;
import world.willfrog.racing.idl.RecordExperimentUsageReply;
import world.willfrog.racing.idl.RecordExperimentUsageRequest;
import world.willfrog.racing.idl.RuntimeCallContext;
import world.willfrog.racing.idl.RuntimeIdentity;
import world.willfrog.racing.idl.ValueSource;

/** 取值调用要求值与来源均通过确认；远程失败直接返回错误。 */
public final class RacingExperimentClient {
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private final RacingTransport transport;
    private final RacingClientSettings settings;

    public RacingExperimentClient(RacingTransport transport, RacingClientSettings settings) {
        this.transport = Objects.requireNonNull(transport);
        this.settings = Objects.requireNonNull(settings);
    }

    public EvaluationValue evaluate(RuntimeCallContext context, String experimentId,
            String ordinaryDefaultJson, String ordinaryDefaultSourceJson) {
        return evaluate(context, experimentId, ordinaryDefaultJson, ordinaryDefaultSourceJson, "");
    }

    /**
     * 带指定候选的取值调用：{@code pinnedCandidateId} 非空时写入 {@code pinned_candidate_id}；
     * 回复若带指定候选，额外核对来源候选编号与指定值一致且有分配编号，不一致按 PERSISTENCE_UNCONFIRMED 处理。
     */
    public EvaluationValue evaluate(RuntimeCallContext context, String experimentId,
            String ordinaryDefaultJson, String ordinaryDefaultSourceJson, String pinnedCandidateId) {
        if (context == null || !context.hasRoot() || !context.hasTarget()
                || experimentId == null || experimentId.isBlank()) {
            throw failure("INVALID_ARGUMENT", "实验取值缺少根上下文、目标或实验编号");
        }
        requireValue(ordinaryDefaultJson, "INVALID_ARGUMENT");
        requireJson(ordinaryDefaultSourceJson, "INVALID_ARGUMENT");
        String pinned = pinnedCandidateId == null ? "" : pinnedCandidateId;
        EvaluateRequest.Builder request = EvaluateRequest.newBuilder()
                .setExperimentId(experimentId)
                .setOrdinaryDefaultJson(ordinaryDefaultJson)
                .setOrdinaryDefaultSourceJson(ordinaryDefaultSourceJson);
        if (!pinned.isEmpty()) {
            request.setPinnedCandidateId(pinned);
        }
        EvaluateReply reply = transport.call(context,
                (service, current) -> service.evaluate(request.setContext(current).build()),
                RacingExperimentClient::actualIdentity);
        EvaluationValue value = reply.getValue();
        requireValue(value.getValueJson(), "PERSISTENCE_UNCONFIRMED");
        if (!value.hasSource()) throw failure("PERSISTENCE_UNCONFIRMED", "实验取值回复缺少实际来源");
        ValueSource source = value.getSource();
        if (!context.getTarget().getTargetScopeInstanceId().equals(source.getConfigurationScopeInstanceId())
                || source.hasConfigurationVersion() && source.getConfigurationVersion() <= 0) {
            throw failure("SCOPE_MISMATCH", "实验取值的来源范围或配置版本无效");
        }
        switch (source.getKind()) {
            case EXPERIMENT -> {
                if (!source.hasConfigurationVersion() || !source.hasCandidateId()
                        || source.getCandidateId().isBlank() || value.getAssignmentId().isBlank()) {
                    throw failure("PERSISTENCE_UNCONFIRMED", "实验候选回复缺少已保存分配或明确版本");
                }
            }
            case ORDINARY_DEFAULT -> {
                if (source.hasCandidateId()) {
                    throw failure("PERSISTENCE_UNCONFIRMED", "普通默认回复不能混入候选身份");
                }
                requireJson(source.getBusinessDefaultSourceJson(), "PERSISTENCE_UNCONFIRMED");
            }
            case ENDED_FIXED -> {
                if (!value.getAssignmentId().isEmpty() || !source.hasConfigurationVersion()
                        || source.hasCandidateId()) {
                    throw failure("PERSISTENCE_UNCONFIRMED", "已结束回复的固定值来源无效");
                }
            }
            default -> throw failure("PERSISTENCE_UNCONFIRMED", "实验取值回复的来源种类无效");
        }
        if (!pinned.isEmpty()) {
            if (source.getKind() != world.willfrog.racing.idl.ValueSourceKind.EXPERIMENT
                    || !source.hasCandidateId() || !pinned.equals(source.getCandidateId())
                    || value.getAssignmentId().isBlank()) {
                throw failure("PERSISTENCE_UNCONFIRMED", "指定候选回复与请求的候选方案不一致或缺少分配编号");
            }
        }
        return value;
    }

    /**
     * 按使用记录编号精确读取一条实验结果反馈（评委分数来源）。
     *
     * <p>入参只有 {@code usage_id}；环境与泳道实例编号取 {@code settings.target()}，不依赖运行上下文。
     * 业务错误原样抛 {@link RacingCallException}（不吞成无记录）；应答缺少分页时按可重试的读取失败抛出；
     * 有分页时返回 {@code rows}，空列表表示该使用编号没有反馈行。</p>
     */
    public List<ExperimentResultRow> readExperimentResultFeedback(String usageId) {
        if (usageId == null || usageId.isBlank()) {
            throw failure("INVALID_ARGUMENT", "读取实验反馈缺少使用记录编号");
        }
        world.willfrog.racing.idl.TargetIdentity target = settings.target();
        QueryExperimentResultRequest request = QueryExperimentResultRequest.newBuilder()
                .setEnvironment(target.getEnvironment())
                .setScopeInstanceId(target.getTargetScopeInstanceId())
                .setUsageId(usageId)
                .setLimit(1)
                .setOffset(0)
                .setIncludeDeleted(false)
                .build();
        QueryExperimentResultReply reply = transport.callForConfiguredTarget(
                service -> service.queryExperimentResult(request),
                RacingExperimentClient::requireResultPage);
        return reply.getPage().getRowsList();
    }

    private static void requireResultPage(QueryExperimentResultReply reply) {
        if (reply.hasError()) {
            throw new RacingCallException(reply.getError());
        }
        if (!reply.hasPage()) {
            throw failure("UNAVAILABLE", "实验结果反馈读取回复缺少分页数据");
        }
    }

    /** 业务错误原样抛出；成功时由传输层核对回执完整。 */
    public ExperimentUsageReceipt recordUsage(RuntimeCallContext context, RecordExperimentUsageRequest request) {
        if (context == null || !context.hasRoot() || !context.hasTarget() || request == null
                || request.getExperimentId().isBlank() || request.getUsageAttemptId().isBlank()
                || request.getAdoptedValueJson().isBlank() || request.getOccurredAt().isBlank()) {
            throw failure("INVALID_ARGUMENT", "使用上报缺少根上下文、实验编号、尝试编号、采用值或发生时间");
        }
        RecordExperimentUsageReply reply = transport.call(context,
                (service, current) -> service.recordExperimentUsage(request.toBuilder().setContext(current).build()),
                RacingExperimentClient::usageIdentity);
        return reply.getReceipt();
    }

    private static RuntimeIdentity actualIdentity(EvaluateReply reply) {
        if (reply.hasError()) throw new RacingCallException(reply.getError());
        if (!reply.hasValue() || !reply.getValue().hasActualTarget()) {
            throw failure("PERSISTENCE_UNCONFIRMED", "实验取值回复没有确认值或实际实例身份");
        }
        return reply.getValue().getActualTarget();
    }

    private static RuntimeIdentity usageIdentity(RecordExperimentUsageReply reply) {
        if (reply.hasError()) throw new RacingCallException(reply.getError());
        if (!reply.hasReceipt() || reply.getReceipt().getUsageId().isBlank() || !reply.hasActualTarget()) {
            throw failure("PERSISTENCE_UNCONFIRMED", "使用上报回复没有确认回执或实际实例身份");
        }
        return reply.getActualTarget();
    }

    private static void requireValue(String value, String code) {
        JsonNode node = requireJson(value, code);
        if (!node.isNumber() && !node.isTextual() && !node.isObject()) {
            throw failure(code, "实验值必须是数字、字符串或JSON对象");
        }
    }

    private static JsonNode requireJson(String value, String code) {
        try {
            JsonNode node = value == null ? null : JSON.readTree(value);
            if (node == null) throw new IllegalArgumentException();
            return node;
        } catch (Exception ex) {
            throw failure(code, "实验值或来源不是完整的JSON");
        }
    }

    private static RacingCallException failure(String code, String message) {
        return RacingCallException.failure(code, message);
    }
}
