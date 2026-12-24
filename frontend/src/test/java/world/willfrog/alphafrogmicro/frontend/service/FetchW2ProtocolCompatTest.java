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

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.stream.IntStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 与 W2 实际结果/开始消息协议联调的单元测试。
 *
 * <p>关键差异点：W2 的 {@code FetchAttemptHeartbeatDao.markStarted} 会在执行侧先把尝试行
 * 条件更新为 RUNNING（直接写主库），然后再发 {@code event=started} 消息；所以控制面收到 started 时
 * 尝试状态已经是 RUNNING，任务仍为 PENDING。本测试覆盖该路径以及 W2 的取消（errorCategory 为空）、
 * 超时（LIMIT_EXCEEDED + limit_detail）、瞬时失败自动重试、确定性失败最终计数等实际消息格式。</p>
 */
class FetchW2ProtocolCompatTest {

    private static final String JOB_UUID = "job-w2";
    private static final String TASK_UUID = "task-w2";
    private static final String ATTEMPT_UUID = "attempt-w2";

    private static final class Fx {
        final AdminFetchJobDao jobDao = mock(AdminFetchJobDao.class);
        final AdminFetchTaskDao taskDao = mock(AdminFetchTaskDao.class);
        final AdminFetchAttemptDao attemptDao = mock(AdminFetchAttemptDao.class);
        final AdminFetchJobCounterService counterService = mock(AdminFetchJobCounterService.class);
        final FetchTaskStatusService statusService = mock(FetchTaskStatusService.class);
        final List<String> events = new ArrayList<>();
        final FetchEventRecorder eventRecorder = FetchControlTestSupport.eventRecorderMock(events);
        final AdminFetchJob job;
        final AdminFetchTask task;
        final AdminFetchAttempt attempt;
        final ExecutorService dispatchPool = Executors.newSingleThreadExecutor();
        final ExecutorService coordinatorPool = Executors.newSingleThreadExecutor();
        final FetchControlService service;

        Fx(String jobStatus, String taskStatus, String attemptStatus) {
            job = FetchControlTestSupport.job(JOB_UUID, jobStatus);
            task = FetchControlTestSupport.task(1L, TASK_UUID, JOB_UUID, taskStatus);
            attempt = FetchControlTestSupport.attempt(ATTEMPT_UUID, TASK_UUID, JOB_UUID, 1, attemptStatus);
            when(jobDao.getByJobUuid(JOB_UUID)).thenReturn(job);
            when(jobDao.getByJobUuidForUpdate(JOB_UUID)).thenReturn(job);
            when(taskDao.getByTaskUuid(TASK_UUID)).thenReturn(task);
            when(taskDao.getByTaskUuidForUpdate(TASK_UUID)).thenReturn(task);
            when(attemptDao.getByAttemptUuid(ATTEMPT_UUID)).thenReturn(attempt);
            AdminFetchConfig config = FetchControlTestSupport.configMock();
            service = FetchControlTestSupport.newService(
                    jobDao, taskDao, attemptDao, FetchControlTestSupport.eventDaoMock(), eventRecorder,
                    counterService, new FetchExecutionOptionsService(config),
                    FetchControlTestSupport.redisMock(), config,
                    FetchControlTestSupport.rabbitMock(new ArrayList<>()),
                    FetchControlTestSupport.rabbitConfig(), mock(FetchTaskClaimDao.class),
                    statusService, FetchControlTestSupport.auditMock(),
                    new FetchControlTestSupport.NoopTxManager(),
                    dispatchPool, coordinatorPool, mock(ThreadPoolTaskScheduler.class));
        }

        void close() {
            dispatchPool.shutdownNow();
            coordinatorPool.shutdownNow();
        }

        void attemptMarkedTerminal() {
            when(attemptDao.markTerminal(anyString(), anyString(), any(), any(), any(), any(), any(), any(),
                    any(), any(), any(), any(), any(), any(), any(), any(), anyList())).thenReturn(1);
        }

        void taskMarkedTerminal() {
            when(taskDao.updateTerminalStatus(anyString(), anyString(), anyInt(), any(), any(), any(), anyList()))
                    .thenReturn(1);
        }
    }

    @Test
    void startedMessageAfterExecutionSideAlreadyMarkedAttemptRunningMarksTaskAndWritesStartedEvent() {
        // W2 先直接 UPDATE attempt PENDING→RUNNING，再发 started；控制面收到时 attempt=RUNNING、task=PENDING
        Fx f = new Fx("PENDING", "PENDING", "RUNNING");
        try {
            when(f.taskDao.markRunningIfPending(eq(TASK_UUID), any())).thenReturn(1);
            when(f.jobDao.markRunningIfPending(eq(JOB_UUID), any())).thenReturn(1);
            long now = System.currentTimeMillis();
            JSONObject started = new JSONObject();
            started.put("event", "started");
            started.put("task_uuid", TASK_UUID);
            started.put("task_name", "stock_daily");
            started.put("task_sub_type", 1);
            started.put("attempt_uuid", ATTEMPT_UUID);
            started.put("attempt_no", 1);
            started.put("status", "running");
            started.put("lease_expires_at", now + 60000L);
            started.put("heartbeat_at", now);
            f.service.recordAttemptResult(started);

            // 尝试已经由 W2 改成 RUNNING，控制面不再重复 markStarted
            verify(f.attemptDao, never()).markStarted(anyString(), any(), any());
            verify(f.attemptDao, times(1)).updateHeartbeatIfRunning(eq(ATTEMPT_UUID), any(), any());
            verify(f.taskDao, times(1)).markRunningIfPending(eq(TASK_UUID), any());
            verify(f.jobDao, times(1)).markRunningIfPending(eq(JOB_UUID), any());
            assertEquals(List.of("STATUS_CHANGED", "STARTED", "STATUS_CHANGED"), f.events);
            verify(f.statusService).updateStatus(eq(TASK_UUID), eq("stock_daily"), eq(1), eq("running"), any(), any());
        } finally {
            f.close();
        }
    }

    @Test
    void cancelledResultWithNullErrorCategoryClosesCancellingTaskAsCancelled() {
        Fx f = new Fx("CANCELLING", "CANCELLING", "CANCELLING");
        try {
            f.attemptMarkedTerminal();
            f.taskMarkedTerminal();
            JSONObject payload = new JSONObject();
            payload.put("event", "result");
            payload.put("task_uuid", TASK_UUID);
            payload.put("task_name", "stock_daily");
            payload.put("task_sub_type", 1);
            payload.put("attempt_uuid", ATTEMPT_UUID);
            payload.put("attempt_no", 1);
            payload.put("status", "cancelled");
            payload.put("fetched_items_count", 0);
            payload.put("completion_status", "NONE");
            payload.put("message", "任务被取消: graceful");
            JSONObject errorDetail = new JSONObject();
            errorDetail.put("errorSummary", "任务被取消: graceful");
            errorDetail.put("dataSource", "tushare");
            errorDetail.put("occurredAt", System.currentTimeMillis());
            errorDetail.put("attemptNo", 1);
            errorDetail.put("suspectDefinition", false);
            payload.put("error_detail", errorDetail);
            f.service.recordAttemptResult(payload);

            verify(f.attemptDao).markTerminal(eq(ATTEMPT_UUID), eq("CANCELLED"), eq(0), any(), eq("NONE"),
                    isNull(), eq("任务被取消: graceful"), any(), any(), any(), any(), any(), any(), any(),
                    any(), any(), anyList());
            verify(f.taskDao).updateTerminalStatus(eq(TASK_UUID), eq("CANCELLED"), eq(0), any(), any(), any(), anyList());
            assertEquals(List.of("ATTEMPT_RESULT", "CANCELLED", "STATUS_CHANGED"), f.events);
            verify(f.counterService, times(1)).refreshJobCountersInTx(JOB_UUID);
            verify(f.statusService).updateStatus(eq(TASK_UUID), any(), any(), eq("cancelled"), eq(0), any());
        } finally {
            f.close();
        }
    }

    @Test
    void timeoutResultWithLimitDetailWritesLimitExceededAndDoesNotAutoRetry() {
        Fx f = new Fx("RUNNING", "RUNNING", "RUNNING");
        try {
            f.attemptMarkedTerminal();
            f.taskMarkedTerminal();
            when(f.jobDao.incrementFailureCounters(eq(JOB_UUID), any())).thenReturn(1);
            JSONObject payload = new JSONObject();
            payload.put("event", "result");
            payload.put("task_uuid", TASK_UUID);
            payload.put("attempt_uuid", ATTEMPT_UUID);
            payload.put("attempt_no", 1);
            payload.put("status", "timeout");
            payload.put("fetched_items_count", 10);
            payload.put("completion_status", "PARTIAL");
            payload.put("message", "超过资源上限 max_pages：实际 11，上限 10");
            JSONObject limitDetail = new JSONObject();
            limitDetail.put("limitName", "max_pages");
            limitDetail.put("actualValue", 11);
            limitDetail.put("limitValue", 10);
            payload.put("limit_detail", limitDetail);
            JSONObject errorDetail = new JSONObject();
            errorDetail.put("errorCategory", "LIMIT_EXCEEDED");
            errorDetail.put("errorSummary", "超过资源上限 max_pages：实际 11，上限 10");
            errorDetail.put("occurredAt", System.currentTimeMillis());
            errorDetail.put("suspectDefinition", false);
            payload.put("error_detail", errorDetail);
            f.service.recordAttemptResult(payload);

            verify(f.attemptDao).markTerminal(eq(ATTEMPT_UUID), eq("TIMEOUT"), eq(10), any(), eq("PARTIAL"),
                    eq("LIMIT_EXCEEDED"), any(), any(), any(), any(), any(), any(), any(), any(),
                    any(), any(), anyList());
            verify(f.taskDao).updateTerminalStatus(eq(TASK_UUID), eq("TIMEOUT"), eq(10), any(), any(), any(), anyList());
            verify(f.attemptDao, never()).setNextRetryAt(anyString(), any(), any());
            assertEquals(List.of("ATTEMPT_RESULT", "LIMIT_EXCEEDED", "STATUS_CHANGED"), f.events);
            verify(f.jobDao, times(1)).incrementFailureCounters(eq(JOB_UUID), any());
            verify(f.counterService, times(1)).refreshJobCountersInTx(JOB_UUID);
            verify(f.statusService).updateStatus(eq(TASK_UUID), any(), any(), eq("timeout"), eq(10), any());
        } finally {
            f.close();
        }
    }

    @Test
    void transientFailureSchedulesAutoRetryWithoutFailureCounting() {
        Fx f = new Fx("RUNNING", "RUNNING", "RUNNING");
        try {
            f.attemptMarkedTerminal();
            when(f.attemptDao.setNextRetryAt(eq(ATTEMPT_UUID), any(), any())).thenReturn(1);
            when(f.taskDao.resetToPending(eq(TASK_UUID), any())).thenReturn(1);
            JSONObject payload = new JSONObject();
            payload.put("event", "result");
            payload.put("task_uuid", TASK_UUID);
            payload.put("attempt_uuid", ATTEMPT_UUID);
            payload.put("attempt_no", 1);
            payload.put("status", "failure");
            payload.put("fetched_items_count", 0);
            payload.put("completion_status", "NONE");
            payload.put("message", "网络异常: connect timed out");
            JSONObject errorDetail = new JSONObject();
            errorDetail.put("errorCategory", "TRANSIENT_ERROR");
            errorDetail.put("errorSummary", "网络异常: connect timed out");
            errorDetail.put("occurredAt", System.currentTimeMillis());
            errorDetail.put("suspectDefinition", false);
            payload.put("error_detail", errorDetail);
            f.service.recordAttemptResult(payload);

            verify(f.attemptDao, times(1)).setNextRetryAt(eq(ATTEMPT_UUID), any(), any());
            verify(f.taskDao, times(1)).resetToPending(eq(TASK_UUID), any());
            verify(f.taskDao, never()).updateTerminalStatus(anyString(), anyString(), anyInt(), any(), any(), any(), anyList());
            verify(f.jobDao, never()).incrementFailureCounters(anyString(), any());
            assertEquals(List.of("ATTEMPT_RESULT", "FAILED", "STATUS_CHANGED"), f.events);
            verify(f.counterService, times(1)).refreshJobCountersInTx(JOB_UUID);
            verify(f.statusService).updateStatus(eq(TASK_UUID), any(), any(), eq("pending"), any(), any());
        } finally {
            f.close();
        }
    }

    @Test
    void deterministicFailureGoesFinalAndCountsFailure() {
        Fx f = new Fx("RUNNING", "RUNNING", "RUNNING");
        try {
            f.attemptMarkedTerminal();
            f.taskMarkedTerminal();
            when(f.jobDao.incrementFailureCounters(eq(JOB_UUID), any())).thenReturn(1);
            JSONObject payload = new JSONObject();
            payload.put("event", "result");
            payload.put("task_uuid", TASK_UUID);
            payload.put("attempt_uuid", ATTEMPT_UUID);
            payload.put("attempt_no", 1);
            payload.put("status", "failure");
            payload.put("fetched_items_count", 0);
            payload.put("completion_status", "NONE");
            payload.put("message", "上游返回非零错误码（结果码 -4）");
            JSONObject errorDetail = new JSONObject();
            errorDetail.put("errorCategory", "DETERMINISTIC_CONFIG_ERROR");
            errorDetail.put("errorSummary", "上游返回非零错误码（结果码 -4）");
            errorDetail.put("occurredAt", System.currentTimeMillis());
            errorDetail.put("suspectDefinition", true);
            payload.put("error_detail", errorDetail);
            f.service.recordAttemptResult(payload);

            verify(f.attemptDao, never()).setNextRetryAt(anyString(), any(), any());
            verify(f.taskDao).updateTerminalStatus(eq(TASK_UUID), eq("FAILURE"), eq(0), any(), any(), any(), anyList());
            verify(f.jobDao, times(1)).incrementFailureCounters(eq(JOB_UUID), any());
            assertEquals(List.of("ATTEMPT_RESULT", "FAILED", "STATUS_CHANGED"), f.events);
            verify(f.counterService, times(1)).refreshJobCountersInTx(JOB_UUID);
            verify(f.statusService).updateStatus(eq(TASK_UUID), any(), any(), eq("failure"), eq(0), any());
        } finally {
            f.close();
        }
    }

    @Test
    void invalidIndexCodeListKeepsCompleteMessageBeyondLogLimit() {
        Fx f = new Fx("RUNNING", "RUNNING", "RUNNING");
        try {
            f.attemptMarkedTerminal();
            f.taskMarkedTerminal();
            when(f.jobDao.incrementFailureCounters(eq(JOB_UUID), any())).thenReturn(1);
            String allUnknownCodes = String.join(",", IntStream.range(0, 1000)
                    .mapToObj(i -> String.format("BAD%04d.SH", i))
                    .toList());
            String fullMessage = "指定指数代码不在本地指数名录: " + allUnknownCodes;
            JSONObject payload = new JSONObject();
            payload.put("event", "result");
            payload.put("task_uuid", TASK_UUID);
            payload.put("attempt_uuid", ATTEMPT_UUID);
            payload.put("attempt_no", 1);
            payload.put("status", "failure");
            payload.put("fetched_items_count", 0);
            payload.put("completion_status", "NONE");
            payload.put("message", fullMessage);
            JSONObject errorDetail = new JSONObject();
            errorDetail.put("errorCategory", "INVALID_PARAM");
            errorDetail.put("parameter", "ts_codes");
            errorDetail.put("errorSummary", fullMessage);
            errorDetail.put("occurredAt", System.currentTimeMillis());
            errorDetail.put("suspectDefinition", false);
            payload.put("error_detail", errorDetail);
            f.service.recordAttemptResult(payload);

            verify(f.attemptDao).markTerminal(eq(ATTEMPT_UUID), eq("FAILURE"), eq(0), eq(fullMessage), eq("NONE"),
                    eq("INVALID_PARAM"), eq(fullMessage.substring(0, 500)), any(), any(), any(), any(), any(),
                    any(), any(), any(), any(), anyList());
            verify(f.taskDao).updateTerminalStatus(
                    eq(TASK_UUID), eq("FAILURE"), eq(0), eq(fullMessage), any(), any(), anyList());
            verify(f.attemptDao, never()).setNextRetryAt(anyString(), any(), any());
        } finally {
            f.close();
        }
    }
}
