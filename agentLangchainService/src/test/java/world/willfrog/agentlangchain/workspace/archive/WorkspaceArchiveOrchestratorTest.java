package world.willfrog.agentlangchain.workspace.archive;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.agent.platform.event.AgentRunFinalizedEvent;
import world.willfrog.agent.platform.mapper.AgentRunMapper;
import world.willfrog.agent.platform.mapper.WorkspaceArchiveJobMapper;
import world.willfrog.agent.platform.model.AgentRunStatus;

import java.time.OffsetDateTime;

import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class WorkspaceArchiveOrchestratorTest {

    private final AgentRunMapper runs = mock(AgentRunMapper.class);
    private final WorkspaceArchiveJobMapper jobs = mock(WorkspaceArchiveJobMapper.class);
    private final WorkspaceArchiveOrchestrator orchestrator =
            new WorkspaceArchiveOrchestrator(runs, jobs, new ObjectMapper());

    @Test
    void skipsConservativeExpiredEvent() {
        orchestrator.onRunFinalized(new AgentRunFinalizedEvent("run-1", 1L, "EXPIRED", true));
        verify(runs, never()).findById(anyString());
        verify(jobs, never()).insertFrozenSnapshot(any(), any(), any(), any(), any(), any());
    }

    @Test
    void freezesCompletedSnapshotWhenCompletedAtPresent() {
        AgentRun run = new AgentRun();
        run.setId("run-1");
        run.setUserId("user-1");
        run.setStatus(AgentRunStatus.COMPLETED);
        run.setCompletedAt(OffsetDateTime.parse("2026-12-19T12:00:00Z"));
        run.setExt("{\"workspace_restore_parent_version_id\":\"11111111-1111-1111-1111-111111111111\"}");
        when(runs.findById("run-1")).thenReturn(run);

        orchestrator.onRunFinalized(new AgentRunFinalizedEvent("run-1", 1L, "COMPLETED", false));

        verify(jobs).insertFrozenSnapshot(anyString(), org.mockito.ArgumentMatchers.eq("run-1"),
                org.mockito.ArgumentMatchers.eq("user-1"),
                org.mockito.ArgumentMatchers.eq(run.getCompletedAt()),
                org.mockito.ArgumentMatchers.eq("COMPLETED"),
                org.mockito.ArgumentMatchers.eq("11111111-1111-1111-1111-111111111111"));
    }

    @Test
    void skipsWhenFollowUpClearedCompletedAt() {
        AgentRun run = new AgentRun();
        run.setId("run-1");
        run.setStatus(AgentRunStatus.RECEIVED);
        run.setCompletedAt(null);
        when(runs.findById("run-1")).thenReturn(run);

        orchestrator.onRunFinalized(new AgentRunFinalizedEvent("run-1", 1L, "COMPLETED", false));

        verify(jobs, never()).insertFrozenSnapshot(any(), any(), any(), any(), any(), any());
    }
}
