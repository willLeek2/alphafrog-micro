package world.willfrog.alphafrogmicro.common.dao.agent;

import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Result;
import org.apache.ibatis.annotations.Results;
import org.apache.ibatis.annotations.Select;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.agent.platform.entity.WorkspaceArchiveVersion;

import java.util.List;
import java.util.UUID;

/**
 * 用户与管理员查询归档版本时直接读运行主表和版本表，不绕行管理员分页扫描。
 */
@Mapper
public interface WorkspaceArchiveQueryDao {

    @Select("SELECT id, user_id, ext::text AS ext FROM alphafrog_agent_run WHERE id = #{runId} LIMIT 1")
    @Results(id = "archiveRunRow", value = {
            @Result(property = "id", column = "id"),
            @Result(property = "userId", column = "user_id"),
            @Result(property = "ext", column = "ext")
    })
    AgentRun findRunById(@Param("runId") String runId);

    @Select("SELECT id, user_id, ext::text AS ext FROM alphafrog_agent_run "
            + "WHERE id = #{runId} AND user_id = #{userId} AND user_hidden_at IS NULL LIMIT 1")
    @Results(id = "archiveOwnedRunRow", value = {
            @Result(property = "id", column = "id"),
            @Result(property = "userId", column = "user_id"),
            @Result(property = "ext", column = "ext")
    })
    AgentRun findOwnedVisibleRun(@Param("runId") String runId, @Param("userId") String userId);

    @Select("SELECT logical_workspace_id::text FROM alphafrog_sandbox_workspace_version "
            + "WHERE run_id = #{runId} ORDER BY created_at DESC, version_id DESC LIMIT 1")
    String findLogicalWorkspaceIdByRunId(@Param("runId") String runId);

    @Select("SELECT logical_workspace_id::text FROM alphafrog_sandbox_workspace_version "
            + "WHERE run_id = #{runId} AND user_id = #{userId} "
            + "ORDER BY created_at DESC, version_id DESC LIMIT 1")
    String findLogicalWorkspaceIdByRunIdAndUserId(@Param("runId") String runId, @Param("userId") String userId);

    @Select("SELECT user_id FROM alphafrog_sandbox_workspace_version "
            + "WHERE run_id = #{runId} ORDER BY created_at DESC, version_id DESC LIMIT 1")
    String findUserIdByRunId(@Param("runId") String runId);

    default List<WorkspaceArchiveVersion> listByLogicalWorkspaceId(String logicalWorkspaceId, String userId) {
        if (!isUuid(logicalWorkspaceId) || userId == null || userId.isBlank()) {
            return List.of();
        }
        return selectByLogicalWorkspaceIdAndUser(logicalWorkspaceId, userId);
    }

    @Select("SELECT version_id, logical_workspace_id, workspace_id, run_id, user_id, parent_version_id, "
            + "object_key, archive_sha256, archive_size_bytes, file_count, status, terminal_status, "
            + "reject_reason, soft_limit_exceeded, skipped_entries::text AS skipped_entries, created_at "
            + "FROM alphafrog_sandbox_workspace_version "
            + "WHERE logical_workspace_id = #{logicalWorkspaceId}::uuid AND user_id = #{userId} "
            + "ORDER BY created_at DESC, version_id DESC")
    @Results(id = "archiveVersionRow", value = {
            @Result(property = "versionId", column = "version_id"),
            @Result(property = "logicalWorkspaceId", column = "logical_workspace_id"),
            @Result(property = "workspaceId", column = "workspace_id"),
            @Result(property = "runId", column = "run_id"),
            @Result(property = "userId", column = "user_id"),
            @Result(property = "parentVersionId", column = "parent_version_id"),
            @Result(property = "objectKey", column = "object_key"),
            @Result(property = "archiveSha256", column = "archive_sha256"),
            @Result(property = "archiveSizeBytes", column = "archive_size_bytes"),
            @Result(property = "fileCount", column = "file_count"),
            @Result(property = "status", column = "status"),
            @Result(property = "terminalStatus", column = "terminal_status"),
            @Result(property = "rejectReason", column = "reject_reason"),
            @Result(property = "softLimitExceeded", column = "soft_limit_exceeded"),
            @Result(property = "skippedEntries", column = "skipped_entries"),
            @Result(property = "createdAt", column = "created_at")
    })
    List<WorkspaceArchiveVersion> selectByLogicalWorkspaceIdAndUser(
            @Param("logicalWorkspaceId") String logicalWorkspaceId,
            @Param("userId") String userId);

    default WorkspaceArchiveVersion findVersionById(String versionId) {
        if (!isUuid(versionId)) {
            return null;
        }
        return selectVersionById(versionId);
    }

    @Select("SELECT version_id, logical_workspace_id, workspace_id, run_id, user_id, parent_version_id, "
            + "object_key, archive_sha256, archive_size_bytes, file_count, status, terminal_status, "
            + "reject_reason, soft_limit_exceeded, skipped_entries::text AS skipped_entries, created_at "
            + "FROM alphafrog_sandbox_workspace_version "
            + "WHERE version_id = #{versionId}::uuid")
    @Results(id = "archiveVersionByIdRow", value = {
            @Result(property = "versionId", column = "version_id"),
            @Result(property = "logicalWorkspaceId", column = "logical_workspace_id"),
            @Result(property = "workspaceId", column = "workspace_id"),
            @Result(property = "runId", column = "run_id"),
            @Result(property = "userId", column = "user_id"),
            @Result(property = "parentVersionId", column = "parent_version_id"),
            @Result(property = "objectKey", column = "object_key"),
            @Result(property = "archiveSha256", column = "archive_sha256"),
            @Result(property = "archiveSizeBytes", column = "archive_size_bytes"),
            @Result(property = "fileCount", column = "file_count"),
            @Result(property = "status", column = "status"),
            @Result(property = "terminalStatus", column = "terminal_status"),
            @Result(property = "rejectReason", column = "reject_reason"),
            @Result(property = "softLimitExceeded", column = "soft_limit_exceeded"),
            @Result(property = "skippedEntries", column = "skipped_entries"),
            @Result(property = "createdAt", column = "created_at")
    })
    WorkspaceArchiveVersion selectVersionById(@Param("versionId") String versionId);

    static boolean isUuid(String value) {
        if (value == null || value.isBlank()) {
            return false;
        }
        try {
            UUID.fromString(value);
            return true;
        } catch (IllegalArgumentException ignored) {
            return false;
        }
    }
}
