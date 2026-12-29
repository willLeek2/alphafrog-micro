package world.willfrog.agent.platform.capability;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 检查请求顶层和 {@code request.context} 里的研发调试字段，同时识别驼峰与下划线两种写法。
 */
public final class DebugParamInspector {

    private static final List<String> DEBUG_FIELDS = List.of(
            "stage_config_json",
            "stageConfigJson",
            "debugMode",
            "debug_mode",
            "captureLlmRequests",
            "capture_llm_requests",
            "plannerCandidateCount",
            "planner_candidate_count",
            "contextOverride",
            "context_override",
            "debugObservability",
            "debug_observability",
            "architectureOverride",
            "architecture_override",
            "architectureExperimentId",
            "architecture_experiment_id",
            "pinnedCandidateId",
            "pinned_candidate_id"
    );

    private static final List<String> CUSTOM_PROVIDER_FIELDS = List.of(
            "provider",
            "endpointName",
            "endpoint_name",
            "modelName",
            "model_name"
    );

    private DebugParamInspector() {
    }

    public static List<String> deniedFields(UserCapabilities capabilities, Map<String, Object> topLevel, Map<String, Object> context) {
        Set<String> denied = new LinkedHashSet<>();
        collectDebug(denied, capabilities, topLevel);
        collectDebug(denied, capabilities, context);
        if (capabilities == null || !capabilities.allowCustomProvider()) {
            collectPresent(denied, CUSTOM_PROVIDER_FIELDS, topLevel);
            collectPresent(denied, CUSTOM_PROVIDER_FIELDS, context);
        }
        denied.removeIf(field -> !isPresent(field, topLevel) && !isPresent(field, context));
        return new ArrayList<>(denied);
    }

    private static void collectDebug(Set<String> denied, UserCapabilities capabilities, Map<String, Object> source) {
        if (source == null || source.isEmpty()) {
            return;
        }
        if (isTruthy(source.get("debugMode")) || isTruthy(source.get("debug_mode"))) {
            if (capabilities == null || !capabilities.allowDebugMode()) {
                if (source.containsKey("debugMode")) {
                    denied.add("debugMode");
                }
                if (source.containsKey("debug_mode")) {
                    denied.add("debug_mode");
                }
            }
        }
        if (isTruthy(source.get("captureLlmRequests")) || isTruthy(source.get("capture_llm_requests"))) {
            if (capabilities == null || !capabilities.allowCaptureLlmRequests()) {
                if (source.containsKey("captureLlmRequests")) {
                    denied.add("captureLlmRequests");
                }
                if (source.containsKey("capture_llm_requests")) {
                    denied.add("capture_llm_requests");
                }
            }
        }
        if (hasText(source.get("stage_config_json")) || hasText(source.get("stageConfigJson"))) {
            if (capabilities == null || !capabilities.allowStageConfigOverride()) {
                if (source.containsKey("stage_config_json")) {
                    denied.add("stage_config_json");
                }
                if (source.containsKey("stageConfigJson")) {
                    denied.add("stageConfigJson");
                }
            }
        }
        if (positiveNumber(source.get("plannerCandidateCount")) || positiveNumber(source.get("planner_candidate_count"))) {
            if (capabilities == null || !capabilities.allowPlannerCandidateCount()) {
                if (source.containsKey("plannerCandidateCount")) {
                    denied.add("plannerCandidateCount");
                }
                if (source.containsKey("planner_candidate_count")) {
                    denied.add("planner_candidate_count");
                }
            }
        }
        if (source.get("contextOverride") != null || source.get("context_override") != null) {
            if (capabilities == null || !capabilities.allowContextOverride()) {
                if (source.containsKey("contextOverride")) {
                    denied.add("contextOverride");
                }
                if (source.containsKey("context_override")) {
                    denied.add("context_override");
                }
            }
        }
        if (source.get("debugObservability") != null || source.get("debug_observability") != null) {
            if (capabilities == null || !capabilities.allowDebugMode()) {
                if (source.containsKey("debugObservability")) {
                    denied.add("debugObservability");
                }
                if (source.containsKey("debug_observability")) {
                    denied.add("debug_observability");
                }
            }
        }
        // 管理员本地架构调试参数：六个字段名逐一判断，「出现」采用「键存在且值不为 null」——
        // 空字符串、空对象、false 都算出现，因此无调试权限的账号带空值也会被拒；不看真假值。
        for (String field : world.willfrog.agent.platform.form.FormDebugParams.ALL_FIELDS) {
            if (isPresent(field, source) && (capabilities == null || !capabilities.allowDebugMode())) {
                denied.add(field);
            }
        }
    }

    private static void collectPresent(Set<String> denied, Collection<String> fields, Map<String, Object> source) {
        if (source == null) {
            return;
        }
        for (String field : fields) {
            if (hasText(source.get(field))) {
                denied.add(field);
            }
        }
    }

    private static boolean isPresent(String field, Map<String, Object> source) {
        return source != null && source.containsKey(field) && source.get(field) != null;
    }

    private static boolean isTruthy(Object value) {
        if (value instanceof Boolean boolValue) {
            return boolValue;
        }
        if (value == null) {
            return false;
        }
        return Boolean.parseBoolean(String.valueOf(value));
    }

    private static boolean hasText(Object value) {
        return value != null && !String.valueOf(value).isBlank();
    }

    private static boolean positiveNumber(Object value) {
        if (value instanceof Number number) {
            return number.intValue() > 0;
        }
        if (value == null) {
            return false;
        }
        try {
            return Integer.parseInt(String.valueOf(value)) > 0;
        } catch (NumberFormatException ignored) {
            return false;
        }
    }
}
