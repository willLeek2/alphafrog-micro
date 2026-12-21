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

    List<WorkspaceArchiveJob> listRetryable(@Param("limit") int limit,
                                            @Param("deploymentId") String deploymentId,
                                            @Param("laneTag") String laneTag);

    int touchUpdatedAt(@Param("runId") String runId,
                       @Param("completedAt") OffsetDateTime completedAt);

    int markStatus(@Param("runId") String runId,
                   @Param("completedAt") OffsetDateTime completedAt,
                   @Param("status") String status,
                   @Param("versionId") String versionId,
                   @Param("objectKey") String objectKey,
                   @Param("errorText") String errorText);

    /** 仅当作业仍是 PENDING 或 FAILED 时写入终态，避免覆盖用户删除触发的停止。 */
    int markStatusIfUnfinished(@Param("runId") String runId,
                               @Param("completedAt") OffsetDateTime completedAt,
                               @Param("status") String status,
                               @Param("versionId") String versionId,
                               @Param("objectKey") String objectKey,
                               @Param("errorText") String errorText);

    /** 把尚未成功的归档作业标为已停止，供删除请求先停归档再按未归档隐藏。 */
    int markAbandonedIfUnfinished(@Param("runId") String runId,
                                  @Param("reason") String reason);
}
