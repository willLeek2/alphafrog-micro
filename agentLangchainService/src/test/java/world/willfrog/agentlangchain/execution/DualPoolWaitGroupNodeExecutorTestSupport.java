package world.willfrog.agentlangchain.execution;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.model.chat.ChatModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.BeforeEach;
import world.willfrog.agent.platform.context.AgentContext;
import world.willfrog.agent.platform.service.AgentPromptService;
import world.willfrog.agent.platform.wait.MemberCompletionRequest;
import world.willfrog.agent.platform.wait.WaitGroupIdentity;
import world.willfrog.agent.platform.wait.WaitMemberState;
import world.willfrog.agent.platform.workitem.NodeWorkItemIdentity;
import world.willfrog.agent.platform.workitem.NodeWorkItemVersions;
import world.willfrog.agent.workflow.TodoItem;
import world.willfrog.agentlangchain.control.LangchainRunExecutionGuard;
import world.willfrog.agentlangchain.control.dualpool.FrozenEffectiveSettings;
import world.willfrog.agentlangchain.control.dualpool.TestSchedulerSettings;
import world.willfrog.agentlangchain.extension.RunReleasePolicy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 节点执行器测试共用的准备与替身：内存版等待组存储、按脚本吐出回复的模型、按工具名给结果的派发器、
 * 记录发布调用的发布器，以及拼出一段执行输入的辅助方法。本类不放用例。
 *
 * <p>默认构建里的 {@link DualPoolWaitGroupNodeExecutorTest} 与验收构建里的节点执行器验收测试都继承它：
 * 两边的用例用同一套替身，准备代码只写一份。</p>
 */
abstract class DualPoolWaitGroupNodeExecutorTestSupport {

    static final String RUN_ID = "run-stage3";
    static final String NODE_ID = "todo_1";
    static final int GENERATION = 3;
    static final String CLAIMANT = "worker-1";

    final world.willfrog.agentlangchain.support.LangchainTestFixtures.VersionedNodeInputs promptFixture =
            new world.willfrog.agentlangchain.support.LangchainTestFixtures.VersionedNodeInputs();
    final AgentPromptService promptService = promptFixture.prompts();
    final LangchainRunExecutionGuard guard = mock(LangchainRunExecutionGuard.class);
    final ObjectMapper objectMapper = new ObjectMapper();

    InMemoryWaitGroupStore store;
    ScriptedModel model;
    ScriptedDispatcher dispatcher;
    RecordingPublisher publisher;
    DualPoolWaitGroupNodeExecutor executor;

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
                1024 * 1024, 2000L, new FrozenEffectiveSettings()));
        when(guard.stopReason(any(), any())).thenReturn(Optional.empty());
    }

    @org.junit.jupiter.api.AfterEach
    void clearContext() { AgentContext.clear(); }

    // ==================== 测试脚手架 ====================

    /**
     * 造一份派发证明正文。
     *
     * <p>用真证明类型序列化出来，而不是手写一段 JSON：这样「执行器把证明原样写进成员行」这件事
     * 在类型这一层就成立，将来证明加字段也不会让这段用例悄悄失去意义。</p>
     */
    String dispatchProof(String operationId, String taskId) {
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
    JsonNode nextPayload(int previousSegment, int groupTurn) {
        String json = store.nextSegmentPayload(new WaitGroupIdentity(segmentIdentity(previousSegment), groupTurn));
        try {
            return objectMapper.readTree(json);
        } catch (Exception e) {
            throw new IllegalStateException("下一段载荷无法解析", e);
        }
    }

    Long completeMember(long groupId, String toolCallId, String output) {
        String resultJson = WaitMemberResultPayload.encode(objectMapper, toolCallId, toolCallId, true,
                output, Map.of(), 1024 * 1024);
        return store.completeMember(new MemberCompletionRequest(groupId, toolCallId,
                WaitMemberState.SUCCEEDED, resultJson, null, GENERATION, 0L, 0L)).notificationId();
    }

    static ToolExecutionRequest toolCall(String id, String name, String arguments) {
        return ToolExecutionRequest.builder().id(id).name(name).arguments(arguments).build();
    }

    static NodeWorkItemIdentity segmentIdentity(int segmentSequence) {
        return new NodeWorkItemIdentity(RUN_ID, GENERATION, NODE_ID, 0, segmentSequence);
    }

    DualPoolWaitGroupNodeExecutor.SegmentExecution firstSegment(List<ToolSpecification> specifications) {
        return segment(segmentIdentity(0), startPayload(), specifications);
    }

    DualPoolWaitGroupNodeExecutor.SegmentExecution segment(NodeWorkItemIdentity identity, JsonNode payload) {
        return segment(identity, payload, List.of());
    }

    /** 一段执行输入：执行模型是脚本化模型的归档包装，不带任何放行策略会话。 */
    DualPoolWaitGroupNodeExecutor.SegmentExecution segment(NodeWorkItemIdentity identity,
                                                           JsonNode payload,
                                                           List<ToolSpecification> specifications) {
        return segmentExecution(identity, payload, request(
                world.willfrog.agentlangchain.support.LangchainTestFixtures.archivedNodeModel(model), null,
                specifications));
    }

    /** 这条 Run 的一次工作流请求：执行模型与放行策略会话由调用方给，没有会话就传空。 */
    LangchainWorkflowRequest request(ChatModel executionModel,
                                     RunReleasePolicy releasePolicy,
                                     List<ToolSpecification> specifications) {
        return LangchainWorkflowRequest.builder()
                .runId(RUN_ID)
                .userId("user-1")
                .userGoal("把这件事做完")
                .executionModel(executionModel)
                .executionEndpointName(world.willfrog.agentlangchain.support.LangchainTestFixtures.NODE_ENDPOINT)
                .releasePolicy(releasePolicy)
                .toolSpecifications(new ArrayList<>(specifications))
                .build();
    }

    DualPoolWaitGroupNodeExecutor.SegmentExecution segmentExecution(NodeWorkItemIdentity identity,
                                                                    JsonNode payload,
                                                                    LangchainWorkflowRequest request) {
        return segmentExecution(identity, payload, request, PythonRepairRound.none(null));
    }

    /** 带修复回合判定的分段输入：修复说明、次数与失败指纹由用例自己造。 */
    DualPoolWaitGroupNodeExecutor.SegmentExecution segmentExecution(NodeWorkItemIdentity identity,
                                                                    JsonNode payload,
                                                                    LangchainWorkflowRequest request,
                                                                    PythonRepairRound pythonRepair) {
        return new DualPoolWaitGroupNodeExecutor.SegmentExecution(
                identity,
                new NodeWorkItemVersions(0L, 0L, 1),
                CLAIMANT,
                request,
                TodoItem.builder().id(NODE_ID).sequence(1).description("第一个待办").build(),
                List.of(),
                Map.of(),
                payload,
                pythonRepair);
    }

    static final String DIRECT_NODE_ID = "__dual_pool_direct__";

    JsonNode directPayload(int toolCallsUsed) {
        ObjectNode payload = objectMapper.createObjectNode();
        payload.put("kind", "DIRECT_LOOP");
        payload.put("workflow", "direct");
        payload.put("toolCallsUsed", toolCallsUsed);
        return payload;
    }

    static NodeWorkItemIdentity directIdentity(int segmentSequence) {
        return new NodeWorkItemIdentity(RUN_ID, GENERATION, DIRECT_NODE_ID, 0, segmentSequence);
    }

    DualPoolWaitGroupNodeExecutor.SegmentExecution directSegment(NodeWorkItemIdentity identity,
                                                                 JsonNode payload,
                                                                 List<ToolSpecification> specifications) {
        return DualPoolWaitGroupNodeExecutor.SegmentExecution.direct(identity,
                new NodeWorkItemVersions(0L, 0L, 1), CLAIMANT,
                request(world.willfrog.agentlangchain.support.LangchainTestFixtures.archivedNodeModel(model),
                        null, specifications),
                payload);
    }

    DualPoolWaitGroupNodeExecutor.SegmentExecution firstDirectSegment(List<ToolSpecification> specifications) {
        return directSegment(directIdentity(0), directPayload(0), specifications);
    }

    JsonNode directNextPayload(int previousSegment, int groupTurn) {
        try {
            String json = store.nextSegmentPayload(new WaitGroupIdentity(
                    directIdentity(previousSegment), groupTurn));
            return objectMapper.readTree(json);
        } catch (Exception e) {
            throw new IllegalStateException("direct 下一段载荷无法解析", e);
        }
    }

    /** 协调回合写进首段的载荷：工具调用累计 2 次，表示这个 Run 前面的节点已经用过两次工具。 */
    JsonNode startPayload() {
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
        final List<List<ChatMessage>> requests = new ArrayList<>();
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
            return new DispatchOutcome.Completed(output);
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
            return new DispatchOutcome.Completed(output);
        }

        @Override
        public Optional<String> stableOperationId(String toolName, String rawToolCallId,
                                                  NodeWorkItemIdentity segment) {
            if (!requiresOperationId || world.willfrog.agent.tools.registry.AgentToolRegistry.jobKind(toolName) != world.willfrog.agent.platform.asynctask.AsyncToolTaskKind.SANDBOX_TOOL) {
                return subAgentOperationId && ("spawnSubAgent".equals(toolName)
                        || "waitForSubAgent".equals(toolName))
                        ? Optional.of("sub-agent-tool:test-" + rawToolCallId) : Optional.empty();
            }
            return Optional.of(segment.runId() + ":" + rawToolCallId + ":1");
        }

        @Override
        public boolean requiresStableOperationId(String toolName) {
            return (requiresOperationId && world.willfrog.agent.tools.registry.AgentToolRegistry.jobKind(toolName) == world.willfrog.agent.platform.asynctask.AsyncToolTaskKind.SANDBOX_TOOL)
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
