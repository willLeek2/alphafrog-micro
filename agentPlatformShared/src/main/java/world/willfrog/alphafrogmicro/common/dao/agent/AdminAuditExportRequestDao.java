package world.willfrog.alphafrogmicro.common.dao.agent;

import org.apache.ibatis.annotations.Insert;
import org.apache.ibatis.annotations.Mapper;
import org.apache.ibatis.annotations.Param;
import org.apache.ibatis.annotations.Result;
import org.apache.ibatis.annotations.ResultMap;
import org.apache.ibatis.annotations.Results;
import org.apache.ibatis.annotations.Select;
import org.apache.ibatis.annotations.Update;
import world.willfrog.alphafrogmicro.common.pojo.agent.AdminAuditExportRequest;

import java.util.List;

@Mapper
public interface AdminAuditExportRequestDao {

    @Insert("INSERT INTO alphafrog_admin_audit_export_request (" +
            "request_id, applicant_id, applicant_username, range_start, range_end, reason, status" +
            ") VALUES (" +
            "#{requestId}, #{applicantId}, #{applicantUsername}, #{rangeStart}, #{rangeEnd}, #{reason}, #{status}" +
            ")")
    int insert(AdminAuditExportRequest request);

    @Select("SELECT * FROM alphafrog_admin_audit_export_request WHERE request_id = #{requestId} LIMIT 1")
    @Results(id = "adminAuditExportRequestResultMap", value = {
            @Result(property = "id", column = "id"),
            @Result(property = "requestId", column = "request_id"),
            @Result(property = "applicantId", column = "applicant_id"),
            @Result(property = "applicantUsername", column = "applicant_username"),
            @Result(property = "rangeStart", column = "range_start"),
            @Result(property = "rangeEnd", column = "range_end"),
            @Result(property = "reason", column = "reason"),
            @Result(property = "status", column = "status"),
            @Result(property = "reviewedBy", column = "reviewed_by"),
            @Result(property = "reviewedAt", column = "reviewed_at"),
            @Result(property = "recordCount", column = "record_count"),
            @Result(property = "filePath", column = "file_path"),
            @Result(property = "fileExpiresAt", column = "file_expires_at"),
            @Result(property = "createdAt", column = "created_at"),
            @Result(property = "updatedAt", column = "updated_at")
    })
    AdminAuditExportRequest findByRequestId(@Param("requestId") String requestId);

    @Select("SELECT * FROM alphafrog_admin_audit_export_request " +
            "ORDER BY created_at DESC LIMIT #{limit} OFFSET #{offset}")
    @ResultMap("adminAuditExportRequestResultMap")
    List<AdminAuditExportRequest> listRecent(@Param("limit") int limit, @Param("offset") int offset);

    @Select("SELECT COUNT(*) FROM alphafrog_admin_audit_export_request")
    int countAll();

    @Select("SELECT * FROM alphafrog_admin_audit_export_request " +
            "WHERE lower(applicant_username) = lower(#{applicantUsername}) " +
            "ORDER BY created_at DESC LIMIT #{limit} OFFSET #{offset}")
    @ResultMap("adminAuditExportRequestResultMap")
    List<AdminAuditExportRequest> listByApplicant(@Param("applicantUsername") String applicantUsername,
                                                  @Param("limit") int limit,
                                                  @Param("offset") int offset);

    @Select("SELECT COUNT(*) FROM alphafrog_admin_audit_export_request " +
            "WHERE lower(applicant_username) = lower(#{applicantUsername})")
    int countByApplicant(@Param("applicantUsername") String applicantUsername);

    @Update("UPDATE alphafrog_admin_audit_export_request SET " +
            "status = #{status}, reviewed_by = #{reviewedBy}, reviewed_at = #{reviewedAt}, " +
            "record_count = #{recordCount}, file_path = #{filePath}, file_expires_at = #{fileExpiresAt}, " +
            "updated_at = CURRENT_TIMESTAMP " +
            "WHERE request_id = #{requestId}")
    int updateReview(AdminAuditExportRequest request);
}
