package world.willfrog.agent.tools.business;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Component;
import world.willfrog.agent.platform.capability.RunCapabilitySnapshot;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 平台数据集写入守卫：校验角色原权限、只读回测场景与运行/用户上下文。
 *
 * <p>纯函数组件，不依赖 Spring 上下文；静态方法可直接调用，也可作为 Bean 注入。
 * 不读取 {@code allowAdminWrite} 等管理员旁路标记。</p>
 */
@Component
public class PlatformWriteGuard {

    public static final String WRITE_PERMISSION_DENIED = "WRITE_PERMISSION_DENIED";
    public static final String READ_ONLY_SCENARIO_FORBIDDEN = "READ_ONLY_SCENARIO_FORBIDDEN";

    private static final String MESSAGE_PERMISSION_DENIED = "当前账号或本次运行没有平台数据集写入权限";
    private static final String MESSAGE_SNAPSHOT_INCOMPLETE = "运行权限快照缺少必要字段";
    private static final String MESSAGE_READ_ONLY = "纯只读回测场景不允许把结果转存为平台数据集";
    private static final String MESSAGE_CONTEXT_MISSING = "缺少运行或用户上下文，无法写入平台数据集";

    private static final String CONTEXT_JSON = "context_json";
    private static final String READ_ONLY_BACKTEST_CAMEL = "readOnlyBacktest";
    private static final String READ_ONLY_BACKTEST_SNAKE = "read_only_backtest";
    private static final String PORTFOLIO_RULE_BACKTEST_SCENARIO = "portfolio_rule_backtest";
    private static final ObjectMapper JSON = new ObjectMapper();

    /** 守卫判定结果；allowed 为 false 时 code、message、details 说明拒绝原因。 */
    public record GuardDecision(boolean allowed, String code, String message, Map<String, Object> details) {

        public GuardDecision {
            message = message == null ? "" : message;
            details = details == null
                    ? Map.of()
                    : Collections.unmodifiableMap(new LinkedHashMap<>(details));
        }

        public boolean denied() {
            return !allowed;
        }
    }

    /** 便捷取错误码：放行返回 null，拒绝返回拒绝码。 */
    public static String errorCode(GuardDecision decision) {
        return decision == null || decision.allowed() ? null : decision.code();
    }

    /**
     * 判断根运行 ext 是否属于纯只读回测场景。只读取 ext 里的 {@code context_json}；
     * 兼容 JSON 字符串与 Map/JSON 对象两种形态，缺失或解析失败按不成立处理。
     */
    public static boolean isReadOnlyBacktest(Object runExt) {
        Map<?, ?> ext = asObjectMap(runExt);
        if (ext == null) {
            return false;
        }
        Map<?, ?> context = asObjectMap(ext.get(CONTEXT_JSON));
        if (context == null) {
            return false;
        }
        return isTrueFlag(context.get(READ_ONLY_BACKTEST_CAMEL))
                || isTrueFlag(context.get(READ_ONLY_BACKTEST_SNAKE))
                || isPortfolioRuleBacktest(context.get("scenario"));
    }

    /**
     * 平台数据集写入前的统一校验。校验顺序：角色原权限 → 只读回测场景 → 运行与用户标识。
     * 角色权限快照缺字段或 {@code denied_tools}、预算不通过时一律失败关闭。
     */
    public static GuardDecision check(Object runExt, String rootUserId, String currentRunId,
                                      String currentUserId, Map<String, Object> roleExt,
                                      String originalToolName) {
        if (!hasRoleSnapshot(roleExt)) {
            return deny(WRITE_PERMISSION_DENIED, MESSAGE_SNAPSHOT_INCOMPLETE,
                    denialDetails(originalToolName, null));
        }
        List<String> deniedTools = parseDeniedTools(roleExt.get("denied_tools"));
        if (deniedTools == null
                || deniedTools.contains(originalToolName)
                || RunCapabilitySnapshot.budgetFor(roleExt, originalToolName) <= 0) {
            return deny(WRITE_PERMISSION_DENIED, MESSAGE_PERMISSION_DENIED,
                    denialDetails(originalToolName, null));
        }
        if (isReadOnlyBacktest(runExt)) {
            return deny(READ_ONLY_SCENARIO_FORBIDDEN, MESSAGE_READ_ONLY,
                    denialDetails(originalToolName, null));
        }
        List<String> missingFields = missingContextFields(rootUserId, currentRunId, currentUserId);
        if (!missingFields.isEmpty()) {
            return deny(WRITE_PERMISSION_DENIED, MESSAGE_CONTEXT_MISSING,
                    denialDetails(originalToolName, missingFields));
        }
        return new GuardDecision(true, null, "", Map.of());
    }

    private static boolean hasRoleSnapshot(Map<String, Object> roleExt) {
        if (roleExt == null) {
            return false;
        }
        if (!roleExt.containsKey("denied_tools") || parseDeniedTools(roleExt.get("denied_tools")) == null) {
            return false;
        }
        if (roleExt.containsKey("tool_call_budgets")) {
            return roleExt.get("tool_call_budgets") instanceof Map<?, ?>;
        }
        return roleExt.containsKey("default_tool_call_budget");
    }

    /** 严格解析字符串列表；缺失、类型不对或含非字符串项时返回 null，由调用方失败关闭。 */
    private static List<String> parseDeniedTools(Object raw) {
        if (!(raw instanceof Collection<?> collection)) {
            return null;
        }
        List<String> values = new ArrayList<>();
        for (Object item : collection) {
            if (!(item instanceof String text)) {
                return null;
            }
            values.add(text);
        }
        return values;
    }

    private static List<String> missingContextFields(String rootUserId, String currentRunId, String currentUserId) {
        List<String> missing = new ArrayList<>();
        if (isBlank(currentRunId)) {
            missing.add("run_id");
        }
        if (isBlank(currentUserId)) {
            missing.add("user_id");
        }
        String effectiveRootUserId = isBlank(rootUserId) ? currentUserId : rootUserId;
        if (isBlank(effectiveRootUserId)) {
            missing.add("root_user_id");
        }
        return missing;
    }

    private static GuardDecision deny(String code, String message, Map<String, Object> details) {
        return new GuardDecision(false, code, message, details);
    }

    private static Map<String, Object> denialDetails(String toolName, List<String> missingFields) {
        Map<String, Object> details = new LinkedHashMap<>();
        details.put("retryable", false);
        if (toolName != null && !toolName.isBlank()) {
            details.put("tool", toolName);
        }
        if (missingFields != null && !missingFields.isEmpty()) {
            details.put("missing", List.copyOf(missingFields));
        }
        return details;
    }

    private static boolean isTrueFlag(Object value) {
        if (Boolean.TRUE.equals(value)) {
            return true;
        }
        return value instanceof String text && "true".equalsIgnoreCase(text.trim());
    }

    private static boolean isPortfolioRuleBacktest(Object scenario) {
        return scenario instanceof String text
                && PORTFOLIO_RULE_BACKTEST_SCENARIO.equals(text.trim());
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    /** 兼容 Map、JSON 字符串与 JSON 对象节点；非对象或解析失败返回 null。 */
    private static Map<?, ?> asObjectMap(Object raw) {
        if (raw == null) {
            return null;
        }
        if (raw instanceof Map<?, ?> map) {
            return map;
        }
        if (raw instanceof JsonNode node) {
            return node.isObject() ? convertNode(node) : null;
        }
        if (raw instanceof String text) {
            String trimmed = text.trim();
            if (trimmed.isEmpty()) {
                return null;
            }
            try {
                JsonNode node = JSON.readTree(trimmed);
                return node != null && node.isObject() ? convertNode(node) : null;
            } catch (Exception ignored) {
                return null;
            }
        }
        try {
            return JSON.convertValue(raw, Map.class);
        } catch (Exception ignored) {
            return null;
        }
    }

    private static Map<?, ?> convertNode(JsonNode node) {
        try {
            return JSON.convertValue(node, Map.class);
        } catch (Exception ignored) {
            return null;
        }
    }
}
