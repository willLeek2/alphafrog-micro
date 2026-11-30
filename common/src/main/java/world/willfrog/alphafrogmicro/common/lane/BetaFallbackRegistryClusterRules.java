package world.willfrog.alphafrogmicro.common.lane;

import org.apache.dubbo.config.RegistryConfig;

import java.util.Collection;

/**
 * 具名 {@code beta} 与 {@code production} 都在时，把这两份注册中心 URL 的
 * {@code cluster} 写成 {@code betaFallback}，供双订阅引用的外层集群解析。
 *
 * <p>引用自身不写 cluster。内层集群仍从 refer 参数读取，缺省 failover。</p>
 */
public final class BetaFallbackRegistryClusterRules {

    private BetaFallbackRegistryClusterRules() {
    }

    public static void apply(Collection<? extends RegistryConfig> registries) {
        RegistryConfig beta = RegistryDefaultFlagRules.findById(registries, RegistryDefaultFlagRules.BETA_ID);
        RegistryConfig production =
                RegistryDefaultFlagRules.findById(registries, RegistryDefaultFlagRules.PRODUCTION_ID);
        if (beta == null || production == null) {
            return;
        }
        beta.setCluster(BetaFallbackCluster.NAME);
        production.setCluster(BetaFallbackCluster.NAME);
    }
}
