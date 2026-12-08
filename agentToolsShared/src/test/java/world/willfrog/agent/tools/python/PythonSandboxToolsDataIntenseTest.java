package world.willfrog.agent.tools.python;

import static world.willfrog.agent.tools.support.ToolPromptTestFixture.configure;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import world.willfrog.agent.platform.context.AgentContext;
import world.willfrog.agent.platform.dataanalysis.*;
import world.willfrog.agent.platform.wait.WaitGroupMemberExecutionContext;
import world.willfrog.agent.platform.wait.WaitGroupMemberPendingException;
import world.willfrog.agent.platform.wait.WaitGroupStore;
import world.willfrog.agent.platform.wait.WaitMemberDispatchProof;
import world.willfrog.agent.workflow.AgentRunDatasetEntry;
import world.willfrog.agent.workflow.AgentRunDatasetRegistry;
import world.willfrog.agent.workflow.AgentRunDatasetSnapshot;
import world.willfrog.alphafrogmicro.sandbox.idl.*;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/**
 * 第二版等待成员的 Python 派发：用挂起时落库的身份建任务，不写运行级记录。
 *
 * <p>第一版的执行中/轮询/锚点用例随本次改造删除；这里只覆盖成员上下文里的创建裁决、
 * 工作区拒绝与派发前落库失败。</p>
 */
class PythonSandboxToolsDataIntenseTest {

    /**
     * 成员行上的外部作业身份。
     *
     * <p>它的形态就是「runId + 持久调用身份 + 轮次」，与工具层按成员上下文拼出来的值一致；
     * 不一致时工具层什么都不做（有一条用例专门证明这件事）。</p>
     */
    private static final String EXPECTED_MEMBER_OPERATION = "run-test:call-1--wi-0000:1";

    @TempDir Path tempDir;

    private PythonSandboxTools tools;
    private PythonSandboxService sandbox;
    private DataAnalysisCapacityService capacity;
    private WaitGroupStore waitGroupStore;
    private DataAnalysisTerminalRecorder recorder;
    private AgentRunDatasetRegistry registry;

    @BeforeEach
    void setUp() throws Exception {
        ObjectMapper objectMapper = new ObjectMapper().findAndRegisterModules();
        tools = configure(new PythonSandboxTools(objectMapper));
        world.willfrog.agent.platform.service.PythonRiskReviewService review =
                mock(world.willfrog.agent.platform.service.PythonRiskReviewService.class);
        inject("pythonRiskReviewService", review);
        when(review.evaluate(any(), any(), any())).thenReturn(
                new world.willfrog.agent.platform.service.PythonRiskReviewService.Evaluation(true, null, false));
        sandbox = mock(PythonSandboxService.class);
        capacity = mock(DataAnalysisCapacityService.class);
        waitGroupStore = mock(WaitGroupStore.class);
        recorder = mock(DataAnalysisTerminalRecorder.class);
        registry = mock(AgentRunDatasetRegistry.class);
        inject("pythonSandboxService", sandbox);
        inject("agentRunDatasetRegistry", registry);
        inject("dataAnalysisCapacityService", capacity);
        inject("waitGroupStore", waitGroupStore);
        inject("dataAnalysisCapacityProperties", new DataAnalysisCapacityProperties());
        inject("dataAnalysisTerminalRecorder", recorder);
        inject("fastPathMs", 5L);
        when(waitGroupStore.recordMemberPreparing(anyLong(), anyString(), anyString(), anyString()))
                .thenReturn(true);
        AgentContext.setRunId("run-test");
        AgentContext.setToolCallId("call-1");
        AgentContext.setTodoContext("todo-1", 1);
        AgentContext.setWorkflow("linear");
    }

    @AfterEach
    void tearDown() {
        AgentContext.clear();
    }

    // ==================== 等待成员：用预计算身份建任务，不写 Run 级进度记录 ====================

    @Test
    void aWaitGroupMemberCreatesOneTaskUnderThePersistedIdentityAndSkipsTheRunLevelRecord() throws Exception {
        fixtureDataset();
        when(capacity.reserve(any(), any())).thenReturn(preparingReservation(EXPECTED_MEMBER_OPERATION));
        when(sandbox.createTask(any())).thenAnswer(invocation -> {
            ExecuteRequest request = invocation.getArgument(0);
            return ExecuteResponse.newBuilder().setTaskId("task-wg")
                    .setRequestFingerprint(request.getRequestFingerprint()).build();
        });

        WaitGroupMemberPendingException pending = assertThrows(WaitGroupMemberPendingException.class,
                () -> invokeAsWaitGroupMember("print(1)", "1"));

        assertThat(pending.getOperationId()).isEqualTo(EXPECTED_MEMBER_OPERATION);
        assertThat(pending.getTaskId()).isEqualTo("task-wg");
        ArgumentCaptor<ExecuteRequest> request = ArgumentCaptor.forClass(ExecuteRequest.class);
        verify(sandbox).createTask(request.capture());
        assertThat(request.getValue().getOperationId())
                .as("沙箱任务用的是整组落库时写进成员行的身份")
                .isEqualTo(EXPECTED_MEMBER_OPERATION);
        assertThat(request.getValue().getRequestFingerprint()).startsWith("sha256:");
        assertThat(request.getValue().getEstimatedRows()).isEqualTo(2L);
        assertThat(pending.getProof().operationId()).isEqualTo(EXPECTED_MEMBER_OPERATION);
        assertThat(pending.getProof().taskConfirmed()).isTrue();
        assertThat(pending.getProof().reservationJson()).contains("TASK_ATTACHED");
        assertThat(pending.getProof().estimateJson()).contains("\"estimatedRows\":2");
        ArgumentCaptor<String> savedProofJson = ArgumentCaptor.forClass(String.class);
        org.mockito.InOrder dispatchOrder = inOrder(waitGroupStore, sandbox);
        dispatchOrder.verify(waitGroupStore).recordMemberPreparing(anyLong(), anyString(),
                eq(EXPECTED_MEMBER_OPERATION), savedProofJson.capture());
        dispatchOrder.verify(sandbox).createTask(request.getValue());
        WaitMemberDispatchProof saved = WaitMemberDispatchProof.fromJson(
                new ObjectMapper(), savedProofJson.getValue()).orElseThrow();
        assertThat(saved.replayable()).isTrue();
        ExecuteRequest.Builder frozen = ExecuteRequest.newBuilder();
        com.google.protobuf.util.JsonFormat.parser().merge(saved.createRequestJson(), frozen);
        assertThat(frozen.build()).isEqualTo(request.getValue());
    }

    @Test
    void aWaitGroupMemberWhoseIdentityDoesNotMatchThePersistedOneCreatesNothing() throws Exception {
        fixtureDataset();

        // 成员行上写着另一个身份：拼出来的值与它对不上，这次调用什么都不做。
        String output = invokeAsWaitGroupMember("print(1)", "1", "run-test:someone-else:1");

        assertThat(output).contains("\"ok\":false").contains("WAIT_GROUP_OPERATION_IDENTITY_MISMATCH");
        verify(sandbox, never()).createTask(any());
        verify(capacity, never()).reserve(any(), any());
    }

    @Test
    void aWaitGroupMemberWhoseCreateOutcomeIsUnknownKeepsTheReservationAndTheAbsentTaskId() throws Exception {
        fixtureDataset();
        when(capacity.reserve(any(), any())).thenReturn(preparingReservation(EXPECTED_MEMBER_OPERATION));
        when(sandbox.createTask(any())).thenThrow(new IllegalStateException("网关超时"));
        // 回查也失败：既拿到不确认，也拿不到「没建出来」的证明。
        when(sandbox.getTaskByOperationId(any())).thenThrow(new IllegalStateException("网关还是不通"));

        WaitGroupMemberPendingException pending = assertThrows(WaitGroupMemberPendingException.class,
                () -> invokeAsWaitGroupMember("print(1)", "1"));

        assertThat(pending.getTaskId()).as("任务编号还没证实就不写一个出来").isNull();
        assertThat(pending.getProof().taskConfirmed()).isFalse();
        assertThat(pending.getProof().reservationJson())
                .as("名额还留着，不能猜着释放").contains("PREPARING");
        verify(capacity, never()).releaseReservation(any());
    }

    @Test
    void anAuthoritativeAbsentCreateLeavesSettlementToTheReceiver() throws Exception {
        fixtureDataset();
        when(capacity.reserve(any(), any())).thenReturn(preparingReservation(EXPECTED_MEMBER_OPERATION));
        when(sandbox.createTask(any())).thenThrow(new IllegalStateException("网关拒绝"));
        when(sandbox.getTaskByOperationId(any())).thenReturn(
                GetTaskByOperationIdResponse.newBuilder().setFound(false).build());

        WaitGroupMemberPendingException pending = assertThrows(WaitGroupMemberPendingException.class,
                () -> invokeAsWaitGroupMember("print(1)", "1"));

        assertThat(pending.getTaskId()).isNull();
        assertThat(pending.getProof().reservationJson()).contains("PREPARING");
        verify(capacity, never()).releaseReservation(any());
    }

    @Test
    void aWorkspaceRefusalWithNoExistingTaskIsSavedForExplicitMemberFailure() throws Exception {
        fixtureDataset();
        when(capacity.reserve(any(), any())).thenReturn(preparingReservation(EXPECTED_MEMBER_OPERATION));
        when(sandbox.createTask(any())).thenReturn(ExecuteResponse.newBuilder()
                .setWorkspaceResult(WorkspaceResult.WORKSPACE_DIRTY).build());
        when(sandbox.getTaskByOperationId(any())).thenReturn(
                GetTaskByOperationIdResponse.newBuilder().setFound(false).build());
        when(waitGroupStore.recordMemberWorkspaceRefusal(anyLong(), anyString(),
                eq(EXPECTED_MEMBER_OPERATION), anyString(), anyString())).thenReturn(true);

        WaitGroupMemberPendingException pending = assertThrows(WaitGroupMemberPendingException.class,
                () -> invokeAsWaitGroupMember("print(1)", "1"));

        assertThat(pending.getProof().workspaceRefusalCode()).isEqualTo("WORKSPACE_DIRTY");
        assertThat(pending.getProof().taskId()).isNull();
        verify(waitGroupStore).recordMemberWorkspaceRefusal(anyLong(), anyString(),
                eq(EXPECTED_MEMBER_OPERATION), anyString(), argThat(saved ->
                        saved.contains("WORKSPACE_DIRTY") && saved.contains("createRequestJson")));
        verify(capacity, never()).releaseReservation(any());
    }

    @Test
    void aWorkspaceRefusalCannotHideAnAlreadyAcceptedTask() throws Exception {
        fixtureDataset();
        when(capacity.reserve(any(), any())).thenReturn(preparingReservation(EXPECTED_MEMBER_OPERATION));
        when(capacity.restoreReservation(any())).thenReturn(DataAnalysisRestoreOutcome.ADDED);
        AtomicReference<ExecuteRequest> original = new AtomicReference<>();
        when(sandbox.createTask(any())).thenAnswer(invocation -> {
            original.set(invocation.getArgument(0));
            return ExecuteResponse.newBuilder()
                    .setWorkspaceResult(WorkspaceResult.WORKSPACE_DIRTY).build();
        });
        when(sandbox.getTaskByOperationId(any())).thenAnswer(invocation ->
                GetTaskByOperationIdResponse.newBuilder().setFound(true)
                    .setTaskId("task-before-dirty")
                    .setRequestFingerprint(original.get().getRequestFingerprint()).build());

        WaitGroupMemberPendingException pending = assertThrows(WaitGroupMemberPendingException.class,
                () -> invokeAsWaitGroupMember("print(1)", "1"));

        assertThat(pending.getTaskId()).isEqualTo("task-before-dirty");
        verify(waitGroupStore, never()).recordMemberWorkspaceRefusal(anyLong(), anyString(),
                anyString(), anyString(), anyString());
    }

    @Test
    void anErrorResponseCannotBeTreatedAsNoTaskWhenLookupIsUncertain() throws Exception {
        fixtureDataset();
        when(capacity.reserve(any(), any())).thenReturn(preparingReservation(EXPECTED_MEMBER_OPERATION));
        when(sandbox.createTask(any())).thenReturn(ExecuteResponse.newBuilder()
                .setError("gateway timeout after dispatch").build());
        when(sandbox.getTaskByOperationId(any())).thenReturn(GetTaskByOperationIdResponse.newBuilder()
                .setFound(false)
                .setErrorDetail(SandboxErrorDetail.newBuilder().build())
                .build());

        WaitGroupMemberPendingException pending = assertThrows(WaitGroupMemberPendingException.class,
                () -> invokeAsWaitGroupMember("print(1)", "1"));

        assertThat(pending.getTaskId()).isNull();
        verify(capacity, never()).releaseReservation(any());
        verify(sandbox).getTaskByOperationId(argThat(request ->
                EXPECTED_MEMBER_OPERATION.equals(request.getOperationId())));
    }

    @Test
    void anErrorResponseCanBeConfirmedByTheStableOperationIdentity() throws Exception {
        fixtureDataset();
        when(capacity.reserve(any(), any())).thenReturn(preparingReservation(EXPECTED_MEMBER_OPERATION));
        when(capacity.restoreReservation(any())).thenReturn(DataAnalysisRestoreOutcome.ADDED);
        when(sandbox.createTask(any())).thenReturn(ExecuteResponse.newBuilder()
                .setError("response was lost").build());
        when(sandbox.getTaskByOperationId(any())).thenAnswer(invocation -> {
            ArgumentCaptor<ExecuteRequest> created = ArgumentCaptor.forClass(ExecuteRequest.class);
            verify(sandbox).createTask(created.capture());
            return GetTaskByOperationIdResponse.newBuilder().setFound(true)
                    .setTaskId("task-created")
                    .setRequestFingerprint(created.getValue().getRequestFingerprint()).build();
        });

        WaitGroupMemberPendingException pending = assertThrows(WaitGroupMemberPendingException.class,
                () -> invokeAsWaitGroupMember("print(1)", "1"));

        assertThat(pending.getTaskId()).isEqualTo("task-created");
        assertThat(pending.getProof().taskConfirmed()).isTrue();
        verify(capacity, never()).releaseReservation(any());
    }

    @Test
    void aTypedCreateErrorCannotConfirmEvenIfItCarriesMatchingTaskIdentity() throws Exception {
        fixtureDataset();
        when(capacity.reserve(any(), any())).thenReturn(preparingReservation(EXPECTED_MEMBER_OPERATION));
        when(sandbox.createTask(any())).thenAnswer(invocation -> {
            ExecuteRequest request = invocation.getArgument(0);
            return ExecuteResponse.newBuilder().setTaskId("contradictory-task")
                    .setRequestFingerprint(request.getRequestFingerprint())
                    .setErrorDetail(SandboxErrorDetail.newBuilder().build()).build();
        });
        when(sandbox.getTaskByOperationId(any())).thenReturn(GetTaskByOperationIdResponse.newBuilder()
                .setFound(true).setTaskId("contradictory-task")
                .setErrorDetail(SandboxErrorDetail.newBuilder().build()).build());

        WaitGroupMemberPendingException pending = assertThrows(WaitGroupMemberPendingException.class,
                () -> invokeAsWaitGroupMember("print(1)", "1"));

        assertThat(pending.getTaskId()).isNull();
        verify(sandbox).getTaskByOperationId(any());
        verify(capacity, never()).releaseReservation(any());
    }

    @Test
    void canceledMemberCannotCreateSandboxTaskWithoutDurableRequestProof() throws Exception {
        fixtureDataset();
        when(capacity.reserve(any(), any())).thenReturn(preparingReservation(EXPECTED_MEMBER_OPERATION));
        when(capacity.releaseReservation(any())).thenReturn(DataAnalysisReleaseOutcome.RELEASED);
        when(waitGroupStore.recordMemberPreparing(anyLong(), anyString(), anyString(), anyString()))
                .thenReturn(false);

        String output = invokeAsWaitGroupMember("print(1)", "1");

        assertThat(output).contains("WAIT_GROUP_PREPARING_NOT_RECORDED");
        verify(sandbox, never()).createTask(any());
        verify(capacity).releaseReservation(any());
    }

    @Test
    void persistenceFailureBeforeCreateReleasesTheLocalReservation() throws Exception {
        fixtureDataset();
        when(capacity.reserve(any(), any())).thenReturn(preparingReservation(EXPECTED_MEMBER_OPERATION));
        when(capacity.releaseReservation(any())).thenReturn(DataAnalysisReleaseOutcome.RELEASED);
        when(waitGroupStore.recordMemberPreparing(anyLong(), anyString(), anyString(), anyString()))
                .thenThrow(new IllegalStateException("database unavailable"));

        String output = invokeAsWaitGroupMember("print(1)", "1");

        assertThat(output).contains("WAIT_GROUP_PREPARING_NOT_RECORDED");
        verify(capacity).releaseReservation(any());
        verify(sandbox, never()).createTask(any());
    }

    @Test
    void aRepeatedFailedPythonRequestIsBlockedBeforeCapacityAndSandboxDispatch() throws Exception {
        fixtureDataset();
        when(capacity.reserve(any(), any())).thenReturn(preparingReservation(EXPECTED_MEMBER_OPERATION));
        when(sandbox.createTask(any())).thenAnswer(invocation -> {
            ExecuteRequest request = invocation.getArgument(0);
            return ExecuteResponse.newBuilder().setTaskId("task-wg")
                    .setRequestFingerprint(request.getRequestFingerprint()).build();
        });

        WaitGroupMemberPendingException first = assertThrows(WaitGroupMemberPendingException.class,
                () -> invokeAsWaitGroupMember("print(1)", "1"));
        // 判重指纹排除操作标识，与派发器从 canonical 规格现算的方式一致。
        CanonicalSandboxCreateSpec failedSpec = new ObjectMapper().readValue(
                first.getProof().canonicalCreateSpecJson(), CanonicalSandboxCreateSpec.class);
        String failedFingerprint = failedSpec.repairRequestFingerprint();
        assertThat(failedFingerprint).startsWith("sha256:");

        // 修复回合的判定把已失败请求的指纹装进线程上下文；原样重放在名额预留与建任务之前就被拦下。
        AgentContext.setPythonRepairContext(new PythonRepairContext(1, List.of(failedFingerprint)));
        String repeated = invokeAsWaitGroupMember("print(1)", "1");

        assertThat(repeated)
                .contains("\"ok\":false")
                .contains("\"code\":\"REPEATED_FAILED_PYTHON_ATTEMPT\"")
                .contains(failedFingerprint);
        verify(capacity, times(1)).reserve(any(), any());
        verify(sandbox, times(1)).createTask(any());
        verify(waitGroupStore, times(1)).recordMemberPreparing(anyLong(), anyString(),
                anyString(), anyString());
    }

    /** 在成员上下文里调用工具：与派发器在真实链路里装上下文的方式一致。 */
    private String invokeAsWaitGroupMember(String code, String datasetIds) {
        return invokeAsWaitGroupMember(code, datasetIds, EXPECTED_MEMBER_OPERATION);
    }

    private String invokeAsWaitGroupMember(String code, String datasetIds, String expectedOperationId) {
        WaitGroupMemberExecutionContext.Snapshot member = new WaitGroupMemberExecutionContext.Snapshot(
                "run-test", 77L, "member-1", 0, "call-1--wi-0000", expectedOperationId, "segment");
        try (WaitGroupMemberExecutionContext.Scope ignored =
                     WaitGroupMemberExecutionContext.install(member)) {
            return tools.executePython(code, datasetIds, null, null, 30);
        }
    }

    private DataAnalysisReservation preparingReservation(String operationId) {
        // 预计算身份的形态就是 runId:持久调用身份:轮次，这里按同样形态造一条。
        String[] parts = operationId.split(":");
        DataAnalysisOperationIdentity identity = new DataAnalysisOperationIdentity(
                parts[0], parts[1], Integer.parseInt(parts[2]));
        return new DataAnalysisReservation(identity.reservationId(), identity,
                DataAnalysisResourceClass.STANDARD, 1,
                DataAnalysisReservationState.PREPARING, null, Instant.now());
    }

    private void fixtureDataset() throws Exception {
        Path csv = tempDir.resolve("prices.csv");
        Files.writeString(csv, "ts_code,close\n600000.SH,10\n600001.SH,11\n");
        Path meta = tempDir.resolve("prices.meta.json");
        Files.writeString(meta, "{\"rowCount\":2,\"bytes\":" + Files.size(csv)
                + ",\"columns\":[\"ts_code\",\"close\"]}");
        AgentRunDatasetEntry dataset = AgentRunDatasetEntry.forDataset(
                1, "ds-1", csv.toString(), "600000.SH", "prices.csv");
        when(registry.snapshot("run-test")).thenReturn(
                new AgentRunDatasetSnapshot(List.of(dataset), List.of()));
        when(registry.listDatasetNumbers("run-test")).thenReturn(List.of(1));
        when(registry.listManifestNumbers("run-test")).thenReturn(List.of());
        when(registry.findDatasetByNumber("run-test", 1)).thenReturn(java.util.Optional.of(dataset));
    }

    private void inject(String fieldName, Object value) throws Exception {
        java.lang.reflect.Field field = PythonSandboxTools.class.getDeclaredField(fieldName);
        field.setAccessible(true);
        field.set(tools, value);
    }
}
