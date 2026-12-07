package world.willfrog.agentlangchain.tooljob;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.test.util.ReflectionTestUtils;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.agent.platform.finance.*;
import world.willfrog.agent.platform.model.AgentRunStatus;
import world.willfrog.agent.platform.wait.MemberCompletionRequest;
import world.willfrog.agent.platform.wait.MemberCompletionResult;
import world.willfrog.agent.platform.wait.WaitGroup;
import world.willfrog.agent.platform.wait.WaitGroupState;
import world.willfrog.agent.platform.wait.WaitGroupStore;
import world.willfrog.agent.platform.wait.WaitMember;
import world.willfrog.agent.platform.wait.WaitMemberDispatchProof;
import world.willfrog.agent.platform.wait.WaitMemberState;
import world.willfrog.agent.platform.workitem.NodeWorkItem;
import world.willfrog.agent.platform.workitem.NodeWorkItemStore;
import world.willfrog.agent.platform.workitem.SchedulerVersion;
import world.willfrog.agent.tools.dataanalysis.SqlQueryTools;
import world.willfrog.agent.tools.python.PythonSandboxJobPort;
import world.willfrog.agent.tools.python.PythonSandboxJobRequestAdapter;
import world.willfrog.agent.tools.python.PythonSandboxJobResultAdapter;
import world.willfrog.agent.tools.python.PythonSandboxJobRunnerAdapter;
import world.willfrog.agent.tools.python.PythonSandboxTools;
import world.willfrog.agent.tools.sandboxjob.*;
import world.willfrog.agentlangchain.control.dualpool.DualPoolRecoveryDispatcher;
import world.willfrog.agentlangchain.control.dualpool.FrozenEffectiveSettings;
import world.willfrog.agentlangchain.control.dualpool.TestSchedulerSettings;
import world.willfrog.agentlangchain.gateway.RunOwnershipGateway;
import world.willfrog.alphafrogmicro.common.deployment.DeploymentIdentity;
import world.willfrog.alphafrogmicro.sandbox.idl.GetTaskResultRequest;
import world.willfrog.alphafrogmicro.sandbox.idl.GetTaskStatusRequest;
import world.willfrog.alphafrogmicro.sandbox.idl.PythonSandboxService;
import world.willfrog.alphafrogmicro.sandbox.idl.TaskResultResponse;
import world.willfrog.alphafrogmicro.sandbox.idl.TaskStatusResponse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 结果接收方测试共用的准备与造数方法：等待组存储、归属核对、沙箱服务、结算、恢复分发这些协作者的
 * 替身，接收方实例，以及造一条到期成员、给它沙箱状态与终态结果的辅助方法。本类不放用例。
 *
 * <p>默认构建里的 {@link WaitMemberResultReceiverTest} 与验收构建里的结果接收方验收测试都继承它：
 * 两边的用例用同一套替身与造数方法，准备代码只写一份。</p>
 */
abstract class WaitMemberResultReceiverTestSupport {

    static final long GROUP_ID = 7L;
    static final String MEMBER_IDENTITY = "node-1:s1:tc-1";
    static final String RUN_ID = "run-receiver";
    static final long RUN_CONTROL_VERSION = 5L;
    static final long CONTEXT_VERSION = 33L;

    final ObjectMapper objectMapper = new ObjectMapper();
    WaitGroupStore waitGroupStore;
    RunOwnershipGateway ownership;
    NodeWorkItemStore nodeWorkItemStore;
    PythonSandboxService sandboxService;
    PythonSandboxTools pythonSandboxTools;
    WaitMemberSettlement settlement;
    DualPoolRecoveryDispatcher recoveryDispatcher;
    WaitMemberResultReceiver receiver;

    @BeforeEach
    void setUp() {
        SandboxJobAdapterRegistry.clearForTests();
        waitGroupStore = Mockito.mock(WaitGroupStore.class);
        ownership = Mockito.mock(RunOwnershipGateway.class);
        Mockito.lenient().when(ownership.requireIdentity()).thenReturn(
                new DeploymentIdentity("stage5a-test", "gen-" + "a".repeat(64)));
        Mockito.lenient().when(ownership.currentDeploymentId()).thenReturn("stage5a-test");
        Mockito.lenient().when(ownership.currentLaneTag()).thenReturn((String) null);
        nodeWorkItemStore = Mockito.mock(NodeWorkItemStore.class);
        sandboxService = Mockito.mock(PythonSandboxService.class);
        pythonSandboxTools = Mockito.mock(PythonSandboxTools.class);
        settlement = Mockito.mock(WaitMemberSettlement.class);
        recoveryDispatcher = Mockito.mock(DualPoolRecoveryDispatcher.class);
        receiver = new WaitMemberResultReceiver(waitGroupStore, ownership, nodeWorkItemStore,
                settlement, recoveryDispatcher, objectMapper,
                TestSchedulerSettings.propertyOnly(
                        "agent.langchain.wait-member.receiver.batch-size", "8",
                        "agent.langchain.wait-member.receiver.backoff-base-ms", "1000",
                        "agent.langchain.wait-member.receiver.backoff-max-ms", "15000",
                        "agent.langchain.wait-member.receiver.max-backoff-step", "6"),
                4096, 1000L, new FrozenEffectiveSettings());
        Mockito.lenient().when(settlement.settlePrompt(any(), any(), any(), any(), any(), any()))
                .thenReturn(new WaitMemberSettlement.Outcome(true, null));

        Mockito.lenient().when(waitGroupStore.rescheduleMember(anyLong(), anyString(), any(), anyInt()))
                .thenReturn(true);
        Mockito.lenient().when(pythonSandboxTools.formatTerminalResult(
                anyString(), any(), any(), any(), any(), any()))
                .thenReturn("{\"ok\":true,\"stdout\":\"done\"}");
        // 既有接收器编排用例只替换正文；业务分类仍用真实 Python 适配器。
        var classifier = new PythonSandboxJobResultAdapter(new FinanceToolResultFormatter(objectMapper), null);
        SandboxJobResultAdapter textStub = new SandboxJobResultAdapter() {
            public boolean isSuccess(SandboxTerminalResultView terminal) { return classifier.isSuccess(terminal); }
            public String errorCodeOf(SandboxTerminalResultView terminal) { return classifier.errorCodeOf(terminal); }
            public world.willfrog.alphafrogmicro.common.racing.prompt.PromptText formatTerminalResultText(
                    SandboxTerminalResultView terminal, Object ignored) {
                // 本接收器测试替身明确产生普通 stdout 事实，真实建议分支另用真实适配器。
                return world.willfrog.alphafrogmicro.common.racing.prompt.PromptText.runtimeData(
                        formatTerminalResult(terminal, ignored));
            }
            public String formatTerminalResult(SandboxTerminalResultView terminal, Object ignored) {
                return pythonSandboxTools.formatTerminalResult(terminal.statusName(),
                        (TaskResultResponse) terminal.nativePayload(), RUN_ID, null, "node-1", "tc-1");
            }
        };
        PythonSandboxJobRunnerAdapter stubRunner = new PythonSandboxJobRunnerAdapter(sandboxService, new world.willfrog.agent.tools.sandboxjob.SandboxJobObservability(null));
        PythonSandboxJobPort stubPort = new PythonSandboxJobPort(sandboxService, new PythonSandboxJobRequestAdapter(),
                stubRunner, null);
        SandboxJobAdapterRegistry.register(new SandboxJobAdapters(
                new PythonSandboxJobRequestAdapter(), stubRunner, textStub, null, null, stubPort));
        // 查询工具与 Python 工具共用同一个沙箱端口实现，只是登记的工具名不同。
        SandboxJobAdapterRegistry.register(new SandboxJobAdapters(
                new world.willfrog.agent.tools.dataanalysis.SqlQueryJobRequestAdapter(), stubRunner,
                textStub, null, null, stubPort));
    }

    @AfterEach
    void clearAdapters() {
        SandboxJobAdapterRegistry.clearForTests();
    }

    PythonSandboxTools installRealAdapters() {
        SandboxJobAdapterRegistry.clearForTests();
        PythonSandboxTools python = ToolJobPromptTestFixture.configureTool(new PythonSandboxTools(objectMapper));
        ReflectionTestUtils.setField(python, "pythonSandboxService", sandboxService);
        ReflectionTestUtils.invokeMethod(python, "registerSandboxJobAdapters");
        SqlQueryTools query = ToolJobPromptTestFixture.configureTool(new SqlQueryTools(objectMapper));
        ReflectionTestUtils.setField(query, "pythonSandboxService", sandboxService);
        ReflectionTestUtils.invokeMethod(query, "registerSandboxJobAdapters");
        return python;
    }

    // ==================== 造数据 ====================

    WaitMember givenDueMember() {
        return givenDueMemberWithProof(proof("task-1"));
    }

    WaitMember givenDueMemberWithProof(WaitMemberDispatchProof proof) {
        WaitMember member = member();
        member.setDispatchProofJson(proof.toJson(objectMapper));
        givenDue(member);
        givenRunAndGroup();
        return member;
    }

    void givenDue(WaitMember... members) {
        Mockito.lenient().when(waitGroupStore.scanDueMembers(anyString(), nullable(String.class), any(), anyInt()))
                .thenReturn(List.of(members));
    }

    void givenRunAndGroup() {
        Mockito.lenient().when(ownership.findOwnedRun(RUN_ID))
                .thenReturn(run(AgentRunStatus.EXECUTING));
        Mockito.lenient().when(waitGroupStore.findGroup(GROUP_ID)).thenReturn(Optional.of(group()));
        Mockito.lenient().when(nodeWorkItemStore.findByIdentity(any())).thenReturn(Optional.of(segment()));
    }

    void status(String statusName) {
        // 沙箱按请求的任务号回答：测试里问哪个任务，回的就是那个任务的号。
        Mockito.lenient().when(sandboxService.getTaskStatus(any(GetTaskStatusRequest.class)))
                .thenAnswer(invocation -> TaskStatusResponse.newBuilder()
                        .setTaskId(invocation.getArgument(0, GetTaskStatusRequest.class).getTaskId())
                        .setStatus(statusName)
                        .setFinishedAt("2026-09-25T02:03:04.123456")
                        .build());
    }

    void result(String statusName, int exitCode, String text) {
        // 终态结果体要满足校验器的完整性要求：成功要有输出，失败要有报错信息。
        boolean failed = "FAILED".equals(statusName) || "CANCELED".equals(statusName);
        Mockito.lenient().when(sandboxService.getTaskResult(any(GetTaskResultRequest.class)))
                .thenAnswer(invocation -> TaskResultResponse.newBuilder()
                        .setTaskId(invocation.getArgument(0, GetTaskResultRequest.class).getTaskId())
                        .setStatus(statusName)
                        .setExitCode(exitCode)
                        .setStdout(failed ? "" : text)
                        .setStderr(failed ? text : "")
                        .build());
    }

    void completion(boolean applied, WaitMemberState state, Long notificationId) {
        Mockito.lenient().when(waitGroupStore.completeMember(any())).thenReturn(
                new MemberCompletionResult(applied, state, WaitGroupState.READY, 1, 1, notificationId));
    }

    MemberCompletionRequest capturedRequest() {
        ArgumentCaptor<MemberCompletionRequest> request =
                ArgumentCaptor.forClass(MemberCompletionRequest.class);
        verify(waitGroupStore).completeMember(request.capture());
        return request.getValue();
    }

    static WaitMemberDispatchProof proof(String taskId) {
        return new WaitMemberDispatchProof(WaitMemberDispatchProof.CURRENT_SCHEMA_VERSION,
                "op-1", taskId, "sha256:fingerprint", "{\"code\":\"print(1)\"}",
                "{\"units\":1}", "{\"reservationId\":\"r-1\"}", OffsetDateTime.now().toString());
    }

    static WaitMember member() {
        WaitMember member = new WaitMember();
        member.setId(41L);
        member.setGroupId(GROUP_ID);
        member.setRunId(RUN_ID);
        member.setMemberSeq(0);
        member.setMemberIdentity(MEMBER_IDENTITY);
        member.setToolCallId("tc-1");
        member.setToolName("executePython");
        member.setExternalOperationId("op-1");
        member.setState(WaitMemberState.RUNNING.name());
        member.setNextPollAt(OffsetDateTime.now().minusSeconds(1));
        member.setPollCount(1);
        member.setBackoffStep(1);
        member.setCreatedAt(OffsetDateTime.now().minusSeconds(30));
        return member;
    }

    static WaitGroup group() {
        WaitGroup group = new WaitGroup();
        group.setId(GROUP_ID);
        group.setRunId(RUN_ID);
        group.setPlanGeneration(2);
        group.setNodeId("node-1");
        group.setNodeAttempt(1);
        group.setSegmentSequence(3);
        // 这一组的模型回合：库里这一列非空，放行策略按它比对「点的是哪一次调用」。
        group.setModelTurn(0);
        group.setState(WaitGroupState.WAITING.name());
        return group;
    }

    static NodeWorkItem segment() {
        NodeWorkItem item = new NodeWorkItem();
        item.setRunId(RUN_ID);
        item.setPlanGeneration(2);
        item.setNodeId("node-1");
        item.setNodeAttempt(1);
        item.setSegmentSequence(3);
        item.setContextVersion(CONTEXT_VERSION);
        item.setRunControlVersion(RUN_CONTROL_VERSION);
        return item;
    }

    static AgentRun run(AgentRunStatus status) {
        AgentRun run = new AgentRun();
        run.setId(RUN_ID);
        run.setUserId("receiver-fixture-user");
        run.setStatus(status);
        run.setSchedulerVersion(SchedulerVersion.DUAL_POOL_V2.name());
        run.setPlanGeneration(2);
        run.setRunControlVersion(RUN_CONTROL_VERSION);
        return run;
    }
}
