package world.willfrog.alphafrogmicro.frontend.service;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.scheduling.concurrent.ThreadPoolTaskScheduler;
import world.willfrog.alphafrogmicro.common.dao.agent.AdminFetchAttemptDao;
import world.willfrog.alphafrogmicro.common.dao.agent.AdminFetchJobDao;
import world.willfrog.alphafrogmicro.common.dao.agent.AdminFetchTaskDao;
import world.willfrog.alphafrogmicro.common.pojo.agent.AdminFetchAttempt;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

/**
 * 负责人要求的测试 (b)：派发认领与分页「不重不漏」。
 *
 * <p>场景：一个批次有 1200 条 PENDING 任务（超过单页 200 条，需要多轮键集分页），
 * 用 8 个并发线程真实走 {@link FetchControlService#dispatchJob} 的协调循环：
 * 每批调用 {@code listPendingByJobUuidAfterId(jobUuid, afterId, 200)}（id &gt; 上次最大 id），
 * 每个任务在事务内通过 {@code SELECT ... FOR UPDATE SKIP LOCKED} 认领并插入 PENDING 尝试，提交后入队消息。
 * 断言：1200 条任务全部被认领且每条恰好创建 1 个 attempt_no=1 的尝试、1200 条消息全部入队且互不重复，
 * 没有任务被漏掉、也没有任务被重复派发。</p>
 */
class FetchDispatchClaimPaginationTest {

    @Test
    void twelveHundredTasksAreAllClaimedExactlyOnceByKeysetPagination() throws Exception {
        String jobUuid = "job-1200";
        int total = 1200;
        FetchControlTestSupport.InMemoryDispatchState state = new FetchControlTestSupport.InMemoryDispatchState(jobUuid, total);

        AdminFetchTaskDao taskDao = state.taskDao();
        AdminFetchAttemptDao attemptDao = state.attemptDao();
        AdminFetchJobDao jobDao = state.jobDao();
        FetchTaskClaimDao claimDao = state.claimDao();
        List<String> sentMessages = Collections.synchronizedList(new ArrayList<>());
        List<String> recordedEvents = Collections.synchronizedList(new ArrayList<>());
        RabbitTemplate rabbit = FetchControlTestSupport.rabbitMock(sentMessages);
        FetchEventRecorder eventRecorder = FetchControlTestSupport.eventRecorderMock(recordedEvents);
        world.willfrog.alphafrogmicro.common.fetchconfig.AdminFetchConfig config = FetchControlTestSupport.configMock();
        FetchExecutionOptionsService optionsService = new FetchExecutionOptionsService(config);

        ExecutorService dispatchPool = Executors.newFixedThreadPool(8);
        ExecutorService coordinatorPool = Executors.newSingleThreadExecutor();
        FetchControlService serviceWithRealPools = FetchControlTestSupport.newService(
                jobDao, taskDao, attemptDao, FetchControlTestSupport.eventDaoMock(), eventRecorder,
                mock(AdminFetchJobCounterService.class), optionsService, FetchControlTestSupport.redisMock(),
                config, rabbit, FetchControlTestSupport.rabbitConfig(), claimDao,
                mock(FetchTaskStatusService.class), FetchControlTestSupport.auditMock(),
                new FetchControlTestSupport.NoopTxManager(), dispatchPool, coordinatorPool,
                FetchControlTestSupport.schedulerMock());
        try {
            // 非阻塞派发：一轮派发不再自己阻塞等待并发名额，所以容量给足（=任务总数）、间隔 0，
            // 一轮内走完键集分页把所有 1200 条任务认领完（分页断言：每页都带上页最大 id 作为 afterId）。
            serviceWithRealPools.dispatchJob(jobUuid, total, 0);
        } finally {
            dispatchPool.shutdownNow();
            coordinatorPool.shutdownNow();
        }

        // 1) 尝试表：1200 条任务，每条恰好 1 条 attempt_no=1 的尝试，attempt_uuid 互不相同
        assertEquals(total, state.attempts.size(), "每条任务应恰好创建 1 条尝试");
        Set<String> taskUuidsSeen = new HashSet<>();
        Set<String> attemptUuidsSeen = new HashSet<>();
        for (AdminFetchAttempt a : state.attempts) {
            assertNotNull(a.getAttemptUuid());
            assertTrue(a.getAttemptUuid().length() > 0);
            assertEquals(1, a.getAttemptNo().intValue());
            assertEquals("PENDING", a.getStatus());
            assertEquals(jobUuid, a.getJobUuid());
            assertEquals("PENDING", state.tasksByUuid.get(a.getTaskUuid()).getStatus(),
                    "派发认领不改任务状态（由执行侧 started 消息推进 RUNNING）");
            taskUuidsSeen.add(a.getTaskUuid());
            attemptUuidsSeen.add(a.getAttemptUuid());
        }
        assertEquals(total, taskUuidsSeen.size(), "不能漏任务");
        assertEquals(total, attemptUuidsSeen.size(), "不能重复派发同一任务或复用 attempt_uuid");

        // 2) 消息：1200 条，task_uuid 互不重复，都带新字段 attempt_uuid/attempt_no/job_uuid/resolved_params/limits
        assertEquals(total, sentMessages.size());
        Set<String> messageTaskUuids = new HashSet<>();
        for (String raw : sentMessages) {
            JSONObject payload = JSON.parseObject(raw);
            String taskUuid = payload.getString("task_uuid");
            assertNotNull(taskUuid);
            assertTrue(messageTaskUuids.add(taskUuid), "同一条任务不能入队两次：" + taskUuid);
            assertNotNull(payload.getString("attempt_uuid"));
            assertEquals(1, payload.getIntValue("attempt_no"));
            assertEquals(jobUuid, payload.getString("job_uuid"));
            assertNotNull(payload.getJSONObject("resolved_params"));
            JSONObject limits = payload.getJSONObject("limits");
            assertNotNull(limits);
            assertTrue(limits.containsKey("max_runtime_seconds"));
            assertTrue(limits.containsKey("log_max_chars"));
            assertTrue(limits.containsKey("max_pages"));
            assertTrue(limits.containsKey("max_items"));
            assertTrue(limits.containsKey("max_concurrent_requests"));
            assertTrue(limits.containsKey("max_response_bytes"));
        }
        assertEquals(total, messageTaskUuids.size());

        // 3) 分页：键集分页（id > afterId）共 200+200+200+200+200+200 = 6 页以上调用，不使用 offset 分页
        assertTrue(state.keysetAfterIdCalls.size() >= 6,
                "1200 条任务按每页 200 条至少应发生 6 次键集分页查询");
        assertEquals(0L, state.keysetAfterIdCalls.get(0));
        for (int i = 1; i < state.keysetAfterIdCalls.size(); i++) {
            assertTrue(state.keysetAfterIdCalls.get(i) > 0,
                    "后续每页应带上上次最大 id 作为 afterId");
        }
        verify(taskDao, never()).listPendingByJobUuid(org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.anyInt(), org.mockito.ArgumentMatchers.anyInt());
        // 每认领成功 1 条就写 1 条 DISPATCHED 事件（共 1200）
        assertEquals(total, recordedEvents.size());
        verify(eventRecorder, times(total)).record(org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any(),
                org.mockito.ArgumentMatchers.eq(world.willfrog.alphafrogmicro.common.fetchcontrol.FetchTaskEventType.DISPATCHED),
                org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
    }

    @Test
    void taskSkippedBySkipLockedIsNotDispatchedButOthersContinue() {
        String jobUuid = "job-lock";
        FetchControlTestSupport.InMemoryDispatchState state = new FetchControlTestSupport.InMemoryDispatchState(jobUuid, 3);
        // task-2 模拟被另一个事务锁住：SKIP LOCKED 直接跳过（返回 false）
        FetchTaskClaimDao claimDao = state.claimDao();
        org.mockito.Mockito.doReturn(false).when(claimDao).lockPendingTaskRowSkipLocked("task-2");

        List<String> sentMessages = Collections.synchronizedList(new ArrayList<>());
        world.willfrog.alphafrogmicro.common.fetchconfig.AdminFetchConfig config = FetchControlTestSupport.configMock();
        ExecutorService dispatchPool = Executors.newFixedThreadPool(2);
        ExecutorService coordinatorPool = Executors.newSingleThreadExecutor();
        try {
            FetchControlService s2 = FetchControlTestSupport.newService(
                    state.jobDao(), state.taskDao(), state.attemptDao(), FetchControlTestSupport.eventDaoMock(),
                    FetchControlTestSupport.eventRecorderMock(new ArrayList<>()),
                    mock(AdminFetchJobCounterService.class),
                    new FetchExecutionOptionsService(config),
                    FetchControlTestSupport.redisMock(), config,
                    FetchControlTestSupport.rabbitMock(sentMessages), FetchControlTestSupport.rabbitConfig(), claimDao,
                    mock(FetchTaskStatusService.class), FetchControlTestSupport.auditMock(),
                    new FetchControlTestSupport.NoopTxManager(), dispatchPool, coordinatorPool,
                    FetchControlTestSupport.schedulerMock());
            // 容量 2：task-1 和 task-3 各占一个名额；task-2 被 SKIP LOCKED 跳过，不影响其他任务继续
            s2.dispatchJob(jobUuid, 2, 0);
        } finally {
            dispatchPool.shutdownNow();
            coordinatorPool.shutdownNow();
        }

        assertEquals(2, state.attempts.size());
        assertEquals(2, sentMessages.size());
        assertTrue(state.claimedTaskUuids.contains("task-1"));
        assertTrue(!state.claimedTaskUuids.contains("task-2"));
        assertTrue(state.claimedTaskUuids.contains("task-3"));
        // 被跳过的 task-2 仍是 PENDING，后续 PENDING 补偿扫描会继续派发（不写失败、不计失败数）
        assertEquals("PENDING", state.tasksByUuid.get("task-2").getStatus());
    }
}
