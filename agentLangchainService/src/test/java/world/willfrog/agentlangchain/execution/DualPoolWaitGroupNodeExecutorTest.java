package world.willfrog.agentlangchain.execution;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import dev.langchain4j.service.tool.ToolProvider;
import dev.langchain4j.service.tool.ToolProviderResult;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.SimpleTransactionStatus;
import org.springframework.test.util.ReflectionTestUtils;
import world.willfrog.agent.platform.exception.RunBudgetException;
import world.willfrog.agent.platform.exception.RunInterruptedException;
import world.willfrog.agent.platform.dataanalysis.PythonRiskReplayEvidenceMissingException;
import world.willfrog.agent.platform.service.AgentPromptService;
import world.willfrog.agent.platform.wait.MemberCompletionRequest;
import world.willfrog.agent.platform.wait.WaitGroupIdentity;
import world.willfrog.agent.platform.wait.WaitMemberState;
import world.willfrog.agent.platform.workitem.NodeWorkItemIdentity;
import world.willfrog.agent.platform.workitem.NodeWorkItemMutationResult;
import world.willfrog.agent.platform.workitem.NodeWorkItemStore;
import world.willfrog.agent.platform.workitem.NodeWorkItemVersions;
import world.willfrog.agent.workflow.TodoItem;
import world.willfrog.agentlangchain.acceptance.FixtureCallIdentity;
import world.willfrog.agentlangchain.acceptance.FixtureCallStore;
import world.willfrog.agentlangchain.acceptance.FrozenModelScript;
import world.willfrog.agentlangchain.acceptance.AcceptanceReleasePolicy;
import world.willfrog.agentlangchain.acceptance.FixtureRuleHitStore;
import world.willfrog.agentlangchain.acceptance.ScriptedChatModel;
import world.willfrog.agentlangchain.control.LangchainRunExecutionGuard;
import world.willfrog.agent.platform.config.AgentLlmProperties;
import world.willfrog.agent.platform.config.StressTestProperties;
import world.willfrog.agent.platform.context.AgentContext;
import world.willfrog.agent.platform.dataanalysis.PythonSandboxDispatchStore;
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

import java.time.OffsetDateTime;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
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
class DualPoolWaitGroupNodeExecutorTest {

    private static final String RUN_ID = "run-stage3";
    private static final String NODE_ID = "todo_1";
    private static final int GENERATION = 3;
    private static final String CLAIMANT = "worker-1";

    private final world.willfrog.agentlangchain.support.LangchainTestFixtures.VersionedNodeInputs promptFixture =
            new world.willfrog.agentlangchain.support.LangchainTestFixtures.VersionedNodeInputs();
    private final AgentPromptService promptService = promptFixture.prompts();
    private final LangchainRunExecutionGuard guard = mock(LangchainRunExecutionGuard.class);
    private final FixtureRuleHitStore ruleHits = mock(FixtureRuleHitStore.class);
    private final ObjectMapper objectMapper = new ObjectMapper();

    private InMemoryWaitGroupStore store;
    private ScriptedModel model;
    private ScriptedDispatcher dispatcher;
    private RecordingPublisher publisher;
    private DualPoolWaitGroupNodeExecutor executor;

    @BeforeEach
    void setUp() {
        AgentContext.setRunId(RUN_ID);
        AgentContext.setUserId("user-1");
        store = new InMemoryWaitGroupStore();
        model = new ScriptedModel();
        dispatcher = new ScriptedDispatcher();
        publisher = new RecordingPublisher(store);
        executor = promptFixture.configureDualPool(new DualPoolWaitGroupNodeExecutor(promptService, guard, store, dispatcher, publisher,
                objectMapper, TestSchedulerSettings.propertyOnly(
                        "agent.langchain.dual-pool.wait-group.max-members", "16"),
                1024 * 1024, 2000L, new FrozenEffectiveSettings(), ruleHits));
        when(guard.stopReason(any(), any())).thenReturn(Optional.empty());
    }

    @org.junit.jupiter.api.AfterEach
    void clearContext() { AgentContext.clear(); }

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
                mock(PythonSandboxDispatchStore.class),
                new world.willfrog.agentlangchain.tools.ToolExecutorPromptPreparation(promptFixture.reader(), objectMapper));
        ToolSpecification spec = ToolSpecification.builder().name("executePython").build();
        ToolProvider provider = request -> new ToolProviderResult(Map.of(spec, toolExecutor));
        ObjectProvider<ToolProvider> providers = mock(ObjectProvider.class);
        when(providers.getIfAvailable()).thenReturn(provider);
        LangchainNodeToolDispatcher actualDispatcher = new LangchainNodeToolDispatcher(providers, objectMapper);
        executor = promptFixture.configureDualPool(new DualPoolWaitGroupNodeExecutor(promptService, guard, store, actualDispatcher, publisher,
                objectMapper, TestSchedulerSettings.propertyOnly(
                        "agent.langchain.dual-pool.wait-group.max-members", "16"),
                1024 * 1024, 2000L, new FrozenEffectiveSettings(), ruleHits));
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

    /** 夹具点名按失败收尾：工具当场成功，写进成员行的也是失败，并写清是场景点名的。 */
    @Test
    void aDesignatedMemberFailsEvenThoughItsToolSucceededInPlace() {
        dispatcher.requiresOperationId = true;
        model.enqueue(AiMessage.from(List.of(
                toolCall("call-a", "executePython", "{}"),
                toolCall("call-b", "executeQuery", "{}"))));
        AcceptanceReleasePolicy policy =
                AcceptanceReleasePolicy.parse("fx-1",
                                "{\"rules\":[{\"for\":{\"planGeneration\":3,\"nodeId\":\"todo_1\",\"nodeAttempt\":0,\"segmentSequence\":0,\"modelTurn\":0,\"memberSeq\":0},"
                                        + "\"fail\":\"这个场景要造一条失败成员\"}]}",
                                objectMapper)
                        .orElseThrow();

        DualPoolWaitGroupNodeExecutor.Outcome outcome =
                executor.executeSegment(firstSegment(List.of(), policy));

        long groupId = ((DualPoolWaitGroupNodeExecutor.Outcome.Suspended) outcome).groupId();
        assertThat(store.memberRows(groupId)).as("被点名的那条落失败，没被点名的照常成功")
                .extracting(row -> row.state)
                .containsExactly(WaitMemberState.FAILED.name(), WaitMemberState.SUCCEEDED.name());
        assertThat(store.memberRows(groupId).get(0).resultRefJson)
                .as("失败原因写清是验收场景点名的")
                .contains("acceptance_fixture_designated_failure")
                .contains("这个场景要造一条失败成员");
        assertThat(store.memberRows(groupId).get(1).resultRefJson).doesNotContain("designated_failure");
        assertThat(store.events()).as("被点名的那条也算一条已结束的成员，组照样齐备")
                .anyMatch(event -> event.startsWith("group_ready:"));
    }

    /**
     * 策略要等的成员不在这一批里：夹具写错了，建组与派发之前就停住，一个外部作业都不建。
     *
     * <p>这种等待关系永远等不到头（除了兜底时限没人会来放行），所以它不该等到成员派发出去、名字
     * 对不上时才被发现。</p>
     */
    @Test
    void aPolicyWaitingForAMemberOutsideTheBatchStopsBeforeAnythingIsDispatched() {
        model.enqueue(AiMessage.from(List.of(
                toolCall("call-a", "getStockDaily", "{}"),
                toolCall("call-b", "searchWeb", "{}"))));
        AcceptanceReleasePolicy policy =
                AcceptanceReleasePolicy.parse("fx-1",
                                "{\"rules\":[{\"for\":{\"planGeneration\":3,\"nodeId\":\"todo_1\",\"nodeAttempt\":0,\"segmentSequence\":0,\"modelTurn\":0,\"memberSeq\":0},"
                                        + "\"releaseAfter\":[{\"memberSeq\":9}]}]}",
                                objectMapper)
                        .orElseThrow();

        assertThatThrownBy(() -> executor.executeSegment(firstSegment(List.of(), policy)))
                .as("夹具自己写错了，错误码要能让验收证据直接引用")
                .hasMessageContaining("acceptance_fixture_policy_peer_unknown")
                .hasMessageContaining("memberSeq=9");
        assertThat(store.groupRows()).as("停在这一步：一个等待组、一条成员、一个外部作业都没建")
                .isEmpty();
        assertThat(store.events()).isEmpty();
        assertThat(publisher.published).isEmpty();
    }

    /**
     * 同一个编号在下一段再出现时，只写「第 0 段」的规则不该打中它。
     *
     * <p>工具调用编号是模型给的，模型完全可能每一段都从 {@code call_1} 开始编号。规则只写编号时
     * 会连带命中下一段的成员，点名对象就不是夹具作者想说的那一条。</p>
     */
    @Test
    void aRuleThatNamesOneSegmentDoesNotHitTheSameCallIdInTheNextSegment() {
        AcceptanceReleasePolicy policy = AcceptanceReleasePolicy.parse("fx-1", """
                {"rules":[{"for":{"planGeneration":3,"nodeId":"todo_1","nodeAttempt":0,"segmentSequence":0,"modelTurn":0,"memberSeq":0},
                           "fail":"这个场景要造一条失败成员"}]}
                """, objectMapper).orElseThrow();

        dispatcher.requiresOperationId = true;
        model.enqueue(AiMessage.from(List.of(toolCall("call-a", "executeQuery", "{}"))));
        long firstGroup = ((DualPoolWaitGroupNodeExecutor.Outcome.Suspended) executor.executeSegment(
                segment(segmentIdentity(0), startPayload(), List.of(), policy))).groupId();

        // 下一段：模型又用了同一个编号 call-a。
        model.enqueue(AiMessage.from(List.of(toolCall("call-a", "executeQuery", "{}"))));
        long secondGroup = ((DualPoolWaitGroupNodeExecutor.Outcome.Suspended) executor.executeSegment(
                segment(segmentIdentity(1), startPayload(), List.of(), policy))).groupId();

        assertThat(store.memberRows(firstGroup)).as("被点名的这一段落失败")
                .extracting(row -> row.state)
                .containsExactly(WaitMemberState.FAILED.name());
        assertThat(store.memberRows(secondGroup)).as("下一段的同编号成员不该被这条规则打中")
                .extracting(row -> row.state)
                .containsExactly(WaitMemberState.SUCCEEDED.name());
        verify(ruleHits).recordMatch(eq(RUN_ID), eq(policy.rules().get(0)), eq(firstGroup),
                eq(factsOf(0, 0, "call-a")));
        verify(ruleHits, never()).recordMatch(any(), any(), eq(secondGroup), any());
    }

    /** 两个节点各自用 {@code call-a} 时，只写一个节点的规则不该打中另一个节点。 */
    @Test
    void aRuleThatNamesOneNodeDoesNotHitAnotherNodesSameCallId() {
        AcceptanceReleasePolicy policy = AcceptanceReleasePolicy.parse("fx-1", """
                {"rules":[{"for":{"planGeneration":3,"nodeId":"todo_1","nodeAttempt":0,"segmentSequence":0,"modelTurn":0,"memberSeq":0},"fail":"这个节点上这条按失败算"}]}
                """, objectMapper).orElseThrow();
        dispatcher.requiresOperationId = true;
        model.enqueue(AiMessage.from(List.of(toolCall("call-a", "executeQuery", "{}"))));

        long otherNode = ((DualPoolWaitGroupNodeExecutor.Outcome.Suspended) executor.executeSegment(
                segment(new NodeWorkItemIdentity(RUN_ID, GENERATION, "todo_2", 0, 0), startPayload(),
                        List.of(), policy))).groupId();

        assertThat(store.memberRows(otherNode)).as("另一个节点上的同编号成员照常成功")
                .extracting(row -> row.state)
                .containsExactly(WaitMemberState.SUCCEEDED.name());
        verify(ruleHits, never()).recordMatch(any(), any(), anyLong(), any());
    }

    /**
     * 这一批里两条成员互相等（写法还不同）：拿到这一批成员就判得出这一圈，派发之前停住。
     *
     * <p>绕成圈的等待关系谁都等不到头，除了兜底时限没有别的出路；一个外部作业都还没建出来时停住，
     * 不用还任何账。</p>
     */
    @Test
    void aWaitCycleInsideOneBatchStopsBeforeAnythingIsDispatched() {
        model.enqueue(AiMessage.from(List.of(
                toolCall("call-a", "getStockDaily", "{}"),
                toolCall("call-b", "searchWeb", "{}"))));
        AcceptanceReleasePolicy policy = AcceptanceReleasePolicy.parse("fx-1", """
                {"rules":[
                  {"for":{"planGeneration":3,"nodeId":"todo_1","nodeAttempt":0,"segmentSequence":0,"modelTurn":0,"memberSeq":0},"releaseAfter":[{"memberSeq":1}]},
                  {"for":{"planGeneration":3,"nodeId":"todo_1","nodeAttempt":0,"segmentSequence":0,"modelTurn":0,"memberSeq":1},"releaseAfter":[{"memberSeq":0}]}]}
                """, objectMapper).orElseThrow();

        assertThatThrownBy(() -> executor.executeSegment(firstSegment(List.of(), policy)))
                .hasMessageContaining("acceptance_fixture_policy_ambiguous")
                .hasMessageContaining("绕成了一整圈");
        assertThat(store.groupRows()).as("停在这一步：一个等待组都没建").isEmpty();
        assertThat(publisher.published).isEmpty();
    }

    /**
     * 策略点名要压住的成员是一个当场就出结果的工具：压住没有可等的东西，派发之前就停下。
     *
     * <p>照旧把它收成终态的话，命中的那一行已经在库里，终态核对会以为「压住过」——一次没有经历
     * 目标控制流的验收会显示证据完整。所以这一类配置在派发之前拒绝：一个等待组都没建，一件外部
     * 作业都还没建出来，原因里写清是哪条规则、哪一条成员、什么工具。</p>
     */
    @Test
    void aHoldRuleOnAnInPlaceMemberStopsBeforeDispatch() {
        model.enqueue(AiMessage.from(List.of(toolCall("call-a", "getStockDaily", "{}"))));
        AcceptanceReleasePolicy policy =
                AcceptanceReleasePolicy.parse("fx-1",
                                "{\"rules\":[{\"for\":{\"planGeneration\":3,\"nodeId\":\"todo_1\","
                                        + "\"nodeAttempt\":0,\"segmentSequence\":0,\"modelTurn\":0,"
                                        + "\"memberSeq\":0},\"holdUntilPoint\":\"point-a\"}]}",
                                objectMapper)
                        .orElseThrow();

        DualPoolWaitGroupNodeExecutor.Outcome outcome =
                executor.executeSegment(firstSegment(List.of(), policy));

        assertThat(outcome).isInstanceOfSatisfying(DualPoolWaitGroupNodeExecutor.Outcome.Completed.class,
                completed -> {
                    assertThat(completed.resultPatch()).containsEntry("success", false);
                    assertThat(completed.resultPatch()).containsEntry("failureReason",
                            "acceptance_fixture_rule_needs_waiting_member:0:getStockDaily");
                });
        assertThat(store.groupRows()).as("停在这一步：一个等待组都没建").isEmpty();
        assertThat(dispatcher.dispatched).as("一个工具调用都没发出去").isEmpty();
        verify(ruleHits, never()).recordMatch(any(), any(), anyLong(), any());
    }

    /**
     * 点名要压住的成员是一个会转后台的工具：配置成立，照常建组、照常派发。
     *
     * <p>结果以后才回来，压住有可等的东西；「动作真的落到了它身上」由结果接收方在成员真的被压住
     * 那一刻记（那里才是动作发生的地方）。</p>
     */
    @Test
    void aHoldRuleOnABackgroundMemberStillDispatches() {
        dispatcher.requiresOperationId = true;
        model.enqueue(AiMessage.from(List.of(toolCall("call-a", "executePython", "{}"))));
        dispatcher.pending.put("executePython", new NodeToolDispatcher.DispatchOutcome.Pending(
                RUN_ID + ":call-a:1", "task-a", dispatchProof(RUN_ID + ":call-a:1", "task-a")));
        AcceptanceReleasePolicy policy =
                AcceptanceReleasePolicy.parse("fx-1",
                                "{\"rules\":[{\"for\":{\"planGeneration\":3,\"nodeId\":\"todo_1\","
                                        + "\"nodeAttempt\":0,\"segmentSequence\":0,\"modelTurn\":0,"
                                        + "\"memberSeq\":0},\"holdUntilPoint\":\"point-a\"}]}",
                                objectMapper)
                        .orElseThrow();

        long groupId = ((DualPoolWaitGroupNodeExecutor.Outcome.Suspended) executor.executeSegment(
                firstSegment(List.of(), policy))).groupId();

        assertThat(store.memberRows(groupId)).extracting(row -> row.state)
                .containsExactly(WaitMemberState.RUNNING.name());
        verify(ruleHits).recordMatch(eq(RUN_ID), eq(policy.rules().get(0)), eq(groupId),
                eq(factsOf(0, 0, "call-a")));
        verify(ruleHits, never()).recordAction(any(), anyInt(), any(), any());
    }

    /**
     * uniqueExternalTask 在下一组再打中另一条 python：成员照常派发，不按验收失败收尾。
     *
     * <p>命中表整条 Run 每条规则只留第一行。后来这条是场景 2 汇总节点那种真实业务调用，
     * 仪器不该把它的结果改写成验收错误码。越界记在已经绑定的那一行上，等场景裁决响出来。</p>
     */
    @Test
    void aLaterGroupUniqueHitStillDispatchesTheMember() {
        dispatcher.requiresOperationId = true;
        dispatcher.pending.put("executePython", new NodeToolDispatcher.DispatchOutcome.Pending(
                RUN_ID + ":call-a:1", "task-a", dispatchProof(RUN_ID + ":call-a:1", "task-a")));
        AcceptanceReleasePolicy policy = AcceptanceReleasePolicy.parse("fx-1", """
                {"rules":[{"match":"uniqueExternalTask","toolName":"executePython","holdUntilPoint":"dag-wait-a"}]}
                """, objectMapper).orElseThrow();
        when(ruleHits.recordMatch(any(), any(), anyLong(), any()))
                .thenReturn(FixtureRuleHitStore.MatchBinding.BOUND)
                .thenReturn(FixtureRuleHitStore.MatchBinding.ALREADY_BOUND_OTHER);
        FixtureRuleHitStore.RuleHit firstHit = new FixtureRuleHitStore.RuleHit(0, "holdUntilPoint",
                "uniqueExternalTask", 1L, factsOf(0, 0, "call-a"),
                OffsetDateTime.now(), null, null, null);
        when(ruleHits.hitOf(eq(RUN_ID), eq(0))).thenReturn(Optional.of(firstHit));

        model.enqueue(AiMessage.from(List.of(toolCall("call-a", "executePython", "{}"))));
        long firstGroup = ((DualPoolWaitGroupNodeExecutor.Outcome.Suspended) executor.executeSegment(
                firstSegment(List.of(), policy))).groupId();

        dispatcher.pending.put("executePython", new NodeToolDispatcher.DispatchOutcome.Pending(
                RUN_ID + ":call-b:1", "task-b", dispatchProof(RUN_ID + ":call-b:1", "task-b")));
        model.enqueue(AiMessage.from(List.of(toolCall("call-b", "executePython", "{}"))));
        long secondGroup = ((DualPoolWaitGroupNodeExecutor.Outcome.Suspended) executor.executeSegment(
                segment(segmentIdentity(1), startPayload(), List.of(), policy))).groupId();

        assertThat(store.memberRows(firstGroup)).extracting(row -> row.state)
                .containsExactly(WaitMemberState.RUNNING.name());
        assertThat(store.memberRows(secondGroup)).as("后来这条 python 照常派发，不落失败")
                .extracting(row -> row.state)
                .containsExactly(WaitMemberState.RUNNING.name());
        verify(ruleHits).recordOverHit(eq(RUN_ID), eq(policy.rules().get(0)),
                eq(factsOf(1, 0, "call-b")), eq(factsOf(0, 0, "call-a")));
    }

    /**
     * 策略点名按失败收尾的成员当场就出结果：这一条照失败落，动作真的落到它身上了。
     *
     * <p>与压住那两条不同，指定失败不需要成员进入等待：工具的真实成功结果会被改写成夹具点名的
     * 失败，落库之后才算「动作生效」。</p>
     */
    @Test
    void aFailureRuleOnAnInPlaceMemberAppliesWhenTheMemberIsWritten() {
        dispatcher.requiresOperationId = true;
        model.enqueue(AiMessage.from(List.of(toolCall("call-a", "executeQuery", "{}"))));
        AcceptanceReleasePolicy policy =
                AcceptanceReleasePolicy.parse("fx-1",
                                "{\"rules\":[{\"for\":{\"planGeneration\":3,\"nodeId\":\"todo_1\","
                                        + "\"nodeAttempt\":0,\"segmentSequence\":0,\"modelTurn\":0,"
                                        + "\"memberSeq\":0},\"fail\":\"这个场景要造一条失败成员\"}]}",
                                objectMapper)
                        .orElseThrow();

        long groupId = ((DualPoolWaitGroupNodeExecutor.Outcome.Suspended) executor.executeSegment(
                firstSegment(List.of(), policy))).groupId();

        assertThat(store.memberRows(groupId)).extracting(row -> row.state)
                .containsExactly(WaitMemberState.FAILED.name());
        verify(ruleHits).recordAction(RUN_ID, 0, FixtureRuleHitStore.APPLIED_FAILURE,
                "成员按夹具点名的原因收成失败");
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
                1024 * 1024, 2000L, new FrozenEffectiveSettings(), ruleHits));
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
                1024 * 1024, 2000L, new FrozenEffectiveSettings(), ruleHits));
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
    void childCreationIsReservedBeforeItsToolMemberIsDispatched() {
        PersistentSubAgentToolBridge bridge = mock(PersistentSubAgentToolBridge.class);
        ObjectProvider<PersistentSubAgentToolBridge> bridgeProvider = mock(ObjectProvider.class);
        PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
        when(bridgeProvider.getIfAvailable()).thenReturn(bridge);
        when(bridge.availableForRun(RUN_ID)).thenReturn(true);
        when(bridge.reserveSpawn(any())).thenReturn(PersistentSubAgentToolBridge.ReservationOutcome.RESERVED);
        when(transactions.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        executor = promptFixture.configureDualPool(new DualPoolWaitGroupNodeExecutor(promptService, guard, store, null, dispatcher,
                bridgeProvider, transactions, publisher, objectMapper, TestSchedulerSettings.propertyOnly(
                "agent.langchain.dual-pool.wait-group.max-members", "16"),
                1024 * 1024, 2000L, 300L, new FrozenEffectiveSettings(), ruleHits));
        dispatcher.subAgentOperationId = true;
        dispatcher.beforeDispatch = () -> verify(bridge).reserveSpawn(any());
        model.enqueue(AiMessage.from(List.of(toolCall("call-child", "spawnSubAgent",
                "{\"goal\":\"查资料\"}"))));

        executor.executeSegment(firstSegment(List.of(ToolSpecification.builder()
                .name("spawnSubAgent").description("创建子代理").build())));

        assertThat(model.lastSpecifications()).extracting(ToolSpecification::name)
                .containsExactly("spawnSubAgent");
        assertThat(store.memberRows(store.groupRows().get(0).id).get(0).externalOperationId)
                .isEqualTo("sub-agent-tool:test-call-child");
        verify(transactions).commit(any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void toolBudgetFailureNeverCreatesAChildIntent() {
        PersistentSubAgentToolBridge bridge = mock(PersistentSubAgentToolBridge.class);
        ObjectProvider<PersistentSubAgentToolBridge> bridgeProvider = mock(ObjectProvider.class);
        PlatformTransactionManager transactions = mock(PlatformTransactionManager.class);
        RootTreeCallBudget budget = mock(RootTreeCallBudget.class);
        when(bridgeProvider.getIfAvailable()).thenReturn(bridge);
        when(bridge.availableForRun(RUN_ID)).thenReturn(true);
        when(transactions.getTransaction(any())).thenReturn(new SimpleTransactionStatus());
        executor = promptFixture.configureDualPool(new DualPoolWaitGroupNodeExecutor(promptService, guard, store, null, dispatcher,
                bridgeProvider, transactions, publisher, objectMapper, TestSchedulerSettings.propertyOnly(
                "agent.langchain.dual-pool.wait-group.max-members", "16"),
                1024 * 1024, 2000L, 300L, new FrozenEffectiveSettings(), ruleHits));
        ReflectionTestUtils.setField(executor, "rootTreeCallBudget", budget);
        doThrow(new RunBudgetException("tool_calls", 1, 1, false))
                .when(budget).beforeToolCall(eq(RUN_ID), anyLong(), any());
        dispatcher.subAgentOperationId = true;
        model.enqueue(AiMessage.from(List.of(toolCall("call-child", "spawnSubAgent",
                "{\"goal\":\"查资料\"}"))));

        executor.executeSegment(firstSegment(List.of(ToolSpecification.builder()
                .name("spawnSubAgent").description("创建子代理").build())));

        org.mockito.Mockito.verify(bridge, never()).reserveSpawn(any());
        long groupId = store.groupRows().get(0).id;
        assertThat(store.memberRows(groupId).get(0).state)
                .isEqualTo(WaitMemberState.FAILED.name());
        assertThat(publisher.published).hasSize(1);
        JsonNode nextPayload = nextPayload(0, 0);
        model.enqueue(AiMessage.from("子代理额度已满，我直接说明现有信息"));
        DualPoolWaitGroupNodeExecutor.Outcome resumed = executor.executeSegment(
                segment(segmentIdentity(1), nextPayload));
        assertThat(resumed).isInstanceOfSatisfying(DualPoolWaitGroupNodeExecutor.Outcome.Completed.class,
                completed -> assertThat(completed.resultPatch())
                        .containsEntry("output", "子代理额度已满，我直接说明现有信息"));
        assertThat(model.lastRequest().stream()
                .filter(ToolExecutionResultMessage.class::isInstance)
                .map(ToolExecutionResultMessage.class::cast)
                .map(ToolExecutionResultMessage::text))
                .anySatisfy(text -> assertThat(text)
                        .contains("RUN_BUDGET_EXCEEDED", "rejected_before_dispatch", "请根据已有结果回答"));
    }

    // ==================== 测试脚手架 ====================

    /**
     * 造一份派发证明正文。
     *
     * <p>用真证明类型序列化出来，而不是手写一段 JSON：这样「执行器把证明原样写进成员行」这件事
     * 在类型这一层就成立，将来证明加字段也不会让这段用例悄悄失去意义。</p>
     */
    private String dispatchProof(String operationId, String taskId) {
        return new world.willfrog.agent.platform.wait.WaitMemberDispatchProof(
                world.willfrog.agent.platform.wait.WaitMemberDispatchProof.CURRENT_SCHEMA_VERSION,
                operationId,
                taskId,
                "sha256:tests",
                "{\"schemaVersion\":\"sandbox_create_v1\"}",
                "{\"estimatedRows\":1}",
                "{\"reservationId\":\"" + operationId + "\"}",
                "2026-09-22T00:00:00Z")
                .toJson(objectMapper);
    }

    /** 读出某一次挂起写给下一段的载荷：它就是下一位 Worker 领取这一段时看到的东西。 */
    private JsonNode nextPayload(int previousSegment, int groupTurn) {
        String json = store.nextSegmentPayload(new WaitGroupIdentity(segmentIdentity(previousSegment), groupTurn));
        try {
            return objectMapper.readTree(json);
        } catch (Exception e) {
            throw new IllegalStateException("下一段载荷无法解析", e);
        }
    }

    private Long completeMember(long groupId, String toolCallId, String output) {
        String resultJson = WaitMemberResultPayload.encode(objectMapper, toolCallId, toolCallId, true,
                output, world.willfrog.agent.platform.input.PromptMessageCodec.sourceAttributes(
                        world.willfrog.agent.platform.input.PromptMessage.Origin.RUNTIME_DATA, List.of()), 1024 * 1024);
        return store.completeMember(new MemberCompletionRequest(groupId, toolCallId,
                WaitMemberState.SUCCEEDED, resultJson, null, GENERATION, 0L, 0L)).notificationId();
    }

    /**
     * 夹具 Run 上，分段执行器要把「这是哪一次调用」报给夹具。
     *
     * <p>报的身份必须含这条 Run、计划代际、节点、第几次尝试、第几段、段内第几次模型回合：夹具按身份
     * 发回复，身份报错或不报都会当场拒绝，不会换真实模型接着跑。</p>
     */
    @Test
    void aFixtureSegmentReportsItsCallIdentityToTheFixture() {
        FixtureCallStore calls = mock(FixtureCallStore.class);
        when(calls.claim(any(), any(), any(), any(), any()))
                .thenReturn(new FixtureCallStore.Claim(0, "身份", "声明", false, "摘要", OffsetDateTime.now()));
        ScriptedChatModel scripted = scriptedModel("""
                {"turns":[{"for":{"stage":"node","segmentSequence":0},"text":"这一段只说话"}]}
                """, calls);

        DualPoolWaitGroupNodeExecutor.Outcome outcome = executor.executeSegment(
                segment(segmentIdentity(0), startPayload(), List.of(), null, scripted));

        assertThat(outcome).isInstanceOf(DualPoolWaitGroupNodeExecutor.Outcome.Completed.class);
        assertThat(((DualPoolWaitGroupNodeExecutor.Outcome.Completed) outcome)
                .resultPatch().get("output")).isEqualTo("这一段只说话");
        org.mockito.ArgumentCaptor<FixtureCallIdentity> reported =
                org.mockito.ArgumentCaptor.forClass(FixtureCallIdentity.class);
        org.mockito.Mockito.verify(calls).claim(org.mockito.ArgumentMatchers.eq(RUN_ID),
                org.mockito.ArgumentMatchers.eq("fx-1"), org.mockito.ArgumentMatchers.eq("scenario-a"),
                any(), reported.capture());
        assertThat(reported.getValue().describe()).isEqualTo(FixtureCallIdentity
                .nodeSegment(RUN_ID, GENERATION, NODE_ID, 0, 0, 0).describe());
    }

    /**
     * 两段的回复各归各段，与执行先后无关。
     *
     * <p>脚本给第 0 段与第 1 段各声明了一条回复；这里先跑第 1 段，它拿到的仍然是声明给第 1 段的那一份。
     * 换成「按第几次调用发回复」的做法，这里就会拿错。</p>
     */
    @Test
    void eachSegmentGetsTheReplyDeclaredForItWhateverOrderTheyRunIn() {
        FixtureCallStore calls = mock(FixtureCallStore.class);
        // 夹具按身份派发：这里把身份里的分段序号映射到给它声明的那一个回合。
        when(calls.claim(any(), any(), any(), any(), any())).thenAnswer(invocation -> {
            FixtureCallIdentity identity = invocation.getArgument(4);
            int sequence = Integer.parseInt(identity.scope().get("segmentSequence"));
            return new FixtureCallStore.Claim(sequence, "第 " + sequence + " 段", "声明", false, "摘要",
                    OffsetDateTime.now());
        });
        ScriptedChatModel scripted = scriptedModel("""
                {"turns":[
                  {"for":{"stage":"node","segmentSequence":0},"text":"第 0 段的回复"},
                  {"for":{"stage":"node","segmentSequence":1},"text":"第 1 段的回复"}]}
                """, calls);

        DualPoolWaitGroupNodeExecutor.Outcome outcome = executor.executeSegment(
                segment(segmentIdentity(1), startPayload(), List.of(), null, scripted));

        assertThat(((DualPoolWaitGroupNodeExecutor.Outcome.Completed) outcome)
                .resultPatch().get("output")).isEqualTo("第 1 段的回复");
    }

    private ScriptedChatModel scriptedModel(String scriptJson, FixtureCallStore calls) {
        FrozenModelScript script = FrozenModelScript.parse("fx-1", scriptJson, objectMapper);
        // 这个替身里的夹具内容不会变：每次调用前重读拿到的就是同一份，摘要与建对象时一致。
        return new ScriptedChatModel(RUN_ID, "fx-1", "scenario-a", script, calls,
                () -> new ScriptedChatModel.FixtureScript("fx-1", "scenario-a", script));
    }

    /** 一次调用在策略眼里的身份：与执行器凑出来的字段一致（计划代际、节点、尝试、段、模型回合、序号）。 */
    private static AcceptanceReleasePolicy.MemberFacts factsOf(int segmentSequence,
                                                              int memberSeq,
                                                              String toolCallId) {
        return new AcceptanceReleasePolicy.MemberFacts(GENERATION, NODE_ID, 0, segmentSequence, 0,
                memberSeq, toolCallId);
    }

    private static ToolExecutionRequest toolCall(String id, String name, String arguments) {
        return ToolExecutionRequest.builder().id(id).name(name).arguments(arguments).build();
    }

    private static NodeWorkItemIdentity segmentIdentity(int segmentSequence) {
        return new NodeWorkItemIdentity(RUN_ID, GENERATION, NODE_ID, 0, segmentSequence);
    }

    private DualPoolWaitGroupNodeExecutor.SegmentExecution firstSegment(List<ToolSpecification> specifications) {
        return segment(segmentIdentity(0), startPayload(), specifications);
    }

    private DualPoolWaitGroupNodeExecutor.SegmentExecution firstSegment(
            List<ToolSpecification> specifications,
            AcceptanceReleasePolicy releasePolicy) {
        return segment(segmentIdentity(0), startPayload(), specifications, releasePolicy);
    }

    private DualPoolWaitGroupNodeExecutor.SegmentExecution segment(NodeWorkItemIdentity identity, JsonNode payload) {
        return segment(identity, payload, List.of());
    }

    private DualPoolWaitGroupNodeExecutor.SegmentExecution segment(NodeWorkItemIdentity identity,
                                                                  JsonNode payload,
                                                                  List<ToolSpecification> specifications) {
        return segment(identity, payload, specifications, null);
    }

    private DualPoolWaitGroupNodeExecutor.SegmentExecution segment(
            NodeWorkItemIdentity identity,
            JsonNode payload,
            List<ToolSpecification> specifications,
            AcceptanceReleasePolicy releasePolicy,
            ChatModel segmentModel) {
        return new DualPoolWaitGroupNodeExecutor.SegmentExecution(
                identity,
                new NodeWorkItemVersions(0L, 0L, 1),
                CLAIMANT,
                LangchainWorkflowRequest.builder()
                        .runId(RUN_ID)
                        .userId("user-1")
                        .userGoal("把这件事做完")
                        .executionModel(segmentModel)
                        .executionEndpointName(world.willfrog.agentlangchain.support.LangchainTestFixtures.NODE_ENDPOINT)
                        .acceptanceReleasePolicy(releasePolicy)
                        .toolSpecifications(new ArrayList<>(specifications))
                        .build(),
                TodoItem.builder().id(NODE_ID).sequence(1).description("第一个待办").build(),
                List.of(),
                Map.of(),
                payload);
    }

    private DualPoolWaitGroupNodeExecutor.SegmentExecution segment(
            NodeWorkItemIdentity identity,
            JsonNode payload,
            List<ToolSpecification> specifications,
            AcceptanceReleasePolicy releasePolicy) {
        return new DualPoolWaitGroupNodeExecutor.SegmentExecution(
                identity,
                new NodeWorkItemVersions(0L, 0L, 1),
                CLAIMANT,
                LangchainWorkflowRequest.builder()
                        .runId(RUN_ID)
                        .userId("user-1")
                        .userGoal("把这件事做完")
                        .executionModel(world.willfrog.agentlangchain.support.LangchainTestFixtures.archivedNodeModel(model))
                        .executionEndpointName(world.willfrog.agentlangchain.support.LangchainTestFixtures.NODE_ENDPOINT)
                        .acceptanceReleasePolicy(releasePolicy)
                        .toolSpecifications(new ArrayList<>(specifications))
                        .build(),
                TodoItem.builder().id(NODE_ID).sequence(1).description("第一个待办").build(),
                List.of(),
                Map.of(),
                payload);
    }

    /** 协调回合写进首段的载荷：工具调用累计 2 次，表示这个 Run 前面的节点已经用过两次工具。 */
    private JsonNode startPayload() {
        ObjectNode payload = objectMapper.createObjectNode();
        payload.put("kind", "TODO");
        payload.put("workflow", "linear");
        payload.put("toolCallsUsed", 2);
        payload.set("todo", objectMapper.valueToTree(
                TodoItem.builder().id(NODE_ID).sequence(1).description("第一个待办").build()));
        payload.putArray("completedContext");
        payload.putObject("datasetRefs");
        return payload;
    }

    /** 脚本化模型：按顺序吐出准备好的回复，并记录每次请求都带了什么。 */
    static final class ScriptedModel implements ChatModel {

        private final Deque<AiMessage> replies = new ArrayDeque<>();
        private final List<List<ChatMessage>> requests = new ArrayList<>();
        private final List<List<ToolSpecification>> specifications = new ArrayList<>();
        Runnable beforeReply = () -> { };

        void enqueue(AiMessage reply) {
            replies.add(reply);
        }

        List<ChatMessage> lastRequest() {
            return requests.get(requests.size() - 1);
        }

        List<ToolSpecification> lastSpecifications() {
            return specifications.get(specifications.size() - 1);
        }

        @Override
        public ChatResponse chat(ChatRequest chatRequest) {
            requests.add(List.copyOf(chatRequest.messages()));
            specifications.add(chatRequest.toolSpecifications() == null
                    ? List.of() : List.copyOf(chatRequest.toolSpecifications()));
            AiMessage reply = replies.poll();
            if (reply == null) {
                throw new IllegalStateException("脚本里的模型回复不够用了");
            }
            beforeReply.run();
            return ChatResponse.builder().aiMessage(reply).build();
        }
    }

    /** 脚本化派发器：按工具名给结果，并记录每一次派发。 */
    static final class ScriptedDispatcher implements NodeToolDispatcher {

        final Map<String, String> outputs = new LinkedHashMap<>();
        final Map<String, DispatchOutcome> pending = new LinkedHashMap<>();
        final Map<String, DispatchOutcome> pendingByCallId = new LinkedHashMap<>();
        final List<DispatchRequest> dispatched = new ArrayList<>();
        final List<InlineDispatchRequest> inlineDispatched = new ArrayList<>();
        boolean requiresOperationId;
        boolean subAgentOperationId;
        Runnable beforeDispatch = () -> { };

        @Override
        public DispatchOutcome dispatch(DispatchRequest request) {
            beforeDispatch.run();
            dispatched.add(request);
            DispatchOutcome outcome = request.toolCallId() == null ? null
                    : pendingByCallId.get(request.toolCallId());
            if (outcome == null) {
                outcome = pending.get(request.toolName());
            }
            if (outcome != null) {
                return outcome;
            }
            String output = outputs.getOrDefault(request.toolName(), "结果:" + request.toolName());
            return new DispatchOutcome.Completed(output,
                    world.willfrog.alphafrogmicro.common.racing.prompt.PromptText.runtimeData(output));
        }

        @Override
        public DispatchOutcome dispatchInline(InlineDispatchRequest request) {
            beforeDispatch.run();
            inlineDispatched.add(request);
            DispatchOutcome outcome = request.toolCallId() == null ? null
                    : pendingByCallId.get(request.toolCallId());
            if (outcome == null) {
                outcome = pending.get(request.toolName());
            }
            if (outcome instanceof DispatchOutcome.Pending) {
                throw new IllegalStateException("内联工具不能转后台作业：" + request.toolName());
            }
            if (outcome != null) {
                return outcome;
            }
            String output = outputs.getOrDefault(request.toolName(), "结果:" + request.toolName());
            return new DispatchOutcome.Completed(output,
                    world.willfrog.alphafrogmicro.common.racing.prompt.PromptText.runtimeData(output));
        }

        @Override
        public Optional<String> stableOperationId(String toolName, String rawToolCallId,
                                                  NodeWorkItemIdentity segment) {
            if (!requiresOperationId || world.willfrog.agent.platform.dataanalysis.DurableSandboxTool.fromToolName(toolName).isEmpty()) {
                return subAgentOperationId && ("spawnSubAgent".equals(toolName)
                        || "waitForSubAgent".equals(toolName))
                        ? Optional.of("sub-agent-tool:test-" + rawToolCallId) : Optional.empty();
            }
            return Optional.of(segment.runId() + ":" + rawToolCallId + ":1");
        }

        @Override
        public boolean requiresStableOperationId(String toolName) {
            return (requiresOperationId && world.willfrog.agent.platform.dataanalysis.DurableSandboxTool.fromToolName(toolName).isPresent())
                    || (subAgentOperationId && ("spawnSubAgent".equals(toolName)
                    || "waitForSubAgent".equals(toolName)));
        }
    }

    /** 记录放行调用，并按真实实现的做法把通知消费掉。 */
    static final class RecordingPublisher implements ResumedSegmentPublisher {

        record Published(long notificationId, long runControlVersion, NodeWorkItemIdentity segment) {
        }

        final List<Published> published = new ArrayList<>();
        private final InMemoryWaitGroupStore store;

        RecordingPublisher(InMemoryWaitGroupStore store) {
            this.store = store;
        }

        @Override
        public boolean publish(long notificationId, long runControlVersion, NodeWorkItemIdentity nextSegment) {
            published.add(new Published(notificationId, runControlVersion, nextSegment));
            return store.consumeRecovery(notificationId, "test-publisher", runControlVersion,
                    "test-owner", 1L).succeeded();
        }
    }
}
