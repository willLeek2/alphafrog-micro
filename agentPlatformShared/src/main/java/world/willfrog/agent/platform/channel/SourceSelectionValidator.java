package world.willfrog.agent.platform.channel;

import world.willfrog.agent.platform.capability.AgentPermissionDeniedException;
import world.willfrog.agent.platform.capability.AgentSourceInvalidException;
import world.willfrog.agent.platform.capability.UserCapabilities;
import world.willfrog.externalinfo.channel.ChannelFamily;
import world.willfrog.externalinfo.channel.ChannelScopeType;
import world.willfrog.externalinfo.channel.DynamicChannelDescriptor;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 网关与运行服务共用的来源选择校验器。
 *
 * <p>规则：开关关闭时来源统一归空、不做校验；开关开启时，省略 sources 自动补齐
 * 当前账号有权且可用的全部对应渠道；显式空数组、来源不存在、来源暂不可用返回参数错误；
 * 来源存在但账号无权返回权限拒绝。知识库未对账号开放时，请求试图开启智能检索或指定知识库来源都会被拒绝。</p>
 */
public final class SourceSelectionValidator {

    public record RawSelection(
            boolean webSearchEnabled,
            List<String> webSearchSources,
            boolean smartRetrievalEnabled,
            List<String> smartRetrievalSources
    ) {
    }

    public record NormalizedSelection(
            boolean webSearchEnabled,
            List<String> webSearchSources,
            boolean smartRetrievalEnabled,
            List<String> smartRetrievalSources
    ) {
    }

    private SourceSelectionValidator() {
    }

    public static NormalizedSelection validate(
            RawSelection raw,
            UserCapabilities capabilities,
            boolean ragOpenForAccount,
            List<DynamicChannelDescriptor> catalog
    ) {
        RawSelection selection = raw == null ? new RawSelection(false, null, false, null) : raw;
        UserCapabilities caps = capabilities;
        List<DynamicChannelDescriptor> channels = catalog == null ? List.of() : catalog;

        List<String> webSearchSources = selection.webSearchEnabled()
                ? validateEnabledSources("网页搜索", selection.webSearchSources(),
                        caps == null ? List.of() : caps.allowedSearchSources(),
                        caps == null ? "" : caps.roleKey(),
                        channels, ChannelFamily.WEB_SEARCH, null)
                : List.of();

        boolean smartRetrievalEnabled = false;
        List<String> retrievalSources = List.of();
        if (selection.smartRetrievalEnabled() || hasAny(selection.smartRetrievalSources())) {
            if (!ragOpenForAccount) {
                throw new AgentPermissionDeniedException(
                        "当前账号尚未开放知识库检索，不能开启智能检索或指定知识库来源",
                        List.of("smartRetrieval"),
                        caps == null ? "" : caps.roleKey());
            }
        }
        if (ragOpenForAccount && selection.smartRetrievalEnabled()) {
            smartRetrievalEnabled = true;
            retrievalSources = validateEnabledSources("知识库检索", selection.smartRetrievalSources(),
                    caps == null ? List.of() : caps.allowedRetrievalSources(),
                    caps == null ? "" : caps.roleKey(),
                    channels, ChannelFamily.KNOWLEDGE_BASE, List.of("announcement", "research_report"));
        }
        return new NormalizedSelection(
                selection.webSearchEnabled(),
                List.copyOf(webSearchSources),
                smartRetrievalEnabled,
                List.copyOf(retrievalSources));
    }

    private static List<String> validateEnabledSources(
            String label,
            List<String> requestedSources,
            List<String> allowedSources,
            String roleKey,
            List<DynamicChannelDescriptor> catalog,
            ChannelFamily family,
            List<String> fallbackKnownIds
    ) {
        Map<String, DynamicChannelDescriptor> catalogById = new LinkedHashMap<>();
        for (DynamicChannelDescriptor descriptor : catalog) {
            if (descriptor != null && descriptor.channelFamily() == family
                    && descriptor.channelId() != null && !descriptor.channelId().isBlank()) {
                catalogById.putIfAbsent(descriptor.channelId(), descriptor);
            }
        }
        Set<String> knownIds = new LinkedHashSet<>(catalogById.keySet());
        if (fallbackKnownIds != null) {
            knownIds.addAll(fallbackKnownIds);
        }
        Set<String> allowed = new LinkedHashSet<>();
        if (allowedSources != null) {
            for (String source : allowedSources) {
                if (source != null && !source.isBlank()) {
                    allowed.add(source.trim());
                }
            }
        }

        if (requestedSources == null) {
            List<String> autoFilled = new ArrayList<>();
            for (String source : allowed) {
                DynamicChannelDescriptor descriptor = catalogById.get(source);
                if (descriptor != null && descriptor.available()) {
                    autoFilled.add(source);
                }
            }
            if (autoFilled.isEmpty()) {
                throw new AgentSourceInvalidException(label + "已开启，但当前账号没有可用的" + label + "来源");
            }
            return autoFilled;
        }
        if (requestedSources.isEmpty()) {
            throw new AgentSourceInvalidException(label + "已开启时来源列表不能为空数组");
        }
        List<String> normalized = new ArrayList<>();
        Set<String> seen = new LinkedHashSet<>();
        for (String rawSource : requestedSources) {
            if (rawSource == null || rawSource.isBlank()) {
                continue;
            }
            String source = rawSource.trim();
            if (!seen.add(source)) {
                continue;
            }
            if (!knownIds.contains(source)) {
                throw new AgentSourceInvalidException(label + "来源不存在: " + source);
            }
            if (!allowed.contains(source)) {
                throw new AgentPermissionDeniedException(
                        "当前角色无权使用" + label + "来源: " + source,
                        List.of("sources"),
                        roleKey == null ? "" : roleKey);
            }
            DynamicChannelDescriptor descriptor = catalogById.get(source);
            if (descriptor == null || !descriptor.available()) {
                throw new AgentSourceInvalidException(label + "来源暂不可用: " + source);
            }
            normalized.add(source);
        }
        if (normalized.isEmpty()) {
            throw new AgentSourceInvalidException(label + "已开启时来源列表不能为空数组");
        }
        return normalized;
    }

    private static boolean hasAny(List<String> values) {
        if (values == null || values.isEmpty()) {
            return false;
        }
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return true;
            }
        }
        return false;
    }

    /** 把协议对象转换成共享渠道描述，方便网关与运行服务复用同一套校验。 */
    public static List<DynamicChannelDescriptor> fromProtoDescriptors(
            List<world.willfrog.alphafrogmicro.externalinfo.idl.DynamicChannelDescriptor> protoList
    ) {
        if (protoList == null || protoList.isEmpty()) {
            return List.of();
        }
        List<DynamicChannelDescriptor> result = new ArrayList<>();
        for (world.willfrog.alphafrogmicro.externalinfo.idl.DynamicChannelDescriptor item : protoList) {
            if (item == null) {
                continue;
            }
            ChannelFamily family = ChannelFamily.fromWire(item.getChannelFamily());
            if (family == null) {
                family = ChannelFamily.CUSTOM_PROVIDER;
            }
            ChannelScopeType scopeType = ChannelScopeType.fromWire(item.getScopeType());
            if (scopeType == null) {
                scopeType = ChannelScopeType.BACKEND_CHANNEL;
            }
            result.add(new DynamicChannelDescriptor(
                    item.getChannelId(),
                    family,
                    scopeType,
                    item.getName(),
                    item.getDesc(),
                    item.getAvailable(),
                    item.getCreditHint(),
                    item.getRequiredPermissionKey(),
                    item.getCost(),
                    item.getDocTypesList()));
        }
        return List.copyOf(result);
    }
}
