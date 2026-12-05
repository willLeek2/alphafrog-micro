package world.willfrog.agentlangchain.execution;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.SimpleTransactionStatus;
import world.willfrog.agent.platform.childrun.ChildRunInlineRequest;
import world.willfrog.agent.platform.childrun.ChildRunIntentStore;
import world.willfrog.agent.platform.childrun.ChildRunIntentView;
import world.willfrog.agent.platform.childrun.ChildRunReservation;
import world.willfrog.agent.platform.childrun.ChildRunReserveRequest;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.agent.platform.mapper.AgentRunMapper;
import world.willfrog.agent.platform.service.AgentPromptService;
import world.willfrog.agent.platform.service.AgentRunEventService;
import world.willfrog.agent.platform.wait.WaitGroupStore;
import world.willfrog.agent.platform.wait.WaitMember;
import world.willfrog.agent.platform.wait.WaitMemberState;
import world.willfrog.agent.platform.workitem.NodeWorkItemIdentity;
import world.willfrog.agent.platform.workitem.NodeWorkItemVersions;

import java.time.OffsetDateTime;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class DatabasePersistentSubAgentToolBridgeTest {
    private final AgentRunMapper runs = mock(AgentRunMapper.class);
    private final ChildRunIntentStore children = mock(ChildRunIntentStore.class);
    private final WaitGroupStore waits = mock(WaitGroupStore.class);
    private final AgentPromptService prompts = mock(AgentPromptService.class);
    private final ObjectMapper json = new ObjectMapper();
    private DatabasePersistentSubAgentToolBridge bridge;

    @BeforeEach
    void setUp() {
        bridge = new DatabasePersistentSubAgentToolBridge(runs, children, waits, prompts, json,
                30_000L, 5_000L);
        when(prompts.subAgentEnabled()).thenReturn(true);
        when(prompts.maxSubAgentCount()).thenReturn(3);
        when(prompts.maxSubAgentSteps()).thenReturn(5);
        AgentRun parent = new AgentRun();
        parent.setId("run-parent");
        parent.setSchedulerVersion("DUAL_POOL_V2");
        parent.setExt("{\"model_name\":\"parent-model\",\"endpoint_name\":\"parent-endpoint\"}");
        when(runs.findById("run-parent")).thenReturn(parent);
        when(children.rootRunIdOf("run-parent")).thenReturn(Optional.of("run-parent"));
    }

    @Test
    void spawnReservesChildAndMarksMemberRunnableWithFrozenIdentity() throws Exception {
        PersistentSubAgentToolBridge.ReservationRequest request = request("spawnSubAgent",
                "{\"goal\":\"检查资料\",\"context\":\"只读\"}");
        pendingMember(request, "spawnSubAgent");
        when(prompts.selectSubAgentModelName("检查资料", "只读")).thenReturn("child-model");
        when(prompts.subAgentEndpointName()).thenReturn("child-endpoint");
        when(children.reserveIntent(any(), eq(3))).thenReturn(new ChildRunReservation(
                ChildRunReservation.Outcome.CREATED, 11L, "child-1", "child-operation-1", 12L));
        when(waits.markMemberDispatched(eq(42L), eq("call-1"), eq("member-operation-1"),
                any(), any(), eq(1L))).thenReturn(true);

        assertThat(bridge.reserveSpawn(request)).isEqualTo(
                PersistentSubAgentToolBridge.ReservationOutcome.RESERVED);

        ArgumentCaptor<ChildRunReserveRequest> intent = ArgumentCaptor.forClass(ChildRunReserveRequest.class);
        verify(children).reserveIntent(intent.capture(), eq(3));
        assertThat(intent.getValue().goal()).isEqualTo("检查资料");
        assertThat(intent.getValue().context()).isEqualTo("只读");
        assertThat(intent.getValue().childModelName()).isEqualTo("child-model");
        assertThat(intent.getValue().childEndpointName()).isEqualTo("child-endpoint");
        assertThat(intent.getValue().childMaxSteps()).isEqualTo(5);
        assertThat(intent.getValue().parentConfigSnapshotDigest()).startsWith("sha256:");
        ArgumentCaptor<String> proof = ArgumentCaptor.forClass(String.class);
        verify(waits).markMemberDispatched(eq(42L), eq("call-1"), eq("member-operation-1"),
                proof.capture(), any(), eq(1L));
        JsonNode saved = json.readTree(proof.getValue());
        assertThat(saved.path("schemaVersion").asText()).isEqualTo("sub_agent_wait_v1");
        assertThat(saved.path("childRunId").asText()).isEqualTo("child-1");
        assertThat(saved.path("contextVersion").asLong()).isEqualTo(0L);
    }

    @Test
    void waitKeepsRequestedOrderAndOneAbsoluteDeadline() throws Exception {
        PersistentSubAgentToolBridge.ReservationRequest request = request("waitForSubAgent",
                "{\"subAgentIds\":[\"child-2\",\"child-1\",\"child-2\"],\"timeoutMillis\":2500}");
        pendingMember(request, "waitForSubAgent");
        when(runs.findById("child-1")).thenReturn(childRun("child-1"));
        when(runs.findById("child-2")).thenReturn(childRun("child-2"));
        when(waits.markMemberDispatched(eq(42L), eq("call-1"), eq("member-operation-1"),
                any(), any(), eq(1L))).thenReturn(true);
        OffsetDateTime before = OffsetDateTime.now();

        assertThat(bridge.reserveWait(request)).isEqualTo(
                PersistentSubAgentToolBridge.ReservationOutcome.RESERVED);

        ArgumentCaptor<String> proof = ArgumentCaptor.forClass(String.class);
        verify(waits).markMemberDispatched(eq(42L), eq("call-1"), eq("member-operation-1"),
                proof.capture(), any(), eq(1L));
        JsonNode saved = json.readTree(proof.getValue());
        assertThat(saved.path("requestedChildRunIds").size()).isEqualTo(2);
        assertThat(saved.path("requestedChildRunIds").get(0).asText()).isEqualTo("child-2");
        assertThat(saved.path("requestedChildRunIds").get(1).asText()).isEqualTo("child-1");
        OffsetDateTime deadline = OffsetDateTime.parse(saved.path("deadlineAt").asText());
        assertThat(deadline).isAfterOrEqualTo(before.plusNanos(2_500_000_000L));
        assertThat(deadline).isBeforeOrEqualTo(OffsetDateTime.now().plusNanos(2_500_000_000L));
        assertThat(saved.path("contextVersion").asLong()).isEqualTo(0L);
    }

    @Test
    void invalidGoalDoesNotCreateAnIntentOrRunnableMember() {
        PersistentSubAgentToolBridge.ReservationRequest request = request("spawnSubAgent",
                "{\"goal\":\"  \"}");
        pendingMember(request, "spawnSubAgent");

        assertThat(bridge.reserveSpawn(request)).isEqualTo(
                PersistentSubAgentToolBridge.ReservationOutcome.INVALID_REQUEST);

        verify(children, never()).reserveIntent(any(), anyInt());
        verify(waits, never()).markMemberDispatched(anyLong(), any(), any(), any(), any(), anyLong());
    }

    @Test
    void inlineSpawnUsesTheLedgerChildRunIdOnReplayAndDoesNotCreateAgain() {
        AgentRunEventService events = mock(AgentRunEventService.class);
        DatabasePersistentSubAgentToolBridge replaying = inlineBridge(events);
        when(prompts.selectSubAgentModelName(any(), any())).thenReturn("child-model");
        when(prompts.subAgentEndpointName()).thenReturn("child-endpoint");
        when(children.reserveInlineIntent(any(), eq(3))).thenReturn(new ChildRunReservation(
                ChildRunReservation.Outcome.REPLAYED, 11L, "child-from-ledger",
                "child-run:child-from-ledger", null));
        when(runs.findById("child-from-ledger")).thenReturn(childRun("child-from-ledger"));

        NodeToolDispatcher.DispatchOutcome outcome =
                replaying.dispatchInlineSpawn(inlineSpawnRequest());

        assertThat(outcome).isInstanceOfSatisfying(
                NodeToolDispatcher.DispatchOutcome.Completed.class,
                completed -> assertThat(completed.output()).contains("child-from-ledger"));
        ArgumentCaptor<ChildRunInlineRequest> inline =
                ArgumentCaptor.forClass(ChildRunInlineRequest.class);
        verify(children).reserveInlineIntent(inline.capture(), eq(3));
        assertThat(inline.getValue().modelTurn()).isEqualTo(1);
        assertThat(inline.getValue().segmentSequence()).isEqualTo(0);
        verifyNoInteractions(events);
    }

    @Test
    void inlineSpawnReportsTheConfiguredLimitWithoutCreating() {
        AgentRunEventService events = mock(AgentRunEventService.class);
        DatabasePersistentSubAgentToolBridge replaying = inlineBridge(events);
        when(prompts.selectSubAgentModelName(any(), any())).thenReturn("child-model");
        when(prompts.subAgentEndpointName()).thenReturn("child-endpoint");
        when(children.reserveInlineIntent(any(), eq(3)))
                .thenReturn(ChildRunReservation.limitExceeded());

        NodeToolDispatcher.DispatchOutcome outcome =
                replaying.dispatchInlineSpawn(inlineSpawnRequest());

        assertThat(outcome).isInstanceOfSatisfying(
                NodeToolDispatcher.DispatchOutcome.Failed.class,
                failed -> assertThat(failed.reason()).isEqualTo("sub_agent_limit_exceeded"));
        verifyNoInteractions(events);
    }

    private DatabasePersistentSubAgentToolBridge inlineBridge(AgentRunEventService events) {
        return new DatabasePersistentSubAgentToolBridge(runs, children, waits, prompts, events, json,
                inlineTransactions(), 30_000L, 5_000L);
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

    private static NodeToolDispatcher.InlineDispatchRequest inlineSpawnRequest() {
        return new NodeToolDispatcher.InlineDispatchRequest("run-parent",
                new NodeWorkItemIdentity("run-parent", 3, "todo-1", 1, 0), 1, 0, "call-a",
                "spawnSubAgent", "{\"goal\":\"检查资料\",\"context\":\"只读\"}");
    }

    private void pendingMember(PersistentSubAgentToolBridge.ReservationRequest request, String tool) {
        WaitMember member = new WaitMember();
        member.setRunId(request.parentRunId());
        member.setGroupId(request.groupId());
        member.setMemberIdentity(request.memberIdentity());
        member.setToolCallId(request.toolCallId());
        member.setToolName(tool);
        member.setExternalOperationId(request.operationId());
        member.setState(WaitMemberState.PENDING.name());
        when(waits.findMemberByIdentity(request.groupId(), request.memberIdentity()))
                .thenReturn(Optional.of(member));
    }

    private static PersistentSubAgentToolBridge.ReservationRequest request(String tool, String arguments) {
        return new PersistentSubAgentToolBridge.ReservationRequest(
                "run-parent", new NodeWorkItemIdentity("run-parent", 3, "todo-1", 1, 0),
                new NodeWorkItemVersions(0L, 1L, 1), 42L, 0,
                "call-1", "call-1", "member-operation-1", arguments);
    }

    private static AgentRun childRun(String id) {
        AgentRun child = new AgentRun();
        child.setId(id);
        child.setExt("{\"parent_run_id\":\"run-parent\",\"root_run_id\":\"run-parent\",\"child_run\":true}");
        return child;
    }

    private static ChildRunIntentView child(String id) {
        return new ChildRunIntentView(1L, "run-parent", "run-parent", id, "child-op", 41L,
                "spawn-member", "spawn-call", 3, 1, 1L, "ACCEPTED", "RECEIVED",
                "RUNNING", OffsetDateTime.now(), null, null, null);
    }
}
