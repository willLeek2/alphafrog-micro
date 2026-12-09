package world.willfrog.alphafrogmicro.frontend.config;

import java.util.Map;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.env.EnvironmentPostProcessor;
import org.springframework.core.Ordered;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.MapPropertySource;

/**
 * 只有环境变量给出真正的泳道名时，才把 Dubbo 提供者标签放进环境。
 * 空白、main-beta、stable 不添加 {@code dubbo.provider.tag}。
 */
public class FrontendDubboProviderTagEnvironmentPostProcessor implements EnvironmentPostProcessor, Ordered {

    static final String SOURCE_NAME = "frontendDubboProviderTag";

    @Override
    public void postProcessEnvironment(ConfigurableEnvironment environment, SpringApplication application) {
        String tag = FrontendDubboProviderTag.officialTag(environment.getProperty("AF_LANE_TRAFFIC_SCOPE_ID"));
        if (tag == null) {
            return;
        }
        environment.getPropertySources().addFirst(new MapPropertySource(
                SOURCE_NAME, Map.of(FrontendDubboProviderTag.PROPERTY, tag)));
    }

    @Override
    public int getOrder() {
        return Ordered.LOWEST_PRECEDENCE;
    }
}
