package world.willfrog.agentlangchain.facade;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.dubbo.rpc.RpcException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.test.util.ReflectionTestUtils;
import world.willfrog.agent.platform.capability.AgentPermissionDeniedException;
import world.willfrog.agent.platform.capability.AgentSourceInvalidException;
import world.willfrog.agent.platform.capability.UserCapabilities;
import world.willfrog.agent.platform.capability.UserCapabilityResolver;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.agent.platform.mapper.AgentRunMapper;
import world.willfrog.agent.platform.model.AgentRunStatus;
import world.willfrog.agent.platform.service.AgentCreditService;
import world.willfrog.agent.platform.service.AgentModelCatalogService;
import world.willfrog.agent.platform.service.AgentRunEventService;
import world.willfrog.agentlangchain.control.dualpool.DualPoolRunAdmissionRegistry;
import world.willfrog.agentlangchain.control.dualpool.SchedulerVersionPolicy;
import world.willfrog.agentlangchain.execution.LangchainLinearRunPipeline;
import world.willfrog.agentlangchain.extension.AdmissionDecision;
import world.willfrog.agentlangchain.extension.RunAdmissionExtension;
import world.willfrog.alphafrogmicro.agent.idl.CreateAgentRunRequest;
import world.willfrog.alphafrogmicro.common.dao.user.UserDao;
import world.willfrog.alphafrogmicro.common.pojo.user.User;
import world.willfrog.alphafrogmicro.externalinfo.idl.DynamicChannelDescriptor;
import world.willfrog.alphafrogmicro.externalinfo.idl.ExternalInfoDubboService;
import world.willfrog.alphafrogmicro.externalinfo.idl.ListExternalChannelsRequest;
import world.willfrog.alphafrogmicro.externalinfo.idl.ListExternalChannelsResponse;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class AgentLangchainRunServiceSourceValidationTest {

    private static final String GENERATION = "gen-" + "b".repeat(64);
    private static final long USER_ID = 1001L;

    @Mock
    private ObjectProvider<AgentRunEventService> eventServiceProvider;
    @Mock
    private ObjectProvider<LangchainLinearRunPipeline> pipelineProvider;
    @Mock
    private AgentRunEventService eventService;
    @Mock
    private LangchainLinearRunPipeline pipeline;
    @Mock
    private AgentRunMapper runMapper;
    @Mock
    private AgentCreditService creditService;
    @Mock
    private UserDao userDao;
    @Mock
    private SchedulerVersionPolicy schedulerVersionPolicy;
    @Mock
    private DualPoolRunAdmissionRegistry dualPoolRunAdmissionRegistry;
    @Mock
    private RunAdmissionExtension runAdmissionExtension;
    @Mock
    private UserCapabilityResolver userCapabilityResolver;
    @Mock
    private AgentModelCatalogService modelCatalogService;
    @Mock
    private ExternalInfoDubboService externalInfoDubboService;

    private final ObjectMapper objectMapper = new ObjectMapper();
    private AgentLangchainRunService runService;
    private User user;
    private UserCapabilities capabilities;

    @BeforeEach
    void setUp() {
        user = new User();
        user.setUserId(USER_ID);
        capabilities = UserCapabilities.builder()
                .allowCustomProvider(true)
                .allowedSearchSources(List.of("external_info"))
                .allowedRetrievalSources(List.of("announcement", "research_report"))
                .build();

        lenient().when(eventServiceProvider.getIfAvailable()).thenReturn(eventService);
        lenient().when(pipelineProvider.getIfAvailable()).thenReturn(pipeline);
        lenient().when(userDao.getUserById(USER_ID)).thenReturn(user);
        lenient().when(creditService.hasPositiveCredit(String.valueOf(USER_ID))).thenReturn(true);
        lenient().when(userCapabilityResolver.resolve(any(User.class))).thenReturn(capabilities);
        lenient().when(userCapabilityResolver.isTestCaptureUser(any(), nullable(String.class))).thenReturn(false);
        lenient().when(userCapabilityResolver.isRagOpenFor(any(User.class))).thenReturn(true);
        lenient().when(schedulerVersionPolicy.versionForNewRun()).thenReturn(SchedulerVersionPolicy.DUAL_POOL_V2);
        lenient().when(schedulerVersionPolicy.isDualPoolFamily(anyString()))
                .thenAnswer(invocation -> SchedulerVersionPolicy.DUAL_POOL_V2.equals(invocation.getArgument(0)));
        lenient().when(dualPoolRunAdmissionRegistry.admitNewRun(anyString(), anyString())).thenReturn(true);
        lenient().when(runAdmissionExtension.admitRequestContext(any(), any(), any())).thenAnswer(invocation ->
                AdmissionDecision.admittedWithoutFixture(invocation.getArgument(0),
                        invocation.getArgument(1), invocation.getArgument(2)));

        runService = new AgentLangchainRunService(eventServiceProvider, pipelineProvider, runMapper,
                creditService, userDao,
                world.willfrog.agentlangchain.gateway.GatewayTestFixtures.withIdentity(runMapper, "stable", GENERATION),
                schedulerVersionPolicy, dualPoolRunAdmissionRegistry, runAdmissionExtension,
                userCapabilityResolver, modelCatalogService, objectMapper);
        ReflectionTestUtils.setField(runService, "externalInfoDubboService", externalInfoDubboService);
    }

    @Test
    void validRequestWithoutSourcesAutoFillsAndWritesNormalizedConfigBack() throws Exception {
        stubCatalog(channel("external_info", "WEB_SEARCH", "backend_channel", true),
                channel("announcement", "KNOWLEDGE_BASE", "doc_type", true),
                channel("research_report", "KNOWLEDGE_BASE", "doc_type", true));
        stubSuccessfulCreation();

        String original = "{\"config\":{\"model\":\"gpt-5\",\"webSearch\":{\"enabled\":true},"
                + "\"smartRetrieval\":{\"enabled\":true}},\"provider\":\"openrouter\"}";

        runService.createRun(request(original));

        String capturedContext = captureCreatedContext();
        JsonNode root = objectMapper.readTree(capturedContext);
        assertEquals("gpt-5", root.path("config").path("model").asText());
        assertEquals("openrouter", root.path("provider").asText());
        assertTrue(root.path("config").path("webSearch").path("enabled").asBoolean());
        assertEquals(List.of("external_info"), textList(root.path("config").path("webSearch").path("sources")));
        assertTrue(root.path("config").path("smartRetrieval").path("enabled").asBoolean());
        assertEquals(List.of("announcement", "research_report"),
                textList(root.path("config").path("smartRetrieval").path("sources")));

        ArgumentCaptor<ListExternalChannelsRequest> catalogRequest =
                ArgumentCaptor.forClass(ListExternalChannelsRequest.class);
        verify(externalInfoDubboService, org.mockito.Mockito.times(2))
                .listExternalChannels(catalogRequest.capture());
        List<String> requestedFamilies = catalogRequest.getAllValues().stream()
                .map(ListExternalChannelsRequest::getChannelFamily)
                .toList();
        assertEquals(List.of("WEB_SEARCH", "KNOWLEDGE_BASE"), requestedFamilies);
        verify(pipeline).launchAsync(any(AgentRun.class));
    }

    @Test
    void smartRetrievalSnakeCaseIsValidatedAndWrittenBackKeepingShape() throws Exception {
        stubCatalog(channel("announcement", "KNOWLEDGE_BASE", "doc_type", true),
                channel("research_report", "KNOWLEDGE_BASE", "doc_type", true));
        stubSuccessfulCreation();

        String original = "{\"config\":{\"model\":\"gpt-5\",\"smart_retrieval\":{\"enabled\":true,"
                + "\"sources\":[\"announcement\",\"announcement\"]}}}";

        runService.createRun(request(original));

        JsonNode root = objectMapper.readTree(captureCreatedContext());
        JsonNode section = root.path("config").path("smart_retrieval");
        assertTrue(section.path("enabled").asBoolean());
        assertEquals(List.of("announcement"), textList(section.path("sources")));
        assertTrue(root.path("config").path("smartRetrieval").isMissingNode(), "不得额外新增 camelCase 分区");
    }

    @Test
    void webSearchExplicitEmptySourcesIsRejectedAsInvalid() {
        stubCatalog(channel("external_info", "WEB_SEARCH", "backend_channel", true));
        CreateAgentRunRequest request = request(
                "{\"config\":{\"model\":\"gpt-5\",\"webSearch\":{\"enabled\":true,\"sources\":[]}}}");

        assertThrows(AgentSourceInvalidException.class, () -> runService.createRun(request));

        verifyNoInteractions(eventService);
        verify(pipeline, never()).launchAsync(any());
    }

    @Test
    void smartRetrievalExplicitEmptySourcesIsRejectedAsInvalid() {
        stubCatalog(channel("announcement", "KNOWLEDGE_BASE", "doc_type", true));
        CreateAgentRunRequest request = request(
                "{\"config\":{\"smartRetrieval\":{\"enabled\":true,\"sources\":[]}}}");

        assertThrows(AgentSourceInvalidException.class, () -> runService.createRun(request));

        verifyNoInteractions(eventService);
        verify(pipeline, never()).launchAsync(any());
    }

    @Test
    void nonexistentSourceIsRejectedAsInvalid() {
        stubCatalog(channel("external_info", "WEB_SEARCH", "backend_channel", true));
        CreateAgentRunRequest request = request(
                "{\"config\":{\"webSearch\":{\"enabled\":true,\"sources\":[\"missing_source\"]}}}");

        assertThrows(AgentSourceInvalidException.class, () -> runService.createRun(request));

        verifyNoInteractions(eventService);
        verify(pipeline, never()).launchAsync(any());
    }

    @Test
    void unavailableSourceIsRejectedAsInvalid() {
        stubCatalog(channel("announcement", "KNOWLEDGE_BASE", "doc_type", false));
        CreateAgentRunRequest request = request(
                "{\"config\":{\"smartRetrieval\":{\"enabled\":true,\"sources\":[\"announcement\"]}}}");

        assertThrows(AgentSourceInvalidException.class, () -> runService.createRun(request));

        verifyNoInteractions(eventService);
        verify(pipeline, never()).launchAsync(any());
    }

    @Test
    void unauthorizedSourceIsRejectedAsPermissionDenied() {
        capabilities = UserCapabilities.builder()
                .allowCustomProvider(true)
                .allowedSearchSources(List.of())
                .allowedRetrievalSources(List.of())
                .build();
        when(userCapabilityResolver.resolve(any(User.class))).thenReturn(capabilities);
        stubCatalog(channel("external_info", "WEB_SEARCH", "backend_channel", true));
        CreateAgentRunRequest request = request(
                "{\"config\":{\"webSearch\":{\"enabled\":true,\"sources\":[\"external_info\"]}}}");

        assertThrows(AgentPermissionDeniedException.class, () -> runService.createRun(request));

        verifyNoInteractions(eventService);
        verify(pipeline, never()).launchAsync(any());
    }

    @Test
    void ragClosedWithSmartRetrievalEnabledIsRejectedAsPermissionDenied() {
        when(userCapabilityResolver.isRagOpenFor(any(User.class))).thenReturn(false);
        CreateAgentRunRequest request = request(
                "{\"config\":{\"smartRetrieval\":{\"enabled\":true,\"sources\":[\"announcement\"]}}}");

        assertThrows(AgentPermissionDeniedException.class, () -> runService.createRun(request));

        verifyNoInteractions(eventService);
        verifyNoInteractions(externalInfoDubboService);
        verify(pipeline, never()).launchAsync(any());
    }

    @Test
    void webSearchOnlyWhenRagClosedDoesNotQueryKnowledgeBaseFamily() {
        when(userCapabilityResolver.isRagOpenFor(any(User.class))).thenReturn(false);
        stubCatalog(channel("external_info", "WEB_SEARCH", "backend_channel", true));
        stubSuccessfulCreation();

        runService.createRun(request("{\"config\":{\"webSearch\":{\"enabled\":true}}}"));

        ArgumentCaptor<ListExternalChannelsRequest> catalogRequest =
                ArgumentCaptor.forClass(ListExternalChannelsRequest.class);
        verify(externalInfoDubboService).listExternalChannels(catalogRequest.capture());
        assertEquals("WEB_SEARCH", catalogRequest.getValue().getChannelFamily());
    }

    @Test
    void smartRetrievalOnlyQueriesKnowledgeBaseFamily() {
        stubCatalog(channel("announcement", "KNOWLEDGE_BASE", "doc_type", true));
        stubSuccessfulCreation();

        runService.createRun(request("{\"config\":{\"smartRetrieval\":{\"enabled\":true}}}"));

        ArgumentCaptor<ListExternalChannelsRequest> catalogRequest =
                ArgumentCaptor.forClass(ListExternalChannelsRequest.class);
        verify(externalInfoDubboService).listExternalChannels(catalogRequest.capture());
        assertEquals("KNOWLEDGE_BASE", catalogRequest.getValue().getChannelFamily());
    }

    @Test
    void catalogRpcFailureFailsClosedWithoutCreatingRun() {
        when(externalInfoDubboService.listExternalChannels(any(ListExternalChannelsRequest.class)))
                .thenThrow(new RpcException("外部资讯服务调用失败"));
        CreateAgentRunRequest request = request(
                "{\"config\":{\"webSearch\":{\"enabled\":true}}}");

        IllegalStateException thrown = assertThrows(IllegalStateException.class,
                () -> runService.createRun(request));

        assertEquals("无法获取渠道目录，暂不能校验来源", thrown.getMessage());
        verifyNoInteractions(eventService);
        verify(pipeline, never()).launchAsync(any());
        verifyNoInteractions(runMapper);
    }

    @Test
    void missingCatalogServiceFailsClosedWithoutCreatingRun() {
        ReflectionTestUtils.setField(runService, "externalInfoDubboService", null);
        CreateAgentRunRequest request = request(
                "{\"config\":{\"smartRetrieval\":{\"enabled\":true}}}");

        IllegalStateException thrown = assertThrows(IllegalStateException.class,
                () -> runService.createRun(request));

        assertEquals("无法获取渠道目录，暂不能校验来源", thrown.getMessage());
        verifyNoInteractions(eventService);
    }

    @Test
    void emptyAndModelOnlyContextValidateAsAllOffAndPassThroughUnchanged() {
        stubSuccessfulCreation();

        runService.createRun(request(""));

        assertEquals("", captureCreatedContext());
        verifyNoInteractions(externalInfoDubboService);

        String modelOnly = "{\"config\":{\"model\":\" gpt-5@openrouter \"}}";
        resetCreatedEventStubbing();
        runService.createRun(request(modelOnly));

        assertEquals(modelOnly, captureCreatedContext());
        verifyNoInteractions(externalInfoDubboService);
    }

    private void resetCreatedEventStubbing() {
        // 同一测试里第二次创建需要重新登记返回；clearInvocations 保留 stub。
        org.mockito.Mockito.clearInvocations(eventService);
    }

    private void stubCatalog(DynamicChannelDescriptor... channels) {
        ListExternalChannelsResponse.Builder builder = ListExternalChannelsResponse.newBuilder();
        for (DynamicChannelDescriptor channel : channels) {
            builder.addChannels(channel);
        }
        ListExternalChannelsResponse response = builder.build();
        lenient().when(externalInfoDubboService.listExternalChannels(any(ListExternalChannelsRequest.class)))
                .thenReturn(response);
    }

    private static DynamicChannelDescriptor channel(String id, String family, String scopeType, boolean available) {
        return DynamicChannelDescriptor.newBuilder()
                .setChannelId(id)
                .setChannelFamily(family)
                .setScopeType(scopeType)
                .setName(id)
                .setAvailable(available)
                .build();
    }

    private void stubSuccessfulCreation() {
        AgentRun run = new AgentRun();
        run.setId("run-created");
        run.setUserId(String.valueOf(USER_ID));
        run.setStatus(AgentRunStatus.RECEIVED);
        lenient().when(eventService.createRun(anyString(), anyString(), any(), any(), any(), any(),
                anyBoolean(), any(), anyInt(), anyBoolean(), any(), anyString(), anyString(), any(),
                anyString(), anyBoolean(), anyBoolean(), any(), any(), any())).thenReturn(
                new AgentRunEventService.RunCreation(run, true));
    }

    private String captureCreatedContext() {
        ArgumentCaptor<String> contextCaptor = ArgumentCaptor.forClass(String.class);
        verify(eventService).createRun(eq(String.valueOf(USER_ID)), eq("分析"), contextCaptor.capture(),
                any(), any(), any(), anyBoolean(), any(), anyInt(), anyBoolean(), any(),
                anyString(), anyString(), any(), anyString(), anyBoolean(), anyBoolean(), any(), any(), any());
        return contextCaptor.getValue();
    }

    private static List<String> textList(JsonNode arrayNode) {
        java.util.ArrayList<String> result = new java.util.ArrayList<>();
        if (arrayNode != null && arrayNode.isArray()) {
            arrayNode.forEach(node -> result.add(node.asText()));
        }
        return result;
    }

    private CreateAgentRunRequest request(String contextJson) {
        return CreateAgentRunRequest.newBuilder()
                .setUserId(String.valueOf(USER_ID))
                .setMessage("分析")
                .setContextJson(contextJson)
                .setGenerateArtifacts(false)
                .build();
    }
}
