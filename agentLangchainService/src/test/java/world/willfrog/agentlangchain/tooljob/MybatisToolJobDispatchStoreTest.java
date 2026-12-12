package world.willfrog.agentlangchain.tooljob;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import org.junit.jupiter.api.Test;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.agent.platform.mapper.AgentRunMapper;
import world.willfrog.agent.platform.mapper.WaitGroupMapper;
import world.willfrog.agent.platform.model.AgentRunStatus;
import world.willfrog.agent.platform.workitem.NodeWorkItemIdentity;
import world.willfrog.agent.platform.workitem.NodeWorkItemVersions;
import world.willfrog.agentlangchain.control.dualpool.DualPoolToolJobExecutionContext;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 任务表派发事实实现的接口测试。
 *
 * <p>需求 06 之后 executeQuery 的会话锁、在途计数和重放续占已经删除。
 * 现存派发接口只剩 {@link MybatisToolJobDispatchStore#isInvocationBlocked(String)}，
 * 异步作业仍是 executePython（以及等待子运行）。本测试锁住调用前检查。</p>
 */
class MybatisToolJobDispatchStoreTest {

    private static final String RUN_ID = "run-1";
    private static final String USER_ID = "user-1";

    private final AgentRunMapper agentRunMapper = mock(AgentRunMapper.class);
    private final WaitGroupMapper waitGroupMapper = mock(WaitGroupMapper.class);
    private final ToolJobConfig config = new ToolJobConfig();
    private final ObjectMapper objectMapper = new ObjectMapper().registerModule(new JavaTimeModule());
    private final MybatisToolJobDispatchStore store = new MybatisToolJobDispatchStore(
            agentRunMapper, waitGroupMapper, config, objectMapper);

    @Test
    void invocationIsOpenForRetiredVersionBecauseNoExecutionLayerUsesIt() {
        when(agentRunMapper.findById(RUN_ID)).thenReturn(runWithVersion("LEGACY"));
        config.setDurableRecoveryEnabled(false);

        assertFalse(store.isInvocationBlocked(RUN_ID));
    }

    @Test
    void invocationIsBlockedForDualPoolV2WhenDurableRecoveryIsOff() {
        // 开关关闭 = 没有启动恢复：外部任务先创建就会没人接手，所以这里必须失败关闭。
        // 放开由部署侧打开开关完成，不在代码里默认放行。
        when(agentRunMapper.findById(RUN_ID)).thenReturn(runWithVersion("DUAL_POOL_V2"));
        config.setDurableRecoveryEnabled(false);

        assertTrue(store.isInvocationBlocked(RUN_ID));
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
        when(agentRunMapper.findById(RUN_ID)).thenReturn(runWithVersion("DUAL_POOL_V2"));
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
