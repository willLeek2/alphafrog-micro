package world.willfrog.alphafrogmicro.frontend.service;

import io.jsonwebtoken.Claims;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.data.redis.core.DefaultTypedTuple;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.test.util.ReflectionTestUtils;
import world.willfrog.alphafrogmicro.common.dao.user.UserDao;
import world.willfrog.alphafrogmicro.common.dao.user.UserInviteCodeDao;
import world.willfrog.alphafrogmicro.common.pojo.user.User;
import world.willfrog.alphafrogmicro.frontend.config.JwtConfig;
import world.willfrog.alphafrogmicro.frontend.model.AuthErrorCodes;
import world.willfrog.alphafrogmicro.frontend.service.debug.AuthObservabilityManager;

import javax.crypto.SecretKey;
import java.nio.charset.StandardCharsets;
import java.util.Date;
import java.util.concurrent.TimeUnit;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class AuthServiceSessionTest {

    private static final String TEST_SECRET = "01234567890123456789012345678901";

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

    private AuthService authService;
    private SecretKey secretKey;
    private ValueOperations<String, Object> valueOps;
    private ZSetOperations<String, Object> zsetOps;

    @BeforeEach
    void setUp() {
        secretKey = Keys.hmacShaKeyFor(TEST_SECRET.getBytes(StandardCharsets.UTF_8));
        authService = new AuthService(jwtConfig, secretKey, userDao, userInviteCodeDao,
                redisTemplate, passwordEncoder, authObservabilityManager);
        @SuppressWarnings("unchecked")
        ValueOperations<String, Object> values = mock(ValueOperations.class);
        @SuppressWarnings("unchecked")
        ZSetOperations<String, Object> zset = mock(ZSetOperations.class);
        valueOps = values;
        zsetOps = zset;
        org.mockito.Mockito.lenient().when(redisTemplate.opsForValue()).thenReturn(valueOps);
        org.mockito.Mockito.lenient().when(redisTemplate.opsForZSet()).thenReturn(zsetOps);
        org.mockito.Mockito.lenient().when(jwtConfig.getExpiration()).thenReturn(3600_000L);
        org.mockito.Mockito.lenient().when(valueOps.increment(anyString())).thenReturn(1L);
    }

    @Test
    void replaceLoginBumpsVersionSoPreviousTokenStopsWorking() {
        when(valueOps.get("auth:tv:alice")).thenReturn(1L);
        when(valueOps.increment("auth:tv:alice")).thenReturn(1L);

        AuthService.IssuedLogin first = authService.issueLoginSession("alice");
        Claims firstClaims = claims(first.token());
        when(valueOps.get("auth:tv:alice")).thenReturn(2L);
        when(valueOps.increment("auth:tv:alice")).thenReturn(2L);

        AuthService.IssuedLogin second = authService.issueLoginSession("alice");
        Claims secondClaims = claims(second.token());

        assertEquals(AuthErrorCodes.POLICY_REPLACE, first.sessionPolicy());
        assertFalse(authService.isAccessTokenAccepted(firstClaims));
        assertTrue(authService.isAccessTokenAccepted(secondClaims));
        verify(redisTemplate, org.mockito.Mockito.times(2)).delete("auth:sids:alice");
    }

    @Test
    void logoutBlacklistsCurrentToken() {
        when(valueOps.get("auth:tv:alice")).thenReturn(0L);
        AuthService.IssuedLogin issued = authService.issueLoginSession("alice");
        Claims loginClaims = claims(issued.token());
        assertTrue(authService.isAccessTokenAccepted(loginClaims));

        AuthService.LogoutOutcome outcome = authService.revokeAccessToken(issued.token(), null);
        assertEquals(AuthService.LogoutOutcome.OK, outcome);
        verify(valueOps).set(eq("auth:jti:bl:" + loginClaims.getId()), eq(true), anyLong(), eq(TimeUnit.MILLISECONDS));
        verify(valueOps).set(eq("auth:sid:bl:" + loginClaims.get(AuthService.CLAIM_SESSION_ID)),
                eq(true), anyLong(), eq(TimeUnit.MILLISECONDS));
    }

    @Test
    void logoutRejectsMismatchedUsername() {
        when(valueOps.get("auth:tv:alice")).thenReturn(0L);
        AuthService.IssuedLogin issued = authService.issueLoginSession("alice");

        org.mockito.Mockito.clearInvocations(valueOps, redisTemplate);
        AuthService.LogoutOutcome outcome = authService.revokeAccessToken(issued.token(), "bob");
        assertEquals(AuthService.LogoutOutcome.FORBIDDEN, outcome);
        org.mockito.Mockito.verify(valueOps, org.mockito.Mockito.never())
                .set(org.mockito.ArgumentMatchers.startsWith("auth:jti:bl:"), eq(true), anyLong(), eq(TimeUnit.MILLISECONDS));
        org.mockito.Mockito.verify(valueOps, org.mockito.Mockito.never()).increment(anyString());
        org.mockito.Mockito.verify(redisTemplate, org.mockito.Mockito.never()).delete("auth:sids:alice");
    }

    @Test
    void expiredButSignedTokenIsIdempotentLogout() {
        String token = Jwts.builder()
                .subject("alice")
                .issuedAt(new Date(System.currentTimeMillis() - 7200_000L))
                .expiration(new Date(System.currentTimeMillis() - 1000L))
                .signWith(secretKey)
                .compact();

        AuthService.LogoutOutcome outcome = authService.revokeAccessToken(token, null);
        assertEquals(AuthService.LogoutOutcome.OK, outcome);
    }

    @Test
    void oldTokenWithoutVersionClaimStillWorksBeforeFirstReplace() {
        String token = Jwts.builder()
                .subject("alice")
                .issuedAt(new Date())
                .expiration(new Date(System.currentTimeMillis() + 3600_000L))
                .signWith(secretKey)
                .compact();
        when(valueOps.get("auth:tv:alice")).thenReturn(null);
        assertTrue(authService.isAccessTokenAccepted(claims(token)));
    }

    @Test
    void allowMultiRejectsSidThatIsNoLongerActive() {
        ReflectionTestUtils.setField(authService, "multiSessionPolicy", AuthErrorCodes.POLICY_ALLOW_MULTI);
        when(valueOps.get("auth:tv:alice")).thenReturn(0L);
        AuthService.IssuedLogin issued = authService.issueLoginSession("alice");
        Claims loginClaims = claims(issued.token());
        when(zsetOps.score(eq("auth:sids:alice"), any())).thenReturn(null);
        assertFalse(authService.isAccessTokenAccepted(loginClaims));
    }

    @Test
    void allowMultiTrimsOldestSessionAndBlacklistsIt() {
        ReflectionTestUtils.setField(authService, "multiSessionPolicy", AuthErrorCodes.POLICY_ALLOW_MULTI);
        ReflectionTestUtils.setField(authService, "maxSessions", 1);
        when(valueOps.get("auth:tv:alice")).thenReturn(0L);
        when(zsetOps.zCard("auth:sids:alice")).thenReturn(2L);
        when(zsetOps.rangeWithScores(eq("auth:sids:alice"), eq(0L), eq(0L)))
                .thenReturn(Set.of(new DefaultTypedTuple<>("old-sid", 1.0)));

        AuthService.IssuedLogin issued = authService.issueLoginSession("alice");

        assertEquals(AuthErrorCodes.POLICY_ALLOW_MULTI, issued.sessionPolicy());
        verify(valueOps).set(eq("auth:sid:bl:old-sid"), eq(true), anyLong(), eq(TimeUnit.MILLISECONDS));
        verify(zsetOps).removeRange("auth:sids:alice", 0, 0);
    }

    @Test
    void allowMultiKeepsEarlierSessionUntilLimitExceeded() {
        ReflectionTestUtils.setField(authService, "multiSessionPolicy", AuthErrorCodes.POLICY_ALLOW_MULTI);
        ReflectionTestUtils.setField(authService, "maxSessions", 3);
        when(valueOps.get("auth:tv:alice")).thenReturn(0L);
        AuthService.IssuedLogin first = authService.issueLoginSession("alice");
        Claims firstClaims = claims(first.token());
        org.mockito.Mockito.doReturn(Double.valueOf(1.0)).when(zsetOps)
                .score("auth:sids:alice", firstClaims.get(AuthService.CLAIM_SESSION_ID));
        assertTrue(authService.isAccessTokenAccepted(firstClaims));
        when(zsetOps.zCard("auth:sids:alice")).thenReturn(2L);
        AuthService.IssuedLogin second = authService.issueLoginSession("alice");
        Claims secondClaims = claims(second.token());
        org.mockito.Mockito.doReturn(Double.valueOf(1.0)).when(zsetOps)
                .score("auth:sids:alice", secondClaims.get(AuthService.CLAIM_SESSION_ID));
        assertTrue(authService.isAccessTokenAccepted(secondClaims));
        verify(zsetOps, org.mockito.Mockito.never()).removeRange(anyString(), anyLong(), anyLong());
    }

    @Test
    void logoutWithoutJtiBumpsVersionSoLegacyTokenStopsWorking() {
        String token = Jwts.builder()
                .subject("alice")
                .issuedAt(new Date())
                .expiration(new Date(System.currentTimeMillis() + 3600_000L))
                .signWith(secretKey)
                .compact();
        when(valueOps.get("auth:tv:alice")).thenReturn(null);
        assertTrue(authService.isAccessTokenAccepted(claims(token)));
        when(valueOps.increment("auth:tv:alice")).thenReturn(1L);

        AuthService.LogoutOutcome outcome = authService.revokeAccessToken(token, null);

        assertEquals(AuthService.LogoutOutcome.OK, outcome);
        verify(valueOps).increment("auth:tv:alice");
        verify(redisTemplate).delete("auth:sids:alice");
        when(valueOps.get("auth:tv:alice")).thenReturn(1L);
        assertFalse(authService.isAccessTokenAccepted(claims(token)));
    }

    @Test
    void redisWriteFailureOnLoginThrowsSessionStoreUnavailable() {
        when(valueOps.increment("auth:tv:alice")).thenThrow(new RuntimeException("redis down"));
        assertThrows(AuthService.SessionStoreUnavailableException.class,
                () -> authService.issueLoginSession("alice"));
    }

    @Test
    void redisClearFailureOnReplaceLoginThrowsSessionStoreUnavailable() {
        when(valueOps.increment("auth:tv:alice")).thenReturn(1L);
        when(redisTemplate.delete("auth:sids:alice")).thenThrow(new RuntimeException("redis down"));
        assertThrows(AuthService.SessionStoreUnavailableException.class,
                () -> authService.issueLoginSession("alice"));
    }

    @Test
    void redisWriteFailureOnLogoutReturnsServiceUnavailable() {
        when(valueOps.get("auth:tv:alice")).thenReturn(0L);
        AuthService.IssuedLogin issued = authService.issueLoginSession("alice");
        org.mockito.Mockito.doThrow(new RuntimeException("redis down")).when(valueOps)
                .set(org.mockito.ArgumentMatchers.startsWith("auth:jti:bl:"), eq(true), anyLong(), eq(TimeUnit.MILLISECONDS));

        AuthService.LogoutOutcome outcome = authService.revokeAccessToken(issued.token(), null);
        assertEquals(AuthService.LogoutOutcome.SERVICE_UNAVAILABLE, outcome);
    }

    @Test
    void duplicateConstraintPrefersColumnKeyOverValueText() {
        DataIntegrityViolationException emailmaster = new DataIntegrityViolationException(
                "duplicate",
                new RuntimeException("Key (username)=(emailmaster) already exists."));
        DataIntegrityViolationException emailKey = new DataIntegrityViolationException(
                "duplicate",
                new RuntimeException("duplicate key value violates unique constraint \"alphafrog_user_email_key\""));
        assertEquals(Integer.valueOf(AuthService.RESULT_USERNAME_EXISTS),
                ReflectionTestUtils.invokeMethod(authService, "mapDuplicateConstraint", emailmaster));
        assertEquals(Integer.valueOf(AuthService.RESULT_EMAIL_EXISTS),
                ReflectionTestUtils.invokeMethod(authService, "mapDuplicateConstraint", emailKey));
    }

    @Test
    void emptyStatusIsNotActive() {
        User empty = new User();
        empty.setStatus("");
        assertFalse(authService.isUserActive(empty));
        User missing = new User();
        missing.setStatus(null);
        assertFalse(authService.isUserActive(missing));
        User active = new User();
        active.setStatus("ACTIVE");
        assertTrue(authService.isUserActive(active));
    }

    private Claims claims(String token) {
        return Jwts.parser().verifyWith(secretKey).build().parseSignedClaims(token).getPayload();
    }
}
