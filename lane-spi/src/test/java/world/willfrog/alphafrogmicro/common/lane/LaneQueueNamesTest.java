package world.willfrog.alphafrogmicro.common.lane;

import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;

class LaneQueueNamesTest {

    private static final String FETCH_QUEUE = "fetch.task.queue.domesticFetchService";
    private static final String FETCH_ROUTING_KEY = "fetch.task";
    private static final String BACKTEST_QUEUE = "backtest.queue.portfolio";
    private static final String BACKTEST_ROUTING_KEY = "backtest.run";

    @Test
    void blankScopeKeepsOriginalNames() {
        assertThat(LaneQueueNames.qualify(FETCH_QUEUE, null)).isEqualTo(FETCH_QUEUE);
        assertThat(LaneQueueNames.qualify(FETCH_QUEUE, "")).isEqualTo(FETCH_QUEUE);
        assertThat(LaneQueueNames.qualify(FETCH_QUEUE, "   ")).isEqualTo(FETCH_QUEUE);
        assertThat(LaneQueueNames.qualify(FETCH_ROUTING_KEY, null)).isEqualTo(FETCH_ROUTING_KEY);
        assertThat(LaneQueueNames.qualify(BACKTEST_QUEUE, "")).isEqualTo(BACKTEST_QUEUE);
        assertThat(LaneQueueNames.qualify(BACKTEST_ROUTING_KEY, "  ")).isEqualTo(BACKTEST_ROUTING_KEY);
    }

    @Test
    void deploymentMainScopeKeepsOriginalNames() {
        assertThat(LaneQueueNames.qualify(FETCH_QUEUE, LaneContext.MAIN_BETA_TRAFFIC_SCOPE_ID))
                .isEqualTo(FETCH_QUEUE);
        assertThat(LaneQueueNames.qualify(FETCH_QUEUE, LaneContext.PRODUCTION_MAIN_TRAFFIC_SCOPE_ID))
                .isEqualTo(FETCH_QUEUE);
        assertThat(LaneQueueNames.qualify(BACKTEST_QUEUE, " main-beta "))
                .isEqualTo(BACKTEST_QUEUE);
        assertThat(LaneQueueNames.qualify(BACKTEST_ROUTING_KEY, "stable"))
                .isEqualTo(BACKTEST_ROUTING_KEY);
    }

    @Test
    void ordinaryLaneAppendsScopeSuffix() {
        assertThat(LaneQueueNames.qualify(FETCH_QUEUE, "lane-a"))
                .isEqualTo("fetch.task.queue.domesticFetchService.lane-a");
        assertThat(LaneQueueNames.qualify(FETCH_ROUTING_KEY, "lane-a"))
                .isEqualTo("fetch.task.lane-a");
        assertThat(LaneQueueNames.qualify(BACKTEST_QUEUE, " lane-a "))
                .isEqualTo("backtest.queue.portfolio.lane-a");
        assertThat(LaneQueueNames.qualify(BACKTEST_ROUTING_KEY, "lane-a"))
                .isEqualTo("backtest.run.lane-a");
    }
}
