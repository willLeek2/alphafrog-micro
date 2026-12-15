package world.willfrog.agent.tools.market;

import org.apache.dubbo.config.spring.ReferenceBean;
import org.apache.dubbo.config.spring.reference.ReferenceBeanBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import world.willfrog.alphafrogmicro.asset.idl.offexchange.OffExchangeAssetService;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.OnExchangeAssetCoreService;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.OnExchangeIndexCalendarService;
import world.willfrog.alphafrogmicro.common.lane.DualSubscribeSupport;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticFundService;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticIndexService;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticListedAssetService;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticStockService;

/**
 * 股票、基金、指数、场内资产在检测到生产注册中心地址时同时订阅 {@code beta}
 * 与 {@code production}，外层集群名写在这两份注册中心对象上。
 * 需求 09 之前股票只订阅 beta，和其他三类不一致，这次一并补齐。
 */
@Configuration(proxyBeanMethods = false)
public class MarketDataRpcConfiguration {

    @Bean
    public ReferenceBean<DomesticStockService> marketDomesticStockService(Environment environment) {
        return dualSubscribe(DomesticStockService.class, environment);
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

    /**
     * 申万行业成分查询：需求 09 起由合并后的场内资产服务提供。
     * 工具层原先通过 MyBatis 直连 alphafrog_index_sw_member 表，改为走这个 Dubbo 引用后，
     * 编排服务不再需要扫描指数服务的 DAO 包。
     */
    @Bean
    public ReferenceBean<OnExchangeIndexCalendarService> marketOnExchangeIndexCalendarService(Environment environment) {
        return dualSubscribe(OnExchangeIndexCalendarService.class, environment);
    }

    @Bean
    public ReferenceBean<OnExchangeAssetCoreService> marketOnExchangeAssetCoreService(Environment environment) {
        return dualSubscribe(OnExchangeAssetCoreService.class, environment);
    }

    @Bean
    public ReferenceBean<OffExchangeAssetService> marketOffExchangeAssetService(Environment environment) {
        return dualSubscribe(OffExchangeAssetService.class, environment);
    }

    private static <T> ReferenceBean<T> dualSubscribe(Class<T> serviceType, Environment environment) {
        ReferenceBeanBuilder builder = new ReferenceBeanBuilder().setInterface(serviceType);
        if (DualSubscribeSupport.enabled(environment)) {
            builder.setRegistry(DualSubscribeSupport.REGISTRY_IDS);
        }
        return builder.build();
    }
}
