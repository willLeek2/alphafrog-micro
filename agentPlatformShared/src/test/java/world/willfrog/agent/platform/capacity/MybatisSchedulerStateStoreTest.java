package world.willfrog.agent.platform.capacity;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import world.willfrog.agent.platform.mapper.SchedulerStateMapper;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * {@link MybatisSchedulerStateStore} 的判定接线：调用一条原子语句，按返回行报暂停标记与翻转标记。
 *
 * <p>这里只能证明「参数怎么传、返回值怎么读」。两个线程同时跨越水位时最终状态等于库里当前值，
 * 靠真库场景验。作用域行缺失由语句的插入分支自动建行，不再失败关闭。</p>
 */
@ExtendWith(MockitoExtension.class)
class MybatisSchedulerStateStoreTest {

    private static final int HIGH = 128;
    private static final int LOW = 96;
    private static final String DEPLOYMENT = "beta-test";

    @Mock
    private SchedulerStateMapper mapper;

    private MybatisSchedulerStateStore store;

    @BeforeEach
    void setUp() {
        store = new MybatisSchedulerStateStore(mapper);
    }

    private SchedulerCapacityState state(boolean paused, boolean flipped, int unfinished) {
        SchedulerCapacityState state = new SchedulerCapacityState();
        state.setScopeKey(MybatisSchedulerStateStore.GLOBAL_SCOPE);
        state.setUnfinishedCount(unfinished);
        state.setAddPaused(paused);
        state.setHighWatermark(HIGH);
        state.setLowWatermark(LOW);
        state.setLastFlip(flipped);
        return state;
    }

    @Test
    void decisionComesFromTheReturnedRowAndOnlyFlipsAreReportedAsChanged() {
        when(mapper.loadCapacityState(MybatisSchedulerStateStore.GLOBAL_SCOPE)).thenReturn(state(false, false, 10));
        when(mapper.decideAndRecord(MybatisSchedulerStateStore.GLOBAL_SCOPE, DEPLOYMENT, null, HIGH, LOW))
                .thenReturn(state(true, true, 100));

        SchedulerPauseDecision decision = store.decideAndRecord(DEPLOYMENT, null, HIGH, LOW);

        assertThat(decision.paused()).isTrue();
        assertThat(decision.changed()).as("返回行的 last_flip 为真，这一次判定翻转了标记").isTrue();
        assertThat(decision.unfinishedCount()).isEqualTo(100L);
        verify(mapper).decideAndRecord(MybatisSchedulerStateStore.GLOBAL_SCOPE, DEPLOYMENT, null, HIGH, LOW);
    }

    @Test
    void returnedPauseMarkWithoutFlipIsNotReportedAsChanged() {
        when(mapper.loadCapacityState(MybatisSchedulerStateStore.GLOBAL_SCOPE)).thenReturn(state(true, false, 100));
        when(mapper.decideAndRecord(MybatisSchedulerStateStore.GLOBAL_SCOPE, DEPLOYMENT, null, HIGH, LOW))
                .thenReturn(state(true, false, 100));

        SchedulerPauseDecision decision = store.decideAndRecord(DEPLOYMENT, null, HIGH, LOW);

        assertThat(decision.paused()).isTrue();
        assertThat(decision.changed()).isFalse();
    }

    @Test
    void missingScopeRowIsAutoCreatedByTheStatementInsteadOfFailingClosed() {
        when(mapper.loadCapacityState(SchedulerCapacityScope.GLOBAL)).thenReturn(null);
        when(mapper.decideAndRecord(SchedulerCapacityScope.GLOBAL, DEPLOYMENT, null, HIGH, LOW))
                .thenReturn(state(false, false, 0));

        SchedulerPauseDecision decision = store.decideAndRecord(DEPLOYMENT, null, HIGH, LOW);

        assertThat(decision.paused()).isFalse();
        verify(mapper).decideAndRecord(SchedulerCapacityScope.GLOBAL, DEPLOYMENT, null, HIGH, LOW);
    }

    @Test
    void laneDecisionUsesTheLaneScopeKeyAndKeepsTheLaneInTheCountFilter() {
        String scopeKey = SchedulerCapacityScope.scopeKey("req01-step6");
        when(mapper.loadCapacityState(scopeKey)).thenReturn(state(false, false, 0));
        SchedulerCapacityState laneState = state(false, false, 0);
        laneState.setScopeKey(scopeKey);
        when(mapper.decideAndRecord(scopeKey, DEPLOYMENT, "req01-step6", HIGH, LOW)).thenReturn(laneState);

        SchedulerPauseDecision decision = store.decideAndRecord(DEPLOYMENT, "req01-step6", HIGH, LOW);

        assertThat(decision.paused()).isFalse();
        verify(mapper).decideAndRecord(scopeKey, DEPLOYMENT, "req01-step6", HIGH, LOW);
    }

    @Test
    void theScopeRowIsReadAtMostOncePerProcessBeforeTheDecision() {
        when(mapper.loadCapacityState(MybatisSchedulerStateStore.GLOBAL_SCOPE)).thenReturn(state(false, false, 0));
        when(mapper.decideAndRecord(MybatisSchedulerStateStore.GLOBAL_SCOPE, DEPLOYMENT, null, HIGH, LOW))
                .thenReturn(state(false, false, 0));

        store.decideAndRecord(DEPLOYMENT, null, HIGH, LOW);
        store.decideAndRecord(DEPLOYMENT, null, HIGH, LOW);

        verify(mapper, times(1)).loadCapacityState(MybatisSchedulerStateStore.GLOBAL_SCOPE);
        verify(mapper, times(2)).decideAndRecord(
                MybatisSchedulerStateStore.GLOBAL_SCOPE, DEPLOYMENT, null, HIGH, LOW);
    }

    @Test
    void missingDeploymentIsRejectedBeforeTheStatement() {
        assertThatThrownBy(() -> store.decideAndRecord(" ", null, HIGH, LOW))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("部署标识");
    }

    @Test
    void roundAdvanceReturnsTheDatabaseValue() {
        when(mapper.advanceRound(eq(SchedulerRoundScope.NODE_DISPATCH.name()))).thenReturn(12L);
        assertThat(store.advanceRound(SchedulerRoundScope.NODE_DISPATCH)).isEqualTo(12L);
        when(mapper.currentRound(eq(SchedulerRoundScope.RUN_COORDINATION.name()))).thenReturn(7L);
        assertThat(store.currentRound(SchedulerRoundScope.RUN_COORDINATION)).isEqualTo(7L);
        assertThatThrownBy(() -> store.advanceRound(null))
                .isInstanceOf(IllegalArgumentException.class);
        when(mapper.advanceRound(eq(SchedulerRoundScope.RUN_COORDINATION.name()))).thenReturn(null);
        assertThatThrownBy(() -> store.advanceRound(SchedulerRoundScope.RUN_COORDINATION))
                .as("轮次记录不存在时不能猜一个轮次号")
                .isInstanceOf(IllegalStateException.class);
        when(mapper.currentRound(eq(SchedulerRoundScope.NODE_DISPATCH.name()))).thenReturn(null);
        assertThatThrownBy(() -> store.currentRound(SchedulerRoundScope.NODE_DISPATCH))
                .as("读轮次与推进轮次同一种语义：缺种子行就失败关闭")
                .isInstanceOf(IllegalStateException.class);
    }
}
