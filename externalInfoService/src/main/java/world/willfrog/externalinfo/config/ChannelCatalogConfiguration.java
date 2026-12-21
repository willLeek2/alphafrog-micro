package world.willfrog.externalinfo.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import world.willfrog.externalinfo.channel.ChannelCatalogRegistry;
import world.willfrog.externalinfo.channel.InformationChannelProvider;

import java.util.List;

/**
 * 渠道目录注册表装配：自动收集容器里所有 {@link InformationChannelProvider} 组件。
 */
@Configuration
public class ChannelCatalogConfiguration {

    @Bean
    public ChannelCatalogRegistry channelCatalogRegistry(List<InformationChannelProvider> providers) {
        return new ChannelCatalogRegistry(providers);
    }
}
