package world.willfrog.alphafrogmicro.domestic.fetch.tiingo;

import org.apache.dubbo.config.spring.ReferenceBean;
import org.apache.dubbo.config.spring.reference.ReferenceBeanBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import world.willfrog.alphafrogmicro.asset.idl.offexchange.OffExchangeAssetService;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.OnExchangeAssetCoreService;
import world.willfrog.alphafrogmicro.common.lane.DualSubscribeSupport;

/**
 * 采集写库后触发检索索引同步。check=false、retries=0；泳道路由仍走 lane-spi 的 dubbo.tag。
 */
@Configuration(proxyBeanMethods = false)
public class TiingoIndexSyncRpcConfiguration {

    @Bean
    public ReferenceBean<OnExchangeAssetCoreService> tiingoOnExchangeAssetCoreService(Environment environment) {
        return reference(OnExchangeAssetCoreService.class, environment);
    }

    @Bean
    public ReferenceBean<OffExchangeAssetService> tiingoOffExchangeAssetService(Environment environment) {
        return reference(OffExchangeAssetService.class, environment);
    }

    private static <T> ReferenceBean<T> reference(Class<T> serviceType, Environment environment) {
        ReferenceBeanBuilder builder = new ReferenceBeanBuilder().setInterface(serviceType);
        builder.setCheck(false);
        builder.setInit(false);
        builder.setLazy(true);
        builder.setRetries(0);
        builder.setTimeout(10000);
        if (DualSubscribeSupport.enabled(environment)) {
            builder.setRegistry(DualSubscribeSupport.REGISTRY_IDS);
        }
        return builder.build();
    }
}
