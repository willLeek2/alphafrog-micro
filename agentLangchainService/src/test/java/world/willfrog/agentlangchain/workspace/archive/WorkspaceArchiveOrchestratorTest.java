package world.willfrog.agentlangchain.workspace.archive;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.agent.platform.entity.WorkspaceArchiveJob;
import world.willfrog.agent.platform.event.AgentRunFinalizedEvent;
import world.willfrog.agent.platform.entity.WorkspaceArchivePrune;
import world.willfrog.agent.platform.mapper.AgentRunMapper;
import world.willfrog.agent.platform.mapper.WorkspaceArchiveJobMapper;
import world.willfrog.agent.platform.mapper.WorkspaceArchivePruneMapper;
import world.willfrog.agent.platform.model.AgentRunStatus;
import world.willfrog.agentlangchain.gateway.RunOwnershipGateway;
import world.willfrog.alphafrogmicro.common.lane.LaneContext;
import world.willfrog.alphafrogmicro.sandbox.idl.PersistWorkspaceVersionRequest;
import world.willfrog.alphafrogmicro.sandbox.idl.PersistWorkspaceVersionResponse;
import world.willfrog.alphafrogmicro.sandbox.idl.PruneWorkspaceVersionsRequest;
import world.willfrog.alphafrogmicro.sandbox.idl.PruneWorkspaceVersionsResponse;
import world.willfrog.alphafrogmicro.sandbox.idl.PythonSandboxService;
import world.willfrog.alphafrogmicro.sandbox.idl.QueryWorkspaceRequest;
import world.willfrog.alphafrogmicro.sandbox.idl.QueryWorkspaceResponse;
import world.willfrog.alphafrogmicro.sandbox.idl.WorkspaceInfo;
import world.willfrog.alphafrogmicro.sandbox.idl.WorkspaceVersion;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class WorkspaceArchiveOrchestratorTest {

    private final AgentRunMapper runs = mock(AgentRunMapper.class);
    private final WorkspaceArchiveJobMapper jobs = mock(WorkspaceArchiveJobMapper.class);
    private final WorkspaceArchivePruneMapper prunes = mock(WorkspaceArchivePruneMapper.class);
    private final PythonSandboxService sandbox = mock(PythonSandboxService.class);
    private final RunOwnershipGateway ownership = mock(RunOwnershipGateway.class);
    private final WorkspaceArchiveOrchestrator orchestrator =
            new WorkspaceArchiveOrchestrator(runs, jobs, prunes, new ObjectMapper(), ownership);

    @BeforeEach
    void bindSandbox() {
        ReflectionTestUtils.setField(orchestrator, "sandbox", sandbox);
        ReflectionTestUtils.setField(orchestrator, "ossEndpoint",
                "https://oss-cn-beijing-internal.aliyuncs.com");
        ReflectionTestUtils.setField(orchestrator, "ossBucket", "alphafrog-v3-prod");
        ReflectionTestUtils.setField(orchestrator, "ossAccessKeyId", "id");
        ReflectionTestUtils.setField(orchestrator, "ossAccessKeySecret", "secret");
        ReflectionTestUtils.setField(orchestrator, "ossPrefix", "alphafrog-sandbox-v1");
        when(ownership.currentDeploymentId()).thenReturn("beta-test");
        when(ownership.currentLaneTag()).thenReturn("saved-lane");
        when(ownership.owns(any(AgentRun.class))).thenReturn(true);
        LaneContext.restore(null);
    }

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
    void followUpParentIsPreviousGeneratedVersion() {
        AgentRun run = new AgentRun();
        run.setId("run-1");
        run.setUserId("user-1");
        run.setStatus(AgentRunStatus.COMPLETED);
        run.setCompletedAt(OffsetDateTime.parse("2026-12-19T13:00:00Z"));
        run.setExt("{\"workspace_restore_parent_version_id\":\"11111111-1111-1111-1111-111111111111\"}");
        when(runs.findById("run-1")).thenReturn(run);
        when(jobs.findLatestSucceededVersionId("run-1"))
                .thenReturn("22222222-2222-2222-2222-222222222222");

        orchestrator.onRunFinalized(new AgentRunFinalizedEvent("run-1", 1L, "COMPLETED", false));

        verify(jobs).insertFrozenSnapshot(anyString(), org.mockito.ArgumentMatchers.eq("run-1"),
                org.mockito.ArgumentMatchers.eq("user-1"),
                org.mockito.ArgumentMatchers.eq(run.getCompletedAt()),
                org.mockito.ArgumentMatchers.eq("COMPLETED"),
                org.mockito.ArgumentMatchers.eq("22222222-2222-2222-2222-222222222222"));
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

    @Test
    void leavesPendingWhenWorkspaceRetentionNotSettled() {
        AgentRun run = persistRun();
        WorkspaceArchiveJob job = frozenJob();
        stubPersistLookup(run, job);
        when(runs.isWorkspaceRetentionSettled("run-1")).thenReturn(false);

        orchestrator.persistIfConfigured(run, job);

        verify(sandbox, never()).queryWorkspace(any());
        verify(sandbox, never()).persistWorkspaceVersion(any());
        verify(jobs, never()).markStatusIfUnfinished(any(), any(), any(), any(), any(), any());
        verify(jobs).touchUpdatedAt("run-1", job.getCompletedAt());
    }

    @Test
    void persistReadsFrozenSnapshotAndPrunesStaleWorkspaceIdentity() {
        AgentRun run = persistRun();
        run.setCompletedAt(OffsetDateTime.parse("2026-12-19T18:00:00Z"));
        run.setExt("{\"workspace_restore_parent_version_id\":\"11111111-1111-1111-1111-111111111111\"}");
        WorkspaceArchiveJob job = frozenJob();
        AtomicReference<String> persistLane = new AtomicReference<>();
        stubPersistLookup(run, job);
        when(runs.isWorkspaceRetentionSettled("run-1")).thenReturn(true);
        when(sandbox.queryWorkspace(any(QueryWorkspaceRequest.class))).thenReturn(
                QueryWorkspaceResponse.newBuilder()
                        .setWorkspace(WorkspaceInfo.newBuilder()
                                .setWorkspaceId("workspace-new")
                                .setWorkspaceGeneration("gen-new")
                                .setOwnedByRunId("run-1")
                                .setStatus("sealed")
                                .build())
                        .build());
        when(sandbox.persistWorkspaceVersion(any())).thenAnswer(invocation -> {
            persistLane.set(LaneContext.trafficScopeId());
            return PersistWorkspaceVersionResponse.newBuilder()
                    .setResult("CREATED")
                    .setVersion(WorkspaceVersion.newBuilder()
                            .setVersionId("33333333-3333-3333-3333-333333333333")
                            .setObjectKey("alphafrog-sandbox-v1/run-1/v.tgz")
                            .build())
                    .addStaleVersions(WorkspaceVersion.newBuilder()
                            .setVersionId("44444444-4444-4444-4444-444444444444")
                            .setWorkspaceId("workspace-stale")
                            .setLogicalWorkspaceId("logical-stale")
                            .setObjectKey("alphafrog-sandbox-v1/old/v.tgz")
                            .build())
                    .build();
        });
        when(sandbox.pruneWorkspaceVersions(any())).thenReturn(
                PruneWorkspaceVersionsResponse.newBuilder()
                        .setDeleted(true)
                        .setOutcome("DELETED")
                        .build());

        orchestrator.persistIfConfigured(run, job);

        ArgumentCaptor<PersistWorkspaceVersionRequest> persistCaptor =
                ArgumentCaptor.forClass(PersistWorkspaceVersionRequest.class);
        verify(sandbox).persistWorkspaceVersion(persistCaptor.capture());
        PersistWorkspaceVersionRequest persist = persistCaptor.getValue();
        assertEquals(job.getCompletedAt(), OffsetDateTime.parse(persist.getCompletedAt()));
        assertEquals("COMPLETED", persist.getTerminalStatus());
        assertEquals("22222222-2222-2222-2222-222222222222", persist.getParentVersionId());
        assertFalse(persist.getDeleteUrl().isBlank());
        assertEquals("saved-lane", persistLane.get());

        ArgumentCaptor<PruneWorkspaceVersionsRequest> pruneCaptor =
                ArgumentCaptor.forClass(PruneWorkspaceVersionsRequest.class);
        verify(sandbox).pruneWorkspaceVersions(pruneCaptor.capture());
        assertEquals("workspace-stale", pruneCaptor.getValue().getWorkspaceId());
        assertEquals("44444444-4444-4444-4444-444444444444", pruneCaptor.getValue().getVersionId());
        verify(jobs).markStatusIfUnfinished(eq("run-1"), eq(job.getCompletedAt()), eq("SUCCEEDED"),
                eq("33333333-3333-3333-3333-333333333333"),
                eq("alphafrog-sandbox-v1/run-1/v.tgz"), any());
    }

    @Test
    void persistMapsRejectedResultToNonRetryableRejectedStatus() {
        AgentRun run = persistRun();
        WorkspaceArchiveJob job = frozenJob();
        stubPersistLookup(run, job);
        when(runs.isWorkspaceRetentionSettled("run-1")).thenReturn(true);
        when(sandbox.queryWorkspace(any(QueryWorkspaceRequest.class))).thenReturn(
                QueryWorkspaceResponse.newBuilder()
                        .setWorkspace(WorkspaceInfo.newBuilder()
                                .setWorkspaceId("workspace-new")
                                .setWorkspaceGeneration("gen-new")
                                .setOwnedByRunId("run-1")
                                .setStatus("sealed")
                                .build())
                        .build());
        when(sandbox.persistWorkspaceVersion(any())).thenReturn(
                PersistWorkspaceVersionResponse.newBuilder()
                        .setResult("REJECTED")
                        .setError("archive too large")
                        .build());

        orchestrator.persistIfConfigured(run, job);

        verify(jobs).markStatusIfUnfinished(eq("run-1"), eq(job.getCompletedAt()), eq("REJECTED"),
                eq(null), any(), eq("archive too large"));
        verify(sandbox, never()).pruneWorkspaceVersions(any());
    }

    @Test
    void persistDoesNotReplayRejectedJob() {
        AgentRun run = persistRun();
        WorkspaceArchiveJob job = frozenJob();
        job.setStatus("REJECTED");
        stubPersistLookup(run, job);

        orchestrator.persistIfConfigured(run, job);

        verify(sandbox, never()).queryWorkspace(any());
        verify(jobs, never()).markStatusIfUnfinished(any(), any(), any(), any(), any(), any());
    }

    @Test
    void persistSkippedFilesStillSucceed() {
        AgentRun run = persistRun();
        WorkspaceArchiveJob job = frozenJob();
        stubPersistLookup(run, job);
        when(runs.isWorkspaceRetentionSettled("run-1")).thenReturn(true);
        when(sandbox.queryWorkspace(any(QueryWorkspaceRequest.class))).thenReturn(
                QueryWorkspaceResponse.newBuilder()
                        .setWorkspace(WorkspaceInfo.newBuilder()
                                .setWorkspaceId("workspace-new")
                                .setWorkspaceGeneration("gen-new")
                                .setOwnedByRunId("run-1")
                                .setStatus("sealed")
                                .build())
                        .build());
        when(sandbox.persistWorkspaceVersion(any())).thenReturn(
                PersistWorkspaceVersionResponse.newBuilder()
                        .setResult("CREATED")
                        .setVersion(WorkspaceVersion.newBuilder()
                                .setVersionId("33333333-3333-3333-3333-333333333333")
                                .setObjectKey("alphafrog-sandbox-v1/run-1/v.tgz")
                                .build())
                        .addSkipped("fifo:pipe")
                        .setSoftLimitExceeded(true)
                        .build());

        orchestrator.persistIfConfigured(run, job);

        verify(jobs).markStatusIfUnfinished(eq("run-1"), eq(job.getCompletedAt()), eq("SUCCEEDED"),
                eq("33333333-3333-3333-3333-333333333333"),
                eq("alphafrog-sandbox-v1/run-1/v.tgz"), any());
    }

    @Test
    void retryUnfinishedJobsReplaysPendingRows() {
        WorkspaceArchiveJob job = frozenJob();
        AgentRun run = persistRun();
        when(jobs.listRetryable(eq(20), eq("beta-test"), eq("saved-lane"))).thenReturn(List.of(job));
        when(prunes.listRetryable(eq(20), eq("saved-lane"))).thenReturn(List.of());
        stubPersistLookup(run, job);
        when(runs.isWorkspaceRetentionSettled("run-1")).thenReturn(false);

        orchestrator.retryUnfinishedJobs();

        verify(runs).isWorkspaceRetentionSettled("run-1");
        verify(sandbox, never()).persistWorkspaceVersion(any());
    }

    @Test
    void busyPruneWritesRetryRecordAndCompensationReplays() {
        AgentRun run = persistRun();
        WorkspaceArchiveJob job = frozenJob();
        stubPersistLookup(run, job);
        when(runs.isWorkspaceRetentionSettled("run-1")).thenReturn(true);
        when(sandbox.queryWorkspace(any(QueryWorkspaceRequest.class))).thenReturn(
                QueryWorkspaceResponse.newBuilder()
                        .setWorkspace(WorkspaceInfo.newBuilder()
                                .setWorkspaceId("workspace-new")
                                .setWorkspaceGeneration("gen-new")
                                .setOwnedByRunId("run-1")
                                .setStatus("sealed")
                                .build())
                        .build());
        when(sandbox.persistWorkspaceVersion(any())).thenReturn(
                PersistWorkspaceVersionResponse.newBuilder()
                        .setResult("CREATED")
                        .setVersion(WorkspaceVersion.newBuilder()
                                .setVersionId("33333333-3333-3333-3333-333333333333")
                                .setObjectKey("alphafrog-sandbox-v1/run-1/v.tgz")
                                .build())
                        .addStaleVersions(WorkspaceVersion.newBuilder()
                                .setVersionId("44444444-4444-4444-4444-444444444444")
                                .setWorkspaceId("workspace-stale")
                                .setObjectKey("alphafrog-sandbox-v1/old/v.tgz")
                                .build())
                        .build());
        when(sandbox.pruneWorkspaceVersions(any())).thenReturn(
                PruneWorkspaceVersionsResponse.newBuilder()
                        .setDeleted(false)
                        .setOutcome("BUSY")
                        .setError("AccessDenied")
                        .build());

        orchestrator.persistIfConfigured(run, job);

        verify(prunes).upsertPending(anyString(), eq("44444444-4444-4444-4444-444444444444"),
                eq("workspace-stale"), any(), eq("alphafrog-sandbox-v1/old/v.tgz"), eq("run-1"),
                eq("saved-lane"));
        verify(prunes).markAttempt(eq("44444444-4444-4444-4444-444444444444"), eq("PENDING"),
                eq("AccessDenied"));

        WorkspaceArchivePrune pending = new WorkspaceArchivePrune();
        pending.setVersionId("44444444-4444-4444-4444-444444444444");
        pending.setWorkspaceId("workspace-stale");
        pending.setObjectKey("alphafrog-sandbox-v1/old/v.tgz");
        pending.setRunId("run-1");
        pending.setStatus("PENDING");
        when(jobs.listRetryable(eq(20), eq("beta-test"), eq("saved-lane"))).thenReturn(List.of());
        when(prunes.listRetryable(eq(20), eq("saved-lane"))).thenReturn(List.of(pending));
        when(sandbox.pruneWorkspaceVersions(any())).thenReturn(
                PruneWorkspaceVersionsResponse.newBuilder()
                        .setDeleted(true)
                        .setOutcome("DELETED")
                        .build());

        orchestrator.retryUnfinishedJobs();

        verify(prunes).markAttempt(eq("44444444-4444-4444-4444-444444444444"), eq("SUCCEEDED"), any());
    }

    @Test
    void hiddenRunAbandonsUnfinishedArchiveWithoutUploading() {
        AgentRun run = persistRun();
        run.setUserHiddenAt(OffsetDateTime.parse("2026-12-20T01:00:00Z"));
        WorkspaceArchiveJob job = frozenJob();
        when(runs.findById("run-1")).thenReturn(run);
        when(jobs.findByRunAndCompletedAt(eq("run-1"), any())).thenReturn(job);

        orchestrator.persistIfConfigured(run, job);

        verify(jobs).markAbandonedIfUnfinished("run-1", "user-hidden");
        verify(sandbox, never()).persistWorkspaceVersion(any());
    }

    @Test
    void missingPruneOutcomeStopsRetry() {
        WorkspaceVersion stale = WorkspaceVersion.newBuilder()
                .setVersionId("44444444-4444-4444-4444-444444444444")
                .setWorkspaceId("workspace-stale")
                .setObjectKey("alphafrog-sandbox-v1/old/v.tgz")
                .build();
        when(sandbox.pruneWorkspaceVersions(any())).thenReturn(
                PruneWorkspaceVersionsResponse.newBuilder()
                        .setDeleted(false)
                        .setOutcome("MISSING")
                        .build());

        orchestrator.pruneExpiredArchive("workspace-stale", stale.getVersionId(), stale.getObjectKey());

        verify(prunes).markAttempt(eq(stale.getVersionId()), eq("SUCCEEDED"), any());
    }

    @Test
    void rejectedPruneOutcomeStopsRetry() {
        when(sandbox.pruneWorkspaceVersions(any())).thenReturn(
                PruneWorkspaceVersionsResponse.newBuilder()
                        .setDeleted(false)
                        .setOutcome("REJECTED")
                        .setError("workspace mismatch")
                        .build());

        orchestrator.pruneExpiredArchive(
                "workspace-stale",
                "44444444-4444-4444-4444-444444444444",
                "alphafrog-sandbox-v1/old/v.tgz");

        verify(prunes).markAttempt(eq("44444444-4444-4444-4444-444444444444"), eq("REJECTED"),
                eq("workspace mismatch"));
    }

    @Test
    void prefixRejectedPruneDoesNotCallSandbox() {
        orchestrator.pruneExpiredArchive(
                "workspace-stale",
                "44444444-4444-4444-4444-444444444444",
                "alphafrog-rag/secret.md");

        verify(prunes).upsertPending(anyString(), eq("44444444-4444-4444-4444-444444444444"),
                eq("workspace-stale"), any(), eq("alphafrog-rag/secret.md"), isNull(), any());
        verify(prunes).markAttempt(eq("44444444-4444-4444-4444-444444444444"), eq("REJECTED"), any());
        verify(sandbox, never()).pruneWorkspaceVersions(any());
    }

    @Test
    void retryAbandonsOrphanJobs() {
        WorkspaceArchiveJob job = frozenJob();
        when(jobs.listRetryable(eq(20), eq("beta-test"), eq("saved-lane"))).thenReturn(List.of(job));
        when(prunes.listRetryable(eq(20), eq("saved-lane"))).thenReturn(List.of());
        when(runs.findById("run-1")).thenReturn(null);

        orchestrator.retryUnfinishedJobs();

        verify(jobs).markAbandonedIfUnfinished("run-1", "orphan-run-deleted");
        verify(sandbox, never()).persistWorkspaceVersion(any());
    }

    @Test
    void abandonThrowsWhenPersistLockBusy() throws Exception {
        occupyPersistLock("run-1", () -> {
            IllegalStateException error = assertThrows(IllegalStateException.class,
                    () -> orchestrator.abandonUnfinishedAndWait(List.of("run-1")).close());
            assertTrue(error.getMessage().contains("run_delete_archive_unsettled"));
            verify(jobs, never()).markAbandonedIfUnfinished(eq("run-1"), any());
        });
    }

    @Test
    void abandonDoesNotMarkEarlierRunsWhenLaterLockTimesOut() throws Exception {
        occupyPersistLock("run-2", () -> {
            IllegalStateException error = assertThrows(IllegalStateException.class,
                    () -> orchestrator.abandonUnfinishedAndWait(List.of("run-1", "run-2")).close());
            assertTrue(error.getMessage().contains("run_delete_archive_unsettled"));
            verify(jobs, never()).markAbandonedIfUnfinished(eq("run-1"), any());
            verify(jobs, never()).markAbandonedIfUnfinished(eq("run-2"), any());
        });
    }

    @Test
    void abandonMarksUnfinishedOnlyAfterLock() {
        AutoCloseable lease = orchestrator.abandonUnfinishedAndWait(List.of("run-1"));
        verify(jobs).markAbandonedIfUnfinished("run-1", "deletion-requested");
        try {
            lease.close();
        } catch (Exception ignored) {
            throw new AssertionError(ignored);
        }
    }

    @Test
    void jobRetryScanFailureDoesNotBlockPruneRetry() {
        when(jobs.listRetryable(eq(20), eq("beta-test"), eq("saved-lane")))
                .thenThrow(new RuntimeException("column reference user_id is ambiguous"));
        when(prunes.listRetryable(eq(20), eq("saved-lane"))).thenReturn(List.of());

        orchestrator.retryUnfinishedJobs();

        verify(prunes).listRetryable(20, "saved-lane");
    }

    @Test
    void pruneRetrySkipsRunsOwnedByOtherLane() {
        WorkspaceArchivePrune pending = new WorkspaceArchivePrune();
        pending.setVersionId("44444444-4444-4444-4444-444444444444");
        pending.setWorkspaceId("workspace-stale");
        pending.setObjectKey("alphafrog-sandbox-v1/old/v.tgz");
        pending.setRunId("run-other");
        pending.setStatus("PENDING");
        AgentRun foreign = persistRun();
        foreign.setId("run-other");
        foreign.setLaneTag("other-lane");
        when(jobs.listRetryable(eq(20), eq("beta-test"), eq("saved-lane"))).thenReturn(List.of());
        when(prunes.listRetryable(eq(20), eq("saved-lane"))).thenReturn(List.of(pending));
        when(runs.findById("run-other")).thenReturn(foreign);
        when(ownership.owns(foreign)).thenReturn(false);

        orchestrator.retryUnfinishedJobs();

        verify(sandbox, never()).pruneWorkspaceVersions(any());
    }

    private void occupyPersistLock(String runId, Runnable action) throws Exception {
        ReflectionTestUtils.setField(orchestrator, "deleteLockWaitSeconds", 0L);
        WorkspaceArchiveOrchestrator.PersistLockEntry entry =
                new WorkspaceArchiveOrchestrator.PersistLockEntry();
        entry.refs = 1;
        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Thread holder = new Thread(() -> {
            entry.lock.lock();
            try {
                held.countDown();
                release.await(5, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } finally {
                entry.lock.unlock();
            }
        });
        holder.start();
        assertTrue(held.await(5, TimeUnit.SECONDS));
        try {
            @SuppressWarnings("unchecked")
            ConcurrentHashMap<String, WorkspaceArchiveOrchestrator.PersistLockEntry> locks =
                    (ConcurrentHashMap<String, WorkspaceArchiveOrchestrator.PersistLockEntry>)
                            ReflectionTestUtils.getField(orchestrator, "persistLocks");
            locks.put(runId, entry);
            action.run();
        } finally {
            release.countDown();
            holder.join(5_000);
        }
    }

    private void stubPersistLookup(AgentRun run, WorkspaceArchiveJob job) {
        when(runs.findById(run.getId())).thenReturn(run);
        when(jobs.findByRunAndCompletedAt(eq(run.getId()), any())).thenReturn(job);
        when(jobs.markStatusIfUnfinished(any(), any(), any(), any(), any(), any())).thenReturn(1);
    }

    private static AgentRun persistRun() {
        AgentRun run = new AgentRun();
        run.setId("run-1");
        run.setUserId("user-1");
        run.setLaneTag("saved-lane");
        run.setStatus(AgentRunStatus.COMPLETED);
        run.setCompletedAt(OffsetDateTime.parse("2026-12-19T12:00:00Z"));
        return run;
    }

    private static WorkspaceArchiveJob frozenJob() {
        WorkspaceArchiveJob job = new WorkspaceArchiveJob();
        job.setJobId("job-1");
        job.setRunId("run-1");
        job.setUserId("user-1");
        job.setCompletedAt(OffsetDateTime.parse("2026-12-19T12:00:00Z"));
        job.setTerminalStatus("COMPLETED");
        job.setParentVersionId("22222222-2222-2222-2222-222222222222");
        job.setStatus("PENDING");
        return job;
    }
}
