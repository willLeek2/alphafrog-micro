package world.willfrog.agent.platform.config;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.stereotype.Component;
import world.willfrog.agent.platform.service.AgentLlmLocalConfigLoader;

import java.util.List;
import java.util.Optional;

/**
 * 模型调用成本明细的热读配置入口。
 *
 * <p>保留天数与清理停用开关放在 {@code agent-llm.json} 的 {@code agent.llmCallCost} 段，
 * 复用现有 {@link AgentLlmLocalConfigLoader} 的原子热快照。每次调用都重新读取 {@code current()}，
 * Nacos 推送后下一次写入或清理就按新值执行。</p>
 *
 * <p>段名同时识别三种写法，优先级为 {@code llmCallCost}（规范键）&gt; {@code llm-call-cost}
 * &gt; {@code llm_call_cost}，使用第一个非空值。缺省或负数回退 365；0 允许，供测试用短期限。
 * 读取失败不向外抛异常。</p>
 */
@Component
public class AgentLlmCallCostSettings {

    /** 成本明细保留天数默认值（天）。 */
    public static final int DEFAULT_RETENTION_DAYS = 365;
    /** 到期清理默认开启。 */
    public static final boolean DEFAULT_CLEANUP_ENABLED = true;

    /** 段名优先级：规范驼峰，然后短横线，然后下划线。 */
    static final List<String> SECTION_KEYS = List.of("llmCallCost", "llm-call-cost", "llm_call_cost");

    private final AgentLlmLocalConfigLoader localConfigLoader;

    public AgentLlmCallCostSettings(AgentLlmLocalConfigLoader localConfigLoader) {
        this.localConfigLoader = localConfigLoader;
    }

    /** 一次原子读取当前热快照里的保留天数与清理开关。 */
    public Snapshot snapshot() {
        AgentLlmProperties.LlmCallCost section = currentSection();
        Integer retention = section == null ? null : section.getRetentionDays();
        AgentLlmProperties.Cleanup cleanup = section == null ? null : section.getCleanup();
        Boolean cleanupEnabled = cleanup == null ? null : cleanup.getEnabled();
        return new Snapshot(
                nonNegativeOrDefault(retention, DEFAULT_RETENTION_DAYS),
                cleanupEnabled != null ? cleanupEnabled : DEFAULT_CLEANUP_ENABLED);
    }

    /** 当前保留天数（天）；允许 0，负数回退默认值。 */
    public int retentionDays() {
        return snapshot().retentionDays();
    }

    /** 到期清理是否开启；默认 true，停用后到期行不归档删除。 */
    public boolean cleanupEnabled() {
        return snapshot().cleanupEnabled();
    }

    /**
     * 从 {@code agent} 对象节点按优先级选取成本配置段。
     *
     * <p>供单测直接喂原始 JSON，也供热快照绑定后的类型对象回退不到三种键时核对优先级。</p>
     */
    static JsonNode selectLlmCallCostSection(JsonNode agentNode) {
        if (agentNode == null || agentNode.isMissingNode() || !agentNode.isObject()) {
            return null;
        }
        for (String key : SECTION_KEYS) {
            JsonNode section = agentNode.get(key);
            if (section != null && !section.isNull() && !section.isMissingNode()) {
                return section;
            }
        }
        return null;
    }

    /**
     * 从原始 {@code agent} JSON 节点构造快照，优先使用规范键。
     * Jackson 把三种键都绑到同一字段时，本方法仍按节点出现的键名优先级取值。
     */
    Snapshot snapshotFromAgentNode(JsonNode agentNode) {
        JsonNode section = selectLlmCallCostSection(agentNode);
        Integer retention = intOrNull(section, "retentionDays", "retention-days", "retention_days");
        Boolean cleanupEnabled = boolOrNull(section == null ? null : section.get("cleanup"), "enabled");
        return new Snapshot(
                nonNegativeOrDefault(retention, DEFAULT_RETENTION_DAYS),
                cleanupEnabled != null ? cleanupEnabled : DEFAULT_CLEANUP_ENABLED);
    }

    private AgentLlmProperties.LlmCallCost currentSection() {
        if (localConfigLoader == null) {
            return null;
        }
        try {
            Optional<AgentLlmProperties> current = localConfigLoader.current();
            if (current == null || current.isEmpty()) {
                return null;
            }
            AgentLlmProperties properties = current.get();
            if (properties == null || properties.getAgent() == null) {
                return null;
            }
            return properties.getAgent().getLlmCallCost();
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    static int nonNegativeOrDefault(Integer value, int defaultValue) {
        return value == null || value < 0 ? defaultValue : value;
    }

    private static Integer intOrNull(JsonNode section, String... keys) {
        if (section == null || !section.isObject()) {
            return null;
        }
        for (String key : keys) {
            JsonNode node = section.get(key);
            if (node != null && node.isNumber()) {
                return node.intValue();
            }
            if (node != null && node.isTextual()) {
                try {
                    return Integer.parseInt(node.asText().trim());
                } catch (NumberFormatException ignored) {
                    return null;
                }
            }
        }
        return null;
    }

    private static Boolean boolOrNull(JsonNode cleanupNode, String key) {
        if (cleanupNode == null || !cleanupNode.isObject()) {
            return null;
        }
        JsonNode node = cleanupNode.get(key);
        if (node == null || node.isNull() || node.isMissingNode()) {
            return null;
        }
        if (node.isBoolean()) {
            return node.booleanValue();
        }
        if (node.isTextual()) {
            return Boolean.parseBoolean(node.asText());
        }
        return null;
    }

    /**
     * 一次热快照下的热读值集合。
     *
     * @param retentionDays  保留天数
     * @param cleanupEnabled 到期清理开关
     */
    public record Snapshot(int retentionDays, boolean cleanupEnabled) {
    }
}
