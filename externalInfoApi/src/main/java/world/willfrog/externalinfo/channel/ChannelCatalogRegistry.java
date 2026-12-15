package world.willfrog.externalinfo.channel;

import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * 渠道目录注册表：自动收集所有 {@link InformationChannelProvider} 实现并汇总渠道。
 * 新增数据源只需注册新的提供者组件，不需要修改网关或路由代码。
 */
public class ChannelCatalogRegistry {

    private static final Logger log = Logger.getLogger(ChannelCatalogRegistry.class.getName());

    private final List<InformationChannelProvider> providers;

    public ChannelCatalogRegistry(List<InformationChannelProvider> providers) {
        this.providers = providers == null ? List.of() : List.copyOf(providers);
    }

    /** 汇总所有提供者发现的渠道。单个提供者探测失败时跳过并记录日志。 */
    public List<DynamicChannelDescriptor> listAllChannels() {
        List<DynamicChannelDescriptor> channels = new ArrayList<>();
        for (InformationChannelProvider provider : providers) {
            channels.addAll(discoverSafely(provider));
        }
        return List.copyOf(channels);
    }

    /** 按渠道大类列出渠道：先按提供者大类过滤，只探测匹配的提供者。 */
    public List<DynamicChannelDescriptor> listChannels(ChannelFamily family) {
        if (family == null) {
            return List.of();
        }
        List<DynamicChannelDescriptor> channels = new ArrayList<>();
        for (InformationChannelProvider provider : providers) {
            if (provider == null || provider.family() != family) {
                continue;
            }
            for (DynamicChannelDescriptor channel : discoverSafely(provider)) {
                if (channel != null && channel.belongsTo(family)) {
                    channels.add(channel);
                }
            }
        }
        return List.copyOf(channels);
    }

    public List<InformationChannelProvider> providers() {
        return providers;
    }

    public Optional<InformationChannelProvider> providerFor(ChannelFamily family) {
        if (family == null) {
            return Optional.empty();
        }
        for (InformationChannelProvider provider : providers) {
            if (provider != null && provider.family() == family) {
                return Optional.of(provider);
            }
        }
        return Optional.empty();
    }

    public Optional<InformationChannelProvider> providerForChannel(String channelId) {
        if (channelId == null || channelId.isBlank()) {
            return Optional.empty();
        }
        for (InformationChannelProvider provider : providers) {
            for (DynamicChannelDescriptor descriptor : discoverSafely(provider)) {
                if (channelId.equals(descriptor.channelId())) {
                    return Optional.of(provider);
                }
            }
        }
        return Optional.empty();
    }

    /** 按渠道大类路由执行。没有提供者或配置未启用时返回明确失败，不切换到其他大类。 */
    public ChannelQueryResult execute(ChannelFamily family, ChannelQueryRequest request) {
        Optional<InformationChannelProvider> found = providerFor(family);
        if (found.isEmpty()) {
            return ChannelQueryResult.failure("CHANNEL_NOT_FOUND", "没有可用的渠道提供者: " + family);
        }
        InformationChannelProvider provider = found.get();
        if (!provider.isEnabledByConfig()) {
            return ChannelQueryResult.failure("CHANNEL_DISABLED", "渠道提供者未启用: " + family);
        }
        return provider.execute(request);
    }

    private List<DynamicChannelDescriptor> discoverSafely(InformationChannelProvider provider) {
        if (provider == null) {
            return List.of();
        }
        try {
            List<DynamicChannelDescriptor> discovered = provider.discoverChannels();
            return discovered == null ? List.of() : discovered;
        } catch (RuntimeException e) {
            log.log(Level.WARNING, "渠道提供者探测失败，已跳过: family={0}, error={1}",
                    new Object[]{
                            provider == null || provider.family() == null ? "unknown" : provider.family(),
                            e.getMessage()});
            return List.of();
        }
    }
}
