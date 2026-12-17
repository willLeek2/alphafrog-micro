package world.willfrog.alphafrogmicro.domestic.fetch.config;

import com.zaxxer.hikari.HikariDataSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Condition;
import org.springframework.context.annotation.ConditionContext;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.core.type.AnnotatedTypeMetadata;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;

/**
 * 知识库独立数据源装配。
 *
 * <p>配置了 {@code alphafrog.datasource.rag.host} 时，知识库 DAO 通过
 * {@code ragJdbcTemplate} 走独立 Hikari 连接池；host 为空时知识库继续用主库，
 * 不新建连接池。知识库连接池包在 {@link RagDataSourceHolder} 里而不是直接注册成
 * {@link DataSource}，这样主库连接池、MyBatis 和主库写入都不会受影响。</p>
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(RagDataSourceProperties.class)
public class RagDataSourceConfiguration {

    /** 知识库专用连接池的名字。 */
    private static final String RAG_POOL_NAME = "alphafrog-rag";

    /**
     * 主库 JdbcTemplate。这里必须显式声明并标 {@code @Primary}：
     * Spring Boot 的 {@code JdbcTemplateConfiguration} 只要发现容器里已有任何一个
     * {@code JdbcOperations} 类型的 Bean，就整体不再自动装配主库的 jdbcTemplate；
     * 下面的 ragJdbcTemplate 本身也是 JdbcTemplate，会触发这条开关，
     * 所以主库那个必须由我们自己补上并标为主候选，
     * 否则所有按类型注入无限定符 jdbcTemplate 的组件会拿不到主库模板或拿错对象。
     */
    @Bean
    @Primary
    public JdbcTemplate jdbcTemplate(DataSource dataSource) {
        return new JdbcTemplate(dataSource);
    }

    /**
     * 知识库专用连接池。
     *
     * <p>这个池绝不能注册成 {@link DataSource} 类型的 Bean（陷阱）：
     * {@code DataSourceAutoConfiguration} 只在容器里没有 DataSource 时才创建主库连接池，
     * 多出第二个 DataSource 会让主库连接池不再创建，MyBatis 和全部主库写入一起失效，
     * 所以池包在 {@link RagDataSourceHolder} 里暴露。
     * 建池必须用无参构造加 setter 的懒启动写法：
     * {@code new HikariDataSource(HikariConfig)} 有参构造会在建 Bean 时立刻发起连接，
     * 无参构造只记录参数，首次取连接才真正建池。</p>
     */
    @Bean(name = "ragDataSourceHolder", destroyMethod = "close")
    @Conditional(RagDataSourceEnabledCondition.class)
    public RagDataSourceHolder ragDataSourceHolder(RagDataSourceProperties properties) {
        properties.validateRequired();
        HikariDataSource hikariDataSource = new HikariDataSource();
        hikariDataSource.setPoolName(RAG_POOL_NAME);
        hikariDataSource.setJdbcUrl(properties.jdbcUrl());
        hikariDataSource.setUsername(properties.getUser());
        hikariDataSource.setPassword(properties.getPassword());
        hikariDataSource.setMaximumPoolSize(5);
        hikariDataSource.setConnectionTimeout(3000L);
        return new RagDataSourceHolder(hikariDataSource);
    }

    /**
     * 知识库 DAO 用的 JdbcTemplate：配置了 host 就用独立池，
     * host 没配（容器里没有 holder）就沿用主库 DataSource，绝不额外建池。
     */
    @Bean
    public JdbcTemplate ragJdbcTemplate(DataSource dataSource, ObjectProvider<RagDataSourceHolder> holderProvider) {
        RagDataSourceHolder holder = holderProvider.getIfAvailable();
        return new JdbcTemplate(holder != null ? holder.dataSource() : dataSource);
    }

    /**
     * 只有 {@code alphafrog.datasource.rag.host} 配置了非空白值才装配知识库连接池。
     */
    public static class RagDataSourceEnabledCondition implements Condition {

        @Override
        public boolean matches(ConditionContext context, AnnotatedTypeMetadata metadata) {
            String host = context.getEnvironment().getProperty("alphafrog.datasource.rag.host");
            return host != null && !host.isBlank();
        }
    }
}
