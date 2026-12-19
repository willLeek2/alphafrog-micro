package world.willfrog.alphafrogmicro.frontend.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import world.willfrog.alphafrogmicro.common.dao.agent.AdminFetchJobDao;
import world.willfrog.alphafrogmicro.common.dao.agent.AdminFetchTaskDao;
import world.willfrog.alphafrogmicro.common.fetchcontrol.FetchTaskEventType;
import world.willfrog.alphafrogmicro.common.pojo.agent.AdminFetchJob;
import world.willfrog.alphafrogmicro.common.pojo.agent.AdminFetchTask;

import java.time.OffsetDateTime;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Admin Fetch Job 计数器刷新服务。
 *
 * <p>刷新规则（impl-contract.md 第 4.4 节）：
 * <ul>
 *   <li>先 {@code SELECT ... FOR UPDATE} 锁住批次行，再按任务状态分组统计；</li>
 *   <li>{@code CANCELLING} 状态的任务计入 {@code running_count}（批次表没有单独的 cancelling 计数列）；</li>
 *   <li>只有批次处于非终态时才推导或更新状态；已终态（SUCCESS/FAILURE/PARTIAL_SUCCESS/CANCELLED/TIMEOUT）不覆盖；</li>
 *   <li>批次为 CANCELLING：没有未结束任务（pending=0 且 running（含 CANCELLING）=0）时收尾：
 *       {@code stop_reason='FAILURE_THRESHOLD'} → FAILURE，否则 CANCELLED；</li>
 *   <li>批次为 PENDING/RUNNING：全部任务结束后按成功/失败/超时数量推导终态：
 *       成功+失败(或超时) → PARTIAL_SUCCESS；全成功 → SUCCESS；无成功有失败 → FAILURE；
 *       无成功无失败有超时 → TIMEOUT；其余（全取消等）→ CANCELLED；</li>
 *   <li>刷新后状态有变化时写一条批次级 STATUS_CHANGED 事件（task_uuid 为空）。</li>
 * </ul>
 * </p>
 *
 * <p>本类用 {@link TransactionTemplate}（默认 REQUIRED 传播）：从已经开启事务的调用方（如结果处理）
 * 进来时加入同一个事务；从定时任务等无事务调用方进来时自己开启事务。锁批次行后再统计和更新。</p>
 */
@Service
@Slf4j
public class AdminFetchJobCounterService {

    private final AdminFetchJobDao adminFetchJobDao;
    private final AdminFetchTaskDao adminFetchTaskDao;
    private final FetchEventRecorder eventRecorder;
    private final TransactionTemplate transactionTemplate;

    public AdminFetchJobCounterService(AdminFetchJobDao adminFetchJobDao,
                                       AdminFetchTaskDao adminFetchTaskDao,
                                       FetchEventRecorder eventRecorder,
                                       PlatformTransactionManager transactionManager) {
        this.adminFetchJobDao = adminFetchJobDao;
        this.adminFetchTaskDao = adminFetchTaskDao;
        this.eventRecorder = eventRecorder;
        this.transactionTemplate = new TransactionTemplate(transactionManager);
    }

    /**
     * 刷新批次计数与状态（自己开事务或加入当前事务）。
     *
     * @param jobUuid 批次标识
     */
    public void refreshJobCounters(String jobUuid) {
        if (jobUuid == null || jobUuid.isBlank()) {
            return;
        }
        transactionTemplate.executeWithoutResult(status -> refreshJobCountersInTx(jobUuid));
    }

    /**
     * 在调用方已开启的事务里刷新批次计数（不新开事务）。要求调用方最终会提交/回滚该事务。
     */
    public void refreshJobCountersInTx(String jobUuid) {
        if (jobUuid == null || jobUuid.isBlank()) {
            return;
        }
        AdminFetchJob job = adminFetchJobDao.getByJobUuidForUpdate(jobUuid);
        if (job == null) {
            return;
        }
        if (FetchStatuses.isTerminalJobStatus(job.getStatus())) {
            // 已终态批次：冻结计数与状态，不再刷新（updateCounters 的 SQL 里也有同样保护）
            return;
        }

        List<Map<String, Object>> rows = adminFetchTaskDao.countStatusGroupByJobUuid(jobUuid);
        int pending = 0;
        int running = 0;
        int cancelling = 0;
        int success = 0;
        int failure = 0;
        int cancelled = 0;
        int timeout = 0;
        if (rows != null) {
            for (Map<String, Object> row : rows) {
                String status = stringValue(row, "status");
                int count = intValue(row, "count");
                if (status == null) {
                    continue;
                }
                switch (status) {
                    case FetchStatuses.PENDING -> pending += count;
                    case FetchStatuses.RUNNING -> running += count;
                    case FetchStatuses.CANCELLING -> cancelling += count;
                    case FetchStatuses.SUCCESS -> success += count;
                    case FetchStatuses.FAILURE -> failure += count;
                    case FetchStatuses.CANCELLED -> cancelled += count;
                    case FetchStatuses.TIMEOUT -> timeout += count;
                    default -> {
                        // 忽略未知状态
                    }
                }
            }
        }

        String newStatus = deriveStatus(job.getStatus(), job.getStopReason(), pending, running, cancelling, success, failure, cancelled, timeout);
        OffsetDateTime now = OffsetDateTime.now();
        OffsetDateTime finishedAt = FetchStatuses.isTerminalJobStatus(newStatus) ? now : null;
        int runningForCounter = running + cancelling;

        int updated = adminFetchJobDao.updateCounters(
                jobUuid, pending, runningForCounter, success, failure, cancelled, timeout, newStatus, now, finishedAt);
        if (updated == 0) {
            log.warn("刷新批次计数时 updateCounters 影响 0 行，可能批次已进入终态或被并发修改 jobUuid={}", jobUuid);
            return;
        }
        if (!Objects.equals(job.getStatus(), newStatus)) {
            Map<String, Object> payload = new LinkedHashMap<>();
            payload.put("from", job.getStatus());
            payload.put("to", newStatus);
            eventRecorder.record(jobUuid, null, null, FetchTaskEventType.STATUS_CHANGED, payload, null);
        }
    }

    /**
     * 根据任务统计和批次当前状态推导批次的新状态（纯函数，便于单元测试）。
     *
     * @return 批次应处于的状态（未变化时返回当前状态）
     */
    public static String deriveStatus(String jobStatus, String stopReason,
                                      int pending, int running, int cancelling,
                                      int success, int failure, int cancelled, int timeout) {
        boolean anyActive = pending > 0 || running > 0 || cancelling > 0;
        if (FetchStatuses.CANCELLING.equals(jobStatus)) {
            if (anyActive) {
                return FetchStatuses.CANCELLING;
            }
            return "FAILURE_THRESHOLD".equals(stopReason) ? FetchStatuses.FAILURE : FetchStatuses.CANCELLED;
        }
        if (!anyActive) {
            if (success > 0) {
                return (failure > 0 || timeout > 0) ? FetchStatuses.PARTIAL_SUCCESS : FetchStatuses.SUCCESS;
            }
            if (failure > 0) {
                return FetchStatuses.FAILURE;
            }
            if (timeout > 0) {
                return FetchStatuses.TIMEOUT;
            }
            return FetchStatuses.CANCELLED;
        }
        return jobStatus;
    }

    /**
     * 若任务属于某个批次则刷新该批次（旧 v1 单任务 jobUuid 为空不刷新）。
     */
    public void refreshJobCountersByTaskUuid(String taskUuid) {
        AdminFetchTask task = adminFetchTaskDao.getByTaskUuid(taskUuid);
        if (task != null && task.getJobUuid() != null) {
            refreshJobCounters(task.getJobUuid());
        }
    }

    private static String stringValue(Map<String, Object> row, String key) {
        Object v = row.get(key);
        if (v == null) {
            v = row.get(key.toUpperCase(java.util.Locale.ROOT));
        }
        if (v == null) {
            for (Map.Entry<String, Object> e : row.entrySet()) {
                if (e.getKey() != null && e.getKey().equalsIgnoreCase(key)) {
                    v = e.getValue();
                    break;
                }
            }
        }
        return v == null ? null : String.valueOf(v);
    }

    private static int intValue(Map<String, Object> row, String key) {
        Object v = row.get(key);
        if (v == null) {
            v = row.get(key.toUpperCase(java.util.Locale.ROOT));
        }
        if (v == null) {
            for (Map.Entry<String, Object> e : row.entrySet()) {
                if (e.getKey() != null && e.getKey().equalsIgnoreCase(key)) {
                    v = e.getValue();
                    break;
                }
            }
        }
        if (v instanceof Number n) {
            return n.intValue();
        }
        if (v != null) {
            try {
                return Integer.parseInt(v.toString().trim());
            } catch (NumberFormatException ignored) {
                return 0;
            }
        }
        return 0;
    }
}
