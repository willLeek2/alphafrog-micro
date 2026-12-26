package world.willfrog.alphafrogmicro.frontend.service.trace;

import org.junit.jupiter.api.Test;

import java.sql.SQLException;
import java.sql.SQLTransientConnectionException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

class AgentRunTraceSqlTest {

    @Test
    void permissionDeniedMapsToUnavailableWithoutSqlText() {
        AgentRunTraceQueryException mapped = AgentRunTraceSql.map(
                new SQLException("permission denied for table secrets", "42501"));
        assertUnavailable(mapped);
        assertFalse(mapped.getMessage().contains("permission denied"));
        assertFalse(mapped.getMessage().contains("secrets"));
    }

    @Test
    void statementTimeoutMapsToUnavailable() {
        assertUnavailable(AgentRunTraceSql.map(new SQLException("canceling statement due to statement timeout", "57014")));
    }

    @Test
    void connectionFailureSqlStateMapsToUnavailable() {
        assertUnavailable(AgentRunTraceSql.map(new SQLException("connection failure", "08006")));
    }

    @Test
    void serverRejectedConnectionMapsToUnavailable() {
        assertUnavailable(AgentRunTraceSql.map(new SQLException("no pg_hba.conf entry", "28000")));
    }

    @Test
    void transientConnectionExceptionMapsToUnavailable() {
        assertUnavailable(AgentRunTraceSql.map(new SQLTransientConnectionException("HikariPool-1 - Connection is not available")));
    }

    @Test
    void otherSqlErrorsStayInternalWithoutSqlText() {
        AgentRunTraceQueryException mapped = AgentRunTraceSql.map(
                new SQLException("relation does_not_exist does not exist", "42P01"));
        assertEquals(500, mapped.httpStatus());
        assertEquals("INTERNAL_ERROR", mapped.errorCode());
        assertEquals("运行轨迹查询失败", mapped.getMessage());
        assertFalse(mapped.getMessage().contains("does_not_exist"));
    }

    private static void assertUnavailable(AgentRunTraceQueryException mapped) {
        assertEquals(503, mapped.httpStatus());
        assertEquals("TRACE_READ_UNAVAILABLE", mapped.errorCode());
        assertEquals("运行轨迹只读查询暂时不可用，请缩小分页范围或稍后重试", mapped.getMessage());
    }
}
