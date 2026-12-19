package world.willfrog.agent.platform.entity;

import lombok.Data;

/**
 * 沙箱工作区归档版本行，供创建 Run 时核验并冻结恢复来源。
 */
@Data
public class WorkspaceArchiveVersion {
    private String versionId;
    private String logicalWorkspaceId;
    private String workspaceId;
    private String runId;
    private String userId;
    private String parentVersionId;
    private String objectKey;
    private String archiveSha256;
    private Long archiveSizeBytes;
    private Integer fileCount;
    private String status;
    private String terminalStatus;
    private String rejectReason;
    private Boolean softLimitExceeded;
    private String skippedEntries;
    private java.time.OffsetDateTime createdAt;
}
