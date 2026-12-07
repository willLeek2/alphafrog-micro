package world.willfrog.agentlangchain.tooljob;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import world.willfrog.agent.platform.dataanalysis.SessionQueryAdmissionException;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.agent.platform.mapper.AgentRunMapper;
import world.willfrog.agent.platform.mapper.WaitGroupMapper;
import world.willfrog.agent.platform.model.AgentRunStatus;
import world.willfrog.agent.platform.wait.WaitMemberDispatchProof;
import world.willfrog.agent.platform.workitem.NodeWorkItemIdentity;
import world.willfrog.agent.platform.workitem.NodeWorkItemVersions;
import world.willfrog.agentlangchain.control.dualpool.DualPoolToolJobExecutionContext;

import java.time.Instant;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 任务表派发事实实现的边界测试。
 *
 * <p>第七步把原来写在运行表锚点上的派发事实换成了任务行。这里锁住三件事：executeQuery
 * 的会话锁与成员证明必须在同一个方法里按顺序完成；同一用户已有查询在途时必须在真正写库前拒绝；
 * 原样重放续占只允许续自己那一行。旧实现的行为已随锚点删除，本测试补上它留下的覆盖空缺。</p>
 */
class MybatisToolJobDispatchStoreTest {

    private static final String RUN_ID = "run-1";
    private static final String USER_ID = "user-1";
    private static final long GROUP_ID = 7L;
    private static final String MEMBER_IDENTITY = "member-1";
    private static final String TOOL_NAME = "executeQuery";
    private static final String OPERATION_ID = "op-1";
    private static final int STALE_SECONDS = 600;

    private final AgentRunMapper agentRunMapper = mock(AgentRunMapper.class);
    private final WaitGroupMapper waitGroupMapper = mock(WaitGroupMapper.class);
    private final ToolJobConfig config = new ToolJobConfig();
    private final ObjectMapper objectMapper = new ObjectMapper().registerModule(new JavaTimeModule());
    private final MybatisToolJobDispatchStore store = new MybatisToolJobDispatchStore(
            agentRunMapper, waitGroupMapper, config, objectMapper, STALE_SECONDS);

    @Test
    void prepareLocksSessionMemberContextAndWritesProofInOrder() {
        when(agentRunMapper.findById(RUN_ID)).thenReturn(run(AgentRunStatus.EXECUTING, USER_ID));
        when(waitGroupMapper.countInFlightExecuteQueryByUser(USER_ID, TOOL_NAME, OPERATION_ID, STALE_SECONDS))
                .thenReturn(0);
        when(waitGroupMapper.lockPreparingSqlMemberContext(RUN_ID, GROUP_ID, MEMBER_IDENTITY))
                .thenReturn("RESULT_COMMITTED");
        when(waitGroupMapper.countPreparingSqlMemberOwner(
                eq(RUN_ID), eq(GROUP_ID), eq(MEMBER_IDENTITY), eq(OPERATION_ID), anyString()))
                .thenReturn(1);
        when(waitGroupMapper.recordMemberPreparing(
                eq(GROUP_ID), eq(MEMBER_IDENTITY), eq(OPERATION_ID), anyString()))
                .thenReturn(1);

        assertTrue(store.prepareExecuteQueryMember(RUN_ID, GROUP_ID, MEMBER_IDENTITY, TOOL_NAME, preparingProof()));

        var order = inOrder(agentRunMapper, waitGroupMapper);
        order.verify(agentRunMapper).lockExecuteQuerySession(USER_ID);
        order.verify(waitGroupMapper).countInFlightExecuteQueryByUser(USER_ID, TOOL_NAME, OPERATION_ID, STALE_SECONDS);
        order.verify(waitGroupMapper).lockPreparingSqlMemberContext(RUN_ID, GROUP_ID, MEMBER_IDENTITY);
        order.verify(waitGroupMapper).countPreparingSqlMemberOwner(
                eq(RUN_ID), eq(GROUP_ID), eq(MEMBER_IDENTITY), eq(OPERATION_ID), anyString());
        order.verify(waitGroupMapper).recordMemberPreparing(
                eq(GROUP_ID), eq(MEMBER_IDENTITY), eq(OPERATION_ID), anyString());
    }

    @Test
    void prepareRejectsWhenAnotherQueryIsStillInFlight() {
        when(agentRunMapper.findById(RUN_ID)).thenReturn(run(AgentRunStatus.EXECUTING, USER_ID));
        when(waitGroupMapper.countInFlightExecuteQueryByUser(USER_ID, TOOL_NAME, OPERATION_ID, STALE_SECONDS))
                .thenReturn(1);

        SessionQueryAdmissionException exception = assertThrows(SessionQueryAdmissionException.class,
                () -> store.prepareExecuteQueryMember(RUN_ID, GROUP_ID, MEMBER_IDENTITY, TOOL_NAME, preparingProof()));

        assertEquals("SESSION_QUERY_IN_PROGRESS", exception.code());
        assertTrue(exception.retryable());
        verify(waitGroupMapper, never())
                .lockPreparingSqlMemberContext(RUN_ID, GROUP_ID, MEMBER_IDENTITY);
        verify(waitGroupMapper, never())
                .recordMemberPreparing(eq(GROUP_ID), eq(MEMBER_IDENTITY), eq(OPERATION_ID), anyString());
    }

    @Test
    void prepareRejectsRunWithoutUserIdBeforeTakingAnyLock() {
        when(agentRunMapper.findById(RUN_ID)).thenReturn(run(AgentRunStatus.EXECUTING, null));

        SessionQueryAdmissionException exception = assertThrows(SessionQueryAdmissionException.class,
                () -> store.prepareExecuteQueryMember(RUN_ID, GROUP_ID, MEMBER_IDENTITY, TOOL_NAME, preparingProof()));

        assertEquals("SESSION_USER_ID_MISSING", exception.code());
        assertFalse(exception.retryable());
        verify(agentRunMapper, never()).lockExecuteQuerySession(anyString());
        verifyNoInteractions(waitGroupMapper);
    }

    @Test
    void prepareRefusesRunThatIsNoLongerExecuting() {
        when(agentRunMapper.findById(RUN_ID)).thenReturn(run(AgentRunStatus.COMPLETED, USER_ID));

        assertFalse(store.prepareExecuteQueryMember(RUN_ID, GROUP_ID, MEMBER_IDENTITY, TOOL_NAME, preparingProof()));

        verify(agentRunMapper, never()).lockExecuteQuerySession(anyString());
        verifyNoInteractions(waitGroupMapper);
    }

    @Test
    void prepareDoesNothingWhenProofAlreadyCarriesTaskOrWorkspaceRefusal() {
        WaitMemberDispatchProof attached = new WaitMemberDispatchProof(
                WaitMemberDispatchProof.REPLAYABLE_SCHEMA_VERSION, OPERATION_ID, "task-1", "fp-1",
                "{}", "{}", "{}", Instant.now().toString(), "{\"code\":\"print(1)\"}");
        WaitMemberDispatchProof refused = new WaitMemberDispatchProof(
                WaitMemberDispatchProof.REPLAYABLE_SCHEMA_VERSION, OPERATION_ID, null, "fp-1",
                "{}", "{}", "{}", Instant.now().toString(), "{\"code\":\"print(1)\"}", "WORKSPACE_DIRTY");

        assertFalse(store.prepareExecuteQueryMember(RUN_ID, GROUP_ID, MEMBER_IDENTITY, TOOL_NAME, attached));
        assertFalse(store.prepareExecuteQueryMember(RUN_ID, GROUP_ID, MEMBER_IDENTITY, TOOL_NAME, refused));

        verifyNoInteractions(agentRunMapper, waitGroupMapper);
    }

    @Test
    void prepareStopsWhenMemberContextCannotBeLocked() {
        when(agentRunMapper.findById(RUN_ID)).thenReturn(run(AgentRunStatus.EXECUTING, USER_ID));
        when(waitGroupMapper.countInFlightExecuteQueryByUser(USER_ID, TOOL_NAME, OPERATION_ID, STALE_SECONDS))
                .thenReturn(0);
        when(waitGroupMapper.lockPreparingSqlMemberContext(RUN_ID, GROUP_ID, MEMBER_IDENTITY))
                .thenReturn(null);

        assertFalse(store.prepareExecuteQueryMember(RUN_ID, GROUP_ID, MEMBER_IDENTITY, TOOL_NAME, preparingProof()));

        verify(waitGroupMapper, never()).countPreparingSqlMemberOwner(
                eq(RUN_ID), eq(GROUP_ID), eq(MEMBER_IDENTITY), eq(OPERATION_ID), anyString());
        verify(waitGroupMapper, never())
                .recordMemberPreparing(eq(GROUP_ID), eq(MEMBER_IDENTITY), eq(OPERATION_ID), anyString());
    }

    @ParameterizedTest
    @ValueSource(ints = {0, 2})
    void prepareRequiresExactlyOneUnfinishedPreparingOwner(int ownerRows) {
        when(agentRunMapper.findById(RUN_ID)).thenReturn(run(AgentRunStatus.EXECUTING, USER_ID));
        when(waitGroupMapper.countInFlightExecuteQueryByUser(USER_ID, TOOL_NAME, OPERATION_ID, STALE_SECONDS))
                .thenReturn(0);
        when(waitGroupMapper.lockPreparingSqlMemberContext(RUN_ID, GROUP_ID, MEMBER_IDENTITY))
                .thenReturn("RESULT_COMMITTED");
        when(waitGroupMapper.countPreparingSqlMemberOwner(
                eq(RUN_ID), eq(GROUP_ID), eq(MEMBER_IDENTITY), eq(OPERATION_ID), anyString()))
                .thenReturn(ownerRows);

        assertFalse(store.prepareExecuteQueryMember(RUN_ID, GROUP_ID, MEMBER_IDENTITY, TOOL_NAME, preparingProof()));

        verify(waitGroupMapper, never())
                .recordMemberPreparing(eq(GROUP_ID), eq(MEMBER_IDENTITY), eq(OPERATION_ID), anyString());
    }

    @Test
    void prepareReportsFailureWhenMemberRowWasNotWritten() {
        when(agentRunMapper.findById(RUN_ID)).thenReturn(run(AgentRunStatus.EXECUTING, USER_ID));
        when(waitGroupMapper.countInFlightExecuteQueryByUser(USER_ID, TOOL_NAME, OPERATION_ID, STALE_SECONDS))
                .thenReturn(0);
        when(waitGroupMapper.lockPreparingSqlMemberContext(RUN_ID, GROUP_ID, MEMBER_IDENTITY))
                .thenReturn("RESULT_COMMITTED");
        when(waitGroupMapper.countPreparingSqlMemberOwner(
                eq(RUN_ID), eq(GROUP_ID), eq(MEMBER_IDENTITY), eq(OPERATION_ID), anyString()))
                .thenReturn(1);
        when(waitGroupMapper.recordMemberPreparing(
                eq(GROUP_ID), eq(MEMBER_IDENTITY), eq(OPERATION_ID), anyString()))
                .thenReturn(0);

        assertFalse(store.prepareExecuteQueryMember(RUN_ID, GROUP_ID, MEMBER_IDENTITY, TOOL_NAME, preparingProof()));
    }

    @Test
    void renewReclaimsOnlyAfterSessionIsLockedAndConfirmedFree() {
        when(agentRunMapper.findById(RUN_ID)).thenReturn(run(AgentRunStatus.EXECUTING, USER_ID));
        when(waitGroupMapper.countInFlightExecuteQueryByUser(USER_ID, TOOL_NAME, OPERATION_ID, STALE_SECONDS))
                .thenReturn(0);
        when(waitGroupMapper.renewExecuteQueryReplayClaim(RUN_ID, GROUP_ID, MEMBER_IDENTITY, TOOL_NAME,
                OPERATION_ID, "fp-1", "{\"code\":\"print(1)\"}", 3L, 5L)).thenReturn(1);

        assertTrue(store.renewExecuteQueryReplayClaim(RUN_ID, GROUP_ID, MEMBER_IDENTITY, TOOL_NAME,
                OPERATION_ID, "fp-1", "{\"code\":\"print(1)\"}", 3L, 5L));

        var order = inOrder(agentRunMapper, waitGroupMapper);
        order.verify(agentRunMapper).lockExecuteQuerySession(USER_ID);
        order.verify(waitGroupMapper).countInFlightExecuteQueryByUser(USER_ID, TOOL_NAME, OPERATION_ID, STALE_SECONDS);
        order.verify(waitGroupMapper).renewExecuteQueryReplayClaim(RUN_ID, GROUP_ID, MEMBER_IDENTITY, TOOL_NAME,
                OPERATION_ID, "fp-1", "{\"code\":\"print(1)\"}", 3L, 5L);
    }

    @Test
    void renewRejectsWhenAnotherQueryIsStillInFlight() {
        when(agentRunMapper.findById(RUN_ID)).thenReturn(run(AgentRunStatus.EXECUTING, USER_ID));
        when(waitGroupMapper.countInFlightExecuteQueryByUser(USER_ID, TOOL_NAME, OPERATION_ID, STALE_SECONDS))
                .thenReturn(1);

        SessionQueryAdmissionException exception = assertThrows(SessionQueryAdmissionException.class,
                () -> store.renewExecuteQueryReplayClaim(RUN_ID, GROUP_ID, MEMBER_IDENTITY, TOOL_NAME,
                        OPERATION_ID, "fp-1", "{\"code\":\"print(1)\"}", 3L, 5L));

        assertEquals("SESSION_QUERY_IN_PROGRESS", exception.code());
        verify(waitGroupMapper, never()).renewExecuteQueryReplayClaim(RUN_ID, GROUP_ID, MEMBER_IDENTITY, TOOL_NAME,
                OPERATION_ID, "fp-1", "{\"code\":\"print(1)\"}", 3L, 5L);
    }

    @Test
    void renewRefusesUnknownRunWithoutTakingTheSessionLock() {
        when(agentRunMapper.findById(RUN_ID)).thenReturn(null);

        assertFalse(store.renewExecuteQueryReplayClaim(RUN_ID, GROUP_ID, MEMBER_IDENTITY, TOOL_NAME,
                OPERATION_ID, "fp-1", "{\"code\":\"print(1)\"}", 3L, 5L));

        verify(agentRunMapper, never()).lockExecuteQuerySession(anyString());
        verifyNoInteractions(waitGroupMapper);
    }

    @Test
    void renewReportsFailureWhenRowNoLongerMatchesTheFence() {
        when(agentRunMapper.findById(RUN_ID)).thenReturn(run(AgentRunStatus.EXECUTING, USER_ID));
        when(waitGroupMapper.countInFlightExecuteQueryByUser(USER_ID, TOOL_NAME, OPERATION_ID, STALE_SECONDS))
                .thenReturn(0);
        when(waitGroupMapper.renewExecuteQueryReplayClaim(RUN_ID, GROUP_ID, MEMBER_IDENTITY, TOOL_NAME,
                OPERATION_ID, "fp-1", "{\"code\":\"print(1)\"}", 3L, 5L)).thenReturn(0);

        assertFalse(store.renewExecuteQueryReplayClaim(RUN_ID, GROUP_ID, MEMBER_IDENTITY, TOOL_NAME,
                OPERATION_ID, "fp-1", "{\"code\":\"print(1)\"}", 3L, 5L));
    }

    @Test
    void invocationIsBlockedOnlyForDualPoolV1WithDurableRecoveryOff() {
        when(agentRunMapper.findById(RUN_ID)).thenReturn(runWithVersion("DUAL_POOL_V1"));
        config.setDurableRecoveryEnabled(false);

        assertTrue(store.isInvocationBlocked(RUN_ID));
    }

    @Test
    void invocationIsOpenForRetiredVersionBecauseItsOldGateNeverApplied() {
        when(agentRunMapper.findById(RUN_ID)).thenReturn(runWithVersion("LEGACY"));
        config.setDurableRecoveryEnabled(false);

        assertFalse(store.isInvocationBlocked(RUN_ID));
    }

    @Test
    void invocationIsOpenForDualPoolV2BecauseMemberCheckOwnsThatGate() {
        when(agentRunMapper.findById(RUN_ID)).thenReturn(runWithVersion("DUAL_POOL_V2"));
        config.setDurableRecoveryEnabled(false);

        assertFalse(store.isInvocationBlocked(RUN_ID));
    }

    @Test
    void invocationFailsClosedForUnknownOrMissingVersion() {
        when(agentRunMapper.findById(RUN_ID)).thenReturn(runWithVersion("SOMETHING_ELSE"));
        config.setDurableRecoveryEnabled(true);

        assertTrue(store.isInvocationBlocked(RUN_ID));

        when(agentRunMapper.findById(RUN_ID)).thenReturn(runWithVersion(null));

        assertTrue(store.isInvocationBlocked(RUN_ID));

        when(agentRunMapper.findById(RUN_ID)).thenReturn(null);

        assertTrue(store.isInvocationBlocked(RUN_ID));
    }

    @Test
    void invocationRequiresCompleteNodeContextWhenDurableRecoveryIsOn() {
        when(agentRunMapper.findById(RUN_ID)).thenReturn(runWithVersion("DUAL_POOL_V1"));
        config.setDurableRecoveryEnabled(true);

        assertTrue(store.isInvocationBlocked(RUN_ID));

        try (var ignored = installContext(RUN_ID, "claimant-1")) {
            assertFalse(store.isInvocationBlocked(RUN_ID));
        }

        try (var ignored = installContext("run-2", "claimant-1")) {
            assertTrue(store.isInvocationBlocked(RUN_ID));
        }

        try (var ignored = installContext(RUN_ID, " ")) {
            assertTrue(store.isInvocationBlocked(RUN_ID));
        }
    }

    private DualPoolToolJobExecutionContext.Scope installContext(String runId, String claimant) {
        return DualPoolToolJobExecutionContext.install(
                new NodeWorkItemIdentity(runId, 0, "node-1", 0, 0),
                new NodeWorkItemVersions(1, 2, 3),
                claimant, "{}");
    }

    private WaitMemberDispatchProof preparingProof() {
        return new WaitMemberDispatchProof(
                WaitMemberDispatchProof.CURRENT_SCHEMA_VERSION, OPERATION_ID, null, "fp-1",
                "{}", "{}", "{}", Instant.now().toString());
    }

    private AgentRun run(AgentRunStatus status, String userId) {
        AgentRun run = new AgentRun();
        run.setId(RUN_ID);
        run.setUserId(userId);
        run.setStatus(status);
        return run;
    }

    private AgentRun runWithVersion(String schedulerVersion) {
        AgentRun run = run(AgentRunStatus.EXECUTING, USER_ID);
        run.setSchedulerVersion(schedulerVersion);
        return run;
    }
}
