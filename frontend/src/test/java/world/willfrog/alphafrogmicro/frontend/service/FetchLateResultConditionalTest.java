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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 负责人要求的测试 (a)：带原状态条件的更新 / 迟到结果不会覆盖终态。
 *
 * <p>所有写状态的地方都带「原状态」条件：
 * <ul>
 *   <li>尝试用 {@code markTerminal(..., expectedStatuses=NON_TERMINAL)}，只有仍是非终态的尝试才会被改；</li>
 *   <li>任务用 {@code updateTerminalStatus(..., expectedStatuses=NON_TERMINAL)}，只有仍是非终态的任务才会被改；</li>
 *   <li>只有条件更新影响行数等于 1 时才写对应事件；影响 0 行（迟到/重复结果）只记日志，不写事件、不改任务/计数。</li>
 * </ul>
 * 本测试用 mock DAO 模拟「条件更新影响 0 行」的迟到场景和「任务在收尾中（CANCELLING）」的竞态场景，
 * 断言不会覆盖已有终态、不会写多余事件、不会刷新批次计数，也不会更新内存状态服务。</p>
 */
class FetchLateResultConditionalTest {

    private static final String JOB_UUID = "job-1";
    private static final String TASK_UUID = "task-1";
    private static final String ATTEMPT_UUID = "attempt-1";

    /** 每个测试独立构造一套 mock 对象，用来精确观察调用情况。 */
    private static final class Fixture {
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

        Fixture(String jobStatus, String taskStatus, String attemptStatus) {
            job = FetchControlTestSupport.job(JOB_UUID, jobStatus);
            task = FetchControlTestSupport.task(1L, TASK_UUID, JOB_UUID, taskStatus);
            attempt = FetchControlTestSupport.attempt(ATTEMPT_UUID, TASK_UUID, JOB_UUID, 1, attemptStatus);

            when(jobDao.getByJobUuid(JOB_UUID)).thenReturn(job);
            when(jobDao.getByJobUuidForUpdate(JOB_UUID)).thenReturn(job);
            when(taskDao.getByTaskUuid(TASK_UUID)).thenReturn(task);
            when(taskDao.getByTaskUuidForUpdate(TASK_UUID)).thenReturn(task);
            when(attemptDao.getByAttemptUuid(ATTEMPT_UUID)).thenReturn(attempt);
            // 默认条件更新都影响 0 行（模拟迟到/重复）；需要成功时由测试覆盖成 1
            when(attemptDao.markTerminal(anyString(), anyString(), any(), any(), any(), any(), any(), any(),
                    any(), any(), any(), any(), any(), any(), any(), any(), anyList())).thenReturn(0);
            when(taskDao.updateTerminalStatus(anyString(), anyString(), anyInt(), any(), any(), any(), anyList()))
                    .thenReturn(0);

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

        void shutdown() {
            dispatchPool.shutdownNow();
            coordinatorPool.shutdownNow();
        }

        void stubAttemptUpdated() {
            when(attemptDao.markTerminal(anyString(), anyString(), any(), any(), any(), any(), any(), any(),
                    any(), any(), any(), any(), any(), any(), any(), any(), anyList())).thenReturn(1);
        }

        void stubTaskUpdated() {
            when(taskDao.updateTerminalStatus(anyString(), anyString(), anyInt(), any(), any(), any(), anyList()))
                    .thenReturn(1);
        }
    }

    private static JSONObject resultPayload(String status, Integer fetched) {
        JSONObject payload = new JSONObject();
        payload.put("attempt_uuid", ATTEMPT_UUID);
        payload.put("attempt_no", 1);
        payload.put("task_uuid", TASK_UUID);
        payload.put("job_uuid", JOB_UUID);
        payload.put("status", status);
        if (fetched != null) {
            payload.put("fetched_items_count", fetched);
        }
        payload.put("completion_status", "COMPLETE");
        return payload;
    }

    @Test
    void lateResultWhenAttemptAlreadyTerminalWritesNoEventsAndNoUpdates() {
        // 尝试已经是终态 SUCCESS（例如之前的结果已入库），现在又收到一条迟到的 FAILURE 结果
        Fixture f = new Fixture("RUNNING", "SUCCESS", "SUCCESS");
        try {
            // 条件更新影响 0 行，模拟 SQL 里 WHERE status IN ('PENDING','RUNNING','CANCELLING') 未命中
            f.service.recordAttemptResult(resultPayload("failure", 0));

            verify(f.attemptDao, times(1)).markTerminal(eq(ATTEMPT_UUID), eq("FAILURE"), any(), any(), any(),
                    any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), anyList());
            // 尝试更新 0 行后立即返回：不改任务、不写任何事件、不刷新批次计数、不更新内存状态
            verify(f.taskDao, never()).updateTerminalStatus(anyString(), anyString(), anyInt(), any(), any(), any(), anyList());
            verify(f.jobDao, never()).resetConsecutiveFailures(anyString(), any());
            verify(f.counterService, never()).refreshJobCountersInTx(anyString());
            verify(f.counterService, never()).refreshJobCounters(anyString());
            verify(f.statusService, never()).updateStatus(anyString(), any(), any(), anyString(), any(), any());
            assertTrue(f.events.isEmpty(), "迟到结果不得写任何事件，实际写了：" + f.events);
        } finally {
            f.shutdown();
        }
    }

    @Test
    void lateSuccessResultWhenTaskAlreadyTerminalOnlyRecordsAttemptResultEvent() {
        // 尝试仍是 RUNNING（条件更新成功），但任务已经被别的路径（如取消/超时）置为终态 FAILURE
        Fixture f = new Fixture("RUNNING", "FAILURE", "RUNNING");
        try {
            f.stubAttemptUpdated(); // markTerminal 影响 1 行
            // 任务 updateTerminalStatus 仍返回 0（任务已是终态）
            f.service.recordAttemptResult(resultPayload("success", 5));

            // 只写 ATTEMPT_RESULT（尝试本身确实从 RUNNING 改成了 SUCCESS）；任务没有变化，不能写 COMPLETED/STATUS_CHANGED
            assertEquals(List.of("ATTEMPT_RESULT"), f.events);
            verify(f.taskDao).updateTerminalStatus(eq(TASK_UUID), eq("SUCCESS"), eq(5), any(), any(), any(), anyList());
            verify(f.jobDao, never()).resetConsecutiveFailures(anyString(), any());
            verify(f.counterService, never()).refreshJobCountersInTx(anyString());
            verify(f.counterService, never()).refreshJobCounters(anyString());
            verify(f.statusService, never()).updateStatus(anyString(), any(), any(), anyString(), any(), any());
        } finally {
            f.shutdown();
        }
    }

    @Test
    void lateFailureResultWhenTaskAlreadySuccessOnlyRecordsAttemptResultEvent() {
        // 尝试仍是 RUNNING，但任务已是终态 SUCCESS，现在收到一条迟到/重复的 FAILURE
        Fixture f = new Fixture("RUNNING", "SUCCESS", "RUNNING");
        try {
            f.stubAttemptUpdated();
            f.service.recordAttemptResult(resultPayload("failure", 1));

            // 失败分支发现任务已是终态：只记录尝试的 ATTEMPT_RESULT，不写 FAILED/STATUS_CHANGED，不刷计数
            assertEquals(List.of("ATTEMPT_RESULT"), f.events);
            verify(f.taskDao, never()).updateTerminalStatus(anyString(), anyString(), anyInt(), any(), any(), any(), anyList());
            verify(f.counterService, never()).refreshJobCountersInTx(anyString());
            verify(f.counterService, never()).refreshJobCounters(anyString());
            verify(f.statusService, never()).updateStatus(anyString(), any(), any(), anyString(), any(), any());
        } finally {
            f.shutdown();
        }
    }

    @Test
    void resultArrivingWhileTaskCancellingIsRecordedAsCancelledNotSuccess() {
        // 任务已进入 CANCELLING（取消收尾中），在途请求返回了 success：必须按取消收尾，不能写成 SUCCESS
        Fixture f = new Fixture("CANCELLING", "CANCELLING", "RUNNING");
        try {
            f.stubAttemptUpdated();
            f.stubTaskUpdated();
            f.service.recordAttemptResult(resultPayload("success", 7));

            // 尝试记为 CANCELLED，completion_status 按已抓取数量推导（>0 为 PARTIAL）
            verify(f.attemptDao, times(1)).markTerminal(eq(ATTEMPT_UUID), eq("CANCELLED"), eq(7), any(),
                    eq("PARTIAL"), any(), any(), any(), any(), any(), any(), any(), any(), any(),
                    any(), any(), anyList());
            // 任务记为 CANCELLED（不是 SUCCESS）
            verify(f.taskDao).updateTerminalStatus(eq(TASK_UUID), eq("CANCELLED"), eq(7), any(), any(), any(), anyList());
            verify(f.taskDao, never()).updateTerminalStatus(eq(TASK_UUID), eq("SUCCESS"), anyInt(), any(), any(), any(), anyList());
            assertEquals(List.of("ATTEMPT_RESULT", "CANCELLED", "STATUS_CHANGED"), f.events);
            verify(f.counterService, times(1)).refreshJobCountersInTx(JOB_UUID);
            verify(f.statusService).updateStatus(eq(TASK_UUID), any(), any(), eq("cancelled"), eq(7), any());
        } finally {
            f.shutdown();
        }
    }

    @Test
    void lateStartedMessageWhenAttemptNotPendingWritesNoEvents() {
        Fixture f = new Fixture("RUNNING", "SUCCESS", "SUCCESS");
        try {
            when(f.attemptDao.markStarted(anyString(), any(), any())).thenReturn(0);
            JSONObject started = new JSONObject();
            started.put("event", "started");
            started.put("attempt_uuid", ATTEMPT_UUID);
            started.put("attempt_no", 1);
            f.service.recordAttemptResult(started);

            // 开始消息的条件更新（PENDING→RUNNING）影响 0 行：不写 STARTED/STATUS_CHANGED，不推任务/批次状态
            verify(f.taskDao, never()).markRunningIfPending(anyString(), any());
            verify(f.jobDao, never()).markRunningIfPending(anyString(), any());
            verify(f.statusService, never()).updateStatus(anyString(), any(), any(), anyString(), any(), any());
            assertTrue(f.events.isEmpty(), "迟到开始消息不得写事件，实际写了：" + f.events);
        } finally {
            f.shutdown();
        }
    }

    @Test
    void legacyResultDoesNotOverwriteTerminalTaskAndWritesNoEvents() {
        // 旧 v1 消息没有 attempt_uuid：按 task_uuid 做带条件更新；任务已是终态时影响 0 行，必须丢弃
        Fixture f = new Fixture("RUNNING", "SUCCESS", "SUCCESS");
        try {
            JSONObject legacy = new JSONObject();
            legacy.put("task_uuid", TASK_UUID);
            legacy.put("status", "failure");
            legacy.put("fetched_items_count", 2);
            f.service.recordAttemptResult(legacy);

            verify(f.taskDao, times(1)).updateTerminalStatus(eq(TASK_UUID), eq("FAILURE"), eq(2), any(), any(), any(), anyList());
            verify(f.counterService, never()).refreshJobCountersInTx(anyString());
            verify(f.counterService, never()).refreshJobCounters(anyString());
            verify(f.statusService, never()).updateStatus(anyString(), any(), any(), anyString(), any(), any());
            assertTrue(f.events.isEmpty(), "迟到的旧格式结果不得写事件，实际写了：" + f.events);
        } finally {
            f.shutdown();
        }
    }

    @Test
    void normalSuccessResultCompletesTaskAndRefreshesCounters() {
        // 正常路径对照：尝试和任务的条件更新都影响 1 行，事件与计数刷新都正常发生
        Fixture f = new Fixture("RUNNING", "RUNNING", "RUNNING");
        try {
            f.stubAttemptUpdated();
            f.stubTaskUpdated();
            f.service.recordAttemptResult(resultPayload("success", 3));

            verify(f.attemptDao).markTerminal(eq(ATTEMPT_UUID), eq("SUCCESS"), eq(3), any(), any(), any(),
                    any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), anyList());
            verify(f.taskDao).updateTerminalStatus(eq(TASK_UUID), eq("SUCCESS"), eq(3), any(), any(), any(), anyList());
            assertEquals(List.of("ATTEMPT_RESULT", "COMPLETED", "STATUS_CHANGED"), f.events);
            verify(f.jobDao, times(1)).resetConsecutiveFailures(eq(JOB_UUID), any());
            verify(f.counterService, times(1)).refreshJobCountersInTx(JOB_UUID);
            verify(f.statusService).updateStatus(eq(TASK_UUID), any(), any(), eq("success"), eq(3), any());
        } finally {
            f.shutdown();
        }
    }
}
