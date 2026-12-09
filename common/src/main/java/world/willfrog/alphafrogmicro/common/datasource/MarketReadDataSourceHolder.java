package world.willfrog.alphafrogmicro.common.datasource;

import com.zaxxer.hikari.HikariDataSource;

import javax.sql.DataSource;
import java.util.Objects;

/**
 * 持有行情只读连接池，自身不实现 {@link DataSource}。
 * 打开行情只读开关后，Spring 容器里仍然只有主库这一个 {@link DataSource}，
 * 健康检查、事务管理和持久层自动装配不会再看到两个候选。
 */
public final class MarketReadDataSourceHolder implements AutoCloseable {

    private final HikariDataSource dataSource;

    public MarketReadDataSourceHolder(HikariDataSource dataSource) {
        this.dataSource = Objects.requireNonNull(dataSource, "market-read data source");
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
