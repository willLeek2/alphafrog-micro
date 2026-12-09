package world.willfrog.agent.platform.artifact;

import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;
import world.willfrog.agent.platform.mapper.AgentRunArtifactMapper;

/**
 * 收割产物写入主库的幂等边界：先 {@code INSERT ... ON CONFLICT DO NOTHING}，
 * 冲突后再按 {@code (runId, taskId, filename)} 回读，写法对齐 {@link world.willfrog.agent.platform.finance.FinanceRecordPersister}。
 */
@Component
public class AgentRunArtifactPersister {
    private final AgentRunArtifactMapper mapper;

    public AgentRunArtifactPersister(AgentRunArtifactMapper mapper) {
        this.mapper = mapper;
    }

    @Transactional
    public AgentRunArtifact persist(AgentRunArtifact artifact) {
        int inserted = mapper.insertIgnore(artifact);
        if (inserted == 0) {
            return mapper.findByIdentity(
                    artifact.getRunId(), artifact.getTaskId(), artifact.getFilename());
        }
        return artifact;
    }
}
