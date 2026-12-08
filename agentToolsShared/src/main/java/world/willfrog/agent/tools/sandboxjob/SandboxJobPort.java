package world.willfrog.agent.tools.sandboxjob;

import java.util.Objects;

/**
 * 沙箱作业的统一窄接口：提交、查询、停止。
 *
 * <p>本次改造之前，十多个类各自引用 `PythonSandboxService` 与两套请求/响应类型；新增一个
 * 异步工具要改几十处。现在每个工具实现一份本接口，在 {@link SandboxJobAdapterRegistry}
 * 里按工具名（任务类型）登记；调用方只从注册表取端口，不直接依赖沙箱服务的 RPC 类型。</p>
 *
 * <p>三条契约：提交按 {@code operationId} 幂等；查询可以按任务编号直查，也可以按操作号
 * 灾后回查；停止的 {@code cancelRequestId} 由调用方确定性生成，迟到的创建请求靠它幂等。</p>
 */
public interface SandboxJobPort {

    /** 提交一次作业。请求里有完整创建请求的 JSON 时，实现必须原样使用，不得重新组装。 */
    SandboxJobSubmitOutcome submit(SandboxJobSubmitRequest request);

    /**
     * 查询一次作业。
     *
     * <p>按任务编号查询返回状态与（终态时的）结果；按操作号回查用于创建结果不确定或
     * 恢复场景，返回沙箱侧是否找到该作业以及它的任务编号与请求指纹。</p>
     */
    SandboxJobQueryOutcome query(SandboxJobQueryRequest request);

    /** 停止一次作业。按操作号停止时允许写取消墓碑；按任务编号停止用于已确认的作业。 */
    SandboxJobStopOutcome stop(SandboxJobStopRequest request);

    /**
     * 提交输入。
     *
     * @param operationId       外部作业身份，沙箱按它去重
     * @param requestFingerprint canonical 请求指纹，绑定本次入参
     * @param createRequestJson 完整创建请求的 JSON；空串表示由工具按自己的上下文现场组装
     */
    record SandboxJobSubmitRequest(String operationId, String requestFingerprint,
                                   String createRequestJson) {
        public SandboxJobSubmitRequest {
            operationId = requireText(operationId, "operationId");
            requestFingerprint = requireText(requestFingerprint, "requestFingerprint");
            createRequestJson = createRequestJson == null ? "" : createRequestJson;
        }
    }

    /**
     * 提交结果。
     *
     * @param taskId              沙箱确认的任务编号；没有确认时为空串
     * @param error               沙箱返回的错误文本；没有错误时为空串
     * @param workspaceRefusalCode 工作区拒绝码；不是工作区拒绝时为空串
     * @param requestFingerprint  沙箱答复里的请求指纹；答复没有该字段时为空串
     */
    record SandboxJobSubmitOutcome(String taskId, String error, String workspaceRefusalCode,
                                   String requestFingerprint) {
    }

    /**
     * 查询输入：任务编号与操作号二选一。
     */
    record SandboxJobQueryRequest(String taskId, String operationId) {
        public SandboxJobQueryRequest {
            boolean hasTask = taskId != null && !taskId.isBlank();
            boolean hasOperation = operationId != null && !operationId.isBlank();
            if (hasTask == hasOperation) {
                throw new IllegalArgumentException("查询必须且只能给出任务编号或操作号之一");
            }
        }

        public static SandboxJobQueryRequest byTaskId(String taskId) {
            return new SandboxJobQueryRequest(requireText(taskId, "taskId"), null);
        }

        public static SandboxJobQueryRequest byOperationId(String operationId) {
            return new SandboxJobQueryRequest(null, requireText(operationId, "operationId"));
        }

        public boolean byTaskId() {
            return taskId != null && !taskId.isBlank();
        }
    }

    /**
     * 查询结果。
     *
     * @param found              按操作号回查时沙箱是否找到了该作业；按任务编号直查时恒为 true
     * @param taskId             任务编号；未找到时为空串
     * @param requestFingerprint 回查答复里的请求指纹；没有该字段时为空串
     * @param statusName         状态名；按操作号回查且未找到时为空串
     * @param error              答复里与任务业务结果无关的错误文本（如任务失败原因）；没有为空串
     * @param errorDetailPresent 答复是否带了结构化的错误详情。它与 {@code error} 分开记：
     *                           任务失败的 {@code error} 是业务结果，错误详情才表示这次往返本身出了问题
     * @param finishedAt         沙箱给出的完成时刻原文；没有为空串
     * @param terminal           终态结果视图；非终态或未找到时为 null
     */
    record SandboxJobQueryOutcome(boolean found, String taskId, String requestFingerprint,
                                  String statusName, String error, boolean errorDetailPresent,
                                  String finishedAt, SandboxTerminalResultView terminal) {
        public SandboxJobQueryOutcome {
            taskId = taskId == null ? "" : taskId;
            requestFingerprint = requestFingerprint == null ? "" : requestFingerprint;
            statusName = statusName == null ? "" : statusName;
            error = error == null ? "" : error;
            finishedAt = finishedAt == null ? "" : finishedAt;
        }
    }

    /**
     * 停止输入：任务编号与操作号二选一，操作号停止必须带请求指纹。
     *
     * @param cancelRequestId 调用方确定性生成的取消请求身份，用于迟到 RPC 幂等
     * @param reason          取消原因，写入沙箱侧记录
     */
    record SandboxJobStopRequest(String taskId, String operationId, String requestFingerprint,
                                 String cancelRequestId, String reason) {
        public SandboxJobStopRequest {
            boolean hasTask = taskId != null && !taskId.isBlank();
            boolean hasOperation = operationId != null && !operationId.isBlank();
            if (hasTask == hasOperation) {
                throw new IllegalArgumentException("停止必须且只能给出任务编号或操作号之一");
            }
            if (hasOperation && (requestFingerprint == null || requestFingerprint.isBlank())) {
                throw new IllegalArgumentException("按操作号停止必须带请求指纹");
            }
            cancelRequestId = requireText(cancelRequestId, "cancelRequestId");
            reason = reason == null ? "" : reason;
        }

        public static SandboxJobStopRequest byOperation(String operationId, String requestFingerprint,
                                                        String cancelRequestId, String reason) {
            return new SandboxJobStopRequest(null, requireText(operationId, "operationId"),
                    requireText(requestFingerprint, "requestFingerprint"), cancelRequestId, reason);
        }

        public static SandboxJobStopRequest byTaskId(String taskId, String cancelRequestId, String reason) {
            return new SandboxJobStopRequest(requireText(taskId, "taskId"), null, null,
                    cancelRequestId, reason);
        }
    }

    /**
     * 停止结果。
     *
     * @param taskId       沙箱确认的任务编号；没有确认时为空串
     * @param outcomeName  沙箱取消结果枚举名，仅用于日志与判断是否「查无作业」
     * @param error        沙箱返回的错误文本；没有错误时为空串
     * @param errorCategory 结构化错误详情的分类名（如冲突、参数非法）；没有错误详情时为空串。
     *                      调用方据此区分「这次往返暂时不可用」与「沙箱明确拒绝了这个身份」
     */
    record SandboxJobStopOutcome(String taskId, String outcomeName, String error,
                                 String errorCategory) {
        public SandboxJobStopOutcome {
            taskId = taskId == null ? "" : taskId;
            outcomeName = outcomeName == null ? "" : outcomeName;
            error = error == null ? "" : error;
            errorCategory = errorCategory == null ? "" : errorCategory;
        }

        /** 没有结构化错误详情的写法。 */
        public SandboxJobStopOutcome(String taskId, String outcomeName, String error) {
            this(taskId, outcomeName, error, "");
        }

        /** 这次答复是不是结构化错误详情指出的身份冲突或参数非法。 */
        public boolean identityRejected() {
            return "SANDBOX_HTTP_ERROR_CATEGORY_CONFLICT".equals(errorCategory)
                    || "SANDBOX_HTTP_ERROR_CATEGORY_INVALID_ARGUMENT".equals(errorCategory);
        }
    }

    private static String requireText(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + "不能为空");
        }
        return Objects.requireNonNull(value);
    }
}
