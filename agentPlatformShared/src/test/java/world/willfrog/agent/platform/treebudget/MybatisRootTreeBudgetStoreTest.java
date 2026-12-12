package world.willfrog.agent.platform.treebudget;

import org.junit.jupiter.api.Test;
import world.willfrog.agent.platform.mapper.RootTreeBudgetMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

class MybatisRootTreeBudgetStoreTest {
    private final RootTreeBudgetMapper mapper = mock(RootTreeBudgetMapper.class);
    private final MybatisRootTreeBudgetStore store = new MybatisRootTreeBudgetStore(mapper);

    @Test
    void replayCannotChangeRootOrKindAndNeverIncrementsAgain() {
        when(mapper.lockRoot("root-a")).thenReturn(new RootTreeBudgetSnapshotRow());
        RootTreeBudgetOperationRow existing = row("op-a", "root-a", "LLM_CALL", "CONFIRMED");
        when(mapper.operation("op-a")).thenReturn(existing);

        assertThat(store.reserve("root-a", "op-a", RootTreeBudgetStore.Kind.LLM_CALL, 1))
                .isEqualTo(RootTreeBudgetStore.State.CONFIRMED);
        assertThatThrownBy(() -> store.reserve("root-a", "op-a", RootTreeBudgetStore.Kind.TOOL_CALL, 1))
                .isInstanceOf(IllegalStateException.class);
        when(mapper.lockRoot("root-b")).thenReturn(new RootTreeBudgetSnapshotRow());
        assertThatThrownBy(() -> store.reserve("root-b", "op-a", RootTreeBudgetStore.Kind.LLM_CALL, 1))
                .isInstanceOf(IllegalStateException.class);
        verify(mapper, never()).tryIncrement(anyString(), anyString(), anyLong());
    }

    @Test
    void confirmedCallCannotBeRefundedButConfirmedWaitCanBeReleased() {
        when(mapper.lockRoot("root-a")).thenReturn(new RootTreeBudgetSnapshotRow());
        when(mapper.operation("llm-a")).thenReturn(row("llm-a", "root-a", "LLM_CALL", "CONFIRMED"));
        assertThatThrownBy(() -> store.release("llm-a")).isInstanceOf(IllegalStateException.class);
        verify(mapper, never()).decrement(anyString(), anyString());

        when(mapper.operation("wait-a")).thenReturn(row("wait-a", "root-a", "EXTERNAL_WAIT", "CONFIRMED"));
        when(mapper.decrement("root-a", "EXTERNAL_WAIT")).thenReturn(1);
        when(mapper.updateState("wait-a", "CONFIRMED", "RELEASED")).thenReturn(1);
        assertThat(store.release("wait-a")).isEqualTo(RootTreeBudgetStore.State.RELEASED);
    }

    @Test
    void reserveConfirmedCountsOnceAndRejectsWithoutLeavingRecord() {
        when(mapper.insertConfirmedOperation("llm-1", "root-a", "LLM_CALL")).thenReturn(1);
        when(mapper.tryIncrement("root-a", "LLM_CALL", 1)).thenReturn(1);
        assertThat(store.reserveConfirmed("root-a", "llm-1", RootTreeBudgetStore.Kind.LLM_CALL, 1))
                .isEqualTo(RootTreeBudgetStore.State.CONFIRMED);
        verify(mapper).ensureRoot("root-a");
        verify(mapper, never()).deleteOperation(anyString());

        when(mapper.insertConfirmedOperation("llm-2", "root-a", "LLM_CALL")).thenReturn(1);
        when(mapper.tryIncrement("root-a", "LLM_CALL", 1)).thenReturn(0);
        when(mapper.deleteOperation("llm-2")).thenReturn(1);
        assertThat(store.reserveConfirmed("root-a", "llm-2", RootTreeBudgetStore.Kind.LLM_CALL, 1))
                .isEqualTo(RootTreeBudgetStore.State.REJECTED);
        verify(mapper).deleteOperation("llm-2");
    }

    @Test
    void reserveConfirmedReplaysExistingRecordAndConfirmsLegacyReserved() {
        when(mapper.insertConfirmedOperation("llm-1", "root-a", "LLM_CALL")).thenReturn(0);
        when(mapper.operation("llm-1")).thenReturn(row("llm-1", "root-a", "LLM_CALL", "CONFIRMED"));
        assertThat(store.reserveConfirmed("root-a", "llm-1", RootTreeBudgetStore.Kind.LLM_CALL, 5))
                .isEqualTo(RootTreeBudgetStore.State.CONFIRMED);
        verify(mapper, never()).tryIncrement(anyString(), anyString(), anyLong());

        when(mapper.insertConfirmedOperation("llm-2", "root-a", "LLM_CALL")).thenReturn(0);
        when(mapper.operation("llm-2")).thenReturn(row("llm-2", "root-a", "LLM_CALL", "RESERVED"));
        when(mapper.updateState("llm-2", "RESERVED", "CONFIRMED")).thenReturn(1);
        assertThat(store.reserveConfirmed("root-a", "llm-2", RootTreeBudgetStore.Kind.LLM_CALL, 5))
                .isEqualTo(RootTreeBudgetStore.State.CONFIRMED);
        verify(mapper).updateState("llm-2", "RESERVED", "CONFIRMED");

        when(mapper.insertConfirmedOperation("llm-3", "root-a", "LLM_CALL")).thenReturn(0);
        when(mapper.operation("llm-3")).thenReturn(row("llm-3", "root-b", "LLM_CALL", "CONFIRMED"));
        assertThatThrownBy(() -> store.reserveConfirmed("root-a", "llm-3",
                RootTreeBudgetStore.Kind.LLM_CALL, 5))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void reserveConfirmedSkipsBudgetWhenNoLimitAndRejectsOtherKinds() {
        assertThat(store.reserveConfirmed("root-a", "llm-1", RootTreeBudgetStore.Kind.LLM_CALL, 0))
                .isEqualTo(RootTreeBudgetStore.State.CONFIRMED);
        verifyNoInteractions(mapper);

        assertThatThrownBy(() -> store.reserveConfirmed("root-a", "node-1",
                RootTreeBudgetStore.Kind.ACTIVE_NODE, 5))
                .isInstanceOf(IllegalArgumentException.class);
    }

    private static RootTreeBudgetOperationRow row(String id, String root, String kind, String state) {
        RootTreeBudgetOperationRow row = new RootTreeBudgetOperationRow();
        row.setOperationId(id);
        row.setRootRunId(root);
        row.setKind(kind);
        row.setState(state);
        return row;
    }
}
