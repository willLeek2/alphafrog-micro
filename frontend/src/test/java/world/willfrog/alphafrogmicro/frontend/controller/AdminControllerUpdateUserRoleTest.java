package world.willfrog.alphafrogmicro.frontend.controller;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.test.util.ReflectionTestUtils;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.ObjectProvider;
import world.willfrog.agent.platform.capability.UserCapabilityResolver;
import world.willfrog.alphafrogmicro.admin.idl.AdminService;
import world.willfrog.alphafrogmicro.common.dao.user.UserDao;
import world.willfrog.alphafrogmicro.common.service.config.ConfigProfileService;
import world.willfrog.alphafrogmicro.common.pojo.user.User;
import world.willfrog.alphafrogmicro.frontend.service.AuthService;
import world.willfrog.alphafrogmicro.frontend.service.RateLimitingService;
import world.willfrog.alphafrogmicro.frontend.service.debug.AuthObservabilityManager;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class AdminControllerUpdateUserRoleTest {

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

    private AdminController controller;

    @BeforeEach
    void setUp() {
        @SuppressWarnings("unchecked")
        ObjectProvider<ConfigProfileService> configProvider = mock(ObjectProvider.class);
        org.mockito.Mockito.lenient().when(configProvider.getIfAvailable()).thenReturn(null);
        UserCapabilityResolver resolver = new UserCapabilityResolver(new ObjectMapper(), configProvider, true, "");
        controller = new AdminController(authService, rateLimitingService, userDao, authObservabilityManager, resolver);
        ReflectionTestUtils.setField(controller, "adminService", adminService);
    }

    @Test
    void updateUserRoleWritesRoleKeyAndOverrides() {
        Authentication authentication = adminAuthentication();
        User target = new User();
        target.setUserId(9L);
        when(userDao.getUserById(9L)).thenReturn(target);
        when(userDao.updateRoleAndOverridesByUserId(9L, "strategy_backtest",
                "{\"observabilityTier\":\"extended\"}")).thenReturn(1);

        ResponseEntity<?> response = controller.updateUserRole(authentication, "9", Map.of(
                "roleKey", "strategy_backtest",
                "permissionOverridesJson", "{\"observabilityTier\":\"extended\"}"
        ));

        assertEquals(200, response.getStatusCode().value());
        @SuppressWarnings("unchecked")
        Map<String, Object> body = (Map<String, Object>) response.getBody();
        assertEquals("9", body.get("userId"));
        assertEquals("strategy_backtest", body.get("roleKey"));
        verify(userDao).updateRoleAndOverridesByUserId(9L, "strategy_backtest",
                "{\"observabilityTier\":\"extended\"}");
    }

    @Test
    void updateUserRoleAcceptsConfiguredRoleKey() {
        Authentication authentication = adminAuthentication();
        User target = new User();
        target.setUserId(9L);
        UserCapabilityResolver resolver = mock(UserCapabilityResolver.class);
        when(resolver.isKnownRoleKey("desk_research")).thenReturn(true);
        controller = new AdminController(authService, rateLimitingService, userDao, authObservabilityManager, resolver);
        ReflectionTestUtils.setField(controller, "adminService", adminService);
        when(userDao.getUserById(9L)).thenReturn(target);
        when(userDao.updateRoleAndOverridesByUserId(9L, "desk_research", null)).thenReturn(1);

        ResponseEntity<?> response = controller.updateUserRole(authentication, "9",
                Map.of("roleKey", "desk_research"));

        assertEquals(200, response.getStatusCode().value());
        verify(userDao).updateRoleAndOverridesByUserId(9L, "desk_research", null);
    }

    @Test
    void updateUserRoleRejectsUnknownRole() {
        Authentication authentication = adminAuthentication();
        User target = new User();
        target.setUserId(9L);
        when(userDao.getUserById(9L)).thenReturn(target);

        ResponseEntity<?> response = controller.updateUserRole(authentication, "9",
                Map.of("roleKey", "not_a_role"));

        assertEquals(400, response.getStatusCode().value());
        verify(userDao, never()).updateRoleAndOverridesByUserId(
                org.mockito.ArgumentMatchers.anyLong(),
                org.mockito.ArgumentMatchers.anyString(),
                org.mockito.ArgumentMatchers.any());
    }

    @Test
    void updateUserRoleOmitsOverridesKeepsExistingColumn() {
        Authentication authentication = adminAuthentication();
        User target = new User();
        target.setUserId(9L);
        target.setPermissionOverridesJson("{\"observabilityTier\":\"basic\"}");
        when(userDao.getUserById(9L)).thenReturn(target);
        when(userDao.updateRoleAndOverridesByUserId(9L, "general_research", null)).thenReturn(1);

        ResponseEntity<?> response = controller.updateUserRole(authentication, "9", Map.of());

        assertEquals(200, response.getStatusCode().value());
        @SuppressWarnings("unchecked")
        Map<String, Object> body = (Map<String, Object>) response.getBody();
        assertEquals("{\"observabilityTier\":\"basic\"}", body.get("permissionOverridesJson"));
        verify(userDao).updateRoleAndOverridesByUserId(9L, "general_research", null);
    }

    @Test
    void updateUserRoleWritesEmptyObjectWhenOverridesExplicit() {
        Authentication authentication = adminAuthentication();
        User target = new User();
        target.setUserId(9L);
        target.setPermissionOverridesJson("{\"observabilityTier\":\"basic\"}");
        when(userDao.getUserById(9L)).thenReturn(target);
        when(userDao.updateRoleAndOverridesByUserId(9L, "strategy_backtest", "{}")).thenReturn(1);

        ResponseEntity<?> response = controller.updateUserRole(authentication, "9", Map.of(
                "roleKey", "strategy_backtest",
                "permissionOverridesJson", "{}"
        ));

        assertEquals(200, response.getStatusCode().value());
        @SuppressWarnings("unchecked")
        Map<String, Object> body = (Map<String, Object>) response.getBody();
        assertEquals("{}", body.get("permissionOverridesJson"));
        verify(userDao).updateRoleAndOverridesByUserId(9L, "strategy_backtest", "{}");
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
}
