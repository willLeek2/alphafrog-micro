package world.willfrog.alphafrogmicro.common.fetchcontrol;

/**
 * 抓取任务事件类型（对应事件表 {@code alphafrog_admin_fetch_task_event.event_type} 列）。
 *
 * <p>枚举名（{@link #name()}）就是写入数据库的字符串值。任务事件记录的是任务生命周期里的
 * 状态变化（派发、开始、心跳超时、取消、达到失败阈值停止、超限、完成、失败、尝试结果、
 * 状态流转），与平台 05 的人工操作审计表不是同一张表、也不是同一种用途。</p>
 */
public enum FetchTaskEventType {

    /** 任务已创建一个尝试并入队等待执行。 */
    DISPATCHED,

    /** 执行侧确认开始执行，尝试从 PENDING 进入 RUNNING。 */
    STARTED,

    /** 心跳或租约超时（包含派发后迟迟没有收到开始确认的情况）。 */
    HEARTBEAT_TIMEOUT,

    /** 任务被取消（管理员取消、达到失败阈值停止，或任务处于取消中时收尾为取消终态）。 */
    CANCELLED,

    /** 批次达到连续失败阈值或失败总数阈值，触发停止整个批次。 */
    STOPPED_BY_FAILURE_THRESHOLD,

    /** 任务超出运行时长、页数、条数、并发数或响应体大小等执行上限。 */
    LIMIT_EXCEEDED,

    /** 任务成功完成。 */
    COMPLETED,

    /** 任务最终失败（确定性失败，或瞬时错误重试次数用尽）。 */
    FAILED,

    /** 一次尝试的结果上报已处理（包含迟到或重复结果被拒绝的情况）。 */
    ATTEMPT_RESULT,

    /** 任务或批次的状态发生流转（payload 里记录 from 和 to）。 */
    STATUS_CHANGED
}
