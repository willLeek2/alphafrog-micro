package world.willfrog.agentlangchain.workspace.archive;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import world.willfrog.alphafrogmicro.common.config.nacos.NacosMemoryConfigs;

/**
 * 归档短期链接有效期：启动值可由 python-sandbox.json 的 archiveSignedUrlTtlSeconds 热覆盖。
 */
final class WorkspaceArchiveSignedUrlTtl {

    private WorkspaceArchiveSignedUrlTtl() {
    }

    static long effective(long configuredSeconds, NacosMemoryConfigs nacosMemoryConfigs, ObjectMapper objectMapper) {
        long ttl = configuredSeconds;
        if (nacosMemoryConfigs != null && objectMapper != null) {
            var raw = nacosMemoryConfigs.get("python-sandbox.json");
            if (raw.isPresent()) {
                try {
                    JsonNode value = objectMapper.readTree(raw.get()).get("archiveSignedUrlTtlSeconds");
                    if (value != null && value.canConvertToLong()) {
                        ttl = value.longValue();
                    }
                } catch (Exception ignored) {
                    // 热配置解析失败时沿用启动值。
                }
            }
        }
        return WorkspaceArchiveOssSigner.clampTtlSeconds(ttl);
    }
}
