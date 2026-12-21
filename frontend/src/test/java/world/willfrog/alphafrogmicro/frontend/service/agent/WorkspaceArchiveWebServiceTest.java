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

import org.apache.dubbo.rpc.RpcException;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.OffsetDateTime;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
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
    private final WorkspaceArchiveObjectFetcher objectFetcher = mock(WorkspaceArchiveObjectFetcher.class);
    private final WorkspaceArchiveWebService service =
            new WorkspaceArchiveWebService(dao, audits, new ObjectMapper(), objectFetcher);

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
    void adminProxyWritesAuditBeforeStreamingMatchingBytes() throws Exception {
        byte[] payload = "hello world!".getBytes(StandardCharsets.US_ASCII);
        stubReadableVersion("READY", sha256(payload), payload.length);
        when(objectFetcher.open("https://oss.example/signed")).thenReturn(opened(payload, payload.length));

        AdminArchiveStream stream = service.openAdminArchiveStream(
                "99", "run-1", "11111111-1111-1111-1111-111111111111");

        ArgumentCaptor<AdminAuditLog> captor = ArgumentCaptor.forClass(AdminAuditLog.class);
        verify(audits).insert(captor.capture());
        assertEquals("VIEW_WORKSPACE_ARCHIVE", captor.getValue().getAction());
        assertEquals("WORKSPACE_ARCHIVE_VERSION", captor.getValue().getTargetType());
        assertEquals("11111111-1111-1111-1111-111111111111", captor.getValue().getTargetId());
        assertTrue(captor.getValue().getAfterJson().contains("\"runId\":\"run-1\""));
        assertNotNull(stream);
        assertEquals(payload.length, stream.contentLength());
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        stream.writeTo(out);
        assertArrayEquals(payload, out.toByteArray());
    }

    @Test
    void adminProxyRejectsRejectedStatusWithoutSigning() throws Exception {
        AgentRun run = new AgentRun();
        run.setId("run-1");
        run.setExt("{\"workspace_restore_logical_workspace_id\":\"aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa\"}");
        WorkspaceArchiveVersion version = sampleVersion("REJECTED", "too-large");
        version.setLogicalWorkspaceId("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa");
        when(dao.findRunById("run-1")).thenReturn(run);
        when(dao.findVersionById("11111111-1111-1111-1111-111111111111")).thenReturn(version);

        AdminArchiveStream stream = service.openAdminArchiveStream(
                "99", "run-1", "11111111-1111-1111-1111-111111111111");

        assertNull(stream);
        verify(signService, never()).signGet(any());
        verify(objectFetcher, never()).open(any());
        verify(audits, never()).insert(any());
    }

    @Test
    void adminProxyThrowsWhenOssUnconfigured() throws Exception {
        stubReadableVersion("READY", "abc123", 12);
        when(signService.signGet(any())).thenReturn(
                SignWorkspaceArchiveGetResponse.newBuilder()
                        .setError("oss-unconfigured")
                        .build());

        assertThrows(WorkspaceArchiveOssUnavailableException.class, () ->
                service.openAdminArchiveStream("99", "run-1", "11111111-1111-1111-1111-111111111111"));
        verify(objectFetcher, never()).open(any());
        verify(audits, never()).insert(any());
    }

    @Test
    void adminProxyDoesNotStartStreamWhenObjectSizeDiffers() throws Exception {
        byte[] payload = "hello world!".getBytes(StandardCharsets.US_ASCII);
        stubReadableVersion("READY", sha256(payload), payload.length);
        AtomicBoolean closed = new AtomicBoolean();
        when(objectFetcher.open("https://oss.example/signed"))
                .thenReturn(opened(payload, 99L, closed));

        assertThrows(WorkspaceArchiveSizeMismatchException.class, () ->
                service.openAdminArchiveStream("99", "run-1", "11111111-1111-1111-1111-111111111111"));
        verify(audits, never()).insert(any());
        assertTrue(closed.get());
    }

    @Test
    void adminProxyMapsRpcExceptionFromSignGetToOssUnavailable() throws Exception {
        stubReadableVersion("READY", "abc123", 12);
        when(signService.signGet(any())).thenThrow(new RpcException(
                "Failed to invoke https://oss.example/obj?Expires=1&Signature=secret"));

        assertThrows(WorkspaceArchiveOssUnavailableException.class, () ->
                service.openAdminArchiveStream("99", "run-1", "11111111-1111-1111-1111-111111111111"));
        verify(objectFetcher, never()).open(any());
        verify(audits, never()).insert(any());
    }

    @Test
    void adminProxyHoldsLastByteWhenDigestDiffers() throws Exception {
        byte[] payload = "hello world!".getBytes(StandardCharsets.US_ASCII);
        stubReadableVersion("READY", "deadbeef", payload.length);
        when(objectFetcher.open("https://oss.example/signed")).thenReturn(opened(payload, payload.length));

        AdminArchiveStream stream = service.openAdminArchiveStream(
                "99", "run-1", "11111111-1111-1111-1111-111111111111");
        verify(audits).insert(any());
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        assertThrows(IOException.class, () -> stream.writeTo(out));
        assertEquals(payload.length - 1, out.size());
        assertArrayEquals(java.util.Arrays.copyOf(payload, payload.length - 1), out.toByteArray());
    }

    @Test
    void adminProxyFallsBackToVersionRunIdWhenRunRowGone() throws Exception {
        byte[] payload = "hello world!".getBytes(StandardCharsets.US_ASCII);
        WorkspaceArchiveVersion version = sampleVersion("PARTIAL", null);
        version.setRunId("run-1");
        version.setLogicalWorkspaceId("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa");
        version.setObjectKey("alphafrog-sandbox-v1/run-1/v.tgz");
        version.setArchiveSha256(sha256(payload));
        version.setArchiveSizeBytes((long) payload.length);
        when(dao.findRunById("run-1")).thenReturn(null);
        when(dao.findVersionById("11111111-1111-1111-1111-111111111111")).thenReturn(version);
        when(signService.signGet(any())).thenReturn(
                SignWorkspaceArchiveGetResponse.newBuilder()
                        .setUrl("https://oss.example/signed")
                        .setExpiresAt("2026-12-19T12:15:00Z")
                        .build());
        when(objectFetcher.open("https://oss.example/signed")).thenReturn(opened(payload, payload.length));

        AdminArchiveStream stream = service.openAdminArchiveStream(
                "99", "run-1", "11111111-1111-1111-1111-111111111111");

        assertNotNull(stream);
        verify(audits).insert(any());
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        stream.writeTo(out);
        assertArrayEquals(payload, out.toByteArray());
    }

    private void stubReadableVersion(String status, String sha256, long sizeBytes) {
        AgentRun run = new AgentRun();
        run.setId("run-1");
        run.setExt("{\"workspace_restore_logical_workspace_id\":\"aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa\"}");
        WorkspaceArchiveVersion version = sampleVersion(status, null);
        version.setLogicalWorkspaceId("aaaaaaaa-aaaa-aaaa-aaaa-aaaaaaaaaaaa");
        version.setObjectKey("alphafrog-sandbox-v1/run-1/v.tgz");
        version.setArchiveSha256(sha256);
        version.setArchiveSizeBytes(sizeBytes);
        when(dao.findRunById("run-1")).thenReturn(run);
        when(dao.findVersionById("11111111-1111-1111-1111-111111111111")).thenReturn(version);
        when(signService.signGet(any(SignWorkspaceArchiveGetRequest.class))).thenReturn(
                SignWorkspaceArchiveGetResponse.newBuilder()
                        .setUrl("https://oss.example/signed")
                        .setExpiresAt("2026-12-19T12:15:00Z")
                        .build());
    }

    private static WorkspaceArchiveObjectFetcher.OpenedArchiveObject opened(byte[] payload, long contentLength) {
        return opened(payload, contentLength, new AtomicBoolean());
    }

    private static WorkspaceArchiveObjectFetcher.OpenedArchiveObject opened(
            byte[] payload, long contentLength, AtomicBoolean closed) {
        return new WorkspaceArchiveObjectFetcher.OpenedArchiveObject(
                new ByteArrayInputStream(payload), contentLength, () -> closed.set(true));
    }

    private static String sha256(byte[] payload) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(payload));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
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
