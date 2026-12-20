package world.willfrog.agentlangchain.facade;

import org.junit.jupiter.api.Test;
import world.willfrog.agent.platform.childrun.ChildRunIntentStore;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.agent.platform.mapper.AgentRunMapper;
import world.willfrog.agent.platform.mapper.WorkspaceArchiveJobMapper;
import world.willfrog.agent.platform.model.AgentRunStatus;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.*;

class AgentRunFamilyDeletionServiceTest {
    private final AgentRunMapper runs = mock(AgentRunMapper.class);
    private final ChildRunIntentStore intents = mock(ChildRunIntentStore.class);
    private final WorkspaceArchiveJobMapper archiveJobs = mock(WorkspaceArchiveJobMapper.class);
    private final AgentRunFamilyDeletionService service =
            new AgentRunFamilyDeletionService(runs, intents, archiveJobs);

    @Test
    void activeChildKeepsRootAndHistoryIntact() {
        when(runs.findByIdAndUserForUpdate("root", "user"))
                .thenReturn(run("root", "user", AgentRunStatus.COMPLETED));
        when(intents.hasUnsettledDescendants("root")).thenReturn(true);
        when(archiveJobs.hasSucceeded("root")).thenReturn(true);

        assertThrows(IllegalStateException.class, () -> service.snapshotDeletableFamily("root", "user"));

        verify(runs, never()).deleteByIdAndUser(anyString(), anyString());
        verify(runs, never()).deleteChildIntentsByRoot(anyString());
        verify(runs, never()).markDeletionStarted(anyString(), anyString());
    }

    @Test
    void unsettledUnarchivedFamilyCanBeSnapshottedForHide() {
        when(runs.findByIdAndUserForUpdate("root", "user"))
                .thenReturn(run("root", "user", AgentRunStatus.CANCELED));
        when(intents.hasUnsettledDescendants("root")).thenReturn(true);
        when(archiveJobs.hasSucceeded("root")).thenReturn(false);
        when(runs.listChildRunsByRootForUpdate("root")).thenReturn(List.of());

        List<AgentRun> family = service.snapshotDeletableFamily("root", "user");

        assertEquals(List.of("root"), family.stream().map(AgentRun::getId).toList());
    }

    @Test
    void cancelingOrWaitingForExternalTaskCannotBeginDeletion() {
        for (AgentRunStatus status : List.of(AgentRunStatus.CANCELING,
                AgentRunStatus.WAITING_TOOL_JOB)) {
            reset(runs, intents);
            when(runs.findByIdAndUserForUpdate("root", "user"))
                    .thenReturn(run("root", "user", status));

            assertThrows(IllegalStateException.class, () -> service.snapshotDeletableFamily("root", "user"));
            verify(runs, never()).markDeletionStarted(anyString(), anyString());
        }
    }

    @Test
    void fullyStoppedChildrenAreDeletedWithRoot() {
        when(runs.findByIdAndUserForUpdate("root", "user"))
                .thenReturn(run("root", "user", AgentRunStatus.COMPLETED));
        when(runs.listChildRunsByRootForUpdate("root"))
                .thenReturn(List.of(run("child-a", "user", AgentRunStatus.COMPLETED),
                        run("child-b", "user", AgentRunStatus.CANCELED)));
        when(runs.markDeletionStarted(anyString(), eq("user"))).thenReturn(1);
        when(runs.isDeletionStarted(anyString())).thenReturn(true);
        when(runs.deleteMarkedByIdAndUser(anyString(), eq("user"))).thenReturn(1);
        when(archiveJobs.hasSucceeded(anyString())).thenReturn(true);

        List<AgentRun> family = service.snapshotDeletableFamily("root", "user");
        var plan = service.classify(family, ignored -> true);
        assertEquals(List.of("child-a", "child-b", "root"), plan.runIds());
        assertEquals(plan.runIds(), plan.physicalRunIds());
        assertEquals(plan.runIds(), plan.workspaceRunIds());
        assertTrue(plan.hideRunIds().isEmpty());
        service.beginPhysicalDeletion("root", "user", plan.physicalRunIds());
        verify(runs, never()).deleteMarkedByIdAndUser(anyString(), anyString());
        assertEquals(plan.physicalRunIds(), service.finishDeletionAfterResourcesConfirmed(
                "root", "user", plan.physicalRunIds()));

        var order = inOrder(runs);
        order.verify(runs).markDeletionStarted("child-a", "user");
        order.verify(runs).markDeletionStarted("child-b", "user");
        order.verify(runs).markDeletionStarted("root", "user");
        order.verify(runs).deleteChildIntentsByRoot("root");
        order.verify(runs).deleteMarkedByIdAndUser("child-a", "user");
        order.verify(runs).deleteMarkedByIdAndUser("child-b", "user");
        order.verify(runs).deleteEmptyTreeCapacityByRoot("root");
        order.verify(runs).deleteMarkedByIdAndUser("root", "user");
        verify(runs, never()).hideUnarchived(anyString(), anyString(), anyString());
    }

    @Test
    void nonterminalChildFailsClosedEvenIfCapacityRowLooksSettled() {
        when(runs.findByIdAndUserForUpdate("root", "user"))
                .thenReturn(run("root", "user", AgentRunStatus.COMPLETED));
        when(runs.listChildRunsByRootForUpdate("root"))
                .thenReturn(List.of(run("child", "user", AgentRunStatus.EXECUTING)));

        assertThrows(IllegalStateException.class, () -> service.snapshotDeletableFamily("root", "user"));
        verify(runs, never()).deleteByIdAndUser(anyString(), anyString());
    }

    @Test
    void incompleteSandboxConfirmationKeepsMarkedRuns() {
        when(runs.findByIdAndUserForUpdate("root", "user"))
                .thenReturn(run("root", "user", AgentRunStatus.COMPLETED));
        when(runs.listChildRunsByRootForUpdate("root"))
                .thenReturn(List.of(run("child", "user", AgentRunStatus.COMPLETED)));
        when(runs.isDeletionStarted(anyString())).thenReturn(true);

        assertThrows(IllegalStateException.class, () ->
                service.finishDeletionAfterResourcesConfirmed("root", "user", List.of("root")));
        verify(runs, never()).deleteChildIntentsByRoot(anyString());
        verify(runs, never()).deleteMarkedByIdAndUser(anyString(), anyString());
    }

    @Test
    void missingDurableMarkPreventsPhysicalDelete() {
        when(runs.findByIdAndUserForUpdate("root", "user"))
                .thenReturn(run("root", "user", AgentRunStatus.COMPLETED));

        assertThrows(IllegalStateException.class, () ->
                service.finishDeletionAfterResourcesConfirmed("root", "user", List.of("root")));
        verify(runs, never()).deleteMarkedByIdAndUser(anyString(), anyString());
    }

    @Test
    void frozenDisabledRunsStillReceiveDurableDeletionMarksButNeedNoSandbox() {
        AgentRun child = run("child", "user", AgentRunStatus.COMPLETED);
        child.setExt("{\"python_workspace_enabled\":false}");
        AgentRun root = run("root", "user", AgentRunStatus.COMPLETED);
        root.setExt("{\"python_workspace_enabled\":false}");
        when(runs.findByIdAndUserForUpdate("root", "user")).thenReturn(root);
        when(runs.listChildRunsByRootForUpdate("root")).thenReturn(List.of(child));
        when(runs.markDeletionStarted(anyString(), eq("user"))).thenReturn(1);

        List<AgentRun> family = service.snapshotDeletableFamily("root", "user");
        var plan = service.classify(family, ignored -> true);
        service.beginPhysicalDeletion("root", "user", plan.physicalRunIds());

        assertEquals(List.of("child", "root"), plan.runIds());
        assertEquals(List.of("child", "root"), plan.physicalRunIds());
        assertEquals(List.of(), plan.workspaceRunIds());
        verify(runs).markDeletionStarted("child", "user");
        verify(runs).markDeletionStarted("root", "user");
    }

    @Test
    void mixedTreeOnlySendsPossibleWorkspaceOwnersToSandbox() {
        AgentRun disabled = run("disabled", "user", AgentRunStatus.COMPLETED);
        disabled.setExt("{\"python_workspace_enabled\":false}");
        AgentRun enabled = run("enabled", "user", AgentRunStatus.COMPLETED);
        enabled.setExt("{\"python_workspace_enabled\":true}");
        AgentRun missing = run("missing", "user", AgentRunStatus.COMPLETED);
        AgentRun malformed = run("malformed", "user", AgentRunStatus.COMPLETED);
        malformed.setExt("{\"python_workspace_enabled\":false,\"python_workspace_enabled\":true}");
        AgentRun root = run("root", "user", AgentRunStatus.COMPLETED);
        root.setExt("{\"python_workspace_enabled\":\"false\"}");
        when(runs.findByIdAndUserForUpdate("root", "user")).thenReturn(root);
        when(runs.listChildRunsByRootForUpdate("root"))
                .thenReturn(List.of(disabled, enabled, missing, malformed));
        when(archiveJobs.hasSucceeded(anyString())).thenReturn(true);

        List<AgentRun> family = service.snapshotDeletableFamily("root", "user");
        var plan = service.classify(family, ignored -> true);

        assertEquals(List.of("disabled", "enabled", "missing", "malformed", "root"), plan.runIds());
        assertEquals(List.of("enabled", "missing", "malformed", "root"), plan.workspaceRunIds());
        assertEquals(plan.runIds(), plan.physicalRunIds());
    }

    @Test
    void unarchivedLocalWorkspaceIsHiddenWithoutDeletionStarted() {
        when(runs.findByIdAndUserForUpdate("root", "user"))
                .thenReturn(run("root", "user", AgentRunStatus.COMPLETED));
        when(runs.listChildRunsByRootForUpdate("root")).thenReturn(List.of());
        when(archiveJobs.hasSucceeded("root")).thenReturn(false);
        when(runs.hideUnarchived("root", "user", "workspace-not-archived")).thenReturn(1);

        List<AgentRun> family = service.snapshotDeletableFamily("root", "user");
        var plan = service.classify(family, ignored -> true);
        assertEquals(List.of("root"), plan.hideRunIds());
        assertTrue(plan.physicalRunIds().isEmpty());
        service.hideUnarchivedRuns("user", plan.hideRunIds());

        verify(runs).hideUnarchived("root", "user", "workspace-not-archived");
        verify(runs, never()).markDeletionStarted("root", "user");
        verify(runs, never()).deleteMarkedByIdAndUser("root", "user");
    }

    @Test
    void plaintextRunWithoutLocalWorkspaceIsPhysicallyDeleted() {
        when(runs.findByIdAndUserForUpdate("root", "user"))
                .thenReturn(run("root", "user", AgentRunStatus.COMPLETED));
        when(runs.listChildRunsByRootForUpdate("root")).thenReturn(List.of());
        when(archiveJobs.hasSucceeded("root")).thenReturn(false);
        when(runs.markDeletionStarted("root", "user")).thenReturn(1);
        when(runs.isDeletionStarted("root")).thenReturn(true);
        when(runs.deleteMarkedByIdAndUser("root", "user")).thenReturn(1);

        List<AgentRun> family = service.snapshotDeletableFamily("root", "user");
        var plan = service.classify(family, ignored -> false);
        assertEquals(List.of("root"), plan.physicalRunIds());
        assertTrue(plan.hideRunIds().isEmpty());
        service.beginPhysicalDeletion("root", "user", plan.physicalRunIds());
        service.finishDeletionAfterResourcesConfirmed("root", "user", plan.physicalRunIds());

        verify(runs).markDeletionStarted("root", "user");
        verify(runs).deleteMarkedByIdAndUser("root", "user");
        verify(runs, never()).hideUnarchived(anyString(), anyString(), anyString());
    }

    private static AgentRun run(String id, String userId, AgentRunStatus status) {
        AgentRun run = new AgentRun();
        run.setId(id);
        run.setUserId(userId);
        run.setStatus(status);
        return run;
    }
}
