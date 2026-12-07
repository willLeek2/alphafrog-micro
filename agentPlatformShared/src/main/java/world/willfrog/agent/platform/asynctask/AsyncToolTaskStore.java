package world.willfrog.agent.platform.asynctask;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;

/**
 * 编排调度存储包里的异步任务语义接口。
 *
 * <p>调用方只说「登记一条任务」「领到期任务」「按持有权写终态」「取消运行时留下停机意图」，
 * 不自己拼部署标识、泳道或表名。</p>
 */
public interface AsyncToolTaskStore {

    Optional<AsyncToolTask> findByJobId(long jobId);

    /** 同一运行、同一工作项下某种工具的失败任务行，供修复判重与次数派生。 */
    List<AsyncToolTask> listFailedByWorkItem(String runId, Long workItemId, String toolName, int limit);

    /** 取消一笔运行：把该运行所有未完结任务标成已取消并留下待停止意图；时间取数据库时钟。 */
    int requestStopByRun(String runId);

    /** 扫描本部署、本泳道的待停止或停机重试到期任务；泳道为空表示主泳道。 */
    List<AsyncToolTask> scanStopDue(String deploymentId, String laneTag, OffsetDateTime now,
                                    long afterJobId, int limit);

    /** 抢占停机动作；返回空表示别的实例已持有。 */
    Optional<AsyncToolTask> claimStop(long jobId, String owner, OffsetDateTime now,
                                      OffsetDateTime leaseUntil);

    /** 沙箱已确认停机。 */
    boolean finishStop(long jobId, String owner, long claimEpoch, String taskId);

    /** 停机无需继续：没有外部作业、或身份对不上不再重试；原因留在最后错误里。 */
    boolean abandonStop(long jobId, String owner, long claimEpoch, String reason);

    /** 停机失败，记录次数与最后错误，等待下一次重试。 */
    boolean retryStop(long jobId, String owner, long claimEpoch, OffsetDateTime nextPollAt,
                      String lastError);
}
