package world.willfrog.agent.platform.service;

import world.willfrog.agent.platform.config.AgentLlmProperties;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 模型端点合并：本地非空白 {@code apiKey} 覆盖基础配置，否则保留基础配置中的 {@code apiKey}。
 *
 * <p>包内可复用，供 {@link AgentLlmResolver} 与归档密钥清单供应器共用同一套合并规则。</p>
 */
final class AgentLlmEndpointMerger {

    private AgentLlmEndpointMerger() {
    }

    static Map<String, AgentLlmProperties.Endpoint> mergeEndpoints(AgentLlmProperties base,
                                                                   AgentLlmProperties local) {
        Map<String, AgentLlmProperties.Endpoint> merged = new LinkedHashMap<>();
        if (base != null && base.getEndpoints() != null) {
            for (Map.Entry<String, AgentLlmProperties.Endpoint> entry : base.getEndpoints().entrySet()) {
                merged.put(entry.getKey(), copyEndpoint(entry.getValue()));
            }
        }
        if (local != null && local.getEndpoints() != null) {
            for (Map.Entry<String, AgentLlmProperties.Endpoint> entry : local.getEndpoints().entrySet()) {
                AgentLlmProperties.Endpoint localEp = entry.getValue();
                AgentLlmProperties.Endpoint target = merged.get(entry.getKey());
                if (target == null) {
                    target = new AgentLlmProperties.Endpoint();
                    merged.put(entry.getKey(), target);
                }
                if (localEp != null && !isBlank(localEp.getBaseUrl())) {
                    target.setBaseUrl(localEp.getBaseUrl());
                }
                if (localEp != null && !isBlank(localEp.getApiKey())) {
                    target.setApiKey(localEp.getApiKey());
                }
                if (localEp != null && !isBlank(localEp.getRegion())) {
                    target.setRegion(localEp.getRegion());
                }
                if (localEp != null && localEp.getModels() != null && !localEp.getModels().isEmpty()) {
                    Map<String, AgentLlmProperties.ModelMetadata> mergedModels = target.getModels();
                    for (Map.Entry<String, AgentLlmProperties.ModelMetadata> modelEntry : localEp.getModels().entrySet()) {
                        String modelId = normalize(modelEntry.getKey());
                        if (modelId == null) {
                            continue;
                        }
                        mergedModels.put(modelId, copyMetadata(modelEntry.getValue()));
                    }
                    target.setModels(mergedModels);
                }
            }
        }
        return merged;
    }

    static AgentLlmProperties.Endpoint copyEndpoint(AgentLlmProperties.Endpoint source) {
        AgentLlmProperties.Endpoint target = new AgentLlmProperties.Endpoint();
        if (source != null) {
            target.setBaseUrl(source.getBaseUrl());
            target.setApiKey(source.getApiKey());
            target.setRegion(source.getRegion());
            if (source.getModels() != null && !source.getModels().isEmpty()) {
                Map<String, AgentLlmProperties.ModelMetadata> copied = new LinkedHashMap<>();
                for (Map.Entry<String, AgentLlmProperties.ModelMetadata> entry : source.getModels().entrySet()) {
                    String modelId = normalize(entry.getKey());
                    if (modelId == null) {
                        continue;
                    }
                    copied.put(modelId, copyMetadata(entry.getValue()));
                }
                target.setModels(copied);
            }
        }
        return target;
    }

    static AgentLlmProperties.ModelMetadata copyMetadata(AgentLlmProperties.ModelMetadata source) {
        AgentLlmProperties.ModelMetadata target = new AgentLlmProperties.ModelMetadata();
        if (source != null) {
            target.setDisplayName(source.getDisplayName());
            target.setBaseRate(source.getBaseRate());
            target.setFeatures(source.getFeatures());
            target.setValidProviders(source.getValidProviders());
            target.setMaxTokens(source.getMaxTokens());
        }
        return target;
    }

    static String normalize(String value) {
        if (value == null) {
            return null;
        }
        String v = value.trim();
        return v.isEmpty() ? null : v;
    }

    static boolean isBlank(String value) {
        return value == null || value.trim().isEmpty();
    }
}
