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
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.security.core.Authentication;
import world.willfrog.agent.platform.capability.UserCapabilityResolver;
import world.willfrog.alphafrogmicro.frontend.config.JwtConfig;
import world.willfrog.alphafrogmicro.frontend.config.SecurityProperties;
import world.willfrog.alphafrogmicro.frontend.model.AuthApiResponse;
import world.willfrog.alphafrogmicro.frontend.model.AuthErrorCodes;
import world.willfrog.alphafrogmicro.frontend.service.AuthService;
import world.willfrog.alphafrogmicro.frontend.service.ClientIpResolver;
import world.willfrog.alphafrogmicro.frontend.service.LoginAttemptService;
import world.willfrog.alphafrogmicro.frontend.service.PasswordResetService;
import world.willfrog.alphafrogmicro.frontend.service.PasswordResetService.ForgotResult;
import world.willfrog.alphafrogmicro.frontend.service.PasswordResetService.ForgotStatus;
import world.willfrog.alphafrogmicro.frontend.service.PasswordResetService.ResetResult;
import world.willfrog.alphafrogmicro.frontend.service.PasswordResetService.ResetStatus;
import world.willfrog.alphafrogmicro.frontend.service.PasswordResetService.VerifyResult;
import world.willfrog.alphafrogmicro.frontend.service.PasswordResetService.VerifyStatus;
import world.willfrog.alphafrogmicro.frontend.service.RateLimitingService;
import world.willfrog.alphafrogmicro.frontend.util.AuthCookieHelper;

import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@ExtendWith(MockitoExtension.class)
class AuthControllerPasswordResetApiTest {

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
                mock(UserCapabilityResolver.class), passwordResetService, clientIpResolver);
    }

    // ---- forgot-password ----

    @Test
    void forgotPasswordMissingFieldsReturnsInvalidParams() {
        MockHttpServletRequest request = new MockHttpServletRequest();

        ResponseEntity<AuthApiResponse> emptyBody = controller.forgotPassword(Map.of(), request);
        ResponseEntity<AuthApiResponse> nullBody = controller.forgotPassword(null, request);
        ResponseEntity<AuthApiResponse> blankField =
                controller.forgotPassword(Map.of("username", "   "), request);

        assertInvalidParams(emptyBody, "用户名或邮箱不能为空");
        assertInvalidParams(nullBody, "用户名或邮箱不能为空");
        assertInvalidParams(blankField, "用户名或邮箱不能为空");
        verifyNoInteractions(passwordResetService, clientIpResolver);
    }

    @Test
    void forgotPasswordNonStringFieldReturnsInvalidParams() {
        MockHttpServletRequest request = new MockHttpServletRequest();

        ResponseEntity<AuthApiResponse> response =
                controller.forgotPassword(Map.of("usernameOrEmail", 123), request);

        assertInvalidParams(response, "请求参数格式不正确");
        verifyNoInteractions(passwordResetService, clientIpResolver);
    }

    @Test
    void forgotPasswordPrefersUsernameOrEmailAndPassesResolvedIp() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        when(clientIpResolver.resolveClientIp(request)).thenReturn("203.0.113.5");
        when(passwordResetService.forgotPassword("alice@example.com", "203.0.113.5"))
                .thenReturn(new ForgotResult(ForgotStatus.OK, 0L, 60));

        ResponseEntity<AuthApiResponse> response = controller.forgotPassword(Map.of(
                "usernameOrEmail", " alice@example.com ",
                "username", "bob",
                "email", "carol@example.com"), request);

        assertEquals(200, response.getStatusCode().value());
        verify(clientIpResolver).resolveClientIp(request);
        verify(passwordResetService).forgotPassword("alice@example.com", "203.0.113.5");
    }

    @Test
    void forgotPasswordAcceptsUsernameFallbackBeforeEmail() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        when(clientIpResolver.resolveClientIp(request)).thenReturn("203.0.113.6");
        when(passwordResetService.forgotPassword("bob", "203.0.113.6"))
                .thenReturn(new ForgotResult(ForgotStatus.OK, 0L, 60));

        ResponseEntity<AuthApiResponse> response = controller.forgotPassword(
                Map.of("username", "bob", "email", "ignored@example.com"), request);

        assertEquals(200, response.getStatusCode().value());
        verify(passwordResetService).forgotPassword("bob", "203.0.113.6");
    }

    @Test
    void forgotPasswordAcceptsEmailFallbackWhenUsernameBlank() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        when(clientIpResolver.resolveClientIp(request)).thenReturn("203.0.113.7");
        when(passwordResetService.forgotPassword("bob@example.com", "203.0.113.7"))
                .thenReturn(new ForgotResult(ForgotStatus.OK, 0L, 60));

        ResponseEntity<AuthApiResponse> response = controller.forgotPassword(
                Map.of("username", "   ", "email", "bob@example.com"), request);

        assertEquals(200, response.getStatusCode().value());
        verify(passwordResetService).forgotPassword("bob@example.com", "203.0.113.7");
    }

    @Test
    void forgotPasswordRateLimitedReturnsRetryAfterSeconds() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        when(clientIpResolver.resolveClientIp(request)).thenReturn("203.0.113.8");
        when(passwordResetService.forgotPassword("alice", "203.0.113.8"))
                .thenReturn(new ForgotResult(ForgotStatus.RATE_LIMITED, 180L, 60));

        ResponseEntity<AuthApiResponse> response =
                controller.forgotPassword(Map.of("usernameOrEmail", "alice"), request);

        assertEquals(429, response.getStatusCode().value());
        assertEquals(429, response.getBody().getCode());
        assertEquals(AuthErrorCodes.RATE_LIMITED, response.getBody().getErrorCode());
        assertEquals("请求过于频繁，请稍后再试", response.getBody().getMessage());
        assertEquals(180L, response.getBody().getData().get("retryAfterSeconds"));
        assertNull(response.getBody().getToken());
    }

    @Test
    void forgotPasswordServiceUnavailableReturns503() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        when(clientIpResolver.resolveClientIp(request)).thenReturn("203.0.113.9");
        when(passwordResetService.forgotPassword("alice", "203.0.113.9"))
                .thenReturn(new ForgotResult(ForgotStatus.SERVICE_UNAVAILABLE, 0L, 60));

        ResponseEntity<AuthApiResponse> response =
                controller.forgotPassword(Map.of("usernameOrEmail", "alice"), request);

        assertEquals(503, response.getStatusCode().value());
        assertEquals(503, response.getBody().getCode());
        assertEquals(AuthErrorCodes.SERVICE_UNAVAILABLE, response.getBody().getErrorCode());
        assertEquals("服务暂时不可用，请稍后重试", response.getBody().getMessage());
        assertNull(response.getBody().getData());
        assertNull(response.getBody().getToken());
    }

    @Test
    void forgotPasswordSuccessReturnsUnifiedMessageAndCooldownWithoutToken() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest();
        when(clientIpResolver.resolveClientIp(request)).thenReturn("203.0.113.10");
        when(passwordResetService.forgotPassword("alice@example.com", "203.0.113.10"))
                .thenReturn(new ForgotResult(ForgotStatus.OK, 0L, 60));

        ResponseEntity<AuthApiResponse> response =
                controller.forgotPassword(Map.of("usernameOrEmail", "alice@example.com"), request);

        assertEquals(200, response.getStatusCode().value());
        assertEquals(200, response.getBody().getCode());
        assertEquals("如果该账号或邮箱已注册，密码重置说明已发送至注册邮箱", response.getBody().getMessage());
        assertEquals(60, response.getBody().getData().get("cooldownSeconds"));
        assertEquals(Set.of("cooldownSeconds"), response.getBody().getData().keySet());
        assertNull(response.getBody().getErrorCode());
        assertNull(response.getBody().getToken());

        String json = OBJECT_MAPPER.writeValueAsString(response.getBody());
        assertEquals("{\"code\":200,\"message\":\"如果该账号或邮箱已注册，密码重置说明已发送至注册邮箱\","
                + "\"data\":{\"cooldownSeconds\":60}}", json);
        assertFalse(json.contains("token"));
    }

    // ---- verify-reset-token ----

    @Test
    void verifyResetTokenMissingTokenReturnsInvalidParamsWithoutCallingService() {
        MockHttpServletRequest request = new MockHttpServletRequest();

        ResponseEntity<AuthApiResponse> nullToken = controller.verifyResetToken(null, request);
        ResponseEntity<AuthApiResponse> blankToken = controller.verifyResetToken("   ", request);

        assertInvalidParams(nullToken, "重置令牌不能为空");
        assertInvalidParams(blankToken, "重置令牌不能为空");
        verifyNoInteractions(passwordResetService, clientIpResolver);
    }

    @Test
    void verifyResetTokenValidReturnsValidTrueJson() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest();
        when(clientIpResolver.resolveClientIp(request)).thenReturn("203.0.113.11");
        when(passwordResetService.verifyResetToken("good-token", "203.0.113.11"))
                .thenReturn(new VerifyResult(VerifyStatus.OK, true, 0L));

        ResponseEntity<AuthApiResponse> response = controller.verifyResetToken(" good-token ", request);

        assertEquals(200, response.getStatusCode().value());
        assertEquals(200, response.getBody().getCode());
        assertEquals("校验完成", response.getBody().getMessage());
        assertEquals(Boolean.TRUE, response.getBody().getData().get("valid"));
        assertNull(response.getBody().getErrorCode());
        assertNull(response.getBody().getToken());
        assertEquals("{\"code\":200,\"message\":\"校验完成\",\"data\":{\"valid\":true}}",
                OBJECT_MAPPER.writeValueAsString(response.getBody()));
    }

    @Test
    void verifyResetTokenInvalidReturnsValidFalseJson() throws Exception {
        MockHttpServletRequest request = new MockHttpServletRequest();
        when(clientIpResolver.resolveClientIp(request)).thenReturn("203.0.113.12");
        when(passwordResetService.verifyResetToken("bad-token", "203.0.113.12"))
                .thenReturn(new VerifyResult(VerifyStatus.OK, false, 0L));

        ResponseEntity<AuthApiResponse> response = controller.verifyResetToken("bad-token", request);

        assertEquals(200, response.getStatusCode().value());
        assertEquals("校验完成", response.getBody().getMessage());
        assertEquals(Boolean.FALSE, response.getBody().getData().get("valid"));
        assertEquals("{\"code\":200,\"message\":\"校验完成\",\"data\":{\"valid\":false}}",
                OBJECT_MAPPER.writeValueAsString(response.getBody()));
    }

    @Test
    void verifyResetTokenRateLimitedReturnsRetryAfterSeconds() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        when(clientIpResolver.resolveClientIp(request)).thenReturn("203.0.113.13");
        when(passwordResetService.verifyResetToken("token", "203.0.113.13"))
                .thenReturn(new VerifyResult(VerifyStatus.RATE_LIMITED, false, 600L));

        ResponseEntity<AuthApiResponse> response = controller.verifyResetToken("token", request);

        assertEquals(429, response.getStatusCode().value());
        assertEquals(429, response.getBody().getCode());
        assertEquals(AuthErrorCodes.RATE_LIMITED, response.getBody().getErrorCode());
        assertEquals("请求过于频繁，请稍后再试", response.getBody().getMessage());
        assertEquals(600L, response.getBody().getData().get("retryAfterSeconds"));
    }

    @Test
    void verifyResetTokenServiceUnavailableReturns503() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        when(clientIpResolver.resolveClientIp(request)).thenReturn("203.0.113.14");
        when(passwordResetService.verifyResetToken("token", "203.0.113.14"))
                .thenReturn(new VerifyResult(VerifyStatus.SERVICE_UNAVAILABLE, false, 0L));

        ResponseEntity<AuthApiResponse> response = controller.verifyResetToken("token", request);

        assertEquals(503, response.getStatusCode().value());
        assertEquals(503, response.getBody().getCode());
        assertEquals(AuthErrorCodes.SERVICE_UNAVAILABLE, response.getBody().getErrorCode());
        assertEquals("服务暂时不可用，请稍后重试", response.getBody().getMessage());
        assertNull(response.getBody().getData());
    }

    // ---- reset-password ----

    @Test
    void resetPasswordMissingFieldsReturnsInvalidParams() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        MockHttpServletResponse response = new MockHttpServletResponse();

        List<ResponseEntity<AuthApiResponse>> results = List.of(
                controller.resetPassword(Map.of("newPassword", "NewPassword1"), request, response),
                controller.resetPassword(Map.of("token", "token"), request, response),
                controller.resetPassword(null, request, response),
                controller.resetPassword(Map.of("token", " ", "newPassword", "NewPassword1"), request, response));

        for (ResponseEntity<AuthApiResponse> result : results) {
            assertInvalidParams(result, "重置令牌和新密码不能为空");
        }
        verifyNoInteractions(passwordResetService, authCookieHelper);
    }

    @Test
    void resetPasswordNonStringFieldReturnsInvalidParams() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        MockHttpServletResponse response = new MockHttpServletResponse();

        ResponseEntity<AuthApiResponse> tokenNotString = controller.resetPassword(
                Map.of("token", 123, "newPassword", "NewPassword1"), request, response);
        ResponseEntity<AuthApiResponse> passwordNotString = controller.resetPassword(
                Map.of("token", "token", "newPassword", List.of("NewPassword1")), request, response);

        assertInvalidParams(tokenNotString, "请求参数格式不正确");
        assertInvalidParams(passwordNotString, "请求参数格式不正确");
        verifyNoInteractions(passwordResetService, authCookieHelper);
    }

    @Test
    void resetPasswordWeakPasswordReturnsWeakPasswordError() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        MockHttpServletResponse response = new MockHttpServletResponse();
        when(passwordResetService.resetPassword("token", "weakpass"))
                .thenReturn(new ResetResult(ResetStatus.WEAK_PASSWORD));

        ResponseEntity<AuthApiResponse> result =
                controller.resetPassword(Map.of("token", "token", "newPassword", "weakpass"), request, response);

        assertEquals(400, result.getStatusCode().value());
        assertEquals(400, result.getBody().getCode());
        assertEquals(AuthErrorCodes.WEAK_PASSWORD, result.getBody().getErrorCode());
        assertEquals("密码至少 8 位，且同时包含大写字母、小写字母和数字", result.getBody().getMessage());
        assertNull(result.getBody().getData());
        verifyNoInteractions(authCookieHelper);
    }

    @Test
    void resetPasswordInvalidTokenReturnsTokenInvalidError() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        MockHttpServletResponse response = new MockHttpServletResponse();
        when(passwordResetService.resetPassword("token", "NewPassword1"))
                .thenReturn(new ResetResult(ResetStatus.INVALID_TOKEN));

        ResponseEntity<AuthApiResponse> result =
                controller.resetPassword(Map.of("token", "token", "newPassword", "NewPassword1"), request, response);

        assertEquals(400, result.getStatusCode().value());
        assertEquals(400, result.getBody().getCode());
        assertEquals(AuthErrorCodes.RESET_TOKEN_INVALID, result.getBody().getErrorCode());
        assertEquals("重置链接无效、已过期或已被使用", result.getBody().getMessage());
        assertNull(result.getBody().getData());
        verifyNoInteractions(authCookieHelper);
    }

    @Test
    void resetPasswordRedisUnavailableReturnsServiceUnavailable() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        MockHttpServletResponse response = new MockHttpServletResponse();
        when(passwordResetService.resetPassword("token", "NewPassword1"))
                .thenReturn(new ResetResult(ResetStatus.SERVICE_UNAVAILABLE));

        ResponseEntity<AuthApiResponse> result =
                controller.resetPassword(Map.of("token", "token", "newPassword", "NewPassword1"), request, response);

        assertEquals(503, result.getStatusCode().value());
        assertEquals(503, result.getBody().getCode());
        assertEquals(AuthErrorCodes.SERVICE_UNAVAILABLE, result.getBody().getErrorCode());
        assertEquals("服务暂时不可用，请稍后重试", result.getBody().getMessage());
        assertNull(result.getBody().getData());
        verifyNoInteractions(authCookieHelper);
    }

    @Test
    void resetPasswordSessionFailureReturnsSessionUnavailable() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        MockHttpServletResponse response = new MockHttpServletResponse();
        when(passwordResetService.resetPassword("token", "NewPassword1"))
                .thenReturn(new ResetResult(ResetStatus.SESSION_UNAVAILABLE));

        ResponseEntity<AuthApiResponse> result =
                controller.resetPassword(Map.of("token", "token", "newPassword", "NewPassword1"), request, response);

        assertEquals(503, result.getStatusCode().value());
        assertEquals(503, result.getBody().getCode());
        assertEquals(AuthErrorCodes.SERVICE_UNAVAILABLE, result.getBody().getErrorCode());
        assertEquals("登录状态服务暂时不可用，请稍后重试", result.getBody().getMessage());
        assertNull(result.getBody().getData());
        verifyNoInteractions(authCookieHelper);
    }

    @Test
    void resetPasswordFailedReturnsResetFailed() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        MockHttpServletResponse response = new MockHttpServletResponse();
        when(passwordResetService.resetPassword("token", "NewPassword1"))
                .thenReturn(new ResetResult(ResetStatus.FAILED));

        ResponseEntity<AuthApiResponse> result =
                controller.resetPassword(Map.of("token", "token", "newPassword", "NewPassword1"), request, response);

        assertEquals(500, result.getStatusCode().value());
        assertEquals(500, result.getBody().getCode());
        assertEquals(AuthErrorCodes.RESET_FAILED, result.getBody().getErrorCode());
        assertEquals("密码重置失败，请稍后重试", result.getBody().getMessage());
        assertNull(result.getBody().getData());
        verifyNoInteractions(authCookieHelper);
    }

    @Test
    void resetPasswordSuccessClearsCookieWhenRequestHasAccessToken() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        MockHttpServletResponse response = new MockHttpServletResponse();
        when(passwordResetService.resetPassword("good-token", "NewPassword1"))
                .thenReturn(new ResetResult(ResetStatus.SUCCESS));
        when(authCookieHelper.readCookie(request)).thenReturn("old-token");

        ResponseEntity<AuthApiResponse> result = controller.resetPassword(
                Map.of("token", " good-token ", "newPassword", " NewPassword1 "), request, response);

        assertEquals(200, result.getStatusCode().value());
        assertEquals(200, result.getBody().getCode());
        assertEquals("密码重置成功", result.getBody().getMessage());
        assertNull(result.getBody().getData());
        assertNull(result.getBody().getErrorCode());
        assertNull(result.getBody().getToken());
        verify(authCookieHelper).clearCookie(response);
    }

    @Test
    void resetPasswordSuccessWithoutAccessTokenDoesNotClearCookie() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        MockHttpServletResponse response = new MockHttpServletResponse();
        when(passwordResetService.resetPassword("good-token", "NewPassword1"))
                .thenReturn(new ResetResult(ResetStatus.SUCCESS));
        when(authCookieHelper.readCookie(request)).thenReturn(null);

        ResponseEntity<AuthApiResponse> result =
                controller.resetPassword(Map.of("token", "good-token", "newPassword", "NewPassword1"), request, response);

        assertEquals(200, result.getStatusCode().value());
        assertEquals("密码重置成功", result.getBody().getMessage());
        assertNull(result.getBody().getData());
        verify(authCookieHelper, never()).clearCookie(any());
    }

    @Test
    void resetPasswordSuccessWhenAccessTokenCookieCannotBeDecodedStillClearsCookieAndReturns200() {
        MockHttpServletRequest request = new MockHttpServletRequest();
        MockHttpServletResponse response = new MockHttpServletResponse();
        when(passwordResetService.resetPassword("good-token", "NewPassword1"))
                .thenReturn(new ResetResult(ResetStatus.SUCCESS));
        when(authCookieHelper.readCookie(request)).thenThrow(new IllegalArgumentException("bad encoding"));

        ResponseEntity<AuthApiResponse> result = controller.resetPassword(
                Map.of("token", "good-token", "newPassword", "NewPassword1"), request, response);

        assertEquals(200, result.getStatusCode().value());
        assertEquals("密码重置成功", result.getBody().getMessage());
        verify(authCookieHelper).clearCookie(response);
    }

    // ---- change-password ----

    @Test
    void changePasswordSessionInvalidationFailureReturns503PlainText() {
        Authentication authentication = mock(Authentication.class);
        when(authentication.isAuthenticated()).thenReturn(true);
        when(authentication.getName()).thenReturn("alice");
        when(authService.changePassword("alice", "OldPassword1", "NewPassword1"))
                .thenReturn(AuthService.RESULT_SESSION_INVALIDATION_FAILED);

        ResponseEntity<String> response = controller.changePassword(authentication,
                Map.of("oldPassword", "OldPassword1", "newPassword", "NewPassword1"));

        assertEquals(503, response.getStatusCode().value());
        assertEquals("登录状态服务暂时不可用，请稍后重试", response.getBody());
    }

    @Test
    void changePasswordSuccessReturnsPlainTextWithoutControllerLogoutCall() {
        Authentication authentication = mock(Authentication.class);
        when(authentication.isAuthenticated()).thenReturn(true);
        when(authentication.getName()).thenReturn("alice");
        when(authService.changePassword("alice", "OldPassword1", "NewPassword1"))
                .thenReturn(AuthService.RESULT_SUCCESS);

        ResponseEntity<String> response = controller.changePassword(authentication,
                Map.of("oldPassword", "OldPassword1", "newPassword", "NewPassword1"));

        assertEquals(200, response.getStatusCode().value());
        assertEquals("Password changed successfully", response.getBody());
        // Session invalidation (markAsLoggedOut) now happens inside AuthService.changePassword,
        // not in the controller.
        verify(authService, never()).markAsLoggedOut(anyString());
    }

    @Test
    void malformedJsonRequestBodyReturnsInvalidParamsJsonThroughMockMvc() throws Exception {
        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(controller).build();

        MvcResult forgotResult = mockMvc.perform(post("/api/auth/forgot-password")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{not-json"))
                .andExpect(status().isBadRequest())
                .andReturn();
        assertInvalidParamsJson(forgotResult);

        MvcResult changePasswordResult = mockMvc.perform(post("/api/auth/change-password")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{not-json"))
                .andExpect(status().isBadRequest())
                .andReturn();
        assertInvalidParamsJson(changePasswordResult);
    }

    private static void assertInvalidParamsJson(MvcResult result) throws Exception {
        JsonNode body = OBJECT_MAPPER.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
        assertEquals(400, body.path("code").asInt());
        assertEquals(AuthErrorCodes.INVALID_PARAMS, body.path("errorCode").asText());
        assertEquals("请求参数格式不正确", body.path("message").asText());
        assertFalse(body.has("data"));
        assertFalse(body.has("token"));
    }

    private static void assertInvalidParams(ResponseEntity<AuthApiResponse> response, String expectedMessage) {
        assertEquals(400, response.getStatusCode().value());
        assertEquals(400, response.getBody().getCode());
        assertEquals(AuthErrorCodes.INVALID_PARAMS, response.getBody().getErrorCode());
        assertEquals(expectedMessage, response.getBody().getMessage());
        assertNull(response.getBody().getData());
        assertNull(response.getBody().getToken());
    }
}
