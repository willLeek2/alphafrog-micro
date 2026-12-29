package world.willfrog.agent.platform.form;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 创建运行请求 {@code context_json} 里的三个管理员架构调试参数的统一识别。
 *
 * <p>参数只从创建请求的 {@code context_json} 承载，同时识别驼峰与下划线两种写法。两种「出现」口径：</p>
 * <ul>
 *   <li>创建入口与调试权限检查：{@link #presentFieldNames(Map)} 采用「键存在且值不为 null」——空字符串、空对象、
 *       {@code false} 都算出现，因此无权限账号带空值也会被拒；</li>
 *   <li>追问入口拦截（{@link #containsAnyKey(Map)}）：键存在即算出现，值即使为 null 也算。</li>
 * </ul>
 */
public final class FormDebugParams {

    public static final String OVERRIDE_CAMEL = "architectureOverride";
    public static final String OVERRIDE_SNAKE = "architecture_override";
    public static final String EXPERIMENT_ID_CAMEL = "architectureExperimentId";
    public static final String EXPERIMENT_ID_SNAKE = "architecture_experiment_id";
    public static final String PINNED_CAMEL = "pinnedCandidateId";
    public static final String PINNED_SNAKE = "pinned_candidate_id";

    /** 六个字段名（含驼峰与下划线写法），按方案 3.5 固定。 */
    public static final List<String> ALL_FIELDS = List.of(
            OVERRIDE_CAMEL, OVERRIDE_SNAKE,
            EXPERIMENT_ID_CAMEL, EXPERIMENT_ID_SNAKE,
            PINNED_CAMEL, PINNED_SNAKE);

    /** 追问请求携带这些参数时的参数错误消息（网关与运行服务两层同一句）。 */
    public static final String FOLLOW_UP_REJECT_MESSAGE =
            "架构调试参数只在创建运行的请求中有效，追问时请使用新的运行";

    private FormDebugParams() {
    }

    /** 创建入口解析出的参数：present 表示键存在且值非 null。 */
    public record Params(boolean overridePresent, Object overrideValue,
                         boolean experimentIdPresent, String experimentId,
                         boolean pinnedPresent, String pinnedCandidateId) {

        public boolean anyPresent() {
            return overridePresent || experimentIdPresent || pinnedPresent;
        }
    }

    /** 创建入口口径：键存在且值不为 null 才算出现。 */
    public static Params extract(Map<String, Object> context) {
        if (context == null || context.isEmpty()) {
            return new Params(false, null, false, "", false, "");
        }
        Object override = firstNonNull(context, OVERRIDE_CAMEL, OVERRIDE_SNAKE);
        Object experimentId = firstNonNull(context, EXPERIMENT_ID_CAMEL, EXPERIMENT_ID_SNAKE);
        Object pinned = firstNonNull(context, PINNED_CAMEL, PINNED_SNAKE);
        if (experimentId != null && !(experimentId instanceof String)) {
            throw new IllegalArgumentException("架构调试参数 " + EXPERIMENT_ID_CAMEL + " 必须是字符串");
        }
        if (pinned != null && !(pinned instanceof String)) {
            throw new IllegalArgumentException("架构调试参数 " + PINNED_CAMEL + " 必须是字符串");
        }
        return new Params(
                override != null, override,
                experimentId != null, experimentId == null ? "" : ((String) experimentId).trim(),
                pinned != null, pinned == null ? "" : ((String) pinned).trim());
    }

    /** 创建入口与调试权限检查口径：返回出现（键存在且值非 null）的字段原名列表。 */
    public static List<String> presentFieldNames(Map<String, Object> source) {
        List<String> present = new ArrayList<>();
        if (source == null || source.isEmpty()) {
            return present;
        }
        for (String field : ALL_FIELDS) {
            if (source.containsKey(field) && source.get(field) != null) {
                present.add(field);
            }
        }
        return present;
    }

    /** 追问入口口径：任意一个字段名出现（键存在即算，值即使为 null 也算）。 */
    public static boolean containsAnyKey(Map<String, Object> source) {
        if (source == null || source.isEmpty()) {
            return false;
        }
        for (String field : ALL_FIELDS) {
            if (source.containsKey(field)) {
                return true;
            }
        }
        return false;
    }

    /** JSON 对象节点口径同上。 */
    public static boolean containsAnyKey(JsonNode node) {
        if (node == null || !node.isObject()) {
            return false;
        }
        for (String field : ALL_FIELDS) {
            if (node.has(field)) {
                return true;
            }
        }
        return false;
    }

    private static Object firstNonNull(Map<String, Object> source, String camel, String snake) {
        if (source.get(camel) != null) {
            return source.get(camel);
        }
        return source.get(snake);
    }
}
