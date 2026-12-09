package world.willfrog.sandbox;

import javax.sql.DataSource;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 网关没有数据库业务，主类显式排除了 DataSource 自动配置。这个测试在没有任何
 * datasource url 的环境下加载完整应用上下文：以后 agentPlatformShared 的依赖变化
 * 再把 spring-jdbc 带进来触发自动配置时，这里会先失败。
 *
 * 网关不再有 Dubbo 消费方引用——原先的 Run 持久
 * 资格回查服务已删除，那时为了让注册中心为 N/A 的离线上下文能启动而配置的
 * 直连 URL 属性也一并删除；现在离线加载只需要关掉提供方面与 consumer check。
 */
@SpringBootTest(properties = {
        "dubbo.registry.address=N/A",
        "dubbo.protocol.port=-1",
        "dubbo.consumer.check=false",
        "logging.config=classpath:logback-test.xml",
})
class PythonSandboxGatewayApplicationContextTest {

    @Autowired(required = false)
    private DataSource dataSource;

    @Test
    void contextStartsWithoutADataSourceUrl() {
        assertThat(dataSource).isNull();
    }
}
