package world.willfrog.agentlangchain.control.dualpool;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.module.paramnames.ParameterNamesModule;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import org.springframework.test.util.ReflectionTestUtils;
import world.willfrog.agent.platform.capacity.SchedulerRoundScope;
import world.willfrog.agent.platform.capacity.SchedulerStateStore;
import world.willfrog.agent.platform.coordination.RunCoordination;
import world.willfrog.agent.platform.coordination.RunCoordinationStore;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.agent.platform.lease.ProcessInstanceIdentity;
import world.willfrog.agent.platform.lease.RunServiceLeaseStore;
import world.willfrog.agent.platform.mapper.AgentRunMapper;
import world.willfrog.agent.platform.model.AgentRunStatus;
import world.willfrog.agent.platform.service.AgentRunEventService;
import world.willfrog.agent.platform.service.AgentRunStateStore;
import world.willfrog.agent.platform.workitem.NodeWorkItem;
import world.willfrog.agent.platform.workitem.NodeWorkItemIdentity;
import world.willfrog.agent.platform.workitem.NodeWorkItemMutationResult;
import world.willfrog.agent.platform.workitem.NodeWorkItemState;
import world.willfrog.agent.platform.workitem.NodeWorkItemStore;
import world.willfrog.agent.platform.workitem.SchedulerVersion;
import world.willfrog.agent.platform.workitem.ServiceOwnershipFence;
import world.willfrog.agentlangchain.execution.DualPoolWaitGroupNodeExecutor;
import world.willfrog.agentlangchain.execution.LangchainLinearRunPipelineImpl;
import world.willfrog.agentlangchain.execution.LangchainTodoNodeExecutor;
import world.willfrog.agentlangchain.execution.LangchainWorkflowResult;
import world.willfrog.agentlangchain.gateway.RunOwnershipGateway;
import world.willfrog.agentlangchain.planning.LangchainTodoPlan;
import world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlocked;
import world.willfrog.alphafrogmicro.common.racing.error.ModelSendBlockedException;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 单循环直接执行（DIRECT_LOOP）的协调与执行入口：
 * 新工作项创建、挂起分段不判失败（下一段尚未可见与已存在两种）、成功/失败收尾带次数、
 * 追问后新代际重入、RECEIVED 阶段首段准备失败的终态收尾、已终态不重复写，以及恢复阻止失败补丁。
 */
class DatabaseDualPoolWorkHandlerDirectLoopTest {

    private static final String RUN_ID = "run-direct";
    private static final String DIRECT_NODE_ID = "__dual_pool_direct__";
    private static final String DIRECT_EXT =
            "{\"form_experiment\":{\"applied\":{\"planningMode\":\"direct\",\"mode\":\"legacy_all_tools\"}}}";
    private static final String TEST_INSTANCE = "agent@localhost@"
            + ProcessHandle.current().pid() + "@test-instance";

    private AgentRunMapper runMapper;
    private NodeWorkItemStore workItemStore;
    private RunCoordinationStore coordinationStore;
    private SchedulerStateStore stateStore;
    private DualPoolRunAdmissionRegistry admissionRegistry;
    private RunServiceLeaseStore leaseStore;
    private LangchainLinearRunPipelineImpl dualPoolRunContext;
    private DualPoolWaitGroupNodeExecutor waitGroupNodeExecutor;
    private DualPoolDispatcher dispatcher;
    private AgentRunEventService eventService;
    private DatabaseDualPoolWorkHandler handler;

    @BeforeEach
    void setUp() {
        runMapper = mock(AgentRunMapper.class);
        workItemStore = mock(NodeWorkItemStore.class);
        coordinationStore = mock(RunCoordinationStore.class);
        stateStore = mock(SchedulerStateStore.class);
        admissionRegistry = mock(DualPoolRunAdmissionRegistry.class);
        leaseStore = mock(RunServiceLeaseStore.class);
        dualPoolRunContext = mock(LangchainLinearRunPipelineImpl.class);
        waitGroupNodeExecutor = mock(DualPoolWaitGroupNodeExecutor.class);
        dispatcher = mock(DualPoolDispatcher.class);
        eventService = mock(AgentRunEventService.class);
        ProcessInstanceIdentity identity = mock(ProcessInstanceIdentity.class);
        when(identity.value()).thenReturn(TEST_INSTANCE);
        RunOwnershipGateway ownership = mock(RunOwnershipGateway.class);
        SchedulerVersionPolicy versionPolicy = mock(SchedulerVersionPolicy.class);
        Mockito.lenient().when(versionPolicy.isDualPoolFamily(any(AgentRun.class))).thenReturn(true);
        ObjectMapper objectMapper = new ObjectMapper().registerModule(new ParameterNamesModule());
        handler = new DatabaseDualPoolWorkHandler(
                runMapper,
                dualPoolRunContext,
                workItemStore,
                mock(NodeWorkPlanAdapter.class),
                mock(LangchainTodoNodeExecutor.class),
                eventService,
                objectMapper,
                dispatcher,
                admissionRegistry,
                versionPolicy,
                waitGroupNodeExecutor,
                coordinationStore,
                stateStore,
                leaseStore,
                identity,
                TestSchedulerSettings.propertyOnly(
                        DualPoolSchedulerSettings.KEY_GLOBAL_HIGH_WATERMARK, "-1",
                        DualPoolSchedulerSettings.KEY_GLOBAL_LOW_WATERMARK, "-1"),
                ownership,
                null,
                mock(AgentRunStateStore.class),
                mock(world.willfrog.agent.platform.event.AgentRunFinalizationService.class),
                300, 1000, 5000, 120, new FrozenEffectiveSettings());
        ReflectionTestUtils.setField(handler, "claimant", "worker-direct");
    }

    @Test
    void receivedDirectRunCreatesDirectLoopWorkItemWithoutPlanningItem() {
        stubCoordination(run(AgentRunStatus.RECEIVED));
        when(runMapper.advancePlanGeneration(eq(RUN_ID), eq("user-1"), eq(AgentRunStatus.RECEIVED),
                eq(0), eq(0), anyString(), anyLong())).thenReturn(0);
        when(workItemStore.create(any(), any())).thenReturn(NodeWorkItemMutationResult.success());

        handler.coordinateRun(new RunCoordinationHint(RUN_ID, null));

        ArgumentCaptor<NodeWorkItem> created = ArgumentCaptor.forClass(NodeWorkItem.class);
        verify(workItemStore).create(created.capture(), any());
        assertThat(created.getValue().getNodeId()).isEqualTo(DIRECT_NODE_ID);
        JsonNode payload = readJson(created.getValue().getPayloadJson());
        assertThat(payload.path("kind").asText()).isEqualTo("DIRECT_LOOP");
        assertThat(payload.path("workflow").asText()).isEqualTo("direct");
        verify(dispatcher).offerNode(new NodeWorkItemIdentity(RUN_ID, 0, DIRECT_NODE_ID, 0, 0));
    }

    @Test
    void suspendedCommittedDirectSegmentIsNotFailedWhenNextSegmentNotVisibleYet() {
        stubCoordination(run(AgentRunStatus.EXECUTING));
        NodeWorkItem suspended = row(DIRECT_NODE_ID, 0, NodeWorkItemState.RESULT_COMMITTED,
                "{\"kind\":\"DIRECT_LOOP\",\"workflow\":\"direct\","
                        + "\"waitGroup\":{\"modelTurn\":0,\"nextSegmentSequence\":1,\"memberCount\":1}}");
        when(workItemStore.listLatestSegments(RUN_ID, 0)).thenReturn(List.of(suspended));

        handler.coordinateRun(new RunCoordinationHint(RUN_ID, null));

        verify(dualPoolRunContext, never()).persistDualPoolFailureWithoutPlan(any(), anyString(), any(), anyInt());
        verify(dualPoolRunContext, never()).persistDualPoolWorkflowResult(any(), any());
        verify(dualPoolRunContext, never()).rebuildDualPoolNodeContextForFailure(anyString());
        verify(coordinationStore).markCoordinationServed(eq(RUN_ID), anyLong(), anyInt(), any());
    }

    @Test
    void suspendedCommittedDirectSegmentOffersNextSegmentWhenItAlreadyExists() {
        stubCoordination(run(AgentRunStatus.EXECUTING));
        NodeWorkItem next = row(DIRECT_NODE_ID, 1, NodeWorkItemState.RUNNABLE,
                "{\"kind\":\"DIRECT_LOOP\",\"workflow\":\"direct\","
                        + "\"nodeLoopCheckpoint\":{\"modelTurn\":1,\"toolCallsUsed\":1}}");
        when(workItemStore.listLatestSegments(RUN_ID, 0)).thenReturn(List.of(next));

        handler.coordinateRun(new RunCoordinationHint(RUN_ID, null));

        verify(dispatcher).offerNode(new NodeWorkItemIdentity(RUN_ID, 0, DIRECT_NODE_ID, 0, 1));
        verify(dualPoolRunContext, never()).persistDualPoolFailureWithoutPlan(any(), anyString(), any(), anyInt());
        verify(dualPoolRunContext, never()).persistDualPoolWorkflowResult(any(), any());
        verify(coordinationStore).markCoordinationServed(eq(RUN_ID), anyLong(), anyInt(), any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void directSuccessPersistsWorkflowResultWithFinalAnswerAndToolCalls() throws Exception {
        stubCoordination(run(AgentRunStatus.EXECUTING));
        NodeWorkItem done = row(DIRECT_NODE_ID, 0, NodeWorkItemState.RESULT_COMMITTED,
                "{\"segmentResult\":{\"kind\":\"DIRECT_LOOP\",\"success\":true,\"output\":\"答案\","
                        + "\"summary\":\"答案\",\"finalAnswer\":\"答案\",\"toolCallsUsed\":2,"
                        + "\"cumulativeToolCallsUsed\":2}}");
        when(workItemStore.listLatestSegments(RUN_ID, 0)).thenReturn(List.of(done));
        LangchainTodoPlan minimal = LangchainTodoPlan.builder()
                .analysis("direct").items(List.of())
                .executionMode(world.willfrog.agent.workflow.PlanExecutionMode.LINEAR)
                .build();
        LangchainLinearRunPipelineImpl.DualPoolNodeContext context =
                new LangchainLinearRunPipelineImpl.DualPoolNodeContext(
                        run(AgentRunStatus.EXECUTING), minimal, "目标", null, null);
        when(dualPoolRunContext.rebuildDualPoolNodeContext(RUN_ID)).thenReturn(context);
        when(dualPoolRunContext.persistDualPoolWorkflowResult(eq(context), any())).thenReturn(true);
        when(workItemStore.listUnfinishedByRun(RUN_ID)).thenReturn(List.of());

        handler.coordinateRun(new RunCoordinationHint(RUN_ID, null));

        ArgumentCaptor<LangchainWorkflowResult> result = ArgumentCaptor.forClass(LangchainWorkflowResult.class);
        verify(dualPoolRunContext).persistDualPoolWorkflowResult(eq(context), result.capture());
        assertThat(result.getValue().isSuccess()).isTrue();
        assertThat(result.getValue().getFinalAnswer()).isEqualTo("答案");
        assertThat(result.getValue().getToolCallsUsed()).isEqualTo(2);
        assertThat(result.getValue().getCompletedTodos()).isEmpty();
        assertThat(result.getValue().getPlan()).isSameAs(minimal);
    }

    @Test
    @SuppressWarnings("unchecked")
    void directFailurePersistsMetadataWithToolCallsUsedFromSegmentResult() {
        stubCoordination(run(AgentRunStatus.EXECUTING));
        NodeWorkItem failed = row(DIRECT_NODE_ID, 0, NodeWorkItemState.RESULT_COMMITTED,
                "{\"segmentResult\":{\"kind\":\"DIRECT_LOOP\",\"success\":false,"
                        + "\"failureReason\":\"direct_loop_max_turns_exceeded\","
                        + "\"failureMetadata\":{\"max_turns\":20,\"used_turns\":20},\"toolCallsUsed\":3}}");
        when(workItemStore.listLatestSegments(RUN_ID, 0)).thenReturn(List.of(failed));
        when(dualPoolRunContext.persistDualPoolFailureWithoutPlan(
                any(AgentRun.class), anyString(), any(), anyInt())).thenReturn(true);
        when(workItemStore.listUnfinishedByRun(RUN_ID)).thenReturn(List.of());

        handler.coordinateRun(new RunCoordinationHint(RUN_ID, null));

        ArgumentCaptor<Map<String, Object>> metadata = ArgumentCaptor.forClass(Map.class);
        ArgumentCaptor<Integer> toolCalls = ArgumentCaptor.forClass(Integer.class);
        verify(dualPoolRunContext).persistDualPoolFailureWithoutPlan(
                any(AgentRun.class), eq("direct_loop_max_turns_exceeded"), metadata.capture(), toolCalls.capture());
        assertThat(toolCalls.getValue()).isEqualTo(3);
        assertThat(metadata.getValue())
                .containsEntry("tool_calls_used", 3)
                .containsEntry("max_turns", 20)
                .containsEntry("used_turns", 20);
    }

    @Test
    @SuppressWarnings("unchecked")
    void directExecutionFailureReadsToolCallsFromCheckpoint() {
        stubCoordination(run(AgentRunStatus.EXECUTING));
        NodeWorkItem failed = row(DIRECT_NODE_ID, 1, NodeWorkItemState.EXECUTION_FAILED,
                "{\"nodeLoopCheckpoint\":{\"modelTurn\":1,\"toolCallsUsed\":4},\"executionFailure\":\"boom\"}");
        when(workItemStore.listLatestSegments(RUN_ID, 0)).thenReturn(List.of(failed));
        when(dualPoolRunContext.persistDualPoolFailureWithoutPlan(
                any(AgentRun.class), anyString(), any(), anyInt())).thenReturn(true);
        when(workItemStore.listUnfinishedByRun(RUN_ID)).thenReturn(List.of());

        handler.coordinateRun(new RunCoordinationHint(RUN_ID, null));

        ArgumentCaptor<Map<String, Object>> metadata = ArgumentCaptor.forClass(Map.class);
        ArgumentCaptor<Integer> toolCalls = ArgumentCaptor.forClass(Integer.class);
        verify(dualPoolRunContext).persistDualPoolFailureWithoutPlan(
                any(AgentRun.class), eq("boom"), metadata.capture(), toolCalls.capture());
        assertThat(toolCalls.getValue()).isEqualTo(4);
        assertThat(metadata.getValue()).containsEntry("tool_calls_used", 4);
    }

    @Test
    void followUpReentryCreatesNewGenerationDirectLoopWorkItem() {
        AgentRun followUp = run(AgentRunStatus.RECEIVED);
        followUp.setPlanGeneration(1);
        stubCoordination(followUp);
        when(workItemStore.listLatestSegments(RUN_ID, 1)).thenReturn(List.of());
        when(workItemStore.listUnfinishedByRun(RUN_ID)).thenReturn(List.of());
        when(workItemStore.maxPlanGenerationByRun(RUN_ID)).thenReturn(1);
        when(runMapper.advancePlanGeneration(eq(RUN_ID), eq("user-1"), eq(AgentRunStatus.RECEIVED),
                eq(1), eq(1), anyString(), anyLong())).thenReturn(1);
        when(workItemStore.create(any(), any())).thenReturn(NodeWorkItemMutationResult.success());

        handler.coordinateRun(new RunCoordinationHint(RUN_ID, null));

        ArgumentCaptor<NodeWorkItem> created = ArgumentCaptor.forClass(NodeWorkItem.class);
        verify(workItemStore).create(created.capture(), any());
        assertThat(created.getValue().getPlanGeneration()).isEqualTo(1);
        assertThat(created.getValue().getNodeId()).isEqualTo(DIRECT_NODE_ID);
        assertThat(readJson(created.getValue().getPayloadJson()).path("kind").asText()).isEqualTo("DIRECT_LOOP");
        verify(dispatcher).offerNode(new NodeWorkItemIdentity(RUN_ID, 1, DIRECT_NODE_ID, 0, 0));
    }

    @Test
    void receivedFirstSegmentFailureWritesTerminalFailedFromReceived() {
        AgentRun received = run(AgentRunStatus.RECEIVED);
        stubCoordination(received);
        NodeWorkItem failed = row(DIRECT_NODE_ID, 0, NodeWorkItemState.RESULT_COMMITTED,
                "{\"segmentResult\":{\"kind\":\"DIRECT_LOOP\",\"success\":false,"
                        + "\"failureReason\":\"dual_pool_direct_prepare_failed\",\"toolCallsUsed\":0}}");
        when(workItemStore.listLatestSegments(RUN_ID, 0)).thenReturn(List.of(failed));
        when(dualPoolRunContext.persistDualPoolFailureWithoutPlan(
                any(AgentRun.class), anyString(), any(), anyInt(), eq(AgentRunStatus.RECEIVED)))
                .thenReturn(true);
        when(workItemStore.listUnfinishedByRun(RUN_ID)).thenReturn(List.of());
        when(workItemStore.countUnfinishedByRun(RUN_ID)).thenReturn(0);

        handler.coordinateRun(new RunCoordinationHint(RUN_ID, null));

        verify(dualPoolRunContext).persistDualPoolFailureWithoutPlan(
                any(AgentRun.class), eq("dual_pool_direct_prepare_failed"), any(), eq(0),
                eq(AgentRunStatus.RECEIVED));
        verify(workItemStore, never()).create(any(), any());
        verify(runMapper, never()).advancePlanGeneration(anyString(), anyString(), any(), anyInt(),
                anyInt(), anyString(), anyLong());
    }

    @Test
    void executingDirectFailureAlreadyTerminalReleasesWithoutRewritingTerminal() {
        AgentRun executing = run(AgentRunStatus.EXECUTING);
        AgentRun failedRun = run(AgentRunStatus.FAILED);
        AgentRun received = run(AgentRunStatus.RECEIVED);
        stubCoordination(executing);
        when(runMapper.findById(RUN_ID)).thenReturn(executing, failedRun);
        NodeWorkItem failed = row(DIRECT_NODE_ID, 0, NodeWorkItemState.RESULT_COMMITTED,
                "{\"segmentResult\":{\"kind\":\"DIRECT_LOOP\",\"success\":false,"
                        + "\"failureReason\":\"dual_pool_direct_prepare_failed\",\"toolCallsUsed\":0}}");
        when(workItemStore.listLatestSegments(RUN_ID, 0)).thenReturn(List.of(failed));
        when(workItemStore.listUnfinishedByRun(RUN_ID)).thenReturn(List.of());

        handler.coordinateRun(new RunCoordinationHint(RUN_ID, null));

        verify(dualPoolRunContext, never()).persistDualPoolFailureWithoutPlan(any(), anyString(), any(), anyInt());
        verify(dualPoolRunContext, never()).persistDualPoolFailureWithoutPlan(
                any(), anyString(), any(), anyInt(), any());
        verify(dualPoolRunContext, never()).persistDualPoolWorkflowResult(any(), any());
        verify(admissionRegistry).releaseBusinessPermitIfCurrent(eq(RUN_ID), anyLong(), any());
    }

    @Test
    void resumeSendBlockedDirectSegmentCommitsDirectLoopFailurePatchWithCounts() throws Exception {
        AgentRun executing = run(AgentRunStatus.EXECUTING);
        NodeWorkItemIdentity identity = new NodeWorkItemIdentity(RUN_ID, 0, DIRECT_NODE_ID, 0, 1);
        NodeWorkItem item = row(DIRECT_NODE_ID, 1, NodeWorkItemState.RUNNABLE,
                "{\"kind\":\"DIRECT_LOOP\",\"workflow\":\"direct\",\"toolCallsUsed\":1,"
                        + "\"nodeLoopCheckpoint\":{\"modelTurn\":1,\"toolCallsUsed\":2,\"messages\":[]}}");
        item.setNodeAttempt(0);
        ServiceOwnershipFence fence = new ServiceOwnershipFence(TEST_INSTANCE, 1L);
        when(admissionRegistry.isAdmitted(RUN_ID)).thenReturn(true);
        when(admissionRegistry.currentOwnershipFence(RUN_ID)).thenReturn(Optional.of(fence));
        when(runMapper.findById(RUN_ID)).thenReturn(executing);
        when(workItemStore.findByIdentity(identity)).thenReturn(Optional.of(item));
        when(workItemStore.claim(eq(identity), any(), eq("worker-direct"), any(), eq(SchedulerVersion.DUAL_POOL_V2),
                eq(fence))).thenAnswer(call -> Optional.of(
                        new world.willfrog.agent.platform.workitem.NodeWorkItemClaim(
                                identity, "worker-direct", 3, OffsetDateTime.now().plusMinutes(1))));
        when(workItemStore.startExecution(eq(identity), eq(3), eq("worker-direct")))
                .thenReturn(NodeWorkItemMutationResult.success());
        when(workItemStore.commitSegmentResult(eq(identity), any(), anyString(), any()))
                .thenReturn(NodeWorkItemMutationResult.success());
        when(waitGroupNodeExecutor.resumeSendBlock(eq(identity), any()))
                .thenReturn(new ModelSendBlockedException(ModelSendBlocked.PROMPT_SOURCE_MISSING, "repro"));

        handler.executeNode(identity);

        ArgumentCaptor<String> patchJson = ArgumentCaptor.forClass(String.class);
        verify(workItemStore).commitSegmentResult(eq(identity), any(), patchJson.capture(), any());
        JsonNode result = readJson(patchJson.getValue()).path("segmentResult");
        assertThat(result.path("kind").asText()).isEqualTo("DIRECT_LOOP");
        assertThat(result.path("success").asBoolean()).isFalse();
        assertThat(result.path("failureReason").asText()).isEqualTo(ModelSendBlocked.PROMPT_SOURCE_MISSING);
        assertThat(result.path("toolCallsUsed").asInt()).isEqualTo(2);
        assertThat(result.path("cumulativeToolCallsUsed").asInt()).isEqualTo(3);
        verify(waitGroupNodeExecutor, never()).executeSegment(any());
    }

    private AgentRun run(AgentRunStatus status) {
        AgentRun run = new AgentRun();
        run.setId(RUN_ID);
        run.setUserId("user-1");
        run.setStatus(status);
        run.setExt(DIRECT_EXT);
        run.setSchedulerVersion(SchedulerVersion.DUAL_POOL_V2.name());
        run.setPlanGeneration(0);
        run.setRunControlVersion(0L);
        run.setPlanJson("{\"analysis\":\"direct\",\"items\":[],\"executionMode\":\"LINEAR\"}");
        return run;
    }

    private void stubCoordination(AgentRun run) {
        when(runMapper.findById(RUN_ID)).thenReturn(run);
        when(admissionRegistry.currentAdmissionEpoch(RUN_ID)).thenReturn(1L);
        when(admissionRegistry.holdsOwnership(RUN_ID)).thenReturn(true);
        when(admissionRegistry.currentOwnershipFence(RUN_ID))
                .thenReturn(Optional.of(new ServiceOwnershipFence(TEST_INSTANCE, 1L)));
        RunCoordination coordination = new RunCoordination();
        coordination.setRunId(RUN_ID);
        coordination.setSchedulerVersion(SchedulerVersion.DUAL_POOL_V2.name());
        coordination.setPlanGeneration(run.getPlanGeneration());
        coordination.setCoordinationServedRound(0L);
        coordination.setNextVisibleAt(OffsetDateTime.now());
        when(coordinationStore.find(RUN_ID)).thenReturn(Optional.of(coordination));
        when(stateStore.currentRound(SchedulerRoundScope.RUN_COORDINATION)).thenReturn(1L);
        when(coordinationStore.markCoordinationServed(eq(RUN_ID), anyLong(), anyInt(), any())).thenReturn(true);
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

    private static JsonNode readJson(String json) {
        try {
            return new ObjectMapper().readTree(json);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
