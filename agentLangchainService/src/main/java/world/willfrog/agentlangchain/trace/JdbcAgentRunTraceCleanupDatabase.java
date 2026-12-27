package world.willfrog.agentlangchain.trace;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

/**
 * 运行轨迹到期清理的 JDBC 实现：在一条专用连接上持有会话级咨询锁，每批一个独立短事务。
 *
 * <p>清理 SQL 只在本实现里：只按 {@code (expires_at, id)} 索引定位到期行，分别操作
 * {@code alphafrog_agent_run_trace_detail} 与 {@code alphafrog_agent_run_trace_event}，
 * 不触碰运行表、不清除轨迹不完整标记。专用连接由本实现自行获取和关闭，不参与 Spring 事务也不复用 MyBatis 会话，
 * 这样会话级咨询锁与每批独立提交都落在同一条物理连接上。</p>
 */
@Component
@Slf4j
public class JdbcAgentRunTraceCleanupDatabase implements AgentRunTraceCleanupDatabase {

    /** 尝试获取会话级咨询锁；返回 true 表示拿到，false 表示被其他会话占用。 */
    static final String SQL_TRY_LOCK = "SELECT pg_try_advisory_lock(?)";

    /** 释放当前会话持有的咨询锁。 */
    static final String SQL_UNLOCK = "SELECT pg_advisory_unlock(?)";

    /**
     * 按 {@code (expires_at, id)} 索引定位并删除一批到期行。
     * 子查询走索引有序取主键，只操作长期明细表本身。
     */
    static final String SQL_DELETE_DUE_BATCH =
            "DELETE FROM alphafrog_agent_run_trace_detail WHERE id IN ("
                    + "SELECT id FROM alphafrog_agent_run_trace_detail "
                    + "WHERE expires_at < CURRENT_TIMESTAMP "
                    + "ORDER BY expires_at ASC, id ASC LIMIT ?)";

    /** 统计剩余到期行数，条件与删除批次一致。 */
    static final String SQL_COUNT_DUE =
            "SELECT COUNT(*) FROM alphafrog_agent_run_trace_detail "
                    + "WHERE expires_at < CURRENT_TIMESTAMP";

    /**
     * 按 {@code (expires_at, id)} 索引定位并删除一批归档事件到期行。
     * 形状与长期明细删除语句相同，只换表名。
     */
    static final String SQL_DELETE_ARCHIVE_EVENT_DUE_BATCH =
            "DELETE FROM alphafrog_agent_run_trace_event WHERE id IN ("
                    + "SELECT id FROM alphafrog_agent_run_trace_event "
                    + "WHERE expires_at < CURRENT_TIMESTAMP "
                    + "ORDER BY expires_at ASC, id ASC LIMIT ?)";

    /** 统计归档事件剩余到期行数，条件与删除批次一致。 */
    static final String SQL_COUNT_ARCHIVE_EVENT_DUE =
            "SELECT COUNT(*) FROM alphafrog_agent_run_trace_event "
                    + "WHERE expires_at < CURRENT_TIMESTAMP";

    private final DataSource dataSource;

    public JdbcAgentRunTraceCleanupDatabase(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    @Override
    public Session openLockedSession(long lockKey) {
        Connection connection;
        try {
            connection = dataSource.getConnection();
        } catch (SQLException failure) {
            throw new IllegalStateException("获取运行轨迹清理数据库连接失败", failure);
        }
        if (connection == null) {
            throw new IllegalStateException("获取运行轨迹清理数据库连接失败：数据源返回空连接");
        }
        try {
            if (!tryAcquireLock(connection, lockKey)) {
                // 拿不到锁由调用方记 debug 并跳过；这里先关闭连接，不能把连接留到泄漏。
                closeConnectionQuietly(connection);
                return null;
            }
            return new JdbcSession(connection, lockKey);
        } catch (SQLException failure) {
            closeConnectionQuietly(connection);
            throw new IllegalStateException("获取运行轨迹清理咨询锁失败", failure);
        } catch (RuntimeException failure) {
            closeConnectionQuietly(connection);
            throw failure;
        }
    }

    private static boolean tryAcquireLock(Connection connection, long lockKey) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement(SQL_TRY_LOCK)) {
            statement.setLong(1, lockKey);
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) {
                    throw new SQLException("pg_try_advisory_lock 未返回结果");
                }
                return result.getBoolean(1);
            }
        }
    }

    /**
     * 把配置的毫秒超时格式化成 PostgreSQL 时间字面量：整秒写成 {@code 5s}/{@code 30s}，
     * 其余写成 {@code 1500ms}。只接受正数，避免拼接出非法 SQL。
     */
    static String formatTimeout(long timeoutMs) {
        if (timeoutMs <= 0) {
            throw new IllegalArgumentException("超时毫秒数必须大于 0");
        }
        if (timeoutMs % 1000L == 0) {
            return (timeoutMs / 1000L) + "s";
        }
        return timeoutMs + "ms";
    }

    private static void closeConnectionQuietly(Connection connection) {
        if (connection == null) {
            return;
        }
        try {
            connection.close();
        } catch (SQLException ignored) {
            // 关闭失败不覆盖本轮清理结果；连接会话结束时会话级咨询锁由数据库自动释放。
        }
    }

    /** 一条物理连接上的清理会话；close 时先尽力解锁再关闭连接。 */
    private final class JdbcSession implements Session {

        private final Connection connection;
        private final long lockKey;

        private JdbcSession(Connection connection, long lockKey) {
            this.connection = connection;
            this.lockKey = lockKey;
        }

        @Override
        public long deleteDueBatch(int batchSize, long lockTimeoutMs, long statementTimeoutMs) {
            return deleteDueBatch(SQL_DELETE_DUE_BATCH, "删除到期运行轨迹明细批次失败",
                    batchSize, lockTimeoutMs, statementTimeoutMs);
        }

        @Override
        public long countDue(long lockTimeoutMs, long statementTimeoutMs) {
            return countDue(SQL_COUNT_DUE, "统计剩余到期运行轨迹明细行数失败",
                    "countDue", lockTimeoutMs, statementTimeoutMs);
        }

        @Override
        public long deleteArchiveEventDueBatch(int batchSize, long lockTimeoutMs, long statementTimeoutMs) {
            return deleteDueBatch(SQL_DELETE_ARCHIVE_EVENT_DUE_BATCH, "删除到期运行事件归档批次失败",
                    batchSize, lockTimeoutMs, statementTimeoutMs);
        }

        @Override
        public long countArchiveEventDue(long lockTimeoutMs, long statementTimeoutMs) {
            return countDue(SQL_COUNT_ARCHIVE_EVENT_DUE, "统计剩余到期运行事件归档行数失败",
                    "countArchiveEventDue", lockTimeoutMs, statementTimeoutMs);
        }

        private long deleteDueBatch(String sql, String failureMessage,
                                    int batchSize, long lockTimeoutMs, long statementTimeoutMs) {
            if (batchSize <= 0) {
                throw new IllegalArgumentException("batchSize 必须大于 0");
            }
            try {
                beginBatchTransaction(lockTimeoutMs, statementTimeoutMs);
                int deleted;
                try (PreparedStatement statement = connection.prepareStatement(sql)) {
                    statement.setInt(1, batchSize);
                    deleted = statement.executeUpdate();
                }
                connection.commit();
                return deleted;
            } catch (SQLException failure) {
                rollbackQuietly();
                throw new IllegalStateException(failureMessage, failure);
            } catch (RuntimeException failure) {
                rollbackQuietly();
                throw failure;
            }
        }

        private long countDue(String sql, String failureMessage, String operation,
                              long lockTimeoutMs, long statementTimeoutMs) {
            try {
                beginBatchTransaction(lockTimeoutMs, statementTimeoutMs);
                long due;
                try (PreparedStatement statement = connection.prepareStatement(sql);
                     ResultSet result = statement.executeQuery()) {
                    if (!result.next()) {
                        throw new SQLException(operation + " 未返回结果");
                    }
                    due = result.getLong(1);
                }
                connection.commit();
                return due;
            } catch (SQLException failure) {
                rollbackQuietly();
                throw new IllegalStateException(failureMessage, failure);
            } catch (RuntimeException failure) {
                rollbackQuietly();
                throw failure;
            }
        }

        /** 开启一个独立事务并设置只在本事务生效的锁等待与语句超时。 */
        private void beginBatchTransaction(long lockTimeoutMs, long statementTimeoutMs) throws SQLException {
            String lockTimeout = formatTimeout(lockTimeoutMs);
            String statementTimeout = formatTimeout(statementTimeoutMs);
            connection.setAutoCommit(false);
            try (Statement statement = connection.createStatement()) {
                statement.execute("SET LOCAL lock_timeout = '" + lockTimeout + "'");
                statement.execute("SET LOCAL statement_timeout = '" + statementTimeout + "'");
            }
        }

        private void rollbackQuietly() {
            try {
                connection.rollback();
            } catch (SQLException ignored) {
                // 连接已断开或自动提交已开启时回滚会失败；错误已经准备上报，这里不覆盖原因。
            }
        }

        @Override
        public void close() {
            try {
                restoreAutoCommit();
                unlockQuietly();
            } finally {
                closeConnectionQuietly(connection);
            }
        }

        /** 恢复自动提交状态，避免连接关闭前的显式解锁落在一个残留事务里。 */
        private void restoreAutoCommit() {
            try {
                if (!connection.getAutoCommit()) {
                    connection.rollback();
                    connection.setAutoCommit(true);
                }
            } catch (SQLException ignored) {
                // 连接状态异常时仍继续尝试显式解锁并关闭连接。
            }
        }

        private void unlockQuietly() {
            try (PreparedStatement statement = connection.prepareStatement(SQL_UNLOCK)) {
                statement.setLong(1, lockKey);
                statement.execute();
            } catch (SQLException | RuntimeException failure) {
                log.warn("释放运行轨迹清理咨询锁失败，关闭连接时会话级锁将由数据库自动释放: lockKey={} error={}",
                        lockKey, failure.getClass().getSimpleName());
            }
        }
    }
}
