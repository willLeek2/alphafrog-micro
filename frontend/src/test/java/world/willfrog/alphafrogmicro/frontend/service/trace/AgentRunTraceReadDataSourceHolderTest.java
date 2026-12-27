package world.willfrog.alphafrogmicro.frontend.service.trace;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

class AgentRunTraceReadDataSourceHolderTest {

    @Test
    void emptyConfigReturnsUnavailableWithoutBuildingPool() {
        AgentRunTraceReadProperties properties = new AgentRunTraceReadProperties();
        AgentRunTraceReadDataSourceHolder holder = new AgentRunTraceReadDataSourceHolder(properties);
        AgentRunTraceQueryException error = assertThrows(
                AgentRunTraceQueryException.class,
                holder::getConnection);
        assertEquals(503, error.httpStatus());
        assertEquals("TRACE_READ_UNAVAILABLE", error.errorCode());
    }

    @Test
    void unreachableHostReturnsUnavailableWithoutSqlText() {
        AgentRunTraceReadProperties properties = new AgentRunTraceReadProperties();
        properties.setUrl("jdbc:postgresql://127.0.0.1:1/alphafrog-v3");
        properties.setUsername("af_agent_trace_console_ro");
        properties.setPassword("unused-test-password");
        AgentRunTraceReadDataSourceHolder holder = new AgentRunTraceReadDataSourceHolder(properties);
        AgentRunTraceQueryException error = assertThrows(
                AgentRunTraceQueryException.class,
                holder::getConnection);
        assertEquals(503, error.httpStatus());
        assertEquals("TRACE_READ_UNAVAILABLE", error.errorCode());
        assertEquals("运行轨迹只读连接获取失败", error.getMessage());
        assertFalse(error.getMessage().toLowerCase().contains("postgresql"));
        assertFalse(error.getMessage().toLowerCase().contains("password"));
        assertFalse(error.getMessage().contains("127.0.0.1"));
    }
}
