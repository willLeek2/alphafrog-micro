package world.willfrog.alphafrogmicro.common.dao.agent;

import org.apache.ibatis.annotations.*;
import world.willfrog.alphafrogmicro.common.pojo.agent.AdminFetchTaskEvent;

import java.util.List;

/**
 * admin 抓取任务事件（alphafrog_admin_fetch_task_event）数据访问接口。
 * <p>
 * 事件与触发它的带条件状态更新放在同一事务里写入；只有状态更新影响 1 行时才写事件，
 * 避免重复结果或消息重投导致事件重复。payload 是 JSON 文本，写入时转 jsonb，允许为空。
 * 本 DAO 为 MyBatis 注解 SQL，没有 XML 映射文件。
 * </p>
 */
@Mapper
public interface AdminFetchTaskEventDao {

    @Insert("INSERT INTO alphafrog_admin_fetch_task_event (" +
            "event_id, job_uuid, task_uuid, attempt_no, event_type, payload, actor, created_at" +
            ") VALUES (" +
            "#{eventId}, #{jobUuid}, #{taskUuid}, #{attemptNo}, #{eventType}, " +
            "CAST(#{payload} AS jsonb), #{actor}, " +
            "COALESCE(CAST(#{createdAt} AS TIMESTAMP WITH TIME ZONE), CURRENT_TIMESTAMP)" +
            ")")
    int insert(AdminFetchTaskEvent event);

    @Select("SELECT * FROM alphafrog_admin_fetch_task_event WHERE event_id = #{eventId}")
    @Results(id = "adminFetchTaskEventResultMap", value = {
            @Result(property = "id", column = "id"),
            @Result(property = "eventId", column = "event_id"),
            @Result(property = "jobUuid", column = "job_uuid"),
            @Result(property = "taskUuid", column = "task_uuid"),
            @Result(property = "attemptNo", column = "attempt_no"),
            @Result(property = "eventType", column = "event_type"),
            @Result(property = "payload", column = "payload"),
            @Result(property = "actor", column = "actor"),
            @Result(property = "createdAt", column = "created_at")
    })
    AdminFetchTaskEvent getByEventId(@Param("eventId") String eventId);

    /**
     * 某条任务最近的 limit 条事件（按时间倒序，供详情页展示最近事件摘要）。
     */
    @Select("SELECT * FROM alphafrog_admin_fetch_task_event WHERE task_uuid = #{taskUuid} " +
            "ORDER BY created_at DESC, id DESC LIMIT #{limit}")
    @ResultMap("adminFetchTaskEventResultMap")
    List<AdminFetchTaskEvent> listByTaskUuid(@Param("taskUuid") String taskUuid,
                                             @Param("limit") int limit);

    /**
     * 某个批次最近的 limit 条事件（含批次级 task_uuid 为空的事件）。
     */
    @Select("SELECT * FROM alphafrog_admin_fetch_task_event WHERE job_uuid = #{jobUuid} " +
            "ORDER BY created_at DESC, id DESC LIMIT #{limit}")
    @ResultMap("adminFetchTaskEventResultMap")
    List<AdminFetchTaskEvent> listByJobUuid(@Param("jobUuid") String jobUuid,
                                            @Param("limit") int limit);

    /**
     * 取某批次某类事件中最新的一条（如 STOPPED_BY_FAILURE_THRESHOLD，用于读取首次/最近错误摘要）。
     */
    @Select("SELECT * FROM alphafrog_admin_fetch_task_event " +
            "WHERE job_uuid = #{jobUuid} AND event_type = #{eventType} " +
            "ORDER BY created_at DESC, id DESC LIMIT 1")
    @ResultMap("adminFetchTaskEventResultMap")
    AdminFetchTaskEvent findLatestByJobUuidAndType(@Param("jobUuid") String jobUuid,
                                                   @Param("eventType") String eventType);

    @Delete("DELETE FROM alphafrog_admin_fetch_task_event WHERE job_uuid = #{jobUuid}")
    int deleteByJobUuid(@Param("jobUuid") String jobUuid);

    /**
     * 统计某条尝试的「租约过期拒绝事件」条数，用于写入前去重。
     *
     * <p>租约过期后执行侧可能反复补发迟到的心跳/开始/结果消息；拒绝事件按
     * 任务 + 尝试 + 上报类型（reportType，例如 heartbeat/started/result）+ 原因（reason）只保留一条。
     * 调用方需要在事务里先锁住批次/任务行，保证并发重复上报时只有一个事务写入成功。</p>
     */
    @Select("SELECT COUNT(*) FROM alphafrog_admin_fetch_task_event " +
            "WHERE task_uuid = #{taskUuid} AND event_type = 'ATTEMPT_RESULT' " +
            "AND payload->>'attemptUuid' = #{attemptUuid} " +
            "AND payload->>'reportType' = #{reportType} " +
            "AND payload->>'reason' = #{reason}")
    int countRejectionEvent(@Param("taskUuid") String taskUuid,
                            @Param("attemptUuid") String attemptUuid,
                            @Param("reportType") String reportType,
                            @Param("reason") String reason);
}
