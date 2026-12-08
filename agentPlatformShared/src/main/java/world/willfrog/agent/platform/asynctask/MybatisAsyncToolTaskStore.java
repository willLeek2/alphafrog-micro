package world.willfrog.agent.platform.asynctask;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import world.willfrog.agent.platform.mapper.AsyncToolTaskMapper;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Optional;

/**
 * 异步工具任务存储包的默认实现。
 *
 * <p>写路径一律按持有实例与领取轮次做条件更新；影响 0 行表示调用方已经失去推进权，
 * 这里只返回 false，不重试、不改写。</p>
 */
@Service
@RequiredArgsConstructor
public class MybatisAsyncToolTaskStore implements AsyncToolTaskStore {

    private final AsyncToolTaskMapper mapper;

    @Override
    public Optional<AsyncToolTask> findByJobId(long jobId) {
        positive(jobId);
        return Optional.ofNullable(mapper.findByJobId(jobId));
    }

    @Override
    public List<AsyncToolTask> listRecentByNodeAttempt(String runId, int planGeneration, String nodeId,
                                                       int nodeAttempt, String toolName, int limit) {
        required(runId, "运行编号");
        required(nodeId, "节点标识");
        required(toolName, "工具名");
        if (planGeneration < 0 || nodeAttempt < 0 || limit < 1 || limit > 1000) {
            throw new IllegalArgumentException("节点尝试任务行分页参数无效");
        }
        return mapper.listRecentByNodeAttempt(runId, planGeneration, nodeId, nodeAttempt, toolName, limit);
    }

    @Override
    public List<AsyncToolTask> listRecentByNodeAttemptAllTools(String runId, int planGeneration,
                                                               String nodeId, int nodeAttempt, int limit) {
        required(runId, "运行编号");
        required(nodeId, "节点标识");
        if (planGeneration < 0 || nodeAttempt < 0 || limit < 1 || limit > 1000) {
            throw new IllegalArgumentException("节点尝试任务行分页参数无效");
        }
        return mapper.listRecentByNodeAttemptAllTools(runId, planGeneration, nodeId, nodeAttempt, limit);
    }

    @Override
    public int requestStopByRun(String runId) {
        required(runId, "运行编号");
        return mapper.requestStopByRun(runId);
    }

    @Override
    public List<AsyncToolTask> scanStopDue(String deploymentId, String laneTag, OffsetDateTime now,
                                           long afterJobId, int limit) {
        required(deploymentId, "部署标识");
        if (now == null || afterJobId < 0 || limit < 1 || limit > 1000) {
            throw new IllegalArgumentException("停机扫描参数无效");
        }
        return mapper.scanStopDue(deploymentId, laneTag, now, afterJobId, limit);
    }

    @Override
    public Optional<AsyncToolTask> claimStop(long jobId, String owner, OffsetDateTime now,
                                             OffsetDateTime leaseUntil) {
        positive(jobId);
        required(owner, "持有实例");
        requireLease(now, leaseUntil);
        if (mapper.claimStop(jobId, owner, leaseUntil, now) != 1) {
            return Optional.empty();
        }
        return findByJobId(jobId);
    }

    @Override
    public boolean finishStop(long jobId, String owner, long claimEpoch, String taskId) {
        positive(jobId);
        required(owner, "持有实例");
        return mapper.finishStop(jobId, owner, claimEpoch, taskId) == 1;
    }

    @Override
    public boolean abandonStop(long jobId, String owner, long claimEpoch, String reason) {
        positive(jobId);
        required(owner, "持有实例");
        required(reason, "停机收尾原因");
        String bounded = reason.length() > 512 ? reason.substring(0, 512) : reason;
        return mapper.abandonStop(jobId, owner, claimEpoch, bounded) == 1;
    }

    @Override
    public boolean retryStop(long jobId, String owner, long claimEpoch,
                             OffsetDateTime nextPollAt, String lastError) {
        positive(jobId);
        required(owner, "持有实例");
        required(lastError, "停机失败原因");
        if (nextPollAt == null || nextPollAt.isBefore(OffsetDateTime.now())) {
            throw new IllegalArgumentException("停机重试时刻必须晚于现在");
        }
        String bounded = lastError.length() > 512 ? lastError.substring(0, 512) : lastError;
        return mapper.retryStop(jobId, owner, claimEpoch, nextPollAt, bounded) == 1;
    }

    private static void requireLease(OffsetDateTime now, OffsetDateTime leaseUntil) {
        if (now == null || leaseUntil == null || !leaseUntil.isAfter(now)) {
            throw new IllegalArgumentException("任务租期必须晚于领取时刻");
        }
    }

    private static void positive(long jobId) {
        if (jobId <= 0) {
            throw new IllegalArgumentException("任务编号必须为正数");
        }
    }

    private static void required(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + "不能为空");
        }
    }
}
