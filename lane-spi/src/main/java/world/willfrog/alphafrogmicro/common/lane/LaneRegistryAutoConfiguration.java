package world.willfrog.alphafrogmicro.common.lane;

import org.apache.dubbo.config.RegistryConfig;
import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.context.annotation.Bean;

/** 在引用刷新前登记注册中心 default 与双订阅外层集群名的后处理器。 */
@AutoConfiguration
@ConditionalOnClass(RegistryConfig.class)
public class LaneRegistryAutoConfiguration {

    @Bean
    public static RegistryDefaultFlagPostProcessor registryDefaultFlagPostProcessor() {
        return new RegistryDefaultFlagPostProcessor();
    }
}
