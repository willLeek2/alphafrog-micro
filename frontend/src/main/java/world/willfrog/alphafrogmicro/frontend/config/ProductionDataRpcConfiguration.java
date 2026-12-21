package world.willfrog.alphafrogmicro.frontend.config;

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
import world.willfrog.alphafrogmicro.externalinfo.idl.ExternalInfoDubboService;

/**
 * 页面资讯、股票、指数、基金、场内资产在检测到生产注册中心地址时同时订阅 {@code beta}
 * 与 {@code production}。页面基金与场内资产页基金仍是两份引用，超时保持原值。
 * 股票引用原先由控制器上的 {@code @DubboReference(timeout = 35000)} 直接创建，迁到这里
 * 是为了和其他页面引用一样走 {@link DualSubscribeSupport} 双订阅。
 */
@Configuration(proxyBeanMethods = false)
public class ProductionDataRpcConfiguration {

    @Bean
    public ReferenceBean<ExternalInfoDubboService> marketNewsExternalInfoService(Environment environment) {
        return reference(ExternalInfoDubboService.class, environment, null, null);
    }

    @Bean
    public ReferenceBean<DomesticStockService> domesticPageStockService(Environment environment) {
        // 与原先控制器上的 @DubboReference(timeout = 35000) 保持同样的超时，不改调用方的等待时长
        return reference(DomesticStockService.class, environment, 35000, null);
    }

    @Bean
    public ReferenceBean<DomesticIndexService> domesticPageIndexService(Environment environment) {
        return reference(DomesticIndexService.class, environment, null, null);
    }

    @Bean
    public ReferenceBean<DomesticFundService> domesticPageFundService(Environment environment) {
        return reference(DomesticFundService.class, environment, null, null);
    }

    @Bean
    public ReferenceBean<DomesticListedAssetService> listedAssetService(Environment environment) {
        return reference(DomesticListedAssetService.class, environment, 35000, null);
    }

    @Bean
    public ReferenceBean<DomesticFundService> listedAssetFundService(Environment environment) {
        return reference(DomesticFundService.class, environment, 35000, null);
    }

    private static <T> ReferenceBean<T> reference(
            Class<T> serviceType, Environment environment, Integer timeout, Integer retries) {
        ReferenceBeanBuilder builder = new ReferenceBeanBuilder().setInterface(serviceType);
        if (timeout != null) {
            builder.setTimeout(timeout);
        }
        if (retries != null) {
            builder.setRetries(retries);
        }
        if (DualSubscribeSupport.enabled(environment)) {
            builder.setRegistry(DualSubscribeSupport.REGISTRY_IDS);
        }
        return builder.build();
    }
}
