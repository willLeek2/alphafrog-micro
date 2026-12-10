package world.willfrog.agent.platform.prompt;

import com.fasterxml.jackson.databind.JsonNode;
import java.util.LinkedHashMap;
import java.util.Map;
import world.willfrog.alphafrogmicro.common.racing.prompt.PromptVersionSource;
import world.willfrog.alphafrogmicro.common.service.config.PromptHotPushValidator;

/** 一次运行创建时写入根记录的覆盖正文副本。 */
public final class FrozenPromptOverlay {
    public static final String EXT_KEY = "prompt_overlay_freeze";
    public static final String SELECTION_KEY = "agent.prompt_overlay";

    private final int overlayRevision;
    private final String valueSourceJson;
    private final String environment;
    private final String scopeInstanceId;
    private final Map<String, String> prompts;

    public FrozenPromptOverlay(int overlayRevision, String valueSourceJson, String environment,
                               String scopeInstanceId, Map<String, String> prompts) {
        this.overlayRevision = overlayRevision;
        this.valueSourceJson = valueSourceJson == null ? "" : valueSourceJson;
        this.environment = environment == null ? "" : environment;
        this.scopeInstanceId = scopeInstanceId == null ? "" : scopeInstanceId;
        this.prompts = Map.copyOf(prompts == null ? Map.of() : prompts);
    }

    public static FrozenPromptOverlay empty(String environment, String scopeInstanceId) {
        return new FrozenPromptOverlay(0, "", environment, scopeInstanceId, Map.of());
    }

    public static FrozenPromptOverlay capture(int overlayRevision, String overlayJson,
                                              String environment, String scopeInstanceId,
                                              Map<String, String> prompts) {
        Map<String, String> fields = prompts == null ? Map.of() : prompts;
        if (fields.isEmpty()) {
            return empty(environment, scopeInstanceId);
        }
        String digest = PromptHotPushValidator.shared().canonicalDigest(overlayJson);
        return new FrozenPromptOverlay(overlayRevision, digest, environment, scopeInstanceId, fields);
    }

    public static FrozenPromptOverlay fromExt(JsonNode node) {
        if (node == null || node.isNull() || !node.isObject()) {
            return null;
        }
        int revision = node.path("overlayRevision").asInt(0);
        String digest = text(node, "valueSourceJson");
        String environment = text(node, "environment");
        String scopeInstanceId = text(node, "scopeInstanceId");
        JsonNode promptsNode = node.get("prompts");
        Map<String, String> fields = new LinkedHashMap<>();
        if (promptsNode != null && promptsNode.isObject()) {
            promptsNode.fields().forEachRemaining(entry -> {
                if (entry.getValue() != null && entry.getValue().isTextual()) {
                    fields.put(entry.getKey(), entry.getValue().asText());
                }
            });
        }
        return new FrozenPromptOverlay(revision, digest, environment, scopeInstanceId, fields);
    }

    public Map<String, Object> toExtMap() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("overlayRevision", overlayRevision);
        out.put("valueSourceJson", valueSourceJson);
        out.put("environment", environment);
        out.put("scopeInstanceId", scopeInstanceId);
        out.put("prompts", new LinkedHashMap<>(prompts));
        return out;
    }

    public boolean isEmpty() {
        return prompts.isEmpty();
    }

    public String text(String fragment) {
        return prompts.get(fragment);
    }

    public PromptVersionSource source(String fragment, String purpose) {
        // racing 把 PromptVersionSource.valueSourceJson 解析成 ValueSource 协议对象。
        // 覆盖层摘要留在根记录 ext.prompt_overlay_freeze.valueSourceJson。
        return new PromptVersionSource(
                environment,
                scopeInstanceId,
                "agent-prompt-overlay:" + fragment,
                overlayRevision,
                purpose,
                null,
                null,
                null,
                SELECTION_KEY,
                null,
                fragment,
                null);
    }

    public int overlayRevision() {
        return overlayRevision;
    }

    public String valueSourceJson() {
        return valueSourceJson;
    }

    public String environment() {
        return environment;
    }

    public String scopeInstanceId() {
        return scopeInstanceId;
    }

    public Map<String, String> prompts() {
        return prompts;
    }

    private static String text(JsonNode node, String field) {
        JsonNode value = node.get(field);
        return value == null || !value.isTextual() ? "" : value.asText();
    }
}
