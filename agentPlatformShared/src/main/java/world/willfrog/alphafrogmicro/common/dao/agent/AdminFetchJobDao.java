package world.willfrog.alphafrogmicro.common.dao.agent;

import org.apache.ibatis.annotations.*;
import world.willfrog.alphafrogmicro.common.pojo.agent.AdminFetchJob;

import java.time.OffsetDateTime;
import java.util.List;

/**
 * admin 抓取任务批次（alphafrog_admin_fetch_job）数据访问接口。
 * <p>
 * 全部为 MyBatis 注解 SQL，没有 XML 映射文件；时间列统一用 OffsetDateTime。
 * v1.7 平台 01 新增：取消/超时计数、取消模式与请求时间、失败阈值停止字段、
 * preview_limit 快照，以及带原状态条件的状态流转与配额统计方法。
 * </p>
 */
@Mapper
public interface AdminFetchJobDao {

    /**
     * 插入批次。11 个新增列中，非空计数列用 COALESCE 兜底默认值（0 或 preview_limit=20），
     * 保证未显式赋值的旧调用方仍能写入成功；其余新列允许 null。
     */
    @Insert("INSERT INTO alphafrog_admin_fetch_job (" +
            "job_uuid, mode, label, status, requested_spec, normalized_spec, " +
            "expanded_task_count, pending_count, running_count, success_count, failure_count, " +
            "cancelled_count, timeout_count, cancel_requested_at, cancel_mode, cancel_requested_by, " +
            "stop_reason, stop_trigger, consecutive_failures, total_failures, stopped_at, preview_limit, " +
            "created_by, created_at, updated_at, execution_options" +
            ") VALUES (" +
            "#{jobUuid}, #{mode}, #{label}, #{status}, CAST(#{requestedSpec} AS jsonb), CAST(#{normalizedSpec} AS jsonb), " +
            "#{expandedTaskCount}, #{pendingCount}, #{runningCount}, #{successCount}, #{failureCount}, " +
            "COALESCE(#{cancelledCount}, 0), COALESCE(#{timeoutCount}, 0), #{cancelRequestedAt}, #{cancelMode}, #{cancelRequestedBy}, " +
            "#{stopReason}, #{stopTrigger}, COALESCE(#{consecutiveFailures}, 0), COALESCE(#{totalFailures}, 0), #{stoppedAt}, COALESCE(#{previewLimit}, 20), " +
            "#{createdBy}, #{createdAt}, #{updatedAt}, CAST(#{executionOptions} AS jsonb)" +
            ")")
    int insert(AdminFetchJob job);

    @Select("SELECT * FROM alphafrog_admin_fetch_job WHERE job_uuid = #{jobUuid}")
    @Results(id = "adminFetchJobResultMap", value = {
            @Result(property = "id", column = "id"),
            @Result(property = "jobUuid", column = "job_uuid"),
            @Result(property = "mode", column = "mode"),
            @Result(property = "label", column = "label"),
            @Result(property = "status", column = "status"),
            @Result(property = "requestedSpec", column = "requested_spec"),
            @Result(property = "normalizedSpec", column = "normalized_spec"),
            @Result(property = "expandedTaskCount", column = "expanded_task_count"),
            @Result(property = "pendingCount", column = "pending_count"),
            @Result(property = "runningCount", column = "running_count"),
            @Result(property = "successCount", column = "success_count"),
            @Result(property = "failureCount", column = "failure_count"),
            @Result(property = "cancelledCount", column = "cancelled_count"),
            @Result(property = "timeoutCount", column = "timeout_count"),
            @Result(property = "cancelRequestedAt", column = "cancel_requested_at"),
            @Result(property = "cancelMode", column = "cancel_mode"),
            @Result(property = "cancelRequestedBy", column = "cancel_requested_by"),
            @Result(property = "stopReason", column = "stop_reason"),
            @Result(property = "stopTrigger", column = "stop_trigger"),
            @Result(property = "consecutiveFailures", column = "consecutive_failures"),
            @Result(property = "totalFailures", column = "total_failures"),
            @Result(property = "stoppedAt", column = "stopped_at"),
            @Result(property = "previewLimit", column = "preview_limit"),
            @Result(property = "createdBy", column = "created_by"),
            @Result(property = "createdAt", column = "created_at"),
            @Result(property = "updatedAt", column = "updated_at"),
            @Result(property = "finishedAt", column = "finished_at"),
            @Result(property = "executionOptions", column = "execution_options")
    })
    AdminFetchJob getByJobUuid(String jobUuid);

    /**
     * 事务内锁批次行（SELECT ... FOR UPDATE），用于取消、失败阈值停止、批次计数刷新。
     */
    @Select("SELECT * FROM alphafrog_admin_fetch_job WHERE job_uuid = #{jobUuid} FOR UPDATE")
    @ResultMap("adminFetchJobResultMap")
    AdminFetchJob getByJobUuidForUpdate(@Param("jobUuid") String jobUuid);

    /**
     * 批次开始派发时把 PENDING 改为 RUNNING（带原状态条件，重复调用幂等返回 0）。
     */
    @Update("UPDATE alphafrog_admin_fetch_job SET status = 'RUNNING', updated_at = #{updatedAt} " +
            "WHERE job_uuid = #{jobUuid} AND status = 'PENDING'")
    int markRunningIfPending(@Param("jobUuid") String jobUuid,
                             @Param("updatedAt") OffsetDateTime updatedAt);

    /**
     * 刷新批次计数与状态。
     * <p>
     * status 传 null 时保持原状态；finished_at 传 null 时保持原值。
     * 已处于终态（SUCCESS/FAILURE/PARTIAL_SUCCESS/CANCELLED/TIMEOUT）的批次不会被覆盖。
     * </p>
     */
    @Update("UPDATE alphafrog_admin_fetch_job SET " +
            "pending_count = #{pendingCount}, running_count = #{runningCount}, " +
            "success_count = #{successCount}, failure_count = #{failureCount}, " +
            "cancelled_count = #{cancelledCount}, timeout_count = #{timeoutCount}, " +
            "status = COALESCE(CAST(#{status} AS VARCHAR), status), " +
            "updated_at = #{updatedAt}, " +
            "finished_at = COALESCE(CAST(#{finishedAt} AS TIMESTAMP WITH TIME ZONE), finished_at) " +
            "WHERE job_uuid = #{jobUuid} " +
            "AND status NOT IN ('SUCCESS', 'FAILURE', 'PARTIAL_SUCCESS', 'CANCELLED', 'TIMEOUT')")
    int updateCounters(@Param("jobUuid") String jobUuid,
                       @Param("pendingCount") int pendingCount,
                       @Param("runningCount") int runningCount,
                       @Param("successCount") int successCount,
                       @Param("failureCount") int failureCount,
                       @Param("cancelledCount") int cancelledCount,
                       @Param("timeoutCount") int timeoutCount,
                       @Param("status") String status,
                       @Param("updatedAt") OffsetDateTime updatedAt,
                       @Param("finishedAt") OffsetDateTime finishedAt);

    /**
     * 首次请求取消：PENDING/RUNNING/CANCELLING 才允许进入 CANCELLING。
     * cancel_requested_at 只在首次写入，后续重复请求不覆盖。
     */
    @Update("UPDATE alphafrog_admin_fetch_job SET status = 'CANCELLING', " +
            "cancel_mode = #{cancelMode}, cancel_requested_by = #{cancelRequestedBy}, " +
            "cancel_requested_at = COALESCE(cancel_requested_at, CAST(#{cancelRequestedAt} AS TIMESTAMP WITH TIME ZONE)), " +
            "updated_at = #{updatedAt} " +
            "WHERE job_uuid = #{jobUuid} AND status IN ('PENDING', 'RUNNING', 'CANCELLING')")
    int requestCancel(@Param("jobUuid") String jobUuid,
                      @Param("cancelMode") String cancelMode,
                      @Param("cancelRequestedBy") String cancelRequestedBy,
                      @Param("cancelRequestedAt") OffsetDateTime cancelRequestedAt,
                      @Param("updatedAt") OffsetDateTime updatedAt);

    /**
     * 取消中批次从 GRACEFUL 升级为 FORCE 时更新取消模式。
     */
    @Update("UPDATE alphafrog_admin_fetch_job SET cancel_mode = #{cancelMode}, updated_at = #{updatedAt} " +
            "WHERE job_uuid = #{jobUuid}")
    int updateCancelMode(@Param("jobUuid") String jobUuid,
                         @Param("cancelMode") String cancelMode,
                         @Param("updatedAt") OffsetDateTime updatedAt);

    /**
     * 达到连续失败或失败总数阈值时停止批次：PENDING/RUNNING 批次进入 CANCELLING，
     * 记录停止原因、触发阈值、当时计数和停止时间，并按优雅取消收尾。
     */
    @Update("UPDATE alphafrog_admin_fetch_job SET status = 'CANCELLING', " +
            "stop_reason = 'FAILURE_THRESHOLD', stop_trigger = #{stopTrigger}, " +
            "consecutive_failures = #{consecutiveFailures}, total_failures = #{totalFailures}, " +
            "stopped_at = #{stoppedAt}, cancel_mode = 'GRACEFUL', " +
            "cancel_requested_at = COALESCE(cancel_requested_at, CAST(#{stoppedAt} AS TIMESTAMP WITH TIME ZONE)), " +
            "cancel_requested_by = COALESCE(cancel_requested_by, 'SYSTEM'), " +
            "updated_at = #{updatedAt} " +
            "WHERE job_uuid = #{jobUuid} AND status IN ('PENDING', 'RUNNING')")
    int markStoppedByFailureThreshold(@Param("jobUuid") String jobUuid,
                                      @Param("stopTrigger") String stopTrigger,
                                      @Param("consecutiveFailures") int consecutiveFailures,
                                      @Param("totalFailures") int totalFailures,
                                      @Param("stoppedAt") OffsetDateTime stoppedAt,
                                      @Param("updatedAt") OffsetDateTime updatedAt);

    /**
     * 叶子任务最终失败时累加累计失败数与连续失败数。
     *
     * <p>只更新仍处于活跃或取消收尾中（PENDING/RUNNING/CANCELLING）的批次；
     * 终态批次（SUCCESS/FAILURE/PARTIAL_SUCCESS/CANCELLED/TIMEOUT）里人工重试的任务再次失败时，
     * 不会再改动终态批次的失败累计字段。返回值 0 表示批次已处于终态（或不存在），调用方应直接跳过。</p>
     */
    @Update("UPDATE alphafrog_admin_fetch_job SET " +
            "total_failures = total_failures + 1, consecutive_failures = consecutive_failures + 1, " +
            "updated_at = #{updatedAt} WHERE job_uuid = #{jobUuid} " +
            "AND status IN ('PENDING', 'RUNNING', 'CANCELLING')")
    int incrementFailureCounters(@Param("jobUuid") String jobUuid,
                                 @Param("updatedAt") OffsetDateTime updatedAt);

    /**
     * 叶子任务最终成功时清零连续失败计数。
     */
    @Update("UPDATE alphafrog_admin_fetch_job SET consecutive_failures = 0, updated_at = #{updatedAt} " +
            "WHERE job_uuid = #{jobUuid}")
    int resetConsecutiveFailures(@Param("jobUuid") String jobUuid,
                                 @Param("updatedAt") OffsetDateTime updatedAt);

    /**
     * 按登录名统计占用配额的批次数。
     *
     * <p>口径（负责人 2026-12-19 裁定）：只要批次里还有 PENDING、RUNNING 或 CANCELLING 状态的
     * 叶子任务，这个批次就占用一个名额；不按批次自身的 status 判断。这样终态批次里被人工重试
     * 重新排队的任务也会占配额，避免通过反复重试绕过用户并发上限。</p>
     */
    @Select("SELECT COUNT(*) FROM alphafrog_admin_fetch_job j " +
            "WHERE j.created_by = #{createdBy} AND EXISTS (" +
            "SELECT 1 FROM alphafrog_admin_fetch_task t " +
            "WHERE t.job_uuid = j.job_uuid AND t.status IN ('PENDING', 'RUNNING', 'CANCELLING'))")
    int countActiveByCreatedBy(@Param("createdBy") String createdBy);

    @Select("SELECT COUNT(*) FROM alphafrog_admin_fetch_job WHERE status = #{status}")
    int countByStatus(@Param("status") String status);

    @Select("<script>" +
            "SELECT * FROM alphafrog_admin_fetch_job " +
            "<where>" +
            "<choose>" +
            "<when test='statuses != null and !statuses.isEmpty()'>status IN " +
            "<foreach collection='statuses' item='status' open='(' separator=',' close=')'>#{status}</foreach></when>" +
            "<otherwise>1 = 0</otherwise>" +
            "</choose>" +
            "</where>" +
            " ORDER BY created_at ASC, id ASC LIMIT #{limit}" +
            "</script>")
    @ResultMap("adminFetchJobResultMap")
    List<AdminFetchJob> listByStatuses(@Param("statuses") List<String> statuses,
                                       @Param("limit") int limit);

    /**
     * 终态批次人工重试后刷新任务计数：只更新六个计数列和 updated_at，
     * 绝不覆盖批次状态、结束时间、停止原因、停止触发类型、停止时间、取消字段等终态信息。
     */
    @Update("UPDATE alphafrog_admin_fetch_job SET " +
            "pending_count = #{pendingCount}, running_count = #{runningCount}, " +
            "success_count = #{successCount}, failure_count = #{failureCount}, " +
            "cancelled_count = #{cancelledCount}, timeout_count = #{timeoutCount}, " +
            "updated_at = #{updatedAt} " +
            "WHERE job_uuid = #{jobUuid} " +
            "AND status IN ('SUCCESS', 'FAILURE', 'PARTIAL_SUCCESS', 'CANCELLED', 'TIMEOUT')")
    int updateTerminalCounters(@Param("jobUuid") String jobUuid,
                               @Param("pendingCount") int pendingCount,
                               @Param("runningCount") int runningCount,
                               @Param("successCount") int successCount,
                               @Param("failureCount") int failureCount,
                               @Param("cancelledCount") int cancelledCount,
                               @Param("timeoutCount") int timeoutCount,
                               @Param("updatedAt") OffsetDateTime updatedAt);

    @Select("<script>" +
            "SELECT * FROM alphafrog_admin_fetch_job " +
            "<where>" +
            "<if test='status != null and status != \"\"'> AND status = #{status}</if>" +
            "<if test='mode != null and mode != \"\"'> AND mode = #{mode}</if>" +
            "<if test='jobUuid != null and jobUuid != \"\"'> AND job_uuid = #{jobUuid}</if>" +
            "<if test='createdFrom != null and createdFrom != \"\"'> AND created_at &gt;= CAST(#{createdFrom} AS TIMESTAMP WITH TIME ZONE)</if>" +
            "<if test='createdTo != null and createdTo != \"\"'> AND created_at &lt;= CAST(#{createdTo} AS TIMESTAMP WITH TIME ZONE)</if>" +
            "</where>" +
            "ORDER BY created_at DESC LIMIT #{limit} OFFSET #{offset}" +
            "</script>")
    @ResultMap("adminFetchJobResultMap")
    List<AdminFetchJob> listByConditions(@Param("status") String status,
                                         @Param("mode") String mode,
                                         @Param("jobUuid") String jobUuid,
                                         @Param("createdFrom") String createdFrom,
                                         @Param("createdTo") String createdTo,
                                         @Param("limit") int limit,
                                         @Param("offset") int offset);

    @Select("<script>" +
            "SELECT COUNT(*) FROM alphafrog_admin_fetch_job " +
            "<where>" +
            "<if test='status != null and status != \"\"'> AND status = #{status}</if>" +
            "<if test='mode != null and mode != \"\"'> AND mode = #{mode}</if>" +
            "<if test='jobUuid != null and jobUuid != \"\"'> AND job_uuid = #{jobUuid}</if>" +
            "<if test='createdFrom != null and createdFrom != \"\"'> AND created_at &gt;= CAST(#{createdFrom} AS TIMESTAMP WITH TIME ZONE)</if>" +
            "<if test='createdTo != null and createdTo != \"\"'> AND created_at &lt;= CAST(#{createdTo} AS TIMESTAMP WITH TIME ZONE)</if>" +
            "</where>" +
            "</script>")
    int countByConditions(@Param("status") String status,
                          @Param("mode") String mode,
                          @Param("jobUuid") String jobUuid,
                          @Param("createdFrom") String createdFrom,
                          @Param("createdTo") String createdTo);

    @Select("SELECT COUNT(*) FROM alphafrog_admin_fetch_job WHERE status = 'RUNNING'")
    int countRunning();

    @Select("SELECT COUNT(*) FROM alphafrog_admin_fetch_job WHERE status = #{status} AND created_at >= #{startOfDay} AND created_at < #{endOfDay}")
    int countTodayByStatus(@Param("status") String status,
                           @Param("startOfDay") OffsetDateTime startOfDay,
                           @Param("endOfDay") OffsetDateTime endOfDay);

    @Update("UPDATE alphafrog_admin_fetch_job SET status = #{status}, updated_at = #{updatedAt}, finished_at = #{finishedAt} WHERE job_uuid = #{jobUuid}")
    int updateStatus(@Param("jobUuid") String jobUuid,
                     @Param("status") String status,
                     @Param("updatedAt") OffsetDateTime updatedAt,
                     @Param("finishedAt") OffsetDateTime finishedAt);

    @Delete("DELETE FROM alphafrog_admin_fetch_job WHERE job_uuid = #{jobUuid}")
    int deleteByJobUuid(@Param("jobUuid") String jobUuid);
}
