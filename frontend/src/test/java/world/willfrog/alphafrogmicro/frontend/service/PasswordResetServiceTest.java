package world.willfrog.alphafrogmicro.frontend.service;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.script.RedisScript;
import org.springframework.security.crypto.password.PasswordEncoder;
import world.willfrog.alphafrogmicro.common.dao.user.UserDao;
import world.willfrog.alphafrogmicro.common.pojo.user.User;
import world.willfrog.alphafrogmicro.frontend.config.PasswordResetProperties;
import world.willfrog.alphafrogmicro.frontend.util.PasswordResetTokens;

import java.time.LocalDate;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class PasswordResetServiceTest {

    private static final String CLIENT_IP = "172.27.49.47";
    private static final String RESET_TOKEN = "reset-token-abc123";
    private static final String RESET_DIGEST = PasswordResetTokens.sha256Hex(RESET_TOKEN);
    private static final String NEW_PASSWORD = "NewPassword1";
    private static final String NEW_ENCODED = "new-encoded";
    private static final String OLD_ENCODED = "old-encoded";
    private static final String EXPECTED_CONSUME_SCRIPT =
            "local v = redis.call('GET', KEYS[1]); if v then redis.call('DEL', KEYS[1]) end; return v";
    private static final String EXPECTED_RESERVE_SCRIPT = String.join("\n",
            "if redis.call('EXISTS', KEYS[1]) == 1 then return -1 end",
            "local dailyValue = redis.call('GET', KEYS[2])",
            "local count = 0",
            "if dailyValue then count = tonumber(dailyValue) or 0 end",
            "if count >= tonumber(ARGV[2]) then return -2 end",
            "redis.call('SET', KEYS[1], '1', 'EX', tonumber(ARGV[1]))",
            "local newCount = redis.call('INCR', KEYS[2])",
            "local ttl = redis.call('TTL', KEYS[2])",
            "if newCount == 1 or ttl < 0 then redis.call('EXPIRE', KEYS[2], tonumber(ARGV[3])) end",
            "return 0");

    @Mock
    private UserDao userDao;
    @Mock
    private AuthService authService;
    @Mock
    private PasswordEncoder passwordEncoder;
    @Mock
    private StringRedisTemplate stringRedisTemplate;
    @Mock
    private PasswordResetRateLimiter rateLimiter;
    @Mock
    private PasswordResetMailService mailService;
    @Mock
    private ValueOperations<String, String> valueOperations;

    private PasswordResetProperties properties;
    private PasswordResetService service;

    @BeforeEach
    void setUp() {
        properties = new PasswordResetProperties();
        properties.setEnabled(true);
        properties.setResetBaseUrl("http://172.27.49.47:18200/reset-password");
        properties.setMailFrom("no-reply@alphafrog.test");
        properties.setTokenTtlMinutes(30);
        properties.setCooldownSeconds(60);
        properties.setDailyLimit(5);
        lenient().when(stringRedisTemplate.opsForValue()).thenReturn(valueOperations);
        lenient().when(rateLimiter.checkForgot(anyString()))
                .thenReturn(new PasswordResetRateLimiter.RateLimitResult(true, 0L, false));
        service = new PasswordResetService(userDao, authService, passwordEncoder,
                stringRedisTemplate, properties, rateLimiter, mailService);
    }

    // ----- forgotPassword -----

    @Test
    void forgotPassword_eligibleUser_writesDigestAndPointerAndSubmitsMailTask() {
        User alice = alice();
        when(userDao.getUserByUsername("alice")).thenReturn(List.of(alice));
        stubEligibleDelivery(alice, null);

        PasswordResetService.ForgotResult result = service.forgotPassword("alice", CLIENT_IP);

        assertEquals(PasswordResetService.ForgotStatus.OK, result.status());
        assertEquals(0L, result.retryAfterSeconds());
        assertEquals(60, result.cooldownSeconds());

        ArgumentCaptor<RedisScript<Long>> reserveScriptCaptor = ArgumentCaptor.forClass(RedisScript.class);
        verify(stringRedisTemplate).execute(reserveScriptCaptor.capture(),
                eq(List.of("password_reset_cooldown:1", dailyKey(1L))), eq("60"), eq("5"), eq("86400"));
        assertEquals(EXPECTED_RESERVE_SCRIPT, reserveScriptCaptor.getValue().getScriptAsString());
        verify(valueOperations, never()).get(dailyKey(1L));
        verify(valueOperations, never()).setIfAbsent(
                startsWith("password_reset_cooldown:"), anyString(), anyLong(), any(TimeUnit.class));
        verify(valueOperations, never()).increment(dailyKey(1L));
        verify(stringRedisTemplate, never()).expire(eq(dailyKey(1L)), anyLong(), any(TimeUnit.class));
        verify(valueOperations).get("password_reset_user:1");
        verify(stringRedisTemplate, never()).delete(startsWith("password_reset:"));

        ArgumentCaptor<PasswordResetMailService.PasswordResetMailTask> captor =
                ArgumentCaptor.forClass(PasswordResetMailService.PasswordResetMailTask.class);
        verify(mailService).sendPasswordReset(captor.capture());
        PasswordResetMailService.PasswordResetMailTask task = captor.getValue();
        assertTrue(task.isShouldSend());
        assertEquals("alice@example.com", task.getToEmail());
        assertEquals("a***e", task.getMaskedAccount());
        assertNotNull(task.getRawToken());
        assertEquals(43, task.getRawToken().length());
        assertTrue(task.getRawToken().matches("[A-Za-z0-9_-]{43}"));

        String digest = PasswordResetTokens.sha256Hex(task.getRawToken());
        assertEquals(digest.substring(0, 8), task.getHashPrefix());
        verify(valueOperations).set("password_reset:" + digest, "1", 30L, TimeUnit.MINUTES);
        verify(valueOperations).set("password_reset_user:1", digest, 30L, TimeUnit.MINUTES);
        verify(valueOperations, never()).get(startsWith("password_reset_dummy:"));
    }

    @Test
    void forgotPassword_duringCooldown_skipsMailWithoutWritingToken() {
        User alice = alice();
        when(userDao.getUserByUsername("alice")).thenReturn(List.of(alice));
        when(stringRedisTemplate.execute(ArgumentMatchers.<RedisScript<Long>>any(),
                eq(List.of("password_reset_cooldown:1", dailyKey(1L))), eq("60"), eq("5"), eq("86400")))
                .thenReturn(-1L);

        PasswordResetService.ForgotResult result = service.forgotPassword("alice", CLIENT_IP);

        assertEquals(PasswordResetService.ForgotStatus.OK, result.status());
        assertEquals(60, result.cooldownSeconds());
        ArgumentCaptor<PasswordResetMailService.PasswordResetMailTask> captor =
                ArgumentCaptor.forClass(PasswordResetMailService.PasswordResetMailTask.class);
        verify(mailService).sendPasswordReset(captor.capture());
        PasswordResetMailService.PasswordResetMailTask task = captor.getValue();
        assertFalse(task.isShouldSend());
        assertNull(task.getRawToken());
        assertEquals("alice@example.com", task.getToEmail());
        assertEquals("a***e", task.getMaskedAccount());

        verify(valueOperations, never()).set(startsWith("password_reset:"), anyString(), anyLong(), any(TimeUnit.class));
        verify(valueOperations, never()).set(eq("password_reset_user:1"), anyString(), anyLong(), any(TimeUnit.class));
        verify(valueOperations, never()).increment(anyString());
        verify(valueOperations, never()).setIfAbsent(anyString(), anyString(), anyLong(), any(TimeUnit.class));
        verify(valueOperations).get("password_reset_dummy:pointer");
        verify(stringRedisTemplate).delete("password_reset_dummy:digest");
        verify(valueOperations).set("password_reset_dummy:digest", "0", 60L, TimeUnit.SECONDS);
        verify(valueOperations).set("password_reset_dummy:pointer", "0", 60L, TimeUnit.SECONDS);
    }

    @Test
    void forgotPassword_afterCooldown_replacesOldDigestAndUpdatesPointer() {
        User alice = alice();
        String oldDigest = "olddigest" + "0".repeat(55);
        assertEquals(64, oldDigest.length());
        when(userDao.getUserByUsername("alice")).thenReturn(List.of(alice));
        stubEligibleDelivery(alice, oldDigest);

        PasswordResetService.ForgotResult result = service.forgotPassword("alice", CLIENT_IP);

        assertEquals(PasswordResetService.ForgotStatus.OK, result.status());
        verify(stringRedisTemplate).delete("password_reset:" + oldDigest);

        ArgumentCaptor<String> pointerCaptor = ArgumentCaptor.forClass(String.class);
        verify(valueOperations).set(eq("password_reset_user:1"), pointerCaptor.capture(),
                eq(30L), eq(TimeUnit.MINUTES));
        String newDigest = pointerCaptor.getValue();
        assertNotEquals(oldDigest, newDigest);
        assertEquals(64, newDigest.length());

        ArgumentCaptor<PasswordResetMailService.PasswordResetMailTask> taskCaptor =
                ArgumentCaptor.forClass(PasswordResetMailService.PasswordResetMailTask.class);
        verify(mailService).sendPasswordReset(taskCaptor.capture());
        assertEquals(newDigest, PasswordResetTokens.sha256Hex(taskCaptor.getValue().getRawToken()));
        verify(valueOperations).set("password_reset:" + newDigest, "1", 30L, TimeUnit.MINUTES);
    }

    @Test
    void forgotPassword_dailyLimitReached_skipsMail() {
        User alice = alice();
        when(userDao.getUserByUsername("alice")).thenReturn(List.of(alice));
        when(stringRedisTemplate.execute(ArgumentMatchers.<RedisScript<Long>>any(),
                eq(List.of("password_reset_cooldown:1", dailyKey(1L))), eq("60"), eq("5"), eq("86400")))
                .thenReturn(-2L);

        PasswordResetService.ForgotResult result = service.forgotPassword("alice", CLIENT_IP);

        assertEquals(PasswordResetService.ForgotStatus.OK, result.status());
        assertEquals(60, result.cooldownSeconds());
        ArgumentCaptor<PasswordResetMailService.PasswordResetMailTask> captor =
                ArgumentCaptor.forClass(PasswordResetMailService.PasswordResetMailTask.class);
        verify(mailService).sendPasswordReset(captor.capture());
        PasswordResetMailService.PasswordResetMailTask task = captor.getValue();
        assertFalse(task.isShouldSend());
        assertNull(task.getRawToken());
        assertEquals("alice@example.com", task.getToEmail());

        verify(valueOperations, never()).set(startsWith("password_reset:"), anyString(), anyLong(), any(TimeUnit.class));
        verify(valueOperations, never()).set(eq("password_reset_user:1"), anyString(), anyLong(), any(TimeUnit.class));
        verify(valueOperations, never()).increment(anyString());
        verify(valueOperations, never()).setIfAbsent(anyString(), anyString(), anyLong(), any(TimeUnit.class));
        verify(valueOperations).get("password_reset_dummy:pointer");
        verify(stringRedisTemplate).delete("password_reset_dummy:digest");
    }

    @Test
    void forgotPassword_unknownAccount_runsDummyOpsAndSkipsMail() {
        when(userDao.getUserByUsername("ghost")).thenReturn(List.of());

        assertIneligible("ghost", "g***t");
    }

    @Test
    void forgotPassword_disabledAccount_runsDummyOpsAndSkipsMail() {
        User bob = user(2L, "bob", "bob@example.com", "DISABLED", OLD_ENCODED);
        when(userDao.getUserByUsername("bob")).thenReturn(List.of(bob));

        assertIneligible("bob", "b***b");
    }

    @Test
    void forgotPassword_invalidEmailAccount_runsDummyOpsAndSkipsMail() {
        User carol = user(3L, "carol", "not-an-email", "ACTIVE", OLD_ENCODED);
        when(userDao.getUserByUsername("carol")).thenReturn(List.of(carol));

        assertIneligible("carol", "c***l");
    }

    @Test
    void forgotPassword_nullEmailAccount_runsDummyOpsAndSkipsMail() {
        User dave = user(4L, "dave", null, "ACTIVE", OLD_ENCODED);
        when(userDao.getUserByUsername("dave")).thenReturn(List.of(dave));

        PasswordResetService.ForgotResult result = service.forgotPassword("dave", CLIENT_IP);

        assertEquals(PasswordResetService.ForgotStatus.OK, result.status());
        ArgumentCaptor<PasswordResetMailService.PasswordResetMailTask> captor =
                ArgumentCaptor.forClass(PasswordResetMailService.PasswordResetMailTask.class);
        verify(mailService).sendPasswordReset(captor.capture());
        assertFalse(captor.getValue().isShouldSend());
        assertNull(captor.getValue().getToEmail());
        verify(valueOperations).get("password_reset_dummy:pointer");
        verify(stringRedisTemplate).delete("password_reset_dummy:digest");
    }

    @Test
    void forgotPassword_blankEmailAccount_runsDummyOpsAndSkipsMail() {
        User erin = user(5L, "erin", "   ", "ACTIVE", OLD_ENCODED);
        when(userDao.getUserByUsername("erin")).thenReturn(List.of(erin));

        PasswordResetService.ForgotResult result = service.forgotPassword("erin", CLIENT_IP);

        assertEquals(PasswordResetService.ForgotStatus.OK, result.status());
        ArgumentCaptor<PasswordResetMailService.PasswordResetMailTask> captor =
                ArgumentCaptor.forClass(PasswordResetMailService.PasswordResetMailTask.class);
        verify(mailService).sendPasswordReset(captor.capture());
        assertFalse(captor.getValue().isShouldSend());
        assertNull(captor.getValue().getToEmail());
        verify(valueOperations).get("password_reset_dummy:pointer");
    }

    @Test
    void forgotPassword_accountLookupThrows_returnsUnifiedOkAndRunsDummyOps() {
        when(userDao.getUserByUsername("dave")).thenThrow(new IllegalStateException("db down"));

        List<String> messages = captureServiceLogs(() -> {
            PasswordResetService.ForgotResult result = service.forgotPassword("dave", CLIENT_IP);
            assertEquals(PasswordResetService.ForgotStatus.OK, result.status());
        });

        ArgumentCaptor<PasswordResetMailService.PasswordResetMailTask> captor =
                ArgumentCaptor.forClass(PasswordResetMailService.PasswordResetMailTask.class);
        verify(mailService).sendPasswordReset(captor.capture());
        assertFalse(captor.getValue().isShouldSend());
        assertEquals("d***e", captor.getValue().getMaskedAccount());
        verify(stringRedisTemplate).execute(ArgumentMatchers.<RedisScript<Long>>any(),
                eq(List.of("password_reset_dummy:cooldown", "password_reset_dummy:daily")),
                eq("60"), eq("5"), eq("60"));
        verify(valueOperations).get("password_reset_dummy:pointer");
        verify(valueOperations, never()).set(startsWith("password_reset:"), anyString(), anyLong(), any(TimeUnit.class));
        assertTrue(messages.stream().noneMatch(message -> message.contains("dave")));
        assertTrue(messages.stream().anyMatch(message -> message.contains("account lookup failed")
                && message.contains("d***e") && message.contains("IllegalStateException")));
    }

    @Test
    void forgotPassword_disabledFeature_checksLimiterButSkipsLookupStoreAndMail() {
        properties.setEnabled(false);

        PasswordResetService.ForgotResult result = service.forgotPassword("alice", CLIENT_IP);

        assertEquals(PasswordResetService.ForgotStatus.OK, result.status());
        assertEquals(0L, result.retryAfterSeconds());
        assertEquals(60, result.cooldownSeconds());
        verify(rateLimiter).checkForgot(CLIENT_IP);
        verifyNoInteractions(userDao, mailService, authService, passwordEncoder);
        verify(stringRedisTemplate, never()).opsForValue();
        verify(stringRedisTemplate, never()).delete(anyString());
        verify(stringRedisTemplate, never()).expire(anyString(), anyLong(), any(TimeUnit.class));
        verify(stringRedisTemplate, never()).hasKey(anyString());
    }

    @Test
    void forgotPassword_emailCaseFallback_matchesThroughListUsers() {
        User alice = alice();
        User bob = user(2L, "bob", "bob@example.com", "ACTIVE", OLD_ENCODED);
        when(userDao.getUserByEmail("alice@example.com")).thenReturn(List.of());
        when(userDao.getUserByEmail("Alice@Example.com")).thenReturn(List.of());
        when(userDao.listUsers("Alice@Example.com", null, 50, 0)).thenReturn(List.of(bob, alice));
        stubEligibleDelivery(alice, null);

        PasswordResetService.ForgotResult result = service.forgotPassword("Alice@Example.com", CLIENT_IP);

        assertEquals(PasswordResetService.ForgotStatus.OK, result.status());
        verify(userDao).getUserByEmail("alice@example.com");
        verify(userDao).getUserByEmail("Alice@Example.com");
        verify(userDao).listUsers("Alice@Example.com", null, 50, 0);
        ArgumentCaptor<PasswordResetMailService.PasswordResetMailTask> captor =
                ArgumentCaptor.forClass(PasswordResetMailService.PasswordResetMailTask.class);
        verify(mailService).sendPasswordReset(captor.capture());
        assertTrue(captor.getValue().isShouldSend());
        assertEquals("alice@example.com", captor.getValue().getToEmail());
        assertEquals("a***e", captor.getValue().getMaskedAccount());
    }

    @Test
    void forgotPassword_emailLowercaseExactMatch_doesNotCallListUsers() {
        User alice = alice();
        when(userDao.getUserByEmail("alice@example.com")).thenReturn(List.of(alice));
        stubEligibleDelivery(alice, null);

        PasswordResetService.ForgotResult result = service.forgotPassword("Alice@Example.com", CLIENT_IP);

        assertEquals(PasswordResetService.ForgotStatus.OK, result.status());
        verify(userDao).getUserByEmail("alice@example.com");
        verify(userDao, never()).getUserByEmail("Alice@Example.com");
        verify(userDao, never()).listUsers(anyString(), any(), anyInt(), anyInt());
        verify(userDao, never()).getUserByUsername(anyString());
    }

    @Test
    void forgotPassword_emailRawCaseMatch_doesNotCallListUsers() {
        User alice = alice();
        when(userDao.getUserByEmail("alice@example.com")).thenReturn(List.of());
        when(userDao.getUserByEmail("Alice@Example.com")).thenReturn(List.of(alice));
        stubEligibleDelivery(alice, null);

        PasswordResetService.ForgotResult result = service.forgotPassword("Alice@Example.com", CLIENT_IP);

        assertEquals(PasswordResetService.ForgotStatus.OK, result.status());
        verify(userDao, never()).listUsers(anyString(), any(), anyInt(), anyInt());
        verify(mailService).sendPasswordReset(any(PasswordResetMailService.PasswordResetMailTask.class));
    }

    @Test
    void forgotPassword_pureUsernameInput_neverCallsEmailLookupOrListUsers() {
        User alice = alice();
        when(userDao.getUserByUsername("alice")).thenReturn(List.of(alice));
        stubEligibleDelivery(alice, null);

        PasswordResetService.ForgotResult result = service.forgotPassword("alice", CLIENT_IP);

        assertEquals(PasswordResetService.ForgotStatus.OK, result.status());
        verify(userDao).getUserByUsername("alice");
        verify(userDao, never()).listUsers(anyString(), any(), anyInt(), anyInt());
        verify(userDao, never()).getUserByEmail(anyString());
    }

    @Test
    void forgotPassword_rateLimited_returnsRetryAfterWithoutAccountLookup() {
        when(rateLimiter.checkForgot(CLIENT_IP))
                .thenReturn(new PasswordResetRateLimiter.RateLimitResult(false, 123L, false));

        PasswordResetService.ForgotResult result = service.forgotPassword("alice", CLIENT_IP);

        assertEquals(PasswordResetService.ForgotStatus.RATE_LIMITED, result.status());
        assertEquals(123L, result.retryAfterSeconds());
        assertEquals(60, result.cooldownSeconds());
        verifyNoInteractions(userDao, mailService);
        verify(stringRedisTemplate, never()).opsForValue();
    }

    @Test
    void forgotPassword_rateLimiterUnavailable_returnsServiceUnavailableWithoutAccountLookup() {
        when(rateLimiter.checkForgot(CLIENT_IP))
                .thenReturn(new PasswordResetRateLimiter.RateLimitResult(false, 0L, true));

        PasswordResetService.ForgotResult result = service.forgotPassword("alice", CLIENT_IP);

        assertEquals(PasswordResetService.ForgotStatus.SERVICE_UNAVAILABLE, result.status());
        assertEquals(0L, result.retryAfterSeconds());
        assertEquals(60, result.cooldownSeconds());
        verifyNoInteractions(userDao, mailService);
        verify(stringRedisTemplate, never()).opsForValue();
    }

    // ----- resetPassword -----

    @Test
    void resetPassword_validToken_updatesPasswordInvalidatesSessionsAndSendsNotice() {
        stubResetReadyForSessionInvalidation();
        when(authService.markAsLoggedOut("alice")).thenReturn(1);

        PasswordResetService.ResetResult result = service.resetPassword(RESET_TOKEN, NEW_PASSWORD);

        assertEquals(PasswordResetService.ResetStatus.SUCCESS, result.status());
        ArgumentCaptor<RedisScript<String>> scriptCaptor = ArgumentCaptor.forClass(RedisScript.class);
        verify(stringRedisTemplate).execute(scriptCaptor.capture(), eq(List.of("password_reset:" + RESET_DIGEST)));
        assertEquals(EXPECTED_CONSUME_SCRIPT, scriptCaptor.getValue().getScriptAsString());
        verify(passwordEncoder).encode(NEW_PASSWORD);
        verify(userDao).updatePasswordByUserId(1L, NEW_ENCODED);
        verify(userDao, never()).updatePasswordByUserId(1L, OLD_ENCODED);
        verify(stringRedisTemplate).delete("password_reset_user:1");
        verify(authService).markAsLoggedOut("alice");
        verify(mailService).sendPasswordChangedNotice("alice@example.com", "a***e");
        verify(mailService, never()).sendPasswordReset(any(PasswordResetMailService.PasswordResetMailTask.class));
    }

    @Test
    void resetPassword_weakPassword_returnsWeakPasswordWithoutConsumingToken() {
        when(authService.isPasswordStrong("weak")).thenReturn(false);

        PasswordResetService.ResetResult result = service.resetPassword("rawtoken-123", "weak");

        assertEquals(PasswordResetService.ResetStatus.WEAK_PASSWORD, result.status());
        verify(stringRedisTemplate, never()).execute(any(RedisScript.class), anyList());
        verify(stringRedisTemplate, never()).opsForValue();
        verifyNoInteractions(userDao, passwordEncoder, mailService);
        verify(authService, never()).getUserById(any());
        verify(authService, never()).markAsLoggedOut(anyString());
    }

    @Test
    void resetPassword_concurrentRequests_sameTokenOnlyOneSucceeds() throws Exception {
        User alice = alice();
        CountDownLatch bothEntered = new CountDownLatch(2);
        AtomicBoolean firstClaim = new AtomicBoolean(false);

        when(authService.isPasswordStrong(NEW_PASSWORD)).thenReturn(true);
        when(stringRedisTemplate.execute(ArgumentMatchers.<RedisScript<String>>any(),
                eq(List.of("password_reset:" + RESET_DIGEST)))).thenAnswer(invocation -> {
            bothEntered.countDown();
            if (!bothEntered.await(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("threads did not reach token consume concurrently");
            }
            return firstClaim.compareAndSet(false, true) ? "1" : null;
        });
        when(authService.getUserById(1L)).thenReturn(alice);
        when(passwordEncoder.encode(NEW_PASSWORD)).thenReturn(NEW_ENCODED);
        when(userDao.updatePasswordByUserId(1L, NEW_ENCODED)).thenReturn(1);
        when(authService.markAsLoggedOut("alice")).thenReturn(1);

        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            Future<PasswordResetService.ResetResult> first =
                    executor.submit(() -> service.resetPassword(RESET_TOKEN, NEW_PASSWORD));
            Future<PasswordResetService.ResetResult> second =
                    executor.submit(() -> service.resetPassword(RESET_TOKEN, NEW_PASSWORD));
            PasswordResetService.ResetResult firstResult = first.get(10, TimeUnit.SECONDS);
            PasswordResetService.ResetResult secondResult = second.get(10, TimeUnit.SECONDS);

            long successCount = List.of(firstResult, secondResult).stream()
                    .filter(r -> r.status() == PasswordResetService.ResetStatus.SUCCESS).count();
            long invalidCount = List.of(firstResult, secondResult).stream()
                    .filter(r -> r.status() == PasswordResetService.ResetStatus.INVALID_TOKEN).count();
            assertEquals(1, successCount);
            assertEquals(1, invalidCount);
        } finally {
            executor.shutdownNow();
        }

        verify(stringRedisTemplate, times(2)).execute(ArgumentMatchers.<RedisScript<String>>any(), eq(List.of("password_reset:" + RESET_DIGEST)));
        verify(userDao, times(1)).updatePasswordByUserId(1L, NEW_ENCODED);
        verify(authService, times(1)).markAsLoggedOut("alice");
        verify(mailService, times(1)).sendPasswordChangedNotice("alice@example.com", "a***e");
    }

    @Test
    void resetPassword_markAsLoggedOutReturnsMinusOneThenSucceeds_retriesAndReturnsSuccess() {
        stubResetReadyForSessionInvalidation();
        when(authService.markAsLoggedOut("alice")).thenReturn(-1, 1);

        PasswordResetService.ResetResult result = service.resetPassword(RESET_TOKEN, NEW_PASSWORD);

        assertEquals(PasswordResetService.ResetStatus.SUCCESS, result.status());
        verify(authService, times(2)).markAsLoggedOut("alice");
        verify(userDao, never()).updatePasswordByUserId(1L, OLD_ENCODED);
        verify(userDao, times(1)).updatePasswordByUserId(eq(1L), anyString());
        verify(mailService).sendPasswordChangedNotice("alice@example.com", "a***e");
    }

    @Test
    void resetPassword_markAsLoggedOutFailsTwice_rollsBackAndReturnsSessionUnavailable() {
        stubResetReadyForSessionInvalidation();
        when(authService.markAsLoggedOut("alice")).thenReturn(-1);
        when(userDao.updatePasswordByUserId(1L, OLD_ENCODED)).thenReturn(1);

        PasswordResetService.ResetResult result = service.resetPassword(RESET_TOKEN, NEW_PASSWORD);

        assertEquals(PasswordResetService.ResetStatus.SESSION_UNAVAILABLE, result.status());
        verify(authService, times(2)).markAsLoggedOut("alice");
        InOrder inOrder = inOrder(userDao);
        inOrder.verify(userDao).updatePasswordByUserId(1L, NEW_ENCODED);
        inOrder.verify(userDao).updatePasswordByUserId(1L, OLD_ENCODED);
        verify(userDao, times(1)).updatePasswordByUserId(1L, OLD_ENCODED);
        verify(mailService, never()).sendPasswordChangedNotice(anyString(), anyString());
        verify(mailService, never()).sendPasswordReset(any(PasswordResetMailService.PasswordResetMailTask.class));
    }

    @Test
    void resetPassword_rollbackFirstAttemptFails_retriesRollbackAndReturnsSessionUnavailable() {
        stubResetReadyForSessionInvalidation();
        when(authService.markAsLoggedOut("alice")).thenReturn(-1);
        when(userDao.updatePasswordByUserId(1L, OLD_ENCODED)).thenReturn(0, 1);

        PasswordResetService.ResetResult result = service.resetPassword(RESET_TOKEN, NEW_PASSWORD);

        assertEquals(PasswordResetService.ResetStatus.SESSION_UNAVAILABLE, result.status());
        verify(authService, times(2)).markAsLoggedOut("alice");
        verify(userDao, times(1)).updatePasswordByUserId(1L, NEW_ENCODED);
        verify(userDao, times(2)).updatePasswordByUserId(1L, OLD_ENCODED);
        verify(userDao, times(3)).updatePasswordByUserId(eq(1L), anyString());
        verify(mailService, never()).sendPasswordChangedNotice(anyString(), anyString());
    }

    @Test
    void resetPassword_markAsLoggedOutThrowsTwice_rollsBackAndReturnsSessionUnavailable() {
        stubResetReadyForSessionInvalidation();
        when(authService.markAsLoggedOut("alice"))
                .thenThrow(new AuthService.SessionStoreUnavailableException("redis down"));
        when(userDao.updatePasswordByUserId(1L, OLD_ENCODED)).thenReturn(1);

        PasswordResetService.ResetResult result = service.resetPassword(RESET_TOKEN, NEW_PASSWORD);

        assertEquals(PasswordResetService.ResetStatus.SESSION_UNAVAILABLE, result.status());
        verify(authService, times(2)).markAsLoggedOut("alice");
        verify(userDao).updatePasswordByUserId(1L, OLD_ENCODED);
        verify(mailService, never()).sendPasswordChangedNotice(anyString(), anyString());
    }

    @Test
    void resetPassword_consumeScriptThrows_returnsServiceUnavailableWithoutPasswordUpdate() {
        when(authService.isPasswordStrong(NEW_PASSWORD)).thenReturn(true);
        when(stringRedisTemplate.execute(ArgumentMatchers.<RedisScript<String>>any(),
                eq(List.of("password_reset:" + RESET_DIGEST))))
                .thenThrow(new RuntimeException("redis error"));

        PasswordResetService.ResetResult result = service.resetPassword(RESET_TOKEN, NEW_PASSWORD);

        assertEquals(PasswordResetService.ResetStatus.SERVICE_UNAVAILABLE, result.status());
        verifyNoInteractions(userDao, passwordEncoder, mailService);
        verify(authService, never()).getUserById(any());
        verify(authService, never()).markAsLoggedOut(anyString());
        verify(stringRedisTemplate, never()).delete(anyString());
    }

    @Test
    void resetPassword_updateAffectsNoRows_returnsFailedWithoutSessionInvalidation() {
        when(authService.isPasswordStrong(NEW_PASSWORD)).thenReturn(true);
        when(stringRedisTemplate.execute(ArgumentMatchers.<RedisScript<String>>any(), eq(List.of("password_reset:" + RESET_DIGEST)))).thenReturn("1");
        when(authService.getUserById(1L)).thenReturn(alice());
        when(passwordEncoder.encode(NEW_PASSWORD)).thenReturn(NEW_ENCODED);
        when(userDao.updatePasswordByUserId(1L, NEW_ENCODED)).thenReturn(0);

        PasswordResetService.ResetResult result = service.resetPassword(RESET_TOKEN, NEW_PASSWORD);

        assertEquals(PasswordResetService.ResetStatus.FAILED, result.status());
        verify(authService, never()).markAsLoggedOut(anyString());
        verify(stringRedisTemplate, never()).delete(anyString());
        verify(mailService, never()).sendPasswordChangedNotice(anyString(), anyString());
        verify(mailService, never()).sendPasswordReset(any(PasswordResetMailService.PasswordResetMailTask.class));
    }

    @Test
    void resetPassword_invalidToken_returnsInvalidTokenWithoutUpdate() {
        when(authService.isPasswordStrong(NEW_PASSWORD)).thenReturn(true);
        when(stringRedisTemplate.execute(ArgumentMatchers.<RedisScript<String>>any(), eq(List.of("password_reset:" + RESET_DIGEST)))).thenReturn(null);

        PasswordResetService.ResetResult result = service.resetPassword(RESET_TOKEN, NEW_PASSWORD);

        assertEquals(PasswordResetService.ResetStatus.INVALID_TOKEN, result.status());
        verifyNoInteractions(userDao, passwordEncoder, mailService);
        verify(authService, never()).getUserById(any());
        verify(authService, never()).markAsLoggedOut(anyString());
        verify(stringRedisTemplate, never()).delete(anyString());
    }

    @Test
    void resetPassword_markAsLoggedOutReturnsZero_treatedAsSuccess() {
        stubResetReadyForSessionInvalidation();
        when(authService.markAsLoggedOut("alice")).thenReturn(0);

        PasswordResetService.ResetResult result = service.resetPassword(RESET_TOKEN, NEW_PASSWORD);

        assertEquals(PasswordResetService.ResetStatus.SUCCESS, result.status());
        verify(authService, times(1)).markAsLoggedOut("alice");
        verify(userDao, never()).updatePasswordByUserId(1L, OLD_ENCODED);
        verify(mailService).sendPasswordChangedNotice("alice@example.com", "a***e");
    }

    @Test
    void resetPassword_missingUserRecord_returnsInvalidTokenWithoutUpdate() {
        when(authService.isPasswordStrong(NEW_PASSWORD)).thenReturn(true);
        when(stringRedisTemplate.execute(ArgumentMatchers.<RedisScript<String>>any(), eq(List.of("password_reset:" + RESET_DIGEST)))).thenReturn("1");
        when(authService.getUserById(1L)).thenReturn(null);

        PasswordResetService.ResetResult result = service.resetPassword(RESET_TOKEN, NEW_PASSWORD);

        assertEquals(PasswordResetService.ResetStatus.INVALID_TOKEN, result.status());
        verify(userDao, never()).updatePasswordByUserId(anyLong(), anyString());
        verify(passwordEncoder, never()).encode(anyString());
        verify(authService, never()).markAsLoggedOut(anyString());
        verify(stringRedisTemplate, never()).delete(anyString());
        verifyNoInteractions(mailService);
    }

    @Test
    void resetPassword_incompleteUserRecord_returnsInvalidTokenWithoutUpdate() {
        when(authService.isPasswordStrong(NEW_PASSWORD)).thenReturn(true);
        when(stringRedisTemplate.execute(ArgumentMatchers.<RedisScript<String>>any(), eq(List.of("password_reset:" + RESET_DIGEST)))).thenReturn("1");
        User incomplete = user(1L, "alice", "alice@example.com", "ACTIVE", "");
        when(authService.getUserById(1L)).thenReturn(incomplete);

        PasswordResetService.ResetResult result = service.resetPassword(RESET_TOKEN, NEW_PASSWORD);

        assertEquals(PasswordResetService.ResetStatus.INVALID_TOKEN, result.status());
        verify(userDao, never()).updatePasswordByUserId(anyLong(), anyString());
        verify(passwordEncoder, never()).encode(anyString());
        verify(authService, never()).markAsLoggedOut(anyString());
    }

    @Test
    void resetPassword_nonNumericUserIdValue_returnsInvalidTokenWithoutUpdate() {
        when(authService.isPasswordStrong(NEW_PASSWORD)).thenReturn(true);
        when(stringRedisTemplate.execute(ArgumentMatchers.<RedisScript<String>>any(), eq(List.of("password_reset:" + RESET_DIGEST)))).thenReturn("not-a-number");

        PasswordResetService.ResetResult result = service.resetPassword(RESET_TOKEN, NEW_PASSWORD);

        assertEquals(PasswordResetService.ResetStatus.INVALID_TOKEN, result.status());
        verifyNoInteractions(userDao, passwordEncoder, mailService);
        verify(authService, never()).getUserById(any());
        verify(stringRedisTemplate, never()).delete(anyString());
    }

    // ----- log safety -----

    @Test
    void forgotPassword_logsContainMaskedAccountAndDigestPrefixButNoPlaintextToken() {
        Logger logger = (Logger) LoggerFactory.getLogger(PasswordResetService.class);
        Level previousLevel = logger.getLevel();
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        logger.setLevel(Level.TRACE);
        try {
            User alice = alice();
            when(userDao.getUserByUsername("alice")).thenReturn(List.of(alice));
            stubEligibleDelivery(alice, null);

            service.forgotPassword("alice", CLIENT_IP);

            ArgumentCaptor<PasswordResetMailService.PasswordResetMailTask> captor =
                    ArgumentCaptor.forClass(PasswordResetMailService.PasswordResetMailTask.class);
            verify(mailService).sendPasswordReset(captor.capture());
            String rawToken = captor.getValue().getRawToken();
            String hashPrefix = PasswordResetTokens.sha256Hex(rawToken).substring(0, 8);

            List<String> messages = appender.list.stream()
                    .map(ILoggingEvent::getFormattedMessage).toList();
            assertFalse(messages.isEmpty());
            assertTrue(messages.stream().noneMatch(message -> message.contains(rawToken)));
            assertTrue(messages.stream().noneMatch(message -> message.contains("token=")));
            assertTrue(messages.stream().anyMatch(message -> message.contains("a***e")
                    && message.contains(hashPrefix) && message.contains("status=SCHEDULED")));
        } finally {
            logger.detachAppender(appender);
            logger.setLevel(previousLevel);
        }
    }

    @Test
    void resetPassword_logsContainMaskedAccountAndDigestPrefixButNoPlaintextToken() {
        Logger logger = (Logger) LoggerFactory.getLogger(PasswordResetService.class);
        Level previousLevel = logger.getLevel();
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        logger.setLevel(Level.TRACE);
        try {
            stubResetReadyForSessionInvalidation();
            when(authService.markAsLoggedOut("alice")).thenReturn(1);

            PasswordResetService.ResetResult result = service.resetPassword(RESET_TOKEN, NEW_PASSWORD);
            assertEquals(PasswordResetService.ResetStatus.SUCCESS, result.status());

            List<String> messages = appender.list.stream()
                    .map(ILoggingEvent::getFormattedMessage).toList();
            String hashPrefix = RESET_DIGEST.substring(0, 8);
            assertFalse(messages.isEmpty());
            assertTrue(messages.stream().noneMatch(message -> message.contains(RESET_TOKEN)));
            assertTrue(messages.stream().noneMatch(message -> message.contains("token=")));
            assertTrue(messages.stream().anyMatch(message -> message.contains("a***e")
                    && message.contains(hashPrefix) && message.contains("status=SUCCESS")));
            assertTrue(messages.stream().anyMatch(message -> message.contains("status=SCHEDULED")
                    && message.contains("a***@example.com")));
        } finally {
            logger.detachAppender(appender);
            logger.setLevel(previousLevel);
        }
    }

    // ----- helpers -----

    private void assertIneligible(String input, String expectedMaskedAccount) {
        PasswordResetService.ForgotResult result = service.forgotPassword(input, CLIENT_IP);

        assertEquals(PasswordResetService.ForgotStatus.OK, result.status());
        assertEquals(0L, result.retryAfterSeconds());
        assertEquals(60, result.cooldownSeconds());

        ArgumentCaptor<PasswordResetMailService.PasswordResetMailTask> captor =
                ArgumentCaptor.forClass(PasswordResetMailService.PasswordResetMailTask.class);
        verify(mailService).sendPasswordReset(captor.capture());
        PasswordResetMailService.PasswordResetMailTask task = captor.getValue();
        assertFalse(task.isShouldSend());
        assertNull(task.getRawToken());
        assertNull(task.getToEmail());
        assertEquals(expectedMaskedAccount, task.getMaskedAccount());
        assertEquals("n/a", task.getHashPrefix());

        verify(valueOperations, never()).get(startsWith("password_reset_daily:"));
        verify(valueOperations, never()).setIfAbsent(
                startsWith("password_reset_cooldown:"), anyString(), anyLong(), any(TimeUnit.class));
        verify(valueOperations, never()).increment(anyString());
        verify(valueOperations, never()).set(
                startsWith("password_reset:"), anyString(), anyLong(), any(TimeUnit.class));
        verify(stringRedisTemplate, never()).delete(startsWith("password_reset:"));

        ArgumentCaptor<RedisScript<Long>> reserveScriptCaptor = ArgumentCaptor.forClass(RedisScript.class);
        verify(stringRedisTemplate).execute(reserveScriptCaptor.capture(),
                eq(List.of("password_reset_dummy:cooldown", "password_reset_dummy:daily")),
                eq("60"), eq("5"), eq("60"));
        assertEquals(EXPECTED_RESERVE_SCRIPT, reserveScriptCaptor.getValue().getScriptAsString());
        verify(valueOperations).get("password_reset_dummy:pointer");
        verify(stringRedisTemplate).delete("password_reset_dummy:digest");
        verify(valueOperations).set("password_reset_dummy:digest", "0", 60L, TimeUnit.SECONDS);
        verify(valueOperations).set("password_reset_dummy:pointer", "0", 60L, TimeUnit.SECONDS);
    }

    private void stubEligibleDelivery(User user, String oldDigest) {
        lenient().when(stringRedisTemplate.execute(ArgumentMatchers.<RedisScript<Long>>any(),
                eq(List.of("password_reset_cooldown:" + user.getUserId(), dailyKey(user.getUserId()))),
                eq("60"), eq("5"), eq("86400"))).thenReturn(0L);
        when(valueOperations.get("password_reset_user:" + user.getUserId())).thenReturn(oldDigest);
    }

    private static List<String> captureServiceLogs(Runnable action) {
        Logger logger = (Logger) LoggerFactory.getLogger(PasswordResetService.class);
        Level previousLevel = logger.getLevel();
        ListAppender<ILoggingEvent> appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        logger.setLevel(Level.TRACE);
        try {
            action.run();
            return appender.list.stream().map(ILoggingEvent::getFormattedMessage).toList();
        } finally {
            logger.detachAppender(appender);
            logger.setLevel(previousLevel);
        }
    }

    private void stubResetReadyForSessionInvalidation() {
        when(authService.isPasswordStrong(NEW_PASSWORD)).thenReturn(true);
        when(stringRedisTemplate.execute(ArgumentMatchers.<RedisScript<String>>any(), eq(List.of("password_reset:" + RESET_DIGEST)))).thenReturn("1");
        when(authService.getUserById(1L)).thenReturn(alice());
        when(passwordEncoder.encode(NEW_PASSWORD)).thenReturn(NEW_ENCODED);
        when(userDao.updatePasswordByUserId(1L, NEW_ENCODED)).thenReturn(1);
    }

    private static String dailyKey(long userId) {
        return "password_reset_daily:" + userId + ":"
                + LocalDate.now(ZoneOffset.UTC).format(DateTimeFormatter.BASIC_ISO_DATE);
    }

    private static User alice() {
        return user(1L, "alice", "alice@example.com", "ACTIVE", OLD_ENCODED);
    }

    private static User user(long userId, String username, String email, String status, String password) {
        User user = new User();
        user.setUserId(userId);
        user.setUsername(username);
        user.setEmail(email);
        user.setStatus(status);
        user.setPassword(password);
        return user;
    }
}
