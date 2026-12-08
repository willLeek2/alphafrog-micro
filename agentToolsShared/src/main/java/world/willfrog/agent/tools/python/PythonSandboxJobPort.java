package world.willfrog.agent.tools.python;

import world.willfrog.agent.tools.sandboxjob.SandboxJobObservability;
import world.willfrog.agent.tools.sandboxjob.SandboxJobPort;
import world.willfrog.agent.tools.sandboxjob.SandboxTerminalResultView;
import world.willfrog.alphafrogmicro.sandbox.idl.CancelTaskRequest;
import world.willfrog.alphafrogmicro.sandbox.idl.CancelTaskResponse;
import world.willfrog.alphafrogmicro.sandbox.idl.ExecuteRequest;
import world.willfrog.alphafrogmicro.sandbox.idl.ExecuteResponse;
import world.willfrog.alphafrogmicro.sandbox.idl.GetTaskByOperationIdResponse;
import world.willfrog.alphafrogmicro.sandbox.idl.GetTaskStatusRequest;
import world.willfrog.alphafrogmicro.sandbox.idl.OperationCancelTarget;
import world.willfrog.alphafrogmicro.sandbox.idl.PythonSandboxService;
import world.willfrog.alphafrogmicro.sandbox.idl.TaskIdCancelTarget;
import world.willfrog.alphafrogmicro.sandbox.idl.TaskStatusResponse;

import java.util.Set;

/**
 * Python 沙箱的统一作业端口：executePython 与 executeQuery 共用同一套沙箱 RPC 面。
 *
 * <p>两个工具发送的都是同一种创建请求，只是渲染出来的运行器脚本不同；因此一份端口实现
 * 就能同时服务两种任务类型，按任务类型分别登记两次即可。创建、状态与终态的判定复用
 * {@link PythonSandboxJobRunnerAdapter}（沙箱答复的裁决口径与既有实现逐字一致），
 * 请求重放复用 {@link PythonSandboxJobRequestAdapter}，调用方不需要认识任何沙箱 RPC 类型。</p>
 */
public final class PythonSandboxJobPort implements SandboxJobPort {

    /** 到了这几个状态，沙箱侧不会再有变化，可以取终态结果。 */
    private static final Set<String> RESULT_BEARING_STATUSES =
            Set.of("SUCCEEDED", "FAILED", "CANCELED", "RESULT_LOST");

    private final PythonSandboxService sandbox;
    private final PythonSandboxJobRequestAdapter requestAdapter;
    private final PythonSandboxJobRunnerAdapter runner;
    private final SandboxJobObservability observability;

    public PythonSandboxJobPort(PythonSandboxService sandbox,
                                PythonSandboxJobRequestAdapter requestAdapter,
                                PythonSandboxJobRunnerAdapter runner,
                                SandboxJobObservability observability) {
        this.sandbox = sandbox;
        this.requestAdapter = requestAdapter;
        this.runner = runner;
        this.observability = observability;
    }

    @Override
    public SandboxJobSubmitOutcome submit(SandboxJobSubmitRequest request) {
        if (request.createRequestJson().isBlank()) {
            throw new IllegalArgumentException("端口提交必须带完整创建请求，不能按现场上下文重新组装");
        }
        ExecuteRequest createRequest = requestAdapter.parseStoredCreateRequest(request.createRequestJson());
        if (!request.operationId().equals(createRequest.getOperationId())) {
            throw new IllegalArgumentException("提交的操作身份与创建请求不一致");
        }
        installDebugRpcAttachments();
        ExecuteResponse response = sandbox.createTask(createRequest);
        if (response == null) {
            return new SandboxJobSubmitOutcome("", "empty create response", "", "");
        }
        String refusal = runner.workspaceRefusalCodeOf(response);
        return new SandboxJobSubmitOutcome(
                text(response.getTaskId()),
                errorOf(response.getError(), response.hasErrorDetail()),
                refusal == null ? "" : refusal,
                text(response.getRequestFingerprint()));
    }

    @Override
    public SandboxJobQueryOutcome query(SandboxJobQueryRequest request) {
        if (request.byTaskId()) {
            return queryByTaskId(request.taskId());
        }
        return queryByOperation(request.operationId());
    }

    @Override
    public SandboxJobStopOutcome stop(SandboxJobStopRequest request) {
        installDebugRpcAttachments();
        CancelTaskRequest.Builder builder = CancelTaskRequest.newBuilder()
                .setCancelRequestId(request.cancelRequestId())
                .setReason(request.reason());
        if (request.taskId() != null && !request.taskId().isBlank()) {
            builder.setByTaskId(TaskIdCancelTarget.newBuilder().setTaskId(request.taskId()));
        } else {
            builder.setByOperation(OperationCancelTarget.newBuilder()
                    .setOperationId(request.operationId())
                    .setRequestFingerprint(request.requestFingerprint()));
        }
        CancelTaskResponse response = sandbox.cancelTask(builder.build());
        if (response == null) {
            return new SandboxJobStopOutcome("", "", "empty cancel response");
        }
        return new SandboxJobStopOutcome(
                text(response.getTaskId()),
                response.getOutcome() == null ? "" : response.getOutcome().name(),
                text(response.getError()),
                response.hasErrorDetail() ? response.getErrorDetail().getCategory().name() : "");
    }

    private SandboxJobQueryOutcome queryByTaskId(String taskId) {
        installDebugRpcAttachments();
        TaskStatusResponse status = sandbox.getTaskStatus(
                GetTaskStatusRequest.newBuilder().setTaskId(taskId).build());
        if (status == null) {
            return new SandboxJobQueryOutcome(true, taskId, "", "", "", false, "", null);
        }
        String statusName = text(status.getStatus());
        SandboxTerminalResultView terminal = null;
        if (RESULT_BEARING_STATUSES.contains(statusName)) {
            terminal = runner.fetchResult("", taskId, statusName);
        }
        String responseTaskId = status.getTaskId().isBlank() ? taskId : status.getTaskId();
        return new SandboxJobQueryOutcome(true, responseTaskId, "", statusName,
                text(status.getError()), status.hasErrorDetail(), text(status.getFinishedAt()), terminal);
    }

    private SandboxJobQueryOutcome queryByOperation(String operationId) {
        installDebugRpcAttachments();
        GetTaskByOperationIdResponse lookup;
        try {
            lookup = runner.lookupRaw(operationId);
        } catch (RuntimeException failure) {
            return new SandboxJobQueryOutcome(false, "", "", "", failure.getMessage() == null
                    ? "operation lookup failed" : failure.getMessage(), false, "", null);
        }
        if (lookup == null) {
            return new SandboxJobQueryOutcome(false, "", "", "", "empty operation lookup", false, "", null);
        }
        return new SandboxJobQueryOutcome(
                lookup.getFound(),
                text(lookup.getTaskId()),
                text(lookup.getRequestFingerprint()),
                text(lookup.getStatus()),
                text(lookup.getError()),
                lookup.hasErrorDetail(),
                "",
                null);
    }

    private void installDebugRpcAttachments() {
        if (observability != null) {
            observability.installDebugRpcAttachments();
        }
    }

    /**
     * 创建答复的错误文本。
     *
     * <p>创建结果的契约只有「成功或不可用」两档：结构化错误详情没有文本字段，但它同样表示
     * 这次创建没被证实，所以给一个稳定的非空文本，调用方按「暂不可用」处理。</p>
     */
    private static String errorOf(String error, boolean hasErrorDetail) {
        if (error != null && !error.isBlank()) {
            return error;
        }
        return hasErrorDetail ? "sandbox_error_detail" : "";
    }

    private static String text(String value) {
        return value == null ? "" : value;
    }
}
