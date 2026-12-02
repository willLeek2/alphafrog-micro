package world.willfrog.alphafrogmicro.common.lane;

import org.apache.dubbo.config.RegistryConfig;

import java.util.Collection;

/**
 * 具名 {@code beta} 与 {@code production} 都在时，只把 {@code production} 的
 * {@code cluster} 写成 {@code betaFallback}。
 *
 * <p>双订阅引用的注册中心顺序是 {@code beta} 再 {@code production}。Dubbo 3.3.2
 * 用最后一个注册中心 URL 的 {@code cluster} 作为外层集群，因此外层会解析成
 * {@code BetaFallbackClusterInvoker}。具名 {@code beta} 不写这个参数：只订
 * {@code beta} 的股票引用和有状态引用不会把外层换成 {@code betaFallback}。</p>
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
        production.setCluster(BetaFallbackCluster.NAME);
    }
}
