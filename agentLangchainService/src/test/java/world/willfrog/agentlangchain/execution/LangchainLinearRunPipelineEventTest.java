package world.willfrog.agentlangchain.execution;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.service.tool.ToolProvider;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.beans.factory.ObjectProvider;
import world.willfrog.agent.platform.debug.DebugObservabilityService;
import world.willfrog.agent.platform.event.AgentRunFinalizationService;
import world.willfrog.agent.platform.mapper.AgentRunMapper;
import world.willfrog.agent.platform.service.AgentCreditService;
import world.willfrog.agent.platform.service.AgentMessageService;
import world.willfrog.agent.platform.service.AgentPromptService;
import world.willfrog.agent.platform.service.AgentRunCreditSettlementService;
import world.willfrog.agent.platform.service.AgentRunEventService;
import world.willfrog.agent.platform.service.AgentRunObservabilityService;
import world.willfrog.agent.platform.service.AgentRunStateStore;
import world.willfrog.agent.workflow.AgentRunDatasetRegistry;
import world.willfrog.agent.workflow.TodoItem;
import world.willfrog.agentlangchain.control.LangchainRunConcurrencyScheduler;
import world.willfrog.agentlangchain.control.LangchainRunExecutionGuard;
import world.willfrog.agentlangchain.failure.LangchainFailureMapper;
import world.willfrog.agentlangchain.gateway.RunOwnershipGateway;
import world.willfrog.agentlangchain.planning.LangchainAiPlanner;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

/**
 * 节点事件结构化观测：失败事件与修复事件都要把失败元数据带到事件载荷里。
 */
class LangchainLinearRunPipelineEventTest {

    @Test
    void repairingEventCarriesRepairRoundAndFailureCounts() {
        AgentRunEventService eventService = mock(AgentRunEventService.class);
        LangchainLinearRunPipelineImpl pipeline = pipeline(eventService);
        TodoItem item = TodoItem.builder().id("todo-1").sequence(1).build();
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("python_repair_attempt", 2);
        metadata.put("failed_request_count", 1);
        metadata.put("exit_reason", "NON_ZERO_EXIT");

        pipeline.emitDualPoolTodoNodeEvent("run-1", "user-1", "TODO_NODE_REPAIRING", item, "repair",
                120L, metadata, false, null);

        ArgumentCaptor<Object> payload = ArgumentCaptor.forClass(Object.class);
        verify(eventService).append(eq("run-1"), eq("user-1"), eq("TODO_NODE_REPAIRING"), payload.capture());
        assertThat(asPayload(payload.getValue()))
                .containsEntry("failure_metadata", metadata);
    }

    @Test
    void failedEventStillCarriesFailureMetadata() {
        AgentRunEventService eventService = mock(AgentRunEventService.class);
        LangchainLinearRunPipelineImpl pipeline = pipeline(eventService);
        TodoItem item = TodoItem.builder().id("todo-1").sequence(1).build();
        Map<String, Object> metadata = new LinkedHashMap<>();
        metadata.put("exit_reason", "NON_ZERO_EXIT");

        pipeline.emitDualPoolTodoNodeEvent("run-1", "user-1", "TODO_NODE_FAILED", item, "failed",
                90L, metadata, false, null);

        ArgumentCaptor<Object> payload = ArgumentCaptor.forClass(Object.class);
        verify(eventService).append(eq("run-1"), eq("user-1"), eq("TODO_NODE_FAILED"), payload.capture());
        assertThat(asPayload(payload.getValue()))
                .containsEntry("failure_metadata", metadata);
    }

    @Test
    void executionStartedCarriesPlanningModeAndWorkflow() {
        AgentRunEventService eventService = mock(AgentRunEventService.class);
        LangchainLinearRunPipelineImpl pipeline = pipeline(eventService);
        world.willfrog.agent.platform.entity.AgentRun run = new world.willfrog.agent.platform.entity.AgentRun();
        run.setId("run-1");
        run.setUserId("user-1");
        run.setRestartAttempt(0);

        org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                pipeline, "emitExecutionStarted", run);

        ArgumentCaptor<Object> payload = ArgumentCaptor.forClass(Object.class);
        verify(eventService).append(eq("run-1"), eq("user-1"), eq("EXECUTION_STARTED"), payload.capture());
        assertThat(asPayload(payload.getValue()))
                .containsEntry("planning_mode", "planned")
                .containsEntry("workflow", "pending_plan")
                .containsEntry("run_id", "run-1");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> asPayload(Object payload) {
        return (Map<String, Object>) payload;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static LangchainLinearRunPipelineImpl pipeline(AgentRunEventService eventService) {
        return new LangchainLinearRunPipelineImpl(
                mock(LangchainAiPlanner.class),
                mock(LangchainRunStageModelResolver.class),
                mock(AgentRunMapper.class),
                eventService,
                new ObjectMapper(),
                mock(ObjectProvider.class),
                mock(ObjectProvider.class),
                mock(ObjectProvider.class),
                mock(LangchainFailureMapper.class),
                mock(LangchainFollowUpContextSupport.class),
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
