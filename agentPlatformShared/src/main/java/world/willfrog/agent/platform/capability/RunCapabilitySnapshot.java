package world.willfrog.agent.platform.capability;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import world.willfrog.agent.platform.form.RootFormLock;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 读取运行扩展字段里冻结的角色权限快照。新运行写入 {@code allowed_tools}；
 * 没有该键的历史运行仍按创建时的管理员标记处理行情库查询。
 */
public final class RunCapabilitySnapshot {

    private static final Logger log = LoggerFactory.getLogger(RunCapabilitySnapshot.class);

    public static final String QUERY_MARKET_DB = "queryMarketDb";
    public static final String INTERNAL_CAPTURE_LLM_REQUESTS = "internal_capture_llm_requests";

    private RunCapabilitySnapshot() {
    }

    public static Map<String, Object> parseExt(String extJson, ObjectMapper objectMapper) {
        if (extJson == null || extJson.isBlank() || objectMapper == null) {
            return Map.of();
        }
        try {
            Map<?, ?> raw = objectMapper.readValue(extJson, Map.class);
            if (raw == null || raw.isEmpty()) {
                return Map.of();
            }
            Map<String, Object> ext = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : raw.entrySet()) {
                if (entry.getKey() != null) {
                    ext.put(String.valueOf(entry.getKey()), entry.getValue());
                }
            }
            return ext;
        } catch (Exception ignored) {
            return Map.of();
        }
    }

    /**
     * 严格解析运行扩展信息：JSON 为空、非法、不是对象，或 {@code allowed_tools} 类型不对，
     * 或 {@code form_experiment} 存在但结构不可识别时抛 {@link IllegalArgumentException}，
     * 由调用方按失败关闭处理（不能当成「没有工具清单」放行）。
     */
    public static Map<String, Object> parseExtStrict(String extJson, ObjectMapper objectMapper) {
        if (extJson == null || extJson.isBlank()) {
            throw new IllegalArgumentException("运行扩展信息为空");
        }
        if (objectMapper == null) {
            throw new IllegalArgumentException("缺少 JSON 解析工具");
        }
        Map<String, Object> ext = RootFormLock.parseExtMapStrict(objectMapper, extJson);
        if (ext.containsKey("allowed_tools")) {
            Object allowed = ext.get("allowed_tools");
            if (!(allowed instanceof Collection<?> items)) {
                throw new IllegalArgumentException("allowed_tools 必须是字符串数组");
            }
            for (Object item : items) {
                if (!(item instanceof String text) || text.isBlank()) {
                    throw new IllegalArgumentException("allowed_tools 只能包含非空字符串");
                }
            }
        }
        if (ext.containsKey(RootFormLock.FORM_EXPERIMENT)) {
            // 校验 form_experiment 结构与 applied.mode 可识别；不合法时抛出异常，由调用方失败关闭。
            RootFormLock.lockedModeStrict(ext);
        }
        return ext;
    }

    /**
     * 严格解析版本的工具清单过滤：解析失败、技能形态缺 {@code allowed_tools} 都按失败关闭返回空列表；
     * 有 {@code form_experiment} 但锁定为旧形态且缺 {@code allowed_tools} 时按旧形态放行全部工具；
     * 无 {@code form_experiment} 且无 {@code allowed_tools} 的历史运行保持原行为放行全部工具。
     */
    public static List<String> filterToolNames(List<String> toolNames, String extJson, ObjectMapper objectMapper) {
        Map<String, Object> ext;
        try {
            ext = parseExtStrict(extJson, objectMapper);
        } catch (RuntimeException invalid) {
            log.warn("运行扩展信息严格解析失败，工具清单按失败关闭返回空: {}", invalid.getMessage());
            return List.of();
        }
        if (toolNames == null || toolNames.isEmpty()) {
            return toolNames == null ? List.of() : List.copyOf(toolNames);
        }
        if (hasAllowedTools(ext)) {
            return filterToolNames(toolNames, ext);
        }
        if (ext.containsKey(RootFormLock.FORM_EXPERIMENT) && RootFormLock.isSkillModeStrict(ext)) {
            log.warn("运行锁定为技能形态但缺少 allowed_tools，工具清单按失败关闭返回空");
            return List.of();
        }
        return List.copyOf(toolNames);
    }

    public static boolean hasAllowedTools(Map<String, Object> ext) {
        return ext != null && ext.containsKey("allowed_tools");
    }

    public static List<String> allowedTools(Map<String, Object> ext) {
        if (ext == null) {
            return List.of();
        }
        return stringList(ext.get("allowed_tools"));
    }

    public static int turnGeneration(Map<String, Object> ext) {
        if (ext == null) {
            return 1;
        }
        Object raw = ext.get("turn_generation");
        if (raw instanceof Number number) {
            return Math.max(1, number.intValue());
        }
        if (raw == null) {
            return 1;
        }
        try {
            return Math.max(1, Integer.parseInt(String.valueOf(raw)));
        } catch (NumberFormatException ignored) {
            return 1;
        }
    }

    public static String rootRunId(Map<String, Object> ext, String fallbackRunId) {
        if (ext == null) {
            return fallbackRunId;
        }
        Object raw = ext.get("root_run_id");
        if (raw == null) {
            raw = ext.get("rootRunId");
        }
        if (raw == null) {
            return fallbackRunId;
        }
        String value = String.valueOf(raw).strip();
        return value.isEmpty() ? fallbackRunId : value;
    }

    public static int budgetFor(Map<String, Object> ext, String toolName) {
        if (toolName == null || toolName.isBlank() || ext == null) {
            return 0;
        }
        Map<String, Integer> budgets = intMap(ext.get("tool_call_budgets"));
        Integer override = budgets.get(toolName);
        if (override != null) {
            return Math.max(0, override);
        }
        Object defaultRaw = ext.get("default_tool_call_budget");
        if (defaultRaw instanceof Number number) {
            return Math.max(0, number.intValue());
        }
        if (defaultRaw != null) {
            try {
                return Math.max(0, Integer.parseInt(String.valueOf(defaultRaw)));
            } catch (NumberFormatException ignored) {
                return 0;
            }
        }
        return 0;
    }

    public static boolean allowsTool(Map<String, Object> ext, String toolName) {
        if (toolName == null || toolName.isBlank() || !hasAllowedTools(ext)) {
            return false;
        }
        return allowedTools(ext).contains(toolName) && budgetFor(ext, toolName) > 0;
    }

    /**
     * 有 {@code allowed_tools} 时按清单过滤；没有该键时原样返回，留给历史运行继续用管理员标记。
     */
    public static List<String> filterToolNames(List<String> toolNames, Map<String, Object> ext) {
        if (toolNames == null || toolNames.isEmpty() || !hasAllowedTools(ext)) {
            return toolNames == null ? List.of() : List.copyOf(toolNames);
        }
        List<String> allowed = allowedTools(ext);
        List<String> filtered = new ArrayList<>();
        for (String name : toolNames) {
            if (name != null && allowed.contains(name)) {
                filtered.add(name);
            }
        }
        return List.copyOf(filtered);
    }

    public static boolean appliesPerToolBudget(Map<String, Object> ext) {
        return ext != null && (ext.containsKey("tool_call_budgets")
                || ext.containsKey("default_tool_call_budget"));
    }

    public static String operationId(String rootRunId, int turnGeneration, String toolName, String toolCallId) {
        String call = toolCallId == null || toolCallId.isBlank() ? "anon" : toolCallId.strip();
        return "per-tool:" + nvl(rootRunId) + ":" + Math.max(1, turnGeneration) + ":"
                + nvl(toolName) + ":" + call;
    }

    public static void mergeSnapshot(Map<String, Object> ext, Map<String, Object> snapshot) {
        if (ext == null || snapshot == null || snapshot.isEmpty()) {
            return;
        }
        ext.putAll(snapshot);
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
        return values;
    }

    private static Map<String, Integer> intMap(Object raw) {
        if (!(raw instanceof Map<?, ?> map)) {
            return Map.of();
        }
        Map<String, Integer> values = new LinkedHashMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            if (entry.getKey() == null) {
                continue;
            }
            Object value = entry.getValue();
            if (value instanceof Number number) {
                values.put(String.valueOf(entry.getKey()), number.intValue());
            } else if (value != null) {
                try {
                    values.put(String.valueOf(entry.getKey()), Integer.parseInt(String.valueOf(value)));
                } catch (NumberFormatException ignored) {
                    // 快照里不是数字的覆盖项忽略。
                }
            }
        }
        return values;
    }

    private static String nvl(String value) {
        return value == null ? "" : value;
    }
}
