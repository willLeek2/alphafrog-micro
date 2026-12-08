package world.willfrog.agentlangchain.execution;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import org.junit.jupiter.api.Test;
import world.willfrog.agent.platform.config.RunStageConfig;
import world.willfrog.agent.platform.config.StageLlmConfig;
import world.willfrog.agent.platform.context.AgentContext;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.agent.platform.service.AgentAiServiceFactory;
import world.willfrog.agent.platform.service.AgentLlmResolver;
import world.willfrog.agent.platform.service.AgentRunEventService;
import world.willfrog.agent.platform.service.StageConfigResolver;
import world.willfrog.agent.platform.service.StageConfigValidator;
import world.willfrog.agentlangchain.acceptance.AcceptanceFixtureExecutionException;
import world.willfrog.agentlangchain.acceptance.AcceptanceFixtureModelRegistry;
import world.willfrog.agentlangchain.acceptance.AcceptanceReleasePolicy;
import world.willfrog.agentlangchain.acceptance.AcceptanceReleasePolicyExtension;
import world.willfrog.agentlangchain.acceptance.AcceptanceRunPolicyRegistry;
import world.willfrog.agentlangchain.acceptance.AcceptanceStageModelExtension;
import world.willfrog.agentlangchain.acceptance.FixtureCallIdentity;
import world.willfrog.agentlangchain.acceptance.FixtureCallStore;
import world.willfrog.agentlangchain.acceptance.FrozenModelScript;
import world.willfrog.agentlangchain.acceptance.ScriptedChatModel;

import java.util.List;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.nullable;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static world.willfrog.agentlangchain.acceptance.AcceptanceFixtureExecutionException.refuse;

/**
 * 阶段模型解析：带预置数据的 Run 先拿到脚本模型，未声明调用才懒建真实客户端；普通 Run 照原样解析。
 */
class LangchainRunStageModelResolverAcceptanceTest {

    private final StageConfigResolver stageConfigResolver = mock(StageConfigResolver.class);
    private final StageConfigValidator stageConfigValidator = mock(StageConfigValidator.class);
    private final AgentAiServiceFactory aiServiceFactory = mock(AgentAiServiceFactory.class);
    private final AgentRunEventService eventService = mock(AgentRunEventService.class);
    private final AcceptanceFixtureModelRegistry acceptanceFixtureModels =
            mock(AcceptanceFixtureModelRegistry.class);
    private final AcceptanceRunPolicyRegistry acceptancePolicies =
            mock(AcceptanceRunPolicyRegistry.class);
    private final ObjectMapper objectMapper = new ObjectMapper();
    private final LangchainRunStageModelResolver resolver = new LangchainRunStageModelResolver(
            stageConfigResolver, stageConfigValidator, aiServiceFactory, eventService, objectMapper);

    {
        org.springframework.test.util.ReflectionTestUtils.setField(resolver, "stageModelExtension",
                new AcceptanceStageModelExtension(acceptanceFixtureModels));
        org.springframework.test.util.ReflectionTestUtils.setField(resolver, "releasePolicyExtension",
                new AcceptanceReleasePolicyExtension(acceptancePolicies, null, null, null));
    }

    @Test
    void aFixtureRunGetsTheScriptedModelForAllThreeStages() {
        when(acceptanceFixtureModels.stageForRun(any())).thenReturn(Optional.of(scriptedStage()));

        LangchainRunStageModelResolver.StageModels models = resolver.resolve(run());

        // 三个阶段同一个实例：脚本跟着这条 Run 走。真实供应商客户端要等未声明调用才建。
        assertThat(models.planningModel()).isSameAs(models.executionModel());
        assertThat(models.executionModel()).isSameAs(models.finalAnswerModel());
        assertThat(models.executionModel()).isInstanceOf(ScriptedChatModel.class);
        assertThat(models.planningEndpointName()).isEqualTo("acceptance-fixture");
        assertThat(models.planningModelName()).isEqualTo("acceptance-fixture:fx-1");
        assertThat(models.planningProviderOrder()).isEmpty();
        verifyNoInteractions(aiServiceFactory);
        verifyNoInteractions(stageConfigResolver);
        verifyNoInteractions(eventService);
    }

    @Test
    void aFixtureRunBuildsTheRealClientOnlyForAnUndeclaredTurn() {
        FixtureCallStore store = mock(FixtureCallStore.class);
        when(store.claim(any(), any(), any(), any(), any()))
                .thenThrow(refuse("acceptance_fixture_no_declared_turn", "无声明"));
        FrozenModelScript script = FrozenModelScript.parse("fx-1",
                "{\"turns\":[{\"for\":{\"stage\":\"planning\",\"planPhase\":\"strategy\"},\"text\":\"计划\"}]}",
                objectMapper);
        ScriptedChatModel scripted = new ScriptedChatModel("run-1", "fx-1", "scenario-a", script, store,
                () -> new ScriptedChatModel.FixtureScript("fx-1", "scenario-a", script));
        when(acceptanceFixtureModels.stageForRun(any()))
                .thenReturn(Optional.of(new AcceptanceFixtureModelRegistry.ScriptedStage(
                        scripted, "fx-1", "scenario-a")));
        when(stageConfigResolver.resolve(any())).thenReturn(new RunStageConfig());
        when(aiServiceFactory.resolveLlm(nullable(String.class), nullable(String.class)))
                .thenReturn(new AgentLlmResolver.ResolvedLlm(
                        "openrouter", "https://example.test", "some-model", "k", null, List.of(), 4096));
        ChatModel real = new ChatModel() {
            @Override
            public ChatResponse doChat(ChatRequest chatRequest) {
                return ChatResponse.builder().aiMessage(AiMessage.from("真")).build();
            }
        };
        when(aiServiceFactory.buildArchivedChatModelWithProviderOrderAndTemperature(
                any(), any(), nullable(Double.class), nullable(Integer.class))).thenReturn(real);

        LangchainRunStageModelResolver.StageModels models = resolver.resolve(run());
        verifyNoInteractions(aiServiceFactory);

        ChatResponse response = AcceptanceFixtureModelRegistry.forCall(
                        models.executionModel(),
                        () -> FixtureCallIdentity.nodeSegment("run-1", 0, "n1", 0, 0, 0))
                .chat(ChatRequest.builder().messages(List.of(UserMessage.from("继续"))).build());

        assertThat(response.aiMessage().text()).isEqualTo("真");
        verify(aiServiceFactory).buildArchivedChatModelWithProviderOrderAndTemperature(
                any(), any(), nullable(Double.class), nullable(Integer.class));
    }

    @Test
    void anOrdinaryRunStillGoesThroughTheNormalResolution() {
        when(acceptanceFixtureModels.stageForRun(any())).thenReturn(Optional.empty());
        when(stageConfigResolver.resolve(any())).thenReturn(new RunStageConfig());
        when(aiServiceFactory.resolveLlm(nullable(String.class), nullable(String.class)))
                .thenReturn(new AgentLlmResolver.ResolvedLlm(
                        "openrouter", "https://example.test", "some-model", "k", null, List.of(), 4096));
        ChatModel realModel = mock(ChatModel.class);
        when(aiServiceFactory.buildArchivedChatModelWithProviderOrderAndTemperature(
                any(), any(), nullable(Double.class), nullable(Integer.class))).thenReturn(realModel);

        LangchainRunStageModelResolver.StageModels models = resolver.resolve(run());

        // 没有独立配置的阶段退化成执行模型，并套同一层推理强度包装。
        assertThat(models.executionModel()).isInstanceOf(LangchainRunStageModelResolver.StageReasoningChatModel.class);
        assertThat(models.planningModel()).isSameAs(models.executionModel());
        assertThat(models.finalAnswerModel()).isSameAs(models.executionModel());
        assertThat(((LangchainRunStageModelResolver.StageReasoningChatModel) models.executionModel()).delegate())
                .isSameAs(realModel);
        // 不是预置数据 Run 就不该带任何放行策略：普通 Run 上不许出现「被压住的成员」。
        assertThat(models.releasePolicy()).isNull();
        verifyNoInteractions(acceptancePolicies);
    }

    @Test
    void planningStageWritesReasoningEffortForDoChatAndPassesTemperature() {
        when(acceptanceFixtureModels.stageForRun(any())).thenReturn(Optional.empty());
        StageLlmConfig planning = new StageLlmConfig();
        planning.setEndpointName("openrouter");
        planning.setModelName("plan-model");
        planning.setReasoningEffort("high");
        planning.setTemperature(0.2D);
        planning.setMaxTokens(111);
        RunStageConfig stageConfig = new RunStageConfig();
        stageConfig.setPlanning(planning);
        when(stageConfigResolver.resolve(any())).thenReturn(stageConfig);
        when(aiServiceFactory.resolveLlm(nullable(String.class), nullable(String.class)))
                .thenReturn(new AgentLlmResolver.ResolvedLlm(
                        "openrouter", "https://example.test", "some-model", "k", null, List.of(), 4096));
        ChatModel captured = mock(ChatModel.class);
        when(captured.doChat(any())).thenAnswer(invocation -> {
            assertThat(AgentContext.getReasoningEffort()).isEqualTo("high");
            return ChatResponse.builder().aiMessage(AiMessage.from("ok")).build();
        });
        when(aiServiceFactory.buildArchivedChatModelWithProviderOrderAndTemperature(
                any(), any(), nullable(Double.class), nullable(Integer.class))).thenReturn(captured);

        LangchainRunStageModelResolver.StageModels models = resolver.resolve(run());
        AgentContext.clearReasoningEffort();
        models.planningModel().doChat(ChatRequest.builder().messages(List.of(UserMessage.from("q"))).build());
        assertThat(AgentContext.getReasoningEffort()).isNull();
        verify(aiServiceFactory).buildArchivedChatModelWithProviderOrderAndTemperature(
                any(), any(), eq(0.2D), eq(111));
    }

    @Test
    void aFixtureRunCarriesTheReleasePolicyToTheNodeExecutor() {
        when(acceptanceFixtureModels.stageForRun(any())).thenReturn(Optional.of(scriptedStage()));
        AcceptanceReleasePolicy policy = AcceptanceReleasePolicy.parse("fx-1",
                "{\"rules\":[{\"for\":{\"planGeneration\":3,\"nodeId\":\"todo_1\",\"nodeAttempt\":0,\"segmentSequence\":0,\"modelTurn\":0,\"memberSeq\":0},"
                        + "\"fail\":\"沙箱那边回不来了\"}]}",
                objectMapper).orElseThrow();
        when(acceptancePolicies.policyForRun(any())).thenReturn(Optional.of(policy));

        LangchainRunStageModelResolver.StageModels models = resolver.resolve(run());

        // 节点执行器在「工具当场完成」那一步要用它给被点名的成员写失败，所以必须跟着模型一起带出来；
        // 带给节点执行器的是会话句柄，不是策略原文。
        assertThat(models.releasePolicy()).isNotNull();
    }

    @Test
    void aFixtureRunWithoutAPolicyCarriesNothing() {
        when(acceptanceFixtureModels.stageForRun(any())).thenReturn(Optional.of(scriptedStage()));
        when(acceptancePolicies.policyForRun(any())).thenReturn(Optional.empty());

        LangchainRunStageModelResolver.StageModels models = resolver.resolve(run());

        assertThat(models.releasePolicy()).isNull();
    }

    @Test
    void aFixtureRefusalReachesTheCaller() {
        when(acceptanceFixtureModels.stageForRun(any())).thenThrow(
                new AcceptanceFixtureExecutionException("acceptance_fixture_script_exhausted", "脚本用完了"));

        assertThatThrownBy(() -> resolver.resolve(run()))
                .isInstanceOf(AcceptanceFixtureExecutionException.class)
                .hasMessageContaining("acceptance_fixture_script_exhausted");
        verifyNoInteractions(aiServiceFactory);
    }

    private AcceptanceFixtureModelRegistry.ScriptedStage scriptedStage() {
        FrozenModelScript script = FrozenModelScript.parse("fx-1",
                "{\"turns\":[{\"for\":{\"stage\":\"planning\",\"planPhase\":\"strategy\"},\"text\":\"计划\"},"
                        + "{\"for\":{\"stage\":\"answer\"},\"text\":\"答案\"}]}", objectMapper);
        return new AcceptanceFixtureModelRegistry.ScriptedStage(
                new ScriptedChatModel("run-1", "fx-1", "scenario-a", script,
                        mock(FixtureCallStore.class),
                        () -> new ScriptedChatModel.FixtureScript("fx-1", "scenario-a", script)),
                "fx-1", "scenario-a");
    }

    private AgentRun run() {
        AgentRun run = new AgentRun();
        run.setId("run-1");
        run.setUserId("7");
        run.setExt("{\"context_json\":\"{\\\"acceptanceFixtureId\\\":\\\"fx-1\\\"}\"}");
        return run;
    }
}
