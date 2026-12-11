package world.willfrog.agent.tools.datafrog;

import org.apache.dubbo.rpc.RpcException;
import world.willfrog.agent.workflow.AgentRunDatasetEntry;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 使用已登记的平台对象条目前，确认第一次挂载时的 CSV 还在。
 *
 * <p>运行登记表对同一对象编号只保留第一次挂载的路径。进入缓存的对象文件不在时，
 * 按该路径里的 {@code v<版本>-<摘要>} 重新解析缓存，不用对象当前版本。
 * 超过单条上限、落在 {@code uncached-} 目录的对象不是缓存条目：文件还在就按原路径使用，
 * 不加防淘汰标记；文件不在则要求重新挂载。</p>
 */
public final class PlatformObjectRunFiles {

    private PlatformObjectRunFiles() {
    }

    public static void ensurePresent(PlatformObjectContentCache cache,
                              List<AgentRunDatasetEntry> entries,
                              List<Path> pinnedCachePaths) {
        if (cache == null || entries == null || entries.isEmpty()) {
            return;
        }
        Set<Path> alreadyPinned = new HashSet<>();
        if (pinnedCachePaths != null) {
            for (Path pinned : pinnedCachePaths) {
                if (pinned != null) {
                    alreadyPinned.add(pinned.toAbsolutePath().normalize());
                }
            }
        }
        for (AgentRunDatasetEntry entry : entries) {
            if (entry == null || !entry.isPlatformObject()) {
                continue;
            }
            Path registered = Path.of(entry.persistedPath()).toAbsolutePath().normalize();
            if (isUncachedCsv(registered)) {
                if (Files.isRegularFile(registered)) {
                    continue;
                }
                throw new PlatformObjectRestoreException(
                        PlatformObjectRestoreException.CODE_UNAVAILABLE,
                        PlatformObjectRestoreException.UNCACHED_COPY_REMOVED,
                        Map.of("object_id", entry.originalId()));
            }
            if (alreadyPinned.contains(registered) && Files.isRegularFile(registered)) {
                continue;
            }
            Path restored;
            try {
                restored = cache.resolveFromRegisteredCsv(registered);
            } catch (DataFrogObjectClient.ChecksumMismatchException mismatch) {
                throw new PlatformObjectRestoreException(
                        PlatformObjectRestoreException.CODE_CHECKSUM_MISMATCH,
                        "Platform object content checksum mismatch; refuse to mount corrupted data",
                        Map.of("object_id", entry.originalId(),
                                "expected_checksum", mismatch.expected(),
                                "actual_checksum", mismatch.actual()),
                        mismatch);
            } catch (RpcException rpcFailure) {
                // Dubbo 远程调用失败仍按「对象不可用」处理，保留 object_id 便于定位。
                throw new PlatformObjectRestoreException(
                        PlatformObjectRestoreException.CODE_UNAVAILABLE,
                        "Platform object is unavailable: " + rpcFailure.getMessage(),
                        Map.of("object_id", entry.originalId()),
                        rpcFailure);
            } catch (IllegalArgumentException | IllegalStateException failure) {
                // 只包住缓存路径可预期的输入/状态错误；其它运行时异常原样抛出，
                // 避免把程序错误误报成「平台对象不可用」。
                throw new PlatformObjectRestoreException(
                        PlatformObjectRestoreException.CODE_UNAVAILABLE,
                        "Platform object is unavailable: " + failure.getMessage(),
                        Map.of("object_id", entry.originalId()),
                        failure);
            }
            Path normalized = restored.toAbsolutePath().normalize();
            if (pinnedCachePaths != null) {
                pinnedCachePaths.add(normalized);
            }
            alreadyPinned.add(normalized);
        }
    }

    static boolean isUncachedCsv(Path csvPath) {
        if (csvPath == null) {
            return false;
        }
        Path parent = csvPath.getParent();
        return parent != null && parent.getFileName().toString().startsWith("uncached-");
    }
}
