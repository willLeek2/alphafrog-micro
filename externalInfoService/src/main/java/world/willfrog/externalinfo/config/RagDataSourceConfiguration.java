package world.willfrog.externalinfo.config;

import com.zaxxer.hikari.HikariDataSource;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;

import javax.sql.DataSource;

/**
 * 知识库独立数据源装配。
 *
 * <p>配置了 {@code alphafrog.datasource.rag.host} 时为知识库组件（{@code RagRecordService}）
 * 建独立连接池；host 为空时知识库组件沿用主库数据源，不新建任何连接池。</p>
 *
 * <p>两个 Spring Boot 自动装配陷阱（本类的写法都是为绕开它们）：
 * <ul>
 *   <li>连接池对象绝不能注册成 {@link DataSource} 类型的对象，否则 Spring Boot 会认为
 *       "已经有数据源"而不再创建主库连接池——所以连接池包在 {@link RagDataSourceHolder} 里；</li>
 *   <li>一旦容器里出现任何 {@code JdbcOperations} 对象，Spring Boot 的
 *       {@code JdbcTemplateConfiguration} 就整体不再自动创建主库的 {@code JdbcTemplate}，
 *       {@code MarketNewsService} 这类按类型注入的主库消费者会被悄悄接到知识库那个上面——
 *       所以主库的 {@code jdbcTemplate} 必须在这里显式声明并标 {@code @Primary}。</li>
 * </ul></p>
 */
@Configuration
@EnableConfigurationProperties(RagDataSourceProperties.class)
public class RagDataSourceConfiguration {

    public static final String HOLDER_BEAN_NAME = "ragDataSourceHolder";
    public static final String RAG_JDBC_TEMPLATE_BEAN = "ragJdbcTemplate";

    /** 主库 JdbcTemplate：显式声明并标主候选，保证按类型注入的主库消费者拿到的仍是主库。 */
    @Bean
    @Primary
    public JdbcTemplate jdbcTemplate(DataSource dataSource) {
        return new JdbcTemplate(dataSource);
    }

    /**
     * 知识库连接池包装对象。host 为空时返回不持有连接池的空 holder，绝不新建连接池；
     * host 配置了而 user 或 password 为空时启动失败，报错里写明缺的是哪个键。
     */
    @Bean(name = HOLDER_BEAN_NAME, destroyMethod = "close")
    public RagDataSourceHolder ragDataSourceHolder(RagDataSourceProperties properties) {
        if (isBlank(properties.getHost())) {
            return RagDataSourceHolder.empty();
        }
        if (isBlank(properties.getUser())) {
            throw new IllegalStateException(
                    "配置了 alphafrog.datasource.rag.host 时必须同时配置 alphafrog.datasource.rag.user");
        }
        if (isBlank(properties.getPassword())) {
            throw new IllegalStateException(
                    "配置了 alphafrog.datasource.rag.host 时必须同时配置 alphafrog.datasource.rag.password");
        }
        return RagDataSourceHolder.of(buildPool(properties));
    }

    /** 知识库 JdbcTemplate：有独立连接池就绑独立池，否则沿用主库数据源。 */
    @Bean(name = RAG_JDBC_TEMPLATE_BEAN)
    public JdbcTemplate ragJdbcTemplate(DataSource dataSource, RagDataSourceHolder holder) {
        return new JdbcTemplate(holder.hasDataSource() ? holder.getDataSource() : dataSource);
    }

    /**
     * 按合同装配知识库 Hikari 连接池。必须用无参构造加 setter 的懒启动写法：
     * 构造时不建池，首次取连接才真正连接，独立存储服务器的数据库未就绪时不会拖垮服务启动。
     * 不设置只读：知识库组件要回写 oss_url 与 vectorized。
     */
    private static HikariDataSource buildPool(RagDataSourceProperties properties) {
        HikariDataSource dataSource = new HikariDataSource();
        dataSource.setPoolName("alphafrog-rag");
        dataSource.setJdbcUrl("jdbc:postgresql://" + properties.getHost()
                + ":" + properties.getPort() + "/" + properties.getDatabase());
        dataSource.setUsername(properties.getUser());
        dataSource.setPassword(properties.getPassword());
        dataSource.setMaximumPoolSize(5);
        dataSource.setConnectionTimeout(3000);
        return dataSource;
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
