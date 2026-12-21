package world.willfrog.alphafrogmicro.common.pojo.agent;

import lombok.Data;

import java.time.OffsetDateTime;

/**
 * admin 抓取任务批次（Job）记录
 */
@Data
public class AdminFetchJob {

    private Long id;

    private String jobUuid;

    private String mode;

    private String label;

    private String status;

    private String requestedSpec;

    private String normalizedSpec;

    private Integer expandedTaskCount;

    private Integer pendingCount;

    private Integer runningCount;

    private Integer successCount;

    private Integer failureCount;

    /** 已取消叶子任务数（v1.7 平台 01 新增） */
    private Integer cancelledCount;

    /** 超时叶子任务数（v1.7 平台 01 新增） */
    private Integer timeoutCount;

    /** 取消请求时间（v1.7 平台 01 新增） */
    private OffsetDateTime cancelRequestedAt;

    /** 取消模式：GRACEFUL / FORCE（v1.7 平台 01 新增） */
    private String cancelMode;

    /** 发起取消的管理员标识（v1.7 平台 01 新增） */
    private String cancelRequestedBy;

    /** 失败阈值停止原因，例如 FAILURE_THRESHOLD（v1.7 平台 01 新增） */
    private String stopReason;

    /** 失败阈值触发类型：CONSECUTIVE / TOTAL（v1.7 平台 01 新增） */
    private String stopTrigger;

    /** 当前连续最终失败次数（v1.7 平台 01 新增） */
    private Integer consecutiveFailures;

    /** 累计最终失败次数（v1.7 平台 01 新增） */
    private Integer totalFailures;

    /** 失败阈值停止时间（v1.7 平台 01 新增） */
    private OffsetDateTime stoppedAt;

    /** 批次创建时的详情预览条数快照（v1.7 平台 01 新增） */
    private Integer previewLimit;

    private String createdBy;

    private OffsetDateTime createdAt;

    private OffsetDateTime updatedAt;

    private OffsetDateTime finishedAt;

    private String executionOptions;
}
