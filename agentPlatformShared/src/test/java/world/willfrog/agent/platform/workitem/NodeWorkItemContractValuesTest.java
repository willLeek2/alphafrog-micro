package world.willfrog.agent.platform.workitem;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 状态与调度器版本这两个取值集合的合同：终态是哪几个、保留值是哪几个、未知取值必须失败关闭。
 */
class NodeWorkItemContractValuesTest {

    @Test
    void terminalStatesAreTheFourEndedOnes() {
        assertThat(NodeWorkItemState.terminalWireValues())
                .containsExactly("RESULT_COMMITTED", "EXECUTION_FAILED", "CANCELED", "STALE");
        assertThat(NodeWorkItemState.RUNNABLE.isTerminal()).isFalse();
        assertThat(NodeWorkItemState.CLAIMED.isTerminal()).isFalse();
        assertThat(NodeWorkItemState.EXECUTING.isTerminal()).isFalse();
    }

    @Test
    void waitingAndResumableAreLiveNonTerminalStates() {
        assertThat(NodeWorkItemState.WAITING.isTerminal()).isFalse();
        assertThat(NodeWorkItemState.RESUMABLE.isTerminal()).isFalse();
        assertThat(NodeWorkItemState.terminalWireValues())
                .doesNotContain("WAITING", "RESUMABLE");
    }

    @Test
    void onlyRunnableAndResumableCanBeClaimed() {
        assertThat(NodeWorkItemState.claimableWireValues())
                .as("能被领取的只有首次可运行与结果齐备后可恢复两个状态")
                .containsExactly("RUNNABLE", "RESUMABLE");
        assertThat(NodeWorkItemState.allWireValues())
                .as("可领取状态必须都在取值集合里")
                .containsAll(NodeWorkItemState.claimableWireValues());
        assertThat(NodeWorkItemState.terminalWireValues())
                .as("终态不能被领取")
                .doesNotContainAnyElementsOf(NodeWorkItemState.claimableWireValues());
    }

    @Test
    void allWireValuesCoverAllNineStates() {
        List<String> values = NodeWorkItemState.allWireValues();
        assertThat(values).hasSize(9);
        assertThat(values).containsAll(List.of("RUNNABLE", "CLAIMED", "EXECUTING", "RESULT_COMMITTED",
                "EXECUTION_FAILED", "CANCELED", "STALE", "WAITING", "RESUMABLE"));
    }

    @Test
    void unknownStateFailsClosed() {
        assertThat(NodeWorkItemState.fromWire("RUNNABLE")).isEqualTo(NodeWorkItemState.RUNNABLE);
        assertThatThrownBy(() -> NodeWorkItemState.fromWire("DONE"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("DONE");
        assertThatThrownBy(() -> NodeWorkItemState.fromWire(null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void unknownAndRetiredSchedulerVersionsFailClosed() {
        assertThat(SchedulerVersion.fromWire("DUAL_POOL_V2")).isEqualTo(SchedulerVersion.DUAL_POOL_V2);
        assertThatThrownBy(() -> SchedulerVersion.fromWire("LEGACY"))
                .as("已下线的旧路径不再被解析成可执行版本")
                .isInstanceOf(UnknownSchedulerVersionException.class);
        assertThatThrownBy(() -> SchedulerVersion.fromWire("DUAL_POOL_V1"))
                .as("已下线的双池骨架不再被解析成可执行版本")
                .isInstanceOf(UnknownSchedulerVersionException.class);
        assertThatThrownBy(() -> SchedulerVersion.fromWire("DUAL_POOL_V3"))
                .isInstanceOf(UnknownSchedulerVersionException.class)
                .hasMessageContaining("DUAL_POOL_V3");
        assertThatThrownBy(() -> SchedulerVersion.fromWire("legacy"))
                .as("大小写不一致也算不认识的取值，不许猜")
                .isInstanceOf(UnknownSchedulerVersionException.class);
        assertThatThrownBy(() -> SchedulerVersion.fromWire(" "))
                .isInstanceOf(UnknownSchedulerVersionException.class);

        assertThat(SchedulerVersion.isRetiredRaw("LEGACY")).isTrue();
        assertThat(SchedulerVersion.isRetiredRaw(" DUAL_POOL_V1 ")).isTrue();
        assertThat(SchedulerVersion.isRetiredRaw("DUAL_POOL_V2")).isFalse();
        assertThat(SchedulerVersion.isRetiredRaw(null)).isFalse();
    }

    @Test
    void theOnlyLiveVersionIsAFullDualPoolVersion() {
        assertThat(SchedulerVersion.DEFAULT_FOR_EXISTING_ROWS).isEqualTo(SchedulerVersion.DUAL_POOL_V2);
        assertThat(SchedulerVersion.DUAL_POOL_V2.isDualPool()).isTrue();
        assertThat(SchedulerVersion.DUAL_POOL_V2.isDualPoolFamily()).isTrue();
        assertThat(SchedulerVersion.DUAL_POOL_V2.usesWaitGroups()).isTrue();
    }

    @Test
    void identityRejectsBlankRunOrNode() {
        assertThatThrownBy(() -> new NodeWorkItemIdentity("", 0, "n1", 0, 0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new NodeWorkItemIdentity("r1", 0, " ", 0, 0))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(new NodeWorkItemIdentity("r1", 1, "n1", 2, 3).describe())
                .isEqualTo("r1/g1/n1/a2/s3");
    }
}
