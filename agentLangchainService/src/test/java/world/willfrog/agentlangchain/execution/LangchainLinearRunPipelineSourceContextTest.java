package world.willfrog.agentlangchain.execution;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.invocation.InvocationParameters;
import dev.langchain4j.service.tool.ToolExecutor;
import dev.langchain4j.service.tool.ToolProvider;
import dev.langchain4j.service.tool.ToolProviderRequest;
import dev.langchain4j.service.tool.ToolProviderResult;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.test.util.ReflectionTestUtils;
import world.willfrog.agent.platform.context.AgentContext;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.agent.platform.event.AgentRunFinalizationService;
import world.willfrog.agent.platform.mapper.AgentRunMapper;
import world.willfrog.agent.platform.service.AgentCreditService;
import world.willfrog.agent.platform.service.AgentMessageService;
import world.willfrog.agent.platform.service.AgentPromptService;
import world.willfrog.agent.platform.service.AgentRunCreditSettlementService;
import world.willfrog.agent.platform.service.AgentRunEventService;
import world.willfrog.agentlangchain.control.LangchainRunConcurrencyScheduler;
import world.willfrog.agentlangchain.control.LangchainRunExecutionGuard;
import world.willfrog.agentlangchain.failure.LangchainFailureMapper;
import world.willfrog.agentlangchain.gateway.RunOwnershipGateway;
import world.willfrog.agentlangchain.planning.LangchainAiPlanner;
import world.willfrog.agentlangchain.tools.LangchainToolInvocationKeys;
import world.willfrog.alphafrogmicro.common.racing.prompt.PromptText;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class LangchainLinearRunPipelineSourceContextTest {

    @AfterEach
    void tearDown() {
        AgentContext.clear();
    }

    @Test
    void resolveStageInputsCarriesSourceRestrictionsIntoContextAndWorkflowRequest() {
        AgentRunEventService eventService = mock(AgentRunEventService.class);
        LangchainRunStageModelResolver stageModelResolver = mock(LangchainRunStageModelResolver.class);
        LangchainFollowUpContextSupport followUpContextSupport = mock(LangchainFollowUpContextSupport.class);
        AgentRun run = new AgentRun();
        run.setId("run-source");
        run.setUserId("user-source");
        run.setExt("{}");
        run.setPlanGeneration(0);

        AgentRunEventService.RunConfig config = new AgentRunEventService.RunConfig(
                true,
                AgentContext.WebSearchConfig.empty(),
                true,
                0,
                true,
                List.of("external_info"),
                List.of("announcement", "research_report"));
        when(eventService.extractCaptureLlmRequests(run.getExt())).thenReturn(false);
        when(eventService.extractRunConfig(run.getExt())).thenReturn(config);
        when(eventService.extractExecutionMode(run.getExt())).thenReturn("LINEAR");
        when(stageModelResolver.resolve(run)).thenReturn(
                new LangchainRunStageModelResolver.StageModels(
                        null, null, null, "planning-endpoint", "planning-model", List.of()));
        when(followUpContextSupport.resolve(run)).thenReturn(
                new LangchainFollowUpContextSupport.ExecutionContext("分析股票", "", PromptText.runtimeData("")));

        LangchainLinearRunPipelineImpl pipeline = pipeline(
                eventService, stageModelResolver, followUpContextSupport, mock(ObjectProvider.class));
        LangchainLinearRunPipelineImpl.StageInputs inputs = ReflectionTestUtils.invokeMethod(
                pipeline, "resolveStageInputs", run);

        assertNotNull(inputs);
        assertEquals(List.of("external_info"), AgentContext.getWebSearchSources());
        assertTrue(AgentContext.isSmartRetrievalEnabled());
        assertEquals(List.of("announcement", "research_report"), AgentContext.getRetrievalSources());

        LangchainWorkflowRequest request = inputs.workflowRequest();
        assertEquals(List.of("external_info"), request.getWebSearchSources());
        assertTrue(Boolean.TRUE.equals(request.getSmartRetrievalEnabled()));
        assertEquals(List.of("announcement", "research_report"), request.getRetrievalSources());
        assertEquals(Boolean.TRUE, request.getWebSearchEnabled());
    }

    @Test
    void resolveToolSpecificationsPassesSmartRetrievalGateAndSourcesToProvider() {
        AgentRunEventService eventService = mock(AgentRunEventService.class);
        AtomicReference<ToolProviderRequest> captured = new AtomicReference<>();
        ToolSpecification spec = ToolSpecification.builder().name("dummyTool").build();
        ToolProviderResult result = ToolProviderResult.builder()
                .add(spec, mock(ToolExecutor.class))
                .build();
        ToolProvider toolProvider = mock(ToolProvider.class);
        when(toolProvider.provideTools(any())).thenAnswer(invocation -> {
            captured.set(invocation.getArgument(0));
            return result;
        });
        @SuppressWarnings("unchecked")
        ObjectProvider<ToolProvider> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(toolProvider);

        LangchainLinearRunPipelineImpl pipeline = pipeline(
                eventService, mock(LangchainRunStageModelResolver.class),
                mock(LangchainFollowUpContextSupport.class), provider);

        AgentRunEventService.RunConfig enabledConfig = new AgentRunEventService.RunConfig(
                true,
                AgentContext.WebSearchConfig.empty(),
                true,
                0,
                true,
                List.of("external_info"),
                List.of("announcement", "research_report"));
        ReflectionTestUtils.invokeMethod(pipeline, "resolveToolSpecifications", enabledConfig, "分析股票");

        InvocationParameters enabledParams = captured.get().invocationContext().invocationParameters();
        assertEquals(Boolean.TRUE, enabledParams.get(LangchainToolInvocationKeys.WEB_SEARCH_ENABLED));
        assertEquals(Boolean.TRUE, enabledParams.get(LangchainToolInvocationKeys.CODE_INTERPRETER_ENABLED));
        assertEquals(Boolean.TRUE, enabledParams.get(LangchainToolInvocationKeys.SMART_RETRIEVAL_ENABLED));
        assertEquals(List.of("external_info"), enabledParams.get(LangchainToolInvocationKeys.WEB_SEARCH_SOURCES));
        assertEquals(List.of("announcement", "research_report"),
                enabledParams.get(LangchainToolInvocationKeys.RETRIEVAL_SOURCES));

        AgentRunEventService.RunConfig emptySourcesConfig = new AgentRunEventService.RunConfig(
                false,
                AgentContext.WebSearchConfig.empty(),
                true,
                0,
                true,
                List.of(),
                List.of());
        ReflectionTestUtils.invokeMethod(pipeline, "resolveToolSpecifications", emptySourcesConfig, "分析股票");

        InvocationParameters emptyParams = captured.get().invocationContext().invocationParameters();
        assertEquals(Boolean.FALSE, emptyParams.get(LangchainToolInvocationKeys.WEB_SEARCH_ENABLED));
        assertEquals(Boolean.TRUE, emptyParams.get(LangchainToolInvocationKeys.SMART_RETRIEVAL_ENABLED),
                "管线透传配置开关，具体「有来源才暴露知识库工具」的门控由目录提供者判断");
        assertTrue(((List<?>) emptyParams.get(LangchainToolInvocationKeys.RETRIEVAL_SOURCES)).isEmpty());
        assertFalse(((List<?>) emptyParams.get(LangchainToolInvocationKeys.WEB_SEARCH_SOURCES)).size() > 0);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static LangchainLinearRunPipelineImpl pipeline(AgentRunEventService eventService,
                                                           LangchainRunStageModelResolver stageModelResolver,
                                                           LangchainFollowUpContextSupport followUpContextSupport,
                                                           ObjectProvider toolProviderProvider) {
        ObjectProvider observabilityProvider = mock(ObjectProvider.class);
        when(observabilityProvider.getIfAvailable()).thenReturn(null);
        return new LangchainLinearRunPipelineImpl(
                mock(LangchainAiPlanner.class),
                stageModelResolver,
                mock(AgentRunMapper.class),
                eventService,
                new ObjectMapper(),
                toolProviderProvider,
                mock(ObjectProvider.class),
                observabilityProvider,
                mock(LangchainFailureMapper.class),
                followUpContextSupport,
                mock(AgentMessageService.class),
                mock(LangchainRunExecutionGuard.class),
                mock(LangchainRunConcurrencyScheduler.class),
                mock(AgentCreditService.class),
                mock(AgentRunCreditSettlementService.class),
                mock(AgentRunFinalizationService.class),
                mock(AgentPromptService.class),
                mock(ObjectProvider.class),
                mock(ObjectProvider.class),
                mock(RunOwnershipGateway.class));
    }
}
