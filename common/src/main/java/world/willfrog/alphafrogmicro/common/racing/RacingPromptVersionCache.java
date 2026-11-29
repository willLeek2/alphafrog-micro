package world.willfrog.alphafrogmicro.common.racing;

import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;
import world.willfrog.racing.idl.PromptSetVersion;
import world.willfrog.racing.idl.PromptSetVersionRef;
import world.willfrog.racing.idl.PromptVersion;
import world.willfrog.racing.idl.PromptVersionRef;

/**
 * 进程内按不可变版本号保存集合定义与提示词正文。
 * 键为环境、平台实例编号、集合编号或提示词编号，以及版本号。
 */
public final class RacingPromptVersionCache {
    private final ConcurrentHashMap<Key, PromptSetVersion> sets = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<Key, PromptVersion> versions = new ConcurrentHashMap<>();

    public PromptSetVersion set(PromptSetVersionRef reference) {
        return sets.get(Key.of(reference));
    }

    public void putSet(PromptSetVersion version) {
        Objects.requireNonNull(version, "version");
        sets.put(Key.of(version.getReference()), version);
    }

    public PromptVersion version(PromptVersionRef reference) {
        return versions.get(Key.of(reference));
    }

    public void putVersion(PromptVersion version) {
        Objects.requireNonNull(version, "version");
        versions.put(Key.of(version.getReference()), version);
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
