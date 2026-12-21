package world.willfrog.alphafrogmicro.common.dao.agent;

import org.apache.ibatis.annotations.*;
import world.willfrog.alphafrogmicro.common.pojo.agent.AdminFetchTask;

import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;

/**
 * admin 抓取叶子任务（alphafrog_admin_fetch_task）数据访问接口。
 * <p>
 * v1.7 平台 01 新增：带原状态条件的状态流转（PENDING→RUNNING、条件终态更新、
 * RUNNING/CANCELLING→PENDING 重置）、按状态集合的批量查询/计数、行锁查询，
 * 以及按 id 键集分页（避免 offset 翻页漏派）。
 * </p>
 */
@Mapper
public interface AdminFetchTaskDao {

    @Insert("INSERT INTO alphafrog_admin_fetch_task (" +
            "task_uuid, template_key, task_name, task_sub_type, status, fetched_items_count, message, " +
            "params_summary, input_params, dispatch_payload, created_by, created_at, updated_at, retry_of_task_uuid, " +
            "job_uuid, source_kind, source_index, task_set_mode" +
            ") VALUES (" +
            "#{taskUuid}, #{templateKey}, #{taskName}, #{taskSubType}, #{status}, #{fetchedItemsCount}, #{message}, " +
            "#{paramsSummary}, CAST(#{inputParams} AS jsonb), CAST(#{dispatchPayload} AS jsonb), #{createdBy}, #{createdAt}, #{updatedAt}, #{retryOfTaskUuid}, " +
            "#{jobUuid}, #{sourceKind}, #{sourceIndex}, #{taskSetMode}" +
            ")")
    int insert(AdminFetchTask task);

    @Select("SELECT * FROM alphafrog_admin_fetch_task WHERE task_uuid = #{taskUuid}")
    @Results(id = "adminFetchTaskResultMap", value = {
            @Result(property = "id", column = "id"),
            @Result(property = "taskUuid", column = "task_uuid"),
            @Result(property = "templateKey", column = "template_key"),
            @Result(property = "taskName", column = "task_name"),
            @Result(property = "taskSubType", column = "task_sub_type"),
            @Result(property = "status", column = "status"),
            @Result(property = "fetchedItemsCount", column = "fetched_items_count"),
            @Result(property = "message", column = "message"),
            @Result(property = "paramsSummary", column = "params_summary"),
            @Result(property = "inputParams", column = "input_params"),
            @Result(property = "dispatchPayload", column = "dispatch_payload"),
            @Result(property = "createdBy", column = "created_by"),
            @Result(property = "createdAt", column = "created_at"),
            @Result(property = "updatedAt", column = "updated_at"),
            @Result(property = "finishedAt", column = "finished_at"),
            @Result(property = "retryOfTaskUuid", column = "retry_of_task_uuid"),
            @Result(property = "jobUuid", column = "job_uuid"),
            @Result(property = "sourceKind", column = "source_kind"),
            @Result(property = "sourceIndex", column = "source_index"),
            @Result(property = "taskSetMode", column = "task_set_mode")
    })
    AdminFetchTask getByTaskUuid(String taskUuid);

    /**
     * 事务内锁叶子任务行（SELECT ... FOR UPDATE），用于派发前原子认领：
     * 确认任务仍为 PENDING 且没有活跃尝试后再插入新尝试。
     */
    @Select("SELECT * FROM alphafrog_admin_fetch_task WHERE task_uuid = #{taskUuid} FOR UPDATE")
    @ResultMap("adminFetchTaskResultMap")
    AdminFetchTask getByTaskUuidForUpdate(@Param("taskUuid") String taskUuid);

    @Update("UPDATE alphafrog_admin_fetch_task SET status = #{status}, updated_at = #{updatedAt} WHERE task_uuid = #{taskUuid}")
    int updateStatus(@Param("taskUuid") String taskUuid,
                     @Param("status") String status,
                     @Param("updatedAt") OffsetDateTime updatedAt);

    @Update("UPDATE alphafrog_admin_fetch_task SET status = 'RUNNING', updated_at = #{updatedAt} WHERE task_uuid = #{taskUuid}")
    int markRunning(@Param("taskUuid") String taskUuid,
                    @Param("updatedAt") OffsetDateTime updatedAt);

    /**
     * 执行程序确认开始后，把仍为 PENDING 的任务改为 RUNNING（带原状态条件）。
     */
    @Update("UPDATE alphafrog_admin_fetch_task SET status = 'RUNNING', updated_at = #{updatedAt} " +
            "WHERE task_uuid = #{taskUuid} AND status = 'PENDING'")
    int markRunningIfPending(@Param("taskUuid") String taskUuid,
                             @Param("updatedAt") OffsetDateTime updatedAt);

    @Update("UPDATE alphafrog_admin_fetch_task SET status = 'SUCCESS', fetched_items_count = #{fetchedItemsCount}, " +
            "updated_at = #{updatedAt}, finished_at = #{finishedAt} WHERE task_uuid = #{taskUuid}")
    int markSuccess(@Param("taskUuid") String taskUuid,
                    @Param("fetchedItemsCount") int fetchedItemsCount,
                    @Param("updatedAt") OffsetDateTime updatedAt,
                    @Param("finishedAt") OffsetDateTime finishedAt);

    @Update("UPDATE alphafrog_admin_fetch_task SET status = 'FAILURE', fetched_items_count = #{fetchedItemsCount}, " +
            "message = #{message}, updated_at = #{updatedAt}, finished_at = #{finishedAt} WHERE task_uuid = #{taskUuid}")
    int markFailure(@Param("taskUuid") String taskUuid,
                    @Param("fetchedItemsCount") int fetchedItemsCount,
                    @Param("message") String message,
                    @Param("updatedAt") OffsetDateTime updatedAt,
                    @Param("finishedAt") OffsetDateTime finishedAt);

    /**
     * 带原状态条件的状态更新（不改 message / finished_at）。
     * expectedStatuses 为空时匹配 0 行，避免误更新。
     */
    @Update("<script>" +
            "UPDATE alphafrog_admin_fetch_task SET status = #{status}, updated_at = #{updatedAt} " +
            "WHERE task_uuid = #{taskUuid} " +
            "<choose>" +
            "<when test='expectedStatuses != null and !expectedStatuses.isEmpty()'>AND status IN " +
            "<foreach collection='expectedStatuses' item='expectedStatus' open='(' separator=',' close=')'>#{expectedStatus}</foreach></when>" +
            "<otherwise>AND 1 = 0</otherwise>" +
            "</choose>" +
            "</script>")
    int updateStatusConditional(@Param("taskUuid") String taskUuid,
                                @Param("status") String status,
                                @Param("updatedAt") OffsetDateTime updatedAt,
                                @Param("expectedStatuses") List<String> expectedStatuses);

    /**
     * 带原状态条件的终态更新。
     * <p>
     * message 为 null 时保留任务原有 message（COALESCE），避免成功结果把已有日志清空；
     * finishedAt 按传入值写入。影响 0 行表示任务已不在期望状态（被取消/超时或晚到结果）。
     * </p>
     */
    @Update("<script>" +
            "UPDATE alphafrog_admin_fetch_task SET status = #{status}, " +
            "fetched_items_count = #{fetchedItemsCount}, " +
            "message = COALESCE(CAST(#{message} AS TEXT), message), " +
            "updated_at = #{updatedAt}, finished_at = #{finishedAt} " +
            "WHERE task_uuid = #{taskUuid} " +
            "<choose>" +
            "<when test='expectedStatuses != null and !expectedStatuses.isEmpty()'>AND status IN " +
            "<foreach collection='expectedStatuses' item='expectedStatus' open='(' separator=',' close=')'>#{expectedStatus}</foreach></when>" +
            "<otherwise>AND 1 = 0</otherwise>" +
            "</choose>" +
            "</script>")
    int updateTerminalStatus(@Param("taskUuid") String taskUuid,
                             @Param("status") String status,
                             @Param("fetchedItemsCount") int fetchedItemsCount,
                             @Param("message") String message,
                             @Param("updatedAt") OffsetDateTime updatedAt,
                             @Param("finishedAt") OffsetDateTime finishedAt,
                             @Param("expectedStatuses") List<String> expectedStatuses);

    /**
     * 瞬时错误安排重试时，把仍在运行/取消收尾中的任务重置为 PENDING。
     */
    @Update("UPDATE alphafrog_admin_fetch_task SET status = 'PENDING', updated_at = #{updatedAt} " +
            "WHERE task_uuid = #{taskUuid} AND status IN ('RUNNING', 'CANCELLING')")
    int resetToPending(@Param("taskUuid") String taskUuid,
                       @Param("updatedAt") OffsetDateTime updatedAt);

    /**
     * 人工重试：把失败类终态任务改回 PENDING，同时清空上一次执行留下的 finished_at。
     * 带原状态条件，避免与并发状态变化冲突。
     */
    @Update("<script>" +
            "UPDATE alphafrog_admin_fetch_task SET status = #{status}, finished_at = NULL, " +
            "updated_at = #{updatedAt} " +
            "WHERE task_uuid = #{taskUuid} " +
            "<choose>" +
            "<when test='expectedStatuses != null and !expectedStatuses.isEmpty()'>AND status IN " +
            "<foreach collection='expectedStatuses' item='expectedStatus' open='(' separator=',' close=')'>#{expectedStatus}</foreach></when>" +
            "<otherwise>AND 1 = 0</otherwise>" +
            "</choose>" +
            "</script>")
    int updateStatusAndClearFinishedAt(@Param("taskUuid") String taskUuid,
                                       @Param("status") String status,
                                       @Param("updatedAt") OffsetDateTime updatedAt,
                                       @Param("expectedStatuses") List<String> expectedStatuses);

    @Select("<script>" +
            "SELECT * FROM alphafrog_admin_fetch_task " +
            "<where>" +
            "<if test='status != null and status != \"\"'> AND status = #{status}</if>" +
            "<if test='templateKey != null and templateKey != \"\"'> AND template_key = #{templateKey}</if>" +
            "<if test='taskUuid != null and taskUuid != \"\"'> AND task_uuid = #{taskUuid}</if>" +
            "<if test='jobUuid != null and jobUuid != \"\"'> AND job_uuid = #{jobUuid}</if>" +
            "<if test='taskName != null and taskName != \"\"'> AND task_name = #{taskName}</if>" +
            "<if test='taskSubType != null'> AND task_sub_type = #{taskSubType}</if>" +
            "<if test='sourceKind != null and sourceKind != \"\"'> AND source_kind = #{sourceKind}</if>" +
            "<if test='createdFrom != null and createdFrom != \"\"'> AND created_at &gt;= CAST(#{createdFrom} AS TIMESTAMP WITH TIME ZONE)</if>" +
            "<if test='createdTo != null and createdTo != \"\"'> AND created_at &lt;= CAST(#{createdTo} AS TIMESTAMP WITH TIME ZONE)</if>" +
            "</where>" +
            "ORDER BY updated_at DESC LIMIT #{limit} OFFSET #{offset}" +
            "</script>")
    @ResultMap("adminFetchTaskResultMap")
    List<AdminFetchTask> listByConditions(@Param("status") String status,
                                          @Param("templateKey") String templateKey,
                                          @Param("taskUuid") String taskUuid,
                                          @Param("jobUuid") String jobUuid,
                                          @Param("taskName") String taskName,
                                          @Param("taskSubType") Integer taskSubType,
                                          @Param("sourceKind") String sourceKind,
                                          @Param("createdFrom") String createdFrom,
                                          @Param("createdTo") String createdTo,
                                          @Param("limit") int limit,
                                          @Param("offset") int offset);

    @Select("<script>" +
            "SELECT COUNT(*) FROM alphafrog_admin_fetch_task " +
            "<where>" +
            "<if test='status != null and status != \"\"'> AND status = #{status}</if>" +
            "<if test='templateKey != null and templateKey != \"\"'> AND template_key = #{templateKey}</if>" +
            "<if test='taskUuid != null and taskUuid != \"\"'> AND task_uuid = #{taskUuid}</if>" +
            "<if test='jobUuid != null and jobUuid != \"\"'> AND job_uuid = #{jobUuid}</if>" +
            "<if test='taskName != null and taskName != \"\"'> AND task_name = #{taskName}</if>" +
            "<if test='taskSubType != null'> AND task_sub_type = #{taskSubType}</if>" +
            "<if test='sourceKind != null and sourceKind != \"\"'> AND source_kind = #{sourceKind}</if>" +
            "<if test='createdFrom != null and createdFrom != \"\"'> AND created_at &gt;= CAST(#{createdFrom} AS TIMESTAMP WITH TIME ZONE)</if>" +
            "<if test='createdTo != null and createdTo != \"\"'> AND created_at &lt;= CAST(#{createdTo} AS TIMESTAMP WITH TIME ZONE)</if>" +
            "</where>" +
            "</script>")
    int countByConditions(@Param("status") String status,
                          @Param("templateKey") String templateKey,
                          @Param("taskUuid") String taskUuid,
                          @Param("jobUuid") String jobUuid,
                          @Param("taskName") String taskName,
                          @Param("taskSubType") Integer taskSubType,
                          @Param("sourceKind") String sourceKind,
                          @Param("createdFrom") String createdFrom,
                          @Param("createdTo") String createdTo);

    @Select("SELECT COUNT(*) FROM alphafrog_admin_fetch_task WHERE status = 'RUNNING'")
    int countRunning();

    @Select("SELECT COUNT(*) FROM alphafrog_admin_fetch_task WHERE job_uuid = #{jobUuid} AND status = 'RUNNING'")
    int countRunningByJobUuid(@Param("jobUuid") String jobUuid);

    @Select("SELECT COUNT(*) FROM alphafrog_admin_fetch_task WHERE job_uuid = #{jobUuid} AND status = #{status}")
    int countByJobUuidAndStatus(@Param("jobUuid") String jobUuid,
                                @Param("status") String status);

    /**
     * 按状态集合统计批次下的任务数；statuses 为空返回 0。
     */
    @Select("<script>" +
            "SELECT COUNT(*) FROM alphafrog_admin_fetch_task WHERE job_uuid = #{jobUuid} " +
            "<choose>" +
            "<when test='statuses != null and !statuses.isEmpty()'>AND status IN " +
            "<foreach collection='statuses' item='status' open='(' separator=',' close=')'>#{status}</foreach></when>" +
            "<otherwise>AND 1 = 0</otherwise>" +
            "</choose>" +
            "</script>")
    int countByJobUuidAndStatuses(@Param("jobUuid") String jobUuid,
                                  @Param("statuses") List<String> statuses);

    @Select("SELECT * FROM alphafrog_admin_fetch_task WHERE job_uuid = #{jobUuid} ORDER BY created_at DESC LIMIT #{limit} OFFSET #{offset}")
    @ResultMap("adminFetchTaskResultMap")
    List<AdminFetchTask> listByJobUuid(@Param("jobUuid") String jobUuid,
                                       @Param("limit") int limit,
                                       @Param("offset") int offset);

    /**
     * 按批次与状态集合查询任务（如取消时查询 PENDING/RUNNING/CANCELLING 的 eligible 列表）。
     */
    @Select("<script>" +
            "SELECT * FROM alphafrog_admin_fetch_task WHERE job_uuid = #{jobUuid} " +
            "<choose>" +
            "<when test='statuses != null and !statuses.isEmpty()'>AND status IN " +
            "<foreach collection='statuses' item='status' open='(' separator=',' close=')'>#{status}</foreach></when>" +
            "<otherwise>AND 1 = 0</otherwise>" +
            "</choose>" +
            " ORDER BY id ASC" +
            "</script>")
    @ResultMap("adminFetchTaskResultMap")
    List<AdminFetchTask> listByJobUuidAndStatuses(@Param("jobUuid") String jobUuid,
                                                  @Param("statuses") List<String> statuses);

    @Select("SELECT task_uuid FROM alphafrog_admin_fetch_task WHERE job_uuid = #{jobUuid} AND status = 'FAILURE' ORDER BY created_at DESC")
    List<String> listFailureTaskUuidsByJobUuid(@Param("jobUuid") String jobUuid);

    @Select("SELECT COUNT(*) FROM alphafrog_admin_fetch_task WHERE status = #{status} AND created_at >= #{startOfDay} AND created_at < #{endOfDay}")
    int countTodayByStatus(@Param("status") String status,
                           @Param("startOfDay") OffsetDateTime startOfDay,
                           @Param("endOfDay") OffsetDateTime endOfDay);

    @Select("SELECT * FROM alphafrog_admin_fetch_task WHERE job_uuid = #{jobUuid} AND status = 'PENDING' ORDER BY created_at DESC LIMIT #{limit} OFFSET #{offset}")
    @ResultMap("adminFetchTaskResultMap")
    List<AdminFetchTask> listPendingByJobUuid(@Param("jobUuid") String jobUuid,
                                              @Param("limit") int limit,
                                              @Param("offset") int offset);

    /**
     * 键集分页：按 id 升序取 afterId 之后的 PENDING 任务，避免 offset 翻页在状态变化时漏派。
     */
    @Select("SELECT * FROM alphafrog_admin_fetch_task " +
            "WHERE job_uuid = #{jobUuid} AND status = 'PENDING' AND id > #{afterId} " +
            "ORDER BY id ASC LIMIT #{limit}")
    @ResultMap("adminFetchTaskResultMap")
    List<AdminFetchTask> listPendingByJobUuidAfterId(@Param("jobUuid") String jobUuid,
                                                     @Param("afterId") long afterId,
                                                     @Param("limit") int limit);

    /**
     * 按状态查询属于某个批次（job_uuid 非空）的任务，供后台扫描使用。
     */
    @Select("SELECT * FROM alphafrog_admin_fetch_task " +
            "WHERE status = #{status} AND job_uuid IS NOT NULL ORDER BY id ASC LIMIT #{limit}")
    @ResultMap("adminFetchTaskResultMap")
    List<AdminFetchTask> listByStatusAndJobNotNull(@Param("status") String status,
                                                   @Param("limit") int limit);

    @Update("UPDATE alphafrog_admin_fetch_task SET status = 'CANCELLED', message = #{message}, updated_at = #{updatedAt}, finished_at = #{finishedAt} " +
            "WHERE job_uuid = #{jobUuid} AND status IN ('PENDING', 'RUNNING')")
    int cancelByJobUuid(@Param("jobUuid") String jobUuid,
                        @Param("message") String message,
                        @Param("updatedAt") OffsetDateTime updatedAt,
                        @Param("finishedAt") OffsetDateTime finishedAt);

    /**
     * 与 {@link #cancelByJobUuid} 相同 SQL 的显式命名别名（契约 §3.3 提到该名字；
     * 它是一次性批量更新，拿不到逐条 task_uuid，不会产生逐条事件，W3 取消用逐条条件更新）。
     */
    @Update("UPDATE alphafrog_admin_fetch_task SET status = 'CANCELLED', message = #{message}, updated_at = #{updatedAt}, finished_at = #{finishedAt} " +
            "WHERE job_uuid = #{jobUuid} AND status IN ('PENDING', 'RUNNING')")
    int cancelTasksByJobUuid(@Param("jobUuid") String jobUuid,
                             @Param("message") String message,
                             @Param("updatedAt") OffsetDateTime updatedAt,
                             @Param("finishedAt") OffsetDateTime finishedAt);

    @Delete("DELETE FROM alphafrog_admin_fetch_task WHERE job_uuid = #{jobUuid}")
    int deleteByJobUuid(@Param("jobUuid") String jobUuid);

    @Select("SELECT status, COUNT(*) as count FROM alphafrog_admin_fetch_task WHERE job_uuid = #{jobUuid} GROUP BY status")
    List<Map<String, Object>> countStatusGroupByJobUuid(@Param("jobUuid") String jobUuid);
}
