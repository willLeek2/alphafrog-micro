package world.willfrog.agent.platform.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import java.time.OffsetDateTime;

@Mapper
public interface WorkspaceArchiveJobMapper {

    int insertFrozenSnapshot(@Param("jobId") String jobId,
                             @Param("runId") String runId,
                             @Param("userId") String userId,
                             @Param("completedAt") OffsetDateTime completedAt,
                             @Param("terminalStatus") String terminalStatus,
                             @Param("parentVersionId") String parentVersionId);

    boolean hasSucceeded(@Param("runId") String runId);

    int markStatus(@Param("runId") String runId,
                   @Param("completedAt") OffsetDateTime completedAt,
                   @Param("status") String status,
                   @Param("versionId") String versionId,
                   @Param("objectKey") String objectKey,
                   @Param("errorText") String errorText);
}
