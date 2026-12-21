package world.willfrog.alphafrogmicro.frontend.service;

import com.alibaba.fastjson2.JSONObject;
import org.junit.jupiter.api.Test;
import world.willfrog.alphafrogmicro.common.dao.agent.AdminFetchAttemptDao;
import world.willfrog.alphafrogmicro.common.dao.agent.AdminFetchJobDao;
import world.willfrog.alphafrogmicro.common.dao.agent.AdminFetchTaskDao;
import world.willfrog.alphafrogmicro.common.fetchconfig.AdminFetchConfig;
import world.willfrog.alphafrogmicro.common.fetchcontrol.FetchTaskEventType;
import world.willfrog.alphafrogmicro.common.pojo.agent.AdminFetchAttempt;
import world.willfrog.alphafrogmicro.common.pojo.agent.AdminFetchJob;
import world.willfrog.alphafrogmicro.common.pojo.agent.AdminFetchTask;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

/**
 * 阻塞项 2：终态批次下的人工重试语义。
 *
 * <p>负责人裁定：终态批次（SUCCESS/FAILURE/PARTIAL_SUCCESS/CANCELLED/TIMEOUT）不允许被改回 RUNNING；
 * 人工重试只在原任务行下创建新尝试。批次保持终态与 finished_at、停止/取消相关字段不变，
 * 计数列通过终态专用更新刷新；任务回退 PENDING 时清空旧 finished_at；终态批次重试再次失败
 * 不改动失败累计字段（incrementFailureCounters 的 SQL 带活跃状态保护），也不会因为达到阈值
 * 把终态改成 CANCELLING 或改写停止字段；瞬时错误也不会自动重试。</p>
 */
class FetchTerminalJobRetryTest {

    private static final class Harness {
        final String jobUuid;
        final FetchControlTestSupport.InMemoryDispatchState state;
        final AdminFetchJobDao jobDao;
        final AdminFetchTaskDao taskDao;
        final AdminFetchAttemptDao attemptDao;
        final FetchTaskClaimDao claimDao;
        final FetchTaskStatusService statusService = mock(FetchTaskStatusService.class);
        final List<String> events = new ArrayList<>();
        final FetchEventRecorder eventRecorder;
        final AdminFetchJobCounterService counterService;
        final List<String> sent = new ArrayList<>();
        final FetchControlService service;

        Harness(String jobUuid, int taskCount) {
            this.jobUuid = jobUuid;
            this.state = new FetchControlTestSupport.InMemoryDispatchState(jobUuid, taskCount);
            // 这些用例只验证终态批次人工重试语义；把间隔设为 0 便于直接观察同时派发多条人工重试尝试。
            // 人工重试共用 worker_threads / task_interval_ms 的专门用例见 FetchManualRetryQuotaTest。
            this.state.job.setExecutionOptions("{\"workerThreads\":4,\"taskIntervalMs\":0}");
            this.jobDao = state.jobDao();
            this.taskDao = state.taskDao();
            this.attemptDao = state.attemptDao();
            this.claimDao = state.claimDao();
            this.eventRecorder = FetchControlTestSupport.eventRecorderMock(events);
            FetchControlTestSupport.NoopTxManager txManager = new FetchControlTestSupport.NoopTxManager();
            this.counterService = new AdminFetchJobCounterService(jobDao, taskDao, eventRecorder, txManager);
            AdminFetchConfig config = FetchControlTestSupport.configMock();
            this.service = FetchControlTestSupport.newService(
                    jobDao, taskDao, attemptDao, FetchControlTestSupport.eventDaoMock(), eventRecorder,
                    counterService, new FetchExecutionOptionsService(config),
                    FetchControlTestSupport.redisMock(), config,
                    FetchControlTestSupport.rabbitMock(sent), FetchControlTestSupport.rabbitConfig(),
                    claimDao, statusService, FetchControlTestSupport.auditMock(),
                    txManager, Runnable::run, Runnable::run, FetchControlTestSupport.schedulerMock());
        }
    }

    private static void makeTerminalJob(AdminFetchJob job, OffsetDateTime finishedAt) {
        job.setStatus("FAILURE");
        job.setFinishedAt(finishedAt);
        job.setStopReason(FetchControlService.STOP_REASON_FAILURE_THRESHOLD);
        job.setStopTrigger(FetchControlService.STOP_TRIGGER_CONSECUTIVE);
        job.setStoppedAt(finishedAt.minusSeconds(1));
        job.setCancelMode("GRACEFUL");
        job.setCancelRequestedBy("admin");
        job.setCancelRequestedAt(finishedAt.minusSeconds(2));
    }

    @Test
    void terminalJobCounterRefreshOnlyUpdatesCountsAndLeavesTerminalFieldsUntouched() {
        String jobUuid = "job-terminal-counters";
        FetchControlTestSupport.InMemoryDispatchState state = new FetchControlTestSupport.InMemoryDispatchState(jobUuid, 3);
        AdminFetchJob job = state.job;
        OffsetDateTime finishedAt = OffsetDateTime.now().minusMinutes(5);
        makeTerminalJob(job, finishedAt);
        state.tasksByUuid.get("task-1").setStatus("FAILURE");
        state.tasksByUuid.get("task-2").setStatus("SUCCESS");
        state.tasksByUuid.get("task-3").setStatus("CANCELLED");
        List<String> events = new ArrayList<>();
        AdminFetchJobCounterService counterService = new AdminFetchJobCounterService(
                state.jobDao(), state.taskDao(), FetchControlTestSupport.eventRecorderMock(events),
                new FetchControlTestSupport.NoopTxManager());

        counterService.refreshJobCountersInTx(jobUuid);

        // 页面展示：批次状态仍是原来的终态 FAILURE，finished_at/stop_*/cancel_* 字段完全不变
        assertEquals("FAILURE", job.getStatus());
        assertEquals(finishedAt, job.getFinishedAt());
        assertEquals(FetchControlService.STOP_REASON_FAILURE_THRESHOLD, job.getStopReason());
        assertEquals(FetchControlService.STOP_TRIGGER_CONSECUTIVE, job.getStopTrigger());
        assertEquals(finishedAt.minusSeconds(1), job.getStoppedAt());
        assertEquals("GRACEFUL", job.getCancelMode());
        assertEquals("admin", job.getCancelRequestedBy());
        assertEquals(finishedAt.minusSeconds(2), job.getCancelRequestedAt());
        // 计数列已刷新
        assertEquals(0, job.getPendingCount());
        assertEquals(0, job.getRunningCount());
        assertEquals(1, job.getSuccessCount());
        assertEquals(1, job.getFailureCount());
        assertEquals(1, job.getCancelledCount());
        assertEquals(0, job.getTimeoutCount());
        assertTrue(events.isEmpty(), "终态批次刷新计数不应写 STATUS_CHANGED 批次事件：" + events);
    }

    @Test
    void activeJobCounterRefreshStillDerivesTerminalStatusAndEmitsEvent() {
        String jobUuid = "job-active-counters";
        AdminFetchJob job = FetchControlTestSupport.job(jobUuid, "RUNNING");
        AdminFetchJobDao jobDao = mock(AdminFetchJobDao.class);
        AdminFetchTaskDao taskDao = mock(AdminFetchTaskDao.class);
        org.mockito.Mockito.when(jobDao.getByJobUuidForUpdate(jobUuid)).thenReturn(job);
        org.mockito.Mockito.when(jobDao.updateCounters(org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.anyInt(), org.mockito.ArgumentMatchers.anyInt(),
                org.mockito.ArgumentMatchers.anyInt(), org.mockito.ArgumentMatchers.anyInt(),
                org.mockito.ArgumentMatchers.anyInt(), org.mockito.ArgumentMatchers.anyInt(),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any())).thenReturn(1);
        java.util.List<Map<String, Object>> rows = new ArrayList<>();
        rows.add(Map.of("status", "SUCCESS", "count", 2));
        org.mockito.Mockito.when(taskDao.countStatusGroupByJobUuid(jobUuid)).thenReturn(rows);
        List<String> events = new ArrayList<>();
        AdminFetchJobCounterService counterService = new AdminFetchJobCounterService(
                jobDao, taskDao, FetchControlTestSupport.eventRecorderMock(events),
                new FetchControlTestSupport.NoopTxManager());

        counterService.refreshJobCountersInTx(jobUuid);

        org.mockito.ArgumentCaptor<String> statusCaptor = org.mockito.ArgumentCaptor.forClass(String.class);
        org.mockito.ArgumentCaptor<OffsetDateTime> finishedCaptor = org.mockito.ArgumentCaptor.forClass(OffsetDateTime.class);
        verify(jobDao).updateCounters(org.mockito.ArgumentMatchers.eq(jobUuid),
                org.mockito.ArgumentMatchers.eq(0), org.mockito.ArgumentMatchers.eq(0),
                org.mockito.ArgumentMatchers.eq(2), org.mockito.ArgumentMatchers.eq(0),
                org.mockito.ArgumentMatchers.eq(0), org.mockito.ArgumentMatchers.eq(0),
                statusCaptor.capture(), org.mockito.ArgumentMatchers.any(), finishedCaptor.capture());
        assertEquals("SUCCESS", statusCaptor.getValue());
        assertNotNull(finishedCaptor.getValue());
        assertTrue(events.contains(FetchTaskEventType.STATUS_CHANGED.name()));
    }

    @Test
    void retryJobFailuresOnTerminalJobCreatesNewAttemptsWithoutReactivatingJob() {
        String jobUuid = "job-retry-failures";
        Harness h = new Harness(jobUuid, 3);
        OffsetDateTime finishedAt = OffsetDateTime.now().minusMinutes(5);
        makeTerminalJob(h.state.job, finishedAt);
        AdminFetchTask t1 = h.state.tasksByUuid.get("task-1");
        AdminFetchTask t2 = h.state.tasksByUuid.get("task-2");
        AdminFetchTask t3 = h.state.tasksByUuid.get("task-3");
        t1.setStatus("FAILURE");
        t1.setFinishedAt(finishedAt);
        t2.setStatus("SUCCESS");
        t2.setFinishedAt(finishedAt);
        t3.setStatus("FAILURE");
        t3.setFinishedAt(finishedAt);
        h.state.job.setPendingCount(0);
        h.state.job.setSuccessCount(1);
        h.state.job.setFailureCount(2);
        // 旧尝试
        AdminFetchAttempt old1 = FetchControlTestSupport.attempt("a1", "task-1", jobUuid, 1, "FAILURE");
        AdminFetchAttempt old3 = FetchControlTestSupport.attempt("a3", "task-3", jobUuid, 1, "FAILURE");
        h.state.addExistingAttempt(old1);
        h.state.addExistingAttempt(old3);

        Map<String, Object> result = h.service.retryJobFailures(jobUuid, "admin");

        assertEquals(2L, result.get("retriedCount"), "两条 FAILURE 任务都应创建新尝试");
        // 不新建任务行
        assertEquals(3, h.state.tasksByUuid.size());
        // 任务回到 PENDING 且清空旧 finished_at
        assertEquals("PENDING", t1.getStatus());
        assertNull(t1.getFinishedAt(), "人工重试必须清掉旧 finished_at");
        assertEquals("PENDING", t3.getStatus());
        assertNull(t3.getFinishedAt(), "人工重试必须清掉旧 finished_at");
        assertEquals("SUCCESS", t2.getStatus());
        // 同一 task_uuid 下创建 attempt_no=2 的新尝试并已派发入队
        assertEquals(2, h.state.attempts.stream().filter(a -> "task-1".equals(a.getTaskUuid())).count());
        AdminFetchAttempt new1 = h.state.attempts.stream()
                .filter(a -> "task-1".equals(a.getTaskUuid()) && a.getAttemptNo() == 2).findFirst().orElse(null);
        assertNotNull(new1);
        assertEquals("PENDING", new1.getStatus());
        assertNotNull(new1.getDispatchedAt(), "人工重试尝试通过统一派发入口入队后应记录实际派发时间");
        assertNotNull(h.state.attempts.stream()
                .filter(a -> "task-3".equals(a.getTaskUuid()) && a.getAttemptNo() == 2).findFirst().orElse(null));
        assertEquals(2, h.sent.size(), "新尝试应正常派发入队（终态批次的人工重试允许执行）");

        // 批次仍保持原终态和所有终态字段，不会被 reactivate 成 RUNNING
        AdminFetchJob job = h.state.job;
        assertEquals("FAILURE", job.getStatus());
        assertEquals(finishedAt, job.getFinishedAt());
        assertEquals(FetchControlService.STOP_REASON_FAILURE_THRESHOLD, job.getStopReason());
        assertEquals(FetchControlService.STOP_TRIGGER_CONSECUTIVE, job.getStopTrigger());
        assertEquals(finishedAt.minusSeconds(1), job.getStoppedAt());
        assertEquals("GRACEFUL", job.getCancelMode());
        assertEquals("admin", job.getCancelRequestedBy());
        assertEquals(finishedAt.minusSeconds(2), job.getCancelRequestedAt());
        // 计数刷新：2 条重试中 PENDING，0 条失败，1 条成功
        assertEquals(2, job.getPendingCount());
        assertEquals(0, job.getFailureCount());
        assertEquals(1, job.getSuccessCount());
    }

    @Test
    void singleTaskRetryOnTerminalJobKeepsTerminalFieldsAndClearsFinishedAt() {
        String jobUuid = "job-retry-one";
        Harness h = new Harness(jobUuid, 2);
        OffsetDateTime finishedAt = OffsetDateTime.now().minusMinutes(3);
        makeTerminalJob(h.state.job, finishedAt);
        AdminFetchTask t1 = h.state.tasksByUuid.get("task-1");
        AdminFetchTask t2 = h.state.tasksByUuid.get("task-2");
        t1.setStatus("FAILURE");
        t1.setFinishedAt(finishedAt);
        t2.setStatus("SUCCESS");
        t2.setFinishedAt(finishedAt);
        h.state.job.setSuccessCount(1);
        h.state.job.setFailureCount(1);
        h.state.addExistingAttempt(FetchControlTestSupport.attempt("a1", "task-1", jobUuid, 1, "FAILURE"));

        List<Map<String, Object>> results = h.service.retryTasks(List.of("task-1"), "admin");

        assertEquals(1, results.size());
        assertEquals(Boolean.TRUE, results.get(0).get("success"));
        assertEquals("PENDING", t1.getStatus());
        assertNull(t1.getFinishedAt());
        AdminFetchAttempt new1 = h.state.attempts.stream()
                .filter(a -> "task-1".equals(a.getTaskUuid()) && a.getAttemptNo() == 2).findFirst().orElse(null);
        assertNotNull(new1);
        assertEquals(1, h.sent.size());
        // 批次保持终态
        AdminFetchJob job = h.state.job;
        assertEquals("FAILURE", job.getStatus());
        assertEquals(finishedAt, job.getFinishedAt());
        assertEquals(FetchControlService.STOP_REASON_FAILURE_THRESHOLD, job.getStopReason());
        assertEquals(finishedAt.minusSeconds(1), job.getStoppedAt());
        // 计数刷新
        assertEquals(1, job.getPendingCount());
        assertEquals(0, job.getFailureCount());
        assertEquals(1, job.getSuccessCount());
    }

    @Test
    void terminalJobRetryTransientFailureDoesNotAutoRetryOrChangeTerminalCounters() {
        String jobUuid = "job-retry-fail-again";
        Harness h = new Harness(jobUuid, 1);
        OffsetDateTime finishedAt = OffsetDateTime.now().minusMinutes(3);
        makeTerminalJob(h.state.job, finishedAt);
        AdminFetchTask t1 = h.state.tasksByUuid.get("task-1");
        t1.setStatus("FAILURE");
        t1.setFinishedAt(finishedAt);
        h.state.job.setPendingCount(0);
        h.state.job.setFailureCount(1);
        h.state.job.setTotalFailures(1);
        h.state.job.setConsecutiveFailures(2);
        h.state.addExistingAttempt(FetchControlTestSupport.attempt("a1", "task-1", jobUuid, 1, "FAILURE"));

        // 人工重试创建 attempt_no=2；本次让重试再次遇到瞬时错误：
        // 即使 attempt_no 仍在 retry_max_attempts 之内，终态批次也不允许自动重试（shouldAutoRetry 因批次非活跃返回 false）
        h.service.retryJobFailures(jobUuid, "admin");
        AdminFetchAttempt newAttempt = h.state.attempts.stream()
                .filter(a -> "task-1".equals(a.getTaskUuid()) && a.getAttemptNo() == 2).findFirst().orElse(null);
        assertNotNull(newAttempt);
        JSONObject failure = new JSONObject();
        failure.put("attempt_uuid", newAttempt.getAttemptUuid());
        failure.put("attempt_no", 2);
        failure.put("task_uuid", "task-1");
        failure.put("job_uuid", jobUuid);
        failure.put("status", "failure");
        failure.put("fetched_items_count", 0);
        failure.put("completion_status", "NONE");
        failure.put("message", "timeout");
        JSONObject errorDetail = new JSONObject();
        errorDetail.put("errorCategory", "TRANSIENT_ERROR");
        errorDetail.put("errorSummary", "timeout");
        failure.put("error_detail", errorDetail);
        h.service.recordAttemptResult(failure);

        // 重试再次失败：任务进入最终 FAILURE，不会安排自动重试（next_retry_at 为空、不产生 attempt_no=3）
        assertEquals("FAILURE", t1.getStatus());
        assertNotNull(t1.getFinishedAt());
        assertEquals("FAILURE", newAttempt.getStatus());
        assertNull(newAttempt.getNextRetryAt(), "终态批次的人工重试失败不应安排自动重试");
        assertEquals(2, h.state.attempts.size(), "不应自动创建下一次尝试");
        // 负责人/预审裁定：终态批次的失败累计字段也不改（DAO SQL 带状态保护），只刷新页面计数列
        assertEquals("FAILURE", h.state.job.getStatus());
        assertEquals(finishedAt, h.state.job.getFinishedAt());
        assertEquals(FetchControlService.STOP_REASON_FAILURE_THRESHOLD, h.state.job.getStopReason());
        assertEquals(FetchControlService.STOP_TRIGGER_CONSECUTIVE, h.state.job.getStopTrigger());
        assertEquals(finishedAt.minusSeconds(1), h.state.job.getStoppedAt());
        assertEquals("GRACEFUL", h.state.job.getCancelMode());
        assertEquals("admin", h.state.job.getCancelRequestedBy());
        assertEquals(1, h.state.job.getTotalFailures(), "终态批次人工重试失败不应再累加 total_failures");
        assertEquals(2, h.state.job.getConsecutiveFailures(), "终态批次人工重试失败不应再累加 consecutive_failures");
        assertEquals(1, h.state.job.getFailureCount());
        assertEquals(0, h.state.job.getPendingCount());
        // 终态批次不会因为重试失败再触发停止/取消流程
        verify(h.statusService, never()).updateStatus(org.mockito.ArgumentMatchers.eq("task-1"),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.eq("cancelling"), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any());
    }
}
