package world.willfrog.alphafrogmicro.domestic.fetch.tiingo;

import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.Test;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TiingoRetryPolicyTest {

    @Test
    void http429UsesExponentialBackoffThenSucceeds() {
        List<Duration> sleeps = new ArrayList<>();
        TiingoRetryPolicy policy = new TiingoRetryPolicy(sleeps::add);
        AtomicInteger calls = new AtomicInteger();
        String result = policy.execute("AAPL", null, () -> {
            if (calls.incrementAndGet() <= 2) {
                throw new TiingoRateLimitException(429);
            }
            return "ok";
        });
        assertEquals("ok", result);
        assertEquals(List.of(Duration.ofSeconds(1), Duration.ofSeconds(2)), sleeps);
    }

    @Test
    void clientMapsHttp429ToRateLimitException() throws Exception {
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(new MockResponse().setResponseCode(429).setBody("slow"));
            server.start();
            TiingoSettings settings = TiingoTestSupport.settings("test-token", server);
            TiingoRateLimiter limiter = TiingoTestSupport.limiter(TiingoTestSupport.clock("2024-07-03T20:15:00Z"));
            TiingoClient client = new TiingoClient(TiingoTestSupport.restClient(server), settings, limiter);
            assertThrows(TiingoRateLimitException.class,
                    () -> client.getDailyPrices("AAPL", null, null, null));
        }
    }

    @Test
    void exhausted429MarksTickerAndDoesNotAbortCaller() {
        List<Duration> sleeps = new ArrayList<>();
        TiingoRetryPolicy policy = new TiingoRetryPolicy(sleeps::add);
        AtomicInteger calls = new AtomicInteger();
        String result = policy.execute("MSFT", null, () -> {
            calls.incrementAndGet();
            throw new TiingoRateLimitException(429);
        });
        assertEquals(null, result);
        assertTrue(policy.isDeferred("MSFT"));
        assertEquals(TiingoRetryPolicy.MAX_RETRIES + 1, calls.get());
        policy.clearDeferred();
        assertFalse(policy.isDeferred("MSFT"));
        AtomicInteger secondRound = new AtomicInteger();
        policy.execute("MSFT", null, () -> {
            secondRound.incrementAndGet();
            return "ok";
        });
        assertEquals(1, secondRound.get());
        assertFalse(policy.isDeferred("MSFT"));
    }

    @Test
    void fundNavKeyIsDistinctFromBareTicker() {
        TiingoRetryPolicy policy = new TiingoRetryPolicy(duration -> {
        });
        policy.markDeferred("nav:VFINX");
        assertTrue(policy.isDeferred("nav:VFINX"));
        assertFalse(policy.isDeferred("VFINX"));
    }

    @Test
    void fixedClockDeadlineMarksDeferredWithoutSleepingPastHardStop() {
        Clock clock = Clock.fixed(Instant.parse("2024-07-03T20:00:00Z"), TiingoTestSupport.NY);
        List<Duration> sleeps = new ArrayList<>();
        TiingoRetryPolicy policy = new TiingoRetryPolicy(sleeps::add, clock);
        Instant deadline = Instant.parse("2024-07-03T20:00:00.500Z");
        String result = policy.execute("AAPL", deadline, () -> {
            throw new TiingoRateLimitException(429);
        });
        assertEquals(null, result);
        assertTrue(policy.isDeferred("AAPL"));
        assertTrue(sleeps.isEmpty());
    }
}
