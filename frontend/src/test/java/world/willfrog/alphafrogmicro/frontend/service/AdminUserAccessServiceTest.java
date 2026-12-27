package world.willfrog.alphafrogmicro.frontend.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.AfterEach;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.core.Authentication;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import world.willfrog.agent.platform.capability.RoleCapabilityDefaults;
import world.willfrog.agent.platform.capability.UserCapabilityResolver;
import world.willfrog.alphafrogmicro.common.dao.user.UserDao;
import world.willfrog.alphafrogmicro.common.pojo.agent.AdminOperationActions;
import world.willfrog.alphafrogmicro.common.pojo.user.User;
import world.willfrog.alphafrogmicro.common.service.config.ConfigProfileService;
import world.willfrog.alphafrogmicro.frontend.service.audit.AdminOperationAuditService;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AdminUserAccessServiceTest {

    private final UserDao userDao = mock(UserDao.class);
    private final AdminOperationAuditService auditService = mock(AdminOperationAuditService.class);
    private AdminUserAccessService service;

    @BeforeEach
    void setUp() {
        @SuppressWarnings("unchecked")
        ObjectProvider<ConfigProfileService> provider = mock(ObjectProvider.class);
        when(provider.getIfAvailable()).thenReturn(null);
        UserCapabilityResolver resolver = new UserCapabilityResolver(new ObjectMapper(), provider, true, "");
        service = new AdminUserAccessService(userDao, resolver, auditService);
        MockHttpServletRequest request = new MockHttpServletRequest("POST", "/admin/fetch-jobs");
        request.setRequestURI("/admin/fetch-jobs");
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
    }

    @AfterEach
    void clearRequest() {
        RequestContextHolder.resetRequestAttributes();
    }

    @Test
    void activeAdminIsAccepted() {
        Authentication authentication = authentication("admin");
        when(userDao.getUserByUsername("admin")).thenReturn(List.of(user(1127, "ACTIVE", "internal_admin")));

        assertTrue(service.isActiveAdmin(authentication));
        AdminConsoleAccess access = service.requireAdminWrite(authentication);
        assertTrue(access.allowAdminWrite());
        assertEquals(RoleCapabilityDefaults.ALL_ADMIN_CONSOLE_SECTIONS, access.adminConsoleSections());
    }

    @Test
    void emptyStatusIsTreatedAsDisabled() {
        Authentication blank = authentication("blank");
        when(userDao.getUserByUsername("blank")).thenReturn(List.of(user(1127, "", "internal_admin")));
        assertFalse(service.isActiveAdmin(blank));

        Authentication missing = authentication("missing");
        when(userDao.getUserByUsername("missing")).thenReturn(List.of(user(1127, null, "internal_admin")));
        assertFalse(service.isActiveAdmin(missing));
    }

    @Test
    void updateRoleAndOverridesDelegatesToUserDao() {
        when(userDao.updateRoleAndOverridesByUserId(8L, "info_collection", "{}")).thenReturn(1);
        assertEquals(1, service.updateRoleAndOverrides(8L, "info_collection", "{}"));
    }

    @Test
    void missingNormalOrInactiveUserIsRejected() {
        assertFalse(service.isActiveAdmin(null));

        Authentication normal = authentication("normal");
        when(userDao.getUserByUsername("normal")).thenReturn(List.of(user(1, "ACTIVE", "general_research")));
        assertFalse(service.isActiveAdmin(normal));

        Authentication inactive = authentication("inactive");
        when(userDao.getUserByUsername("inactive")).thenReturn(List.of(user(1127, "DISABLED", "internal_admin")));
        assertFalse(service.isActiveAdmin(inactive));
    }

    @Test
    void readonlyAdminCanReadFetchTaskButWriteIsDeniedAndAudited() {
        Authentication authentication = authentication("reader");
        User reader = user(1127, "ACTIVE", "internal_admin_readonly");
        when(userDao.getUserByUsername("reader")).thenReturn(List.of(reader));

        AdminConsoleAccess read = service.requireConsoleRead(authentication, RoleCapabilityDefaults.SECTION_FETCH_TASK);
        assertFalse(read.allowAdminWrite());
        assertEquals(RoleCapabilityDefaults.READONLY_ADMIN_CONSOLE_SECTIONS, read.adminConsoleSections());
        AdminConsoleAccess trace = service.requireConsoleRead(authentication, RoleCapabilityDefaults.SECTION_RUN_TRACE);
        assertEquals(RoleCapabilityDefaults.READONLY_ADMIN_CONSOLE_SECTIONS, trace.adminConsoleSections());

        AdminAccessDeniedException denied = assertThrows(
                AdminAccessDeniedException.class,
                () -> service.requireAdminWrite(authentication));
        assertEquals("WRITE_DENIED", denied.errorCode());
        verify(auditService).recordWriteDenied(
                reader,
                AdminOperationActions.FETCH_JOB_CREATE,
                AdminOperationActions.TARGET_FETCH_JOB,
                "");
    }

    @Test
    void readonlyAdminCannotOpenUnassignedConsoleSection() {
        Authentication authentication = authentication("reader");
        when(userDao.getUserByUsername("reader"))
                .thenReturn(List.of(user(1127, "ACTIVE", "internal_admin_readonly")));

        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/admin/overall");
        request.setRequestURI("/admin/overall");
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));

        AdminAccessDeniedException denied = assertThrows(
                AdminAccessDeniedException.class,
                () -> service.requireConsoleRead(authentication, RoleCapabilityDefaults.SECTION_OPS_OVERVIEW));
        assertEquals("CONSOLE_ACCESS_DENIED", denied.errorCode());
        verify(auditService).recordReadDenied(
                org.mockito.ArgumentMatchers.any(User.class),
                org.mockito.ArgumentMatchers.eq("GET /admin/overall"),
                org.mockito.ArgumentMatchers.eq(""),
                org.mockito.ArgumentMatchers.eq(""));
    }

    private static Authentication authentication(String username) {
        Authentication authentication = mock(Authentication.class);
        when(authentication.isAuthenticated()).thenReturn(true);
        when(authentication.getName()).thenReturn(username);
        return authentication;
    }

    private static User user(int userType, String status, String roleKey) {
        User user = new User();
        user.setUserId(7L);
        user.setUsername("u" + userType);
        user.setUserType(userType);
        user.setStatus(status);
        user.setRoleKey(roleKey);
        return user;
    }
}
