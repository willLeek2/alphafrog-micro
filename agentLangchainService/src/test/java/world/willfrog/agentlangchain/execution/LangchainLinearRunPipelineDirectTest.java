package world.willfrog.agentlangchain.execution;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.service.tool.ToolProvider;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import world.willfrog.agent.platform.config.AgentLlmProperties;
import world.willfrog.agent.platform.debug.DebugObservabilityService;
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
import world.willfrog.agent.platform.service.AgentRunStateStore;
import world.willfrog.agent.workflow.AgentRunDatasetRegistry;
import world.willfrog.agent.workflow.PlanExecutionMode;
import world.willfrog.agentlangchain.control.LangchainRunConcurrencyScheduler;
import world.willfrog.agentlangchain.control.LangchainRunExecutionGuard;
import world.willfrog.agentlangchain.failure.LangchainFailureCategory;
import world.willfrog.agentlangchain.failure.LangchainFailureDecision;
import world.willfrog.agentlangchain.failure.LangchainFailureMapper;
import world.willfrog.agentlangchain.gateway.RunOwnershipGateway;
import world.willfrog.agentlangchain.planning.LangchainAiPlanner;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 单循环直接执行（direct 形态）的准备阶段与终态：
 * 事件载荷的 planning_mode / workflow、最小空计划、precheck 失败补发终态事件，
 * 以及首段准备失败在 RECEIVED 与 EXECUTING 两种状态下的收尾分工（N-46）。
 */
class LangchainLinearRunPipelineDirectTest {

    private static final String RUN_ID = "run-direct-prep";
    private static final String USER_ID = "user-direct";
    private static final String DIRECT_EXT =
            "{\"form_experiment\":{\"applied\":{\"planningMode\":\"direct\",\"mode\":\"legacy_all_tools\"}}}";

    private AgentRunMapper runMapper;
    private AgentRunEventService eventService;
    private LangchainRunStageModelResolver stageModelResolver;
    private LangchainFollowUpContextSupport followUpContextSupport;
    private AgentCreditService creditService;
    private AgentRunCreditSettlementService creditSettlementService;
    private AgentRunFinalizationService finalizationService;
    private LangchainFailureMapper failureMapper;
    private AgentRunObservabilityService observabilityService;
    private LangchainLinearRunPipelineImpl pipeline;
    private ObjectMapper objectMapper = new ObjectMapper();

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        runMapper = mock(AgentRunMapper.class);
        eventService = mock(AgentRunEventService.class);
        stageModelResolver = mock(LangchainRunStageModelResolver.class);
        followUpContextSupport = mock(LangchainFollowUpContextSupport.class);
        creditService = mock(AgentCreditService.class);
        creditSettlementService = mock(AgentRunCreditSettlementService.class);
        finalizationService = mock(AgentRunFinalizationService.class);
        failureMapper = mock(LangchainFailureMapper.class);
        observabilityService = mock(AgentRunObservabilityService.class);
        when(observabilityService.attachObservabilityToSnapshot(anyString(), any(), any()))
                .thenAnswer(invocation -> invocation.getArgument(1) == null ? "{}" : invocation.getArgument(1));
        ObjectProvider<AgentRunObservabilityService> observabilityProvider = mock(ObjectProvider.class);
        when(observabilityProvider.getIfAvailable()).thenReturn(observabilityService);
        when(eventService.prepareExperimentRunContext(RUN_ID)).thenReturn(null);
        when(eventService.isRunnable(RUN_ID, USER_ID)).thenReturn(true);
        when(eventService.extractCaptureLlmRequests(any())).thenReturn(false);
        when(eventService.extractRunConfig(any())).thenReturn(AgentRunEventService.RunConfig.defaults());
        when(eventService.extractEndpointName(any())).thenReturn("endpoint");
        when(eventService.extractModelName(any())).thenReturn("model");
        when(eventService.extractExecutionMode(any())).thenReturn(null);
        when(eventService.nextInterruptedExpiresAt()).thenReturn(java.time.OffsetDateTime.now());
        when(stageModelResolver.resolve(any())).thenReturn(
                new LangchainRunStageModelResolver.StageModels(
                        mock(ChatModel.class), mock(ChatModel.class), mock(ChatModel.class),
                        "endpoint", "model", List.of()));
        when(followUpContextSupport.resolve(any())).thenReturn(
                new LangchainFollowUpContextSupport.ExecutionContext("用户目标", null, null));
        when(creditService.hasPositiveCredit(USER_ID)).thenReturn(true);
        when(failureMapper.map(any(), any(), any(), anyString(), any(), any(), any()))
                .thenReturn(LangchainFailureDecision.builder()
                        .runStatus(AgentRunStatus.FAILED)
                        .eventType("WORKFLOW_FAILED")
                        .reason("failed")
                        .category(LangchainFailureCategory.UNKNOWN)
                        .observabilityFailureType("WorkflowFailed")
                        .eventPayload(new java.util.LinkedHashMap<>())
                        .build());
        pipeline = new LangchainLinearRunPipelineImpl(
                mock(LangchainAiPlanner.class),
                stageModelResolver,
                runMapper,
                eventService,
                objectMapper,
                mock(ObjectProvider.class),
                mock(ObjectProvider.class),
                observabilityProvider,
                failureMapper,
                followUpContextSupport,
                mock(AgentMessageService.class),
                mock(LangchainRunExecutionGuard.class),
                mock(LangchainRunConcurrencyScheduler.class),
                creditService,
                creditSettlementService,
                finalizationService,
                mock(AgentPromptService.class),
                mock(ObjectProvider.class),
                mock(ObjectProvider.class),
                mock(RunOwnershipGateway.class));
    }

    @Test
    void prepareDirectRunWritesMinimalPlanAndDirectEventsWithoutDependencyCheck() throws Exception {
        AgentRun run = run(AgentRunStatus.RECEIVED);
        when(runMapper.findById(RUN_ID)).thenReturn(run);
        when(runMapper.updateStatus(RUN_ID, USER_ID, AgentRunStatus.RECEIVED, AgentRunStatus.EXECUTING))
                .thenReturn(1);
        when(runMapper.updatePlanJson(eq(RUN_ID), eq(USER_ID), eq(AgentRunStatus.EXECUTING), anyString()))
                .thenReturn(1);

        boolean prepared = pipeline.prepareDualPoolDirectRun(run);

        assertThat(prepared).isTrue();
        ArgumentCaptor<String> planJson = ArgumentCaptor.forClass(String.class);
        verify(runMapper).updatePlanJson(eq(RUN_ID), eq(USER_ID), eq(AgentRunStatus.EXECUTING),
                planJson.capture());
        JsonNode plan = objectMapper.readTree(planJson.getValue());
        assertThat(plan.path("analysis").asText()).isEqualTo("direct");
        assertThat(plan.path("items").isArray()).isTrue();
        assertThat(plan.path("items")).isEmpty();
        assertThat(plan.path("executionMode").asText()).isEqualTo(PlanExecutionMode.LINEAR.name());
        assertThat(plan.path("dependencyCheck").isMissingNode() || plan.path("dependencyCheck").isNull())
                .isTrue();

        ArgumentCaptor<Object> payload = ArgumentCaptor.forClass(Object.class);
        verify(eventService).append(eq(RUN_ID), eq(USER_ID), eq("EXECUTION_STARTED"), payload.capture());
        Map<String, Object> started = (Map<String, Object>) payload.getValue();
        assertThat(started)
                .containsEntry("planning_mode", "direct")
                .containsEntry("workflow", "direct")
                .containsEntry("service_restart", false);

        verify(eventService).append(eq(RUN_ID), eq(USER_ID), eq("PLAN_READY"), payload.capture());
        Map<String, Object> ready = (Map<String, Object>) payload.getValue();
        assertThat(ready)
                .containsEntry("planning_mode", "direct")
                .containsEntry("workflow", "direct")
                .containsEntry("todo_count", 0)
                .containsEntry("effective_execution_mode", "LINEAR")
                .containsEntry("execution_mode", "LINEAR")
                .containsEntry("reason", "direct_loop");
        verify(eventService, never()).append(eq(RUN_ID), eq(USER_ID), eq("DEPENDENCIES_CHECKED"), any());
    }

    @Test
    void precheckCreditFailurePublishesFinalizedEvent() {
        AgentRun run = run(AgentRunStatus.RECEIVED);
        when(runMapper.findById(RUN_ID)).thenReturn(run);
        when(creditService.hasPositiveCredit(USER_ID)).thenReturn(false);
        when(runMapper.updateTerminalSnapshot(eq(RUN_ID), eq(USER_ID), eq(AgentRunStatus.RECEIVED),
                eq(AgentRunStatus.FAILED), anyString(), anyBoolean(), eq("insufficient_credit"))).thenReturn(1);
        when(runMapper.updateStatusWithTtl(eq(RUN_ID), eq(USER_ID), eq(AgentRunStatus.FAILED),
                eq(AgentRunStatus.FAILED), any())).thenReturn(1);

        boolean prepared = pipeline.prepareDualPoolDirectRun(run);

        assertThat(prepared).isFalse();
        verify(finalizationService).publishFinalizedEvent(RUN_ID, USER_ID, AgentRunStatus.FAILED.name());
        verify(eventService).append(eq(RUN_ID), eq(USER_ID), eq("EXECUTION_BLOCKED"), any());
        verify(eventService, never()).append(eq(RUN_ID), eq(USER_ID), eq("EXECUTION_STARTED"), any());
        verify(eventService, never()).append(eq(RUN_ID), eq(USER_ID), eq("PLAN_READY"), any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void prepareFailureAfterPrecheckWritesFailureTerminalAndReturnsFalse() {
        AgentRun run = run(AgentRunStatus.RECEIVED);
        when(runMapper.findById(RUN_ID)).thenReturn(run);
        when(runMapper.updateStatus(RUN_ID, USER_ID, AgentRunStatus.RECEIVED, AgentRunStatus.EXECUTING))
                .thenReturn(1);
        when(stageModelResolver.resolve(any())).thenThrow(new IllegalStateException("模型配置坏了"));
        when(runMapper.updateTerminalSnapshot(eq(RUN_ID), eq(USER_ID), eq(AgentRunStatus.EXECUTING),
                eq(AgentRunStatus.FAILED), anyString(), anyBoolean(), anyString())).thenReturn(1);

        boolean prepared = pipeline.prepareDualPoolDirectRun(run);

        assertThat(prepared).isFalse();
        verify(runMapper).updateTerminalSnapshot(eq(RUN_ID), eq(USER_ID), eq(AgentRunStatus.EXECUTING),
                eq(AgentRunStatus.FAILED), anyString(), eq(true), anyString());
        verify(eventService).append(eq(RUN_ID), eq(USER_ID), eq("WORKFLOW_FAILED"), any());
        verify(eventService).append(eq(RUN_ID), eq(USER_ID), eq("EXECUTION_STARTED"), any());
        verify(eventService, never()).append(eq(RUN_ID), eq(USER_ID), eq("PLAN_READY"), any());
        verify(finalizationService).publishFinalizedEvent(RUN_ID, USER_ID, AgentRunStatus.FAILED.name());
        verify(creditSettlementService).settleAsync(RUN_ID, USER_ID);
    }

    @Test
    void prepareFailureWhileStillReceivedOnlyRecordsFailureObservation() {
        AgentRun run = run(AgentRunStatus.RECEIVED);
        when(runMapper.findById(RUN_ID)).thenReturn(run);
        // 运行前检查阶段抛错：状态仍为 RECEIVED，publishFailure 以 EXECUTING 为期望状态写终态会影响 0 行。
        when(eventService.prepareExperimentRunContext(RUN_ID)).thenThrow(new IllegalStateException("上下文坏了"));
        when(runMapper.updateTerminalSnapshot(eq(RUN_ID), eq(USER_ID), eq(AgentRunStatus.EXECUTING),
                eq(AgentRunStatus.FAILED), anyString(), anyBoolean(), anyString())).thenReturn(0);

        boolean prepared = pipeline.prepareDualPoolDirectRun(run);

        assertThat(prepared).isFalse();
        verify(runMapper).updateTerminalSnapshot(eq(RUN_ID), eq(USER_ID), eq(AgentRunStatus.EXECUTING),
                eq(AgentRunStatus.FAILED), anyString(), eq(true), anyString());
        verify(observabilityService).recordFailure(eq(RUN_ID), anyString(), anyString());
        verify(eventService, never()).append(eq(RUN_ID), eq(USER_ID), eq("WORKFLOW_FAILED"), any());
        verify(eventService, never()).append(eq(RUN_ID), eq(USER_ID), eq("EXECUTION_STARTED"), any());
        verify(finalizationService, never()).publishFinalizedEvent(anyString(), anyString(), anyString());
        // 准备返回 false 后由协调侧重读状态写终态；管线失败路径依然安排结算尝试。
        verify(creditSettlementService, times(1)).settleAsync(RUN_ID, USER_ID);
    }

    @Test
    @SuppressWarnings("unchecked")
    void persistFailureWithoutPlanFromReceivedWritesTerminalWithExpectedReceivedStatus() {
        AgentRun run = run(AgentRunStatus.RECEIVED);
        when(runMapper.updateTerminalSnapshot(eq(RUN_ID), eq(USER_ID), eq(AgentRunStatus.RECEIVED),
                eq(AgentRunStatus.FAILED), anyString(), eq(true), anyString())).thenReturn(1);

        boolean durable = pipeline.persistDualPoolFailureWithoutPlan(
                run, "dual_pool_direct_prepare_failed", Map.of("tool_calls_used", 0), 0, AgentRunStatus.RECEIVED);

        assertThat(durable).isTrue();
        verify(runMapper).updateTerminalSnapshot(eq(RUN_ID), eq(USER_ID), eq(AgentRunStatus.RECEIVED),
                eq(AgentRunStatus.FAILED), anyString(), eq(true), anyString());
        ArgumentCaptor<Object> payload = ArgumentCaptor.forClass(Object.class);
        verify(eventService).append(eq(RUN_ID), eq(USER_ID), eq("WORKFLOW_FAILED"), payload.capture());
        assertThat((Map<String, Object>) payload.getValue()).containsEntry("engine", "agentLangchainService");
        verify(finalizationService).publishFinalizedEvent(RUN_ID, USER_ID, AgentRunStatus.FAILED.name());
        verify(creditSettlementService).settleAsync(RUN_ID, USER_ID);
    }

    @Test
    void persistFailureWithoutPlanRejectsStatusMismatch() {
        AgentRun run = run(AgentRunStatus.RECEIVED);

        boolean durable = pipeline.persistDualPoolFailureWithoutPlan(
                run, "reason", Map.of(), 0, AgentRunStatus.EXECUTING);

        assertThat(durable).isFalse();
        verify(runMapper, never()).updateTerminalSnapshot(anyString(), anyString(), any(), any(),
                anyString(), anyBoolean(), anyString());
    }

    private static AgentRun run(AgentRunStatus status) {
        AgentRun run = new AgentRun();
        run.setId(RUN_ID);
        run.setUserId(USER_ID);
        run.setStatus(status);
        run.setExt(DIRECT_EXT);
        run.setPlanGeneration(0);
        run.setRestartAttempt(0);
        return run;
    }
}
