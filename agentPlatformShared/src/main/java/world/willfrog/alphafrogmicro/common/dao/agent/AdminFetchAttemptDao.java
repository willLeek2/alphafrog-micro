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
            "suspect_definition, next_retry_at, created_at, updated_at" +
            ") VALUES (" +
            "#{attemptUuid}, #{taskUuid}, #{jobUuid}, #{attemptNo}, COALESCE(#{status}, 'PENDING'), " +
            "#{startedAt}, #{finishedAt}, #{fetchedItemsCount}, #{message}, #{completionStatus}, " +
            "#{heartbeatAt}, #{errorCategory}, #{errorSummary}, #{errorDataSource}, #{errorApi}, " +
            "#{requestParamsSummary}, #{upstreamErrorCode}, #{upstreamErrorMessage}, #{errorOccurredAt}, " +
            "COALESCE(CAST(#{suspectDefinition} AS BOOLEAN), FALSE), #{nextRetryAt}, " +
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
     * 派发后长时间未确认开始的 PENDING 尝试（派发超时扫描用）。
     */
    @Select("SELECT * FROM alphafrog_admin_fetch_attempt " +
            "WHERE status = 'PENDING' AND created_at < #{cutoff} " +
            "ORDER BY created_at ASC, id ASC LIMIT #{limit}")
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
