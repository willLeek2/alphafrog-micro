package world.willfrog.agentlangchain.cost;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.OffsetDateTime;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 成本清理 JDBC 实现测试：用 Mockito 模拟 DataSource，不启动真实 PostgreSQL。
 */
class JdbcAgentLlmCallCostCleanupDatabaseTest {

    private static final long LOCK_KEY = 4703530751432545108L;
    private static final OffsetDateTime CUTOFF = OffsetDateTime.parse("2025-12-22T03:30:00+08:00");

    private final DataSource dataSource = mock(DataSource.class);
    private final Connection connection = mock(Connection.class);
    private final Statement statement = mock(Statement.class);
    private final PreparedStatement lockStatement = mock(PreparedStatement.class);
    private final PreparedStatement unlockStatement = mock(PreparedStatement.class);
    private final PreparedStatement archiveStatement = mock(PreparedStatement.class);
    private final PreparedStatement deleteStatement = mock(PreparedStatement.class);
    private final PreparedStatement countStatement = mock(PreparedStatement.class);
    private final ResultSet lockResult = mock(ResultSet.class);
    private final ResultSet countResult = mock(ResultSet.class);

    private final JdbcAgentLlmCallCostCleanupDatabase database =
            new JdbcAgentLlmCallCostCleanupDatabase(dataSource);

    @BeforeEach
    void stubDataAccess() throws Exception {
        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.createStatement()).thenReturn(statement);
        when(connection.prepareStatement(anyString())).thenAnswer(invocation -> {
            String sql = invocation.getArgument(0);
            if (JdbcAgentLlmCallCostCleanupDatabase.SQL_TRY_LOCK.equals(sql)) {
                return lockStatement;
            }
            if (JdbcAgentLlmCallCostCleanupDatabase.SQL_UNLOCK.equals(sql)) {
                return unlockStatement;
            }
            if (JdbcAgentLlmCallCostCleanupDatabase.SQL_INSERT_ARCHIVE.equals(sql)) {
                return archiveStatement;
            }
            if (JdbcAgentLlmCallCostCleanupDatabase.SQL_DELETE_DUE_BATCH.equals(sql)) {
                return deleteStatement;
            }
            if (JdbcAgentLlmCallCostCleanupDatabase.SQL_COUNT_DUE.equals(sql)) {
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
    void sqlInsertsArchiveOnConflictThenDeletesByExistsRecordId() {
        assertThat(JdbcAgentLlmCallCostCleanupDatabase.SQL_INSERT_ARCHIVE)
                .contains("INSERT INTO alphafrog_agent_run_llm_call_cost_archive")
                .contains("ON CONFLICT (record_id) DO NOTHING")
                .contains("WHERE called_at < ?")
                .contains("ORDER BY called_at ASC, id ASC LIMIT ?");
        assertThat(JdbcAgentLlmCallCostCleanupDatabase.SQL_DELETE_DUE_BATCH)
                .contains("DELETE FROM alphafrog_agent_run_llm_call_cost")
                .contains("EXISTS")
                .contains("a.record_id = c.record_id")
                .contains("c.called_at < ?")
                .contains("ORDER BY c.called_at ASC, c.id ASC LIMIT ?");
    }

    @Test
    void archiveAndDeleteRunsInOneTransactionAndReturnsDeletedCount() throws Exception {
        when(archiveStatement.executeUpdate()).thenReturn(2);
        when(deleteStatement.executeUpdate()).thenReturn(2);

        AgentLlmCallCostCleanupDatabase.Session session = database.openLockedSession(LOCK_KEY);
        long deleted = session.archiveAndDeleteDueBatch(CUTOFF, 1000, 5000L, 30000L);

        assertThat(deleted).isEqualTo(2L);
        verify(connection).setAutoCommit(false);
        verify(statement).execute("SET LOCAL lock_timeout = '5s'");
        verify(statement).execute("SET LOCAL statement_timeout = '30s'");
        verify(archiveStatement).setObject(1, CUTOFF);
        verify(archiveStatement).setInt(2, 1000);
        verify(deleteStatement).setObject(1, CUTOFF);
        verify(deleteStatement).setInt(2, 1000);
        verify(connection).commit();
        session.close();
        verify(unlockStatement).execute();
    }

    @Test
    void insertFailureRollsBackAndDoesNotCommitDelete() throws Exception {
        when(archiveStatement.executeUpdate()).thenThrow(new SQLException("archive failed"));

        AgentLlmCallCostCleanupDatabase.Session session = database.openLockedSession(LOCK_KEY);
        assertThatThrownBy(() -> session.archiveAndDeleteDueBatch(CUTOFF, 1000, 5000L, 30000L))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("归档并删除");
        verify(connection).rollback();
        verify(connection, never()).commit();
        verify(deleteStatement, never()).executeUpdate();
        session.close();
    }

    @Test
    void returnsNullWhenLockHeld() throws Exception {
        stubLockResult(false);
        assertThat(database.openLockedSession(LOCK_KEY)).isNull();
        verify(connection).close();
    }

    @Test
    void countDueUsesCutoff() throws Exception {
        when(countStatement.executeQuery()).thenReturn(countResult);
        when(countResult.next()).thenReturn(true);
        when(countResult.getLong(1)).thenReturn(9L);

        AgentLlmCallCostCleanupDatabase.Session session = database.openLockedSession(LOCK_KEY);
        assertThat(session.countDue(CUTOFF, 5000L, 30000L)).isEqualTo(9L);
        verify(countStatement).setObject(1, CUTOFF);
        verify(connection, times(1)).commit();
        session.close();
    }
}
