package world.willfrog.agent.tools.datafrog;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import world.willfrog.datafrog.idl.DataObjectCard;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class PlatformObjectContentCacheTest {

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

    private DataObjectCard card(String objectId, int version, String checksum, int rowCount) {
        return DataObjectCard.newBuilder()
                .setId(objectId)
                .setName("object-" + objectId)
                .setCurrentVersion(version)
                .setContentChecksum(checksum)
                .setRowCount(rowCount)
                .build();
    }

    private void stubDownload(String objectId, int version, String checksum, String csvBody) {
        when(client.readAllObjectData(eq(objectId), eq(version), any())).thenAnswer(invocation -> {
            downloadCount.incrementAndGet();
            Path workDir = invocation.getArgument(2);
            Files.createDirectories(workDir);
            Path part = workDir.resolve("part-000000.parquet");
            Files.writeString(part, "parquet-" + checksum, StandardCharsets.UTF_8);
            return new DataFrogObjectClient.ObjectContent(
                    card(objectId, version, checksum, 3), version, List.of(part));
        });
        doAnswer(invocation -> {
            Path out = invocation.getArgument(1);
            Files.createDirectories(out.getParent());
            Files.writeString(out, csvBody, StandardCharsets.UTF_8);
            return null;
        }).when(client).parquetToCsv(any(), any());
    }

    @Test
    void hitDoesNotDownloadAgain() {
        stubDownload("ds_a", 1, "aaa", "h,v\n1,2\n");
        Path first = cache.resolve("ds_a", 1, "aaa");
        assertTrue(Files.isRegularFile(first));
        assertEquals(1, cache.sandboxCopyPinCount(first));
        assertEquals(1, downloadCount.get());
        Path second = cache.resolve("ds_a", 1, "aaa");
        assertEquals(first, second);
        assertEquals(2, cache.sandboxCopyPinCount(second));
        assertEquals(1, downloadCount.get());
        cache.endSandboxCopy(first);
        cache.endSandboxCopy(second);
        assertEquals(0, cache.sandboxCopyPinCount(first));
        verify(client, times(1)).readAllObjectData(eq("ds_a"), eq(1), any());
    }

    @Test
    void storedChecksumMismatchTreatedAsMiss() throws Exception {
        stubDownload("ds_a", 1, "aaa", "h,v\n1,2\n");
        Path csv = cache.resolve("ds_a", 1, "aaa");
        cache.endSandboxCopy(csv);
        Path meta = csv.getParent().resolve("meta.json");
        Files.writeString(meta, "{\"contentChecksum\":\"other\",\"objectId\":\"ds_a\",\"version\":1}",
                StandardCharsets.UTF_8);
        Path again = cache.resolve("ds_a", 1, "aaa");
        cache.endSandboxCopy(again);
        assertEquals(2, downloadCount.get());
    }

    @Test
    void sameKeyConcurrentDownloadOnce() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(client.readAllObjectData(eq("ds_a"), eq(1), any())).thenAnswer(invocation -> {
            downloadCount.incrementAndGet();
            entered.countDown();
            if (!release.await(5, TimeUnit.SECONDS)) {
                throw new IllegalStateException("timed out waiting to finish download");
            }
            Path workDir = invocation.getArgument(2);
            Files.createDirectories(workDir);
            Path part = workDir.resolve("part-000000.parquet");
            Files.writeString(part, "parquet", StandardCharsets.UTF_8);
            return new DataFrogObjectClient.ObjectContent(
                    card("ds_a", 1, "aaa", 1), 1, List.of(part));
        });
        doAnswer(invocation -> {
            Path out = invocation.getArgument(1);
            Files.createDirectories(out.getParent());
            Files.writeString(out, "h\n1\n", StandardCharsets.UTF_8);
            return null;
        }).when(client).parquetToCsv(any(), any());
        ExecutorService pool = Executors.newFixedThreadPool(2);
        try {
            Future<Path> one = pool.submit(() -> cache.resolve("ds_a", 1, "aaa"));
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            Future<Path> two = pool.submit(() -> cache.resolve("ds_a", 1, "aaa"));
            release.countDown();
            Path first = one.get(5, TimeUnit.SECONDS);
            Path second = two.get(5, TimeUnit.SECONDS);
            assertEquals(first, second);
            assertEquals(2, cache.sandboxCopyPinCount(first), "cache hit waiter and downloader each pin once");
            cache.endSandboxCopy(first);
            cache.endSandboxCopy(second);
            assertEquals(0, cache.sandboxCopyPinCount(first));
            assertEquals(1, downloadCount.get());
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void overCapacityEvictsLeastRecentlyUsed() {
        cache = new PlatformObjectContentCache(client, root, 50L, 80L, 8);
        stubDownload("ds_old", 1, "c1", "01234567890123456789");
        stubDownload("ds_mid", 1, "c2", "01234567890123456789");
        stubDownload("ds_new", 1, "c3", "01234567890123456789");
        Path oldCsv = resolveThenRelease("ds_old", 1, "c1");
        resolveThenRelease("ds_mid", 1, "c2");
        resolveThenRelease("ds_new", 1, "c3");
        assertFalse(Files.exists(oldCsv), "least recently used entry should be evicted");
        assertFalse(cache.isCached("ds_old", 1, "c1"));
        assertTrue(cache.isCached("ds_new", 1, "c3"));
    }

    @Test
    void convertFailureLeavesNoPartialCsv() {
        when(client.readAllObjectData(eq("ds_a"), eq(1), any())).thenAnswer(invocation -> {
            Path workDir = invocation.getArgument(2);
            Files.createDirectories(workDir);
            Path part = workDir.resolve("part-000000.parquet");
            Files.writeString(part, "parquet", StandardCharsets.UTF_8);
            return new DataFrogObjectClient.ObjectContent(
                    card("ds_a", 1, "aaa", 1), 1, List.of(part));
        });
        doThrow(new IllegalStateException("convert boom")).when(client).parquetToCsv(any(), any());
        assertThrows(IllegalStateException.class, () -> cache.resolve("ds_a", 1, "aaa"));
        Path csv = root.resolve("platform_objects").resolve("ds_a").resolve("v1-aaa")
                .resolve(PlatformObjectContentCache.CSV_FILE_NAME);
        assertFalse(Files.exists(csv), "failed convert must not leave data.csv");
    }

    @Test
    void pinnedCopyIsSkippedDuringEviction() {
        cache = new PlatformObjectContentCache(client, root, 10_000L, 1_000L, 1);
        stubDownload("ds_pin", 1, "c1", "pin");
        stubDownload("ds_other", 1, "c2", "other");
        stubDownload("ds_third", 1, "c3", "third");
        Path pinned = cache.resolve("ds_pin", 1, "c1");
        Path other = cache.resolve("ds_other", 1, "c2");
        cache.endSandboxCopy(other);
        assertTrue(Files.exists(pinned), "file being copied to sandbox is not evicted");
        assertTrue(cache.isCached("ds_pin", 1, "c1"));
        cache.endSandboxCopy(pinned);
        Path third = cache.resolve("ds_third", 1, "c3");
        cache.endSandboxCopy(third);
        assertFalse(cache.isCached("ds_pin", 1, "c1"),
                "unpinned LRU entry can be evicted after copy ends");
        assertFalse(Files.exists(pinned));
    }

    @Test
    void newVersionUsesNewDirectory() {
        stubDownload("ds_a", 1, "v1sum", "h\n1\n");
        stubDownload("ds_a", 2, "v2sum", "h\n2\n");
        Path v1 = cache.resolve("ds_a", 1, "v1sum");
        Path v2 = cache.resolve("ds_a", 2, "v2sum");
        cache.endSandboxCopy(v1);
        cache.endSandboxCopy(v2);
        assertNotEquals(v1.getParent(), v2.getParent());
        assertTrue(v1.getParent().getFileName().toString().contains("v1-"));
        assertTrue(v2.getParent().getFileName().toString().contains("v2-"));
        assertTrue(Files.isRegularFile(v1));
        assertTrue(Files.isRegularFile(v2));
    }

    @Test
    void overMaxEntryBytesIsNotCached() throws Exception {
        cache = new PlatformObjectContentCache(client, root, 10_000L, 20L, 8);
        when(client.readAllObjectData(eq("ds_big"), eq(1), any())).thenAnswer(invocation -> {
            downloadCount.incrementAndGet();
            Path workDir = invocation.getArgument(2);
            Files.createDirectories(workDir);
            Path part = workDir.resolve("part-000000.parquet");
            Files.write(part, new byte[64]);
            return new DataFrogObjectClient.ObjectContent(
                    card("ds_big", 1, "big", 1), 1, List.of(part));
        });
        doAnswer(invocation -> {
            Path out = invocation.getArgument(1);
            Files.createDirectories(out.getParent());
            Files.writeString(out, "h\n1\n", StandardCharsets.UTF_8);
            return null;
        }).when(client).parquetToCsv(any(), any());
        Path first = cache.resolve("ds_big", 1, "big");
        cache.endSandboxCopy(first);
        assertTrue(Files.isRegularFile(first));
        assertFalse(cache.isCached("ds_big", 1, "big"));
        Path second = cache.resolve("ds_big", 1, "big");
        cache.endSandboxCopy(second);
        assertEquals(2, downloadCount.get(), "uncached object is downloaded again");
        verify(client, times(2)).readAllObjectData(eq("ds_big"), eq(1), any());
    }

    @Test
    void missingCsvRedownloadsIntoTheSameDirectory() throws Exception {
        stubDownload("ds_a", 1, "aaa", "h,v\n1,2\n");
        Path first = cache.resolve("ds_a", 1, "aaa");
        cache.endSandboxCopy(first);
        Files.delete(first);
        Path restored = cache.resolveFromRegisteredCsv(first);
        cache.endSandboxCopy(restored);
        assertEquals(first, restored);
        assertTrue(Files.isRegularFile(restored));
        assertEquals(2, downloadCount.get());
    }

    @Test
    void missingCsvAfterVersionChangeStillUsesFirstMountDirectory() throws Exception {
        stubDownload("ds_a", 1, "aaa", "h,v\n1,2\n");
        stubDownload("ds_a", 2, "bbb", "h,v\n3,4\n");
        Path first = cache.resolve("ds_a", 1, "aaa");
        cache.endSandboxCopy(first);
        Files.delete(first);
        Path current = cache.resolve("ds_a", 2, "bbb");
        cache.endSandboxCopy(current);
        Path restored = cache.resolveFromRegisteredCsv(first);
        cache.endSandboxCopy(restored);
        assertEquals(first, restored);
        assertTrue(first.getParent().getFileName().toString().contains("v1-"));
        assertNotEquals(current, restored);
        assertEquals(3, downloadCount.get());
    }

    @Test
    void publicCapsMatchCapacityDecision() {
        assertEquals(5L * 1024 * 1024 * 1024, PlatformObjectContentCache.DEFAULT_MAX_TOTAL_BYTES);
        assertEquals(512L * 1024 * 1024, PlatformObjectContentCache.DEFAULT_MAX_ENTRY_BYTES);
        assertEquals(512, PlatformObjectContentCache.DEFAULT_MAX_ENTRIES);
    }

    private Path resolveThenRelease(String objectId, int version, String checksum) {
        Path csv = cache.resolve(objectId, version, checksum);
        cache.endSandboxCopy(csv);
        return csv;
    }
}
