package world.willfrog.agentlangchain.facade;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.BeforeEach;
import org.springframework.core.task.TaskExecutor;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.SimpleTransactionStatus;
import world.willfrog.agent.platform.childrun.ChildRunIntentStore;
import world.willfrog.agent.platform.childrun.ChildRunIntentView;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.agent.platform.event.AgentRunFinalizationService;
import world.willfrog.agent.platform.mapper.AgentRunMapper;
import world.willfrog.agent.platform.model.AgentRunStatus;
import world.willfrog.agent.platform.orchestration.CancelRunOutcome;
import world.willfrog.agent.platform.orchestration.RunCancellationStore;
import world.willfrog.agent.platform.service.AgentRunEventService;
import world.willfrog.agent.platform.service.AgentRunObservabilityService;
import world.willfrog.agent.platform.service.AgentRunCreditSettlementService;
import world.willfrog.agent.platform.service.AgentRunStateStore;
import world.willfrog.agentlangchain.execution.LangchainLinearRunPipeline;
import world.willfrog.agentlangchain.tooljob.CanceledWaitMemberStopWorker;
import world.willfrog.agentlangchain.workspace.archive.WorkspaceArchiveOrchestrator;
import world.willfrog.alphafrogmicro.agent.idl.CancelAgentRunRequest;
import world.willfrog.alphafrogmicro.agent.idl.DeleteAgentRunRequest;
import world.willfrog.alphafrogmicro.agent.idl.PauseAgentRunRequest;
import world.willfrog.alphafrogmicro.agent.idl.ResumeAgentRunRequest;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.*;

class LangchainRunControlServiceTest {

    private static final String GENERATION = "gen-" + "a".repeat(64);

    private final LangchainRunReadService readService = mock(LangchainRunReadService.class);
    private final AgentRunMapper runMapper = mock(AgentRunMapper.class);
    private final AgentRunEventService eventService = mock(AgentRunEventService.class);
    private final AgentRunStateStore stateStore = mock(AgentRunStateStore.class);
    private final AgentRunObservabilityService observabilityService = mock(AgentRunObservabilityService.class);
    private final LangchainLinearRunPipeline pipeline = mock(LangchainLinearRunPipeline.class);
    private final AgentRunCreditSettlementService creditSettlementService = mock(AgentRunCreditSettlementService.class);
    private final AgentRunFinalizationService finalizationService = mock(AgentRunFinalizationService.class);
    private final RunCancellationStore runCancellationStore = mock(RunCancellationStore.class);
    private final LangchainRunControlService service = new LangchainRunControlService(
            readService, runMapper, eventService, stateStore, observabilityService, pipeline,
            creditSettlementService, finalizationService,
            world.willfrog.agentlangchain.gateway.GatewayTestFixtures.
                    withIdentity(runMapper, "stable", GENERATION),
            runCancellationStore);

    @BeforeEach
    void defaultDeploymentOwnedRunAndPlainBusinessWrites() {
        lenient().when(runMapper.findByIdAndUserForDeployment("r1", "u1", "stable", null))
                .thenReturn(run(AgentRunStatus.EXECUTING));
        lenient().when(runMapper.pauseSnapshotWithTtl(
                eq("r1"), eq("u1"), any(), anyString(), any()))
                .thenReturn(1);
        lenient().when(eventService.nextInterruptedExpiresAt())
                .thenReturn(OffsetDateTime.now().plusDays(7));
        lenient().when(runCancellationStore.cancelRunInTransaction(
                eq("r1"), eq("u1"), any(), any()))
                .thenReturn(CancelRunOutcome.TERMINAL_WRITTEN);
        lenient().when(observabilityService.attachObservabilityToSnapshot(
                eq("r1"), any(), eq(AgentRunStatus.CANCELED)))
                .thenReturn("{\"observability\":{}}");
        ReflectionTestUtils.setField(service, "cancelPostCommitExecutor",
                (TaskExecutor) Runnable::run);
    }

    @Test
    void cancelAndPauseRejectAnotherLaneBeforeWritableRead() {
        when(runMapper.findByIdAndUserForDeployment("r1", "u1", "stable", null))
                .thenReturn(null);

        IllegalStateException cancelError = assertThrows(IllegalStateException.class, () ->
                service.cancelRun(CancelAgentRunRequest.newBuilder().setUserId("u1").setId("r1").build()));
        IllegalStateException pauseError = assertThrows(IllegalStateException.class, () ->
                service.pauseRun(PauseAgentRunRequest.newBuilder().setUserId("u1").setId("r1").build()));

        assertEquals("原测试部署已停用", cancelError.getMessage());
        assertEquals("原测试部署已停用", pauseError.getMessage());
        verify(readService, never()).requireWritableRun(anyString(), anyString());
    }

    @Test
    void pauseAndResumeRejectRetiredSchedulerVersionRun() {
        AgentRun retired = run(AgentRunStatus.WAITING);
        retired.setSchedulerVersion("DUAL_POOL_V1");
        when(readService.requireWritableRun("r1", "u1")).thenReturn(retired);

        world.willfrog.agentlangchain.control.LangchainRunRejectedException pauseError =
                assertThrows(world.willfrog.agentlangchain.control.LangchainRunRejectedException.class, () ->
                        service.pauseRun(PauseAgentRunRequest.newBuilder().setUserId("u1").setId("r1").build()));
        world.willfrog.agentlangchain.control.LangchainRunRejectedException resumeError =
                assertThrows(world.willfrog.agentlangchain.control.LangchainRunRejectedException.class, () ->
                        service.resumeRun(resumeRequest()));

        assertEquals("retired_scheduler_version", pauseError.getReason());
        assertEquals("retired_scheduler_version", resumeError.getReason());
        assertEquals("retired_scheduler_version: 历史版本运行不再支持该操作", pauseError.getMessage());
        assertEquals("retired_scheduler_version: 历史版本运行不再支持该操作", resumeError.getMessage());
        verify(runMapper, never()).pauseSnapshotWithTtl(
                anyString(), anyString(), any(), anyString(), any());
        verify(runMapper, never()).resetForResume(anyString(), anyString(), any());
    }

    @Test
    void publicControlsDoNotPauseResumeOrDeleteInternalChild() {
        when(readService.requireWritableRun("r1", "u1"))
                .thenReturn(run(AgentRunStatus.CANCELED));
        when(runMapper.isChildRun("r1")).thenReturn(true);

        assertThrows(IllegalStateException.class, () ->
                service.pauseRun(PauseAgentRunRequest.newBuilder().setUserId("u1").setId("r1").build()));
        assertThrows(IllegalStateException.class, () -> service.resumeRun(resumeRequest()));
        assertThrows(IllegalStateException.class, () ->
                service.deleteRun(DeleteAgentRunRequest.newBuilder().setUserId("u1").setId("r1").build()));

        verify(runMapper, never()).resetForResume(anyString(), anyString(), any());
        verify(runMapper, never()).deleteByIdAndUser(anyString(), anyString());
    }

    @Test
    void deleteKeepsDatabaseRowsWhenSandboxCoordinatorIsUnavailable() {
        AgentRunFamilyDeletionService family = mock(AgentRunFamilyDeletionService.class);
        ReflectionTestUtils.setField(service, "familyDeletionService", family);
        when(readService.requireWritableRun("r1", "u1"))
                .thenReturn(run(AgentRunStatus.COMPLETED));
        when(family.snapshotDeletableFamily("r1", "u1"))
                .thenReturn(List.of(run(AgentRunStatus.COMPLETED)));
        when(family.needsWorkspaceLookup(any())).thenReturn(true);

        assertThrows(IllegalStateException.class, () -> service.deleteRun(
                DeleteAgentRunRequest.newBuilder().setUserId("u1").setId("r1").build()));

        verify(family).snapshotDeletableFamily("r1", "u1");
        verify(family, never()).finishDeletionAfterResourcesConfirmed(anyString(), anyString(), anyList());
        verify(stateStore, never()).clear(anyString());
    }

    @Test
    void disabledWorkspaceRunDeletesWithoutCallingSandboxCoordinator() {
        AgentRunFamilyDeletionService family = mock(AgentRunFamilyDeletionService.class);
        ReflectionTestUtils.setField(service, "familyDeletionService", family);
        when(readService.requireWritableRun("r1", "u1"))
                .thenReturn(run(AgentRunStatus.COMPLETED));
        when(family.snapshotDeletableFamily("r1", "u1"))
                .thenReturn(List.of(run(AgentRunStatus.COMPLETED)));
        when(family.needsWorkspaceLookup(any())).thenReturn(false);
        when(family.classify(any(), any()))
                .thenReturn(new AgentRunFamilyDeletionService.DeletionClassification(
                        List.of("r1"), List.of(), List.of("r1"), List.of()));
        when(family.finishDeletionAfterResourcesConfirmed("r1", "u1", List.of("r1")))
                .thenReturn(List.of("r1"));

        service.deleteRun(DeleteAgentRunRequest.newBuilder().setUserId("u1").setId("r1").build());

        verify(family).snapshotDeletableFamily("r1", "u1");
        verify(family).beginPhysicalDeletion("r1", "u1", List.of("r1"));
        verify(family).finishDeletionAfterResourcesConfirmed("r1", "u1", List.of("r1"));
        verify(stateStore).clear("r1");
    }

    @Test
    void unarchivedLocalWorkspaceIsHiddenWithoutSealOrPhysicalDelete() {
        AgentRunFamilyDeletionService family = mock(AgentRunFamilyDeletionService.class);
        RunWorkspaceDeletionCoordinator coordinator = mock(RunWorkspaceDeletionCoordinator.class);
        WorkspaceArchiveOrchestrator archive = mock(WorkspaceArchiveOrchestrator.class);
        ReflectionTestUtils.setField(service, "familyDeletionService", family);
        ReflectionTestUtils.setField(service, "workspaceDeletionCoordinator", coordinator);
        ReflectionTestUtils.setField(service, "workspaceArchiveOrchestrator", archive);
        when(readService.requireWritableRun("r1", "u1"))
                .thenReturn(run(AgentRunStatus.COMPLETED));
        when(family.snapshotDeletableFamily("r1", "u1"))
                .thenReturn(List.of(run(AgentRunStatus.COMPLETED)));
        when(family.needsWorkspaceLookup(any())).thenReturn(true);
        when(family.classify(any(), any()))
                .thenReturn(new AgentRunFamilyDeletionService.DeletionClassification(
                        List.of("r1"), List.of("r1"), List.of(), List.of()));

        when(archive.abandonUnfinishedAndWait(any())).thenReturn(() -> {});

        service.deleteRun(DeleteAgentRunRequest.newBuilder().setUserId("u1").setId("r1").build());

        verify(archive).abandonUnfinishedAndWait(List.of("r1"));
        verify(family).beginPhysicalDeletion("r1", "u1", List.of());
        verify(coordinator, never()).sealFindAndDelete(any());
        verify(family, never()).finishDeletionAfterResourcesConfirmed(anyString(), anyString(), anyList());
        verify(family).hideUnarchivedRuns("u1", List.of("r1"));
        verify(stateStore).clear("r1");
    }

    @Test
    void deleteAbandonsArchiveJobsForEveryFamilyMember() {
        AgentRunFamilyDeletionService family = mock(AgentRunFamilyDeletionService.class);
        WorkspaceArchiveOrchestrator archive = mock(WorkspaceArchiveOrchestrator.class);
        ReflectionTestUtils.setField(service, "familyDeletionService", family);
        ReflectionTestUtils.setField(service, "workspaceArchiveOrchestrator", archive);
        AgentRun parent = run(AgentRunStatus.COMPLETED);
        AgentRun child = run(AgentRunStatus.COMPLETED);
        child.setId("r2");
        when(readService.requireWritableRun("r1", "u1")).thenReturn(parent);
        when(family.snapshotDeletableFamily("r1", "u1")).thenReturn(List.of(parent, child));
        when(family.needsWorkspaceLookup(any())).thenReturn(false);
        when(family.classify(any(), any()))
                .thenReturn(new AgentRunFamilyDeletionService.DeletionClassification(
                        List.of("r1", "r2"), List.of(), List.of("r1", "r2"), List.of()));
        when(family.finishDeletionAfterResourcesConfirmed("r1", "u1", List.of("r1", "r2")))
                .thenReturn(List.of("r1", "r2"));
        when(archive.abandonUnfinishedAndWait(any())).thenReturn(() -> {});

        service.deleteRun(DeleteAgentRunRequest.newBuilder().setUserId("u1").setId("r1").build());

        verify(archive).abandonUnfinishedAndWait(List.of("r1", "r2"));
        verify(family).hideUnarchivedRuns("u1", List.of());
    }

    @Test
    void cancelRunHasNoSpringTransaction() throws Exception {
        assertNull(LangchainRunControlService.class.getAnnotation(Transactional.class));
        assertNull(LangchainRunControlService.class.getMethod("cancelRun", CancelAgentRunRequest.class)
                .getAnnotation(Transactional.class));
    }

    @Test
    void cancelFlushesObservabilityAndMarksCanceled() {
        AgentRun running = run(AgentRunStatus.EXECUTING);
        AgentRun canceled = run(AgentRunStatus.CANCELED);
        when(readService.requireWritableRun("r1", "u1")).thenReturn(running);
        when(readService.requireReadableRun("r1", "u1")).thenReturn(canceled);

        var response = service.cancelRun(CancelAgentRunRequest.newBuilder().setUserId("u1").setId("r1").build());

        assertEquals("CANCELED", response.getStatus());
        verify(observabilityService).forceFlush("r1");
        verify(runCancellationStore).cancelRunInTransaction(
                eq("r1"), eq("u1"), anyString(), any());
        verify(eventService).append(eq("r1"), eq("u1"), eq("CANCELED"), anyMap());
        verify(stateStore).markRunStatus("r1", AgentRunStatus.CANCELED.name());
        verify(finalizationService).publishFinalizedEvent("r1", "u1", "CANCELED");
        verify(creditSettlementService).settleAsync("r1", "u1");
    }

    @Test
    void cancelPublisherFailureDoesNotRollbackCommittedTerminalState() {
        AgentRun running = run(AgentRunStatus.EXECUTING);
        AgentRun canceled = run(AgentRunStatus.CANCELED);
        when(readService.requireWritableRun("r1", "u1")).thenReturn(running);
        when(readService.requireReadableRun("r1", "u1")).thenReturn(canceled);
        doThrow(new RuntimeException("listener unavailable"))
                .when(finalizationService).publishFinalizedEvent("r1", "u1", "CANCELED");

        var response = service.cancelRun(
                CancelAgentRunRequest.newBuilder().setUserId("u1").setId("r1").build());

        assertEquals("CANCELED", response.getStatus());
        verify(runCancellationStore).cancelRunInTransaction(
                eq("r1"), eq("u1"), anyString(), any());
        verify(finalizationService).publishFinalizedEvent("r1", "u1", "CANCELED");
        verify(creditSettlementService).settleAsync("r1", "u1");
    }

    @Test
    void cancelPersistenceMismatchDoesNotPublish() {
        AgentRun running = run(AgentRunStatus.EXECUTING);
        AgentRun refreshed = run(AgentRunStatus.COMPLETED);
        when(runMapper.findByIdAndUserForDeployment("r1", "u1", "stable", null))
                .thenReturn(running, refreshed, refreshed);
        when(readService.requireWritableRun("r1", "u1")).thenReturn(running);
        when(runCancellationStore.cancelRunInTransaction(eq("r1"), eq("u1"), any(), any()))
                .thenReturn(CancelRunOutcome.NOT_APPLIED);

        var response = service.cancelRun(CancelAgentRunRequest.newBuilder().setUserId("u1").setId("r1").build());

        assertEquals("COMPLETED", response.getStatus());
        verify(runCancellationStore, times(1)).cancelRunInTransaction(
                eq("r1"), eq("u1"), anyString(), any());
        verify(finalizationService, never()).publishFinalizedEvent(anyString(), anyString(), anyString());
        verify(eventService, never()).append(anyString(), anyString(), eq("CANCELED"), anyMap());
        verify(stateStore, never()).markRunStatus("r1", AgentRunStatus.CANCELED.name());
        verify(stateStore).markRunStatus("r1", AgentRunStatus.COMPLETED.name());
    }

    @Test
    void cancelRechecksNewToolJobOwnerBeforeEndingRun() {
        AgentRun running = run(AgentRunStatus.EXECUTING);
        AgentRun waiting = run(AgentRunStatus.WAITING_TOOL_JOB);
        when(readService.requireWritableRun("r1", "u1")).thenReturn(running);
        when(readService.requireReadableRun("r1", "u1")).thenReturn(waiting);
        when(runMapper.findByIdAndUserForDeployment("r1", "u1", "stable", null))
                .thenReturn(running, waiting);
        when(runCancellationStore.cancelRunInTransaction(eq("r1"), eq("u1"), any(), any()))
                .thenReturn(CancelRunOutcome.NOT_APPLIED, CancelRunOutcome.CANCEL_INTENT_RECORDED);

        var response = service.cancelRun(
                CancelAgentRunRequest.newBuilder().setUserId("u1").setId("r1").build());

        assertEquals("CANCELED", response.getStatus());
        verify(runCancellationStore, times(2)).cancelRunInTransaction(
                eq("r1"), eq("u1"), anyString(), any());
        verify(finalizationService, never()).publishFinalizedEvent(anyString(), anyString(), anyString());
        verify(creditSettlementService).settleAsync("r1", "u1");
    }

    @Test
    void cancelTerminalReentryDoesNotPublishAgain() {
        AgentRun canceled = run(AgentRunStatus.CANCELED);
        when(readService.requireWritableRun("r1", "u1")).thenReturn(canceled);

        var response = service.cancelRun(
                CancelAgentRunRequest.newBuilder().setUserId("u1").setId("r1").build());

        assertEquals("CANCELED", response.getStatus());
        verifyNoInteractions(finalizationService);
    }

    @Test
    void resumeRelaunchesPipelineForWaitingRun() {
        AgentRun waiting = run(AgentRunStatus.WAITING);
        AgentRun received = run(AgentRunStatus.RECEIVED);
        when(readService.requireWritableRun("r1", "u1")).thenReturn(waiting);
        when(runMapper.findByIdAndUserForDeployment("r1", "u1", "stable", null))
                .thenReturn(received);
        when(runMapper.findByIdAndUser("r1", "u1")).thenReturn(received);
        when(eventService.nextTtlExpiresAt()).thenReturn(OffsetDateTime.now().plusHours(1));
        when(runMapper.resetForResume(
                eq("r1"), eq("u1"), any())).thenReturn(1);

        var response = service.resumeRun(resumeRequest());

        assertEquals("RECEIVED", response.getStatus());
        verify(runMapper).resetForResume(
                eq("r1"), eq("u1"), any());
        verify(pipeline).launchAsync(received);
    }

    @Test
    void resumeRejectsRunOwnedByAnotherGenerationBeforeStateReset() {
        AgentRun waiting = run(AgentRunStatus.WAITING);
        waiting.setDeploymentGenerationId("gen-" + "b".repeat(64));
        when(readService.requireWritableRun("r1", "u1")).thenReturn(waiting);
        when(runMapper.findByIdAndUserForDeployment("r1", "u1", "stable", null))
                .thenReturn(null);

        IllegalStateException error = assertThrows(
                IllegalStateException.class, () -> service.resumeRun(resumeRequest()));

        assertEquals("原测试部署已停用", error.getMessage());
        verify(readService, never()).requireWritableRun(anyString(), anyString());
        verify(runMapper, never()).resetForResume(
                anyString(), anyString(), any());
        verify(pipeline, never()).launchAsync(any());
    }

    @Test
    void cancelWithActiveAnchorReturnsCanceledStatusEvenThoughDbStaysWaiting() {
        AgentRun running = run(AgentRunStatus.WAITING_TOOL_JOB);
        AgentRun refreshed = run(AgentRunStatus.WAITING_TOOL_JOB);
        when(readService.requireWritableRun("r1", "u1")).thenReturn(running);
        when(readService.requireReadableRun("r1", "u1")).thenReturn(refreshed);
        when(runCancellationStore.cancelRunInTransaction(eq("r1"), eq("u1"), any(), any()))
                .thenReturn(CancelRunOutcome.CANCEL_INTENT_RECORDED);

        CanceledWaitMemberStopWorker stopWorker = mock(CanceledWaitMemberStopWorker.class);
        ChildRunIntentStore children = mock(ChildRunIntentStore.class);
        ReflectionTestUtils.setField(service, "canceledWaitMemberStopWorker", stopWorker);
        ReflectionTestUtils.setField(service, "childRunIntentStore", children);
        ChildRunIntentView unaccepted = new ChildRunIntentView(
                1L, "r1", "r1", "child-unaccepted", "op-1", 7L, "m1", "tc-1",
                0, 0, 0L, "RESERVED", null, null, null, null, null, null);
        ChildRunIntentView accepted = new ChildRunIntentView(
                2L, "r1", "r1", "child-accepted", "op-2", 8L, "m2", "tc-2",
                0, 0, 0L, "ACCEPTED", "EXECUTING", null, OffsetDateTime.now(), null, null, null);
        when(children.listUnsettledByParent(eq("r1"), eq(0L), eq(100)))
                .thenReturn(List.of(unaccepted, accepted));
        when(children.listUnsettledByParent(eq("r1"), eq(2L), eq(100)))
                .thenReturn(List.of());

        var response = service.cancelRun(CancelAgentRunRequest.newBuilder().setUserId("u1").setId("r1").build());

        assertEquals("CANCELED", response.getStatus());
        verify(eventService).append(eq("r1"), eq("u1"), eq("CANCELED"), anyMap());
        verify(stateStore).markRunStatus("r1", AgentRunStatus.CANCELED.name());
        verify(stopWorker).runBatch();
        verify(children).cancelUnacceptedIfParentChanged(1L);
        verify(children).requestCancellation("child-accepted");
        verify(creditSettlementService).settleAsync("r1", "u1");
        verify(finalizationService, never()).publishFinalizedEvent(anyString(), anyString(), anyString());
    }

    @Test
    void activeAnchorSnapshotRaceRestoresRedisFromCurrentGenerationState() {
        AgentRun waitingForTool = run(AgentRunStatus.WAITING_TOOL_JOB);
        when(runMapper.findByIdAndUserForDeployment("r1", "u1", "stable", null))
                .thenReturn(waitingForTool);
        when(readService.requireWritableRun("r1", "u1")).thenReturn(waitingForTool);
        when(runCancellationStore.cancelRunInTransaction(eq("r1"), eq("u1"), any(), any()))
                .thenReturn(CancelRunOutcome.STATE_CHANGED);

        var response = service.cancelRun(
                CancelAgentRunRequest.newBuilder().setUserId("u1").setId("r1").build());

        assertEquals("WAITING_TOOL_JOB", response.getStatus());
        verify(stateStore).markRunStatus("r1", AgentRunStatus.WAITING_TOOL_JOB.name());
        verify(eventService, never()).append(anyString(), anyString(), eq("CANCELED"), anyMap());
        verify(creditSettlementService, never()).settleAsync(anyString(), anyString());
    }

    @Test
    void cancelThrowsWhenStoreRejectsTheWrite() {
        AgentRun running = run(AgentRunStatus.WAITING_TOOL_JOB);
        when(readService.requireWritableRun("r1", "u1")).thenReturn(running);
        when(runCancellationStore.cancelRunInTransaction(eq("r1"), eq("u1"), any(), any()))
                .thenThrow(new IllegalStateException(
                        "cancel_anchor_cas_failed: unable to persist cancel disposition"));

        assertThrows(IllegalStateException.class, () ->
                service.cancelRun(CancelAgentRunRequest.newBuilder().setUserId("u1").setId("r1").build()));

        verify(stateStore, never()).markRunStatus(eq("r1"), anyString());
        verify(eventService, never()).append(anyString(), anyString(), anyString(), anyMap());
        verify(creditSettlementService, never()).settleAsync(anyString(), anyString());
        verify(finalizationService, never()).publishFinalizedEvent(anyString(), anyString(), anyString());
    }

    @Test
    void secondNotAppliedWhileStillRunningThrows() {
        AgentRun running = run(AgentRunStatus.EXECUTING);
        when(readService.requireWritableRun("r1", "u1")).thenReturn(running);
        when(runMapper.findByIdAndUserForDeployment("r1", "u1", "stable", null))
                .thenReturn(running);
        when(runCancellationStore.cancelRunInTransaction(eq("r1"), eq("u1"), any(), any()))
                .thenReturn(CancelRunOutcome.NOT_APPLIED);

        assertThrows(IllegalStateException.class, () ->
                service.cancelRun(CancelAgentRunRequest.newBuilder().setUserId("u1").setId("r1").build()));

        verify(runCancellationStore, times(2)).cancelRunInTransaction(
                eq("r1"), eq("u1"), anyString(), any());
        verify(eventService, never()).append(anyString(), anyString(), eq("CANCELED"), anyMap());
    }

    @Test
    void postCommitEventFailureStillReturnsCanceled() {
        AgentRun running = run(AgentRunStatus.EXECUTING);
        AgentRun canceled = run(AgentRunStatus.CANCELED);
        when(readService.requireWritableRun("r1", "u1")).thenReturn(running);
        when(readService.requireReadableRun("r1", "u1")).thenReturn(canceled);
        doThrow(new RuntimeException("event store unavailable"))
                .when(eventService).append(eq("r1"), eq("u1"), eq("CANCELED"), anyMap());

        var response = service.cancelRun(
                CancelAgentRunRequest.newBuilder().setUserId("u1").setId("r1").build());

        assertEquals("CANCELED", response.getStatus());
        verify(runCancellationStore).cancelRunInTransaction(eq("r1"), eq("u1"), anyString(), any());
        verify(stateStore).markRunStatus("r1", AgentRunStatus.CANCELED.name());
        verify(finalizationService).publishFinalizedEvent("r1", "u1", "CANCELED");
        verify(creditSettlementService).settleAsync("r1", "u1");
    }

    @Test
    void postCommitRedisFailureStillReturnsCanceled() {
        AgentRun running = run(AgentRunStatus.EXECUTING);
        AgentRun canceled = run(AgentRunStatus.CANCELED);
        when(readService.requireWritableRun("r1", "u1")).thenReturn(running);
        when(readService.requireReadableRun("r1", "u1")).thenReturn(canceled);
        doThrow(new RuntimeException("redis unavailable"))
                .when(stateStore).markRunStatus("r1", AgentRunStatus.CANCELED.name());

        var response = service.cancelRun(
                CancelAgentRunRequest.newBuilder().setUserId("u1").setId("r1").build());

        assertEquals("CANCELED", response.getStatus());
        verify(eventService).append(eq("r1"), eq("u1"), eq("CANCELED"), anyMap());
        verify(finalizationService).publishFinalizedEvent("r1", "u1", "CANCELED");
        verify(creditSettlementService).settleAsync("r1", "u1");
    }

    @Test
    void postCommitStopWorkerFailureStillReturnsCanceled() {
        AgentRun running = run(AgentRunStatus.EXECUTING);
        AgentRun canceled = run(AgentRunStatus.CANCELED);
        when(readService.requireWritableRun("r1", "u1")).thenReturn(running);
        when(readService.requireReadableRun("r1", "u1")).thenReturn(canceled);
        CanceledWaitMemberStopWorker stopWorker = mock(CanceledWaitMemberStopWorker.class);
        ReflectionTestUtils.setField(service, "canceledWaitMemberStopWorker", stopWorker);
        doThrow(new RuntimeException("sandbox unavailable")).when(stopWorker).runBatch();

        var response = service.cancelRun(
                CancelAgentRunRequest.newBuilder().setUserId("u1").setId("r1").build());

        assertEquals("CANCELED", response.getStatus());
        verify(stopWorker).runBatch();
        verify(finalizationService).publishFinalizedEvent("r1", "u1", "CANCELED");
        verify(creditSettlementService).settleAsync("r1", "u1");
    }

    @Test
    void postCommitChildNotifyFailureStillReturnsCanceled() {
        AgentRun running = run(AgentRunStatus.EXECUTING);
        AgentRun canceled = run(AgentRunStatus.CANCELED);
        when(readService.requireWritableRun("r1", "u1")).thenReturn(running);
        when(readService.requireReadableRun("r1", "u1")).thenReturn(canceled);
        ChildRunIntentStore children = mock(ChildRunIntentStore.class);
        ReflectionTestUtils.setField(service, "childRunIntentStore", children);
        ChildRunIntentView unaccepted = new ChildRunIntentView(
                1L, "r1", "r1", "child-unaccepted", "op-1", 7L, "m1", "tc-1",
                0, 0, 0L, "RESERVED", null, null, null, null, null, null);
        when(children.listUnsettledByParent(eq("r1"), eq(0L), eq(100)))
                .thenReturn(List.of(unaccepted));
        doThrow(new RuntimeException("child intent store unavailable"))
                .when(children).cancelUnacceptedIfParentChanged(1L);

        var response = service.cancelRun(
                CancelAgentRunRequest.newBuilder().setUserId("u1").setId("r1").build());

        assertEquals("CANCELED", response.getStatus());
        verify(children).cancelUnacceptedIfParentChanged(1L);
        verify(finalizationService).publishFinalizedEvent("r1", "u1", "CANCELED");
        verify(creditSettlementService).settleAsync("r1", "u1");
    }

    @Test
    void cancelWakesStopWorkerAndRecordsChildCancelIntents() {
        AgentRun running = run(AgentRunStatus.EXECUTING);
        AgentRun canceled = run(AgentRunStatus.CANCELED);
        when(readService.requireWritableRun("r1", "u1")).thenReturn(running);
        when(readService.requireReadableRun("r1", "u1")).thenReturn(canceled);
        CanceledWaitMemberStopWorker stopWorker = mock(CanceledWaitMemberStopWorker.class);
        ChildRunIntentStore children = mock(ChildRunIntentStore.class);
        ReflectionTestUtils.setField(service, "canceledWaitMemberStopWorker", stopWorker);
        ReflectionTestUtils.setField(service, "childRunIntentStore", children);
        ChildRunIntentView unaccepted = new ChildRunIntentView(
                1L, "r1", "r1", "child-unaccepted", "op-1", 7L, "m1", "tc-1",
                0, 0, 0L, "RESERVED", null, null, null, null, null, null);
        ChildRunIntentView accepted = new ChildRunIntentView(
                2L, "r1", "r1", "child-accepted", "op-2", 8L, "m2", "tc-2",
                0, 0, 0L, "ACCEPTED", "EXECUTING", null, OffsetDateTime.now(), null, null, null);
        when(children.listUnsettledByParent(eq("r1"), eq(0L), eq(100)))
                .thenReturn(List.of(unaccepted, accepted));
        when(children.listUnsettledByParent(eq("r1"), eq(2L), eq(100)))
                .thenReturn(List.of());

        var response = service.cancelRun(
                CancelAgentRunRequest.newBuilder().setUserId("u1").setId("r1").build());

        assertEquals("CANCELED", response.getStatus());
        verify(stopWorker).runBatch();
        verify(children).cancelUnacceptedIfParentChanged(1L);
        verify(children).requestCancellation("child-accepted");
        verify(children, never()).requestCancellation("child-unaccepted");
    }

    @Test
    void childCancelIntentsRunInsideAShortTransaction() {
        AgentRun running = run(AgentRunStatus.EXECUTING);
        AgentRun canceled = run(AgentRunStatus.CANCELED);
        when(readService.requireWritableRun("r1", "u1")).thenReturn(running);
        when(readService.requireReadableRun("r1", "u1")).thenReturn(canceled);
        PlatformTransactionManager tm = mock(PlatformTransactionManager.class);
        when(tm.getTransaction(any())).thenAnswer(i -> new SimpleTransactionStatus());
        ChildRunIntentStore children = mock(ChildRunIntentStore.class);
        ReflectionTestUtils.setField(service, "transactionManager", tm);
        ReflectionTestUtils.setField(service, "childRunIntentStore", children);
        ChildRunIntentView unaccepted = new ChildRunIntentView(
                1L, "r1", "r1", "child-unaccepted", "op-1", 7L, "m1", "tc-1",
                0, 0, 0L, "RESERVED", null, null, null, null, null, null);
        ChildRunIntentView accepted = new ChildRunIntentView(
                2L, "r1", "r1", "child-accepted", "op-2", 8L, "m2", "tc-2",
                0, 0, 0L, "ACCEPTED", "EXECUTING", null, OffsetDateTime.now(), null, null, null);
        when(children.listUnsettledByParent(eq("r1"), eq(0L), eq(100)))
                .thenReturn(List.of(unaccepted, accepted));
        when(children.listUnsettledByParent(eq("r1"), eq(2L), eq(100)))
                .thenReturn(List.of());

        service.cancelRun(CancelAgentRunRequest.newBuilder().setUserId("u1").setId("r1").build());

        verify(tm, times(2)).getTransaction(any());
        verify(tm, times(2)).commit(any());
        verify(children).cancelUnacceptedIfParentChanged(1L);
        verify(children).requestCancellation("child-accepted");
    }

    private AgentRun run(AgentRunStatus status) {
        AgentRun run = new AgentRun();
        run.setId("r1");
        run.setUserId("u1");
        run.setDeploymentId("stable");
        run.setDeploymentGenerationId(GENERATION);
        run.setStatus(status);
        run.setSnapshotJson("{}");
        return run;
    }

    private ResumeAgentRunRequest resumeRequest() {
        return ResumeAgentRunRequest.newBuilder()
                .setUserId("u1")
                .setId("r1")
                .setDeploymentId("stable")
                .setDeploymentGenerationId(GENERATION)
                .build();
    }
}
