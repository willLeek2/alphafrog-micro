package world.willfrog.alphafrogmicro.frontend.service.audit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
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

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AdminAuditExportServiceTest {

    private AdminAuditExportRequestDao exportRequestDao;
    private AdminOperationAuditDao auditDao;
    private AdminOperationAuditService auditService;
    private AdminAuditExportService service;

    @TempDir
    Path tempDir;

    @BeforeEach
    void setUp() {
        exportRequestDao = mock(AdminAuditExportRequestDao.class);
        auditDao = mock(AdminOperationAuditDao.class);
        auditService = mock(AdminOperationAuditService.class);
        AdminConsoleConfig config = mock(AdminConsoleConfig.class);
        when(config.current()).thenReturn(new AdminConsoleSettings(
                180, List.of("owner"), tempDir.toString(), 24));
        service = new AdminAuditExportService(
                exportRequestDao,
                auditDao,
                auditService,
                config);
    }

    @Test
    void submitInsertsPendingRequestAndWritesAudit() {
        OffsetDateTime start = OffsetDateTime.parse("2026-01-01T00:00:00Z");
        OffsetDateTime end = OffsetDateTime.parse("2026-01-02T00:00:00Z");
        AdminAuditExportRequest created = service.submit(access("alice"), start, end, "monthly");
        assertEquals(AdminOperationActions.EXPORT_STATUS_PENDING, created.getStatus());
        assertEquals("alice", created.getApplicantUsername());
        assertEquals(true, created.getCreatedAt() != null);
        assertEquals(true, created.getUpdatedAt() != null);
        assertEquals(true, service.toMap(created).containsKey("createdAt"));
        assertEquals(true, service.toMap(created).containsKey("updatedAt"));
        verify(exportRequestDao).insert(created);
        verify(auditService).record(
                eq("1"),
                eq("alice"),
                eq(AdminOperationActions.ENTRY_CONSOLE),
                eq(AdminOperationActions.AUDIT_EXPORT_REQUEST),
                eq(AdminOperationActions.TARGET_AUDIT_EXPORT),
                eq(created.getRequestId()),
                eq(AdminOperationActions.RESULT_SUCCESS),
                any());
    }

    @Test
    void submitRejectsInvalidRange() {
        OffsetDateTime start = OffsetDateTime.parse("2026-01-02T00:00:00Z");
        OffsetDateTime end = OffsetDateTime.parse("2026-01-01T00:00:00Z");
        assertThrows(FetchApiException.class, () -> service.submit(access("alice"), start, end, "bad"));
        verify(exportRequestDao, never()).insert(any());
    }

    @Test
    void approveRequiresWhitelist() {
        AdminAccessDeniedException denied = assertThrows(
                AdminAccessDeniedException.class,
                () -> service.approve(access("alice"), "req-1"));
        assertEquals("FORBIDDEN", denied.errorCode());
    }

    @Test
    void approveWritesFileAndTwoAuditRows() {
        AdminAuditExportRequest pending = pendingRequest(OffsetDateTime.parse("2026-11-01T00:00:00Z"));
        when(exportRequestDao.findByRequestId("req-1")).thenReturn(pending);
        when(auditDao.listByCreatedRange(any(), any())).thenReturn(List.of());

        AdminAuditExportRequest approved = service.approve(access("owner"), "req-1");
        assertEquals(AdminOperationActions.EXPORT_STATUS_APPROVED, approved.getStatus());
        verify(exportRequestDao).updateReview(pending);
        verify(auditService).record(
                eq("1"),
                eq("owner"),
                eq(AdminOperationActions.ENTRY_CONSOLE),
                eq(AdminOperationActions.AUDIT_EXPORT_APPROVE),
                eq(AdminOperationActions.TARGET_AUDIT_EXPORT),
                eq("req-1"),
                eq(AdminOperationActions.RESULT_SUCCESS),
                any());
        verify(auditService).record(
                eq("8"),
                eq("alice"),
                eq(AdminOperationActions.ENTRY_CONSOLE),
                eq(AdminOperationActions.EXPORT_DATA),
                eq(AdminOperationActions.TARGET_AUDIT_EXPORT),
                eq("req-1"),
                eq(AdminOperationActions.RESULT_SUCCESS),
                any());
    }

    @Test
    void approveRejectsRangeOlderThanRetention() {
        AdminAuditExportRequest pending = pendingRequest(OffsetDateTime.parse("2020-01-01T00:00:00Z"));
        when(exportRequestDao.findByRequestId("req-old")).thenReturn(pending);

        FetchApiException error = assertThrows(
                FetchApiException.class,
                () -> service.approve(access("owner"), "req-old"));
        assertEquals("INVALID_REQUEST", error.getErrorCode());
        verify(exportRequestDao, never()).updateReview(any());
        verify(auditService, never()).record(any(), any(), any(), any(), any(), any(), any(), any());
    }

    @Test
    void rejectWritesDeniedAudit() {
        AdminAuditExportRequest pending = pendingRequest(OffsetDateTime.parse("2026-11-01T00:00:00Z"));
        when(exportRequestDao.findByRequestId("req-1")).thenReturn(pending);

        AdminAuditExportRequest rejected = service.reject(access("owner"), "req-1", "out of scope");
        assertEquals(AdminOperationActions.EXPORT_STATUS_REJECTED, rejected.getStatus());
        verify(exportRequestDao).updateReview(pending);
        verify(auditService).record(
                eq("1"),
                eq("owner"),
                eq(AdminOperationActions.ENTRY_CONSOLE),
                eq(AdminOperationActions.AUDIT_EXPORT_REJECT),
                eq(AdminOperationActions.TARGET_AUDIT_EXPORT),
                eq("req-1"),
                eq(AdminOperationActions.RESULT_DENIED),
                any());
    }

    @Test
    void listShowsAllToApproverAndOwnRequestsToApplicant() {
        AdminConsoleAccess applicant = access("alice");
        AdminConsoleAccess approver = access("owner");
        service.list(applicant, 1, 20);
        verify(exportRequestDao).listByApplicant("alice", 20, 0);
        service.list(approver, 1, 20);
        verify(exportRequestDao).listRecent(20, 0);
    }

    @Test
    void downloadIsLimitedToApplicantAndApprover() {
        AdminAuditExportRequest approved = pendingRequest(OffsetDateTime.parse("2026-11-01T00:00:00Z"));
        approved.setStatus(AdminOperationActions.EXPORT_STATUS_APPROVED);
        approved.setFilePath(tempDir.resolve("audit-export-req-1.csv").toString());
        approved.setFileExpiresAt(OffsetDateTime.now().plusHours(1));
        when(exportRequestDao.findByRequestId("req-1")).thenReturn(approved);

        AdminAccessDeniedException denied = assertThrows(
                AdminAccessDeniedException.class,
                () -> service.requireDownloadable(access("other"), "req-1"));
        assertEquals("FORBIDDEN", denied.errorCode());
        assertEquals(approved, service.requireDownloadable(access("alice"), "req-1"));
        assertEquals(approved, service.requireDownloadable(access("owner"), "req-1"));
    }

    @Test
    void downloadIsRejectedWhenStatusIsNotApprovedEvenIfFilePathExists() {
        AdminAuditExportRequest pending = pendingRequest(OffsetDateTime.parse("2026-11-01T00:00:00Z"));
        pending.setFilePath(tempDir.resolve("audit-export-req-1.csv").toString());
        pending.setFileExpiresAt(OffsetDateTime.now().plusHours(1));
        when(exportRequestDao.findByRequestId("req-1")).thenReturn(pending);

        FetchApiException pendingError = assertThrows(
                FetchApiException.class,
                () -> service.requireDownloadable(access("alice"), "req-1"));
        assertEquals("INVALID_REQUEST", pendingError.getErrorCode());

        pending.setStatus(AdminOperationActions.EXPORT_STATUS_REJECTED);
        FetchApiException rejectedError = assertThrows(
                FetchApiException.class,
                () -> service.requireDownloadable(access("alice"), "req-1"));
        assertEquals("INVALID_REQUEST", rejectedError.getErrorCode());
    }

    @Test
    void approveDeletesWrittenFileWhenAuditRecordFailsAfterWrite() throws Exception {
        AdminAuditExportRequest pending = pendingRequest(OffsetDateTime.parse("2026-11-01T00:00:00Z"));
        when(exportRequestDao.findByRequestId("req-1")).thenReturn(pending);
        when(auditDao.listByCreatedRange(any(), any())).thenReturn(List.of());
        doThrow(new RuntimeException("audit insert failed"))
                .when(auditService)
                .record(any(), any(), any(), any(), any(), any(), any(), any());

        Path written = tempDir.resolve("audit-export-req-1.csv");
        TransactionSynchronizationManager.initSynchronization();
        try {
            assertThrows(RuntimeException.class, () -> service.approve(access("owner"), "req-1"));
            assertEquals(true, Files.exists(written));
            for (TransactionSynchronization sync : TransactionSynchronizationManager.getSynchronizations()) {
                sync.afterCompletion(TransactionSynchronization.STATUS_ROLLED_BACK);
            }
            assertEquals(false, Files.exists(written));
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    private static AdminAuditExportRequest pendingRequest(OffsetDateTime rangeStart) {
        AdminAuditExportRequest request = new AdminAuditExportRequest();
        request.setRequestId("req-1");
        request.setApplicantId("8");
        request.setApplicantUsername("alice");
        request.setRangeStart(rangeStart);
        request.setRangeEnd(rangeStart.plusDays(1));
        request.setReason("check");
        request.setStatus(AdminOperationActions.EXPORT_STATUS_PENDING);
        return request;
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
