package world.willfrog.agent.platform.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import world.willfrog.agent.platform.util.PromptFileLoader;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 单元测试从仓库批次清单读取正文。运行时程序包不加载这份清单。
 */
public final class PromptBatchBodies {
    static final String BATCH_RESOURCE = "prompt-import/stage2-batch.json";
    static final String DATASET_SPECS_IMPORT = "prompt-import/dataset_field_specs.json";

    private static final ObjectMapper JSON = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
    private static final Snapshot SNAPSHOT = loadSnapshot();

    private PromptBatchBodies() {
    }

    public static String loadResource(String classpathPath) {
        if (classpathPath == null || classpathPath.isBlank()) {
            return "";
        }
        String body = SNAPSHOT.byPath.get(classpathPath);
        if (body != null) {
            return body;
        }
        return PromptFileLoader.load(classpathPath);
    }

    static String body(String key) {
        String text = SNAPSHOT.byKey.get(key);
        if (text == null || text.isBlank()) {
            throw new PromptConfigurationException("authority_missing_or_blank", "批次清单没有 " + key);
        }
        return text;
    }

    static Map<String, String> members() {
        return SNAPSHOT.byKey;
    }

    private static Snapshot loadSnapshot() {
        String raw = PromptFileLoader.load(BATCH_RESOURCE);
        if (raw == null || raw.isBlank()) {
            throw new PromptConfigurationException("authority_missing_or_blank", "缺少批次清单 " + BATCH_RESOURCE);
        }
        try {
            JsonNode root = JSON.readTree(raw);
            Map<String, String> byKey = new LinkedHashMap<>();
            for (JsonNode item : root.path("items")) {
                String key = item.path("key").asText();
                String body = item.path("request").path("initialVersion").path("body").asText();
                if (!key.isBlank()) {
                    byKey.put(key, body);
                }
            }
            Map<String, String> byPath = new LinkedHashMap<>();
            PromptAuthority.textFieldResources().forEach((field, path) -> {
                if ("toolCapabilityCatalog".equals(field)) {
                    return;
                }
                String body = byKey.get(field);
                if (body != null) {
                    byPath.put(path, body);
                }
            });
            Map<String, String> capabilities = new LinkedHashMap<>();
            List<String> toolNames = new ArrayList<>();
            List<String> requirementLines = new ArrayList<>();
            byKey.forEach((key, body) -> {
                if (key.startsWith("tool.capability.")) {
                    capabilities.put(key.substring("tool.capability.".length()), body);
                } else if (key.startsWith("tool.description.")) {
                    String name = key.substring("tool.description.".length());
                    toolNames.add(name);
                    byPath.put(toolDescriptionPath(name), body);
                } else if (key.startsWith("pythonRefineRequirements.")) {
                    requirementLines.add(body);
                } else if (key.equals("tool.marketQueryHidden.description.searchStock")) {
                    byPath.put("prompts/tools/market-query-hidden/descriptions/searchStock.txt", body);
                } else if (key.equals("tool.marketQueryHidden.capability.searchStock")) {
                    byPath.put("prompts/tools/market-query-hidden/capabilities/searchStock.txt", body);
                }
            });
            byPath.put("prompts/tools/tool_capability_catalog.json", JSON.writeValueAsString(capabilities) + "\n");
            byPath.put("prompts/tools/tool_description_index.json", JSON.writeValueAsString(toolNames) + "\n");
            byPath.put("prompts/python/python_refine_requirements.txt", String.join("\n", requirementLines) + "\n");
            String specs = PromptFileLoader.load(DATASET_SPECS_IMPORT);
            byPath.put("prompts/python/dataset_field_specs.json", specs);
            byPath.put(DATASET_SPECS_IMPORT, specs);
            return new Snapshot(Map.copyOf(byKey), Map.copyOf(byPath));
        } catch (PromptConfigurationException e) {
            throw e;
        } catch (Exception e) {
            throw new PromptConfigurationException(
                    "authority_parse_failed", "批次清单无法解析: " + e.getMessage());
        }
    }

    private static String toolDescriptionPath(String name) {
        if ("executePython".equals(name)) {
            return "prompts/python/execute_python_tool_description.txt";
        }
        return "prompts/tools/descriptions/" + name + ".txt";
    }

    private record Snapshot(Map<String, String> byKey, Map<String, String> byPath) {
    }
}
