package world.willfrog.agentlangchain.tooljob;

import com.fasterxml.jackson.databind.JsonNode;
import com.google.protobuf.util.JsonFormat;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.test.util.ReflectionTestUtils;
import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.slf4j.LoggerFactory;
import world.willfrog.agent.tools.sandboxjob.*;
import world.willfrog.agent.platform.finance.*;
import world.willfrog.agent.platform.mapper.FinanceRecordBatchMapper;
import world.willfrog.agent.platform.mapper.FinanceMetricRecordMapper;
import world.willfrog.agent.tools.finance.FinanceResultModelAdapter;
import world.willfrog.agent.tools.finance.FinanceResultModelProjector;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.agent.platform.tooljob.ToolJobDispatchStore;
import world.willfrog.agent.platform.model.AgentRunStatus;
import world.willfrog.agent.platform.wait.MemberCompletionRequest;
import world.willfrog.agent.platform.wait.MemberCompletionResult;
import world.willfrog.agent.platform.wait.WaitGroupState;
import world.willfrog.agent.platform.wait.WaitMember;
import world.willfrog.agent.platform.wait.WaitMemberDispatchProof;
import world.willfrog.agent.platform.wait.WaitMemberState;
import world.willfrog.agent.tools.python.PythonSandboxTools;
import world.willfrog.agentlangchain.control.dualpool.FrozenEffectiveSettings;
import world.willfrog.agentlangchain.execution.WaitMemberResultPayload;
import world.willfrog.alphafrogmicro.common.lane.LaneContext;
import world.willfrog.alphafrogmicro.sandbox.idl.GetTaskByOperationIdRequest;
import world.willfrog.alphafrogmicro.sandbox.idl.GetTaskByOperationIdResponse;
import world.willfrog.alphafrogmicro.sandbox.idl.CancelOutcome;
import world.willfrog.alphafrogmicro.sandbox.idl.CancelTaskResponse;
import world.willfrog.alphafrogmicro.sandbox.idl.ExecuteRequest;
import world.willfrog.alphafrogmicro.sandbox.idl.ExecuteResponse;
import world.willfrog.alphafrogmicro.sandbox.idl.GetTaskResultRequest;
import world.willfrog.alphafrogmicro.sandbox.idl.GetTaskStatusRequest;
import world.willfrog.alphafrogmicro.sandbox.idl.TaskResultResponse;
import world.willfrog.alphafrogmicro.sandbox.idl.SandboxResourceUsage;
import world.willfrog.alphafrogmicro.sandbox.idl.TaskStatusResponse;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import org.springframework.mock.env.MockEnvironment;
import world.willfrog.agentlangchain.control.dualpool.DualPoolSchedulerSettings;

/**
 * 等待成员的结果接收：问一次外部作业，按结论写成员终态或推后。
 *
 * <p>这里量四件事：还没到终态时按退避推后（不每一轮都去问同一个长任务）；确认终态时按同一条写入
 * 语句落成员终态，并只在整组齐备时叫一次恢复分发器；归属核对不齐时不写任何东西、只推后；一轮里
 * 某一个成员出错不带走这一批。</p>
 */
class WaitMemberResultReceiverTest extends WaitMemberResultReceiverTestSupport {
    @Test
    void realSqlAdapterKeepsBusinessFailuresEvenWhenSandboxSucceeded() throws Exception {
        installRealAdapters();
        WaitMember member = givenDueMember();
        member.setToolName("executeQuery");
        status("SUCCEEDED");
        result("SUCCEEDED", 0, "__EXECUTE_QUERY_RESULT__{\"status\":\"PLAN_REJECTED\","
                + "\"stage\":\"gate\",\"error\":{\"code\":\"PLAN_GLOBAL_SORT\",\"message\":\"add LIMIT\"}}");
        completion(true, WaitMemberState.FAILED, null);

        receiver.round();

        JsonNode saved = objectMapper.readTree(capturedRequest().resultRefJson());
        JsonNode output = objectMapper.readTree(saved.path("output").asText());
        assertThat(capturedRequest().memberState()).isEqualTo(WaitMemberState.FAILED);
        assertThat(saved.path("errorCode").asText()).isEqualTo("PLAN_GLOBAL_SORT");
        assertThat(output.path("tool").asText()).isEqualTo("executeQuery");
        assertThat(output.path("ok").asBoolean()).isFalse();
        assertThat(output.path("error").path("code").asText()).isEqualTo("PLAN_GLOBAL_SORT");
        assertThat(output.path("error").path("details").path("retryable").asBoolean()).isTrue();
        verify(pythonSandboxTools, never()).formatTerminalResult(any(), any(), any(), any(), any(), any());
        verify(settlement).settlePrompt(any(), any(), eq("SUCCEEDED"), any(),
                Mockito.argThat(resolved -> resolved.output().text().equals(saved.path("output").asText())), any());
    }

    @ParameterizedTest
    @CsvSource({"gate,EXPLAIN_FAILED,true", "configure,ENGINE_CONFIGURATION_FAILED,false", "execute,STATEMENT_TIMEOUT,true"})
    void realSqlFailuresKeepOriginalCodeStageAndRetryGuidance(String stage, String code, boolean retryable)
            throws Exception {
        installRealAdapters();
        WaitMember member = givenDueMember();
        member.setToolName("executeQuery");
        status("SUCCEEDED");
        result("SUCCEEDED", 0, "__EXECUTE_QUERY_RESULT__{\"status\":\"FAILED\",\"stage\":\"" + stage
                + "\",\"error\":{\"code\":\"" + code + "\",\"message\":\"query failed\"}}");
        completion(true, WaitMemberState.FAILED, null);
        receiver.round();
        JsonNode saved = objectMapper.readTree(capturedRequest().resultRefJson());
        JsonNode output = objectMapper.readTree(saved.path("output").asText());
        assertThat(capturedRequest().memberState()).isEqualTo(WaitMemberState.FAILED);
        assertThat(saved.path("errorCode").asText()).isEqualTo(code);
        assertThat(output.path("error").path("code").asText()).isEqualTo(code);
        assertThat(output.path("error").path("details").path("stage").asText()).isEqualTo(stage);
        assertThat(output.path("error").path("details").path("retryable").asBoolean()).isEqualTo(retryable);
    }

    @Test
    void realSqlCanceledResultKeepsQueryCancellation() throws Exception {
        installRealAdapters();
        WaitMember member = givenDueMember();
        member.setToolName("executeQuery");
        status("CANCELED");
        result("CANCELED", -1, "canceled");
        completion(true, WaitMemberState.FAILED, null);
        receiver.round();
        assertThat(capturedRequest().memberState()).isEqualTo(WaitMemberState.FAILED);
        assertThat(capturedRequest().resultRefJson()).contains("QUERY_CANCELED", "executeQuery")
                .doesNotContain("PYTHON_EXECUTION_CANCELED");
    }

    @Test
    void realSqlAdapterReturnsRowsAndTruncationAsSqlSuccess() throws Exception {
        installRealAdapters();
        WaitMember member = givenDueMember();
        member.setToolName("executeQuery");
        status("SUCCEEDED");
        result("SUCCEEDED", 0, "__EXECUTE_QUERY_RESULT__{\"status\":\"SUCCEEDED\","
                + "\"columns\":[\"n\"],\"rows\":[[3]],\"row_count\":1,\"truncated\":true}");
        completion(true, WaitMemberState.SUCCEEDED, null);

        receiver.round();

        JsonNode saved = objectMapper.readTree(capturedRequest().resultRefJson());
        JsonNode output = objectMapper.readTree(saved.path("output").asText());
        assertThat(capturedRequest().memberState()).isEqualTo(WaitMemberState.SUCCEEDED);
        assertThat(saved.has("errorCode")).isFalse();
        assertThat(output.path("tool").asText()).isEqualTo("executeQuery");
        assertThat(output.path("data").path("rows").get(0).get(0).asInt()).isEqualTo(3);
        assertThat(output.path("data").path("truncated").asBoolean()).isTrue();
    }

    @Test
    void realPythonNonZeroExitDoesNotInventDirtyWorkspace() throws Exception {
        installRealAdapters();
        givenDueMember();
        status("FAILED");
        when(sandboxService.getTaskResult(any(GetTaskResultRequest.class))).thenReturn(
                TaskResultResponse.newBuilder().setTaskId("task-1").setStatus("FAILED")
                        .setExitCode(1).setStderr("KeyError").setRetryable(true)
                        .setResourceUsage(SandboxResourceUsage.newBuilder().setExitReason("NON_ZERO_EXIT")).build());
        completion(true, WaitMemberState.FAILED, null);

        receiver.round();

        assertThat(capturedRequest().memberState()).isEqualTo(WaitMemberState.FAILED);
        assertThat(capturedRequest().resultRefJson()).contains("PYTHON_EXECUTION_FAILED")
                .doesNotContain("WORKSPACE_DIRTY", "本任务未执行", "新的 Run");
    }

    @Test
    void financialPersistenceFailureDefersAndReplayKeepsOnlyOneBatch() throws Exception {
        PythonSandboxTools python = installRealAdapters();
        FinanceRecordBatchMapper batches = Mockito.mock(FinanceRecordBatchMapper.class);
        FinanceMetricRecordMapper records = Mockito.mock(FinanceMetricRecordMapper.class);
        AtomicReference<FinanceRecordBatch> persisted = new AtomicReference<>();
        when(batches.insertIgnore(any())).thenAnswer(invocation -> {
            FinanceRecordBatch batch = invocation.getArgument(0);
            return persisted.compareAndSet(null, batch) ? 1 : 0;
        });
        when(batches.findByIdentity(any(), any(), any())).thenAnswer(invocation -> persisted.get());
        when(records.listByBatch(any(), any(), any())).thenReturn(List.of());
        // 不完整的通道信息产生审计批次；真实处理器仍必须先保存再把标记清理后的正文给模型。
        FinanceRecordPersister persister = Mockito.spy(new FinanceRecordPersister(batches, records));
        Mockito.doThrow(new IllegalStateException("database unavailable")).doCallRealMethod()
                .when(persister).persist(any(), any());
        FinanceRecordChannelProcessor processor = new FinanceRecordChannelProcessor(
                new FinanceRecordDecoder(objectMapper), new FinanceRecordSchemaValidator(),
                new FinanceEnvironmentVerifier(), Mockito.mock(FinanceMethodResolutionQuery.class),
                persister, Mockito.mock(FinanceRecordChannelObservability.class), objectMapper,
                ToolJobPromptTestFixture.policies());
        ReflectionTestUtils.setField(python, "financeRecordChannelProcessor", processor);
        FinanceRecordChannelProperties properties = new FinanceRecordChannelProperties();
        properties.setEnabled(true);
        ReflectionTestUtils.setField(python, "financeRecordChannelConfigLoader",
                new FinanceRecordChannelConfigLoader(objectMapper, properties));
        ReflectionTestUtils.setField(python, "financeResultModelAdapter", new FinanceResultModelAdapter(
                objectMapper, Mockito.mock(FinanceResultModelProjector.class)));
        // 重新组装，把刚接好的真实财务投影器绑定进结果适配器。
        ReflectionTestUtils.setField(python, "sandboxJobAdapters", null);
        SandboxJobAdapterRegistry.clearForTests();
        ReflectionTestUtils.invokeMethod(python, "registerSandboxJobAdapters");
        givenDueMember();
        AgentRun run = run(AgentRunStatus.EXECUTING);
        run.setUserId("user-1");
        when(ownership.findOwnedRun(RUN_ID)).thenReturn(run);
        status("SUCCEEDED");
        when(sandboxService.getTaskResult(any(GetTaskResultRequest.class))).thenReturn(
                TaskResultResponse.newBuilder().setTaskId("task-1").setStatus("SUCCEEDED")
                        .setStdout("__AF_FINANCE_RESULT_v1__{\"value\":0.1}\nrows=5")
                        .setFinanceRecordChannel(world.willfrog.alphafrogmicro.sandbox.idl.FinanceRecordChannelMetadata
                                .newBuilder().setEmittedRecordCount(1)).build());
        completion(false, WaitMemberState.SUCCEEDED, null);

        receiver.round();
        verify(waitGroupStore, never()).completeMember(any());
        verify(settlement, never()).settlePrompt(any(), any(), any(), any(), any(), any());
        receiver.round();
        receiver.round();

        verify(batches, times(2)).insertIgnore(any());
        verify(batches).findByIdentity(eq(RUN_ID), eq("node-1"), eq("tc-1"));
        assertThat(persisted.get()).isNotNull();
        ArgumentCaptor<MemberCompletionRequest> saved = ArgumentCaptor.forClass(MemberCompletionRequest.class);
        verify(waitGroupStore, times(2)).completeMember(saved.capture());
        assertThat(saved.getAllValues()).allSatisfy(request -> {
            assertThat(request.memberState()).isEqualTo(WaitMemberState.SUCCEEDED);
            assertThat(request.resultRefJson()).contains("rows=5")
                    .doesNotContain(FinanceRecordDecoder.MARKER_FAMILY);
        });
    }

    /** 按回合读的参数改完下一轮就生效：批次从 8 改成 3，下一次扫描就按 3 要。 */
    @Test
    void aChangedReceiverBatchSizeTakesEffectOnTheNextRound() {
        MockEnvironment environment = new MockEnvironment()
                .withProperty("agent.langchain.wait-member.receiver.batch-size", "8");
        Mockito.lenient().when(waitGroupStore.scanDueMembers(anyString(), nullable(String.class), any(), anyInt()))
                .thenReturn(List.of());
        WaitMemberResultReceiver live = new WaitMemberResultReceiver(waitGroupStore, ownership,
                nodeWorkItemStore, settlement, recoveryDispatcher,
                objectMapper, new DualPoolSchedulerSettings(null, environment), 4096, 1000L,
                new FrozenEffectiveSettings());

        live.round();
        verify(waitGroupStore).scanDueMembers(eq("stage5a-test"), isNull(),
                any(), eq(8));

        environment.setProperty("agent.langchain.wait-member.receiver.batch-size", "3");
        live.round();
        verify(waitGroupStore).scanDueMembers(eq("stage5a-test"), isNull(),
                any(), eq(3));
    }

    /** 还在跑的作业：推后下次查询时间，不写任何终态。 */
    @Test
    void aRunningTaskIsPushedToTheNextQuery() {
        givenDueMember();
        status("RUNNING");

        assertThat(receiver.round()).isEqualTo(1);

        ArgumentCaptor<OffsetDateTime> nextPoll = ArgumentCaptor.forClass(OffsetDateTime.class);
        verify(waitGroupStore).rescheduleMember(eq(GROUP_ID), eq(MEMBER_IDENTITY), nextPoll.capture(), eq(6));
        assertThat(nextPoll.getValue())
                .as("推后一个正数间隔：不是原地不动，也不是推到一个过去的时间")
                .isAfter(OffsetDateTime.now());
        verify(waitGroupStore, never()).completeMember(any());
        assertThat(receiver.snapshot())
                .containsEntry("waitMemberReceiverDeferredTotal", 1L)
                .containsEntry("waitMemberReceiverCompletedTotal", 0L);
    }

    @Test
    void backgroundSandboxLookupUsesTheRunLaneAndRestoresThePreviousScope() {
        givenDueMember();
        AgentRun run = run(AgentRunStatus.EXECUTING);
        run.setLaneTag("stage5a-test");
        when(ownership.findOwnedRun(RUN_ID)).thenReturn(run);
        AtomicReference<String> routedLane = new AtomicReference<>();
        when(sandboxService.getTaskStatus(any(GetTaskStatusRequest.class))).thenAnswer(invocation -> {
            routedLane.set(LaneContext.trafficScopeId());
            return TaskStatusResponse.newBuilder()
                    .setTaskId(invocation.getArgument(0, GetTaskStatusRequest.class).getTaskId())
                    .setStatus("RUNNING")
                    .build();
        });
        LaneContext.setTrafficScopeId("previous-lane");
        try {
            receiver.round();
            assertThat(routedLane.get()).isEqualTo("stage5a-test");
            assertThat(LaneContext.trafficScopeId()).isEqualTo("previous-lane");
        } finally {
            LaneContext.clear();
        }
    }

    @Test
    void aMemberOutsideThisDeploymentIsNotSentToSandbox() {
        givenDueMember();
        when(ownership.findOwnedRun(RUN_ID)).thenReturn(null);

        assertThat(receiver.round()).isZero();
        verify(sandboxService, never()).getTaskStatus(any(GetTaskStatusRequest.class));
    }

    /** 确认成功的作业：按同一份载荷写成员终态，并只在这条让整组齐备时叫一次分发器。 */
    @Test
    void aSucceededTaskIsWrittenBackAndTheGroupIsWokenUp() {
        givenDueMember();
        status("SUCCEEDED");
        result("SUCCEEDED", 0, "done");
        completion(true, WaitMemberState.SUCCEEDED, 99L);

        assertThat(receiver.round()).isEqualTo(1);

        MemberCompletionRequest request = capturedRequest();
        assertThat(request.memberState()).isEqualTo(WaitMemberState.SUCCEEDED);
        assertThat(request.planGeneration()).isEqualTo(2);
        assertThat(request.contextVersion())
                .as("上下文版本取自那一段工作项，不是猜的")
                .isEqualTo(CONTEXT_VERSION);
        assertThat(request.runControlVersion()).isEqualTo(RUN_CONTROL_VERSION);
        assertThat(request.externalOperationId()).isEqualTo("op-1");
        assertThat(request.resultRefJson())
                .as("载荷与同步执行那条路用同一个写入方：同样的入参得到同样的 JSON")
                .isEqualTo(WaitMemberResultPayload.encodePrompt(objectMapper, "executePython", "tc-1",
                        true, world.willfrog.alphafrogmicro.common.racing.prompt.PromptText.runtimeData("{\"ok\":true,\"stdout\":\"done\"}"),
                        java.util.Map.of("taskId", "task-1"), 4096));

        verify(recoveryDispatcher).wake(99L);
        verify(pythonSandboxTools).formatTerminalResult(
                eq("SUCCEEDED"), any(), eq(RUN_ID), isNull(), eq("node-1"), eq("tc-1"));
        assertThat(receiver.snapshot())
                .containsEntry("waitMemberReceiverCompletedTotal", 1L)
                .containsEntry("waitMemberReceiverWakeupsTotal", 1L);
    }

    /** 金融通道格式化失败时不写成员终态，推后下一轮，避免带着标记的正文永远拒收。 */
    @Test
    void aFinanceFormattingFailureDefersTheMember() {
        givenDueMember();
        status("SUCCEEDED");
        result("SUCCEEDED", 0, "done");
        when(pythonSandboxTools.formatTerminalResult(
                anyString(), any(), any(), any(), any(), any()))
                .thenThrow(new world.willfrog.agent.platform.finance.FinanceRecordProcessingException(
                        "FINANCE_RECORD_CONFIG_SNAPSHOT_MISSING", "snapshot missing"));

        receiver.round();

        verify(waitGroupStore, never()).completeMember(any());
        verify(settlement, never()).settlePrompt(any(), any(), any(), any(), any(), any());
        assertThat(receiver.snapshot())
                .containsEntry("waitMemberReceiverDeferredTotal", 1L)
                .containsEntry("waitMemberReceiverFailuresTotal", 1L);
    }

    /** 失败的作业：成员落失败，载荷里带明确的错误码。 */
    @Test
    void aFailedTaskIsWrittenBackAsFailure() {
        givenDueMember();
        status("FAILED");
        result("FAILED", 1, "boom");
        completion(true, WaitMemberState.FAILED, null);

        receiver.round();

        MemberCompletionRequest request = capturedRequest();
        assertThat(request.memberState()).isEqualTo(WaitMemberState.FAILED);
        assertThat(request.resultRefJson())
                .contains("PYTHON_EXECUTION_FAILED")
                .contains("\"status\":\"FAILED\"");
        verify(recoveryDispatcher, never()).wake(anyLong());
    }

    @Test
    void queuedTaskSkippedAfterDirtyWorkspacePersistsExplicitFailure() {
        givenDueMember();
        status("FAILED");
        Mockito.lenient().when(sandboxService.getTaskResult(any(GetTaskResultRequest.class)))
                .thenAnswer(invocation -> TaskResultResponse.newBuilder()
                        .setTaskId(invocation.getArgument(0, GetTaskResultRequest.class).getTaskId())
                        .setStatus("FAILED")
                        .setError("queued task skipped")
                        .setRetryable(false)
                        .setResourceUsage(SandboxResourceUsage.newBuilder()
                                .setExitReason("WORKSPACE_DIRTY").build())
                        .build());
        completion(true, WaitMemberState.FAILED, null);

        receiver.round();

        assertThat(capturedRequest().memberState()).isEqualTo(WaitMemberState.FAILED);
        assertThat(capturedRequest().resultRefJson()).contains("WORKSPACE_DIRTY");
        verify(recoveryDispatcher, never()).wake(anyLong());
    }

    /** 结果体超过上限：成员也跟着落失败，不能成员说成功、模型看到失败。 */
    @Test
    void aTooLargeResultFailsTheMemberAsWell() {
        givenDueMember();
        status("SUCCEEDED");
        result("SUCCEEDED", 0, "done");
        Mockito.lenient().when(pythonSandboxTools.formatTerminalResult(
                anyString(), any(), any(), any(), any(), any()))
                .thenReturn("x".repeat(4097));
        Mockito.lenient().when(waitGroupStore.completeMember(any())).thenReturn(
                new MemberCompletionResult(true, WaitMemberState.FAILED, WaitGroupState.READY, 1, 1, null));

        receiver.round();

        MemberCompletionRequest request = capturedRequest();
        assertThat(request.memberState()).isEqualTo(WaitMemberState.FAILED);
        assertThat(request.resultRefJson()).contains(WaitMemberResultPayload.TOO_LARGE);
    }

    /** 证明里没有任务号时按外部作业身份回查：查到就用它继续问状态与结果。 */
    @Test
    void anUnconfirmedTaskIsResolvedByItsOperationId() {
        givenDueMemberWithProof(proof(null));
        when(sandboxService.getTaskByOperationId(any(GetTaskByOperationIdRequest.class)))
                .thenReturn(GetTaskByOperationIdResponse.newBuilder().setFound(true)
                        .setTaskId("task-9").setRequestFingerprint("sha256:fingerprint").build());
        status("SUCCEEDED");
        result("SUCCEEDED", 0, "done");
        completion(true, WaitMemberState.SUCCEEDED, null);

        receiver.round();

        verify(sandboxService).getTaskStatus(GetTaskStatusRequest.newBuilder().setTaskId("task-9").build());
        assertThat(capturedRequest().resultRefJson()).contains("task-9");
    }

    /** 当前不存在仍可能有迟到 create；固定取消身份先建墓碑，再按终态结算。 */
    @Test
    void aMissingOperationIsTombstonedBeforeCapacitySettlement() {
        givenDueMemberWithProof(proof(null));
        when(sandboxService.getTaskByOperationId(any(GetTaskByOperationIdRequest.class)))
                .thenReturn(GetTaskByOperationIdResponse.getDefaultInstance(),
                        GetTaskByOperationIdResponse.newBuilder().setFound(true)
                                .setTaskId("tombstone-1")
                                .setRequestFingerprint("sha256:fingerprint").build());
        when(sandboxService.cancelTask(any())).thenReturn(CancelTaskResponse.newBuilder()
                .setOutcome(CancelOutcome.CANCELED).setTaskId("tombstone-1")
                .setStatus("CANCELED").build());
        status("CANCELED");
        result("CANCELED", -1, "canceled before create");
        completion(true, WaitMemberState.FAILED, null);

        receiver.round();

        MemberCompletionRequest request = capturedRequest();
        assertThat(request.memberState()).isEqualTo(WaitMemberState.FAILED);
        assertThat(request.resultRefJson())
                .contains("tombstone-1")
                .doesNotContain("sandboxNoTaskProof");
        verify(sandboxService).cancelTask(org.mockito.ArgumentMatchers.argThat(cancel ->
                cancel.getCancelRequestId().equals("wait-member-41")
                        && cancel.hasByOperation()
                        && cancel.getByOperation().getOperationId().equals("op-1")
                        && cancel.getByOperation().getRequestFingerprint().equals("sha256:fingerprint")));
        assertThat(receiver.snapshot()).containsEntry("waitMemberReceiverDeferredTotal", 0L);
    }

    @Test
    void replayableMissingOperationUsesTheSavedRequestInsteadOfCanceling() throws Exception {
        ExecuteRequest original = ExecuteRequest.newBuilder()
                .setOperationId("op-1").setRequestFingerprint("sha256:fingerprint")
                .setCode("print('saved')").build();
        WaitMemberDispatchProof saved = new WaitMemberDispatchProof(
                WaitMemberDispatchProof.REPLAYABLE_SCHEMA_VERSION, "op-1", null,
                "sha256:fingerprint", "{}", "{}", "{}", OffsetDateTime.now().toString(),
                JsonFormat.printer().omittingInsignificantWhitespace().print(original));
        givenDueMemberWithProof(saved);
        when(sandboxService.getTaskByOperationId(any(GetTaskByOperationIdRequest.class)))
                .thenReturn(GetTaskByOperationIdResponse.getDefaultInstance());
        when(sandboxService.createTask(any())).thenReturn(ExecuteResponse.newBuilder()
                .setTaskId("replayed-task").setRequestFingerprint("sha256:fingerprint").build());
        status("RUNNING");

        receiver.round();

        verify(sandboxService).createTask(original);
        verify(sandboxService, never()).cancelTask(any());
        verify(sandboxService).getTaskStatus(
                GetTaskStatusRequest.newBuilder().setTaskId("replayed-task").build());
        verify(waitGroupStore, never()).completeMember(any());
    }


    /** 实际接收器、请求解析器及用户准入守卫连用；数据库行更新由 mapper 边界模拟。 */
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({"1,1,false", "0,0,false", "0,1,true"})
    void sqlReplayRequiresFreeSessionAndUnchangedOriginalClaim(int otherQueries, int renewed, boolean created)
            throws Exception {
        ExecuteRequest original = ExecuteRequest.newBuilder()
                .setOperationId("op-1").setRequestFingerprint("sha256:fingerprint")
                .setCode("print('saved SQL')").build();
        WaitMemberDispatchProof saved = new WaitMemberDispatchProof(
                WaitMemberDispatchProof.REPLAYABLE_SCHEMA_VERSION, "op-1", null,
                "sha256:fingerprint", "{}", "{}", "{}", OffsetDateTime.now().toString(),
                JsonFormat.printer().omittingInsignificantWhitespace().print(original));
        WaitMember member = givenDueMemberWithProof(saved);
        member.setToolName("executeQuery");
        String originalProof = member.getDispatchProofJson();
        AgentRun owned = run(AgentRunStatus.EXECUTING);
        owned.setUserId("user-1");
        var admission = Mockito.mock(ToolJobDispatchStore.class);
        if (otherQueries > 0) {
            // 同一会话已有在途查询：准入守卫先拒绝，原请求不能被创建。
            when(admission.renewExecuteQueryReplayClaim(RUN_ID, GROUP_ID, MEMBER_IDENTITY, "executeQuery",
                    saved.operationId(), saved.requestFingerprint(), saved.createRequestJson(), 2, RUN_CONTROL_VERSION))
                    .thenThrow(new world.willfrog.agent.platform.dataanalysis.SessionQueryAdmissionException(
                            "SESSION_QUERY_IN_PROGRESS", "another executeQuery is already running", true));
        } else {
            Mockito.lenient().when(admission.renewExecuteQueryReplayClaim(RUN_ID, GROUP_ID, MEMBER_IDENTITY, "executeQuery",
                    saved.operationId(), saved.requestFingerprint(), saved.createRequestJson(), 2, RUN_CONTROL_VERSION))
                    .thenReturn(renewed == 1);
        }
        ReflectionTestUtils.setField(receiver, "queryAdmission", admission);
        when(sandboxService.getTaskByOperationId(any())).thenAnswer(call -> {
            // 读取后、原操作重放前发生取消，数据库续占条件失效。
            if (renewed == 0) owned.setStatus(AgentRunStatus.CANCELED);
            return GetTaskByOperationIdResponse.getDefaultInstance();
        });
        Mockito.lenient().when(sandboxService.createTask(any())).thenReturn(ExecuteResponse.newBuilder()
                .setTaskId("replayed-query").setRequestFingerprint(saved.requestFingerprint()).build());
        status("RUNNING");

        receiver.round();

        verify(sandboxService, created ? Mockito.times(1) : never()).createTask(original);
        verify(sandboxService, never()).cancelTask(any());
        verify(waitGroupStore, never()).completeMember(any());
        assertThat(member.getDispatchProofJson()).isEqualTo(originalProof);
        if (renewed == 0) assertThat(owned.getStatus()).isEqualTo(AgentRunStatus.CANCELED);
        if (created) {
            var order = Mockito.inOrder(admission, sandboxService);
            order.verify(admission).renewExecuteQueryReplayClaim(RUN_ID, GROUP_ID, MEMBER_IDENTITY, "executeQuery",
                    saved.operationId(), saved.requestFingerprint(), saved.createRequestJson(), 2, RUN_CONTROL_VERSION);
            order.verify(sandboxService).createTask(original);
        }
    }


    @Test
    void sqlReplayWaitsUntilTheSessionIsFreeThenRenewsItsOwnSlot() throws Exception {
        ExecuteRequest original = ExecuteRequest.newBuilder().setOperationId("op-1")
                .setRequestFingerprint("sha256:fingerprint").setCode("print('original SQL')").build();
        var saved = new WaitMemberDispatchProof(WaitMemberDispatchProof.REPLAYABLE_SCHEMA_VERSION, "op-1", null,
                "sha256:fingerprint", "{}", "{}", "{}", OffsetDateTime.now().toString(),
                JsonFormat.printer().omittingInsignificantWhitespace().print(original));
        WaitMember member = givenDueMemberWithProof(saved);
        member.setToolName("executeQuery");
        String originalProof = member.getDispatchProofJson();
        var admission = Mockito.mock(ToolJobDispatchStore.class);
        when(admission.renewExecuteQueryReplayClaim(RUN_ID, GROUP_ID, MEMBER_IDENTITY, "executeQuery", "op-1",
                saved.requestFingerprint(), saved.createRequestJson(), 2, RUN_CONTROL_VERSION))
                .thenThrow(new world.willfrog.agent.platform.dataanalysis.SessionQueryAdmissionException(
                        "SESSION_QUERY_IN_PROGRESS", "another executeQuery is already running", true));
        ReflectionTestUtils.setField(receiver, "queryAdmission", admission);
        when(sandboxService.getTaskByOperationId(any())).thenReturn(GetTaskByOperationIdResponse.getDefaultInstance());

        receiver.round();

        verify(sandboxService, never()).createTask(any());
        assertThat(member.getDispatchProofJson()).isEqualTo(originalProof);

        Mockito.doReturn(true).when(admission).renewExecuteQueryReplayClaim(
                RUN_ID, GROUP_ID, MEMBER_IDENTITY, "executeQuery", "op-1",
                saved.requestFingerprint(), saved.createRequestJson(), 2, RUN_CONTROL_VERSION);
        when(sandboxService.createTask(any())).thenReturn(ExecuteResponse.newBuilder()
                .setTaskId("replayed-query").setRequestFingerprint(saved.requestFingerprint()).build());
        status("RUNNING");

        receiver.round();

        verify(sandboxService).createTask(original);
    }

    @Test
    void sqlTaskAlreadyAcceptedIsOnlyPolledEvenWhenNoReplayAdmissionIsAvailable() {
        WaitMember member = givenDueMemberWithProof(proof(null));
        member.setToolName("executeQuery");
        var admission = Mockito.mock(ToolJobDispatchStore.class);
        ReflectionTestUtils.setField(receiver, "queryAdmission", admission);
        when(sandboxService.getTaskByOperationId(any())).thenReturn(GetTaskByOperationIdResponse.newBuilder()
                .setFound(true).setTaskId("accepted-query").setRequestFingerprint("sha256:fingerprint").build());
        status("RUNNING");

        receiver.round();

        Mockito.verifyNoInteractions(admission);
        verify(sandboxService, never()).createTask(any());
        verify(sandboxService).getTaskStatus(GetTaskStatusRequest.newBuilder().setTaskId("accepted-query").build());
    }

    @Test
    void savedWorkspaceRefusalSettlesWithoutReplayingOrCanceling() throws Exception {
        ExecuteRequest original = ExecuteRequest.newBuilder()
                .setOperationId("op-1").setRequestFingerprint("sha256:fingerprint")
                .setCode("print('saved')").build();
        WaitMemberDispatchProof saved = new WaitMemberDispatchProof(
                WaitMemberDispatchProof.REPLAYABLE_SCHEMA_VERSION, "op-1", null,
                "sha256:fingerprint", "{}", "{}", "{}", OffsetDateTime.now().toString(),
                JsonFormat.printer().omittingInsignificantWhitespace().print(original))
                .withWorkspaceRefusal("WORKSPACE_DIRTY");
        givenDueMemberWithProof(saved);
        when(settlement.settleWorkspaceRefusal(any(), any()))
                .thenReturn(new WaitMemberSettlement.Outcome(true, null));
        completion(true, WaitMemberState.FAILED, 55L);

        receiver.round();

        verify(settlement).settleWorkspaceRefusal(any(), eq(saved));
        verify(sandboxService, never()).createTask(any());
        verify(sandboxService, never()).cancelTask(any());
        verify(sandboxService, never()).getTaskByOperationId(any());
        assertThat(capturedRequest().memberState()).isEqualTo(WaitMemberState.FAILED);
        assertThat(capturedRequest().resultRefJson()).contains("WORKSPACE_DIRTY");
    }

    /** 墓碑外调不确定时不能把瞬间不存在误当最终结论。 */
    @Test
    void missingOperationWithUncertainCancelKeepsMemberPending() {
        givenDueMemberWithProof(proof(null));
        when(sandboxService.getTaskByOperationId(any(GetTaskByOperationIdRequest.class)))
                .thenReturn(GetTaskByOperationIdResponse.getDefaultInstance());
        when(sandboxService.cancelTask(any())).thenReturn(CancelTaskResponse.newBuilder()
                .setOutcome(CancelOutcome.CANCEL_OUTCOME_UNSPECIFIED).build());

        receiver.round();

        verify(waitGroupStore, never()).completeMember(any());
        verify(settlement, never()).settlePrompt(any(), any(), any(), any(), any(), any());
        assertThat(receiver.snapshot()).containsEntry("waitMemberReceiverDeferredTotal", 1L);
    }

    @Test
    void tombstoneWithDifferentOperationBindingCannotSettleMember() {
        givenDueMemberWithProof(proof(null));
        when(sandboxService.getTaskByOperationId(any(GetTaskByOperationIdRequest.class)))
                .thenReturn(GetTaskByOperationIdResponse.getDefaultInstance(),
                        GetTaskByOperationIdResponse.newBuilder().setFound(true)
                                .setTaskId("tombstone-1")
                                .setRequestFingerprint("sha256:another-request").build());
        when(sandboxService.cancelTask(any())).thenReturn(CancelTaskResponse.newBuilder()
                .setOutcome(CancelOutcome.CANCELED).setTaskId("tombstone-1")
                .setStatus("CANCELED").build());

        receiver.round();

        verify(settlement, never()).settlePrompt(any(), any(), any(), any(), any(), any());
        verify(waitGroupStore, never()).completeMember(any());
    }

    /** 结果正文写不进去时只记一次失败并推后下轮，不再用短失败载荷把成功改写成失败。 */
    @Test
    void persistenceFailureIsDeferredInsteadOfRewritten() {
        givenDueMember();
        status("SUCCEEDED");
        result("SUCCEEDED", 0, "done");
        when(waitGroupStore.completeMember(any()))
                .thenThrow(new IllegalStateException("unserializable result"));

        receiver.round();

        verify(waitGroupStore, times(1)).completeMember(any());
        assertThat(receiver.snapshot()).containsEntry("waitMemberReceiverFailuresTotal", 1L);
    }

    /** 远端失败不能被空任务号伪装成“权威未创建”，否则会提前归还容量。 */
    @Test
    void aLookupErrorDoesNotSettleOrPersistNoTaskProof() {
        givenDueMemberWithProof(proof(null));
        when(sandboxService.getTaskByOperationId(any(GetTaskByOperationIdRequest.class)))
                .thenReturn(GetTaskByOperationIdResponse.newBuilder().setError("gateway unavailable").build());

        receiver.round();

        verify(settlement, never()).settlePrompt(any(), any(), any(), any(), any(), any());
        verify(waitGroupStore, never()).completeMember(any());
        assertThat(receiver.snapshot()).containsEntry("waitMemberReceiverDeferredTotal", 1L);
    }

    /** 查到了别的请求身份也不能接到当前成员；任务号一样不足以证明归属。 */
    @Test
    void aLookupWithDifferentFingerprintDoesNotSettle() {
        givenDueMemberWithProof(proof(null));
        when(sandboxService.getTaskByOperationId(any(GetTaskByOperationIdRequest.class)))
                .thenReturn(GetTaskByOperationIdResponse.newBuilder().setFound(true)
                        .setTaskId("task-9").setRequestFingerprint("sha256:wrong").build());

        receiver.round();

        verify(settlement, never()).settlePrompt(any(), any(), any(), any(), any(), any());
        verify(waitGroupStore, never()).completeMember(any());
    }

    /** 回查暂时问不到：只推后，不写终态——远端说不清不能当结论。 */
    @Test
    void anUnavailableLookupOnlyPushesTheMemberLater() {
        givenDueMemberWithProof(proof(null));
        when(sandboxService.getTaskByOperationId(any(GetTaskByOperationIdRequest.class)))
                .thenThrow(new IllegalStateException("网关暂时不可用"));

        receiver.round();

        verify(waitGroupStore, never()).completeMember(any());
        assertThat(receiver.snapshot()).containsEntry("waitMemberReceiverDeferredTotal", 1L);
    }

    /** 派发证明读不出来：不问、不写、不许释放名额，只留一条能查的记录。 */
    @Test
    void anUnreadableProofIsIsolated() {
        WaitMember member = member();
        member.setDispatchProofJson("{不是 JSON");
        givenDue(member);
        givenRunAndGroup();

        receiver.round();

        verify(sandboxService, never()).getTaskStatus(any(GetTaskStatusRequest.class));
        verify(waitGroupStore, never()).completeMember(any());
        assertThat(receiver.snapshot())
                .containsEntry("waitMemberReceiverIsolatedTotal", 1L)
                .containsEntry("waitMemberReceiverDeferredTotal", 1L);
    }

    /** Run 已经不在执行中：取消、暂停、终态各有自己的路径，这一路只隔离不动它。 */
    @Test
    void aMemberWhoseRunIsNotExecutingIsIsolated() {
        givenDueMember();
        AgentRun run = run(AgentRunStatus.CANCELED);
        when(ownership.findOwnedRun(RUN_ID)).thenReturn(run);

        receiver.round();

        verify(sandboxService, never()).getTaskStatus(any(GetTaskStatusRequest.class));
        verify(recoveryDispatcher, never()).wake(anyLong());
        assertThat(receiver.snapshot()).containsEntry("waitMemberReceiverIsolatedTotal", 1L);
    }

    /** 找不到那一段工作项：归属核对不齐，不写成员行。 */
    @Test
    void aMemberWithoutItsSegmentIsIsolated() {
        givenDueMember();
        AgentRun run = run(AgentRunStatus.EXECUTING);
        when(ownership.findOwnedRun(RUN_ID)).thenReturn(run);
        when(waitGroupStore.findGroup(GROUP_ID)).thenReturn(Optional.of(group()));
        when(nodeWorkItemStore.findByIdentity(any())).thenReturn(Optional.empty());

        receiver.round();

        verify(waitGroupStore, never()).completeMember(any());
        assertThat(receiver.snapshot()).containsEntry("waitMemberReceiverIsolatedTotal", 1L);
    }

    /** 别人已经写过这条成员：不重复写、也不再叫分发器。 */
    @Test
    void anAlreadyCompletedMemberIsNotWrittenTwice() {
        givenDueMember();
        status("SUCCEEDED");
        result("SUCCEEDED", 0, "done");
        completion(false, WaitMemberState.SUCCEEDED, null);

        receiver.round();

        verify(recoveryDispatcher, never()).wake(anyLong());
        assertThat(receiver.snapshot())
                .containsEntry("waitMemberReceiverDuplicateTotal", 1L)
                .containsEntry("waitMemberReceiverCompletedTotal", 0L);
    }

    /** 这一轮扫不动（库读不出来）：不带走调度线程，下一轮照跑。 */
    @Test
    void aFailingRoundIsSwallowedAndTheNextRoundStillRuns() {
        when(waitGroupStore.scanDueMembers(anyString(), nullable(String.class), any(), anyInt()))
                .thenThrow(new IllegalStateException("库读不了"))
                .thenReturn(List.of());

        assertThat(receiver.safeRound()).isZero();
        assertThat(receiver.snapshot())
                .containsEntry("waitMemberReceiverFailuresTotal", 1L)
                .containsEntry("waitMemberReceiverRounds", 1L);

        assertThat(receiver.safeRound()).isZero();
        assertThat(receiver.snapshot()).containsEntry("waitMemberReceiverRounds", 2L);
    }

    /** 一批里第一个成员出错，后面的成员照旧处理。 */
    @Test
    void oneBadMemberDoesNotStopTheBatch() {
        WaitMember bad = member();
        bad.setMemberIdentity("bad-member");
        bad.setDispatchProofJson("{}");
        WaitMember good = member();
        good.setDispatchProofJson(proof("task-1").toJson(objectMapper));
        givenDue(bad, good);
        givenRunAndGroup();
        status("SUCCEEDED");
        result("SUCCEEDED", 0, "done");
        completion(true, WaitMemberState.SUCCEEDED, null);

        assertThat(receiver.round()).isEqualTo(2);

        assertThat(receiver.snapshot())
                .containsEntry("waitMemberReceiverIsolatedTotal", 1L)
                .containsEntry("waitMemberReceiverCompletedTotal", 1L);
    }

    /** 名额与用量还没收干净：不写成员终态，把这条成员推后，下一轮重来。 */
    @Test
    void aMemberWhoseSettlementIsNotDoneIsNotWritten() {
        givenDueMember();
        status("SUCCEEDED");
        result("SUCCEEDED", 0, "done");
        Mockito.lenient().when(settlement.settlePrompt(any(), any(), any(), any(), any(), any()))
                .thenReturn(new WaitMemberSettlement.Outcome(false, "release:NOT_FOUND"));

        receiver.round();

        verify(waitGroupStore, never()).completeMember(any());
        verify(recoveryDispatcher, never()).wake(anyLong());
        verify(waitGroupStore).rescheduleMember(eq(GROUP_ID), eq(MEMBER_IDENTITY), any(), eq(6));
        assertThat(receiver.snapshot())
                .containsEntry("waitMemberReceiverSettlementFailuresTotal", 1L)
                .containsEntry("waitMemberReceiverCompletedTotal", 0L);
    }

    /** 收尾拿到了这次调用的完整事实：终态名、结果体、以及要交给模型的那份正文。 */
    @Test
    void theSettlementSeesTheTerminalFacts() {
        givenDueMember();
        status("SUCCEEDED");
        result("SUCCEEDED", 0, "done");
        completion(true, WaitMemberState.SUCCEEDED, null);

        receiver.round();

        ArgumentCaptor<String> statusName = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<SandboxJobResultAdapter.ResolvedPromptResult> preview =
                ArgumentCaptor.forClass(SandboxJobResultAdapter.ResolvedPromptResult.class);
        verify(settlement).settlePrompt(any(), any(), statusName.capture(), any(), preview.capture(), any());
        assertThat(statusName.getValue()).isEqualTo("SUCCEEDED");
        assertThat(preview.getValue().output().text())
                .as("交给收尾的正文与写进成员结果的是同一份")
                .isEqualTo("{\"ok\":true,\"stdout\":\"done\"}");
    }

    /** 连续写库失败达到上限时报警一次，计数不再无限涨，成员状态不动。 */
    @Test
    void consecutiveWriteFailuresAlertOnceAtTheThreshold() {
        WaitMember member = new WaitMember();
        member.setId(41L);
        member.setGroupId(GROUP_ID);
        member.setRunId(RUN_ID);
        member.setMemberIdentity(MEMBER_IDENTITY);
        Logger logger = (Logger) LoggerFactory.getLogger(WaitMemberResultReceiver.class);
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        try {
            for (int i = 1; i <= 25; i++) {
                ReflectionTestUtils.invokeMethod(receiver, "recordWriteFailure", member,
                        new IllegalStateException("PostgreSQL 拒收工具输出里的空字符"));
            }
            long alerts = appender.list.stream()
                    .filter(event -> event.getLevel() == Level.ERROR)
                    .filter(event -> event.getFormattedMessage().contains("连续"))
                    .count();
            assertThat(alerts).as("达到上限只报警一次，之后按最大退避重试但不再刷屏").isEqualTo(1);
            @SuppressWarnings("unchecked")
            Map<String, Integer> counts = (Map<String, Integer>)
                    ReflectionTestUtils.getField(receiver, "consecutiveWriteFailures");
            assertThat(counts).hasSize(1);
            assertThat(counts.values()).containsExactly(25);
        } finally {
            logger.detachAppender(appender);
        }
    }
}
