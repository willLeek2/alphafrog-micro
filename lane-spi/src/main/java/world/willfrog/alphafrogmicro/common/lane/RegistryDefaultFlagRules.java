package world.willfrog.alphafrogmicro.common.lane;

import org.apache.dubbo.config.RegistryConfig;

import java.util.Collection;

/**
 * 按现网三个注册中心对象补齐 {@code default} 标记。
 *
 * <p>存在 {@code id=beta} 时，只有它作为未指定编号的引用的默认订阅目标；单数
 * {@code dubbo.registry} 绑出来的对象和 {@code id=production} 都不是默认。没有 beta、
 * 但有 production 时，只把 production 的 default 设为 false，不改其它对象的 id。两个
 * 具名对象都不存在时不改。</p>
 */
public final class RegistryDefaultFlagRules {

    public static final String BETA_ID = "beta";
    public static final String PRODUCTION_ID = "production";

    private RegistryDefaultFlagRules() {
    }

    public static void apply(Collection<? extends RegistryConfig> registries) {
        if (registries == null || registries.isEmpty()) {
            return;
        }
        RegistryConfig beta = findById(registries, BETA_ID);
        RegistryConfig production = findById(registries, PRODUCTION_ID);
        if (beta != null) {
            for (RegistryConfig registry : registries) {
                registry.setDefault(BETA_ID.equals(registry.getId()));
            }
            return;
        }
        if (production != null) {
            production.setDefault(false);
        }
    }

    public static RegistryConfig findById(Collection<? extends RegistryConfig> registries, String id) {
        if (registries == null || id == null) {
            return null;
        }
        for (RegistryConfig registry : registries) {
            if (id.equals(registry.getId())) {
                return registry;
            }
        }
        return null;
    }
}
