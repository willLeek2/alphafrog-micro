package world.willfrog.agent.tools.market;

import org.apache.dubbo.config.spring.ReferenceBean;
import org.apache.dubbo.config.spring.reference.ReferenceBeanBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import world.willfrog.alphafrogmicro.common.lane.DualSubscribeSupport;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticFundService;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticIndexService;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticListedAssetService;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticStockService;

/**
 * 股票只订阅测试分组。基金、指数、场内资产在检测到生产注册中心地址时同时订阅
 * {@code beta} 与 {@code production}，外层集群名写在这两份注册中心对象上。
 */
@Configuration(proxyBeanMethods = false)
public class MarketDataRpcConfiguration {

    @Bean
    public ReferenceBean<DomesticStockService> marketDomesticStockService() {
        return new ReferenceBeanBuilder().setInterface(DomesticStockService.class).build();
    }

    @Bean
    public ReferenceBean<DomesticFundService> marketDomesticFundService(Environment environment) {
        return dualSubscribe(DomesticFundService.class, environment);
    }

    @Bean
    public ReferenceBean<DomesticIndexService> marketDomesticIndexService(Environment environment) {
        return dualSubscribe(DomesticIndexService.class, environment);
    }

    @Bean
    public ReferenceBean<DomesticListedAssetService> marketDomesticListedAssetService(Environment environment) {
        return dualSubscribe(DomesticListedAssetService.class, environment);
    }

    private static <T> ReferenceBean<T> dualSubscribe(Class<T> serviceType, Environment environment) {
        ReferenceBeanBuilder builder = new ReferenceBeanBuilder().setInterface(serviceType);
        if (DualSubscribeSupport.enabled(environment)) {
            builder.setRegistry(DualSubscribeSupport.REGISTRY_IDS);
        }
        return builder.build();
    }
}
