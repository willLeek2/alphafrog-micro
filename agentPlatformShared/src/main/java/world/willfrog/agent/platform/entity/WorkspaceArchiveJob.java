package world.willfrog.agent.platform.entity;

import lombok.Data;

import java.time.OffsetDateTime;

/**
 * 运行终态时冻结的工作区归档快照，供异步上传与补偿重试读取，不回读运行主表的完成时刻。
 */
@Data
public class WorkspaceArchiveJob {
    private String jobId;
    private String runId;
    private String userId;
    private OffsetDateTime completedAt;
    private String terminalStatus;
    private String parentVersionId;
    private String objectKey;
    private String versionId;
    private String status;
    private String errorText;
}
