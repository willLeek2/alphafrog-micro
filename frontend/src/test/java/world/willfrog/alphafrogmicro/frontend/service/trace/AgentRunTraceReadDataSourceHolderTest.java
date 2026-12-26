package world.willfrog.alphafrogmicro.frontend.service.trace;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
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
}
