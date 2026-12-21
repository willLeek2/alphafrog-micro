package world.willfrog.agentlangchain.tooljob;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.slf4j.LoggerFactory;
import org.springframework.test.util.ReflectionTestUtils;
import world.willfrog.agent.platform.service.AgentRunEventService;
import world.willfrog.agent.platform.service.AgentRunObservabilityService;
import world.willfrog.agent.platform.service.AgentRunTraceDetailWriter;
import world.willfrog.agent.platform.wait.WaitGroup;
import world.willfrog.agent.platform.wait.WaitGroupStore;
import world.willfrog.agent.platform.wait.WaitMember;
import world.willfrog.agent.platform.wait.WaitMemberDispatchProof;
import world.willfrog.agent.platform.workitem.NodeWorkItemIdentity;
import world.willfrog.agentlangchain.execution.WaitMemberResultPayload;
import world.willfrog.agentlangchain.tools.DurableToolCallIds;

import java.time.OffsetDateTime;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

/**
 * 异步等待成员终态挂接运行轨迹长期留存测试。
 *
 * <p>覆盖 executePython 从派发证明 createRequestJson 取参数、waitForSubAgent 只取工具侧追加字段且不改派发证明、
 * 输出取 result_ref_json 完整 output、证明缺失只写输出并降级计数、写入服务抛异常不影响原有事件与轨迹。</p>
 */
class ToolResultRecordedEventPublisherTraceTest {

    private static final String RUN_ID = "run-async-trace";
    private static final String USER_ID = "user-async-trace";
    private static final long GROUP_ID = 10L;
    private static final String MEMBER_IDENTITY = "member-1";
    private static final OffsetDateTime CREATED = OffsetDateTime.parse("2026-12-19T10:00:00Z");
    private static final OffsetDateTime FINISHED = OffsetDateTime.parse("2026-12-19T10:00:01.800Z");

    private final ObjectMapper mapper = new ObjectMapper();

    private WaitGroup group() {
        WaitGroup group = new WaitGroup();
        group.setId(GROUP_ID);
        group.setRunId(RUN_ID);
        group.setPlanGeneration(2);
        group.setNodeId("todo_1");
        group.setNodeAttempt(1);
        group.setSegmentSequence(3);
        group.setModelTurn(1);
        return group;
    }

    private WaitMember member(String toolName, String toolCallId, String state,
                              String resultRefJson, String dispatchProofJson) {
        WaitMember member = new WaitMember();
        member.setId(100L);
        member.setGroupId(GROUP_ID);
        member.setRunId(RUN_ID);
        member.setMemberSeq(0);
        member.setMemberIdentity(MEMBER_IDENTITY);
        member.setToolCallId(toolCallId);
        member.setToolName(toolName);
        member.setExternalOperationId("op-1");
        member.setState(state);
        member.setResultRefJson(resultRefJson);
        member.setDispatchProofJson(dispatchProofJson);
        member.setCreatedAt(CREATED);
        member.setFinishedAt(FINISHED);
        return member;
    }

    private ToolResultRecordedEventPublisher publisherWith(WaitMember member, WaitGroupStore store,
                                                          AgentRunEventService events,
                                                          AgentRunTraceDetailWriter writer) {
        when(store.findGroup(GROUP_ID)).thenReturn(Optional.of(group()));
        when(store.findMemberByIdentity(GROUP_ID, MEMBER_IDENTITY)).thenReturn(Optional.of(member));
        ToolResultRecordedEventPublisher publisher =
                new ToolResultRecordedEventPublisher(store, events, mapper);
        ReflectionTestUtils.setField(publisher, "runTraceDetailWriter", writer);
        return publisher;
    }

    private String expectedDurableCallId(String toolName, String callId) {
        NodeWorkItemIdentity segment = new NodeWorkItemIdentity(RUN_ID, 2, "todo_1", 1, 3);
        return DurableToolCallIds.forTool(toolName, callId, segment);
    }

    @Test
    void executePythonTerminalWritesCreateRequestParamsAndFullOutputInOneCall() throws Exception {
        String createRequestJson = "{\"code\":\"print(1+1)\",\"dataset_ids\":[1,2],\"libraries\":[\"pandas\"]}";
        String fullOutput = "{\"ok\":true,\"tool\":\"executePython\",\"data\":{\"stdout\":\"2\",\"files\":[]}}";
        WaitMemberDispatchProof proof = new WaitMemberDispatchProof(
                2, "op-1", "task-9", "fp-1", "{\"canon\":1}", "{\"estimate\":1}",
                "{\"reservation\":1}", "2026-12-19T10:00:00Z", createRequestJson);
        WaitMember member = member("executePython", "call-1", "SUCCEEDED",
                WaitMemberResultPayload.encode(mapper, "executePython", "call-1", true, fullOutput,
                        Map.of("taskId", "task-9"), 100000),
                proof.toJson(mapper));
        WaitGroupStore store = mock(WaitGroupStore.class);
        AgentRunEventService events = mock(AgentRunEventService.class);
        AgentRunObservabilityService observability = mock(AgentRunObservabilityService.class);
        AgentRunTraceDetailWriter writer = mock(AgentRunTraceDetailWriter.class);
        ToolResultRecordedEventPublisher publisher = publisherWith(member, store, events, writer);
        ReflectionTestUtils.setField(publisher, "observabilityService", observability);

        publisher.publishMember(RUN_ID, USER_ID, GROUP_ID, MEMBER_IDENTITY);

        String expectedTraceId = expectedDurableCallId("executePython", "call-1");
        assertTrue(expectedTraceId.startsWith("call-1--wi-"),
                "持久化工具调用编号与同步 ToolRouter 使用同一 DurableToolCallIds 规则");
        ArgumentCaptor<String> paramsCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> outputCaptor = ArgumentCaptor.forClass(String.class);
        verify(writer).writeToolCallText(eq(RUN_ID), eq(expectedTraceId), eq(FINISHED),
                paramsCaptor.capture(), outputCaptor.capture());
        assertEquals(createRequestJson, paramsCaptor.getValue(), "executePython 参数取派发证明的完整沙箱请求 JSON");
        assertEquals(fullOutput, outputCaptor.getValue(), "输出取 result_ref_json 的完整 output");

        ArgumentCaptor<Map<String, Object>> payloadCaptor = ArgumentCaptor.forClass(Map.class);
        verify(events).appendOnce(eq(RUN_ID), eq(USER_ID), eq(ToolResultRecordedEventPublisher.EVENT_TYPE),
                eq("tool_result_recorded:member:100"), payloadCaptor.capture());
        assertEquals(expectedTraceId, payloadCaptor.getValue().get("tool_call_id"));
        verify(observability).upsertAsyncToolSummary(eq(RUN_ID), eq(expectedTraceId), eq("executePython"),
                eq(true), eq(1800L), any(), any(), any());
    }

    @Test
    void waitForSubAgentTerminalWritesProofAppendFieldsWithoutModifyingProof() throws Exception {
        String waitProof = "{"
                + "\"schemaVersion\":\"sub_agent_wait_v1\","
                + "\"tool\":\"waitForSubAgent\","
                + "\"parentRunId\":\"" + RUN_ID + "\","
                + "\"memberIdentity\":\"" + MEMBER_IDENTITY + "\","
                + "\"requestedChildRunIds\":[\"child-1\",\"child-2\"],"
                + "\"timeoutMillis\":2500,"
                + "\"deadlineAt\":\"2026-12-19T10:00:02.500Z\","
                + "\"argumentsDigest\":\"sha256:abcdef\""
                + "}";
        String fullOutput = "{\"ok\":true,\"tool\":\"waitForSubAgent\",\"data\":{\"results\":["
                + "{\"subAgentId\":\"child-1\",\"status\":\"COMPLETED\",\"result\":\"done\"}]}}";
        WaitMember member = member("waitForSubAgent", "call-wait", "SUCCEEDED",
                WaitMemberResultPayload.encode(mapper, "waitForSubAgent", "call-wait", true, fullOutput,
                        Map.of(), 100000),
                waitProof);
        String proofBefore = member.getDispatchProofJson();
        WaitGroupStore store = mock(WaitGroupStore.class);
        AgentRunEventService events = mock(AgentRunEventService.class);
        AgentRunTraceDetailWriter writer = mock(AgentRunTraceDetailWriter.class);
        ToolResultRecordedEventPublisher publisher = publisherWith(member, store, events, writer);

        publisher.publishMember(RUN_ID, USER_ID, GROUP_ID, MEMBER_IDENTITY);

        ArgumentCaptor<String> paramsCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> outputCaptor = ArgumentCaptor.forClass(String.class);
        verify(writer).writeToolCallText(eq(RUN_ID), eq("call-wait"), eq(FINISHED),
                paramsCaptor.capture(), outputCaptor.capture());
        JsonNode params = mapper.readTree(paramsCaptor.getValue());
        assertEquals(2, params.path("requestedChildRunIds").size());
        assertEquals("child-1", params.path("requestedChildRunIds").get(0).asText());
        assertEquals("child-2", params.path("requestedChildRunIds").get(1).asText());
        assertEquals(2500L, params.path("timeoutMillis").asLong());
        assertEquals("2026-12-19T10:00:02.500Z", params.path("deadlineAt").asText());
        assertEquals("sha256:abcdef", params.path("argumentsDigest").asText());
        assertEquals(4, params.size(), "waitForSubAgent 只写工具侧追加字段，不伪造模型完整参数");
        assertFalse(params.has("subAgentIds"));
        assertFalse(params.has("goal"));
        assertEquals(fullOutput, outputCaptor.getValue());
        assertEquals(proofBefore, member.getDispatchProofJson(), "不修改等待成员表的派发证明");
        verify(store).findGroup(GROUP_ID);
        verify(store).findMemberByIdentity(GROUP_ID, MEMBER_IDENTITY);
        verifyNoMoreInteractions(store);
    }

    @Test
    void executePythonMissingProofWritesOnlyOutputAndCountsDegraded() throws Exception {
        String fullOutput = "{\"ok\":true,\"tool\":\"executePython\",\"data\":{\"stdout\":\"ok\"}}";
        WaitMember member = member("executePython", "call-1", "SUCCEEDED",
                WaitMemberResultPayload.encode(mapper, "executePython", "call-1", true, fullOutput,
                        Map.of(), 100000),
                null);
        WaitGroupStore store = mock(WaitGroupStore.class);
        AgentRunEventService events = mock(AgentRunEventService.class);
        AgentRunTraceDetailWriter writer = mock(AgentRunTraceDetailWriter.class);
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        ToolResultRecordedEventPublisher publisher = publisherWith(member, store, events, writer);
        ReflectionTestUtils.setField(publisher, "meterRegistry", registry);
        Logger logger = (Logger) LoggerFactory.getLogger(ToolResultRecordedEventPublisher.class);
        ListAppender<ILoggingEvent> logs = new ListAppender<>();
        logs.start();
        logger.addAppender(logs);
        try {
            publisher.publishMember(RUN_ID, USER_ID, GROUP_ID, MEMBER_IDENTITY);
        } finally {
            logger.detachAppender(logs);
            logs.stop();
            registry.close();
        }

        verify(writer).writeToolCallText(eq(RUN_ID), eq(expectedDurableCallId("executePython", "call-1")),
                eq(FINISHED), isNull(), eq(fullOutput));
        Counter counter = registry.find(ToolResultRecordedEventPublisher.COUNTER_TOOL_PARAMS_DEGRADED)
                .tag("reason", "dispatch_proof_missing")
                .counter();
        assertEquals(1.0, counter == null ? 0.0 : counter.count(), "证明缺失时计降级计数");
        String logText = logs.list.stream().map(ILoggingEvent::getFormattedMessage)
                .reduce("", (a, b) -> a + "\n" + b);
        assertTrue(logText.contains("dispatch_proof_missing"), "证明缺失时记录降级日志");
        assertFalse(logText.contains(fullOutput), "降级日志不打印工具输出原文");
    }

    @Test
    void executePythonRepairUnavailableProofWritesOnlyOutputAndCountsDegraded() throws Exception {
        WaitMemberDispatchProof proof = new WaitMemberDispatchProof(
                1, "op-1", "task-9", "fp-1", "{\"canon\":1}", "{\"estimate\":1}",
                "{\"reservation\":1}", "2026-12-19T10:00:00Z");
        String fullOutput = "{\"ok\":true,\"tool\":\"executePython\",\"data\":{}}";
        WaitMember member = member("executePython", "call-1", "SUCCEEDED",
                WaitMemberResultPayload.encode(mapper, "executePython", "call-1", true, fullOutput,
                        Map.of(), 100000),
                proof.toJson(mapper));
        WaitGroupStore store = mock(WaitGroupStore.class);
        AgentRunEventService events = mock(AgentRunEventService.class);
        AgentRunTraceDetailWriter writer = mock(AgentRunTraceDetailWriter.class);
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        ToolResultRecordedEventPublisher publisher = publisherWith(member, store, events, writer);
        ReflectionTestUtils.setField(publisher, "meterRegistry", registry);

        publisher.publishMember(RUN_ID, USER_ID, GROUP_ID, MEMBER_IDENTITY);

        verify(writer).writeToolCallText(eq(RUN_ID), eq(expectedDurableCallId("executePython", "call-1")),
                eq(FINISHED), isNull(), eq(fullOutput));
        Counter counter = registry.find(ToolResultRecordedEventPublisher.COUNTER_TOOL_PARAMS_DEGRADED)
                .tag("reason", "create_request_unavailable")
                .counter();
        assertEquals(1.0, counter == null ? 0.0 : counter.count());
        registry.close();
    }

    @Test
    void waitForSubAgentMissingProofWritesOnlyOutputAndCountsDegraded() throws Exception {
        String fullOutput = "{\"ok\":true,\"tool\":\"waitForSubAgent\",\"data\":{\"results\":[]}}";
        WaitMember member = member("waitForSubAgent", "call-wait", "SUCCEEDED",
                WaitMemberResultPayload.encode(mapper, "waitForSubAgent", "call-wait", true, fullOutput,
                        Map.of(), 100000),
                "not-json");
        WaitGroupStore store = mock(WaitGroupStore.class);
        AgentRunEventService events = mock(AgentRunEventService.class);
        AgentRunTraceDetailWriter writer = mock(AgentRunTraceDetailWriter.class);
        SimpleMeterRegistry registry = new SimpleMeterRegistry();
        ToolResultRecordedEventPublisher publisher = publisherWith(member, store, events, writer);
        ReflectionTestUtils.setField(publisher, "meterRegistry", registry);

        publisher.publishMember(RUN_ID, USER_ID, GROUP_ID, MEMBER_IDENTITY);

        verify(writer).writeToolCallText(eq(RUN_ID), eq("call-wait"), eq(FINISHED),
                isNull(), eq(fullOutput));
        Counter counter = registry.find(ToolResultRecordedEventPublisher.COUNTER_TOOL_PARAMS_DEGRADED)
                .tag("reason", "wait_proof_missing")
                .counter();
        assertEquals(1.0, counter == null ? 0.0 : counter.count());
        registry.close();
    }

    @Test
    void failedMemberWithEmptyOutputWritesErrorText() throws Exception {
        WaitMemberDispatchProof proof = new WaitMemberDispatchProof(
                2, "op-1", "task-9", "fp-1", "{\"canon\":1}", "{\"estimate\":1}",
                "{\"reservation\":1}", "2026-12-19T10:00:00Z", "{\"code\":\"raise SystemExit(1)\"}");
        WaitMember member = member("executePython", "call-1", "FAILED",
                WaitMemberResultPayload.encode(mapper, "executePython", "call-1", false, "",
                        Map.of("errorCode", "PYTHON_EXECUTION_FAILED", "errorDetail", "脚本非零退出"),
                        100000),
                proof.toJson(mapper));
        WaitGroupStore store = mock(WaitGroupStore.class);
        AgentRunEventService events = mock(AgentRunEventService.class);
        AgentRunTraceDetailWriter writer = mock(AgentRunTraceDetailWriter.class);
        ToolResultRecordedEventPublisher publisher = publisherWith(member, store, events, writer);

        publisher.publishMember(RUN_ID, USER_ID, GROUP_ID, MEMBER_IDENTITY);

        ArgumentCaptor<String> outputCaptor = ArgumentCaptor.forClass(String.class);
        verify(writer).writeToolCallText(eq(RUN_ID), eq(expectedDurableCallId("executePython", "call-1")),
                eq(FINISHED), eq("{\"code\":\"raise SystemExit(1)\"}"), outputCaptor.capture());
        assertEquals("脚本非零退出", outputCaptor.getValue());
    }

    @Test
    void writerThrowableDoesNotAffectExistingEventOrTraceSummary() throws Exception {
        String output = "{\"ok\":true,\"tool\":\"executePython\",\"data\":{}}";
        WaitMemberDispatchProof proof = new WaitMemberDispatchProof(
                2, "op-1", "task-9", "fp-1", "{\"canon\":1}", "{\"estimate\":1}",
                "{\"reservation\":1}", "2026-12-19T10:00:00Z", "{\"code\":\"print(1)\"}");
        WaitMember member = member("executePython", "call-1", "SUCCEEDED",
                WaitMemberResultPayload.encode(mapper, "executePython", "call-1", true, output,
                        Map.of(), 100000),
                proof.toJson(mapper));
        WaitGroupStore store = mock(WaitGroupStore.class);
        AgentRunEventService events = mock(AgentRunEventService.class);
        AgentRunObservabilityService observability = mock(AgentRunObservabilityService.class);
        AgentRunTraceDetailWriter writer = mock(AgentRunTraceDetailWriter.class);
        doThrow(new IllegalStateException("writer boom"))
                .when(writer).writeToolCallText(any(), any(), any(), any(), any());
        ToolResultRecordedEventPublisher publisher = publisherWith(member, store, events, writer);
        ReflectionTestUtils.setField(publisher, "observabilityService", observability);

        publisher.publishMember(RUN_ID, USER_ID, GROUP_ID, MEMBER_IDENTITY);

        verify(events).appendOnce(eq(RUN_ID), eq(USER_ID), eq(ToolResultRecordedEventPublisher.EVENT_TYPE),
                eq("tool_result_recorded:member:100"), any());
        verify(observability).upsertAsyncToolSummary(eq(RUN_ID), any(), eq("executePython"),
                eq(true), eq(1800L), any(), any(), any());
    }
}
