package world.willfrog.alphafrogmicro.frontend.controller;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.ResponseEntity;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.security.core.Authentication;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import world.willfrog.agent.platform.capability.RoleCapabilityDefaults;
import world.willfrog.alphafrogmicro.common.pojo.user.User;
import world.willfrog.alphafrogmicro.frontend.service.AdminAccessDeniedException;
import world.willfrog.alphafrogmicro.frontend.service.AdminConsoleAccess;
import world.willfrog.alphafrogmicro.frontend.service.AdminUserAccessService;
import world.willfrog.alphafrogmicro.frontend.service.audit.AdminAuditExportService;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

@ExtendWith(MockitoExtension.class)
class AdminConsoleAuditExportControllerTest {

    @Mock
    private AdminUserAccessService adminUserAccessService;
    @Mock
    private AdminAuditExportService adminAuditExportService;

    private AdminConsoleAuditExportController controller;

    @BeforeEach
    void setUp() {
        controller = new AdminConsoleAuditExportController(adminUserAccessService, adminAuditExportService);
        MockHttpServletRequest request = new MockHttpServletRequest("GET", "/admin/console/audit-exports/req-1/file");
        request.setRequestURI("/admin/console/audit-exports/req-1/file");
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
    }

    @AfterEach
    void clearRequest() {
        RequestContextHolder.resetRequestAttributes();
    }

    @Test
    void downloadDeniedForNonApplicantReturnsForbidden() {
        Authentication authentication = mock(Authentication.class);
        AdminConsoleAccess access = consoleAccess("other");
        doReturn(access).when(adminUserAccessService)
                .requireConsoleRead(authentication, RoleCapabilityDefaults.SECTION_FETCH_TASK);
        doThrow(AdminAccessDeniedException.forbidden()).when(adminAuditExportService)
                .requireDownloadable(access, "req-1");

        ResponseEntity<?> response = controller.download(authentication, "req-1");

        assertEquals(403, response.getStatusCode().value());
        assertEquals(Map.of("error", "Forbidden", "errorCode", "FORBIDDEN"), response.getBody());
        verify(adminUserAccessService).auditReadDenied(access);
    }

    private static AdminConsoleAccess consoleAccess(String username) {
        User user = new User();
        user.setUsername(username);
        user.setUserType(1127);
        user.setStatus("ACTIVE");
        return new AdminConsoleAccess(
                user, "internal_admin_readonly", List.of(RoleCapabilityDefaults.SECTION_FETCH_TASK), false, true);
    }
}
