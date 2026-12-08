package world.willfrog.agentlangchain.tooljob;

import org.junit.jupiter.api.Test;
import world.willfrog.agent.platform.wait.WaitChainCancelResult;
import world.willfrog.agent.platform.wait.WaitGroup;
import world.willfrog.agent.platform.wait.WaitGroupStore;
import world.willfrog.agentlangchain.control.dualpool.DualPoolSchedulerSettings;
import world.willfrog.agentlangchain.gateway.RunOwnershipGateway;
import world.willfrog.alphafrogmicro.common.deployment.DeploymentIdentity;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class StoppedRunWaitGroupReconcilerTest {
    private static final String DEPLOYMENT = "stable";

    private final WaitGroupStore groups = mock(WaitGroupStore.class);
    private final RunOwnershipGateway ownership = mock(RunOwnershipGateway.class);
    private final DualPoolSchedulerSettings settings = mock(DualPoolSchedulerSettings.class);

    private StoppedRunWaitGroupReconciler reconciler(int batchSize) {
        when(ownership.requireIdentity())
                .thenReturn(new DeploymentIdentity(DEPLOYMENT, "gen-" + "a".repeat(64)));
        when(ownership.currentDeploymentId()).thenReturn(DEPLOYMENT);
        return new StoppedRunWaitGroupReconciler(groups, ownership, settings, batchSize);
    }

    @Test
    void continuesPastFailedGroupAndRevisitsItAfterCursorWraps() {
        StoppedRunWaitGroupReconciler reconciler = reconciler(2);
        WaitGroup first = group(10, "run-a");
        WaitGroup second = group(11, "run-b");
        when(groups.scanOpenGroupsWithStoppedRun(DEPLOYMENT, null, 0, 2))
                .thenReturn(List.of(first, second), List.of(first));
        when(groups.scanOpenGroupsWithStoppedRun(DEPLOYMENT, null, 11, 2)).thenReturn(List.of());
        when(groups.cancelChain(10))
                .thenThrow(new IllegalStateException("temporary db failure"))
                .thenReturn(new WaitChainCancelResult(1, 1, 1, 0));

        assertEquals(1, reconciler.runBatch());
        assertEquals(0, reconciler.runBatch());
        assertEquals(1, reconciler.runBatch());
        verify(groups, org.mockito.Mockito.times(2)).cancelChain(10);
        verify(groups).cancelChain(11);
    }

    @Test
    void scanFailureKeepsCursorForRetry() {
        StoppedRunWaitGroupReconciler reconciler = reconciler(1);
        WaitGroup first = group(10, "run-a");
        when(groups.scanOpenGroupsWithStoppedRun(DEPLOYMENT, null, 0, 1)).thenReturn(List.of(first));
        when(groups.scanOpenGroupsWithStoppedRun(DEPLOYMENT, null, 10, 1))
                .thenThrow(new IllegalStateException("db unavailable"))
                .thenReturn(List.of());

        assertEquals(1, reconciler.runBatch());
        org.junit.jupiter.api.Assertions.assertThrows(IllegalStateException.class, reconciler::runBatch);
        assertEquals(0, reconciler.runBatch());
        verify(groups, org.mockito.Mockito.times(2))
                .scanOpenGroupsWithStoppedRun(DEPLOYMENT, null, 10, 1);
    }

    @Test
    void canceledGroupsWithMissingStopTasksAreRetriedAfterCursorWrap() {
        StoppedRunWaitGroupReconciler reconciler = reconciler(2);
        WaitGroup first = group(20, "run-a");
        WaitGroup second = group(21, "run-b");
        when(groups.scanCanceledGroupsMissingStopTasks(DEPLOYMENT, null, 0, 2))
                .thenReturn(List.of(first, second), List.of(first));
        when(groups.scanCanceledGroupsMissingStopTasks(DEPLOYMENT, null, 21, 2)).thenReturn(List.of());
        when(groups.ensureCanceledMemberStopTasks(20))
                .thenThrow(new IllegalStateException("temporary db failure"))
                .thenReturn(1);

        assertEquals(1, reconciler.runBatch());
        assertEquals(0, reconciler.runBatch());
        assertEquals(1, reconciler.runBatch());
        verify(groups, org.mockito.Mockito.times(2)).ensureCanceledMemberStopTasks(20);
        verify(groups).ensureCanceledMemberStopTasks(21);
    }

    private static WaitGroup group(long id, String runId) {
        WaitGroup group = new WaitGroup();
        group.setId(id);
        group.setRunId(runId);
        return group;
    }
}
