package world.willfrog.alphafrogmicro.frontend.controller;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import world.willfrog.alphafrogmicro.common.pojo.user.User;
import world.willfrog.alphafrogmicro.frontend.config.JwtConfig;
import world.willfrog.alphafrogmicro.frontend.config.SecurityProperties;
import world.willfrog.alphafrogmicro.frontend.model.AuthApiResponse;
import world.willfrog.alphafrogmicro.frontend.model.AuthErrorCodes;
import world.willfrog.alphafrogmicro.frontend.service.AuthService;
import world.willfrog.alphafrogmicro.frontend.service.ClientIpResolver;
import world.willfrog.alphafrogmicro.frontend.service.LoginAttemptService;
import world.willfrog.alphafrogmicro.frontend.service.PasswordResetService;
import world.willfrog.alphafrogmicro.frontend.service.RateLimitingService;
import world.willfrog.alphafrogmicro.frontend.util.AuthCookieHelper;

import java.nio.charset.StandardCharsets;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@ExtendWith(MockitoExtension.class)
class AuthControllerAuthApiTest {

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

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
    @Mock
    private PasswordResetService passwordResetService;
    @Mock
    private ClientIpResolver clientIpResolver;

    private AuthController controller;

    @BeforeEach
    void setUp() {
        SecurityProperties securityProperties = new SecurityProperties();
        controller = new AuthController(authService, rateLimitingService, loginAttemptService,
                authCookieHelper, jwtConfig, securityProperties,
                mock(world.willfrog.agent.platform.capability.UserCapabilityResolver.class),
                passwordResetService, clientIpResolver);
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
        verify(authService, never()).markAsLoggedOut(any());
        verify(authCookieHelper, never()).clearCookie(any());
    }

    @Test
    void wrongPasswordReturnsRemainingAttempts() {
        allowAuthRequests();
        when(authService.isUserActive("alice")).thenReturn(true);
        when(loginAttemptService.isBlocked("alice")).thenReturn(false);
        when(authService.validateCredentials("alice", "bad")).thenReturn(false);
        when(loginAttemptService.getRemainingAttempts("alice")).thenReturn(3);

        ResponseEntity<AuthApiResponse> response = controller.login(
                Map.of("username", "alice", "password", "bad"),
                new MockHttpServletResponse());

        assertEquals(400, response.getStatusCode().value());
        assertEquals(AuthErrorCodes.INVALID_CREDENTIALS, response.getBody().getErrorCode());
        assertEquals(3, response.getBody().getData().get("remainingAttempts"));
        verify(loginAttemptService).loginFailed("alice");
    }

    @Test
    void fifthWrongPasswordLocksAccount() {
        allowAuthRequests();
        when(authService.isUserActive("alice")).thenReturn(true);
        when(loginAttemptService.isBlocked("alice")).thenReturn(false, true);
        when(authService.validateCredentials("alice", "bad")).thenReturn(false);
        when(loginAttemptService.getLockRemainingSeconds("alice")).thenReturn(600L);

        ResponseEntity<AuthApiResponse> response = controller.login(
                Map.of("username", "alice", "password", "bad"),
                new MockHttpServletResponse());

        assertEquals(429, response.getStatusCode().value());
        assertEquals(AuthErrorCodes.ACCOUNT_LOCKED, response.getBody().getErrorCode());
        assertEquals(0, response.getBody().getData().get("remainingAttempts"));
        assertEquals(600L, response.getBody().getData().get("lockRemainingSeconds"));
        verify(loginAttemptService).loginFailed("alice");
    }

    @Test
    void registerEmailConflictUsesIndependentErrorCode() {
        allowAuthRequests();
        when(authService.register("alice", "Password123", "a@b.com", "AF-1"))
                .thenReturn(AuthService.RESULT_EMAIL_EXISTS);

        ResponseEntity<AuthApiResponse> response = controller.register(Map.of(
                "username", "alice",
                "password", "Password123",
                "email", "a@b.com",
                "inviteCode", "AF-1"));

        assertEquals(409, response.getStatusCode().value());
        assertEquals(AuthErrorCodes.EMAIL_EXISTS, response.getBody().getErrorCode());
        assertEquals("email", response.getBody().getData().get("field"));
    }

    @Test
    void registerInviteErrorsUseIndependentCodes() {
        allowAuthRequests();
        when(authService.register("alice", "Password123", "a@b.com", "AF-1"))
                .thenReturn(AuthService.RESULT_INVALID_INVITE_CODE)
                .thenReturn(AuthService.RESULT_INVITE_USED)
                .thenReturn(AuthService.RESULT_INVITE_EXPIRED);

        Map<String, Object> body = Map.of(
                "username", "alice",
                "password", "Password123",
                "email", "a@b.com",
                "inviteCode", "AF-1");
        assertEquals(AuthErrorCodes.INVITE_CODE_INVALID, controller.register(body).getBody().getErrorCode());
        assertEquals(AuthErrorCodes.INVITE_CODE_USED, controller.register(body).getBody().getErrorCode());
        assertEquals(AuthErrorCodes.INVITE_CODE_EXPIRED, controller.register(body).getBody().getErrorCode());
    }

    @Test
    void registerWeakPasswordUsesDedicatedErrorCode() {
        allowAuthRequests();
        when(authService.register("alice", "weak", "a@b.com", "AF-1"))
                .thenReturn(AuthService.RESULT_WEAK_PASSWORD);

        ResponseEntity<AuthApiResponse> response = controller.register(Map.of(
                "username", "alice",
                "password", "weak",
                "email", "a@b.com",
                "inviteCode", "AF-1"));

        assertEquals(400, response.getStatusCode().value());
        assertEquals(AuthErrorCodes.WEAK_PASSWORD, response.getBody().getErrorCode());
    }

    @Test
    void registerUnknownFailureUsesRegisterFailedCode() {
        allowAuthRequests();
        when(authService.register("alice", "Password123", "a@b.com", "AF-1"))
                .thenReturn(AuthService.RESULT_ERROR);

        ResponseEntity<AuthApiResponse> response = controller.register(Map.of(
                "username", "alice",
                "password", "Password123",
                "email", "a@b.com",
                "inviteCode", "AF-1"));

        assertEquals(500, response.getStatusCode().value());
        assertEquals(AuthErrorCodes.REGISTER_FAILED, response.getBody().getErrorCode());
    }

    @Test
    void registerDuplicateUserWithoutFieldUsesConflict() {
        allowAuthRequests();
        when(authService.register("alice", "Password123", "a@b.com", "AF-1"))
                .thenReturn(AuthService.RESULT_DUPLICATED_USER);

        ResponseEntity<AuthApiResponse> response = controller.register(Map.of(
                "username", "alice",
                "password", "Password123",
                "email", "a@b.com",
                "inviteCode", "AF-1"));

        assertEquals(409, response.getStatusCode().value());
        assertEquals(AuthErrorCodes.ACCOUNT_EXISTS, response.getBody().getErrorCode());
        assertNull(response.getBody().getData());
    }

    @Test
    void registerRejectsEmailLongerThan255() {
        allowAuthRequests();
        String local = "a".repeat(64);
        String domain = "b".repeat(190);
        String email = local + "@" + domain + ".com";

        ResponseEntity<AuthApiResponse> response = controller.register(Map.of(
                "username", "alice",
                "password", "Password123",
                "email", email,
                "inviteCode", "AF-1"));

        assertEquals(400, response.getStatusCode().value());
        assertEquals(AuthErrorCodes.INVALID_PARAMS, response.getBody().getErrorCode());
        assertEquals("email", response.getBody().getData().get("field"));
        verify(authService, never()).register(any(), any(), any(), any());
    }

    @Test
    void cookieLogoutUsesOriginCheckAndClearsCookie() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        when(jwtConfig.getHeader()).thenReturn("Authorization");
        when(authCookieHelper.readCookie(request)).thenReturn("cookie-token");
        when(authCookieHelper.validateOrigin(request)).thenReturn(true);
        when(authService.revokeAccessToken("cookie-token", null)).thenReturn(AuthService.LogoutOutcome.OK);

        ResponseEntity<AuthApiResponse> response = controller.logout(null, request, new MockHttpServletResponse());

        assertEquals(200, response.getStatusCode().value());
        assertEquals(Boolean.TRUE, response.getBody().getData().get("loggedOut"));
        verify(authService).revokeAccessToken("cookie-token", null);
        verify(authCookieHelper).validateOrigin(request);
        verify(authCookieHelper).clearCookie(any());
    }

    @Test
    void cookieLogoutRejectedByOriginDoesNotClearCookie() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        when(jwtConfig.getHeader()).thenReturn("Authorization");
        when(authCookieHelper.readCookie(request)).thenReturn("cookie-token");
        when(authCookieHelper.validateOrigin(request)).thenReturn(false);

        ResponseEntity<AuthApiResponse> response = controller.logout(null, request, new MockHttpServletResponse());

        assertEquals(401, response.getStatusCode().value());
        verify(authService, never()).revokeAccessToken(any(), any());
        verify(authCookieHelper, never()).clearCookie(any());
    }

    @Test
    void loginSessionStoreFailureReturnsServiceUnavailable() {
        allowAuthRequests();
        when(authService.isUserActive("alice")).thenReturn(true);
        when(loginAttemptService.isBlocked("alice")).thenReturn(false);
        when(authService.validateCredentials("alice", "Password123")).thenReturn(true);
        when(authService.issueLoginSession("alice"))
                .thenThrow(new AuthService.SessionStoreUnavailableException("redis down"));

        ResponseEntity<AuthApiResponse> response = controller.login(
                Map.of("username", "alice", "password", "Password123"),
                new MockHttpServletResponse());

        assertEquals(503, response.getStatusCode().value());
        assertEquals(AuthErrorCodes.SERVICE_UNAVAILABLE, response.getBody().getErrorCode());
    }

    @Test
    void logoutStoreFailureClearsCookieAndReportsNotLoggedOut() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        when(jwtConfig.getHeader()).thenReturn("Authorization");
        when(jwtConfig.getTokenPrefix()).thenReturn("Bearer");
        request.addHeader("Authorization", "Bearer jwt-token");
        when(authService.revokeAccessToken("jwt-token", null))
                .thenReturn(AuthService.LogoutOutcome.SERVICE_UNAVAILABLE);

        ResponseEntity<AuthApiResponse> response = controller.logout(null, request, new MockHttpServletResponse());

        assertEquals(503, response.getStatusCode().value());
        assertEquals(AuthErrorCodes.SERVICE_UNAVAILABLE, response.getBody().getErrorCode());
        assertEquals(Boolean.FALSE, response.getBody().getData().get("loggedOut"));
        verify(authCookieHelper).clearCookie(any());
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

    @Test
    void unreadableRequestBodyReturnsInvalidParamsJson() {
        ResponseEntity<AuthApiResponse> response =
                controller.handleUnreadableRequestBody(new HttpMessageNotReadableException("bad"));

        assertEquals(400, response.getStatusCode().value());
        assertEquals(400, response.getBody().getCode());
        assertEquals(AuthErrorCodes.INVALID_PARAMS, response.getBody().getErrorCode());
        assertEquals("请求参数格式不正确", response.getBody().getMessage());
        assertNull(response.getBody().getData());
        assertNull(response.getBody().getToken());
    }

    @Test
    void malformedLoginJsonIsHandledThroughMvcAsInvalidParamsJson() throws Exception {
        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(controller).build();

        MvcResult result = mockMvc.perform(post("/auth/login")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{not-json"))
                .andExpect(status().isBadRequest())
                .andReturn();

        JsonNode body = OBJECT_MAPPER.readTree(
                result.getResponse().getContentAsString(StandardCharsets.UTF_8));
        assertEquals(400, body.path("code").asInt());
        assertEquals(AuthErrorCodes.INVALID_PARAMS, body.path("errorCode").asText());
        assertEquals("请求参数格式不正确", body.path("message").asText());
        assertFalse(body.has("data"));
        assertFalse(body.has("token"));
        verify(rateLimitingService, never()).tryAcquire(any());
    }
}
