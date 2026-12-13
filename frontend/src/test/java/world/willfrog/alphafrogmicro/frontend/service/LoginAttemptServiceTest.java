package world.willfrog.alphafrogmicro.frontend.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ValueOperations;

@ExtendWith(MockitoExtension.class)
class LoginAttemptServiceTest {

    @SuppressWarnings("unchecked")
    @Mock
    private RedisTemplate<String, Object> redisTemplate;
    @Mock
    private ValueOperations<String, Object> valueOps;

    private final Map<String, Object> store = new HashMap<>();
    private final Map<String, Long> expireAtMillis = new HashMap<>();
    private LoginAttemptService service;

    @BeforeEach
    void setUp() {
        when(redisTemplate.opsForValue()).thenReturn(valueOps);
        when(valueOps.get(anyString())).thenAnswer(invocation -> store.get(invocation.getArgument(0)));
        org.mockito.Mockito.doAnswer(invocation -> {
            String key = invocation.getArgument(0);
            store.put(key, invocation.getArgument(1));
            long duration = invocation.getArgument(2);
            TimeUnit unit = invocation.getArgument(3);
            expireAtMillis.put(key, System.currentTimeMillis() + unit.toMillis(duration));
            return null;
        }).when(valueOps).set(anyString(), any(), anyLong(), any(TimeUnit.class));
        when(redisTemplate.delete(anyString())).thenAnswer(invocation -> {
            String key = invocation.getArgument(0);
            store.remove(key);
            expireAtMillis.remove(key);
            return true;
        });
        when(redisTemplate.getExpire(anyString(), eq(TimeUnit.SECONDS))).thenAnswer(invocation -> {
            Long until = expireAtMillis.get(invocation.getArgument(0));
            if (until == null) {
                return -2L;
            }
            return Math.max(0L, (until - System.currentTimeMillis()) / 1000L);
        });
        service = new LoginAttemptService(redisTemplate);
    }

    @Test
    void fiveFailedAttemptsLockThenSuccessClearsCount() {
        assertFalse(service.isBlocked("alice"));
        assertEquals(5, service.getRemainingAttempts("alice"));

        service.loginFailed("alice");
        assertFalse(service.isBlocked("alice"));
        assertEquals(4, service.getRemainingAttempts("alice"));

        service.loginFailed("alice");
        assertFalse(service.isBlocked("alice"));
        assertEquals(3, service.getRemainingAttempts("alice"));

        service.loginFailed("alice");
        assertFalse(service.isBlocked("alice"));
        assertEquals(2, service.getRemainingAttempts("alice"));

        service.loginFailed("alice");
        assertFalse(service.isBlocked("alice"));
        assertEquals(1, service.getRemainingAttempts("alice"));

        service.loginFailed("alice");
        assertTrue(service.isBlocked("alice"));
        assertEquals(0, service.getRemainingAttempts("alice"));
        assertTrue(service.getLockRemainingSeconds("alice") > 0);

        service.loginSucceeded("alice");
        assertFalse(service.isBlocked("alice"));
        assertEquals(5, service.getRemainingAttempts("alice"));
    }
}
