package world.willfrog.agent.tools.dataanalysis;

import com.fasterxml.jackson.databind.ObjectMapper;
import world.willfrog.agent.platform.capability.RunCapabilitySnapshot;
import world.willfrog.agent.platform.form.RootFormLock;

import java.util.Collection;
import java.util.Map;

/**
 * 读取运行创建时写入的行情库查询许可。技能形态按 {@code denied_tools} 与预算判定；
 * 旧形态新运行看 {@code allowed_tools}；没有该键的历史运行仍看创建当时的管理员标记。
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
     * 技能形态（锁定为 {@code SKILL_ON_DEMAND}）只看 {@code denied_tools} 与预算，忽略被替换为技能白名单的
     * {@code allowed_tools}；{@code denied_tools} 缺失或类型不对、形态结构无法识别时失败关闭。
     * 旧形态快照里有 {@code allowed_tools} 时，必须同时包含 {@code queryMarketDb} 且预算大于 0；
     * 没有该键时回落到 {@link #isAdminSnapshot}，给历史运行用。
     */
    public static boolean allowedBySnapshot(String extJson, ObjectMapper objectMapper) {
        Map<String, Object> ext = RunCapabilitySnapshot.parseExt(extJson, objectMapper);
        if (ext.containsKey(RootFormLock.FORM_EXPERIMENT)) {
            boolean skillMode;
            try {
                skillMode = RootFormLock.isSkillModeStrict(ext);
            } catch (RuntimeException invalid) {
                return false;
            }
            if (skillMode) {
                return allowedBySkillModeSnapshot(ext);
            }
        }
        if (RunCapabilitySnapshot.hasAllowedTools(ext)) {
            return RunCapabilitySnapshot.allowsTool(ext, RunCapabilitySnapshot.QUERY_MARKET_DB);
        }
        return isAdminSnapshot(extJson, objectMapper);
    }

    /** 技能形态：{@code denied_tools} 为字符串列表且不含 {@code queryMarketDb}，预算大于 0。 */
    private static boolean allowedBySkillModeSnapshot(Map<String, Object> ext) {
        Object rawDenied = ext.get("denied_tools");
        if (!(rawDenied instanceof Collection<?> deniedItems)) {
            return false;
        }
        for (Object item : deniedItems) {
            if (!(item instanceof String text)) {
                return false;
            }
            if (RunCapabilitySnapshot.QUERY_MARKET_DB.equals(text)) {
                return false;
            }
        }
        return RunCapabilitySnapshot.budgetFor(ext, RunCapabilitySnapshot.QUERY_MARKET_DB) > 0;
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
