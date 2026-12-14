package world.willfrog.agentlangchain.tooljob;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;
import world.willfrog.agent.platform.display.ToolDisplaySummaryResult;
import world.willfrog.agent.platform.service.AgentRunEventService;
import world.willfrog.agent.platform.service.AgentRunObservabilityService;
import world.willfrog.agent.platform.wait.WaitGroup;
import world.willfrog.agent.platform.wait.WaitGroupStore;
import world.willfrog.agent.platform.wait.WaitMember;
import world.willfrog.agentlangchain.execution.WaitMemberResultPayload;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ToolResultRecordedEventPublisherDisplayTest {

    private ToolResultRecordedEventPublisher publisher() {
        return new ToolResultRecordedEventPublisher(
                mock(WaitGroupStore.class), mock(AgentRunEventService.class), new ObjectMapper());
    }

    @Test
    void safeResult_allowsChineseDisplayFieldsAndScrubsCredential() {
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("source", "wait_member");
        input.put("tool_name", "executePython");
        input.put("tool_call_id", "call-1");
        input.put("tool_display_name", "Python 计算与绘图");
        input.put("display_summary", "执行 Python 计算完成（生成 2 份图表/数据文件，耗时 1.8s）");
        input.put("todo_id", "todo_1");

        Map<String, Object> safe = ToolResultRecordedEventPublisher.safeResult(input);

        assertEquals("Python 计算与绘图", safe.get("tool_display_name"));
        assertEquals("执行 Python 计算完成（生成 2 份图表/数据文件，耗时 1.8s）",
                safe.get("display_summary"));
        assertEquals("call-1", safe.get("tool_call_id"));

        Map<String, Object> withSecret = new LinkedHashMap<>(input);
        withSecret.put("display_summary", "已执行 Bearer test-secret-token-123456");
        Map<String, Object> scrubbed = ToolResultRecordedEventPublisher.safeResult(withSecret);
        assertFalse(String.valueOf(scrubbed.get("display_summary")).contains("test-secret-token"));
        assertTrue(String.valueOf(scrubbed.get("display_summary")).contains("***REDACTED***"));
    }

    @Test
    void attachDisplayFields_generatesChineseNameAndTemplatesForAsyncTool() {
        ToolResultRecordedEventPublisher publisher = publisher();
        Map<String, Object> payload = new LinkedHashMap<>();

        ToolDisplaySummaryResult result = ReflectionTestUtils.invokeMethod(
                publisher, "attachDisplayFields",
                payload, "executePython",
                "{\"ok\":true,\"data\":{\"files\":[{\"name\":\"a.png\"},{\"name\":\"b.csv\"}]}}",
                null, null, 1800L, true);

        assertNotNull(result);
        assertEquals("Python 计算与绘图", payload.get("tool_display_name"));
        assertEquals("执行 Python 计算完成（生成 2 份图表/数据文件，耗时 1.8s）",
                payload.get("display_summary"));
    }

    @Test
    void attachDisplayFields_generatesTimeoutTemplateForFailedAsyncTool() {
        ToolResultRecordedEventPublisher publisher = publisher();
        Map<String, Object> payload = new LinkedHashMap<>();

        ReflectionTestUtils.invokeMethod(
                publisher, "attachDisplayFields",
                payload, "executePython",
                "{\"ok\":false,\"error\":{\"code\":\"TIMEOUT\"}}",
                "TIMEOUT", "sandbox request timed out", 30000L, false);

        assertEquals("Python 计算与绘图", payload.get("tool_display_name"));
        assertEquals("外部接口超时，未获取到有效结果", payload.get("display_summary"));
    }

    private static WaitGroup group() {
        WaitGroup group = new WaitGroup();
        group.setId(10L);
        group.setRunId("run-async-display");
        group.setPlanGeneration(1);
        group.setNodeId("todo_1");
        group.setNodeAttempt(1);
        group.setSegmentSequence(1);
        group.setModelTurn(1);
        return group;
    }

    private static WaitMember member(String state, String resultRefJson, OffsetDateTime createdAt,
                                     OffsetDateTime finishedAt) {
        WaitMember member = new WaitMember();
        member.setId(100L);
        member.setGroupId(10L);
        member.setRunId("run-async-display");
        member.setMemberIdentity("member-1");
        member.setToolCallId("call-1");
        member.setToolName("executePython");
        member.setExternalOperationId("op-1");
        member.setState(state);
        member.setResultRefJson(resultRefJson);
        member.setCreatedAt(createdAt);
        member.setFinishedAt(finishedAt);
        return member;
    }

    @Test
    void publishMember_realWaitMemberPayloadUseMemberTimestampsAndUpdateTrace() {
        ObjectMapper mapper = new ObjectMapper();
        String output = "{\"ok\":true,\"tool\":\"executePython\",\"data\":{\"stdout\":\"saved chart.png\"},\"error\":null}";
        OffsetDateTime created = OffsetDateTime.parse("2026-12-14T10:00:00Z");
        OffsetDateTime finished = created.plusNanos(1_800_000_000L);
        WaitMember member = member("SUCCEEDED",
                WaitMemberResultPayload.encode(mapper, "executePython", "call-1", true, output, Map.of("taskId", "t1"), 100000),
                created, finished);
        WaitGroupStore store = mock(WaitGroupStore.class);
        when(store.findGroup(10L)).thenReturn(Optional.of(group()));
        when(store.findMemberByIdentity(10L, "member-1")).thenReturn(Optional.of(member));
        AgentRunEventService eventService = mock(AgentRunEventService.class);
        AgentRunObservabilityService observability = mock(AgentRunObservabilityService.class);
        ToolResultRecordedEventPublisher publisher =
                new ToolResultRecordedEventPublisher(store, eventService, mapper);
        ReflectionTestUtils.setField(publisher, "observabilityService", observability);

        publisher.publishMember("run-async-display", "user-1", 10L, "member-1");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> payloadCaptor = ArgumentCaptor.forClass(Map.class);
        verify(eventService).appendOnce(eq("run-async-display"), eq("user-1"), eq("TOOL_RESULT_RECORDED"),
                any(), payloadCaptor.capture());
        Map<String, Object> payload = payloadCaptor.getValue();
        assertEquals("Python 计算与绘图", payload.get("tool_display_name"));
        assertEquals("执行 Python 计算完成（生成 1 份图表/数据文件，耗时 1.8s）", payload.get("display_summary"));

        ArgumentCaptor<String> traceIdCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> summaryCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<AgentRunObservabilityService.AsyncToolTraceAttribution> attributionCaptor =
                ArgumentCaptor.forClass(AgentRunObservabilityService.AsyncToolTraceAttribution.class);
        verify(observability).upsertAsyncToolSummary(eq("run-async-display"), traceIdCaptor.capture(),
                eq("executePython"), eq(true), eq(1800L), eq("Python 计算与绘图"), summaryCaptor.capture(),
                attributionCaptor.capture());
        assertEquals(payload.get("tool_call_id"), traceIdCaptor.getValue());
        assertEquals(payload.get("display_summary"), summaryCaptor.getValue());
        AgentRunObservabilityService.AsyncToolTraceAttribution attribution = attributionCaptor.getValue();
        assertEquals("todo_1", attribution.todoId());
        assertEquals(1, attribution.planGeneration());
        assertEquals(1, attribution.nodeAttempt());
        assertEquals(1, attribution.segmentSequence());
        assertEquals(1, attribution.modelTurn());
    }

    @Test
    void publishMember_exitReasonTimeoutUsesTimeoutTemplate() {
        ObjectMapper mapper = new ObjectMapper();
        OffsetDateTime created = OffsetDateTime.parse("2026-12-14T10:00:00Z");
        WaitMember member = member("FAILED",
                WaitMemberResultPayload.encode(mapper, "executePython", "call-1", false,
                        "{\"ok\":false,\"data\":{},\"error\":{\"code\":\"PYTHON_EXECUTION_FAILED\"}}",
                        Map.of("errorCode", "PYTHON_EXECUTION_FAILED", "exit_reason", "TIMEOUT"), 100000),
                created, created.plusSeconds(30));
        WaitGroupStore store = mock(WaitGroupStore.class);
        when(store.findGroup(10L)).thenReturn(Optional.of(group()));
        when(store.findMemberByIdentity(10L, "member-1")).thenReturn(Optional.of(member));
        AgentRunEventService eventService = mock(AgentRunEventService.class);
        AgentRunObservabilityService observability = mock(AgentRunObservabilityService.class);
        ToolResultRecordedEventPublisher publisher =
                new ToolResultRecordedEventPublisher(store, eventService, mapper);
        ReflectionTestUtils.setField(publisher, "observabilityService", observability);

        publisher.publishMember("run-async-display", "user-1", 10L, "member-1");

        @SuppressWarnings("unchecked")
        ArgumentCaptor<Map<String, Object>> payloadCaptor = ArgumentCaptor.forClass(Map.class);
        verify(eventService).appendOnce(eq("run-async-display"), eq("user-1"), eq("TOOL_RESULT_RECORDED"),
                any(), payloadCaptor.capture());
        assertEquals("外部接口超时，未获取到有效结果", payloadCaptor.getValue().get("display_summary"));
        verify(observability).upsertAsyncToolSummary(eq("run-async-display"), any(), eq("executePython"),
                eq(false), eq(30000L), eq("Python 计算与绘图"), eq("外部接口超时，未获取到有效结果"), any());
    }
}
