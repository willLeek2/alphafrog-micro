package world.willfrog.externalinfo.config;

import com.zaxxer.hikari.HikariDataSource;

import javax.sql.DataSource;
import java.util.Objects;

/**
 * 持有知识库专用连接池，自身不实现 {@link DataSource}。
 *
 * <p>连接池绝不能注册成 {@link DataSource} 类型的 Spring 对象：一旦注册，
 * Spring Boot 会认为"已经有数据源"而不再创建主库连接池，主库的全部读写都会失效。
 * 包一层 holder 之后容器里仍然只有主库这一个 {@link DataSource}。</p>
 *
 * <p>未配置知识库数据源（host 为空）时返回不持有连接池的 holder，
 * 此时 {@link #hasDataSource()} 为 false，任何方法都不会创建连接。</p>
 */
public final class RagDataSourceHolder implements AutoCloseable {

    private final HikariDataSource dataSource;

    private RagDataSourceHolder(HikariDataSource dataSource) {
        this.dataSource = dataSource;
    }

    /** 未配置知识库数据源时的空 holder：不持有连接池，close() 为空操作。 */
    public static RagDataSourceHolder empty() {
        return new RagDataSourceHolder(null);
    }

    public static RagDataSourceHolder of(HikariDataSource dataSource) {
        return new RagDataSourceHolder(Objects.requireNonNull(dataSource, "rag data source"));
    }

    /** 是否持有独立连接池。 */
    public boolean hasDataSource() {
        return dataSource != null;
    }

    /** 知识库专用连接池；未配置独立数据源时不可调用。 */
    public DataSource getDataSource() {
        if (dataSource == null) {
            throw new IllegalStateException("知识库独立数据源未配置（alphafrog.datasource.rag.host 为空）");
        }
        return dataSource;
    }

    @Override
    public void close() {
        if (dataSource != null) {
            dataSource.close();
        }
    }
}
