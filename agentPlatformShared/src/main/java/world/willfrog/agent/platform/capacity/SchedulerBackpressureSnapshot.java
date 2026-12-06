package world.willfrog.agent.platform.capacity;

import java.time.OffsetDateTime;

/**
 * 背压的一次读数，各项分开报。
 *
 * <p>这些数不是相加关系：一个工作项可以在执行中、可以只有内存里的一条提示、也可以只有数据库里的一行，
 * 所以「数据库未完成数」不等于另外几个数之和，也不能拿其中一个去代表其余几个。</p>
 *
 * @param unfinishedWorkItemsInDb 数据库里未完成的工作项数量（全局，唯一的领取权来源）
 * @param hintQueueDepth          内存提示队列里的元素个数（可丢、可重复）
 * @param reservedNotEnqueued     已经预留但还没入队的数量
 * @param perRunUnfinishedLimit   每个 Run 的未完成工作项上限
 * @param maxUnfinishedPerRun     当前所有 Run 里未完成工作项最多的那个数量
 * @param laneUnfinished          本泳道未完成工作项数；取不到时为 null
 * @param laneAddPaused           本泳道容量行的暂停标记；没有判定或取不到时为 null（未知）
 * @param takenAt                 读数时刻
 */
public record SchedulerBackpressureSnapshot(
        int unfinishedWorkItemsInDb,
        int hintQueueDepth,
        int reservedNotEnqueued,
        int perRunUnfinishedLimit,
        int maxUnfinishedPerRun,
        Integer laneUnfinished,
        Boolean laneAddPaused,
        OffsetDateTime takenAt) {

    public String describe() {
        String lane = laneUnfinished == null
                ? "，本泳道未完成 未知"
                : "，本泳道未完成 " + laneUnfinished
                        + "（暂停标记 " + (laneAddPaused == null ? "未知" : laneAddPaused ? "暂停" : "新增")
                        + "）";
        return "数据库未完成工作项 " + unfinishedWorkItemsInDb
                + "，提示队列 " + hintQueueDepth
                + "，已预留未入队 " + reservedNotEnqueued
                + "，每个 Run 上限 " + perRunUnfinishedLimit
                + "（当前最多 " + maxUnfinishedPerRun + "）"
                + lane;
    }
}
