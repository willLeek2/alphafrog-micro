package world.willfrog.alphafrogmicro.common.lane;

import org.apache.dubbo.config.RegistryConfig;

import java.util.Collection;

/**
 * 按现网三个注册中心对象补齐 {@code default} 标记。
 *
 * <p>存在 {@code id=beta} 时，只有它作为未指定编号的引用的默认订阅目标；单数
 * {@code dubbo.registry} 绑出来的对象和 {@code id=production} 都不是默认。没有 beta、
 * 但有 production 时，仅当 production 明确 {@code register=false}（测试环境双注册中心里
 * 只订阅不注册的那一份，对应 {@code RegistryConfig#isRegister()} 为 {@code false}）才把
 * 它的 default 设为 false。生产拓扑和测试机关闭双注册中心时，production 允许注册，保持不动。
 * 两个具名对象都不存在时不改。</p>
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
        if (production != null && Boolean.FALSE.equals(production.isRegister())) {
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
