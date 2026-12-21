package world.willfrog.agent.platform.service;

import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;
import world.willfrog.agent.platform.mapper.AgentRunTraceDetailMapper;
import world.willfrog.agent.platform.service.AgentRunTraceTestSupport.FakeClock;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 调用序号分配器：Redis 主路径、异常退路与数据库查重、恢复对齐、状态清理。
 * 全部使用伪 Redis 实现与 mock Mapper，不连接真实 Redis 或 PostgreSQL。
 */
class AgentRunTraceCallSeqAllocatorTest {

    private static final String KEY_PREFIX = "agent:run:trace_call_seq:";

    @Test
    void primaryPathUsesSetNxInitialValueIncrementAndRefreshesTtl() {
        FakeClock clock = new FakeClock(1_700_000_000_000L);
        FakeRedisOps ops = new FakeRedisOps();
        AgentRunTraceDetailMapper mapper = mock(AgentRunTraceDetailMapper.class);
        AgentRunTraceCallSeqAllocator allocator = newAllocator(ops, mapper, clock,
                Duration.ofHours(24), TimeUnit.HOURS.toMillis(24), 100);
        long base = 1_700_000_000_000L * 1000L;

        long first = allocator.next("run-1");
        long second = allocator.next("run-1");

        assertEquals(base + 1L, first);
        assertEquals(base + 2L, second);
        assertEquals(KEY_PREFIX + "run-1", ops.setIfAbsentKeys.get(0));
        assertEquals(Long.toString(base), ops.setIfAbsentValues.get(0));
        assertEquals(Duration.ofHours(24), ops.setIfAbsentTtls.get(0));
        assertEquals(List.of(Duration.ofHours(24), Duration.ofHours(24)), ops.expireTtls);
        assertTrue(ops.alignFloors.isEmpty());
        verify(mapper, never()).countByRunIdAndCallSeq(anyString(), anyLong());
    }

    @Test
    void primaryPathRespectsExistingKeyFromAnotherInstance() {
        FakeClock clock = new FakeClock(2_000L);
        FakeRedisOps ops = new FakeRedisOps();
        long base = 2_000L * 1000L;
        ops.values.put(KEY_PREFIX + "run-existing", Long.toString(base + 500L));
        AgentRunTraceCallSeqAllocator allocator = newAllocator(ops, mock(AgentRunTraceDetailMapper.class),
                clock, Duration.ofHours(24), TimeUnit.HOURS.toMillis(24), 100);

        assertEquals(base + 501L, allocator.next("run-existing"));
        assertEquals(base + 502L, allocator.next("run-existing"));
        assertEquals(2, ops.setIfAbsentKeys.size());
        assertEquals(2, ops.incrementCalls);
    }

    @Test
    void redisFailureFallsBackToTimePlusIncrementAndIncrementsUntilDatabaseUnique() {
        FakeClock clock = new FakeClock(5_000L);
        long base = 5_000_000L;
        FakeRedisOps ops = new FakeRedisOps();
        ops.failure = new RuntimeException("redis unavailable");
        AgentRunTraceDetailMapper mapper = mock(AgentRunTraceDetailMapper.class);
        when(mapper.countByRunIdAndCallSeq(eq("run-f"), anyLong())).thenAnswer(invocation -> {
            long seq = invocation.getArgument(1);
            return seq == base + 1L ? 2 : 0;
        });
        AgentRunTraceCallSeqAllocator allocator = newAllocator(ops, mapper, clock,
                Duration.ofHours(24), TimeUnit.HOURS.toMillis(24), 100);

        long first = allocator.next("run-f");
        assertEquals(base + 2L, first, "首个候选被数据库占用时递增到不重复");
        verify(mapper).countByRunIdAndCallSeq("run-f", base + 1L);
        verify(mapper).countByRunIdAndCallSeq("run-f", base + 2L);

        long second = allocator.next("run-f");
        assertEquals(base + 3L, second, "同实例已发最大值以内的候选会抬高避免重复");
        verify(mapper).countByRunIdAndCallSeq("run-f", base + 3L);
    }

    @Test
    void fallbackFormulaAdvancesWithClockAndNeverThrowsWhenDatabaseCheckFails() {
        FakeClock clock = new FakeClock(5_000L);
        FakeRedisOps ops = new FakeRedisOps();
        ops.failure = new RuntimeException("redis unavailable");
        AgentRunTraceDetailMapper mapper = mock(AgentRunTraceDetailMapper.class);
        when(mapper.countByRunIdAndCallSeq(anyString(), anyLong())).thenThrow(new RuntimeException("db unavailable"));
        AgentRunTraceCallSeqAllocator allocator = newAllocator(ops, mapper, clock,
                Duration.ofHours(24), TimeUnit.HOURS.toMillis(24), 100);

        long first = allocator.next("run-t");
        assertEquals(5_000_001L, first);
        clock.advance(1L);
        long second = allocator.next("run-t");
        assertEquals(5_001_002L, second);
    }

    @Test
    void fallbackIsSerializedPerRunSoConcurrentAllocationsAreDistinct() throws Exception {
        FakeClock clock = new FakeClock(9_000L);
        FakeRedisOps ops = new FakeRedisOps();
        ops.failure = new RuntimeException("redis unavailable");
        AgentRunTraceDetailMapper mapper = mock(AgentRunTraceDetailMapper.class);
        when(mapper.countByRunIdAndCallSeq(anyString(), anyLong())).thenReturn(0);
        AgentRunTraceCallSeqAllocator allocator = newAllocator(ops, mapper, clock,
                Duration.ofHours(24), TimeUnit.HOURS.toMillis(24), 100);

        int threadCount = 8;
        ExecutorService pool = Executors.newFixedThreadPool(threadCount);
        CountDownLatch ready = new CountDownLatch(threadCount);
        CountDownLatch go = new CountDownLatch(1);
        List<Future<Long>> futures = new ArrayList<>();
        try {
            for (int i = 0; i < threadCount; i++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    go.await(5, TimeUnit.SECONDS);
                    return allocator.next("run-c");
                }));
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            go.countDown();
            Set<Long> values = new HashSet<>();
            for (Future<Long> future : futures) {
                long value = future.get(5, TimeUnit.SECONDS);
                assertTrue(value >= 9_000_001L);
                values.add(value);
            }
            assertEquals(threadCount, values.size(), "同一运行并发退路序号不能重复");
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void recoveryAlignsRedisKeyWithLuaUsingInstanceMaxAndCurrentTime() {
        FakeClock clock = new FakeClock(5_000L);
        FakeRedisOps ops = new FakeRedisOps();
        ops.failure = new RuntimeException("redis unavailable");
        AgentRunTraceDetailMapper mapper = mock(AgentRunTraceDetailMapper.class);
        when(mapper.countByRunIdAndCallSeq(anyString(), anyLong())).thenReturn(0);
        AgentRunTraceCallSeqAllocator allocator = newAllocator(ops, mapper, clock,
                Duration.ofHours(24), TimeUnit.HOURS.toMillis(24), 100);

        assertEquals(5_000_001L, allocator.next("run-r"));
        ops.failure = null;
        // 时钟回拨：本实例已发出的最大序号高于当前时间量级，对齐下界应取实例最大值。
        clock.set(4_000L);
        long recovered = allocator.next("run-r");
        assertEquals(5_000_002L, recovered);
        assertEquals(List.of(5_000_001L), ops.alignFloors, "对齐脚本下界应取 max(当前键值, 本实例最大已发, now*1000)");

        clock.set(4_001L);
        long nextAfterRecovery = allocator.next("run-r");
        assertEquals(5_000_003L, nextAfterRecovery);
        assertEquals(1, ops.alignFloors.size(), "恢复对齐只在该运行恢复后的首次分配执行一次");
        assertTrue(ops.incrementCalls >= 1, "后续分配回到普通 SET NX + INCR 路径");
    }

    @Test
    void recoveryAlignUsesCurrentTimeWhenHigherThanInstanceMaxAndRetriesAlignOnFailure() {
        FakeClock clock = new FakeClock(5_000L);
        FakeRedisOps ops = new FakeRedisOps();
        ops.failure = new RuntimeException("redis unavailable");
        AgentRunTraceDetailMapper mapper = mock(AgentRunTraceDetailMapper.class);
        when(mapper.countByRunIdAndCallSeq(anyString(), anyLong())).thenReturn(0);
        AgentRunTraceCallSeqAllocator allocator = newAllocator(ops, mapper, clock,
                Duration.ofHours(24), TimeUnit.HOURS.toMillis(24), 100);

        assertEquals(5_000_001L, allocator.next("run-r2"));
        ops.failure = null;
        ops.alignFailure = true;
        clock.set(10_000L);
        long stillFallback = allocator.next("run-r2");
        // 对齐脚本失败继续走退路：10_000 * 1000 + 进程内递增值 2 = 10_000_002。
        assertEquals(10_000_002L, stillFallback);
        assertTrue(ops.alignFloors.isEmpty());

        ops.alignFailure = false;
        clock.set(5_000L);
        long recovered = allocator.next("run-r2");
        // 下界取 max(now*1000=5_000_000, 本实例最大已发 10_000_002) = 10_000_002，再 INCR。
        assertEquals(List.of(10_000_002L), ops.alignFloors);
        assertEquals(10_000_003L, recovered);
    }

    @Test
    void maxIssuedStateSupportsExplicitRemovalTtlEvictionAndCapacityCap() {
        FakeClock clock = new FakeClock(1_000_000L);
        FakeRedisOps ops = new FakeRedisOps();
        AgentRunTraceDetailMapper mapper = mock(AgentRunTraceDetailMapper.class);
        when(mapper.countByRunIdAndCallSeq(anyString(), anyLong())).thenReturn(0);
        AgentRunTraceCallSeqAllocator allocator = newAllocator(ops, mapper, clock,
                Duration.ofHours(24), TimeUnit.HOURS.toMillis(24), 2);

        allocator.next("r1");
        assertTrue(allocator.tracksRun("r1"));
        assertEquals(1, allocator.trackedRunCount());

        allocator.removeRun("r1");
        assertFalse(allocator.tracksRun("r1"));
        assertEquals(0, allocator.trackedRunCount());

        allocator.next("r2");
        allocator.next("r3");
        assertEquals(2, allocator.trackedRunCount());
        allocator.next("r4");
        assertEquals(2, allocator.trackedRunCount(), "超过上限时淘汰最久未访问的运行记录");
        assertFalse(allocator.tracksRun("r2"));
        assertTrue(allocator.tracksRun("r3"));
        assertTrue(allocator.tracksRun("r4"));

        clock.advance(TimeUnit.HOURS.toMillis(24) + 1L);
        assertEquals(2, allocator.evictExpiredStates(), "存活超过 24 小时的运行记录应被淘汰");
        assertEquals(0, allocator.trackedRunCount());
    }

    @Test
    void nextCallAutomaticallySweepsExpiredRunStates() {
        FakeClock clock = new FakeClock(1_000_000L);
        FakeRedisOps ops = new FakeRedisOps();
        AgentRunTraceDetailMapper mapper = mock(AgentRunTraceDetailMapper.class);
        AgentRunTraceCallSeqAllocator allocator = newAllocator(ops, mapper, clock,
                Duration.ofHours(24), TimeUnit.HOURS.toMillis(24), 100);

        allocator.next("old-run");
        assertEquals(1, allocator.trackedRunCount());
        clock.advance(TimeUnit.HOURS.toMillis(24) + 1L);
        allocator.next("new-run");
        assertEquals(1, allocator.trackedRunCount());
        assertFalse(allocator.tracksRun("old-run"));
        assertTrue(allocator.tracksRun("new-run"));
    }

    @Test
    void nullAndBlankRunIdsAreIsolatedAndNeverThrow() {
        FakeClock clock = new FakeClock(3_000L);
        FakeRedisOps ops = new FakeRedisOps();
        ops.failure = new RuntimeException("redis unavailable");
        AgentRunTraceDetailMapper mapper = mock(AgentRunTraceDetailMapper.class);
        when(mapper.countByRunIdAndCallSeq(anyString(), anyLong())).thenReturn(0);
        AgentRunTraceCallSeqAllocator allocator = newAllocator(ops, mapper, clock,
                Duration.ofHours(24), TimeUnit.HOURS.toMillis(24), 100);

        assertTrue(allocator.next(null) > 3_000_000L);
        assertTrue(allocator.next("  ") > 3_000_000L);
        allocator.removeRun(null);
    }

    @Test
    void springConstructorUsesStringRedisTemplateForPrimaryAndAlignPaths() {
        StringRedisTemplate template = mock(StringRedisTemplate.class);
        @SuppressWarnings("unchecked")
        ValueOperations<String, String> valueOps = mock(ValueOperations.class);
        when(template.opsForValue()).thenReturn(valueOps);
        AgentRunTraceDetailMapper mapper = mock(AgentRunTraceDetailMapper.class);
        when(mapper.countByRunIdAndCallSeq(anyString(), anyLong())).thenReturn(0);
        String key = KEY_PREFIX + "run-spring";
        when(valueOps.setIfAbsent(eq(key), anyString(), any(Duration.class))).thenReturn(true);
        when(valueOps.increment(key)).thenReturn(7L, 8L);
        when(template.execute(org.mockito.ArgumentMatchers.<RedisScript<Long>>any(),
                anyList(), any(), any())).thenReturn(999L);

        AgentRunTraceCallSeqAllocator allocator = new AgentRunTraceCallSeqAllocator(template, mapper);
        assertEquals(7L, allocator.next("run-spring"));
        verify(valueOps).setIfAbsent(eq(key), anyString(), eq(Duration.ofHours(24)));
        verify(valueOps).increment(key);
        verify(template).expire(key, Duration.ofHours(24));

        // 让下一次主路径抛异常进入退路，再把对齐脚本路径走通。
        org.mockito.Mockito.doThrow(new RuntimeException("redis down")).when(valueOps).increment(key);
        long fallback = allocator.next("run-spring");
        assertTrue(fallback > 0L);
        org.mockito.Mockito.doReturn(9L).when(valueOps).increment(key);
        assertEquals(999L, allocator.next("run-spring"));
        verify(template, times(1)).execute(org.mockito.ArgumentMatchers.<RedisScript<Long>>any(),
                anyList(), any(), any());
    }

    private static AgentRunTraceCallSeqAllocator newAllocator(FakeRedisOps ops,
                                                              AgentRunTraceDetailMapper mapper,
                                                              FakeClock clock,
                                                              Duration keyTtl,
                                                              long stateTtlMillis,
                                                              int maxTrackedRuns) {
        return new AgentRunTraceCallSeqAllocator(ops, mapper, clock::getAsLong,
                keyTtl, stateTtlMillis, maxTrackedRuns);
    }

    /** 伪 Redis 实现：可选全局故障或仅对齐脚本故障，并记录调用参数。 */
    private static final class FakeRedisOps implements AgentRunTraceCallSeqAllocator.RedisOps {
        private final Map<String, String> values = new HashMap<>();
        private final List<String> setIfAbsentKeys = new ArrayList<>();
        private final List<String> setIfAbsentValues = new ArrayList<>();
        private final List<Duration> setIfAbsentTtls = new ArrayList<>();
        private final List<Duration> expireTtls = new ArrayList<>();
        private final List<String> calls = new ArrayList<>();
        private final List<Long> alignFloors = new ArrayList<>();
        private RuntimeException failure;
        private boolean alignFailure;
        private int incrementCalls;

        @Override
        public synchronized boolean setIfAbsent(String key, String value, Duration ttl) {
            if (failure != null) {
                throw failure;
            }
            calls.add("setIfAbsent");
            setIfAbsentKeys.add(key);
            setIfAbsentValues.add(value);
            setIfAbsentTtls.add(ttl);
            if (values.containsKey(key)) {
                return false;
            }
            values.put(key, value);
            return true;
        }

        @Override
        public synchronized Long increment(String key) {
            if (failure != null) {
                throw failure;
            }
            calls.add("increment");
            incrementCalls++;
            long current = values.containsKey(key) ? Long.parseLong(values.get(key)) : 0L;
            long next = current + 1L;
            values.put(key, Long.toString(next));
            return next;
        }

        @Override
        public synchronized void expire(String key, Duration ttl) {
            if (failure != null) {
                throw failure;
            }
            calls.add("expire");
            expireTtls.add(ttl);
        }

        @Override
        public synchronized Long alignAndIncrement(String key, long floorValue, Duration ttl) {
            if (failure != null) {
                throw failure;
            }
            if (alignFailure) {
                throw new RuntimeException("align script failed");
            }
            calls.add("alignAndIncrement");
            alignFloors.add(floorValue);
            long current = values.containsKey(key) ? Long.parseLong(values.get(key)) : 0L;
            if (current < floorValue) {
                current = floorValue;
                values.put(key, Long.toString(current));
            }
            long next = current + 1L;
            values.put(key, Long.toString(next));
            return next;
        }
    }
}
