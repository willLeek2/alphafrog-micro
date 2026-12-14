package world.willfrog.alphafrogmicro.frontend.service;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import io.jsonwebtoken.security.Keys;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.security.crypto.password.PasswordEncoder;
import world.willfrog.alphafrogmicro.common.dao.user.UserDao;
import world.willfrog.alphafrogmicro.common.dao.user.UserInviteCodeDao;
import world.willfrog.alphafrogmicro.common.pojo.user.User;
import world.willfrog.alphafrogmicro.frontend.config.JwtConfig;
import world.willfrog.alphafrogmicro.frontend.service.debug.AuthObservabilityManager;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class AuthServiceChangePasswordTest {

    private static final String TEST_SECRET = "01234567890123456789012345678901";
    private static final String OLD_PASSWORD = "Old1pass";
    private static final String OLD_ENCODED = "old-enc";
    private static final String NEW_PASSWORD = "New1pass";
    private static final String NEW_ENCODED = "new-enc";

    @Mock
    private JwtConfig jwtConfig;
    @Mock
    private UserDao userDao;
    @Mock
    private UserInviteCodeDao userInviteCodeDao;
    @SuppressWarnings("unchecked")
    @Mock
    private RedisTemplate<String, Object> redisTemplate;
    @Mock
    private PasswordEncoder passwordEncoder;
    @Mock
    private AuthObservabilityManager authObservabilityManager;

    private ValueOperations<String, Object> valueOps;
    private AuthService authService;

    @BeforeEach
    void setUp() {
        SecretKey secretKey = Keys.hmacShaKeyFor(TEST_SECRET.getBytes(StandardCharsets.UTF_8));
        authService = new AuthService(jwtConfig, secretKey, userDao, userInviteCodeDao,
                redisTemplate, passwordEncoder, authObservabilityManager);
        @SuppressWarnings("unchecked")
        ValueOperations<String, Object> values = mock(ValueOperations.class);
        valueOps = values;
        lenient().when(redisTemplate.opsForValue()).thenReturn(valueOps);
    }

    @Test
    void changePassword_success_invalidatesSessionsAndReturnsSuccess() {
        stubPasswordChangeUpToUpdate();
        when(valueOps.increment("auth:tv:alice")).thenReturn(1L);
        when(redisTemplate.delete("auth:sids:alice")).thenReturn(true);
        when(redisTemplate.hasKey("login_status:alice")).thenReturn(false);

        int result = authService.changePassword("alice", OLD_PASSWORD, NEW_PASSWORD);

        assertEquals(AuthService.RESULT_SUCCESS, result);
        verify(userDao).updatePasswordByUserId(1L, NEW_ENCODED);
        verify(userDao, never()).updatePasswordByUserId(1L, OLD_ENCODED);
        verify(valueOps).increment("auth:tv:alice");
        verify(redisTemplate).delete("auth:sids:alice");
        verify(redisTemplate).hasKey("login_status:alice");
        verify(redisTemplate, never()).delete("login_status:alice");
    }

    @Test
    void changePassword_sessionInvalidationFailsBothAttempts_rollsBackAndReturnsSessionInvalidationFailed() {
        Logger logger = (Logger) LoggerFactory.getLogger(AuthService.class);
        Level previousLevel = logger.getLevel();
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        logger.setLevel(Level.TRACE);
        try {
            stubPasswordChangeUpToUpdate();
            when(valueOps.increment("auth:tv:alice"))
                    .thenThrow(new IllegalStateException("redis down"));
            when(userDao.updatePasswordByUserId(1L, OLD_ENCODED)).thenReturn(1);

            int result = authService.changePassword("alice", OLD_PASSWORD, NEW_PASSWORD);

            assertEquals(AuthService.RESULT_SESSION_INVALIDATION_FAILED, result);
            assertEquals(-11, AuthService.RESULT_SESSION_INVALIDATION_FAILED);
            verify(userDao).updatePasswordByUserId(1L, NEW_ENCODED);
            verify(userDao, times(1)).updatePasswordByUserId(1L, OLD_ENCODED);
            verify(userDao, times(2)).updatePasswordByUserId(eq(1L), anyString());
            verify(valueOps, times(2)).increment("auth:tv:alice");
            verify(redisTemplate, never()).hasKey(anyString());

            List<String> messages = appender.list.stream()
                    .map(ILoggingEvent::getFormattedMessage).toList();
            assertTrue(messages.stream().anyMatch(message -> message.contains("status=FAILED")));
            for (String message : messages) {
                assertFalse(message.contains(OLD_ENCODED));
                assertFalse(message.contains(NEW_ENCODED));
                assertFalse(message.contains(OLD_PASSWORD));
                assertFalse(message.contains(NEW_PASSWORD));
                assertFalse(message.contains("alice"));
            }
        } finally {
            logger.detachAppender(appender);
            logger.setLevel(previousLevel);
        }
    }

    @Test
    void changePassword_sessionInvalidationFirstAttemptFailsRetrySucceeds_returnsSuccess() {
        stubPasswordChangeUpToUpdate();
        when(valueOps.increment("auth:tv:alice"))
                .thenThrow(new IllegalStateException("redis down"))
                .thenReturn(1L);
        when(redisTemplate.delete("auth:sids:alice")).thenReturn(true);
        when(redisTemplate.hasKey("login_status:alice")).thenReturn(false);

        int result = authService.changePassword("alice", OLD_PASSWORD, NEW_PASSWORD);

        assertEquals(AuthService.RESULT_SUCCESS, result);
        verify(valueOps, times(2)).increment("auth:tv:alice");
        verify(redisTemplate, times(2)).delete("auth:sids:alice");
        verify(userDao, never()).updatePasswordByUserId(1L, OLD_ENCODED);
        verify(userDao).updatePasswordByUserId(1L, NEW_ENCODED);
    }

    @Test
    void changePassword_rollbackFirstAttemptFails_retriesRollbackAndReturnsSessionInvalidationFailed() {
        stubPasswordChangeUpToUpdate();
        when(valueOps.increment("auth:tv:alice"))
                .thenThrow(new IllegalStateException("redis down"));
        when(userDao.updatePasswordByUserId(1L, OLD_ENCODED)).thenReturn(0, 1);

        int result = authService.changePassword("alice", OLD_PASSWORD, NEW_PASSWORD);

        assertEquals(AuthService.RESULT_SESSION_INVALIDATION_FAILED, result);
        verify(userDao, times(1)).updatePasswordByUserId(1L, NEW_ENCODED);
        verify(userDao, times(2)).updatePasswordByUserId(1L, OLD_ENCODED);
        verify(userDao, times(3)).updatePasswordByUserId(eq(1L), anyString());
        verify(valueOps, times(2)).increment("auth:tv:alice");
    }

    @Test
    void changePassword_weakNewPassword_returnsWeakPasswordWithoutUpdate() {
        when(userDao.getUserByUsername("alice")).thenReturn(List.of(alice()));
        when(passwordEncoder.matches(OLD_PASSWORD, OLD_ENCODED)).thenReturn(true);

        int result = authService.changePassword("alice", OLD_PASSWORD, "weak");

        assertEquals(AuthService.RESULT_WEAK_PASSWORD, result);
        verify(userDao, never()).updatePasswordByUserId(anyLong(), anyString());
        verify(passwordEncoder, never()).encode(anyString());
        verify(valueOps, never()).increment(anyString());
        verify(redisTemplate, never()).delete(anyString());
        verify(redisTemplate, never()).hasKey(anyString());
    }

    @Test
    void changePassword_wrongOldPassword_returnsInvalidOldPasswordWithoutUpdate() {
        when(userDao.getUserByUsername("alice")).thenReturn(List.of(alice()));
        when(passwordEncoder.matches("Wrong1pass", OLD_ENCODED)).thenReturn(false);

        int result = authService.changePassword("alice", "Wrong1pass", NEW_PASSWORD);

        assertEquals(AuthService.RESULT_INVALID_OLD_PASSWORD, result);
        verify(userDao, never()).updatePasswordByUserId(anyLong(), anyString());
        verify(passwordEncoder, never()).encode(anyString());
        verify(valueOps, never()).increment(anyString());
        verify(redisTemplate, never()).delete(anyString());
        verify(redisTemplate, never()).hasKey(anyString());
    }

    private void stubPasswordChangeUpToUpdate() {
        when(userDao.getUserByUsername("alice")).thenReturn(List.of(alice()));
        when(passwordEncoder.matches(OLD_PASSWORD, OLD_ENCODED)).thenReturn(true);
        when(passwordEncoder.encode(NEW_PASSWORD)).thenReturn(NEW_ENCODED);
        when(userDao.updatePasswordByUserId(1L, NEW_ENCODED)).thenReturn(1);
    }

    private static User alice() {
        User user = new User();
        user.setUserId(1L);
        user.setUsername("alice");
        user.setPassword(OLD_ENCODED);
        user.setEmail("alice@example.com");
        user.setStatus("ACTIVE");
        return user;
    }
}
