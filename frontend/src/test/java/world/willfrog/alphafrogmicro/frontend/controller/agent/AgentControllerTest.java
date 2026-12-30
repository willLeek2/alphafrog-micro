package world.willfrog.alphafrogmicro.frontend.controller.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.apache.dubbo.rpc.RpcException;
import org.mockito.ArgumentCaptor;
import org.springframework.http.HttpStatus;
import org.springframework.security.core.Authentication;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.bind.annotation.GetMapping;
import world.willfrog.alphafrogmicro.agent.idl.AgentDubboService;
import world.willfrog.alphafrogmicro.agent.idl.AgentEmpty;
import world.willfrog.alphafrogmicro.agent.idl.AgentArtifactMessage;
import world.willfrog.alphafrogmicro.agent.idl.AgentRunEventMessage;
import world.willfrog.alphafrogmicro.agent.idl.AgentRunMessage;
import world.willfrog.alphafrogmicro.agent.idl.AgentRunResultMessage;
import world.willfrog.alphafrogmicro.agent.idl.AgentRunStatusMessage;
import world.willfrog.alphafrogmicro.agent.idl.GetAgentDiagnosticReadCapabilitiesRequest;
import world.willfrog.alphafrogmicro.agent.idl.GetAgentDiagnosticReadCapabilitiesResponse;
import world.willfrog.alphafrogmicro.agent.idl.GetAgentCallDetailRequest;
import world.willfrog.alphafrogmicro.agent.idl.GetAgentCallDetailResponse;
import world.willfrog.alphafrogmicro.agent.idl.GetAgentRunResultRequest;
import world.willfrog.alphafrogmicro.agent.idl.GetAgentRunRequest;
import world.willfrog.alphafrogmicro.agent.idl.GetAgentRunStatusRequest;
import world.willfrog.alphafrogmicro.agent.idl.ListAgentArtifactsRequest;
import world.willfrog.alphafrogmicro.agent.idl.ListAgentArtifactsResponse;
import world.willfrog.alphafrogmicro.agent.idl.ListAgentMessagesRequest;
import world.willfrog.alphafrogmicro.agent.idl.ListAgentMessagesResponse;
import world.willfrog.alphafrogmicro.agent.idl.ListAgentRunEventsRequest;
import world.willfrog.alphafrogmicro.agent.idl.ListAgentRunEventsResponse;
import world.willfrog.alphafrogmicro.agent.idl.ResumeAgentRunRequest;
import world.willfrog.alphafrogmicro.agent.idl.SendAgentMessageRequest;
import world.willfrog.alphafrogmicro.agent.idl.SendAgentMessageResponse;
import org.springframework.beans.factory.ObjectProvider;
import world.willfrog.agent.platform.capability.AgentPermissionDeniedException;
import world.willfrog.agent.platform.capability.AgentSourceInvalidException;
import world.willfrog.agent.platform.capability.ObservabilityTier;
import world.willfrog.agent.platform.capability.UserCapabilityResolver;
import world.willfrog.agent.platform.form.FormDebugParams;
import world.willfrog.alphafrogmicro.agent.idl.AgentRunCreditRecordMessage;
import world.willfrog.alphafrogmicro.agent.idl.AgentRunCreditSettlementSummaryMessage;
import world.willfrog.alphafrogmicro.agent.idl.CreateAgentRunRequest;
import world.willfrog.alphafrogmicro.agent.idl.DeleteAgentRunRequest;
import world.willfrog.alphafrogmicro.agent.idl.GetAgentRunCreditsRequest;
import world.willfrog.alphafrogmicro.agent.idl.GetAgentRunCreditsResponse;
import world.willfrog.alphafrogmicro.common.dto.ResponseCode;
import world.willfrog.alphafrogmicro.common.pojo.user.User;
import world.willfrog.alphafrogmicro.common.service.config.ConfigProfileService;
import world.willfrog.alphafrogmicro.externalinfo.idl.DynamicChannelDescriptor;
import world.willfrog.alphafrogmicro.externalinfo.idl.ExternalInfoDubboService;
import world.willfrog.alphafrogmicro.externalinfo.idl.ListExternalChannelsRequest;
import world.willfrog.alphafrogmicro.externalinfo.idl.ListExternalChannelsResponse;
import world.willfrog.alphafrogmicro.frontend.model.agent.AgentArtifactResponse;
import world.willfrog.alphafrogmicro.frontend.model.agent.AgentCallDetailResponse;
import world.willfrog.alphafrogmicro.frontend.model.agent.AgentMessageSendRequest;
import world.willfrog.alphafrogmicro.frontend.model.agent.AgentRunCreateConfig;
import world.willfrog.alphafrogmicro.frontend.model.agent.AgentRunCreateRequest;
import world.willfrog.alphafrogmicro.frontend.model.agent.TraceDetailResponse;
import world.willfrog.alphafrogmicro.frontend.model.agent.TimelineResponse;
import world.willfrog.alphafrogmicro.frontend.service.agent.AgentRawTraceDetailMapper;
import world.willfrog.alphafrogmicro.frontend.service.AuthService;
import world.willfrog.alphafrogmicro.frontend.service.agent.AgentExternalObservabilityMapper;
import world.willfrog.alphafrogmicro.frontend.service.agent.AgentRunResultCacheService;
import world.willfrog.alphafrogmicro.frontend.service.agent.AgentAuthSupport;
import world.willfrog.alphafrogmicro.frontend.service.agent.ExperimentResultMetricAssembler;
import world.willfrog.alphafrogmicro.frontend.service.agent.AgentCreditGateway;
import world.willfrog.alphafrogmicro.frontend.service.agent.AgentTracePartsService;
import world.willfrog.alphafrogmicro.frontend.service.agent.AgentTimelineMergeService;
import world.willfrog.alphafrogmicro.frontend.service.agent.WorkspaceArchiveWebService;
import world.willfrog.alphafrogmicro.frontend.service.audit.AdminOperationAuditService;

import java.math.BigDecimal;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPInputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AgentControllerTest {

    private AgentDubboService agentDubboService;
    private AuthService authService;
    private AgentRunResultCacheService runResultCacheService;
    private AgentCreditGateway creditGateway;
    private ExternalInfoDubboService externalInfoDubboService;
    private ObjectMapper objectMapper;
    private UserCapabilityResolver resolver;
    private AgentController controller;
    private Authentication authentication;

    @BeforeEach
    void setUp() {
        agentDubboService = mock(AgentDubboService.class);
        authService = mock(AuthService.class);
        runResultCacheService = new AgentRunResultCacheService();
        ReflectionTestUtils.setField(runResultCacheService, "agentDubboService", agentDubboService);
        ReflectionTestUtils.setField(runResultCacheService, "cacheTtlSeconds", 30L);
        creditGateway = mock(AgentCreditGateway.class);
        externalInfoDubboService = mock(ExternalInfoDubboService.class);
        when(agentDubboService.getCallDetail(any(GetAgentCallDetailRequest.class)))
                .thenReturn(okCallDetail("", "", "", "", ""));
        objectMapper = new ObjectMapper();
        resolver = liveResolver();
        controller = new AgentController(new AgentAuthSupport(authService, resolver), creditGateway,
                objectMapper, runResultCacheService, new AgentTracePartsService(),
                new AgentTimelineMergeService(objectMapper), mock(ExperimentResultMetricAssembler.class),
                resolver);
        ReflectionTestUtils.setField(controller, "agentDubboServiceLangchain", agentDubboService);
        ReflectionTestUtils.setField(controller, "externalInfoDubboService", externalInfoDubboService);

        authentication = mock(Authentication.class);
        when(authentication.isAuthenticated()).thenReturn(true);
        when(authentication.getName()).thenReturn("admin");

        User admin = new User();
        admin.setUserId(1127L);
        admin.setUserType(1127);
        when(authService.getUserByUsername("admin")).thenReturn(admin);
        when(agentDubboService.sendMessage(any(SendAgentMessageRequest.class))).thenReturn(
                SendAgentMessageResponse.newBuilder()
                        .setMessageId(1L)
                        .setSeq(2)
                        .setStatus("accepted")
                        .setRunStatus("RECEIVED")
                        .build()
        );
    }

    @Test
    void listWorkspaceVersionsReturnsOwnedPayload() {
        WorkspaceArchiveWebService archive = mock(WorkspaceArchiveWebService.class);
        ReflectionTestUtils.setField(controller, "workspaceArchiveWebService", archive);
        when(archive.listForUser("1127", "run-1")).thenReturn(Map.of(
                "runId", "run-1",
                "hint", "归档只保留文件，不保留已安装的软件包和正在运行的进程",
                "versions", List.of()));

        var response = controller.listWorkspaceVersions(authentication, "run-1");

        assertEquals(ResponseCode.SUCCESS.getCode(), response.getCode());
        assertEquals("run-1", response.getData().get("runId"));
        assertEquals("归档只保留文件，不保留已安装的软件包和正在运行的进程",
                response.getData().get("hint"));
        verify(archive).listForUser("1127", "run-1");
    }

    @Test
    void listWorkspaceVersionsReturnsNotFoundWhenRunHiddenOrForeign() {
        WorkspaceArchiveWebService archive = mock(WorkspaceArchiveWebService.class);
        ReflectionTestUtils.setField(controller, "workspaceArchiveWebService", archive);
        when(archive.listForUser("1127", "run-missing")).thenReturn(null);

        var response = controller.listWorkspaceVersions(authentication, "run-missing");

        assertEquals(ResponseCode.DATA_NOT_FOUND.getCode(), response.getCode());
    }

    @Test
    void deleteUnsettledReturnsHttp409WithChineseBody() {
        when(agentDubboService.deleteRun(any(DeleteAgentRunRequest.class))).thenThrow(
                new RpcException("run_delete_unsettled: 子代理或外部任务仍在收尾，请稍后再删除"));

        var response = controller.delete(authentication, "run-1");

        assertEquals(HttpStatus.CONFLICT, response.getStatusCode());
        assertEquals(ResponseCode.DATA_EXIST.getCode(), response.getBody().getCode());
        assertEquals("子代理或外部任务仍在收尾，请稍后再删除", response.getBody().getMessage());
    }

    @Test
    void deleteArchiveBusyReturnsHttp409WithArchiveMessage() {
        when(agentDubboService.deleteRun(any(DeleteAgentRunRequest.class))).thenThrow(
                new RpcException("run_delete_archive_unsettled: 工作区归档仍在收尾，请稍后再删除"));

        var response = controller.delete(authentication, "run-1");

        assertEquals(HttpStatus.CONFLICT, response.getStatusCode());
        assertEquals(ResponseCode.DATA_EXIST.getCode(), response.getBody().getCode());
        assertEquals("工作区归档仍在收尾，请稍后再删除", response.getBody().getMessage());
    }

    @Test
    void deleteRunningReturnsHttp409() {
        when(agentDubboService.deleteRun(any(DeleteAgentRunRequest.class)))
                .thenThrow(new RpcException("run is running"));

        var response = controller.delete(authentication, "run-1");

        assertEquals(HttpStatus.CONFLICT, response.getStatusCode());
        assertEquals(ResponseCode.DATA_EXIST.getCode(), response.getBody().getCode());
        assertEquals("run 运行中，请先停止后删除", response.getBody().getMessage());
    }

    @Test
    void deleteSuccessReturnsHttp200() {
        when(agentDubboService.deleteRun(any(DeleteAgentRunRequest.class)))
                .thenReturn(AgentEmpty.getDefaultInstance());

        var response = controller.delete(authentication, "run-1");

        assertEquals(HttpStatus.OK, response.getStatusCode());
        assertEquals(ResponseCode.SUCCESS.getCode(), response.getBody().getCode());
        assertEquals("ok", response.getBody().getData());
    }

    @Test
    void create_shouldReturnStreamUrl() {
        when(authService.isUserActive(any(User.class))).thenReturn(true);
        when(agentDubboService.createRun(any())).thenReturn(
                AgentRunMessage.newBuilder()
                        .setId("run-new")
                        .setStatus("RUN_RECEIVED")
                        .build()
        );

        var response = controller.create(authentication,
                new AgentRunCreateRequest("hello", null, null, null,
                        null, null, null, null, null, null, null, null, null, null));

        assertEquals(ResponseCode.SUCCESS.getCode(), response.getCode());
        assertEquals("/api/agent/runs/run-new/stream", response.getData().streamUrl());
        verify(creditGateway, never()).hasPositiveRemainingCredit(any());
        ArgumentCaptor<world.willfrog.alphafrogmicro.agent.idl.CreateAgentRunRequest> captor =
                ArgumentCaptor.forClass(world.willfrog.alphafrogmicro.agent.idl.CreateAgentRunRequest.class);
        verify(agentDubboService).createRun(captor.capture());
    }

    @Test
    void create_shouldReturnSystemErrorWhenAuditWriteFailsAfterSuccess() {
        AdminOperationAuditService auditService = mock(AdminOperationAuditService.class);
        ReflectionTestUtils.setField(controller, "adminOperationAuditService", auditService);
        when(authService.isUserActive(any(User.class))).thenReturn(true);
        when(agentDubboService.createRun(any())).thenReturn(
                AgentRunMessage.newBuilder()
                        .setId("run-new")
                        .setStatus("RUN_RECEIVED")
                        .build()
        );
        doThrow(new RuntimeException("audit write failed"))
                .when(auditService)
                .recordAgentAction(any(), any(), any(), any(), any(), any());

        var response = controller.create(authentication,
                new AgentRunCreateRequest("hello", null, null, null,
                        null, null, null, null, null, null, null, null, null, null));

        assertEquals(ResponseCode.SYSTEM_ERROR.getCode(), response.getCode());
        assertEquals(AdminOperationAuditService.AUDIT_WRITE_FAILED_AFTER_SUCCESS, response.getMessage());
        assertNull(response.getData());
        verify(agentDubboService).createRun(any());
    }

    @Test
    void create_shouldPropagateExplicitArtifactRequestToAgentService() {
        when(authService.isUserActive(any(User.class))).thenReturn(true);
        when(agentDubboService.createRun(any())).thenReturn(
                AgentRunMessage.newBuilder().setId("run-artifact").setStatus("RUN_RECEIVED").build());

        controller.create(authentication,
                new AgentRunCreateRequest("hello", null, null, null,
                        null, null, null, null, null, null, true, null, null, null));

        ArgumentCaptor<world.willfrog.alphafrogmicro.agent.idl.CreateAgentRunRequest> captor =
                ArgumentCaptor.forClass(world.willfrog.alphafrogmicro.agent.idl.CreateAgentRunRequest.class);
        verify(agentDubboService).createRun(captor.capture());
        assertTrue(captor.getValue().getGenerateArtifacts());
    }

    @Test
    void create_disabledAdminIsRejectedBeforeCreditExemption() {
        when(authService.isUserActive(any(User.class))).thenReturn(false);

        var response = controller.create(authentication,
                new AgentRunCreateRequest("hello", null, null, null,
                        null, null, null, null, null, null, null, null, null, null));

        assertEquals(ResponseCode.FORBIDDEN.getCode(), response.getCode());
        verify(creditGateway, never()).hasPositiveRemainingCredit(any());
        verify(agentDubboService, never()).createRun(any());
    }

    @Test
    void create_nonAdminAdmissionUsesDubboRemainingCreditsWhenLocalCreditIsZero() {
        User nonAdmin = new User();
        nonAdmin.setUserId(99L);
        nonAdmin.setUserType(1);
        nonAdmin.setCredit(BigDecimal.ZERO);
        when(authService.getUserByUsername("admin")).thenReturn(nonAdmin);
        when(authService.isUserActive(nonAdmin)).thenReturn(true);
        when(creditGateway.hasPositiveRemainingCredit("99")).thenReturn(true);
        when(agentDubboService.createRun(any())).thenReturn(
                AgentRunMessage.newBuilder().setId("run-authoritative-credit").setStatus("RUN_RECEIVED").build());

        var response = controller.create(authentication,
                new AgentRunCreateRequest("hello", null, null, null,
                        null, null, null, null, null, null, null, null, null, null));

        assertEquals(ResponseCode.SUCCESS.getCode(), response.getCode());
        verify(agentDubboService).createRun(any());
    }

    @Test
    void create_nonAdminDebugModeIsRejectedBeforeRunIsCreated() {
        User nonAdmin = new User();
        nonAdmin.setUserId(99L);
        nonAdmin.setUserType(1);
        nonAdmin.setRoleKey("general_research");
        when(authService.getUserByUsername("admin")).thenReturn(nonAdmin);
        when(authService.isUserActive(nonAdmin)).thenReturn(true);
        when(creditGateway.hasPositiveRemainingCredit("99")).thenReturn(true);

        AgentPermissionDeniedException thrown = assertThrows(AgentPermissionDeniedException.class,
                () -> controller.create(authentication,
                        new AgentRunCreateRequest("hello", null, null, null,
                                null, null, null, null, null, true, null, null, null, null)));

        assertEquals("当前业务角色无权使用调试与阶段模型覆盖参数", thrown.getMessage());
        assertTrue(thrown.deniedFields().contains("debugMode"));
        assertEquals("general_research", thrown.roleKey());
        verify(agentDubboService, never()).createRun(any());
    }

    @Test
    void create_nonAdminPlannerCandidateCountIsRejectedInsteadOfIgnored() {
        User nonAdmin = new User();
        nonAdmin.setUserId(99L);
        nonAdmin.setUserType(1);
        when(authService.getUserByUsername("admin")).thenReturn(nonAdmin);
        when(authService.isUserActive(nonAdmin)).thenReturn(true);
        when(creditGateway.hasPositiveRemainingCredit("99")).thenReturn(true);

        AgentPermissionDeniedException thrown = assertThrows(AgentPermissionDeniedException.class,
                () -> controller.create(authentication,
                        new AgentRunCreateRequest("hello", null, null, null,
                                null, null, null, null, 3, null, null, null, null, null)));

        assertTrue(thrown.deniedFields().contains("plannerCandidateCount"));
        verify(agentDubboService, never()).createRun(any());
    }

    @Test
    void sendMessage_nonAdminDebugModeIsRejected() {
        User nonAdmin = new User();
        nonAdmin.setUserId(99L);
        nonAdmin.setUserType(1);
        when(authService.getUserByUsername("admin")).thenReturn(nonAdmin);

        AgentPermissionDeniedException thrown = assertThrows(AgentPermissionDeniedException.class,
                () -> controller.sendMessage(authentication, "run-1",
                        new AgentMessageSendRequest("hello", null, true, false)));

        assertTrue(thrown.deniedFields().contains("debugMode"));
        verify(agentDubboService, never()).sendMessage(any());
    }

    @Test
    void create_raisedObservabilityTierDoesNotSkipCreditCheck() {
        User nonAdmin = new User();
        nonAdmin.setUserId(99L);
        nonAdmin.setUserType(1);
        nonAdmin.setRoleKey("general_research");
        nonAdmin.setPermissionOverridesJson("{\"observabilityTier\":\"admin\"}");
        when(authService.getUserByUsername("admin")).thenReturn(nonAdmin);
        when(authService.isUserActive(nonAdmin)).thenReturn(true);
        when(creditGateway.hasPositiveRemainingCredit("99")).thenReturn(false);

        var response = controller.create(authentication,
                new AgentRunCreateRequest("hello", null, null, null,
                        null, null, null, null, null, null, null, null, null, null));

        assertEquals(ResponseCode.FORBIDDEN.getCode(), response.getCode());
        assertEquals("credit 余额不足，无法创建新任务", response.getMessage());
        verify(creditGateway).hasPositiveRemainingCredit("99");
        verify(agentDubboService, never()).createRun(any());
    }

    @Test
    void create_nonAdminAdmissionRejectsDubboZeroWhenLocalCreditIsPositive() {
        User nonAdmin = new User();
        nonAdmin.setUserId(99L);
        nonAdmin.setUserType(1);
        nonAdmin.setCredit(BigDecimal.valueOf(100));
        when(authService.getUserByUsername("admin")).thenReturn(nonAdmin);
        when(authService.isUserActive(nonAdmin)).thenReturn(true);
        when(creditGateway.hasPositiveRemainingCredit("99")).thenReturn(false);

        var response = controller.create(authentication,
                new AgentRunCreateRequest("hello", null, null, null,
                        null, null, null, null, null, null, null, null, null, null));

        assertEquals(ResponseCode.FORBIDDEN.getCode(), response.getCode());
        verify(agentDubboService, never()).createRun(any());
    }

    @Test
    void create_rejectsUnknownWebSearchSourceBeforeCreatingRun() {
        when(authService.isUserActive(any(User.class))).thenReturn(true);
        stubCatalog(protoDescriptor("external_info", "WEB_SEARCH", true));

        AgentSourceInvalidException thrown = assertThrows(AgentSourceInvalidException.class,
                () -> controller.create(authentication,
                        createRequestWithConfig(webSearchConfig(true, List.of("bogus")))));

        assertTrue(thrown.getMessage().contains("来源不存在"));
        verify(agentDubboService, never()).createRun(any());
    }

    @Test
    void create_rejectsExplicitEmptyWebSearchSourceArrayBeforeCreatingRun() {
        when(authService.isUserActive(any(User.class))).thenReturn(true);
        stubCatalog(protoDescriptor("external_info", "WEB_SEARCH", true));

        AgentSourceInvalidException thrown = assertThrows(AgentSourceInvalidException.class,
                () -> controller.create(authentication,
                        createRequestWithConfig(webSearchConfig(true, List.of()))));

        assertTrue(thrown.getMessage().contains("为空数组"));
        verify(agentDubboService, never()).createRun(any());
    }

    @Test
    void create_rejectsUnavailableWebSearchSourceBeforeCreatingRun() {
        when(authService.isUserActive(any(User.class))).thenReturn(true);
        stubCatalog(protoDescriptor("external_info", "WEB_SEARCH", false));

        AgentSourceInvalidException thrown = assertThrows(AgentSourceInvalidException.class,
                () -> controller.create(authentication,
                        createRequestWithConfig(webSearchConfig(true, List.of("external_info")))));

        assertTrue(thrown.getMessage().contains("来源暂不可用"));
        verify(agentDubboService, never()).createRun(any());
    }

    @Test
    void create_rejectsUnauthorizedWebSearchSourceWithPermissionDenied() {
        User nonAdmin = new User();
        nonAdmin.setUserId(99L);
        nonAdmin.setUserType(1);
        nonAdmin.setRoleKey("general_research");
        nonAdmin.setPermissionOverridesJson("{\"allowedSearchSources\":[\"external_info\"]}");
        when(authService.getUserByUsername("admin")).thenReturn(nonAdmin);
        when(authService.isUserActive(nonAdmin)).thenReturn(true);
        when(creditGateway.hasPositiveRemainingCredit("99")).thenReturn(true);
        stubCatalog(protoDescriptor("external_info", "WEB_SEARCH", true),
                protoDescriptor("other_source", "WEB_SEARCH", true));

        AgentPermissionDeniedException thrown = assertThrows(AgentPermissionDeniedException.class,
                () -> controller.create(authentication,
                        createRequestWithConfig(webSearchConfig(true, List.of("other_source")))));

        assertTrue(thrown.getMessage().contains("无权使用"));
        verify(agentDubboService, never()).createRun(any());
    }

    @Test
    void create_rejectsSmartRetrievalWhenRagClosedForAccount() {
        when(authService.isUserActive(any(User.class))).thenReturn(true);
        AgentController closedController = controllerWithResolver(closedRagResolver());
        AgentRunCreateConfig enabledConfig = new AgentRunCreateConfig(
                null, null, null, new AgentRunCreateConfig.SmartRetrieval(true, null));
        AgentRunCreateConfig explicitSourcesConfig = new AgentRunCreateConfig(
                null, null, null, new AgentRunCreateConfig.SmartRetrieval(false, List.of("announcement")));

        AgentPermissionDeniedException enabledThrown = assertThrows(AgentPermissionDeniedException.class,
                () -> closedController.create(authentication, createRequestWithConfig(enabledConfig)));
        AgentPermissionDeniedException sourcesThrown = assertThrows(AgentPermissionDeniedException.class,
                () -> closedController.create(authentication, createRequestWithConfig(explicitSourcesConfig)));

        assertTrue(enabledThrown.getMessage().contains("尚未开放知识库检索"));
        assertTrue(sourcesThrown.getMessage().contains("尚未开放知识库检索"));
        verify(agentDubboService, never()).createRun(any());
        verify(externalInfoDubboService, never()).listExternalChannels(any(ListExternalChannelsRequest.class));
    }

    @Test
    void create_rejectsInvalidWebSearchSourceInContextConfigBeforeCreatingRun() {
        when(authService.isUserActive(any(User.class))).thenReturn(true);
        stubCatalog(protoDescriptor("external_info", "WEB_SEARCH", true));
        Map<String, Object> context = Map.of("config", Map.of(
                "webSearch", Map.of("enabled", true, "sources", List.of("bogus"))));

        AgentSourceInvalidException thrown = assertThrows(AgentSourceInvalidException.class,
                () -> controller.create(authentication, createRequestWithContext(context)));

        assertTrue(thrown.getMessage().contains("来源不存在"));
        verify(agentDubboService, never()).createRun(any());
    }

    @Test
    void create_rejectsEmptySourceArrayInContextConfigBeforeCreatingRun() {
        when(authService.isUserActive(any(User.class))).thenReturn(true);
        stubCatalog(protoDescriptor("announcement", "KNOWLEDGE_BASE", true));
        Map<String, Object> context = Map.of("config", Map.of(
                "smart_retrieval", Map.of("enabled", true, "sources", List.of())));

        AgentSourceInvalidException thrown = assertThrows(AgentSourceInvalidException.class,
                () -> controller.create(authentication, createRequestWithContext(context)));

        assertTrue(thrown.getMessage().contains("为空数组"));
        verify(agentDubboService, never()).createRun(any());
    }

    @Test
    void create_rejectsUnauthorizedSourceInContextConfigWithPermissionDenied() {
        User nonAdmin = new User();
        nonAdmin.setUserId(99L);
        nonAdmin.setUserType(1);
        nonAdmin.setRoleKey("general_research");
        nonAdmin.setPermissionOverridesJson("{\"allowedSearchSources\":[\"external_info\"]}");
        when(authService.getUserByUsername("admin")).thenReturn(nonAdmin);
        when(authService.isUserActive(nonAdmin)).thenReturn(true);
        when(creditGateway.hasPositiveRemainingCredit("99")).thenReturn(true);
        stubCatalog(protoDescriptor("external_info", "WEB_SEARCH", true),
                protoDescriptor("other_source", "WEB_SEARCH", true));
        Map<String, Object> context = Map.of("config", Map.of(
                "web_search", Map.of("enabled", true, "sources", List.of("other_source"))));

        AgentPermissionDeniedException thrown = assertThrows(AgentPermissionDeniedException.class,
                () -> controller.create(authentication, createRequestWithContext(context)));

        assertTrue(thrown.getMessage().contains("无权使用"));
        verify(agentDubboService, never()).createRun(any());
    }

    @Test
    void create_rejectsContextConfigSmartRetrievalWhenRagClosed() {
        when(authService.isUserActive(any(User.class))).thenReturn(true);
        AgentController closedController = controllerWithResolver(closedRagResolver());
        Map<String, Object> context = Map.of("config", Map.of(
                "smart_retrieval", Map.of("enabled", true)));

        AgentPermissionDeniedException thrown = assertThrows(AgentPermissionDeniedException.class,
                () -> closedController.create(authentication, createRequestWithContext(context)));

        assertTrue(thrown.getMessage().contains("尚未开放知识库检索"));
        verify(externalInfoDubboService, never()).listExternalChannels(any(ListExternalChannelsRequest.class));
        verify(agentDubboService, never()).createRun(any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void create_validatesSnakeCaseContextConfigAndPreservesOriginalShape() throws Exception {
        when(authService.isUserActive(any(User.class))).thenReturn(true);
        when(agentDubboService.createRun(any())).thenReturn(
                AgentRunMessage.newBuilder().setId("run-context-source").setStatus("RUN_RECEIVED").build());
        stubCatalog(protoDescriptor("external_info", "WEB_SEARCH", true));
        Map<String, Object> contextConfig = new LinkedHashMap<>();
        contextConfig.put("web_search", Map.of("enabled", true, "sources", List.of("external_info")));
        contextConfig.put("customField", "keep");
        Map<String, Object> context = new LinkedHashMap<>();
        context.put("config", contextConfig);
        context.put("otherContext", "keep");

        var response = controller.create(authentication, createRequestWithContext(context));

        assertEquals(ResponseCode.SUCCESS.getCode(), response.getCode());
        ArgumentCaptor<CreateAgentRunRequest> captor = ArgumentCaptor.forClass(CreateAgentRunRequest.class);
        verify(agentDubboService).createRun(captor.capture());
        Map<String, Object> sentContext = objectMapper.readValue(captor.getValue().getContextJson(), Map.class);
        assertEquals("keep", sentContext.get("otherContext"));
        Map<String, Object> sentConfig = (Map<String, Object>) sentContext.get("config");
        assertTrue(sentConfig.containsKey("web_search"));
        assertFalse(sentConfig.containsKey("webSearch"));
        assertEquals("keep", sentConfig.get("customField"));
        Map<String, Object> webSearch = (Map<String, Object>) sentConfig.get("web_search");
        assertEquals(true, webSearch.get("enabled"));
        assertEquals(List.of("external_info"), webSearch.get("sources"));
        ArgumentCaptor<ListExternalChannelsRequest> channelCaptor =
                ArgumentCaptor.forClass(ListExternalChannelsRequest.class);
        verify(externalInfoDubboService).listExternalChannels(channelCaptor.capture());
        assertEquals("WEB_SEARCH", channelCaptor.getValue().getChannelFamily());
    }

    @Test
    void create_ignoresMalformedContextConfigTypesInsteadOfFailingWithClassCast() {
        when(authService.isUserActive(any(User.class))).thenReturn(true);
        when(agentDubboService.createRun(any())).thenReturn(
                AgentRunMessage.newBuilder().setId("run-context-malformed").setStatus("RUN_RECEIVED").build());
        Map<String, Object> context = Map.of("config", Map.of(
                "web_search", "not-a-map",
                "smartRetrieval", Map.of("enabled", Map.of("unexpected", true))));

        var response = controller.create(authentication, createRequestWithContext(context));

        assertEquals(ResponseCode.SUCCESS.getCode(), response.getCode());
        verify(externalInfoDubboService, never()).listExternalChannels(any(ListExternalChannelsRequest.class));
    }

    @Test
    void create_topLevelConfigTakesPrecedenceOverContextConfig() throws Exception {
        when(authService.isUserActive(any(User.class))).thenReturn(true);
        when(agentDubboService.createRun(any())).thenReturn(
                AgentRunMessage.newBuilder().setId("run-top-config").setStatus("RUN_RECEIVED").build());
        Map<String, Object> context = Map.of("config", Map.of(
                "webSearch", Map.of("enabled", true, "sources", List.of("bogus"))));
        AgentRunCreateConfig topLevelConfig = webSearchConfig(false, null);

        var response = controller.create(authentication,
                new AgentRunCreateRequest("hello", context, topLevelConfig, null,
                        null, null, null, null, null, null, null, null, null, null));

        assertEquals(ResponseCode.SUCCESS.getCode(), response.getCode());
        verify(externalInfoDubboService, never()).listExternalChannels(any(ListExternalChannelsRequest.class));
        ArgumentCaptor<CreateAgentRunRequest> captor = ArgumentCaptor.forClass(CreateAgentRunRequest.class);
        verify(agentDubboService).createRun(captor.capture());
        Map<String, Object> sentContext = objectMapper.readValue(captor.getValue().getContextJson(), Map.class);
        Map<String, Object> sentConfig = (Map<String, Object>) sentContext.get("config");
        Map<String, Object> webSearch = (Map<String, Object>) sentConfig.get("webSearch");
        assertEquals(false, webSearch.get("enabled"));
        assertEquals(List.of(), webSearch.get("sources"));
    }

    @Test
    void create_requestsOnlyWebSearchFamilyWhenOnlyWebSearchEnabled() {
        when(authService.isUserActive(any(User.class))).thenReturn(true);
        when(agentDubboService.createRun(any())).thenReturn(
                AgentRunMessage.newBuilder().setId("run-web-only").setStatus("RUN_RECEIVED").build());
        stubCatalog(protoDescriptor("external_info", "WEB_SEARCH", true),
                protoDescriptor("announcement", "KNOWLEDGE_BASE", true));

        var response = controller.create(authentication,
                createRequestWithConfig(webSearchConfig(true, null)));

        assertEquals(ResponseCode.SUCCESS.getCode(), response.getCode());
        ArgumentCaptor<ListExternalChannelsRequest> captor =
                ArgumentCaptor.forClass(ListExternalChannelsRequest.class);
        verify(externalInfoDubboService).listExternalChannels(captor.capture());
        assertEquals(List.of("WEB_SEARCH"),
                captor.getAllValues().stream().map(ListExternalChannelsRequest::getChannelFamily).toList());
    }

    @Test
    void create_ragClosed_withWebSearchAndSmartRetrievalRequestsOnlyWebSearchFamily() {
        when(authService.isUserActive(any(User.class))).thenReturn(true);
        AgentController closedController = controllerWithResolver(closedRagResolver());
        stubCatalog(protoDescriptor("external_info", "WEB_SEARCH", true),
                protoDescriptor("announcement", "KNOWLEDGE_BASE", true));
        AgentRunCreateConfig config = new AgentRunCreateConfig(
                null,
                new AgentRunCreateConfig.WebSearch(true, null),
                null,
                new AgentRunCreateConfig.SmartRetrieval(true, null));

        assertThrows(AgentPermissionDeniedException.class,
                () -> closedController.create(authentication, createRequestWithConfig(config)));

        ArgumentCaptor<ListExternalChannelsRequest> captor =
                ArgumentCaptor.forClass(ListExternalChannelsRequest.class);
        verify(externalInfoDubboService).listExternalChannels(captor.capture());
        assertEquals(List.of("WEB_SEARCH"),
                captor.getAllValues().stream().map(ListExternalChannelsRequest::getChannelFamily).toList());
        verify(agentDubboService, never()).createRun(any());
    }

    @Test
    void create_requestsOnlyKnowledgeBaseFamilyWhenOnlySmartRetrievalEnabled() {
        when(authService.isUserActive(any(User.class))).thenReturn(true);
        when(agentDubboService.createRun(any())).thenReturn(
                AgentRunMessage.newBuilder().setId("run-kb-only").setStatus("RUN_RECEIVED").build());
        stubCatalog(protoDescriptor("external_info", "WEB_SEARCH", true),
                protoDescriptor("announcement", "KNOWLEDGE_BASE", true));
        AgentRunCreateConfig config = new AgentRunCreateConfig(
                null, null, null,
                new AgentRunCreateConfig.SmartRetrieval(true, List.of("announcement")));

        var response = controller.create(authentication, createRequestWithConfig(config));

        assertEquals(ResponseCode.SUCCESS.getCode(), response.getCode());
        ArgumentCaptor<ListExternalChannelsRequest> captor =
                ArgumentCaptor.forClass(ListExternalChannelsRequest.class);
        verify(externalInfoDubboService).listExternalChannels(captor.capture());
        assertEquals(List.of("KNOWLEDGE_BASE"),
                captor.getAllValues().stream().map(ListExternalChannelsRequest::getChannelFamily).toList());
    }

    @Test
    void create_requestsBothFamiliesWhenWebSearchAndSmartRetrievalEnabled() {
        when(authService.isUserActive(any(User.class))).thenReturn(true);
        when(agentDubboService.createRun(any())).thenReturn(
                AgentRunMessage.newBuilder().setId("run-both").setStatus("RUN_RECEIVED").build());
        stubCatalog(protoDescriptor("external_info", "WEB_SEARCH", true),
                protoDescriptor("announcement", "KNOWLEDGE_BASE", true));
        AgentRunCreateConfig config = new AgentRunCreateConfig(
                null,
                new AgentRunCreateConfig.WebSearch(true, null),
                null,
                new AgentRunCreateConfig.SmartRetrieval(true, List.of("announcement")));

        var response = controller.create(authentication, createRequestWithConfig(config));

        assertEquals(ResponseCode.SUCCESS.getCode(), response.getCode());
        ArgumentCaptor<ListExternalChannelsRequest> captor =
                ArgumentCaptor.forClass(ListExternalChannelsRequest.class);
        verify(externalInfoDubboService, org.mockito.Mockito.times(2))
                .listExternalChannels(captor.capture());
        assertEquals(List.of("WEB_SEARCH", "KNOWLEDGE_BASE"),
                captor.getAllValues().stream().map(ListExternalChannelsRequest::getChannelFamily).toList());
    }

    @Test
    void create_rejectsEnabledSourceWhenChannelCatalogCallFails() {
        when(authService.isUserActive(any(User.class))).thenReturn(true);
        when(externalInfoDubboService.listExternalChannels(any(ListExternalChannelsRequest.class)))
                .thenThrow(new RpcException("外部资讯服务调用失败"));

        AgentSourceInvalidException thrown = assertThrows(AgentSourceInvalidException.class,
                () -> controller.create(authentication,
                        createRequestWithConfig(webSearchConfig(true, null))));

        assertTrue(thrown.getMessage().contains("没有可用的网页搜索来源"));
        verify(agentDubboService, never()).createRun(any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void create_autoFillsOmittedWebSearchSourcesAndKeepsOtherConfig() throws Exception {
        when(authService.isUserActive(any(User.class))).thenReturn(true);
        when(agentDubboService.createRun(any())).thenReturn(
                AgentRunMessage.newBuilder().setId("run-source").setStatus("RUN_RECEIVED").build());
        stubCatalog(protoDescriptor("external_info", "WEB_SEARCH", true));
        AgentRunCreateConfig config = new AgentRunCreateConfig(
                "gpt-5@openrouter",
                new AgentRunCreateConfig.WebSearch(true, null),
                new AgentRunCreateConfig.CodeInterpreter(true, 10),
                null);

        var response = controller.create(authentication, createRequestWithConfig(config));

        assertEquals(ResponseCode.SUCCESS.getCode(), response.getCode());
        ArgumentCaptor<CreateAgentRunRequest> captor = ArgumentCaptor.forClass(CreateAgentRunRequest.class);
        verify(agentDubboService).createRun(captor.capture());
        Map<String, Object> context = objectMapper.readValue(captor.getValue().getContextJson(), Map.class);
        Map<String, Object> configMap = (Map<String, Object>) context.get("config");
        assertEquals("gpt-5@openrouter", configMap.get("model"));
        Map<String, Object> webSearch = (Map<String, Object>) configMap.get("webSearch");
        assertEquals(true, webSearch.get("enabled"));
        assertEquals(List.of("external_info"), webSearch.get("sources"));
        Map<String, Object> codeInterpreter = (Map<String, Object>) configMap.get("codeInterpreter");
        assertEquals(true, codeInterpreter.get("enabled"));
        assertEquals(10, codeInterpreter.get("maxCredits"));
        assertNull(configMap.get("smartRetrieval"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void create_normalizesSourcesToEmptyWhenSwitchesDisabled() throws Exception {
        when(authService.isUserActive(any(User.class))).thenReturn(true);
        when(agentDubboService.createRun(any())).thenReturn(
                AgentRunMessage.newBuilder().setId("run-disabled").setStatus("RUN_RECEIVED").build());
        AgentRunCreateConfig config = new AgentRunCreateConfig(
                null,
                new AgentRunCreateConfig.WebSearch(false, List.of("bogus")),
                null,
                new AgentRunCreateConfig.SmartRetrieval(false, List.of("bogus")));

        var response = controller.create(authentication, createRequestWithConfig(config));

        assertEquals(ResponseCode.SUCCESS.getCode(), response.getCode());
        ArgumentCaptor<CreateAgentRunRequest> captor = ArgumentCaptor.forClass(CreateAgentRunRequest.class);
        verify(agentDubboService).createRun(captor.capture());
        Map<String, Object> context = objectMapper.readValue(captor.getValue().getContextJson(), Map.class);
        Map<String, Object> configMap = (Map<String, Object>) context.get("config");
        Map<String, Object> webSearch = (Map<String, Object>) configMap.get("webSearch");
        assertEquals(false, webSearch.get("enabled"));
        assertEquals(List.of(), webSearch.get("sources"));
        Map<String, Object> smartRetrieval = (Map<String, Object>) configMap.get("smartRetrieval");
        assertEquals(false, smartRetrieval.get("enabled"));
        assertEquals(List.of(), smartRetrieval.get("sources"));
    }

    @Test
    void create_blankMessageStillReturnsLegacyParamErrorWrapper() {
        when(authService.isUserActive(any(User.class))).thenReturn(true);

        var response = controller.create(authentication,
                new AgentRunCreateRequest("   ", null, null, null,
                        null, null, null, null, null, null, null, null, null, null));

        assertEquals(ResponseCode.PARAM_ERROR.getCode(), response.getCode());
        assertEquals("message 不能为空", response.getMessage());
        verify(agentDubboService, never()).createRun(any());
    }

    @Test
    void create_mapsSecondLayerSourceInvalidRpcToParamErrorInsteadOfExternalError() {
        when(authService.isUserActive(any(User.class))).thenReturn(true);
        when(agentDubboService.createRun(any())).thenThrow(
                new RpcException("agent_source_invalid: 网页搜索来源不存在: bogus"));

        var response = controller.create(authentication,
                new AgentRunCreateRequest("hello", null, null, null,
                        null, null, null, null, null, null, null, null, null, null));

        assertEquals(ResponseCode.PARAM_ERROR.getCode(), response.getCode());
        assertEquals(400, response.getCode());
        assertEquals("AGENT_SOURCE_INVALID", response.getErrorCode());
        assertEquals("网页搜索来源不存在: bogus", response.getMessage());
        verify(agentDubboService).createRun(any());
    }

    @Test
    void create_mapsSecondLayerPermissionDeniedRpcToForbiddenInsteadOfExternalError() {
        when(authService.isUserActive(any(User.class))).thenReturn(true);
        when(agentDubboService.createRun(any())).thenThrow(new RpcException(
                "org.apache.dubbo.rpc.RpcException: world.willfrog.agent.platform.capability."
                        + "AgentPermissionDeniedException: 当前角色无权使用网页搜索来源: other_search"));

        var response = controller.create(authentication,
                new AgentRunCreateRequest("hello", null, null, null,
                        null, null, null, null, null, null, null, null, null, null));

        assertEquals(ResponseCode.FORBIDDEN.getCode(), response.getCode());
        assertEquals("AGENT_PERMISSION_DENIED", response.getErrorCode());
        verify(agentDubboService).createRun(any());
    }

    @Test
    void create_mapsCrossAccountWorkspaceRestoreRpcToForbidden() {
        when(authService.isUserActive(any(User.class))).thenReturn(true);
        when(agentDubboService.createRun(any())).thenThrow(new RpcException(
                "java.lang.IllegalArgumentException: 禁止跨账号恢复工作区归档"));

        var response = controller.create(authentication,
                new AgentRunCreateRequest("hello", null, null, null,
                        null, null, null, null, null, null, null, null, null, null));

        assertEquals(ResponseCode.FORBIDDEN.getCode(), response.getCode());
        assertEquals("禁止跨账号恢复工作区归档", response.getMessage());
        verify(agentDubboService).createRun(any());
    }

    @Test
    void create_mapsMissingWorkspaceArchiveRpcToNotFound() {
        when(authService.isUserActive(any(User.class))).thenReturn(true);
        when(agentDubboService.createRun(any())).thenThrow(new RpcException(
                "java.lang.IllegalArgumentException: 找不到可恢复的工作区归档版本"));

        var response = controller.create(authentication,
                new AgentRunCreateRequest("hello", null, null, null,
                        null, null, null, null, null, null, null, null, null, null));

        assertEquals(ResponseCode.DATA_NOT_FOUND.getCode(), response.getCode());
        assertEquals("找不到可恢复的工作区归档版本", response.getMessage());
    }

    @Test
    void create_mapsUnrecoverableWorkspaceArchiveRpcToParamError() {
        when(authService.isUserActive(any(User.class))).thenReturn(true);
        when(agentDubboService.createRun(any())).thenThrow(new RpcException(
                "java.lang.IllegalArgumentException: 工作区归档版本当前不可恢复"));

        var response = controller.create(authentication,
                new AgentRunCreateRequest("hello", null, null, null,
                        null, null, null, null, null, null, null, null, null, null));

        assertEquals(ResponseCode.PARAM_ERROR.getCode(), response.getCode());
        assertEquals("工作区归档版本当前不可恢复", response.getMessage());
    }

    @Test
    void create_mapsSourceInvalidRpcWithoutChineseExplanationToDefaultMessage() {
        when(authService.isUserActive(any(User.class))).thenReturn(true);
        when(agentDubboService.createRun(any())).thenThrow(new RpcException("agent_source_invalid"));

        var response = controller.create(authentication,
                new AgentRunCreateRequest("hello", null, null, null,
                        null, null, null, null, null, null, null, null, null, null));

        assertEquals(400, response.getCode());
        assertEquals("AGENT_SOURCE_INVALID", response.getErrorCode());
        assertEquals("来源选择不合法", response.getMessage());
    }

    @Test
    void create_mapsPortfolioDownstreamUnavailableRpcToErrorCode() {
        when(authService.isUserActive(any(User.class))).thenReturn(true);
        when(agentDubboService.createRun(any())).thenThrow(new RpcException(
                "PORTFOLIO_DOWNSTREAM_UNAVAILABLE: 组合服务暂时不可用"));

        var response = controller.create(authentication,
                new AgentRunCreateRequest("hello", null, null, null,
                        null, null, null, null, null, null, null, null, null, null));

        assertEquals(ResponseCode.EXTERNAL_SERVICE_ERROR.getCode(), response.getCode());
        assertEquals("PORTFOLIO_DOWNSTREAM_UNAVAILABLE", response.getErrorCode());
        assertEquals("组合服务暂时不可用", response.getMessage());
    }

    @Test
    void create_mapsInvalidBacktestDatesRpcToParamError() {
        when(authService.isUserActive(any(User.class))).thenReturn(true);
        when(agentDubboService.createRun(any())).thenThrow(new RpcException(
                "BACKTEST_INVALID_DATES: 回测结束日期不能早于开始日期"));

        var response = controller.create(authentication,
                new AgentRunCreateRequest("hello", null, null, null,
                        null, null, null, null, null, null, null, null, null, null));

        assertEquals(ResponseCode.PARAM_ERROR.getCode(), response.getCode());
        assertEquals("BACKTEST_INVALID_DATES", response.getErrorCode());
        assertEquals("回测结束日期不能早于开始日期", response.getMessage());
    }

    @Test
    void result_roleChangeUsesFreshAuthContextAndSeparateResultCacheEntry() {
        User currentAdmin = new User();
        currentAdmin.setUserId(99L);
        currentAdmin.setUserType(1127);
        User demotedUser = new User();
        demotedUser.setUserId(99L);
        demotedUser.setUserType(1);
        when(authService.getUserByUsername("admin")).thenReturn(currentAdmin, demotedUser);
        when(agentDubboService.getResult(any(GetAgentRunResultRequest.class))).thenReturn(
                AgentRunResultMessage.newBuilder().setId("run-1").setStatus("COMPLETED").build());

        controller.result(authentication, "run-1");
        controller.result(authentication, "run-1");

        ArgumentCaptor<GetAgentRunResultRequest> captor = ArgumentCaptor.forClass(GetAgentRunResultRequest.class);
        verify(agentDubboService, org.mockito.Mockito.times(2)).getResult(captor.capture());
        assertTrue(captor.getAllValues().get(0).getIsAdmin());
        assertFalse(captor.getAllValues().get(1).getIsAdmin());
    }

    @Test
    void adminReadRoutesPropagateTrustedAdminFlagToDubboRequests() {
        when(agentDubboService.getRun(any(GetAgentRunRequest.class))).thenReturn(
                AgentRunMessage.newBuilder().setId("run-1").setStatus("COMPLETED").build());
        when(agentDubboService.listEvents(any(ListAgentRunEventsRequest.class))).thenReturn(
                ListAgentRunEventsResponse.newBuilder().build());
        when(agentDubboService.getStatus(any(GetAgentRunStatusRequest.class))).thenReturn(
                AgentRunStatusMessage.newBuilder().setId("run-1").setStatus("COMPLETED").build());
        when(agentDubboService.getResult(any(GetAgentRunResultRequest.class))).thenReturn(
                AgentRunResultMessage.newBuilder().setId("run-1").build());
        when(agentDubboService.listMessages(any(ListAgentMessagesRequest.class))).thenReturn(
                ListAgentMessagesResponse.newBuilder().build());

        controller.get(authentication, "run-1");
        controller.events(authentication, "run-1", 0, 20);
        controller.timeline(authentication, "run-1", 0, 20);
        controller.status(authentication, "run-1");
        controller.listMessages(authentication, "run-1", 50, 0, true);

        ArgumentCaptor<GetAgentRunRequest> runRequest = ArgumentCaptor.forClass(GetAgentRunRequest.class);
        verify(agentDubboService).getRun(runRequest.capture());
        assertTrue(runRequest.getValue().getIsAdmin());

        ArgumentCaptor<ListAgentRunEventsRequest> eventsRequest =
                ArgumentCaptor.forClass(ListAgentRunEventsRequest.class);
        verify(agentDubboService, org.mockito.Mockito.times(3)).listEvents(eventsRequest.capture());
        assertTrue(eventsRequest.getAllValues().stream().allMatch(ListAgentRunEventsRequest::getIsAdmin));

        ArgumentCaptor<GetAgentRunStatusRequest> statusRequest =
                ArgumentCaptor.forClass(GetAgentRunStatusRequest.class);
        verify(agentDubboService).getStatus(statusRequest.capture());
        assertTrue(statusRequest.getValue().getIsAdmin());

        ArgumentCaptor<ListAgentMessagesRequest> messagesRequest =
                ArgumentCaptor.forClass(ListAgentMessagesRequest.class);
        verify(agentDubboService).listMessages(messagesRequest.capture());
        assertTrue(messagesRequest.getValue().getIsAdmin());
    }

    @Test
    void diagnosticReadCapabilitiesRequireAdminAndComeFromProvider() {
        when(agentDubboService.getDiagnosticReadCapabilities(
                any(GetAgentDiagnosticReadCapabilitiesRequest.class))).thenReturn(
                GetAgentDiagnosticReadCapabilitiesResponse.newBuilder()
                        .setAdminCrossUserRead(true)
                        .setNoTouchRunLifecycle(true)
                        .setArtifactSkipLazyRegistration(true)
                        .build());

        var response = new AgentObservabilityController(controller)
                .diagnosticReadCapabilities(authentication);

        assertEquals(ResponseCode.SUCCESS.getCode(), response.getCode());
        assertEquals(Boolean.TRUE, response.getData().get("adminCrossUserRead"));
        assertEquals(Boolean.TRUE, response.getData().get("noTouchRunLifecycle"));
        assertEquals(Boolean.TRUE, response.getData().get("artifactSkipLazyRegistration"));
        ArgumentCaptor<GetAgentDiagnosticReadCapabilitiesRequest> request =
                ArgumentCaptor.forClass(GetAgentDiagnosticReadCapabilitiesRequest.class);
        verify(agentDubboService).getDiagnosticReadCapabilities(request.capture());
        assertEquals("1127", request.getValue().getUserId());
        assertTrue(request.getValue().getIsAdmin());

        setNonAdmin();
        var forbidden = new AgentObservabilityController(controller)
                .diagnosticReadCapabilities(authentication);
        assertEquals(ResponseCode.FORBIDDEN.getCode(), forbidden.getCode());
        verify(agentDubboService).getDiagnosticReadCapabilities(any());
    }

    @Test
    void nonAdminReadRoutesNeverEscalateDubboRequests() {
        setNonAdmin();
        when(agentDubboService.getRun(any(GetAgentRunRequest.class))).thenReturn(
                AgentRunMessage.newBuilder().setId("run-1").setStatus("COMPLETED").build());
        when(agentDubboService.listEvents(any(ListAgentRunEventsRequest.class))).thenReturn(
                ListAgentRunEventsResponse.newBuilder().build());
        when(agentDubboService.getStatus(any(GetAgentRunStatusRequest.class))).thenReturn(
                AgentRunStatusMessage.newBuilder().setId("run-1").setStatus("COMPLETED").build());
        when(agentDubboService.getResult(any(GetAgentRunResultRequest.class))).thenReturn(
                AgentRunResultMessage.newBuilder().setId("run-1").build());
        when(agentDubboService.listMessages(any(ListAgentMessagesRequest.class))).thenReturn(
                ListAgentMessagesResponse.newBuilder().build());

        controller.get(authentication, "run-1");
        controller.events(authentication, "run-1", 0, 20);
        controller.timeline(authentication, "run-1", 0, 20);
        controller.status(authentication, "run-1");
        controller.listMessages(authentication, "run-1", 50, 0, true);

        ArgumentCaptor<GetAgentRunRequest> runRequest = ArgumentCaptor.forClass(GetAgentRunRequest.class);
        verify(agentDubboService).getRun(runRequest.capture());
        assertFalse(runRequest.getValue().getIsAdmin());

        ArgumentCaptor<ListAgentRunEventsRequest> eventsRequest =
                ArgumentCaptor.forClass(ListAgentRunEventsRequest.class);
        verify(agentDubboService, org.mockito.Mockito.times(3)).listEvents(eventsRequest.capture());
        assertTrue(eventsRequest.getAllValues().stream().noneMatch(ListAgentRunEventsRequest::getIsAdmin));

        ArgumentCaptor<GetAgentRunStatusRequest> statusRequest =
                ArgumentCaptor.forClass(GetAgentRunStatusRequest.class);
        verify(agentDubboService).getStatus(statusRequest.capture());
        assertFalse(statusRequest.getValue().getIsAdmin());

        ArgumentCaptor<ListAgentMessagesRequest> messagesRequest =
                ArgumentCaptor.forClass(ListAgentMessagesRequest.class);
        verify(agentDubboService).listMessages(messagesRequest.capture());
        assertFalse(messagesRequest.getValue().getIsAdmin());
    }

    @Test
    void sendMessage_rejectsArchitectureDebugParamsInContextOverrideEvenForAdminWithDebugMode() {
        for (String field : FormDebugParams.ALL_FIELDS) {
            var response = controller.sendMessage(authentication, "run-1",
                    new AgentMessageSendRequest("hello", "{\"" + field + "\":null}", true, false));
            assertEquals(ResponseCode.PARAM_ERROR.getCode(), response.getCode(), field);
            assertEquals(FormDebugParams.FOLLOW_UP_REJECT_MESSAGE, response.getMessage(), field);
        }
        verify(agentDubboService, never()).sendMessage(any());
    }

    @Test
    void sendMessage_rejectsArchitectureDebugParamsBeforePermissionCheckForNonAdmin() {
        User nonAdmin = new User();
        nonAdmin.setUserId(99L);
        nonAdmin.setUserType(1);
        nonAdmin.setRoleKey("general_research");
        when(authService.getUserByUsername("admin")).thenReturn(nonAdmin);

        var response = controller.sendMessage(authentication, "run-1",
                new AgentMessageSendRequest("hello", "{\"architectureOverride\":{}}", false, false));

        assertEquals(ResponseCode.PARAM_ERROR.getCode(), response.getCode());
        assertEquals(FormDebugParams.FOLLOW_UP_REJECT_MESSAGE, response.getMessage());
        verify(agentDubboService, never()).sendMessage(any());
    }

    @Test
    void sendMessage_invalidContextOverrideJsonIsNotTreatedAsArchitectureDebugParams() {
        var response = controller.sendMessage(authentication, "run-1",
                new AgentMessageSendRequest("hello", "not-json", true, false));

        assertEquals(ResponseCode.SUCCESS.getCode(), response.getCode());
        ArgumentCaptor<SendAgentMessageRequest> captor = ArgumentCaptor.forClass(SendAgentMessageRequest.class);
        verify(agentDubboService).sendMessage(captor.capture());
        assertEquals("not-json", captor.getValue().getContextOverride());
    }

    @Test
    void create_nonAdminArchitectureOverrideInContextIsRejected() {
        User nonAdmin = new User();
        nonAdmin.setUserId(99L);
        nonAdmin.setUserType(1);
        nonAdmin.setRoleKey("general_research");
        when(authService.getUserByUsername("admin")).thenReturn(nonAdmin);
        when(authService.isUserActive(nonAdmin)).thenReturn(true);
        when(creditGateway.hasPositiveRemainingCredit("99")).thenReturn(true);

        AgentPermissionDeniedException thrown = assertThrows(AgentPermissionDeniedException.class,
                () -> controller.create(authentication,
                        new AgentRunCreateRequest("hello",
                                Map.of("architectureOverride", Map.of("mode", "SKILL_ON_DEMAND")),
                                null, null, null, null, null, null, null, null, null, null, null, null)));

        assertTrue(thrown.deniedFields().contains("architectureOverride"));
        verify(agentDubboService, never()).createRun(any());
    }

    @Test
    void sendMessage_shouldAllowContextOverrideOnlyWhenDebugModeTrue() {
        controller.sendMessage(authentication, "run-1",
                new AgentMessageSendRequest("hello", "{\"x\":1}", true, false));

        ArgumentCaptor<SendAgentMessageRequest> captor = ArgumentCaptor.forClass(SendAgentMessageRequest.class);
        verify(agentDubboService).sendMessage(captor.capture());
        assertEquals("{\"x\":1}", captor.getValue().getContextOverride());
        assertEquals(false, captor.getValue().getStream());
        assertTrue(captor.getValue().getDebugMode());
    }

    @Test
    void pause_shouldMapRetiredSchedulerVersionToAClearBusinessRejection() {
        when(agentDubboService.pauseRun(any())).thenThrow(
                new RpcException("retired_scheduler_version: 历史版本运行不再支持该操作"));

        var response = controller.pause(authentication, "run-1");

        assertEquals(ResponseCode.PARAM_ERROR.getCode(), response.getCode());
        assertEquals("历史版本运行不再支持该操作", response.getMessage());
    }

    @Test
    void resume_shouldMapRetiredSchedulerVersionToAClearBusinessRejection() {
        when(agentDubboService.resumeRun(any())).thenThrow(
                new RpcException("retired_scheduler_version: 历史版本运行不再支持该操作"));

        var response = controller.resume(authentication, "run-1", null);

        assertEquals(ResponseCode.PARAM_ERROR.getCode(), response.getCode());
        assertEquals("历史版本运行不再支持该操作", response.getMessage());
    }

    @Test
    void resume_shouldSendTheUserAndRunToTheAgentService() {
        when(agentDubboService.resumeRun(any(ResumeAgentRunRequest.class))).thenReturn(
                AgentRunMessage.newBuilder().setId("run-1").setStatus("RECEIVED").build());

        controller.resume(authentication, "run-1", null);

        ArgumentCaptor<ResumeAgentRunRequest> captor = ArgumentCaptor.forClass(ResumeAgentRunRequest.class);
        verify(agentDubboService).resumeRun(captor.capture());
        assertEquals("1127", captor.getValue().getUserId());
        assertEquals("run-1", captor.getValue().getId());
    }

    @Test
    void sendMessage_shouldNotTreatStreamAsDebugMode() {
        var response = controller.sendMessage(authentication, "run-1",
                new AgentMessageSendRequest("hello", "{\"x\":1}", false, true));

        ArgumentCaptor<SendAgentMessageRequest> captor = ArgumentCaptor.forClass(SendAgentMessageRequest.class);
        verify(agentDubboService).sendMessage(captor.capture());
        assertEquals(ResponseCode.SUCCESS.getCode(), response.getCode());
        assertEquals("", captor.getValue().getContextOverride());
        assertEquals(true, captor.getValue().getStream());
    }

    @Test
    void sendMessage_acceptedFollowUpInvalidatesCachedRunResultImmediately() {
        when(agentDubboService.getResult(any(GetAgentRunResultRequest.class)))
                .thenReturn(AgentRunResultMessage.newBuilder()
                        .setId("run-1")
                        .setStatus("COMPLETED")
                        .setAnswer("第一轮回答")
                        .build())
                .thenReturn(AgentRunResultMessage.newBuilder()
                        .setId("run-1")
                        .setStatus("COMPLETED")
                        .setAnswer("第二轮新回答")
                        .build());

        var first = controller.result(authentication, "run-1");
        var cached = controller.result(authentication, "run-1");
        assertEquals("第一轮回答", first.getBody().getData().answer());
        assertEquals("第一轮回答", cached.getBody().getData().answer());
        verify(agentDubboService, org.mockito.Mockito.times(1)).getResult(any(GetAgentRunResultRequest.class));

        var response = controller.sendMessage(authentication, "run-1",
                new AgentMessageSendRequest("继续分析", null, false, false));
        assertEquals(ResponseCode.SUCCESS.getCode(), response.getCode());

        var afterFollowUp = controller.result(authentication, "run-1");
        assertEquals("第二轮新回答", afterFollowUp.getBody().getData().answer());
        verify(agentDubboService, org.mockito.Mockito.times(2)).getResult(any(GetAgentRunResultRequest.class));
    }

    @Test
    void sendMessage_rejectedFollowUpKeepsCachedRunResult() {
        when(agentDubboService.getResult(any(GetAgentRunResultRequest.class))).thenReturn(
                AgentRunResultMessage.newBuilder()
                        .setId("run-1")
                        .setStatus("COMPLETED")
                        .setAnswer("第一轮回答")
                        .build());
        when(agentDubboService.sendMessage(any(SendAgentMessageRequest.class))).thenReturn(
                SendAgentMessageResponse.newBuilder()
                        .setStatus("rejected")
                        .setRejectReason("run not completed")
                        .setRunStatus("EXECUTING")
                        .build());

        controller.result(authentication, "run-1");
        var response = controller.sendMessage(authentication, "run-1",
                new AgentMessageSendRequest("继续分析", null, false, false));
        assertEquals(ResponseCode.SUCCESS.getCode(), response.getCode());
        var afterRejected = controller.result(authentication, "run-1");

        assertEquals("第一轮回答", afterRejected.getBody().getData().answer());
        verify(agentDubboService, org.mockito.Mockito.times(1)).getResult(any(GetAgentRunResultRequest.class));
    }

    @Test
    void observabilityFull_shouldRejectOversizedJsonBeforeParsing() {
        String oversized = "{\"padding\":\"" + "x".repeat(5 * 1024 * 1024 + 1) + "\"}";
        when(agentDubboService.getResult(any(GetAgentRunResultRequest.class))).thenReturn(
                AgentRunResultMessage.newBuilder().setObservabilityJson(oversized).build()
        );

        var response = controller.observabilityFull(authentication, "run-1");

        assertEquals(ResponseCode.BUSINESS_ERROR.getCode(), response.getCode());
    }

    @Test
    @SuppressWarnings("unchecked")
    void observabilityFull_shouldIncludeDatasetArtifactIndex() {
        when(agentDubboService.getResult(any(GetAgentRunResultRequest.class))).thenReturn(
                AgentRunResultMessage.newBuilder().setObservabilityJson("{\"diagnostics\":{}}").build()
        );
        when(agentDubboService.listArtifacts(any())).thenReturn(
                ListAgentArtifactsResponse.newBuilder()
                        .addItems(AgentArtifactMessage.newBuilder()
                                .setArtifactId("artifact-1")
                                .setType("dataset_json")
                                .setName("ds1.json")
                                .setContentType("application/json")
                                .setUrl("/api/agent/runs/run-1/artifacts/artifact-1/download")
                                .setMetaJson("{\"dataset_id\":\"ds1\",\"file_name\":\"ds1.json\"}")
                                .build())
                        .build()
        );

        var response = controller.observabilityFull(authentication, "run-1");

        assertEquals(ResponseCode.SUCCESS.getCode(), response.getCode());
        Map<String, Object> data = (Map<String, Object>) response.getData();
        assertTrue(data.containsKey("artifacts"));
        assertTrue(data.containsKey("dataset_artifacts"));
        assertTrue(data.toString().contains("ds1.json"));
        assertTrue(data.toString().contains("/api/agent/runs/run-1/artifacts/artifact-1/parts"));

        ArgumentCaptor<GetAgentRunResultRequest> resultRequest =
                ArgumentCaptor.forClass(GetAgentRunResultRequest.class);
        verify(agentDubboService).getResult(resultRequest.capture());
        assertTrue(resultRequest.getValue().getIsAdmin());
        ArgumentCaptor<ListAgentArtifactsRequest> artifactsRequest =
                ArgumentCaptor.forClass(ListAgentArtifactsRequest.class);
        verify(agentDubboService).listArtifacts(artifactsRequest.capture());
        assertTrue(artifactsRequest.getValue().getIsAdmin());
        assertTrue(artifactsRequest.getValue().getSkipLazyRegistration());
        assertEquals("1127", artifactsRequest.getValue().getUserId());
        assertEquals("run-1", artifactsRequest.getValue().getId());
    }

    @Test
    @SuppressWarnings("unchecked")
    void artifacts_shouldMapPresentSizeBytesAndLeaveUnknownNull() {
        when(agentDubboService.listArtifacts(any())).thenReturn(
                ListAgentArtifactsResponse.newBuilder()
                        .addItems(AgentArtifactMessage.newBuilder()
                                .setArtifactId("a-1")
                                .setType("run_output")
                                .setName("chart.png")
                                .setContentType("image/png")
                                .setSizeBytes(12)
                                .build())
                        .addItems(AgentArtifactMessage.newBuilder()
                                .setArtifactId("a-2")
                                .setType("dataset_csv")
                                .setName("ds1.csv")
                                .setContentType("text/csv")
                                .build())
                        .build());

        var response = new AgentArtifactController(controller)
                .artifacts(authentication, "run-1", false);

        assertEquals(ResponseCode.SUCCESS.getCode(), response.getCode());
        List<AgentArtifactResponse> items = (List<AgentArtifactResponse>) response.getData();
        assertEquals(12L, items.get(0).sizeBytes());
        assertNull(items.get(1).sizeBytes());
    }

    @Test
    void artifactDiagnosticRouteCanSkipLazyRegistration() {
        when(agentDubboService.listArtifacts(any())).thenReturn(
                ListAgentArtifactsResponse.newBuilder().build());

        var response = new AgentArtifactController(controller)
                .artifacts(authentication, "run-1", true);

        assertEquals(ResponseCode.SUCCESS.getCode(), response.getCode());
        ArgumentCaptor<ListAgentArtifactsRequest> request =
                ArgumentCaptor.forClass(ListAgentArtifactsRequest.class);
        verify(agentDubboService).listArtifacts(request.capture());
        assertTrue(request.getValue().getIsAdmin());
        assertTrue(request.getValue().getSkipLazyRegistration());
    }

    @Test
    void timeline_shouldMergeEventItemsAndTraceLiteItems() {
        when(agentDubboService.listEvents(any(ListAgentRunEventsRequest.class))).thenReturn(
                ListAgentRunEventsResponse.newBuilder()
                        .addItems(AgentRunEventMessage.newBuilder()
                                .setSeq(1)
                                .setRunId("run-1")
                                .setEventType("TODO_STARTED")
                                .setPayloadJson("{\"todo_id\":\"todo_1\"}")
                                .setCreatedAt("2026-05-07T10:00:00Z")
                                .build())
                        .setNextAfterSeq(1)
                        .setHasMore(false)
                        .build()
        );
        String observability = """
                {"summary":{},"diagnostics":{"llmTraces":[
                  {"traceId":"llm-1","time":"2026-05-07T10:00:00Z","phase":"execution","durationMs":42,
                   "model":"cheap-judge","endpoint":"openrouter","hasError":false,"inputTokens":10,"outputTokens":5}
                ],"toolTraces":[]}}
                """;
        when(agentDubboService.getResult(any(GetAgentRunResultRequest.class))).thenReturn(
                AgentRunResultMessage.newBuilder().setObservabilityJson(observability).build()
        );

        var response = controller.timeline(authentication, "run-1", 0, 100);

        assertEquals(ResponseCode.SUCCESS.getCode(), response.getCode());
        TimelineResponse timeline = response.getData();
        assertEquals(2, timeline.items().size());
        assertTrue(timeline.items().stream().anyMatch(item ->
                "trace".equals(item.source()) && "llm-1".equals(item.traceId())));
    }

    @Test
    @SuppressWarnings("unchecked")
    void timeline_nonAdminScrubsEveryTraceStringBeforeReturningIt() {
        User nonAdmin = new User();
        nonAdmin.setUserId(99L);
        nonAdmin.setUserType(1);
        when(authService.getUserByUsername("admin")).thenReturn(nonAdmin);
        when(agentDubboService.listEvents(any(ListAgentRunEventsRequest.class))).thenReturn(
                ListAgentRunEventsResponse.newBuilder()
                        .addItems(AgentRunEventMessage.newBuilder()
                                .setSeq(1)
                                .setRunId("run-1")
                                .setEventType("TODO_STARTED")
                                .setPayloadJson("{\"todo_id\":\"todo_1\"}")
                                .setCreatedAt("2026-05-07T10:00:00Z")
                                .build())
                        .setNextAfterSeq(1)
                        .setHasMore(false)
                        .build());
        String observability = """
                {"summary":{},"diagnostics":{"llmTraces":[
                  {"traceId":"llm-1","time":"2026-05-07T10:00:00Z",
                   "phase":"body={\\"password\\":\\"phase secret!\\"}",
                   "todoId":"Cookie: session=todo-secret; refresh=other-secret",
                   "durationMs":42,"model":"X-Api-Key: model secret",
                   "endpoint":"https://example.test/?api_key=timeline-secret",
                   "hasError":false,"inputTokens":10,"outputTokens":5}
                ],"toolTraces":[]}}
                """;
        when(agentDubboService.getResult(any(GetAgentRunResultRequest.class))).thenReturn(
                AgentRunResultMessage.newBuilder().setObservabilityJson(observability).build());

        TimelineResponse timeline = controller.timeline(authentication, "run-1", 0, 100).getData();

        TimelineResponse.TimelineItem trace = timeline.items().stream()
                .filter(item -> "trace".equals(item.source()))
                .findFirst()
                .orElseThrow();
        Map<String, Object> detail = (Map<String, Object>) trace.detail();
        assertFalse(detail.containsKey("endpoint"));
        assertFalse(detail.containsKey("model"));
        assertFalse(detail.containsKey("duration_ms"));
        assertTrue(String.valueOf(detail.get("phase")).contains(AgentExternalObservabilityMapper.REDACTION_TEXT));
        assertTrue(String.valueOf(detail.get("todo_id")).contains(AgentExternalObservabilityMapper.REDACTION_TEXT));
        assertFalse(timeline.toString().contains("timeline-secret"));
        assertFalse(timeline.toString().contains("phase secret"));
        assertFalse(timeline.toString().contains("todo-secret"));
        assertFalse(timeline.toString().contains("other-secret"));
        assertFalse(timeline.toString().contains("model secret"));
    }

    @Test
    void timeline_shouldLimitTraceLiteItemsByOverallLimit() {
        when(agentDubboService.listEvents(any(ListAgentRunEventsRequest.class))).thenReturn(
                ListAgentRunEventsResponse.newBuilder()
                        .addItems(AgentRunEventMessage.newBuilder()
                                .setSeq(1)
                                .setRunId("run-1")
                                .setEventType("TODO_STARTED")
                                .setPayloadJson("{\"todo_id\":\"todo_1\"}")
                                .setCreatedAt("2026-05-07T10:00:00Z")
                                .build())
                        .setNextAfterSeq(1)
                        .setHasMore(false)
                        .build()
        );
        String observability = """
                {"summary":{},"diagnostics":{"llmTraces":[
                  {"traceId":"llm-1","time":"2026-05-07T10:00:00Z","phase":"execution","durationMs":1},
                  {"traceId":"llm-2","time":"2026-05-07T10:00:00Z","phase":"execution","durationMs":2},
                  {"traceId":"llm-3","time":"2026-05-07T10:00:00Z","phase":"execution","durationMs":3}
                ],"toolTraces":[
                  {"traceId":"tool-1","time":"2026-05-07T10:00:00Z","phase":"execution","durationMs":4}
                ]}}
                """;
        when(agentDubboService.getResult(any(GetAgentRunResultRequest.class))).thenReturn(
                AgentRunResultMessage.newBuilder().setObservabilityJson(observability).build()
        );

        var response = controller.timeline(authentication, "run-1", 0, 2);

        assertEquals(ResponseCode.SUCCESS.getCode(), response.getCode());
        TimelineResponse timeline = response.getData();
        assertEquals(2, timeline.items().size());
        assertEquals(1, timeline.items().stream().filter(item -> "trace".equals(item.source())).count());
    }

    @Test
    void llmCallDetail_shouldReturnSafeDetail() {
        String trace = """
                {"traceId":"llm-1","time":"2026-05-07T10:00:00Z","phase":"execution","stage":"execute",
                 "durationMs":42,"model":"qwen-plus","hasError":false,"inputTokens":10,"outputTokens":5,
                 "outputText":"full-secret","reasoningText":"reason-secret","httpRequest":{"x":1}}
                """;
        when(agentDubboService.getCallDetail(any(GetAgentCallDetailRequest.class)))
                .thenReturn(okCallDetail("llm", trace, "", "", ""));

        var response = controller.llmCallDetail(authentication, "run-1", "llm-1", false);

        assertEquals(ResponseCode.SUCCESS.getCode(), response.getCode());
        AgentCallDetailResponse detail = response.getData();
        assertEquals("llm", detail.getType());
        assertEquals(AgentCallDetailResponse.KIND_AVAILABLE, detail.getDetailKind());
        assertEquals("llm-1", detail.getId());
        assertNotNull(detail.getLlm());
        assertFalse(detail.getSummary().contains("full-secret"));
    }

    @Test
    void llmCallDetail_shouldReturnUnavailableWhenMissing() {
        when(agentDubboService.getCallDetail(any(GetAgentCallDetailRequest.class)))
                .thenReturn(okCallDetail("llm", "", "", "", ""));

        var response = controller.llmCallDetail(authentication, "run-1", "missing", false);

        assertEquals(ResponseCode.SUCCESS.getCode(), response.getCode());
        assertEquals(AgentCallDetailResponse.KIND_UNAVAILABLE, response.getData().getDetailKind());
    }

    @Test
    void toolCallDetail_shouldReturnUnavailableWhenTraceIdMismatch() {
        when(agentDubboService.getCallDetail(any(GetAgentCallDetailRequest.class)))
                .thenReturn(okCallDetail("tool", "", "", "", ""));

        var response = controller.toolCallDetail(authentication, "run-1", "sse-tool-call-id");

        assertEquals(ResponseCode.SUCCESS.getCode(), response.getCode());
        assertEquals(AgentCallDetailResponse.KIND_UNAVAILABLE, response.getData().getDetailKind());
    }

    @Test
    void traceDetail_fullTrue_shouldReturnSanitizedInlineLlmRawHttp() throws Exception {
        String observability = """
                {"summary":{},"diagnostics":{"llmTraces":[
                  {"traceId":"llm-1","time":"2026-05-07T10:00:00Z","phase":"execution",
                   "durationMs":42,"model":"qwen-plus","hasError":false,"detailBlobStored":true}
                ],"toolTraces":[]}}
                """;
        String raw = """
                {
                  "type":"llm_raw_http",
                  "runId":"run-1",
                  "traceId":"llm-1",
                  "httpRequest":{
                    "url":"https://openrouter.ai/api/v1/chat/completions?api_key=sk-openrouter-secret",
                    "method":"POST",
                    "headers":{"Authorization":"Bearer sk-openrouter-secret","X-Api-Key":"sk-another-secret"},
                    "body":"{\\"model\\":\\"qwen\\",\\"api_key\\":\\"sk-body-secret\\"}"
                  },
                  "httpResponse":{
                    "statusCode":200,
                    "headers":{"set-cookie":"sid=secret-session"},
                    "body":"{\\"id\\":\\"ok\\",\\"token\\":\\"sk-response-secret\\"}"
                  }
                }
                """;
        when(agentDubboService.getResult(any(GetAgentRunResultRequest.class))).thenReturn(
                AgentRunResultMessage.newBuilder().setId("run-1").setObservabilityJson(observability).build()
        );
        when(agentDubboService.getCallDetail(any(GetAgentCallDetailRequest.class))).thenReturn(
                okCallDetail("llm", "", "", raw, "{\"createdAtMillis\":1000,\"expiresAtMillis\":9999999999999}"));

        var response = controller.traceDetail(authentication, "run-1", "llm-1", true, 0);

        assertEquals(ResponseCode.SUCCESS.getCode(), response.getCode());
        TraceDetailResponse detail = response.getData();
        assertEquals(null, detail.getHttpRequest());
        assertEquals(null, detail.getHttpResponse());
        assertEquals(null, detail.getCurlCommand());
        assertEquals(null, detail.getInputMessages());
        assertEquals(null, detail.getOutputText());
        assertEquals(null, detail.getReasoningText());
        assertNotNull(detail.getFullDetail());
        assertEquals(null, detail.getFullDetailParts());
        String requestJson = new String(Base64.getDecoder().decode(
                String.valueOf(detail.getFullDetail().get("httpRequestBase64"))), StandardCharsets.UTF_8);
        String responseJson = new String(Base64.getDecoder().decode(
                String.valueOf(detail.getFullDetail().get("httpResponseBase64"))), StandardCharsets.UTF_8);
        assertFalse(requestJson.contains("sk-openrouter-secret"));
        assertFalse(requestJson.contains("sk-body-secret"));
        assertFalse(responseJson.contains("sk-response-secret"));
        assertTrue(requestJson.contains(AgentRawTraceDetailMapper.REDACTION_TEXT));
        assertTrue(responseJson.contains(AgentRawTraceDetailMapper.REDACTION_TEXT));
    }

    @Test
    void traceDetail_fullFalse_shouldKeepSnapshotShapeAndSkipRawRedis() {
        String observability = """
                {"summary":{},"diagnostics":{"llmTraces":[
                  {"traceId":"llm-1","time":"2026-05-07T10:00:00Z","phase":"execution",
                   "durationMs":42,"model":"qwen-plus","hasError":false,"detailBlobStored":true,
                   "inputMessages":[{"role":"user","content":"raw-input"}],"outputText":"raw-output",
                   "reasoningText":"raw-reasoning","httpRequest":{"secret":"raw-http"},
                   "httpResponse":{"body":"raw-response"},"curlCommand":"curl raw"}
                ],"toolTraces":[]}}
                """;
        when(agentDubboService.getResult(any(GetAgentRunResultRequest.class))).thenReturn(
                AgentRunResultMessage.newBuilder().setId("run-1").setObservabilityJson(observability).build()
        );

        var response = controller.traceDetail(authentication, "run-1", "llm-1", false, 0);

        assertEquals(ResponseCode.SUCCESS.getCode(), response.getCode());
        TraceDetailResponse detail = response.getData();
        assertEquals("llm", detail.getType());
        assertEquals("llm-1", detail.getTraceId());
        assertEquals(null, detail.getFullDetail());
        assertEquals(null, detail.getFullDetailParts());
        assertEquals(null, detail.getInputMessages());
        assertEquals(null, detail.getOutputText());
        assertEquals(null, detail.getReasoningText());
        assertEquals(null, detail.getHttpRequest());
        assertEquals(null, detail.getHttpResponse());
        assertEquals(null, detail.getCurlCommand());
        verify(agentDubboService, never()).getCallDetail(any(GetAgentCallDetailRequest.class));
    }

    @Test
    void traceDetail_fullTrue_shouldDistinguishRawMissingAndExpired() {
        String observability = """
                {"summary":{},"diagnostics":{"llmTraces":[
                  {"traceId":"llm-missing","time":"2026-05-07T10:00:00Z","phase":"execution","detailBlobStored":true},
                  {"traceId":"llm-expired","time":"2026-05-07T10:00:00Z","phase":"execution","detailBlobStored":true}
                ],"toolTraces":[]}}
                """;
        when(agentDubboService.getResult(any(GetAgentRunResultRequest.class))).thenReturn(
                AgentRunResultMessage.newBuilder().setId("run-1").setObservabilityJson(observability).build()
        );
        when(agentDubboService.getCallDetail(any(GetAgentCallDetailRequest.class))).thenAnswer(invocation -> {
            GetAgentCallDetailRequest request = invocation.getArgument(0);
            if ("llm-expired".equals(request.getCallId())) {
                return okCallDetail("llm", "", "", "", "{\"createdAtMillis\":1000,\"expiresAtMillis\":2000}");
            }
            return okCallDetail("llm", "", "", "", "");
        });

        var missing = controller.traceDetail(authentication, "run-1", "llm-missing", true, 0);
        var expired = controller.traceDetail(authentication, "run-1", "llm-expired", true, 0);

        assertEquals(ResponseCode.DATA_NOT_FOUND.getCode(), missing.getCode());
        assertEquals("RAW_TRACE_NOT_FOUND", missing.getMessage());
        assertEquals(ResponseCode.DATA_EXPIRED.getCode(), expired.getCode());
        assertEquals("RAW_TRACE_EXPIRED", expired.getMessage());
    }

    @Test
    void traceDetail_fullTrue_shouldReturnSanitizedInlineToolDetail() throws Exception {
        String observability = """
                {"summary":{},"diagnostics":{"llmTraces":[],"toolTraces":[
                  {"traceId":"tool-1","time":"2026-05-07T10:00:00Z","phase":"execution",
                   "toolName":"searchAssetInfo","success":true,"detailBlobStored":true}
                ]}}
                """;
        String detailJson = """
                {
                  "type":"tool",
                  "traceId":"tool-1",
                  "params":{"query":"AI ETF","api_key":"sk-tool-param-secret"},
                  "output":"{\\"result\\":\\"ok\\",\\"token\\":\\"sk-tool-output-secret\\"}"
                }
                """;
        when(agentDubboService.getResult(any(GetAgentRunResultRequest.class))).thenReturn(
                AgentRunResultMessage.newBuilder().setId("run-1").setObservabilityJson(observability).build()
        );
        when(agentDubboService.getCallDetail(any(GetAgentCallDetailRequest.class)))
                .thenReturn(okCallDetail("tool", "", detailJson, detailJson, ""));

        var response = controller.traceDetail(authentication, "run-1", "tool-1", true, 0);

        assertEquals(ResponseCode.SUCCESS.getCode(), response.getCode());
        TraceDetailResponse trace = response.getData();
        assertEquals("tool", trace.getType());
        assertEquals(null, trace.getParams());
        assertEquals(null, trace.getOutput());
        assertEquals(null, trace.getCacheKey());
        assertEquals(null, trace.getDecisionExcerpt());
        assertNotNull(trace.getFullDetail());
        String paramsJson = new String(Base64.getDecoder().decode(
                String.valueOf(trace.getFullDetail().get("paramsBase64"))), StandardCharsets.UTF_8);
        String outputJson = new String(Base64.getDecoder().decode(
                String.valueOf(trace.getFullDetail().get("outputBase64"))), StandardCharsets.UTF_8);
        assertFalse(paramsJson.contains("sk-tool-param-secret"));
        assertFalse(outputJson.contains("sk-tool-output-secret"));
        assertTrue(paramsJson.contains(AgentRawTraceDetailMapper.REDACTION_TEXT));
        assertTrue(outputJson.contains(AgentRawTraceDetailMapper.REDACTION_TEXT));
    }

    @Test
    void traceDetail_fullTrue_shouldReturnGzipPartsForLargePayloadAndPartsReassemble() throws Exception {
        String observability = """
                {"summary":{},"diagnostics":{"llmTraces":[
                  {"traceId":"llm-large","time":"2026-05-07T10:00:00Z","phase":"execution",
                   "durationMs":42,"model":"qwen-plus","hasError":false,"detailBlobStored":true}
                ],"toolTraces":[]}}
                """;
        String largeText = "x".repeat(257 * 1024);
        String raw = """
                {
                  "type":"llm_raw_http",
                  "runId":"run-1",
                  "traceId":"llm-large",
                  "httpRequest":{"url":"https://api.openai.com/v1/responses","headers":{"Authorization":"Bearer sk-large-secret"},"body":"%s"},
                  "httpResponse":{"statusCode":200,"body":"ok"}
                }
                """.formatted(largeText);
        String meta = "{\"createdAtMillis\":1000,\"expiresAtMillis\":9999999999999}";
        when(agentDubboService.getResult(any(GetAgentRunResultRequest.class))).thenReturn(
                AgentRunResultMessage.newBuilder().setId("run-1").setObservabilityJson(observability).build()
        );
        when(agentDubboService.getCallDetail(any(GetAgentCallDetailRequest.class)))
                .thenReturn(okCallDetail("llm", "", "", raw, meta));

        var response = controller.traceDetail(authentication, "run-1", "llm-large", true, 65536);
        assertEquals(ResponseCode.SUCCESS.getCode(), response.getCode());
        assertEquals(null, response.getData().getFullDetail());
        TraceDetailResponse.FullDetailParts parts = response.getData().getFullDetailParts();
        assertNotNull(parts);
        assertTrue(parts.totalParts() > 0);
        assertTrue(parts.partsUrl().contains("maxPartSize=65536"));

        ByteArrayOutputStream compressed = new ByteArrayOutputStream();
        for (int i = 0; i < parts.totalParts(); i++) {
            var partResponse = controller.traceFullPart(authentication, "run-1", "llm-large", i, 65536);
            assertEquals(200, partResponse.getStatusCode().value());
            compressed.write(partResponse.getBody());
        }
        byte[] actualFullDetailBytes = gunzip(compressed.toByteArray());
        byte[] expectedFullDetailBytes = AgentRawTraceDetailMapper.buildLlmPayload(
                new ObjectMapper(),
                "run-1",
                "llm-large",
                raw,
                AgentRawTraceDetailMapper.parseMeta(new ObjectMapper(), meta)).fullDetailBytes();
        assertEquals(new String(expectedFullDetailBytes, StandardCharsets.UTF_8),
                new String(actualFullDetailBytes, StandardCharsets.UTF_8));
        assertFalse(new String(actualFullDetailBytes, StandardCharsets.UTF_8).contains("sk-large-secret"));
    }

    @Test
    void llmCallDetail_adminWithThinking_returnsReasoningContent() {
        // admin user, blob has reasoningText → includeThinking=true 应映射到 reasoningContent
        String trace = """
                {"traceId":"llm-1","time":"2026-05-07T10:00:00Z","phase":"execution","stage":"execute",
                 "durationMs":42,"model":"qwen-plus","hasError":false,"inputTokens":10,"outputTokens":5,
                 "detailBlobStored":true}
                """;
        when(agentDubboService.getCallDetail(any(GetAgentCallDetailRequest.class))).thenReturn(
                okCallDetail("llm", trace,
                        "{\"type\":\"llm\",\"traceId\":\"llm-1\",\"reasoningText\":\"admin-reasoning-text\"}",
                        "", ""));

        var response = controller.llmCallDetail(authentication, "run-1", "llm-1", true);

        assertEquals(ResponseCode.SUCCESS.getCode(), response.getCode());
        AgentCallDetailResponse detail = response.getData();
        assertEquals(AgentCallDetailResponse.KIND_AVAILABLE, detail.getDetailKind());
        assertNotNull(detail.getLlm());
        assertEquals("admin-reasoning-text", detail.getLlm().getReasoningContent());
        assertEquals(null, detail.getReasoningUnavailable());
    }

    @Test
    void llmCallDetail_nonAdminWithThinking_returnsPermissionDenied() {
        for (ObservabilityTier tier : List.of(
                ObservabilityTier.BASIC, ObservabilityTier.STANDARD, ObservabilityTier.EXTENDED)) {
            setViewerTier(tier);
            var response = controller.llmCallDetail(authentication, "run-1", "llm-1", true);
            assertEquals(ResponseCode.FORBIDDEN.getCode(), response.getCode());
            assertEquals("AGENT_PERMISSION_DENIED", response.getErrorCode());
        }
        verify(agentDubboService, never()).getCallDetail(any(GetAgentCallDetailRequest.class));
    }

    @Test
    void llmCallDetail_adminWithThinkingButBlobMissing_returnsAvailableWithHint() {
        // admin + includeThinking=true + blob 缺：detailKind 仍为 AVAILABLE，reasoningContent=null，reasoningUnavailable=true
        String trace = """
                {"traceId":"llm-1","time":"2026-05-07T10:00:00Z","phase":"execution","stage":"execute",
                 "durationMs":42,"model":"qwen-plus","hasError":false,"inputTokens":10,"outputTokens":5,
                 "detailBlobStored":true}
                """;
        when(agentDubboService.getCallDetail(any(GetAgentCallDetailRequest.class)))
                .thenReturn(okCallDetail("llm", trace, "", "", ""));

        var response = controller.llmCallDetail(authentication, "run-1", "llm-1", true);

        assertEquals(ResponseCode.SUCCESS.getCode(), response.getCode());
        AgentCallDetailResponse detail = response.getData();
        assertEquals(AgentCallDetailResponse.KIND_AVAILABLE, detail.getDetailKind());
        assertEquals(Boolean.TRUE, detail.getReasoningUnavailable());
        if (detail.getLlm() != null) {
            assertEquals(null, detail.getLlm().getReasoningContent());
        }
    }

    @Test
    void nonAdminObservabilityAndRawPartsAreForbiddenBeforeLoadingStorage() {
        setNonAdmin();

        var observability = controller.observabilityFull(authentication, "run-1");
        var snapshotParts = controller.snapshotParts(authentication, "run-1", 0);
        var snapshotPart = controller.snapshotPart(authentication, "run-1", 0, 0);
        var traceParts = controller.traceFullParts(authentication, "run-1", "llm-1", 0);
        var tracePart = controller.traceFullPart(authentication, "run-1", "llm-1", 0, 0);

        assertEquals(ResponseCode.FORBIDDEN.getCode(), observability.getCode());
        assertEquals("AGENT_PERMISSION_DENIED", observability.getErrorCode());
        assertEquals(ResponseCode.FORBIDDEN.getCode(), snapshotParts.getCode());
        assertEquals("AGENT_PERMISSION_DENIED", snapshotParts.getErrorCode());
        assertEquals(403, snapshotPart.getStatusCode().value());
        assertEquals(ResponseCode.FORBIDDEN.getCode(), traceParts.getCode());
        assertEquals("AGENT_PERMISSION_DENIED", traceParts.getErrorCode());
        assertEquals(403, tracePart.getStatusCode().value());
        verify(agentDubboService, never()).getResult(any(GetAgentRunResultRequest.class));
        verify(agentDubboService, never()).getSnapshotPartsMeta(any());
        verify(agentDubboService, never()).getSnapshotPart(any());
        verify(agentDubboService, never()).getCallDetail(any());
    }

    @Test
    void nonAdminTraceDetailFullFalseIsSafeAndFullTrueIsForbidden() throws Exception {
        setNonAdmin();
        String observability = """
                {"summary":{},"diagnostics":{"llmTraces":[{
                  "traceId":"llm-1","phase":"execution","model":"qwen-plus","hasError":true,
                  "error":"api_key=plain-secret","inputMessages":[{"content":"raw-input"}],
                  "outputText":"raw-output","reasoningText":"raw-reasoning","attempts":[{"raw":true}],
                  "httpRequest":{"Authorization":"Bearer plain-secret"},"httpResponse":{"body":"raw"},
                  "curlCommand":"curl --header secret"}],"toolTraces":[]}}
                """;
        when(agentDubboService.getResult(any(GetAgentRunResultRequest.class))).thenReturn(
                AgentRunResultMessage.newBuilder().setObservabilityJson(observability).build());

        var safe = controller.traceDetail(authentication, "run-1", "llm-1", false, 0);
        var forbidden = controller.traceDetail(authentication, "run-1", "llm-1", true, 0);

        assertEquals(ResponseCode.SUCCESS.getCode(), safe.getCode());
        String json = new ObjectMapper().writeValueAsString(safe.getData());
        assertFalse(json.contains("raw-input"));
        assertFalse(json.contains("raw-output"));
        assertFalse(json.contains("raw-reasoning"));
        assertFalse(json.contains("plain-secret"));
        assertFalse(json.contains("httpRequest"));
        assertFalse(json.contains("curlCommand"));
        assertEquals(ResponseCode.FORBIDDEN.getCode(), forbidden.getCode());
        assertEquals("AGENT_PERMISSION_DENIED", forbidden.getErrorCode());
        verify(agentDubboService, never()).getCallDetail(any(GetAgentCallDetailRequest.class));
    }

    @Test
    void traceListUsesOnlySafePreviewFields() {
        setNonAdmin();
        String observability = """
                {"summary":{"llmCalls":1,"toolCalls":1},"diagnostics":{
                  "llmTraces":[{"traceId":"llm-1","outputText":"legacy-raw-llm","responsePreview":"safe-llm"}],
                  "toolTraces":[{"traceId":"tool-1","output":"legacy-raw-tool","outputPreview":"safe-tool"}]}}
                """;
        when(agentDubboService.getResult(any(GetAgentRunResultRequest.class))).thenReturn(
                AgentRunResultMessage.newBuilder().setObservabilityJson(observability).build());

        var response = controller.traces(authentication, "run-1", "", "", 0, 100);

        assertEquals(ResponseCode.SUCCESS.getCode(), response.getCode());
        assertEquals("safe-llm", response.getData().spans().stream()
                .filter(span -> "llm".equals(span.getType())).findFirst().orElseThrow().getOutputSummary());
        assertEquals("safe-tool", response.getData().spans().stream()
                .filter(span -> "tool".equals(span.getType())).findFirst().orElseThrow().getOutputSummary());
        assertFalse(response.getData().toString().contains("legacy-raw"));
    }

    @Test
    void traceListExposesScrubbedToolDisplayFields() {
        setNonAdmin();
        String observability = """
                {"summary":{"llmCalls":0,"toolCalls":1},"diagnostics":{"llmTraces":[],
                  "toolTraces":[{"traceId":"tool-1","toolName":"searchWeb","success":true,
                    "toolDisplayName":"网页搜索","displaySummary":"网页搜索「新能源」，命中 2 条外部资讯"}]}}
                """;
        when(agentDubboService.getResult(any(GetAgentRunResultRequest.class))).thenReturn(
                AgentRunResultMessage.newBuilder().setObservabilityJson(observability).build());

        var response = controller.traces(authentication, "run-1", "", "", 0, 100);

        assertEquals(ResponseCode.SUCCESS.getCode(), response.getCode());
        var toolSpan = response.getData().spans().stream()
                .filter(span -> "tool".equals(span.getType())).findFirst().orElseThrow();
        assertEquals("网页搜索", toolSpan.getDisplayName());
        assertEquals("网页搜索「新能源」，命中 2 条外部资讯", toolSpan.getDisplaySummary());
    }

    @Test
    @SuppressWarnings("unchecked")
    void nonAdminResultAndRunSnapshotStripNestedObservabilityAndRawCompletedOutputs() {
        setNonAdmin();
        String snapshot = """
                {"answer":"ok","status":"COMPLETED","observability":{"diagnostics":{"raw":"leak"}},
                 "completed_items":[{"todoId":"todo-1","sequence":1,"summary":"done",
                 "output":"raw-tool-output","modelOutput":"raw-model-output"}],"internal":"hidden"}
                """;
        when(agentDubboService.getResult(any(GetAgentRunResultRequest.class))).thenReturn(
                AgentRunResultMessage.newBuilder().setId("run-1").setStatus("COMPLETED")
                        .setPayloadJson(snapshot).setStructuredAnswerJson("{\"final\":\"safe\"}").build());
        when(agentDubboService.getRun(any())).thenReturn(
                AgentRunMessage.newBuilder().setId("run-1").setStatus("COMPLETED")
                        .setPlanJson("{\"steps\":[]}").setSnapshotJson(snapshot)
                        .setLastError("api_key=run-error-secret")
                        .setExt("{\"api_key\":\"ext-secret\",\"execution_mode\":\"AUTO\"}").build());

        var result = controller.result(authentication, "run-1");
        var run = controller.get(authentication, "run-1");

        Map<String, Object> resultPayload = (Map<String, Object>) result.getBody().getData().payload();
        Map<String, Object> runSnapshot = (Map<String, Object>) run.getData().snapshot();
        String combined = resultPayload.toString() + runSnapshot;
        assertTrue(combined.contains("answer=ok"));
        assertFalse(combined.contains("observability"));
        assertFalse(combined.contains("raw-tool-output"));
        assertFalse(combined.contains("raw-model-output"));
        assertFalse(combined.contains("internal"));
        assertFalse(run.getData().lastError().contains("run-error-secret"));
        assertFalse(run.getData().ext().contains("ext-secret"));
        assertTrue(run.getData().ext().contains("execution_mode"));
    }

    @Test
    void nonAdminArtifactMetadataIsStrictlyParsedAndScrubbed() {
        setNonAdmin();
        when(agentDubboService.listArtifacts(any())).thenReturn(
                ListAgentArtifactsResponse.newBuilder()
                        .addItems(AgentArtifactMessage.newBuilder()
                                .setArtifactId("artifact-1")
                                .setMetaJson("{\"httpRequest\":{\"Authorization\":\"Bearer artifact-secret\"},\"label\":\"safe\"}")
                                .build())
                        .addItems(AgentArtifactMessage.newBuilder()
                                .setArtifactId("artifact-2")
                                .setMetaJson("{broken artifact-raw-secret")
                                .build())
                        .build());

        var response = controller.artifacts(authentication, "run-1");

        assertEquals(ResponseCode.SUCCESS.getCode(), response.getCode());
        assertFalse(response.getData().get(0).metaJson().contains("artifact-secret"));
        assertTrue(response.getData().get(0).metaJson().contains("safe"));
        assertEquals(null, response.getData().get(1).metaJson());
    }

    @Test
    void nonAdminStatusNeverReturnsFullObservabilityOrMalformedRawPayload() {
        setNonAdmin();
        when(agentDubboService.getStatus(any())).thenReturn(
                AgentRunStatusMessage.newBuilder()
                        .setId("run-1")
                        .setStatus("EXECUTING")
                        .setLastEventPayloadJson("{broken raw-secret")
                        .setObservabilityJson("{\"diagnostics\":{\"raw\":\"leak\"}}")
                        .setObservabilitySummaryJson("{\"llmCalls\":1}")
                        .build());

        var response = controller.status(authentication, "run-1");

        assertEquals(ResponseCode.SUCCESS.getCode(), response.getCode());
        assertEquals(null, response.getData().observability());
        assertEquals(null, response.getData().lastEventPayload());
        assertNotNull(response.getData().observabilitySummary());
    }

    @Test
    @SuppressWarnings("unchecked")
    void nonAdminStatusPlanOmitsOrdinaryPlannerReasoningAndToolParameters() {
        setNonAdmin();
        when(agentDubboService.getStatus(any())).thenReturn(
                AgentRunStatusMessage.newBuilder()
                        .setId("run-1")
                        .setStatus("EXECUTING")
                        .setPlanJson(unsafePlanJson())
                        .build());

        var response = controller.status(authentication, "run-1");

        assertEquals(ResponseCode.SUCCESS.getCode(), response.getCode());
        assertSafeNonAdminPlan((Map<String, Object>) response.getData().plan());
    }

    @Test
    void statusExposesActualLatestSeqInsteadOfEventCountAndNormalizesAlias() {
        when(agentDubboService.getStatus(any())).thenReturn(
                AgentRunStatusMessage.newBuilder().setId("run-1").setStatus(" timed_out ")
                        .setEventCount(2).build());
        when(agentDubboService.listEvents(any(ListAgentRunEventsRequest.class))).thenReturn(
                ListAgentRunEventsResponse.newBuilder()
                        .addItems(AgentRunEventMessage.newBuilder().setRunId("run-1").setSeq(7).build())
                        .build());

        var response = controller.status(authentication, "run-1");

        assertEquals(ResponseCode.SUCCESS.getCode(), response.getCode());
        assertEquals("EXPIRED", response.getData().status());
        assertEquals(2, response.getData().eventCount());
        assertEquals(7, response.getData().lastSeq());
    }

    @Test
    void statusExposesPlanningModeFromProto() {
        when(agentDubboService.getStatus(any())).thenReturn(
                AgentRunStatusMessage.newBuilder().setId("run-1").setStatus("EXECUTING")
                        .setPlanningMode("planned").build());
        when(agentDubboService.listEvents(any(ListAgentRunEventsRequest.class))).thenReturn(
                ListAgentRunEventsResponse.newBuilder().build());

        var response = controller.status(authentication, "run-1");

        assertEquals(ResponseCode.SUCCESS.getCode(), response.getCode());
        assertEquals("planned", response.getData().planningMode());
    }

    @Test
    @SuppressWarnings("unchecked")
    void nonAdminRunDetailPlanOmitsOrdinaryPlannerReasoningAndToolParameters() {
        setNonAdmin();
        when(agentDubboService.getRun(any())).thenReturn(
                AgentRunMessage.newBuilder()
                        .setId("run-1")
                        .setStatus("EXECUTING")
                        .setPlanJson(unsafePlanJson())
                        .build());

        var response = controller.get(authentication, "run-1");

        assertEquals(ResponseCode.SUCCESS.getCode(), response.getCode());
        assertSafeNonAdminPlan((Map<String, Object>) response.getData().plan());
    }

    @Test
    void malformedEventPayloadNeverEchoesRawInput() {
        setNonAdmin();
        when(agentDubboService.listEvents(any(ListAgentRunEventsRequest.class))).thenReturn(
                ListAgentRunEventsResponse.newBuilder()
                        .addItems(AgentRunEventMessage.newBuilder()
                                .setRunId("run-1").setSeq(1).setEventType("TOOL_CALL_FINISHED")
                                .setPayloadJson("{broken raw-secret").build())
                        .build());

        var response = controller.events(authentication, "run-1", 0, 20);

        assertEquals(ResponseCode.SUCCESS.getCode(), response.getCode());
        var event = response.getData().items().get(0);
        assertEquals(1, event.schemaVersion());
        assertEquals("agent.event", event.type());
        assertEquals(true, event.durable());
        assertEquals("INVALID_JSON", event.payload().get("value"));
        assertFalse(event.payload().toString().contains("raw-secret"));
    }

    @Test
    void statusHidesFullObservabilityFlagForNonAdmin() {
        setNonAdmin();
        when(agentDubboService.getStatus(any())).thenReturn(
                AgentRunStatusMessage.newBuilder()
                        .setId("run-1")
                        .setStatus("EXECUTING")
                        .setObservabilitySummaryJson("{\"diagnostics\":{\"lastModel\":\"qwen-plus\",\"lastTool\":\"searchWeb\"}}")
                        .setObservabilityFullAvailable(true)
                        .build());

        var response = controller.status(authentication, "run-1");

        assertEquals(ResponseCode.SUCCESS.getCode(), response.getCode());
        assertEquals(false, response.getData().observabilityFullAvailable());
        assertFalse(String.valueOf(response.getData().observabilitySummary()).contains("qwen-plus"));
    }

    @Test
    void resultHidesRecoveryJudgeDecisionIdUnlessAdminDiagnostics() {
        setNonAdmin();
        when(agentDubboService.getResult(any(GetAgentRunResultRequest.class))).thenReturn(
                AgentRunResultMessage.newBuilder()
                        .setId("run-1")
                        .setStatus("COMPLETED")
                        .setPayloadJson("{\"status\":\"PARTIAL\",\"recovery_rationale\":\"need retry\",\"recovery_judge_decision_id\":\"decision-9\"}")
                        .build());

        var response = controller.result(authentication, "run-1");

        assertEquals(ResponseCode.SUCCESS.getCode(), response.getBody().getCode());
        String payload = String.valueOf(response.getBody().getData().payload());
        assertFalse(payload.contains("decision-9"));
        assertFalse(payload.contains("recovery_judge_decision_id"));
        assertFalse(payload.contains("need retry"));
    }

    @Test
    void resultExtendedKeepsRecoveryRationaleButHidesDecisionId() {
        setViewerTier(ObservabilityTier.EXTENDED);
        when(agentDubboService.getResult(any(GetAgentRunResultRequest.class))).thenReturn(
                AgentRunResultMessage.newBuilder()
                        .setId("run-1")
                        .setStatus("COMPLETED")
                        .setPayloadJson("{\"status\":\"PARTIAL\",\"recovery_rationale\":\"need retry\",\"recovery_judge_decision_id\":\"decision-9\"}")
                        .build());

        var response = controller.result(authentication, "run-1");

        String payload = String.valueOf(response.getBody().getData().payload());
        assertTrue(payload.contains("need retry"));
        assertFalse(payload.contains("decision-9"));
    }

    @Test
    void resultAdminKeepsRecoveryJudgeDecisionId() {
        when(agentDubboService.getResult(any(GetAgentRunResultRequest.class))).thenReturn(
                AgentRunResultMessage.newBuilder()
                        .setId("run-1")
                        .setStatus("COMPLETED")
                        .setPayloadJson("{\"status\":\"PARTIAL\",\"recovery_rationale\":\"need retry\",\"recovery_judge_decision_id\":\"decision-9\"}")
                        .build());

        var response = controller.result(authentication, "run-1");

        String payload = String.valueOf(response.getBody().getData().payload());
        assertTrue(payload.contains("decision-9"));
        assertTrue(payload.contains("need retry"));
    }

    @Test
    void creditsBasicReturnsTotalsWithoutRecords() {
        setViewerTier(ObservabilityTier.BASIC);
        when(agentDubboService.getRunCredits(any(GetAgentRunCreditsRequest.class))).thenReturn(creditsMessage());

        var response = controller.runCredits(authentication, "run-1");

        assertEquals(ResponseCode.SUCCESS.getCode(), response.getCode());
        assertEquals("12.5", response.getData().totalCredits());
        assertTrue(response.getData().records().isEmpty());
        assertEquals(2, response.getData().summary().pendingCount());
        assertNull(response.getData().summary().immediateCount());
    }

    @Test
    void creditsStandardReturnsRecordsWithoutCostAmount() {
        setViewerTier(ObservabilityTier.STANDARD);
        when(agentDubboService.getRunCredits(any(GetAgentRunCreditsRequest.class))).thenReturn(creditsMessage());

        var response = controller.runCredits(authentication, "run-1");

        assertEquals(1, response.getData().records().size());
        assertEquals("qwen-plus", response.getData().records().get(0).model());
        assertNull(response.getData().records().get(0).costAmount());
        assertNull(response.getData().records().get(0).reason());
        assertEquals(1, response.getData().summary().immediateCount());
    }

    @Test
    void creditsExtendedReturnsCostAmount() {
        setViewerTier(ObservabilityTier.EXTENDED);
        when(agentDubboService.getRunCredits(any(GetAgentRunCreditsRequest.class))).thenReturn(creditsMessage());

        var response = controller.runCredits(authentication, "run-1");

        assertEquals("0.012", response.getData().records().get(0).costAmount());
        assertEquals("provider-cost", response.getData().records().get(0).reason());
    }

    @Test
    void securitySensitiveRoutesRemainRegisteredAtCompatiblePaths() {
        assertGetRoute(AgentObservabilityController.class, "diagnosticReadCapabilities",
                "/api/agent/diagnostics/read-capabilities");
        assertGetRoute(AgentArtifactController.class, "snapshotParts", "/api/agent/runs/{runId}/snapshot/parts");
        assertGetRoute(AgentArtifactController.class, "snapshotPart", "/api/agent/runs/{runId}/snapshot/parts/{partIndex}");
        assertGetRoute(AgentObservabilityController.class, "events", "/api/agent/runs/{runId}/events");
        assertGetRoute(AgentObservabilityController.class, "timeline", "/api/agent/runs/{runId}/timeline");
        assertGetRoute(AgentController.class, "result", "/api/agent/runs/{runId}/result");
        assertGetRoute(AgentObservabilityController.class, "observabilityFull", "/api/agent/runs/{runId}/observability/full");
        assertGetRoute(AgentObservabilityController.class, "traces", "/api/agent/runs/{runId}/traces");
        assertGetRoute(AgentObservabilityController.class, "traceDetail", "/api/agent/runs/{runId}/traces/{traceId}");
        assertGetRoute(AgentObservabilityController.class, "traceFullParts", "/api/agent/runs/{runId}/traces/{traceId}/full/parts");
        assertGetRoute(AgentObservabilityController.class, "traceFullPart", "/api/agent/runs/{runId}/traces/{traceId}/full/parts/{partIndex}");
    }

    private void setNonAdmin() {
        setViewerTier(ObservabilityTier.BASIC);
    }

    private void setViewerTier(ObservabilityTier tier) {
        User nonAdmin = new User();
        nonAdmin.setUserId(99L);
        nonAdmin.setUserType(1);
        nonAdmin.setPermissionOverridesJson("{\"observabilityTier\":\"" + tier.wireName() + "\"}");
        when(authService.getUserByUsername("admin")).thenReturn(nonAdmin);
    }

    private GetAgentRunCreditsResponse creditsMessage() {
        return GetAgentRunCreditsResponse.newBuilder()
                .setRunId("run-1")
                .setOwnerUserId("99")
                .setTotalCredits("12.5")
                .setCurrency("USD")
                .addRecords(AgentRunCreditRecordMessage.newBuilder()
                        .setCallId("llm-1")
                        .setModel("qwen-plus")
                        .setCostAmount("0.012")
                        .setCreditDelta("1")
                        .setReason("provider-cost")
                        .setSettlementStatus("SETTLED")
                        .build())
                .setSummary(AgentRunCreditSettlementSummaryMessage.newBuilder()
                        .setImmediateCount(1)
                        .setPendingCount(2)
                        .setTotalCredits("12.5")
                        .setCurrency("USD")
                        .build())
                .build();
    }

    private String unsafePlanJson() {
        return """
                {
                  "analysis":"full planner reasoning",
                  "executionMode":"DAG",
                  "strategy":{"reasoning":"nested strategy reasoning"},
                  "extractedEntities":["沪深300",{"reasoning":"nested entity reasoning"}],
                  "items":[{
                    "id":"todo-1","sequence":1,"type":"TOOL_CALL","toolName":"searchIndex",
                    "description":"查询指数公开信息",
                    "dependsOn":["todo-0",{"params":{"keyword":"nested dependency query"}}],
                    "parallelizable":true,
                    "params":{"keyword":"private business query"},
                    "reasoning":"full todo reasoning"
                  }]
                }
                """;
    }

    @SuppressWarnings("unchecked")
    private void assertSafeNonAdminPlan(Map<String, Object> plan) {
        assertNotNull(plan);
        assertEquals("DAG", plan.get("executionMode"));
        assertFalse(plan.containsKey("strategy"));
        assertEquals(java.util.List.of("沪深300"), plan.get("extractedEntities"));
        assertFalse(plan.containsKey("analysis"));
        Map<String, Object> item = (Map<String, Object>) ((java.util.List<?>) plan.get("items")).get(0);
        assertEquals("查询指数公开信息", item.get("description"));
        assertEquals("searchIndex", item.get("toolName"));
        assertEquals(java.util.List.of("todo-0"), item.get("dependsOn"));
        assertFalse(item.containsKey("params"));
        assertFalse(item.containsKey("reasoning"));
        assertFalse(plan.toString().contains("private business query"));
        assertFalse(plan.toString().contains("nested dependency query"));
        assertFalse(plan.toString().contains("nested strategy reasoning"));
        assertFalse(plan.toString().contains("nested entity reasoning"));
        assertFalse(plan.toString().contains("full planner reasoning"));
        assertFalse(plan.toString().contains("full todo reasoning"));
    }

    private static void assertGetRoute(Class<?> controllerType, String methodName, String expectedPath) {
        var method = java.util.Arrays.stream(controllerType.getDeclaredMethods())
                .filter(candidate -> candidate.getName().equals(methodName))
                .findFirst()
                .orElseThrow();
        GetMapping mapping = method.getAnnotation(GetMapping.class);
        assertNotNull(mapping);
        assertTrue(java.util.Arrays.asList(mapping.value()).contains(expectedPath));
    }

    private static GetAgentCallDetailResponse okCallDetail(String type,
                                                          String traceJson,
                                                          String detailJson,
                                                          String rawContent,
                                                          String rawMeta) {
        return GetAgentCallDetailResponse.newBuilder()
                .setSuccess(true)
                .setErrorCode("OK")
                .setType(type)
                .setObservabilityTraceJson(traceJson)
                .setDetailJson(detailJson)
                .setRawContentJson(rawContent)
                .setRawMetaJson(rawMeta)
                .build();
    }

    private AgentController controllerWithResolver(UserCapabilityResolver customResolver) {
        AgentController custom = new AgentController(
                new AgentAuthSupport(authService, customResolver),
                creditGateway,
                objectMapper,
                runResultCacheService,
                new AgentTracePartsService(),
                new AgentTimelineMergeService(objectMapper),
                mock(ExperimentResultMetricAssembler.class),
                customResolver);
        ReflectionTestUtils.setField(custom, "agentDubboServiceLangchain", agentDubboService);
        ReflectionTestUtils.setField(custom, "externalInfoDubboService", externalInfoDubboService);
        return custom;
    }

    @SuppressWarnings("unchecked")
    private static UserCapabilityResolver closedRagResolver() {
        ObjectProvider<ConfigProfileService> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(null);
        return new UserCapabilityResolver(new ObjectMapper(), provider, false, "");
    }

    private void stubCatalog(DynamicChannelDescriptor... descriptors) {
        when(externalInfoDubboService.listExternalChannels(any(ListExternalChannelsRequest.class)))
                .thenAnswer(invocation -> {
                    ListExternalChannelsRequest request = invocation.getArgument(0);
                    String family = request.getChannelFamily();
                    ListExternalChannelsResponse.Builder builder = ListExternalChannelsResponse.newBuilder();
                    for (DynamicChannelDescriptor descriptor : descriptors) {
                        if (family == null || family.isBlank()
                                || family.equalsIgnoreCase(descriptor.getChannelFamily())) {
                            builder.addChannels(descriptor);
                        }
                    }
                    return builder.build();
                });
    }

    private static DynamicChannelDescriptor protoDescriptor(String id, String family, boolean available) {
        return DynamicChannelDescriptor.newBuilder()
                .setChannelId(id)
                .setChannelFamily(family)
                .setScopeType("backend_channel")
                .setName(id)
                .setDesc("")
                .setAvailable(available)
                .build();
    }

    private static AgentRunCreateRequest createRequestWithConfig(AgentRunCreateConfig config) {
        return new AgentRunCreateRequest("hello", null, config, null,
                null, null, null, null, null, null, null, null, null, null);
    }

    private static AgentRunCreateRequest createRequestWithContext(Map<String, Object> context) {
        return new AgentRunCreateRequest("hello", context, null, null,
                null, null, null, null, null, null, null, null, null, null);
    }

    private static AgentRunCreateConfig webSearchConfig(boolean enabled, List<String> sources) {
        return new AgentRunCreateConfig(
                null,
                new AgentRunCreateConfig.WebSearch(enabled, sources),
                null,
                null);
    }

    @SuppressWarnings("unchecked")
    private static UserCapabilityResolver liveResolver() {
        ObjectProvider<ConfigProfileService> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(null);
        return new UserCapabilityResolver(new ObjectMapper(), provider, true, "");
    }

    private static byte[] gunzip(byte[] compressed) throws Exception {
        try (GZIPInputStream gzip = new GZIPInputStream(new ByteArrayInputStream(compressed));
             ByteArrayOutputStream out = new ByteArrayOutputStream()) {
            gzip.transferTo(out);
            return out.toByteArray();
        }
    }
}
