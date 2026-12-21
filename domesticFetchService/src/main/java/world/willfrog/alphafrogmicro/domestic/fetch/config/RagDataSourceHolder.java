package world.willfrog.alphafrogmicro.domestic.fetch.config;

import com.zaxxer.hikari.HikariDataSource;

import javax.sql.DataSource;
import java.util.Objects;

/**
 * 持有知识库专用连接池，自身不实现 {@link DataSource}。
 *
 * <p>Spring Boot 的 {@code DataSourceAutoConfiguration} 只在容器里没有任何
 * {@link DataSource} 类型 Bean 时才创建主库连接池；如果直接把知识库连接池注册成
 * {@link DataSource}，主库连接池就不再创建，MyBatis 和全部主库写入会一起失效。
 * 用这个包装类把池藏起来，容器里始终只有一个 {@link DataSource} 候选（主库）。</p>
 */
public final class RagDataSourceHolder implements AutoCloseable {

    private final HikariDataSource dataSource;

    public RagDataSourceHolder(HikariDataSource dataSource) {
        this.dataSource = Objects.requireNonNull(dataSource, "rag data source");
    }

    public DataSource dataSource() {
        return dataSource;
    }

    public HikariDataSource hikariDataSource() {
        return dataSource;
    }

    @Override
    public void close() {
        dataSource.close();
    }
}
