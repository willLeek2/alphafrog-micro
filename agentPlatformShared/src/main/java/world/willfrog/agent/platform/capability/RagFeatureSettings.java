package world.willfrog.agent.platform.capability;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import world.willfrog.alphafrogmicro.common.config.nacos.NacosMemoryConfigs;
import world.willfrog.alphafrogmicro.common.pojo.user.User;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 知识库开放开关与白名单的实时读取入口。
 *
 * <p>每次调用都重新从配置中心内存快照读取，配置推送后无需重启服务。
 * 读取顺序为：{@code agent-llm.json} 内存快照 → {@code search-llm.json} 内存快照
 * → Spring 环境属性 → 代码默认值（总开关默认关闭，白名单默认为空）。</p>
 */
@Slf4j
@Component
public class RagFeatureSettings {

    public static final String DATA_ID_AGENT_LLM = "agent-llm.json";
    public static final String DATA_ID_SEARCH_LLM = "search-llm.json";

    public static final String KEY_FEATURE_ENABLED = "alphafrog.rag.feature-enabled";
    public static final String KEY_ALLOWLIST = "alphafrog.rag.allowlist-user-ids";
    public static final String LEGACY_KEY_WHITELIST = "alphafrog.rag.whitelist-user-ids";
    public static final String KEY_ALLOWED_WEB_SEARCH_PROVIDERS = "agent.channels.web-search.allowed-providers";

    public static final List<String> DEFAULT_WEB_SEARCH_PROVIDERS = List.of("external_info");

    private final ObjectMapper objectMapper;
    private final Environment environment;
    private final NacosMemoryConfigs nacosMemoryConfigs;
    private final Boolean fixedFeatureEnabled;
    private final String fixedAllowlistRaw;
    private final String fixedAllowedProvidersRaw;
    private final ConcurrentHashMap<String, CachedTree> treeCache = new ConcurrentHashMap<>();

    @Autowired
    public RagFeatureSettings(ObjectMapper objectMapper, Environment environment, NacosMemoryConfigs nacosMemoryConfigs) {
        this.objectMapper = objectMapper == null ? new ObjectMapper() : objectMapper;
        this.environment = environment;
        this.nacosMemoryConfigs = nacosMemoryConfigs;
        this.fixedFeatureEnabled = null;
        this.fixedAllowlistRaw = null;
        this.fixedAllowedProvidersRaw = null;
    }

    private RagFeatureSettings(boolean featureEnabled, String allowlistRaw, String allowedProvidersRaw) {
        this.objectMapper = new ObjectMapper();
        this.environment = null;
        this.nacosMemoryConfigs = null;
        this.fixedFeatureEnabled = featureEnabled;
        this.fixedAllowlistRaw = allowlistRaw;
        this.fixedAllowedProvidersRaw = allowedProvidersRaw;
    }

    /** 供测试或显式固定值场景使用，不读取配置中心。 */
    public static RagFeatureSettings fixed(boolean featureEnabled, String allowlistRaw) {
        return new RagFeatureSettings(featureEnabled, allowlistRaw, null);
    }

    /** 供测试使用，可同时固定搜索渠道允许列表。 */
    public static RagFeatureSettings fixed(boolean featureEnabled, String allowlistRaw, String allowedProvidersRaw) {
        return new RagFeatureSettings(featureEnabled, allowlistRaw, allowedProvidersRaw);
    }

    /** 当前知识库总开关是否为开启状态。 */
    public boolean isFeatureEnabled() {
        if (fixedFeatureEnabled != null) {
            return fixedFeatureEnabled;
        }
        JsonNode node = findMemoryValue(KEY_FEATURE_ENABLED, "featureEnabled", "feature_enabled");
        Boolean parsed = parseBoolean(node);
        if (parsed != null) {
            return parsed;
        }
        if (environment != null) {
            String env = environment.getProperty(KEY_FEATURE_ENABLED);
            Boolean envParsed = parseBoolean(env);
            if (envParsed != null) {
                return envParsed;
            }
        }
        return false;
    }

    /** 当前知识库白名单账号编号集合（支持 JSON 数组或逗号分隔字符串）。 */
    public Set<String> allowlistUserIds() {
        if (fixedAllowlistRaw != null) {
            return parseStringSet(fixedAllowlistRaw);
        }
        JsonNode node = findMemoryValue(KEY_ALLOWLIST, "allowlistUserIds", "allowlist_user_ids");
        if (node != null) {
            // 配置中心显式写入空数组/空文本时按空白名单生效，不再回落到旧键或环境变量
            return parseStringSetNode(node);
        }
        // 兼容旧配置键 whitelist-user-ids
        JsonNode legacyNode = findMemoryValue(LEGACY_KEY_WHITELIST, "whitelistUserIds", "whitelist_user_ids");
        if (legacyNode != null) {
            return parseStringSetNode(legacyNode);
        }
        if (environment != null) {
            String raw = environment.getProperty(KEY_ALLOWLIST);
            if (raw != null) {
                return parseStringSet(raw);
            }
            String legacyRaw = environment.getProperty(LEGACY_KEY_WHITELIST);
            if (legacyRaw != null) {
                return parseStringSet(legacyRaw);
            }
        }
        return Set.of();
    }

    /** 判断某个账号当前是否开放知识库（总开关为 true 或账号在白名单中）。 */
    public boolean isRagOpenFor(Long userId) {
        if (isFeatureEnabled()) {
            return true;
        }
        if (userId == null) {
            return false;
        }
        return allowlistUserIds().contains(String.valueOf(userId));
    }

    public boolean isRagOpenFor(User user) {
        return user != null && isRagOpenFor(user.getUserId());
    }

    /** 允许使用的联网搜索渠道清单，默认只允许 external_info。 */
    public List<String> allowedWebSearchProviders() {
        if (fixedAllowedProvidersRaw != null) {
            return List.copyOf(new ArrayList<>(parseStringSet(fixedAllowedProvidersRaw)));
        }
        JsonNode node = findMemoryValue(KEY_ALLOWED_WEB_SEARCH_PROVIDERS, "allowedProviders", "allowed_providers");
        if (node != null) {
            // 配置中心显式写入空数组/空文本时表示不允许任何搜索渠道，不再回落到环境变量或默认值
            return List.copyOf(parseStringListNode(node));
        }
        if (environment != null) {
            String raw = environment.getProperty(KEY_ALLOWED_WEB_SEARCH_PROVIDERS);
            if (raw != null) {
                return List.copyOf(parseStringSet(raw));
            }
        }
        return DEFAULT_WEB_SEARCH_PROVIDERS;
    }

    private JsonNode findMemoryValue(String dottedKey, String camelLeaf, String snakeLeaf) {
        if (nacosMemoryConfigs == null) {
            return null;
        }
        for (String dataId : List.of(DATA_ID_AGENT_LLM, DATA_ID_SEARCH_LLM)) {
            JsonNode root = memoryTree(dataId);
            if (root == null) {
                continue;
            }
            JsonNode value = lookupValue(root, dottedKey, camelLeaf, snakeLeaf);
            if (value != null && !value.isNull()) {
                return value;
            }
        }
        return null;
    }

    /**
     * 支持两种写法：点号路径嵌套对象（配置中心按 PATH=VALUE 写入的形式），
     * 以及顶层直接用完整点号字符串作为键的写法。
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
            nested = findField(nested, segment);
        }
        if (nested != null && !nested.isNull()) {
            return nested;
        }
        JsonNode flat = root.get(dottedKey);
        if (flat != null && !flat.isNull()) {
            return flat;
        }
        JsonNode flatNormalized = findField(root, dottedKey);
        if (flatNormalized != null && !flatNormalized.isNull()) {
            return flatNormalized;
        }
        JsonNode parent = root;
        for (int i = 0; i < segments.length - 1; i++) {
            if (parent == null || !parent.isObject()) {
                parent = null;
                break;
            }
            parent = findField(parent, segments[i]);
        }
        if (parent != null && parent.isObject()) {
            JsonNode camel = findField(parent, camelLeaf);
            if (camel != null && !camel.isNull()) {
                return camel;
            }
            JsonNode snake = findField(parent, snakeLeaf);
            if (snake != null && !snake.isNull()) {
                return snake;
            }
        }
        JsonNode rootCamel = findField(root, camelLeaf);
        if (rootCamel != null && !rootCamel.isNull()) {
            return rootCamel;
        }
        return findField(root, snakeLeaf);
    }

    /**
     * 按键名取直接子节点；找不到精确键名时按去掉连字符/下划线并忽略大小写后的名字匹配，
     * 以兼容 web-search / webSearch / web_search 这类配置写法差异。
     */
    private static JsonNode findField(JsonNode object, String key) {
        if (object == null || key == null || !object.isObject()) {
            return null;
        }
        JsonNode exact = object.get(key);
        if (exact != null) {
            return exact;
        }
        String normalizedKey = normalizeFieldName(key);
        var fields = object.fields();
        while (fields.hasNext()) {
            var entry = fields.next();
            if (normalizeFieldName(entry.getKey()).equals(normalizedKey)) {
                return entry.getValue();
            }
        }
        return null;
    }

    private static String normalizeFieldName(String value) {
        return value == null ? "" : value.replace("-", "").replace("_", "").toLowerCase(Locale.ROOT);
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
            log.warn("读取配置中心内存快照失败: dataId={}, error={}", dataId, e.getMessage());
            return null;
        }
    }

    private Boolean parseBoolean(JsonNode node) {
        if (node == null || node.isNull()) {
            return null;
        }
        if (node.isBoolean()) {
            return node.asBoolean();
        }
        if (node.isTextual()) {
            return parseBoolean(node.asText());
        }
        return null;
    }

    private static Boolean parseBoolean(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String value = raw.trim().toLowerCase(Locale.ROOT);
        if ("true".equals(value)) {
            return true;
        }
        if ("false".equals(value)) {
            return false;
        }
        return null;
    }

    private Set<String> parseStringSetNode(JsonNode node) {
        List<String> list = parseStringListNode(node);
        Set<String> values = new LinkedHashSet<>(list);
        return values;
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
            return new ArrayList<>(parseStringSet(node.asText()));
        }
        return List.of();
    }

    private Set<String> parseStringSet(String raw) {
        Set<String> values = new LinkedHashSet<>();
        if (raw == null || raw.isBlank()) {
            return values;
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
                    return values;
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
        return values;
    }

    private record CachedTree(byte[] raw, JsonNode tree) {
    }
}
