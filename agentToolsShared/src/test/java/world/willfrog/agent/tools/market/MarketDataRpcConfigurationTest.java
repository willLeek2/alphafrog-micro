package world.willfrog.agent.tools.market;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.dubbo.config.RegistryConfig;
import org.apache.dubbo.config.spring.ReferenceBean;
import org.apache.dubbo.config.spring.context.annotation.EnableDubbo;
import org.apache.dubbo.config.spring.reference.ReferenceBeanBuilder;
import org.apache.dubbo.config.spring.reference.ReferenceBeanManager;
import org.apache.dubbo.rpc.model.ApplicationModel;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.core.env.MapPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import world.willfrog.agent.platform.config.AgentLlmProperties;
import world.willfrog.agent.platform.service.AgentLlmLocalConfigLoader;
import world.willfrog.agent.tools.dataset.DatasetRegistry;
import world.willfrog.agent.tools.dataset.DatasetWriter;
import world.willfrog.agent.tools.dataset.ManifestWriter;
import world.willfrog.alphafrogmicro.common.lane.BetaFallbackCluster;
import world.willfrog.alphafrogmicro.common.lane.LaneRegistryAutoConfiguration;
import world.willfrog.alphafrogmicro.common.lane.RegistryDefaultFlagPostProcessor;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticIndexService;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

class MarketDataRpcConfigurationTest {
    private static final List<String> DUAL_SUBSCRIBE = List.of(
            "marketDomesticStockService",
            "marketDomesticFundService",
            "marketDomesticIndexService",
            "marketDomesticListedAssetService",
            "marketOnExchangeIndexCalendarService",
            "marketOnExchangeAssetCoreService",
            "marketOffExchangeAssetService");
    private static final Map<String, String> MARKET_FIELDS = Map.of(
            "marketDomesticStockService", "domesticStockService",
            "marketDomesticFundService", "domesticFundService",
            "marketDomesticIndexService", "domesticIndexService",
            "marketDomesticListedAssetService", "domesticListedAssetService",
            "marketOnExchangeIndexCalendarService", "indexCalendarService",
            "marketOnExchangeAssetCoreService", "onExchangeAssetCoreService",
            "marketOffExchangeAssetService", "offExchangeAssetService");

    @Test
    void liveForm_marketReferencesDualSubscribe_ordinaryStaysBetaOnly() {
        Map<String, Object> properties = liveFormProperties();
        try (AnnotationConfigApplicationContext context = context(properties, true)) {
            assertMarketInjectionAndLifecycle(context);
            assertNotNull(context.getBean(RegistryDefaultFlagPostProcessor.class));
            ApplicationModel applicationModel = context.getBean(ApplicationModel.class);
            List<RegistryConfig> defaults = applicationModel.getApplicationConfigManager().getDefaultRegistries();
            String dump = dumpRegistries(applicationModel);
            assertEquals(1, defaults.size(), dump);
            assertEquals("beta", defaults.get(0).getId(), dump);

            // 需求 09：股票引用补齐双订阅，和其它三类市场数据引用一致
            ReferenceBean<?> stock = reference(context, "marketDomesticStockService");
            assertEquals(List.of("beta", "production"), registryIds(stock));
            assertNull(stock.getReferenceConfig().getCluster());

            ReferenceBean<?> ordinary = reference(context, "ordinaryIndexService");
            assertEquals(List.of("beta"), registryIds(ordinary));

            for (String name : DUAL_SUBSCRIBE) {
                ReferenceBean<?> bean = reference(context, name);
                assertEquals(List.of("beta", "production"), registryIds(bean));
                assertNull(bean.getReferenceConfig().getCluster());
            }
            RegistryConfig beta = applicationModel.getApplicationConfigManager()
                    .getRegistry("beta")
                    .orElseThrow();
            RegistryConfig production = applicationModel.getApplicationConfigManager()
                    .getRegistry("production")
                    .orElseThrow();
            assertNull(beta.getCluster());
            assertEquals(BetaFallbackCluster.NAME, production.getCluster());
            assertEquals(Boolean.FALSE, production.isDefault());
        }
    }

    @Test
    void oldForm_stockAndOrdinarySubscribeSingular_betaIdMissing() {
        Map<String, Object> properties = baseProperties();
        registry(properties, "dubbo.registry", "nacos://127.0.0.1:8848");
        registry(properties, "dubbo.registries.production", "nacos://127.0.0.1:8848?group=DEFAULT_GROUP");
        try (AnnotationConfigApplicationContext context = context(properties, true)) {
            assertMarketInjectionAndLifecycle(context);
            ApplicationModel applicationModel = context.getBean(ApplicationModel.class);
            assertTrue(applicationModel.getApplicationConfigManager().getRegistry("beta").isEmpty());
            ReferenceBean<?> stock = reference(context, "marketDomesticStockService");
            String dump = dumpRegistries(applicationModel);
            assertEquals(1, registryIds(stock).size(), dump);
            assertNotEquals("production", stock.getReferenceConfig().getRegistries().get(0).getId(), dump);
            ReferenceBean<?> ordinary = reference(context, "ordinaryIndexService");
            assertNotEquals(List.of("production"), registryIds(ordinary));
            assertFalse(registryIds(ordinary).contains("production"));
        }
    }

    @Test
    void productionSingleRegistryKeepsDefaultWithoutRequiringProductionId() {
        Map<String, Object> properties = baseProperties();
        registry(properties, "dubbo.registry", "nacos://127.0.0.1:8848");
        try (AnnotationConfigApplicationContext context = context(properties, true)) {
            assertMarketInjectionAndLifecycle(context);
            for (String name : MARKET_FIELDS.keySet()) {
                ReferenceBean<?> bean = reference(context, name);
                assertNull(bean.getReferenceConfig().getRegistryIds());
                List<RegistryConfig> registries = bean.getReferenceConfig().getRegistries();
                assertEquals(1, registries.size());
                assertEquals("nacos://127.0.0.1:8848", registries.get(0).getAddress());
                assertNotEquals("production", registries.get(0).getId());
                assertNull(bean.getReferenceConfig().getCluster());
            }
        }
    }

    @Test
    void withoutProcessor_ordinaryReferenceIncludesProduction() {
        Map<String, Object> properties = liveFormProperties();
        try (AnnotationConfigApplicationContext context = context(properties, false)) {
            ReferenceBean<?> ordinary = reference(context, "ordinaryIndexService");
            assertTrue(registryIds(ordinary).contains("production"));
        }
    }

    private static AnnotationConfigApplicationContext context(Map<String, Object> properties, boolean loadProcessor) {
        AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
        context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("market-test", properties));
        if (loadProcessor) {
            context.register(LaneRegistryAutoConfiguration.class);
        }
        if (properties.containsKey("dubbo.registry.address")) {
            context.register(SingularRegistryTestConfiguration.class);
        }
        context.register(TestConfiguration.class, MarketDataRpcConfiguration.class, MarketDataTools.class);
        try {
            context.refresh();
            return context;
        } catch (RuntimeException error) {
            context.close();
            throw error;
        }
    }

    private static Map<String, Object> liveFormProperties() {
        Map<String, Object> properties = baseProperties();
        registry(properties, "dubbo.registry", "nacos://127.0.0.1:8848");
        registry(properties, "dubbo.registries.beta", "nacos://127.0.0.1:8848?group=alphafrog-beta");
        registry(properties, "dubbo.registries.production", "nacos://127.0.0.1:8848?group=DEFAULT_GROUP");
        properties.put("dubbo.registries.beta.preferred", "true");
        properties.put("dubbo.registries.production.preferred", "false");
        return properties;
    }

    private static Map<String, Object> baseProperties() {
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("dubbo.application.name", "market-registry-test");
        properties.put("dubbo.application.qos-enable", "false");
        properties.put("dubbo.application.metadata-type", "local");
        properties.put("dubbo.application.register-mode", "interface");
        properties.put("dubbo.consumer.init", "false");
        properties.put("dubbo.consumer.check", "false");
        return properties;
    }

    private static void registry(Map<String, Object> properties, String prefix, String address) {
        properties.put(prefix + ".address", address);
        properties.put(prefix + ".register", "false");
        properties.put(prefix + ".use-as-config-center", "false");
        properties.put(prefix + ".use-as-metadata-center", "false");
    }

    private static void assertMarketInjectionAndLifecycle(AnnotationConfigApplicationContext context) {
        MarketDataTools tools = context.getBean(MarketDataTools.class);
        ReferenceBeanManager manager = context.getBean(ReferenceBeanManager.class);
        for (Map.Entry<String, String> field : MARKET_FIELDS.entrySet()) {
            ReferenceBean<?> bean = reference(context, field.getKey());
            assertNotNull(bean.getReferenceConfig(), "Dubbo 应创建并管理真实 ReferenceConfig");
            assertTrue(bean.getReferenceConfig().isRefreshed(), "最终注册中心须经过原生刷新与解析");
            assertFalse(bean.getReferenceConfig().configInitialized(), "本地测试不得连接外部服务");
            assertSame(bean, manager.getById(field.getKey()));
            assertSame(context.getBean(field.getKey()), ReflectionTestUtils.getField(tools, field.getValue()));
            assertTrue(bean.getObjectType().isInstance(context.getBean(field.getKey())));
        }
    }

    private static ReferenceBean<?> reference(AnnotationConfigApplicationContext context, String name) {
        return (ReferenceBean<?>) context.getBean("&" + name);
    }

    private static List<String> registryIds(ReferenceBean<?> bean) {
        return bean.getReferenceConfig().getRegistries().stream().map(RegistryConfig::getId).sorted().toList();
    }

    private static String dumpRegistries(ApplicationModel applicationModel) {
        return applicationModel.getApplicationConfigManager().getRegistries().stream()
                .map(registry -> registry.getId() + "/default=" + registry.isDefault()
                        + "/address=" + registry.getAddress())
                .toList()
                .toString();
    }

    @Configuration(proxyBeanMethods = false)
    static class SingularRegistryTestConfiguration {
        @Bean
        RegistryConfig testSingularRegistry(Environment environment) {
            RegistryConfig config = new RegistryConfig();
            config.setAddress(environment.getProperty("dubbo.registry.address"));
            config.setRegister(false);
            config.setUseAsConfigCenter(false);
            config.setUseAsMetadataCenter(false);
            return config;
        }
    }

    @Configuration(proxyBeanMethods = false)
    @EnableDubbo
    static class TestConfiguration {
        @Bean MarketDataPromptPolicy promptPolicy() {
            return new MarketDataPromptPolicy(world.willfrog.agent.tools.support.ToolPromptTestFixture.reader());
        }
        @Bean
        ReferenceBean<DomesticIndexService> ordinaryIndexService() {
            return new ReferenceBeanBuilder().setInterface(DomesticIndexService.class).build();
        }

        @Bean DatasetWriter datasetWriter() { return mock(DatasetWriter.class); }
        @Bean DatasetRegistry datasetRegistry() { return mock(DatasetRegistry.class); }
        @Bean ManifestWriter manifestWriter() { return mock(ManifestWriter.class); }
        @Bean AgentLlmLocalConfigLoader localConfigLoader() { return mock(AgentLlmLocalConfigLoader.class); }
        @Bean AgentLlmProperties llmProperties() { return new AgentLlmProperties(); }
        @Bean ObjectMapper objectMapper() { return new ObjectMapper(); }
    }
}
