package world.willfrog.agentlangchain.facade;

import org.junit.jupiter.api.Test;
import world.willfrog.agent.platform.artifact.AgentRunArtifact;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.agent.platform.mapper.AgentRunArtifactMapper;
import world.willfrog.agent.platform.service.AgentArtifactService;
import world.willfrog.agent.platform.service.SnapshotPartService;
import world.willfrog.agent.platform.service.SnapshotPartsMeta;
import world.willfrog.agent.platform.storage.AgentStoragePaths;
import world.willfrog.alphafrogmicro.agent.idl.AgentArtifactMessage;
import world.willfrog.alphafrogmicro.agent.idl.DownloadAgentArtifactRequest;
import world.willfrog.alphafrogmicro.agent.idl.GetAgentArtifactPartRequest;
import world.willfrog.alphafrogmicro.agent.idl.GetAgentArtifactPartsRequest;
import world.willfrog.alphafrogmicro.agent.idl.ListAgentArtifactsRequest;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.OffsetDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.Mockito.*;

/**
 * 260814 scheduler-03：artifact 是显式按请求开启的能力（task #118 冻结进
 * ext.generate_artifacts，缺失/无法解析按 false）。未开启的 Run：list 返回空列表
 * 且不触发 AgentArtifactService 惰性注册；download/parts 一律按「产物不存在」
 * fail-closed。正路径测试的 mock run 必须显式开启该开关。
 */
class LangchainArtifactFacadeServiceTest {

    private final LangchainRunReadService readService = mock(LangchainRunReadService.class);
    private final AgentArtifactService artifactService = mock(AgentArtifactService.class);
    private final SnapshotPartService snapshotPartService = mock(SnapshotPartService.class);
    private final AgentRunArtifactMapper runArtifactMapper = mock(AgentRunArtifactMapper.class);
    private final AgentStoragePaths storagePaths = mock(AgentStoragePaths.class);
    private final LangchainArtifactFacadeService service =
            new LangchainArtifactFacadeService(
                    readService, artifactService, snapshotPartService, runArtifactMapper, storagePaths);

    private static AgentRun runWithArtifactsEnabled() {
        AgentRun run = new AgentRun();
        run.setId("r1");
        run.setUserId("u1");
        run.setExt("{\"generate_artifacts\": true}");
        return run;
    }

    @Test
    void listArtifactsDelegatesToSharedService() {
        AgentRun run = runWithArtifactsEnabled();
        when(readService.requireReadableRun("r1", "u1")).thenReturn(run);
        when(artifactService.listArtifacts(run, false, true)).thenReturn(List.of(
                AgentArtifactMessage.newBuilder().setArtifactId("a1").build()));

        var response = service.listArtifacts(ListAgentArtifactsRequest.newBuilder()
                .setId("r1")
                .setUserId("u1")
                .build());

        assertEquals(1, response.getItemsCount());
        assertEquals("a1", response.getItems(0).getArtifactId());
    }

    @Test
    void listArtifactsForAdminReadsCrossUserRunWithoutOwnerFilter() {
        AgentRun run = runWithArtifactsEnabled();
        when(readService.requireReadableRunForAdmin("r1")).thenReturn(run);
        when(artifactService.listArtifacts(run, true, true)).thenReturn(List.of(
                AgentArtifactMessage.newBuilder().setArtifactId("a1").build()));

        var response = service.listArtifacts(ListAgentArtifactsRequest.newBuilder()
                .setId("r1")
                .setUserId("admin-user")
                .setIsAdmin(true)
                .build());

        assertEquals(1, response.getItemsCount());
        verify(readService).requireReadableRunForAdmin("r1");
        verify(readService, never()).requireReadableRun("r1", "admin-user");
    }

    @Test
    void listArtifactsCanSkipLazyRegistrationForDiagnosticRead() {
        AgentRun run = runWithArtifactsEnabled();
        when(readService.requireReadableRunForAdmin("r1")).thenReturn(run);
        when(artifactService.listArtifacts(run, true, false)).thenReturn(List.of(
                AgentArtifactMessage.newBuilder().setArtifactId("existing").build()));

        var response = service.listArtifacts(ListAgentArtifactsRequest.newBuilder()
                .setId("r1")
                .setUserId("admin-user")
                .setIsAdmin(true)
                .setSkipLazyRegistration(true)
                .build());

        assertEquals(1, response.getItemsCount());
        verify(artifactService).listArtifacts(run, true, false);
        verify(artifactService, never()).listArtifacts(run, true, true);
    }

    @Test
    void downloadArtifactValidatesOwnershipThroughReadService() {
        AgentRun run = runWithArtifactsEnabled();
        when(artifactService.extractRunId("artifact-1")).thenReturn("r1");
        when(readService.requireReadableRun("r1", "u1")).thenReturn(run);
        when(artifactService.loadArtifact(run, false, "artifact-1")).thenReturn(
                new AgentArtifactService.ArtifactContent("artifact-1", "out.csv", "text/csv", "x".getBytes()));

        var response = service.downloadArtifact(DownloadAgentArtifactRequest.newBuilder()
                .setUserId("u1")
                .setArtifactId("artifact-1")
                .build());

        assertEquals("artifact-1", response.getArtifactId());
        assertEquals("out.csv", response.getFilename());
        assertEquals(true, response.getSuccess());
        assertEquals("OK", response.getErrorCode());
    }

    @Test
    void downloadArtifactForAdminReadsCrossUserRunWithoutOwnerFilter() {
        AgentRun run = runWithArtifactsEnabled();
        when(artifactService.extractRunId("artifact-1")).thenReturn("r1");
        when(readService.requireReadableRunForAdmin("r1")).thenReturn(run);
        when(artifactService.loadArtifact(run, true, "artifact-1")).thenReturn(
                new AgentArtifactService.ArtifactContent(
                        "artifact-1", "out.csv", "text/csv", "x".getBytes(StandardCharsets.UTF_8)));

        var response = service.downloadArtifact(DownloadAgentArtifactRequest.newBuilder()
                .setUserId("admin-user")
                .setArtifactId("artifact-1")
                .setIsAdmin(true)
                .build());

        assertEquals("artifact-1", response.getArtifactId());
        verify(readService).requireReadableRunForAdmin("r1");
        verify(readService, never()).requireReadableRun("r1", "admin-user");
    }

    @Test
    void artifactPartsForAdminReadCrossUserRunWithoutOwnerFilter() {
        AgentRun run = runWithArtifactsEnabled();
        byte[] content = "artifact-content".getBytes(StandardCharsets.UTF_8);
        when(artifactService.extractRunId("artifact-1")).thenReturn("r1");
        when(readService.requireReadableRunForAdmin("r1")).thenReturn(run);
        when(artifactService.loadArtifactForParts(run, true, "artifact-1")).thenReturn(
                new AgentArtifactService.ArtifactContent("artifact-1", "out.csv", "text/csv", content));
        when(snapshotPartService.getOrBuildBytesMeta("artifact:artifact-1", content, 1024)).thenReturn(
                SnapshotPartsMeta.builder()
                        .partSize(1024)
                        .totalParts(1)
                        .uncompressedSize(content.length)
                        .compressedSize(content.length)
                        .compression("none")
                        .checksum("checksum")
                        .build());
        when(snapshotPartService.getBytesPart("artifact:artifact-1", content, 0, 1024)).thenReturn(content);

        var meta = service.getArtifactPartsMeta(GetAgentArtifactPartsRequest.newBuilder()
                .setUserId("admin-user")
                .setArtifactId("artifact-1")
                .setMaxPartSize(1024)
                .setIsAdmin(true)
                .build());
        var part = service.getArtifactPart(GetAgentArtifactPartRequest.newBuilder()
                .setUserId("admin-user")
                .setArtifactId("artifact-1")
                .setPartIndex(0)
                .setMaxPartSize(1024)
                .setIsAdmin(true)
                .build());

        assertEquals(1, meta.getTotalParts());
        assertEquals("artifact-content", part.getContent().toStringUtf8());
        verify(readService, times(2)).requireReadableRunForAdmin("r1");
        verify(readService, never()).requireReadableRun("r1", "admin-user");
    }

    @Test
    void listArtifactsReturnsEmptyWithoutRequestAndSkipsLazyRegistration() {
        // ext 缺失（老 Run 或未请求）：空列表，且绝不触发 AgentArtifactService
        // 的惰性注册路径
        AgentRun run = new AgentRun();
        run.setId("r1");
        run.setUserId("u1");
        when(readService.requireReadableRun("r1", "u1")).thenReturn(run);

        var response = service.listArtifacts(ListAgentArtifactsRequest.newBuilder()
                .setId("r1")
                .setUserId("u1")
                .build());

        assertEquals(0, response.getItemsCount());
        verifyNoInteractions(artifactService);
    }

    @Test
    void listArtifactsReturnsEmptyWhenExtCannotBeParsed() {
        AgentRun run = new AgentRun();
        run.setId("r1");
        run.setUserId("u1");
        run.setExt("{broken json");
        when(readService.requireReadableRun("r1", "u1")).thenReturn(run);

        var response = service.listArtifacts(ListAgentArtifactsRequest.newBuilder()
                .setId("r1")
                .setUserId("u1")
                .build());

        assertEquals(0, response.getItemsCount());
        verifyNoInteractions(artifactService);
    }

    @Test
    void downloadTooLargeReturnsStructuredCode() {
        AgentRun run = runWithArtifactsEnabled();
        when(artifactService.extractRunId("artifact-1")).thenReturn("r1");
        when(readService.requireReadableRun("r1", "u1")).thenReturn(run);
        when(artifactService.loadArtifact(run, false, "artifact-1"))
                .thenThrow(new IllegalStateException("artifact too large to download"));

        var response = service.downloadArtifact(DownloadAgentArtifactRequest.newBuilder()
                .setUserId("u1")
                .setArtifactId("artifact-1")
                .build());

        assertEquals(false, response.getSuccess());
        assertEquals("PAYLOAD_TOO_LARGE", response.getErrorCode());
        assertEquals("内容过大，无法一次下载", response.getMessage());
    }

    @Test
    void downloadFailsClosedWithoutRequest() {
        AgentRun run = new AgentRun();
        run.setId("r1");
        run.setUserId("u1");
        when(artifactService.extractRunId("artifact-1")).thenReturn("r1");
        when(readService.requireReadableRun("r1", "u1")).thenReturn(run);

        var response = service.downloadArtifact(DownloadAgentArtifactRequest.newBuilder()
                .setUserId("u1")
                .setArtifactId("artifact-1")
                .build());
        assertEquals(false, response.getSuccess());
        assertEquals("ARTIFACT_NOT_FOUND", response.getErrorCode());
        verify(artifactService, never()).loadArtifact(any(), anyBoolean(), anyString());
    }

    @Test
    void partsMetaFailsClosedWithoutRequest() {
        AgentRun run = new AgentRun();
        run.setId("r1");
        run.setUserId("u1");
        when(artifactService.extractRunId("artifact-1")).thenReturn("r1");
        when(readService.requireReadableRun("r1", "u1")).thenReturn(run);

        var response = service.getArtifactPartsMeta(GetAgentArtifactPartsRequest.newBuilder()
                .setUserId("u1")
                .setArtifactId("artifact-1")
                .build());
        assertEquals(false, response.getSuccess());
        assertEquals("ARTIFACT_NOT_FOUND", response.getErrorCode());
        verify(artifactService, never()).loadArtifactForParts(any(), anyBoolean(), anyString());
    }

    @Test
    void listArtifactsReadsRunOutputFromTableAndKeepsEventDerivedFromService() throws Exception {
        AgentRun run = runWithArtifactsEnabled();
        when(readService.requireReadableRun("r1", "u1")).thenReturn(run);
        AgentRunArtifact row = tableRow("chart.csv", "hello".getBytes(StandardCharsets.UTF_8));
        when(runArtifactMapper.listByRunId("r1")).thenReturn(List.of(row));
        when(artifactService.listArtifacts(run, false, true)).thenReturn(List.of(
                AgentArtifactMessage.newBuilder()
                        .setArtifactId("script-1")
                        .setType("python_script")
                        .build(),
                AgentArtifactMessage.newBuilder()
                        .setArtifactId("redis-output")
                        .setType("run_output")
                        .build()));

        var response = service.listArtifacts(ListAgentArtifactsRequest.newBuilder()
                .setId("r1")
                .setUserId("u1")
                .build());

        assertEquals(2, response.getItemsCount());
        assertEquals(row.getArtifactId(), response.getItems(0).getArtifactId());
        assertEquals("run_output", response.getItems(0).getType());
        assertEquals("chart.csv", response.getItems(0).getName());
        assertEquals(5L, response.getItems(0).getSizeBytes());
        assertEquals("script-1", response.getItems(1).getArtifactId());
        assertEquals("python_script", response.getItems(1).getType());
    }

    @Test
    void downloadRunOutputReadsTableAndDoesNotCallArtifactService() throws Exception {
        AgentRun run = runWithArtifactsEnabled();
        byte[] body = "chart-bytes".getBytes(StandardCharsets.UTF_8);
        AgentRunArtifact row = tableRow("chart.csv", body);
        Path root = Files.createTempDirectory("run-output-root");
        Path file = root.resolve(row.getRelativePath());
        Files.createDirectories(file.getParent());
        Files.write(file, body);
        when(runArtifactMapper.findByArtifactId(row.getArtifactId())).thenReturn(row);
        when(readService.requireReadableRun("r1", "u1")).thenReturn(run);
        when(storagePaths.artifactRoot()).thenReturn(root);

        var response = service.downloadArtifact(DownloadAgentArtifactRequest.newBuilder()
                .setUserId("u1")
                .setArtifactId(row.getArtifactId())
                .build());

        assertEquals(row.getArtifactId(), response.getArtifactId());
        assertEquals("chart.csv", response.getFilename());
        assertEquals("text/csv", response.getContentType());
        assertEquals("chart-bytes", response.getContent().toStringUtf8());
        verify(readService).requireReadableRun("r1", "u1");
        verify(artifactService, never()).extractRunId(anyString());
        verify(artifactService, never()).loadArtifact(any(), anyBoolean(), anyString());
        verify(artifactService, never()).loadArtifactForParts(any(), anyBoolean(), anyString());
        verifyNoMoreInteractions(artifactService);
    }

    @Test
    void listAndDownloadRewriteGarbledRunOutputNamesAndKeepIdentity() throws Exception {
        AgentRun run = runWithArtifactsEnabled();
        when(readService.requireReadableRun("r1", "u1")).thenReturn(run);
        AgentRunArtifact first = tableRow("550e8400-e29b-41d4-a716-446655440000.png", new byte[] {1, 2, 3});
        AgentRunArtifact second = tableRow("chart.png", new byte[] {4, 5}).toBuilder()
                .artifactId(AgentRunArtifact.stableArtifactId("r1", "task-2", "chart.png"))
                .taskId("task-2")
                .relativePath("run_output/r1/task-2/chart.png")
                .producedAt(OffsetDateTime.parse("2026-12-09T12:00:01Z"))
                .id(2L)
                .build();
        AgentRunArtifact third = tableRow("chart.png", new byte[] {6}).toBuilder()
                .artifactId(AgentRunArtifact.stableArtifactId("r1", "task-3", "chart.png"))
                .taskId("task-3")
                .relativePath("run_output/r1/task-3/chart.png")
                .producedAt(OffsetDateTime.parse("2026-12-09T12:00:02Z"))
                .id(3L)
                .build();
        when(runArtifactMapper.listByRunId("r1")).thenReturn(List.of(third, second, first));
        when(artifactService.listArtifacts(run, false, true)).thenReturn(List.of());
        Path root = Files.createTempDirectory("run-output-garbled");
        when(storagePaths.artifactRoot()).thenReturn(root);
        Path file = root.resolve(first.getRelativePath());
        Files.createDirectories(file.getParent());
        Files.write(file, new byte[] {1, 2, 3});
        when(runArtifactMapper.findByArtifactId(first.getArtifactId())).thenReturn(first);

        var listed = service.listArtifacts(ListAgentArtifactsRequest.newBuilder()
                .setId("r1")
                .setUserId("u1")
                .build());
        assertEquals(3, listed.getItemsCount());
        assertEquals("分析图表_1.png", listed.getItems(2).getName());
        assertEquals("chart.png", listed.getItems(1).getName());
        assertEquals("chart_2.png", listed.getItems(0).getName());
        assertEquals(3L, listed.getItems(2).getSizeBytes());
        assertEquals("image/png", listed.getItems(2).getContentType());

        var downloaded = service.downloadArtifact(DownloadAgentArtifactRequest.newBuilder()
                .setUserId("u1")
                .setArtifactId(first.getArtifactId())
                .build());
        assertEquals("分析图表_1.png", downloaded.getFilename());
        assertEquals(first.getArtifactId(), downloaded.getArtifactId());
    }

    private static AgentRunArtifact tableRow(String filename, byte[] body) {
        return AgentRunArtifact.builder()
                .artifactId(AgentRunArtifact.stableArtifactId("r1", "task-1", filename))
                .runId("r1")
                .userId("u1")
                .taskId("task-1")
                .artifactType(AgentRunArtifact.TYPE_RUN_OUTPUT)
                .filename(filename)
                .relativePath("run_output/r1/task-1/" + filename)
                .contentType(AgentRunArtifact.contentTypeForFilename(filename))
                .sizeBytes((long) body.length)
                .checksum("deadbeef")
                .source(AgentRunArtifact.SOURCE_SANDBOX_HARVEST)
                .producedAt(OffsetDateTime.parse("2026-12-09T12:00:00Z"))
                .build();
    }
}
