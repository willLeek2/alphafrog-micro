package world.willfrog.agentlangchain.control.dualpool;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import world.willfrog.agent.platform.capacity.SchedulerPermitLayer;
import world.willfrog.agent.platform.capacity.SchedulerPermitLedger;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.agent.platform.event.AgentRunFinalizationService;
import world.willfrog.agent.platform.lease.ProcessInstanceIdentity;
import world.willfrog.agent.platform.lease.RunServiceLease;
import world.willfrog.agent.platform.lease.RunServiceLeaseStore;
import world.willfrog.agent.platform.mapper.AgentRunMapper;
import world.willfrog.agent.platform.model.AgentRunStatus;
import world.willfrog.agent.platform.service.AgentRunEventService;
import world.willfrog.agent.platform.service.AgentRunStateStore;
import world.willfrog.agent.platform.workitem.NodeWorkItem;
import world.willfrog.agent.platform.workitem.NodeWorkItemIdentity;
import world.willfrog.agent.platform.workitem.NodeWorkItemMutationResult;
import world.willfrog.agent.platform.workitem.NodeWorkItemRejection;
import world.willfrog.agent.platform.workitem.NodeWorkItemRejectionReason;
import world.willfrog.agent.platform.workitem.NodeWorkItemState;
import world.willfrog.agent.platform.workitem.NodeWorkItemStore;
import world.willfrog.agent.platform.workitem.NodeWorkItemVersions;
import world.willfrog.agent.platform.workitem.SchedulerVersion;
import world.willfrog.agent.platform.workitem.ServiceOwnershipFence;
import world.willfrog.agentlangchain.gateway.RunOwnershipGateway;
import world.willfrog.alphafrogmicro.common.deployment.DeploymentIdentity;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DualPoolRunAdmissionRegistryTest {

    /** 替身里那条活着的服务所有权：持有人 test-instance、代际 1，与 {@code leaseAcquired()} 对应。 */
    private static final ServiceOwnershipFence FENCE = new ServiceOwnershipFence("test-instance", 1L);
    private static final String GENERATION = "gen-" + "a".repeat(64);

    /** 这条路在读服务所有权有效期：登记之后读数里报的是它归一化之后在用的数。 */
    @Test
    void theEffectiveLeaseTtlIsRegisteredForTheReading() {
        FrozenEffectiveSettings inUse = new FrozenEffectiveSettings();
        new DualPoolRunAdmissionRegistry(mock(SchedulerPermitLedger.class),
                mock(NodeWorkItemStore.class), mock(AgentRunMapper.class), mock(RunServiceLeaseStore.class),
                mock(ProcessInstanceIdentity.class), 120L, inUse);

        assertThat(inUse.inUseBy(DualPoolSchedulerSettings.KEY_SERVICE_LEASE_TTL_SECONDS))
                .containsEntry("DualPoolRunAdmissionRegistry", 120L);
    }

    /**
     * 只量名额语义的替身：服务所有权交给一条「取一次就成功」的服务所有权。受理这条路本来就要先拿到
     * 这条 Run 的服务所有权，拿不到的进程不该受理它，所以替身也必须把这一关摆出来。
     */
    private static DualPoolRunAdmissionRegistry registryThatCanOwnRuns(
            SchedulerPermitLedger permitLedger, NodeWorkItemStore workItems, AgentRunMapper runs) {
        return registryThatCanOwnRuns(permitLedger, workItems, runs, RootRunResolver.identityForTests());
    }

    private static DualPoolRunAdmissionRegistry registryThatCanOwnRuns(
            SchedulerPermitLedger permitLedger, NodeWorkItemStore workItems, AgentRunMapper runs,
            RootRunResolver resolver) {
        RunServiceLeaseStore leaseStore = mock(RunServiceLeaseStore.class);
        ProcessInstanceIdentity identity = mock(ProcessInstanceIdentity.class);
        when(identity.value()).thenReturn("test-instance");
        when(leaseStore.acquire(anyString(), anyString(), any())).thenAnswer(invocation ->
                Optional.of(liveLease(invocation.getArgument(0, String.class))));
        when(leaseStore.find(anyString())).thenAnswer(invocation ->
                Optional.of(liveLease(invocation.getArgument(0, String.class))));
        return new DualPoolRunAdmissionRegistry(permitLedger, workItems, runs, leaseStore, identity, 120L,
                new FrozenEffectiveSettings(), resolver);
    }

    private static RunServiceLease liveLease(String runId) {
        return new RunServiceLease(runId, "test-instance", 1L,
                OffsetDateTime.now(), OffsetDateTime.now(), OffsetDateTime.now().plusMinutes(2));
    }

    @Test
    void childSharesRootPermitAndRetainsItUntilDurableDescendantsSettle() {
        SchedulerPermitLedger ledger = new SchedulerPermitLedger();
        ledger.setLimit(SchedulerPermitLayer.BUSINESS_ADMISSION, 1);
        RootRunResolver resolver = mock(RootRunResolver.class);
        when(resolver.rootRunId("root")).thenReturn("root");
        when(resolver.rootRunId("child")).thenReturn("root");
        when(resolver.rootRunId("other")).thenReturn("other");
        when(resolver.hasUnsettledDescendants("root")).thenReturn(true, false);
        DualPoolRunAdmissionRegistry registry = registryThatCanOwnRuns(
                ledger, mock(NodeWorkItemStore.class), mock(AgentRunMapper.class), resolver);

        assertThat(registry.admitNewRun("root", SchedulerVersion.DUAL_POOL_V2.name())).isTrue();
        assertThat(registry.admitNewRun("child", SchedulerVersion.DUAL_POOL_V2.name())).isTrue();
        assertThat(registry.rootRunIdForAdmitted("child")).isEqualTo("root");
        assertThat(registry.admittedCount()).isEqualTo(1);
        assertThat(ledger.usage(SchedulerPermitLayer.BUSINESS_ADMISSION).inUse()).isEqualTo(1);
        assertThat(registry.admitNewRun("other", SchedulerVersion.DUAL_POOL_V2.name())).isFalse();

        assertThat(registry.releaseBusinessPermitIfCurrent("root", registry.currentAdmissionEpoch("root")))
                .isTrue();
        assertThat(registry.isAdmitted("child")).isTrue();
        assertThat(ledger.usage(SchedulerPermitLayer.BUSINESS_ADMISSION).inUse()).isEqualTo(1);
        assertThat(registry.releaseBusinessPermitIfCurrent("child", registry.currentAdmissionEpoch("child")))
                .isTrue();
        assertThat(ledger.usage(SchedulerPermitLayer.BUSINESS_ADMISSION).inUse()).isEqualTo(1);
        registry.reconcileRootPermit("root");
        assertThat(ledger.usage(SchedulerPermitLayer.BUSINESS_ADMISSION).inUse()).isZero();
        assertThat(registry.admitNewRun("other", SchedulerVersion.DUAL_POOL_V2.name())).isTrue();
    }

    @Test
    void unresolvedRootIdentityNeverAdmitsRunAsNewTree() {
        SchedulerPermitLedger ledger = new SchedulerPermitLedger();
        ledger.setLimit(SchedulerPermitLayer.BUSINESS_ADMISSION, 1);
        RootRunResolver resolver = mock(RootRunResolver.class);
        DualPoolRunAdmissionRegistry registry = registryThatCanOwnRuns(
                ledger, mock(NodeWorkItemStore.class), mock(AgentRunMapper.class), resolver);

        assertThat(registry.admitNewRun("unknown-child", SchedulerVersion.DUAL_POOL_V2.name())).isFalse();
        assertThat(registry.isAdmitted("unknown-child")).isFalse();
        assertThat(ledger.usage(SchedulerPermitLayer.BUSINESS_ADMISSION).inUse()).isZero();
    }

    @Test
    void concurrentChildrenShareOneRootPermit() throws Exception {
        SchedulerPermitLedger ledger = new SchedulerPermitLedger();
        ledger.setLimit(SchedulerPermitLayer.BUSINESS_ADMISSION, 1);
        RootRunResolver resolver = mock(RootRunResolver.class);
        when(resolver.rootRunId(anyString())).thenReturn("root");
        DualPoolRunAdmissionRegistry registry = registryThatCanOwnRuns(
                ledger, mock(NodeWorkItemStore.class), mock(AgentRunMapper.class), resolver);
        assertThat(registry.admitNewRun("root", SchedulerVersion.DUAL_POOL_V2.name())).isTrue();

        ExecutorService executor = Executors.newFixedThreadPool(2);
        CountDownLatch start = new CountDownLatch(1);
        try {
            Future<Boolean> first = executor.submit(() -> {
                start.await();
                return registry.admitNewRun("child-1", SchedulerVersion.DUAL_POOL_V2.name());
            });
            Future<Boolean> second = executor.submit(() -> {
                start.await();
                return registry.admitNewRun("child-2", SchedulerVersion.DUAL_POOL_V2.name());
            });
            start.countDown();
            assertThat(first.get()).isTrue();
            assertThat(second.get()).isTrue();
            assertThat(registry.snapshotRunIds()).contains("root", "child-1", "child-2");
            assertThat(ledger.usage(SchedulerPermitLayer.BUSINESS_ADMISSION).inUse()).isEqualTo(1);
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void startupRestoresDurableTreeReservationBeforeChildAdmission() {
        SchedulerPermitLedger ledger = new SchedulerPermitLedger();
        ledger.setLimit(SchedulerPermitLayer.BUSINESS_ADMISSION, 1);
        RootRunResolver resolver = mock(RootRunResolver.class);
        when(resolver.listReservedRootRunIds("", 100)).thenReturn(List.of("root"));
        when(resolver.listReservedRootRunIds("root", 100)).thenReturn(List.of());
        when(resolver.rootRunId("child")).thenReturn("root");
        when(resolver.rootRunId("other")).thenReturn("other");
        when(resolver.hasUnsettledDescendants("root")).thenReturn(true);
        DualPoolRunAdmissionRegistry registry = registryThatCanOwnRuns(
                ledger, mock(NodeWorkItemStore.class), mock(AgentRunMapper.class), resolver);

        registry.restorePersistedRootPermits();
        assertThat(registry.rootCapacityRecoveryBlocked()).isFalse();
        assertThat(registry.admittedCount()).isEqualTo(1);
        assertThat(registry.admitNewRun("child", SchedulerVersion.DUAL_POOL_V2.name())).isTrue();
        assertThat(registry.admitNewRun("other", SchedulerVersion.DUAL_POOL_V2.name())).isFalse();
        assertThat(ledger.usage(SchedulerPermitLayer.BUSINESS_ADMISSION).inUse()).isEqualTo(1);
    }

    @Test
    void incompleteDurableReservationScanBlocksNewTrees() {
        SchedulerPermitLedger ledger = new SchedulerPermitLedger();
        ledger.setLimit(SchedulerPermitLayer.BUSINESS_ADMISSION, 1);
        RootRunResolver resolver = mock(RootRunResolver.class);
        when(resolver.listReservedRootRunIds("", 100)).thenThrow(new IllegalStateException("database_unavailable"));
        when(resolver.rootRunId("new-root")).thenReturn("new-root");
        DualPoolRunAdmissionRegistry registry = registryThatCanOwnRuns(
                ledger, mock(NodeWorkItemStore.class), mock(AgentRunMapper.class), resolver);

        registry.restorePersistedRootPermits();
        assertThat(registry.rootCapacityRecoveryBlocked()).isTrue();
        assertThat(registry.admitNewRun("new-root", SchedulerVersion.DUAL_POOL_V2.name())).isFalse();
        assertThat(ledger.usage(SchedulerPermitLayer.BUSINESS_ADMISSION).inUse()).isZero();
    }

    @Test
    void oldLifecycleCannotReleaseNewFollowUpAdmission() {
        SchedulerPermitLedger permitLedger = new SchedulerPermitLedger();
        permitLedger.setLimit(SchedulerPermitLayer.BUSINESS_ADMISSION, 1);
        DualPoolRunAdmissionRegistry registry = registryThatCanOwnRuns(
                permitLedger, mock(NodeWorkItemStore.class), mock(AgentRunMapper.class));

        assertThat(registry.admitNewRun("run-1", SchedulerVersion.DUAL_POOL_V2.name())).isTrue();
        long oldEpoch = registry.currentAdmissionEpoch("run-1");
        assertThat(registry.admitExistingRun("run-1")).isTrue();
        long followUpEpoch = registry.currentAdmissionEpoch("run-1");
        assertThat(followUpEpoch).isGreaterThan(oldEpoch);

        AtomicBoolean oldCleanupRan = new AtomicBoolean();
        assertThat(registry.releaseBusinessPermitIfCurrent(
                "run-1", oldEpoch, () -> oldCleanupRan.set(true))).isFalse();
        assertThat(oldCleanupRan).isFalse();
        assertThat(registry.isAdmitted("run-1")).isTrue();
        assertThat(permitLedger.usage(SchedulerPermitLayer.BUSINESS_ADMISSION).inUse()).isEqualTo(1);

        AtomicBoolean currentCleanupRan = new AtomicBoolean();
        assertThat(registry.releaseBusinessPermitIfCurrent(
                "run-1", followUpEpoch, () -> currentCleanupRan.set(true))).isTrue();
        assertThat(currentCleanupRan).isTrue();
        assertThat(registry.isAdmitted("run-1")).isFalse();
        assertThat(permitLedger.usage(SchedulerPermitLayer.BUSINESS_ADMISSION).inUse()).isZero();
    }

    @Test
    void losingLaterReservationCannotRemoveEarlierDurableWinner() {
        SchedulerPermitLedger permitLedger = new SchedulerPermitLedger();
        permitLedger.setLimit(SchedulerPermitLayer.BUSINESS_ADMISSION, 1);
        DualPoolRunAdmissionRegistry registry = registryThatCanOwnRuns(
                permitLedger, mock(NodeWorkItemStore.class), mock(AgentRunMapper.class));

        assertThat(registry.admitNewRun("run-1", SchedulerVersion.DUAL_POOL_V2.name())).isTrue();
        DualPoolRunAdmissionRegistry.Admission earlier =
                registry.admitExistingRunWithLease("run-1");
        DualPoolRunAdmissionRegistry.Admission later =
                registry.admitExistingRunWithLease("run-1");

        assertThat(registry.activateReservedAdmission("run-1", earlier)).isTrue();
        assertThat(registry.rollbackReservedAdmission("run-1", later)).isTrue();
        assertThat(registry.currentAdmissionEpoch("run-1")).isEqualTo(earlier.epoch());
        assertThat(registry.isAdmitted("run-1")).isTrue();
        assertThat(permitLedger.usage(SchedulerPermitLayer.BUSINESS_ADMISSION).inUse())
                .isEqualTo(1);
    }

    /**
     * 恢复预留没占上名额时，这一次刚取得的服务所有权要让出去，本进程也不再以为这条 Run 归自己。
     *
     * <p>以前这里只把「本进程不认识这条 Run」记下来，凭据与库里的服务所有权都留在手里：这条 Run 被本进程
     * 锁着（续期循环还会一直替它续），却没有一个入口能推进它，直到服务所有权过期。</p>
     */
    @Test
    void aRejectedRecoveryReservationGivesTheFreshlyTakenLeaseBack() {
        Fixture fixture = new Fixture();
        fixture.permitLedger.setLimit(SchedulerPermitLayer.BUSINESS_ADMISSION, 1);
        fixture.thisProcessOwns("run-1");
        assertThat(fixture.registry.admitNewRun("run-1", SchedulerVersion.DUAL_POOL_V2.name())).isTrue();

        assertThat(fixture.registry.reserveForRecovery("run-2").admitted()).isFalse();

        assertThat(fixture.registry.holdsOwnership("run-2")).as("没受理就不该留下凭据").isFalse();
        assertThat(fixture.registry.snapshotRunIds()).containsExactly("run-1");
        assertThat(fixture.permitLedger.usage(SchedulerPermitLayer.BUSINESS_ADMISSION).inUse())
                .as("被拒的那一次不占名额").isEqualTo(1);
        verify(fixture.leaseStore).release("run-2", "test-instance", 1L);
    }

    /**
     * 这条 Run 的服务所有权本来就是我们的：这一轮接手失败（分段放不回去）不能把凭据清掉。
     *
     * <p>数据库里那条服务所有权还是我们的，凭据清掉之后本进程会一直带着空凭据去写——每一次写入都被条件
     * 语句挡回来，看起来像「什么都没发生」。</p>
     */
    @Test
    void aFailedTakeoverLeavesTheOwnershipWeAlreadyHaveInPlace() {
        Fixture fixture = new Fixture();
        NodeWorkItem claimed = item("run-2", 3, "todo-1", 0, 0);
        claimed.setState(NodeWorkItemState.CLAIMED.name());
        claimed.setClaimEpoch(2);
        claimed.setContextVersion(7L);
        claimed.setRunControlVersion(2L);
        claimed.setSchedulerVersion(SchedulerVersion.DUAL_POOL_V2.name());
        when(fixture.workItems.listUnfinishedByRun("run-2")).thenReturn(List.of(claimed));
        fixture.run(waitGroupRun(AgentRunStatus.EXECUTING));
        when(fixture.leaseStore.find("run-2")).thenReturn(Optional.of(new RunServiceLease("run-2",
                "test-instance", 1L, OffsetDateTime.now().minusMinutes(1), OffsetDateTime.now(),
                OffsetDateTime.now().plusMinutes(2))));
        when(fixture.workItems.requeueAbandonedClaim(any(), any(), any(), any()))
                .thenReturn(NodeWorkItemMutationResult.rejected(NodeWorkItemRejection.of(
                        NodeWorkItemRejectionReason.CONDITION_MISMATCH,
                        claimed.identity(), new NodeWorkItemVersions(7L, 2L, 2), null)));
        when(fixture.workItems.findByIdentity(claimed.identity())).thenReturn(Optional.of(claimed));

        assertThat(fixture.registry.takeoverLegacyRun("run-2")).isFalse();

        assertThat(fixture.runtimeIsolationReasonOf("run-2")).isEqualTo("claim_requeue_left_claimed");
        assertThat(fixture.registry.holdsOwnership("run-2"))
                .as("服务所有权本来就在我们手上：这一轮不动它，凭据也留着").isTrue();
        verify(fixture.leaseStore, never()).release(eq("run-2"), anyString(), anyLong());
        assertThat(fixture.permitLedger.usage(SchedulerPermitLayer.BUSINESS_ADMISSION).inUse()).isZero();
    }

    /**
     * 带着旧代际号回来的撤销不该动现在这一代：本进程重新取得这条 Run 之后，旧回调说的那一代已经作废。
     *
     * <p>读、比、删要是分成三步做，中间被并发插进来就会把新的生命周期删掉——那之后本进程占着名额，
     * 却因为凭据被删而写不动这条 Run。</p>
     */
    @Test
    void aRevocationCarryingAStaleTokenLeavesTheStateWeTookBackAlone() {
        Fixture fixture = new Fixture();
        fixture.thisProcessOwns("run-1");
        assertThat(fixture.registry.admitNewRun("run-1", SchedulerVersion.DUAL_POOL_V2.name())).isTrue();
        assertThat(fixture.registry.bindFence("run-1", new ServiceOwnershipFence("test-instance", 9L))).isTrue();

        assertThat(fixture.registry.revokeOwnership("run-1", 1L)).isFalse();

        assertThat(fixture.registry.currentOwnershipFence("run-1"))
                .contains(new ServiceOwnershipFence("test-instance", 9L));
        assertThat(fixture.registry.isAdmitted("run-1")).isTrue();
        assertThat(fixture.permitLedger.usage(SchedulerPermitLayer.BUSINESS_ADMISSION).inUse()).isEqualTo(1);
    }

    /** 撤销说的就是现在这一代：凭据、准入与名额一起交还，本进程也不再认识这条 Run。 */
    @Test
    void aRevocationCarryingTheCurrentTokenDropsTheOwnershipAndThePermit() {
        Fixture fixture = new Fixture();
        fixture.thisProcessOwns("run-1");
        assertThat(fixture.registry.admitNewRun("run-1", SchedulerVersion.DUAL_POOL_V2.name())).isTrue();
        assertThat(fixture.registry.bindFence("run-1", new ServiceOwnershipFence("test-instance", 9L))).isTrue();

        assertThat(fixture.registry.revokeOwnership("run-1", 9L)).isTrue();

        assertThat(fixture.registry.holdsOwnership("run-1")).isFalse();
        assertThat(fixture.registry.isAdmitted("run-1")).isFalse();
        assertThat(fixture.registry.isKnownInCurrentProcess("run-1")).isFalse();
        assertThat(fixture.permitLedger.usage(SchedulerPermitLayer.BUSINESS_ADMISSION).inUse()).isZero();
    }

    // ==================== 完整 DAG（DUAL_POOL_V2）的运行期接管 ====================

    /**
     * 运行协调轮到一条完整 DAG 的 Run 时接手：先拿服务所有权，再把死在领取态的分段放回可领取，最后占业务名额。
     *
     * <p>第二版不再做启动扫描：悬挂事实由运行协调每轮读到这条 Run 时按分段行本身判定，与启动恢复同一套证明。
     * 第二版现在只有这一条恢复路径，读数里的「已恢复的完整 DAG 运行」计的就是它。</p>
     */
    @Test
    void waitGroupRunIsTakenOverWithLeaseThenRequeueThenAdmission() {
        Fixture fixture = new Fixture();
        NodeWorkItem executing = item("run-2", 3, "todo-1", 0, 1);
        executing.setState(NodeWorkItemState.EXECUTING.name());
        executing.setClaimEpoch(4);
        executing.setContextVersion(7L);
        executing.setRunControlVersion(2L);
        executing.setSchedulerVersion(SchedulerVersion.DUAL_POOL_V2.name());
        NodeWorkItem waiting = item("run-2", 3, "todo-2", 0, 0);
        waiting.setState(NodeWorkItemState.WAITING.name());
        waiting.setClaimEpoch(0);
        waiting.setContextVersion(7L);
        waiting.setRunControlVersion(2L);
        waiting.setSchedulerVersion(SchedulerVersion.DUAL_POOL_V2.name());
        when(fixture.workItems.listUnfinishedByRun("run-2")).thenReturn(List.of(executing, waiting));
        fixture.run(waitGroupRun(AgentRunStatus.EXECUTING));
        fixture.leaseAcquired();

        assertThat(fixture.registry.takeoverLegacyRun("run-2")).isTrue();

        // 只有死在领取态的那一段被放回可领取；等待中的那一段由恢复通知那一套驱动，不动它。
        verify(fixture.workItems).requeueAbandonedClaim(
                new NodeWorkItemIdentity("run-2", 3, "todo-1", 0, 1),
                new NodeWorkItemVersions(7L, 2L, 4), FENCE, SchedulerVersion.DUAL_POOL_V2);
        verify(fixture.workItems, never()).requeueAbandonedClaim(
                eq(new NodeWorkItemIdentity("run-2", 3, "todo-2", 0, 0)), any(), any(), any());
        assertThat(fixture.registry.isAdmitted("run-2")).isTrue();
        assertThat(fixture.registry.startupResidueBlockedFor(SchedulerVersion.DUAL_POOL_V2.name())).isFalse();
        assertThat(fixture.permitLedger.usage(SchedulerPermitLayer.BUSINESS_ADMISSION).inUse()).isEqualTo(1);
        assertThat(fixture.registry.startupSnapshot())
                .containsEntry("recoveredWaitGroupRunCount", 1)
                .containsEntry("requeuedAbandonedClaimTotal", 1L)
                .containsEntry("isolatedRunCount", 0);
    }

    /**
     * 规划阶段中断的运行：接管时在放回分段之后、占业务名额之前，把运行写回「已接收」。
     *
     * <p>写回语句带上当前代际、控制版本、调度器版本与服务所有权凭据；之后走现有的「已接收」
     * 规划路径，领取检查与执行入口都不用改。</p>
     */
    @Test
    void aPlanningPhaseTakeoverWritesTheRunBackToReceivedBeforeAdmission() {
        Fixture fixture = new Fixture();
        when(fixture.workItems.listUnfinishedByRun("run-2"))
                .thenReturn(List.of(planningItem("run-2", NodeWorkItemState.CLAIMED)));
        fixture.run(waitGroupRun(AgentRunStatus.EXECUTING));
        fixture.leaseAcquired();
        when(fixture.runs.restorePlanningForTakeover(
                anyString(), anyString(), any(), any(), anyInt(), anyLong(), anyString(), anyString(), anyLong()))
                .thenReturn(1);

        assertThat(fixture.registry.takeoverLegacyRun("run-2")).isTrue();

        verify(fixture.runs).restorePlanningForTakeover(
                eq("run-2"), eq("user-1"), isNull(), isNull(),
                eq(3), eq(2L), eq("DUAL_POOL_V2"), eq("test-instance"), eq(1L));
        assertThat(fixture.registry.isAdmitted("run-2")).isTrue();
    }

    /** 计划已经提交、节点分段在跑：不回退运行状态，接管后按现有流程直接接着执行。 */
    @Test
    void aTakeoverWithACommittedPlanDoesNotRollTheRunBack() {
        Fixture fixture = new Fixture();
        NodeWorkItem todo = item("run-2", 3, "todo-1", 0, 0);
        todo.setState(NodeWorkItemState.CLAIMED.name());
        todo.setClaimEpoch(2);
        todo.setContextVersion(7L);
        todo.setRunControlVersion(2L);
        todo.setSchedulerVersion(SchedulerVersion.DUAL_POOL_V2.name());
        when(fixture.workItems.listUnfinishedByRun("run-2")).thenReturn(List.of(todo));
        fixture.run(waitGroupRun(AgentRunStatus.EXECUTING));
        fixture.leaseAcquired();

        assertThat(fixture.registry.takeoverLegacyRun("run-2")).isTrue();

        verify(fixture.runs, never()).restorePlanningForTakeover(
                anyString(), anyString(), any(), any(), anyInt(), anyLong(), anyString(), anyString(), anyLong());
    }

    /** 规划分段和别的分段同时未完成：不是「只停在规划阶段」，不回退运行状态。 */
    @Test
    void aTakeoverWithOtherUnfinishedSegmentsDoesNotRollTheRunBack() {
        Fixture fixture = new Fixture();
        NodeWorkItem planning = planningItem("run-2", NodeWorkItemState.CLAIMED);
        NodeWorkItem todo = item("run-2", 3, "todo-1", 0, 0);
        todo.setState(NodeWorkItemState.EXECUTING.name());
        todo.setClaimEpoch(1);
        todo.setContextVersion(7L);
        todo.setRunControlVersion(2L);
        todo.setSchedulerVersion(SchedulerVersion.DUAL_POOL_V2.name());
        when(fixture.workItems.listUnfinishedByRun("run-2")).thenReturn(List.of(planning, todo));
        fixture.run(waitGroupRun(AgentRunStatus.EXECUTING));
        fixture.leaseAcquired();

        assertThat(fixture.registry.takeoverLegacyRun("run-2")).isTrue();

        verify(fixture.runs, never()).restorePlanningForTakeover(
                anyString(), anyString(), any(), any(), anyInt(), anyLong(), anyString(), anyString(), anyLong());
    }

    /**
     * 写回影响 0 行、回读运行仍是执行中：这一轮不受理，让出刚取得的所有权，也不隔离。
     *
     * <p>返回拒绝原因会让调用方把这条 Run 隔离，之后不再接手；这里只让这一轮落空，下一轮重新判定。</p>
     */
    @Test
    void aTakeoverWhosePlanningResetAffectsNoRowIsDeferredWithoutIsolation() {
        Fixture fixture = new Fixture();
        when(fixture.workItems.listUnfinishedByRun("run-2"))
                .thenReturn(List.of(planningItem("run-2", NodeWorkItemState.CLAIMED)));
        fixture.run(waitGroupRun(AgentRunStatus.EXECUTING));
        fixture.leaseAcquired();
        when(fixture.runs.restorePlanningForTakeover(
                anyString(), anyString(), any(), any(), anyInt(), anyLong(), anyString(), anyString(), anyLong()))
                .thenReturn(0);

        assertThat(fixture.registry.takeoverLegacyRun("run-2")).isFalse();

        assertThat(fixture.registry.isAdmitted("run-2")).isFalse();
        assertThat(fixture.registry.holdsOwnership("run-2")).isFalse();
        assertThat(fixture.runtimeIsolationReasonOf("run-2")).isNull();
        verify(fixture.leaseStore).release("run-2", "test-instance", 1L);
    }

    /** 写回影响 0 行但回读发现运行已经离开执行中：继续按现有流程受理。 */
    @Test
    void aTakeoverWhosePlanningResetFindsTheRunAdvancedStillAdmits() {
        Fixture fixture = new Fixture();
        when(fixture.workItems.listUnfinishedByRun("run-2"))
                .thenReturn(List.of(planningItem("run-2", NodeWorkItemState.CLAIMED)));
        when(fixture.runs.findById("run-2")).thenReturn(
                waitGroupRun(AgentRunStatus.EXECUTING), waitGroupRun(AgentRunStatus.COMPLETED));
        fixture.leaseAcquired();
        when(fixture.runs.restorePlanningForTakeover(
                anyString(), anyString(), any(), any(), anyInt(), anyLong(), anyString(), anyString(), anyLong()))
                .thenReturn(0);

        assertThat(fixture.registry.takeoverLegacyRun("run-2")).isTrue();

        assertThat(fixture.registry.isAdmitted("run-2")).isTrue();
    }

    /**
     * 一条完整 DAG 的 Run 下面混着一行别的版本的未完成分段：恢复事实自相矛盾，整条按坏记录处理。
     *
     * <p>处理分两步：先把运行按读到的原状态标失败并留原因码，再把它名下未完成分段全部取消。
     * 不隔离，也不放回任何分段：这条 Run 从此不在可领取集合里，下一轮扫描不会再读到它。</p>
     */
    @Test
    void aRunWhoseResidueCarriesAnotherVersionsRowIsSettledAsABadRecord() {
        Fixture fixture = new Fixture();
        fixture.installSettler(fixture.settler());
        NodeWorkItem v2Row = item("run-2", 3, "todo-1", 0, 0);
        v2Row.setState(NodeWorkItemState.RUNNABLE.name());
        v2Row.setClaimEpoch(0);
        v2Row.setContextVersion(7L);
        v2Row.setRunControlVersion(2L);
        v2Row.setSchedulerVersion(SchedulerVersion.DUAL_POOL_V2.name());
        NodeWorkItem v1Row = item("run-2", 3, "todo-2", 0, 0);
        v1Row.setState(NodeWorkItemState.CLAIMED.name());
        v1Row.setClaimEpoch(1);
        v1Row.setContextVersion(7L);
        v1Row.setRunControlVersion(2L);
        v1Row.setSchedulerVersion("DUAL_POOL_V1");
        when(fixture.workItems.listUnfinishedByRun("run-2")).thenReturn(List.of(v2Row, v1Row));
        when(fixture.workItems.cancel(any(NodeWorkItemIdentity.class), anyLong(), anyInt(), anyString()))
                .thenReturn(NodeWorkItemMutationResult.success());
        fixture.run(waitGroupRun(AgentRunStatus.EXECUTING));
        when(fixture.runs.failBadRecordRun(anyString(), anyString(), any(), anyString())).thenReturn(1);

        assertThat(fixture.registry.takeoverLegacyRun("run-2")).isFalse();

        verify(fixture.runs).failBadRecordRun("run-2", "user-1", AgentRunStatus.EXECUTING,
                "bad_record:item_scheduler_version_mismatch");
        verify(fixture.workItems).cancel(v2Row.identity(), 2L, 0,
                "bad_record:item_scheduler_version_mismatch");
        verify(fixture.workItems).cancel(v1Row.identity(), 2L, 1,
                "bad_record:item_scheduler_version_mismatch");
        assertThat(fixture.registry.isAdmitted("run-2")).isFalse();
        assertThat(fixture.runtimeIsolationReasonOf("run-2")).isNull();
        assertThat(fixture.permitLedger.usage(SchedulerPermitLayer.BUSINESS_ADMISSION).inUse()).isZero();
        verify(fixture.workItems, never()).requeueAbandonedClaim(any(), any(), any(), any());
        verify(fixture.leaseStore).release("run-2", "test-instance", 1L);
    }

    /**
     * 坏记录的处理权只在「没有别的进程在服务这条 Run」时才有：服务所有权在别人手上就什么都不做，
     * 也不隔离——接手方会按同一套规则处理，隔离只会让本进程在对方退出后仍拒绝接手。
     */
    @Test
    void anUnrecoverableRefusalWithOwnershipElsewhereIsLeftForItsOwner() {
        Fixture fixture = new Fixture();
        fixture.installSettler(fixture.settler());
        NodeWorkItem stale = item("run-2", 2, "todo-1", 0, 0);
        stale.setState(NodeWorkItemState.CLAIMED.name());
        stale.setClaimEpoch(1);
        stale.setContextVersion(7L);
        stale.setRunControlVersion(2L);
        stale.setSchedulerVersion(SchedulerVersion.DUAL_POOL_V2.name());
        when(fixture.workItems.listUnfinishedByRun("run-2")).thenReturn(List.of(stale));
        fixture.run(waitGroupRun(AgentRunStatus.EXECUTING));
        when(fixture.leaseStore.acquire(eq("run-2"), anyString(), any())).thenReturn(Optional.empty());

        assertThat(fixture.registry.takeoverLegacyRun("run-2")).isFalse();

        assertThat(fixture.runtimeIsolationReasonOf("run-2")).isNull();
        assertThat(fixture.registry.startupSnapshot()).containsEntry("leaseHeldElsewhereTotal", 1L);
        verify(fixture.runs, never()).failBadRecordRun(anyString(), anyString(), any(), anyString());
        verify(fixture.workItems, never()).cancel(any(NodeWorkItemIdentity.class), anyLong(), anyInt(), anyString());
        verify(fixture.workItems, never()).requeueAbandonedClaim(any(), any(), any(), any());
    }

    /**
     * 标失败的条件更新没命中（运行状态在读之后被控制面改过）：这一次什么都不写，也不隔离，
     * 下一轮按库里的新状态重新判定。控制面的结果优先。
     */
    @Test
    void aBadRecordWhoseStatusChangedUnderSettlementIsLeftForTheNextScan() {
        Fixture fixture = new Fixture();
        fixture.installSettler(fixture.settler());
        NodeWorkItem stale = item("run-2", 2, "todo-1", 0, 0);
        stale.setState(NodeWorkItemState.CLAIMED.name());
        stale.setClaimEpoch(1);
        stale.setContextVersion(7L);
        stale.setRunControlVersion(2L);
        stale.setSchedulerVersion(SchedulerVersion.DUAL_POOL_V2.name());
        when(fixture.workItems.listUnfinishedByRun("run-2")).thenReturn(List.of(stale));
        fixture.run(waitGroupRun(AgentRunStatus.EXECUTING));
        when(fixture.runs.failBadRecordRun(anyString(), anyString(), any(), anyString())).thenReturn(0);

        assertThat(fixture.registry.takeoverLegacyRun("run-2")).isFalse();

        assertThat(fixture.runtimeIsolationReasonOf("run-2")).isNull();
        verify(fixture.workItems, never()).cancel(any(NodeWorkItemIdentity.class), anyLong(), anyInt(), anyString());
        verify(fixture.leaseStore).release("run-2", "test-instance", 1L);
    }

    /**
     * 调度版本读不出来的 Run 没有任何执行层能接手：先确认没有别的进程在服务它，再标失败、移出可领取集合。
     *
     * <p>运行协调的候选扫描与恢复受理的通知入口都走这一个入口；这里是它成功的那一次。</p>
     */
    @Test
    void anUnreadableVersionRunIsSettledOnceOwnershipIsOurs() {
        Fixture fixture = new Fixture();
        fixture.installSettler(fixture.settler());
        AgentRun run = waitGroupRun(AgentRunStatus.EXECUTING);
        run.setSchedulerVersion("");
        NodeWorkItem row = item("run-2", 3, "todo-1", 0, 0);
        row.setState(NodeWorkItemState.RUNNABLE.name());
        row.setClaimEpoch(0);
        row.setContextVersion(7L);
        row.setRunControlVersion(2L);
        row.setSchedulerVersion(SchedulerVersion.DUAL_POOL_V2.name());
        when(fixture.workItems.listUnfinishedByRun("run-2")).thenReturn(List.of(row));
        when(fixture.workItems.cancel(any(NodeWorkItemIdentity.class), anyLong(), anyInt(), anyString()))
                .thenReturn(NodeWorkItemMutationResult.success());
        when(fixture.runs.failBadRecordRun(anyString(), anyString(), any(), anyString())).thenReturn(1);

        assertThat(fixture.registry.settleUnreadableVersionRun(run)).isTrue();

        verify(fixture.runs).failBadRecordRun("run-2", "user-1", AgentRunStatus.EXECUTING,
                "bad_record:unknown_scheduler_version");
        verify(fixture.workItems).cancel(row.identity(), 2L, 0, "bad_record:unknown_scheduler_version");
        verify(fixture.leaseStore).release("run-2", "test-instance", 1L);
    }

    /** 版本读不出来的 Run 在别人手上服务：这一次不处理，也不留下任何本进程的隔离结论。 */
    @Test
    void anUnreadableVersionRunWhoseOwnershipIsElsewhereIsNotTouched() {
        Fixture fixture = new Fixture();
        fixture.installSettler(fixture.settler());
        AgentRun run = waitGroupRun(AgentRunStatus.EXECUTING);
        run.setSchedulerVersion("");
        when(fixture.leaseStore.acquire(eq("run-2"), anyString(), any())).thenReturn(Optional.empty());

        assertThat(fixture.registry.settleUnreadableVersionRun(run)).isFalse();

        assertThat(fixture.registry.startupSnapshot()).containsEntry("leaseHeldElsewhereTotal", 1L);
        verify(fixture.runs, never()).failBadRecordRun(anyString(), anyString(), any(), anyString());
        verify(fixture.workItems, never()).cancel(any(NodeWorkItemIdentity.class), anyLong(), anyInt(), anyString());
    }

    /** 没有装坏记录处理器（窄测试或装配缺失）：版本读不出来的 Run 保持失败关闭，不写任何东西。 */
    @Test
    void anUnreadableVersionRunIsNotSettledWithoutASettler() {
        Fixture fixture = new Fixture();
        AgentRun run = waitGroupRun(AgentRunStatus.EXECUTING);
        run.setSchedulerVersion("");

        assertThat(fixture.registry.settleUnreadableVersionRun(run)).isFalse();

        verify(fixture.leaseStore, never()).acquire(anyString(), anyString(), any());
        verify(fixture.runs, never()).failBadRecordRun(anyString(), anyString(), any(), anyString());
    }

    /**
     * 版本非空、只是本构建不认识：保持旧二进制不动新版本运行的规则，不写运行表。
     * 灰度期间旧进程可能先看到新版本刚建、还没被新进程接手的 Run，这里不能把它标失败。
     */
    @Test
    void anUnrecognizedNonBlankVersionRunIsNotSettled() {
        Fixture fixture = new Fixture();
        fixture.installSettler(fixture.settler());
        AgentRun run = waitGroupRun(AgentRunStatus.EXECUTING);
        run.setSchedulerVersion("DUAL_POOL_V9");

        assertThat(fixture.registry.settleUnreadableVersionRun(run)).isFalse();

        verify(fixture.leaseStore, never()).acquire(anyString(), anyString(), any());
        verify(fixture.runs, never()).failBadRecordRun(anyString(), anyString(), any(), anyString());
        verify(fixture.workItems, never()).cancel(any(NodeWorkItemIdentity.class), anyLong(), anyInt(), anyString());
    }

    /** 已终态的 Run 即使版本空白也不改写：终态处理归 closeIfTerminal，不归坏记录结算。 */
    @Test
    void aTerminalRunWithBlankVersionIsNotSettled() {
        Fixture fixture = new Fixture();
        fixture.installSettler(fixture.settler());
        AgentRun run = waitGroupRun(AgentRunStatus.COMPLETED);
        run.setSchedulerVersion("");

        assertThat(fixture.registry.settleUnreadableVersionRun(run)).isFalse();

        verify(fixture.leaseStore, never()).acquire(anyString(), anyString(), any());
        verify(fixture.runs, never()).failBadRecordRun(anyString(), anyString(), any(), anyString());
    }

    /**
     * 恢复事实自相矛盾、又没有坏记录处理器时仍按旧口径只隔离这一条 Run：不占业务名额、不碰任何行。
     *
     * <p>这是处理器缺席时的保底：生产装配一定有处理器，窄测试不装时行为保持不变。</p>
     */
    @Test
    void waitGroupRunWithStaleGenerationIsIsolatedWithoutTakingAPermit() {
        Fixture fixture = new Fixture();
        NodeWorkItem stale = item("run-2", 2, "todo-1", 0, 0);
        stale.setState(NodeWorkItemState.CLAIMED.name());
        stale.setClaimEpoch(1);
        stale.setContextVersion(7L);
        stale.setRunControlVersion(2L);
        stale.setSchedulerVersion(SchedulerVersion.DUAL_POOL_V2.name());
        when(fixture.workItems.listUnfinishedByRun("run-2")).thenReturn(List.of(stale));
        fixture.run(waitGroupRun(AgentRunStatus.EXECUTING));

        assertThat(fixture.registry.takeoverLegacyRun("run-2")).isFalse();

        // 证明不了就只隔离这一条：不占业务名额、不碰服务所有权、恢复受理一律拒绝，别的 Run 照常。
        assertThat(fixture.registry.startupResidueBlockedFor(SchedulerVersion.DUAL_POOL_V2.name())).isFalse();
        assertThat(fixture.registry.isAdmitted("run-2")).isFalse();
        assertThat(fixture.permitLedger.usage(SchedulerPermitLayer.BUSINESS_ADMISSION).inUse()).isZero();
        assertThat(fixture.registry.reserveForRecovery("run-2").admitted()).isFalse();
        verify(fixture.workItems, never()).requeueAbandonedClaim(
                any(), any(), any(), any());
        verify(fixture.leaseStore, never()).acquire(anyString(), anyString(), any());
        assertThat(fixture.runtimeIsolationReasonOf("run-2")).isEqualTo("item_plan_generation_stale");
    }

    /**
     * 第二版不再有启动扫描：库里躺着归不到 Run 的 V2 记录，也不再拦住 V2 的新建准入。
     *
     * <p>这类记录在运行协调读到所属 Run 时就地处理（见坏记录那一组用例），不再拿启动这一刻的扫描结论
     * 拦住整个版本的新建。</p>
     */
    @Test
    void v2StartupResidueNoLongerBlocksNewRuns() {
        Fixture fixture = new Fixture();
        NodeWorkItem orphan = item("run-2", 3, "todo-1", 0, 0);
        orphan.setState(NodeWorkItemState.RUNNABLE.name());
        orphan.setClaimEpoch(0);
        orphan.setContextVersion(7L);
        orphan.setRunControlVersion(2L);
        orphan.setSchedulerVersion(SchedulerVersion.DUAL_POOL_V2.name());
        fixture.residue(SchedulerVersion.DUAL_POOL_V2, List.of(orphan));
        // Run 读不回来：这一行归谁都说不清。
        when(fixture.runs.findById("run-2")).thenReturn(null);

        fixture.registry.detectStartupResidue();

        assertThat(fixture.registry.startupResidueBlockedFor(SchedulerVersion.DUAL_POOL_V2.name())).isFalse();
        assertThat(fixture.registry.startupResidueBlocked()).isFalse();
        fixture.thisProcessOwns("run-new-v2");
        assertThat(fixture.registry.admitNewRun("run-new-v2", SchedulerVersion.DUAL_POOL_V2.name())).isTrue();
    }

    @Test
    void waitGroupRunServedByAnotherProcessIsLeftAlone() {
        Fixture fixture = new Fixture();
        NodeWorkItem claimed = item("run-2", 3, "todo-1", 0, 0);
        claimed.setState(NodeWorkItemState.CLAIMED.name());
        claimed.setClaimEpoch(2);
        claimed.setContextVersion(7L);
        claimed.setRunControlVersion(2L);
        claimed.setSchedulerVersion(SchedulerVersion.DUAL_POOL_V2.name());
        when(fixture.workItems.listUnfinishedByRun("run-2")).thenReturn(List.of(claimed));
        fixture.run(waitGroupRun(AgentRunStatus.EXECUTING));
        when(fixture.leaseStore.acquire(eq("run-2"), anyString(), any())).thenReturn(Optional.empty());

        assertThat(fixture.registry.takeoverLegacyRun("run-2")).isFalse();

        // 别的进程正活着服务它：不是失败，也不是证明不了，只是不归我们动。
        assertThat(fixture.registry.startupResidueBlockedFor(SchedulerVersion.DUAL_POOL_V2.name())).isFalse();
        assertThat(fixture.registry.isAdmitted("run-2")).isFalse();
        assertThat(fixture.registry.startupSnapshot())
                .containsEntry("leaseHeldElsewhereTotal", 1L)
                .containsEntry("isolatedRunCount", 0);
        verify(fixture.workItems, never()).requeueAbandonedClaim(
                any(), any(), any(), any());
    }

    @Test
    void aSegmentThatStaysClaimedKeepsTheRunIsolatedAndGivesTheLeaseBack() {
        Fixture fixture = new Fixture();
        NodeWorkItem claimed = item("run-2", 3, "todo-1", 0, 0);
        claimed.setState(NodeWorkItemState.CLAIMED.name());
        claimed.setClaimEpoch(2);
        claimed.setContextVersion(7L);
        claimed.setRunControlVersion(2L);
        claimed.setSchedulerVersion(SchedulerVersion.DUAL_POOL_V2.name());
        when(fixture.workItems.listUnfinishedByRun("run-2")).thenReturn(List.of(claimed));
        fixture.run(waitGroupRun(AgentRunStatus.EXECUTING));
        fixture.leaseAcquired();
        when(fixture.workItems.requeueAbandonedClaim(any(), any(), any(), any()))
                .thenReturn(NodeWorkItemMutationResult.rejected(NodeWorkItemRejection.of(
                        NodeWorkItemRejectionReason.CONDITION_MISMATCH,
                        claimed.identity(), new NodeWorkItemVersions(7L, 2L, 2), null)));
        when(fixture.workItems.findByIdentity(claimed.identity())).thenReturn(Optional.of(claimed));

        assertThat(fixture.registry.takeoverLegacyRun("run-2")).isFalse();

        assertThat(fixture.runtimeIsolationReasonOf("run-2")).isEqualTo("claim_requeue_left_claimed");
        assertThat(fixture.registry.isAdmitted("run-2")).isFalse();
        assertThat(fixture.permitLedger.usage(SchedulerPermitLayer.BUSINESS_ADMISSION).inUse()).isZero();
        verify(fixture.leaseStore).release("run-2", "test-instance", 1L);
    }

    /**
     * 创建受理中的运行（ext.form_create_state=PENDING）不能被扫描当作遗留运行接管：
     * 创建流程还没走完受理标记写入，扫描抢跑会让创建请求失败、受理标记残留。
     */
    @Test
    void aRunStillInCreateAcceptanceIsNotTakenOverByScan() {
        Fixture fixture = new Fixture();
        AgentRun run = waitGroupRun(AgentRunStatus.RECEIVED);
        run.setExt("{\"form_create_state\":\"PENDING\"}");
        fixture.run(run);
        fixture.thisProcessOwns("run-2");
        when(fixture.workItems.listUnfinishedByRun("run-2")).thenReturn(List.of());

        assertThat(fixture.registry.takeoverLegacyRun("run-2")).isFalse();

        assertThat(fixture.registry.isAdmitted("run-2")).isFalse();
        assertThat(fixture.runtimeIsolationReasonOf("run-2")).isNull();
        verify(fixture.workItems, never()).requeueAbandonedClaim(any(), any(), any(), any());
        assertThat(fixture.permitLedger.usage(SchedulerPermitLayer.BUSINESS_ADMISSION).inUse()).isZero();
    }

    /**
     * 扩展字段为空或缺失的历史运行、以及标记取值异常（不是字符串、空串、不是 PENDING）的运行，
     * 都不可能是创建在途：保持基线行为，照常允许遗留接管。
     */
    @Test
    void aRunWithoutPendingMarkerStillUsesBaselineTakeover() {
        Fixture fixture = new Fixture();
        fixture.permitLedger.setLimit(SchedulerPermitLayer.BUSINESS_ADMISSION, 20);
        List<String> abnormalExts = new ArrayList<>();
        abnormalExts.add(null);
        abnormalExts.add("");
        abnormalExts.add("   ");
        abnormalExts.add("{");
        abnormalExts.add("[]");
        abnormalExts.add("{\"form_create_state\":1}");
        abnormalExts.add("{\"form_create_state\":\"\"}");
        abnormalExts.add("{\"form_create_state\":\"ACCEPTED\"}");
        abnormalExts.add("{\"is_admin\":false}");
        int index = 0;
        for (String ext : abnormalExts) {
            String runId = "run-legacy-" + index++;
            AgentRun run = waitGroupRun(AgentRunStatus.RECEIVED);
            run.setId(runId);
            run.setExt(ext);
            fixture.run(run);
            when(fixture.workItems.listUnfinishedByRun(runId)).thenReturn(List.of());

            assertThat(fixture.registry.takeoverLegacyRun(runId))
                    .as("ext=%s 照常接管", ext).isTrue();
            assertThat(fixture.registry.isAdmitted(runId)).isTrue();
        }
        verify(fixture.workItems, never()).requeueAbandonedClaim(any(), any(), any(), any());
    }

    /** 一次启动扫描的替身：两版残留都按最省事的方式答「没有」，用到哪条再单独放宽。 */
    private static final class Fixture {
        private final SchedulerPermitLedger permitLedger = new SchedulerPermitLedger();
        private final NodeWorkItemStore workItems = mock(NodeWorkItemStore.class);
        private final AgentRunMapper runs = mock(AgentRunMapper.class);
        private final RunServiceLeaseStore leaseStore = mock(RunServiceLeaseStore.class);
        private final ProcessInstanceIdentity identity = mock(ProcessInstanceIdentity.class);
        private final RunOwnershipGateway ownership;
        private final DualPoolRunAdmissionRegistry registry;

        private Fixture() {
            this(null, null);
        }

        private Fixture(RunOwnershipGateway ownership, DualPoolSchedulerSettings settings) {
            this.ownership = ownership;
            permitLedger.setLimit(SchedulerPermitLayer.BUSINESS_ADMISSION, 4);
            when(identity.value()).thenReturn("test-instance");
            if (ownership == null) {
                when(workItems.countUnfinishedByRunSchedulerVersion(SchedulerVersion.DUAL_POOL_V2)).thenReturn(0);
            } else {
                when(workItems.countUnfinishedByRunSchedulerVersionInScope(
                        any(), any(), any())).thenReturn(0);
            }
            when(leaseStore.find(anyString())).thenReturn(Optional.empty());
            // 默认这条 Run 的服务所有权取得得到；「在别人手上」的用例再单独把这一条改掉。
            when(leaseStore.acquire(anyString(), anyString(), any())).thenAnswer(invocation ->
                    Optional.of(liveLease(invocation.getArgument(0, String.class))));
            registry = new DualPoolRunAdmissionRegistry(permitLedger, workItems, runs, leaseStore, identity,
                    120L, new FrozenEffectiveSettings(), RootRunResolver.identityForTests(),
                    ownership, settings);
        }

        private void residue(SchedulerVersion version, List<NodeWorkItem> items) {
            if (ownership == null) {
                when(workItems.countUnfinishedByRunSchedulerVersion(version)).thenReturn(items.size());
                when(workItems.listUnfinishedByRunSchedulerVersion(eq(version), anyInt())).thenReturn(items);
                return;
            }
            when(workItems.countUnfinishedByRunSchedulerVersionInScope(
                    eq(version), any(), any())).thenReturn(items.size());
            when(workItems.listUnfinishedByRunSchedulerVersionInScope(
                    eq(version), any(), any(), anyInt())).thenReturn(items);
        }

        private void thisProcessOwns(String runId) {
            when(leaseStore.find(runId)).thenReturn(Optional.of(liveLease(runId)));
        }

        private void run(AgentRun run) {
            when(runs.findById(run.getId())).thenReturn(run);
        }

        /** 放回领取态这一段答「放回去了」；服务所有权取得得到已经是这个替身的默认。 */
        private void leaseAcquired() {
            when(workItems.requeueAbandonedClaim(any(), any(), any(), any()))
                    .thenReturn(NodeWorkItemMutationResult.success());
        }

        /** 装上真实的坏记录处理器：它读的 Run 表与工作项存储就是本替身的两个替身。 */
        @SuppressWarnings("unchecked")
        private BadRecordRunSettler settler() {
            return new BadRecordRunSettler(runs, workItems,
                    mock(AgentRunEventService.class),
                    mock(AgentRunStateStore.class),
                    mock(AgentRunFinalizationService.class));
        }

        private void installSettler(BadRecordRunSettler settler) {
            ObjectProvider<BadRecordRunSettler> provider = mock(ObjectProvider.class);
            when(provider.getIfAvailable()).thenReturn(settler);
            registry.setBadRecordSettlerProvider(provider);
        }

        /** 运行期（遗留接管）也会隔离：读数在顶层那一栏，版本分栏只记旧版启动扫描的结论。 */
        private String runtimeIsolationReasonOf(String runId) {
            return DualPoolRunAdmissionRegistryTest.runtimeIsolationReasonOf(registry, runId);
        }
    }

    /** 某个实例在这条 Run 上给出的隔离原因；没有隔离就是 null。 */
    @SuppressWarnings("unchecked")
    private static String runtimeIsolationReasonOf(DualPoolRunAdmissionRegistry registry, String runId) {
        Map<String, String> reasons =
                (Map<String, String>) registry.startupSnapshot().get("isolatedRunReasons");
        return reasons.get(runId);
    }

    private static AgentRun waitGroupRun(AgentRunStatus status) {
        AgentRun run = new AgentRun();
        run.setId("run-2");
        run.setUserId("user-1");
        run.setSchedulerVersion(SchedulerVersion.DUAL_POOL_V2.name());
        run.setStatus(status);
        run.setPlanGeneration(3);
        run.setRunControlVersion(2L);
        // 受理完成后的普通运行扩展字段合法、不带创建受理标记；各用例要测特定标记时再覆盖。
        run.setExt("{\"is_admin\":false}");
        return run;
    }

    /** 当前代际的规划分段：除状态外，版本与领取身份都齐全，能通过恢复事实核对。 */
    private static NodeWorkItem planningItem(String runId, NodeWorkItemState state) {
        NodeWorkItem item = item(runId, 3, "__dual_pool_planning__", 0, 0);
        item.setState(state.name());
        item.setClaimEpoch(1);
        item.setContextVersion(7L);
        item.setRunControlVersion(2L);
        item.setSchedulerVersion(SchedulerVersion.DUAL_POOL_V2.name());
        return item;
    }

    private static NodeWorkItem item(String runId, int generation, String nodeId,
                                     int attempt, int sequence) {
        NodeWorkItem item = new NodeWorkItem();
        item.setRunId(runId);
        item.setPlanGeneration(generation);
        item.setNodeId(nodeId);
        item.setNodeAttempt(attempt);
        item.setSegmentSequence(sequence);
        return item;
    }
}
