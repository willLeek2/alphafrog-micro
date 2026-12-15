package world.willfrog.alphafrogmicro.domestic.fetch.tiingo;

import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TiingoRateLimiterTest {

    @Test
    void hourAndDayCapsWithInjectableClock() throws InterruptedException {
        AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2024-07-03T14:30:00Z"));
        Clock clock = new Clock() {
            @Override
            public ZoneId getZone() {
                return TiingoTestSupport.NY;
            }

            @Override
            public Clock withZone(ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                return now.get();
            }
        };
        List<Duration> sleeps = new ArrayList<>();
        TiingoRateLimiter limiter = new TiingoRateLimiter(null, clock, duration -> {
            sleeps.add(duration);
            now.set(now.get().plus(duration));
        }, 2, 3, 1000, 10_000);

        assertTrue(limiter.acquire(null));
        assertTrue(limiter.acquire(null));
        assertTrue(limiter.acquire(null));
        assertEquals(1, sleeps.size());
        assertTrue(sleeps.get(0).toMinutes() >= 29);
        assertFalse(limiter.acquire(null));
        assertFalse(limiter.hasRequestBudget());
    }

    @Test
    void hourCapDoesNotMakeHasBudgetFalseWhileDayRemains() {
        AtomicReference<Instant> now = new AtomicReference<>(Instant.parse("2024-07-03T14:30:00Z"));
        Clock clock = new Clock() {
            @Override
            public ZoneId getZone() {
                return TiingoTestSupport.NY;
            }

            @Override
            public Clock withZone(ZoneId zone) {
                return this;
            }

            @Override
            public Instant instant() {
                return now.get();
            }
        };
        List<Duration> sleeps = new ArrayList<>();
        TiingoRateLimiter limiter = new TiingoRateLimiter(null, clock, duration -> {
            sleeps.add(duration);
            now.set(now.get().plus(duration));
        }, 1, 5, 10_000, 10_000);
        assertTrue(limiter.acquire(null));
        assertTrue(limiter.hasBudget(null));
        assertTrue(limiter.acquire(null));
        assertEquals(1, sleeps.size());
        assertTrue(limiter.hasBudget(null));
    }

    @Test
    void dailyByteCapStopsAcquire() {
        Clock clock = TiingoTestSupport.clock("2024-07-03T20:15:00Z");
        TiingoRateLimiter limiter = new TiingoRateLimiter(null, clock, duration -> {
        }, 8000, 85000, 100, 10_000);
        assertTrue(limiter.acquire(null));
        limiter.recordResponseBytes(100);
        assertFalse(limiter.acquire(null));
    }
}
