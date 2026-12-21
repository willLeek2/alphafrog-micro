package world.willfrog.alphafrogmicro.common.dao.agent;

import org.apache.ibatis.annotations.*;
import world.willfrog.alphafrogmicro.common.pojo.agent.AdminIdempotency;

import java.time.OffsetDateTime;

/**
 * admin 幂等记录（alphafrog_admin_idempotency）数据访问接口。
 * <p>
 * v1.7 平台 01 新增：按 (operator_id, action, idempotency_key) 不分 target_id 查询、
 * 占位记录完成后改写 target_id 与响应、按 id 删除占位、按 id 查询。
 * 注意：唯一索引包含 target_id，成功记录改写 target_id 后同键再以 target_id='pending'
 * 插入不会冲突，所以重放判断必须先调用 {@link #findByKey}，不能只靠插入冲突。
 * </p>
 */
@Mapper
public interface AdminIdempotencyDao {

    @Insert("INSERT INTO alphafrog_admin_idempotency (" +
            "operator_id, action, target_id, idempotency_key, request_hash, status, response_json" +
            ") VALUES (" +
            "#{operatorId}, #{action}, #{targetId}, #{idempotencyKey}, #{requestHash}, #{status}, #{responseJson}" +
            ") ON CONFLICT (operator_id, action, target_id, idempotency_key) DO NOTHING")
    int insertProcessing(@Param("operatorId") String operatorId,
                         @Param("action") String action,
                         @Param("targetId") String targetId,
                         @Param("idempotencyKey") String idempotencyKey,
                         @Param("requestHash") String requestHash,
                         @Param("status") String status,
                         @Param("responseJson") String responseJson);

    @Select("SELECT * FROM alphafrog_admin_idempotency " +
            "WHERE operator_id = #{operatorId} AND action = #{action} " +
            "AND target_id = #{targetId} AND idempotency_key = #{idempotencyKey} LIMIT 1")
    @Results(id = "adminIdempotencyResultMap", value = {
            @Result(property = "id", column = "id"),
            @Result(property = "operatorId", column = "operator_id"),
            @Result(property = "action", column = "action"),
            @Result(property = "targetId", column = "target_id"),
            @Result(property = "idempotencyKey", column = "idempotency_key"),
            @Result(property = "requestHash", column = "request_hash"),
            @Result(property = "status", column = "status"),
            @Result(property = "responseJson", column = "response_json"),
            @Result(property = "createdAt", column = "created_at"),
            @Result(property = "updatedAt", column = "updated_at")
    })
    AdminIdempotency find(@Param("operatorId") String operatorId,
                          @Param("action") String action,
                          @Param("targetId") String targetId,
                          @Param("idempotencyKey") String idempotencyKey);

    @Update("UPDATE alphafrog_admin_idempotency " +
            "SET status = #{status}, response_json = #{responseJson}, updated_at = CURRENT_TIMESTAMP " +
            "WHERE id = #{id}")
    int markCompleted(@Param("id") Long id,
                      @Param("status") String status,
                      @Param("responseJson") String responseJson);

    /**
     * 按幂等作用域 (operator_id, action, idempotency_key) 查询，不限定 target_id。
     * 找到多条时取最新一条（ORDER BY id DESC LIMIT 1）。
     * 供创建批次接口先按键判断 PROCESSING / COMPLETED / 内容冲突。
     */
    @Select("SELECT * FROM alphafrog_admin_idempotency " +
            "WHERE operator_id = #{operatorId} AND action = #{action} " +
            "AND idempotency_key = #{idempotencyKey} " +
            "ORDER BY id DESC LIMIT 1")
    @ResultMap("adminIdempotencyResultMap")
    AdminIdempotency findByKey(@Param("operatorId") String operatorId,
                               @Param("action") String action,
                               @Param("idempotencyKey") String idempotencyKey);

    /**
     * 占位记录完成：把 target_id 从 pending 改写为真实批次编号，同时写 status 与响应 JSON。
     */
    @Update("UPDATE alphafrog_admin_idempotency SET " +
            "target_id = #{targetId}, status = #{status}, response_json = #{responseJson}, " +
            "updated_at = CURRENT_TIMESTAMP WHERE id = #{id}")
    int completePlaceholder(@Param("id") Long id,
                            @Param("targetId") String targetId,
                            @Param("status") String status,
                            @Param("responseJson") String responseJson);

    /**
     * 创建失败时删除占位记录，允许调用方用同一个键修正后重试。
     */
    @Delete("DELETE FROM alphafrog_admin_idempotency WHERE id = #{id}")
    int deleteById(@Param("id") Long id);

    @Select("SELECT * FROM alphafrog_admin_idempotency WHERE id = #{id} LIMIT 1")
    @ResultMap("adminIdempotencyResultMap")
    AdminIdempotency findById(@Param("id") Long id);

    /**
     * 运维清理：删除早于 cutoff 仍停在 PROCESSING 的残留占位记录。
     * 正常请求在同一个事务里完成或回滚，不会留下占位记录；只有旧版本或进程异常中断才可能残留。
     */
    @Delete("DELETE FROM alphafrog_admin_idempotency " +
            "WHERE status = 'PROCESSING' AND updated_at < #{cutoff}")
    int deleteStaleProcessing(@Param("cutoff") OffsetDateTime cutoff);
}
