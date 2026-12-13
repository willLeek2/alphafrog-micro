package world.willfrog.alphafrogmicro.frontend.controller;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import world.willfrog.alphafrogmicro.common.pojo.user.User;
import world.willfrog.alphafrogmicro.frontend.config.JwtConfig;
import world.willfrog.alphafrogmicro.frontend.config.SecurityProperties;
import world.willfrog.alphafrogmicro.frontend.model.AuthApiResponse;
import world.willfrog.alphafrogmicro.frontend.model.AuthErrorCodes;
import world.willfrog.alphafrogmicro.frontend.service.AuthService;
import world.willfrog.alphafrogmicro.frontend.service.LoginAttemptService;
import world.willfrog.alphafrogmicro.frontend.service.RateLimitingService;
import world.willfrog.alphafrogmicro.frontend.util.AuthCookieHelper;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class AuthControllerAuthApiTest {

    @Mock
    private AuthService authService;
    @Mock
    private RateLimitingService rateLimitingService;
    @Mock
    private LoginAttemptService loginAttemptService;
    @Mock
    private AuthCookieHelper authCookieHelper;
    @Mock
    private JwtConfig jwtConfig;

    private AuthController controller;

    @BeforeEach
    void setUp() {
        SecurityProperties securityProperties = new SecurityProperties();
        controller = new AuthController(authService, rateLimitingService, loginAttemptService,
                authCookieHelper, jwtConfig, securityProperties);
    }

    private void allowAuthRequests() {
        when(rateLimitingService.tryAcquire("auth")).thenReturn(true);
    }

    @Test
    void loginReturnsStructuredJsonAndOuterToken() {
        allowAuthRequests();
        when(authService.isUserActive("alice")).thenReturn(true);
        when(loginAttemptService.isBlocked("alice")).thenReturn(false);
        when(authService.validateCredentials("alice", "Password123")).thenReturn(true);
        when(authService.issueLoginSession("alice"))
                .thenReturn(new AuthService.IssuedLogin("jwt-token", 86400L, AuthErrorCodes.POLICY_REPLACE));

        ResponseEntity<AuthApiResponse> response = controller.login(
                Map.of("username", "alice", "password", "Password123"),
                new MockHttpServletResponse());

        assertEquals(200, response.getStatusCode().value());
        assertEquals(200, response.getBody().getCode());
        assertEquals("登录成功", response.getBody().getMessage());
        assertEquals("jwt-token", response.getBody().getToken());
        assertEquals("jwt-token", response.getBody().getData().get("token"));
        assertEquals(86400L, response.getBody().getData().get("expiresInSeconds"));
        verify(authCookieHelper).setCookie(any(), eq("jwt-token"));
    }

    @Test
    void loginDoesNotRejectAlreadyOnlineAccount() {
        allowAuthRequests();
        when(authService.isUserActive("alice")).thenReturn(true);
        when(loginAttemptService.isBlocked("alice")).thenReturn(false);
        when(authService.validateCredentials("alice", "Password123")).thenReturn(true);
        when(authService.issueLoginSession("alice"))
                .thenReturn(new AuthService.IssuedLogin("new-token", 86400L, AuthErrorCodes.POLICY_REPLACE));

        ResponseEntity<AuthApiResponse> response = controller.login(
                Map.of("username", "alice", "password", "Password123"),
                new MockHttpServletResponse());

        assertEquals(200, response.getStatusCode().value());
        assertEquals("new-token", response.getBody().getToken());
    }

    @Test
    void registerUsernameConflictUsesIndependentErrorCode() {
        allowAuthRequests();
        when(authService.register("alice", "Password123", "a@b.com", "AF-1"))
                .thenReturn(AuthService.RESULT_USERNAME_EXISTS);

        ResponseEntity<AuthApiResponse> response = controller.register(Map.of(
                "username", "alice",
                "password", "Password123",
                "email", "a@b.com",
                "inviteCode", "AF-1"));

        assertEquals(409, response.getStatusCode().value());
        assertEquals(AuthErrorCodes.USERNAME_EXISTS, response.getBody().getErrorCode());
        assertEquals("username", response.getBody().getData().get("field"));
    }

    @Test
    void emptyLogoutUsesRequestToken() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        when(jwtConfig.getHeader()).thenReturn("Authorization");
        when(jwtConfig.getTokenPrefix()).thenReturn("Bearer");
        request.addHeader("Authorization", "Bearer jwt-token");
        when(authService.revokeAccessToken("jwt-token", null)).thenReturn(AuthService.LogoutOutcome.OK);

        ResponseEntity<AuthApiResponse> response = controller.logout(null, request, new MockHttpServletResponse());

        assertEquals(200, response.getStatusCode().value());
        assertEquals(Boolean.TRUE, response.getBody().getData().get("loggedOut"));
        verify(authCookieHelper).clearCookie(any());
    }

    @Test
    void logoutMismatchedUsernameIsForbidden() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        when(jwtConfig.getHeader()).thenReturn("Authorization");
        when(jwtConfig.getTokenPrefix()).thenReturn("Bearer");
        request.addHeader("Authorization", "Bearer jwt-token");
        when(authService.revokeAccessToken("jwt-token", "bob")).thenReturn(AuthService.LogoutOutcome.FORBIDDEN);

        ResponseEntity<AuthApiResponse> response = controller.logout(
                Map.of("username", "bob"), request, new MockHttpServletResponse());

        assertEquals(403, response.getStatusCode().value());
        assertEquals(AuthErrorCodes.FORBIDDEN, response.getBody().getErrorCode());
    }

    @Test
    void lockedLoginReturnsRemainingSeconds() {
        allowAuthRequests();
        when(authService.isUserActive("alice")).thenReturn(true);
        when(loginAttemptService.isBlocked("alice")).thenReturn(true);
        when(loginAttemptService.getLockRemainingSeconds("alice")).thenReturn(542L);

        ResponseEntity<AuthApiResponse> response = controller.login(
                Map.of("username", "alice", "password", "bad"),
                new MockHttpServletResponse());

        assertEquals(429, response.getStatusCode().value());
        assertEquals(AuthErrorCodes.ACCOUNT_LOCKED, response.getBody().getErrorCode());
        assertEquals(542L, response.getBody().getData().get("lockRemainingSeconds"));
        assertNull(response.getBody().getToken());
        assertNotNull(response.getBody().getMessage());
    }
}
