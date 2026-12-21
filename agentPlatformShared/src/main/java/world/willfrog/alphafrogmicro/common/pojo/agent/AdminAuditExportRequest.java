package world.willfrog.alphafrogmicro.common.pojo.agent;

import lombok.Data;

import java.time.OffsetDateTime;

/** 审计导出申请行，对应表 {@code alphafrog_admin_audit_export_request}。 */
@Data
public class AdminAuditExportRequest {
    private Long id;
    private String requestId;
    private String applicantId;
    private String applicantUsername;
    private OffsetDateTime rangeStart;
    private OffsetDateTime rangeEnd;
    private String reason;
    private String status;
    private String reviewedBy;
    private OffsetDateTime reviewedAt;
    private Integer recordCount;
    private String filePath;
    private OffsetDateTime fileExpiresAt;
    private OffsetDateTime createdAt;
    private OffsetDateTime updatedAt;
}
