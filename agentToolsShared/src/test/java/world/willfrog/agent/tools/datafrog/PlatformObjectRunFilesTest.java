package world.willfrog.agent.tools.datafrog;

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

    private void stubDownload(String objectId, int version, String checksum, String csvBody) {
        when(client.readAllObjectData(eq(objectId), eq(version), any())).thenAnswer(invocation -> {
            downloadCount.incrementAndGet();
            Path workDir = invocation.getArgument(2);
            Files.createDirectories(workDir);
            Path part = workDir.resolve("part-000000.parquet");
            Files.writeString(part, "parquet-" + checksum, StandardCharsets.UTF_8);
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
