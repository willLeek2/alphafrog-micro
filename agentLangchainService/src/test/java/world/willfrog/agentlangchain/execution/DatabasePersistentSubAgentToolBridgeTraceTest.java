package world.willfrog.agentlangchain.execution;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;
import world.willfrog.agent.platform.childrun.ChildRunInlineRequest;
import world.willfrog.agent.platform.childrun.ChildRunIntentStore;
import world.willfrog.agent.platform.childrun.ChildRunMemberIdentity;
import world.willfrog.agent.platform.childrun.ChildRunReservation;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.agent.platform.mapper.AgentRunMapper;
import world.willfrog.agent.platform.service.AgentPromptService;
import world.willfrog.agent.platform.service.AgentRunEventService;
import world.willfrog.agent.platform.service.AgentRunTraceDetailWriter;
import world.willfrog.agent.platform.wait.WaitGroupStore;
import world.willfrog.agent.platform.workitem.NodeWorkItemIdentity;

import java.nio.charset.StandardCharsets;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * spawnSubAgent 内联创建入口挂接运行轨迹长期留存的单元测试。
 *
 * <p>覆盖：模型给了调用编号直接用；未给编号用 stableInlineTraceId 生成稳定且同运行不重号的编号；
 * 重试同一调用编号不变；现有 ChildRunMemberIdentity.toolCallId、inlineChildRunId 与配对编号行为保持原样；
 * 写入服务异常不影响派发结果。</p>
 */
class DatabasePersistentSubAgentToolBridgeTraceTest {

    private static final String RUN_ID = "run-parent";
    private static final String SPAWN = "spawnSubAgent";
    private static final String ARGS = "{\"goal\":\"检查资料\",\"context\":\"只读\"}";
    private static final NodeWorkItemIdentity SEGMENT =
            new NodeWorkItemIdentity(RUN_ID, 3, "todo-1", 1, 0);

    private final AgentRunMapper runs = mock(AgentRunMapper.class);
    private final ChildRunIntentStore children = mock(ChildRunIntentStore.class);
    private final WaitGroupStore waits = mock(WaitGroupStore.class);
    private final AgentPromptService prompts = mock(AgentPromptService.class);
    private final AgentRunEventService events = mock(AgentRunEventService.class);
    private final ObjectMapper json = new ObjectMapper();

    private AgentRunTraceDetailWriter writer;
    private DatabasePersistentSubAgentToolBridge bridge;

    @BeforeEach
    void setUp() {
        writer = mock(AgentRunTraceDetailWriter.class);
        bridge = new DatabasePersistentSubAgentToolBridge(runs, children, waits, prompts, events, json,
                inlineTransactions(), 30_000L, 5_000L);
        ReflectionTestUtils.setField(bridge, "runTraceDetailWriter", writer);
        when(prompts.subAgentEnabled()).thenReturn(true);
        when(prompts.maxSubAgentCount()).thenReturn(3);
        when(prompts.maxSubAgentSteps()).thenReturn(5);
        when(prompts.selectSubAgentModelName(any(), any())).thenReturn("child-model");
        when(prompts.subAgentEndpointName()).thenReturn("child-endpoint");
        AgentRun parent = new AgentRun();
        parent.setId(RUN_ID);
        parent.setRunControlVersion(0L);
        parent.setSchedulerVersion("DUAL_POOL_V2");
        parent.setExt("{\"model_name\":\"parent-model\",\"endpoint_name\":\"parent-endpoint\"}");
        when(runs.findById(RUN_ID)).thenReturn(parent);
        when(children.rootRunIdOf(RUN_ID)).thenReturn(Optional.of(RUN_ID));
        when(children.reserveInlineIntent(any(), eq(3))).thenReturn(new ChildRunReservation(
                ChildRunReservation.Outcome.REPLAYED, 11L, "child-run-1",
                "child-run:child-run-1", null));
        when(runs.findById("child-run-1")).thenReturn(childRun("child-run-1"));
    }

    private static PlatformTransactionManager inlineTransactions() {
        return new PlatformTransactionManager() {
            @Override
            public TransactionStatus getTransaction(TransactionDefinition definition) {
                return new SimpleTransactionStatus();
            }

            @Override
            public void commit(TransactionStatus status) {
            }

            @Override
            public void rollback(TransactionStatus status) {
            }
        };
    }

    private static AgentRun childRun(String id) {
        AgentRun child = new AgentRun();
        child.setId(id);
        child.setExt("{\"parent_run_id\":\"run-parent\",\"root_run_id\":\"run-parent\",\"child_run\":true}");
        return child;
    }

    private static NodeToolDispatcher.InlineDispatchRequest request(
            String toolCallId, int modelTurn, int callIndex) {
        return new NodeToolDispatcher.InlineDispatchRequest(RUN_ID, SEGMENT, modelTurn, callIndex,
                toolCallId, SPAWN, ARGS);
    }

    private static String expectedChildRunId(String rawToolCallId, int callIndex, int modelTurn) {
        String callId = rawToolCallId == null || rawToolCallId.isBlank() ? "#" + callIndex : rawToolCallId;
        String source = "child-run:" + RUN_ID + "|" + SEGMENT.describe() + "|turn=" + modelTurn + "|" + callId;
        return UUID.nameUUIDFromBytes(source.getBytes(StandardCharsets.UTF_8)).toString();
    }

    @Test
    void inlineSpawnWithModelCallIdWritesParamsAndAcceptedOutputUsingGivenId() throws Exception {
        OffsetDateTime before = OffsetDateTime.now(ZoneOffset.UTC);
        NodeToolDispatcher.DispatchOutcome outcome = bridge.dispatchInlineSpawn(
                request("call-a", 1, 0));
        OffsetDateTime after = OffsetDateTime.now(ZoneOffset.UTC);

        assertTrue(outcome instanceof NodeToolDispatcher.DispatchOutcome.Completed);
        String accepted = ((NodeToolDispatcher.DispatchOutcome.Completed) outcome).output();
        assertTrue(accepted.contains("child-run-1"));

        ArgumentCaptor<OffsetDateTime> occurredCaptor = ArgumentCaptor.forClass(OffsetDateTime.class);
        ArgumentCaptor<String> paramsCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> outputCaptor = ArgumentCaptor.forClass(String.class);
        verify(writer).writeToolCallText(eq(RUN_ID), eq("call-a"), occurredCaptor.capture(),
                paramsCaptor.capture(), outputCaptor.capture());
        assertEquals(ARGS, paramsCaptor.getValue(), "TOOL_PARAMS 为调用参数 JSON");
        assertEquals(accepted, outputCaptor.getValue(), "TOOL_OUTPUT 为子运行受理结果 JSON");
        assertFalse(occurredCaptor.getValue().isBefore(before));
        assertFalse(occurredCaptor.getValue().isAfter(after));

        ArgumentCaptor<ChildRunInlineRequest> inlineCaptor = ArgumentCaptor.forClass(ChildRunInlineRequest.class);
        verify(children).reserveInlineIntent(inlineCaptor.capture(), eq(3));
        ChildRunInlineRequest inline = inlineCaptor.getValue();
        assertEquals("call-a", inline.toolCallId(), "模型给出的编号保持原样用于现有子运行配对");
        assertEquals(expectedChildRunId("call-a", 0, 1), inline.childRunId(),
                "inlineChildRunId 计算方式保持原样");
        ChildRunMemberIdentity binding = new ChildRunMemberIdentity(
                SEGMENT.planGeneration(), SEGMENT.nodeId(), SEGMENT.nodeAttempt(),
                SEGMENT.segmentSequence(), 1, 0, inline.toolCallId());
        assertEquals("call-a", binding.toolCallId());
        verifyNoInteractions(events);
    }

    @Test
    void inlineSpawnWithoutModelCallIdUsesStableIdWhileKeepingExistingPairingId() throws Exception {
        NodeToolDispatcher.DispatchOutcome outcome = bridge.dispatchInlineSpawn(
                request(null, 1, 2));

        assertTrue(outcome instanceof NodeToolDispatcher.DispatchOutcome.Completed);
        String accepted = ((NodeToolDispatcher.DispatchOutcome.Completed) outcome).output();
        String expectedStableId = AgentRunTraceDetailWriter.stableInlineTraceId(
                SEGMENT, 1, 2, SPAWN);
        assertNotEquals("inlinecall-2", expectedStableId, "长期明细编号不能复用可能跨回合重号的配对编号");

        ArgumentCaptor<String> paramsCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> outputCaptor = ArgumentCaptor.forClass(String.class);
        verify(writer).writeToolCallText(eq(RUN_ID), eq(expectedStableId), any(OffsetDateTime.class),
                paramsCaptor.capture(), outputCaptor.capture());
        assertEquals(ARGS, paramsCaptor.getValue());
        assertEquals(accepted, outputCaptor.getValue());

        ArgumentCaptor<ChildRunInlineRequest> inlineCaptor = ArgumentCaptor.forClass(ChildRunInlineRequest.class);
        verify(children).reserveInlineIntent(inlineCaptor.capture(), eq(3));
        ChildRunInlineRequest inline = inlineCaptor.getValue();
        assertEquals("inlinecall-2", inline.toolCallId(),
                "现有配对编号与 ChildRunMemberIdentity.toolCallId 保持 inlinecall-<序号> 不变");
        assertEquals(expectedChildRunId(null, 2, 1), inline.childRunId(),
                "inlineChildRunId 仍按本次回复内序号计算，不受长期明细稳定编号影响");
    }

    @Test
    void inlineSpawnsInSameRunDoNotShareStableIdAndRetryKeepsSameId() throws Exception {
        bridge.dispatchInlineSpawn(request(null, 1, 0));
        bridge.dispatchInlineSpawn(request(null, 1, 1));
        bridge.dispatchInlineSpawn(request(null, 1, 0));

        ArgumentCaptor<String> traceIds = ArgumentCaptor.forClass(String.class);
        verify(writer, org.mockito.Mockito.times(3)).writeToolCallText(eq(RUN_ID), traceIds.capture(),
                any(OffsetDateTime.class), any(), any());
        List<String> ids = traceIds.getAllValues();
        assertEquals(3, ids.size());
        assertNotEquals(ids.get(0), ids.get(1), "同一运行内不同调用不重号");
        assertEquals(ids.get(0), ids.get(2), "同一次逻辑调用重试时稳定编号不变");
        assertEquals(AgentRunTraceDetailWriter.stableInlineTraceId(SEGMENT, 1, 0, SPAWN), ids.get(0));
        assertEquals(AgentRunTraceDetailWriter.stableInlineTraceId(SEGMENT, 1, 1, SPAWN), ids.get(1));
    }

    @Test
    void syntheticWaitcallIdFromNodeExecutorUsesStableTraceIdButKeepsExistingBinding() throws Exception {
        // 节点执行器 inlineCallId 在模型未给编号时传入 waitcall-<序号>，跨回合可能重号。
        bridge.dispatchInlineSpawn(request("waitcall-2", 2, 2));
        bridge.dispatchInlineSpawn(request("waitcall-2", 3, 2));

        ArgumentCaptor<String> traceIds = ArgumentCaptor.forClass(String.class);
        verify(writer, org.mockito.Mockito.times(2)).writeToolCallText(eq(RUN_ID), traceIds.capture(),
                any(OffsetDateTime.class), any(), any());
        assertEquals(AgentRunTraceDetailWriter.stableInlineTraceId(SEGMENT, 2, 2, SPAWN),
                traceIds.getAllValues().get(0), "合成 waitcall 编号不能直接作为长期明细 trace_id");
        assertEquals(AgentRunTraceDetailWriter.stableInlineTraceId(SEGMENT, 3, 2, SPAWN),
                traceIds.getAllValues().get(1), "不同模型回合的同序号合成编号不能重号");

        ArgumentCaptor<ChildRunInlineRequest> inlineCaptor = ArgumentCaptor.forClass(ChildRunInlineRequest.class);
        verify(children, org.mockito.Mockito.times(2)).reserveInlineIntent(inlineCaptor.capture(), eq(3));
        assertEquals("waitcall-2", inlineCaptor.getAllValues().get(0).toolCallId(),
                "现有 ChildRunMemberIdentity 使用的合成调用编号保持原样，不被稳定编号替换");
        assertEquals(expectedChildRunId("waitcall-2", 2, 2),
                inlineCaptor.getAllValues().get(0).childRunId(),
                "现有 inlineChildRunId 计算方式保持原样");
    }

    @Test
    void writerThrowableDoesNotChangeInlineSpawnOutcome() throws Exception {
        doThrow(new IllegalStateException("writer boom"))
                .when(writer).writeToolCallText(any(), any(), any(), any(), any());

        NodeToolDispatcher.DispatchOutcome outcome = bridge.dispatchInlineSpawn(
                request("call-a", 1, 0));

        assertTrue(outcome instanceof NodeToolDispatcher.DispatchOutcome.Completed);
        assertTrue(((NodeToolDispatcher.DispatchOutcome.Completed) outcome).output().contains("child-run-1"));
        verify(children).reserveInlineIntent(any(), eq(3));
        verifyNoInteractions(events);
    }
}
