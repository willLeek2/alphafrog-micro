package world.willfrog.agent.platform.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import world.willfrog.agent.platform.entity.WorkspaceArchiveVersion;

@Mapper
public interface WorkspaceArchiveVersionMapper {

    WorkspaceArchiveVersion findById(@Param("versionId") String versionId);

    WorkspaceArchiveVersion findLatestRecoverable(@Param("logicalWorkspaceId") String logicalWorkspaceId);

    java.util.List<WorkspaceArchiveVersion> listByLogicalWorkspaceId(
            @Param("logicalWorkspaceId") String logicalWorkspaceId,
            @Param("userId") String userId);

    String findLogicalWorkspaceIdByRunId(@Param("runId") String runId);
}
