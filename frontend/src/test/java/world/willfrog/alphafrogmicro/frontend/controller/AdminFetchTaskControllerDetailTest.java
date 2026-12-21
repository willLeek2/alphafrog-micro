package world.willfrog.alphafrogmicro.frontend.controller;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import world.willfrog.alphafrogmicro.common.pojo.agent.AdminFetchTask;
import world.willfrog.alphafrogmicro.common.pojo.user.User;
import world.willfrog.alphafrogmicro.frontend.service.AdminAccessDeniedException;
import world.willfrog.alphafrogmicro.frontend.service.AdminConsoleAccess;
import world.willfrog.alphafrogmicro.frontend.service.AdminFetchTaskService;
import world.willfrog.alphafrogmicro.frontend.service.AdminUserAccessService;
import world.willfrog.alphafrogmicro.frontend.service.FetchTaskDebugService;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class AdminFetchTaskControllerDetailTest {

    @Mock
    private AdminFetchTaskService adminFetchTaskService;

    @Mock
    private AdminUserAccessService adminUserAccessService;

    @Mock
    private FetchTaskDebugService fetchTaskDebugService;

    private AdminFetchTaskController controller;

    @BeforeEach
    void setUp() {
        controller = new AdminFetchTaskController(
                adminFetchTaskService, adminUserAccessService, fetchTaskDebugService);
    }

    @Test
    void readonlyAdminDetailOmitsDebugRequestsAndDoesNotReadCache() {
        Authentication authentication = mock(Authentication.class);
        when(adminUserAccessService.resolveAdminAccess(authentication))
                .thenReturn(access(false));
        AdminFetchTask task = task("t-readonly");
        when(adminFetchTaskService.getTaskDetail("t-readonly")).thenReturn(task);
        when(adminFetchTaskService.taskDetailExtras(task)).thenReturn(Map.of("attempts", List.of()));

        ResponseEntity<?> response = controller.getTaskDetail(authentication, "t-readonly");

        assertEquals(200, response.getStatusCode().value());
        @SuppressWarnings("unchecked")
        Map<String, Object> body = (Map<String, Object>) response.getBody();
        assertFalse(body.containsKey("debugRequestsBase64"));
        verify(fetchTaskDebugService, never()).getDebugRequestsBase64(any());
    }

    @Test
    void writeAdminDetailStillReturnsDebugRequests() {
        Authentication authentication = mock(Authentication.class);
        when(adminUserAccessService.resolveAdminAccess(authentication))
                .thenReturn(access(true));
        AdminFetchTask task = task("t-write");
        when(adminFetchTaskService.getTaskDetail("t-write")).thenReturn(task);
        when(adminFetchTaskService.taskDetailExtras(task)).thenReturn(Map.of("attempts", List.of()));
        when(fetchTaskDebugService.getDebugRequestsBase64("t-write")).thenReturn("ZGVidWc=");

        ResponseEntity<?> response = controller.getTaskDetail(authentication, "t-write");

        assertEquals(200, response.getStatusCode().value());
        @SuppressWarnings("unchecked")
        Map<String, Object> body = (Map<String, Object>) response.getBody();
        assertEquals("ZGVidWc=", body.get("debugRequestsBase64"));
        verify(fetchTaskDebugService).getDebugRequestsBase64("t-write");
    }

    @Test
    void nonAdminAndInactiveStillForbidden() {
        Authentication missing = mock(Authentication.class);
        when(adminUserAccessService.resolveAdminAccess(missing))
                .thenThrow(AdminAccessDeniedException.forbidden());

        ResponseEntity<?> missingResponse = controller.getTaskDetail(missing, "t-1");
        assertEquals(403, missingResponse.getStatusCode().value());
        @SuppressWarnings("unchecked")
        Map<String, Object> missingBody = (Map<String, Object>) missingResponse.getBody();
        assertEquals("FORBIDDEN", missingBody.get("errorCode"));

        Authentication inactive = mock(Authentication.class);
        when(adminUserAccessService.resolveAdminAccess(inactive))
                .thenThrow(AdminAccessDeniedException.forbidden());
        ResponseEntity<?> inactiveResponse = controller.getTaskDetail(inactive, "t-1");
        assertEquals(403, inactiveResponse.getStatusCode().value());
        verify(fetchTaskDebugService, never()).getDebugRequestsBase64(any());
        verify(adminFetchTaskService, never()).getTaskDetail(any());
    }

    private static AdminConsoleAccess access(boolean allowAdminWrite) {
        User user = new User();
        user.setUsername(allowAdminWrite ? "write-admin" : "readonly-admin");
        user.setUserType(1127);
        user.setStatus("ACTIVE");
        return new AdminConsoleAccess(
                user,
                allowAdminWrite ? "internal_admin" : "internal_admin_readonly",
                List.of("fetch_task"),
                allowAdminWrite,
                false);
    }

    private static AdminFetchTask task(String taskUuid) {
        AdminFetchTask task = mock(AdminFetchTask.class);
        when(task.getTaskUuid()).thenReturn(taskUuid);
        when(task.getTaskName()).thenReturn("tiingo_us_window1");
        when(task.getTaskSubType()).thenReturn(0);
        when(task.getStatus()).thenReturn("FAILURE");
        when(task.getFetchedItemsCount()).thenReturn(0);
        return task;
    }
}
