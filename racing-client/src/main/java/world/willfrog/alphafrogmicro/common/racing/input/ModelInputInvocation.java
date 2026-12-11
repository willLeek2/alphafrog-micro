package world.willfrog.alphafrogmicro.common.racing.input;

import java.util.Objects;
import java.util.UUID;

/** 一次逻辑调用的不可变输入上下文。 */
public record ModelInputInvocation(UUID logicalCallId, String endpointName,
                                   ModelInputSources sources, ModelInputStore store) {
    public ModelInputInvocation {
        Objects.requireNonNull(logicalCallId, "logicalCallId");
        Objects.requireNonNull(endpointName, "endpointName");
        Objects.requireNonNull(sources, "sources");
        Objects.requireNonNull(store, "store");
    }

    public static ModelInputInvocation start(String endpointName, ModelInputSources sources,
                                              ModelInputStore store) {
        return new ModelInputInvocation(UUID.randomUUID(), endpointName, sources, store);
    }

    public ModelInputInvocation nextLogicalCall() {
        return start(endpointName, sources, store);
    }
}
