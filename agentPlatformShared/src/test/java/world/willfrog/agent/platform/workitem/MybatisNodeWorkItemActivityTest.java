package world.willfrog.agent.platform.workitem;

import org.junit.jupiter.api.Test;
import world.willfrog.agent.platform.mapper.NodeWorkItemMapper;
import world.willfrog.agent.platform.treebudget.RootTreeActivityBudget;
import world.willfrog.agent.platform.treebudget.RootTreeActivityLimitException;
import world.willfrog.agent.platform.treebudget.RootTreeBudgetStore;

import java.time.Duration;
import java.time.OffsetDateTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class MybatisNodeWorkItemActivityTest {
    private final NodeWorkItemMapper mapper = mock(NodeWorkItemMapper.class);
    private final RootTreeActivityBudget activity = mock(RootTreeActivityBudget.class);
    private final MybatisNodeWorkItemStore store = new MybatisNodeWorkItemStore(mapper, activity);
    private final NodeWorkItemIdentity identity = new NodeWorkItemIdentity("run-a", 1, "node-a", 0, 0);
    private final ServiceOwnershipFence fence = new ServiceOwnershipFence("owner", 1);

    @Test
    void claimReservesBeforeConditionalUpdateAndConfirmsOnlyOnSuccess() {
        NodeWorkItem before = item("RUNNABLE", 0);
        when(activity.lockForRun("run-a")).thenReturn("root-a");
        when(mapper.findByIdentity("run-a", 1, "node-a", 0, 0)).thenReturn(before);
        when(activity.reserveNode("root-a", before, 1)).thenReturn(RootTreeBudgetStore.State.RESERVED);
        when(mapper.claim(anyString(), anyLong(), anyString(), anyInt(), anyString(), anyInt(), anyInt(),
                anyString(), anyLong(), anyLong(), anyInt(), anyString(), any(OffsetDateTime.class))).thenReturn(1);

        NodeWorkItemClaim claim = store.claim(identity, new NodeWorkItemVersions(2, 0, 0), "worker",
                Duration.ofMinutes(1), SchedulerVersion.DUAL_POOL_V2, fence).orElseThrow();
        assertThat(claim.claimEpoch()).isEqualTo(1);
        var order = inOrder(activity, mapper);
        order.verify(activity).lockForRun("run-a");
        order.verify(mapper).findByIdentity("run-a", 1, "node-a", 0, 0);
        order.verify(activity).reserveNode("root-a", before, 1);
        order.verify(mapper).claim(anyString(), anyLong(), anyString(), anyInt(), anyString(), anyInt(), anyInt(),
                anyString(), anyLong(), anyLong(), anyInt(), anyString(), any(OffsetDateTime.class));
        order.verify(activity).confirmNode(before, 1);
    }

    @Test
    void fullTreeDoesNotClaimNode() {
        NodeWorkItem before = item("RUNNABLE", 0);
        when(activity.lockForRun("run-a")).thenReturn("root-a");
        when(mapper.findByIdentity("run-a", 1, "node-a", 0, 0)).thenReturn(before);
        when(activity.reserveNode("root-a", before, 1)).thenReturn(RootTreeBudgetStore.State.REJECTED);
        assertThatThrownBy(() -> store.claim(identity, new NodeWorkItemVersions(2, 0, 0), "worker",
                Duration.ofMinutes(1), SchedulerVersion.DUAL_POOL_V2, fence))
                .isInstanceOf(RootTreeActivityLimitException.class);
        verify(mapper, never()).claim(anyString(), anyLong(), anyString(), anyInt(), anyString(), anyInt(), anyInt(),
                anyString(), anyLong(), anyLong(), anyInt(), anyString(), any());
    }

    @Test
    void terminalCommitKeepsCapacityUntilWorkerExit() {
        NodeWorkItem before = item("EXECUTING", 3);
        when(mapper.findByIdentity("run-a", 1, "node-a", 0, 0)).thenReturn(before);
        when(mapper.commitSegmentResult(anyString(), anyInt(), anyString(), anyInt(), anyInt(),
                anyLong(), anyLong(), anyInt(), anyString())).thenReturn(1);
        assertThat(store.commitSegmentResult(identity, new NodeWorkItemVersions(2, 0, 3), "{}", null)
                .applied()).isTrue();
        verify(activity, never()).releaseNode(any(), anyInt());
        when(mapper.findByIdentity("run-a", 1, "node-a", 0, 0)).thenReturn(item("RESULT_COMMITTED", 3));
        store.acknowledgeWorkerExit(identity, 3);
        verify(activity).releaseNode(any(), eq(3));
    }

    @Test
    void cancellationKeepsCapacityUntilTheSameWorkerEpochActuallyExits() {
        NodeWorkItem executing = item("EXECUTING", 3);
        NodeWorkItem canceled = item("CANCELED", 3);
        when(mapper.findByIdentity("run-a", 1, "node-a", 0, 0)).thenReturn(executing, canceled);
        when(mapper.cancel(anyString(), anyInt(), anyString(), anyInt(), anyInt(), anyLong(), anyInt(), anyString()))
                .thenReturn(1);

        assertThat(store.cancel(identity, 0, 3, "user_request").applied()).isTrue();
        verify(activity, never()).releaseNode(any(), anyInt());
        store.acknowledgeWorkerExit(identity, 3);
        verify(activity).releaseNode(canceled, 3);
    }

    /**
     * 退出证明退役后，放回被放弃的领取不再要求先证实旧执行者已退出：同一条语句把领取代际加一，
     * 旧代际的额度在事务内归还，旧领取者之后的提交由代际条件拒绝。
     *
     * <p>领取者标签用旧版 v3 格式（宿主机器标识＋内核启动标识＋进程号），证明缺少退出证明的
     * 历史记录也能被放回，不会永久卡在领取态。</p>
     */
    @Test
    void abandonedClaimRequeueReleasesTheOldEpochWithoutAnExitProof() {
        NodeWorkItem before = item("EXECUTING", 3);
        before.setClaimedBy("dual-pool-node:v3@" + "a".repeat(32) + "@" + "b".repeat(32)
                + "@4321@1700000000000@abc");
        when(mapper.findByIdentity("run-a", 1, "node-a", 0, 0)).thenReturn(before);
        when(mapper.requeueAbandonedClaim(anyString(), anyInt(), anyString(), anyInt(), anyInt(),
                anyLong(), anyLong(), anyInt(), anyString(), anyLong(), anyString())).thenReturn(1);

        assertThat(store.requeueAbandonedClaim(identity, new NodeWorkItemVersions(2, 0, 3),
                fence, SchedulerVersion.DUAL_POOL_V2).applied()).isTrue();

        verify(activity).releaseNode(before, 3);
    }

    /** 终态行泄漏的额度：退出凭据由扫描给出，这里只按扫描选中的代际归还。 */
    @Test
    void persistedTerminalEpochIsReleasedForTheEpochTheScanSelected() {
        NodeWorkItem terminal = item("RESULT_COMMITTED", 3);
        terminal.setClaimedBy("exited-worker");
        when(mapper.findByIdentity("run-a", 1, "node-a", 0, 0)).thenReturn(terminal);
        assertThat(store.reconcileExitedWorker(identity, 3)).isTrue();
        verify(activity).releaseNode(terminal, 3);
    }

    /** 挂起行丢失退出回执时同样补归还：租约为空本身就是扫描给出的凭据。 */
    @Test
    void suspendedRowWhoseExitReceiptWasLostGetsItsQuotaBack() {
        NodeWorkItem waiting = item("WAITING", 3);
        waiting.setClaimedBy("exited-worker");
        waiting.setLeaseExpiresAt(null);
        when(mapper.findByIdentity("run-a", 1, "node-a", 0, 0)).thenReturn(waiting);
        assertThat(store.reconcileExitedWorker(identity, 3)).isTrue();
        verify(activity).releaseNode(waiting, 3);
    }

    /** 还在执行中的行不在候选范围里，即使被传进来也不归还它的额度。 */
    @Test
    void reconcileLeavesAStillExecutingRowAlone() {
        NodeWorkItem executing = item("EXECUTING", 3);
        when(mapper.findByIdentity("run-a", 1, "node-a", 0, 0)).thenReturn(executing);
        assertThat(store.reconcileExitedWorker(identity, 3)).isFalse();
        verify(activity, never()).releaseNode(any(), anyInt());
    }

    /** 扫描之后、归还之前该行被重新领取：代际已前进就跳过，新代际的额度操作不受影响。 */
    @Test
    void reconcileSkipsTheReleaseWhenTheRowWasClaimedAgainAfterTheScan() {
        NodeWorkItem next = item("EXECUTING", 4);
        when(mapper.findByIdentity("run-a", 1, "node-a", 0, 0)).thenReturn(next);

        assertThat(store.reconcileExitedWorker(identity, 3)).isFalse();

        verify(activity, never()).releaseNode(any(), anyInt());
    }

    @Test
    void crashedWorkerRequeueReleasesOldEpochBeforeAnotherClaimCanAdvanceTheRow() {
        NodeWorkItem old = item("EXECUTING", 3);
        old.setClaimedBy("exited-worker");
        when(mapper.findByIdentity("run-a", 1, "node-a", 0, 0)).thenReturn(old);
        when(mapper.requeueInterruptedToolJob(anyString(), anyInt(), anyString(), anyInt(), anyInt(),
                anyLong(), anyLong(), anyInt(), anyString())).thenReturn(1);
        assertThat(store.requeueInterruptedToolJob(identity,
                new NodeWorkItemVersions(2, 0, 3), "operation-a").applied()).isTrue();
        var order = inOrder(mapper, activity);
        order.verify(mapper).requeueInterruptedToolJob(anyString(), anyInt(), anyString(), anyInt(), anyInt(),
                anyLong(), anyLong(), anyInt(), anyString());
        order.verify(activity).releaseNode(old, 3);
    }

    @Test
    void finishedWorkerReleasesItsOwnEpochEvenAfterAnotherWorkerClaimedTheSameRow() {
        NodeWorkItem next = item("EXECUTING", 4);
        when(mapper.findByIdentity("run-a", 1, "node-a", 0, 0)).thenReturn(next);

        store.acknowledgeWorkerExit(identity, 3);

        verify(activity).releaseNode(next, 3);
        verify(activity, never()).releaseNode(next, 4);
    }

    private NodeWorkItem item(String state, int epoch) {
        NodeWorkItem item = new NodeWorkItem();
        item.setId(17L);
        item.setRunId(identity.runId());
        item.setPlanGeneration(identity.planGeneration());
        item.setNodeId(identity.nodeId());
        item.setNodeAttempt(identity.nodeAttempt());
        item.setSegmentSequence(identity.segmentSequence());
        item.setState(state);
        item.setClaimEpoch(epoch);
        item.setContextVersion(2L);
        item.setRunControlVersion(0L);
        item.setSchedulerVersion("DUAL_POOL_V2");
        return item;
    }
}
