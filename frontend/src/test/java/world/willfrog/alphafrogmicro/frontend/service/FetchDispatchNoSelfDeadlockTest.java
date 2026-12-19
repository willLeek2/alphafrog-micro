package world.willfrog.alphafrogmicro.frontend.service;

import org.junit.jupiter.api.Test;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import world.willfrog.alphafrogmicro.common.dao.agent.AdminFetchAttemptDao;
import world.willfrog.alphafrogmicro.common.dao.agent.AdminFetchJobDao;
import world.willfrog.alphafrogmicro.common.dao.agent.AdminFetchTaskDao;
import world.willfrog.alphafrogmicro.common.pojo.agent.AdminFetchAttempt;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

/**
 * 负责人要求的测试 (c)：派发路径不会在同一个线程池里等待自己而卡死。
 *
 * <p>旧实现 {@code AdminFetchJobExpansionService.dispatchJobAsync} 用 {@code @Async("fetchJobDispatchExecutor")}
 * 把「协调循环」本身丢进 {@code fetchJobDispatchExecutor}，循环里又把每个任务的派发
 * {@code CompletableFuture.runAsync(..., fetchJobDispatchExecutor)} 提交到同一个线程池，然后
 * {@code allOf(...).join()} 等待。当线程池只有 1 个线程（或并发容量占满）时，协调线程占着唯一的线程
 * 等任务执行，而任务永远排不上队，形成自我等待死锁。</p>
 *
 * <p>新实现把协调循环放在独立的 {@code fetchControlCoordinatorExecutor}，单任务认领+入队放在
 * {@code fetchJobDispatchExecutor}。本测试故意把 {@code fetchJobDispatchExecutor} 设为只有 1 个线程的
 * 线程池（旧实现必死锁的最小配置），调用 {@link FetchControlService#dispatchJobAsync} 派发 25 条任务，
 * 要求在 5 秒内全部完成认领与入队；超时即判定为自等待死锁失败。</p>
 */
class FetchDispatchNoSelfDeadlockTest {

    @Test
    void dispatchCompletesWithSingleThreadDispatchPool() throws Exception {
        String jobUuid = "job-deadlock";
        int total = 25;
        FetchControlTestSupport.InMemoryDispatchState state = new FetchControlTestSupport.InMemoryDispatchState(jobUuid, total);

        AdminFetchTaskDao taskDao = state.taskDao();
        AdminFetchAttemptDao attemptDao = state.attemptDao();
        AdminFetchJobDao jobDao = state.jobDao();
        FetchTaskClaimDao claimDao = state.claimDao();
        List<String> sentMessages = Collections.synchronizedList(new ArrayList<>());
        RabbitTemplate rabbit = FetchControlTestSupport.rabbitMock(sentMessages);
        world.willfrog.alphafrogmicro.common.fetchconfig.AdminFetchConfig config = FetchControlTestSupport.configMock();

        // 关键：单任务派发线程池只有 1 个线程（旧实现会在这种配置下死锁）
        ExecutorService singleThreadDispatchPool = Executors.newSingleThreadExecutor(named("dispatch-pool-1"));
        ExecutorService coordinatorPool = Executors.newSingleThreadExecutor(named("coordinator-pool-1"));

        FetchControlService service = FetchControlTestSupport.newService(
                jobDao, taskDao, attemptDao, FetchControlTestSupport.eventDaoMock(),
                FetchControlTestSupport.eventRecorderMock(new ArrayList<>()),
                mock(AdminFetchJobCounterService.class),
                new FetchExecutionOptionsService(config),
                FetchControlTestSupport.redisMock(), config, rabbit,
                FetchControlTestSupport.rabbitConfig(), claimDao,
                mock(FetchTaskStatusService.class), FetchControlTestSupport.auditMock(),
                new FetchControlTestSupport.NoopTxManager(),
                singleThreadDispatchPool, coordinatorPool, FetchControlTestSupport.schedulerMock());

        try {
            // 非阻塞派发：一轮里按 worker_threads 名额认领任务并直接入队，不再把任务丢回同一个线程池再等待；
            // 容量给足（=任务总数）时，即使派发线程池只有 1 个线程，也应立即完成全部 25 条。
            service.dispatchJobAsync(jobUuid, total, 0);
            long deadline = System.currentTimeMillis() + 5000L;
            while (System.currentTimeMillis() < deadline) {
                if (state.attempts.size() == total && sentMessages.size() == total) {
                    break;
                }
                Thread.sleep(20);
            }
            assertEquals(total, state.attempts.size(),
                    "派发未在 5 秒内完成：单线程派发池 + 独立协调线程池下不应自我等待死锁");
            assertEquals(total, sentMessages.size(), "25 条任务消息应全部入队");
            assertTrue(coordinatorPool.isShutdown() == false);
        } finally {
            coordinatorPool.shutdownNow();
            singleThreadDispatchPool.shutdownNow();
        }
    }

    private static ThreadFactory named(String prefix) {
        AtomicInteger n = new AtomicInteger(1);
        return r -> {
            Thread t = new Thread(r, prefix + "-" + n.getAndIncrement());
            t.setDaemon(true);
            return t;
        };
    }
}
