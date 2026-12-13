package world.willfrog.agent.tools.python;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import com.google.protobuf.ByteString;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.test.util.ReflectionTestUtils;
import world.willfrog.agent.platform.artifact.AgentRunArtifact;
import world.willfrog.agent.platform.artifact.AgentRunArtifactPersister;
import world.willfrog.agent.platform.artifact.PersistentArtifactRegistration;
import world.willfrog.agent.platform.artifact.PersistentArtifactRegistry;
import world.willfrog.agent.platform.storage.AgentStoragePaths;
import world.willfrog.alphafrogmicro.sandbox.idl.CollectedArtifactFile;
import world.willfrog.alphafrogmicro.sandbox.idl.SkippedArtifactFile;
import world.willfrog.alphafrogmicro.sandbox.idl.TaskResultResponse;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.zip.GZIPOutputStream;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 014-new-03 收割跳过日志的回归测试（c1 泳道实测教训）：
 * harvest 在「已收集文件数为 0」时早退，而跳过原因的日志循环原先排在早退之后，
 * 导致「全部文件都被跳过」（如单文件超限 exceeds_max_bytes）的场景在 agent 侧
 * 一条日志都不打，跳过原因只剩沙箱侧可见。此处钉住两条：全部被跳过时逐文件
 * 跳过原因必须在 agent 日志出现；有收集也有跳过时跳过日志同样保留。
 */
class RunOutputArtifactHarvesterTest {

    private final RunOutputArtifactHarvester harvester = new RunOutputArtifactHarvester();
    private final ListAppender<ILoggingEvent> appender = new ListAppender<>();
    private final Logger logger =
            (Logger) LoggerFactory.getLogger(RunOutputArtifactHarvester.class);

    @BeforeEach
    void attachAppender() {
        appender.start();
        logger.addAppender(appender);
    }

    @AfterEach
    void detachAppender() {
        logger.detachAppender(appender);
    }

    @Test
    void allFilesSkippedStillLogsSkipReasons() {
        TaskResultResponse result = TaskResultResponse.newBuilder()
                .setTaskId("task-all-skipped")
                .addSkippedArtifacts(SkippedArtifactFile.newBuilder()
                        .setFilename("big_random.csv")
                        .setReason("exceeds_max_bytes"))
                .build();

        harvester.harvest("run-c1", "5", result);

        assertEquals(1, appender.list.size(), "全部被跳过时也应有一条跳过日志: " + appender.list);
        String message = appender.list.get(0).getFormattedMessage();
        assertTrue(message.contains("big_random.csv"), "日志须含文件名: " + message);
        assertTrue(message.contains("exceeds_max_bytes"), "日志须含跳过原因: " + message);
        assertTrue(message.contains("run-c1"), "日志须含 runId: " + message);
    }

    @Test
    void collectedAndSkippedLogsSkipReasonsBeforeRegistryWiringCheck() {
        // 不注入登记表与落盘路径：跳过日志必须先于「接线缺失」告警打出（c2 部分
        // 收割场景的真实路径是接着走登记，这里只钉住跳过日志不受接线缺失影响）。
        TaskResultResponse result = TaskResultResponse.newBuilder()
                .setTaskId("task-partial")
                .addCollectedArtifacts(CollectedArtifactFile.newBuilder()
                        .setFilename("rand_0.csv"))
                .addSkippedArtifacts(SkippedArtifactFile.newBuilder()
                        .setFilename("rand_1.csv")
                        .setReason("total_budget_exceeded"))
                .build();

        harvester.harvest("run-c2", "5", result);

        String skipLine = appender.list.stream()
                .map(ILoggingEvent::getFormattedMessage)
                .filter(m -> m.contains("rand_1.csv"))
                .findFirst().orElse("");
        assertTrue(!skipLine.isEmpty(), "有收集也有跳过时跳过日志必须在: " + appender.list);
        assertTrue(skipLine.contains("total_budget_exceeded"), "跳过日志须含原因: " + skipLine);
    }

    @Test
    void harvestWritesOneTableRowAndRetryReusesIdentity() throws Exception {
        Path root = Files.createTempDirectory("harvest-root");
        PersistentArtifactRegistry registry = mock(PersistentArtifactRegistry.class);
        AgentStoragePaths paths = mock(AgentStoragePaths.class);
        AgentRunArtifactPersister persister = mock(AgentRunArtifactPersister.class);
        when(paths.artifactRoot()).thenReturn(root);
        when(registry.registerExternalIdempotent(
                anyString(), anyString(), anyString(), anyString(), anyString(), any(Path.class), anyLong()))
                .thenReturn(PersistentArtifactRegistration.builder().artifactId("run_output:redis").build());
        when(persister.persist(any())).thenAnswer(invocation -> invocation.getArgument(0));
        wireHarvester(registry, paths, persister);

        byte[] raw = "col\n1".getBytes(StandardCharsets.UTF_8);
        TaskResultResponse result = collectedResult("task-1", "out.csv", raw);
        harvester.harvest("run-1", "u1", result);
        harvester.harvest("run-1", "u1", result);

        org.mockito.ArgumentCaptor<AgentRunArtifact> captor =
                org.mockito.ArgumentCaptor.forClass(AgentRunArtifact.class);
        verify(persister, times(2)).persist(captor.capture());
        AgentRunArtifact first = captor.getAllValues().get(0);
        AgentRunArtifact second = captor.getAllValues().get(1);
        assertEquals(first.getArtifactId(), second.getArtifactId());
        assertEquals("run-1", first.getRunId());
        assertEquals("u1", first.getUserId());
        assertEquals("task-1", first.getTaskId());
        assertEquals("out.csv", first.getFilename());
        assertEquals("run_output/run-1/task-1/out.csv", first.getRelativePath());
        assertEquals(AgentRunArtifact.TYPE_RUN_OUTPUT, first.getArtifactType());
        assertEquals(AgentRunArtifact.SOURCE_SANDBOX_HARVEST, first.getSource());
        assertEquals((long) raw.length, first.getSizeBytes());
        assertEquals(sha256Hex(raw), first.getChecksum());
        assertEquals(AgentRunArtifact.stableArtifactId("run-1", "task-1", "out.csv"), first.getArtifactId());
        assertTrue(Files.isRegularFile(root.resolve(first.getRelativePath())));
        verify(registry, times(2)).registerExternalIdempotent(
                eq("run-1"), eq("u1"), eq("run_output"), eq("task-1/out.csv"),
                eq("out.csv"), any(Path.class), anyLong());
    }

    @Test
    void harvestRegistersReadableDisplayNameAndKeepsOriginalFilenameIdentity() throws Exception {
        Path root = Files.createTempDirectory("harvest-garbled");
        PersistentArtifactRegistry registry = mock(PersistentArtifactRegistry.class);
        AgentStoragePaths paths = mock(AgentStoragePaths.class);
        AgentRunArtifactPersister persister = mock(AgentRunArtifactPersister.class);
        when(paths.artifactRoot()).thenReturn(root);
        when(registry.registerExternalIdempotent(
                anyString(), anyString(), anyString(), anyString(), anyString(), any(Path.class), anyLong()))
                .thenReturn(PersistentArtifactRegistration.builder().artifactId("run_output:redis").build());
        when(persister.persist(any())).thenAnswer(invocation -> invocation.getArgument(0));
        wireHarvester(registry, paths, persister);

        byte[] raw = "png".getBytes(StandardCharsets.UTF_8);
        String original = "550e8400-e29b-41d4-a716-446655440000.png";
        harvester.harvest("run-g", "u1", collectedResult("task-g", original, raw));

        org.mockito.ArgumentCaptor<AgentRunArtifact> captor =
                org.mockito.ArgumentCaptor.forClass(AgentRunArtifact.class);
        verify(persister).persist(captor.capture());
        assertEquals(original, captor.getValue().getFilename());
        assertEquals(AgentRunArtifact.stableArtifactId("run-g", "task-g", original),
                captor.getValue().getArtifactId());
        assertEquals("image/png", captor.getValue().getContentType());
        verify(registry).registerExternalIdempotent(
                eq("run-g"), eq("u1"), eq("run_output"), eq("task-g/" + original),
                eq("分析图表_1.png"), any(Path.class), anyLong());
    }

    @Test
    void harvestSucceedsWhenTableWriteFails() throws Exception {
        Path root = Files.createTempDirectory("harvest-fail-root");
        PersistentArtifactRegistry registry = mock(PersistentArtifactRegistry.class);
        AgentStoragePaths paths = mock(AgentStoragePaths.class);
        AgentRunArtifactPersister persister = mock(AgentRunArtifactPersister.class);
        when(paths.artifactRoot()).thenReturn(root);
        when(registry.registerExternalIdempotent(
                anyString(), anyString(), anyString(), anyString(), anyString(), any(Path.class), anyLong()))
                .thenReturn(PersistentArtifactRegistration.builder().artifactId("run_output:redis").build());
        doThrow(new RuntimeException("db down")).when(persister).persist(any());
        wireHarvester(registry, paths, persister);

        byte[] raw = "ok".getBytes(StandardCharsets.UTF_8);
        assertDoesNotThrow(() -> harvester.harvest(
                "run-2", "u1", collectedResult("task-2", "plot.csv", raw)));
        assertTrue(Files.isRegularFile(root.resolve("run_output/run-2/task-2/plot.csv")));
        verify(registry).registerExternalIdempotent(
                eq("run-2"), eq("u1"), eq("run_output"), eq("task-2/plot.csv"),
                eq("数据表格_1.csv"), any(Path.class), anyLong());
        verify(persister).persist(any());
        String warn = appender.list.stream()
                .map(ILoggingEvent::getFormattedMessage)
                .filter(m -> m.contains("写入主库失败"))
                .findFirst()
                .orElse("");
        assertTrue(warn.contains("plot.csv"), "写库失败必须记警告: " + appender.list);
    }

    private void wireHarvester(PersistentArtifactRegistry registry,
                               AgentStoragePaths paths,
                               AgentRunArtifactPersister persister) {
        ReflectionTestUtils.setField(harvester, "persistentArtifactRegistry", registry);
        ReflectionTestUtils.setField(harvester, "agentStoragePaths", paths);
        ReflectionTestUtils.setField(harvester, "agentRunArtifactPersister", persister);
        ReflectionTestUtils.setField(harvester, "artifactNormalRetentionDays", 7);
        ReflectionTestUtils.setField(harvester, "artifactAdminRetentionDays", 30);
        ReflectionTestUtils.setField(harvester, "gunzipMaxBytes", 10485760L);
    }

    private static TaskResultResponse collectedResult(String taskId, String filename, byte[] raw)
            throws IOException {
        return TaskResultResponse.newBuilder()
                .setTaskId(taskId)
                .addCollectedArtifacts(CollectedArtifactFile.newBuilder()
                        .setFilename(filename)
                        .setSha256(sha256Hex(raw))
                        .setSizeBytes(raw.length)
                        .setGzipData(ByteString.copyFrom(gzip(raw))))
                .build();
    }

    private static byte[] gzip(byte[] raw) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(out)) {
            gzip.write(raw);
        }
        return out.toByteArray();
    }

    private static String sha256Hex(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
