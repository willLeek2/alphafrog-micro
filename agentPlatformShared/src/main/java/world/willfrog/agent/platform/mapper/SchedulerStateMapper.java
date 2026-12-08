package world.willfrog.agent.platform.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import world.willfrog.agent.platform.capacity.SchedulerCapacityState;

/**
 * 调度器全局状态的 SQL 入口：全局新增暂停状态与跨图轮转轮次。
 *
 * <p>这两张表都只有一条记录（作用域是主键），写入都是条件之外的单条更新，读到的值就是权威。</p>
 */
@Mapper
public interface SchedulerStateMapper {

    SchedulerCapacityState loadCapacityState(@Param("scopeKey") String scopeKey);

    /**
     * 按本部署与本泳道计数，判定并记录一次新增暂停状态，返回写库之后的那一行。
     *
     * <p>计数、读旧标记、算新标记、写回在同一句里完成；同一作用域键上的并发判定由数据库行锁
     * 串行，后到者看到前者的结果。作用域行不存在时按插入分支自动建行。</p>
     *
     * @param scopeKey      作用域键：GLOBAL 或 LANE:&lt;泳道标签&gt;
     * @param deploymentId  本进程的部署标识
     * @param laneTag       本进程的泳道标签；为空表示主环境
     * @param highWatermark 高水位
     * @param lowWatermark  低水位
     */
    SchedulerCapacityState decideAndRecord(@Param("scopeKey") String scopeKey,
                                           @Param("deploymentId") String deploymentId,
                                           @Param("laneTag") String laneTag,
                                           @Param("highWatermark") int highWatermark,
                                           @Param("lowWatermark") int lowWatermark);

    /** 轮次加一并返回新的轮次号。 */
    Long advanceRound(@Param("scopeKey") String scopeKey);

    /** 读当前轮次号；没有种子行时返回 {@code null}，由调用方失败关闭。 */
    Long currentRound(@Param("scopeKey") String scopeKey);
}
