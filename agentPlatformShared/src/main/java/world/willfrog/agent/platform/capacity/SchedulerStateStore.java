package world.willfrog.agent.platform.capacity;

/**
 * 调度器全局状态的存储接口：新增暂停标记与跨图轮转轮次。
 *
 * <p>暂停判定是一条原子语句：计数、读库里的旧暂停标记、按三条规则算新标记、写回在同一句里完成。
 * 重启之后只能按库里那条事实继续判断，不能拿「当前数量低于高水位」重新起算。</p>
 */
public interface SchedulerStateStore {

    /** 读当前的全局容量状态；还没有记录时返回空。 */
    SchedulerCapacityState loadCapacity();

    /** 按作用域键读容量状态；还没有记录时返回空。 */
    SchedulerCapacityState loadCapacity(String scopeKey);

    /**
     * 判定并记录一次新增暂停状态。
     *
     * <p>计数在语句内部按本部署与本泳道的未完成工作项算，调用方不传数量。返回的是写库之后的
     * 实际状态与「这次有没有改变标记」。数量到高水位就暂停，暂停后只回落到低水位才恢复，
     * 落在两个水位之间保持原样。</p>
     *
     * @param deploymentId 本进程的部署标识，计数按它过滤运行行
     * @param laneTag      本进程的泳道标签；为空表示主环境
     */
    SchedulerPauseDecision decideAndRecord(String deploymentId, String laneTag,
                                           int highWatermark, int lowWatermark);

    /** 推进一步轮次并返回新的轮次号；数据库是轮次号的唯一权威。 */
    long advanceRound(SchedulerRoundScope scope);

    /** 读当前轮次号；还没有记录时返回 0。 */
    long currentRound(SchedulerRoundScope scope);
}
