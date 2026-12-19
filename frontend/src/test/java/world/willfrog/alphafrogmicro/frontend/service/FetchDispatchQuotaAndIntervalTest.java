package world.willfrog.alphafrogmicro.frontend.service;

import com.alibaba.fastjson2.JSONObject;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import world.willfrog.alphafrogmicro.common.dao.agent.AdminFetchAttemptDao;
import world.willfrog.alphafrogmicro.common.dao.agent.AdminFetchJobDao;
import world.willfrog.alphafrogmicro.common.dao.agent.AdminFetchTaskDao;
import world.willfrog.alphafrogmicro.common.fetchconfig.AdminFetchConfig;
import world.willfrog.alphafrogmicro.common.fetchcontrol.FetchTaskEventType;
import world.willfrog.alphafrogmicro.common.pojo.agent.AdminFetchAttempt;

import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Date;
import java.util.List;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * 阻塞项 1：批次派发额度（worker_threads 并发 + task_interval_ms 全批次共享最小间隔）与下一轮触发。
 *
 * <p>验证点：</p>
 * <ul>
 *   <li>额度用完时本轮立刻结束、不阻塞等待，剩余任务保持 PENDING，不写失败、不写失败计数/事件；</li>
 *   <li>某次尝试结束（结果处理完成）后，通过 fetchControlTaskScheduler 立刻触发下一轮补派，
 *       不需要等默认 30 秒一次的 PENDING 补偿扫描；</li>
 *   <li>task_interval_ms 是整批共享的相邻派发最小间隔，派发入口本身不睡眠；</li>
 *   <li>PENDING 补偿扫描和到期重试和普通派发共用同一份额度；到期重试只有真正认领成功
 *       （拿到并发名额且间隔已到）才清空 next_retry_at。</li>
 * </ul>
 */
class FetchDispatchQuotaAndIntervalTest {

    private static final class Harness {
        final String jobUuid;
        final FetchControlTestSupport.InMemoryDispatchState state;
        final AdminFetchJobDao jobDao;
        final AdminFetchTaskDao taskDao;
        final AdminFetchAttemptDao attemptDao;
        final FetchTaskClaimDao claimDao;
        final FetchTaskStatusService statusService = mock(FetchTaskStatusService.class);
        final List<String> sent = new ArrayList<>();
        final List<String> events = new ArrayList<>();
        final FetchControlService service;

        Harness(String jobUuid, int taskCount, ThreadPoolTaskScheduler scheduler) {
            this.jobUuid = jobUuid;
            this.state = new FetchControlTestSupport.InMemoryDispatchState(jobUuid, taskCount);
            this.jobDao = state.jobDao();
            this.taskDao = state.taskDao();
            this.attemptDao = state.attemptDao();
            this.claimDao = state.claimDao();
            AdminFetchConfig config = FetchControlTestSupport.configMock();
            Executor direct = Runnable::run;
            this.service = FetchControlTestSupport.newService(
                    jobDao, taskDao, attemptDao, FetchControlTestSupport.eventDaoMock(),
                    FetchControlTestSupport.eventRecorderMock(events),
                    mock(AdminFetchJobCounterService.class),
                    new FetchExecutionOptionsService(config),
                    FetchControlTestSupport.redisMock(), config,
                    FetchControlTestSupport.rabbitMock(sent), FetchControlTestSupport.rabbitConfig(),
                    claimDao, statusService, FetchControlTestSupport.auditMock(),
                    new FetchControlTestSupport.NoopTxManager(),
                    direct, direct, scheduler);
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
    void quotaFullEndsRoundWithoutFailuresOrCountersAndSchedulesNextRound() {
        ThreadPoolTaskScheduler scheduler = FetchControlTestSupport.schedulerMock();
        Harness h = new Harness("job-quota", 5, scheduler);

        long begin = System.currentTimeMillis();
        h.service.dispatchJob(h.jobUuid, 2, 0);
        long elapsed = System.currentTimeMillis() - begin;

        // 只派发 2 条（worker_threads=2）；本轮不睡眠、不等待
        assertEquals(2, h.state.attempts.size(), "并发额度 2 只能派发 2 条尝试");
        assertEquals(2, h.sent.size(), "只应入队 2 条消息");
        assertTrue(elapsed < 1000, "额度用完应立即返回，而不是等待；实际耗时 " + elapsed + "ms");

        // 剩余任务保持 PENDING，没有任何失败记录、失败事件或失败计数
        for (int i = 3; i <= 5; i++) {
            assertEquals("PENDING", h.state.tasksByUuid.get("task-" + i).getStatus(),
                    "未获得名额的任务应保持 PENDING: task-" + i);
        }
        for (AdminFetchAttempt a : h.state.attempts) {
            assertEquals("PENDING", a.getStatus());
        }
        assertTrue(h.events.stream().allMatch(FetchTaskEventType.DISPATCHED.name()::equals),
                "不应写入 FAILED 等失败事件，实际事件：" + h.events);
        verify(h.jobDao, never()).incrementFailureCounters(anyString(), any());
        verify(h.statusService, never()).updateStatus(any(), any(), any(), any(), any(), any());

        // 用调度器安排在允许的时间点跑下一轮（没有名额时使用短轮询兜底 1 秒，而不是 30 秒补偿扫描）
        ArgumentCaptor<Date> dateCaptor = ArgumentCaptor.forClass(Date.class);
        verify(scheduler, times(1)).schedule(any(Runnable.class), dateCaptor.capture());
        long delay = dateCaptor.getValue().getTime() - System.currentTimeMillis();
        assertTrue(delay >= 800 && delay <= 2000,
                "名额已满但间隔已到时，下一轮兜底延迟应在 1 秒左右，实际 " + delay + "ms");
    }

    @Test
    void slotReleaseTriggersNextRoundImmediatelyWithoutWaitingThirtySecondScan() throws Exception {
        ThreadPoolTaskScheduler scheduler = FetchControlTestSupport.realScheduler(2);
        try {
            Harness h = new Harness("job-refill", 3, scheduler);
            long begin = System.currentTimeMillis();
            h.service.dispatchJob(h.jobUuid, 1, 0);
            assertEquals(1, h.state.attempts.size(), "并发额度 1 第一轮只派发 1 条");

            // 第 1 条尝试成功结束：结果处理完成后应立即触发下一轮补派，不需要等 30 秒补偿扫描
            AdminFetchAttempt first = h.state.attempts.get(0);
            h.service.recordAttemptResult(successResult(first));
            waitUntil(() -> h.state.attempts.size() == 2, 2000,
                    "名额释放后 2 秒内应派发第 2 条，不应等默认 30 秒补偿扫描");
            long afterFirstRelease = System.currentTimeMillis() - begin;
            assertTrue(afterFirstRelease < 2000, "名额释放到下一轮派发耗时过长: " + afterFirstRelease + "ms");

            // 第 2 条尝试成功结束：再次立即补派第 3 条
            AdminFetchAttempt second = h.state.attempts.get(1);
            h.service.recordAttemptResult(successResult(second));
            waitUntil(() -> h.state.attempts.size() == 3, 2000,
                    "第 2 个名额释放后 2 秒内应派发第 3 条任务");

            assertEquals(3, h.sent.size(), "3 条任务都应入队");
            assertEquals(List.of("task-1", "task-2", "task-3"),
                    h.state.attempts.stream().map(AdminFetchAttempt::getTaskUuid).toList());
            assertEquals("SUCCESS", h.state.tasksByUuid.get("task-1").getStatus());
            assertEquals("SUCCESS", h.state.tasksByUuid.get("task-2").getStatus());
            assertTrue(System.currentTimeMillis() - begin < 5000,
                    "整个补派过程应远快于默认 30 秒补偿扫描周期");
        } finally {
            scheduler.shutdown();
        }
    }

    @Test
    void sharedIntervalThrottlesBatchAndDispatchRoundIsNonBlocking() throws Exception {
        int intervalMs = 400;
        ThreadPoolTaskScheduler scheduler = FetchControlTestSupport.realScheduler(2);
        try {
            Harness h = new Harness("job-interval", 4, scheduler);
            long begin = System.currentTimeMillis();
            // worker_threads=4 足够并发，但 task_interval_ms=400 是整批共享的相邻派发最小间隔
            h.service.dispatchJob(h.jobUuid, 4, intervalMs);
            long returnElapsed = System.currentTimeMillis() - begin;

            assertEquals(1, h.state.attempts.size(), "间隔未到时，一轮只能先派发第 1 条");
            assertTrue(returnElapsed < intervalMs,
                    "派发入口不能在间隔未到时睡眠/阻塞；间隔 " + intervalMs + "ms，实际返回耗时 " + returnElapsed + "ms");

            waitUntil(() -> h.state.attempts.size() == 4, 6000,
                    "调度器应在间隔到点后逐条补派完 4 条任务（整批共享 400ms 间隔）");
            List<AdminFetchAttempt> ordered = new ArrayList<>(h.state.attempts);
            ordered.sort(Comparator.comparing(AdminFetchAttempt::getCreatedAt));
            for (int i = 1; i < ordered.size(); i++) {
                long gap = Duration.between(ordered.get(i - 1).getCreatedAt(),
                        ordered.get(i).getCreatedAt()).toMillis();
                assertTrue(gap >= intervalMs,
                        "第 " + i + " 次相邻派发间隔应不小于 task_interval_ms=" + intervalMs
                                + "ms，实际相差 " + gap + "ms");
            }
            assertTrue(System.currentTimeMillis() - begin >= 3L * intervalMs,
                    "4 条任务按 400ms 间隔至少需要约 1.2 秒，而不是同一瞬间全发出去");
            assertEquals(4, h.sent.size());
        } finally {
            scheduler.shutdown();
        }
    }

    @Test
    void dispatchedAtUsesTimeAfterWaitingForJobRowLockSoNextDispatchStillRespectsInterval() {
        int intervalMs = 200;
        long simulatedLockWaitMs = 300;
        Harness h = new Harness("job-lock-wait", 2, FetchControlTestSupport.schedulerMock());
        AtomicInteger lockCalls = new AtomicInteger();
        AtomicLong waitFinishedAt = new AtomicLong();
        // 模拟 getByJobUuidForUpdate 等待批次行锁：第一次调用阻塞 300ms 再返回
        org.mockito.Mockito.when(h.jobDao.getByJobUuidForUpdate(h.jobUuid)).thenAnswer(inv -> {
            if (lockCalls.getAndIncrement() == 0) {
                try {
                    Thread.sleep(simulatedLockWaitMs);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                waitFinishedAt.set(System.currentTimeMillis());
            }
            return h.state.job;
        });

        h.service.dispatchJob(h.jobUuid, 4, intervalMs);

        assertEquals(1, h.state.attempts.size(),
                "第一条派发等待行锁 300ms 后才拿到锁并记录实际派发时间；紧接着的第二条派发"
                        + "与第一条实际间隔只有几毫秒，少于 task_interval_ms=200ms，必须被拒绝");
        assertEquals(1, h.sent.size(), "间隔未到时只能派发第一条任务");
        AdminFetchAttempt first = h.state.attempts.get(0);
        assertNotNull(first.getDispatchedAt());
        long dispatchedAtMillis = first.getDispatchedAt().toInstant().toEpochMilli();
        assertTrue(dispatchedAtMillis >= waitFinishedAt.get(),
                "dispatched_at 必须不早于等待批次行锁结束的时间（不能使用拿锁前取的时间）："
                        + "dispatched_at=" + dispatchedAtMillis + "，等待结束=" + waitFinishedAt.get());
        assertEquals("PENDING", h.state.tasksByUuid.get("task-2").getStatus(),
                "第二条任务应保持 PENDING，等待下一轮派发");
        verify(h.jobDao, times(2)).getByJobUuidForUpdate(h.jobUuid);
    }

    @Test
    void pendingCompensationScanSharesQuotaAndInterval() throws Exception {
        Harness h = new Harness("job-comp", 5, FetchControlTestSupport.schedulerMock());
        h.state.job.setExecutionOptions("{\"workerThreads\":2,\"taskIntervalMs\":300}");

        long begin = System.currentTimeMillis();
        h.service.runPendingCompensationScan();
        long firstElapsed = System.currentTimeMillis() - begin;
        assertEquals(1, h.state.attempts.size(), "补偿扫描一轮也受间隔约束，只派发 1 条");
        assertTrue(firstElapsed < 300, "补偿扫描不能阻塞等待间隔；实际耗时 " + firstElapsed + "ms");

        Thread.sleep(330);
        h.service.runPendingCompensationScan();
        assertEquals(2, h.state.attempts.size(), "间隔到点后第二轮补偿扫描再派发 1 条");

        Thread.sleep(330);
        h.service.runPendingCompensationScan();
        assertEquals(2, h.state.attempts.size(),
                "并发名额已满（2 条 PENDING 尝试）时补偿扫描不能再派发");
        for (int i = 3; i <= 5; i++) {
            assertEquals("PENDING", h.state.tasksByUuid.get("task-" + i).getStatus());
        }
        assertTrue(h.events.stream().allMatch(FetchTaskEventType.DISPATCHED.name()::equals),
                "额度不足不应写失败事件：" + h.events);
    }

    @Test
    void dueRetrySharesQuotaAndIntervalAndClearsNextRetryAtOnlyAfterClaim() throws Exception {
        Harness h = new Harness("job-retry", 4, FetchControlTestSupport.schedulerMock());
        h.state.job.setExecutionOptions("{\"workerThreads\":1,\"taskIntervalMs\":250}");
        OffsetDateTime past = OffsetDateTime.now().minusSeconds(5);
        AdminFetchAttempt old1 = FetchControlTestSupport.attempt("old-attempt-1", "task-1", h.jobUuid, 1, "FAILURE");
        old1.setNextRetryAt(past);
        old1.setCreatedAt(past);
        old1.setDispatchedAt(past);
        AdminFetchAttempt old2 = FetchControlTestSupport.attempt("old-attempt-2", "task-2", h.jobUuid, 1, "FAILURE");
        old2.setNextRetryAt(past);
        old2.setCreatedAt(past);
        old2.setDispatchedAt(past);
        h.state.addExistingAttempt(old1);
        h.state.addExistingAttempt(old2);

        // 第一次到期重试：task-1 拿到唯一名额并清空 next_retry_at；task-2 因名额满保留 next_retry_at
        h.service.runDueRetries();
        assertEquals(3, h.state.attempts.size(), "应新增 1 条重试尝试（task-1 的 attempt_no=2）");
        assertNull(old1.getNextRetryAt(), "task-1 成功认领后应清空 next_retry_at");
        assertNotNull(old2.getNextRetryAt(), "task-2 没拿到额度，next_retry_at 必须保留");
        AdminFetchAttempt new1 = h.state.attempts.stream()
                .filter(a -> "task-1".equals(a.getTaskUuid()) && a.getAttemptNo() == 2).findFirst().orElse(null);
        assertNotNull(new1, "task-1 应创建 attempt_no=2 的重试尝试");
        assertEquals("PENDING", new1.getStatus());
        assertEquals(1, h.sent.size());

        // 模拟 task-1 新尝试成功结束：名额空出来，但间隔还没到（刚刚派发过）
        new1.setStatus("SUCCESS");
        h.state.tasksByUuid.get("task-1").setStatus("SUCCESS");
        h.service.runDueRetries();
        assertEquals(3, h.state.attempts.size(),
                "间隔未到时到期重试不能抢跑创建新尝试");
        assertNotNull(old2.getNextRetryAt(), "间隔未到/未认领成功时不能清空 task-2 的 next_retry_at");
        assertEquals("PENDING", h.state.tasksByUuid.get("task-2").getStatus());

        // 等间隔过去后再次扫描：task-2 被认领并清空 next_retry_at
        Thread.sleep(280);
        h.service.runDueRetries();
        assertEquals(4, h.state.attempts.size(), "间隔到点后应创建 task-2 的重试尝试");
        assertNull(old2.getNextRetryAt(), "task-2 真正认领成功后应清空 next_retry_at");
        AdminFetchAttempt new2 = h.state.attempts.stream()
                .filter(a -> "task-2".equals(a.getTaskUuid()) && a.getAttemptNo() == 2).findFirst().orElse(null);
        assertNotNull(new2, "task-2 应创建 attempt_no=2 的重试尝试");
        assertEquals("FAILURE", old1.getStatus());
        assertEquals("FAILURE", old2.getStatus());
    }
}
