package world.willfrog.alphafrogmicro.frontend.service.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.agent.platform.entity.WorkspaceArchiveVersion;
import world.willfrog.alphafrogmicro.agent.idl.SignWorkspaceArchiveGetRequest;
import world.willfrog.alphafrogmicro.agent.idl.SignWorkspaceArchiveGetResponse;
import world.willfrog.alphafrogmicro.agent.idl.WorkspaceArchiveSignService;
import world.willfrog.alphafrogmicro.common.dao.agent.AdminAuditLogDao;
import world.willfrog.alphafrogmicro.common.dao.agent.WorkspaceArchiveQueryDao;
import world.willfrog.alphafrogmicro.common.pojo.agent.AdminAuditLog;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class WorkspaceArchiveWebServiceTest {

    private final WorkspaceArchiveQueryDao dao = mock(WorkspaceArchiveQueryDao.class);
    private final AdminAuditLogDao audits = mock(AdminAuditLogDao.class);
    private final WorkspaceArchiveSignService signService = mock(WorkspaceArchiveSignService.class);
    private final WorkspaceArchiveWebService service =
            new WorkspaceArchiveWebService(dao, audits, new ObjectMapper());

    @BeforeEach
    void bindSigner() {
        ReflectionTestUtils.setField(service, "archiveSignService", signService);
    }

    @Test
    void listForUserUsesLogicalWorkspaceAndOmitsDownloadUrl() {
        AgentRun run = new AgentRun();
        run.setId("run-1");
        run.setUserId("user-1");
        run.setExt("{\"workspace_restore_logical_workspace_id\":\"aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa\"}");
        when(dao.findOwnedVisibleRun("run-1", "user-1")).thenReturn(run);
        WorkspaceArchiveVersion version = sampleVersion("READY", "soft-limit");
        version.setSoftLimitExceeded(true);
        version.setSkippedEntries("[\"fifo:pipe\"]");
        when(dao.listByLogicalWorkspaceId("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa", "user-1"))
                .thenReturn(List.of(version));

        Map<String, Object> payload = service.listForUser("user-1", "run-1");

        assertEquals("run-1", payload.get("runId"));
        assertEquals("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa", payload.get("logicalWorkspaceId"));
        assertEquals(WorkspaceArchiveWebService.ARCHIVE_HINT, payload.get("hint"));
        assertFalse(payload.containsKey("url"));
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> versions = (List<Map<String, Object>>) payload.get("versions");
        Map<String, Object> item = versions.get(0);
        assertEquals("11111111-1111-1111-1111-111111111111", item.get("versionId"));
        assertEquals("00000000-0000-0000-0000-000000000000", item.get("parentVersionId"));
        assertEquals("run-1", item.get("runId"));
        assertEquals("abc123", item.get("archiveSha256"));
        assertEquals(12L, item.get("archiveSizeBytes"));
        assertEquals(3, item.get("fileCount"));
        assertEquals("COMPLETED", item.get("terminalStatus"));
        assertEquals("READY", item.get("versionStatus"));
        assertNull(item.get("rejectReason"));
        assertEquals(true, item.get("softLimitExceeded"));
        assertEquals(List.of("fifo:pipe"), item.get("skippedEntries"));
        assertEquals(
                WorkspaceArchiveWebService.SOFT_LIMIT_HINT
                        + "；"
                        + WorkspaceArchiveWebService.SKIPPED_ENTRIES_HINT,
                item.get("hint"));
        assertFalse(item.containsKey("url"));
        assertFalse(item.containsKey("downloadUrl"));
    }

    @Test
    void listForUserFallsBackToVersionTableWhenRunRowGone() {
        when(dao.findOwnedVisibleRun("run-1", "user-1")).thenReturn(null);
        when(dao.findRunById("run-1")).thenReturn(null);
        when(dao.findLogicalWorkspaceIdByRunIdAndUserId("run-1", "user-1"))
                .thenReturn("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa");
        when(dao.listByLogicalWorkspaceId("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa", "user-1"))
                .thenReturn(List.of(sampleVersion("READY", null)));

        Map<String, Object> payload = service.listForUser("user-1", "run-1");

        assertEquals("run-1", payload.get("runId"));
        assertEquals("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa", payload.get("logicalWorkspaceId"));
    }

    @Test
    void listForUserReturnsNullWhenRunNotOwnedAndNoVersionFallback() {
        when(dao.findOwnedVisibleRun("run-1", "user-1")).thenReturn(null);
        when(dao.findRunById("run-1")).thenReturn(null);
        when(dao.findLogicalWorkspaceIdByRunIdAndUserId("run-1", "user-1")).thenReturn(null);
        assertNull(service.listForUser("user-1", "run-1"));
    }

    @Test
    void listForUserReturnsNullWhenRunRowIsSoftHidden() {
        when(dao.findOwnedVisibleRun("run-1", "user-1")).thenReturn(null);
        AgentRun hidden = new AgentRun();
        hidden.setId("run-1");
        when(dao.findRunById("run-1")).thenReturn(hidden);

        assertNull(service.listForUser("user-1", "run-1"));
        verify(dao, never()).findLogicalWorkspaceIdByRunIdAndUserId(any(), any());
    }

    @Test
    void toUserVersionRejectedKeepsRejectReasonAndHardRejectHint() {
        WorkspaceArchiveVersion version = sampleVersion("REJECTED", "压缩包超过拒绝上限");
        version.setSoftLimitExceeded(false);
        version.setSkippedEntries("[]");

        Map<String, Object> item = service.toUserVersion(version);

        assertEquals("压缩包超过拒绝上限", item.get("rejectReason"));
        assertEquals(false, item.get("softLimitExceeded"));
        assertEquals(List.of(), item.get("skippedEntries"));
        assertEquals(WorkspaceArchiveWebService.HARD_REJECT_HINT, item.get("hint"));
        assertEquals("run-1", item.get("runId"));
        assertEquals("abc123", item.get("archiveSha256"));
    }

    @Test
    void toUserVersionPartialOmitsRejectReasonAndUsesColumnSoftLimit() {
        WorkspaceArchiveVersion version = sampleVersion("PARTIAL", "soft_limit_exceeded");
        version.setSoftLimitExceeded(false);
        version.setSkippedEntries("[\"outbound-symlink:out\"]");

        Map<String, Object> item = service.toUserVersion(version);

        assertNull(item.get("rejectReason"));
        assertEquals(false, item.get("softLimitExceeded"));
        assertEquals(List.of("outbound-symlink:out"), item.get("skippedEntries"));
        assertEquals(WorkspaceArchiveWebService.SKIPPED_ENTRIES_HINT, item.get("hint"));
    }

    @Test
    void listForAdminFallsBackToVersionTableWhenRunRowGone() {
        when(dao.findRunById("run-1")).thenReturn(null);
        when(dao.findLogicalWorkspaceIdByRunId("run-1"))
                .thenReturn("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa");
        when(dao.findUserIdByRunId("run-1")).thenReturn("user-1");
        when(dao.listByLogicalWorkspaceId("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa", "user-1"))
                .thenReturn(List.of(sampleVersion("PARTIAL", null)));

        Map<String, Object> payload = service.listForAdmin("run-1");

        assertEquals("run-1", payload.get("runId"));
        assertEquals("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa", payload.get("logicalWorkspaceId"));
    }

    @Test
    void adminReadUrlWritesAuditAfterSuccessfulSign() {
        AgentRun run = new AgentRun();
        run.setId("run-1");
        run.setExt("{\"workspace_restore_logical_workspace_id\":\"aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa\"}");
        WorkspaceArchiveVersion version = sampleVersion("READY", null);
        version.setLogicalWorkspaceId("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa");
        version.setObjectKey("alphafrog-sandbox-v1/run-1/v.tgz");
        when(dao.findRunById("run-1")).thenReturn(run);
        when(dao.findVersionById("11111111-1111-1111-1111-111111111111")).thenReturn(version);
        when(signService.signGet(any(SignWorkspaceArchiveGetRequest.class))).thenReturn(
                SignWorkspaceArchiveGetResponse.newBuilder()
                        .setUrl("https://oss.example/signed")
                        .setExpiresAt("2026-12-19T12:15:00Z")
                        .build());

        Map<String, Object> payload = service.issueAdminReadUrl(
                "99", "run-1", "11111111-1111-1111-1111-111111111111");

        ArgumentCaptor<AdminAuditLog> captor = ArgumentCaptor.forClass(AdminAuditLog.class);
        verify(audits).insert(captor.capture());
        assertEquals("VIEW_WORKSPACE_ARCHIVE", captor.getValue().getAction());
        assertEquals("WORKSPACE_ARCHIVE_VERSION", captor.getValue().getTargetType());
        assertEquals("11111111-1111-1111-1111-111111111111", captor.getValue().getTargetId());
        assertTrue(captor.getValue().getAfterJson().contains("\"runId\":\"run-1\""));
        assertEquals("https://oss.example/signed", payload.get("url"));
        assertEquals(WorkspaceArchiveWebService.ARCHIVE_HINT, payload.get("hint"));
    }

    @Test
    void adminReadUrlRejectsRejectedStatusWithoutSigning() {
        AgentRun run = new AgentRun();
        run.setId("run-1");
        run.setExt("{\"workspace_restore_logical_workspace_id\":\"aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa\"}");
        WorkspaceArchiveVersion version = sampleVersion("REJECTED", "too-large");
        version.setLogicalWorkspaceId("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa");
        when(dao.findRunById("run-1")).thenReturn(run);
        when(dao.findVersionById("11111111-1111-1111-1111-111111111111")).thenReturn(version);

        Map<String, Object> payload = service.issueAdminReadUrl(
                "99", "run-1", "11111111-1111-1111-1111-111111111111");

        assertTrue(payload.isEmpty());
        verify(signService, never()).signGet(any());
        verify(audits, never()).insert(any());
    }

    @Test
    void adminReadUrlThrowsWhenOssUnconfigured() {
        AgentRun run = new AgentRun();
        run.setId("run-1");
        run.setExt("{\"workspace_restore_logical_workspace_id\":\"aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa\"}");
        WorkspaceArchiveVersion version = sampleVersion("READY", null);
        version.setLogicalWorkspaceId("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa");
        version.setObjectKey("alphafrog-sandbox-v1/run-1/v.tgz");
        when(dao.findRunById("run-1")).thenReturn(run);
        when(dao.findVersionById("11111111-1111-1111-1111-111111111111")).thenReturn(version);
        when(signService.signGet(any())).thenReturn(
                SignWorkspaceArchiveGetResponse.newBuilder()
                        .setError("oss-unconfigured")
                        .build());

        assertThrows(WorkspaceArchiveOssUnavailableException.class, () ->
                service.issueAdminReadUrl("99", "run-1", "11111111-1111-1111-1111-111111111111"));
        verify(audits, never()).insert(any());
    }

    @Test
    void adminReadUrlFallsBackToVersionRunIdWhenRunRowGone() {
        WorkspaceArchiveVersion version = sampleVersion("PARTIAL", null);
        version.setRunId("run-1");
        version.setLogicalWorkspaceId("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa");
        version.setObjectKey("alphafrog-sandbox-v1/run-1/v.tgz");
        when(dao.findRunById("run-1")).thenReturn(null);
        when(dao.findVersionById("11111111-1111-1111-1111-111111111111")).thenReturn(version);
        when(signService.signGet(any())).thenReturn(
                SignWorkspaceArchiveGetResponse.newBuilder()
                        .setUrl("https://oss.example/signed")
                        .setExpiresAt("2026-12-19T12:15:00Z")
                        .build());

        Map<String, Object> payload = service.issueAdminReadUrl(
                "99", "run-1", "11111111-1111-1111-1111-111111111111");

        assertEquals("https://oss.example/signed", payload.get("url"));
        verify(audits).insert(any());
    }

    private static WorkspaceArchiveVersion sampleVersion(String status, String rejectReason) {
        WorkspaceArchiveVersion version = new WorkspaceArchiveVersion();
        version.setVersionId("11111111-1111-1111-1111-111111111111");
        version.setParentVersionId("00000000-0000-0000-0000-000000000000");
        version.setRunId("run-1");
        version.setArchiveSha256("abc123");
        version.setArchiveSizeBytes(12L);
        version.setFileCount(3);
        version.setCreatedAt(OffsetDateTime.parse("2026-12-19T12:00:00Z"));
        version.setTerminalStatus("COMPLETED");
        version.setStatus(status);
        version.setRejectReason(rejectReason);
        version.setSoftLimitExceeded(false);
        version.setSkippedEntries("[]");
        return version;
    }
}
