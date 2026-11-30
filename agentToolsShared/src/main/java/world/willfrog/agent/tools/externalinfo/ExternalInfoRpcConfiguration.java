package world.willfrog.agent.tools.externalinfo;

import org.apache.dubbo.config.spring.ReferenceBean;
import org.apache.dubbo.config.spring.reference.ReferenceBeanBuilder;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import world.willfrog.alphafrogmicro.common.lane.DualSubscribeSupport;
import world.willfrog.alphafrogmicro.externalinfo.idl.ExternalInfoDubboService;

/**
 * RAG 和搜索共用一份外部资讯引用。进程配了生产注册中心地址时同时订阅
 * {@code beta} 与 {@code production}；单注册中心部署不写编号。
 * 依赖检查按 ExternalInfoDubboService 寻找唯一引用。
 */
@Configuration(proxyBeanMethods = false)
public class ExternalInfoRpcConfiguration {

    @Bean
    public ReferenceBean<ExternalInfoDubboService> externalInfoDubboService(Environment environment) {
        ReferenceBeanBuilder builder = new ReferenceBeanBuilder().setInterface(ExternalInfoDubboService.class);
        builder.setTimeout(60000);
        builder.setRetries(0);
        if (DualSubscribeSupport.enabled(environment)) {
            builder.setRegistry(DualSubscribeSupport.REGISTRY_IDS);
        }
        return builder.build();
    }
}
