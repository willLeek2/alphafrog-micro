package world.willfrog.externalinfo.config;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import world.willfrog.alphafrogmicro.common.config.nacos.NacosMemoryConfigs;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 网页搜索渠道允许清单的实时读取入口。
 *
 * <p>每次调用都重新读取配置中心内存快照，配置推送后无需重启服务。
 * 读取顺序为：{@code agent-llm.json} 内存快照 → {@code search-llm.json} 内存快照
 * → Spring 环境属性 → 代码默认值（只允许 external_info）。</p>
 */
@Slf4j
@Component
public class WebSearchChannelSettings {

    public static final String DATA_ID_AGENT_LLM = "agent-llm.json";
    public static final String DATA_ID_SEARCH_LLM = "search-llm.json";
    public static final String KEY_ALLOWED_WEB_SEARCH_PROVIDERS = "agent.channels.web-search.allowed-providers";
    public static final List<String> DEFAULT_ALLOWED_PROVIDERS = List.of("external_info");

    private final ObjectMapper objectMapper;
    private final Environment environment;
    private final NacosMemoryConfigs nacosMemoryConfigs;
    private final ConcurrentHashMap<String, CachedTree> treeCache = new ConcurrentHashMap<>();

    @Autowired
    public WebSearchChannelSettings(ObjectMapper objectMapper, Environment environment,
                                    ObjectProvider<NacosMemoryConfigs> nacosMemoryConfigsProvider) {
        this(objectMapper, environment,
                nacosMemoryConfigsProvider == null ? null : nacosMemoryConfigsProvider.getIfAvailable());
    }

    /** 供测试直接传入内存配置快照使用。 */
    public WebSearchChannelSettings(ObjectMapper objectMapper, Environment environment,
                                    NacosMemoryConfigs nacosMemoryConfigs) {
        this.objectMapper = objectMapper == null ? new ObjectMapper() : objectMapper;
        this.environment = environment;
        this.nacosMemoryConfigs = nacosMemoryConfigs;
    }

    /** 当前允许使用的网页搜索渠道清单，支持 JSON 数组或逗号分隔字符串。 */
    public List<String> allowedProviders() {
        List<String> memoryValues = readFromMemory();
        if (memoryValues != null) {
            return memoryValues;
        }
        if (environment != null) {
            String raw = environment.getProperty(KEY_ALLOWED_WEB_SEARCH_PROVIDERS);
            if (raw != null) {
                return List.copyOf(parseStringList(raw));
            }
        }
        return DEFAULT_ALLOWED_PROVIDERS;
    }

    /** 判断指定搜索渠道标识是否在允许清单中。 */
    public boolean isProviderAllowed(String providerId) {
        if (providerId == null || providerId.isBlank()) {
            return false;
        }
        String normalized = providerId.trim();
        for (String provider : allowedProviders()) {
            if (normalized.equals(provider)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 从两份配置中心快照里找允许清单。返回 null 表示两份快照都没有显式配置该键。
     * 显式配置为空数组时返回空列表，表示当前不允许任何网页搜索渠道。
     */
    private List<String> readFromMemory() {
        if (nacosMemoryConfigs == null) {
            return null;
        }
        for (String dataId : List.of(DATA_ID_AGENT_LLM, DATA_ID_SEARCH_LLM)) {
            JsonNode root = memoryTree(dataId);
            if (root == null) {
                continue;
            }
            JsonNode value = lookupValue(root, KEY_ALLOWED_WEB_SEARCH_PROVIDERS,
                    "allowedProviders", "allowed_providers");
            if (value == null || value.isNull()) {
                continue;
            }
            // 键存在即视为显式配置：空数组、空字符串或 "[]" 都立即生效为空清单，不再回落其他数据源。
            return List.copyOf(parseStringListNode(value));
        }
        return null;
    }

    /**
     * 支持两种写法：点号路径嵌套对象，以及顶层直接用完整点号字符串作为键。
     * 同时兼容父路径段和叶子键的 kebab-case / snake_case / camelCase / 大小写写法。
     */
    private static JsonNode lookupValue(JsonNode root, String dottedKey, String camelLeaf, String snakeLeaf) {
        if (root == null || !root.isObject()) {
            return null;
        }
        String[] segments = dottedKey.split("\\.");
        JsonNode nested = root;
        for (String segment : segments) {
            if (nested == null || !nested.isObject()) {
                nested = null;
                break;
            }
            nested = findChild(nested, segment);
        }
        if (nested != null && !nested.isNull()) {
            return nested;
        }
        JsonNode flat = findChild(root, dottedKey);
        if (flat != null && !flat.isNull()) {
            return flat;
        }
        JsonNode parent = root;
        for (int i = 0; i < segments.length - 1; i++) {
            if (parent == null || !parent.isObject()) {
                parent = null;
                break;
            }
            parent = findChild(parent, segments[i]);
        }
        if (parent != null && parent.isObject()) {
            JsonNode camel = findChild(parent, camelLeaf);
            if (camel != null && !camel.isNull()) {
                return camel;
            }
            JsonNode snake = findChild(parent, snakeLeaf);
            if (snake != null && !snake.isNull()) {
                return snake;
            }
            JsonNode leaf = findChild(parent, segments[segments.length - 1]);
            if (leaf != null && !leaf.isNull()) {
                return leaf;
            }
        }
        JsonNode rootCamel = findChild(root, camelLeaf);
        if (rootCamel != null && !rootCamel.isNull()) {
            return rootCamel;
        }
        JsonNode rootSnake = findChild(root, snakeLeaf);
        if (rootSnake != null && !rootSnake.isNull()) {
            return rootSnake;
        }
        JsonNode rootLeaf = findChild(root, segments[segments.length - 1]);
        if (rootLeaf != null && !rootLeaf.isNull()) {
            return rootLeaf;
        }
        return null;
    }

    /**
     * 在对象节点下按名字查找字段：先精确匹配，再兼容 camelCase / snake_case /
     * kebab-case 以及忽略分隔符和大小写的写法。
     */
    private static JsonNode findChild(JsonNode object, String name) {
        if (object == null || !object.isObject() || name == null) {
            return null;
        }
        JsonNode direct = object.get(name);
        if (direct != null) {
            return direct;
        }
        JsonNode camel = object.get(toCamelCase(name));
        if (camel != null) {
            return camel;
        }
        JsonNode snake = object.get(name.replace('-', '_'));
        if (snake != null) {
            return snake;
        }
        String normalizedTarget = normalizeSegment(name);
        if (normalizedTarget.isEmpty()) {
            return null;
        }
        var fields = object.fields();
        while (fields.hasNext()) {
            var entry = fields.next();
            if (normalizedTarget.equals(normalizeSegment(entry.getKey()))) {
                return entry.getValue();
            }
        }
        return null;
    }

    private static String normalizeSegment(String segment) {
        if (segment == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder(segment.length());
        for (int i = 0; i < segment.length(); i++) {
            char ch = segment.charAt(i);
            if (ch == '-' || ch == '_') {
                continue;
            }
            sb.append(Character.toLowerCase(ch));
        }
        return sb.toString();
    }

    /** 把 kebab-case / snake_case 路径片段转成 camelCase，便于兼容不同配置写法。 */
    private static String toCamelCase(String segment) {
        if (segment == null || segment.isEmpty()) {
            return segment;
        }
        if (segment.indexOf('-') < 0 && segment.indexOf('_') < 0) {
            return segment;
        }
        StringBuilder sb = new StringBuilder();
        boolean upperNext = false;
        for (int i = 0; i < segment.length(); i++) {
            char ch = segment.charAt(i);
            if (ch == '-' || ch == '_') {
                upperNext = true;
                continue;
            }
            if (upperNext) {
                sb.append(Character.toUpperCase(ch));
                upperNext = false;
            } else {
                sb.append(ch);
            }
        }
        return sb.toString();
    }

    private JsonNode memoryTree(String dataId) {
        try {
            var payload = nacosMemoryConfigs.get(dataId);
            if (payload.isEmpty()) {
                treeCache.remove(dataId);
                return null;
            }
            byte[] raw = payload.get();
            CachedTree cached = treeCache.get(dataId);
            if (cached != null && Arrays.equals(cached.raw(), raw)) {
                return cached.tree();
            }
            JsonNode tree = objectMapper.readTree(raw);
            treeCache.put(dataId, new CachedTree(raw, tree));
            return tree;
        } catch (Exception e) {
            log.warn("读取网页搜索渠道配置快照失败: dataId={}, error={}", dataId, e.getMessage());
            return null;
        }
    }

    private List<String> parseStringListNode(JsonNode node) {
        if (node == null || node.isNull()) {
            return List.of();
        }
        if (node.isArray()) {
            List<String> values = new ArrayList<>();
            for (JsonNode item : node) {
                if (item != null && !item.isNull()) {
                    String text = item.asText("").trim();
                    if (!text.isEmpty()) {
                        values.add(text);
                    }
                }
            }
            return values;
        }
        if (node.isTextual() || node.isNumber()) {
            return new ArrayList<>(parseStringList(node.asText()));
        }
        return List.of();
    }

    private List<String> parseStringList(String raw) {
        Set<String> values = new LinkedHashSet<>();
        if (raw == null || raw.isBlank()) {
            return new ArrayList<>(values);
        }
        String trimmed = raw.trim();
        if (trimmed.startsWith("[")) {
            try {
                JsonNode array = objectMapper.readTree(trimmed);
                if (array != null && array.isArray()) {
                    for (JsonNode item : array) {
                        if (item != null && !item.isNull()) {
                            String text = item.asText("").trim();
                            if (!text.isEmpty()) {
                                values.add(text);
                            }
                        }
                    }
                    return new ArrayList<>(values);
                }
            } catch (Exception ignored) {
                // 解析失败时按逗号分隔兜底
            }
        }
        for (String part : trimmed.split(",")) {
            String value = part.trim();
            if (value.startsWith("[")) {
                value = value.substring(1);
            }
            if (value.endsWith("]")) {
                value = value.substring(0, value.length() - 1);
            }
            value = value.replace("\"", "").replace("'", "").trim();
            if (!value.isEmpty()) {
                values.add(value);
            }
        }
        return new ArrayList<>(values);
    }

    private record CachedTree(byte[] raw, JsonNode tree) {
    }
}
