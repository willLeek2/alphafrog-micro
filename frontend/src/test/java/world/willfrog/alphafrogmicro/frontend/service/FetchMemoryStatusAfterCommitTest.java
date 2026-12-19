package world.willfrog.alphafrogmicro.frontend.service;

import com.alibaba.fastjson2.JSONObject;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.AbstractPlatformTransactionManager;
import org.springframework.transaction.support.DefaultTransactionStatus;
import world.willfrog.alphafrogmicro.common.dao.agent.AdminFetchAttemptDao;
import world.willfrog.alphafrogmicro.common.dao.agent.AdminFetchJobDao;
import world.willfrog.alphafrogmicro.common.dao.agent.AdminFetchTaskDao;
import world.willfrog.alphafrogmicro.common.fetchconfig.AdminFetchConfig;
import world.willfrog.alphafrogmicro.common.fetchconfig.AdminFetchSettings;
import world.willfrog.alphafrogmicro.common.pojo.agent.AdminFetchAttempt;
import world.willfrog.alphafrogmicro.common.pojo.agent.AdminFetchJob;
import world.willfrog.alphafrogmicro.common.pojo.agent.AdminFetchTask;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 非阻塞清理项：取消批次与失败阈值停止分支的内存状态更新（fetchTaskStatusService.updateStatus）
 * 统一移到数据库事务提交之后。
 *
 * <p>测试用带顺序记录的假事务管理器：doCommit/doRollback 在顺序列表里写 TX_COMMIT/TX_ROLLBACK，
 * 模拟 FetchTaskStatusService 的 mock 在顺序列表里写 MEMORY_UPDATE，从而证明所有内存状态更新
 * 都发生在提交之后；事务回滚时不会写任何内存状态。</p>
 */
class FetchMemoryStatusAfterCommitTest {

    private static final String JOB_UUID = "job-mem";

    private static final class OrderTxManager extends AbstractPlatformTransactionManager {
        final List<String> order;

        OrderTxManager(List<String> order) {
            this.order = order;
        }

        @Override
        protected Object doGetTransaction() {
            return new Object();
        }

        @Override
        protected void doBegin(Object transaction, TransactionDefinition definition) {
        }

        @Override
        protected void doCommit(DefaultTransactionStatus status) {
            order.add("TX_COMMIT");
        }

        @Override
        protected void doRollback(DefaultTransactionStatus status) {
            order.add("TX_ROLLBACK");
        }
    }

    private static final class CancelFixture {
        final List<String> order = Collections.synchronizedList(new ArrayList<>());
        final AdminFetchJobDao jobDao = mock(AdminFetchJobDao.class);
        final AdminFetchTaskDao taskDao = mock(AdminFetchTaskDao.class);
        final AdminFetchAttemptDao attemptDao = mock(AdminFetchAttemptDao.class);
        final FetchTaskStatusService statusService = mock(FetchTaskStatusService.class);
        final FetchRedisStateService redis = FetchControlTestSupport.redisMock();
        final AdminFetchJob job = FetchControlTestSupport.job(JOB_UUID, "RUNNING");
        final AdminFetchTask pendingTask = FetchControlTestSupport.task(2L, "task-2", JOB_UUID, "PENDING");
        final AdminFetchTask runningTask = FetchControlTestSupport.task(3L, "task-3", JOB_UUID, "RUNNING");
        final FetchControlService service;

        CancelFixture() {
            when(jobDao.getByJobUuidForUpdate(JOB_UUID)).thenReturn(job);
            when(jobDao.requestCancel(eq(JOB_UUID), anyString(), anyString(), any(), any())).thenReturn(1);
            when(taskDao.listByJobUuidAndStatuses(eq(JOB_UUID), eq(FetchStatuses.NON_TERMINAL)))
                    .thenReturn(List.of(pendingTask, runningTask));
            when(taskDao.updateTerminalStatus(eq("task-2"), eq("CANCELLED"), anyInt(), any(), any(), any(), anyList()))
                    .thenReturn(1);
            when(taskDao.updateStatusConditional(eq("task-3"), eq("CANCELLING"), any(), anyList())).thenReturn(1);
            doAnswer(inv -> {
                order.add("MEMORY_UPDATE:" + inv.getArgument(0) + ":" + inv.getArgument(3));
                return null;
            }).when(statusService).updateStatus(any(), any(), any(), any(), any(), any());
            AdminFetchConfig config = FetchControlTestSupport.configMock();
            service = FetchControlTestSupport.newService(
                    jobDao, taskDao, attemptDao, FetchControlTestSupport.eventDaoMock(),
                    FetchControlTestSupport.eventRecorderMock(new ArrayList<>()),
                    mock(AdminFetchJobCounterService.class), new FetchExecutionOptionsService(config),
                    redis, config, FetchControlTestSupport.rabbitMock(new ArrayList<>()),
                    FetchControlTestSupport.rabbitConfig(), mock(FetchTaskClaimDao.class), statusService,
                    FetchControlTestSupport.auditMock(), new OrderTxManager(order),
                    Runnable::run, Runnable::run, FetchControlTestSupport.schedulerMock());
        }
    }

    private static final class ThresholdFixture {
        final List<String> order = Collections.synchronizedList(new ArrayList<>());
        final AdminFetchJobDao jobDao = mock(AdminFetchJobDao.class);
        final AdminFetchTaskDao taskDao = mock(AdminFetchTaskDao.class);
        final AdminFetchAttemptDao attemptDao = mock(AdminFetchAttemptDao.class);
        final FetchTaskStatusService statusService = mock(FetchTaskStatusService.class);
        final AdminFetchJob job;
        final AdminFetchTask failingTask;
        final AdminFetchTask pendingTask;
        final AdminFetchTask runningTask;
        final AdminFetchAttempt failingAttempt;
        final FetchControlService service;

        ThresholdFixture() {
            job = FetchControlTestSupport.job(JOB_UUID, "RUNNING");
            job.setConsecutiveFailures(0);
            job.setTotalFailures(0);
            failingTask = FetchControlTestSupport.task(1L, "task-1", JOB_UUID, "RUNNING");
            pendingTask = FetchControlTestSupport.task(2L, "task-2", JOB_UUID, "PENDING");
            runningTask = FetchControlTestSupport.task(3L, "task-3", JOB_UUID, "RUNNING");
            failingAttempt = FetchControlTestSupport.attempt("attempt-1", "task-1", JOB_UUID, 1, "RUNNING");

            when(jobDao.getByJobUuid(JOB_UUID)).thenReturn(job);
            when(jobDao.getByJobUuidForUpdate(JOB_UUID)).thenReturn(job);
            when(jobDao.incrementFailureCounters(eq(JOB_UUID), any())).thenAnswer(inv -> {
                job.setConsecutiveFailures(job.getConsecutiveFailures() + 1);
                job.setTotalFailures(job.getTotalFailures() + 1);
                return 1;
            });
            when(jobDao.markStoppedByFailureThreshold(eq(JOB_UUID), anyString(), anyInt(), anyInt(), any(), any()))
                    .thenAnswer(inv -> {
                        job.setStatus("CANCELLING");
                        return 1;
                    });
            when(taskDao.getByTaskUuid("task-1")).thenReturn(failingTask);
            when(taskDao.getByTaskUuidForUpdate("task-1")).thenReturn(failingTask);
            when(taskDao.updateTerminalStatus(anyString(), anyString(), anyInt(), any(), any(), any(), anyList()))
                    .thenReturn(1);
            when(taskDao.updateStatusConditional(eq("task-3"), eq("CANCELLING"), any(), anyList())).thenReturn(1);
            when(taskDao.listByJobUuidAndStatuses(eq(JOB_UUID), eq(List.of("PENDING")))).thenReturn(List.of(pendingTask));
            when(taskDao.listByJobUuidAndStatuses(eq(JOB_UUID), eq(List.of("RUNNING")))).thenReturn(List.of(runningTask));
            when(attemptDao.getByAttemptUuid("attempt-1")).thenReturn(failingAttempt);
            when(attemptDao.markTerminal(anyString(), anyString(), any(), any(), any(), any(), any(), any(),
                    any(), any(), any(), any(), any(), any(), any(), any(), anyList())).thenReturn(1);
            when(attemptDao.findFirstFailureByJobUuid(JOB_UUID)).thenReturn(failingAttempt);
            doAnswer(inv -> {
                order.add("MEMORY_UPDATE:" + inv.getArgument(0) + ":" + inv.getArgument(3));
                return null;
            }).when(statusService).updateStatus(any(), any(), any(), any(), any(), any());

            AdminFetchSettings settings = FetchControlFakeInfrastructure.settingsWithFailureThresholds(1, 100);
            AdminFetchConfig config = mock(AdminFetchConfig.class);
            when(config.current()).thenReturn(settings);
            service = FetchControlTestSupport.newService(
                    jobDao, taskDao, attemptDao, FetchControlTestSupport.eventDaoMock(),
                    FetchControlTestSupport.eventRecorderMock(new ArrayList<>()),
                    mock(AdminFetchJobCounterService.class), new FetchExecutionOptionsService(config),
                    FetchControlTestSupport.redisMock(), config,
                    FetchControlTestSupport.rabbitMock(new ArrayList<>()), FetchControlTestSupport.rabbitConfig(),
                    mock(FetchTaskClaimDao.class), statusService, FetchControlTestSupport.auditMock(),
                    new OrderTxManager(order), Runnable::run, Runnable::run,
                    FetchControlTestSupport.schedulerMock());
        }
    }

    @Test
    void cancelJobUpdatesMemoryStatusAfterTransactionCommit() {
        CancelFixture f = new CancelFixture();

        f.service.cancelJob(JOB_UUID, Map.of("mode", "GRACEFUL"), "admin");

        assertTrue(!f.order.isEmpty(), "应记录到事务提交和内存状态更新");
        assertEquals("TX_COMMIT", f.order.get(0), "第一条记录必须是事务提交，内存状态更新只能在提交之后：" + f.order);
        assertTrue(f.order.contains("MEMORY_UPDATE:task-2:cancelled"), "PENDING 任务取消后更新内存状态：" + f.order);
        assertTrue(f.order.contains("MEMORY_UPDATE:task-3:cancelling"), "RUNNING 任务优雅取消后更新内存状态：" + f.order);
        assertTrue(f.order.indexOf("MEMORY_UPDATE:task-2:cancelled") > 0);
        assertTrue(f.order.indexOf("MEMORY_UPDATE:task-3:cancelling") > 0);
        verify(f.statusService).updateStatus(eq("task-2"), any(), any(), eq("cancelled"), any(), any());
        verify(f.statusService).updateStatus(eq("task-3"), any(), any(), eq("cancelling"), any(), any());
    }

    @Test
    void cancelJobRollbackDoesNotUpdateMemoryStatus() {
        CancelFixture f = new CancelFixture();
        when(f.taskDao.updateStatusConditional(eq("task-3"), eq("CANCELLING"), any(), anyList()))
                .thenThrow(new RuntimeException("模拟数据库异常"));

        assertThrows(RuntimeException.class, () ->
                f.service.cancelJob(JOB_UUID, Map.of("mode", "GRACEFUL"), "admin"));

        assertTrue(f.order.contains("TX_ROLLBACK"), "事务应回滚");
        assertTrue(f.order.stream().noneMatch(s -> s.startsWith("MEMORY_UPDATE")),
                "事务回滚时不能先更新内存状态：" + f.order);
        verify(f.statusService, never()).updateStatus(any(), any(), any(), any(), any(), any());
    }

    @Test
    void failureThresholdStopUpdatesMemoryStatusAfterTransactionCommit() {
        ThresholdFixture f = new ThresholdFixture();
        JSONObject failure = new JSONObject();
        failure.put("attempt_uuid", "attempt-1");
        failure.put("attempt_no", 1);
        failure.put("task_uuid", "task-1");
        failure.put("job_uuid", JOB_UUID);
        failure.put("status", "failure");
        failure.put("fetched_items_count", 0);
        failure.put("completion_status", "NONE");
        failure.put("message", "boom");
        JSONObject errorDetail = new JSONObject();
        errorDetail.put("errorCategory", "DETERMINISTIC_CONFIG_ERROR");
        errorDetail.put("errorSummary", "boom");
        failure.put("error_detail", errorDetail);

        f.service.recordAttemptResult(failure);

        assertTrue(!f.order.isEmpty());
        assertEquals("TX_COMMIT", f.order.get(0),
                "阈值停止分支的内存状态更新必须在事务提交之后：" + f.order);
        assertTrue(f.order.contains("MEMORY_UPDATE:task-2:cancelled"),
                "阈值停止把 PENDING 任务置 CANCELLED 后，提交后才更新内存状态：" + f.order);
        assertTrue(f.order.contains("MEMORY_UPDATE:task-3:cancelling"),
                "阈值停止把 RUNNING 任务置 CANCELLING 后，提交后才更新内存状态：" + f.order);
        assertTrue(f.order.contains("MEMORY_UPDATE:task-1:failure"),
                "失败任务本身的内存状态也应在提交后更新：" + f.order);
        verify(f.statusService).updateStatus(eq("task-2"), any(), any(), eq("cancelled"), any(), any());
        verify(f.statusService).updateStatus(eq("task-3"), any(), any(), eq("cancelling"), any(), any());
    }
}
