package world.willfrog.agent.tools.datafrog;

import org.apache.dubbo.rpc.RpcException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import world.willfrog.agent.workflow.AgentRunDatasetEntry;
import world.willfrog.datafrog.idl.DataObjectCard;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class PlatformObjectRunFilesTest {

    @TempDir
    Path root;

    private DataFrogObjectClient client;
    private PlatformObjectContentCache cache;
    private AtomicInteger downloadCount;

    @BeforeEach
    void setUp() {
        client = mock(DataFrogObjectClient.class);
        downloadCount = new AtomicInteger();
        cache = new PlatformObjectContentCache(client, root, 10_000L, 1_000L, 8);
    }

    @Test
    void deletedFileWithNewerObjectVersionRestoresFirstMountDirectory() throws Exception {
        stubDownload("ds_a", 1, "aaa", "h,v\n1,2\n");
        stubDownload("ds_a", 2, "bbb", "h,v\n3,4\n");
        Path first = cache.resolve("ds_a", 1, "aaa");
        cache.endSandboxCopy(first);
        Files.delete(first);
        AgentRunDatasetEntry entry = AgentRunDatasetEntry.forPlatformObject(
                1, "ds_a", first.toString(), "UNCERTAIN", "data.csv");
        List<Path> pinned = new ArrayList<>();
        PlatformObjectRunFiles.ensurePresent(cache, List.of(entry), pinned);
        assertEquals(1, pinned.size());
        assertEquals(first, pinned.get(0));
        assertTrue(Files.isRegularFile(first));
        assertTrue(first.getParent().getFileName().toString().contains("v1-"));
        cache.endSandboxCopy(pinned.get(0));
        assertEquals(2, downloadCount.get());
    }

    @Test
    void uncachedObjectSecondCallReusesExistingFileWithoutPinOrRedownload() throws Exception {
        stubOversizedDownload("ds_big", 1, "ccc", "h,v\n1,2\n");
        Path first = cache.resolve("ds_big", 1, "ccc");
        cache.endSandboxCopy(first);
        assertTrue(PlatformObjectRunFiles.isUncachedCsv(first));
        assertEquals(1, downloadCount.get());
        AgentRunDatasetEntry entry = AgentRunDatasetEntry.forPlatformObject(
                1, "ds_big", first.toString(), "UNCERTAIN", "data.csv");
        List<Path> pinned = new ArrayList<>();
        PlatformObjectRunFiles.ensurePresent(cache, List.of(entry), pinned);
        PlatformObjectRunFiles.ensurePresent(cache, List.of(entry), pinned);
        assertTrue(pinned.isEmpty());
        assertEquals(0, cache.sandboxCopyPinCount(first));
        assertTrue(Files.isRegularFile(first));
        assertEquals(1, downloadCount.get());
    }

    @Test
    void uncachedObjectMissingFileAsksToRemount() throws Exception {
        stubOversizedDownload("ds_big", 1, "ccc", "h,v\n1,2\n");
        Path first = cache.resolve("ds_big", 1, "ccc");
        cache.endSandboxCopy(first);
        Files.delete(first);
        AgentRunDatasetEntry entry = AgentRunDatasetEntry.forPlatformObject(
                1, "ds_big", first.toString(), "UNCERTAIN", "data.csv");
        PlatformObjectRestoreException failure = assertThrows(PlatformObjectRestoreException.class,
                () -> PlatformObjectRunFiles.ensurePresent(cache, List.of(entry), new ArrayList<>()));
        assertEquals(PlatformObjectRestoreException.CODE_UNAVAILABLE, failure.errorCode());
        assertEquals(PlatformObjectRestoreException.UNCACHED_COPY_REMOVED, failure.getMessage());
        assertEquals("ds_big", failure.details().get("object_id"));
        assertFalse(failure.details().containsKey("registered_path"),
                "错误详情不应再携带本地路径: " + failure.details());
        assertEquals(0, cache.sandboxCopyPinCount(first));
        assertEquals(1, downloadCount.get());
    }

    @Test
    void cachedRedownloadFailureUsesMountUnavailableCode() throws Exception {
        stubDownload("ds_a", 1, "aaa", "h,v\n1,2\n");
        Path first = cache.resolve("ds_a", 1, "aaa");
        cache.endSandboxCopy(first);
        Files.delete(first);
        when(client.readAllObjectData(eq("ds_a"), eq(1), any()))
                .thenThrow(new IllegalStateException("object version no longer exists"));
        AgentRunDatasetEntry entry = AgentRunDatasetEntry.forPlatformObject(
                1, "ds_a", first.toString(), "UNCERTAIN", "data.csv");
        PlatformObjectRestoreException failure = assertThrows(PlatformObjectRestoreException.class,
                () -> PlatformObjectRunFiles.ensurePresent(cache, List.of(entry), new ArrayList<>()));
        assertEquals(PlatformObjectRestoreException.CODE_UNAVAILABLE, failure.errorCode());
        assertTrue(failure.getMessage().contains("object version no longer exists"));
        assertEquals("ds_a", failure.details().get("object_id"));
        assertFalse(failure.details().containsKey("registered_path"));
    }

    @Test
    void checksumMismatchUsesDedicatedCodeWithBothChecksums() throws Exception {
        // 登记目录的摘要是 aaa，远端返回的卡上摘要是 bbb：校验不一致必须 fail-closed 拒绝。
        stubDownload("ds_mismatch", 1, "bbb", "h,v\n1,2\n");
        Path registered = root.resolve("platform_objects").resolve("ds_mismatch")
                .resolve("v1-aaa").resolve("data.csv");
        AgentRunDatasetEntry entry = AgentRunDatasetEntry.forPlatformObject(
                1, "ds_mismatch", registered.toString(), "UNCERTAIN", "data.csv");
        PlatformObjectRestoreException failure = assertThrows(PlatformObjectRestoreException.class,
                () -> PlatformObjectRunFiles.ensurePresent(cache, List.of(entry), new ArrayList<>()));
        assertEquals(PlatformObjectRestoreException.CODE_CHECKSUM_MISMATCH, failure.errorCode());
        assertEquals("aaa", failure.details().get("expected_checksum"));
        assertEquals("bbb", failure.details().get("actual_checksum"));
        assertEquals("ds_mismatch", failure.details().get("object_id"));
        assertFalse(failure.details().containsKey("registered_path"));
    }

    @Test
    void rpcFailureIsWrappedAsMountUnavailableWithObjectId() throws Exception {
        when(client.readAllObjectData(eq("ds_rpc"), eq(1), any()))
                .thenThrow(new RpcException("DataFrog RPC 调用超时"));
        Path registered = root.resolve("platform_objects").resolve("ds_rpc")
                .resolve("v1-aaa").resolve("data.csv");
        AgentRunDatasetEntry entry = AgentRunDatasetEntry.forPlatformObject(
                1, "ds_rpc", registered.toString(), "UNCERTAIN", "data.csv");
        PlatformObjectRestoreException failure = assertThrows(PlatformObjectRestoreException.class,
                () -> PlatformObjectRunFiles.ensurePresent(cache, List.of(entry), new ArrayList<>()));
        assertEquals(PlatformObjectRestoreException.CODE_UNAVAILABLE, failure.errorCode());
        assertTrue(failure.getMessage().contains("DataFrog RPC 调用超时"));
        assertEquals("ds_rpc", failure.details().get("object_id"));
        assertFalse(failure.details().containsKey("registered_path"));
        assertInstanceOf(RpcException.class, failure.getCause());
    }

    @Test
    void otherRuntimeFailurePropagatesUnwrapped() throws Exception {
        NullPointerException unexpected = new NullPointerException("unexpected programmer error");
        when(client.readAllObjectData(eq("ds_bug"), eq(1), any())).thenThrow(unexpected);
        Path registered = root.resolve("platform_objects").resolve("ds_bug")
                .resolve("v1-aaa").resolve("data.csv");
        AgentRunDatasetEntry entry = AgentRunDatasetEntry.forPlatformObject(
                1, "ds_bug", registered.toString(), "UNCERTAIN", "data.csv");
        NullPointerException thrown = assertThrows(NullPointerException.class,
                () -> PlatformObjectRunFiles.ensurePresent(cache, List.of(entry), new ArrayList<>()));
        assertSame(unexpected, thrown, "非缓存预期异常的运行时错误必须原样抛出");
    }

    private void stubOversizedDownload(String objectId, int version, String checksum, String csvBody) {
        stubDownload(objectId, version, checksum, csvBody, 1_200);
    }

    private void stubDownload(String objectId, int version, String checksum, String csvBody) {
        stubDownload(objectId, version, checksum, csvBody, 16);
    }

    private void stubDownload(String objectId, int version, String checksum, String csvBody, int partBytes) {
        when(client.readAllObjectData(eq(objectId), eq(version), any())).thenAnswer(invocation -> {
            downloadCount.incrementAndGet();
            Path workDir = invocation.getArgument(2);
            Files.createDirectories(workDir);
            Path part = workDir.resolve("part-000000.parquet");
            Files.writeString(part, "x".repeat(partBytes), StandardCharsets.UTF_8);
            return new DataFrogObjectClient.ObjectContent(
                    DataObjectCard.newBuilder()
                            .setId(objectId)
                            .setCurrentVersion(version)
                            .setContentChecksum(checksum)
                            .setRowCount(1)
                            .build(),
                    version,
                    List.of(part));
        });
        doAnswer(invocation -> {
            Path out = invocation.getArgument(1);
            Files.createDirectories(out.getParent());
            Files.writeString(out, csvBody, StandardCharsets.UTF_8);
            return null;
        }).when(client).parquetToCsv(any(), any());
    }
}
