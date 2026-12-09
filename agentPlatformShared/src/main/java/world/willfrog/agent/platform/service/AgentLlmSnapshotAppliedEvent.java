package world.willfrog.agent.platform.service;

import world.willfrog.agent.platform.config.AgentLlmProperties;

/**
 * 本地 {@code agent-llm} 快照替换成功后发出。
 *
 * <p>加载器只替换自己的内存快照，不调用分发器。分发器监听本事件后自行读取
 * {@link AgentLlmLocalConfigLoader#current()} / {@link AgentLlmLocalConfigLoader#currentSnapshot()}。</p>
 */
public final class AgentLlmSnapshotAppliedEvent {

    private final AgentLlmProperties properties;

    public AgentLlmSnapshotAppliedEvent(AgentLlmProperties properties) {
        this.properties = properties;
    }

    public AgentLlmProperties properties() {
        return properties;
    }
}
