package world.willfrog.agentlangchain.control.dualpool;

import org.junit.jupiter.api.Test;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.agent.platform.event.AgentRunFinalizationService;
import world.willfrog.agent.platform.mapper.AgentRunMapper;
import world.willfrog.agent.platform.model.AgentRunStatus;
import world.willfrog.agent.platform.service.AgentRunEventService;
import world.willfrog.agent.platform.service.AgentRunStateStore;
import world.willfrog.agent.platform.workitem.NodeWorkItem;
import world.willfrog.agent.platform.workitem.NodeWorkItemIdentity;
import world.willfrog.agent.platform.workitem.NodeWorkItemMutationResult;
import world.willfrog.agent.platform.workitem.NodeWorkItemStore;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 坏记录处理的两步顺序：先按读到的原状态把运行标失败并留原因码，成功后才取消它名下未完成分段。
 *
 * <p>两步都不重试：状态在读取之后被改过就什么都不做，控制面的结果优先；取消分段逐条按各自的行身份
 * 与版本做条件更新，别人的更新优先。</p>
 */
class BadRecordRunSettlerTest {

    private static final String RUN_ID = "run-bad";
    private static final String USER_ID = "user-bad";
    private static final String REASON = "bad_record:item_plan_generation_stale";

    private final AgentRunMapper runMapper = mock(AgentRunMapper.class);
    private final NodeWorkItemStore workItemStore = mock(NodeWorkItemStore.class);
    private final AgentRunEventService eventService = mock(AgentRunEventService.class);
    private final AgentRunStateStore runStateStore = mock(AgentRunStateStore.class);
    private final AgentRunFinalizationService finalizationService = mock(AgentRunFinalizationService.class);
    private final BadRecordRunSettler settler = new BadRecordRunSettler(
            runMapper, workItemStore, eventService, runStateStore, finalizationService);

    /** 运行还是读到的状态：先标失败，再把未完成分段逐条取消，原因码一致。 */
    @Test
    void aStillRunningRunIsFailedAndItsUnfinishedRecordsAreCanceled() {
        NodeWorkItem claimed = item("todo-1", 2);
        NodeWorkItem waiting = item("todo-2", 0);
        when(runMapper.failBadRecordRun(RUN_ID, USER_ID, AgentRunStatus.EXECUTING, REASON))
                .thenReturn(1);
        when(workItemStore.listUnfinishedByRun(RUN_ID)).thenReturn(List.of(claimed, waiting));
        when(workItemStore.cancel(any(NodeWorkItemIdentity.class), anyLong(), anyInt(), anyString()))
                .thenReturn(NodeWorkItemMutationResult.success());

        assertThat(settler.failRunAndCloseRecords(run(), REASON)).isTrue();

        verify(workItemStore).cancel(claimed.identity(), 2L, 2, REASON);
        verify(workItemStore).cancel(waiting.identity(), 2L, 0, REASON);
        // 标失败后补齐到期处理的三步：运行事件、状态缓存、对外终态事件。
        verify(eventService).append(eq(RUN_ID), eq(USER_ID), eq("WORKFLOW_FAILED"), anyMap());
        verify(runStateStore).markRunStatus(RUN_ID, AgentRunStatus.FAILED.name());
        verify(finalizationService).publishFinalizedEvent(
                RUN_ID, USER_ID, AgentRunStatus.FAILED.name());
    }

    /** 已终态的 Run 即使状态与读取值一致也不改写：终态处理归 closeIfTerminal 与原有终态路径。 */
    @Test
    void aTerminalRunIsRefusedWithoutWriting() {
        AgentRun run = run();
        run.setStatus(AgentRunStatus.COMPLETED);

        assertThat(settler.failRunAndCloseRecords(run, REASON)).isFalse();

        verify(runMapper, never()).failBadRecordRun(anyString(), anyString(), any(), anyString());
        verify(eventService, never()).append(anyString(), anyString(), anyString(), anyMap());
        verify(runStateStore, never()).markRunStatus(anyString(), anyString());
        verify(finalizationService, never()).publishFinalizedEvent(anyString(), anyString(), anyString());
    }

    /** 状态在读取之后被控制面改过：条件更新影响 0 行，不取消任何分段，也不重试。 */
    @Test
    void aRunWhoseStatusChangedUnderTheUpdateIsNotTouched() {
        when(runMapper.failBadRecordRun(RUN_ID, USER_ID, AgentRunStatus.EXECUTING, REASON))
                .thenReturn(0);

        assertThat(settler.failRunAndCloseRecords(run(), REASON)).isFalse();

        verify(workItemStore, never()).listUnfinishedByRun(anyString());
        verify(workItemStore, never()).cancel(any(), anyLong(), anyInt(), anyString());
    }

    /** 运行记录自身缺字段：连条件更新都拼不出来，直接拒绝，什么都不写。 */
    @Test
    void anIncompleteRunIsRefusedWithoutWriting() {
        AgentRun run = run();
        run.setUserId(null);

        assertThat(settler.failRunAndCloseRecords(run, REASON)).isFalse();

        verify(runMapper, never()).failBadRecordRun(anyString(), anyString(), any(), anyString());
        verify(workItemStore, never()).listUnfinishedByRun(anyString());
    }

    /** 运行已经标成失败之后，个别分段没取消成不影响结论：它下一轮仍会被当作未完成分段读到，但运行已终态。 */
    @Test
    void aRejectedSegmentCancellationStillLeavesTheRunFailed() {
        NodeWorkItem claimed = item("todo-1", 2);
        when(runMapper.failBadRecordRun(RUN_ID, USER_ID, AgentRunStatus.EXECUTING, REASON))
                .thenReturn(1);
        when(workItemStore.listUnfinishedByRun(RUN_ID)).thenReturn(List.of(claimed));
        when(workItemStore.cancel(any(NodeWorkItemIdentity.class), anyLong(), anyInt(), anyString()))
                .thenReturn(NodeWorkItemMutationResult.rejected(null));

        assertThat(settler.failRunAndCloseRecords(run(), REASON)).isTrue();
    }

    private static AgentRun run() {
        AgentRun run = new AgentRun();
        run.setId(RUN_ID);
        run.setUserId(USER_ID);
        run.setStatus(AgentRunStatus.EXECUTING);
        return run;
    }

    private static NodeWorkItem item(String nodeId, int claimEpoch) {
        NodeWorkItem item = new NodeWorkItem();
        item.setRunId(RUN_ID);
        item.setPlanGeneration(3);
        item.setNodeId(nodeId);
        item.setNodeAttempt(0);
        item.setSegmentSequence(0);
        item.setRunControlVersion(2L);
        item.setClaimEpoch(claimEpoch);
        return item;
    }
}
