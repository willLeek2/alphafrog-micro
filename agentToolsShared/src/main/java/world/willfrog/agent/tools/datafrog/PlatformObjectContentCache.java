package world.willfrog.agent.tools.datafrog;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import world.willfrog.datafrog.idl.DataObjectCard;

import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Comparator;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.ExecutionException;

/**
 * 平台对象本地文件缓存。键为 {@code (objectId, version, contentChecksum)} 三段；
 * 命中返回已落盘 CSV 路径，未命中则下载分片、校验摘要、转换成表格后原子落盘。
 *
 * <p>容量：总容量 5GB、单条 512MB、最多 512 条。超过单条上限的对象不进缓存，仍返回本次转换出的表格路径。
 * 淘汰按总容量加最近访问时间。防淘汰标记在工具返回时解除，因此「正在拷贝到沙箱的文件暂不淘汰」
 * 只覆盖到工具返回为止；后台沙箱任务之后读取这些文件时不再受标记保护。</p>
 */
@Component
@Slf4j
public class PlatformObjectContentCache {

    /** 缓存总容量上限：5GB。 */
    public static final long DEFAULT_MAX_TOTAL_BYTES = 5L * 1024 * 1024 * 1024;
    /** 单条对象上限：512MB。超过则不进缓存。 */
    public static final long DEFAULT_MAX_ENTRY_BYTES = 512L * 1024 * 1024;
    /** 缓存条目条数上限。 */
    public static final int DEFAULT_MAX_ENTRIES = 512;

    static final String CSV_FILE_NAME = "data.csv";
    static final String META_FILE_NAME = "meta.json";

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final DataFrogObjectClient client;
    private final Path rootDir;
    private final long maxTotalBytes;
    private final long maxEntryBytes;
    private final int maxEntries;

    private final ConcurrentMap<CacheKey, CacheEntry> entries = new ConcurrentHashMap<>();
    private final ConcurrentMap<CacheKey, CompletableFuture<Path>> inflight = new ConcurrentHashMap<>();
    private final ConcurrentMap<Path, Integer> sandboxCopyPins = new ConcurrentHashMap<>();

    @Autowired
    public PlatformObjectContentCache(
            DataFrogObjectClient client,
            @Value("${agent.tools.market-data.dataset.database-fetched-path:/data/database_fetched}")
            String databaseFetchedPath,
            @Value("${agent.platform-object-cache.max-total-bytes:5368709120}") long maxTotalBytes,
            @Value("${agent.platform-object-cache.max-entry-bytes:536870912}") long maxEntryBytes,
            @Value("${agent.platform-object-cache.max-entries:512}") int maxEntries) {
        this(client, Path.of(databaseFetchedPath), maxTotalBytes, maxEntryBytes, maxEntries);
    }

    public PlatformObjectContentCache(
            DataFrogObjectClient client,
            Path rootDir,
            long maxTotalBytes,
            long maxEntryBytes,
            int maxEntries) {
        this.client = client;
        this.rootDir = rootDir.toAbsolutePath().normalize();
        this.maxTotalBytes = maxTotalBytes;
        this.maxEntryBytes = maxEntryBytes;
        this.maxEntries = maxEntries;
    }

    /**
     * 按三段键解析本地 CSV 路径。命中直接返回；未命中则下载、校验、转换后原子落盘。
     */
    public Path resolve(String objectId, int version, String contentChecksum) {
        requireSafeSegment(objectId, "objectId");
        requireSafeSegment(contentChecksum, "contentChecksum");
        if (version <= 0) {
            throw new IllegalArgumentException("version must be positive, got " + version);
        }
        CacheKey key = new CacheKey(objectId, version, contentChecksum);
        Path hit = lookupHit(key);
        if (hit != null) {
            return pinForCaller(hit);
        }
        CompletableFuture<Path> created = new CompletableFuture<>();
        CompletableFuture<Path> existing = inflight.putIfAbsent(key, created);
        if (existing != null) {
            return pinForCaller(joinInflight(existing));
        }
        try {
            Path path = loadAndStore(key);
            created.complete(path);
            return pinForCaller(path);
        } catch (RuntimeException failure) {
            created.completeExceptionally(failure);
            throw failure;
        } catch (Exception failure) {
            created.completeExceptionally(failure);
            throw new IllegalStateException("platform object cache resolve failed: " + objectId, failure);
        } finally {
            inflight.remove(key, created);
        }
    }

    /**
     * 按第一次挂载留下的 CSV 路径还原三段键再解析。目录名是 {@code v<版本>-<摘要>}。
     * 对象当前版本变化时仍回到第一次挂载的目录；文件不在则按该版本重新下载。
     */
    public Path resolveFromRegisteredCsv(Path csvPath) {
        if (csvPath == null) {
            throw new IllegalArgumentException("csvPath must not be null");
        }
        Path normalized = csvPath.toAbsolutePath().normalize();
        Path versionDir = normalized.getParent();
        if (versionDir == null) {
            throw new IllegalArgumentException("csvPath has no parent directory: " + csvPath);
        }
        String dirName = versionDir.getFileName().toString();
        if (!dirName.startsWith("v")) {
            throw new IllegalArgumentException("registered csv directory is not v<version>-<checksum>: " + dirName);
        }
        int dash = dirName.indexOf('-');
        if (dash <= 1 || dash >= dirName.length() - 1) {
            throw new IllegalArgumentException("registered csv directory is not v<version>-<checksum>: " + dirName);
        }
        int version;
        try {
            version = Integer.parseInt(dirName.substring(1, dash));
        } catch (NumberFormatException failure) {
            throw new IllegalArgumentException("registered csv directory has no integer version: " + dirName, failure);
        }
        String checksum = dirName.substring(dash + 1);
        Path objectDir = versionDir.getParent();
        if (objectDir == null) {
            throw new IllegalArgumentException("registered csv path is missing object id: " + csvPath);
        }
        return resolve(objectDir.getFileName().toString(), version, checksum);
    }

    /** 标记该 CSV 正在拷贝到沙箱：淘汰时跳过，拷贝结束后再进入淘汰。 */
    public void beginSandboxCopy(Path csvPath) {
        if (csvPath == null) {
            return;
        }
        Path normalized = csvPath.toAbsolutePath().normalize();
        sandboxCopyPins.merge(normalized, 1, Integer::sum);
    }

    public void endSandboxCopy(Path csvPath) {
        if (csvPath == null) {
            return;
        }
        Path normalized = csvPath.toAbsolutePath().normalize();
        sandboxCopyPins.computeIfPresent(normalized, (path, count) -> count <= 1 ? null : count - 1);
    }

    private Path pinForCaller(Path csvPath) {
        beginSandboxCopy(csvPath);
        return csvPath;
    }

    int sandboxCopyPinCount(Path csvPath) {
        if (csvPath == null) {
            return 0;
        }
        Integer pins = sandboxCopyPins.get(csvPath.toAbsolutePath().normalize());
        return pins == null ? 0 : pins;
    }

    long cachedEntryCount() {
        return entries.size();
    }

    boolean isCached(String objectId, int version, String contentChecksum) {
        return entries.containsKey(new CacheKey(objectId, version, contentChecksum));
    }

    private Path lookupHit(CacheKey key) {
        CacheEntry memory = entries.get(key);
        if (memory != null && Files.isRegularFile(memory.csvPath())) {
            if (checksumMatches(memory.dir(), key.contentChecksum())) {
                touch(key, memory);
                return memory.csvPath();
            }
            evictEntry(key, memory);
        }
        Path dir = directoryFor(key);
        Path csv = dir.resolve(CSV_FILE_NAME);
        if (!Files.isRegularFile(csv)) {
            return null;
        }
        if (!checksumMatches(dir, key.contentChecksum())) {
            deleteQuietly(csv);
            deleteQuietly(dir.resolve(META_FILE_NAME));
            return null;
        }
        long bytes = sizeQuietly(csv);
        CacheEntry restored = new CacheEntry(key, dir, csv, bytes, System.currentTimeMillis());
        entries.put(key, restored);
        return csv;
    }

    private Path loadAndStore(CacheKey key) throws Exception {
        Path hitAfterWait = lookupHit(key);
        if (hitAfterWait != null) {
            return hitAfterWait;
        }
        DownloadedContent downloaded = downloadWithRetry(key);
        Path csvPath;
        if (downloaded.bytes() > maxEntryBytes) {
            csvPath = writeUncached(key, downloaded);
        } else {
            csvPath = writeCached(key, downloaded);
        }
        cleanupParts(downloaded.partFiles(), downloaded.partsDir());
        return csvPath;
    }

    private DownloadedContent downloadWithRetry(CacheKey key) {
        DataFrogObjectClient.ChecksumMismatchException lastMismatch = null;
        for (int attempt = 0; attempt < 2; attempt++) {
            Path partsDir = directoryFor(key).resolve("parts-" + UUID.randomUUID());
            try {
                DataFrogObjectClient.ObjectContent content =
                        client.readAllObjectData(key.objectId(), key.version(), partsDir);
                String actual = content.card() == null ? "" : content.card().getContentChecksum();
                if (actual == null || actual.isBlank() || !actual.equalsIgnoreCase(key.contentChecksum())) {
                    throw new DataFrogObjectClient.ChecksumMismatchException(
                            key.contentChecksum(), actual == null ? "" : actual);
                }
                long bytes = 0L;
                for (Path part : content.partFiles()) {
                    bytes += sizeQuietly(part);
                }
                return new DownloadedContent(content.card(), content.partFiles(), partsDir, bytes);
            } catch (DataFrogObjectClient.ChecksumMismatchException mismatch) {
                lastMismatch = mismatch;
                deleteRecursively(partsDir);
            } catch (RuntimeException failure) {
                deleteRecursively(partsDir);
                throw failure;
            }
        }
        throw lastMismatch;
    }

    private Path writeCached(CacheKey key, DownloadedContent downloaded) throws IOException {
        Path dir = directoryFor(key);
        Files.createDirectories(dir);
        Path csv = dir.resolve(CSV_FILE_NAME);
        convertAtomic(downloaded.partFiles(), csv);
        long csvBytes = sizeQuietly(csv);
        writeMetaAtomic(dir, key, downloaded.card(), csvBytes);
        CacheEntry entry = new CacheEntry(key, dir, csv, csvBytes, System.currentTimeMillis());
        entries.put(key, entry);
        evictIfNeeded();
        if (!entries.containsKey(key)) {
            // 刚写入时还没有防淘汰标记。其余条目若都带着标记且总量超限，
            // 容量清理可能删掉这个刚落盘的文件；调用方拿到的路径此时可能已经不存在。
            return csv;
        }
        return csv;
    }

    private Path writeUncached(CacheKey key, DownloadedContent downloaded) throws IOException {
        Path dir = rootDir.resolve("platform_objects")
                .resolve(key.objectId())
                .resolve("uncached-" + UUID.randomUUID());
        Files.createDirectories(dir);
        Path csv = dir.resolve(CSV_FILE_NAME);
        convertAtomic(downloaded.partFiles(), csv);
        writeMetaAtomic(dir, key, downloaded.card(), sizeQuietly(csv));
        log.info("platform object exceeds cache entry cap, skip cache: objectId={} version={} bytes={}",
                key.objectId(), key.version(), downloaded.bytes());
        return csv;
    }

    private void convertAtomic(List<Path> partFiles, Path csv) throws IOException {
        Files.createDirectories(csv.getParent());
        Path tmp = csv.resolveSibling(csv.getFileName() + ".tmp-" + UUID.randomUUID());
        try {
            client.parquetToCsv(partFiles, tmp);
            atomicMove(tmp, csv);
        } catch (RuntimeException | IOException failure) {
            deleteQuietly(tmp);
            throw failure;
        }
    }

    private void writeMetaAtomic(Path dir, CacheKey key, DataObjectCard card, long bytes) throws IOException {
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("objectId", key.objectId());
        meta.put("version", key.version());
        meta.put("contentChecksum", key.contentChecksum());
        meta.put("bytes", bytes);
        meta.put("format", "csv");
        if (card != null) {
            meta.put("rowCount", card.getRowCount());
            meta.put("name", card.getName());
        }
        Path metaPath = dir.resolve(META_FILE_NAME);
        Path tmp = metaPath.resolveSibling(META_FILE_NAME + ".tmp-" + UUID.randomUUID());
        try {
            Files.write(tmp, MAPPER.writeValueAsBytes(meta));
            atomicMove(tmp, metaPath);
        } catch (IOException failure) {
            deleteQuietly(tmp);
            throw failure;
        }
    }

    private boolean checksumMatches(Path dir, String expectedChecksum) {
        Path metaPath = dir.resolve(META_FILE_NAME);
        if (!Files.isRegularFile(metaPath)) {
            return false;
        }
        try {
            Map<?, ?> meta = MAPPER.readValue(metaPath.toFile(), Map.class);
            Object stored = meta.get("contentChecksum");
            return stored != null && expectedChecksum.equalsIgnoreCase(String.valueOf(stored));
        } catch (IOException e) {
            return false;
        }
    }

    private void touch(CacheKey key, CacheEntry current) {
        entries.put(key, current.touched(System.currentTimeMillis()));
    }

    private void evictIfNeeded() {
        synchronized (this) {
            while (overCapacity()) {
                CacheEntry victim = findLruIdle();
                if (victim == null) {
                    return;
                }
                evictEntry(victim.key(), victim);
            }
        }
    }

    private boolean overCapacity() {
        if (entries.size() > maxEntries) {
            return true;
        }
        long total = 0L;
        for (CacheEntry entry : entries.values()) {
            total += entry.bytes();
        }
        return total > maxTotalBytes;
    }

    private CacheEntry findLruIdle() {
        return entries.values().stream()
                .filter(entry -> !isPinned(entry.csvPath()))
                .min(Comparator.comparingLong(CacheEntry::lastAccessMillis))
                .orElse(null);
    }

    private boolean isPinned(Path csvPath) {
        Integer pins = sandboxCopyPins.get(csvPath.toAbsolutePath().normalize());
        return pins != null && pins > 0;
    }

    private void evictEntry(CacheKey key, CacheEntry entry) {
        entries.remove(key, entry);
        deleteQuietly(entry.csvPath());
        deleteQuietly(entry.dir().resolve(META_FILE_NAME));
        try {
            Files.deleteIfExists(entry.dir());
        } catch (IOException ignored) {
            // 目录非空时留给下次清扫。
        }
    }

    private Path directoryFor(CacheKey key) {
        return rootDir.resolve("platform_objects")
                .resolve(key.objectId())
                .resolve("v" + key.version() + "-" + key.contentChecksum());
    }

    private static Path joinInflight(CompletableFuture<Path> future) {
        try {
            return future.get();
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("interrupted while waiting for platform object cache", interrupted);
        } catch (ExecutionException execution) {
            Throwable cause = execution.getCause() == null ? execution : execution.getCause();
            if (cause instanceof RuntimeException runtime) {
                throw runtime;
            }
            throw new IllegalStateException("platform object cache download failed", cause);
        }
    }

    private static void atomicMove(Path from, Path to) throws IOException {
        try {
            Files.move(from, to, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException unsupported) {
            Files.move(from, to, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private static void requireSafeSegment(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " must not be blank");
        }
        if (value.indexOf('/') >= 0 || value.indexOf('\\') >= 0
                || ".".equals(value) || "..".equals(value)
                || Path.of(value).isAbsolute()) {
            throw new IllegalArgumentException(
                    name + " must be a single path segment without separators: " + value);
        }
    }

    private static long sizeQuietly(Path path) {
        try {
            return Files.size(path);
        } catch (IOException e) {
            return 0L;
        }
    }

    private static void deleteQuietly(Path path) {
        try {
            Files.deleteIfExists(path);
        } catch (IOException ignored) {
            // 尽力清理。
        }
    }

    private static void cleanupParts(List<Path> partFiles, Path partsDir) {
        if (partFiles != null) {
            for (Path part : partFiles) {
                deleteQuietly(part);
            }
        }
        deleteRecursively(partsDir);
    }

    private static void deleteRecursively(Path dir) {
        if (dir == null) {
            return;
        }
        try {
            if (Files.isSymbolicLink(dir) || !Files.isDirectory(dir)) {
                Files.deleteIfExists(dir);
                return;
            }
            try (DirectoryStream<Path> children = Files.newDirectoryStream(dir)) {
                Iterator<Path> iterator = children.iterator();
                while (iterator.hasNext()) {
                    deleteRecursively(iterator.next());
                }
            }
            Files.deleteIfExists(dir);
        } catch (IOException e) {
            // 尽力清理 part 临时目录。
        }
    }

    record CacheKey(String objectId, int version, String contentChecksum) {
    }

    record CacheEntry(CacheKey key, Path dir, Path csvPath, long bytes, long lastAccessMillis) {
        CacheEntry touched(long now) {
            return new CacheEntry(key, dir, csvPath, bytes, now);
        }
    }

    record DownloadedContent(DataObjectCard card, List<Path> partFiles, Path partsDir, long bytes) {
        DownloadedContent {
            partFiles = partFiles == null ? List.of() : List.copyOf(partFiles);
        }
    }
}
