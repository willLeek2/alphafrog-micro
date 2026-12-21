package world.willfrog.alphafrogmicro.common.dao.agent;

import org.apache.ibatis.annotations.*;
import world.willfrog.alphafrogmicro.common.pojo.agent.AdminFetchAttempt;

import java.time.OffsetDateTime;
import java.util.List;

/**
 * admin 抓取任务尝试（alphafrog_admin_fetch_attempt）数据访问接口。
 * <p>
 * 一条尝试行代表某条叶子任务的一次运行；首次运行、人工重试、瞬时错误自动重试
 * 都写成同一 task_uuid 下 attempt_no 递增的新尝试行。
 * 所有状态更新都是带原状态条件的 UPDATE，返回影响行数 0 表示迟到/重复结果被拒绝。
 * 时间列统一用 OffsetDateTime；本 DAO 为 MyBatis 注解 SQL，没有 XML 映射文件。
 * </p>
 */
@Mapper
public interface AdminFetchAttemptDao {

    @Insert("INSERT INTO alphafrog_admin_fetch_attempt (" +
            "attempt_uuid, task_uuid, job_uuid, attempt_no, status, " +
            "started_at, finished_at, fetched_items_count, message, completion_status, " +
            "heartbeat_at, error_category, error_summary, error_data_source, error_api, " +
            "request_params_summary, upstream_error_code, upstream_error_message, error_occurred_at, " +
            "suspect_definition, next_retry_at, dispatched_at, created_at, updated_at" +
            ") VALUES (" +
            "#{attemptUuid}, #{taskUuid}, #{jobUuid}, #{attemptNo}, COALESCE(#{status}, 'PENDING'), " +
            "#{startedAt}, #{finishedAt}, #{fetchedItemsCount}, #{message}, #{completionStatus}, " +
            "#{heartbeatAt}, #{errorCategory}, #{errorSummary}, #{errorDataSource}, #{errorApi}, " +
            "#{requestParamsSummary}, #{upstreamErrorCode}, #{upstreamErrorMessage}, #{errorOccurredAt}, " +
            "COALESCE(CAST(#{suspectDefinition} AS BOOLEAN), FALSE), #{nextRetryAt}, " +
            "CAST(#{dispatchedAt} AS TIMESTAMP WITH TIME ZONE), " +
            "COALESCE(CAST(#{createdAt} AS TIMESTAMP WITH TIME ZONE), CURRENT_TIMESTAMP), " +
            "COALESCE(CAST(#{updatedAt} AS TIMESTAMP WITH TIME ZONE), CURRENT_TIMESTAMP)" +
            ")")
    int insert(AdminFetchAttempt attempt);

    @Select("SELECT * FROM alphafrog_admin_fetch_attempt WHERE attempt_uuid = #{attemptUuid}")
    @Results(id = "adminFetchAttemptResultMap", value = {
            @Result(property = "id", column = "id"),
            @Result(property = "attemptUuid", column = "attempt_uuid"),
            @Result(property = "taskUuid", column = "task_uuid"),
            @Result(property = "jobUuid", column = "job_uuid"),
            @Result(property = "attemptNo", column = "attempt_no"),
            @Result(property = "status", column = "status"),
            @Result(property = "startedAt", column = "started_at"),
            @Result(property = "finishedAt", column = "finished_at"),
            @Result(property = "fetchedItemsCount", column = "fetched_items_count"),
            @Result(property = "message", column = "message"),
            @Result(property = "completionStatus", column = "completion_status"),
            @Result(property = "heartbeatAt", column = "heartbeat_at"),
            @Result(property = "errorCategory", column = "error_category"),
            @Result(property = "errorSummary", column = "error_summary"),
            @Result(property = "errorDataSource", column = "error_data_source"),
            @Result(property = "errorApi", column = "error_api"),
            @Result(property = "requestParamsSummary", column = "request_params_summary"),
            @Result(property = "upstreamErrorCode", column = "upstream_error_code"),
            @Result(property = "upstreamErrorMessage", column = "upstream_error_message"),
            @Result(property = "errorOccurredAt", column = "error_occurred_at"),
            @Result(property = "suspectDefinition", column = "suspect_definition"),
            @Result(property = "nextRetryAt", column = "next_retry_at"),
            @Result(property = "dispatchedAt", column = "dispatched_at"),
            @Result(property = "createdAt", column = "created_at"),
            @Result(property = "updatedAt", column = "updated_at")
    })
    AdminFetchAttempt getByAttemptUuid(@Param("attemptUuid") String attemptUuid);

    /**
     * 取某条任务最新的一次尝试（attempt_no 最大、同号取 id 最大）。
     */
    @Select("SELECT * FROM alphafrog_admin_fetch_attempt WHERE task_uuid = #{taskUuid} " +
            "ORDER BY attempt_no DESC, id DESC LIMIT 1")
    @ResultMap("adminFetchAttemptResultMap")
    AdminFetchAttempt getLatestByTaskUuid(@Param("taskUuid") String taskUuid);

    @Select("SELECT * FROM alphafrog_admin_fetch_attempt WHERE task_uuid = #{taskUuid} " +
            "ORDER BY attempt_no ASC, id ASC")
    @ResultMap("adminFetchAttemptResultMap")
    List<AdminFetchAttempt> listByTaskUuid(@Param("taskUuid") String taskUuid);

    @Select("SELECT * FROM alphafrog_admin_fetch_attempt WHERE task_uuid = #{taskUuid} " +
            "ORDER BY attempt_no DESC, id DESC")
    @ResultMap("adminFetchAttemptResultMap")
    List<AdminFetchAttempt> listByTaskUuidDesc(@Param("taskUuid") String taskUuid);

    /**
     * 取某条任务已有最大尝试序号；没有尝试行时返回 0。
     */
    @Select("SELECT COALESCE(MAX(attempt_no), 0) FROM alphafrog_admin_fetch_attempt WHERE task_uuid = #{taskUuid}")
    Integer maxAttemptNoByTaskUuid(@Param("taskUuid") String taskUuid);

    /**
     * 执行侧领取任务：PENDING → RUNNING；started_at / heartbeat_at 只在为空时写入。
     */
    @Update("UPDATE alphafrog_admin_fetch_attempt SET status = 'RUNNING', " +
            "started_at = COALESCE(started_at, CAST(#{startedAt} AS TIMESTAMP WITH TIME ZONE)), " +
            "heartbeat_at = COALESCE(heartbeat_at, CAST(#{startedAt} AS TIMESTAMP WITH TIME ZONE)), " +
            "updated_at = #{updatedAt} " +
            "WHERE attempt_uuid = #{attemptUuid} AND status = 'PENDING'")
    int markStarted(@Param("attemptUuid") String attemptUuid,
                    @Param("startedAt") OffsetDateTime startedAt,
                    @Param("updatedAt") OffsetDateTime updatedAt);

    /**
     * 运行中尝试的心跳时间回写（执行侧直接写表时使用同样条件）。
     */
    @Update("UPDATE alphafrog_admin_fetch_attempt SET heartbeat_at = #{heartbeatAt}, updated_at = #{updatedAt} " +
            "WHERE attempt_uuid = #{attemptUuid} AND status IN ('RUNNING', 'CANCELLING')")
    int updateHeartbeatIfRunning(@Param("attemptUuid") String attemptUuid,
                                 @Param("heartbeatAt") OffsetDateTime heartbeatAt,
                                 @Param("updatedAt") OffsetDateTime updatedAt);

    /**
     * 带原状态条件的状态更新（不改 message / finished_at / 终态结果字段）。
     * 用于 RUNNING→CANCELLING 这类非终态流转；expectedStatuses 为空时匹配 0 行。
     */
    @Update("<script>" +
            "UPDATE alphafrog_admin_fetch_attempt SET status = #{status}, updated_at = #{updatedAt} " +
            "WHERE attempt_uuid = #{attemptUuid} " +
            "<choose>" +
            "<when test='expectedStatuses != null and !expectedStatuses.isEmpty()'>AND status IN " +
            "<foreach collection='expectedStatuses' item='expectedStatus' open='(' separator=',' close=')'>#{expectedStatus}</foreach></when>" +
            "<otherwise>AND 1 = 0</otherwise>" +
            "</choose>" +
            "</script>")
    int updateStatusConditional(@Param("attemptUuid") String attemptUuid,
                                @Param("status") String status,
                                @Param("updatedAt") OffsetDateTime updatedAt,
                                @Param("expectedStatuses") List<String> expectedStatuses);

    /**
     * 带原状态条件的终态更新：只有仍处于 expectedStatuses 的尝试才会被写入，
     * 返回 0 表示迟到/重复结果被拒绝。
     * <p>
     * fetched_items_count 与 suspect_definition 传 null 时保留原值；
     * message、completion_status、finished_at 与 error_* 字段按传入值写入（允许 null）。
     * </p>
     */
    @Update("<script>" +
            "UPDATE alphafrog_admin_fetch_attempt SET " +
            "status = #{status}, " +
            "fetched_items_count = COALESCE(CAST(#{fetchedItemsCount} AS INT), fetched_items_count), " +
            "message = #{message}, " +
            "completion_status = #{completionStatus}, " +
            "error_category = #{errorCategory}, " +
            "error_summary = #{errorSummary}, " +
            "error_data_source = #{errorDataSource}, " +
            "error_api = #{errorApi}, " +
            "request_params_summary = #{requestParamsSummary}, " +
            "upstream_error_code = #{upstreamErrorCode}, " +
            "upstream_error_message = #{upstreamErrorMessage}, " +
            "error_occurred_at = #{errorOccurredAt}, " +
            "suspect_definition = COALESCE(CAST(#{suspectDefinition} AS BOOLEAN), suspect_definition), " +
            "finished_at = #{finishedAt}, " +
            "updated_at = #{updatedAt} " +
            "WHERE attempt_uuid = #{attemptUuid} " +
            "<choose>" +
            "<when test='expectedStatuses != null and !expectedStatuses.isEmpty()'>AND status IN " +
            "<foreach collection='expectedStatuses' item='expectedStatus' open='(' separator=',' close=')'>#{expectedStatus}</foreach></when>" +
            "<otherwise>AND 1 = 0</otherwise>" +
            "</choose>" +
            "</script>")
    int markTerminal(@Param("attemptUuid") String attemptUuid,
                     @Param("status") String status,
                     @Param("fetchedItemsCount") Integer fetchedItemsCount,
                     @Param("message") String message,
                     @Param("completionStatus") String completionStatus,
                     @Param("errorCategory") String errorCategory,
                     @Param("errorSummary") String errorSummary,
                     @Param("errorDataSource") String errorDataSource,
                     @Param("errorApi") String errorApi,
                     @Param("requestParamsSummary") String requestParamsSummary,
                     @Param("upstreamErrorCode") String upstreamErrorCode,
                     @Param("upstreamErrorMessage") String upstreamErrorMessage,
                     @Param("errorOccurredAt") OffsetDateTime errorOccurredAt,
                     @Param("suspectDefinition") Boolean suspectDefinition,
                     @Param("finishedAt") OffsetDateTime finishedAt,
                     @Param("updatedAt") OffsetDateTime updatedAt,
                     @Param("expectedStatuses") List<String> expectedStatuses);

    /**
     * 为失败的尝试写入自动重试等待时间（仅 FAILURE 状态可写）。
     */
    @Update("UPDATE alphafrog_admin_fetch_attempt SET next_retry_at = #{nextRetryAt}, updated_at = #{updatedAt} " +
            "WHERE attempt_uuid = #{attemptUuid} AND status = 'FAILURE'")
    int setNextRetryAt(@Param("attemptUuid") String attemptUuid,
                       @Param("nextRetryAt") OffsetDateTime nextRetryAt,
                       @Param("updatedAt") OffsetDateTime updatedAt);

    /**
     * 重试扫描抢占：仅当 next_retry_at 非空时清空它；返回 1 表示本轮扫描抢到该重试。
     */
    @Update("UPDATE alphafrog_admin_fetch_attempt SET next_retry_at = NULL, updated_at = #{updatedAt} " +
            "WHERE attempt_uuid = #{attemptUuid} AND next_retry_at IS NOT NULL")
    int clearNextRetryAtIfSet(@Param("attemptUuid") String attemptUuid,
                              @Param("updatedAt") OffsetDateTime updatedAt);

    /**
     * 到期可重试的失败尝试：status=FAILURE 且 next_retry_at 非空且不晚于 now。
     */
    @Select("SELECT * FROM alphafrog_admin_fetch_attempt " +
            "WHERE status = 'FAILURE' AND next_retry_at IS NOT NULL AND next_retry_at <= #{now} " +
            "ORDER BY next_retry_at ASC, id ASC LIMIT #{limit}")
    @ResultMap("adminFetchAttemptResultMap")
    List<AdminFetchAttempt> listDueRetries(@Param("now") OffsetDateTime now,
                                           @Param("limit") int limit);

    /**
     * 租约可能已过期的运行中/取消收尾中尝试：最近活跃时间早于 cutoff。
     */
    @Select("SELECT * FROM alphafrog_admin_fetch_attempt " +
            "WHERE status IN ('RUNNING', 'CANCELLING') " +
            "AND COALESCE(heartbeat_at, started_at, updated_at) < #{cutoff} " +
            "ORDER BY COALESCE(heartbeat_at, started_at, updated_at) ASC, id ASC LIMIT #{limit}")
    @ResultMap("adminFetchAttemptResultMap")
    List<AdminFetchAttempt> listStaleRunning(@Param("cutoff") OffsetDateTime cutoff,
                                             @Param("limit") int limit);

    /**
     * 标记人工重试创建、尚未派发的 PENDING 尝试为「已派发」，写入实际派发时间。
     * 返回 1 表示本次事务抢到了派发权；返回 0 表示尝试状态已变化或已被其他实例派发。
     */
    @Update("UPDATE alphafrog_admin_fetch_attempt SET dispatched_at = #{dispatchedAt}, updated_at = #{updatedAt} " +
            "WHERE attempt_uuid = #{attemptUuid} AND status = 'PENDING' AND dispatched_at IS NULL")
    int markDispatched(@Param("attemptUuid") String attemptUuid,
                       @Param("dispatchedAt") OffsetDateTime dispatchedAt,
                       @Param("updatedAt") OffsetDateTime updatedAt);

    /**
     * 派发后长时间未确认开始的 PENDING 尝试（派发超时扫描用）。
     * dispatched_at 为 NULL 的 PENDING 尝试是人工重试已创建但尚未派发的尝试，不算派发超时。
     */
    @Select("SELECT * FROM alphafrog_admin_fetch_attempt " +
            "WHERE status = 'PENDING' AND dispatched_at IS NOT NULL AND dispatched_at < #{cutoff} " +
            "ORDER BY dispatched_at ASC, id ASC LIMIT #{limit}")
    @ResultMap("adminFetchAttemptResultMap")
    List<AdminFetchAttempt> listStalePending(@Param("cutoff") OffsetDateTime cutoff,
                                             @Param("limit") int limit);

    /**
     * 某条任务当前的活跃尝试（PENDING/RUNNING/CANCELLING）。
     */
    @Select("SELECT * FROM alphafrog_admin_fetch_attempt WHERE task_uuid = #{taskUuid} " +
            "AND status IN ('PENDING', 'RUNNING', 'CANCELLING') ORDER BY attempt_no ASC, id ASC")
    @ResultMap("adminFetchAttemptResultMap")
    List<AdminFetchAttempt> listActiveByTaskUuid(@Param("taskUuid") String taskUuid);

    /**
     * 某个批次当前「已派发但还没结束」的尝试数。
     *
     * <p>口径：RUNNING/CANCELLING 一定已经派发；PENDING 里只有 dispatched_at 非空的才算已派发。
     * 人工重试刚创建、dispatched_at 为 NULL 的 PENDING 尝试不占 worker_threads 并发名额，
     * 等拿到名额、写入 dispatched_at 后才计入。通过任务表关联批次，避免历史尝试 job_uuid 为空时漏算。</p>
     */
    @Select("SELECT COUNT(*) FROM alphafrog_admin_fetch_attempt a " +
            "JOIN alphafrog_admin_fetch_task t ON a.task_uuid = t.task_uuid " +
            "WHERE t.job_uuid = #{jobUuid} AND (" +
            "a.status IN ('RUNNING', 'CANCELLING') " +
            "OR (a.status = 'PENDING' AND a.dispatched_at IS NOT NULL))")
    int countActiveByJobUuid(@Param("jobUuid") String jobUuid);

    /**
     * 某个批次最近一次实际派发时间（MAX(dispatched_at)）；没有已派发尝试时返回 null。
     * 用于跨轮次、跨进程重启、多实例共享的 task_interval_ms 最小派发间隔判断。
     */
    @Select("SELECT MAX(a.dispatched_at) FROM alphafrog_admin_fetch_attempt a " +
            "JOIN alphafrog_admin_fetch_task t ON a.task_uuid = t.task_uuid " +
            "WHERE t.job_uuid = #{jobUuid} AND a.dispatched_at IS NOT NULL")
    OffsetDateTime findLatestDispatchAtByJobUuid(@Param("jobUuid") String jobUuid);

    /**
     * 某个批次下人工重试已创建、但尚未派发的 PENDING 尝试（dispatched_at 为 NULL）。
     * 按创建顺序先到先派；它们和普通派发/到期重试共用同一份并发与间隔额度。
     */
    @Select("SELECT a.* FROM alphafrog_admin_fetch_attempt a " +
            "JOIN alphafrog_admin_fetch_task t ON a.task_uuid = t.task_uuid " +
            "WHERE t.job_uuid = #{jobUuid} AND a.status = 'PENDING' AND a.dispatched_at IS NULL " +
            "ORDER BY a.created_at ASC, a.id ASC LIMIT #{limit}")
    @ResultMap("adminFetchAttemptResultMap")
    List<AdminFetchAttempt> listPendingUndispatchedByJobUuid(@Param("jobUuid") String jobUuid,
                                                             @Param("limit") int limit);

    /**
     * 存在「人工重试已创建但尚未派发」尝试的批次编号（进程重启/漏触发时补偿扫描用）。
     */
    @Select("SELECT DISTINCT COALESCE(a.job_uuid, t.job_uuid) FROM alphafrog_admin_fetch_attempt a " +
            "JOIN alphafrog_admin_fetch_task t ON a.task_uuid = t.task_uuid " +
            "WHERE a.status = 'PENDING' AND a.dispatched_at IS NULL " +
            "AND COALESCE(a.job_uuid, t.job_uuid) IS NOT NULL LIMIT #{limit}")
    List<String> listPendingUndispatchedJobUuids(@Param("limit") int limit);

    /**
     * 某个批次下到期需要自动重试的失败尝试（next_retry_at 已到期）。
     */
    @Select("SELECT a.* FROM alphafrog_admin_fetch_attempt a " +
            "JOIN alphafrog_admin_fetch_task t ON a.task_uuid = t.task_uuid " +
            "WHERE t.job_uuid = #{jobUuid} AND a.status = 'FAILURE' " +
            "AND a.next_retry_at IS NOT NULL AND a.next_retry_at <= #{now} " +
            "ORDER BY a.next_retry_at ASC, a.id ASC LIMIT #{limit}")
    @ResultMap("adminFetchAttemptResultMap")
    List<AdminFetchAttempt> listDueRetriesByJobUuid(@Param("jobUuid") String jobUuid,
                                                    @Param("now") OffsetDateTime now,
                                                    @Param("limit") int limit);

    /**
     * 按批次与状态集合查询尝试；statuses 为空返回空列表。
     */
    @Select("<script>" +
            "SELECT * FROM alphafrog_admin_fetch_attempt WHERE job_uuid = #{jobUuid} " +
            "<choose>" +
            "<when test='statuses != null and !statuses.isEmpty()'>AND status IN " +
            "<foreach collection='statuses' item='status' open='(' separator=',' close=')'>#{status}</foreach></when>" +
            "<otherwise>AND 1 = 0</otherwise>" +
            "</choose>" +
            " ORDER BY attempt_no ASC, id ASC" +
            "</script>")
    @ResultMap("adminFetchAttemptResultMap")
    List<AdminFetchAttempt> listByJobUuidAndStatuses(@Param("jobUuid") String jobUuid,
                                                     @Param("statuses") List<String> statuses);

    /**
     * 批次下最早失败的尝试（首次错误摘要来源）。
     */
    @Select("SELECT * FROM alphafrog_admin_fetch_attempt " +
            "WHERE job_uuid = #{jobUuid} AND status = 'FAILURE' " +
            "ORDER BY COALESCE(finished_at, updated_at) ASC, id ASC LIMIT 1")
    @ResultMap("adminFetchAttemptResultMap")
    AdminFetchAttempt findFirstFailureByJobUuid(@Param("jobUuid") String jobUuid);

    /**
     * 批次下最近一次失败的尝试（最近错误摘要来源）。
     */
    @Select("SELECT * FROM alphafrog_admin_fetch_attempt " +
            "WHERE job_uuid = #{jobUuid} AND status = 'FAILURE' " +
            "ORDER BY COALESCE(finished_at, updated_at) DESC, id DESC LIMIT 1")
    @ResultMap("adminFetchAttemptResultMap")
    AdminFetchAttempt findLatestFailureByJobUuid(@Param("jobUuid") String jobUuid);

    @Delete("DELETE FROM alphafrog_admin_fetch_attempt WHERE job_uuid = #{jobUuid}")
    int deleteByJobUuid(@Param("jobUuid") String jobUuid);

    @Delete("DELETE FROM alphafrog_admin_fetch_attempt WHERE task_uuid = #{taskUuid}")
    int deleteByTaskUuid(@Param("taskUuid") String taskUuid);
}
