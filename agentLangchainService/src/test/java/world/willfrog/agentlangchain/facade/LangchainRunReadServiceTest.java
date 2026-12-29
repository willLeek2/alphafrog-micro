package world.willfrog.agentlangchain.facade;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.InOrder;
import org.springframework.beans.factory.ObjectProvider;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.agent.platform.entity.AgentRunEvent;
import world.willfrog.agent.platform.event.AgentRunFinalizationService;
import world.willfrog.agent.platform.mapper.AgentRunMapper;
import world.willfrog.agent.platform.model.AgentRunStatus;
import world.willfrog.agent.platform.service.AgentArtifactService;
import world.willfrog.agent.platform.service.AgentCreditService;
import world.willfrog.agent.platform.service.AgentRunEventService;
import world.willfrog.agent.platform.service.AgentMessageService;
import world.willfrog.agent.platform.service.AgentModelCatalogService;
import world.willfrog.agent.platform.service.AgentRunObservabilityService;
import world.willfrog.agent.platform.service.AgentRunCostService;
import world.willfrog.agent.platform.service.AgentRunCreditQueryService;
import world.willfrog.agent.platform.service.AgentRunCreditSettlementService;
import world.willfrog.agent.platform.service.AgentRunStateStore;
import world.willfrog.agent.platform.service.SnapshotPartService;
import world.willfrog.agent.platform.capability.UserCapabilities;
import world.willfrog.agent.platform.capability.UserCapabilityResolver;
import world.willfrog.alphafrogmicro.common.pojo.user.User;
import world.willfrog.agentlangchain.control.dualpool.TerminalResidueCloser;
import world.willfrog.agentlangchain.tools.LangchainToolCatalogService;
import world.willfrog.alphafrogmicro.common.dao.user.UserDao;
import world.willfrog.agent.platform.dataanalysis.DataAnalysisObservabilityContractFixtures;
import world.willfrog.agent.platform.dataanalysis.DataAnalysisObservabilityQuery;
import world.willfrog.agent.platform.dataanalysis.DataAnalysisObservabilityReadMode;
import world.willfrog.agent.platform.dataanalysis.DataAnalysisObservabilitySnapshot;
import world.willfrog.alphafrogmicro.agent.idl.AgentArtifactMessage;
import world.willfrog.alphafrogmicro.agent.idl.AgentRunMetricsItem;
import world.willfrog.alphafrogmicro.agent.idl.BatchGetRunMetricsRequest;
import world.willfrog.alphafrogmicro.agent.idl.GetAgentDiagnosticReadCapabilitiesRequest;
import world.willfrog.alphafrogmicro.agent.idl.GetAgentRunCostRequest;
import world.willfrog.alphafrogmicro.agent.idl.GetAgentSnapshotPartsRequest;
import world.willfrog.agent.platform.service.SnapshotPartsMeta;
import world.willfrog.alphafrogmicro.agent.idl.GetAgentRunRequest;
import world.willfrog.alphafrogmicro.agent.idl.GetAgentRunResultRequest;
import world.willfrog.alphafrogmicro.agent.idl.GetAgentRunStatusRequest;
import world.willfrog.alphafrogmicro.agent.idl.ListAgentMessagesRequest;
import world.willfrog.alphafrogmicro.agent.idl.ListAgentRunEventsRequest;
import world.willfrog.alphafrogmicro.agent.idl.AgentToolMessage;
import world.willfrog.alphafrogmicro.agent.idl.ListAgentModelsRequest;
import world.willfrog.alphafrogmicro.agent.idl.ListAgentRunsRequest;
import world.willfrog.alphafrogmicro.agent.idl.ListAgentToolsRequest;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class LangchainRunReadServiceTest {

    private final AgentRunMapper runMapper = mock(AgentRunMapper.class);
    private final AgentRunEventService eventService = mock(AgentRunEventService.class);
    private final AgentRunStateStore stateStore = mock(AgentRunStateStore.class);
    private final AgentRunObservabilityService observabilityService = mock(AgentRunObservabilityService.class);
    private final AgentCreditService creditService = mock(AgentCreditService.class);
    private final AgentRunCostService runCostService = mock(AgentRunCostService.class);
    private final AgentRunCreditQueryService runCreditQueryService = mock(AgentRunCreditQueryService.class);
    private final AgentRunCreditSettlementService creditSettlementService = mock(AgentRunCreditSettlementService.class);
    private final AgentModelCatalogService modelCatalogService = mock(AgentModelCatalogService.class);
    private final AgentMessageService messageService = mock(AgentMessageService.class);
    private final SnapshotPartService snapshotPartService = mock(SnapshotPartService.class);
    private final LangchainToolCatalogService toolCatalogService = mock(LangchainToolCatalogService.class);
    private final AgentArtifactService artifactService = mock(AgentArtifactService.class);
    private final DataAnalysisObservabilityQuery dataAnalysisQuery = mock(DataAnalysisObservabilityQuery.class);
    private final DataAnalysisReadResponseSerializer dataAnalysisSerializer = new DataAnalysisReadResponseSerializer(new ObjectMapper());
    private final AgentRunFinalizationService finalizationService = mock(AgentRunFinalizationService.class);
    private final UserDao userDao = mock(UserDao.class);
    private final UserCapabilityResolver userCapabilityResolver = mock(UserCapabilityResolver.class);

    private final LangchainRunReadService service = new LangchainRunReadService(
            runMapper,
            eventService,
            stateStore,
            observabilityService,
            creditService,
            runCostService,
            runCreditQueryService,
            creditSettlementService,
            modelCatalogService,
            messageService,
            snapshotPartService,
            toolCatalogService,
            artifactService,
            new ObjectMapper(),
            dataAnalysisQuery,
            dataAnalysisSerializer,
            finalizationService,
            userDao,
            userCapabilityResolver,
            mock(world.willfrog.agent.platform.mapper.AgentRunLlmCallCostMapper.class),
            mock(world.willfrog.agent.platform.mapper.AgentRunEventMapper.class),
            mock(world.willfrog.agent.platform.experiment.AgentExperimentClient.class,
                    org.mockito.Mockito.withSettings().mockMaker("mock-maker-inline")));

    @BeforeEach
    void stubDataAnalysisQuery() {
        when(dataAnalysisQuery.findByRunId(anyString(), any())).thenReturn(Optional.empty());
    }

    @Test
    void getRunAllowsExistingUserScopedRun() {
        AgentRun run = run("{\"run_provider\":\"legacy\"}");
        when(runMapper.findByIdAndUser("r1", "u1")).thenReturn(run);

        var message = service.getRun(GetAgentRunRequest.newBuilder()
                .setUserId("u1")
                .setId("r1")
                .build());

        assertEquals("r1", message.getId());
    }

    @Test
    void diagnosticReadCapabilitiesAreAdminOnlyAndNeverTouchRunStorage() {
        var capabilities = service.getDiagnosticReadCapabilities(
                GetAgentDiagnosticReadCapabilitiesRequest.newBuilder()
                        .setUserId("admin-user")
                        .setIsAdmin(true)
                        .build());

        assertTrue(capabilities.getAdminCrossUserRead());
        assertTrue(capabilities.getNoTouchRunLifecycle());
        assertTrue(capabilities.getArtifactSkipLazyRegistration());
        assertThrows(IllegalArgumentException.class, () -> service.getDiagnosticReadCapabilities(
                GetAgentDiagnosticReadCapabilitiesRequest.newBuilder()
                        .setUserId("ordinary-user")
                        .setIsAdmin(false)
                        .build()));
        verifyNoInteractions(runMapper, eventService, stateStore, artifactService);
    }

    @Test
    void adminReadEndpointsUseRunIdLookupAcrossUserOwnership() {
        AgentRun run = run("{\"run_provider\":\"langchain\"}");
        when(runMapper.findById("r1")).thenReturn(run);
        when(eventService.shouldMarkExpired(run)).thenReturn(true);
        when(eventService.listByRunIdAfterSeqFromDatabase("r1", 0, 201)).thenReturn(List.of());
        when(stateStore.loadPlan("r1")).thenReturn(Optional.empty());
        when(eventService.listByRunIdFromDatabase("r1")).thenReturn(List.of());
        when(observabilityService.loadObservabilitySummaryJson(eq("r1"), any())).thenReturn("{}");
        when(messageService.listMessagesWithPagination("r1", 50, 0)).thenReturn(List.of());

        service.getRun(GetAgentRunRequest.newBuilder()
                .setUserId("admin-user").setId("r1").setIsAdmin(true).build());
        service.listEvents(ListAgentRunEventsRequest.newBuilder()
                .setUserId("admin-user").setId("r1").setIsAdmin(true).build());
        service.getStatus(GetAgentRunStatusRequest.newBuilder()
                .setUserId("admin-user").setId("r1").setIsAdmin(true).build());
        service.listMessages(ListAgentMessagesRequest.newBuilder()
                .setUserId("admin-user").setRunId("r1").setIncludeInitial(true).setIsAdmin(true).build());

        verify(runMapper, times(4)).findById("r1");
        verify(runMapper, never()).findByIdAndUser("r1", "admin-user");
        verify(eventService, never()).shouldMarkExpired(run);
        verify(runMapper, never()).updateStatus(anyString(), anyString(), any(), any());
        verify(eventService, never()).append(eq("r1"), eq("u1"), eq("RUN_EXPIRED"), anyMap());
        verify(eventService).listByRunIdAfterSeqFromDatabase("r1", 0, 201);
        verify(eventService).listByRunIdFromDatabase("r1");
        verify(eventService, never()).findLatestByRunIdFromDatabase(anyString());
        verify(eventService, never()).findMaxSeqFromDatabase(anyString());
        verify(eventService, never()).listByRunIdAfterSeq(anyString(), anyInt(), anyInt());
        verify(eventService, never()).findLatestByRunId(anyString());
        verify(eventService, never()).listByRunId(anyString());
        verify(eventService, never()).findMaxSeq(anyString());
    }

    @Test
    void adminLatestEventsUseDatabaseWithoutTouchingRedisProjection() {
        AgentRun run = run("{\"run_provider\":\"langchain\"}");
        when(runMapper.findById("r1")).thenReturn(run);
        when(eventService.listLatestByRunIdFromDatabase("r1", 10))
                .thenReturn(List.of(event(9, "TOOL_CALL_STARTED"), event(10, "TOOL_CALL_FINISHED")));

        var response = service.listEvents(ListAgentRunEventsRequest.newBuilder()
                .setUserId("admin-user")
                .setId("r1")
                .setLimit(10)
                .setLatest(true)
                .setIsAdmin(true)
                .build());

        assertEquals(2, response.getItemsCount());
        assertEquals(10, response.getNextAfterSeq());
        verify(eventService).listLatestByRunIdFromDatabase("r1", 10);
        verify(eventService, never()).listLatestByRunId(anyString(), anyInt());
    }

    @Test
    void nonAdminReadEndpointsCannotBypassRunOwnership() {
        assertThrows(IllegalArgumentException.class, () -> service.getRun(GetAgentRunRequest.newBuilder()
                .setUserId("other-user").setId("r1").build()));
        assertThrows(IllegalArgumentException.class, () -> service.listEvents(ListAgentRunEventsRequest.newBuilder()
                .setUserId("other-user").setId("r1").build()));
        assertThrows(IllegalArgumentException.class, () -> service.getStatus(GetAgentRunStatusRequest.newBuilder()
                .setUserId("other-user").setId("r1").build()));
        assertThrows(IllegalArgumentException.class, () -> service.listMessages(ListAgentMessagesRequest.newBuilder()
                .setUserId("other-user").setRunId("r1").setIncludeInitial(true).build()));

        verify(runMapper, times(4)).findByIdAndUser("r1", "other-user");
        verify(runMapper, never()).findById("r1");
    }

    @Test
    void getRunPublishesExpiredOnlyAfterTerminalStateIsPersisted() {
        AgentRun active = run("{\"run_provider\":\"langchain\"}");
        active.setStatus(AgentRunStatus.CANCELED);
        AgentRun expired = run("{\"run_provider\":\"langchain\"}");
        expired.setStatus(AgentRunStatus.EXPIRED);
        when(runMapper.findByIdAndUser("r1", "u1")).thenReturn(active, expired);
        when(eventService.shouldMarkExpired(active)).thenReturn(true);
        when(runMapper.updateStatus("r1", "u1", AgentRunStatus.CANCELED, AgentRunStatus.EXPIRED)).thenReturn(1);

        var message = service.getRun(GetAgentRunRequest.newBuilder()
                .setUserId("u1")
                .setId("r1")
                .build());

        assertEquals("EXPIRED", message.getStatus());
        InOrder order = inOrder(runMapper, eventService, stateStore, finalizationService);
        order.verify(runMapper).updateStatus("r1", "u1", AgentRunStatus.CANCELED, AgentRunStatus.EXPIRED);
        order.verify(eventService).append(eq("r1"), eq("u1"), eq("RUN_EXPIRED"), anyMap());
        order.verify(stateStore).markRunStatus("r1", "EXPIRED");
        order.verify(finalizationService).publishFinalizedEvent("r1", "u1", "EXPIRED");
    }


    @Test
    void getRunPublisherFailureDoesNotRollbackPersistedExpiredState() {
        AgentRun active = run("{\"run_provider\":\"langchain\"}");
        active.setStatus(AgentRunStatus.CANCELED);
        AgentRun expired = run("{\"run_provider\":\"langchain\"}");
        expired.setStatus(AgentRunStatus.EXPIRED);
        when(runMapper.findByIdAndUser("r1", "u1")).thenReturn(active, expired);
        when(eventService.shouldMarkExpired(active)).thenReturn(true);
        when(runMapper.updateStatus("r1", "u1", AgentRunStatus.CANCELED, AgentRunStatus.EXPIRED)).thenReturn(1);
        doThrow(new RuntimeException("listener unavailable"))
                .when(finalizationService).publishFinalizedEvent("r1", "u1", "EXPIRED");

        var message = service.getRun(GetAgentRunRequest.newBuilder()
                .setUserId("u1")
                .setId("r1")
                .build());

        assertEquals("EXPIRED", message.getStatus());
        verify(runMapper).updateStatus("r1", "u1", AgentRunStatus.CANCELED, AgentRunStatus.EXPIRED);
        verify(finalizationService).publishFinalizedEvent("r1", "u1", "EXPIRED");
    }

    @Test
    void getRunExpiredPersistenceMismatchDoesNotPublish() {
        AgentRun active = run("{\"run_provider\":\"langchain\"}");
        active.setStatus(AgentRunStatus.CANCELED);
        when(runMapper.findByIdAndUser("r1", "u1")).thenReturn(active);
        when(eventService.shouldMarkExpired(active)).thenReturn(true);
        when(runMapper.updateStatus("r1", "u1", AgentRunStatus.CANCELED, AgentRunStatus.EXPIRED)).thenReturn(0);

        var message = service.getRun(GetAgentRunRequest.newBuilder()
                .setUserId("u1")
                .setId("r1")
                .build());

        assertEquals("CANCELED", message.getStatus());
        verify(eventService, never()).append(anyString(), anyString(), anyString(), anyMap());
        verify(finalizationService, never()).publishFinalizedEvent(anyString(), anyString(), anyString());
    }

    @Test
    void getRunAlreadyExpiredDoesNotPublishAgain() {
        AgentRun expired = run("{\"run_provider\":\"langchain\"}");
        expired.setStatus(AgentRunStatus.EXPIRED);
        when(runMapper.findByIdAndUser("r1", "u1")).thenReturn(expired);
        when(eventService.shouldMarkExpired(expired)).thenReturn(false);

        var message = service.getRun(GetAgentRunRequest.newBuilder()
                .setUserId("u1")
                .setId("r1")
                .build());

        assertEquals("EXPIRED", message.getStatus());
        verify(finalizationService, never()).publishFinalizedEvent(anyString(), anyString(), anyString());
    }

    @Test
    void listEventsPaginatesLikeLegacy() {
        AgentRun run = run("{\"run_provider\":\"langchain\"}");
        when(runMapper.findByIdAndUser("r1", "u1")).thenReturn(run);
        AgentRunEvent event1 = event(3, "PLAN_READY");
        AgentRunEvent event2 = event(4, "TODO_STARTED");
        when(eventService.listByRunIdAfterSeq("r1", 2, 2)).thenReturn(List.of(event1, event2));

        var response = service.listEvents(ListAgentRunEventsRequest.newBuilder()
                .setUserId("u1")
                .setId("r1")
                .setAfterSeq(2)
                .setLimit(1)
                .build());

        assertEquals(1, response.getItemsCount());
        assertEquals("PLAN_READY", response.getItems(0).getEventType());
        assertEquals(3, response.getNextAfterSeq());
        assertTrue(response.getHasMore());
    }

    @Test
    void listEventsLatestReturnsRecentEventsWithoutHasMore() {
        AgentRun run = run("{\"run_provider\":\"langchain\"}");
        when(runMapper.findByIdAndUser("r1", "u1")).thenReturn(run);
        AgentRunEvent event9 = event(9, "TOOL_CALL_STARTED");
        AgentRunEvent event10 = event(10, "TOOL_CALL_FINISHED");
        when(eventService.listLatestByRunId("r1", 10)).thenReturn(List.of(event9, event10));

        var response = service.listEvents(ListAgentRunEventsRequest.newBuilder()
                .setUserId("u1")
                .setId("r1")
                .setLimit(10)
                .setLatest(true)
                .build());

        assertEquals(2, response.getItemsCount());
        assertEquals(9, response.getItems(0).getSeq());
        assertEquals(10, response.getNextAfterSeq());
        assertFalse(response.getHasMore());
    }

    @Test
    void getResultExtractsAnswerAndCredits() {
        AgentRun run = run("{\"run_provider\":\"langchain\"}");
        run.setSnapshotJson("{\"answer_markdown\":\"done\"}");
        when(runMapper.findByIdAndUser("r1", "u1")).thenReturn(run);
        when(observabilityService.loadObservabilityJson("r1", run.getSnapshotJson())).thenReturn("{\"summary\":{}}");
        when(eventService.listByRunId("r1")).thenReturn(List.of());
        when(creditService.calculateRunTotalCredits(eq(run), anyList(), eq("{\"summary\":{}}"))).thenReturn(7);

        var result = service.getResult(GetAgentRunResultRequest.newBuilder()
                .setUserId("u1")
                .setId("r1")
                .build());

        assertEquals("done", result.getAnswerMarkdown());
        assertEquals(7, result.getTotalCreditsConsumed());
    }

    @Test
    void getStatusReturnsLightweightObservabilitySummaryOnly() {
        AgentRun run = run("{\"run_provider\":\"langchain\"}");
        run.setPlanJson("{\"items\":[]}");
        when(runMapper.findByIdAndUser("r1", "u1")).thenReturn(run);
        when(stateStore.loadPlan("r1")).thenReturn(java.util.Optional.empty());
        when(stateStore.buildProgressJson("r1", run.getPlanJson())).thenReturn("{\"progress\":true}");
        when(observabilityService.loadObservabilitySummaryJson("r1", run.getSnapshotJson())).thenReturn("{\"summary\":true}");
        when(observabilityService.isFullObservabilityAvailable("r1", run.getSnapshotJson())).thenReturn(true);
        when(eventService.listByRunIdFromDatabase("r1")).thenReturn(List.of());

        var status = service.getStatus(GetAgentRunStatusRequest.newBuilder()
                .setUserId("u1")
                .setId("r1")
                .build());

        assertEquals("", status.getObservabilityJson());
        assertEquals("{\"summary\":true}", status.getObservabilitySummaryJson());
        assertTrue(status.getObservabilityFullAvailable());
        verify(observabilityService, never()).loadObservabilityJson(anyString(), any());
        verify(runMapper, never()).updateStatus(anyString(), anyString(), any(), any());
        verify(eventService, never()).append(anyString(), anyString(), anyString(), anyMap());
    }

    @Test
    void getRunCostProjectsAndPersistsFromFullObservability() {
        AgentRun run = run("{\"run_provider\":\"langchain\"}");
        when(runMapper.findByIdAndUser("r1", "u1")).thenReturn(run);
        when(observabilityService.loadObservabilityJson("r1", run.getSnapshotJson())).thenReturn("{\"diagnostics\":{}}");
        var cost = world.willfrog.alphafrogmicro.agent.idl.AgentRunCostMessage.newBuilder()
                .setId("r1")
                .setTotalCost(0.012)
                .setHasTotalCost(true)
                .setPersisted(true)
                .build();
        when(runCostService.buildAndPersist(run, "{\"diagnostics\":{}}", false)).thenReturn(cost);

        var response = service.getRunCost(world.willfrog.alphafrogmicro.agent.idl.GetAgentRunCostRequest.newBuilder()
                .setUserId("u1")
                .setId("r1")
                .build());

        assertEquals(0.012, response.getTotalCost());
        assertTrue(response.getPersisted());
        verify(runCostService).buildAndPersist(run, "{\"diagnostics\":{}}", false);
    }

    @Test
    void getRunCostAdminReadsCrossAccountWithoutPersisting() {
        AgentRun run = run("{\"run_provider\":\"langchain\"}");
        run.setUserId("owner");
        run.setId("foreign");
        when(runMapper.findById("foreign")).thenReturn(run);
        when(observabilityService.loadObservabilityJson("foreign", run.getSnapshotJson()))
                .thenReturn("{\"diagnostics\":{}}");
        var cost = world.willfrog.alphafrogmicro.agent.idl.AgentRunCostMessage.newBuilder()
                .setId("foreign")
                .setTotalCost(0.5)
                .setHasTotalCost(true)
                .setPersisted(false)
                .build();
        when(runCostService.buildAndPersist(run, "{\"diagnostics\":{}}", true)).thenReturn(cost);

        var response = service.getRunCost(GetAgentRunCostRequest.newBuilder()
                .setUserId("admin-user")
                .setId("foreign")
                .setIsAdmin(true)
                .build());

        assertEquals(0.5, response.getTotalCost());
        assertFalse(response.getPersisted());
        verify(runMapper).findById("foreign");
        verify(runMapper, never()).findByIdAndUser("foreign", "admin-user");
        verify(runCostService).buildAndPersist(run, "{\"diagnostics\":{}}", true);
    }

    @Test
    void getSnapshotPartsMetaAdminReadsCrossAccountWithoutOwnerScope() {
        AgentRun run = run("{\"run_provider\":\"langchain\"}");
        run.setUserId("owner");
        run.setId("foreign");
        when(runMapper.findById("foreign")).thenReturn(run);
        when(snapshotPartService.getOrBuildMeta("foreign", run.getSnapshotJson(), 0))
                .thenReturn(SnapshotPartsMeta.builder()
                        .runId("foreign")
                        .partSize(8)
                        .totalParts(1)
                        .uncompressedSize(8)
                        .compressedSize(8)
                        .compression("identity")
                        .checksum("abc")
                        .build());

        var response = service.getSnapshotPartsMeta(GetAgentSnapshotPartsRequest.newBuilder()
                .setUserId("admin-user")
                .setId("foreign")
                .setIsAdmin(true)
                .build());

        assertTrue(response.getSuccess());
        assertEquals("foreign", response.getRunId());
        verify(runMapper).findById("foreign");
        verify(runMapper, never()).findByIdAndUser("foreign", "admin-user");
    }

    @Test
    void batchGetRunMetricsMarksMissingAndForeignIdsNotFoundAndKeepsReadableItems() {
        AgentRun own = run("{\"run_provider\":\"langchain\"}");
        own.setStartedAt(OffsetDateTime.parse("2026-12-01T01:00:00Z"));
        own.setCompletedAt(OffsetDateTime.parse("2026-12-01T01:05:00Z"));
        when(runMapper.findByIdAndUser("r1", "u1")).thenReturn(own);
        when(runMapper.findByIdAndUser("missing", "u1")).thenReturn(null);
        when(runMapper.findByIdAndUser("foreign", "u1")).thenReturn(null);
        when(observabilityService.loadObservabilityJson("r1", own.getSnapshotJson())).thenReturn("{\"diagnostics\":{}}");
        when(runCostService.buildAndPersist(own, "{\"diagnostics\":{}}", false)).thenReturn(
                world.willfrog.alphafrogmicro.agent.idl.AgentRunCostMessage.newBuilder()
                        .setId("r1")
                        .setTotalCost(0.25)
                        .setHasTotalCost(true)
                        .build());

        var response = service.batchGetRunMetrics(BatchGetRunMetricsRequest.newBuilder()
                .setUserId("u1")
                .addIds("r1")
                .addIds("missing")
                .addIds("foreign")
                .build());

        assertEquals(3, response.getItemsCount());
        AgentRunMetricsItem ownItem = response.getItems(0);
        assertEquals("r1", ownItem.getId());
        assertTrue(ownItem.getFound());
        assertEquals("COMPLETED", ownItem.getStatus());
        assertEquals(own.getStartedAt().toString(), ownItem.getStartedAt());
        assertEquals(own.getCompletedAt().toString(), ownItem.getCompletedAt());
        assertTrue(ownItem.getHasTotalCost());
        assertEquals(0.25, ownItem.getTotalCost());
        assertFalse(response.getItems(1).getFound());
        assertEquals("missing", response.getItems(1).getId());
        assertFalse(response.getItems(2).getFound());
        assertEquals("foreign", response.getItems(2).getId());
        verify(runMapper, never()).findById(anyString());
    }

    @Test
    void batchGetRunMetricsAdminCanReadOtherUsersRun() {
        AgentRun foreign = run("{\"run_provider\":\"langchain\"}");
        foreign.setUserId("owner");
        foreign.setId("foreign");
        when(runMapper.findById("foreign")).thenReturn(foreign);
        when(observabilityService.loadObservabilityJson("foreign", foreign.getSnapshotJson()))
                .thenReturn("{\"diagnostics\":{}}");
        when(runCostService.buildAndPersist(foreign, "{\"diagnostics\":{}}", true)).thenReturn(
                world.willfrog.alphafrogmicro.agent.idl.AgentRunCostMessage.newBuilder()
                        .setId("foreign")
                        .setTotalCost(1.5)
                        .setHasTotalCost(true)
                        .build());

        var response = service.batchGetRunMetrics(BatchGetRunMetricsRequest.newBuilder()
                .setUserId("admin-user")
                .addIds("foreign")
                .setIsAdmin(true)
                .build());

        assertEquals(1, response.getItemsCount());
        assertTrue(response.getItems(0).getFound());
        assertEquals("foreign", response.getItems(0).getId());
        assertEquals(1.5, response.getItems(0).getTotalCost());
        verify(runMapper).findById("foreign");
        verify(runMapper, never()).findByIdAndUser("foreign", "admin-user");
        verify(eventService, never()).shouldMarkExpired(foreign);
    }

    @Test
    void batchGetRunMetricsContentMatchesGetRunAndGetRunCost() {
        AgentRun own = run("{\"run_provider\":\"langchain\"}");
        own.setStartedAt(OffsetDateTime.parse("2026-12-02T08:00:00Z"));
        own.setCompletedAt(OffsetDateTime.parse("2026-12-02T08:10:00Z"));
        when(runMapper.findByIdAndUser("r1", "u1")).thenReturn(own);
        when(observabilityService.loadObservabilityJson("r1", own.getSnapshotJson())).thenReturn("{\"diagnostics\":{}}");
        when(runCostService.buildAndPersist(own, "{\"diagnostics\":{}}", false)).thenReturn(
                world.willfrog.alphafrogmicro.agent.idl.AgentRunCostMessage.newBuilder()
                        .setId("r1")
                        .setTotalCost(0.012)
                        .setHasTotalCost(true)
                        .build());

        var runMessage = service.getRun(GetAgentRunRequest.newBuilder()
                .setUserId("u1")
                .setId("r1")
                .build());
        var costMessage = service.getRunCost(GetAgentRunCostRequest.newBuilder()
                .setUserId("u1")
                .setId("r1")
                .build());
        var batch = service.batchGetRunMetrics(BatchGetRunMetricsRequest.newBuilder()
                .setUserId("u1")
                .addIds("r1")
                .build());

        AgentRunMetricsItem item = batch.getItems(0);
        assertTrue(item.getFound());
        assertEquals(runMessage.getStatus(), item.getStatus());
        assertEquals(runMessage.getStartedAt(), item.getStartedAt());
        assertEquals(runMessage.getCompletedAt(), item.getCompletedAt());
        assertEquals(costMessage.getHasTotalCost(), item.getHasTotalCost());
        assertEquals(costMessage.getTotalCost(), item.getTotalCost());
    }

    @Test
    void batchGetRunMetricsRequiresUserId() {
        assertThrows(IllegalArgumentException.class, () -> service.batchGetRunMetrics(
                BatchGetRunMetricsRequest.newBuilder().addIds("r1").build()));
        verifyNoInteractions(runMapper);
    }

    @Test
    void statusMergesDataAnalysisSummaryOnly() {
        AgentRun run = run("{\"run_provider\":\"legacy\"}");
        when(runMapper.findByIdAndUser("r1", "u1")).thenReturn(run);
        when(stateStore.loadPlan("r1")).thenReturn(Optional.empty());
        when(observabilityService.loadObservabilitySummaryJson(eq("r1"), any()))
                .thenReturn("{\"existing\":true}");
        when(eventService.listByRunIdFromDatabase("r1")).thenReturn(List.of(event(1, "EXECUTION_STARTED")));
        DataAnalysisObservabilitySnapshot snapshot = DataAnalysisObservabilityContractFixtures.canonicalV1();
        when(dataAnalysisQuery.findSummaryByRunId(
                "r1", DataAnalysisObservabilityReadMode.TERMINAL_DB_ONLY))
                .thenReturn(Optional.of(snapshot.summary()));

        var status = service.getStatus(GetAgentRunStatusRequest.newBuilder()
                .setUserId("u1").setId("r1").build());

        String obsJson = status.getObservabilitySummaryJson();
        assertTrue(obsJson.contains("data_analysis_observability"));
        assertTrue(obsJson.contains("\"summary\""));
        assertTrue(!obsJson.contains("\"calls\""));
        assertTrue(obsJson.contains("\"existing\":true"));
        verify(dataAnalysisQuery).findSummaryByRunId(
                "r1", DataAnalysisObservabilityReadMode.TERMINAL_DB_ONLY);
        verify(dataAnalysisQuery, never()).findByRunId(anyString(), any());
    }

    @Test
    void resultMergesDataAnalysisFullSnapshot() {
        AgentRun run = run("{\"run_provider\":\"legacy\"}");
        when(runMapper.findByIdAndUser("r1", "u1")).thenReturn(run);
        when(observabilityService.loadObservabilityJson(eq("r1"), any()))
                .thenReturn("{\"existing\":true}");
        when(eventService.listByRunId("r1")).thenReturn(List.of());
        DataAnalysisObservabilitySnapshot snapshot = DataAnalysisObservabilityContractFixtures.canonicalV1();
        when(dataAnalysisQuery.findByRunId(
                "r1", DataAnalysisObservabilityReadMode.TERMINAL_DB_ONLY))
                .thenReturn(Optional.of(snapshot));

        var result = service.getResult(GetAgentRunResultRequest.newBuilder()
                .setUserId("u1").setId("r1").build());

        String obsJson = result.getObservabilityJson();
        assertTrue(obsJson.contains("data_analysis_observability"));
        assertTrue(obsJson.contains("\"summary\""));
        assertTrue(obsJson.contains("\"calls\""));
        assertTrue(obsJson.contains("\"call-a\""));
        assertTrue(obsJson.contains("\"existing\":true"));
    }

    @Test
    void dataAnalysisQueryEmptyPreservesExistingJson() {
        AgentRun run = run("{\"run_provider\":\"legacy\"}");
        when(runMapper.findByIdAndUser("r1", "u1")).thenReturn(run);
        when(stateStore.loadPlan("r1")).thenReturn(Optional.empty());
        when(observabilityService.loadObservabilitySummaryJson(eq("r1"), any()))
                .thenReturn("{\"existing\":true}");
        when(eventService.listByRunIdFromDatabase("r1")).thenReturn(List.of(event(1, "EXECUTION_STARTED")));

        var status = service.getStatus(GetAgentRunStatusRequest.newBuilder()
                .setUserId("u1").setId("r1").build());

        String obsJson = status.getObservabilitySummaryJson();
        assertTrue(obsJson.contains("\"existing\":true"));
        assertTrue(!obsJson.contains("data_analysis_observability"));
    }

    @Test
    void queryExceptionPreservesExistingJson() {
        AgentRun run = run("{\"run_provider\":\"legacy\"}");
        when(runMapper.findByIdAndUser("r1", "u1")).thenReturn(run);
        when(stateStore.loadPlan("r1")).thenReturn(Optional.empty());
        when(observabilityService.loadObservabilitySummaryJson(eq("r1"), any()))
                .thenReturn("{\"existing\":true}");
        when(eventService.listByRunIdFromDatabase("r1")).thenReturn(List.of(event(1, "EXECUTION_STARTED")));
        when(dataAnalysisQuery.findSummaryByRunId(
                "r1", DataAnalysisObservabilityReadMode.TERMINAL_DB_ONLY))
                .thenThrow(new RuntimeException("模拟查询失败"));

        var status = service.getStatus(GetAgentRunStatusRequest.newBuilder()
                .setUserId("u1").setId("r1").build());

        String obsJson = status.getObservabilitySummaryJson();
        assertEquals("{\"existing\":true}", obsJson);
    }

    @Test
    void invalidExistingJsonPreservedAsIs() {
        AgentRun run = run("{\"run_provider\":\"legacy\"}");
        when(runMapper.findByIdAndUser("r1", "u1")).thenReturn(run);
        when(stateStore.loadPlan("r1")).thenReturn(Optional.empty());
        // 非法 JSON（非对象）
        when(observabilityService.loadObservabilitySummaryJson(eq("r1"), any()))
                .thenReturn("\"not-an-object\"");
        when(eventService.listByRunIdFromDatabase("r1")).thenReturn(List.of(event(1, "EXECUTION_STARTED")));
        DataAnalysisObservabilitySnapshot snapshot = DataAnalysisObservabilityContractFixtures.canonicalV1();
        when(dataAnalysisQuery.findSummaryByRunId(
                "r1", DataAnalysisObservabilityReadMode.TERMINAL_DB_ONLY))
                .thenReturn(Optional.of(snapshot.summary()));

        var status = service.getStatus(GetAgentRunStatusRequest.newBuilder()
                .setUserId("u1").setId("r1").build());

        String obsJson = status.getObservabilitySummaryJson();
        assertEquals("\"not-an-object\"", obsJson);
    }

    @Test
    void emptyObjectJsonWithWhitespaceMergesCorrectly() {
        AgentRun run = run("{\"run_provider\":\"legacy\"}");
        when(runMapper.findByIdAndUser("r1", "u1")).thenReturn(run);
        when(stateStore.loadPlan("r1")).thenReturn(Optional.empty());
        // 合法空对象带空白，必须以 isObject() 接受
        when(observabilityService.loadObservabilitySummaryJson(eq("r1"), any()))
                .thenReturn("{ }");
        when(eventService.listByRunIdFromDatabase("r1")).thenReturn(List.of(event(1, "EXECUTION_STARTED")));
        var snapshot = DataAnalysisObservabilityContractFixtures.canonicalV1();
        when(dataAnalysisQuery.findSummaryByRunId(
                "r1", DataAnalysisObservabilityReadMode.TERMINAL_DB_ONLY))
                .thenReturn(Optional.of(snapshot.summary()));

        var status = service.getStatus(GetAgentRunStatusRequest.newBuilder()
                .setUserId("u1").setId("r1").build());

        String obsJson = status.getObservabilitySummaryJson();
        assertTrue(obsJson.contains("data_analysis_observability"));
    }

    @Test
    void runningStatusUsesCacheFirstSummaryModeAndNeverLoadsFullSnapshot() {
        AgentRun run = run("{\"run_provider\":\"legacy\"}");
        run.setStatus(AgentRunStatus.EXECUTING);
        when(runMapper.findByIdAndUser("r1", "u1")).thenReturn(run);
        when(stateStore.loadPlan("r1")).thenReturn(Optional.empty());
        when(observabilityService.loadObservabilitySummaryJson(eq("r1"), any())).thenReturn("{}");
        when(eventService.listByRunIdFromDatabase("r1")).thenReturn(List.of());
        DataAnalysisObservabilitySnapshot snapshot = DataAnalysisObservabilityContractFixtures.canonicalV1();
        when(dataAnalysisQuery.findSummaryByRunId(
                "r1", DataAnalysisObservabilityReadMode.RUNNING_CACHE_FIRST))
                .thenReturn(Optional.of(snapshot.summary()));

        service.getStatus(GetAgentRunStatusRequest.newBuilder()
                .setUserId("u1").setId("r1").build());

        verify(dataAnalysisQuery).findSummaryByRunId(
                "r1", DataAnalysisObservabilityReadMode.RUNNING_CACHE_FIRST);
        verify(dataAnalysisQuery, never()).findByRunId(anyString(), any());
    }

    @Test
    void adminRunningStatusUsesNoTouchDataAnalysisMode() {
        AgentRun run = run("{\"run_provider\":\"legacy\"}");
        run.setStatus(AgentRunStatus.EXECUTING);
        when(runMapper.findById("r1")).thenReturn(run);
        when(stateStore.loadPlan("r1")).thenReturn(Optional.empty());
        when(observabilityService.loadObservabilitySummaryJson(eq("r1"), any())).thenReturn("{}");
        when(eventService.listByRunIdFromDatabase("r1")).thenReturn(List.of());
        when(dataAnalysisQuery.findSummaryByRunId(
                "r1", DataAnalysisObservabilityReadMode.DIAGNOSTIC_DB_ONLY))
                .thenReturn(Optional.empty());

        service.getStatus(GetAgentRunStatusRequest.newBuilder()
                .setUserId("admin-user").setId("r1").setIsAdmin(true).build());

        verify(dataAnalysisQuery).findSummaryByRunId(
                "r1", DataAnalysisObservabilityReadMode.DIAGNOSTIC_DB_ONLY);
        verify(dataAnalysisQuery, never()).findByRunId(anyString(), any());
        verify(eventService).listByRunIdFromDatabase("r1");
        verify(eventService, never()).findLatestByRunIdFromDatabase(anyString());
        verify(eventService, never()).findMaxSeqFromDatabase(anyString());
        verify(eventService, never()).findLatestByRunId(anyString());
        verify(eventService, never()).listByRunId(anyString());
        verify(eventService, never()).findMaxSeq(anyString());
    }

    @Test
    void adminRunningResultUsesNoTouchDataAnalysisMode() {
        AgentRun run = run("{\"run_provider\":\"legacy\"}");
        run.setStatus(AgentRunStatus.EXECUTING);
        when(runMapper.findById("r1")).thenReturn(run);
        when(observabilityService.loadObservabilityJson(eq("r1"), any())).thenReturn("{}");
        when(eventService.listByRunIdFromDatabase("r1")).thenReturn(List.of());
        when(dataAnalysisQuery.findByRunId(
                "r1", DataAnalysisObservabilityReadMode.DIAGNOSTIC_DB_ONLY))
                .thenReturn(Optional.empty());

        service.getResult(GetAgentRunResultRequest.newBuilder()
                .setUserId("admin-user").setId("r1").setIsAdmin(true).build());

        verify(dataAnalysisQuery).findByRunId(
                "r1", DataAnalysisObservabilityReadMode.DIAGNOSTIC_DB_ONLY);
        verify(eventService).listByRunIdFromDatabase("r1");
        verify(eventService, never()).listByRunId(anyString());
    }

    private AgentRun run(String ext) {
        AgentRun run = new AgentRun();
        run.setId("r1");
        run.setUserId("u1");
        run.setStatus(AgentRunStatus.COMPLETED);
        run.setExt(ext);
        run.setStartedAt(OffsetDateTime.now());
        return run;
    }

    private AgentRunEvent event(int seq, String type) {
        AgentRunEvent event = new AgentRunEvent();
        event.setId((long) seq);
        event.setRunId("r1");
        event.setSeq(seq);
        event.setEventType(type);
        event.setPayloadJson("{}");
        event.setCreatedAt(OffsetDateTime.now());
        return event;
    }

    @Test
    void listRuns_shouldSkipArtifactsWhenGateOff() {
        // 260814 scheduler-03 review fix：generate_artifacts 未开启（ext 缺失）
        // 时 hasArtifacts 恒为 false，且绝不调用 artifactService（不触发惰性注册）。
        AgentRun gated = run(null);
        when(runMapper.listByUser(any(), any(), any(), anyInt(), anyInt()))
                .thenReturn(List.of(gated));
        when(runMapper.countByUser(any(), any(), any())).thenReturn(1);

        var response = service.listRuns(ListAgentRunsRequest.newBuilder()
                .setUserId("u1")
                .build());

        assertEquals(1, response.getItemsCount());
        assertFalse(response.getItems(0).getHasArtifacts());
        verify(artifactService, never()).listArtifacts(any(), anyBoolean());
    }

    @Test
    void listRuns_shouldDeferToArtifactsWhenGateOn() {
        // 开关开启时：空产物 → false；非空产物 → true。
        AgentRun empty = run("{\"generate_artifacts\": true}");
        AgentRun withArtifact = run("{\"generate_artifacts\": true}");
        withArtifact.setId("r2");
        when(runMapper.listByUser(any(), any(), any(), anyInt(), anyInt()))
                .thenReturn(List.of(empty, withArtifact));
        when(runMapper.countByUser(any(), any(), any())).thenReturn(2);
        when(artifactService.listArtifacts(empty, false)).thenReturn(List.of());
        when(artifactService.listArtifacts(withArtifact, false)).thenReturn(List.of(
                AgentArtifactMessage.newBuilder().setArtifactId("a1").build()));

        var response = service.listRuns(ListAgentRunsRequest.newBuilder()
                .setUserId("u1")
                .build());

        assertEquals(2, response.getItemsCount());
        assertFalse(response.getItems(0).getHasArtifacts());
        assertTrue(response.getItems(1).getHasArtifacts());
    }

    @Test
    void listToolsUsesAllowedCatalogNotListAll() {
        User user = new User();
        user.setUserId(99L);
        user.setRoleKey("general_research");
        UserCapabilities caps = UserCapabilities.builder()
                .roleKey("general_research")
                .allowedTools(List.of("searchWeb"))
                .toolCallBudgets(Map.of("searchWeb", 10, "queryMarketDb", 0))
                .build();
        when(userDao.getUserById(99L)).thenReturn(user);
        when(userCapabilityResolver.resolve(user)).thenReturn(caps);
        when(toolCatalogService.listAllowed(caps)).thenReturn(List.of(
                AgentToolMessage.newBuilder().setName("searchWeb").build()));

        var response = service.listTools(ListAgentToolsRequest.newBuilder().setUserId("99").build());

        assertEquals(1, response.getItemsCount());
        assertEquals("searchWeb", response.getItems(0).getName());
        verify(toolCatalogService).listAllowed(caps);
        verify(toolCatalogService, never()).listAll();
    }

    @Test
    void listModelsClearsValidProvidersAndHidesAdvancedWhenCustomProviderDisallowed() {
        User user = new User();
        user.setUserId(99L);
        user.setRoleKey("general_research");
        when(userDao.getUserById(99L)).thenReturn(user);
        when(userCapabilityResolver.resolve(user)).thenReturn(UserCapabilities.builder()
                .roleKey("general_research")
                .allowCustomProvider(false)
                .allowedModelTiers(List.of("standard"))
                .build());
        when(modelCatalogService.listModels()).thenReturn(List.of(
                new AgentModelCatalogService.ModelCatalogItem(
                        "gpt-5", "GPT-5", "openrouter", "gpt-5@openrouter", 1.0D,
                        List.of("standard"), List.of("openrouter")),
                new AgentModelCatalogService.ModelCatalogItem(
                        "o3", "o3", "openrouter", "o3@openrouter", 1.0D,
                        List.of("advanced"), List.of("openrouter"))
        ));

        var response = service.listModels(ListAgentModelsRequest.newBuilder().setUserId("99").build());

        assertEquals(1, response.getModelsCount());
        assertEquals("gpt-5", response.getModels(0).getId());
        assertEquals(0, response.getModels(0).getValidProvidersCount());
    }
}
