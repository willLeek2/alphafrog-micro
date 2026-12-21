package world.willfrog.alphafrogmicro.frontend.controller;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.Map;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.ResponseEntity;
import org.springframework.test.util.ReflectionTestUtils;
import world.willfrog.agent.platform.capability.UserCapabilityResolver;
import world.willfrog.alphafrogmicro.admin.idl.AdminLoginResponse;
import world.willfrog.alphafrogmicro.admin.idl.AdminService;
import world.willfrog.alphafrogmicro.common.dao.user.UserDao;
import world.willfrog.alphafrogmicro.frontend.service.AdminUserAccessService;
import world.willfrog.alphafrogmicro.frontend.service.AuthService;
import world.willfrog.alphafrogmicro.frontend.service.RateLimitingService;
import world.willfrog.alphafrogmicro.frontend.service.debug.AuthObservabilityManager;

@ExtendWith(MockitoExtension.class)
class AdminControllerLoginTest {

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
    }

    @Test
    void loginClearsOnlineMarkAndReturns503WhenSessionStoreUnavailable() {
        when(rateLimitingService.tryAcquire("auth")).thenReturn(true);
        when(authService.checkIfLoggedIn("admin")).thenReturn(false);
        when(adminService.validateAdminLogin(any())).thenReturn(
                AdminLoginResponse.newBuilder().setValid(true).setMessage("ok").build());
        when(authService.generateToken("admin"))
                .thenThrow(new AuthService.SessionStoreUnavailableException("redis down"));

        ResponseEntity<String> response = controller.login(Map.of(
                "username", "admin",
                "password", "AdminPass1"));

        assertEquals(503, response.getStatusCode().value());
        assertTrue(response.getBody().contains("登录状态服务暂时不可用，请稍后重试"));
        assertTrue(response.getBody().contains("\"errorCode\":\"AUTH_STORE_UNAVAILABLE\""));
        verify(authService).markAsLoggedIn("admin");
        verify(authService).clearOnlineMark("admin");
    }
}
