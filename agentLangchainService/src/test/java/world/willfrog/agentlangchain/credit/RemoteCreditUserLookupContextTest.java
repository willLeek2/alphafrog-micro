package world.willfrog.agentlangchain.credit;

import java.util.Map;
import javax.sql.DataSource;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.SqlSessionFactory;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.MapPropertySource;
import world.willfrog.agentlangchain.config.AgentRemoteCreditMapperScan;
import world.willfrog.alphafrogmicro.common.dao.user.UserDao;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

/**
 * 启动只含积分查找的 Spring 上下文，确认 MyBatis 扫描不会再为
 * {@link RemoteCreditUserLookup} 生成第二个对象。
 */
class RemoteCreditUserLookupContextTest {

    @Test
    void contextHasExactlyOneRemoteCreditUserLookup() {
        try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext()) {
            context.getEnvironment().getPropertySources().addFirst(
                    new MapPropertySource("test", Map.of("agent.langchain.provider.enabled", "true")));
            context.register(Slice.class);
            context.refresh();
            Map<String, RemoteCreditUserLookup> lookups = context.getBeansOfType(RemoteCreditUserLookup.class);
            assertThat(lookups).hasSize(1);
            assertThat(lookups.values().iterator().next()).isInstanceOf(UserDaoRemoteCreditUserLookup.class);
        }
    }

    @Configuration
    @Import({AgentRemoteCreditMapperScan.class, UserDaoRemoteCreditUserLookup.class})
    static class Slice {
        @Bean
        UserDao userDao() {
            return mock(UserDao.class);
        }

        @Bean
        SqlSessionFactory sqlSessionFactory() {
            org.apache.ibatis.session.Configuration configuration = new org.apache.ibatis.session.Configuration();
            configuration.setEnvironment(new Environment(
                    "test", new JdbcTransactionFactory(), mock(DataSource.class)));
            return new SqlSessionFactoryBuilder().build(configuration);
        }
    }
}
