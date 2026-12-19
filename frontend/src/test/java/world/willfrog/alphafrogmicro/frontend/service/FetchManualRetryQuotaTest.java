package world.willfrog.alphafrogmicro.frontend.service;

import com.alibaba.fastjson2.JSONObject;
import org.junit.jupiter.api.Test;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import world.willfrog.alphafrogmicro.common.dao.agent.AdminFetchAttemptDao;
import world.willfrog.alphafrogmicro.common.dao.agent.AdminFetchJobDao;
import world.willfrog.alphafrogmicro.common.dao.agent.AdminFetchTaskDao;
import world.willfrog.alphafrogmicro.common.fetchconfig.AdminFetchConfig;
import world.willfrog.alphafrogmicro.common.pojo.agent.AdminFetchAttempt;
import world.willfrog.alphafrogmicro.common.pojo.agent.AdminFetchJob;
import world.willfrog.alphafrogmicro.common.pojo.agent.AdminFetchTask;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * 预审补充：人工重试（单任务 retryTasks 与终态批次 retryJobFailures）也必须和普通派发、补偿扫描、
 * 到期重试共用同一份 worker_threads 并发名额与 task_interval_ms 间隔额度。
 *
 * <p>实现方式：人工重试在事务里创建 PENDING 尝试时 dispatched_at 保持 NULL（表示尚未派发），
 * 不占并发名额；随后走统一的 runDispatchRound → claimExistingAttempt 事务（锁批次行）检查额度，
 * 拿到名额才写入 dispatched_at 并记录实际派发时间。终态批次保持终态不变，只补派人工重试尝试。</p>
 */
class FetchManualRetryQuotaTest {

    private static final class Harness {
        final String jobUuid;
        final FetchControlTestSupport.InMemoryDispatchState state;
        final AdminFetchJobDao jobDao;
        final AdminFetchTaskDao taskDao;
        final AdminFetchAttemptDao attemptDao;
        final FetchTaskStatusService statusService = mock(FetchTaskStatusService.class);
        final List<String> sent = new ArrayList<>();
        final FetchControlService service;

        Harness(String jobUuid, int taskCount, ThreadPoolTaskScheduler scheduler, int workerThreads, int intervalMs) {
            this.jobUuid = jobUuid;
            this.state = new FetchControlTestSupport.InMemoryDispatchState(jobUuid, taskCount);
            this.jobDao = state.jobDao();
            this.taskDao = state.taskDao();
            this.attemptDao = state.attemptDao();
            // 终态批次：SUCCESS/FAILURE 等；worker_threads / task_interval_ms 放在批次执行参数快照里
            this.state.job.setStatus("FAILURE");
            OffsetDateTime finishedAt = OffsetDateTime.now().minusMinutes(5);
            this.state.job.setFinishedAt(finishedAt);
            this.state.job.setStopReason(FetchControlService.STOP_REASON_FAILURE_THRESHOLD);
            this.state.job.setStopTrigger(FetchControlService.STOP_TRIGGER_CONSECUTIVE);
            this.state.job.setStoppedAt(finishedAt.minusSeconds(1));
            this.state.job.setCancelMode("GRACEFUL");
            this.state.job.setCancelRequestedBy("admin");
            this.state.job.setCancelRequestedAt(finishedAt.minusSeconds(2));
            this.state.job.setExecutionOptions("{\"workerThreads\":" + workerThreads
                    + ",\"taskIntervalMs\":" + intervalMs + "}");
            AdminFetchConfig config = FetchControlTestSupport.configMock();
            FetchEventRecorder eventRecorder = FetchControlTestSupport.eventRecorderMock(new ArrayList<>());
            AdminFetchJobCounterService counterService = new AdminFetchJobCounterService(
                    jobDao, taskDao, eventRecorder, new FetchControlTestSupport.NoopTxManager());
            this.service = FetchControlTestSupport.newService(
                    jobDao, taskDao, attemptDao, FetchControlTestSupport.eventDaoMock(), eventRecorder,
                    counterService, new FetchExecutionOptionsService(config),
                    FetchControlTestSupport.redisMock(), config,
                    FetchControlTestSupport.rabbitMock(sent), FetchControlTestSupport.rabbitConfig(),
                    state.claimDao(), statusService, FetchControlTestSupport.auditMock(),
                    new FetchControlTestSupport.NoopTxManager(), Runnable::run, Runnable::run, scheduler);
        }

        void markTasksFailedWithOldAttempts(int count) {
            OffsetDateTime past = OffsetDateTime.now().minusSeconds(5);
            for (int i = 1; i <= count; i++) {
                String taskUuid = "task-" + i;
                AdminFetchTask task = state.tasksByUuid.get(taskUuid);
                task.setStatus("FAILURE");
                task.setFinishedAt(OffsetDateTime.now().minusMinutes(5));
                AdminFetchAttempt old = FetchControlTestSupport.attempt("old-" + i, taskUuid, jobUuid, 1, "FAILURE");
                old.setCreatedAt(past);
                old.setDispatchedAt(past);
                state.addExistingAttempt(old);
            }
        }
    }

    private static void waitUntil(BooleanSupplier condition, long timeoutMillis, String message) throws Exception {
        long deadline = System.currentTimeMillis() + timeoutMillis;
        while (System.currentTimeMillis() < deadline) {
            if (condition.getAsBoolean()) {
                return;
            }
            Thread.sleep(20);
        }
        assertTrue(condition.getAsBoolean(), message);
    }

    private static JSONObject successResult(AdminFetchAttempt attempt) {
        JSONObject payload = new JSONObject();
        payload.put("attempt_uuid", attempt.getAttemptUuid());
        payload.put("task_uuid", attempt.getTaskUuid());
        payload.put("attempt_no", attempt.getAttemptNo());
        payload.put("status", "success");
        payload.put("fetched_items_count", 1);
        payload.put("completion_status", "COMPLETE");
        return payload;
    }

    @Test
    void manualRetrySharesWorkerThreadsQuotaAndSlotReleaseTriggersNextRoundWithoutThirtySecondScan() throws Exception {
        ThreadPoolTaskScheduler scheduler = FetchControlTestSupport.realScheduler(2);
        try {
            Harness h = new Harness("job-manual-quota", 2, scheduler, 1, 0);
            h.markTasksFailedWithOldAttempts(2);

            h.service.retryJobFailures(h.jobUuid, "admin");

            // worker_threads=1：两条人工重试尝试只立即派发第一条，第二条保持 PENDING 且尚未派发（不占名额）
            assertEquals(1, h.sent.size(), "worker_threads=1 时两条人工重试不能同时入队");
            AdminFetchAttempt firstNew = h.state.attempts.stream()
                    .filter(a -> "task-1".equals(a.getTaskUuid()) && a.getAttemptNo() == 2).findFirst().orElse(null);
            AdminFetchAttempt secondNew = h.state.attempts.stream()
                    .filter(a -> "task-2".equals(a.getTaskUuid()) && a.getAttemptNo() == 2).findFirst().orElse(null);
            assertNotNull(firstNew);
            assertNotNull(secondNew);
            assertNotNull(firstNew.getDispatchedAt(), "第一条拿到名额后应写入实际派发时间");
            assertNull(secondNew.getDispatchedAt(), "第二条未拿到名额，dispatched_at 应保持 NULL");
            assertEquals("PENDING", secondNew.getStatus());

            // 第一条成功结束：结果处理完成后应立即触发下一轮补派第二条，不需要等 30 秒补偿扫描
            h.service.recordAttemptResult(successResult(firstNew));
            long begin = System.currentTimeMillis();
            waitUntil(() -> h.sent.size() == 2, 2000,
                    "终态批次第一条人工重试结束后，应在 2 秒内补派第二条（不等 30 秒补偿扫描）");
            assertNotNull(secondNew.getDispatchedAt(), "第二条补派成功后应写入实际派发时间");
            assertTrue(System.currentTimeMillis() - begin < 2000);
            // 批次保持终态与终态字段不变
            assertEquals("FAILURE", h.state.job.getStatus());
            assertEquals(FetchControlService.STOP_REASON_FAILURE_THRESHOLD, h.state.job.getStopReason());
        } finally {
            scheduler.shutdown();
        }
    }

    @Test
    void manualRetrySharesTaskIntervalAcrossAdjacentDispatches() throws Exception {
        int intervalMs = 250;
        ThreadPoolTaskScheduler scheduler = FetchControlTestSupport.realScheduler(2);
        try {
            Harness h = new Harness("job-manual-interval", 2, scheduler, 4, intervalMs);
            h.markTasksFailedWithOldAttempts(2);

            long begin = System.currentTimeMillis();
            h.service.retryJobFailures(h.jobUuid, "admin");

            // 并发额度足够（4），但 task_interval_ms=250 整批共享：第一条先派发，第二条要等间隔到点
            assertEquals(1, h.sent.size(), "间隔未到时一轮只能先派发第一条人工重试尝试");
            assertTrue(System.currentTimeMillis() - begin < 1000, "人工重试入口不应阻塞等待间隔");
            waitUntil(() -> h.sent.size() == 2, 3000, "调度器应在间隔到点后补派第二条人工重试尝试");
            AdminFetchAttempt firstNew = h.state.attempts.stream()
                    .filter(a -> "task-1".equals(a.getTaskUuid()) && a.getAttemptNo() == 2).findFirst().orElse(null);
            AdminFetchAttempt secondNew = h.state.attempts.stream()
                    .filter(a -> "task-2".equals(a.getTaskUuid()) && a.getAttemptNo() == 2).findFirst().orElse(null);
            assertNotNull(firstNew);
            assertNotNull(secondNew);
            assertNotNull(firstNew.getDispatchedAt());
            assertNotNull(secondNew.getDispatchedAt());
            long gap = Duration.between(firstNew.getDispatchedAt(), secondNew.getDispatchedAt()).toMillis();
            assertTrue(gap >= intervalMs,
                    "相邻两次人工重试派发的 dispatched_at 间隔应不小于 task_interval_ms=" + intervalMs + "ms，实际 " + gap + "ms");
        } finally {
            scheduler.shutdown();
        }
    }

    @Test
    void manualRetryClaimRecordsDispatchTimeAfterWaitingForJobRowLock() {
        Harness h = new Harness("job-manual-lock-wait", 1, FetchControlTestSupport.schedulerMock(), 4, 0);
        AdminFetchTask t1 = h.state.tasksByUuid.get("task-1");
        t1.setStatus("PENDING");
        t1.setFinishedAt(null);
        AdminFetchAttempt queued = FetchControlTestSupport.attempt(
                "manual-lock-wait", "task-1", h.jobUuid, 2, "PENDING");
        queued.setDispatchedAt(null);
        h.state.addExistingAttempt(queued);

        AtomicLong waitFinishedAt = new AtomicLong();
        // 模拟 claimExistingAttempt 里的 getByJobUuidForUpdate 等待批次行锁 300ms
        org.mockito.Mockito.when(h.jobDao.getByJobUuidForUpdate(h.jobUuid)).thenAnswer(inv -> {
            try {
                Thread.sleep(300);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            waitFinishedAt.set(System.currentTimeMillis());
            return h.state.job;
        });

        long begin = System.currentTimeMillis();
        h.service.enqueueExistingAttemptAsync("manual-lock-wait", "manual_retry");

        assertEquals(1, h.sent.size(), "等锁结束后人工重试尝试应正常派发");
        assertNotNull(queued.getDispatchedAt());
        long dispatchedAtMillis = queued.getDispatchedAt().toInstant().toEpochMilli();
        assertTrue(dispatchedAtMillis >= waitFinishedAt.get(),
                "人工重试尝试的 dispatched_at 必须不早于等待批次行锁结束的时间："
                        + "dispatched_at=" + dispatchedAtMillis + "，等待结束=" + waitFinishedAt.get());
        assertTrue(System.currentTimeMillis() - begin >= 250,
                "测试应确实模拟了约 300ms 的等待行锁耗时");
    }

    @Test
    void pendingCompensationScanPicksUpUndispatchedManualRetryOnTerminalJob() {
        Harness h = new Harness("job-manual-scan", 1, FetchControlTestSupport.schedulerMock(), 4, 0);
        AdminFetchTask t1 = h.state.tasksByUuid.get("task-1");
        t1.setStatus("PENDING");
        t1.setFinishedAt(null);
        AdminFetchAttempt old = FetchControlTestSupport.attempt("old-1", "task-1", h.jobUuid, 1, "FAILURE");
        h.state.addExistingAttempt(old);
        AdminFetchAttempt queued = FetchControlTestSupport.attempt("manual-queued", "task-1", h.jobUuid, 2, "PENDING");
        queued.setDispatchedAt(null);
        h.state.addExistingAttempt(queued);
        h.state.job.setPendingCount(1);

        h.service.runPendingCompensationScan();

        assertEquals(1, h.sent.size(), "补偿扫描应兜底派发终态批次里尚未派发的人工重试尝试");
        assertNotNull(queued.getDispatchedAt(), "兜底派发成功后应记录实际派发时间");
        assertEquals("FAILURE", h.state.job.getStatus(), "终态批次保持终态不变");
    }

    @Test
    void manualRetryAttemptWhoseTaskIsNoLongerPendingIsNotDispatched() {
        Harness h = new Harness("job-manual-stale", 1, FetchControlTestSupport.schedulerMock(), 4, 0);
        AdminFetchTask t1 = h.state.tasksByUuid.get("task-1");
        t1.setStatus("CANCELLED");
        AdminFetchAttempt queued = FetchControlTestSupport.attempt("manual-stale", "task-1", h.jobUuid, 2, "PENDING");
        queued.setDispatchedAt(null);
        h.state.addExistingAttempt(queued);

        h.service.runPendingCompensationScan();

        assertEquals(0, h.sent.size(), "任务已不是 PENDING，不应派发");
        assertNull(queued.getDispatchedAt());
    }
}
