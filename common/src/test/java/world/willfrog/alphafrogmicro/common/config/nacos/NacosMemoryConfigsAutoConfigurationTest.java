package world.willfrog.alphafrogmicro.common.config.nacos;

import org.junit.jupiter.api.Test;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;

import java.nio.charset.StandardCharsets;

import static org.assertj.core.api.Assertions.assertThat;

class NacosMemoryConfigsAutoConfigurationTest {

    private ApplicationContextRunner runner() {
        return new ApplicationContextRunner()
                .withConfiguration(AutoConfigurations.of(NacosMemoryConfigsAutoConfiguration.class));
    }

    @Test
    void autoConfiguration_shouldRegisterExactlyOneMemoryConfigsBean() {
        runner().run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).hasSingleBean(NacosMemoryConfigs.class);
        });
    }

    @Test
    void bridgeWrite_shouldBeVisibleOnTheSameContextBean() {
        runner().withUserConfiguration(BridgeImport.class).run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).hasSingleBean(NacosMemoryConfigs.class);
            assertThat(context).hasSingleBean(NacosConfigBridge.class);

            NacosMemoryConfigs memory = context.getBean(NacosMemoryConfigs.class);
            NacosConfigBridge bridge = context.getBean(NacosConfigBridge.class);
            assertThat(bridge.memoryConfigs()).isSameAs(memory);

            byte[] payload = "{\"from\":\"bridge\"}".getBytes(StandardCharsets.UTF_8);
            bridge.memoryConfigs().put("agent-llm.json", payload);
            assertThat(context.getBean(NacosMemoryConfigs.class).get("agent-llm.json"))
                    .hasValueSatisfying(actual -> assertThat(actual).isEqualTo(payload));
        });
    }

    @Test
    void withoutAutoConfiguration_shouldNotRegisterMemoryConfigs() {
        new ApplicationContextRunner().run(context -> {
            assertThat(context).hasNotFailed();
            assertThat(context).doesNotHaveBean(NacosMemoryConfigs.class);
        });
    }

    @Configuration(proxyBeanMethods = false)
    @Import(NacosConfigBridge.class)
    static class BridgeImport {
    }
}
