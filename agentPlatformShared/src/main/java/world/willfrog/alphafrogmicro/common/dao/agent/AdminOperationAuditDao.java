package world.willfrog.alphafrogmicro.common.dao.agent;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Result;
import org.apache.ibatis.annotations.Results;
import org.apache.ibatis.annotations.Select;
import world.willfrog.alphafrogmicro.common.pojo.agent.AdminOperationAuditLog;

import java.time.OffsetDateTime;
import java.util.List;

/**
 * 人工操作审计表只提供新增和按条件查询，不提供修改或删除方法。
 */
@Mapper
public interface AdminOperationAuditDao {

    @Insert("INSERT INTO alphafrog_admin_operation_audit (" +
            "audit_id, operator_id, operator_username, entry, action, target_type, target_id, " +
            "result, detail_json, retention_days, expire_at" +
            ") VALUES (" +
            "#{auditId}, #{operatorId}, #{operatorUsername}, #{entry}, #{action}, #{targetType}, #{targetId}, " +
            "#{result}, CAST(#{detailJson} AS jsonb), #{retentionDays}, #{expireAt}" +
            ")")
    int insert(AdminOperationAuditLog log);

    @Select("SELECT * FROM alphafrog_admin_operation_audit " +
            "WHERE created_at >= #{rangeStart} AND created_at < #{rangeEnd} " +
            "ORDER BY created_at ASC, id ASC")
    @Results(id = "adminOperationAuditResultMap", value = {
            @Result(property = "id", column = "id"),
            @Result(property = "auditId", column = "audit_id"),
            @Result(property = "operatorId", column = "operator_id"),
            @Result(property = "operatorUsername", column = "operator_username"),
            @Result(property = "entry", column = "entry"),
            @Result(property = "action", column = "action"),
            @Result(property = "targetType", column = "target_type"),
            @Result(property = "targetId", column = "target_id"),
            @Result(property = "result", column = "result"),
            @Result(property = "detailJson", column = "detail_json"),
            @Result(property = "retentionDays", column = "retention_days"),
            @Result(property = "expireAt", column = "expire_at"),
            @Result(property = "createdAt", column = "created_at")
    })
    List<AdminOperationAuditLog> listByCreatedRange(
            @Param("rangeStart") OffsetDateTime rangeStart,
            @Param("rangeEnd") OffsetDateTime rangeEnd);
}
