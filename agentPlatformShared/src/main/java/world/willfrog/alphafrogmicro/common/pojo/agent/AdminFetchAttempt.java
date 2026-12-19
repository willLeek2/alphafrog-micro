package world.willfrog.alphafrogmicro.common.pojo.agent;

import lombok.Data;

import java.time.OffsetDateTime;

/**
 * admin 抓取任务的一次尝试记录（对应表 alphafrog_admin_fetch_attempt）。
 * <p>
 * 一条叶子任务（{@link AdminFetchTask}）的首次运行、人工重试、瞬时错误自动重试，
 * 都写成该任务下 attempt_no 递增的新尝试行。字段与表列一一对应（下划线列名由
 * DAO 的 {@code @Results} 显式映射）。
 * </p>
 */
@Data
public class AdminFetchAttempt {

    private Long id;

    /** 尝试编号（UUID 字符串），对应响应字段 attemptUuid */
    private String attemptUuid;

    /** 所属叶子任务编号 */
    private String taskUuid;

    /** 所属批次编号（冗余列，便于按批次查询；旧 v1 单任务为空） */
    private String jobUuid;

    /** 第几次尝试，从 1 开始 */
    private Integer attemptNo;

    /** 尝试状态：PENDING/RUNNING/CANCELLING/SUCCESS/FAILURE/CANCELLED/TIMEOUT */
    private String status;

    private OffsetDateTime startedAt;

    private OffsetDateTime finishedAt;

    private Integer fetchedItemsCount;

    /** 日志 / 失败说明（写入前按 log_max_chars 截断） */
    private String message;

    /** 完成情况：COMPLETE / PARTIAL / NONE */
    private String completionStatus;

    /** 最近一次心跳时间（执行侧定期从 Redis 回写） */
    private OffsetDateTime heartbeatAt;

    /** 错误分类，取值见 FetchErrorCategory.name() */
    private String errorCategory;

    private String errorSummary;

    private String errorDataSource;

    private String errorApi;

    private String requestParamsSummary;

    private String upstreamErrorCode;

    private String upstreamErrorMessage;

    private OffsetDateTime errorOccurredAt;

    /** 是否疑似参数定义需要修正 */
    private Boolean suspectDefinition;

    /** 瞬时错误自动重试计划时间；非空表示等待重试 */
    private OffsetDateTime nextRetryAt;

    private OffsetDateTime createdAt;

    private OffsetDateTime updatedAt;
}
