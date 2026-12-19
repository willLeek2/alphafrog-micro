package world.willfrog.agent.platform.service;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.stereotype.Component;
import world.willfrog.agent.platform.mapper.AgentRunTraceDetailMapper;

import java.time.Duration;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;

/**
 * 运行轨迹长期明细的调用序号（{@code call_seq}）分配器。
 *
 * <p>调用序号只用于读取排序，不保证连续；但同一运行内一个调用编号（{@code trace_id}）只对应一个序号，
 * 不同调用编号不能共用同一序号。模型调用与工具调用（含并行节点、异步终态回调）可能并发申请，
 * 因此分配策略按以下顺序执行：</p>
 *
 * <ol>
 *   <li><b>Redis 主路径</b>：键 {@code agent:run:trace_call_seq:<runId>}。先用
 *       {@code SET NX} 把不存在的键初始化为 {@code currentTimeMillis * 1000}（时间量级初值，
 *       键过期重建后也不会回到小值），再执行 {@code INCR}，并刷新 TTL（默认 24 小时）。
 *       同一毫秒内的并发申请靠 Redis 原子递增得到不同值，跨实例也共用同一键。</li>
 *   <li><b>Redis 异常退路</b>：任何 Redis 异常都不向调用方抛出，改用
 *       {@code currentTimeMillis * 1000 + 进程内递增值} 作为候选值。由于退路值可能与其他实例的
 *       退路值或 Redis 自增值重合，写入前在按运行加锁的本进程临界区内调用
 *       {@link AgentRunTraceDetailMapper#countByRunIdAndCallSeq} 核对同一运行内是否已存在该序号，
 *       重复就递增到不重复为止；同时保证不小于本实例该运行已发出的最大序号，避免同实例重复。
 *       数据库核对异常时不阻塞分配，保留当前候选值（写入失败会进入待写队列，序号随负载保留）。
 *       这里的核对只是分配时刻的尽力查重；跨实例并发下的最终核对由写入服务在写入事务内完成：
 *       先按运行编号加 PostgreSQL 事务级咨询锁串行化，再核对序号是否被占用，撞号时事务返回哨兵值，
 *       由写入服务在事务外重新调用 {@link #next(String)} 并重建待插入行后重试事务
 *       （见 {@code AgentRunTraceDetailWriter}）。</li>
 *   <li><b>Redis 恢复对齐</b>：进程内按运行记录本实例已发出的最大序号（含退路值）以及该运行是否
 *       发生过退路；发生过退路的运行在 Redis 恢复后的第一次分配，用 Lua 脚本把键对齐到
 *       {@code max(当前键值, 本实例已发最大值, currentTimeMillis * 1000)} 后再 {@code INCR}，
 *       避免退路产生的大序号落在 Redis 新值之前。跨实例的退路值无法被本实例感知，
 *       因此这里只能做到<b>尽力保证</b>单调与不重号，不承诺全局严格单调。</li>
 *   <li><b>进程内状态清理</b>：每运行最大已发序号记录支持运行结束显式移除（{@link #removeRun(String)}），
 *       同时按 24 小时存活时间淘汰并设最大条目上限（默认 10000 个运行），避免长期运行进程无限增长。</li>
 * </ol>
 *
 * <p>同一 {@code trace_id} 的首次负载由写入服务分配一次序号并写入负载，重试与补写直接复用负载里的
 * 原序号，不会再次调用本分配器；只有写入事务内核对发现该序号已被同一运行的其它调用占用时，
 * 写入服务才会在事务结束后临时重新申请序号并只重建本次待插入行，已准备的负载不变。</p>
 */
@Component
@Slf4j
public class AgentRunTraceCallSeqAllocator {

    /** Redis 键前缀，完整键为 {@code agent:run:trace_call_seq:<runId>}。 */
    static final String REDIS_KEY_PREFIX = "agent:run:trace_call_seq:";
    /** 序号键 TTL 默认值（与每次调用完整明细缓存最长窗口相近，24 小时）。 */
    static final Duration DEFAULT_KEY_TTL = Duration.ofHours(24);
    /** 进程内每运行状态默认存活时间：24 小时。 */
    static final long DEFAULT_STATE_TTL_MILLIS = TimeUnit.HOURS.toMillis(24);
    /** 进程内每运行状态默认最大条目数。 */
    static final int DEFAULT_MAX_TRACKED_RUNS = 10_000;
    /** 退路递增值取模空间，保证同一毫秒内追加值不会超出该毫秒的时间槽。 */
    static final long FALLBACK_SLOT_MOD = 1000L;
    /** 退路核对数据库重复时的最大递增次数，防止异常数据下无限循环。 */
    static final int MAX_DB_DEDUP_ATTEMPTS = 10_000;
    private static final long SWEEP_INTERVAL_MILLIS = 60_000L;

    /**
     * Redis 恢复对齐脚本：把键值抬高到 {@code arg1} 与当前键值的较大者，再原子 INCR 并刷新 TTL。
     * 返回递增后的新值。
     */
    private static final RedisScript<Long> ALIGN_AND_INCREMENT_SCRIPT = new DefaultRedisScript<>("""
            local key = KEYS[1]
            local floor = tonumber(ARGV[1])
            local ttlMs = tonumber(ARGV[2])
            local current = tonumber(redis.call('GET', key) or '0')
            if current < floor then
              redis.call('SET', key, ARGV[1])
              current = floor
            end
            local next = redis.call('INCR', key)
            if ttlMs > 0 then
              redis.call('PEXPIRE', key, ttlMs)
            end
            return next
            """, Long.class);

    /** Redis 访问抽象，便于单元测试注入伪实现，不依赖真实 Redis 服务。 */
    interface RedisOps {
        boolean setIfAbsent(String key, String value, Duration ttl);

        Long increment(String key);

        void expire(String key, Duration ttl);

        Long alignAndIncrement(String key, long floorValue, Duration ttl);
    }

    private final RedisOps redisOps;
    private final AgentRunTraceDetailMapper mapper;
    private final LongSupplier clockMillis;
    private final Duration keyTtl;
    private final long stateTtlMillis;
    private final int maxTrackedRuns;

    private final AtomicLong fallbackCounter = new AtomicLong(0L);
    /** 按访问顺序排列的每运行状态：容量上限淘汰时优先移除最久未访问的条目。 */
    private final LinkedHashMap<String, RunState> states = new LinkedHashMap<>(64, 0.75f, true);
    private volatile long lastSweepMillis = Long.MIN_VALUE / 2;

    /**
     * 生产注入构造。
     */
    @Autowired
    public AgentRunTraceCallSeqAllocator(StringRedisTemplate redisTemplate,
                                         AgentRunTraceDetailMapper mapper) {
        this(redisTemplate == null ? null : new StringRedisOps(redisTemplate), mapper,
                System::currentTimeMillis, DEFAULT_KEY_TTL, DEFAULT_STATE_TTL_MILLIS, DEFAULT_MAX_TRACKED_RUNS);
    }

    /**
     * 测试与手动装配用构造：可注入伪 Redis 操作、时钟、键 TTL、每运行状态存活时间与最大跟踪运行数。
     */
    AgentRunTraceCallSeqAllocator(RedisOps redisOps,
                                  AgentRunTraceDetailMapper mapper,
                                  LongSupplier clockMillis,
                                  Duration keyTtl,
                                  long stateTtlMillis,
                                  int maxTrackedRuns) {
        this.redisOps = redisOps;
        this.mapper = mapper;
        this.clockMillis = clockMillis == null ? System::currentTimeMillis : clockMillis;
        this.keyTtl = keyTtl == null ? DEFAULT_KEY_TTL : keyTtl;
        this.stateTtlMillis = Math.max(0L, stateTtlMillis);
        this.maxTrackedRuns = Math.max(1, maxTrackedRuns);
    }

    /**
     * 为一次运行内的一个新调用分配序号。本方法不向调用方抛出异常。
     *
     * @param runId 运行编号（写入服务已校验非空；为 null 时按空串隔离状态）
     * @return 大于 0 的调用序号，仅用于排序、不保证连续
     */
    public long next(String runId) {
        String safeRunId = runId == null ? "" : runId;
        long nowMillis = clockMillis.getAsLong();
        try {
            maybeSweepExpiredStates(nowMillis);
            RunState state = stateFor(safeRunId, nowMillis);
            return allocate(safeRunId, state, nowMillis);
        } catch (Throwable t) {
            // 最外层兜底：任何未预期异常都不向调用方抛出，退回时间退路。
            log.debug("调用序号分配出现未预期异常，改用时间退路: runId={} error={}",
                    safeRunId, t.getClass().getSimpleName());
            try {
                RunState state = stateFor(safeRunId, nowMillis);
                return fallback(safeRunId, state, nowMillis);
            } catch (Throwable ignored) {
                long inc = Math.floorMod(fallbackCounter.incrementAndGet(), FALLBACK_SLOT_MOD);
                return nowMillis * 1000L + inc;
            }
        }
    }

    /**
     * 运行结束时可调用的显式移除接口，释放该运行在进程内的最大已发序号记录。
     */
    public void removeRun(String runId) {
        if (runId == null) {
            return;
        }
        synchronized (states) {
            states.remove(runId);
        }
    }

    /**
     * 淘汰存活时间超过 24 小时（或测试注入值）的每运行记录，返回移除条数。
     */
    public int evictExpiredStates() {
        long nowMillis = clockMillis.getAsLong();
        return evictExpiredStates(nowMillis);
    }

    /** 当前进程内正在跟踪的每运行状态数量，供测试与监控核对清理是否生效。 */
    int trackedRunCount() {
        synchronized (states) {
            return states.size();
        }
    }

    /** 指定运行是否仍被进程内状态跟踪，供测试核对淘汰结果。 */
    boolean tracksRun(String runId) {
        synchronized (states) {
            return states.containsKey(runId);
        }
    }

    int evictExpiredStates(long nowMillis) {
        synchronized (states) {
            return evictExpiredLocked(nowMillis);
        }
    }

    private long allocate(String runId, RunState state, long nowMillis) {
        String key = REDIS_KEY_PREFIX + runId;
        boolean needsAlign;
        long instanceMax;
        synchronized (state) {
            needsAlign = state.needsAlign;
            instanceMax = state.maxIssued;
        }
        if (needsAlign) {
            return alignAndAllocate(runId, state, nowMillis, key, instanceMax);
        }
        return allocateFromRedis(runId, state, nowMillis, key);
    }

    /**
     * Redis 主路径：SET NX 初值 + INCR + 刷新 TTL。每次申请都调用 SET NX（键已存在时无副作用），
     * 保证键缺失时初值一定是时间量级。
     */
    private long allocateFromRedis(String runId, RunState state, long nowMillis, String key) {
        try {
            if (redisOps == null) {
                throw new IllegalStateException("Redis 操作不可用");
            }
            long initialValue = nowMillis * 1000L;
            redisOps.setIfAbsent(key, String.valueOf(initialValue), keyTtl);
            Long seq = redisOps.increment(key);
            if (seq == null) {
                throw new IllegalStateException("Redis INCR 返回空值");
            }
            redisOps.expire(key, keyTtl);
            synchronized (state) {
                recordIssuedLocked(state, seq, nowMillis);
            }
            return seq;
        } catch (Throwable t) {
            markFallback(runId, state, t);
            return fallback(runId, state, nowMillis);
        }
    }

    /** Redis 恢复后的第一次分配：Lua 脚本对齐键值后再 INCR，结束后清掉对齐标记。 */
    private long alignAndAllocate(String runId, RunState state, long nowMillis, String key, long instanceMax) {
        try {
            if (redisOps == null) {
                throw new IllegalStateException("Redis 操作不可用");
            }
            long floorValue = Math.max(nowMillis * 1000L, instanceMax);
            Long seq = redisOps.alignAndIncrement(key, floorValue, keyTtl);
            if (seq == null) {
                throw new IllegalStateException("Redis 对齐脚本返回空值");
            }
            synchronized (state) {
                state.needsAlign = false;
                recordIssuedLocked(state, seq, nowMillis);
            }
            return seq;
        } catch (Throwable t) {
            markFallback(runId, state, t);
            return fallback(runId, state, nowMillis);
        }
    }

    private void markFallback(String runId, RunState state, Throwable cause) {
        synchronized (state) {
            state.needsAlign = true;
        }
        log.debug("Redis 调用序号分配失败，改用时间退路: runId={} error={}",
                runId, cause == null ? "unknown" : cause.getClass().getSimpleName());
    }

    /**
     * Redis 异常退路：{@code currentTimeMillis * 1000 + 进程内递增值}，按运行串行化并核对数据库，
     * 重复则递增到不重复。不向调用方抛出异常。
     */
    private long fallback(String runId, RunState state, long nowMillis) {
        synchronized (state) {
            state.needsAlign = true;
            long increment = Math.floorMod(fallbackCounter.incrementAndGet(), FALLBACK_SLOT_MOD);
            long candidate = nowMillis * 1000L + increment;
            long mustExceed = Math.max(state.lastFallbackSeq, state.maxIssued);
            if (candidate <= mustExceed) {
                candidate = mustExceed + 1L;
            }
            long seq = ensureUniqueInDatabase(runId, candidate);
            state.lastFallbackSeq = seq;
            recordIssuedLocked(state, seq, nowMillis);
            return seq;
        }
    }

    private long ensureUniqueInDatabase(String runId, long candidate) {
        if (mapper == null) {
            return candidate;
        }
        long seq = candidate;
        for (int attempt = 0; attempt < MAX_DB_DEDUP_ATTEMPTS; attempt++) {
            int existing;
            try {
                existing = mapper.countByRunIdAndCallSeq(runId, seq);
            } catch (Throwable t) {
                // 数据库核对失败不阻塞分配；该负载随后写入若失败会已带此序号进入待写队列。
                log.debug("调用序号退路核对数据库失败，保留当前候选值: runId={} error={}",
                        runId, t.getClass().getSimpleName());
                return seq;
            }
            if (existing <= 0) {
                return seq;
            }
            seq++;
        }
        return seq;
    }

    /** 必须在持有 {@code state} 锁时调用。 */
    private void recordIssuedLocked(RunState state, long seq, long nowMillis) {
        if (seq > state.maxIssued) {
            state.maxIssued = seq;
        }
        state.lastUpdatedMillis = nowMillis;
    }

    private RunState stateFor(String runId, long nowMillis) {
        synchronized (states) {
            RunState existing = states.get(runId);
            if (existing != null) {
                return existing;
            }
            if (states.size() >= maxTrackedRuns) {
                Iterator<Map.Entry<String, RunState>> iterator = states.entrySet().iterator();
                while (iterator.hasNext() && states.size() >= maxTrackedRuns) {
                    iterator.next();
                    iterator.remove();
                }
            }
            RunState created = new RunState();
            created.lastUpdatedMillis = nowMillis;
            states.put(runId, created);
            return created;
        }
    }

    private void maybeSweepExpiredStates(long nowMillis) {
        long interval = Math.min(SWEEP_INTERVAL_MILLIS, Math.max(1L, stateTtlMillis));
        if (nowMillis - lastSweepMillis < interval) {
            return;
        }
        synchronized (states) {
            if (nowMillis - lastSweepMillis < interval) {
                return;
            }
            lastSweepMillis = nowMillis;
            evictExpiredLocked(nowMillis);
        }
    }

    private int evictExpiredLocked(long nowMillis) {
        int removed = 0;
        Iterator<Map.Entry<String, RunState>> iterator = states.entrySet().iterator();
        while (iterator.hasNext()) {
            Map.Entry<String, RunState> entry = iterator.next();
            RunState state = entry.getValue();
            boolean expired;
            synchronized (state) {
                expired = nowMillis - state.lastUpdatedMillis > stateTtlMillis;
            }
            if (expired) {
                iterator.remove();
                removed++;
            }
        }
        return removed;
    }

    private static final class RunState {
        /** 本实例为该运行已发出的最大序号（含 Redis 路径与退路）。 */
        private long maxIssued;
        /** 本实例为该运行最近一次退路发出的序号。 */
        private long lastFallbackSeq;
        /** 该运行是否发生过 Redis 退路，恢复后第一次分配需要执行对齐脚本。 */
        private boolean needsAlign;
        /** 最近一次分配时间，用于 24 小时存活淘汰。 */
        private long lastUpdatedMillis;
    }

    private static final class StringRedisOps implements RedisOps {
        private final StringRedisTemplate template;

        private StringRedisOps(StringRedisTemplate template) {
            this.template = template;
        }

        @Override
        public boolean setIfAbsent(String key, String value, Duration ttl) {
            return Boolean.TRUE.equals(template.opsForValue().setIfAbsent(key, value, ttl));
        }

        @Override
        public Long increment(String key) {
            return template.opsForValue().increment(key);
        }

        @Override
        public void expire(String key, Duration ttl) {
            template.expire(key, ttl);
        }

        @Override
        public Long alignAndIncrement(String key, long floorValue, Duration ttl) {
            return template.execute(ALIGN_AND_INCREMENT_SCRIPT, List.of(key),
                    String.valueOf(floorValue), String.valueOf(ttl.toMillis()));
        }
    }
}
