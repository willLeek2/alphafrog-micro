package world.willfrog.agentlangchain.execution;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.model.chat.ChatModel;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.test.util.ReflectionTestUtils;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.agent.platform.event.AgentRunFinalizationService;
import world.willfrog.agent.platform.mapper.AgentRunMapper;
import world.willfrog.agent.platform.model.AgentRunStatus;
import world.willfrog.agent.platform.service.AgentCreditService;
import world.willfrog.agent.platform.service.AgentMessageService;
import world.willfrog.agent.platform.service.AgentPromptService;
import world.willfrog.agent.platform.service.AgentRunCreditSettlementService;
import world.willfrog.agent.platform.service.AgentRunEventService;
import world.willfrog.agent.platform.service.AgentRunObservabilityService;
import world.willfrog.agentlangchain.control.LangchainRunConcurrencyScheduler;
import world.willfrog.agentlangchain.control.LangchainRunExecutionGuard;
import world.willfrog.agentlangchain.failure.LangchainFailureMapper;
import world.willfrog.agentlangchain.gateway.LaneScopeGateway;
import world.willfrog.agentlangchain.gateway.RunOwnershipGateway;
import world.willfrog.agentlangchain.planning.LangchainAiPlanner;
import world.willfrog.alphafrogmicro.common.lane.LaneContext;
import world.willfrog.alphafrogmicro.portfolio.idl.ListPortfolioSilosRequest;
import world.willfrog.alphafrogmicro.portfolio.idl.PortfolioDubboService;
import world.willfrog.alphafrogmicro.portfolio.idl.UpdatePortfolioSiloPayloadRequest;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 回测收尾写回规则分仓扩展字段时，出站 Dubbo 必须带上 Run 落库的泳道标签。
 *
 * <p>双池协调线程来自定时调度，线程本地 {@code LaneContext}（当前请求所属泳道）经常是空的。
 * 若不在写回前按 Run 持久化标签重新套上作用域，过滤器会打到主 Beta 的旧组合服务，写回被静默丢掉。</p>
 */
class LangchainLinearRunPipelineFinishPayloadLaneTest {

    private static final String RUN_ID = "run-finish-lane";
    private static final String USER_ID = "user-finish-lane";
    private static final String PERSISTED_LANE = "lane-persisted-finish";
    private static final String BACKTEST_EXT =
            "{\"context_json\":{\"scenario\":\"portfolio_rule_backtest\",\"portfolioId\":42}}";

    private AgentRunMapper runMapper;
    private AgentRunEventService eventService;
    private LangchainRunExecutionGuard executionGuard;
    private PortfolioDubboService portfolioDubboService;
    private LangchainLinearRunPipelineImpl pipeline;
    private final ExecutorService background = Executors.newSingleThreadExecutor();

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        runMapper = mock(AgentRunMapper.class);
        eventService = mock(AgentRunEventService.class);
        executionGuard = mock(LangchainRunExecutionGuard.class);
        portfolioDubboService = mock(PortfolioDubboService.class);
        when(executionGuard.stopReason(anyString(), anyString())).thenReturn(Optional.empty());
        when(runMapper.updatePlanJson(anyString(), anyString(), any(), anyString())).thenReturn(1);
        when(runMapper.updateTerminalSnapshot(anyString(), anyString(), any(), any(),
                anyString(), anyBoolean(), any())).thenReturn(1);
        ObjectProvider<AgentRunObservabilityService> observabilityProvider = mock(ObjectProvider.class);
        when(observabilityProvider.getIfAvailable()).thenReturn(null);
        pipeline = new LangchainLinearRunPipelineImpl(
                mock(LangchainAiPlanner.class),
                mock(LangchainRunStageModelResolver.class),
                runMapper,
                eventService,
                new ObjectMapper(),
                mock(ObjectProvider.class),
                mock(ObjectProvider.class),
                observabilityProvider,
                mock(LangchainFailureMapper.class),
                mock(LangchainFollowUpContextSupport.class),
                mock(AgentMessageService.class),
                executionGuard,
                mock(LangchainRunConcurrencyScheduler.class),
                mock(AgentCreditService.class),
                mock(AgentRunCreditSettlementService.class),
                mock(AgentRunFinalizationService.class),
                mock(AgentPromptService.class),
                mock(ObjectProvider.class),
                mock(ObjectProvider.class),
                mock(RunOwnershipGateway.class));
        ReflectionTestUtils.setField(pipeline, "portfolioDubboService", portfolioDubboService);
    }

    @AfterEach
    void tearDown() throws InterruptedException {
        LaneContext.clear();
        background.shutdownNow();
        background.awaitTermination(2, TimeUnit.SECONDS);
    }

    @Test
    void finishWriteBackUsesPersistedRunLaneWhenBackgroundThreadHasEmptyLaneContext() throws Exception {
        AgentRun run = new AgentRun();
        run.setId(RUN_ID);
        run.setUserId(USER_ID);
        run.setStatus(AgentRunStatus.EXECUTING);
        run.setLaneTag(PERSISTED_LANE);
        run.setExt(BACKTEST_EXT);
        Map<String, Object> structured = new LinkedHashMap<>();
        structured.put("rejectedLotSize", false);
        structured.put("summaryArtifactId", "art-summary");
        structured.put("tradesArtifactId", "art-trades");
        LangchainWorkflowResult result = LangchainWorkflowResult.builder()
                .success(true)
                .finalAnswer("回测完成")
                .structuredAnswer(structured)
                .toolCallsUsed(2)
                .build();
        LangchainLinearRunPipelineImpl.DualPoolNodeContext context =
                new LangchainLinearRunPipelineImpl.DualPoolNodeContext(
                        run, null, "规则分仓回测", stageModels(), null);
        AtomicReference<String> laneAtOutbound = new AtomicReference<>();
        when(portfolioDubboService.updatePortfolioSiloPayload(any(UpdatePortfolioSiloPayloadRequest.class)))
                .thenAnswer(invocation -> {
                    laneAtOutbound.set(LaneContext.trafficScopeId());
                    return null;
                });

        assertThat(background.submit(LaneContext::trafficScopeId).get(2, TimeUnit.SECONDS)).isNull();
        boolean persisted = background.submit(() -> pipeline.persistDualPoolWorkflowResult(context, result))
                .get(5, TimeUnit.SECONDS);

        assertThat(persisted).isTrue();
        assertThat(laneAtOutbound).hasValue(PERSISTED_LANE);
        assertThat(background.submit(LaneContext::trafficScopeId).get(2, TimeUnit.SECONDS)).isNull();
        ArgumentCaptor<UpdatePortfolioSiloPayloadRequest> request =
                ArgumentCaptor.forClass(UpdatePortfolioSiloPayloadRequest.class);
        verify(portfolioDubboService).updatePortfolioSiloPayload(request.capture());
        assertThat(request.getValue().getUserId()).isEqualTo(USER_ID);
        assertThat(request.getValue().getPortfolioId()).isEqualTo(42L);
        assertThat(request.getValue().getSilo()).isEqualTo("DISCIPLINE");
        assertThat(request.getValue().getPayloadJson()).contains("\"lastCompletedRunId\":\"" + RUN_ID + "\"");
        verify(portfolioDubboService, never()).listPortfolioSilos(any(ListPortfolioSilosRequest.class));
        assertThat(LaneScopeGateway.currentLaneTag()).isNull();
    }

    private static LangchainRunStageModelResolver.StageModels stageModels() {
        return new LangchainRunStageModelResolver.StageModels(
                mock(ChatModel.class), mock(ChatModel.class), mock(ChatModel.class),
                "endpoint", "model", List.of());
    }
}
