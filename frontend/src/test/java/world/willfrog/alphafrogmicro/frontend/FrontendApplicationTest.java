package world.willfrog.alphafrogmicro.frontend;

import org.junit.jupiter.api.Test;
import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.ComponentScan;
import org.springframework.context.annotation.FilterType;
import world.willfrog.alphafrogmicro.frontend.service.debug.AuthObservabilityProperties;

@SpringBootTest(
        classes = FrontendApplicationTest.TestFrontendApplication.class,
        webEnvironment = SpringBootTest.WebEnvironment.MOCK,
        properties = {
                "DB_RW_URL=jdbc:postgresql://127.0.0.1:5432/alphafrog_test",
                "DB_RW_USER=alphafrog",
                "DB_RW_PASSWORD=alphafrog",
                "AF_DB_MAIN_HOST=127.0.0.1",
                "AF_DB_MAIN_PORT=5432",
                "AF_DB_MAIN_DATABASE=alphafrog_test",
                "AF_DB_MAIN_USER=alphafrog",
                "AF_DB_MAIN_PASSWORD=alphafrog",
                "AF_CONFIG_NACOS_ENABLED=false",
                "alphafrog.config.nacos.enabled=false",
                "spring.rabbitmq.listener.simple.auto-startup=false",
                "spring.rabbitmq.listener.direct.auto-startup=false",
                "alphafrog.fetch-control.scheduling.enabled=false",
                "spring.data.redis.host=127.0.0.1",
                "spring.data.redis.port=6379",
                "spring.data.redis.password=Excited1s",
                "spring.autoconfigure.exclude=" +
                        "org.apache.dubbo.spring.boot.autoconfigure.DubboAutoConfiguration," +
                        "org.apache.dubbo.spring.boot.autoconfigure.DubboRelaxedBindingAutoConfiguration," +
                        "org.apache.dubbo.spring.boot.autoconfigure.DubboRelaxedBinding2AutoConfiguration," +
                        "org.apache.dubbo.spring.boot.autoconfigure.DubboListenerAutoConfiguration",
                "dubbo.consumer.check=false",
                "dubbo.enabled=false",
                "dubbo.registry.address=N/A",
                "dubbo.registry.register=false",
                "dubbo.application.qos-enable=false"
        }
)
class FrontendApplicationTest {

    @Test
    void contextLoads() {
    }

    @SpringBootConfiguration
    @EnableAutoConfiguration
    @ComponentScan(basePackages = {
            "world.willfrog.alphafrogmicro.frontend",
            "world.willfrog.alphafrogmicro.common",
            "world.willfrog.agent.platform.capability"
    }, excludeFilters = @ComponentScan.Filter(type = FilterType.ASSIGNABLE_TYPE, classes = FrontendApplication.class))
    @EnableConfigurationProperties(AuthObservabilityProperties.class)
    @MapperScan({
            "world.willfrog.alphafrogmicro.common.dao.user",
            "world.willfrog.alphafrogmicro.common.dao.agent",
            "world.willfrog.alphafrogmicro.common.dao.config"
    })
    static class TestFrontendApplication {
    }
}
