package world.willfrog.agent.platform.entity;

import lombok.Data;

/**
 * 超出保留数或到期后的归档淘汰重试记录。对象删除失败时保留此行，不先删版本记录。
 */
@Data
public class WorkspaceArchivePrune {
    private String pruneId;
    private String versionId;
    private String workspaceId;
    private String logicalWorkspaceId;
    private String objectKey;
    private String runId;
    private String laneTag;
    private String status;
    private String errorText;
    private int attemptCount;
}
