package world.willfrog.alphafrogmicro.frontend.service;

import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionTemplate;
import world.willfrog.alphafrogmicro.common.dao.agent.AdminFetchAttemptDao;
import world.willfrog.alphafrogmicro.common.dao.agent.AdminFetchJobDao;
import world.willfrog.alphafrogmicro.common.dao.agent.AdminFetchTaskDao;
import world.willfrog.alphafrogmicro.common.dao.agent.AdminFetchTaskEventDao;
import world.willfrog.alphafrogmicro.common.fetchconfig.AdminFetchConfig;
import world.willfrog.alphafrogmicro.common.fetchconfig.AdminFetchSettings;
import world.willfrog.alphafrogmicro.common.pojo.agent.AdminFetchJob;
import world.willfrog.alphafrogmicro.common.pojo.agent.AdminFetchTask;
import world.willfrog.alphafrogmicro.frontend.service.AdminFetchJobExpansionService.LeafTask;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 阻塞项 6：按管理员并发配额在并发请求下严格串行（同一管理员同时创建多个批次不会突破配额）。
 *
 * <p>实现方式：创建批次时，在同一事务里先拿幂等键事务级咨询锁（如果走幂等创建），
 * 再拿按管理员 createdBy 计算的配额咨询锁，然后做配额检查与插入。固定锁顺序（幂等键锁 → 配额锁）
 * 避免死锁；事务提交/回滚后两把锁自动释放。</p>
 *
 * <p><b>验证边界：</b>本地测试用 {@link FetchControlFakeInfrastructure.FakeAdvisoryLockDao} 模拟
 * PostgreSQL {@code pg_advisory_xact_lock} 的互斥与事务释放语义，并用内存批次/任务表模拟
 * {@code countActiveByCreatedBy} 的新口径（批次下只要还有 PENDING/RUNNING/CANCELLING 任务就占一个名额）。
 * 真实 PostgreSQL 上锁的 SQL 执行、锁等待、事务回滚释放以及跨实例并发需要 PostgreSQL 集成环境验证。</p>
 */
class FetchQuotaConcurrencyTest {

    private static final Set<String> ACTIVE_TASK_STATUSES = Set.of("PENDING", "RUNNING", "CANCELLING");

    /** 内存批次/任务表，模拟 countActiveByCreatedBy 的「按任务状态占用名额」口径。 */
    private static final class JobStore {
        final List<AdminFetchJob> jobs = Collections.synchronizedList(new ArrayList<>());
        final List<AdminFetchTask> tasks = Collections.synchronizedList(new ArrayList<>());

        AdminFetchJobDao jobDao() {
            AdminFetchJobDao dao = mock(AdminFetchJobDao.class);
            when(dao.insert(any(AdminFetchJob.class))).thenAnswer(inv -> {
                jobs.add(inv.getArgument(0));
                return 1;
            });
            when(dao.getByJobUuid(anyString())).thenAnswer(inv -> findJob(inv.getArgument(0)));
            when(dao.getByJobUuidForUpdate(anyString())).thenAnswer(inv -> findJob(inv.getArgument(0)));
            when(dao.countActiveByCreatedBy(anyString())).thenAnswer(inv -> {
                String createdBy = inv.getArgument(0);
                int active = 0;
                synchronized (jobs) {
                    for (AdminFetchJob job : jobs) {
                        if (!createdBy.equals(job.getCreatedBy())) {
                            continue;
                        }
                        synchronized (tasks) {
                            for (AdminFetchTask task : tasks) {
                                if (job.getJobUuid().equals(task.getJobUuid())
                                        && ACTIVE_TASK_STATUSES.contains(task.getStatus())) {
                                    active++;
                                    break;
                                }
                            }
                        }
                    }
                }
                return active;
            });
            return dao;
        }

        AdminFetchTaskDao taskDao() {
            AdminFetchTaskDao dao = mock(AdminFetchTaskDao.class);
            when(dao.insert(any(AdminFetchTask.class))).thenAnswer(inv -> {
                tasks.add(inv.getArgument(0));
                return 1;
            });
            when(dao.getByTaskUuid(anyString())).thenAnswer(inv -> {
                String uuid = inv.getArgument(0);
                synchronized (tasks) {
                    for (AdminFetchTask task : tasks) {
                        if (uuid.equals(task.getTaskUuid())) {
                            return task;
                        }
                    }
                }
                return null;
            });
            return dao;
        }

        private AdminFetchJob findJob(String jobUuid) {
            synchronized (jobs) {
                for (AdminFetchJob job : jobs) {
                    if (jobUuid.equals(job.getJobUuid())) {
                        return job;
                    }
                }
            }
            return null;
        }
    }

    private static final class Harness {
        final JobStore store = new JobStore();
        final FetchControlFakeInfrastructure.FakeAdvisoryLockDao lockDao =
                new FetchControlFakeInfrastructure.FakeAdvisoryLockDao();
        final FetchControlFakeInfrastructure.FakeIdempotencyDao idemDao =
                new FetchControlFakeInfrastructure.FakeIdempotencyDao();
        final AdminFetchJobService service;

        Harness(int quotaLimit, CyclicBarrier barrier) {
            AdminFetchSettings settings = FetchControlFakeInfrastructure.settingsWithUserQuota(quotaLimit);
            AdminFetchConfig config = mock(AdminFetchConfig.class);
            when(config.current()).thenReturn(settings);
            AdminFetchJobDao jobDao = store.jobDao();
            AdminFetchTaskDao taskDao = store.taskDao();
            FetchIdempotencyService idempotencyService = new FetchIdempotencyService(
                    idemDao, lockDao, new FetchControlTestSupport.NoopTxManager());

            AdminFetchJobExpansionService expansionService = mock(AdminFetchJobExpansionService.class);
            when(expansionService.getString(any(), anyString())).thenAnswer(inv -> {
                Map<?, ?> body = inv.getArgument(0);
                Object v = body.get(inv.getArgument(1));
                return v == null ? null : String.valueOf(v);
            });
            when(expansionService.expandJobBodyCollectingErrors(any(), any(), any())).thenAnswer(inv -> {
                if (barrier != null) {
                    // 两个并发请求都走到「配额检查之前」再一起继续，确保它们真的同时竞争配额
                    barrier.await(3, TimeUnit.SECONDS);
                }
                List<LeafTask> leaves = new ArrayList<>();
                LeafTask leaf = new LeafTask();
                leaf.taskName = "stock_daily";
                leaf.taskSubType = 1;
                leaf.taskParams = new LinkedHashMap<>();
                leaf.sourceKind = "tasks";
                leaf.sourceIndex = 1;
                leaf.taskSetMode = "single";
                leaf.paramsSummary = "{}";
                leaf.inputParams = "{}";
                leaves.add(leaf);
                return leaves;
            });
            when(expansionService.buildDispatchPayload(anyString(), anyString(), anyInt(), any())).thenReturn("{}");

            this.service = new AdminFetchJobService(
                    jobDao, lockDao, taskDao, mock(AdminFetchAttemptDao.class), mock(AdminFetchTaskEventDao.class),
                    expansionService, mock(AdminFetchJobPreviewService.class), idempotencyService,
                    new FetchExecutionOptionsService(config), mock(FetchControlService.class),
                    FetchControlTestSupport.redisMock(), mock(FetchQueueService.class),
                    FetchControlTestSupport.auditMock(), config);
        }
    }

    private static Map<String, Object> createBody(String label) {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("mode", "tasks");
        body.put("label", label);
        return body;
    }

    @Test
    void sameAdminConcurrentDifferentKeysWithQuotaOneAllowsExactlyOneJob() throws Exception {
        CyclicBarrier barrier = new CyclicBarrier(2);
        Harness h = new Harness(1, barrier);
        CountDownLatch startGate = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2, r -> {
            Thread t = new Thread(r);
            t.setDaemon(true);
            return t;
        });
        try {
            Callable<Object> taskA = () -> {
                startGate.await(3, TimeUnit.SECONDS);
                try {
                    return h.service.createJob(createBody("label-a"), "admin-1", "admin-1", "key-a");
                } catch (FetchApiException e) {
                    return e;
                }
            };
            Callable<Object> taskB = () -> {
                startGate.await(3, TimeUnit.SECONDS);
                try {
                    return h.service.createJob(createBody("label-b"), "admin-1", "admin-1", "key-b");
                } catch (FetchApiException e) {
                    return e;
                }
            };
            Future<Object> fa = pool.submit(taskA);
            Future<Object> fb = pool.submit(taskB);
            startGate.countDown();
            Object ra = fa.get(10, TimeUnit.SECONDS);
            Object rb = fb.get(10, TimeUnit.SECONDS);

            int success = 0;
            int quotaExceeded = 0;
            for (Object r : List.of(ra, rb)) {
                if (r instanceof FetchApiException e) {
                    assertEquals("QUOTA_EXCEEDED", e.getErrorCode());
                    assertEquals(429, e.getHttpStatus());
                    quotaExceeded++;
                } else {
                    @SuppressWarnings("unchecked")
                    Map<String, Object> result = (Map<String, Object>) r;
                    assertNotNull(result.get("jobUuid"));
                    success++;
                }
            }
            assertEquals(1, success, "配额上限 1 时两个并发请求只能有一个创建成功");
            assertEquals(1, quotaExceeded, "另一个请求应收到 QUOTA_EXCEEDED");
            assertEquals(1, h.store.jobs.size(), "数据库里只能留下 1 个批次");
            assertEquals(1, h.store.tasks.size(), "只能留下 1 条任务");
            assertEquals(1, h.idemDao.rowCount(), "失败方占位记录应随事务回滚删除，只保留成功方的幂等记录");
            assertFalse(h.lockDao.anyLockHeld(), "事务结束后幂等锁与配额锁都应释放");

            // 验证固定加锁顺序：同一个线程里先拿幂等键锁，再拿管理员配额锁
            for (Thread thread : Thread.getAllStackTraces().keySet()) {
                List<Integer> namespaces = h.lockDao.namespacesAcquiredByThread(thread.getName());
                if (namespaces.isEmpty()) {
                    continue;
                }
                assertEquals(List.of(FetchAdvisoryLockKeys.IDEMPOTENCY_NAMESPACE, FetchAdvisoryLockKeys.QUOTA_NAMESPACE),
                        namespaces, "锁顺序必须是：先幂等键锁，后管理员配额锁");
            }
            assertTrue(h.lockDao.acquireCount() >= 4, "两个请求各自至少拿过幂等锁和配额锁");
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void differentAdminsDoNotBlockEachOtherOnQuotaLock() throws Exception {
        Harness h = new Harness(1, null);
        CountDownLatch held = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        Thread holder = new Thread(() -> {
            new TransactionTemplate(new FetchControlTestSupport.NoopTxManager()).executeWithoutResult(status -> {
                // 模拟管理员 admin-1 正持有自己的配额锁
                h.lockDao.acquireXactLock(FetchAdvisoryLockKeys.QUOTA_NAMESPACE,
                        FetchAdvisoryLockKeys.quotaKey("admin-1"));
                held.countDown();
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
            });
        }, "quota-holder-admin-1");
        holder.setDaemon(true);
        holder.start();
        assertTrue(held.await(3, TimeUnit.SECONDS), "持有 admin-1 配额锁的线程应已启动");

        try {
            long begin = System.currentTimeMillis();
            // admin-2 的配额锁键与 admin-1 不同，不应该被 admin-1 阻塞
            Map<String, Object> result = h.service.createJob(createBody("label-2"), "admin-2", "admin-2", "key-2");
            long elapsed = System.currentTimeMillis() - begin;
            assertNotNull(result.get("jobUuid"));
            assertTrue(elapsed < 1000, "不同管理员的创建不应互相阻塞；耗时 " + elapsed + "ms");
            assertEquals(1, h.store.jobs.size());
            assertEquals("admin-2", h.store.jobs.get(0).getCreatedBy());
        } finally {
            release.countDown();
            holder.join(3000);
        }
        assertFalse(h.lockDao.anyLockHeld(), "所有事务结束后不应有残留锁");
    }

    @Test
    void twoDifferentAdminsConcurrentlyBothCreateSuccessfully() throws Exception {
        CyclicBarrier barrier = new CyclicBarrier(2);
        Harness h = new Harness(1, barrier);
        CountDownLatch startGate = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<Map<String, Object>> f1 = pool.submit(() -> {
                startGate.await(3, TimeUnit.SECONDS);
                return h.service.createJob(createBody("label-a"), "admin-a", "admin-a", "key-a");
            });
            Future<Map<String, Object>> f2 = pool.submit(() -> {
                startGate.await(3, TimeUnit.SECONDS);
                return h.service.createJob(createBody("label-b"), "admin-b", "admin-b", "key-b");
            });
            startGate.countDown();
            Map<String, Object> r1 = f1.get(10, TimeUnit.SECONDS);
            Map<String, Object> r2 = f2.get(10, TimeUnit.SECONDS);
            assertNotNull(r1.get("jobUuid"));
            assertNotNull(r2.get("jobUuid"));
            assertTrue(!r1.get("jobUuid").equals(r2.get("jobUuid")));
            assertEquals(2, h.store.jobs.size());
            assertEquals(2, h.store.tasks.size());
            for (AdminFetchJob job : h.store.jobs) {
                assertEquals("PENDING", job.getStatus());
            }
            var storedA = h.idemDao.findByKey("admin-a", FetchControlService.IDEM_ACTION_FETCH_JOB_CREATE, "key-a");
            assertNotNull(storedA);
            assertEquals("COMPLETED", storedA.getStatus());
            assertEquals(r1.get("jobUuid"), storedA.getTargetId(), "占位记录应已把 target_id 改写为批次编号");
        } finally {
            pool.shutdownNow();
        }
    }
}
