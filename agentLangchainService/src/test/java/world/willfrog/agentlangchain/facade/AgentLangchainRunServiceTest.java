package world.willfrog.agentlangchain.facade;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.beans.factory.ObjectProvider;
import com.fasterxml.jackson.databind.ObjectMapper;
import world.willfrog.agent.platform.capability.AgentPermissionDeniedException;
import world.willfrog.agent.platform.capability.UserCapabilities;
import world.willfrog.agent.platform.capability.UserCapabilityResolver;
import world.willfrog.alphafrogmicro.common.pojo.user.User;

import java.lang.reflect.Method;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.agent.platform.mapper.AgentRunMapper;
import world.willfrog.agent.platform.model.AgentRunStatus;
import world.willfrog.agent.platform.service.AgentCreditService;
import world.willfrog.agent.platform.service.AgentModelCatalogService;
import world.willfrog.agent.platform.service.AgentRunEventService;
import world.willfrog.agentlangchain.extension.AdmissionDecision;
import world.willfrog.agentlangchain.extension.RunAdmissionExtension;
import world.willfrog.agentlangchain.execution.LangchainLinearRunPipeline;
import world.willfrog.agentlangchain.control.LangchainRunRejectedException;
import world.willfrog.agentlangchain.control.dualpool.DualPoolRunAdmissionRegistry;
import world.willfrog.agentlangchain.control.dualpool.SchedulerVersionPolicy;
import world.willfrog.alphafrogmicro.agent.idl.CreateAgentRunRequest;
import world.willfrog.alphafrogmicro.common.dao.user.UserDao;
import world.willfrog.alphafrogmicro.common.deployment.DeploymentIdentity;
import world.willfrog.alphafrogmicro.common.deployment.DeploymentIdentityProvider;
import world.willfrog.alphafrogmicro.common.lane.LaneContext;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class AgentLangchainRunServiceTest {

    private static final String GENERATION = "gen-" + "a".repeat(64);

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
    private DeploymentIdentityProvider deploymentIdentityProvider;
    @Mock
    private SchedulerVersionPolicy schedulerVersionPolicy;
    @Mock
    private DualPoolRunAdmissionRegistry dualPoolRunAdmissionRegistry;
    /** 创建前的受理入口用替身：默认构建里没有验收实现，这里按「请求原样放行、不带任何控制记录」回答。 */
    @Mock
    private RunAdmissionExtension runAdmissionExtension;
    @Mock
    private AgentModelCatalogService modelCatalogService;

    private AgentLangchainRunService runService;
    private UserCapabilityResolver userCapabilityResolver;

    @BeforeEach
    void setUp() {
        userCapabilityResolver = mock(UserCapabilityResolver.class);
        UserCapabilities defaultCaps = defaultCapabilities();
        lenient().when(userCapabilityResolver.resolve(nullable(User.class))).thenReturn(defaultCaps);
        lenient().when(userCapabilityResolver.isTestCaptureUser(any(), nullable(String.class))).thenReturn(false);
        runService = new AgentLangchainRunService(eventServiceProvider, pipelineProvider, runMapper,
                creditService, userDao,
                world.willfrog.agentlangchain.gateway.GatewayTestFixtures.
                        withIdentity(runMapper, "stable", GENERATION),
                schedulerVersionPolicy, dualPoolRunAdmissionRegistry, runAdmissionExtension,
                userCapabilityResolver, modelCatalogService, new ObjectMapper());
        lenient().when(runAdmissionExtension.admitRequestContext(any(), any(), any())).thenAnswer(invocation ->
                AdmissionDecision.admittedWithoutFixture(invocation.getArgument(0),
                        invocation.getArgument(1), invocation.getArgument(2)));
        lenient().when(schedulerVersionPolicy.versionForNewRun())
                .thenReturn(SchedulerVersionPolicy.DUAL_POOL_V2);
        // 版本家族判断按版本名如实回答：假的策略不能把双池版本说成不是双池，否则这里测的就不是创建路径了。
        lenient().when(schedulerVersionPolicy.isDualPoolFamily(anyString()))
                .thenAnswer(invocation -> SchedulerVersionPolicy.DUAL_POOL_V2
                        .equals(invocation.getArgument(0)));
        // 创建成功后要过业务准入这一关：默认放行，专门测拒绝的用例再单独改这一条。
        lenient().when(dualPoolRunAdmissionRegistry.admitNewRun(anyString(), anyString()))
                .thenReturn(true);
        lenient().when(creditService.hasPositiveCredit(anyString())).thenReturn(true);
        lenient().when(deploymentIdentityProvider.current())
                .thenReturn(new DeploymentIdentity("stable", GENERATION));
    }

    @Test
    void createRunLaunchesLinearPipeline() {
        when(eventServiceProvider.getIfAvailable()).thenReturn(eventService);
        when(pipelineProvider.getIfAvailable()).thenReturn(pipeline);

        AgentRun run = new AgentRun();
        run.setId("run123");
        run.setUserId("u1");
        run.setStatus(AgentRunStatus.RECEIVED);
        when(eventService.createRun(anyString(), anyString(), any(), any(), any(), any(),
                anyBoolean(), any(), anyInt(), anyBoolean(), any(), anyString(), anyString(), any(),
                anyString(), anyBoolean(), anyBoolean(), any(), any(), any())).thenReturn(
                new AgentRunEventService.RunCreation(run, true));
        CreateAgentRunRequest request = CreateAgentRunRequest.newBuilder()
                .setUserId("u1")
                .setMessage("analyze stocks")
                .setDeploymentId("stable")
                .setDeploymentGenerationId(GENERATION)
                .setGenerateArtifacts(true)
                .build();

        LaneContext.setTrafficScopeId("lane-a");
        var message = runService.createRun(request);
        LaneContext.clear();
        assertEquals("run123", message.getId());
        verify(eventService).createRun(eq("u1"), eq("analyze stocks"), any(), any(), any(), any(),
                anyBoolean(), any(), anyInt(), anyBoolean(), any(), eq("stable"), eq(GENERATION), eq("lane-a"),
                eq(SchedulerVersionPolicy.DUAL_POOL_V2), eq(true), anyBoolean(), any(), any(), any());
        verify(pipeline).launchAsync(run);
    }

    @Test
    void dualPoolRunFreezesItsVersionAndLaunchesPipeline() {
        when(dualPoolRunAdmissionRegistry.admitNewRun(eq("run-dual"), anyString())).thenReturn(true);
        when(eventServiceProvider.getIfAvailable()).thenReturn(eventService);
        when(pipelineProvider.getIfAvailable()).thenReturn(pipeline);
        AgentRun run = new AgentRun();
        run.setId("run-dual");
        run.setUserId("u1");
        run.setSchedulerVersion(SchedulerVersionPolicy.DUAL_POOL_V2);
        run.setStatus(AgentRunStatus.RECEIVED);
        when(eventService.createRun(anyString(), anyString(), any(), any(), any(), any(),
                anyBoolean(), any(), anyInt(), anyBoolean(), any(), anyString(), anyString(), any(),
                eq(SchedulerVersionPolicy.DUAL_POOL_V2), anyBoolean(), anyBoolean(), any(), any(), any())).thenReturn(
                new AgentRunEventService.RunCreation(run, true));

        runService.createRun(CreateAgentRunRequest.newBuilder()
                .setUserId("u1")
                .setMessage("dual pool")
                .build());

        verify(dualPoolRunAdmissionRegistry).admitNewRun(eq("run-dual"), anyString());
        verify(pipeline).launchAsync(run);
    }

    @Test
    void startupResidueRejectionHappensBeforeAnyRunIsCreated() {
        when(eventServiceProvider.getIfAvailable()).thenReturn(eventService);
        when(pipelineProvider.getIfAvailable()).thenReturn(pipeline);
        when(dualPoolRunAdmissionRegistry.startupResidueBlockedFor(anyString())).thenReturn(true);

        CreateAgentRunRequest request = CreateAgentRunRequest.newBuilder()
                .setUserId("u1")
                .setMessage("analyze stocks")
                .setDeploymentId("stable")
                .setDeploymentGenerationId(GENERATION)
                .build();

        assertThrows(LangchainRunRejectedException.class, () -> runService.createRun(request));
        verify(eventService, never()).createRun(anyString(), anyString(), any(), any(), any(), any(),
                anyBoolean(), any(), anyInt(), anyBoolean(), any(), anyString(), anyString(), any(),
                anyString(), anyBoolean(), anyBoolean(), any(), any(), any());
        verify(pipeline, never()).launchAsync(any());
    }

    /**
     * 带了验收测试样例编号但样例用不了：受理入口当场拒绝，既不预留调度名额，也不创建 Run。
     * 「不创建」是硬要求——静默退回普通规划会让一次本该失败的验收看起来跑过了。
     */
    @Test
    void rejectedAcceptanceFixtureStopsBeforeAnyRunIsCreated() {
        when(eventServiceProvider.getIfAvailable()).thenReturn(eventService);
        when(runAdmissionExtension.admitRequestContext(any(), any(), any()))
                .thenThrow(new LangchainRunRejectedException("acceptance_fixture_expired: fx-1",
                        "acceptance_fixture_expired"));

        CreateAgentRunRequest request = CreateAgentRunRequest.newBuilder()
                .setUserId("u1")
                .setMessage("acceptance run")
                .setContextJson("{\"acceptanceFixtureId\":\"fx-1\"}")
                .build();

        assertThrows(LangchainRunRejectedException.class, () -> runService.createRun(request));
        // 受理入口拿到的是请求带来的上下文原文，核对用不了就不能换一份上下文去受理。
        verify(runAdmissionExtension).admitRequestContext(eq("{\"acceptanceFixtureId\":\"fx-1\"}"),
                eq("stable"), eq(GENERATION));
        verify(eventService, never()).createRun(anyString(), anyString(), any(), any(), any(), any(),
                anyBoolean(), any(), anyInt(), anyBoolean(), any(), anyString(), anyString(), any(),
                anyString(), anyBoolean(), anyBoolean(), any(), any(), any());
        verify(pipeline, never()).launchAsync(any());
    }

    @Test
    void createRunRequiresUserId() {
        CreateAgentRunRequest request = CreateAgentRunRequest.newBuilder()
                .setMessage("hello")
                .build();
        assertThrows(IllegalArgumentException.class, () -> runService.createRun(request));
    }

    /**
     * 幂等键命中旧 Run 时：本次不启动 pipeline、不占用业务准入名额，为这次临时预留下的名额当场还回去。
     * 同一次请求被重复提交，不应该让模型和工具再跑一遍。
     */
    @Test
    void idempotentReadBackNeverLaunchesThePipelineAgain() {
        when(eventServiceProvider.getIfAvailable()).thenReturn(eventService);
        when(pipelineProvider.getIfAvailable()).thenReturn(pipeline);
        AgentRun existing = new AgentRun();
        existing.setId("run-original");
        existing.setUserId("u1");
        when(eventService.createRun(anyString(), anyString(), any(), any(), any(), any(),
                anyBoolean(), any(), anyInt(), anyBoolean(), any(), anyString(), anyString(), any(),
                anyString(), anyBoolean(), anyBoolean(), any(), any(), any())).thenReturn(
                new AgentRunEventService.RunCreation(existing, false));

        var message = runService.createRun(CreateAgentRunRequest.newBuilder()
                .setUserId("u1")
                .setMessage("analyze stocks")
                .build());

        assertEquals("run-original", message.getId());
        verify(pipeline, never()).launchAsync(any());
        verify(dualPoolRunAdmissionRegistry, never()).admitNewRun(anyString(), anyString());
    }

    @Test
    void createRunIgnoresCallerDeploymentIdentityAndUsesReceivingAgentIdentity() {
        when(eventServiceProvider.getIfAvailable()).thenReturn(eventService);
        AgentRun run = new AgentRun();
        run.setId("run-local");
        run.setUserId("u1");
        when(eventService.createRun(anyString(), anyString(), any(), any(), any(), any(),
                anyBoolean(), any(), anyInt(), anyBoolean(), any(), anyString(), anyString(), any(),
                anyString(), anyBoolean(), anyBoolean(), any(), any(), any())).thenReturn(
                new AgentRunEventService.RunCreation(run, true));
        CreateAgentRunRequest request = CreateAgentRunRequest.newBuilder()
                .setUserId("u1")
                .setMessage("hello")
                .setDeploymentId("beta-test")
                .setDeploymentGenerationId(GENERATION)
                .build();

        runService.createRun(request);
        verify(eventService).createRun(anyString(), anyString(), any(), any(), any(), any(),
                anyBoolean(), any(), anyInt(), anyBoolean(), any(), eq("stable"), eq(GENERATION), isNull(),
                eq(SchedulerVersionPolicy.DUAL_POOL_V2), anyBoolean(), anyBoolean(), any(), any(), any());
        // 受理入口核对用的也是本进程的部署标识与代际，不是请求里自报的那一对；请求没带上下文时传过去的就是空字符串。
        verify(runAdmissionExtension).admitRequestContext(eq(""), eq("stable"), eq(GENERATION));
    }

    @Test
    void describeFailureWalksBlankOuterMessageToCause() {
        RuntimeException cause = new IllegalArgumentException("argument type mismatch");
        org.mybatis.spring.MyBatisSystemException wrapped =
                new org.mybatis.spring.MyBatisSystemException(cause);
        String text = AgentLangchainRunService.describeFailure(wrapped);
        assertTrue(text.contains("MyBatisSystemException"));
        assertTrue(text.contains("argument type mismatch"));
    }

    @Test
    void dualPoolAdmitFailureWritesCauseChainIntoEnqueueFailedEvent() {
        when(schedulerVersionPolicy.versionForNewRun())
                .thenReturn(SchedulerVersionPolicy.DUAL_POOL_V2);
        when(eventServiceProvider.getIfAvailable()).thenReturn(eventService);
        when(pipelineProvider.getIfAvailable()).thenReturn(pipeline);
        AgentRun run = new AgentRun();
        run.setId("run-v2");
        run.setUserId("u1");
        run.setSchedulerVersion(SchedulerVersionPolicy.DUAL_POOL_V2);
        run.setStatus(AgentRunStatus.RECEIVED);
        when(eventService.createRun(anyString(), anyString(), any(), any(), any(), any(),
                anyBoolean(), any(), anyInt(), anyBoolean(), any(), anyString(), anyString(), any(),
                eq(SchedulerVersionPolicy.DUAL_POOL_V2), anyBoolean(), anyBoolean(), any(), any(), any())).thenReturn(
                new AgentRunEventService.RunCreation(run, true));
        org.mybatis.spring.MyBatisSystemException failure =
                new org.mybatis.spring.MyBatisSystemException(
                        new IllegalArgumentException("argument type mismatch"));
        when(dualPoolRunAdmissionRegistry.admitNewRun(eq("run-v2"), anyString())).thenThrow(failure);

        assertThrows(org.mybatis.spring.MyBatisSystemException.class, () ->
                runService.createRun(CreateAgentRunRequest.newBuilder()
                        .setUserId("u1")
                        .setMessage("v2")
                        .build()));

        InOrder order = inOrder(dualPoolRunAdmissionRegistry, eventService);
        order.verify(dualPoolRunAdmissionRegistry).forgetFailedAdmission("run-v2");
        order.verify(eventService).closeUnacceptedCreate(eq("run-v2"), eq("u1"), argThat(reason ->
                String.valueOf(reason).contains("argument type mismatch")));
        verify(pipeline, never()).launchAsync(any());
    }

    @Test
    void endpointNameWithoutPermissionThrowsAgentPermissionDenied() {
        when(eventServiceProvider.getIfAvailable()).thenReturn(eventService);
        AgentPermissionDeniedException thrown = assertThrows(AgentPermissionDeniedException.class, () ->
                runService.createRun(CreateAgentRunRequest.newBuilder()
                        .setUserId("u1")
                        .setMessage("custom")
                        .setEndpointName("openrouter")
                        .setModelName("deepseek/deepseek-v4.1-flash-1017")
                        .build()));
        assertTrue(thrown.deniedFields().contains("endpointName"));
        assertTrue(thrown.deniedFields().contains("modelName"));
        verify(eventService, never()).createRun(anyString(), anyString(), any(), any(), any(), any(),
                anyBoolean(), any(), anyInt(), anyBoolean(), any(), anyString(), anyString(), any(),
                anyString(), anyBoolean(), anyBoolean(), any(), any(), any());
    }

    @Test
    void catalogModelForOrdinaryRoleIsConfirmedAndPassedToRun() {
        when(eventServiceProvider.getIfAvailable()).thenReturn(eventService);
        when(modelCatalogService.listModels()).thenReturn(List.of(
                catalogItem("gpt-5", "openrouter", "gpt-5@openrouter", "standard"),
                catalogItem("o3", "openrouter", "o3@openrouter", "advanced")
        ));
        AgentRun run = new AgentRun();
        run.setId("run-catalog");
        run.setUserId("u1");
        run.setStatus(AgentRunStatus.RECEIVED);
        when(eventService.createRun(anyString(), anyString(), any(), any(), any(), any(),
                anyBoolean(), any(), anyInt(), anyBoolean(), any(), anyString(), anyString(), any(),
                anyString(), anyBoolean(), anyBoolean(), any(), any(), any())).thenReturn(
                new AgentRunEventService.RunCreation(run, true));
        String contextJson = "{\"config\":{\"model\":\" gpt-5@openrouter \"}}";

        runService.createRun(CreateAgentRunRequest.newBuilder()
                .setUserId("u1")
                .setMessage("catalog model")
                .setContextJson(contextJson)
                .setModelName("gpt-5")
                .setEndpointName("openrouter")
                .build());

        verify(eventService).createRun(eq("u1"), eq("catalog model"), eq(contextJson), any(),
                eq("gpt-5"), eq("openrouter"), anyBoolean(), any(), anyInt(), anyBoolean(), any(),
                anyString(), anyString(), any(), anyString(), anyBoolean(), anyBoolean(), any(), any(), any());
    }

    @Test
    void catalogModelWithoutAtMatchesByIdAndUsesCatalogEndpoint() {
        when(eventServiceProvider.getIfAvailable()).thenReturn(eventService);
        when(modelCatalogService.listModels()).thenReturn(List.of(
                catalogItem("gpt-5", "openrouter", "gpt-5@openrouter", "standard")
        ));
        AgentRun run = new AgentRun();
        run.setId("run-catalog-id");
        run.setUserId("u1");
        run.setStatus(AgentRunStatus.RECEIVED);
        when(eventService.createRun(anyString(), anyString(), any(), any(), any(), any(),
                anyBoolean(), any(), anyInt(), anyBoolean(), any(), anyString(), anyString(), any(),
                anyString(), anyBoolean(), anyBoolean(), any(), any(), any())).thenReturn(
                new AgentRunEventService.RunCreation(run, true));

        runService.createRun(CreateAgentRunRequest.newBuilder()
                .setUserId("u1")
                .setMessage("catalog model by id")
                .setContextJson("{\"config\":{\"model\":\"gpt-5\"}}")
                .build());

        verify(eventService).createRun(eq("u1"), eq("catalog model by id"), any(), any(),
                eq("gpt-5"), eq("openrouter"), anyBoolean(), any(), anyInt(), anyBoolean(), any(),
                anyString(), anyString(), any(), anyString(), anyBoolean(), anyBoolean(), any(), any(), any());
    }

    @Test
    void catalogModelOutsideCatalogIsDenied() {
        when(eventServiceProvider.getIfAvailable()).thenReturn(eventService);
        when(modelCatalogService.listModels()).thenReturn(List.of(
                catalogItem("gpt-5", "openrouter", "gpt-5@openrouter", "standard")
        ));

        AgentPermissionDeniedException thrown = assertThrows(AgentPermissionDeniedException.class, () ->
                runService.createRun(CreateAgentRunRequest.newBuilder()
                        .setUserId("u1")
                        .setMessage("unknown catalog model")
                        .setContextJson("{\"config\":{\"model\":\"missing@openrouter\"}}")
                        .setModelName("missing")
                        .setEndpointName("openrouter")
                        .build()));

        assertEquals(List.of("config.model"), thrown.deniedFields());
        verify(eventService, never()).createRun(anyString(), anyString(), any(), any(), any(), any(),
                anyBoolean(), any(), anyInt(), anyBoolean(), any(), anyString(), anyString(), any(),
                anyString(), anyBoolean(), anyBoolean(), any(), any(), any());
    }

    @Test
    void catalogModelAboveAllowedTierIsDenied() {
        when(eventServiceProvider.getIfAvailable()).thenReturn(eventService);
        when(modelCatalogService.listModels()).thenReturn(List.of(
                catalogItem("gpt-5", "openrouter", "gpt-5@openrouter", "standard"),
                catalogItem("o3", "openrouter", "o3@openrouter", "advanced")
        ));

        AgentPermissionDeniedException thrown = assertThrows(AgentPermissionDeniedException.class, () ->
                runService.createRun(CreateAgentRunRequest.newBuilder()
                        .setUserId("u1")
                        .setMessage("advanced catalog model")
                        .setContextJson("{\"config\":{\"model\":\"o3@openrouter\"}}")
                        .setModelName("o3")
                        .setEndpointName("openrouter")
                        .build()));

        assertEquals(List.of("config.model"), thrown.deniedFields());
        verify(eventService, never()).createRun(anyString(), anyString(), any(), any(), any(), any(),
                anyBoolean(), any(), anyInt(), anyBoolean(), any(), anyString(), anyString(), any(),
                anyString(), anyBoolean(), anyBoolean(), any(), any(), any());
    }

    @Test
    void catalogModelWithMismatchedRequestModelNameIsDenied() {
        when(eventServiceProvider.getIfAvailable()).thenReturn(eventService);
        when(modelCatalogService.listModels()).thenReturn(List.of(
                catalogItem("gpt-5", "openrouter", "gpt-5@openrouter", "standard")
        ));

        AgentPermissionDeniedException thrown = assertThrows(AgentPermissionDeniedException.class, () ->
                runService.createRun(CreateAgentRunRequest.newBuilder()
                        .setUserId("u1")
                        .setMessage("mismatched model name")
                        .setContextJson("{\"config\":{\"model\":\"gpt-5@openrouter\"}}")
                        .setModelName("other-model")
                        .setEndpointName("openrouter")
                        .build()));

        assertEquals(List.of("config.model"), thrown.deniedFields());
        verify(eventService, never()).createRun(anyString(), anyString(), any(), any(), any(), any(),
                anyBoolean(), any(), anyInt(), anyBoolean(), any(), anyString(), anyString(), any(),
                anyString(), anyBoolean(), anyBoolean(), any(), any(), any());
    }

    @Test
    void catalogModelWithMismatchedEndpointNameIsDenied() {
        when(eventServiceProvider.getIfAvailable()).thenReturn(eventService);
        when(modelCatalogService.listModels()).thenReturn(List.of(
                catalogItem("gpt-5", "openrouter", "gpt-5@openrouter", "standard")
        ));

        AgentPermissionDeniedException thrown = assertThrows(AgentPermissionDeniedException.class, () ->
                runService.createRun(CreateAgentRunRequest.newBuilder()
                        .setUserId("u1")
                        .setMessage("mismatched endpoint name")
                        .setContextJson("{\"config\":{\"model\":\"gpt-5@openrouter\"}}")
                        .setModelName("gpt-5")
                        .setEndpointName("fireworks")
                        .build()));

        assertEquals(List.of("config.model"), thrown.deniedFields());
        verify(eventService, never()).createRun(anyString(), anyString(), any(), any(), any(), any(),
                anyBoolean(), any(), anyInt(), anyBoolean(), any(), anyString(), anyString(), any(),
                anyString(), anyBoolean(), anyBoolean(), any(), any(), any());
    }

    @Test
    void catalogModelWithRequestProviderIsDenied() {
        when(eventServiceProvider.getIfAvailable()).thenReturn(eventService);

        AgentPermissionDeniedException thrown = assertThrows(AgentPermissionDeniedException.class, () ->
                runService.createRun(CreateAgentRunRequest.newBuilder()
                        .setUserId("u1")
                        .setMessage("catalog model with provider")
                        .setContextJson("{\"config\":{\"model\":\"gpt-5@openrouter\"}}")
                        .setModelName("gpt-5")
                        .setEndpointName("openrouter")
                        .setProvider("openrouter")
                        .build()));

        assertEquals(List.of("config.model"), thrown.deniedFields());
        verify(eventService, never()).createRun(anyString(), anyString(), any(), any(), any(), any(),
                anyBoolean(), any(), anyInt(), anyBoolean(), any(), anyString(), anyString(), any(),
                anyString(), anyBoolean(), anyBoolean(), any(), any(), any());
    }

    @Test
    void catalogModelWithContextProviderIsDenied() {
        when(eventServiceProvider.getIfAvailable()).thenReturn(eventService);

        AgentPermissionDeniedException thrown = assertThrows(AgentPermissionDeniedException.class, () ->
                runService.createRun(CreateAgentRunRequest.newBuilder()
                        .setUserId("u1")
                        .setMessage("catalog model with context provider")
                        .setContextJson("{\"provider\":\"openrouter\",\"config\":{\"model\":\"gpt-5@openrouter\"}}")
                        .setModelName("gpt-5")
                        .setEndpointName("openrouter")
                        .build()));

        assertEquals(List.of("config.model"), thrown.deniedFields());
        verify(eventService, never()).createRun(anyString(), anyString(), any(), any(), any(), any(),
                anyBoolean(), any(), anyInt(), anyBoolean(), any(), anyString(), anyString(), any(),
                anyString(), anyBoolean(), anyBoolean(), any(), any(), any());
    }

    @Test
    void directProviderWithoutPermissionThrowsAgentPermissionDenied() {
        when(eventServiceProvider.getIfAvailable()).thenReturn(eventService);
        AgentPermissionDeniedException thrown = assertThrows(AgentPermissionDeniedException.class, () ->
                runService.createRun(CreateAgentRunRequest.newBuilder()
                        .setUserId("u1")
                        .setMessage("direct provider")
                        .setProvider("openrouter")
                        .build()));
        assertTrue(thrown.deniedFields().contains("provider"));
        verify(eventService, never()).createRun(anyString(), anyString(), any(), any(), any(), any(),
                anyBoolean(), any(), anyInt(), anyBoolean(), any(), anyString(), anyString(), any(),
                anyString(), anyBoolean(), anyBoolean(), any(), any(), any());
    }

    private static AgentModelCatalogService.ModelCatalogItem catalogItem(
            String id, String endpoint, String compositeId, String feature) {
        return new AgentModelCatalogService.ModelCatalogItem(
                id, id, endpoint, compositeId, 1.0D, List.of(feature), List.of("openrouter"));
    }

    @Test
    void debugModeWithoutPermissionThrowsAgentPermissionDenied() {
        when(eventServiceProvider.getIfAvailable()).thenReturn(eventService);
        AgentPermissionDeniedException thrown = assertThrows(AgentPermissionDeniedException.class, () ->
                runService.createRun(CreateAgentRunRequest.newBuilder()
                        .setUserId("u1")
                        .setMessage("debug")
                        .setDebugMode(true)
                        .build()));
        assertTrue(thrown.getMessage().contains(AgentPermissionDeniedException.ERROR_CODE));
        verify(eventService, never()).createRun(anyString(), anyString(), any(), any(), any(), any(),
                anyBoolean(), any(), anyInt(), anyBoolean(), any(), anyString(), anyString(), any(),
                anyString(), anyBoolean(), anyBoolean(), any(), any(), any());
    }

    @Test
    void createRunWritesCapabilitySnapshotAndDoesNotExposeTestCaptureFlag() {
        when(eventServiceProvider.getIfAvailable()).thenReturn(eventService);
        when(pipelineProvider.getIfAvailable()).thenReturn(pipeline);
        when(userCapabilityResolver.isTestCaptureUser(eq("u1"), nullable(String.class))).thenReturn(true);
        AgentRun run = new AgentRun();
        run.setId("run-capture");
        run.setUserId("u1");
        run.setStatus(AgentRunStatus.RECEIVED);
        when(eventService.createRun(anyString(), anyString(), any(), any(), any(), any(),
                anyBoolean(), any(), anyInt(), anyBoolean(), any(), anyString(), anyString(), any(),
                anyString(), anyBoolean(), anyBoolean(), any(), any(), any())).thenReturn(
                new AgentRunEventService.RunCreation(run, true));

        runService.createRun(CreateAgentRunRequest.newBuilder()
                .setUserId("u1")
                .setMessage("capture")
                .setCaptureLlmRequests(true)
                .build());

        verify(eventService).createRun(eq("u1"), eq("capture"), any(), any(), any(), any(),
                eq(false), any(), anyInt(), anyBoolean(), any(), any(), any(), any(),
                anyString(), anyBoolean(), anyBoolean(), argThat(snapshot -> {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> data = (Map<String, Object>) snapshot;
                    return Boolean.TRUE.equals(data.get("internal_capture_llm_requests"))
                            && data.containsKey("allowed_tools")
                            && !Boolean.TRUE.equals(data.get("capture_llm_requests"));
                }), any(), any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void lastInputMessageStaysOriginalChineseStrategy() throws Exception {
        String chinese = "按季度把沪深300成分股等权再平衡一次。";
        Map<String, Object> context = new LinkedHashMap<>();
        context.put("scenario", "portfolio_rule_backtest");
        context.put("startDate", "2020-01-01");
        context.put("endDate", "2024-12-31");
        context.put("cash", "100000.00");
        Method method = AgentLangchainRunService.class.getDeclaredMethod(
                "lastInputFromContext", Map.class, String.class);
        method.setAccessible(true);
        Map<String, Object> lastInput = (Map<String, Object>) method.invoke(null, context, chinese);
        assertEquals(chinese, lastInput.get("message"));
        assertFalse(String.valueOf(lastInput.get("message")).contains("期初表单参数"));
        assertFalse(String.valueOf(lastInput.get("message")).contains("00_backtest_initial_state.json"));
    }

    @Test
    void createRunRejectsMissingBacktestDatesBeforePersist() {
        when(eventServiceProvider.getIfAvailable()).thenReturn(eventService);
        LangchainRunRejectedException thrown = assertThrows(LangchainRunRejectedException.class, () ->
                runService.createRun(CreateAgentRunRequest.newBuilder()
                        .setUserId("u1")
                        .setMessage("回测一下")
                        .setContextJson("{\"scenario\":\"portfolio_rule_backtest\",\"portfolioId\":1}")
                        .build()));
        assertEquals("BACKTEST_INVALID_DATES", thrown.getReason());
        verify(eventService, never()).createRun(anyString(), anyString(), any(), any(), any(), any(),
                anyBoolean(), any(), anyInt(), anyBoolean(), any(), anyString(), anyString(), any(),
                anyString(), anyBoolean(), anyBoolean(), any(), any(), any());
    }

    @Test
    void createRunRejectsInvertedBacktestDatesBeforePersist() {
        when(eventServiceProvider.getIfAvailable()).thenReturn(eventService);
        LangchainRunRejectedException thrown = assertThrows(LangchainRunRejectedException.class, () ->
                runService.createRun(CreateAgentRunRequest.newBuilder()
                        .setUserId("u1")
                        .setMessage("回测一下")
                        .setContextJson("{\"scenario\":\"portfolio_rule_backtest\",\"portfolioId\":1,"
                                + "\"startDate\":\"2024-12-31\",\"endDate\":\"2020-01-01\"}")
                        .build()));
        assertEquals("BACKTEST_INVALID_DATES", thrown.getReason());
        verify(eventService, never()).createRun(anyString(), anyString(), any(), any(), any(), any(),
                anyBoolean(), any(), anyInt(), anyBoolean(), any(), anyString(), anyString(), any(),
                anyString(), anyBoolean(), anyBoolean(), any(), any(), any());
    }

    @Test
    void createRunRejectsCommissionRateAboveFivePercentBeforePersist() {
        when(eventServiceProvider.getIfAvailable()).thenReturn(eventService);
        LangchainRunRejectedException thrown = assertThrows(LangchainRunRejectedException.class, () ->
                runService.createRun(CreateAgentRunRequest.newBuilder()
                        .setUserId("u1")
                        .setMessage("回测一下")
                        .setContextJson("{\"scenario\":\"portfolio_rule_backtest\",\"portfolioId\":1,"
                                + "\"startDate\":\"2020-01-01\",\"endDate\":\"2020-12-31\","
                                + "\"commissionRate\":0.06}")
                        .build()));
        assertEquals("BACKTEST_INVALID_COMMISSION_RATE", thrown.getReason());
        verify(eventService, never()).createRun(anyString(), anyString(), any(), any(), any(), any(),
                anyBoolean(), any(), anyInt(), anyBoolean(), any(), anyString(), anyString(), any(),
                anyString(), anyBoolean(), anyBoolean(), any(), any(), any());
    }

    private static UserCapabilities defaultCapabilities() {
        return new UserCapabilityResolver(new ObjectMapper(), null, true, "")
                .resolve(new User());
    }
}
