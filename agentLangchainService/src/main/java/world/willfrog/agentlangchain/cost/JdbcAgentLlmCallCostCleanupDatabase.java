package world.willfrog.agentlangchain.cost;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.OffsetDateTime;

/**
 * 模型调用成本到期清理的 JDBC 实现：在一条专用连接上持有会话级咨询锁，每批一个独立短事务。
 *
 * <p>每批先 {@code INSERT ... ON CONFLICT (record_id) DO NOTHING} 写入归档表，再按归档表已有
 * {@code record_id} 且 {@code called_at < cutoff} 删除原表行。插入失败则回滚本批，不删除原行。</p>
 */
@Component
@Slf4j
public class JdbcAgentLlmCallCostCleanupDatabase implements AgentLlmCallCostCleanupDatabase {

    static final String SQL_TRY_LOCK = "SELECT pg_try_advisory_lock(?)";
    static final String SQL_UNLOCK = "SELECT pg_advisory_unlock(?)";

    static final String SQL_INSERT_ARCHIVE =
            "INSERT INTO alphafrog_agent_run_llm_call_cost_archive ("
                    + "id, record_id, run_id, user_id, trace_id, request_id, endpoint_name, model_name, "
                    + "phase, todo_id, input_tokens, output_tokens, cached_tokens, price_version, price_unit, "
                    + "input_unit_price, output_unit_price, cached_input_unit_price, "
                    + "provider_actual_cost, provider_upstream_cost, provider_cache_discount, is_byok, "
                    + "cost_amount, cost_source, billing_status, currency, called_at, attempt_count, "
                    + "error_message, created_at, ext, archived_at) "
                    + "SELECT id, record_id, run_id, user_id, trace_id, request_id, endpoint_name, model_name, "
                    + "phase, todo_id, input_tokens, output_tokens, cached_tokens, price_version, price_unit, "
                    + "input_unit_price, output_unit_price, cached_input_unit_price, "
                    + "provider_actual_cost, provider_upstream_cost, provider_cache_discount, is_byok, "
                    + "cost_amount, cost_source, billing_status, currency, called_at, attempt_count, "
                    + "error_message, created_at, ext, CURRENT_TIMESTAMP "
                    + "FROM alphafrog_agent_run_llm_call_cost "
                    + "WHERE called_at < ? "
                    + "ORDER BY called_at ASC, id ASC LIMIT ? "
                    + "ON CONFLICT (record_id) DO NOTHING";

    static final String SQL_DELETE_DUE_BATCH =
            "DELETE FROM alphafrog_agent_run_llm_call_cost WHERE id IN ("
                    + "SELECT c.id FROM alphafrog_agent_run_llm_call_cost c "
                    + "WHERE c.called_at < ? "
                    + "AND EXISTS ("
                    + "SELECT 1 FROM alphafrog_agent_run_llm_call_cost_archive a "
                    + "WHERE a.record_id = c.record_id) "
                    + "ORDER BY c.called_at ASC, c.id ASC LIMIT ?)";

    static final String SQL_COUNT_DUE =
            "SELECT COUNT(*) FROM alphafrog_agent_run_llm_call_cost WHERE called_at < ?";

    private final DataSource dataSource;

    public JdbcAgentLlmCallCostCleanupDatabase(DataSource dataSource) {
        this.dataSource = dataSource;
    }

    @Override
    public Session openLockedSession(long lockKey) {
        Connection connection;
        try {
            connection = dataSource.getConnection();
        } catch (SQLException failure) {
            throw new IllegalStateException("获取模型调用成本清理数据库连接失败", failure);
        }
        if (connection == null) {
            throw new IllegalStateException("获取模型调用成本清理数据库连接失败：数据源返回空连接");
        }
        try {
            if (!tryAcquireLock(connection, lockKey)) {
                closeConnectionQuietly(connection);
                return null;
            }
            return new JdbcSession(connection, lockKey);
        } catch (SQLException failure) {
            closeConnectionQuietly(connection);
            throw new IllegalStateException("获取模型调用成本清理咨询锁失败", failure);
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
            // 关闭失败不覆盖本轮清理结果。
        }
    }

    private final class JdbcSession implements Session {

        private final Connection connection;
        private final long lockKey;

        private JdbcSession(Connection connection, long lockKey) {
            this.connection = connection;
            this.lockKey = lockKey;
        }

        @Override
        public long archiveAndDeleteDueBatch(OffsetDateTime cutoff,
                                             int batchSize,
                                             long lockTimeoutMs,
                                             long statementTimeoutMs) {
            if (batchSize <= 0) {
                throw new IllegalArgumentException("batchSize 必须大于 0");
            }
            if (cutoff == null) {
                throw new IllegalArgumentException("cutoff 不能为空");
            }
            try {
                beginBatchTransaction(lockTimeoutMs, statementTimeoutMs);
                try (PreparedStatement archive = connection.prepareStatement(SQL_INSERT_ARCHIVE)) {
                    archive.setObject(1, cutoff);
                    archive.setInt(2, batchSize);
                    archive.executeUpdate();
                }
                int deleted;
                try (PreparedStatement delete = connection.prepareStatement(SQL_DELETE_DUE_BATCH)) {
                    delete.setObject(1, cutoff);
                    delete.setInt(2, batchSize);
                    deleted = delete.executeUpdate();
                }
                connection.commit();
                return deleted;
            } catch (SQLException failure) {
                rollbackQuietly();
                throw new IllegalStateException("归档并删除到期模型调用成本批次失败", failure);
            } catch (RuntimeException failure) {
                rollbackQuietly();
                throw failure;
            }
        }

        @Override
        public long countDue(OffsetDateTime cutoff, long lockTimeoutMs, long statementTimeoutMs) {
            if (cutoff == null) {
                throw new IllegalArgumentException("cutoff 不能为空");
            }
            try {
                beginBatchTransaction(lockTimeoutMs, statementTimeoutMs);
                long due;
                try (PreparedStatement statement = connection.prepareStatement(SQL_COUNT_DUE)) {
                    statement.setObject(1, cutoff);
                    try (ResultSet result = statement.executeQuery()) {
                        if (!result.next()) {
                            throw new SQLException("countDue 未返回结果");
                        }
                        due = result.getLong(1);
                    }
                }
                connection.commit();
                return due;
            } catch (SQLException failure) {
                rollbackQuietly();
                throw new IllegalStateException("统计剩余到期模型调用成本行数失败", failure);
            } catch (RuntimeException failure) {
                rollbackQuietly();
                throw failure;
            }
        }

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
                // 错误已经准备上报，这里不覆盖原因。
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
                log.warn("释放模型调用成本清理咨询锁失败，关闭连接时会话级锁将由数据库自动释放: lockKey={} error={}",
                        lockKey, failure.getClass().getSimpleName());
            }
        }
    }
}
