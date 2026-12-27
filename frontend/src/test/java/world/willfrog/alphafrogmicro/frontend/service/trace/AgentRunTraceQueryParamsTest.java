package world.willfrog.alphafrogmicro.frontend.service.trace;

import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class AgentRunTraceQueryParamsTest {

    @Test
    void rejectsDuplicateAndLooseBooleans() {
        Map<String, String[]> params = new LinkedHashMap<>();
        params.put("traceIncomplete", new String[] {"true", "false"});
        AgentRunTraceQueryException duplicate = assertThrows(
                AgentRunTraceQueryException.class,
                () -> AgentRunTraceQueryParams.optionalExactBoolean(params, "traceIncomplete"));
        assertEquals("INVALID_ARGUMENT", duplicate.errorCode());

        params.put("traceIncomplete", new String[] {"True"});
        assertThrows(
                AgentRunTraceQueryException.class,
                () -> AgentRunTraceQueryParams.optionalExactBoolean(params, "traceIncomplete"));
        params.put("includeThinking", new String[] {" true"});
        assertThrows(
                AgentRunTraceQueryException.class,
                () -> AgentRunTraceQueryParams.optionalExactBoolean(params, "includeThinking"));
    }

    @Test
    void parsesExactBooleansAndAllowedDays() {
        Map<String, String[]> params = new LinkedHashMap<>();
        params.put("traceIncomplete", new String[] {"true"});
        assertEquals(Boolean.TRUE, AgentRunTraceQueryParams.optionalExactBoolean(params, "traceIncomplete"));
        params.put("days", new String[] {"7"});
        assertEquals(7L, AgentRunTraceQueryParams.days(params));
        params.put("days", new String[] {"2"});
        assertThrows(AgentRunTraceQueryException.class, () -> AgentRunTraceQueryParams.days(params));
    }

    @Test
    void pageOverflowReturnsInvalidArgument() {
        AgentRunTraceQueryException overflow = assertThrows(
                AgentRunTraceQueryException.class,
                () -> AgentRunTraceQueryParams.offsetOrInvalid(Long.MAX_VALUE, 20L));
        assertEquals(400, overflow.httpStatus());
        assertEquals("INVALID_ARGUMENT", overflow.errorCode());
    }

    @Test
    void runIdLengthIsBounded() {
        assertEquals("r1", AgentRunTraceQueryParams.requireRunId("r1"));
        assertThrows(AgentRunTraceQueryException.class, () -> AgentRunTraceQueryParams.requireRunId(""));
        assertThrows(
                AgentRunTraceQueryException.class,
                () -> AgentRunTraceQueryParams.requireRunId("x".repeat(65)));
    }
}
