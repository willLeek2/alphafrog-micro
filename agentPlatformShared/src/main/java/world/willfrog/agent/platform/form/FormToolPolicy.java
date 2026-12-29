package world.willfrog.agent.platform.form;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 技能形态工具白名单与允许工具交集规则的唯一定义。
 *
 * <p>角色权限数据里的 {@code allowed_tools} 是数据配置，技能形态专属新工具不会已存在于各环境角色数据中，
 * 所以技能形态下的允许工具按公式计算：白名单内 ∩ 未被角色显式拒绝 ∩（角色原本允许 或 属于技能形态专属新工具）。
 * 创建冻结与追问刷新共用 {@link #intersectAllowedTools(String, Map)}，不另写一份白名单。</p>
 */
public final class FormToolPolicy {

    /** 技能形态工具白名单（唯一定义，恰好 9 个工具）。 */
    public static final Set<String> SKILL_TOOL_WHITELIST = Collections.unmodifiableSet(
            new LinkedHashSet<>(List.of(
                    "executePython",
                    "searchWeb",
                    "listFiles",
                    "readFile",
                    "writeFile",
                    "editFile",
                    "deleteFile",
                    "grepFiles",
                    "queryBusinessData")));

    /** 六个技能形态文件工具：能力开关为 SKILL_WORKSPACE，角色数据未配置也直接允许。 */
    public static final Set<String> SKILL_WORKSPACE_FILE_TOOLS = Collections.unmodifiableSet(
            new LinkedHashSet<>(List.of(
                    "listFiles",
                    "readFile",
                    "writeFile",
                    "editFile",
                    "deleteFile",
                    "grepFiles")));

    /** 技能形态专属新工具：六个文件工具加统一业务数据入口，角色数据未配置也直接允许。 */
    public static final Set<String> SKILL_EXCLUSIVE_TOOLS = Collections.unmodifiableSet(
            new LinkedHashSet<>(List.of(
                    "listFiles",
                    "readFile",
                    "writeFile",
                    "editFile",
                    "deleteFile",
                    "grepFiles",
                    "queryBusinessData")));

    /** 两个旧有基础工具：必须在角色快照的 allowed_tools 中才允许。 */
    public static final Set<String> SKILL_BASE_TOOLS = Collections.unmodifiableSet(
            new LinkedHashSet<>(List.of("executePython", "searchWeb")));

    private FormToolPolicy() {
    }

    /**
     * 计算最终允许工具清单。
     *
     * <ul>
     *   <li>旧形态 / 未锁定（历史运行）：保持现状，返回快照里的 {@code allowed_tools} 原样；快照没有该键时返回 null，
     *       表示调用方不改写原有的 {@code allowed_tools} 字段。</li>
     *   <li>技能形态：白名单内、不在 {@code denied_tools} 中，并且技能形态专属新工具直接允许、两个旧基础工具必须出现在快照
     *       {@code allowed_tools} 中。快照为空时只保留技能形态专属新工具（不抛空指针）。</li>
     * </ul>
     */
    public static List<String> intersectAllowedTools(String mode, Map<String, Object> capabilitySnapshot) {
        if (!FormArchitecture.MODE_SKILL_ON_DEMAND.equals(mode)) {
            return snapshotAllowedTools(capabilitySnapshot);
        }
        List<String> allowed = snapshotAllowedTools(capabilitySnapshot);
        List<String> denied = stringList(capabilitySnapshot == null ? null : capabilitySnapshot.get("denied_tools"));
        List<String> result = new ArrayList<>();
        for (String tool : SKILL_TOOL_WHITELIST) {
            if (denied.contains(tool)) {
                continue;
            }
            if (SKILL_EXCLUSIVE_TOOLS.contains(tool)) {
                result.add(tool);
            } else if (allowed != null && allowed.contains(tool)) {
                result.add(tool);
            }
        }
        return List.copyOf(result);
    }

    /** 快照里的 allowed_tools 名单；没有该键时返回 null。 */
    public static List<String> snapshotAllowedTools(Map<String, Object> capabilitySnapshot) {
        if (capabilitySnapshot == null || !capabilitySnapshot.containsKey("allowed_tools")) {
            return null;
        }
        Object raw = capabilitySnapshot.get("allowed_tools");
        if (raw == null) {
            return List.of();
        }
        return stringList(raw);
    }

    private static List<String> stringList(Object raw) {
        if (!(raw instanceof Collection<?> collection)) {
            return List.of();
        }
        List<String> values = new ArrayList<>();
        for (Object item : collection) {
            if (item != null) {
                String text = String.valueOf(item);
                if (!text.isBlank()) {
                    values.add(text);
                }
            }
        }
        return List.copyOf(values);
    }
}
