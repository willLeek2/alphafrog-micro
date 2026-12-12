package world.willfrog.agent.platform.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import world.willfrog.agent.platform.asynctask.AsyncToolTask;

import java.time.OffsetDateTime;
import java.util.List;

/**
 * 异步工具任务表的 SQL 入口。
 *
 * <p>所有推进都带持有实例与领取轮次条件，影响 0 行表示调用方已经失去推进权，
 * 不得再写库。到期扫描直接读本表的部分索引，不再依赖 Redis 到期索引。</p>
 */
@Mapper
public interface AsyncToolTaskMapper {

    AsyncToolTask findByJobId(@Param("jobId") long jobId);

    /**
     * 同一次节点尝试下某种工具的任务行，最新在前，供修复回合与判重计算使用。
     *
     * <p>范围用运行、计划代际、节点与节点尝试四元组经等待组关联：工作项主键按分段自增，
     * 用工作项编号查不到前序分段的任务行。</p>
     */
    List<AsyncToolTask> listRecentByNodeAttempt(@Param("runId") String runId,
                                                @Param("planGeneration") int planGeneration,
                                                @Param("nodeId") String nodeId,
                                                @Param("nodeAttempt") int nodeAttempt,
                                                @Param("toolName") String toolName,
                                                @Param("limit") int limit);

    /** 同一次节点尝试下全部工具的任务行，最新在前；修复回合判轮次用。 */
    List<AsyncToolTask> listRecentByNodeAttemptAllTools(@Param("runId") String runId,
                                                        @Param("planGeneration") int planGeneration,
                                                        @Param("nodeId") String nodeId,
                                                        @Param("nodeAttempt") int nodeAttempt,
                                                        @Param("limit") int limit);

    /** 取消一笔运行时，把该运行所有未完结任务标成待停止；同一事务内调用。时间取数据库时钟。 */
    int requestStopByRun(@Param("runId") String runId);

    /** 扫描本部署、本泳道的待停止或停机重试到期任务。 */
    List<AsyncToolTask> scanStopDue(@Param("deploymentId") String deploymentId,
                                    @Param("laneTag") String laneTag,
                                    @Param("now") OffsetDateTime now,
                                    @Param("afterJobId") long afterJobId,
                                    @Param("limit") int limit);

    /** 抢占停机动作；复用任务租约，避免和轮询同时推进同一行。 */
    int claimStop(@Param("jobId") long jobId,
                  @Param("owner") String owner,
                  @Param("leaseUntil") OffsetDateTime leaseUntil,
                  @Param("now") OffsetDateTime now);

    /** 沙箱已确认停机，停止状态收尾；回查到的任务编号随收尾写回任务行。 */
    int finishStop(@Param("jobId") long jobId,
                   @Param("owner") String owner,
                   @Param("claimEpoch") long claimEpoch,
                   @Param("taskId") String taskId);

    /**
     * 停机无需继续：没有外部作业、或身份对不上不再重试。停机收尾并把原因留在最后错误里。
     */
    int abandonStop(@Param("jobId") long jobId,
                    @Param("owner") String owner,
                    @Param("claimEpoch") long claimEpoch,
                    @Param("reason") String reason);

    /** 停机失败，记录次数与最后错误，等待下一次重试。 */
    int retryStop(@Param("jobId") long jobId,
                  @Param("owner") String owner,
                  @Param("claimEpoch") long claimEpoch,
                  @Param("nextPollAt") OffsetDateTime nextPollAt,
                  @Param("lastError") String lastError);
}
