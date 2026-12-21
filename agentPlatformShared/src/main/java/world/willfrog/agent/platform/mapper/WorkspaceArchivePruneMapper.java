package world.willfrog.agent.platform.mapper;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import world.willfrog.agent.platform.entity.WorkspaceArchivePrune;

import java.util.List;

@Mapper
public interface WorkspaceArchivePruneMapper {

    int upsertPending(@Param("pruneId") String pruneId,
                      @Param("versionId") String versionId,
                      @Param("workspaceId") String workspaceId,
                      @Param("logicalWorkspaceId") String logicalWorkspaceId,
                      @Param("objectKey") String objectKey,
                      @Param("runId") String runId,
                      @Param("laneTag") String laneTag);

    int markAttempt(@Param("versionId") String versionId,
                    @Param("status") String status,
                    @Param("errorText") String errorText);

    List<WorkspaceArchivePrune> listRetryable(@Param("limit") int limit,
                                              @Param("laneTag") String laneTag);
}
