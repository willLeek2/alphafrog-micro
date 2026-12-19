package world.willfrog.alphafrogmicro.common.pojo.agent;

import lombok.Data;

import java.time.OffsetDateTime;

/**
 * admin 抓取任务事件记录（对应表 alphafrog_admin_fetch_task_event）。
 * <p>
 * 记录派发、开始、心跳超时、被取消、达到失败阈值停止、超限、完成、失败、
 * 每次尝试结果和任务状态变化；不把每次心跳写成一行。批次级事件
 * （如 STOPPED_BY_FAILURE_THRESHOLD、批次 STATUS_CHANGED）的 task_uuid 为空；
 * 旧 v1 单任务（无批次）事件的 job_uuid 允许为空。
 * </p>
 */
@Data
public class AdminFetchTaskEvent {

    private Long id;

    /** 事件编号（UUID 字符串），唯一 */
    private String eventId;

    /** 所属批次编号；旧 v1 单任务事件允许为空 */
    private String jobUuid;

    /** 所属叶子任务编号；批次级事件为空 */
    private String taskUuid;

    /** 第几次尝试；批次级事件或不需要区分尝试的事件可为空 */
    private Integer attemptNo;

    /** 事件类型，取值见 FetchTaskEventType.name() */
    private String eventType;

    /** 事件扩展内容（JSON 文本，写入数据库时转 jsonb，可为空） */
    private String payload;

    /** 操作人标识；人工操作时写管理员标识，系统事件可为空 */
    private String actor;

    private OffsetDateTime createdAt;
}
