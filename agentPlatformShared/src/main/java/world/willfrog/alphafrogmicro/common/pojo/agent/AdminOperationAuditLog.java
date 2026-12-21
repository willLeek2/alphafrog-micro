package world.willfrog.alphafrogmicro.common.pojo.agent;

import lombok.Data;

import java.time.OffsetDateTime;

/** 人工操作审计行，对应表 {@code alphafrog_admin_operation_audit}。 */
@Data
public class AdminOperationAuditLog {
    private Long id;
    private String auditId;
    private String operatorId;
    private String operatorUsername;
    private String entry;
    private String action;
    private String targetType;
    private String targetId;
    private String result;
    private String detailJson;
    private Integer retentionDays;
    private OffsetDateTime expireAt;
    private OffsetDateTime createdAt;
}
