package world.willfrog.alphafrogmicro.frontend.config;

import org.junit.jupiter.api.Test;
import world.willfrog.alphafrogmicro.common.config.nacos.NacosMemoryConfigs;

import java.nio.charset.StandardCharsets;

import static org.junit.jupiter.api.Assertions.assertEquals;

class AdminConsoleConfigTest {

    @Test
    void missingConfigUsesDefaultRetention() {
        AdminConsoleConfig config = new AdminConsoleConfig(new NacosMemoryConfigs());
        AdminConsoleSettings settings = config.current();
        assertEquals(180, settings.auditRetentionDays());
        assertEquals("audit-exports", settings.auditExportStorageDir());
        assertEquals(0, settings.auditExportApproverUsernames().size());
    }

    @Test
    void jsonReloadPicksUpNewRetentionWithoutNewInstance() {
        NacosMemoryConfigs memory = new NacosMemoryConfigs();
        AdminConsoleConfig config = new AdminConsoleConfig(memory);
        assertEquals(180, config.current().auditRetentionDays());

        memory.put("admin-console.json", """
                {"audit_retention_days":90,"audit_export_approver_usernames":["owner"],"audit_export_storage_dir":"/tmp/audit"}
                """.getBytes(StandardCharsets.UTF_8));
        AdminConsoleSettings settings = config.current();
        assertEquals(90, settings.auditRetentionDays());
        assertEquals("/tmp/audit", settings.auditExportStorageDir());
        assertEquals("owner", settings.auditExportApproverUsernames().get(0));
    }
}
