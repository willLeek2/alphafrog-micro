package world.willfrog.alphafrogmicro.domestic.fetch.tiingo;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Component;
import world.willfrog.alphafrogmicro.market.persistence.tiingo.MarketDateMillis;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 按美东小时/日限制 Tiingo REST 次数，并记录响应字节。
 * Redis 不可用时改用进程内计数并打 warn。
 */
@Component
@Slf4j
public class TiingoRateLimiter {

    public static final int HOUR_LIMIT = 8000;
    public static final int DAY_LIMIT = 85000;
    public static final long DAILY_BYTE_CAP = 1_288_490_188L; // 1.2 GiB
    public static final long MONTHLY_BYTE_CAP = 40L * 1024 * 1024 * 1024;

    private static final DateTimeFormatter HOUR_FMT = DateTimeFormatter.ofPattern("yyyyMMddHH");
    private static final DateTimeFormatter DAY_FMT = DateTimeFormatter.ofPattern("yyyyMMdd");
    private static final DateTimeFormatter MONTH_FMT = DateTimeFormatter.ofPattern("yyyyMM");

    private final StringRedisTemplate redis;
    private final Clock clock;
    private final TiingoSleeper sleeper;
    private final int hourLimit;
    private final int dayLimit;
    private final long dailyByteCap;
    private final long monthlyByteCap;
    private final ConcurrentHashMap<String, AtomicLong> localCounters = new ConcurrentHashMap<>();
    private final AtomicBoolean redisFallbackWarned = new AtomicBoolean(false);

    @Autowired
    public TiingoRateLimiter(@Autowired(required = false) StringRedisTemplate redis) {
        this(redis, Clock.system(MarketDateMillis.NEW_YORK), TiingoSleeper.THREAD,
                HOUR_LIMIT, DAY_LIMIT, DAILY_BYTE_CAP, MONTHLY_BYTE_CAP);
    }

    public TiingoRateLimiter(StringRedisTemplate redis,
                             Clock clock,
                             TiingoSleeper sleeper,
                             int hourLimit,
                             int dayLimit,
                             long dailyByteCap,
                             long monthlyByteCap) {
        this.redis = redis;
        this.clock = clock == null ? Clock.system(MarketDateMillis.NEW_YORK) : clock;
        this.sleeper = sleeper == null ? TiingoSleeper.THREAD : sleeper;
        this.hourLimit = hourLimit;
        this.dayLimit = dayLimit;
        this.dailyByteCap = dailyByteCap;
        this.monthlyByteCap = monthlyByteCap;
    }

    public Clock clock() {
        return clock;
    }

    /**
     * 占用 1 次请求额度。小时额度用尽时等到下一小时；日额度或字节额度用尽、或已过窗口硬停时刻则返回 false。
     */
    public boolean acquire(Instant deadline) {
        while (true) {
            if (pastDeadline(deadline)) {
                return false;
            }
            if (!hasByteBudget()) {
                return false;
            }
            long dayCount = peek(dayKey());
            if (dayCount >= dayLimit) {
                return false;
            }
            long hourCount = peek(hourKey());
            if (hourCount >= hourLimit) {
                if (!sleepUntilNextHour(deadline)) {
                    return false;
                }
                continue;
            }
            long nextHour = incr(hourKey(), Duration.ofHours(2));
            long nextDay = incr(dayKey(), Duration.ofDays(2));
            if (nextHour > hourLimit || nextDay > dayLimit) {
                if (!sleepUntilNextHour(deadline)) {
                    return false;
                }
                continue;
            }
            return true;
        }
    }

    /**
     * 本轮循环是否还能继续。小时额度用尽时仍返回 true，由 {@link #acquire} 睡到下一小时。
     * 只在窗口硬停、每日请求额度或每日/每月字节额度用尽时返回 false。
     */
    public boolean hasBudget(Instant deadline) {
        return !pastDeadline(deadline)
                && hasDayRequestBudget()
                && hasByteBudget();
    }

    public boolean hasRequestBudget() {
        return hasDayRequestBudget();
    }

    public boolean hasDayRequestBudget() {
        return peek(dayKey()) < dayLimit;
    }

    public boolean hasByteBudget() {
        return peek(byteDayKey()) < dailyByteCap && peek(byteMonthKey()) < monthlyByteCap;
    }

    public int remainingDayRequests() {
        return (int) Math.max(0L, dayLimit - peek(dayKey()));
    }

    public void recordResponseBytes(long bytes) {
        if (bytes <= 0L) {
            return;
        }
        incrBy(byteDayKey(), bytes, Duration.ofDays(2));
        incrBy(byteMonthKey(), bytes, Duration.ofDays(40));
    }

    private boolean pastDeadline(Instant deadline) {
        return deadline != null && !clock.instant().isBefore(deadline);
    }

    private boolean sleepUntilNextHour(Instant deadline) {
        ZonedDateTime ny = nyNow();
        Instant nextHour = ny.truncatedTo(ChronoUnit.HOURS).plusHours(1).toInstant();
        Instant wakeAt = nextHour;
        if (deadline != null && deadline.isBefore(wakeAt)) {
            wakeAt = deadline;
        }
        Duration wait = Duration.between(clock.instant(), wakeAt);
        if (wait.isNegative() || wait.isZero()) {
            return !pastDeadline(deadline);
        }
        try {
            sleeper.sleep(wait);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return false;
        }
        return !pastDeadline(deadline);
    }

    private ZonedDateTime nyNow() {
        return clock.instant().atZone(MarketDateMillis.NEW_YORK);
    }

    private String hourKey() {
        return "tiingo:rate:hour:" + nyNow().format(HOUR_FMT);
    }

    private String dayKey() {
        return "tiingo:rate:day:" + nyNow().format(DAY_FMT);
    }

    private String byteDayKey() {
        return "tiingo:bytes:day:" + nyNow().format(DAY_FMT);
    }

    private String byteMonthKey() {
        return "tiingo:bytes:month:" + nyNow().format(MONTH_FMT);
    }

    private long peek(String key) {
        if (redis != null) {
            try {
                String raw = redis.opsForValue().get(key);
                if (raw != null && !raw.isBlank()) {
                    return Long.parseLong(raw.trim());
                }
                return 0L;
            } catch (RuntimeException e) {
                warnRedisDown(e);
            }
        }
        AtomicLong local = localCounters.get(key);
        return local == null ? 0L : local.get();
    }

    private long incr(String key, Duration ttl) {
        return incrBy(key, 1L, ttl);
    }

    private long incrBy(String key, long delta, Duration ttl) {
        if (redis != null) {
            try {
                Long value = redis.opsForValue().increment(key, delta);
                if (value != null && value == delta) {
                    redis.expire(key, ttl);
                }
                if (value != null) {
                    return value;
                }
            } catch (RuntimeException e) {
                warnRedisDown(e);
            }
        }
        return localCounters.computeIfAbsent(key, ignored -> new AtomicLong()).addAndGet(delta);
    }

    private void warnRedisDown(RuntimeException e) {
        if (redisFallbackWarned.compareAndSet(false, true)) {
            log.warn("Tiingo 限流 Redis 不可用，改用进程内计数: {}", e.getMessage());
        }
    }
}
