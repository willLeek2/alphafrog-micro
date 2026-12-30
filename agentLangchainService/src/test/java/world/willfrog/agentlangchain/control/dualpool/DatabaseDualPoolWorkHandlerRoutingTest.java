package world.willfrog.agentlangchain.control.dualpool;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.mockito.Mockito;
import world.willfrog.agent.platform.childrun.ChildRunIntentStore;
import world.willfrog.agent.platform.childrun.ChildRunIntentView;
import world.willfrog.agent.platform.capacity.SchedulerRoundScope;
import world.willfrog.agent.platform.capacity.SchedulerStateStore;
import world.willfrog.agent.platform.coordination.RunCoordination;
import world.willfrog.agent.platform.coordination.RunCoordinationDeferReason;
import world.willfrog.agent.platform.coordination.RunCoordinationStore;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.agent.platform.lease.ProcessInstanceIdentity;
import world.willfrog.agent.platform.lease.RunServiceLease;
import world.willfrog.agent.platform.lease.RunServiceLeaseStore;
import world.willfrog.agent.platform.lease.ServiceOwnershipScope;
import world.willfrog.agent.platform.mapper.AgentRunMapper;
import world.willfrog.agent.platform.model.AgentRunStatus;
import world.willfrog.agent.platform.event.AgentRunFinalizationService;
import world.willfrog.agent.platform.service.AgentRunEventService;
import world.willfrog.agent.platform.service.AgentRunStateStore;
import world.willfrog.agent.platform.workitem.NodeWorkItemMutationResult;
import world.willfrog.agent.platform.workitem.NodeWorkItem;
import world.willfrog.agent.platform.workitem.NodeWorkItemIdentity;
import world.willfrog.agent.platform.workitem.NodeWorkItemState;
import world.willfrog.agent.platform.workitem.NodeWorkItemStore;
import world.willfrog.agent.platform.workitem.ServiceOwnershipFence;
import world.willfrog.agentlangchain.execution.DualPoolWaitGroupNodeExecutor;
import world.willfrog.agentlangchain.execution.LangchainLinearRunPipelineImpl;
import world.willfrog.agentlangchain.execution.LangchainTodoNodeExecutor;
import world.willfrog.agentlangchain.gateway.LaneScopeGateway;
import world.willfrog.agentlangchain.gateway.RunOwnershipGateway;
import world.willfrog.alphafrogmicro.common.deployment.DeploymentIdentity;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;
import java.util.Set;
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
import world.willfrog.agentlangchain.control.dualpool.TestSchedulerSettings;
import world.willfrog.alphafrogmicro.common.lane.LaneContext;

/**
 * 共享候选按行路由：三个版本排在同一份候选里，选出来之后按每一行冻结的版本分别对待。
 *
 * <p>候选共享、能不能接手不共享。旧版本的 Run 只有拿到服务所有权之后才进旧入口；所有权在别的
 * 进程手上时这一轮不接手，并按所有权原因把它推后——不推后它会一直停在候选页首，页数一满，
 * 排在它后面的双池 Run 永远看不见。版本按 Run 主表上冻结的那一个走，资格行上的只是镜像。</p>
 */
class DatabaseDualPoolWorkHandlerRoutingTest {

    private static final String TEST_INSTANCE = "agent@localhost@"
            + ProcessHandle.current().pid() + "@test-instance";
    private static final String DEPLOYMENT_ID = "beta-test";
    private static final String GENERATION = "gen-" + "a".repeat(64);

    private RunCoordinationStore coordinationStore;
    private SchedulerStateStore stateStore;
    private AgentRunMapper runMapper;
    private NodeWorkItemStore workItemStore;
    private DualPoolRunAdmissionRegistry admissionRegistry;
    private SchedulerVersionPolicy versionPolicy;
    private RunServiceLeaseStore leaseStore;
    private AgentRunEventService eventService;
    /** 读数用的登记表：这一份用例顺带量「节点领取有效期、两次重试与服务所有权有效期」有没有登记在用的值。 */
    private final FrozenEffectiveSettings frozenEffectiveSettings = new FrozenEffectiveSettings();

    private DatabaseDualPoolWorkHandler handler;
    private LangchainLinearRunPipelineImpl dualPoolRunContext;
    private ProcessInstanceIdentity identity;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        coordinationStore = Mockito.mock(RunCoordinationStore.class);
        stateStore = Mockito.mock(SchedulerStateStore.class);
        runMapper = Mockito.mock(AgentRunMapper.class);
        workItemStore = Mockito.mock(NodeWorkItemStore.class);
        admissionRegistry = Mockito.mock(DualPoolRunAdmissionRegistry.class);
        versionPolicy = Mockito.mock(SchedulerVersionPolicy.class);
        leaseStore = Mockito.mock(RunServiceLeaseStore.class);
        eventService = Mockito.mock(AgentRunEventService.class);
        identity = Mockito.mock(ProcessInstanceIdentity.class);
        Mockito.lenient().when(admissionRegistry.snapshotRunIds()).thenReturn(Set.of());
        Mockito.lenient().when(stateStore.currentRound(any())).thenReturn(1L);
        Mockito.lenient().when(identity.value()).thenReturn(TEST_INSTANCE);
        Mockito.lenient().when(versionPolicy.isDualPoolFamily(any(world.willfrog.agent.platform.entity.AgentRun.class)))
                .thenReturn(true);
        dualPoolRunContext = Mockito.mock(LangchainLinearRunPipelineImpl.class);
        // 上限与水位按默认值；这一份用例量的是路由，不是参数解析。
        handler = handlerWith(TestSchedulerSettings.propertyOnly(), null);
    }

    /** 同一组替身换一份调度参数或部署归属再建一个处理器：扫描门与容量判定的用例各取所需。 */
    private DatabaseDualPoolWorkHandler handlerWith(DualPoolSchedulerSettings settings,
                                                    RunOwnershipGateway ownership) {
        return new DatabaseDualPoolWorkHandler(
                runMapper,
                dualPoolRunContext,
                workItemStore,
                Mockito.mock(NodeWorkPlanAdapter.class),
                Mockito.mock(LangchainTodoNodeExecutor.class),
                eventService,
                new ObjectMapper(),
                Mockito.mock(DualPoolDispatcher.class),
                admissionRegistry,
                versionPolicy,
                Mockito.mock(DualPoolWaitGroupNodeExecutor.class),
                coordinationStore,
                stateStore,
                leaseStore,
                identity,
                settings,
                ownership,
                null,
                300, 1000, 5000, 120, frozenEffectiveSettings);
    }

    /**
     * 四个启动冻结的值各自登记归一化之后真正在用的数。
     *
     * <p>读数里这几项报的是这里登记的数，不是属性请求值；服务所有权有效期至少 1 秒。</p>
     */
    @Test
    void preparingInterruptedExitStopsAfterThirtyAttemptsAndRestoresInterrupt() {
        NodeWorkItemIdentity original = new NodeWorkItemIdentity("run", 2, "node", 1, 0);
        handler.preparingExitRetrySleepMs = 0L;
        org.mockito.Mockito.doThrow(new IllegalStateException("DB unavailable"))
                .when(workItemStore).acknowledgeWorkerExit(original, 3);
        Thread.currentThread().interrupt();
        try {
            org.assertj.core.api.Assertions.assertThatThrownBy(
                            () -> handler.acknowledgePreparingInterruptedWorkerExit(original, 3))
                    .isInstanceOf(IllegalStateException.class)
                    .hasMessageContaining("DB unavailable");
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
            verify(workItemStore, org.mockito.Mockito.times(30)).acknowledgeWorkerExit(original, 3);
        } finally {
            Thread.interrupted();
            world.willfrog.agent.platform.dataanalysis.MemberPreparingInterruption.consume();
        }
    }

    @Test
    void preparingInterruptedExitRetriesOriginalClaimEpochAndRestoresInterrupt() {
        NodeWorkItemIdentity original = new NodeWorkItemIdentity("run", 2, "node", 1, 0);
        handler.preparingExitRetrySleepMs = 0L;
        java.util.concurrent.atomic.AtomicInteger attempts = new java.util.concurrent.atomic.AtomicInteger();
        org.mockito.Mockito.doAnswer(call -> {
            if (attempts.incrementAndGet() == 1) throw new IllegalStateException("DB unavailable");
            return null;
        }).when(workItemStore).acknowledgeWorkerExit(original, 3);
        Thread.currentThread().interrupt();
        try {
            handler.acknowledgePreparingInterruptedWorkerExit(original, 3);
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
            verify(workItemStore, org.mockito.Mockito.times(2)).acknowledgeWorkerExit(original, 3);
            verify(workItemStore, never()).acknowledgeWorkerExit(original, 4);
            verify(workItemStore, never()).reportExecutionFailure(any(), anyInt(), anyString(), anyString());
        } finally {
            Thread.interrupted();
            world.willfrog.agent.platform.dataanalysis.MemberPreparingInterruption.consume();
        }
    }

    @Test
    void normalWorkerFinallyConsumesPreparingMarkerAndRetriesItsOriginalExitReceipt() {
        String runId = "run-interrupted-receipt";
        NodeWorkItemIdentity identity = new NodeWorkItemIdentity(runId, 0, "__dual_pool_planning__", 0, 0);
        AgentRun run = run(runId, "DUAL_POOL_V2");
        run.setStatus(AgentRunStatus.RECEIVED);
        NodeWorkItem item = new NodeWorkItem();
        item.setRunId(runId);
        item.setPlanGeneration(0);
        item.setNodeId(identity.nodeId());
        item.setNodeAttempt(0);
        item.setSegmentSequence(0);
        item.setState(NodeWorkItemState.RUNNABLE.name());
        item.setSchedulerVersion("DUAL_POOL_V2");
        item.setContextVersion(0L);
        item.setRunControlVersion(0L);
        item.setClaimEpoch(0);
        item.setPayloadJson("{\"kind\":\"PLANNING\"}");
        ServiceOwnershipFence fence = new ServiceOwnershipFence(TEST_INSTANCE, 1L);
        when(admissionRegistry.isAdmitted(runId)).thenReturn(true);
        when(admissionRegistry.currentOwnershipFence(runId)).thenReturn(Optional.of(fence));
        when(runMapper.findById(runId)).thenReturn(run);
        when(workItemStore.findByIdentity(identity)).thenReturn(Optional.of(item));
        when(workItemStore.claim(eq(identity), any(), anyString(), any(), any(), eq(fence)))
                .thenAnswer(call -> Optional.of(new world.willfrog.agent.platform.workitem.NodeWorkItemClaim(
                        identity, call.getArgument(2), 3, OffsetDateTime.now().plusMinutes(1))));
        when(workItemStore.startExecution(eq(identity), eq(3), anyString()))
                .thenReturn(world.willfrog.agent.platform.workitem.NodeWorkItemMutationResult.success());
        when(dualPoolRunContext.prepareDualPoolRun(run)).thenAnswer(call -> {
            world.willfrog.agent.platform.dataanalysis.MemberPreparingInterruption.mark();
            Thread.currentThread().interrupt();
            return null;
        });
        when(workItemStore.commitSegmentResult(eq(identity), any(), anyString(), any()))
                .thenReturn(world.willfrog.agent.platform.workitem.NodeWorkItemMutationResult.success());
        java.util.concurrent.atomic.AtomicInteger attempts = new java.util.concurrent.atomic.AtomicInteger();
        Mockito.doAnswer(call -> {
            if (attempts.incrementAndGet() == 1) throw new IllegalStateException("DB temporarily unavailable");
            return null;
        }).when(workItemStore).acknowledgeWorkerExit(identity, 3);
        try {
            handlerWithClaimIdentity().executeNode(identity);
            verify(workItemStore, Mockito.times(2)).acknowledgeWorkerExit(identity, 3);
            verify(workItemStore, never()).acknowledgeWorkerExit(identity, 4);
            verify(workItemStore, never()).reportExecutionFailure(any(), anyInt(), anyString(), anyString());
            verify(dualPoolRunContext).clearDualPoolNodeContext(runId);
            assertThat(world.willfrog.agent.platform.dataanalysis.MemberPreparingInterruption.consume()).isFalse();
            assertThat(Thread.currentThread().isInterrupted()).isTrue();
        } finally {
            Thread.interrupted();
            world.willfrog.agent.platform.dataanalysis.MemberPreparingInterruption.consume();
        }
    }

    @Test
    void theEffectiveLeaseAndRetryValuesAreRegisteredForTheReading() {
        assertThat(frozenEffectiveSettings.inUseBy(DualPoolSchedulerSettings.KEY_NODE_WORKER_CLAIM_LEASE_SECONDS))
                .containsEntry("DatabaseDualPoolWorkHandler", 300L);
        assertThat(frozenEffectiveSettings.inUseBy(DualPoolSchedulerSettings.KEY_COORDINATION_DEFER_RETRY_MS))
                .containsEntry("DatabaseDualPoolWorkHandler", 1000L);
        assertThat(frozenEffectiveSettings.inUseBy(DualPoolSchedulerSettings.KEY_HINT_QUEUE_FULL_RETRY_MS))
                .containsEntry("DatabaseDualPoolWorkHandler", 5000L);
        assertThat(frozenEffectiveSettings.inUseBy(DualPoolSchedulerSettings.KEY_SERVICE_LEASE_TTL_SECONDS))
                .containsEntry("DatabaseDualPoolWorkHandler", 120L);
    }


    /** 本进程已经握着这条 Run 的服务所有权：读一次就够，不必再写一遍。 */
    private void ownedByThisProcess(String runId) {
        RunServiceLease lease = new RunServiceLease(runId, TEST_INSTANCE, 1L,
                OffsetDateTime.now().minusMinutes(1), OffsetDateTime.now(),
                OffsetDateTime.now().plusMinutes(2));
        Mockito.lenient().when(leaseStore.find(runId)).thenReturn(Optional.of(lease));
    }

    /**
     * 读到或领到的这一代要写回准入组件：只更新数据库不更新那里，本进程会带着旧代际去写，
     * 条件语句全部落空，看起来像「什么都没发生」。
     */
    @Test
    void theOwnershipThisRoundActuallyHasIsWrittenBackToTheAdmissionRegistry() {
        when(coordinationStore.scanDue(10)).thenReturn(List.of(candidate("run-owned", "DUAL_POOL_V2")));
        when(runMapper.findById("run-owned")).thenReturn(run("run-owned", "DUAL_POOL_V2"));
        ownedByThisProcess("run-owned");

        handler.scanRunnableRuns(10);
        verify(admissionRegistry).bindFence("run-owned", new ServiceOwnershipFence(TEST_INSTANCE, 1L));

        // 库里没有、这次现领一条：领到的代际（这里是 5）要写回，不能还留着上一轮的旧号。
        when(coordinationStore.scanDue(10)).thenReturn(List.of(candidate("run-fresh", "DUAL_POOL_V2")));
        when(runMapper.findById("run-fresh")).thenReturn(run("run-fresh", "DUAL_POOL_V2"));
        when(leaseStore.find("run-fresh")).thenReturn(Optional.empty());
        when(leaseStore.acquire(eq("run-fresh"), anyString(), any(Duration.class)))
                .thenReturn(Optional.of(new RunServiceLease("run-fresh", TEST_INSTANCE, 5L,
                        OffsetDateTime.now(), OffsetDateTime.now(), OffsetDateTime.now().plusMinutes(2))));

        handler.scanRunnableRuns(10);
        verify(admissionRegistry).bindFence("run-fresh", new ServiceOwnershipFence(TEST_INSTANCE, 5L));
    }

    @Test
    void retiredVersionCandidatesAreSkippedWithoutSettlingAsBadRecords() {
        // 库里的历史行仍可能是 LEGACY 或 DUAL_POOL_V1：执行层已经不接手，但它们不是坏记录。
        // 不改状态、不领服务所有权、不按坏记录结算，只记一次账后跳过。
        when(coordinationStore.scanDue(10)).thenReturn(List.of(
                candidate("run-retired-legacy", "LEGACY"),
                candidate("run-retired-v1", "DUAL_POOL_V1")));
        when(runMapper.findById("run-retired-legacy")).thenReturn(run("run-retired-legacy", "LEGACY"));
        when(runMapper.findById("run-retired-v1")).thenReturn(run("run-retired-v1", "DUAL_POOL_V1"));

        assertThat(handler.scanRunnableRuns(10)).isEmpty();
        verify(leaseStore, never()).acquire(anyString(), anyString(), any(Duration.class));
        verify(admissionRegistry, never()).settleUnreadableVersionRun(any());
        assertThat(handler.routingSnapshot()).containsEntry("routingIsolatedTotal", 2L);
    }

    @Test
    void onlyRetiredCoordinationCandidatesDoNotAdvanceTheRound() {
        // 库里只剩已下线版本的非终态行：没有可服务的候选，本地也没有已受理的 Run。
        // 这一轮按空闲处理，不刷新连续错过轮数，也不推进 RUN_COORDINATION 轮次。
        when(coordinationStore.scanDue(10)).thenReturn(List.of(
                candidate("run-retired-legacy", "LEGACY"),
                candidate("run-retired-v1", "DUAL_POOL_V1")));
        when(runMapper.findById("run-retired-legacy")).thenReturn(run("run-retired-legacy", "LEGACY"));
        when(runMapper.findById("run-retired-v1")).thenReturn(run("run-retired-v1", "DUAL_POOL_V1"));
        when(admissionRegistry.snapshotRunIds()).thenReturn(Set.of());

        assertThat(handler.scanRunnableRuns(10)).isEmpty();

        verify(coordinationStore, never()).refreshCoordinationMissedRounds(anyLong());
        verify(stateStore, never()).advanceRound(any());
        verify(stateStore, never()).currentRound(any());
    }

    @Test
    void unknownVersionCandidatesAreIsolated() {
        when(coordinationStore.scanDue(10)).thenReturn(List.of(candidate("run-unknown", "DUAL_POOL_V9")));
        when(runMapper.findById("run-unknown")).thenReturn(run("run-unknown", "DUAL_POOL_V9"));

        assertThat(handler.scanRunnableRuns(10)).isEmpty();
        verify(leaseStore, never()).acquire(anyString(), anyString(), any(Duration.class));
        assertThat(handler.routingSnapshot())
                .containsEntry("routingIsolatedTotal", 1L)
                .containsEntry("routingIsolatedLastRound", 1L);
    }

    /**
     * 调度版本读不出来的候选：交给坏记录处理，把所属运行标失败并移出可领取集合。
     * 处理没成（所有权在别人手上或处理器不在）时上一组用例量的是失败关闭。
     */
    @Test
    void anUnknownVersionCandidateIsSettledAsABadRecord() {
        when(coordinationStore.scanDue(10)).thenReturn(List.of(candidate("run-unknown", "")));
        AgentRun run = run("run-unknown", "");
        when(runMapper.findById("run-unknown")).thenReturn(run);
        when(admissionRegistry.settleUnreadableVersionRun(run)).thenReturn(true);

        assertThat(handler.scanRunnableRuns(10)).isEmpty();
        verify(admissionRegistry).settleUnreadableVersionRun(run);
        assertThat(handler.routingSnapshot()).containsEntry("routingIsolatedTotal", 1L);
    }

    /**
     * 已终态的 Run 即使调度版本读不出来也不改写：先判终态，交给终态残留处理取消未完成分段，
     * 不进入坏记录结算。这条用例覆盖「协调器分支先判断终态」那一步。
     */
    @Test
    void aTerminalRunWithUnreadableVersionIsClosedInsteadOfRewritten() {
        when(coordinationStore.scanDue(10)).thenReturn(List.of(candidate("run-terminal-bad", "")));
        AgentRun run = run("run-terminal-bad", "");
        run.setStatus(AgentRunStatus.COMPLETED);
        when(runMapper.findById("run-terminal-bad")).thenReturn(run);
        ownedByThisProcess("run-terminal-bad");
        NodeWorkItem left = new NodeWorkItem();
        left.setRunId("run-terminal-bad");
        left.setPlanGeneration(0);
        left.setNodeId("todo-1");
        left.setNodeAttempt(0);
        left.setSegmentSequence(0);
        left.setState(NodeWorkItemState.WAITING.name());
        left.setSchedulerVersion("DUAL_POOL_V2");
        left.setContextVersion(0L);
        left.setRunControlVersion(0L);
        left.setClaimEpoch(0);
        when(workItemStore.listUnfinishedByRun("run-terminal-bad")).thenReturn(List.of(left));
        when(workItemStore.cancel(eq(left.identity()), anyLong(), anyInt(), eq("run_status_COMPLETED")))
                .thenReturn(NodeWorkItemMutationResult.success());
        when(workItemStore.countUnfinishedByRun("run-terminal-bad")).thenReturn(0);

        assertThat(handler.scanRunnableRuns(10)).isEmpty();

        verify(admissionRegistry, never()).settleUnreadableVersionRun(any());
        verify(workItemStore).cancel(left.identity(), 0L, 0, "run_status_COMPLETED");
    }

    /**
     * 运行已经是终态、却还有未完成分段：运行协调每轮扫到这类 Run 时取消残留分段，
     * 不借恢复把它接回执行链。这是「终态残留」那一类记录在运行期的唯一处理路径。
     */
    @Test
    void aTerminalRunWithResidueIsClosedAtRuntime() {
        AgentRun run = run("run-terminal", "DUAL_POOL_V2");
        run.setStatus(AgentRunStatus.COMPLETED);
        when(runMapper.findById("run-terminal")).thenReturn(run);
        ownedByThisProcess("run-terminal");
        NodeWorkItem left = new NodeWorkItem();
        left.setRunId("run-terminal");
        left.setPlanGeneration(0);
        left.setNodeId("todo-1");
        left.setNodeAttempt(0);
        left.setSegmentSequence(0);
        left.setState(NodeWorkItemState.WAITING.name());
        left.setSchedulerVersion("DUAL_POOL_V2");
        left.setContextVersion(0L);
        left.setRunControlVersion(0L);
        left.setClaimEpoch(0);
        when(workItemStore.listUnfinishedByRun("run-terminal")).thenReturn(List.of(left));
        when(workItemStore.cancel(eq(left.identity()), anyLong(), anyInt(), eq("run_status_COMPLETED")))
                .thenReturn(NodeWorkItemMutationResult.success());
        when(workItemStore.countUnfinishedByRun("run-terminal")).thenReturn(0);

        assertThat(handler.closeIfTerminal("run-terminal")).isTrue();

        verify(workItemStore).cancel(left.identity(), 0L, 0, "run_status_COMPLETED");
    }

    @Test
    void aCandidateWhoseRowDisagreesWithTheRunMasterIsRoutedByTheMaster() {
        // 资格行上写的是旧版本，Run 主表上冻结的是双池：按主表走，不按镜像。
        when(coordinationStore.scanDue(10)).thenReturn(List.of(candidate("run-mirror", "LEGACY")));
        AgentRun master = run("run-mirror", "DUAL_POOL_V2");
        when(runMapper.findById("run-mirror")).thenReturn(master);
        ownedByThisProcess("run-mirror");
        when(admissionRegistry.isAdmitted("run-mirror")).thenReturn(true);

        assertThat(handler.scanRunnableRuns(10))
                .as("按主表路由：它走双池那一路")
                .extracting(RunCoordinationHint::runId)
                .containsExactly("run-mirror");
    }

    @Test
    void admittedDualPoolCandidatesBecomeHints() {
        when(coordinationStore.scanDue(10)).thenReturn(List.of(candidate("run-v2", "DUAL_POOL_V2")));
        AgentRun run = run("run-v2", "DUAL_POOL_V2");
        when(runMapper.findById("run-v2")).thenReturn(run);
        ownedByThisProcess("run-v2");
        when(admissionRegistry.isAdmitted("run-v2")).thenReturn(true);

        assertThat(handler.scanRunnableRuns(10))
                .extracting(RunCoordinationHint::runId)
                .containsExactly("run-v2");
        assertThat(handler.routingSnapshot()).containsEntry("leaseNotAcquiredLastRound", 0L);
    }

    @Test
    void nodeClaimUsesPersistedRunLaneAndRestoresTheCallingThread() {
        String runId = "run-in-lane";
        AgentRun run = run(runId, "DUAL_POOL_V2");
        run.setLaneTag("candidate-lane");
        NodeWorkItemIdentity workIdentity = new NodeWorkItemIdentity(runId, 0, "todo-1", 0, 0);
        NodeWorkItem item = new NodeWorkItem();
        item.setRunId(runId);
        item.setPlanGeneration(0);
        item.setNodeId("todo-1");
        item.setNodeAttempt(0);
        item.setSegmentSequence(0);
        item.setState(NodeWorkItemState.RUNNABLE.name());
        item.setSchedulerVersion("DUAL_POOL_V2");
        item.setContextVersion(0L);
        item.setRunControlVersion(0L);
        item.setClaimEpoch(0);
        ServiceOwnershipFence fence = new ServiceOwnershipFence(TEST_INSTANCE, 1L);
        when(admissionRegistry.isAdmitted(runId)).thenReturn(true);
        when(admissionRegistry.currentOwnershipFence(runId)).thenReturn(Optional.of(fence));
        when(runMapper.findById(runId)).thenReturn(run);
        when(workItemStore.findByIdentity(workIdentity)).thenReturn(Optional.of(item));
        AtomicReference<String> laneAtClaim = new AtomicReference<>();
        when(workItemStore.claim(eq(workIdentity), any(), anyString(), any(), any(), eq(fence)))
                .thenAnswer(invocation -> {
                    laneAtClaim.set(LaneScopeGateway.currentLaneTag());
                    return Optional.empty();
                });
        AgentRun caller = run("caller", "DUAL_POOL_V2");
        caller.setLaneTag("caller-lane");

        LaneScopeGateway.wrap(caller, () -> {
            handlerWithClaimIdentity().executeNode(workIdentity);
            assertThat(LaneScopeGateway.currentLaneTag()).isEqualTo("caller-lane");
        }).run();

        assertThat(laneAtClaim).hasValue("candidate-lane");
    }

    @Test
    void coordinationTurnUsesPersistedRunLaneWhenCallingThreadHasNone() {
        String runId = "run-coord-lane";
        AgentRun run = run(runId, "DUAL_POOL_V2");
        run.setLaneTag("candidate-lane");
        when(runMapper.findById(runId)).thenReturn(run);
        when(admissionRegistry.currentAdmissionEpoch(runId)).thenReturn(1L);
        when(admissionRegistry.holdsOwnership(runId)).thenReturn(true);
        when(admissionRegistry.currentOwnershipFence(runId))
                .thenReturn(Optional.of(new ServiceOwnershipFence(TEST_INSTANCE, 1L)));
        when(coordinationStore.find(runId)).thenReturn(Optional.of(candidate(runId, "DUAL_POOL_V2")));
        AtomicReference<String> laneAtCoord = new AtomicReference<>();
        when(eventService.shouldMarkExpired(run)).thenAnswer(invocation -> {
            laneAtCoord.set(LaneScopeGateway.currentLaneTag());
            return true;
        });
        LaneContext.clear();

        handler.coordinateRun(new RunCoordinationHint(runId, null));

        assertThat(laneAtCoord).hasValue("candidate-lane");
        assertThat(LaneScopeGateway.currentLaneTag()).isNull();
    }

    /**
     * 双池的候选被别的进程正活着持有时，这一轮什么都不做：不动它的轮次，也不接手。
     *
     * <p>滚动重叠是真实现象，两个进程看的是同一份候选；所有权是唯一能分清「谁该动它」的事实。</p>
     */
    @Test
    void dualPoolCandidatesOwnedByAnotherProcessStayPut() {
        when(coordinationStore.scanDue(10)).thenReturn(List.of(candidate("run-peer", "DUAL_POOL_V2")));
        when(runMapper.findById("run-peer")).thenReturn(run("run-peer", "DUAL_POOL_V2"));
        when(leaseStore.find("run-peer")).thenReturn(Optional.of(new RunServiceLease("run-peer",
                "other-instance", 7L, OffsetDateTime.now(), OffsetDateTime.now(),
                OffsetDateTime.now().plusMinutes(5))));
        when(leaseStore.acquire(eq("run-peer"), anyString(), any(Duration.class)))
                .thenReturn(Optional.empty());

        assertThat(handler.scanRunnableRuns(10)).isEmpty();
        verify(admissionRegistry, never()).restorePersistedToolJob(anyString());
        assertThat(handler.routingSnapshot())
                .containsEntry("leaseNotAcquiredTotal", 1L)
                .containsEntry("leaseNotAcquiredLastRound", 1L);
    }

    @Test
    void dualPoolCandidatesThisProcessNeverAdmittedStayPut() {
        when(coordinationStore.scanDue(10)).thenReturn(List.of(candidate("run-v2", "DUAL_POOL_V2")));
        AgentRun run = run("run-v2", "DUAL_POOL_V2");
        when(runMapper.findById("run-v2")).thenReturn(run);
        ownedByThisProcess("run-v2");
        when(admissionRegistry.isAdmitted("run-v2")).thenReturn(false);
        when(admissionRegistry.takeoverLegacyRun("run-v2")).thenReturn(false);

        assertThat(handler.scanRunnableRuns(10))
                .as("库里有资格记录、持久事实也不足以恢复：不凭一次扫描就执行")
                .isEmpty();
    }

    /**
     * 接手别的进程留下的双池 Run：所有权在自己手上、本进程没受理过，靠持久事实重新取得许可。
     */
    @Test
    void aTakenOverDualPoolRunIsRestoredThroughItsPersistedFacts() {
        when(coordinationStore.scanDue(10)).thenReturn(List.of(candidate("run-dead-peer", "DUAL_POOL_V2")));
        when(runMapper.findById("run-dead-peer")).thenReturn(run("run-dead-peer", "DUAL_POOL_V2"));
        when(leaseStore.acquire(eq("run-dead-peer"), anyString(), any(Duration.class)))
                .thenReturn(Optional.of(new RunServiceLease("run-dead-peer", TEST_INSTANCE, 2L,
                        OffsetDateTime.now(), OffsetDateTime.now(), OffsetDateTime.now().plusMinutes(2))));
        when(admissionRegistry.takeoverLegacyRun("run-dead-peer")).thenReturn(true);

        assertThat(handler.scanRunnableRuns(10))
                .extracting(RunCoordinationHint::runId)
                .containsExactly("run-dead-peer");
    }


    @Test
    void aLocallyAdmittedRunWhoseFamilyChangedIsReleasedInsteadOfHinted() {
        when(coordinationStore.scanDue(10)).thenReturn(List.of());
        when(admissionRegistry.snapshotRunIds()).thenReturn(Set.of("run-replaced"));
        AgentRun run = run("run-replaced", "LEGACY");
        run.setStatus(AgentRunStatus.COMPLETED);
        when(runMapper.findById("run-replaced")).thenReturn(run);
        when(versionPolicy.isDualPoolFamily(run)).thenReturn(false);

        assertThat(handler.scanRunnableRuns(10)).isEmpty();
        verify(admissionRegistry).releaseBusinessPermitIfCurrent(
                Mockito.eq("run-replaced"), Mockito.anyLong(), Mockito.any());
    }

    private ChildRunIntentStore childRunIntents;
    private AgentRunStateStore runStateStore;
    private AgentRunFinalizationService finalizationService;

    /**
     * 走到真实节点领取的用例要注入部署归属：领取者标签由部署标识加本进程启动令牌组成，
     * 部署标识从 {@code RunOwnershipGateway.requireIdentity()} 取。上面那份窄构造器不注入
     * 归属，只用于量路由与扫描的用例。
     */
    private DatabaseDualPoolWorkHandler handlerWithClaimIdentity() {
        RunOwnershipGateway ownership = Mockito.mock(RunOwnershipGateway.class);
        Mockito.when(ownership.requireIdentity())
                .thenReturn(new DeploymentIdentity(DEPLOYMENT_ID, GENERATION));
        Mockito.when(ownership.currentDeploymentId()).thenReturn(DEPLOYMENT_ID);
        return handlerWith(ownership, Mockito.mock(AgentRunEventService.class),
                TestSchedulerSettings.propertyOnly());
    }

    @SuppressWarnings("unchecked")
    private DatabaseDualPoolWorkHandler handlerWith(RunOwnershipGateway ownership,
                                                    AgentRunEventService events,
                                                    DualPoolSchedulerSettings settings) {
        ProcessInstanceIdentity identity = Mockito.mock(ProcessInstanceIdentity.class);
        Mockito.lenient().when(identity.value()).thenReturn(TEST_INSTANCE);
        runStateStore = Mockito.mock(AgentRunStateStore.class);
        finalizationService = Mockito.mock(AgentRunFinalizationService.class);
        return new DatabaseDualPoolWorkHandler(
                runMapper,
                dualPoolRunContext,
                workItemStore,
                Mockito.mock(NodeWorkPlanAdapter.class),
                Mockito.mock(LangchainTodoNodeExecutor.class),
                events,
                new ObjectMapper(),
                Mockito.mock(DualPoolDispatcher.class),
                admissionRegistry,
                versionPolicy,
                Mockito.mock(DualPoolWaitGroupNodeExecutor.class),
                coordinationStore,
                stateStore,
                leaseStore,
                identity,
                settings,
                ownership,
                childRunIntents = Mockito.mock(ChildRunIntentStore.class),
                runStateStore,
                finalizationService,
                300, 1000, 5000, 120, new FrozenEffectiveSettings());
    }

    /**
     * 创建受理标记为 PENDING 的运行，租约缺失或过期时仍按 create_incomplete 关闭：
     * 把 PENDING 判断放在遗留接管入口，不会挡住创建方崩溃后的关闭路径。
     */
    @Test
    void aPendingCreateWithMissingOrExpiredLeaseIsStillClosedAsCreateIncomplete() {
        AgentRunEventService events = Mockito.mock(AgentRunEventService.class);
        DatabaseDualPoolWorkHandler createHandler = handlerWith(null, events, TestSchedulerSettings.propertyOnly());

        AgentRun missingLease = run("run-pending-missing", "DUAL_POOL_V2");
        missingLease.setStatus(AgentRunStatus.RECEIVED);
        missingLease.setExt("{\"form_create_state\":\"PENDING\"}");
        when(coordinationStore.scanDue(10)).thenReturn(List.of(candidate("run-pending-missing", "DUAL_POOL_V2")));
        when(runMapper.findById("run-pending-missing")).thenReturn(missingLease);
        when(workItemStore.countUnfinishedByRun("run-pending-missing")).thenReturn(0);

        assertThat(createHandler.scanRunnableRuns(10)).isEmpty();
        verify(events).closeUnacceptedCreate("run-pending-missing", "user-routing", "create_incomplete");
        verify(admissionRegistry, never()).takeoverLegacyRun("run-pending-missing");

        AgentRun expiredLease = run("run-pending-expired", "DUAL_POOL_V2");
        expiredLease.setStatus(AgentRunStatus.RECEIVED);
        expiredLease.setExt("{\"form_create_state\":\"PENDING\"}");
        when(coordinationStore.scanDue(10)).thenReturn(List.of(candidate("run-pending-expired", "DUAL_POOL_V2")));
        when(runMapper.findById("run-pending-expired")).thenReturn(expiredLease);
        when(workItemStore.countUnfinishedByRun("run-pending-expired")).thenReturn(0);
        when(leaseStore.find("run-pending-expired")).thenReturn(Optional.of(new RunServiceLease(
                "run-pending-expired", TEST_INSTANCE, 1L, OffsetDateTime.now().minusMinutes(3),
                OffsetDateTime.now().minusMinutes(2), OffsetDateTime.now().minusMinutes(1))));

        assertThat(createHandler.scanRunnableRuns(10)).isEmpty();
        verify(events).closeUnacceptedCreate("run-pending-expired", "user-routing", "create_incomplete");
        verify(admissionRegistry, never()).takeoverLegacyRun("run-pending-expired");
    }

    @Test
    void anEmptyScanDoesNotAdvanceTheRoundWhenNothingIsLocallyAdmitted() {
        when(coordinationStore.scanDue(10)).thenReturn(List.of());
        when(admissionRegistry.snapshotRunIds()).thenReturn(Set.of());

        assertThat(handler.scanRunnableRuns(10)).isEmpty();

        verify(coordinationStore, never()).refreshCoordinationMissedRounds(anyLong());
        verify(stateStore, never()).advanceRound(any());
        verify(stateStore, never()).currentRound(any());
    }

    @Test
    void anEmptyScanStillAdvancesTheRoundWhenSomethingIsLocallyAdmitted() {
        when(coordinationStore.scanDue(10)).thenReturn(List.of());
        when(admissionRegistry.snapshotRunIds()).thenReturn(Set.of("run-local"));
        when(runMapper.findById("run-local")).thenReturn(null);

        assertThat(handler.scanRunnableRuns(10)).isEmpty();

        verify(coordinationStore).refreshCoordinationMissedRounds(anyLong());
        verify(stateStore).advanceRound(SchedulerRoundScope.RUN_COORDINATION);
    }

    @Test
    void aNonEmptyScanAdvancesTheRound() {
        when(coordinationStore.scanDue(10)).thenReturn(List.of(candidate("run-scan", "DUAL_POOL_V2")));
        when(runMapper.findById("run-scan")).thenReturn(run("run-scan", "DUAL_POOL_V2"));
        ownedByThisProcess("run-scan");

        handler.scanRunnableRuns(10);

        verify(stateStore).advanceRound(SchedulerRoundScope.RUN_COORDINATION);
    }

    @Test
    void anEmptyNodeScanDoesNotAdvanceTheDispatchRound() {
        when(workItemStore.scanClaimableAcrossDualPool(10)).thenReturn(List.of());

        assertThat(handler.scanRunnableNodes(10)).isEmpty();

        verify(coordinationStore, never()).refreshDispatchMissedRounds(anyLong());
        verify(stateStore, never()).advanceRound(SchedulerRoundScope.NODE_DISPATCH);
    }

    @Test
    void aNonEmptyNodeScanAdvancesTheDispatchRound() {
        NodeWorkItem item = new NodeWorkItem();
        item.setRunId("run-node");
        item.setPlanGeneration(0);
        item.setNodeId("todo_1");
        item.setNodeAttempt(0);
        item.setSegmentSequence(0);
        item.setState("RUNNABLE");
        item.setSchedulerVersion("DUAL_POOL_V2");
        when(workItemStore.scanClaimableAcrossDualPool(10)).thenReturn(List.of(item));
        when(admissionRegistry.isAdmitted("run-node")).thenReturn(true);

        assertThat(handler.scanRunnableNodes(10)).hasSize(1);

        verify(stateStore).advanceRound(SchedulerRoundScope.NODE_DISPATCH);
    }

    /**
     * 扫描有结果、但都是别的部署留下的行：本进程没有可服务的候选，算空闲。
     *
     * <p>扫描是全局的，库里只要有一条谁也服务不了的遗留行，用扫描原始结果做门就会每个周期推进一次
     * 轮次表。这里要求准入过滤后为空时不刷新、不推进，接口也返回空。</p>
     */
    @Test
    void aNodeScanWithNoServiceableCandidateDoesNotAdvanceTheDispatchRound() {
        when(workItemStore.scanClaimableAcrossDualPool(10))
                .thenReturn(List.of(nodeItem("run-other-deployment", "todo_1")));
        when(admissionRegistry.isAdmitted("run-other-deployment")).thenReturn(false);

        assertThat(handler.scanRunnableNodes(10)).isEmpty();

        verify(coordinationStore, never()).refreshDispatchMissedRounds(anyLong());
        verify(stateStore, never()).advanceRound(SchedulerRoundScope.NODE_DISPATCH);
    }

    /** 扫描结果里有人能服务也有人不能：只返回能服务的，轮次照常推进一次。 */
    @Test
    void aNodeScanReturnsOnlyServiceableCandidates() {
        when(workItemStore.scanClaimableAcrossDualPool(10)).thenReturn(List.of(
                nodeItem("run-mine", "todo_1"), nodeItem("run-other-deployment", "todo_2")));
        when(admissionRegistry.isAdmitted("run-mine")).thenReturn(true);
        when(admissionRegistry.isAdmitted("run-other-deployment")).thenReturn(false);

        List<NodeWorkItemIdentity> scannable = handler.scanRunnableNodes(10);

        assertThat(scannable).extracting(NodeWorkItemIdentity::runId).containsExactly("run-mine");
        verify(stateStore).advanceRound(SchedulerRoundScope.NODE_DISPATCH);
    }

    /**
     * 空闲路径上收尾查询仍然执行：所有权在场时，到期候选与本地受理集合都为空，连续三轮也只跳过
     * 轮次推进，不跳过处理。
     */
    @Test
    void anIdleRoundStillSweepsTerminalResidueBeforeSkippingTheRound() {
        RunOwnershipGateway ownership = Mockito.mock(RunOwnershipGateway.class);
        when(ownership.requireIdentity()).thenReturn(new DeploymentIdentity(DEPLOYMENT_ID, GENERATION));
        when(ownership.currentDeploymentId()).thenReturn(DEPLOYMENT_ID);
        DatabaseDualPoolWorkHandler withOwnership =
                handlerWith(TestSchedulerSettings.propertyOnly(), ownership);
        when(coordinationStore.scanDueInScope(eq(DEPLOYMENT_ID), nullable(String.class), anyInt()))
                .thenReturn(List.of());

        for (int round = 0; round < 3; round++) {
            assertThat(withOwnership.scanRunnableRuns(10)).isEmpty();
        }

        verify(workItemStore, times(3)).listTerminalRunIdsWithUnfinishedWork(
                eq(DEPLOYMENT_ID), nullable(String.class), anyInt());
        verify(coordinationStore, never()).refreshCoordinationMissedRounds(anyLong());
        verify(stateStore, never()).advanceRound(SchedulerRoundScope.RUN_COORDINATION);
        verify(stateStore, never()).currentRound(any());
    }

    /**
     * 不限模式的直接用例：两个水位都是 −1 时，走一个真正会做容量判定的协调回合（收到规划节点之前
     * 经过 newNodesAllowed），断言判定语句一次都没有被调用，节点照常创建。
     */
    @Test
    void unlimitedModeSkipsTheCapacityStatementAndStillCreatesThePlanningNode() {
        String runId = "run-unlimited";
        AgentRun run = run(runId, "DUAL_POOL_V2");
        run.setStatus(AgentRunStatus.RECEIVED);
        run.setDeploymentId(DEPLOYMENT_ID);
        when(runMapper.findById(runId)).thenReturn(run);
        when(admissionRegistry.currentAdmissionEpoch(runId)).thenReturn(1L);
        when(admissionRegistry.holdsOwnership(runId)).thenReturn(true);
        when(admissionRegistry.currentOwnershipFence(runId))
                .thenReturn(Optional.of(new ServiceOwnershipFence(TEST_INSTANCE, 1L)));
        when(coordinationStore.find(runId)).thenReturn(Optional.of(candidate(runId, "DUAL_POOL_V2")));
        when(workItemStore.maxPlanGenerationByRun(runId)).thenReturn(0);
        when(runMapper.advancePlanGeneration(eq(runId), eq("user-routing"),
                eq(AgentRunStatus.RECEIVED), eq(0), eq(0), eq(TEST_INSTANCE), eq(1L))).thenReturn(1);
        when(workItemStore.countUnfinishedByRun(runId)).thenReturn(0);
        when(workItemStore.create(any(), any())).thenReturn(NodeWorkItemMutationResult.success());
        when(coordinationStore.markCoordinationServed(anyString(), anyLong(), anyInt(), any()))
                .thenReturn(true);

        DatabaseDualPoolWorkHandler unlimited = handlerWith(
                TestSchedulerSettings.propertyOnly(
                        DualPoolSchedulerSettings.KEY_GLOBAL_HIGH_WATERMARK, "-1",
                        DualPoolSchedulerSettings.KEY_GLOBAL_LOW_WATERMARK, "-1"), null);
        unlimited.coordinateRun(new RunCoordinationHint(runId, null));

        verify(stateStore, never()).decideAndRecord(anyString(), any(), anyInt(), anyInt());
        ArgumentCaptor<NodeWorkItem> created = ArgumentCaptor.forClass(NodeWorkItem.class);
        verify(workItemStore).create(created.capture(), any());
        assertThat(created.getValue().getNodeId()).isEqualTo("__dual_pool_planning__");
    }

    private static NodeWorkItem nodeItem(String runId, String nodeId) {
        NodeWorkItem item = new NodeWorkItem();
        item.setRunId(runId);
        item.setPlanGeneration(0);
        item.setNodeId(nodeId);
        item.setNodeAttempt(0);
        item.setSegmentSequence(0);
        item.setState("RUNNABLE");
        item.setSchedulerVersion("DUAL_POOL_V2");
        return item;
    }

    private static RunCoordination candidate(String runId, String version) {
        RunCoordination coordination = new RunCoordination();
        coordination.setRunId(runId);
        coordination.setSchedulerVersion(version);
        coordination.setPlanGeneration(0);
        coordination.setCoordinationServedRound(0L);
        coordination.setNextVisibleAt(OffsetDateTime.now());
        return coordination;
    }

    private static AgentRun run(String runId, String version) {
        AgentRun run = new AgentRun();
        run.setId(runId);
        run.setUserId("user-routing");
        run.setStatus(AgentRunStatus.EXECUTING);
        run.setSchedulerVersion(version);
        run.setPlanGeneration(0);
        run.setRunControlVersion(0L);
        return run;
    }
}
