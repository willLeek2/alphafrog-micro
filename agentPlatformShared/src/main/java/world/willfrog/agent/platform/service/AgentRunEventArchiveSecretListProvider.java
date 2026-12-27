package world.willfrog.agent.platform.service;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import world.willfrog.agent.platform.config.AgentLlmProperties;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 归档写入使用的严格平台密钥清单。
 *
 * <p>合并 Spring 容器基础 {@code agent.llm} 端点、当前本地快照端点，以及遗留
 * {@code langchain4j.open-ai.api-key}。端点合并复用 {@link AgentLlmEndpointMerger}，
 * 不维护第二套规则。长度至少 8 个字符的非空白密钥才进入清单。</p>
 *
 * <p>Nacos 为权威来源但尚无有效快照，或最近一次重载失败尚未被后续成功加载清除时，
 * 抛出 {@link ArchiveStepFailure}（{@code ARCHIVE_MASK_FAILED}），不得把空快照或旧快照
 * 当成已确认完整的清单。三类来源都成功加载且确实没有非空白密钥时，返回空清单。</p>
 */
@Component
public class AgentRunEventArchiveSecretListProvider {

    private static final int MIN_SECRET_LENGTH = 8;

    private final AgentLlmProperties properties;
    private final AgentLlmLocalConfigLoader localConfigLoader;
    private final String legacyOpenAiApiKey;

    public AgentRunEventArchiveSecretListProvider(AgentLlmProperties properties,
                                                  AgentLlmLocalConfigLoader localConfigLoader,
                                                  @Value("${langchain4j.open-ai.api-key:}") String legacyOpenAiApiKey) {
        this.properties = properties;
        this.localConfigLoader = localConfigLoader;
        this.legacyOpenAiApiKey = legacyOpenAiApiKey;
    }

    /**
     * 读取当前必须成功确认的全部已配置平台密钥。读取失败即报错，不降级。
     *
     * @return 去重后的密钥列表，允许为空；调用方不得把该列表写入日志
     */
    public List<String> listSecrets() {
        if (localConfigLoader != null) {
            if (!localConfigLoader.hotConfigIsAuthoritative()) {
                throw new ArchiveStepFailure(ArchiveStepFailure.ARCHIVE_MASK_FAILED,
                        new IllegalStateException("Nacos 权威配置尚未完成首次有效推送，归档密钥清单不可用"));
            }
            if (localConfigLoader.lastReloadFailed()) {
                throw new ArchiveStepFailure(ArchiveStepFailure.ARCHIVE_MASK_FAILED,
                        new IllegalStateException("最近一次模型配置重载失败，归档密钥清单不可用"));
            }
        }
        AgentLlmProperties local = localConfigLoader == null
                ? null
                : localConfigLoader.current().orElse(null);
        Map<String, AgentLlmProperties.Endpoint> endpoints =
                AgentLlmEndpointMerger.mergeEndpoints(properties, local);
        Set<String> keys = new LinkedHashSet<>();
        if (endpoints != null) {
            for (AgentLlmProperties.Endpoint endpoint : endpoints.values()) {
                if (endpoint != null) {
                    addIfQualified(keys, endpoint.getApiKey());
                }
            }
        }
        addIfQualified(keys, legacyOpenAiApiKey);
        return keys.isEmpty() ? List.of() : new ArrayList<>(keys);
    }

    private static void addIfQualified(Set<String> keys, String value) {
        if (value == null) {
            return;
        }
        String trimmed = value.trim();
        if (trimmed.length() >= MIN_SECRET_LENGTH) {
            keys.add(trimmed);
        }
    }
}
