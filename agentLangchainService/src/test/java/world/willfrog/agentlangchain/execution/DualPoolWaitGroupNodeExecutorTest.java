package world.willfrog.agentlangchain.execution;

import com.fasterxml.jackson.databind.JsonNode;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import dev.langchain4j.service.tool.ToolProvider;
import dev.langchain4j.service.tool.ToolProviderResult;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.test.util.ReflectionTestUtils;
import world.willfrog.agent.platform.exception.RunBudgetException;
import world.willfrog.agent.platform.exception.RunInterruptedException;
import world.willfrog.agent.platform.dataanalysis.PythonRepairContext;
import world.willfrog.agent.platform.dataanalysis.PythonRiskReplayEvidenceMissingException;
import world.willfrog.agent.platform.wait.WaitGroupIdentity;
import world.willfrog.agent.platform.wait.WaitMemberState;
import world.willfrog.agent.platform.workitem.NodeWorkItemMutationResult;
import world.willfrog.agent.platform.workitem.NodeWorkItemStore;
import world.willfrog.agent.platform.config.AgentLlmProperties;
import world.willfrog.agent.platform.config.StressTestProperties;
import world.willfrog.agent.platform.context.AgentContext;
import world.willfrog.agent.platform.tooljob.ToolJobDispatchStore;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.agent.platform.mapper.AgentRunMapper;
import world.willfrog.agent.platform.service.AgentLlmLocalConfigLoader;
import world.willfrog.agent.platform.service.AgentRunEventService;
import world.willfrog.agent.platform.service.AgentRunObservabilityService;
import world.willfrog.agent.platform.service.PythonRiskReviewService;
import world.willfrog.agent.workflow.AgentRunDatasetRegistry;
import world.willfrog.agent.workflow.AgentRunDatasetSnapshot;
import world.willfrog.agent.tools.compaction.ToolOutputCompactionService;
import world.willfrog.agent.tools.python.PythonSandboxTools;
import world.willfrog.agent.tools.router.ToolResultCacheService;
import world.willfrog.agent.tools.router.ToolRouter;
import world.willfrog.agentlangchain.config.LangchainToolConcurrencyThrottle;
import world.willfrog.agentlangchain.tools.ToolRouterToolExecutor;
import world.willfrog.alphafrogmicro.common.deployment.DeploymentIdentity;
import world.willfrog.alphafrogmicro.common.deployment.DeploymentIdentityProvider;
import world.willfrog.alphafrogmicro.sandbox.idl.AcquireWorkspaceResponse;
import world.willfrog.alphafrogmicro.sandbox.idl.PythonSandboxService;
import world.willfrog.alphafrogmicro.sandbox.idl.WorkspaceResult;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.doAnswer;
import world.willfrog.agentlangchain.control.dualpool.FrozenEffectiveSettings;
import world.willfrog.agentlangchain.control.dualpool.TestSchedulerSettings;

/**
 * 共用节点执行器的行为自检：正常领取只发一次模型请求，未执行的准入错误允许有限修正；
 * 有合法工具请求就先落整组再派发；同步结果当场写终态；
 * 恢复时按成员原始序号把结果接回；连续多个等待组的分段序号依次加一。
 *
 * <p>这里用的是内存版存储与脚本化模型，证明的是执行器自己的顺序与配对规则。真库上的并发条件更新、
 * 唯一约束与锁顺序不在本用例的范围内。</p>
 */
class DualPoolWaitGroupNodeExecutorTest extends DualPoolWaitGroupNodeExecutorTestSupport {

    // ==================== 完成与失败 ====================

    @ParameterizedTest
    @ValueSource(strings = {"WORKSPACE_DIRTY", "PYTHON_RISK_REJECTED"})
    @SuppressWarnings("unchecked")
    void immediatePythonRefusalKeepsItsFullFailureThroughTheRealDispatchChain(String errorCode) throws Exception {
        // 真工具生成拒绝正文，真路由器判定 ok=false；只替换数据库、风险评估与远端 RPC 边界。
        PythonSandboxTools pythonTools = spy(new PythonSandboxTools(objectMapper));
        ReflectionTestUtils.setField(pythonTools, "promptTexts", new world.willfrog.agent.tools.prompt.ProducerPromptTexts(promptFixture.reader()));
        ReflectionTestUtils.setField(pythonTools, "terminalPromptTexts", new world.willfrog.agent.platform.prompt.TerminalResultPromptTexts(promptFixture.reader()));
        PythonSandboxService sandbox = mock(PythonSandboxService.class);
        AgentRunMapper runs = mock(AgentRunMapper.class);
        AgentRun run = new AgentRun();
        run.setExt("{\"python_workspace_enabled\":true}");
        String deploymentGeneration = "gen-" + "a".repeat(64);
        when(runs.findByIdForDeployment(eq(RUN_ID), eq("stable"), isNull()))
                .thenReturn(run);
        ReflectionTestUtils.setField(pythonTools, "agentRunMapper", runs);
        ReflectionTestUtils.setField(pythonTools, "deploymentIdentityProvider", (DeploymentIdentityProvider)
                () -> new DeploymentIdentity("stable", deploymentGeneration));
        ReflectionTestUtils.setField(pythonTools, "pythonSandboxService", sandbox);
        AgentRunDatasetRegistry datasets = mock(AgentRunDatasetRegistry.class);
        when(datasets.snapshot(RUN_ID)).thenReturn(new AgentRunDatasetSnapshot(List.of(), List.of()));
        ReflectionTestUtils.setField(pythonTools, "agentRunDatasetRegistry", datasets);
        PythonRiskReviewService review = mock(PythonRiskReviewService.class);
        when(review.evaluate(any(), any(), any())).thenReturn(new PythonRiskReviewService.Evaluation(
                !"PYTHON_RISK_REJECTED".equals(errorCode), 90, false));
        ReflectionTestUtils.setField(pythonTools, "pythonRiskReviewService", review);
        if ("WORKSPACE_DIRTY".equals(errorCode)) {
            when(sandbox.acquireWorkspace(any())).thenReturn(AcquireWorkspaceResponse.newBuilder()
                    .setWorkspaceResult(WorkspaceResult.WORKSPACE_DIRTY).build());
        }
        AtomicReference<String> originalOutput = new AtomicReference<>();
        doAnswer(invocation -> {
            world.willfrog.alphafrogmicro.common.racing.prompt.PromptText output =
                    (world.willfrog.alphafrogmicro.common.racing.prompt.PromptText) invocation.callRealMethod();
            originalOutput.set(output.text());
            return output;
        }).when(pythonTools).executePythonPrompt(any(), any(), any(), any(), any());

        AgentLlmLocalConfigLoader config = mock(AgentLlmLocalConfigLoader.class);
        when(config.current()).thenReturn(Optional.empty());
        SimpleMeterRegistry meters = new SimpleMeterRegistry();
        ToolOutputCompactionService compaction = new ToolOutputCompactionService(null, null, config, objectMapper);
        ToolResultCacheService cache = new ToolResultCacheService(null, objectMapper, config, compaction, meters);
        cache.init();
        AgentLlmProperties properties = new AgentLlmProperties();
        properties.getRuntime().getExecution().setStaticPrecheckEnabled(false);
        // 这个请求只调用 Python，其余工具不需要接线。缓存与路由器都是实际实现。
        ToolRouter router = new ToolRouter(null, null, null, pythonTools, null, null, null, null,
                null, properties, cache, null, mock(AgentRunObservabilityService.class),
                objectMapper, meters, new StressTestProperties());
        ReflectionTestUtils.setField(router, "promptPreparation",
                new world.willfrog.agent.tools.router.ToolRouterPromptPreparation(promptFixture.reader(), objectMapper));
        ToolRouterToolExecutor toolExecutor = new ToolRouterToolExecutor(router, objectMapper,
                mock(AgentRunEventService.class), new LangchainToolConcurrencyThrottle(false, 20, 60),
                mock(ToolJobDispatchStore.class),
                new world.willfrog.agentlangchain.tools.ToolExecutorPromptPreparation(promptFixture.reader(), objectMapper));
        ToolSpecification spec = ToolSpecification.builder().name("executePython").build();
        ToolProvider provider = request -> new ToolProviderResult(Map.of(spec, toolExecutor));
        ObjectProvider<ToolProvider> providers = mock(ObjectProvider.class);
        when(providers.getIfAvailable()).thenReturn(provider);
        LangchainNodeToolDispatcher actualDispatcher = new LangchainNodeToolDispatcher(providers, objectMapper);
        executor = promptFixture.configureDualPool(new DualPoolWaitGroupNodeExecutor(promptService, guard, store, actualDispatcher, publisher,
                objectMapper, TestSchedulerSettings.propertyOnly(
                        "agent.langchain.dual-pool.wait-group.max-members", "16"),
                1024 * 1024, 2000L, new FrozenEffectiveSettings()));
        model.enqueue(AiMessage.from(List.of(toolCall("python-refusal", "executePython",
                "{\"code\":\"print(1)\"}"))));

        AgentContext.setRunId(RUN_ID);
        AgentContext.setUserId("user-1");
        try {
            DualPoolWaitGroupNodeExecutor.Outcome outcome = executor.executeSegment(firstSegment(List.of(spec)));
            long groupId = ((DualPoolWaitGroupNodeExecutor.Outcome.Suspended) outcome).groupId();
            assertThat(store.memberRows(groupId)).hasSize(1);
            InMemoryWaitGroupStore.FakeMember member = store.memberRows(groupId).get(0);
            assertThat(member.state).isEqualTo(WaitMemberState.FAILED.name());
            JsonNode persisted = objectMapper.readTree(member.resultRefJson);
            assertThat(persisted.path("status").asText()).isEqualTo("FAILED");
            assertThat(persisted.path("output").asText()).isEqualTo(originalOutput.get());
            JsonNode body = objectMapper.readTree(persisted.path("output").asText());
            assertThat(body.path("ok").asBoolean(true)).isFalse();
            assertThat(body.path("error").path("code").asText()).isEqualTo(errorCode);
            assertThat(body.path("data").has("taskId")).isFalse();
            assertThat(body.path("data").has("task_id")).isFalse();
            assertThat(persisted.has("taskId")).isFalse();
            assertThat(member.dispatchProofJson).isNull();
            verify(sandbox, never()).createTask(any());
            verify(review).evaluate(any(), eq(RUN_ID), eq("print(1)"));
            assertThat(publisher.published).as("拒绝已作为失败终态入库，等待组齐备后可恢复模型回合").hasSize(1);
        } finally {
            AgentContext.clear();
            meters.close();
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {true, false})
    void interruptedSqlOutcomeDoesNotLeaveOtherMembersUndispatched(boolean committed) {
        dispatcher.requiresOperationId = true;
        model.enqueue(AiMessage.from(List.of(toolCall("sql", "executeQuery", "{}"),
                toolCall("other", "lookup", "{}"))));
        dispatcher.pending.put("executeQuery", committed
                ? new NodeToolDispatcher.DispatchOutcome.Pending(RUN_ID + ":sql:1", null,
                    dispatchProof(RUN_ID + ":sql:1", null))
                : new NodeToolDispatcher.DispatchOutcome.Failed("WAIT_GROUP_PREPARING_NOT_RECORDED"));
        dispatcher.beforeDispatch = () -> Thread.currentThread().interrupt();
        try {
            executor.executeSegment(firstSegment(List.of()));
            long group = store.groupRows().get(0).id;
            assertThat(store.memberRows(group)).as("普通工具内联完成，等待组里只剩异步作业")
                    .hasSize(1);
            assertThat(store.memberRows(group).get(0).state).isEqualTo(committed ? "RUNNING" : "FAILED");
            assertThat(dispatcher.inlineDispatched).extracting(NodeToolDispatcher.InlineDispatchRequest::toolName)
                    .containsExactly("lookup");
            assertThat(dispatcher.dispatched).hasSize(1);
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void aReplyWithoutToolRequestsCompletesTheNode() {
        model.enqueue(AiMessage.from("  结论如下  "));
        DualPoolWaitGroupNodeExecutor.Outcome outcome = executor.executeSegment(firstSegment(List.of()));

        assertThat(outcome).isInstanceOfSatisfying(DualPoolWaitGroupNodeExecutor.Outcome.Completed.class,
                completed -> {
                    assertThat(completed.resultPatch()).containsEntry("success", true);
                    assertThat(completed.resultPatch()).containsEntry("output", "结论如下");
                    assertThat(completed.resultPatch()).containsEntry("summary", "结论如下");
                    // 本段没有执行工具；载荷里协调回合给的 Run 级累计是 2。
                    assertThat(completed.resultPatch()).containsEntry("toolCallsUsed", 0);
                    assertThat(completed.resultPatch()).containsEntry("cumulativeToolCallsUsed", 2);
                });
        assertThat(store.events()).as("没有工具请求就不该动等待组").isEmpty();
    }

    @Test
    void aBlankReplyFailsTheNodeWithEmptyOutput() {
        model.enqueue(AiMessage.from("   "));
        DualPoolWaitGroupNodeExecutor.Outcome outcome = executor.executeSegment(firstSegment(List.of()));

        assertThat(outcome).isInstanceOfSatisfying(DualPoolWaitGroupNodeExecutor.Outcome.Completed.class,
                completed -> {
                    assertThat(completed.resultPatch()).containsEntry("success", false);
                    assertThat(completed.resultPatch()).containsEntry("failureReason",
                            "empty_todo_output:" + NODE_ID);
                });
    }

    // ==================== 修复回合 ====================

    @Test
    void aRepairRoundThatNeverExecutesTheToolFailsWithExecuteRequired() {
        model.enqueue(AiMessage.from("我把改好的代码说明一下，不再执行"));
        PythonRepairRound.Repair repair = new PythonRepairRound.Repair(
                1, true, repairInstruction(), new PythonRepairContext(1, List.of("sha256:failed")), Map.of());

        DualPoolWaitGroupNodeExecutor.Outcome outcome = executor.executeSegment(segmentExecution(
                segmentIdentity(0), startPayload(), request(model, null, List.of()), repair));

        assertThat(outcome).isInstanceOfSatisfying(DualPoolWaitGroupNodeExecutor.Outcome.Completed.class,
                completed -> {
                    assertThat(completed.resultPatch()).containsEntry("success", false);
                    assertThat(completed.resultPatch()).containsEntry("failureReason",
                            "python_repair_execute_required");
                    @SuppressWarnings("unchecked")
                    Map<String, Object> metadata =
                            (Map<String, Object>) completed.resultPatch().get("failureMetadata");
                    assertThat(metadata)
                            .containsEntry("python_repair_postcondition_failed", true)
                            .containsEntry("required_tool", "executePython")
                            .containsEntry("repair_attempt", 1);
                });
        assertThat(model.requests).as("修复回合仍会问模型一次").hasSize(1);
        assertThat(model.lastRequest().stream().filter(UserMessage.class::isInstance)
                .map(UserMessage.class::cast).map(UserMessage::singleText))
                .as("修复说明作为用户消息追加在成员结果之后")
                .anyMatch(text -> text.contains("修复轮次说明"));
    }

    @Test
    void aRepairRoundThatExecutesOnlyOtherToolsFailsWithExecuteRequired() {
        model.enqueue(AiMessage.from(List.of(toolCall("lookup-1", "lookup", "{}"))));
        model.enqueue(AiMessage.from("数据已经看到了，就到这里"));
        dispatcher.outputs.put("lookup", "{\"ok\":true}");
        PythonRepairRound.Repair repair = new PythonRepairRound.Repair(
                1, true, repairInstruction(), new PythonRepairContext(1, List.of("sha256:failed")), Map.of());

        DualPoolWaitGroupNodeExecutor.Outcome outcome = executor.executeSegment(segmentExecution(
                segmentIdentity(0), startPayload(), request(model, null, List.of()), repair));

        assertThat(outcome).isInstanceOfSatisfying(DualPoolWaitGroupNodeExecutor.Outcome.Completed.class,
                completed -> assertThat(completed.resultPatch())
                        .containsEntry("failureReason", "python_repair_execute_required"));
        assertThat(dispatcher.inlineDispatched).extracting(NodeToolDispatcher.InlineDispatchRequest::toolName)
                .containsExactly("lookup");
        assertThat(model.requests).as("普通工具的结果先交回模型，再在收尾时判后置条件").hasSize(2);
    }

    @Test
    void aRepairRoundContinuationWithoutAnInstructionStillRequiresExecution() {
        model.enqueue(AiMessage.from("原样重放被拒绝之后，我只想解释一下"));
        // 修复回合里的原地拒绝会让控制权经过一个只有失败结果的分段再回到模型：仍属同一轮修复，
        // 说明在上一段已经追加过，这一段的判定不带说明。
        PythonRepairRound.Repair repair = new PythonRepairRound.Repair(
                1, false, null, new PythonRepairContext(1, List.of("sha256:failed")), Map.of());

        DualPoolWaitGroupNodeExecutor.Outcome outcome = executor.executeSegment(segmentExecution(
                segmentIdentity(0), startPayload(), request(model, null, List.of()), repair));

        assertThat(outcome).isInstanceOfSatisfying(DualPoolWaitGroupNodeExecutor.Outcome.Completed.class,
                completed -> assertThat(completed.resultPatch())
                        .containsEntry("failureReason", "python_repair_execute_required"));
        assertThat(model.requests).hasSize(1);
        assertThat(model.lastRequest().stream().filter(UserMessage.class::isInstance)
                .map(UserMessage.class::cast).map(UserMessage::singleText))
                .as("续段不重复追加修复说明")
                .noneMatch(text -> text.contains("修复轮次说明"));
    }

    @Test
    void anExhaustedRepairRoundFailsWithoutCallingTheModel() {
        PythonRepairRound.Exhausted exhausted = new PythonRepairRound.Exhausted(
                "python_repair_exhausted",
                Map.of("python_repair_exhausted", true, "max_attempts", 3,
                        "failed_request_count", 3, "python_repair_attempt", 2),
                new PythonRepairContext(3, List.of("sha256:a", "sha256:b", "sha256:c")));

        DualPoolWaitGroupNodeExecutor.Outcome outcome = executor.executeSegment(segmentExecution(
                segmentIdentity(0), startPayload(), request(model, null, List.of()), exhausted));

        assertThat(outcome).isInstanceOfSatisfying(DualPoolWaitGroupNodeExecutor.Outcome.Completed.class,
                completed -> {
                    assertThat(completed.resultPatch()).containsEntry("success", false);
                    assertThat(completed.resultPatch()).containsEntry("failureReason", "python_repair_exhausted");
                    @SuppressWarnings("unchecked")
                    Map<String, Object> metadata =
                            (Map<String, Object>) completed.resultPatch().get("failureMetadata");
                    assertThat(metadata).containsEntry("python_repair_attempt", 2)
                            .containsEntry("failed_request_count", 3);
                });
        assertThat(model.requests).as("修复次数用尽不再问模型").isEmpty();
    }

    @Test
    void anUnrepairableTerminalFailureFailsWithoutCallingTheModel() {
        PythonRepairRound.TerminalFailure terminal = new PythonRepairRound.TerminalFailure(
                "external_tool_terminal_failure",
                new PythonRepairContext(0, List.of("sha256:timeout")));

        DualPoolWaitGroupNodeExecutor.Outcome outcome = executor.executeSegment(segmentExecution(
                segmentIdentity(0), startPayload(), request(model, null, List.of()), terminal));

        assertThat(outcome).isInstanceOfSatisfying(DualPoolWaitGroupNodeExecutor.Outcome.Completed.class,
                completed -> assertThat(completed.resultPatch())
                        .containsEntry("success", false)
                        .containsEntry("failureReason", "external_tool_terminal_failure"));
        assertThat(model.requests).as("不可修复失败不再问模型").isEmpty();
    }

    /** 带真实指令来源的修复说明：应用消息必须带来源，测试里用与主流程一致的结构造一份。 */
    private static world.willfrog.alphafrogmicro.common.racing.prompt.PromptText repairInstruction() {
        var source = new world.willfrog.alphafrogmicro.common.racing.prompt.PromptVersionSource(
                "test", "scope", "pythonRepairStageInstruction", 1L, "purpose",
                null, null, null, null, null, null, null);
        return new world.willfrog.alphafrogmicro.common.racing.prompt.PromptText(
                "修复轮次说明：请修改代码后重新执行", List.of(source));
    }

    // ==================== 先落库、再派发 ====================

    @Test
    void theWholeGroupIsPersistedBeforeTheFirstToolRuns() {
        dispatcher.requiresOperationId = true;
        model.enqueue(AiMessage.from(List.of(
                toolCall("call-a", "executePython", "{\"code\":\"print(1)\"}"),
                toolCall("call-b", "executeQuery", "{\"sql\":\"select 1\"}"))));
        dispatcher.outputs.put("executePython", "日线数据");
        dispatcher.outputs.put("executeQuery", "搜索结果");
        List<List<String>> eventsWhenDispatchStarts = new ArrayList<>();
        dispatcher.beforeDispatch = () -> eventsWhenDispatchStarts.add(store.events());

        DualPoolWaitGroupNodeExecutor.Outcome outcome = executor.executeSegment(firstSegment(List.of()));

        assertThat(outcome).isInstanceOfSatisfying(DualPoolWaitGroupNodeExecutor.Outcome.Suspended.class,
                suspended -> {
                    assertThat(suspended.memberCount()).isEqualTo(2);
                    assertThat(suspended.nextSegmentSequence()).isEqualTo(1);
                });
        List<String> firstDispatch = eventsWhenDispatchStarts.get(0);
        assertThat(firstDispatch).as("派发之前整组已经落库")
                .anyMatch(event -> event.startsWith("segment_closed:"));
        assertThat(firstDispatch).as("派发之前没有任何成员结果写进去")
                .noneMatch(event -> event.startsWith("member_done:"));
        assertThat(dispatcher.dispatched)
                .as("按成员原始序号逐个派发，工具名与身份一一对应")
                .extracting(NodeToolDispatcher.DispatchRequest::memberSeq,
                        NodeToolDispatcher.DispatchRequest::toolCallId,
                        NodeToolDispatcher.DispatchRequest::toolName)
                .containsExactly(
                        org.assertj.core.groups.Tuple.tuple(0, "call-a", "executePython"),
                        org.assertj.core.groups.Tuple.tuple(1, "call-b", "executeQuery"));
    }

    // ==================== 同步成员当场结束 ====================

    @Test
    void synchronousMembersFinishInPlaceAndTheNextSegmentIsPublished() {
        dispatcher.requiresOperationId = true;
        model.enqueue(AiMessage.from(List.of(
                toolCall("call-a", "executePython", "{}"),
                toolCall("call-b", "executeQuery", "{}"),
                toolCall("call-c", "executePython", "{}"))));

        DualPoolWaitGroupNodeExecutor.Outcome outcome = executor.executeSegment(firstSegment(List.of()));

        long groupId = ((DualPoolWaitGroupNodeExecutor.Outcome.Suspended) outcome).groupId();
        assertThat(store.memberRows(groupId)).as("三个成员都落了终态")
                .extracting(row -> row.state)
                .containsExactly(WaitMemberState.SUCCEEDED.name(),
                        WaitMemberState.SUCCEEDED.name(), WaitMemberState.SUCCEEDED.name());
        assertThat(store.events()).as("计数加满写出恢复通知").anyMatch(event -> event.startsWith("group_ready:"));
        assertThat(publisher.published).as("组齐备之后立刻放行下一段").hasSize(1);
        assertThat(publisher.published.get(0).segment().segmentSequence()).isEqualTo(1);
        assertThat(store.promoted(new WaitGroupIdentity(segmentIdentity(1), 0)))
                .as("等待组被消费成已交接，下一段放成可恢复").isTrue();
    }

    @Test
    void aJsonbRejectOnTheFirstWritePropagatesInsteadOfRewritingTheResult() {
        dispatcher.requiresOperationId = true;
        dispatcher.outputs.put("executeQuery", "CANNOT_STORE_THIS_OUTPUT");
        store.rejectCompleteMemberJsonContaining = "CANNOT_STORE_THIS_OUTPUT";
        model.enqueue(AiMessage.from(List.of(toolCall("call-a", "executeQuery", "{\"sql\":\"select 1\"}"))));

        assertThatThrownBy(() -> executor.executeSegment(firstSegment(List.of())))
                .hasMessageContaining("simulated jsonb reject");

        // 写不进去就整笔抛回，由工作项的租约与领取轮次决定重试；不再用短失败载荷
        // 把一条成功的结果改写成失败，也不会把组推成齐备。
        assertThat(store.events()).noneMatch(event -> event.startsWith("group_ready:"));
        assertThat(store.groupRows()).flatExtracting(group -> store.memberRows(group.id))
                .noneMatch(row -> WaitMemberState.FAILED.name().equals(row.state)
                        && row.resultRefJson != null
                        && row.resultRefJson.contains(WaitMemberResultPayload.PERSIST_FAILED));
        assertThat(publisher.published).isEmpty();
    }

    @Test
    void missingRiskReplayEvidenceFinishesTheGroupAndFailsTheNodeWithoutAnotherModelCall() {
        model.enqueue(AiMessage.from(List.of(
                toolCall("call-a", "searchWeb", "{}"),
                toolCall("call-b", "executePython", "{\"code\":\"print(1)\"}"))));
        dispatcher.requiresOperationId = true;
        dispatcher.beforeDispatch = () -> {
            if (dispatcher.inlineDispatched.size() == 1 && dispatcher.dispatched.isEmpty()) {
                throw new PythonRiskReplayEvidenceMissingException(RUN_ID + ":call-b:1");
            }
        };

        DualPoolWaitGroupNodeExecutor.Outcome first = executor.executeSegment(firstSegment(List.of()));

        long groupId = ((DualPoolWaitGroupNodeExecutor.Outcome.Suspended) first).groupId();
        assertThat(store.memberRows(groupId)).as("普通工具已经内联完成，等待组里只剩异步作业这一条")
                .extracting(row -> row.state)
                .containsExactly(WaitMemberState.FAILED.name());
        assertThat(store.memberRows(groupId).get(0).resultRefJson)
                .contains("python_risk_replay_evidence_missing");
        assertThat(publisher.published).hasSize(1);

        DualPoolWaitGroupNodeExecutor.Outcome resumed = executor.executeSegment(
                segment(segmentIdentity(1), nextPayload(0, 0)));
        assertThat(resumed).isInstanceOfSatisfying(DualPoolWaitGroupNodeExecutor.Outcome.Completed.class,
                completed -> assertThat(completed.resultPatch())
                        .containsEntry("success", false)
                        .containsEntry("failureReason", "python_risk_replay_evidence_missing"));
        assertThat(model.requests).as("风险决定缺少原请求时不再询问模型或重新派发脚本").hasSize(1);
        assertThat(dispatcher.dispatched).as("异步作业的派发在写证明前中止").isEmpty();
        assertThat(dispatcher.inlineDispatched).hasSize(1);
    }

    // ==================== 结果按原始序号接回 ====================

    @Test
    void resumedSegmentReadsMemberResultsInOriginalOrder() {
        // 第一段：三个异步工具，结果乱序到达（先 2、再 0、最后 1）。
        dispatcher.requiresOperationId = true;
        model.enqueue(AiMessage.from(List.of(
                toolCall("call-a", "executePython", "{}"),
                toolCall("call-b", "executePython", "{}"),
                toolCall("call-c", "executePython", "{}"))));
        dispatcher.pendingByCallId.put("call-a", new NodeToolDispatcher.DispatchOutcome.Pending(
                RUN_ID + ":call-a:1", "task-a",
                dispatchProof(RUN_ID + ":call-a:1", "task-a")));
        dispatcher.pendingByCallId.put("call-b", new NodeToolDispatcher.DispatchOutcome.Pending(
                RUN_ID + ":call-b:1", "task-b",
                dispatchProof(RUN_ID + ":call-b:1", "task-b")));
        dispatcher.pendingByCallId.put("call-c", new NodeToolDispatcher.DispatchOutcome.Pending(
                RUN_ID + ":call-c:1", "task-c",
                dispatchProof(RUN_ID + ":call-c:1", "task-c")));
        DualPoolWaitGroupNodeExecutor.Outcome first = executor.executeSegment(firstSegment(List.of()));
        long groupId = ((DualPoolWaitGroupNodeExecutor.Outcome.Suspended) first).groupId();
        assertThat(store.memberRows(groupId)).extracting(row -> row.state)
                .as("交给后台的成员还没结束").containsExactly(WaitMemberState.RUNNING.name(),
                        WaitMemberState.RUNNING.name(), WaitMemberState.RUNNING.name());

        // 后台结果乱序回来：第 3 个、第 1 个、第 2 个。
        completeMember(groupId, "call-c", "第三个结果");
        completeMember(groupId, "call-a", "第一个结果");
        Long notificationId = completeMember(groupId, "call-b", "第二个结果");
        assertThat(notificationId).as("最后一个成员让整组齐备").isNotNull();
        store.consumeRecovery(notificationId, "test-dispatcher", 0L, "test-owner", 1L);

        JsonNode nextPayload = nextPayload(0, 0);
        model.enqueue(AiMessage.from("汇总完成"));
        DualPoolWaitGroupNodeExecutor.Outcome second = executor.executeSegment(
                segment(segmentIdentity(1), nextPayload));

        assertThat(second).isInstanceOfSatisfying(DualPoolWaitGroupNodeExecutor.Outcome.Completed.class,
                completed -> {
                    assertThat(completed.resultPatch()).containsEntry("output", "汇总完成");
                    assertThat(completed.resultPatch()).containsEntry("toolCallsUsed", 3);
                    assertThat(completed.resultPatch()).containsEntry("cumulativeToolCallsUsed", 5);
                });
        List<ChatMessage> messages = model.lastRequest();
        assertThat(messages).as("系统 + 本轮限制 + 依赖事实 + 用户 + 助手 + 三条工具结果").hasSize(8);
        assertThat(messages.subList(5, 8)).allSatisfy(message ->
                assertThat(message).isInstanceOf(ToolExecutionResultMessage.class));
        assertThat(messages.subList(5, 8)).extracting(message ->
                        ((ToolExecutionResultMessage) message).id())
                .as("按成员原始序号接回，与完成先后无关")
                .containsExactly("call-a", "call-b", "call-c");
        assertThat(messages.subList(5, 8)).extracting(message ->
                        ((ToolExecutionResultMessage) message).text())
                .containsExactly("第一个结果", "第二个结果", "第三个结果");
    }

    @Test
    void changingToolBudgetFollowsStackedToolResults() {
        RootTreeCallBudget budget = mock(RootTreeCallBudget.class);
        ReflectionTestUtils.setField(executor, "rootTreeCallBudget", budget);
        int[] used = {2};
        when(budget.toolCallBudgetStatus(RUN_ID)).thenAnswer(invocation ->
                new RootTreeCallBudget.ToolCallBudgetStatus(
                        "tool_calls", false, used[0], 10, 10L - used[0], "本运行"));
        dispatcher.requiresOperationId = true;
        model.enqueue(AiMessage.from(List.of(toolCall("call-a", "executePython", "{}"))));
        dispatcher.pending.put("executePython", new NodeToolDispatcher.DispatchOutcome.Pending(
                RUN_ID + ":call-a:1", "task-a",
                dispatchProof(RUN_ID + ":call-a:1", "task-a")));

        DualPoolWaitGroupNodeExecutor.Outcome first = executor.executeSegment(firstSegment(List.of()));
        long groupId = ((DualPoolWaitGroupNodeExecutor.Outcome.Suspended) first).groupId();
        List<ChatMessage> firstRequest = List.copyOf(model.lastRequest());
        assertThat(firstRequest).hasSize(5);
        assertThat(((SystemMessage) firstRequest.get(1)).text()).doesNotContain("剩余");
        assertThat(((UserMessage) firstRequest.get(4)).singleText()).contains("已用2次", "剩余8次");

        Long notificationId = completeMember(groupId, "call-a", "行情结果");
        store.consumeRecovery(notificationId, "test-dispatcher", 0L, "test-owner", 1L);
        used[0] = 3;
        model.enqueue(AiMessage.from("汇总完成"));
        executor.executeSegment(segment(segmentIdentity(1), nextPayload(0, 0)));
        List<ChatMessage> secondRequest = model.lastRequest();

        assertThat(secondRequest.subList(0, firstRequest.size())).containsExactlyElementsOf(firstRequest);
        assertThat(secondRequest.get(6)).isInstanceOf(ToolExecutionResultMessage.class);
        assertThat(((ToolExecutionResultMessage) secondRequest.get(6)).text()).isEqualTo("行情结果");
        assertThat(((UserMessage) secondRequest.get(7)).singleText()).contains("已用3次", "剩余7次");
        assertThat(((SystemMessage) secondRequest.get(1)).text())
                .isEqualTo(((SystemMessage) firstRequest.get(1)).text());
    }

    @Test
    void consecutiveWaitGroupsAdvanceTheSegmentSequence() {
        dispatcher.requiresOperationId = true;
        model.enqueue(AiMessage.from(List.of(toolCall("call-a", "executePython", "{}"))));
        executor.executeSegment(firstSegment(List.of()));
        JsonNode nextPayload = nextPayload(0, 0);
        // 第二段又把另一个异步工具请求交给后台，于是产生第二个等待组。
        model.enqueue(AiMessage.from(List.of(toolCall("call-b", "executeQuery", "{}"))));
        dispatcher.pending.put("executeQuery", new NodeToolDispatcher.DispatchOutcome.Pending(
                RUN_ID + ":call-b:1", "task-b",
                dispatchProof(RUN_ID + ":call-b:1", "task-b")));

        DualPoolWaitGroupNodeExecutor.Outcome second = executor.executeSegment(
                segment(segmentIdentity(1), nextPayload));

        assertThat(second).isInstanceOfSatisfying(DualPoolWaitGroupNodeExecutor.Outcome.Suspended.class,
                suspended -> {
                    assertThat(suspended.modelTurn()).as("第二个等待组来自第二次模型回复").isEqualTo(1);
                    assertThat(suspended.nextSegmentSequence()).isEqualTo(2);
                });
        assertThat(store.memberRows(((DualPoolWaitGroupNodeExecutor.Outcome.Suspended) second).groupId()))
                .extracting(row -> row.toolCallId).containsExactly("call-b");
        JsonNode thirdPayload = nextPayload(1, 1);
        assertThat(thirdPayload.path(NodeSegmentCheckpoint.FIELD).path("toolCallsUsed").asInt())
                .as("两段加起来一共派发过两次工具").isEqualTo(2);
    }

    // ==================== 派发之前就把不该写的挡下来 ====================

    @Test
    void repeatedOversizeGroupsStopAfterTwoCorrectionsWithoutDispatch() {
        List<ToolExecutionRequest> calls = new ArrayList<>();
        for (int index = 0; index < 17; index++) {
            calls.add(toolCall("call-" + index, "getStockDaily", "{}"));
        }
        model.enqueue(AiMessage.from(calls));
        model.enqueue(AiMessage.from(calls));
        model.enqueue(AiMessage.from(calls));

        DualPoolWaitGroupNodeExecutor.Outcome outcome = executor.executeSegment(firstSegment(List.of()));

        assertThat(outcome).isInstanceOfSatisfying(DualPoolWaitGroupNodeExecutor.Outcome.Completed.class,
                completed -> assertThat(completed.resultPatch().get("failureReason").toString())
                        .startsWith("wait_group_member_limit_exceeded"));
        assertThat(store.events()).isEmpty();
        assertThat(dispatcher.dispatched).isEmpty();
        assertThat(model.requests).hasSize(3);
    }

    @Test
    void oversizedTurnCanBeCorrectedWithEveryOriginalCallPairedAndCheckpointed() throws Exception {
        RootTreeCallBudget budget = mock(RootTreeCallBudget.class);
        ReflectionTestUtils.setField(executor, "rootTreeCallBudget", budget);
        List<ToolExecutionRequest> rejected = new ArrayList<>();
        for (int index = 0; index < 19; index++) {
            rejected.add(toolCall("rejected-" + index, "getStockDaily", "{}"));
        }
        dispatcher.requiresOperationId = true;
        model.enqueue(AiMessage.from(rejected));
        model.enqueue(AiMessage.from(List.of(toolCall("accepted", "executeQuery", "{}"))));

        DualPoolWaitGroupNodeExecutor.Outcome outcome = executor.executeSegment(firstSegment(List.of()));

        assertThat(outcome).isInstanceOfSatisfying(DualPoolWaitGroupNodeExecutor.Outcome.Suspended.class,
                suspended -> assertThat(suspended.modelTurn()).isEqualTo(1));
        assertThat(dispatcher.dispatched).extracting(NodeToolDispatcher.DispatchRequest::toolCallId)
                .containsExactly("accepted");
        List<ToolExecutionResultMessage> errors = model.lastRequest().stream()
                .filter(ToolExecutionResultMessage.class::isInstance)
                .map(ToolExecutionResultMessage.class::cast).toList();
        assertThat(errors).extracting(ToolExecutionResultMessage::id)
                .containsExactlyElementsOf(rejected.stream().map(ToolExecutionRequest::id).toList());
        for (ToolExecutionResultMessage error : errors) {
            JsonNode body = objectMapper.readTree(error.text());
            assertThat(body.path("error").path("requested").asInt()).isEqualTo(19);
            assertThat(body.path("error").path("maxToolCallsPerTurn").asInt()).isEqualTo(16);
            assertThat(body.path("error").path("message").asText()).contains("没有执行任何工具");
        }
        assertThat(model.lastRequest().stream().filter(SystemMessage.class::isInstance)
                .map(SystemMessage.class::cast).map(SystemMessage::text))
                .anySatisfy(text -> assertThat(text).contains("16个工具调用", "单次批量参数数量不同"));
        JsonNode payload = nextPayload(0, 1);
        NodeSegmentCheckpoint saved = NodeSegmentCheckpoint.read(payload);
        assertThat(saved.modelTurn()).isEqualTo(2);
        assertThat(saved.toolCallsUsed()).isEqualTo(1);
        assertThat(saved.messages().stream().filter(ToolExecutionResultMessage.class::isInstance)).hasSize(19);
        verify(budget).beforeModelCall(eq(segmentIdentity(0)), eq("0"));
        verify(budget).beforeModelCall(eq(segmentIdentity(0)), eq("1"));
        model.enqueue(AiMessage.from("根据返回的数据继续完成"));
        executor.executeSegment(segment(segmentIdentity(1), payload));
        assertThat(model.lastRequest().stream().filter(ToolExecutionResultMessage.class::isInstance)
                .map(ToolExecutionResultMessage.class::cast).map(ToolExecutionResultMessage::id))
                .contains("accepted", "rejected-0", "rejected-18");
    }

    @Test
    void admissionCorrectionStillStopsAtTheOriginalModelBudget() {
        RootTreeCallBudget budget = mock(RootTreeCallBudget.class);
        ReflectionTestUtils.setField(executor, "rootTreeCallBudget", budget);
        List<ToolExecutionRequest> rejected = new ArrayList<>();
        for (int index = 0; index < 17; index++) {
            rejected.add(toolCall("call-" + index, "getStockDaily", "{}"));
        }
        model.enqueue(AiMessage.from(rejected));
        doThrow(new RunBudgetException("model_calls", 1, 1, false))
                .when(budget).beforeModelCall(eq(segmentIdentity(0)), eq("1"));

        DualPoolWaitGroupNodeExecutor.Outcome outcome = executor.executeSegment(firstSegment(List.of()));

        assertThat(outcome).isInstanceOfSatisfying(DualPoolWaitGroupNodeExecutor.Outcome.Completed.class,
                completed -> assertThat(completed.resultPatch()).containsEntry("failureReason", "run_budget_exceeded"));
        assertThat(store.events()).isEmpty();
        assertThat(dispatcher.dispatched).isEmpty();
        assertThat(model.requests).hasSize(1);
    }

    @Test
    void cancellationBetweenAdmissionRefusalAndCorrectionStopsBeforeAnotherModelCall() {
        List<ToolExecutionRequest> rejected = new ArrayList<>();
        for (int index = 0; index < 17; index++) {
            rejected.add(toolCall("call-" + index, "getStockDaily", "{}"));
        }
        model.enqueue(AiMessage.from(rejected));
        when(guard.stopReason(any(), any())).thenReturn(Optional.empty(), Optional.of("CANCELED"));

        assertThatThrownBy(() -> executor.executeSegment(firstSegment(List.of())))
                .isInstanceOf(RunInterruptedException.class).hasMessageContaining("CANCELED");

        assertThat(store.events()).isEmpty();
        assertThat(dispatcher.dispatched).isEmpty();
        assertThat(model.requests).hasSize(1);
    }

    @Test
    void losingSegmentOwnershipDuringCorrectionDispatchesNothing() {
        List<ToolExecutionRequest> rejected = new ArrayList<>();
        for (int index = 0; index < 17; index++) {
            rejected.add(toolCall("rejected-" + index, "getStockDaily", "{}"));
        }
        dispatcher.requiresOperationId = true;
        model.enqueue(AiMessage.from(rejected));
        model.enqueue(AiMessage.from(List.of(toolCall("accepted", "executeQuery", "{}"))));
        model.beforeReply = () -> {
            if (model.requests.size() == 2) {
                store.expectedClaimEpoch = 99;
            }
        };

        DualPoolWaitGroupNodeExecutor.Outcome outcome = executor.executeSegment(firstSegment(List.of()));

        assertThat(outcome).isInstanceOf(DualPoolWaitGroupNodeExecutor.Outcome.NotOwned.class);
        assertThat(model.requests).hasSize(2);
        assertThat(model.lastRequest().stream().filter(ToolExecutionResultMessage.class::isInstance)
                .map(ToolExecutionResultMessage.class::cast).map(ToolExecutionResultMessage::id))
                .containsExactlyElementsOf(rejected.stream().map(ToolExecutionRequest::id).toList());
        assertThat(store.groupRows()).isEmpty();
        assertThat(store.events()).singleElement().asString().startsWith("segment_not_matched:");
        assertThat(dispatcher.dispatched).isEmpty();
        assertThat(publisher.published).isEmpty();
    }

    @Test
    void interruptedCorrectionIsRebuiltFromTheOriginalSegmentCheckpoint() {
        List<ToolExecutionRequest> rejected = new ArrayList<>();
        for (int index = 0; index < 17; index++) {
            rejected.add(toolCall("rejected-" + index, "getStockDaily", "{}"));
        }
        model.enqueue(AiMessage.from(rejected));
        model.enqueue(AiMessage.from("这条修正回复在退出前尚未保存"));
        model.beforeReply = () -> {
            if (model.requests.size() == 2) {
                throw new IllegalStateException("修正期间原执行进程退出");
            }
        };
        assertThatThrownBy(() -> executor.executeSegment(firstSegment(List.of())))
                .isInstanceOf(IllegalStateException.class).hasMessage("修正期间原执行进程退出");
        assertThat(store.groupRows()).isEmpty();
        assertThat(dispatcher.dispatched).isEmpty();

        dispatcher.requiresOperationId = true;
        model.beforeReply = () -> { };
        model.enqueue(AiMessage.from(rejected));
        model.enqueue(AiMessage.from(List.of(toolCall("accepted", "executeQuery", "{}"))));
        DualPoolWaitGroupNodeExecutor.Outcome recovered = executor.executeSegment(firstSegment(List.of()));

        assertThat(recovered).isInstanceOfSatisfying(DualPoolWaitGroupNodeExecutor.Outcome.Suspended.class,
                suspended -> assertThat(suspended.modelTurn()).isEqualTo(1));
        assertThat(model.requests).hasSize(4);
        assertThat(model.requests.get(2).stream().filter(ToolExecutionResultMessage.class::isInstance))
                .as("挂起前的修正历史只在内存，恢复使用原持久分段").isEmpty();
        assertThat(model.lastRequest().stream().filter(ToolExecutionResultMessage.class::isInstance)
                .map(ToolExecutionResultMessage.class::cast).map(ToolExecutionResultMessage::id))
                .containsExactlyElementsOf(rejected.stream().map(ToolExecutionRequest::id).toList());
        assertThat(dispatcher.dispatched).extracting(NodeToolDispatcher.DispatchRequest::toolCallId)
                .containsExactly("accepted");
    }

    @Test
    void anAsyncToolWithoutCallIdFailsClosedInsteadOfPersistingAStranger() {
        dispatcher.requiresOperationId = true;
        model.enqueue(AiMessage.from(List.of(ToolExecutionRequest.builder()
                .name("executePython").arguments("{}").build())));

        DualPoolWaitGroupNodeExecutor.Outcome outcome = executor.executeSegment(firstSegment(List.of()));

        assertThat(outcome).isInstanceOfSatisfying(DualPoolWaitGroupNodeExecutor.Outcome.Completed.class,
                completed -> assertThat(completed.resultPatch().get("failureReason").toString())
                        .startsWith("wait_group_async_tool_without_call_id"));
        assertThat(store.events()).isEmpty();
    }

    @Test
    void aSegmentThatIsNoLongerOursWritesNothing() {
        dispatcher.requiresOperationId = true;
        store.expectedClaimEpoch = 99;
        model.enqueue(AiMessage.from(List.of(toolCall("call-a", "executeQuery", "{}"))));

        DualPoolWaitGroupNodeExecutor.Outcome outcome = executor.executeSegment(firstSegment(List.of()));

        assertThat(outcome).isInstanceOfSatisfying(DualPoolWaitGroupNodeExecutor.Outcome.NotOwned.class,
                notOwned -> assertThat(notOwned.detail()).startsWith("segment_not_matched"));
        assertThat(dispatcher.dispatched).as("分段不归自己所有时一个工具都不许派发").isEmpty();
        assertThat(publisher.published).isEmpty();
    }

    // ==================== 普通工具内联执行 ====================

    @Test
    void ordinaryToolsRunInPlaceAndTheNodeFinishesWithoutAWaitGroup() {
        model.enqueue(AiMessage.from(List.of(
                toolCall("call-a", "getStockDaily", "{}"),
                toolCall("call-b", "searchWeb", "{}"))));
        dispatcher.outputs.put("getStockDaily", "日线数据");
        dispatcher.outputs.put("searchWeb", "搜索结果");
        model.enqueue(AiMessage.from("两个结果都拿到了"));

        DualPoolWaitGroupNodeExecutor.Outcome outcome = executor.executeSegment(firstSegment(List.of()));

        assertThat(outcome).isInstanceOfSatisfying(DualPoolWaitGroupNodeExecutor.Outcome.Completed.class,
                completed -> {
                    assertThat(completed.resultPatch()).containsEntry("output", "两个结果都拿到了");
                    assertThat(completed.resultPatch()).containsEntry("toolCallsUsed", 2);
                });
        assertThat(store.groupRows()).as("普通工具不写等待组、不切换分段").isEmpty();
        assertThat(dispatcher.dispatched).as("异步派发入口没有被调用").isEmpty();
        assertThat(dispatcher.inlineDispatched)
                .extracting(NodeToolDispatcher.InlineDispatchRequest::toolCallId)
                .containsExactly("call-a", "call-b");
        List<ToolExecutionResultMessage> results = model.lastRequest().stream()
                .filter(ToolExecutionResultMessage.class::isInstance)
                .map(ToolExecutionResultMessage.class::cast).toList();
        assertThat(results).extracting(ToolExecutionResultMessage::id).containsExactly("call-a", "call-b");
        assertThat(results).extracting(ToolExecutionResultMessage::text)
                .containsExactly("日线数据", "搜索结果");
    }

    @ParameterizedTest
    @ValueSource(strings = {"getStockDaily", "searchWeb"})
    void eachOrdinaryToolFinishesInTheSameSegment(String toolName) {
        model.enqueue(AiMessage.from(List.of(toolCall("call-a", toolName, "{}"))));
        dispatcher.outputs.put(toolName, "结果正文");
        model.enqueue(AiMessage.from("完成"));

        DualPoolWaitGroupNodeExecutor.Outcome outcome = executor.executeSegment(firstSegment(List.of()));

        assertThat(outcome).isInstanceOfSatisfying(DualPoolWaitGroupNodeExecutor.Outcome.Completed.class,
                completed -> assertThat(completed.resultPatch()).containsEntry("toolCallsUsed", 1));
        assertThat(store.groupRows()).isEmpty();
        assertThat(dispatcher.inlineDispatched).extracting(NodeToolDispatcher.InlineDispatchRequest::toolName)
                .containsExactly(toolName);
        assertThat(model.requests).as("同一分段内再问一次模型，不产生新的等待分段").hasSize(2);
    }

    @Test
    void aMixedBatchRunsOrdinaryToolsFirstAndOnlySuspendsTheAsyncOne() {
        dispatcher.requiresOperationId = true;
        model.enqueue(AiMessage.from(List.of(
                toolCall("call-a", "getStockDaily", "{}"),
                toolCall("call-b", "executePython", "{}"))));
        dispatcher.outputs.put("getStockDaily", "日线数据");
        dispatcher.pending.put("executePython", new NodeToolDispatcher.DispatchOutcome.Pending(
                RUN_ID + ":call-b:1", "task-b", dispatchProof(RUN_ID + ":call-b:1", "task-b")));

        DualPoolWaitGroupNodeExecutor.Outcome first = executor.executeSegment(firstSegment(List.of()));

        long groupId = ((DualPoolWaitGroupNodeExecutor.Outcome.Suspended) first).groupId();
        assertThat(store.memberRows(groupId)).as("等待组里只有异步作业一条").hasSize(1);
        assertThat(store.memberRows(groupId).get(0).memberSeq)
                .as("异步成员保留它在整批调用里的原始序号").isEqualTo(1);
        assertThat(dispatcher.inlineDispatched).extracting(NodeToolDispatcher.InlineDispatchRequest::toolName)
                .containsExactly("getStockDaily");

        Long notificationId = completeMember(groupId, "call-b", "沙箱结果");
        assertThat(notificationId).as("异步成员结束后整组齐备").isNotNull();
        store.consumeRecovery(notificationId, "test-dispatcher", 0L, "test-owner", 1L);
        model.enqueue(AiMessage.from("汇总完成"));
        DualPoolWaitGroupNodeExecutor.Outcome second = executor.executeSegment(
                segment(segmentIdentity(1), nextPayload(0, 0)));

        assertThat(second).isInstanceOfSatisfying(DualPoolWaitGroupNodeExecutor.Outcome.Completed.class,
                completed -> assertThat(completed.resultPatch()).containsEntry("output", "汇总完成"));
        List<ToolExecutionResultMessage> results = model.lastRequest().stream()
                .filter(ToolExecutionResultMessage.class::isInstance)
                .map(ToolExecutionResultMessage.class::cast).toList();
        assertThat(results).extracting(ToolExecutionResultMessage::id)
                .as("普通工具结果随分段保存，恢复时与异步成员结果一起配对")
                .containsExactly("call-a", "call-b");
        assertThat(results).extracting(ToolExecutionResultMessage::text)
                .containsExactly("日线数据", "沙箱结果");
    }

    @Test
    void cancellationBetweenInlineToolCallsStopsBeforeTheNextTool() {
        model.enqueue(AiMessage.from(List.of(
                toolCall("call-a", "getStockDaily", "{}"),
                toolCall("call-b", "searchWeb", "{}"))));
        when(guard.stopReason(any(), any()))
                .thenReturn(Optional.empty(), Optional.of("CANCELED"));

        assertThatThrownBy(() -> executor.executeSegment(firstSegment(List.of())))
                .isInstanceOf(RunInterruptedException.class)
                .hasMessageContaining("CANCELED");

        assertThat(dispatcher.inlineDispatched).as("只执行了取消之前的那一次调用").hasSize(1);
        assertThat(store.groupRows()).isEmpty();
    }

    @Test
    void anInlineBudgetRejectionIsFedBackAndTheModelSummarizesWhatAlreadyRan() {
        model.enqueue(AiMessage.from(List.of(
                toolCall("call-a", "getStockDaily", "{}"),
                toolCall("call-b", "searchWeb", "{}"))));
        dispatcher.outputs.put("getStockDaily", "日线数据");
        dispatcher.beforeDispatch = () -> {
            if (!dispatcher.inlineDispatched.isEmpty()) {
                throw new RunBudgetException("tool_calls", 5, 5, false);
            }
        };
        model.enqueue(AiMessage.from("基于已经拿到的日线数据作答"));

        DualPoolWaitGroupNodeExecutor.Outcome outcome = executor.executeSegment(firstSegment(List.of()));

        assertThat(outcome).isInstanceOfSatisfying(DualPoolWaitGroupNodeExecutor.Outcome.Completed.class,
                completed -> {
                    assertThat(completed.resultPatch()).containsEntry("output", "基于已经拿到的日线数据作答");
                    assertThat(completed.resultPatch()).containsEntry("toolCallsUsed", 2);
                });
        assertThat(store.groupRows()).as("额度拒绝不落等待组").isEmpty();
        List<ToolExecutionResultMessage> results = model.lastRequest().stream()
                .filter(ToolExecutionResultMessage.class::isInstance)
                .map(ToolExecutionResultMessage.class::cast).toList();
        assertThat(results).extracting(ToolExecutionResultMessage::id)
                .as("每个调用都有配对结果").containsExactly("call-a", "call-b");
        assertThat(results.get(0).text()).isEqualTo("日线数据");
        assertThat(results.get(1).text()).contains("RUN_BUDGET_EXCEEDED");
    }

    @Test
    void aRejectedClaimLeaseStopsTheSegmentBeforeAnyToolRuns() {
        NodeWorkItemStore workItems = mock(NodeWorkItemStore.class);
        when(workItems.renewLease(eq(segmentIdentity(0)), eq(1), eq(CLAIMANT), any()))
                .thenReturn(NodeWorkItemMutationResult.rejected(null));
        executor = promptFixture.configureDualPool(new DualPoolWaitGroupNodeExecutor(promptService, guard, store,
                workItems, dispatcher, publisher, objectMapper, TestSchedulerSettings.propertyOnly(
                        "agent.langchain.dual-pool.wait-group.max-members", "16"),
                1024 * 1024, 2000L, new FrozenEffectiveSettings()));
        model.enqueue(AiMessage.from(List.of(toolCall("call-a", "getStockDaily", "{}"))));

        DualPoolWaitGroupNodeExecutor.Outcome outcome = executor.executeSegment(firstSegment(List.of()));

        assertThat(outcome).isInstanceOfSatisfying(DualPoolWaitGroupNodeExecutor.Outcome.NotOwned.class,
                notOwned -> assertThat(notOwned.detail()).startsWith("claim_lease_renewal_rejected"));
        assertThat(model.requests).as("续租失败就不再问模型").isEmpty();
        assertThat(dispatcher.inlineDispatched).isEmpty();
        assertThat(store.events()).isEmpty();
    }

    @Test
    void aClaimLeaseIsRenewedBeforeEveryModelTurn() {
        NodeWorkItemStore workItems = mock(NodeWorkItemStore.class);
        when(workItems.renewLease(eq(segmentIdentity(0)), eq(1), eq(CLAIMANT), any()))
                .thenReturn(NodeWorkItemMutationResult.success());
        executor = promptFixture.configureDualPool(new DualPoolWaitGroupNodeExecutor(promptService, guard, store,
                workItems, dispatcher, publisher, objectMapper, TestSchedulerSettings.propertyOnly(
                        "agent.langchain.dual-pool.wait-group.max-members", "16"),
                1024 * 1024, 2000L, new FrozenEffectiveSettings()));
        model.enqueue(AiMessage.from(List.of(toolCall("call-a", "getStockDaily", "{}"))));
        model.enqueue(AiMessage.from("完成"));

        executor.executeSegment(firstSegment(List.of()));

        verify(workItems, org.mockito.Mockito.times(2))
                .renewLease(eq(segmentIdentity(0)), eq(1), eq(CLAIMANT), any());
    }

    @Test
    void inlineRoundsDoNotConsumeAdmissionCorrectionChances() {
        model.enqueue(AiMessage.from(List.of(toolCall("call-a", "getStockDaily", "{}"))));
        model.enqueue(AiMessage.from(List.of(toolCall("call-b", "searchWeb", "{}"))));
        List<ToolExecutionRequest> tooMany = new ArrayList<>();
        for (int index = 0; index < 17; index++) {
            tooMany.add(toolCall("over-" + index, "getStockDaily", "{}"));
        }
        model.enqueue(AiMessage.from(tooMany));
        model.enqueue(AiMessage.from("按上限修正后完成"));

        DualPoolWaitGroupNodeExecutor.Outcome outcome = executor.executeSegment(firstSegment(List.of()));

        assertThat(outcome).isInstanceOfSatisfying(DualPoolWaitGroupNodeExecutor.Outcome.Completed.class,
                completed -> {
                    assertThat(completed.resultPatch()).containsEntry("output", "按上限修正后完成");
                    assertThat(completed.resultPatch()).containsEntry("toolCallsUsed", 2);
                });
        assertThat(model.requests).as("两个内联回合之后，超限批仍有一次修正机会，共四次模型请求").hasSize(4);
        assertThat(store.groupRows()).isEmpty();
    }

    // ==================== 后台成员与工具目录 ====================

    @Test
    void anAsyncMemberIsMarkedDispatchedAndTheGroupKeepsWaiting() {
        dispatcher.requiresOperationId = true;
        model.enqueue(AiMessage.from(List.of(
                toolCall("call-a", "getStockDaily", "{}"),
                toolCall("call-b", "executePython", "{}"))));
        dispatcher.outputs.put("getStockDaily", "日线数据");
        dispatcher.pending.put("executePython", new NodeToolDispatcher.DispatchOutcome.Pending(
                RUN_ID + ":call-b:1", "task-b",
                dispatchProof(RUN_ID + ":call-b:1", "task-b")));

        DualPoolWaitGroupNodeExecutor.Outcome outcome = executor.executeSegment(firstSegment(List.of()));

        long groupId = ((DualPoolWaitGroupNodeExecutor.Outcome.Suspended) outcome).groupId();
        assertThat(store.memberRows(groupId)).as("普通工具已经内联完成，等待组里只剩异步作业这一条")
                .extracting(row -> row.state)
                .containsExactly(WaitMemberState.RUNNING.name());
        assertThat(store.memberRows(groupId).get(0).memberSeq).as("成员保留它在整批调用里的原始序号")
                .isEqualTo(1);
        assertThat(store.memberRows(groupId).get(0).externalOperationId).isEqualTo(RUN_ID + ":call-b:1");
        assertThat(store.memberRows(groupId).get(0).dispatchProofJson)
                .as("派发证明原样写进成员行，结果接收方靠它收尾")
                .isEqualTo(dispatchProof(RUN_ID + ":call-b:1", "task-b"));
        assertThat(store.memberRows(groupId).get(0).nextPollAt)
                .as("转后台的成员必须写下一次查询时间，否则接收方扫不到它")
                .isNotNull();
        assertThat(publisher.published).as("还有一个成员没结束，不能放行下一段").isEmpty();
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"executePython", "executeQuery"})
    void aPersistedSandboxRequestIsLeftForRecoveryWhenTheSegmentRunsAgain(String sandboxTool) {
        dispatcher.requiresOperationId = true;
        AiMessage reply = AiMessage.from(List.of(toolCall("call-a", sandboxTool, "{}")));
        model.enqueue(reply);
        dispatcher.beforeDispatch = () -> {
            long groupId = store.groupRows().get(0).id;
            store.memberRows(groupId).get(0).dispatchProofJson =
                    "{\"operationId\":\"" + RUN_ID + ":call-a:1\"}";
            throw new IllegalStateException("原派发线程退出");
        };

        assertThatThrownBy(() -> executor.executeSegment(firstSegment(List.of())))
                .isInstanceOf(IllegalStateException.class)
                .hasMessage("原派发线程退出");
        long groupId = store.groupRows().get(0).id;
        assertThat(store.memberRows(groupId).get(0).state).isEqualTo(WaitMemberState.PENDING.name());

        dispatcher.beforeDispatch = () -> { };
        model.enqueue(reply);
        executor.executeSegment(firstSegment(List.of()));

        assertThat(dispatcher.dispatched).as("重跑不能再次调用工具").isEmpty();
        assertThat(store.memberRows(groupId).get(0).state).as("交给持久请求恢复器").isEqualTo(WaitMemberState.PENDING.name());
        assertThat(publisher.published).as("尚无结果，不能放行模型下一段").isEmpty();
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"executePython", "executeQuery"})
    void aLateProofWritePreventsAnOldDispatcherFromCompletingTheMember(String sandboxTool) {
        dispatcher.requiresOperationId = true;
        model.enqueue(AiMessage.from(List.of(toolCall("call-a", sandboxTool, "{}"))));
        dispatcher.beforeDispatch = () -> {
            long groupId = store.groupRows().get(0).id;
            store.memberRows(groupId).get(0).dispatchProofJson =
                    "{\"operationId\":\"" + RUN_ID + ":call-a:1\"}";
        };

        executor.executeSegment(firstSegment(List.of()));

        long groupId = store.groupRows().get(0).id;
        assertThat(store.memberRows(groupId).get(0).state)
                .as("派发快照之后落下的持久请求也不能被普通结果覆盖")
                .isEqualTo(WaitMemberState.PENDING.name());
        assertThat(publisher.published).isEmpty();
    }

    @Test
    void aMemberThatReportsAnotherOperationIdentityKeepsThePersistedOne() {
        model.enqueue(AiMessage.from(List.of(toolCall("call-b", "executePython", "{}"))));
        dispatcher.requiresOperationId = true;
        // 派发层报回一个别的身份：成员行上的身份不能被换掉，写入因此不生效。
        dispatcher.pending.put("executePython", new NodeToolDispatcher.DispatchOutcome.Pending(
                RUN_ID + ":someone-else:1", "task-b",
                dispatchProof(RUN_ID + ":someone-else:1", "task-b")));

        executor.executeSegment(firstSegment(List.of()));

        long groupId = store.groupRows().get(0).id;
        assertThat(store.memberRows(groupId).get(0).externalOperationId)
                .as("成员行上的外部作业身份保持整组落库时写下的值")
                .isEqualTo(RUN_ID + ":call-b:1");
        assertThat(store.memberRows(groupId).get(0).dispatchProofJson)
                .as("身份对不上时不写派发证明").isNull();
        assertThat(store.memberRows(groupId).get(0).state)
                .as("没写进去就还是待派发状态，由上层按未派发处理").isEqualTo(WaitMemberState.PENDING.name());
    }

    @Test
    void theSubAgentToolsAreNotOfferedToTheModel() {
        model.enqueue(AiMessage.from("直接回答"));
        List<ToolSpecification> specifications = List.of(
                ToolSpecification.builder().name("getStockDaily").description("日线").build(),
                ToolSpecification.builder().name("spawnSubAgent").description("子代理").build(),
                ToolSpecification.builder().name("waitForSubAgent").description("等子代理").build());

        executor.executeSegment(firstSegment(specifications));

        assertThat(model.lastSpecifications()).extracting(ToolSpecification::name)
                .containsExactly("getStockDaily");
    }

    @Test
    @SuppressWarnings("unchecked")
    void childCreationRunsInlineAndNeverWritesAWaitMember() {
        PersistentSubAgentToolBridge bridge = mock(PersistentSubAgentToolBridge.class);
        ObjectProvider<PersistentSubAgentToolBridge> bridgeProvider = mock(ObjectProvider.class);
        when(bridgeProvider.getIfAvailable()).thenReturn(bridge);
        when(bridge.availableForRun(RUN_ID)).thenReturn(true);
        executor = promptFixture.configureDualPool(new DualPoolWaitGroupNodeExecutor(promptService, guard, store, null, dispatcher,
                bridgeProvider, null, publisher, objectMapper, TestSchedulerSettings.propertyOnly(
                "agent.langchain.dual-pool.wait-group.max-members", "16"),
                1024 * 1024, 2000L, 300L, new FrozenEffectiveSettings()));
        model.enqueue(AiMessage.from(List.of(toolCall("call-child", "spawnSubAgent",
                "{\"goal\":\"查资料\"}"))));
        model.enqueue(AiMessage.from("子代理已在后台创建"));

        executor.executeSegment(firstSegment(List.of(ToolSpecification.builder()
                .name("spawnSubAgent").description("创建子代理").build())));

        assertThat(model.lastSpecifications()).extracting(ToolSpecification::name)
                .containsExactly("spawnSubAgent");
        assertThat(dispatcher.inlineDispatched).extracting(NodeToolDispatcher.InlineDispatchRequest::toolName)
                .containsExactly("spawnSubAgent");
        assertThat(store.groupRows()).as("创建子 Run 不再写等待组").isEmpty();
        assertThat(model.lastRequest()).anySatisfy(message -> {
            assertThat(message).isInstanceOfSatisfying(ToolExecutionResultMessage.class,
                    result -> assertThat(result.text()).contains("结果:spawnSubAgent"));
        });
    }

    @Test
    @SuppressWarnings("unchecked")
    void toolBudgetFailureNeverCreatesAChildRun() {
        PersistentSubAgentToolBridge bridge = mock(PersistentSubAgentToolBridge.class);
        ObjectProvider<PersistentSubAgentToolBridge> bridgeProvider = mock(ObjectProvider.class);
        when(bridgeProvider.getIfAvailable()).thenReturn(bridge);
        when(bridge.availableForRun(RUN_ID)).thenReturn(true);
        executor = promptFixture.configureDualPool(new DualPoolWaitGroupNodeExecutor(promptService, guard, store, null, dispatcher,
                bridgeProvider, null, publisher, objectMapper, TestSchedulerSettings.propertyOnly(
                "agent.langchain.dual-pool.wait-group.max-members", "16"),
                1024 * 1024, 2000L, 300L, new FrozenEffectiveSettings()));
        dispatcher.beforeDispatch = () -> {
            throw new RunBudgetException("tool_calls", 1, 1, false);
        };
        model.enqueue(AiMessage.from(List.of(toolCall("call-child", "spawnSubAgent",
                "{\"goal\":\"查资料\"}"))));
        model.enqueue(AiMessage.from("子代理额度已满，我直接说明现有信息"));

        DualPoolWaitGroupNodeExecutor.Outcome outcome = executor.executeSegment(firstSegment(List.of(
                ToolSpecification.builder().name("spawnSubAgent").description("创建子代理").build())));

        assertThat(store.groupRows()).as("预算拒绝时不写等待组").isEmpty();
        assertThat(dispatcher.inlineDispatched).isEmpty();
        assertThat(outcome).isInstanceOfSatisfying(DualPoolWaitGroupNodeExecutor.Outcome.Completed.class,
                completed -> assertThat(completed.resultPatch())
                        .containsEntry("output", "子代理额度已满，我直接说明现有信息"));
        assertThat(model.lastRequest().stream()
                .filter(ToolExecutionResultMessage.class::isInstance)
                .map(ToolExecutionResultMessage.class::cast)
                .map(ToolExecutionResultMessage::text))
                .anySatisfy(text -> assertThat(text)
                        .contains("RUN_BUDGET_EXCEEDED", "rejected_before_dispatch", "请根据已有结果回答"));
    }
}
