package world.willfrog.agent.tools.datafrog;

import world.willfrog.agent.workflow.AgentRunDatasetEntry;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * 使用已登记的平台对象条目前，确认第一次挂载时的 CSV 还在。
 *
 * <p>运行登记表对同一对象编号只保留第一次挂载的路径。文件不在时按该路径里的
 * {@code v<版本>-<摘要>} 重新解析缓存，不用对象当前版本。</p>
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
            if (alreadyPinned.contains(registered) && Files.isRegularFile(registered)) {
                continue;
            }
            Path restored = cache.resolveFromRegisteredCsv(registered);
            Path normalized = restored.toAbsolutePath().normalize();
            if (pinnedCachePaths != null) {
                pinnedCachePaths.add(normalized);
            }
            alreadyPinned.add(normalized);
        }
    }
}
