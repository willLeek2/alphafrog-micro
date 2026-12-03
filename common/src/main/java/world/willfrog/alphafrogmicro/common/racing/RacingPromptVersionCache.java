package world.willfrog.alphafrogmicro.common.racing;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;
import world.willfrog.racing.idl.PromptSetVersion;
import world.willfrog.racing.idl.PromptSetVersionRef;
import world.willfrog.racing.idl.PromptVersion;
import world.willfrog.racing.idl.PromptVersionRef;

/**
 * 进程内按不可变版本号保存集合定义与提示词正文。
 * 键为环境、平台实例编号、集合编号或提示词编号，以及版本号。
 * 两个映射各自有条数上限；写入使条目数超过上限时立刻淘汰最久未使用的条目。
 */
public final class RacingPromptVersionCache {
    public static final int DEFAULT_SET_MAX_ENTRIES = 256;
    public static final int DEFAULT_VERSION_MAX_ENTRIES = 1024;
    public static final String SET_MAX_PROPERTY = "RACING_PROMPT_SET_CACHE_MAX_ENTRIES";
    public static final String VERSION_MAX_PROPERTY = "RACING_PROMPT_VERSION_CACHE_MAX_ENTRIES";

    private final ReentrantLock lock = new ReentrantLock();
    private final LinkedHashMap<Key, PromptSetVersion> sets;
    private final LinkedHashMap<Key, PromptVersion> versions;
    private final int setMaxEntries;
    private final int versionMaxEntries;

    public RacingPromptVersionCache() {
        this(DEFAULT_SET_MAX_ENTRIES, DEFAULT_VERSION_MAX_ENTRIES);
    }

    public RacingPromptVersionCache(int setMaxEntries, int versionMaxEntries) {
        if (setMaxEntries < 1 || versionMaxEntries < 1) {
            throw new IllegalArgumentException("提示词缓存条数上限必须是正整数");
        }
        this.setMaxEntries = setMaxEntries;
        this.versionMaxEntries = versionMaxEntries;
        this.sets = bounded(setMaxEntries);
        this.versions = bounded(versionMaxEntries);
    }

    public static RacingPromptVersionCache fromEnvironment(Function<String, String> properties) {
        Objects.requireNonNull(properties, "properties");
        return new RacingPromptVersionCache(
                parseLimit(properties.apply(SET_MAX_PROPERTY), DEFAULT_SET_MAX_ENTRIES),
                parseLimit(properties.apply(VERSION_MAX_PROPERTY), DEFAULT_VERSION_MAX_ENTRIES));
    }

    public PromptSetVersion set(PromptSetVersionRef reference) {
        Key key = Key.of(reference);
        lock.lock();
        try {
            return sets.get(key);
        } finally {
            lock.unlock();
        }
    }

    public void putSet(PromptSetVersion version) {
        Objects.requireNonNull(version, "version");
        Key key = Key.of(version.getReference());
        lock.lock();
        try {
            sets.put(key, version);
        } finally {
            lock.unlock();
        }
    }

    public PromptVersion version(PromptVersionRef reference) {
        Key key = Key.of(reference);
        lock.lock();
        try {
            return versions.get(key);
        } finally {
            lock.unlock();
        }
    }

    public void putVersion(PromptVersion version) {
        Objects.requireNonNull(version, "version");
        Key key = Key.of(version.getReference());
        lock.lock();
        try {
            versions.put(key, version);
        } finally {
            lock.unlock();
        }
    }

    int setMaxEntries() {
        return setMaxEntries;
    }

    int versionMaxEntries() {
        return versionMaxEntries;
    }

    int setSize() {
        lock.lock();
        try {
            return sets.size();
        } finally {
            lock.unlock();
        }
    }

    int versionSize() {
        lock.lock();
        try {
            return versions.size();
        } finally {
            lock.unlock();
        }
    }

    static int parseLimit(String raw, int defaultValue) {
        if (raw == null) {
            return defaultValue;
        }
        String trimmed = raw.strip();
        if (trimmed.isEmpty()) {
            return defaultValue;
        }
        try {
            int value = Integer.parseInt(trimmed);
            return value > 0 ? value : defaultValue;
        } catch (NumberFormatException ignored) {
            return defaultValue;
        }
    }

    private static <V> LinkedHashMap<Key, V> bounded(int maxEntries) {
        return new LinkedHashMap<>(16, 0.75f, true) {
            @Override
            protected boolean removeEldestEntry(Map.Entry<Key, V> eldest) {
                return size() > maxEntries;
            }
        };
    }

    record Key(String environment, String scopeInstanceId, String id, long version) {
        static Key of(PromptSetVersionRef reference) {
            return new Key(reference.getScope().getEnvironment(), reference.getScope().getScopeInstanceId(),
                    reference.getPromptSetId(), reference.getVersion());
        }

        static Key of(PromptVersionRef reference) {
            return new Key(reference.getScope().getEnvironment(), reference.getScope().getScopeInstanceId(),
                    reference.getPromptId(), reference.getVersion());
        }
    }
}
