package world.willfrog.alphafrogmicro.frontend.service;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;
import world.willfrog.alphafrogmicro.frontend.config.PasswordResetProperties;

import java.util.concurrent.TimeUnit;

/**
 * 找回密码接口的来源 IP 固定窗口限流。
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class PasswordResetRateLimiter {

    public static final String FORGOT_IP_PREFIX = "password_reset_ip_forgot:";
    public static final String VERIFY_IP_PREFIX = "password_reset_ip_verify:";

    private final StringRedisTemplate stringRedisTemplate;
    private final PasswordResetProperties properties;

    public record RateLimitResult(boolean allowed, long retryAfterSeconds, boolean unavailable) {
    }

    public RateLimitResult checkForgot(String clientIp) {
        return check(FORGOT_IP_PREFIX, properties.getForgotIpLimit(), clientIp);
    }

    public RateLimitResult checkVerify(String clientIp) {
        return check(VERIFY_IP_PREFIX, properties.getVerifyIpLimit(), clientIp);
    }

    public RateLimitResult check(String keyPrefix, int limit, String clientIp) {
        long windowSeconds = Math.max(1, properties.getIpWindowMinutes()) * 60L;
        String key = keyPrefix + (clientIp == null ? "" : clientIp);
        try {
            Long count = stringRedisTemplate.opsForValue().increment(key);
            if (count == null) {
                return new RateLimitResult(false, 0L, true);
            }
            if (count == 1L) {
                stringRedisTemplate.expire(key, windowSeconds, TimeUnit.SECONDS);
            }
            if (count > limit) {
                Long ttlMillis = stringRedisTemplate.getExpire(key, TimeUnit.MILLISECONDS);
                if (ttlMillis == null || ttlMillis < 0) {
                    stringRedisTemplate.expire(key, windowSeconds, TimeUnit.SECONDS);
                    ttlMillis = windowSeconds * 1000L;
                }
                long retryAfterSeconds = ttlMillis <= 0 ? 1L : (ttlMillis + 999L) / 1000L;
                return new RateLimitResult(false, Math.max(1L, retryAfterSeconds), false);
            }
            return new RateLimitResult(true, 0L, false);
        } catch (Exception e) {
            log.error("Password reset rate limit store unavailable: prefix={}, exception={}",
                    keyPrefix, e.getClass().getName());
            return new RateLimitResult(false, 0L, true);
        }
    }
}
