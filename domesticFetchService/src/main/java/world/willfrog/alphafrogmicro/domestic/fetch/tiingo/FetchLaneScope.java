package world.willfrog.alphafrogmicro.domestic.fetch.tiingo;

import world.willfrog.alphafrogmicro.common.lane.LaneContext;

import java.util.function.Supplier;

/**
 * 定时任务和 Rabbit 消费线程进入采集前写入泳道范围，结束时恢复。
 */
public final class FetchLaneScope {

    private FetchLaneScope() {
    }

    public static void run(String trafficScopeId, Runnable action) {
        call(trafficScopeId, () -> {
            action.run();
            return null;
        });
    }

    public static <T> T call(String trafficScopeId, Supplier<T> action) {
        String previous = LaneContext.trafficScopeId();
        try {
            if (trafficScopeId != null && !trafficScopeId.isBlank()) {
                LaneContext.setTrafficScopeId(trafficScopeId);
            }
            return action.get();
        } finally {
            LaneContext.restore(previous);
        }
    }
}
