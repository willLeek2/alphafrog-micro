package world.willfrog.agent.platform.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import world.willfrog.agent.platform.entity.WorkspaceArchiveJob;

import java.time.OffsetDateTime;
import java.util.List;

@Mapper
public interface WorkspaceArchiveJobMapper {

    int insertFrozenSnapshot(@Param("jobId") String jobId,
                             @Param("runId") String runId,
                             @Param("userId") String userId,
                             @Param("completedAt") OffsetDateTime completedAt,
                             @Param("terminalStatus") String terminalStatus,
                             @Param("parentVersionId") String parentVersionId);

    boolean hasSucceeded(@Param("runId") String runId);

    WorkspaceArchiveJob findByRunAndCompletedAt(@Param("runId") String runId,
                                                @Param("completedAt") OffsetDateTime completedAt);

    String findLatestSucceededVersionId(@Param("runId") String runId);

    List<WorkspaceArchiveJob> listRetryable(@Param("limit") int limit);

    int markStatus(@Param("runId") String runId,
                   @Param("completedAt") OffsetDateTime completedAt,
                   @Param("status") String status,
                   @Param("versionId") String versionId,
                   @Param("objectKey") String objectKey,
                   @Param("errorText") String errorText);
}
