package world.willfrog.alphafrogmicro.frontend.config;

import java.util.List;

/**
 * 统一入口热配置快照，对应 Nacos {@code admin-console.json}。
 */
public record AdminConsoleSettings(
        int auditRetentionDays,
        List<String> auditExportApproverUsernames,
        String auditExportStorageDir,
        int auditExportFileRetentionHours
) {

    public static final int DEFAULT_AUDIT_RETENTION_DAYS = 180;
    public static final String DEFAULT_AUDIT_EXPORT_STORAGE_DIR = "audit-exports";
    public static final int DEFAULT_AUDIT_EXPORT_FILE_RETENTION_HOURS = 24;

    public static final AdminConsoleSettings DEFAULT = new AdminConsoleSettings(
            DEFAULT_AUDIT_RETENTION_DAYS,
            List.of(),
            DEFAULT_AUDIT_EXPORT_STORAGE_DIR,
            DEFAULT_AUDIT_EXPORT_FILE_RETENTION_HOURS
    );
}
