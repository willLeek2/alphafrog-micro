package world.willfrog.alphafrogmicro.frontend.controller;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.lenient;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.test.util.ReflectionTestUtils;
import world.willfrog.agent.platform.capability.UserCapabilityResolver;
import world.willfrog.alphafrogmicro.admin.idl.AdminActionResponse;
import world.willfrog.alphafrogmicro.admin.idl.AdminCreateRequest;
import world.willfrog.alphafrogmicro.admin.idl.AdminService;
import world.willfrog.alphafrogmicro.common.dao.user.UserDao;
import world.willfrog.alphafrogmicro.common.pojo.user.User;
import world.willfrog.alphafrogmicro.frontend.service.AdminAccessDeniedException;
import world.willfrog.alphafrogmicro.frontend.service.AdminConsoleAccess;
import world.willfrog.alphafrogmicro.frontend.service.AdminUserAccessService;
import world.willfrog.alphafrogmicro.frontend.service.AuthService;
import world.willfrog.alphafrogmicro.frontend.service.RateLimitingService;
import world.willfrog.alphafrogmicro.frontend.service.debug.AuthObservabilityManager;

/**
 * 创建管理员的控制器入口：调用者必须已经是管理员。
 * 控制器原样转发登录密码，不在这里补另一个密码。
 */
@ExtendWith(MockitoExtension.class)
class AdminControllerCreateAdminTest {

    private static final String TEST_MAGIC_PASSWORD = "test-magic-password";
    private static final String STRONG_PASSWORD = "GoodPass1";

    @Mock
    private AuthService authService;
    @Mock
    private RateLimitingService rateLimitingService;
    @Mock
    private UserDao userDao;
    @Mock
    private AuthObservabilityManager authObservabilityManager;
    @Mock
    private AdminService adminService;
    @Mock
    private UserCapabilityResolver userCapabilityResolver;
    @Mock
    private AdminUserAccessService adminUserAccessService;

    private AdminController controller;

    @BeforeEach
    void setUp() {
        controller = new AdminController(authService, rateLimitingService, userDao, authObservabilityManager, userCapabilityResolver, adminUserAccessService);
        ReflectionTestUtils.setField(controller, "adminService", adminService);
        stubAdminAccess();
    }

    @Test
    void create_rejectsUnauthenticatedCallerAndDoesNotCreateAdmin() {
        ResponseEntity<String> response = controller.create(null, createBody(STRONG_PASSWORD));

        assertEquals(403, response.getStatusCode().value());
        assertTrue(response.getBody().contains("\"errorCode\":\"FORBIDDEN\""));
        verify(adminService, never()).createAdmin(any());
    }

    @Test
    void create_rejectsAuthenticatedNonAdminAndDoesNotCreateAdmin() {
        Authentication authentication = mock(Authentication.class);
        when(authentication.isAuthenticated()).thenReturn(true);
        when(authentication.getName()).thenReturn("normal-user");
        User user = new User();
        user.setUserType(1);
        user.setStatus("ACTIVE");
        when(userDao.getUserByUsername("normal-user")).thenReturn(List.of(user));

        ResponseEntity<String> response = controller.create(authentication, createBody(STRONG_PASSWORD));

        assertEquals(403, response.getStatusCode().value());
        assertTrue(response.getBody().contains("\"errorCode\":\"FORBIDDEN\""));
        verify(adminService, never()).createAdmin(any());
    }

    @Test
    void create_adminForwardsSubmittedPasswordWithoutReplacement() {
        when(rateLimitingService.tryAcquire("auth")).thenReturn(true);
        when(adminService.createAdmin(any())).thenReturn(AdminActionResponse.newBuilder()
                .setSuccess(false)
                .setMessage("rejected")
                .build());
        Authentication authentication = adminAuthentication();

        for (String password : List.of("", "        ", "password")) {
            ResponseEntity<String> response = controller.create(authentication, createBody(password));
            assertEquals(400, response.getStatusCode().value());
        }

        ArgumentCaptor<AdminCreateRequest> captor = ArgumentCaptor.forClass(AdminCreateRequest.class);
        verify(adminService, times(3)).createAdmin(captor.capture());
        assertEquals(List.of("", "        ", "password"),
                captor.getAllValues().stream().map(AdminCreateRequest::getPassword).toList());
    }

    @Test
    void create_adminCanRequestAnotherAdminWithTheSubmittedPassword() {
        when(rateLimitingService.tryAcquire("auth")).thenReturn(true);
        when(adminService.createAdmin(any())).thenReturn(AdminActionResponse.newBuilder()
                .setSuccess(true)
                .setMessage("Admin created successfully")
                .build());

        ResponseEntity<String> response = controller.create(adminAuthentication(), createBody(STRONG_PASSWORD));

        assertEquals(200, response.getStatusCode().value());
        assertEquals("Admin created successfully", response.getBody());
        ArgumentCaptor<AdminCreateRequest> captor = ArgumentCaptor.forClass(AdminCreateRequest.class);
        verify(adminService).createAdmin(captor.capture());
        AdminCreateRequest request = captor.getValue();
        assertEquals("second-admin", request.getUsername());
        assertEquals(STRONG_PASSWORD, request.getPassword());
        assertEquals("second-admin@example.com", request.getEmail());
        assertEquals(TEST_MAGIC_PASSWORD, request.getMagicPassword());
    }

    private void stubAdminAccess() {
        lenient().when(adminUserAccessService.isActiveAdmin(any())).thenAnswer(invocation -> {
            Authentication authentication = invocation.getArgument(0);
            if (authentication == null || !authentication.isAuthenticated()) {
                return false;
            }
            List<User> users = userDao.getUserByUsername(authentication.getName());
            if (users == null || users.isEmpty()) {
                return false;
            }
            Integer userType = users.get(0).getUserType();
            return userType != null && userType == 1127;
        });
        lenient().when(adminUserAccessService.requireAdminWrite(any())).thenAnswer(invocation -> {
            Authentication authentication = invocation.getArgument(0);
            if (!Boolean.TRUE.equals(adminUserAccessService.isActiveAdmin(authentication))) {
                throw AdminAccessDeniedException.forbidden();
            }
            User user = userDao.getUserByUsername(authentication.getName()).get(0);
            return new AdminConsoleAccess(user, "internal_admin", List.of("fetch_task"), true, false);
        });
    }

    private Authentication adminAuthentication() {
        Authentication authentication = mock(Authentication.class);
        when(authentication.isAuthenticated()).thenReturn(true);
        when(authentication.getName()).thenReturn("admin-user");
        User user = new User();
        user.setUserType(1127);
        user.setStatus("ACTIVE");
        when(userDao.getUserByUsername("admin-user")).thenReturn(List.of(user));
        return authentication;
    }

    private Map<String, Object> createBody(String password) {
        Map<String, Object> body = new HashMap<>();
        body.put("username", "second-admin");
        body.put("password", password);
        body.put("email", "second-admin@example.com");
        body.put("magic_password", TEST_MAGIC_PASSWORD);
        return body;
    }
}
