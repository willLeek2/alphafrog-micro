package world.willfrog.agentlangchain.trace;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 清理 JDBC 实现测试：用 Mockito 模拟 DataSource、Connection 与 SQL 语句，核对咨询锁的
 * 获取/释放、每批独立事务、{@code SET LOCAL} 超时、只删除长期明细表的 SQL 以及失败回滚。
 * 不启动真实 PostgreSQL 或 Docker。
 */
class JdbcAgentRunTraceCleanupDatabaseTest {

    private static final long LOCK_KEY = 4703537382945934414L;
    private static final String EXPECTED_DELETE_SQL =
            "DELETE FROM alphafrog_agent_run_trace_detail WHERE id IN ("
                    + "SELECT id FROM alphafrog_agent_run_trace_detail "
                    + "WHERE expires_at < CURRENT_TIMESTAMP "
                    + "ORDER BY expires_at ASC, id ASC LIMIT ?)";
    private static final String EXPECTED_COUNT_SQL =
            "SELECT COUNT(*) FROM alphafrog_agent_run_trace_detail "
                    + "WHERE expires_at < CURRENT_TIMESTAMP";
    private static final String EXPECTED_ARCHIVE_DELETE_SQL =
            "DELETE FROM alphafrog_agent_run_trace_event WHERE id IN ("
                    + "SELECT id FROM alphafrog_agent_run_trace_event "
                    + "WHERE expires_at < CURRENT_TIMESTAMP "
                    + "ORDER BY expires_at ASC, id ASC LIMIT ?)";
    private static final String EXPECTED_ARCHIVE_COUNT_SQL =
            "SELECT COUNT(*) FROM alphafrog_agent_run_trace_event "
                    + "WHERE expires_at < CURRENT_TIMESTAMP";

    private final DataSource dataSource = mock(DataSource.class);
    private final Connection connection = mock(Connection.class);
    private final Statement statement = mock(Statement.class);
    private final PreparedStatement lockStatement = mock(PreparedStatement.class);
    private final PreparedStatement unlockStatement = mock(PreparedStatement.class);
    private final PreparedStatement deleteStatement = mock(PreparedStatement.class);
    private final PreparedStatement countStatement = mock(PreparedStatement.class);
    private final ResultSet lockResult = mock(ResultSet.class);
    private final ResultSet countResult = mock(ResultSet.class);

    private final JdbcAgentRunTraceCleanupDatabase database =
            new JdbcAgentRunTraceCleanupDatabase(dataSource);

    @BeforeEach
    void stubDataAccess() throws Exception {
        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.createStatement()).thenReturn(statement);
        when(connection.prepareStatement(anyString())).thenAnswer(invocation -> {
            String sql = invocation.getArgument(0);
            if (JdbcAgentRunTraceCleanupDatabase.SQL_TRY_LOCK.equals(sql)) {
                return lockStatement;
            }
            if (JdbcAgentRunTraceCleanupDatabase.SQL_UNLOCK.equals(sql)) {
                return unlockStatement;
            }
            if (JdbcAgentRunTraceCleanupDatabase.SQL_DELETE_DUE_BATCH.equals(sql)) {
                return deleteStatement;
            }
            if (JdbcAgentRunTraceCleanupDatabase.SQL_COUNT_DUE.equals(sql)) {
                return countStatement;
            }
            if (JdbcAgentRunTraceCleanupDatabase.SQL_DELETE_ARCHIVE_EVENT_DUE_BATCH.equals(sql)) {
                return deleteStatement;
            }
            if (JdbcAgentRunTraceCleanupDatabase.SQL_COUNT_ARCHIVE_EVENT_DUE.equals(sql)) {
                return countStatement;
            }
            throw new IllegalArgumentException("未预期的 SQL: " + sql);
        });
        stubLockResult(true);
    }

    private void stubLockResult(boolean acquired) throws Exception {
        when(lockStatement.executeQuery()).thenReturn(lockResult);
        when(lockResult.next()).thenReturn(true);
        when(lockResult.getBoolean(1)).thenReturn(acquired);
    }

    @Test
    void sqlOnlyTouchesTraceDetailTableAndFiltersByExpiresAt() {
        assertThat(JdbcAgentRunTraceCleanupDatabase.SQL_TRY_LOCK)
                .isEqualTo("SELECT pg_try_advisory_lock(?)");
        assertThat(JdbcAgentRunTraceCleanupDatabase.SQL_UNLOCK)
                .isEqualTo("SELECT pg_advisory_unlock(?)");
        assertThat(JdbcAgentRunTraceCleanupDatabase.SQL_DELETE_DUE_BATCH)
                .isEqualTo(EXPECTED_DELETE_SQL)
                .contains("WHERE expires_at < CURRENT_TIMESTAMP")
                .contains("ORDER BY expires_at ASC, id ASC LIMIT ?");
        assertThat(JdbcAgentRunTraceCleanupDatabase.SQL_COUNT_DUE)
                .isEqualTo(EXPECTED_COUNT_SQL)
                .contains("WHERE expires_at < CURRENT_TIMESTAMP");
        for (String sql : new String[]{
                JdbcAgentRunTraceCleanupDatabase.SQL_DELETE_DUE_BATCH,
                JdbcAgentRunTraceCleanupDatabase.SQL_COUNT_DUE}) {
            assertThat(sql)
                    .doesNotContain("alphafrog_agent_run_event")
                    .doesNotContain("alphafrog_agent_run ")
                    .doesNotContain("alphafrog_agent_run\n");
        }
        assertThat(JdbcAgentRunTraceCleanupDatabase.SQL_DELETE_ARCHIVE_EVENT_DUE_BATCH)
                .isEqualTo(EXPECTED_ARCHIVE_DELETE_SQL)
                .contains("WHERE expires_at < CURRENT_TIMESTAMP")
                .contains("ORDER BY expires_at ASC, id ASC LIMIT ?");
        assertThat(JdbcAgentRunTraceCleanupDatabase.SQL_COUNT_ARCHIVE_EVENT_DUE)
                .isEqualTo(EXPECTED_ARCHIVE_COUNT_SQL)
                .contains("WHERE expires_at < CURRENT_TIMESTAMP");
        assertThat(JdbcAgentRunTraceCleanupDatabase.SQL_DELETE_DUE_BATCH)
                .isEqualTo(EXPECTED_DELETE_SQL);
    }

    @Test
    void openLockedSessionAcquiresLockAndCloseUnlocksThenClosesConnection() throws Exception {
        AgentRunTraceCleanupDatabase.Session session = database.openLockedSession(LOCK_KEY);

        assertThat(session).isNotNull();
        verify(lockStatement).setLong(1, LOCK_KEY);
        verify(lockStatement).executeQuery();

        session.close();

        verify(unlockStatement).setLong(1, LOCK_KEY);
        verify(unlockStatement).execute();
        verify(connection).rollback();
        verify(connection).setAutoCommit(true);
        verify(connection).close();
    }

    @Test
    void lockUnavailableReturnsNullAndClosesConnection() throws Exception {
        stubLockResult(false);

        AgentRunTraceCleanupDatabase.Session session = database.openLockedSession(LOCK_KEY);

        assertThat(session).isNull();
        verify(connection).close();
        verify(connection, never()).prepareStatement(JdbcAgentRunTraceCleanupDatabase.SQL_UNLOCK);
        verify(statement, never()).execute(anyString());
    }

    @Test
    void lockQueryFailureClosesConnectionAndWrapsFailure() throws Exception {
        when(lockStatement.executeQuery()).thenThrow(new SQLException("connection reset"));

        assertThatThrownBy(() -> database.openLockedSession(LOCK_KEY))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("获取运行轨迹清理咨询锁失败")
                .hasCauseInstanceOf(SQLException.class);
        verify(connection).close();
    }

    @Test
    void connectionFailureWrapsFailure() throws Exception {
        when(dataSource.getConnection()).thenThrow(new SQLException("connection refused"));

        assertThatThrownBy(() -> database.openLockedSession(LOCK_KEY))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("获取运行轨迹清理数据库连接失败")
                .hasCauseInstanceOf(SQLException.class);
    }

    @Test
    void deleteDueBatchRunsInShortTransactionWithLocalTimeouts() throws Exception {
        AgentRunTraceCleanupDatabase.Session session = database.openLockedSession(LOCK_KEY);
        when(deleteStatement.executeUpdate()).thenReturn(750);

        long deleted = session.deleteDueBatch(1000, 5000L, 30000L);

        assertThat(deleted).isEqualTo(750);
        verify(connection).setAutoCommit(false);
        verify(statement).execute("SET LOCAL lock_timeout = '5s'");
        verify(statement).execute("SET LOCAL statement_timeout = '30s'");
        verify(connection).prepareStatement(EXPECTED_DELETE_SQL);
        verify(deleteStatement).setInt(1, 1000);
        verify(deleteStatement).executeUpdate();
        verify(connection).commit();
        verify(connection, never()).rollback();

        session.close();
    }

    @Test
    void configuredMillisecondTimeoutsAreFormattedWithoutRounding() throws Exception {
        AgentRunTraceCleanupDatabase.Session session = database.openLockedSession(LOCK_KEY);
        when(deleteStatement.executeUpdate()).thenReturn(0);

        session.deleteDueBatch(7, 1500L, 2500L);

        verify(statement).execute("SET LOCAL lock_timeout = '1500ms'");
        verify(statement).execute("SET LOCAL statement_timeout = '2500ms'");
        verify(deleteStatement).setInt(1, 7);

        session.close();
    }

    @Test
    void deleteDueBatchRollsBackAndWrapsSqlFailure() throws Exception {
        AgentRunTraceCleanupDatabase.Session session = database.openLockedSession(LOCK_KEY);
        when(deleteStatement.executeUpdate())
                .thenThrow(new SQLException("canceling statement due to lock timeout"));

        assertThatThrownBy(() -> session.deleteDueBatch(1000, 5000L, 30000L))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("删除到期运行轨迹明细批次失败")
                .hasCauseInstanceOf(SQLException.class);
        verify(connection).rollback();
        verify(connection, never()).commit();

        session.close();
    }

    @Test
    void countDueUsesLocalTimeoutsAndReturnsCount() throws Exception {
        AgentRunTraceCleanupDatabase.Session session = database.openLockedSession(LOCK_KEY);
        when(countStatement.executeQuery()).thenReturn(countResult);
        when(countResult.next()).thenReturn(true);
        when(countResult.getLong(1)).thenReturn(42L);

        long due = session.countDue(5000L, 30000L);

        assertThat(due).isEqualTo(42L);
        verify(connection).setAutoCommit(false);
        verify(statement).execute("SET LOCAL lock_timeout = '5s'");
        verify(statement).execute("SET LOCAL statement_timeout = '30s'");
        verify(connection).prepareStatement(EXPECTED_COUNT_SQL);
        verify(connection).commit();
        verify(connection, never()).rollback();

        session.close();
    }

    @Test
    void countDueRollsBackAndWrapsSqlFailure() throws Exception {
        AgentRunTraceCleanupDatabase.Session session = database.openLockedSession(LOCK_KEY);
        when(countStatement.executeQuery())
                .thenThrow(new SQLException("canceling statement due to statement timeout"));

        assertThatThrownBy(() -> session.countDue(5000L, 30000L))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("统计剩余到期运行轨迹明细行数失败")
                .hasCauseInstanceOf(SQLException.class);
        verify(connection).rollback();
        verify(connection, never()).commit();

        session.close();
    }

    @Test
    void closeStillClosesConnectionWhenUnlockFails() throws Exception {
        AgentRunTraceCleanupDatabase.Session session = database.openLockedSession(LOCK_KEY);
        when(unlockStatement.execute()).thenThrow(new SQLException("connection broken"));

        assertThatCode(session::close).doesNotThrowAnyException();

        verify(connection).close();
    }

    @Test
    void timeoutFormatterRejectsNonPositiveValues() {
        assertThatThrownBy(() -> JdbcAgentRunTraceCleanupDatabase.formatTimeout(0L))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> JdbcAgentRunTraceCleanupDatabase.formatTimeout(-1L))
                .isInstanceOf(IllegalArgumentException.class);
        assertThat(JdbcAgentRunTraceCleanupDatabase.formatTimeout(30_000L)).isEqualTo("30s");
        assertThat(JdbcAgentRunTraceCleanupDatabase.formatTimeout(30_001L)).isEqualTo("30001ms");
    }
}
