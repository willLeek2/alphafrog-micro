package world.willfrog.alphafrogmicro.frontend.service.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.agent.platform.entity.WorkspaceArchiveVersion;
import world.willfrog.alphafrogmicro.common.dao.agent.AdminAuditLogDao;
import world.willfrog.alphafrogmicro.common.dao.agent.WorkspaceArchiveQueryDao;
import world.willfrog.alphafrogmicro.common.pojo.agent.AdminAuditLog;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class WorkspaceArchiveWebServiceTest {

    private final WorkspaceArchiveQueryDao dao = mock(WorkspaceArchiveQueryDao.class);
    private final AdminAuditLogDao audits = mock(AdminAuditLogDao.class);
    private final WorkspaceArchiveWebService service =
            new WorkspaceArchiveWebService(dao, audits, new ObjectMapper());

    @BeforeEach
    void oss() {
        ReflectionTestUtils.setField(service, "ossEndpoint",
                "https://oss-cn-beijing-internal.aliyuncs.com");
        ReflectionTestUtils.setField(service, "ossBucket", "alphafrog-v3-prod");
        ReflectionTestUtils.setField(service, "ossAccessKeyId", "id");
        ReflectionTestUtils.setField(service, "ossAccessKeySecret", "secret");
        ReflectionTestUtils.setField(service, "signedUrlTtlSeconds", 900L);
    }

    @Test
    void listForUserUsesLogicalWorkspaceAndOmitsDownloadUrl() {
        AgentRun run = new AgentRun();
        run.setId("run-1");
        run.setUserId("user-1");
        run.setExt("{\"workspace_restore_logical_workspace_id\":\"aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa\"}");
        when(dao.findOwnedVisibleRun("run-1", "user-1")).thenReturn(run);
        WorkspaceArchiveVersion version = new WorkspaceArchiveVersion();
        version.setVersionId("11111111-1111-1111-1111-111111111111");
        version.setParentVersionId("00000000-0000-0000-0000-000000000000");
        version.setArchiveSizeBytes(12L);
        version.setFileCount(3);
        version.setCreatedAt(OffsetDateTime.parse("2026-12-19T12:00:00Z"));
        version.setTerminalStatus("COMPLETED");
        version.setStatus("ACTIVE");
        version.setRejectReason("soft-limit");
        when(dao.listByLogicalWorkspaceId("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa"))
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
        assertEquals(12L, item.get("archiveSizeBytes"));
        assertEquals(3, item.get("fileCount"));
        assertEquals("COMPLETED", item.get("terminalStatus"));
        assertEquals("ACTIVE", item.get("versionStatus"));
        assertEquals("soft-limit", item.get("rejectReason"));
        assertFalse(item.containsKey("url"));
        assertFalse(item.containsKey("downloadUrl"));
    }

    @Test
    void listForUserReturnsNullWhenRunNotOwned() {
        when(dao.findOwnedVisibleRun("run-1", "user-1")).thenReturn(null);
        assertNull(service.listForUser("user-1", "run-1"));
    }

    @Test
    void adminReadUrlWritesAuditThenSignsGet() {
        AgentRun run = new AgentRun();
        run.setId("run-1");
        run.setExt("{\"workspace_restore_logical_workspace_id\":\"aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa\"}");
        WorkspaceArchiveVersion version = new WorkspaceArchiveVersion();
        version.setVersionId("11111111-1111-1111-1111-111111111111");
        version.setLogicalWorkspaceId("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa");
        version.setObjectKey("alphafrog-sandbox-v1/run-1/v.tgz");
        when(dao.findRunById("run-1")).thenReturn(run);
        when(dao.findVersionById("11111111-1111-1111-1111-111111111111")).thenReturn(version);

        Map<String, Object> payload = service.issueAdminReadUrl(
                "99", "run-1", "11111111-1111-1111-1111-111111111111");

        ArgumentCaptor<AdminAuditLog> captor = ArgumentCaptor.forClass(AdminAuditLog.class);
        verify(audits).insert(captor.capture());
        assertEquals("VIEW_WORKSPACE_ARCHIVE", captor.getValue().getAction());
        assertEquals("WORKSPACE_ARCHIVE_VERSION", captor.getValue().getTargetType());
        assertEquals("11111111-1111-1111-1111-111111111111", captor.getValue().getTargetId());
        assertNotNull(payload.get("url"));
        assertTrue(payload.get("url").toString().contains("Signature="));
        assertEquals(WorkspaceArchiveWebService.ARCHIVE_HINT, payload.get("hint"));
    }

    @Test
    void signedUrlTtlIsClampedToOneHour() {
        assertEquals(3600L, WorkspaceArchiveWebService.clampSignedUrlTtlSeconds(7200L));
        assertEquals(60L, WorkspaceArchiveWebService.clampSignedUrlTtlSeconds(1L));
        assertEquals(900L, WorkspaceArchiveWebService.clampSignedUrlTtlSeconds(900L));
    }
}
