package world.willfrog.alphafrogmicro.frontend.controller;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Controller;
import org.springframework.util.StringUtils;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import world.willfrog.agent.platform.capability.UserCapabilityResolver;
import world.willfrog.alphafrogmicro.common.pojo.user.User;
import world.willfrog.alphafrogmicro.frontend.config.JwtConfig;
import world.willfrog.alphafrogmicro.frontend.config.SecurityProperties;
import world.willfrog.alphafrogmicro.frontend.model.AuthApiResponse;
import world.willfrog.alphafrogmicro.frontend.model.AuthErrorCodes;
import world.willfrog.alphafrogmicro.frontend.model.AuthProfileResponse;
import world.willfrog.alphafrogmicro.frontend.service.AuthService;
import world.willfrog.alphafrogmicro.frontend.service.ClientIpResolver;
import world.willfrog.alphafrogmicro.frontend.service.LoginAttemptService;
import world.willfrog.alphafrogmicro.frontend.service.PasswordResetService;
import world.willfrog.alphafrogmicro.frontend.service.RateLimitingService;
import world.willfrog.alphafrogmicro.frontend.util.AuthCookieHelper;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

@Controller
@RequestMapping({"/auth", "/api/auth"})
@Slf4j
@RequiredArgsConstructor
public class AuthController {

    private static final Pattern EMAIL_PATTERN =
            Pattern.compile("^[A-Za-z0-9._%+-]+@[A-Za-z0-9.-]+\\.[A-Za-z]{2,}$");

    private final AuthService authService;
    private final RateLimitingService rateLimitingService;
    private final LoginAttemptService loginAttemptService;
    private final AuthCookieHelper authCookieHelper;
    private final JwtConfig jwtConfig;
    private final SecurityProperties securityProperties;
    private final UserCapabilityResolver userCapabilityResolver;
    private final PasswordResetService passwordResetService;
    private final ClientIpResolver clientIpResolver;

    @ExceptionHandler(HttpMessageNotReadableException.class)
    public ResponseEntity<AuthApiResponse> handleUnreadableRequestBody(HttpMessageNotReadableException exception) {
        return json(400, AuthErrorCodes.INVALID_PARAMS, "请求参数格式不正确", null);
    }

    @PostMapping("/login")
    public ResponseEntity<AuthApiResponse> login(@RequestBody(required = false) Map<String, Object> loginRequest,
                                                 HttpServletResponse response) {
        if (!rateLimitingService.tryAcquire("auth")) {
            return json(429, AuthErrorCodes.RATE_LIMITED, "请求过于频繁，请稍后再试",
                    Map.of("retryAfterSeconds", retryAfterSeconds()));
        }

        String username;
        String password;
        try {
            username = readString(loginRequest, "username");
            password = readString(loginRequest, "password");
        } catch (ClassCastException e) {
            return json(400, AuthErrorCodes.INVALID_PARAMS, "请求参数格式不正确", null);
        }
        if (!StringUtils.hasText(username) || !StringUtils.hasText(password)) {
            return json(400, AuthErrorCodes.INVALID_PARAMS, "用户名和密码不能为空", null);
        }

        if (!authService.isUserActive(username)) {
            return json(403, AuthErrorCodes.ACCOUNT_DISABLED, "账号已停用", null);
        }
        if (loginAttemptService.isBlocked(username)) {
            return locked(username);
        }

        if (authService.validateCredentials(username, password)) {
            loginAttemptService.loginSucceeded(username);
            AuthService.IssuedLogin issued;
            try {
                issued = authService.issueLoginSession(username);
            } catch (AuthService.SessionStoreUnavailableException e) {
                log.error("Login session store unavailable for {}", username, e);
                return json(503, AuthErrorCodes.SERVICE_UNAVAILABLE, "登录状态服务暂时不可用，请稍后重试", null);
            }
            authCookieHelper.setCookie(response, issued.token());
            log.info("User {} logged in successfully", username);
            Map<String, Object> data = new LinkedHashMap<>();
            data.put("token", issued.token());
            data.put("expiresInSeconds", issued.expiresInSeconds());
            data.put("sessionPolicy", issued.sessionPolicy());
            return ResponseEntity.ok(AuthApiResponse.loginOk("登录成功", data, issued.token()));
        }

        loginAttemptService.loginFailed(username);
        if (loginAttemptService.isBlocked(username)) {
            return locked(username);
        }
        return json(400, AuthErrorCodes.INVALID_CREDENTIALS, "用户名或密码不正确",
                Map.of("remainingAttempts", loginAttemptService.getRemainingAttempts(username)));
    }

    @PostMapping("/register")
    public ResponseEntity<AuthApiResponse> register(@RequestBody(required = false) Map<String, Object> registerRequest) {
        if (!rateLimitingService.tryAcquire("auth")) {
            return json(429, AuthErrorCodes.RATE_LIMITED, "请求过于频繁，请稍后再试",
                    Map.of("retryAfterSeconds", retryAfterSeconds()));
        }

        String username;
        String password;
        String email;
        String inviteCode;
        try {
            username = readString(registerRequest, "username");
            password = readString(registerRequest, "password");
            email = readString(registerRequest, "email");
            inviteCode = readString(registerRequest, "inviteCode");
        } catch (ClassCastException e) {
            return json(400, AuthErrorCodes.INVALID_PARAMS, "请求参数格式不正确", null);
        }
        if (!StringUtils.hasText(username) || !StringUtils.hasText(password)
                || !StringUtils.hasText(email) || !StringUtils.hasText(inviteCode)) {
            return json(400, AuthErrorCodes.INVALID_PARAMS, "用户名、密码、邮箱和邀请码都不能为空", null);
        }
        if (username.length() < 3 || username.length() > 50) {
            return json(400, AuthErrorCodes.INVALID_PARAMS, "用户名长度需要在 3 到 50 个字符之间", null);
        }
        if (email.length() > 255) {
            return json(400, AuthErrorCodes.INVALID_PARAMS, "邮箱长度不能超过 255 个字符", Map.of("field", "email"));
        }
        if (!EMAIL_PATTERN.matcher(email).matches()) {
            return json(400, AuthErrorCodes.INVALID_PARAMS, "邮箱格式不正确", Map.of("field", "email"));
        }

        int result = authService.register(username, password, email, inviteCode);
        if (result == AuthService.RESULT_SUCCESS) {
            User saved = authService.getUserByUsername(username);
            Map<String, Object> data = new LinkedHashMap<>();
            if (saved != null) {
                data.put("userId", saved.getUserId());
                data.put("username", saved.getUsername());
                data.put("email", saved.getEmail());
            }
            return ResponseEntity.ok(AuthApiResponse.ok("注册成功", data));
        }
        if (result == AuthService.RESULT_WEAK_PASSWORD) {
            return json(400, AuthErrorCodes.WEAK_PASSWORD, "密码至少 8 位，且同时包含大写字母、小写字母和数字", null);
        }
        if (result == AuthService.RESULT_USERNAME_EXISTS) {
            return json(409, AuthErrorCodes.USERNAME_EXISTS, "该用户名已被注册", Map.of("field", "username"));
        }
        if (result == AuthService.RESULT_EMAIL_EXISTS) {
            return json(409, AuthErrorCodes.EMAIL_EXISTS, "该邮箱已被注册", Map.of("field", "email"));
        }
        if (result == AuthService.RESULT_INVITE_USED) {
            return json(400, AuthErrorCodes.INVITE_CODE_USED, "邀请码已被使用", null);
        }
        if (result == AuthService.RESULT_INVITE_EXPIRED) {
            return json(400, AuthErrorCodes.INVITE_CODE_EXPIRED, "邀请码已过期", null);
        }
        if (result == AuthService.RESULT_INVALID_INVITE_CODE) {
            return json(400, AuthErrorCodes.INVITE_CODE_INVALID, "邀请码无效", null);
        }
        if (result == AuthService.RESULT_DUPLICATED_USER) {
            return json(409, AuthErrorCodes.ACCOUNT_EXISTS, "该账号信息与已有记录冲突", null);
        }
        return json(500, AuthErrorCodes.REGISTER_FAILED, "注册暂时失败，请稍后重试", null);
    }

    @PostMapping("/logout")
    public ResponseEntity<AuthApiResponse> logout(@RequestBody(required = false) Map<String, Object> logoutRequest,
                                                  HttpServletRequest request,
                                                  HttpServletResponse response) {
        String requestedUsername = null;
        try {
            requestedUsername = readString(logoutRequest, "username");
        } catch (ClassCastException e) {
            return json(400, AuthErrorCodes.INVALID_PARAMS, "请求参数格式不正确", null);
        }

        TokenFromRequest tokenFromRequest = readAccessToken(request);
        if (tokenFromRequest.originCheckFailed()) {
            return json(401, AuthErrorCodes.UNAUTHORIZED, "缺少有效的登录凭证", null);
        }
        AuthService.LogoutOutcome outcome = authService.revokeAccessToken(tokenFromRequest.token(), requestedUsername);
        if (outcome == AuthService.LogoutOutcome.FORBIDDEN) {
            return json(403, AuthErrorCodes.FORBIDDEN, "不能注销其他账号的登录状态", null);
        }
        authCookieHelper.clearCookie(response);
        if (outcome == AuthService.LogoutOutcome.UNAUTHORIZED) {
            return json(401, AuthErrorCodes.UNAUTHORIZED, "缺少有效的登录凭证", null);
        }
        if (outcome == AuthService.LogoutOutcome.SERVICE_UNAVAILABLE) {
            return json(503, AuthErrorCodes.SERVICE_UNAVAILABLE, "登录状态服务暂时不可用，请稍后重试",
                    Map.of("loggedOut", false));
        }
        return ResponseEntity.ok(AuthApiResponse.ok("退出登录成功", Map.of("loggedOut", true)));
    }

    @PostMapping("/forgot-password")
    public ResponseEntity<AuthApiResponse> forgotPassword(@RequestBody(required = false) Map<String, Object> forgotRequest,
                                                          HttpServletRequest request) {
        String usernameOrEmail;
        try {
            usernameOrEmail = readString(forgotRequest, "usernameOrEmail");
            if (usernameOrEmail == null) {
                usernameOrEmail = readString(forgotRequest, "username");
            }
            if (usernameOrEmail == null) {
                usernameOrEmail = readString(forgotRequest, "email");
            }
        } catch (ClassCastException e) {
            return json(400, AuthErrorCodes.INVALID_PARAMS, "请求参数格式不正确", null);
        }
        if (!StringUtils.hasText(usernameOrEmail)) {
            return json(400, AuthErrorCodes.INVALID_PARAMS, "用户名或邮箱不能为空", null);
        }
        String clientIp = clientIpResolver.resolveClientIp(request);
        PasswordResetService.ForgotResult result = passwordResetService.forgotPassword(usernameOrEmail, clientIp);
        return switch (result.status()) {
            case OK -> ResponseEntity.ok(AuthApiResponse.ok(
                    "如果该账号或邮箱已注册，密码重置说明已发送至注册邮箱",
                    Map.of("cooldownSeconds", result.cooldownSeconds())));
            case RATE_LIMITED -> json(429, AuthErrorCodes.RATE_LIMITED, "请求过于频繁，请稍后再试",
                    Map.of("retryAfterSeconds", result.retryAfterSeconds()));
            case SERVICE_UNAVAILABLE -> json(503, AuthErrorCodes.SERVICE_UNAVAILABLE,
                    "服务暂时不可用，请稍后重试", null);
        };
    }

    @GetMapping("/verify-reset-token")
    public ResponseEntity<AuthApiResponse> verifyResetToken(
            @RequestParam(value = "token", required = false) String token,
            HttpServletRequest request) {
        if (!StringUtils.hasText(token)) {
            return json(400, AuthErrorCodes.INVALID_PARAMS, "重置令牌不能为空", null);
        }
        String clientIp = clientIpResolver.resolveClientIp(request);
        PasswordResetService.VerifyResult result = passwordResetService.verifyResetToken(token.trim(), clientIp);
        return switch (result.status()) {
            case OK -> ResponseEntity.ok(AuthApiResponse.ok("校验完成", Map.of("valid", result.valid())));
            case RATE_LIMITED -> json(429, AuthErrorCodes.RATE_LIMITED, "请求过于频繁，请稍后再试",
                    Map.of("retryAfterSeconds", result.retryAfterSeconds()));
            case SERVICE_UNAVAILABLE -> json(503, AuthErrorCodes.SERVICE_UNAVAILABLE,
                    "服务暂时不可用，请稍后重试", null);
        };
    }

    @PostMapping("/reset-password")
    public ResponseEntity<AuthApiResponse> resetPassword(@RequestBody(required = false) Map<String, Object> resetRequest,
                                                         HttpServletRequest request,
                                                         HttpServletResponse response) {
        String token;
        String newPassword;
        try {
            token = readString(resetRequest, "token");
            newPassword = readString(resetRequest, "newPassword");
        } catch (ClassCastException e) {
            return json(400, AuthErrorCodes.INVALID_PARAMS, "请求参数格式不正确", null);
        }
        if (!StringUtils.hasText(token) || !StringUtils.hasText(newPassword)) {
            return json(400, AuthErrorCodes.INVALID_PARAMS, "重置令牌和新密码不能为空", null);
        }
        PasswordResetService.ResetResult result = passwordResetService.resetPassword(token, newPassword);
        return switch (result.status()) {
            case SUCCESS -> {
                boolean hasAccessTokenCookie;
                try {
                    hasAccessTokenCookie = StringUtils.hasText(authCookieHelper.readCookie(request));
                } catch (RuntimeException e) {
                    // 无法解码时按“请求带 Cookie”处理，仍尽力清除客户端 Cookie，避免重置成功后返回 500。
                    hasAccessTokenCookie = true;
                }
                if (hasAccessTokenCookie) {
                    authCookieHelper.clearCookie(response);
                }
                yield ResponseEntity.ok(AuthApiResponse.ok("密码重置成功", null));
            }
            case WEAK_PASSWORD -> json(400, AuthErrorCodes.WEAK_PASSWORD,
                    "密码至少 8 位，且同时包含大写字母、小写字母和数字", null);
            case INVALID_TOKEN -> json(400, AuthErrorCodes.RESET_TOKEN_INVALID,
                    "重置链接无效、已过期或已被使用", null);
            case SERVICE_UNAVAILABLE -> json(503, AuthErrorCodes.SERVICE_UNAVAILABLE,
                    "服务暂时不可用，请稍后重试", null);
            case SESSION_UNAVAILABLE -> json(503, AuthErrorCodes.SERVICE_UNAVAILABLE,
                    "登录状态服务暂时不可用，请稍后重试", null);
            case FAILED -> json(500, AuthErrorCodes.RESET_FAILED, "密码重置失败，请稍后重试", null);
        };
    }

    @PostMapping("/change-password")
    public ResponseEntity<String> changePassword(Authentication authentication,
                                                 @RequestBody Map<String, Object> changePasswordRequest) {
        if (authentication == null || !authentication.isAuthenticated()) {
            return ResponseEntity.status(401).body("Unauthorized");
        }
        String oldPassword;
        String newPassword;
        try {
            oldPassword = (String) changePasswordRequest.get("oldPassword");
            newPassword = (String) changePasswordRequest.get("newPassword");
        } catch (Exception e) {
            return ResponseEntity.badRequest().body("Invalid request body format");
        }
        if (oldPassword == null || oldPassword.isBlank() || newPassword == null || newPassword.isBlank()) {
            return ResponseEntity.badRequest().body("oldPassword and newPassword are required");
        }
        int result = authService.changePassword(authentication.getName(), oldPassword, newPassword);
        if (result == AuthService.RESULT_SUCCESS) {
            return ResponseEntity.ok("Password changed successfully");
        }
        if (result == AuthService.RESULT_SESSION_INVALIDATION_FAILED) {
            return ResponseEntity.status(503).body("登录状态服务暂时不可用，请稍后重试");
        }
        if (result == AuthService.RESULT_INVALID_OLD_PASSWORD) {
            return ResponseEntity.badRequest().body("Old password is incorrect");
        }
        if (result == AuthService.RESULT_WEAK_PASSWORD) {
            return ResponseEntity.badRequest().body("Password must contain at least one uppercase letter, one lowercase letter, one digit, and be at least 8 characters long");
        }
        return ResponseEntity.badRequest().body("Failed to change password");
    }

    @GetMapping("/me")
    public ResponseEntity<AuthProfileResponse> me(Authentication authentication) {
        if (authentication == null || !authentication.isAuthenticated()) {
            return ResponseEntity.status(401).build();
        }

        String username = authentication.getName();
        User user = authService.getUserByUsername(username);
        if (user == null) {
            return ResponseEntity.notFound().build();
        }

        AuthProfileResponse profile = new AuthProfileResponse(
                user.getUserId(),
                user.getUsername(),
                user.getEmail(),
                user.getUserType(),
                user.getUserLevel(),
                user.getCredit() == null ? 0 : user.getCredit().intValue(),
                user.getRegisterTime(),
                userCapabilityResolver.resolve(user).toPublicMap()
        );

        return ResponseEntity.ok(profile);
    }

    private ResponseEntity<AuthApiResponse> json(int status, String errorCode, String message, Map<String, Object> data) {
        return ResponseEntity.status(status).body(AuthApiResponse.error(status, errorCode, message, data));
    }

    private int retryAfterSeconds() {
        int minutes = securityProperties.getRateLimit().getLoginWindowMinutes();
        return Math.max(1, minutes) * 60;
    }

    private ResponseEntity<AuthApiResponse> locked(String username) {
        return json(429, AuthErrorCodes.ACCOUNT_LOCKED, "连续输错次数过多，账号已临时锁定",
                Map.of("remainingAttempts", 0,
                        "lockRemainingSeconds", loginAttemptService.getLockRemainingSeconds(username)));
    }

    private TokenFromRequest readAccessToken(HttpServletRequest request) {
        String bearerToken = request.getHeader(jwtConfig.getHeader());
        if (StringUtils.hasText(bearerToken)) {
            String prefix = jwtConfig.getTokenPrefix();
            if (bearerToken.startsWith(prefix + " ")) {
                return new TokenFromRequest(bearerToken.substring(prefix.length() + 1).trim(), false);
            }
            if (bearerToken.startsWith(prefix)) {
                return new TokenFromRequest(bearerToken.substring(prefix.length()).trim(), false);
            }
        }
        String cookieToken = authCookieHelper.readCookie(request);
        if (!StringUtils.hasText(cookieToken)) {
            return new TokenFromRequest(null, false);
        }
        if (!authCookieHelper.validateOrigin(request)) {
            return new TokenFromRequest(null, true);
        }
        return new TokenFromRequest(cookieToken, false);
    }

    private static final class TokenFromRequest {
        private final String token;
        private final boolean originCheckFailed;

        private TokenFromRequest(String token, boolean originCheckFailed) {
            this.token = token;
            this.originCheckFailed = originCheckFailed;
        }

        private String token() {
            return token;
        }

        private boolean originCheckFailed() {
            return originCheckFailed;
        }
    }

    private static String readString(Map<String, Object> body, String key) {
        if (body == null) {
            return null;
        }
        Object value = body.get(key);
        if (value == null) {
            return null;
        }
        if (!(value instanceof String text)) {
            throw new ClassCastException(key);
        }
        String trimmed = text.trim();
        return trimmed.isEmpty() ? null : trimmed;
    }

}
