package world.willfrog.agent.platform.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import world.willfrog.agent.platform.artifact.AgentRunArtifact;

import java.util.List;

@Mapper
public interface AgentRunArtifactMapper {
    int insertIgnore(AgentRunArtifact artifact);

    AgentRunArtifact findByIdentity(
            @Param("runId") String runId,
            @Param("taskId") String taskId,
            @Param("filename") String filename);

    AgentRunArtifact findByArtifactId(@Param("artifactId") String artifactId);

    List<AgentRunArtifact> listByRunId(@Param("runId") String runId);
}
