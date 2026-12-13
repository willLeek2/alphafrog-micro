package world.willfrog.alphafrogmicro.frontend.config;

import org.apache.dubbo.config.RegistryConfig;
import org.apache.dubbo.config.spring.ReferenceBean;
import org.apache.dubbo.config.spring.context.annotation.EnableDubbo;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.MapPropertySource;
import world.willfrog.alphafrogmicro.common.lane.LaneRegistryAutoConfiguration;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class ProductionDataRpcConfigurationTest {

    private static final List<String> DUAL_SUBSCRIBE = List.of(
            "marketNewsExternalInfoService",
            "domesticPageStockService",
            "domesticPageIndexService",
            "domesticPageFundService",
            "listedAssetService",
            "listedAssetFundService");

    @Test
    void liveForm_sixBeansDualSubscribeBetaAndProduction() {
        try (AnnotationConfigApplicationContext context = context(liveFormProperties())) {
            for (String name : DUAL_SUBSCRIBE) {
                ReferenceBean<?> bean = reference(context, name);
                assertEquals(List.of("beta", "production"), registryIds(bean), name);
                assertNull(bean.getReferenceConfig().getCluster(), name);
            }
            // 股票引用从控制器上的 @DubboReference(timeout = 35000) 迁到配置类，超时必须保持不变
            assertEquals(35000, reference(context, "domesticPageStockService").getReferenceConfig().getTimeout());
            assertEquals(35000, reference(context, "listedAssetService").getReferenceConfig().getTimeout());
            assertEquals(35000, reference(context, "listedAssetFundService").getReferenceConfig().getTimeout());
        }
    }

    @Test
    void singleRegistry_doesNotWriteProductionIdOrFallbackCluster() {
        Map<String, Object> properties = baseProperties();
        registry(properties, "dubbo.registry", "nacos://127.0.0.1:8848");
        try (AnnotationConfigApplicationContext context = context(properties)) {
            for (String name : DUAL_SUBSCRIBE) {
                ReferenceBean<?> bean = reference(context, name);
                assertNull(bean.getReferenceConfig().getRegistryIds(), name);
                assertEquals(1, bean.getReferenceConfig().getRegistries().size(), name);
                assertNull(bean.getReferenceConfig().getCluster(), name);
            }
        }
    }

    private static AnnotationConfigApplicationContext context(Map<String, Object> properties) {
        AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
        context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("frontend-rpc-test", properties));
        context.register(
                LaneRegistryAutoConfiguration.class, TestConfiguration.class, ProductionDataRpcConfiguration.class);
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
        return properties;
    }

    private static Map<String, Object> baseProperties() {
        Map<String, Object> properties = new LinkedHashMap<>();
        properties.put("dubbo.application.name", "frontend-registry-test");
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

    private static ReferenceBean<?> reference(AnnotationConfigApplicationContext context, String name) {
        return (ReferenceBean<?>) context.getBean("&" + name);
    }

    private static List<String> registryIds(ReferenceBean<?> bean) {
        return bean.getReferenceConfig().getRegistries().stream().map(RegistryConfig::getId).sorted().toList();
    }

    @Configuration(proxyBeanMethods = false)
    @EnableDubbo
    static class TestConfiguration {
    }
}
