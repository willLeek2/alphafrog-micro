package world.willfrog.agent.platform.capability;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 单账号 {@code permission_overrides_json}。只填写与角色默认值不同的条目，优先级最高。
 */
public record PermissionOverrides(
        ObservabilityTier observabilityTier,
        Map<String, Integer> toolCallBudgets,
        List<String> deniedTools,
        List<String> allowedModelTiers,
        Boolean allowStageConfigOverride,
        Boolean allowDebugMode,
        Boolean allowCaptureLlmRequests,
        Boolean allowPlannerCandidateCount,
        Boolean allowContextOverride,
        Boolean allowCustomProvider,
        Boolean allowAdminDiagnostics,
        List<String> allowedSearchSources,
        List<String> allowedRetrievalSources
) {

    public PermissionOverrides(
            ObservabilityTier observabilityTier,
            Map<String, Integer> toolCallBudgets,
            List<String> deniedTools,
            List<String> allowedModelTiers,
            Boolean allowStageConfigOverride,
            Boolean allowDebugMode,
            Boolean allowCaptureLlmRequests,
            Boolean allowPlannerCandidateCount,
            Boolean allowContextOverride,
            Boolean allowCustomProvider,
            Boolean allowAdminDiagnostics
    ) {
        this(observabilityTier, toolCallBudgets, deniedTools, allowedModelTiers,
                allowStageConfigOverride, allowDebugMode, allowCaptureLlmRequests,
                allowPlannerCandidateCount, allowContextOverride, allowCustomProvider,
                allowAdminDiagnostics, null, null);
    }

    public static PermissionOverrides empty() {
        return new PermissionOverrides(null, Map.of(), List.of(), List.of(),
                null, null, null, null, null, null, null, null, null);
    }

    public static PermissionOverrides parse(String rawJson, ObjectMapper objectMapper) {
        if (rawJson == null || rawJson.isBlank() || "{}".equals(rawJson.strip())) {
            return empty();
        }
        try {
            JsonNode root = objectMapper.readTree(rawJson);
            if (root == null || !root.isObject()) {
                return empty();
            }
            ObservabilityTier tier = root.hasNonNull("observabilityTier")
                    ? ObservabilityTier.fromWire(root.get("observabilityTier").asText())
                    : null;
            Map<String, Integer> budgets = readIntMap(root.get("toolCallBudgets"));
            List<String> denied = readStringList(root.get("deniedTools"));
            List<String> modelTiers = readStringList(root.get("allowedModelTiers"));
            return new PermissionOverrides(
                    tier,
                    budgets,
                    denied,
                    modelTiers,
                    readBoolean(root, "allowStageConfigOverride"),
                    readBoolean(root, "allowDebugMode"),
                    readBoolean(root, "allowCaptureLlmRequests"),
                    readBoolean(root, "allowPlannerCandidateCount"),
                    readBoolean(root, "allowContextOverride"),
                    readBoolean(root, "allowCustomProvider"),
                    readBoolean(root, "allowAdminDiagnostics"),
                    readOptionalStringList(root.get("allowedSearchSources")),
                    readOptionalStringList(root.get("allowedRetrievalSources"))
            );
        } catch (Exception ignored) {
            return empty();
        }
    }

    /** 未填写该字段时返回 null（表示沿用角色模板），显式空数组返回空列表（表示不允许任何来源）。 */
    private static List<String> readOptionalStringList(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        return readStringList(node);
    }

    private static Boolean readBoolean(JsonNode root, String field) {
        if (root == null || !root.has(field) || root.get(field).isNull()) {
            return null;
        }
        return root.get(field).asBoolean();
    }

    private static Map<String, Integer> readIntMap(JsonNode node) {
        Map<String, Integer> values = new LinkedHashMap<>();
        if (node == null || !node.isObject()) {
            return values;
        }
        Iterator<String> names = node.fieldNames();
        while (names.hasNext()) {
            String name = names.next();
            JsonNode value = node.get(name);
            if (value != null && value.isNumber()) {
                values.put(name, Math.max(0, value.asInt()));
            }
        }
        return values;
    }

    private static List<String> readStringList(JsonNode node) {
        List<String> values = new ArrayList<>();
        if (node == null || !node.isArray()) {
            return values;
        }
        for (JsonNode item : node) {
            if (item != null && item.isTextual() && !item.asText().isBlank()) {
                values.add(item.asText());
            }
        }
        return values;
    }
}
