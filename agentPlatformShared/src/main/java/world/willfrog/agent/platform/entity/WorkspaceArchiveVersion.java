package world.willfrog.agent.platform.entity;

import lombok.Data;

/**
 * 沙箱工作区归档版本行，供创建 Run 时核验并冻结恢复来源。
 */
@Data
public class WorkspaceArchiveVersion {
    private String versionId;
    private String logicalWorkspaceId;
    private String userId;
    private String objectKey;
    private String archiveSha256;
    private String status;
}
