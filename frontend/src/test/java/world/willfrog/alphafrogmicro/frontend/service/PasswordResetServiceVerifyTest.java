package world.willfrog.alphafrogmicro.frontend.service;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.security.crypto.password.PasswordEncoder;
import world.willfrog.alphafrogmicro.common.dao.user.UserDao;
import world.willfrog.alphafrogmicro.frontend.config.PasswordResetProperties;
import world.willfrog.alphafrogmicro.frontend.service.PasswordResetRateLimiter.RateLimitResult;
import world.willfrog.alphafrogmicro.frontend.service.PasswordResetService.VerifyResult;
import world.willfrog.alphafrogmicro.frontend.service.PasswordResetService.VerifyStatus;
import world.willfrog.alphafrogmicro.frontend.util.PasswordResetTokens;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class PasswordResetServiceVerifyTest {

    private static final String CLIENT_IP = "203.0.113.5";
    private static final String TOKEN = "test-token";

    @Mock
    private UserDao userDao;
    @Mock
    private AuthService authService;
    @Mock
    private PasswordEncoder passwordEncoder;
    @Mock
    private StringRedisTemplate stringRedisTemplate;
    @Mock
    private ValueOperations<String, String> valueOps;
    @Mock
    private PasswordResetRateLimiter rateLimiter;
    @Mock
    private PasswordResetMailService mailService;

    private PasswordResetService service;

    @BeforeEach
    void setUp() {
        service = new PasswordResetService(userDao, authService, passwordEncoder, stringRedisTemplate,
                new PasswordResetProperties(), rateLimiter, mailService);
    }

    @Test
    void blankTokenReturnsOkInvalidWithoutCallingLimiter() {
        for (String token : new String[]{null, "", "   "}) {
            VerifyResult result = service.verifyResetToken(token, CLIENT_IP);
            assertEquals(VerifyStatus.OK, result.status());
            assertFalse(result.valid());
            assertEquals(0L, result.retryAfterSeconds());
        }
        verifyNoInteractions(rateLimiter, stringRedisTemplate);
    }

    @Test
    void unavailableLimiterReturnsServiceUnavailable() {
        when(rateLimiter.checkVerify(CLIENT_IP))
                .thenReturn(new RateLimitResult(false, 0L, true))
                .thenReturn((RateLimitResult) null);

        VerifyResult unavailable = service.verifyResetToken(TOKEN, CLIENT_IP);
        VerifyResult nullResult = service.verifyResetToken(TOKEN, CLIENT_IP);

        for (VerifyResult result : new VerifyResult[]{unavailable, nullResult}) {
            assertEquals(VerifyStatus.SERVICE_UNAVAILABLE, result.status());
            assertFalse(result.valid());
            assertEquals(0L, result.retryAfterSeconds());
        }
        verifyNoInteractions(stringRedisTemplate);
    }

    @Test
    void rateLimitedReturnsRetryAfterSeconds() {
        when(rateLimiter.checkVerify(CLIENT_IP)).thenReturn(new RateLimitResult(false, 42L, false));

        VerifyResult result = service.verifyResetToken(TOKEN, CLIENT_IP);

        assertEquals(VerifyStatus.RATE_LIMITED, result.status());
        assertFalse(result.valid());
        assertEquals(42L, result.retryAfterSeconds());
        verifyNoInteractions(stringRedisTemplate);
    }

    @Test
    void existingDigestKeyReturnsOkValid() {
        String digest = PasswordResetTokens.sha256Hex(TOKEN);
        when(rateLimiter.checkVerify(CLIENT_IP)).thenReturn(new RateLimitResult(true, 0L, false));
        when(stringRedisTemplate.hasKey("password_reset:" + digest)).thenReturn(true);

        VerifyResult result = service.verifyResetToken(TOKEN, CLIENT_IP);

        assertEquals(VerifyStatus.OK, result.status());
        assertTrue(result.valid());
        assertEquals(0L, result.retryAfterSeconds());
        verify(stringRedisTemplate).hasKey("password_reset:" + digest);
        verifyNoInteractions(valueOps);
    }

    @Test
    void missingDigestKeyReturnsOkInvalid() {
        String digest = PasswordResetTokens.sha256Hex(TOKEN);
        when(rateLimiter.checkVerify(CLIENT_IP)).thenReturn(new RateLimitResult(true, 0L, false));
        when(stringRedisTemplate.hasKey("password_reset:" + digest)).thenReturn(false);

        VerifyResult result = service.verifyResetToken(TOKEN, CLIENT_IP);

        assertEquals(VerifyStatus.OK, result.status());
        assertFalse(result.valid());
        assertEquals(0L, result.retryAfterSeconds());
    }

    @Test
    void redisExceptionReturnsServiceUnavailable() {
        String digest = PasswordResetTokens.sha256Hex(TOKEN);
        when(rateLimiter.checkVerify(CLIENT_IP)).thenReturn(new RateLimitResult(true, 0L, false));
        when(stringRedisTemplate.hasKey("password_reset:" + digest))
                .thenThrow(new RuntimeException("redis down"));

        VerifyResult result = service.verifyResetToken(TOKEN, CLIENT_IP);

        assertEquals(VerifyStatus.SERVICE_UNAVAILABLE, result.status());
        assertFalse(result.valid());
        assertEquals(0L, result.retryAfterSeconds());
    }
}
