package world.willfrog.agent.platform.service;

import org.springframework.context.ApplicationEvent;
import world.willfrog.agent.platform.config.AgentLlmProperties;

/**
 * 加载器已经用一份新的 {@link AgentLlmProperties} 替换了自己的内存快照。
 *
 * <p>不修改容器里那个绑环境属性的 {@code AgentLlmProperties} Bean。
 * 启动时第一轮发布可能早于分发器成为监听者；监听者就绪后自行再读加载器快照。</p>
 */
public class AgentLlmSnapshotAppliedEvent extends ApplicationEvent {

    private final AgentLlmProperties snapshot;

    public AgentLlmSnapshotAppliedEvent(Object source, AgentLlmProperties snapshot) {
        super(source);
        this.snapshot = snapshot;
    }

    public AgentLlmProperties getSnapshot() {
        return snapshot;
    }
}
