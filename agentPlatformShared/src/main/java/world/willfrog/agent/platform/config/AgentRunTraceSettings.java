package world.willfrog.agent.platform.config;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import world.willfrog.agent.platform.service.AgentLlmLocalConfigLoader;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;

/**
 * 运行轨迹长期留存的热读配置入口。
 *
 * <p>只负责读取本批缩小范围后的热读项：保留天数、模型输出截断开关与字数、原始请求响应上限、
 * 工具输出上限，以及清理任务停用开关。这些值都放在 {@code agent-llm.json} 的
 * {@code agent.runTrace} 段，复用现有 {@link AgentLlmLocalConfigLoader} 的原子热快照；
 * 每次调用都重新读取 {@code current()}，所以 Nacos 推送后下一次写入或清理就按新值执行，
 * 不需要重启，也不回改已经写入的记录。</p>
 *
 * <p>缺省或取值不合法时回退到方案 3.2 的默认值；不修改任何现有配置读取点，现有缓存与预览路径
 * 仍按各自启动时配置执行。读取失败不向外抛异常，避免一次成功模型调用或一次清理被配置问题翻转。</p>
 */
@Component
public class AgentRunTraceSettings {

    /** 运行轨迹保留天数默认值（天）。 */
    public static final int DEFAULT_RETENTION_DAYS = 180;
    /** 模型输出正文默认不截断。 */
    public static final boolean DEFAULT_MODEL_OUTPUT_TRUNCATE_ENABLED = false;
    /** 模型输出截断字数默认 0（仅开关打开且大于 0 时生效）。 */
    public static final int DEFAULT_MODEL_OUTPUT_MAX_CHARS = 0;
    /** 原始请求响应字数上限默认值，与现有缓存路径默认值保持一致。 */
    public static final int DEFAULT_RAW_HTTP_MAX_CHARS = 1_572_864;
    /** 工具输出字数上限默认值，与现有工具轨迹上限保持一致。 */
    public static final int DEFAULT_TOOL_OUTPUT_MAX_CHARS = 100_000;
    /** 到期清理默认开启。 */
    public static final boolean DEFAULT_CLEANUP_ENABLED = true;

    private final AgentLlmLocalConfigLoader localConfigLoader;

    /**
     * 遗留的 OpenAI 兼容启动配置密钥值；它不在 agent-llm.json 热快照里，只在启动时读取一次，
     * 之后保持不变。仅作为已知密钥值交给脱敏器整段替换，任何日志都不得打印。
     */
    @Value("${langchain4j.open-ai.api-key:}")
    private String legacyOpenAiApiKey;

    public AgentRunTraceSettings(AgentLlmLocalConfigLoader localConfigLoader) {
        this.localConfigLoader = localConfigLoader;
    }

    /**
     * 一次原子读取当前热快照里的全部热读项。
     *
     * <p>写入服务准备一次逻辑调用的负载时应先取一次本快照，同一次调用的所有分片共用同一组值
     * （尤其是同一 {@code expires_at}），不要在分片循环里反复读取。</p>
     */
    public Snapshot snapshot() {
        AgentLlmProperties.RunTrace runTrace = currentRunTrace();
        Integer retention = runTrace == null ? null : runTrace.getRetentionDays();
        AgentLlmProperties.ModelOutput modelOutput = runTrace == null ? null : runTrace.getModelOutput();
        Boolean truncateEnabled = modelOutput == null ? null : modelOutput.getTruncateEnabled();
        Integer modelOutputMaxChars = modelOutput == null ? null : modelOutput.getMaxChars();
        Integer rawHttpMaxChars = runTrace == null ? null : runTrace.getRawHttpMaxChars();
        Integer toolOutputMaxChars = runTrace == null ? null : runTrace.getToolOutputMaxChars();
        AgentLlmProperties.Cleanup cleanup = runTrace == null ? null : runTrace.getCleanup();
        Boolean cleanupEnabled = cleanup == null ? null : cleanup.getEnabled();

        return new Snapshot(
                nonNegativeOrDefault(retention, DEFAULT_RETENTION_DAYS),
                truncateEnabled != null ? truncateEnabled : DEFAULT_MODEL_OUTPUT_TRUNCATE_ENABLED,
                nonNegativeOrZero(modelOutputMaxChars),
                positiveOrDefault(rawHttpMaxChars, DEFAULT_RAW_HTTP_MAX_CHARS),
                positiveOrDefault(toolOutputMaxChars, DEFAULT_TOOL_OUTPUT_MAX_CHARS),
                cleanupEnabled != null ? cleanupEnabled : DEFAULT_CLEANUP_ENABLED);
    }

    /** 当前保留天数（天）；允许 0 用于测试环境验证到期清理，负数回退默认值。 */
    public int retentionDays() {
        return snapshot().retentionDays();
    }

    /** 模型输出正文截断开关；是否真正截断还需同时满足 {@link #modelOutputMaxChars()} 大于 0。 */
    public boolean modelOutputTruncateEnabled() {
        return snapshot().modelOutputTruncateEnabled();
    }

    /** 模型输出正文截断字数；默认 0 表示不设上限。 */
    public int modelOutputMaxChars() {
        return snapshot().modelOutputMaxChars();
    }

    /**
     * 模型输出正文实际生效的截断字数：仅当开关打开且配置字数大于 0 时返回该字数，
     * 否则返回 0 表示保存完整原文。写入服务可直接按本值判断是否截断。
     */
    public int effectiveModelOutputMaxChars() {
        return snapshot().effectiveModelOutputMaxChars();
    }

    /** 原始请求响应字数上限。 */
    public int rawHttpMaxChars() {
        return snapshot().rawHttpMaxChars();
    }

    /** 工具输出字数上限。 */
    public int toolOutputMaxChars() {
        return snapshot().toolOutputMaxChars();
    }

    /** 到期清理是否开启；默认 true，停用后到期行不删除。 */
    public boolean cleanupEnabled() {
        return snapshot().cleanupEnabled();
    }

    /**
     * 当前生效的已知平台模型服务方密钥值列表，供写入服务在准备负载时交给凭据脱敏器整段替换。
     *
     * <p>热快照里的 {@code endpoints.*.api-key} 每次读取当前值，轮换后下一次负载立即使用新值；
     * 遗留启动配置 {@code langchain4j.open-ai.api-key} 只读启动值。结果去重且保持出现顺序，
     * 空值不返回。短值（如不足 8 个字符）的跳过规则由脱敏器统一判断，这里不打印任何值。</p>
     */
    public List<String> platformModelApiKeys() {
        Set<String> keys = new LinkedHashSet<>();
        try {
            if (localConfigLoader != null) {
                Optional<AgentLlmProperties> current = localConfigLoader.current();
                if (current != null && current.isPresent() && current.get().getEndpoints() != null) {
                    for (AgentLlmProperties.Endpoint endpoint : current.get().getEndpoints().values()) {
                        if (endpoint != null) {
                            addKeyIfPresent(keys, endpoint.getApiKey());
                        }
                    }
                }
            }
        } catch (RuntimeException ignored) {
            // 热快照读取异常不阻断写入；仍保留启动时读取到的遗留密钥值。
        }
        addKeyIfPresent(keys, legacyOpenAiApiKey);
        return keys.isEmpty() ? List.of() : List.copyOf(keys);
    }

    private AgentLlmProperties.RunTrace currentRunTrace() {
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
            return properties.getAgent().getRunTrace();
        } catch (RuntimeException ignored) {
            // 热配置读取失败按未配置处理，回退默认值，不向调用方抛异常。
            return null;
        }
    }

    private static int nonNegativeOrDefault(Integer value, int defaultValue) {
        return value == null || value < 0 ? defaultValue : value;
    }

    private static int nonNegativeOrZero(Integer value) {
        return value == null || value < 0 ? 0 : value;
    }

    private static int positiveOrDefault(Integer value, int defaultValue) {
        return value == null || value <= 0 ? defaultValue : value;
    }

    private static void addKeyIfPresent(Set<String> keys, String rawValue) {
        if (rawValue != null && !rawValue.isBlank()) {
            keys.add(rawValue);
        }
    }

    /**
     * 一次热快照下的热读值集合。
     *
     * @param retentionDays              保留天数
     * @param modelOutputTruncateEnabled 模型输出截断开关
     * @param modelOutputMaxChars        模型输出截断字数（默认 0，仅开关打开且大于 0 时生效）
     * @param rawHttpMaxChars            原始请求响应字数上限
     * @param toolOutputMaxChars         工具输出字数上限
     * @param cleanupEnabled             到期清理停用开关
     */
    public record Snapshot(int retentionDays,
                           boolean modelOutputTruncateEnabled,
                           int modelOutputMaxChars,
                           int rawHttpMaxChars,
                           int toolOutputMaxChars,
                           boolean cleanupEnabled) {

        /** 仅当截断开关打开且配置字数大于 0 时生效，方便写入服务直接使用。 */
        public int effectiveModelOutputMaxChars() {
            return modelOutputTruncateEnabled && modelOutputMaxChars > 0 ? modelOutputMaxChars : 0;
        }
    }
}
