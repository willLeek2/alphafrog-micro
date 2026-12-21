package world.willfrog.agent.tools.dataanalysis;

import com.fasterxml.jackson.databind.ObjectMapper;
import world.willfrog.agent.platform.capability.RunCapabilitySnapshot;

import java.util.Map;

/**
 * 读取运行创建时写入的行情库查询许可。新运行看 {@code allowed_tools}；
 * 没有该键的历史运行仍看创建当时的管理员标记。
 */
public final class MarketDbRunAccess {

    private MarketDbRunAccess() {
    }

    public static boolean isAdminSnapshot(String extJson, ObjectMapper objectMapper) {
        if (extJson == null || extJson.isBlank() || objectMapper == null) {
            return false;
        }
        try {
            Map<?, ?> ext = objectMapper.readValue(extJson, Map.class);
            Object flag = ext.get("is_admin");
            if (flag == null) {
                flag = ext.get("isAdmin");
            }
            return truthy(flag);
        } catch (Exception ignored) {
            return false;
        }
    }

    /**
     * 快照里有 {@code allowed_tools} 时，必须同时包含 {@code queryMarketDb} 且预算大于 0。
     * 没有该键时回落到 {@link #isAdminSnapshot}，给历史运行用。
     */
    public static boolean allowedBySnapshot(String extJson, ObjectMapper objectMapper) {
        Map<String, Object> ext = RunCapabilitySnapshot.parseExt(extJson, objectMapper);
        if (RunCapabilitySnapshot.hasAllowedTools(ext)) {
            return RunCapabilitySnapshot.allowsTool(ext, RunCapabilitySnapshot.QUERY_MARKET_DB);
        }
        return isAdminSnapshot(extJson, objectMapper);
    }

    private static boolean truthy(Object value) {
        if (value instanceof Boolean flag) {
            return flag;
        }
        if (value instanceof Number number) {
            return number.intValue() != 0;
        }
        if (value instanceof String text) {
            return Boolean.parseBoolean(text);
        }
        return false;
    }
}
