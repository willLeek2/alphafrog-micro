package world.willfrog.alphafrogmicro.frontend.service;

import org.junit.jupiter.api.Test;
import world.willfrog.alphafrogmicro.common.pojo.agent.AdminIdempotency;

import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 阻塞项 4：幂等创建并发安全（同一幂等键并发只创建一个批次）。
 *
 * <p>实现方式：在同一个数据库事务里先获取 PostgreSQL 事务级咨询锁
 * {@code pg_advisory_xact_lock(namespace, key)}（按 operatorId + action + idempotencyKey 计算），
 * 再查询/插占位/调用创建回调/完成占位。本地测试用 {@link FetchControlFakeInfrastructure.FakeAdvisoryLockDao}
 * 模拟「同键互斥、事务提交或回滚自动释放」的锁语义，用内存幂等记录表模拟提交/回滚效果。</p>
 *
 * <p><b>验证边界：</b>本地测试验证控制面事务边界、加锁顺序、同键互斥与重放/冲突/回滚行为；
 * 真实 PostgreSQL 上 advisory lock 的 SQL 执行、事务提交/回滚自动释放、多实例跨进程互斥
 * 仍需在 PostgreSQL 集成/联调环境验证（本地没有连库测试基础设施）。</p>
 */
class FetchIdempotencyConcurrencyTest {

    private static final String OPERATOR = "admin-1";
    private static final String ACTION = FetchControlService.IDEM_ACTION_FETCH_JOB_CREATE;
    private static final String KEY = "idem-key-1";

    private static FetchIdempotencyService newService(FetchControlFakeInfrastructure.FakeAdvisoryLockDao lockDao,
                                                      FetchControlFakeInfrastructure.FakeIdempotencyDao idemDao) {
        return new FetchIdempotencyService(idemDao, lockDao, new FetchControlTestSupport.NoopTxManager());
    }

    @Test
    void twoConcurrentRequestsWithSameKeyCreateOnlyOneBatchAndSecondReplays() throws Exception {
        FetchControlFakeInfrastructure.FakeAdvisoryLockDao lockDao =
                new FetchControlFakeInfrastructure.FakeAdvisoryLockDao();
        FetchControlFakeInfrastructure.FakeIdempotencyDao idemDao =
                new FetchControlFakeInfrastructure.FakeIdempotencyDao();
        FetchIdempotencyService service = newService(lockDao, idemDao);

        AtomicInteger creatorCalls = new AtomicInteger();
        CountDownLatch startGate = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            List<Future<FetchIdempotencyService.IdempotencyResult>> futures = new ArrayList<>();
            for (int i = 0; i < 2; i++) {
                futures.add(pool.submit(() -> {
                    startGate.await(3, TimeUnit.SECONDS);
                    return service.execute(OPERATOR, ACTION, KEY, "hash-same", placeholderId -> {
                        creatorCalls.incrementAndGet();
                        // 模拟创建批次耗时，放大两个请求同键竞态窗口
                        try {
                            Thread.sleep(150);
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            throw new IllegalStateException(e);
                        }
                        return new FetchIdempotencyService.CreateOutcome("job-1",
                                Map.of("jobUuid", "job-1", "status", "PENDING"));
                    });
                }));
            }
            startGate.countDown();
            List<FetchIdempotencyService.IdempotencyResult> results = new ArrayList<>();
            for (Future<FetchIdempotencyService.IdempotencyResult> f : futures) {
                results.add(f.get(10, TimeUnit.SECONDS));
            }

            // 创建回调只执行一次：只创建一个批次
            assertEquals(1, creatorCalls.get(), "同一幂等键并发请求只能真正创建一次批次");
            assertEquals(1, idemDao.rowCount(), "幂等表中只应有一条同键记录");
            int replayCount = 0;
            for (FetchIdempotencyService.IdempotencyResult r : results) {
                assertEquals("job-1", r.targetId());
                if (r.replay()) {
                    replayCount++;
                    assertEquals(Boolean.TRUE, r.response().get("idempotentReplay"));
                }
            }
            assertEquals(1, replayCount, "两个请求中应有一个首次创建、一个命中已完成记录重放");
            AdminIdempotency stored = idemDao.findByKey(OPERATOR, ACTION, KEY);
            assertNotNull(stored);
            assertEquals("COMPLETED", stored.getStatus());
            assertEquals("job-1", stored.getTargetId());
            assertFalse(lockDao.anyLockHeld(), "事务结束后咨询锁应已释放");
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void sameKeyWithDifferentContentReturnsConflictWithoutCallingCreatorAgain() {
        FetchControlFakeInfrastructure.FakeAdvisoryLockDao lockDao =
                new FetchControlFakeInfrastructure.FakeAdvisoryLockDao();
        FetchControlFakeInfrastructure.FakeIdempotencyDao idemDao =
                new FetchControlFakeInfrastructure.FakeIdempotencyDao();
        FetchIdempotencyService service = newService(lockDao, idemDao);

        FetchIdempotencyService.IdempotencyResult first = service.execute(OPERATOR, ACTION, KEY, "hash-a",
                placeholderId -> new FetchIdempotencyService.CreateOutcome("job-1", Map.of("jobUuid", "job-1")));
        assertFalse(first.replay());

        AtomicInteger creatorCalls = new AtomicInteger();
        FetchApiException ex = assertThrows(FetchApiException.class, () ->
                service.execute(OPERATOR, ACTION, KEY, "hash-b", placeholderId -> {
                    creatorCalls.incrementAndGet();
                    return new FetchIdempotencyService.CreateOutcome("job-2", Map.of("jobUuid", "job-2"));
                }));
        assertEquals("IDEMPOTENCY_KEY_CONFLICT", ex.getErrorCode());
        assertEquals(409, ex.getHttpStatus());
        assertEquals(0, creatorCalls.get(), "内容冲突不应再次调用创建回调");
        assertEquals(1, idemDao.rowCount());
    }

    @Test
    void failedCreatorRollsBackPlaceholderAndSameKeyCanRetry() {
        FetchControlFakeInfrastructure.FakeAdvisoryLockDao lockDao =
                new FetchControlFakeInfrastructure.FakeAdvisoryLockDao();
        FetchControlFakeInfrastructure.FakeIdempotencyDao idemDao =
                new FetchControlFakeInfrastructure.FakeIdempotencyDao();
        FetchIdempotencyService service = newService(lockDao, idemDao);

        FetchApiException failure = assertThrows(FetchApiException.class, () ->
                service.execute(OPERATOR, ACTION, KEY, "hash-a", placeholderId -> {
                    throw FetchApiException.tooManyRequests("QUOTA_EXCEEDED", "配额已满");
                }));
        assertEquals("QUOTA_EXCEEDED", failure.getErrorCode());
        // 创建失败整个事务回滚：占位记录不残留，咨询锁释放
        assertNull(idemDao.findByKey(OPERATOR, ACTION, KEY), "创建失败回滚后不应残留 PROCESSING 占位记录");
        assertEquals(0, idemDao.rowCount());
        assertFalse(lockDao.anyLockHeld(), "事务回滚后咨询锁应释放");

        // 用同一个键重新提交（这次创建成功）应能正常创建
        FetchIdempotencyService.IdempotencyResult retry = service.execute(OPERATOR, ACTION, KEY, "hash-a",
                placeholderId -> new FetchIdempotencyService.CreateOutcome("job-2",
                        Collections.singletonMap("jobUuid", "job-2")));
        assertFalse(retry.replay());
        assertEquals("job-2", retry.targetId());
        AdminIdempotency stored = idemDao.findByKey(OPERATOR, ACTION, KEY);
        assertNotNull(stored);
        assertEquals("COMPLETED", stored.getStatus());
        assertEquals("job-2", stored.getTargetId());
    }

    @Test
    void cleanupStaleProcessingDeletesOnlyOldProcessingRows() {
        FetchControlFakeInfrastructure.FakeAdvisoryLockDao lockDao =
                new FetchControlFakeInfrastructure.FakeAdvisoryLockDao();
        FetchControlFakeInfrastructure.FakeIdempotencyDao idemDao =
                new FetchControlFakeInfrastructure.FakeIdempotencyDao();
        FetchIdempotencyService service = newService(lockDao, idemDao);
        OffsetDateTime now = OffsetDateTime.now();

        AdminIdempotency oldProcessing = new AdminIdempotency();
        oldProcessing.setOperatorId(OPERATOR);
        oldProcessing.setAction(ACTION);
        oldProcessing.setTargetId(FetchIdempotencyService.PLACEHOLDER_TARGET_ID);
        oldProcessing.setIdempotencyKey("stale-key");
        oldProcessing.setRequestHash("h");
        oldProcessing.setStatus(FetchIdempotencyService.STATUS_PROCESSING);
        oldProcessing.setResponseJson("{}");
        oldProcessing.setCreatedAt(now.minusHours(2));
        oldProcessing.setUpdatedAt(now.minusHours(2));
        idemDao.seed(oldProcessing);

        AdminIdempotency freshProcessing = new AdminIdempotency();
        freshProcessing.setOperatorId(OPERATOR);
        freshProcessing.setAction(ACTION);
        freshProcessing.setTargetId(FetchIdempotencyService.PLACEHOLDER_TARGET_ID);
        freshProcessing.setIdempotencyKey("fresh-key");
        freshProcessing.setRequestHash("h");
        freshProcessing.setStatus(FetchIdempotencyService.STATUS_PROCESSING);
        freshProcessing.setResponseJson("{}");
        freshProcessing.setCreatedAt(now.minusMinutes(1));
        freshProcessing.setUpdatedAt(now.minusMinutes(1));
        idemDao.seed(freshProcessing);

        AdminIdempotency oldCompleted = new AdminIdempotency();
        oldCompleted.setOperatorId(OPERATOR);
        oldCompleted.setAction(ACTION);
        oldCompleted.setTargetId("job-old");
        oldCompleted.setIdempotencyKey("completed-key");
        oldCompleted.setRequestHash("h");
        oldCompleted.setStatus(FetchIdempotencyService.STATUS_COMPLETED);
        oldCompleted.setResponseJson("{}");
        oldCompleted.setCreatedAt(now.minusHours(2));
        oldCompleted.setUpdatedAt(now.minusHours(2));
        idemDao.seed(oldCompleted);

        int deleted = service.cleanupStaleProcessing(now.minusMinutes(10));
        assertEquals(1, deleted, "只删除明显早于 cutoff 且仍为 PROCESSING 的残留占位记录");
        assertNull(idemDao.findByKey(OPERATOR, ACTION, "stale-key"));
        assertNotNull(idemDao.findByKey(OPERATOR, ACTION, "fresh-key"));
        assertNotNull(idemDao.findByKey(OPERATOR, ACTION, "completed-key"));
    }

    @Test
    void advisoryLockKeyDependsOnOperatorActionAndKey() {
        int base = FetchAdvisoryLockKeys.idempotencyKey("admin-1", ACTION, "key-1");
        assertEquals(base, FetchAdvisoryLockKeys.idempotencyKey("admin-1", ACTION, "key-1"));
        assertTrue(base != FetchAdvisoryLockKeys.idempotencyKey("admin-2", ACTION, "key-1"));
        assertTrue(base != FetchAdvisoryLockKeys.idempotencyKey("admin-1", "OTHER_ACTION", "key-1"));
        assertTrue(base != FetchAdvisoryLockKeys.idempotencyKey("admin-1", ACTION, "key-2"));
        assertTrue(FetchAdvisoryLockKeys.IDEMPOTENCY_NAMESPACE != FetchAdvisoryLockKeys.QUOTA_NAMESPACE);
        assertTrue(FetchAdvisoryLockKeys.quotaKey("admin-1") != FetchAdvisoryLockKeys.quotaKey("admin-2"));
    }
}
