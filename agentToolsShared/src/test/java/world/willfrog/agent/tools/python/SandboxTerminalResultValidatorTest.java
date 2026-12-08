package world.willfrog.agent.tools.python;

import org.junit.jupiter.api.Test;
import world.willfrog.agent.tools.sandboxjob.SandboxJobObservability;
import world.willfrog.alphafrogmicro.sandbox.idl.GetTaskResultRequest;
import world.willfrog.alphafrogmicro.sandbox.idl.PythonSandboxService;
import world.willfrog.alphafrogmicro.sandbox.idl.SandboxErrorDetail;
import world.willfrog.alphafrogmicro.sandbox.idl.SandboxHttpErrorCategory;
import world.willfrog.alphafrogmicro.sandbox.idl.SandboxResourceUsage;
import world.willfrog.alphafrogmicro.sandbox.idl.TaskResultResponse;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class SandboxTerminalResultValidatorTest {
    @Test
    void acceptsCanceledBeforeCreateWithStructuredReasonAndExplicitNonRetryable() {
        TaskResultResponse tombstone = TaskResultResponse.newBuilder()
                .setTaskId("task-1").setStatus("CANCELED").setExitCode(-1)
                .setResourceUsage(SandboxResourceUsage.newBuilder()
                        .setResourceClass("UNKNOWN").setExitReason("CANCELED")
                        .setAttributionComplete(false).build())
                .setRetryable(false).build();
        assertThat(SandboxTerminalResultValidator.validate(
                "task-1", "run-1", tombstone, "CANCELED")).isSameAs(tombstone);
    }

    @Test
    void rejectsEmptyCanceledResultWithoutStructuredReasonOrRetryability() {
        TaskResultResponse empty = TaskResultResponse.newBuilder()
                .setTaskId("task-1").setStatus("CANCELED").build();
        assertThat(SandboxTerminalResultValidator.validate(
                "task-1", "run-1", empty, "CANCELED")).isNull();
    }

    @Test
    void rejectsGatewayTerminalWithoutPersistedResultSoCallerEntersResultLostHandling() {
        // 终态任务缺少持久化结果时，网关返回 status=UNKNOWN 与 DOWNSTREAM_FAILURE；
        // 校验器必须拒绝该响应，不能因为携带了任务号与错误文本就把它当成普通脚本失败。
        TaskResultResponse gatewayFailure = TaskResultResponse.newBuilder()
                .setTaskId("task-noresult")
                .setStatus("UNKNOWN")
                .setError("oom")
                .setErrorDetail(SandboxErrorDetail.newBuilder()
                        .setCategory(SandboxHttpErrorCategory.SANDBOX_HTTP_ERROR_CATEGORY_DOWNSTREAM_FAILURE)
                        .build())
                .build();

        assertThat(SandboxTerminalResultValidator.validate(
                "task-noresult", "run-1", gatewayFailure, "FAILED")).isNull();
        assertThat(SandboxTerminalResultValidator.validate(
                "task-noresult", "run-1", gatewayFailure, "CANCELED")).isNull();
        assertThat(SandboxTerminalResultValidator.validate(
                "task-noresult", "run-1", gatewayFailure, "SUCCEEDED")).isNull();

        PythonSandboxService sandboxService = mock(PythonSandboxService.class);
        when(sandboxService.getTaskResult(any(GetTaskResultRequest.class))).thenReturn(gatewayFailure);
        SandboxJobObservability observability = mock(SandboxJobObservability.class);
        PythonSandboxJobRunnerAdapter runnerAdapter =
                new PythonSandboxJobRunnerAdapter(sandboxService, observability);

        assertThat(runnerAdapter.fetchResult("run-1", "task-noresult", "FAILED")).isNull();
        assertThat(runnerAdapter.fetchResult("run-1", "task-noresult", "CANCELED")).isNull();
    }
}
