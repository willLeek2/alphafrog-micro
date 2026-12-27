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
import world.willfrog.alphafrogmicro.common.pojo.agent.AdminOperationActions;
import world.willfrog.alphafrogmicro.common.pojo.user.User;
import world.willfrog.alphafrogmicro.frontend.service.AdminAccessDeniedException;
import world.willfrog.alphafrogmicro.frontend.service.AdminConsoleAccess;
import world.willfrog.alphafrogmicro.frontend.service.AdminUserAccessService;
import world.willfrog.alphafrogmicro.frontend.service.audit.AdminOperationAuditService;
import world.willfrog.alphafrogmicro.frontend.service.trace.AgentRunTraceQueryException;
import world.willfrog.alphafrogmicro.frontend.service.trace.AgentRunTraceReadService;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

@ExtendWith(MockitoExtension.class)
class AdminConsoleRunTraceControllerTest {

    @Mock
    private AdminUserAccessService adminUserAccessService;
    @Mock
    private AgentRunTraceReadService agentRunTraceReadService;
    @Mock
    private AdminOperationAuditService adminOperationAuditService;

    private AdminConsoleRunTraceController controller;

    @BeforeEach
    void setUp() {
        controller = new AdminConsoleRunTraceController(
                adminUserAccessService, agentRunTraceReadService, adminOperationAuditService);
    }

    @AfterEach
    void clearRequest() {
        RequestContextHolder.resetRequestAttributes();
    }

    @Test
    void thinkingTrueForOrdinaryAdminDeniedBeforeQuery() {
        Authentication authentication = mock(Authentication.class);
        AdminConsoleAccess access = access("internal_admin_readonly");
        doReturn(access).when(adminUserAccessService)
                .requireConsoleRead(authentication, RoleCapabilityDefaults.SECTION_RUN_TRACE);
        MockHttpServletRequest request = request("GET", "/admin/console/agent-runs/run-1/trace-call");
        request.setParameter("traceId", "call-1");
        request.setParameter("includeThinking", "true");

        ResponseEntity<?> response = controller.traceCall(authentication, "run-1", request);

        assertEquals(403, response.getStatusCode().value());
        assertEquals(Map.of("error", "当前角色不能查看推理文本", "errorCode", "THINKING_NOT_ALLOWED"),
                response.getBody());
        verify(adminUserAccessService).auditReadDenied(access);
        verifyNoInteractions(agentRunTraceReadService);
        verify(adminOperationAuditService, never()).record(
                any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void missingReadPoolReturnsUnavailable() {
        Authentication authentication = mock(Authentication.class);
        AdminConsoleAccess access = access("internal_admin");
        doReturn(access).when(adminUserAccessService)
                .requireConsoleRead(authentication, RoleCapabilityDefaults.SECTION_RUN_TRACE);
        doThrow(AgentRunTraceQueryException.readUnavailable("运行轨迹只读连接未配置"))
                .when(agentRunTraceReadService)
                .listRuns(isNull(), isNull(), anyLong(), anyLong(), anyLong(), isNull(), anyBoolean());
        MockHttpServletRequest request = request("GET", "/admin/console/agent-runs");

        try {
            controller.list(authentication, request);
        } catch (AgentRunTraceQueryException error) {
            ResponseEntity<Map<String, Object>> mapped = controller.handleQuery(error);
            assertEquals(503, mapped.getStatusCode().value());
            assertEquals("TRACE_READ_UNAVAILABLE", mapped.getBody().get("errorCode"));
        }
        verifyNoInteractions(adminOperationAuditService);
    }

    @Test
    @SuppressWarnings("unchecked")
    void ordinaryAdminSummaryAuditsMetadataOnly() {
        Authentication authentication = mock(Authentication.class);
        AdminConsoleAccess access = access("internal_admin_readonly");
        doReturn(access).when(adminUserAccessService)
                .requireConsoleRead(authentication, RoleCapabilityDefaults.SECTION_RUN_TRACE);
        Map<String, Object> payload = Map.of(
                "run", Map.of("runId", "run-1", "bodyUnavailableReason", "REDACTED_BY_ROLE"),
                "canViewTraceBodies", false);
        doReturn(payload).when(agentRunTraceReadService).getSummary("run-1", false);
        request("GET", "/admin/console/agent-runs/run-1");

        ResponseEntity<?> response = controller.summary(authentication, "run-1");

        assertEquals(200, response.getStatusCode().value());
        Map<String, Object> body = (Map<String, Object>) response.getBody();
        assertEquals(false, body.get("canViewTraceBodies"));
        verify(adminOperationAuditService).record(
                eq(""),
                eq("ops"),
                eq(AdminOperationActions.ENTRY_CONSOLE),
                eq(AdminOperationActions.RUN_TRACE_VIEW),
                eq(AdminOperationActions.TARGET_AGENT_RUN),
                eq("run-1"),
                eq(AdminOperationActions.RESULT_SUCCESS),
                eq(Map.of("bodyAccess", "METADATA_ONLY")));
    }

    @Test
    void duplicateBooleanIsInvalidArgument() {
        Authentication authentication = mock(Authentication.class);
        AdminConsoleAccess access = access("internal_admin");
        doReturn(access).when(adminUserAccessService)
                .requireConsoleRead(authentication, RoleCapabilityDefaults.SECTION_RUN_TRACE);
        MockHttpServletRequest request = request("GET", "/admin/console/agent-runs");
        request.addParameter("traceIncomplete", "true");
        request.addParameter("traceIncomplete", "false");

        try {
            controller.list(authentication, request);
        } catch (AgentRunTraceQueryException error) {
            assertEquals("INVALID_ARGUMENT", error.errorCode());
            assertEquals(400, error.httpStatus());
        }
        verifyNoInteractions(agentRunTraceReadService);
    }

    @Test
    void highestAdminCanViewBodiesUsesRawRoleKey() {
        User user = new User();
        user.setRoleKey("internal_admin");
        AdminConsoleAccess access = new AdminConsoleAccess(
                user, "internal_admin_readonly", List.of(RoleCapabilityDefaults.SECTION_RUN_TRACE), false, true);
        assertEquals(true, AdminConsoleRunTraceController.canViewTraceBodies(access));
        user.setRoleKey(" internal_admin");
        assertEquals(false, AdminConsoleRunTraceController.canViewTraceBodies(access));
        user.setRoleKey("internal_admin_readonly");
        assertEquals(false, AdminConsoleRunTraceController.canViewTraceBodies(access));
        assertEquals(false, AdminConsoleRunTraceController.canViewTraceBodies(null));
    }

    private static AdminConsoleAccess access(String roleKey) {
        User user = new User();
        user.setUsername("ops");
        user.setUserType(1127);
        user.setStatus("ACTIVE");
        user.setRoleKey(roleKey);
        return new AdminConsoleAccess(
                user, "internal_admin", List.of(RoleCapabilityDefaults.SECTION_RUN_TRACE), true, true);
    }

    private static MockHttpServletRequest request(String method, String path) {
        MockHttpServletRequest request = new MockHttpServletRequest(method, path);
        request.setRequestURI(path);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request));
        return request;
    }
}
