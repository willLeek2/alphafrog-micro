package world.willfrog.alphafrogmicro.common.lane;

import org.springframework.core.env.Environment;

/**
 * 基金、指数、场内资产、资讯这四类只读引用在检测到生产注册中心地址时，同时订阅
 * {@code beta} 与 {@code production}。具名 {@code beta} 由运行时注入；旧形态没有该 id，
 * 不启用双订阅。
 */
public final class DualSubscribeSupport {

    public static final String[] REGISTRY_IDS = {
            RegistryDefaultFlagRules.BETA_ID, RegistryDefaultFlagRules.PRODUCTION_ID};

    private DualSubscribeSupport() {
    }

    public static boolean productionAddressPresent(Environment environment) {
        return environment != null && environment.containsProperty("dubbo.registries.production.address");
    }

    public static boolean enabled(Environment environment) {
        return productionAddressPresent(environment)
                && environment.containsProperty("dubbo.registries.beta.address");
    }
}
