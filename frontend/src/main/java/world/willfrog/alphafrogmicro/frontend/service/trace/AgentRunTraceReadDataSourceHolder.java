package world.willfrog.alphafrogmicro.frontend.service.trace;

import com.zaxxer.hikari.HikariDataSource;
import jakarta.annotation.PreDestroy;

import java.sql.Connection;
import java.sql.SQLException;

/**
 * 运行轨迹专用 Hikari 只读池。首次查询时当场建池，配置缺失或建连失败不影响进程启动。
 */
public class AgentRunTraceReadDataSourceHolder implements AutoCloseable {

    static final String POOL_NAME = "alphafrog-agent-trace-read";

    private final AgentRunTraceReadProperties properties;
    private final Object lock = new Object();
    private volatile HikariDataSource dataSource;

    public AgentRunTraceReadDataSourceHolder(AgentRunTraceReadProperties properties) {
        this.properties = properties;
    }

    public Connection getConnection() {
        HikariDataSource pool = ensurePool();
        try {
            return pool.getConnection();
        } catch (SQLException e) {
            throw AgentRunTraceQueryException.readUnavailable("运行轨迹只读连接获取失败");
        } catch (RuntimeException e) {
            throw AgentRunTraceQueryException.readUnavailable("运行轨迹只读连接获取失败");
        }
    }

    HikariDataSource ensurePool() {
        if (isBlank(properties.getUrl())
                || isBlank(properties.getUsername())
                || isBlank(properties.getPassword())) {
            throw AgentRunTraceQueryException.readUnavailable("运行轨迹只读连接未配置");
        }
        HikariDataSource current = dataSource;
        if (current != null) {
            return current;
        }
        synchronized (lock) {
            if (dataSource != null) {
                return dataSource;
            }
            HikariDataSource created = new HikariDataSource();
            try {
                created.setPoolName(POOL_NAME);
                created.setJdbcUrl(properties.getUrl());
                created.setUsername(properties.getUsername());
                created.setPassword(properties.getPassword());
                created.setMaximumPoolSize(5);
                created.setConnectionTimeout(3000L);
                created.setInitializationFailTimeout(-1L);
                created.setReadOnly(true);
                created.setAutoCommit(true);
                dataSource = created;
                return created;
            } catch (RuntimeException e) {
                created.close();
                throw AgentRunTraceQueryException.readUnavailable("运行轨迹只读连接初始化失败");
            }
        }
    }

    @PreDestroy
    @Override
    public void close() {
        HikariDataSource current;
        synchronized (lock) {
            current = dataSource;
            dataSource = null;
        }
        if (current != null) {
            current.close();
        }
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }
}
