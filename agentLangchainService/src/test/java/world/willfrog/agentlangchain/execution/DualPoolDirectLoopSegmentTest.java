package world.willfrog.agentlangchain.execution;

import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;
import world.willfrog.agent.platform.config.AgentLlmProperties;
import world.willfrog.agent.platform.entity.AgentRunLlmCallCostTreeAggregate;
import world.willfrog.agent.platform.mapper.AgentRunLlmCallCostMapper;
import world.willfrog.agent.platform.service.AgentLlmLocalConfigLoader;
import world.willfrog.agent.platform.service.AgentRunEventService;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 单循环直接执行分段（DIRECT_LOOP）的执行器行为：首段成功与最终回答、空输出、失败补丁计数、
 * 异步工具挂起后恢复，以及最大轮数与费用预算两个形态专属上限。
 */
class DualPoolDirectLoopSegmentTest extends DualPoolWaitGroupNodeExecutorTestSupport {

    private static final ToolSpecification LOOKUP_SPEC =
            ToolSpecification.builder().name("getStockDaily").description("日线").build();
    private static final ToolSpecification PYTHON_SPEC =
            ToolSpecification.builder().name("executePython").description("执行代码").build();

    @Test
    void firstDirectSegmentReturnsFinalAnswerWithDirectKind() {
        model.enqueue(AiMessage.from("  直接回答  "));

        DualPoolWaitGroupNodeExecutor.Outcome outcome = executor.executeSegment(
                firstDirectSegment(List.of(LOOKUP_SPEC)));

        assertThat(outcome).isInstanceOfSatisfying(DualPoolWaitGroupNodeExecutor.Outcome.Completed.class,
                completed -> {
                    assertThat(completed.resultPatch())
                            .containsEntry("kind", "DIRECT_LOOP")
                            .containsEntry("success", true)
                            .containsEntry("output", "直接回答")
                            .containsEntry("summary", "直接回答")
                            .containsEntry("finalAnswer", "直接回答")
                            .containsEntry("toolCallsUsed", 0)
                            .containsEntry("cumulativeToolCallsUsed", 0);
                });
        List<ChatMessage> messages = model.lastRequest();
        assertThat(messages).as("系统提示、本轮限制、用户消息；direct 不追加依赖事实").hasSize(3);
        assertThat(messages.get(2)).isInstanceOfSatisfying(UserMessage.class, user ->
                assertThat(user.singleText())
                        .contains("用户目标：把这件事做完")
                        .contains("getStockDaily")
                        .doesNotContain("当前任务:"));
    }

    @Test
    void directBlankOutputFailsWithEmptyDirectOutputAndKeepsCumulativeToolCalls() {
        model.enqueue(AiMessage.from("   "));

        DualPoolWaitGroupNodeExecutor.Outcome outcome = executor.executeSegment(
                directSegment(directIdentity(0), directPayload(2), List.of()));

        assertThat(outcome).isInstanceOfSatisfying(DualPoolWaitGroupNodeExecutor.Outcome.Completed.class,
                completed -> assertThat(completed.resultPatch())
                        .containsEntry("kind", "DIRECT_LOOP")
                        .containsEntry("success", false)
                        .containsEntry("failureReason", "empty_direct_output")
                        .containsEntry("toolCallsUsed", 0)
                        .containsEntry("cumulativeToolCallsUsed", 2));
    }

    @Test
    void directInlineToolCallThenBlankOutputCarriesToolCounts() {
        model.enqueue(AiMessage.from(List.of(toolCall("call-stock", "getStockDaily", "{}"))));
        model.enqueue(AiMessage.from("   "));
        dispatcher.outputs.put("getStockDaily", "{\"ok\":true}");

        DualPoolWaitGroupNodeExecutor.Outcome outcome = executor.executeSegment(
                directSegment(directIdentity(0), directPayload(2), List.of(LOOKUP_SPEC)));

        assertThat(dispatcher.inlineDispatched)
                .extracting(NodeToolDispatcher.InlineDispatchRequest::toolName)
                .containsExactly("getStockDaily");
        assertThat(outcome).isInstanceOfSatisfying(DualPoolWaitGroupNodeExecutor.Outcome.Completed.class,
                completed -> assertThat(completed.resultPatch())
                        .containsEntry("kind", "DIRECT_LOOP")
                        .containsEntry("success", false)
                        .containsEntry("failureReason", "empty_direct_output")
                        .containsEntry("toolCallsUsed", 1)
                        .containsEntry("cumulativeToolCallsUsed", 3));
    }

    @Test
    void directSegmentSuspendsForAsyncToolAndResumesWithDirectPayloadKind() throws Exception {
        dispatcher.requiresOperationId = true;
        model.enqueue(AiMessage.from(List.of(toolCall("call-a", "executePython", "{}"))));
        dispatcher.pending.put("executePython", new NodeToolDispatcher.DispatchOutcome.Pending(
                RUN_ID + ":call-a:1", "task-a", dispatchProof(RUN_ID + ":call-a:1", "task-a")));

        DualPoolWaitGroupNodeExecutor.Outcome first = executor.executeSegment(
                firstDirectSegment(List.of(PYTHON_SPEC)));
        long groupId = ((DualPoolWaitGroupNodeExecutor.Outcome.Suspended) first).groupId();
        assertThat(store.memberRows(groupId)).hasSize(1);

        var nextPayload = directNextPayload(0, 0);
        assertThat(nextPayload.path("kind").asText()).isEqualTo("DIRECT_LOOP");
        assertThat(nextPayload.path("workflow").asText()).isEqualTo("direct");
        assertThat(nextPayload.has("nodeLoopCheckpoint")).isTrue();
        assertThat(nextPayload.has("waitGroup")).isFalse();

        Long notificationId = completeMember(groupId, "call-a", "沙箱结果");
        store.consumeRecovery(notificationId, "test-dispatcher", 0L, "test-owner", 1L);
        model.enqueue(AiMessage.from("最终结果"));

        DualPoolWaitGroupNodeExecutor.Outcome second = executor.executeSegment(
                directSegment(directIdentity(1), nextPayload, List.of(PYTHON_SPEC)));

        assertThat(second).isInstanceOfSatisfying(DualPoolWaitGroupNodeExecutor.Outcome.Completed.class,
                completed -> assertThat(completed.resultPatch())
                        .containsEntry("kind", "DIRECT_LOOP")
                        .containsEntry("success", true)
                        .containsEntry("finalAnswer", "最终结果")
                        .containsEntry("toolCallsUsed", 1)
                        .containsEntry("cumulativeToolCallsUsed", 1));
        assertThat(model.lastRequest()).anySatisfy(message ->
                assertThat(message).isInstanceOfSatisfying(ToolExecutionResultMessage.class,
                        result -> assertThat(result.text()).isEqualTo("沙箱结果")));
    }

    @Test
    void directMaxTurnsLimitFailsBeforeModelCallAndWritesLimitEvent() {
        AgentRunLlmCallCostMapper costs = mock(AgentRunLlmCallCostMapper.class);
        when(costs.countByRunTree(RUN_ID)).thenReturn(20L);
        AgentRunEventService events = mock(AgentRunEventService.class);
        installDirectLimits(costs, events, 20, 5.0);

        DualPoolWaitGroupNodeExecutor.Outcome outcome = executor.executeSegment(
                firstDirectSegment(List.of()));

        assertThat(model.requests).as("触发轮数上限后不再调用模型").isEmpty();
        assertThat(outcome).isInstanceOfSatisfying(DualPoolWaitGroupNodeExecutor.Outcome.Completed.class,
                completed -> {
                    assertThat(completed.resultPatch())
                            .containsEntry("kind", "DIRECT_LOOP")
                            .containsEntry("success", false)
                            .containsEntry("failureReason", "direct_loop_max_turns_exceeded");
                    @SuppressWarnings("unchecked")
                    Map<String, Object> metadata =
                            (Map<String, Object>) completed.resultPatch().get("failureMetadata");
                    assertThat(metadata).containsEntry("max_turns", 20);
                    assertThat(((Number) metadata.get("used_turns")).longValue()).isEqualTo(20L);
                });
        ArgumentCaptor<Object> payload = ArgumentCaptor.forClass(Object.class);
        verify(events).append(eq(RUN_ID), eq("user-1"), eq("DIRECT_LOOP_LIMIT"), payload.capture());
        assertThat(payload.getValue()).isInstanceOfSatisfying(Map.class, map ->
                assertThat(map).containsEntry("limit", "max_turns"));
    }

    @Test
    void directCostBudgetLimitFailsWithCostMetadataAndWritesLimitEvent() {
        AgentRunLlmCallCostMapper costs = mock(AgentRunLlmCallCostMapper.class);
        when(costs.countByRunTree(RUN_ID)).thenReturn(3L);
        when(costs.sumCostByRunTree(RUN_ID)).thenReturn(AgentRunLlmCallCostTreeAggregate.builder()
                .costAmount(new BigDecimal("5.00"))
                .providerActualCost(new BigDecimal("4.50"))
                .providerCacheDiscount(new BigDecimal("0.20"))
                .turns(3L)
                .abnormalBillingCount(1L)
                .llmCallFailureCount(0L)
                .build());
        AgentRunEventService events = mock(AgentRunEventService.class);
        installDirectLimits(costs, events, 20, 5.0);

        DualPoolWaitGroupNodeExecutor.Outcome outcome = executor.executeSegment(
                firstDirectSegment(List.of()));

        assertThat(model.requests).isEmpty();
        assertThat(outcome).isInstanceOfSatisfying(DualPoolWaitGroupNodeExecutor.Outcome.Completed.class,
                completed -> {
                    assertThat(completed.resultPatch())
                            .containsEntry("success", false)
                            .containsEntry("failureReason", "direct_loop_cost_budget_exceeded");
                    @SuppressWarnings("unchecked")
                    Map<String, Object> metadata =
                            (Map<String, Object>) completed.resultPatch().get("failureMetadata");
                    assertThat(metadata).containsEntry("cost_usd", 5.0)
                            .containsEntry("provider_actual_cost", 4.5)
                            .containsEntry("max_cost_usd", 5.0);
                    assertThat(((Number) metadata.get("abnormal_billing_count")).longValue()).isEqualTo(1L);
                });
        ArgumentCaptor<Object> payload = ArgumentCaptor.forClass(Object.class);
        verify(events).append(eq(RUN_ID), eq("user-1"), eq("DIRECT_LOOP_LIMIT"), payload.capture());
        assertThat(payload.getValue()).isInstanceOfSatisfying(Map.class, map ->
                assertThat(map).containsEntry("limit", "max_cost_usd"));
    }

    @Test
    void directBelowLimitsStillRunsModelTurn() {
        AgentRunLlmCallCostMapper costs = mock(AgentRunLlmCallCostMapper.class);
        when(costs.countByRunTree(RUN_ID)).thenReturn(19L);
        when(costs.sumCostByRunTree(RUN_ID)).thenReturn(AgentRunLlmCallCostTreeAggregate.builder()
                .costAmount(new BigDecimal("0.50"))
                .providerActualCost(new BigDecimal("0.40"))
                .turns(19L)
                .abnormalBillingCount(0L)
                .llmCallFailureCount(0L)
                .build());
        AgentRunEventService events = mock(AgentRunEventService.class);
        installDirectLimits(costs, events, 20, 5.0);
        model.enqueue(AiMessage.from("正常回答"));

        DualPoolWaitGroupNodeExecutor.Outcome outcome = executor.executeSegment(
                firstDirectSegment(List.of()));

        assertThat(outcome).isInstanceOfSatisfying(DualPoolWaitGroupNodeExecutor.Outcome.Completed.class,
                completed -> assertThat(completed.resultPatch())
                        .containsEntry("success", true)
                        .containsEntry("finalAnswer", "正常回答"));
        verify(events, never()).append(anyString(), anyString(), eq("DIRECT_LOOP_LIMIT"), any());
    }

    private void installDirectLimits(AgentRunLlmCallCostMapper costs, AgentRunEventService events,
                                     int maxTurns, double maxCostUsd) {
        AgentLlmProperties properties = new AgentLlmProperties();
        properties.getAgent().getDirectLoop().setMaxTurns(maxTurns);
        properties.getAgent().getDirectLoop().setMaxCostUsd(maxCostUsd);
        AgentLlmLocalConfigLoader loader = mock(AgentLlmLocalConfigLoader.class);
        when(loader.current()).thenReturn(Optional.of(properties));
        ReflectionTestUtils.setField(executor, "agentRunLlmCallCostMapper", costs);
        ReflectionTestUtils.setField(executor, "agentLlmConfigLoader", loader);
        ReflectionTestUtils.setField(executor, "eventService", events);
    }
}
