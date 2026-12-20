package world.willfrog.alphafrogmicro.frontend.service.audit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import world.willfrog.alphafrogmicro.common.dao.agent.AdminAuditExportRequestDao;
import world.willfrog.alphafrogmicro.common.dao.agent.AdminOperationAuditDao;
import world.willfrog.alphafrogmicro.common.pojo.agent.AdminAuditExportRequest;
import world.willfrog.alphafrogmicro.common.pojo.agent.AdminOperationActions;
import world.willfrog.alphafrogmicro.common.pojo.user.User;
import world.willfrog.alphafrogmicro.frontend.config.AdminConsoleConfig;
import world.willfrog.alphafrogmicro.frontend.config.AdminConsoleSettings;
import world.willfrog.alphafrogmicro.frontend.service.AdminAccessDeniedException;
import world.willfrog.alphafrogmicro.frontend.service.AdminConsoleAccess;
import world.willfrog.alphafrogmicro.frontend.service.FetchApiException;

import java.time.OffsetDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AdminAuditExportServiceTest {

    private AdminAuditExportRequestDao exportRequestDao;
    private AdminOperationAuditService auditService;
    private AdminAuditExportService service;

    @BeforeEach
    void setUp() {
        exportRequestDao = mock(AdminAuditExportRequestDao.class);
        auditService = mock(AdminOperationAuditService.class);
        AdminConsoleConfig config = mock(AdminConsoleConfig.class);
        when(config.current()).thenReturn(new AdminConsoleSettings(
                180, List.of("owner"), "audit-exports", 24));
        service = new AdminAuditExportService(
                exportRequestDao,
                mock(AdminOperationAuditDao.class),
                auditService,
                config);
    }

    @Test
    void submitInsertsPendingRequest() {
        OffsetDateTime start = OffsetDateTime.parse("2026-01-01T00:00:00Z");
        OffsetDateTime end = OffsetDateTime.parse("2026-01-02T00:00:00Z");
        AdminAuditExportRequest created = service.submit(access("alice"), start, end, "monthly");
        assertEquals(AdminOperationActions.EXPORT_STATUS_PENDING, created.getStatus());
        assertEquals("alice", created.getApplicantUsername());
        verify(exportRequestDao).insert(created);
    }

    @Test
    void submitRejectsInvalidRange() {
        OffsetDateTime start = OffsetDateTime.parse("2026-01-02T00:00:00Z");
        OffsetDateTime end = OffsetDateTime.parse("2026-01-01T00:00:00Z");
        assertThrows(FetchApiException.class, () -> service.submit(access("alice"), start, end, "bad"));
    }

    @Test
    void approveRequiresWhitelist() {
        AdminAccessDeniedException denied = assertThrows(
                AdminAccessDeniedException.class,
                () -> service.approve(access("alice"), "req-1"));
        assertEquals("FORBIDDEN", denied.errorCode());
    }

    private static AdminConsoleAccess access(String username) {
        User user = new User();
        user.setUserId(1L);
        user.setUsername(username);
        user.setUserType(1127);
        user.setStatus("ACTIVE");
        return new AdminConsoleAccess(user, "internal_admin", List.of("fetch_task"), true, true);
    }
}
