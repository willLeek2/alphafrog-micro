package world.willfrog.agent.platform.orchestration;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import world.willfrog.agent.platform.mapper.AsyncToolTaskMapper;
import world.willfrog.agent.platform.mapper.RunCancellationMapper;
import world.willfrog.agent.platform.wait.WaitGroup;
import world.willfrog.agent.platform.wait.WaitGroupStore;
import world.willfrog.agent.platform.workitem.NodeWorkItemStore;

import java.time.OffsetDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 取消事务的终态写入与子行处理。
 *
 * <p>运行主表的长工具锚点列已随迁移 031 删除，取消不再有「只记意图、终态留给收尾器」的旧分支：
 * 同一笔事务里写运行终态，并把等待组、任务行、工作项与恢复通知一起改成取消。</p>
 */
class MybatisRunCancellationStoreTest {

    private static final String RUN = "run-cancel";
    private static final String USER = "user-1";
    private static final String SNAPSHOT = "{\"status\":\"EXECUTING\"}";

    private RunCancellationMapper mapper;
    private AsyncToolTaskMapper tasks;
    private WaitGroupStore groups;
    private NodeWorkItemStore workItems;
    private MybatisRunCancellationStore store;

    @BeforeEach
    void setUp() {
        mapper = mock(RunCancellationMapper.class);
        tasks = mock(AsyncToolTaskMapper.class);
        groups = mock(WaitGroupStore.class);
        workItems = mock(NodeWorkItemStore.class);
        store = new MybatisRunCancellationStore(mapper, tasks, groups, workItems);
        when(groups.listOpenGroupsByRun(any(), any(Long.class), any(Integer.class)))
                .thenReturn(List.of(), List.of());
    }

    @Test
    void terminalWriteAlsoClosesEveryChildRow() {
        when(mapper.lockRunForUser(RUN, USER)).thenReturn(run("EXECUTING"));
        when(mapper.cancelTerminalNoActiveTask(eq(RUN), eq(USER), eq(SNAPSHOT), any())).thenReturn(1);
        WaitGroup group = new WaitGroup();
        group.setId(7L);
        when(groups.listOpenGroupsByRun(eq(RUN), eq(0L), eq(100))).thenReturn(List.of(group), List.of());

        assertThat(store.cancelRunInTransaction(RUN, USER, SNAPSHOT, OffsetDateTime.now()))
                .isEqualTo(CancelRunOutcome.TERMINAL_WRITTEN);

        verify(groups).cancelChain(7L);
        verify(tasks).requestStopByRun(RUN);
        verify(mapper).cancelWaitGroups(RUN);
        verify(mapper).cancelRecoveryNotifications(RUN);
        verify(mapper).cancelAllUnfinishedWorkItems(RUN, "run_explicitly_canceled");
    }

    @Test
    void terminalWriteMissIsReportedAsNotApplied() {
        when(mapper.lockRunForUser(RUN, USER)).thenReturn(run("EXECUTING"));
        when(mapper.cancelTerminalNoActiveTask(eq(RUN), eq(USER), eq(SNAPSHOT), any())).thenReturn(0);

        assertThat(store.cancelRunInTransaction(RUN, USER, SNAPSHOT, null))
                .isEqualTo(CancelRunOutcome.NOT_APPLIED);
        verify(tasks, never()).requestStopByRun(any());
        verify(groups, never()).cancelChain(anyLong());
    }

    @Test
    void alreadyTerminalRunIsLeftAlone() {
        when(mapper.lockRunForUser(RUN, USER)).thenReturn(run("CANCELED"));

        assertThat(store.cancelRunInTransaction(RUN, USER, SNAPSHOT, null))
                .isEqualTo(CancelRunOutcome.NOT_APPLIED);
        verify(tasks, never()).requestStopByRun(any());
    }

    private static CancelableRun run(String status) {
        CancelableRun run = new CancelableRun();
        run.setRunId(RUN);
        run.setUserId(USER);
        run.setStatus(status);
        return run;
    }
}
