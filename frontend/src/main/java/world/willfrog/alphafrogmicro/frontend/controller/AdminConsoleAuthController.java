package world.willfrog.alphafrogmicro.frontend.controller;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.apache.dubbo.config.annotation.DubboReference;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.stereotype.Controller;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import world.willfrog.agent.platform.capability.UserCapabilities;
import world.willfrog.agent.platform.capability.UserCapabilityResolver;
import world.willfrog.alphafrogmicro.admin.idl.AdminLoginRequest;
import world.willfrog.alphafrogmicro.admin.idl.AdminLoginResponse;
import world.willfrog.alphafrogmicro.admin.idl.AdminService;
import world.willfrog.alphafrogmicro.common.dao.user.UserDao;
import world.willfrog.alphafrogmicro.common.pojo.user.User;
import world.willfrog.alphafrogmicro.frontend.service.AuthService;
import world.willfrog.alphafrogmicro.frontend.service.RateLimitingService;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 统一入口登录与退出。与 {@code /admin/login} 共用同一份登录态，不签发独立会话。
 */
@Controller
@RequestMapping("/admin/console")
@RequiredArgsConstructor
@Slf4j
public class AdminConsoleAuthController {

    private static final ObjectMapper ERROR_JSON = new ObjectMapper();

    private final AuthService authService;
    private final RateLimitingService rateLimitingService;
    private final UserDao userDao;
    private final UserCapabilityResolver userCapabilityResolver;

    @DubboReference
    private AdminService adminService;

    @PostMapping("/login")
    public ResponseEntity<String> login(@RequestBody Map<String, Object> loginRequest) {
        if (!rateLimitingService.tryAcquire("auth")) {
            return error(429, "RATE_LIMITED", "Too many login attempts, please try again later");
        }
        String username;
        String password;
        try {
            username = (String) loginRequest.get("username");
            password = (String) loginRequest.get("password");
        } catch (Exception e) {
            return error(400, "INVALID_REQUEST", "Invalid request body format");
        }
        if (username == null || username.trim().isEmpty() || password == null || password.trim().isEmpty()) {
            return error(400, "INVALID_REQUEST", "Username and password are required");
        }
        if (authService.checkIfLoggedIn(username)) {
            return error(400, "USER_ALREADY_LOGGED_IN", "User already logged in");
        }
        AdminLoginResponse response = adminService.validateAdminLogin(
                AdminLoginRequest.newBuilder()
                        .setUsername(username)
                        .setPassword(password)
                        .build()
        );
        if (!response.getValid()) {
            return error(400, loginErrorCode(response.getMessage()), response.getMessage());
        }
        List<User> users = userDao.getUserByUsername(username);
        User user = users == null || users.isEmpty() ? null : users.get(0);
        UserCapabilities capabilities = user == null ? null : userCapabilityResolver.resolve(user);
        if (capabilities == null || capabilities.adminConsoleSections().isEmpty()) {
            return error(403, "CONSOLE_ACCESS_DENIED", "该账号没有统一入口访问权限");
        }
        authService.markAsLoggedIn(username);
        try {
            String token = authService.generateToken(username);
            return ResponseEntity.ok(token);
        } catch (AuthService.SessionStoreUnavailableException e) {
            log.error("统一入口登录会话存储不可用: {}", username, e);
            authService.clearOnlineMark(username);
            return error(503, "AUTH_STORE_UNAVAILABLE", "登录状态服务暂时不可用，请稍后重试");
        }
    }

    @PostMapping("/logout")
    public ResponseEntity<String> logout(Authentication authentication) {
        if (authentication == null || !authentication.isAuthenticated()) {
            return error(401, "UNAUTHORIZED", "Unauthorized");
        }
        String username = authentication.getName();
        User user = authService.getUserByUsername(username);
        if (user == null || user.getUserType() == null || user.getUserType() != 1127
                || !authService.isUserActive(user)) {
            return error(401, "UNAUTHORIZED", "Unauthorized");
        }
        if (authService.checkIfLoggedIn(username)) {
            authService.markAsLoggedOut(username);
            return ResponseEntity.ok("Admin logged out successfully");
        }
        return error(400, "INVALID_REQUEST", "Admin not logged in");
    }

    private static String loginErrorCode(String message) {
        if (message == null) {
            return "INVALID_REQUEST";
        }
        return switch (message) {
            case "User already logged in" -> "USER_ALREADY_LOGGED_IN";
            case "Admin account not found" -> "ADMIN_NOT_FOUND";
            case "Account is not an admin" -> "NOT_ADMIN";
            case "Admin account is disabled" -> "ACCOUNT_DISABLED";
            case "Invalid credentials" -> "INVALID_CREDENTIALS";
            default -> "INVALID_REQUEST";
        };
    }

    private ResponseEntity<String> error(int status, String errorCode, String message) {
        try {
            Map<String, Object> body = new HashMap<>();
            body.put("error", message == null ? "" : message);
            body.put("errorCode", errorCode);
            return ResponseEntity.status(status).body(ERROR_JSON.writeValueAsString(body));
        } catch (Exception e) {
            return ResponseEntity.status(status).body("{\"error\":\"Forbidden\",\"errorCode\":\"FORBIDDEN\"}");
        }
    }
}
