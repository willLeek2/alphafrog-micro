package world.willfrog.agentlangchain.execution;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import world.willfrog.agent.platform.asynctask.AsyncToolTask;
import world.willfrog.agent.platform.asynctask.AsyncToolTaskStore;
import world.willfrog.agent.platform.dataanalysis.CanonicalSandboxCreateSpec;
import world.willfrog.agent.platform.dataanalysis.DataAnalysisResourceClass;
import world.willfrog.agent.platform.service.AgentPromptService;
import world.willfrog.agent.platform.wait.WaitMemberDispatchProof;
import world.willfrog.agent.platform.workitem.NodeWorkItemIdentity;
import world.willfrog.alphafrogmicro.common.racing.prompt.PromptText;
import world.willfrog.alphafrogmicro.common.racing.prompt.PromptVersionSource;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class PythonRepairRoundPlannerTest {

    private static final NodeWorkItemIdentity IDENTITY =
            new NodeWorkItemIdentity("run-1", 0, "todo-1", 0, 3);
    private static final String TOOL = "executePython";

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final AsyncToolTaskStore tasks = mock(AsyncToolTaskStore.class);
    private final AgentPromptService promptService = mock(AgentPromptService.class);
    private final PythonRepairRoundPlanner planner =
            new PythonRepairRoundPlanner(tasks, objectMapper, promptService);

    @Test
    void noTaskRowsMeansNoRepairRound() {
        when(tasks.listRecentByNodeAttempt(anyString(), anyInt(), anyString(), anyInt(), eq(TOOL), anyInt()))
                .thenReturn(List.of());

        PythonRepairRound round = planner.plan(IDENTITY);

        assertThat(round).isInstanceOf(PythonRepairRound.None.class);
        assertThat(((PythonRepairRound.None) round).context()).isNull();
    }

    @Test
    void repairableLatestFailureStartsFirstRepairRound() {
        stubPrompt();
        when(tasks.listRecentByNodeAttempt(anyString(), anyInt(), anyString(), anyInt(), eq(TOOL), anyInt()))
                .thenReturn(List.of(failedRow(3L, "NON_ZERO_EXIT", false, true)));

        PythonRepairRound round = planner.plan(IDENTITY);

        assertThat(round).isInstanceOf(PythonRepairRound.Repair.class);
        PythonRepairRound.Repair repair = (PythonRepairRound.Repair) round;
        assertThat(repair.attempt()).isEqualTo(1);
        assertThat(repair.roundStart()).as("最新一条派发行就是这次失败，轮次从这一段开始").isTrue();
        assertThat(repair.instruction()).as("轮次开始要带修复说明").isNotNull();
        assertThat(repair.eventMetadata())
                .containsEntry("python_repair_attempt", 1)
                .containsEntry("failed_request_count", 1)
                .containsEntry("exit_reason", "NON_ZERO_EXIT");
        assertThat(repair.context().failedRequestFingerprints()).hasSize(1);
        assertThat(repair.instruction().sources()).isNotEmpty();
    }

    @Test
    void refusedReplayAfterRepairableFailureStaysInTheSameRepairRound() {
        when(tasks.listRecentByNodeAttempt(anyString(), anyInt(), anyString(), anyInt(), eq(TOOL), anyInt()))
                .thenReturn(List.of(
                        // 最新一条是派发前就被拒绝的行（原样重放被拦下）：请求快照为空，不算一次派发。
                        refusedRow(4L, "REPEATED_FAILED_PYTHON_ATTEMPT"),
                        failedRow(3L, "NON_ZERO_EXIT", false, true)));

        PythonRepairRound round = planner.plan(IDENTITY);

        assertThat(round).isInstanceOf(PythonRepairRound.Repair.class);
        PythonRepairRound.Repair repair = (PythonRepairRound.Repair) round;
        assertThat(repair.attempt()).as("拒绝行不增加修复次数").isEqualTo(1);
        assertThat(repair.roundStart()).as("轮次已经在上一段开始，这一段不重复开始").isFalse();
        assertThat(repair.instruction()).as("续段不重复追加修复说明").isNull();
        assertThat(repair.context().failedRequestFingerprints()).hasSize(1);
    }

    @Test
    void thirdRepairableFailureIsExhausted() {
        when(tasks.listRecentByNodeAttempt(anyString(), anyInt(), anyString(), anyInt(), eq(TOOL), anyInt()))
                .thenReturn(List.of(
                        failedRow(5L, "NON_ZERO_EXIT", false, true),
                        failedRow(4L, "NON_ZERO_EXIT", false, true),
                        failedRow(3L, "NON_ZERO_EXIT", false, true)));

        PythonRepairRound round = planner.plan(IDENTITY);

        assertThat(round).isInstanceOf(PythonRepairRound.Exhausted.class);
        PythonRepairRound.Exhausted exhausted = (PythonRepairRound.Exhausted) round;
        assertThat(exhausted.reasonCode()).isEqualTo("python_repair_exhausted");
        assertThat(exhausted.failureMetadata())
                .containsEntry("python_repair_exhausted", true)
                .containsEntry("max_attempts", 3)
                .containsEntry("failed_request_count", 3)
                .containsEntry("python_repair_attempt", 2);
    }

    @Test
    void nonRepairableTerminalFailureEndsTheNode() {
        when(tasks.listRecentByNodeAttempt(anyString(), anyInt(), anyString(), anyInt(), eq(TOOL), anyInt()))
                .thenReturn(List.of(failedRow(3L, "TIMEOUT", false, false)));

        PythonRepairRound round = planner.plan(IDENTITY);

        assertThat(round).isInstanceOf(PythonRepairRound.TerminalFailure.class);
        assertThat(((PythonRepairRound.TerminalFailure) round).reasonCode())
                .isEqualTo("external_tool_terminal_failure");
    }

    @Test
    void frameworkFailureWithoutSandboxTerminalFactsContinuesToTheModel() {
        when(tasks.listRecentByNodeAttempt(anyString(), anyInt(), anyString(), anyInt(), eq(TOOL), anyInt()))
                .thenReturn(List.of(row(3L, "FAILED", resultJson(false, "DATA_ANALYSIS_TASK_TOO_LARGE", null, null))));

        PythonRepairRound round = planner.plan(IDENTITY);

        assertThat(round).isInstanceOf(PythonRepairRound.None.class);
        // 基础设施失败也进指纹集合（不参与次数），这样同一份代码再提交时仍会被拦住。
        assertThat(((PythonRepairRound.None) round).context().failedRequestFingerprints()).hasSize(1);
    }

    @Test
    void successfulLatestRowContinuesButKeepsTheFingerprintGuard() {
        stubPrompt();
        when(tasks.listRecentByNodeAttempt(anyString(), anyInt(), anyString(), anyInt(), eq(TOOL), anyInt()))
                .thenReturn(List.of(
                        row(4L, "SUCCEEDED", resultJson(true, null, null, null)),
                        failedRow(3L, "NON_ZERO_EXIT", false, true)));

        PythonRepairRound round = planner.plan(IDENTITY);

        assertThat(round).isInstanceOf(PythonRepairRound.None.class);
        assertThat(((PythonRepairRound.None) round).context().failedRequestFingerprints()).hasSize(1);
    }

    private void stubPrompt() {
        PromptVersionSource source = new PromptVersionSource(
                "test", "scope", "prompt", 1L, "purpose", null, null, null, null, null, null, null);
        when(promptService.pythonRepairStageInstructionText())
                .thenReturn(new PromptText("修复阶段说明", List.of(source)));
        when(promptService.pythonRepairContextInstructionText(
                anyString(), anyString(), anyString(), anyString(), anyString(),
                anyString(), anyString(), anyString()))
                .thenReturn(new PromptText("修复失败事实", List.of(source)));
    }

    /** 一条沙箱真实终态失败行：结果载荷里带结束分类，请求快照里带可重算的 canonical 规格。 */
    private AsyncToolTask failedRow(long jobId, String exitReason, boolean retryable, boolean repairPending) {
        return row(jobId, "FAILED", resultJson(false, "PYTHON_EXECUTION_FAILED", exitReason, retryable, repairPending));
    }

    /** 派发前就被拒绝的行：成员行落库时请求快照还是空对象，没有真正发给沙箱。 */
    private AsyncToolTask refusedRow(long jobId, String errorCode) {
        AsyncToolTask row = new AsyncToolTask();
        row.setJobId(jobId);
        row.setState("FAILED");
        row.setToolName(TOOL);
        row.setResultRefJson(resultJson(false, errorCode, null, null));
        row.setRequestJson("{}");
        return row;
    }

    private AsyncToolTask row(long jobId, String state, String resultJson) {
        AsyncToolTask row = new AsyncToolTask();
        row.setJobId(jobId);
        row.setState(state);
        row.setToolName(TOOL);
        row.setResultRefJson(resultJson);
        row.setRequestJson(requestJson(jobId));
        return row;
    }

    private String resultJson(boolean success, String errorCode, String exitReason, Boolean retryable) {
        return resultJson(success, errorCode, exitReason, retryable, null);
    }

    private String resultJson(boolean success, String errorCode, String exitReason, Boolean retryable,
                              Boolean repairPending) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("toolName", TOOL);
        payload.put("status", success ? "SUCCEEDED" : "FAILED");
        payload.put("output", success ? "ok" : "错误输出");
        if (errorCode != null) {
            payload.put("errorCode", errorCode);
        }
        if (exitReason != null) {
            payload.put("exit_reason", exitReason);
        }
        if (retryable != null) {
            payload.put("retryable", retryable);
        }
        if (repairPending != null) {
            payload.put("repair_pending", repairPending);
        }
        try {
            return objectMapper.writeValueAsString(payload);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    /**
     * 派发证明：canonical 规格里的操作标识随任务行变化，判重指纹把它排除掉；
     * 代码摘要也随行号变化，模拟每一轮修复都换了代码，三条失败行因此得到三个不同指纹。
     */
    private String requestJson(long jobId) {
        CanonicalSandboxCreateSpec spec = new CanonicalSandboxCreateSpec(
                CanonicalSandboxCreateSpec.CURRENT_SCHEMA_VERSION,
                "op-" + jobId,
                "sha256:" + "%064d".formatted(jobId),
                "sha256:" + "2".repeat(64),
                DataAnalysisResourceClass.STANDARD,
                1024L * 1024L,
                30_000L,
                "runtime-1",
                "sha256:" + "3".repeat(64),
                "sha256:" + "4".repeat(64));
        try {
            WaitMemberDispatchProof proof = new WaitMemberDispatchProof(
                    WaitMemberDispatchProof.REPLAYABLE_SCHEMA_VERSION,
                    "op-" + jobId,
                    "task-" + jobId,
                    "sha256:" + "5".repeat(64),
                    objectMapper.writeValueAsString(spec),
                    "{}",
                    "{}",
                    "2026-12-07T00:00:00Z",
                    "{\"code\":\"print(1)\"}");
            return proof.toJson(objectMapper);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
