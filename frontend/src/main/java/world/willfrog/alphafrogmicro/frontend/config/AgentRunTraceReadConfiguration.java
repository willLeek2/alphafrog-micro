package world.willfrog.alphafrogmicro.frontend.config;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import world.willfrog.alphafrogmicro.frontend.service.trace.AgentRunTraceReadDataSourceHolder;
import world.willfrog.alphafrogmicro.frontend.service.trace.AgentRunTraceReadProperties;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(AgentRunTraceReadProperties.class)
public class AgentRunTraceReadConfiguration {

    @Bean(destroyMethod = "close")
    public AgentRunTraceReadDataSourceHolder agentRunTraceReadDataSourceHolder(
            AgentRunTraceReadProperties properties) {
        return new AgentRunTraceReadDataSourceHolder(properties);
    }
}
