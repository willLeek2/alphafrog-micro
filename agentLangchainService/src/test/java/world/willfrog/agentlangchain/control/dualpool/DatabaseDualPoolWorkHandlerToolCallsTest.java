package world.willfrog.agentlangchain.control.dualpool;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.module.paramnames.ParameterNamesModule;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import world.willfrog.agent.platform.coordination.RunCoordination;
import world.willfrog.agent.platform.coordination.RunCoordinationStore;
import world.willfrog.agent.platform.capacity.SchedulerRoundScope;
import world.willfrog.agent.platform.capacity.SchedulerStateStore;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.agent.platform.lease.ProcessInstanceIdentity;
import world.willfrog.agent.platform.lease.RunServiceLeaseStore;
import world.willfrog.agent.platform.mapper.AgentRunMapper;
import world.willfrog.agent.platform.model.AgentRunStatus;
import world.willfrog.agent.platform.workitem.NodeWorkItem;
import world.willfrog.agent.platform.workitem.NodeWorkItemMutationResult;
import world.willfrog.agent.platform.workitem.NodeWorkItemState;
import world.willfrog.agent.platform.workitem.NodeWorkItemStore;
import world.willfrog.agent.platform.workitem.SchedulerVersion;
import world.willfrog.agent.platform.workitem.ServiceOwnershipFence;
import world.willfrog.agentlangchain.execution.DualPoolWaitGroupNodeExecutor;
import world.willfrog.agentlangchain.execution.LangchainLinearRunPipelineImpl;
import world.willfrog.agentlangchain.execution.LangchainTodoNodeExecutor;
import world.willfrog.agentlangchain.gateway.RunOwnershipGateway;
import world.willfrog.agentlangchain.planning.LangchainTodoPlan;
import world.willfrog.agent.workflow.TodoItem;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 收尾汇总的工具调用次数必须按每个节点的最新分段取数。
 *
 * <p>Python 沙箱调用是异步作业：发起调用的分段只写入等待组标记，节点恢复后的下一段才带着计数。
 * 计数写在两个位置：节点正常结束时写进 {@code segmentResult.toolCallsUsed}；节点还在等结果、或者恢复段
 * 执行失败时，只有在创建这一段时写入的 {@code nodeLoopCheckpoint.toolCallsUsed}。四条用例覆盖
 * 成功收尾与三种失败收尾（模型返回失败、并行兄弟节点失败而本节点还在等、恢复段执行失败），
 * 取数一旦退回第 0 段或者漏读检查点，断言就会看到 0 而失败。</p>
 */
class DatabaseDualPoolWorkHandlerToolCallsTest {

    private static final String RUN_ID = "run-tool-calls";
    private static final String TEST_INSTANCE = "agent@localhost@"
            + ProcessHandle.current().pid() + "@test-instance";

    private AgentRunMapper runMapper;
    private NodeWorkItemStore workItemStore;
    private RunCoordinationStore coordinationStore;
    private SchedulerStateStore stateStore;
    private DualPoolRunAdmissionRegistry admissionRegistry;
    private RunServiceLeaseStore leaseStore;
    private LangchainLinearRunPipelineImpl dualPoolRunContext;
    private DatabaseDualPoolWorkHandler handler;

    @BeforeEach
    void setUp() {
        runMapper = Mockito.mock(AgentRunMapper.class);
        workItemStore = Mockito.mock(NodeWorkItemStore.class);
        coordinationStore = Mockito.mock(RunCoordinationStore.class);
        stateStore = Mockito.mock(SchedulerStateStore.class);
        admissionRegistry = Mockito.mock(DualPoolRunAdmissionRegistry.class);
        leaseStore = Mockito.mock(RunServiceLeaseStore.class);
        dualPoolRunContext = Mockito.mock(LangchainLinearRunPipelineImpl.class);
        ProcessInstanceIdentity identity = Mockito.mock(ProcessInstanceIdentity.class);
        when(identity.value()).thenReturn(TEST_INSTANCE);
        RunOwnershipGateway ownership = Mockito.mock(RunOwnershipGateway.class);
        SchedulerVersionPolicy versionPolicy = Mockito.mock(SchedulerVersionPolicy.class);
        Mockito.lenient().when(versionPolicy.isDualPoolFamily(any(AgentRun.class))).thenReturn(true);
        // 带参数名模块的 mapper：计划 JSON 由本用例写入，处理器读回时要和 Spring 里的 mapper 结果一致。
        ObjectMapper objectMapper = new ObjectMapper().registerModule(new ParameterNamesModule());
        handler = new DatabaseDualPoolWorkHandler(
                runMapper,
                dualPoolRunContext,
                workItemStore,
                Mockito.mock(NodeWorkPlanAdapter.class),
                Mockito.mock(LangchainTodoNodeExecutor.class),
                Mockito.mock(world.willfrog.agent.platform.service.AgentRunEventService.class),
                objectMapper,
                Mockito.mock(DualPoolDispatcher.class),
                admissionRegistry,
                versionPolicy,
                Mockito.mock(DualPoolWaitGroupNodeExecutor.class),
                coordinationStore,
                stateStore,
                leaseStore,
                identity,
                // 将全局未完成节点上限与恢复阈值均设为 -1，跳过全局暂停判定。
                TestSchedulerSettings.propertyOnly(
                        DualPoolSchedulerSettings.KEY_GLOBAL_HIGH_WATERMARK, "-1",
                        DualPoolSchedulerSettings.KEY_GLOBAL_LOW_WATERMARK, "-1"),
                ownership,
                null,
                Mockito.mock(world.willfrog.agent.platform.service.AgentRunStateStore.class),
                Mockito.mock(world.willfrog.agent.platform.event.AgentRunFinalizationService.class),
                300, 1000, 5000, 120, new FrozenEffectiveSettings());
    }

    @Test
    void completedRunReportsToolCallsFromEveryNodesLatestSegment() throws Exception {
        stubCoordination();
        // 与真实查询一致：每个节点只返回最新的一段。第 0 段是挂起留下的行，不在结果里。
        when(workItemStore.listLatestSegments(RUN_ID, 0)).thenReturn(List.of(
                row("__dual_pool_planning__", 0, NodeWorkItemState.RESULT_COMMITTED,
                        "{\"segmentResult\":{\"success\":true}}"),
                row("todo_1", 1, NodeWorkItemState.RESULT_COMMITTED,
                        "{\"segmentResult\":{\"success\":true,\"output\":\"o1\",\"summary\":\"s1\",\"toolCallsUsed\":4}}"),
                row("todo_2", 1, NodeWorkItemState.RESULT_COMMITTED,
                        "{\"segmentResult\":{\"success\":true,\"output\":\"o2\",\"summary\":\"s2\",\"toolCallsUsed\":1}}")));
        when(workItemStore.countUnfinishedByRun(RUN_ID)).thenReturn(0);
        when(workItemStore.create(any(), any())).thenReturn(NodeWorkItemMutationResult.success());
        when(coordinationStore.markCoordinationServed(eq(RUN_ID), anyLong(), anyInt(), any())).thenReturn(true);

        handler.coordinateRun(new RunCoordinationHint(RUN_ID, null));

        ArgumentCaptor<NodeWorkItem> created = ArgumentCaptor.forClass(NodeWorkItem.class);
        verify(workItemStore).create(created.capture(), any());
        assertThat(created.getValue().getNodeId()).isEqualTo("__dual_pool_final_answer__");
        JsonNode payload = new ObjectMapper().readTree(created.getValue().getPayloadJson());
        assertThat(payload.path("toolCallsUsed").asInt())
                .as("最终答案节点输入的工具调用次数应是两个节点最新分段之和：4 + 1")
                .isEqualTo(5);
    }

    @Test
    void failedRunReportsToolCallsFromEveryNodesLatestSegment() {
        stubCoordination();
        when(workItemStore.listLatestSegments(RUN_ID, 0)).thenReturn(List.of(
                row("__dual_pool_planning__", 0, NodeWorkItemState.RESULT_COMMITTED,
                        "{\"segmentResult\":{\"success\":true}}"),
                row("todo_1", 1, NodeWorkItemState.RESULT_COMMITTED,
                        "{\"segmentResult\":{\"success\":true,\"output\":\"o1\",\"summary\":\"s1\",\"toolCallsUsed\":4}}"),
                row("todo_2", 1, NodeWorkItemState.RESULT_COMMITTED,
                        "{\"segmentResult\":{\"success\":false,\"failureReason\":\"boom\",\"toolCallsUsed\":1}}")));
        stubFailurePersistence();
        when(workItemStore.listUnfinishedByRun(RUN_ID)).thenReturn(List.of());

        handler.coordinateRun(new RunCoordinationHint(RUN_ID, null));

        assertThat(capturedFailureToolCalls())
                .as("失败收尾的次数应是两个节点最新分段之和：4 + 1")
                .isEqualTo(5);
    }

    @Test
    void failedRunCountsToolsUsedByNodeStillWaitingForSandbox() {
        stubCoordination();
        // todo_1 还在等沙箱结果：最新分段是等待中，次数只记在创建这一段时写下的检查点里。
        when(workItemStore.listLatestSegments(RUN_ID, 0)).thenReturn(List.of(
                row("__dual_pool_planning__", 0, NodeWorkItemState.RESULT_COMMITTED,
                        "{\"segmentResult\":{\"success\":true}}"),
                row("todo_1", 1, NodeWorkItemState.WAITING,
                        "{\"waitGroup\":{\"modelTurn\":1,\"nextSegmentSequence\":2,\"memberCount\":1},"
                                + "\"nodeLoopCheckpoint\":{\"modelTurn\":1,\"toolCallsUsed\":3}}"),
                row("todo_2", 1, NodeWorkItemState.RESULT_COMMITTED,
                        "{\"segmentResult\":{\"success\":false,\"failureReason\":\"boom\",\"toolCallsUsed\":0}}")));
        stubFailurePersistence();
        when(workItemStore.listUnfinishedByRun(RUN_ID)).thenReturn(List.of());

        handler.coordinateRun(new RunCoordinationHint(RUN_ID, null));

        assertThat(capturedFailureToolCalls())
                .as("等待中的节点应按检查点计入 3 次")
                .isEqualTo(3);
    }

    @Test
    void failedRunCountsToolsUsedByNodeWhoseResumeSegmentFailed() {
        stubCoordination();
        // todo_1 的恢复段执行失败：这一行没有分段结果，次数只在检查点里。
        when(workItemStore.listLatestSegments(RUN_ID, 0)).thenReturn(List.of(
                row("__dual_pool_planning__", 0, NodeWorkItemState.RESULT_COMMITTED,
                        "{\"segmentResult\":{\"success\":true}}"),
                row("todo_1", 1, NodeWorkItemState.EXECUTION_FAILED,
                        "{\"nodeLoopCheckpoint\":{\"modelTurn\":1,\"toolCallsUsed\":3},"
                                + "\"executionFailure\":\"boom\"}"),
                row("todo_2", 1, NodeWorkItemState.RESULT_COMMITTED,
                        "{\"segmentResult\":{\"success\":true,\"output\":\"o2\",\"summary\":\"s2\",\"toolCallsUsed\":0}}")));
        stubFailurePersistence();
        when(workItemStore.listUnfinishedByRun(RUN_ID)).thenReturn(List.of());

        handler.coordinateRun(new RunCoordinationHint(RUN_ID, null));

        assertThat(capturedFailureToolCalls())
                .as("执行失败的节点应按检查点计入 3 次")
                .isEqualTo(3);
    }

    /** 取出失败写入时实际传进去的工具调用次数。 */
    private int capturedFailureToolCalls() {
        ArgumentCaptor<Integer> captor = ArgumentCaptor.forClass(Integer.class);
        verify(dualPoolRunContext).persistDualPoolFailureWithoutPlan(
                any(AgentRun.class), anyString(), any(), captor.capture());
        return captor.getValue();
    }

    /** 协调回合要读到的几样状态：一条正在执行、计划已经冻结、协调资格已经存在的 Run。 */
    private void stubCoordination() {
        AgentRun run = new AgentRun();
        run.setId(RUN_ID);
        run.setUserId("user-tool-calls");
        run.setStatus(AgentRunStatus.EXECUTING);
        run.setSchedulerVersion(SchedulerVersion.DUAL_POOL_V2.name());
        run.setPlanGeneration(0);
        run.setRunControlVersion(0L);
        run.setPlanJson(planJson());
        when(runMapper.findById(RUN_ID)).thenReturn(run);
        when(admissionRegistry.currentAdmissionEpoch(RUN_ID)).thenReturn(1L);
        when(admissionRegistry.holdsOwnership(RUN_ID)).thenReturn(true);
        when(admissionRegistry.currentOwnershipFence(RUN_ID))
                .thenReturn(Optional.of(new ServiceOwnershipFence(TEST_INSTANCE, 1L)));
        RunCoordination coordination = new RunCoordination();
        coordination.setRunId(RUN_ID);
        coordination.setSchedulerVersion(SchedulerVersion.DUAL_POOL_V2.name());
        coordination.setPlanGeneration(0);
        coordination.setCoordinationServedRound(0L);
        coordination.setNextVisibleAt(OffsetDateTime.now());
        when(coordinationStore.find(RUN_ID)).thenReturn(Optional.of(coordination));
        when(stateStore.currentRound(SchedulerRoundScope.RUN_COORDINATION)).thenReturn(1L);
    }

    /** 失败结果落库这一步的替身：走没有上下文的失败写入路径，并让协调记账成功。 */
    private void stubFailurePersistence() {
        when(workItemStore.countUnfinishedByRun(RUN_ID)).thenReturn(0);
        when(dualPoolRunContext.persistDualPoolFailureWithoutPlan(
                any(AgentRun.class), anyString(), any(), anyInt())).thenReturn(true);
        when(coordinationStore.markCoordinationServed(eq(RUN_ID), anyLong(), anyInt(), any())).thenReturn(true);
    }

    private static String planJson() {
        LangchainTodoPlan plan = LangchainTodoPlan.builder()
                .items(List.of(
                        TodoItem.builder().id("todo_1").sequence(1).description("先查数据").build(),
                        TodoItem.builder().id("todo_2").sequence(2).description("再算收益").build()))
                .build();
        try {
            return new ObjectMapper().writeValueAsString(plan);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static NodeWorkItem row(String nodeId, int segmentSequence, NodeWorkItemState state,
                                    String payloadJson) {
        NodeWorkItem item = new NodeWorkItem();
        item.setRunId(RUN_ID);
        item.setPlanGeneration(0);
        item.setNodeId(nodeId);
        item.setNodeAttempt(0);
        item.setSegmentSequence(segmentSequence);
        item.setState(state.name());
        item.setSchedulerVersion(SchedulerVersion.DUAL_POOL_V2.name());
        item.setContextVersion(0L);
        item.setRunControlVersion(0L);
        item.setClaimEpoch(0);
        item.setPayloadJson(payloadJson);
        return item;
    }
}
