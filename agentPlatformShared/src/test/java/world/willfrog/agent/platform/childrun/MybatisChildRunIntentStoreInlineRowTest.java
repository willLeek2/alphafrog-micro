package world.willfrog.agent.platform.childrun;

import org.junit.jupiter.api.Test;
import world.willfrog.agent.platform.mapper.ChildRunIntentMapper;

import java.time.OffsetDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 子运行内联改造内联路径的账本行父等待组为空（029 允许父等待组与父成员身份同时为空）。
 * 列表查询把行转换成视图时不能对父等待组编号做原始类型拆箱，
 * 否则巡检、补投与取消通知一遇到内联行就整条抛空指针。
 */
class MybatisChildRunIntentStoreInlineRowTest {

    @Test
    void listUnsettledByRootToleratesInlineRowWithoutParentWaitGroup() {
        ChildRunIntentMapper mapper = mock(ChildRunIntentMapper.class);
        when(mapper.listUnsettledByRoot("root-1", 0L, 100)).thenReturn(List.of(inlineRow()));
        MybatisChildRunIntentStore store = new MybatisChildRunIntentStore(mapper);

        List<ChildRunIntentView> views = store.listUnsettledByRoot("root-1", 0L, 100);

        assertThat(views).hasSize(1);
        assertThat(views.get(0).parentWaitGroupId()).isNull();
        assertThat(views.get(0).parentMemberIdentity()).isNull();
        assertThat(views.get(0).intentState()).isEqualTo("ACCEPTED");
    }

    @Test
    void listUnsettledByParentToleratesInlineRowWithoutParentWaitGroup() {
        ChildRunIntentMapper mapper = mock(ChildRunIntentMapper.class);
        when(mapper.listUnsettledByParent("parent-1", 0L, 100)).thenReturn(List.of(inlineRow()));
        MybatisChildRunIntentStore store = new MybatisChildRunIntentStore(mapper);

        List<ChildRunIntentView> views = store.listUnsettledByParent("parent-1", 0L, 100);

        assertThat(views).hasSize(1);
        assertThat(views.get(0).parentWaitGroupId()).isNull();
    }

    private static ChildRunIntentRow inlineRow() {
        ChildRunIntentRow row = new ChildRunIntentRow();
        row.setId(15L);
        row.setRootRunId("root-1");
        row.setParentRunId("parent-1");
        row.setChildRunId("child-1");
        row.setOperationId("child-run:child-1");
        row.setParentWaitGroupId(null);
        row.setParentMemberIdentity(null);
        row.setToolCallId("call-1");
        row.setPlanGeneration(0);
        row.setNodeAttempt(0);
        row.setParentControlVersion(1L);
        row.setState("ACCEPTED");
        row.setAcceptedAt(OffsetDateTime.now());
        return row;
    }
}
