package world.willfrog.alphafrogmicro.frontend.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import world.willfrog.alphafrogmicro.frontend.config.PasswordResetProperties;
import world.willfrog.alphafrogmicro.frontend.service.PasswordResetRateLimiter.RateLimitResult;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class PasswordResetRateLimiterTest {

    @Mock
    private StringRedisTemplate stringRedisTemplate;
    @Mock
    private ValueOperations<String, String> valueOps;

    private PasswordResetRateLimiter limiter;

    @BeforeEach
    void setUp() {
        when(stringRedisTemplate.opsForValue()).thenReturn(valueOps);
        limiter = new PasswordResetRateLimiter(stringRedisTemplate, new PasswordResetProperties());
    }

    @Test
    void forgotAllowsFirstTenRequestsThenRejectsEleventhWithRetryAfter() {
        String key = "password_reset_ip_forgot:203.0.113.5";
        AtomicLong counter = new AtomicLong();
        when(valueOps.increment(key)).thenAnswer(invocation -> counter.incrementAndGet());
        when(stringRedisTemplate.getExpire(key, TimeUnit.MILLISECONDS)).thenReturn(180_400L);

        for (int i = 1; i <= 10; i++) {
            RateLimitResult result = limiter.checkForgot("203.0.113.5");
            assertTrue(result.allowed(), "request " + i + " should be allowed");
            assertFalse(result.unavailable());
            assertEquals(0L, result.retryAfterSeconds());
        }

        RateLimitResult rejected = limiter.checkForgot("203.0.113.5");

        assertFalse(rejected.allowed());
        assertFalse(rejected.unavailable());
        assertEquals(181L, rejected.retryAfterSeconds());
        verify(stringRedisTemplate).expire(key, 600L, TimeUnit.SECONDS);
        verify(stringRedisTemplate, times(1)).getExpire(key, TimeUnit.MILLISECONDS);
    }

    @Test
    void verifyUsesSeparatePrefixAndLimitOfSixty() {
        String key = "password_reset_ip_verify:203.0.113.5";
        AtomicLong counter = new AtomicLong();
        when(valueOps.increment(key)).thenAnswer(invocation -> counter.incrementAndGet());
        when(stringRedisTemplate.getExpire(key, TimeUnit.MILLISECONDS)).thenReturn(42_000L);

        for (int i = 1; i <= 60; i++) {
            assertTrue(limiter.checkVerify("203.0.113.5").allowed(), "request " + i + " should be allowed");
        }

        RateLimitResult rejected = limiter.checkVerify("203.0.113.5");

        assertFalse(rejected.allowed());
        assertFalse(rejected.unavailable());
        assertEquals(42L, rejected.retryAfterSeconds());
        verify(valueOps, never()).increment("password_reset_ip_forgot:203.0.113.5");
        verify(stringRedisTemplate, times(1)).getExpire(key, TimeUnit.MILLISECONDS);
    }

    @Test
    void differentIpsAreCountedIndependently() {
        String blockedKey = "password_reset_ip_forgot:198.51.100.1";
        String freshKey = "password_reset_ip_forgot:198.51.100.2";
        when(valueOps.increment(blockedKey)).thenReturn(11L);
        when(valueOps.increment(freshKey)).thenReturn(1L);
        when(stringRedisTemplate.getExpire(blockedKey, TimeUnit.MILLISECONDS)).thenReturn(120_000L);

        RateLimitResult blocked = limiter.checkForgot("198.51.100.1");
        RateLimitResult fresh = limiter.checkForgot("198.51.100.2");

        assertFalse(blocked.allowed());
        assertEquals(120L, blocked.retryAfterSeconds());
        assertTrue(fresh.allowed());
        assertEquals(0L, fresh.retryAfterSeconds());
        verify(stringRedisTemplate).expire(freshKey, 600L, TimeUnit.SECONDS);
        verify(stringRedisTemplate, never()).expire(eq(blockedKey), anyLong(), any(TimeUnit.class));
    }

    @Test
    void firstIncrementSetsExpireForFullWindow() {
        String key = "password_reset_ip_forgot:203.0.113.20";
        when(valueOps.increment(key)).thenReturn(1L);

        RateLimitResult result = limiter.checkForgot("203.0.113.20");

        assertTrue(result.allowed());
        assertFalse(result.unavailable());
        verify(stringRedisTemplate).expire(key, 600L, TimeUnit.SECONDS);
    }

    @Test
    void redisExceptionReturnsUnavailableMarker() {
        when(valueOps.increment(anyString())).thenThrow(new RuntimeException("redis down"));

        RateLimitResult result = limiter.checkForgot("203.0.113.30");

        assertFalse(result.allowed());
        assertTrue(result.unavailable());
        assertEquals(0L, result.retryAfterSeconds());
        verify(stringRedisTemplate, never()).expire(anyString(), anyLong(), any(TimeUnit.class));
        verify(stringRedisTemplate, never()).getExpire(anyString(), any(TimeUnit.class));
    }

    @Test
    void missingOrNonPositiveTtlRepairsExpiryAndFallsBackToWindowSeconds() {
        String key = "password_reset_ip_forgot:203.0.113.40";
        when(valueOps.increment(key)).thenReturn(11L);
        when(stringRedisTemplate.getExpire(key, TimeUnit.MILLISECONDS)).thenReturn(null, -1L, -2L, 0L);

        RateLimitResult noTtl = limiter.checkForgot("203.0.113.40");
        assertFalse(noTtl.allowed());
        assertFalse(noTtl.unavailable());
        assertEquals(600L, noTtl.retryAfterSeconds());
        assertEquals(600L, limiter.checkForgot("203.0.113.40").retryAfterSeconds());
        assertEquals(600L, limiter.checkForgot("203.0.113.40").retryAfterSeconds());
        assertEquals(1L, limiter.checkForgot("203.0.113.40").retryAfterSeconds());
        verify(stringRedisTemplate, times(3)).expire(key, 600L, TimeUnit.SECONDS);
        verify(stringRedisTemplate, times(4)).getExpire(key, TimeUnit.MILLISECONDS);
    }

    @Test
    void retryAfterSecondsRoundsMillisecondTtlUpwards() {
        String key = "password_reset_ip_forgot:203.0.113.41";
        when(valueOps.increment(key)).thenReturn(11L);
        when(stringRedisTemplate.getExpire(key, TimeUnit.MILLISECONDS)).thenReturn(1_001L);

        RateLimitResult result = limiter.checkForgot("203.0.113.41");

        assertFalse(result.allowed());
        assertEquals(2L, result.retryAfterSeconds());
        verify(stringRedisTemplate, never()).expire(key, 600L, TimeUnit.SECONDS);
    }
}
