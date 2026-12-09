package world.willfrog.agent.tools.router;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import world.willfrog.agent.platform.config.AgentLlmProperties;

import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ToolWeightedLimitServiceTest {

    private static final Map<String, Object> PARAMS = Map.of("tsCode", "000001.SZ");

    @Test
    void tryAcquire_releaseWithinWindow_secondCallerGetsLease() throws Exception {
        ToolWeightedLimitService service = newService(2, 2, 3);
        Optional<ToolWeightedLimitService.WeightLease> first = service.tryAcquire("getStockDaily", PARAMS);
        assertTrue(first.isPresent());
        assertTrue(first.get().waitMillis() >= 0);

        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            CountDownLatch entered = new CountDownLatch(1);
            Future<Optional<ToolWeightedLimitService.WeightLease>> second = executor.submit(() -> {
                entered.countDown();
                return service.tryAcquire("getStockDaily", PARAMS);
            });
            assertTrue(entered.await(1, TimeUnit.SECONDS));
            Thread.sleep(250);
            first.get().release();
            Optional<ToolWeightedLimitService.WeightLease> acquired = second.get(4, TimeUnit.SECONDS);
            assertTrue(acquired.isPresent());
            assertTrue(acquired.get().waitMillis() >= 0);
            acquired.get().release();
        } finally {
            executor.shutdownNow();
        }
    }

    @Test
    void tryAcquire_shortWindowWithoutRelease_returnsEmpty() throws Exception {
        ToolWeightedLimitService service = newService(2, 2, 1);
        Optional<ToolWeightedLimitService.WeightLease> first = service.tryAcquire("getStockDaily", PARAMS);
        assertTrue(first.isPresent());
        try {
            long started = System.nanoTime();
            Optional<ToolWeightedLimitService.WeightLease> second = service.tryAcquire("getStockDaily", PARAMS);
            long elapsedMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
            assertTrue(second.isEmpty());
            assertTrue(elapsedMs >= 800, "短窗口应至少接近 1 秒才放弃，实际 " + elapsedMs + " ms");
        } finally {
            first.get().release();
        }
    }

    @Test
    void acquireWaitSeconds_nullZeroOrNegative_usesDefaultThree() {
        assertEquals(ToolWeightedLimitService.DEFAULT_ACQUIRE_WAIT_SECONDS,
                newService(2, 2, null).currentAcquireWaitSeconds());
        assertEquals(3, newService(2, 2, 0).currentAcquireWaitSeconds());
        assertEquals(3, newService(2, 2, -5).currentAcquireWaitSeconds());
        assertEquals(1, newService(2, 2, 1).currentAcquireWaitSeconds());
    }

    @Test
    void noopLease_waitMillisIsZero() {
        AgentLlmProperties properties = new AgentLlmProperties();
        properties.getRuntime().getParallel().getToolWeightedLimit().setEnabled(false);
        ToolWeightedLimitService service = new ToolWeightedLimitService(properties, new ObjectMapper());

        Optional<ToolWeightedLimitService.WeightLease> lease = service.tryAcquire("getStockDaily", PARAMS);
        assertTrue(lease.isPresent());
        assertEquals(0L, lease.get().waitMillis());
    }

    @Test
    void tryAcquire_interruptedWhileWaiting_returnsEmptyAndRestoresFlag() throws Exception {
        ToolWeightedLimitService service = newService(2, 2, 3);
        Optional<ToolWeightedLimitService.WeightLease> first = service.tryAcquire("getStockDaily", PARAMS);
        assertTrue(first.isPresent());

        CountDownLatch started = new CountDownLatch(1);
        AtomicReference<Optional<ToolWeightedLimitService.WeightLease>> result = new AtomicReference<>();
        AtomicReference<Boolean> interrupted = new AtomicReference<>();
        Thread waiter = new Thread(() -> {
            started.countDown();
            result.set(service.tryAcquire("getStockDaily", PARAMS));
            interrupted.set(Thread.currentThread().isInterrupted());
        });
        waiter.start();
        assertTrue(started.await(1, TimeUnit.SECONDS));
        Thread.sleep(150);
        waiter.interrupt();
        waiter.join(4000);
        assertFalse(waiter.isAlive());
        assertTrue(result.get() != null && result.get().isEmpty());
        assertTrue(Boolean.TRUE.equals(interrupted.get()));
        first.get().release();
    }

    private ToolWeightedLimitService newService(int maxWeight, int toolWeight, Integer acquireWaitSeconds) {
        AgentLlmProperties properties = new AgentLlmProperties();
        AgentLlmProperties.ToolWeightedLimit limit = properties.getRuntime().getParallel().getToolWeightedLimit();
        limit.setEnabled(true);
        limit.setMaxWeight(maxWeight);
        limit.setDefaultWeight(toolWeight);
        limit.setAcquireWaitSeconds(acquireWaitSeconds);
        AgentLlmProperties.ToolWeightEntry entry = new AgentLlmProperties.ToolWeightEntry();
        entry.setWeight(toolWeight);
        entry.setMaxBatchItems(1);
        limit.getTools().put("getStockDaily", entry);
        return new ToolWeightedLimitService(properties, new ObjectMapper());
    }
}
