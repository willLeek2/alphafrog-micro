package world.willfrog.alphafrogmicro.frontend.session;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.verify;

import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import java.nio.charset.StandardCharsets;
import java.util.Date;
import javax.crypto.SecretKey;
import org.apache.dubbo.config.annotation.DubboService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.data.redis.core.RedisTemplate;
import org.springframework.security.crypto.password.PasswordEncoder;
import world.willfrog.alphafrogmicro.common.dao.user.UserDao;
import world.willfrog.alphafrogmicro.common.dao.user.UserInviteCodeDao;
import world.willfrog.alphafrogmicro.common.pojo.user.User;
import world.willfrog.alphafrogmicro.frontend.config.JwtConfig;
import world.willfrog.alphafrogmicro.frontend.idl.ValidateUserSessionRequest;
import world.willfrog.alphafrogmicro.frontend.idl.ValidateUserSessionResponse;
import world.willfrog.alphafrogmicro.frontend.service.AuthService;
import world.willfrog.alphafrogmicro.frontend.service.debug.AuthObservabilityManager;

@ExtendWith(MockitoExtension.class)
class FrontendSessionDubboServiceTest {

    private static final String TEST_SECRET = "01234567890123456789012345678901";

    @Mock
    private JwtConfig jwtConfig;
    @Mock
    private UserDao userDao;
    @Mock
    private UserInviteCodeDao userInviteCodeDao;
    @Mock
    private RedisTemplate<String, Object> redisTemplate;
    @Mock
    private PasswordEncoder passwordEncoder;
    @Mock
    private AuthObservabilityManager authObservabilityManager;

    private SecretKey secretKey;
    private AuthService authService;
    private FrontendSessionDubboService service;

    @BeforeEach
    void setUp() {
        secretKey = Keys.hmacShaKeyFor(TEST_SECRET.getBytes(StandardCharsets.UTF_8));
        authService = spy(new AuthService(
                jwtConfig, secretKey, userDao, userInviteCodeDao, redisTemplate,
                passwordEncoder, authObservabilityManager));
        service = new FrontendSessionDubboService(authService);
    }

    @Test
    void exposesTheWebsiteSessionServiceOnTriple() {
        DubboService annotation = FrontendSessionDubboService.class.getAnnotation(DubboService.class);
        assertEquals("frontend", annotation.group());
        assertArrayEquals(new String[] {"tri"}, annotation.protocol());
        assertEquals("", annotation.tag());
    }

    @Test
    void emptyTokenIsRejected() {
        ValidateUserSessionResponse response = service.validateUserSession(request(""));

        assertRejected(response, "登录凭证为空");
        verify(authService, never()).isAccessTokenAccepted(org.mockito.ArgumentMatchers.any(AuthService.ParsedAccess.class));
    }

    @Test
    void badSignatureIsRejected() {
        SecretKey other = Keys.hmacShaKeyFor("abcdefghijklmnopqrstuvwxyz012345".getBytes(StandardCharsets.UTF_8));
        String token = Jwts.builder().subject("alice").signWith(other).compact();

        ValidateUserSessionResponse response = service.validateUserSession(request(token));

        assertRejected(response, "登录凭证无效或已过期");
        verify(authService, never()).isAccessTokenAccepted(org.mockito.ArgumentMatchers.any(AuthService.ParsedAccess.class));
    }

    @Test
    void expiredTokenIsRejected() {
        String token = Jwts.builder()
                .subject("alice")
                .expiration(new Date(System.currentTimeMillis() - 60_000L))
                .signWith(secretKey)
                .compact();

        ValidateUserSessionResponse response = service.validateUserSession(request(token));

        assertRejected(response, "登录凭证无效或已过期");
        verify(authService, never()).isAccessTokenAccepted(org.mockito.ArgumentMatchers.any(AuthService.ParsedAccess.class));
    }

    @Test
    void signedOutUserIsRejectedBeforeAccountStatus() {
        doReturn(false).when(authService).isAccessTokenAccepted(org.mockito.ArgumentMatchers.any(AuthService.ParsedAccess.class));

        ValidateUserSessionResponse response = service.validateUserSession(request(sign("alice")));

        assertRejected(response, "登录已结束");
        verify(authService, never()).isUserActive(org.mockito.ArgumentMatchers.any(User.class));
        verify(authService, never()).getUserByUsername(org.mockito.ArgumentMatchers.any());
    }

    @Test
    void disabledAccountIsRejected() {
        doReturn(true).when(authService).isAccessTokenAccepted(org.mockito.ArgumentMatchers.any(AuthService.ParsedAccess.class));
        doReturn(user(42L, "DISABLED")).when(authService).getUserByUsername("alice");

        ValidateUserSessionResponse response = service.validateUserSession(request(sign("alice")));

        assertRejected(response, "账号已停用");
    }

    @Test
    void missingUserAfterAValidLoginIsRejectedAsDisabled() {
        doReturn(true).when(authService).isAccessTokenAccepted(org.mockito.ArgumentMatchers.any(AuthService.ParsedAccess.class));
        doReturn(null).when(authService).getUserByUsername("alice");

        ValidateUserSessionResponse response = service.validateUserSession(request(sign("alice")));

        assertRejected(response, "账号已停用");
    }

    @Test
    void blankStatusIsStillActive() {
        doReturn(true).when(authService).isAccessTokenAccepted(org.mockito.ArgumentMatchers.any(AuthService.ParsedAccess.class));
        doReturn(user(42L, "   ")).when(authService).getUserByUsername("alice");

        ValidateUserSessionResponse response = service.validateUserSession(request(sign("alice")));

        assertAccepted(response, "42");
    }

    @Test
    void nullStatusIsStillActive() {
        doReturn(true).when(authService).isAccessTokenAccepted(org.mockito.ArgumentMatchers.any(AuthService.ParsedAccess.class));
        doReturn(user(7L, null)).when(authService).getUserByUsername("alice");

        ValidateUserSessionResponse response = service.validateUserSession(request(sign("alice")));

        assertAccepted(response, "7");
    }

    @Test
    void activeAccountReturnsTheDecimalUserId() {
        doReturn(true).when(authService).isAccessTokenAccepted(org.mockito.ArgumentMatchers.any(AuthService.ParsedAccess.class));
        doReturn(user(42L, "active")).when(authService).getUserByUsername("alice");

        ValidateUserSessionResponse response = service.validateUserSession(request(sign("alice")));

        assertAccepted(response, "42");
    }

    private String sign(String username) {
        return Jwts.builder()
                .subject(username)
                .expiration(new Date(System.currentTimeMillis() + 60_000L))
                .signWith(secretKey)
                .compact();
    }

    private static ValidateUserSessionRequest request(String token) {
        return ValidateUserSessionRequest.newBuilder().setSessionToken(token).build();
    }

    private static User user(long userId, String status) {
        User user = new User();
        user.setUserId(userId);
        user.setUsername("alice");
        user.setStatus(status);
        return user;
    }

    private static void assertRejected(ValidateUserSessionResponse response, String message) {
        assertFalse(response.getValid());
        assertEquals("", response.getUserId());
        assertEquals(message, response.getMessage());
    }

    private static void assertAccepted(ValidateUserSessionResponse response, String userId) {
        assertTrue(response.getValid());
        assertEquals(userId, response.getUserId());
        assertEquals("", response.getMessage());
    }
}
