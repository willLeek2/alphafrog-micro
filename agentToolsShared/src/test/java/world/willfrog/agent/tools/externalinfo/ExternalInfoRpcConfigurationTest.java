package world.willfrog.agent.tools.externalinfo;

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

class ExternalInfoRpcConfigurationTest {

    @Test
    void liveForm_externalInfoDualSubscribesBetaAndProduction() {
        try (AnnotationConfigApplicationContext context = context(liveFormProperties())) {
            ReferenceBean<?> bean = (ReferenceBean<?>) context.getBean("&externalInfoDubboService");
            assertEquals(List.of("beta", "production"), registryIds(bean));
            assertEquals(60000, bean.getReferenceConfig().getTimeout());
            assertEquals(0, bean.getReferenceConfig().getRetries());
            assertNull(bean.getReferenceConfig().getCluster());
        }
    }

    @Test
    void singleRegistry_doesNotWriteProductionId() {
        Map<String, Object> properties = baseProperties();
        registry(properties, "dubbo.registry", "nacos://127.0.0.1:8848");
        try (AnnotationConfigApplicationContext context = context(properties)) {
            ReferenceBean<?> bean = (ReferenceBean<?>) context.getBean("&externalInfoDubboService");
            assertNull(bean.getReferenceConfig().getRegistryIds());
            assertEquals(1, bean.getReferenceConfig().getRegistries().size());
            assertNull(bean.getReferenceConfig().getCluster());
        }
    }

    private static AnnotationConfigApplicationContext context(Map<String, Object> properties) {
        AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
        context.getEnvironment().getPropertySources().addFirst(new MapPropertySource("external-info-test", properties));
        context.register(LaneRegistryAutoConfiguration.class, TestConfiguration.class, ExternalInfoRpcConfiguration.class);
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
        properties.put("dubbo.application.name", "external-info-registry-test");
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

    private static List<String> registryIds(ReferenceBean<?> bean) {
        return bean.getReferenceConfig().getRegistries().stream().map(RegistryConfig::getId).sorted().toList();
    }

    @Configuration(proxyBeanMethods = false)
    @EnableDubbo
    static class TestConfiguration {
    }
}
