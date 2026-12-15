package world.willfrog.externalinfo.channel;

import org.junit.jupiter.api.Test;
import world.willfrog.externalinfo.config.ChannelCatalogConfiguration;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ChannelCatalogRegistryTest {

    @Test
    void registryShouldAutoCollectMultipleProviders() {
        InformationChannelProvider webProvider = stubProvider(ChannelFamily.WEB_SEARCH,
                descriptor("external_info", ChannelFamily.WEB_SEARCH, ChannelScopeType.BACKEND_CHANNEL));
        InformationChannelProvider kbProvider = stubProvider(ChannelFamily.KNOWLEDGE_BASE,
                descriptor("announcement", ChannelFamily.KNOWLEDGE_BASE, ChannelScopeType.DOC_TYPE));

        ChannelCatalogRegistry registry = new ChannelCatalogConfiguration()
                .channelCatalogRegistry(List.of(webProvider, kbProvider));

        List<DynamicChannelDescriptor> all = registry.listAllChannels();
        assertEquals(2, all.size());
        assertEquals("external_info", all.get(0).channelId());
        assertEquals("announcement", all.get(1).channelId());

        List<DynamicChannelDescriptor> webOnly = registry.listChannels(ChannelFamily.WEB_SEARCH);
        assertEquals(1, webOnly.size());
        assertEquals("external_info", webOnly.get(0).channelId());
        assertTrue(registry.providerFor(ChannelFamily.KNOWLEDGE_BASE).orElse(null) == kbProvider);
        assertTrue(registry.providerForChannel("announcement").orElse(null) == kbProvider);
    }

    @Test
    void registryShouldSkipProviderThatThrowsDuringDiscovery() {
        InformationChannelProvider healthy = stubProvider(ChannelFamily.WEB_SEARCH,
                descriptor("external_info", ChannelFamily.WEB_SEARCH, ChannelScopeType.BACKEND_CHANNEL));
        InformationChannelProvider broken = new InformationChannelProvider() {
            @Override
            public ChannelFamily family() {
                return ChannelFamily.KNOWLEDGE_BASE;
            }

            @Override
            public boolean isEnabledByConfig() {
                return true;
            }

            @Override
            public List<DynamicChannelDescriptor> discoverChannels() {
                throw new IllegalStateException("探测失败");
            }

            @Override
            public ChannelQueryResult execute(ChannelQueryRequest request) {
                return ChannelQueryResult.success(null);
            }
        };

        ChannelCatalogRegistry registry = new ChannelCatalogRegistry(List.of(broken, healthy));

        List<DynamicChannelDescriptor> all = registry.listAllChannels();
        assertEquals(1, all.size());
        assertEquals("external_info", all.get(0).channelId());

        List<DynamicChannelDescriptor> kb = registry.listChannels(ChannelFamily.KNOWLEDGE_BASE);
        assertTrue(kb.isEmpty());
        assertFalse(registry.providerForChannel("announcement").isPresent());
    }

    @Test
    void listChannelsShouldOnlyDiscoverProvidersMatchingFamily() {
        AtomicInteger webDiscoverCalls = new AtomicInteger();
        AtomicInteger kbDiscoverCalls = new AtomicInteger();
        InformationChannelProvider webProvider = countingProvider(ChannelFamily.WEB_SEARCH, webDiscoverCalls,
                descriptor("external_info", ChannelFamily.WEB_SEARCH, ChannelScopeType.BACKEND_CHANNEL),
                descriptor("wrong_family", ChannelFamily.KNOWLEDGE_BASE, ChannelScopeType.DOC_TYPE));
        InformationChannelProvider kbProvider = countingProvider(ChannelFamily.KNOWLEDGE_BASE, kbDiscoverCalls,
                descriptor("announcement", ChannelFamily.KNOWLEDGE_BASE, ChannelScopeType.DOC_TYPE));
        ChannelCatalogRegistry registry = new ChannelCatalogRegistry(List.of(webProvider, kbProvider));

        List<DynamicChannelDescriptor> webChannels = registry.listChannels(ChannelFamily.WEB_SEARCH);
        assertEquals(1, webChannels.size());
        assertEquals("external_info", webChannels.get(0).channelId());
        assertEquals(1, webDiscoverCalls.get());
        assertEquals(0, kbDiscoverCalls.get());

        // 传空大类时保持原行为，直接返回空列表且不触发任何探测
        assertTrue(registry.listChannels(null).isEmpty());
        assertEquals(1, webDiscoverCalls.get());
        assertEquals(0, kbDiscoverCalls.get());

        List<DynamicChannelDescriptor> kbChannels = registry.listChannels(ChannelFamily.KNOWLEDGE_BASE);
        assertEquals(1, kbChannels.size());
        assertEquals("announcement", kbChannels.get(0).channelId());
        assertEquals(1, webDiscoverCalls.get());
        assertEquals(1, kbDiscoverCalls.get());
    }

    private static InformationChannelProvider countingProvider(ChannelFamily family, AtomicInteger discoverCalls,
                                                               DynamicChannelDescriptor... descriptors) {
        return new InformationChannelProvider() {
            @Override
            public ChannelFamily family() {
                return family;
            }

            @Override
            public boolean isEnabledByConfig() {
                return true;
            }

            @Override
            public List<DynamicChannelDescriptor> discoverChannels() {
                discoverCalls.incrementAndGet();
                return List.of(descriptors);
            }

            @Override
            public ChannelQueryResult execute(ChannelQueryRequest request) {
                return ChannelQueryResult.success(null);
            }
        };
    }

    private static InformationChannelProvider stubProvider(ChannelFamily family,
                                                           DynamicChannelDescriptor... descriptors) {
        return new InformationChannelProvider() {
            @Override
            public ChannelFamily family() {
                return family;
            }

            @Override
            public boolean isEnabledByConfig() {
                return true;
            }

            @Override
            public List<DynamicChannelDescriptor> discoverChannels() {
                return List.of(descriptors);
            }

            @Override
            public ChannelQueryResult execute(ChannelQueryRequest request) {
                return ChannelQueryResult.success(null);
            }
        };
    }

    private static DynamicChannelDescriptor descriptor(String channelId, ChannelFamily family,
                                                       ChannelScopeType scopeType) {
        return new DynamicChannelDescriptor(channelId, family, scopeType, channelId, "说明",
                true, "", "allowedSearchSources", 0, List.of());
    }
}
