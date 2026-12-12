package world.willfrog.alphafrogmicro.common.config.nacos;

import org.springframework.boot.autoconfigure.AutoConfiguration;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.context.annotation.Bean;

/**
 * 向容器提供唯一的进程内 Nacos 配置快照。
 *
 * <p>编排服务只扫描 {@code world.willfrog.agentlangchain} / {@code agent.platform} /
 * {@code agent.tools}；外部信息、取数、管理后台只扫描各自的包。
 * 同包 {@code @Component} 不会随着 {@code @Import(NacosConfigBridge.class)} 进入容器，
 * 因此这里用 Spring Boot 自动配置注册 {@link NacosMemoryConfigs}。</p>
 */
@AutoConfiguration
public class NacosMemoryConfigsAutoConfiguration {

    @Bean
    @ConditionalOnMissingBean
    public NacosMemoryConfigs nacosMemoryConfigs() {
        return new NacosMemoryConfigs();
    }
}
