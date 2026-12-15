package world.willfrog.alphafrogmicro.frontend.advice;

import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import world.willfrog.agent.platform.capability.AgentSourceInvalidException;
import world.willfrog.alphafrogmicro.common.dto.ResponseWrapper;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

class AgentSourceInvalidAdviceTest {

    @Test
    void mapsExceptionToHttp400WithAgentSourceInvalidCode() {
        AgentSourceInvalidAdvice advice = new AgentSourceInvalidAdvice();
        AgentSourceInvalidException exception =
                new AgentSourceInvalidException("网页搜索来源不存在: bogus");

        ResponseEntity<ResponseWrapper<Map<String, Object>>> response = advice.handle(exception);

        assertEquals(400, response.getStatusCode().value());
        ResponseWrapper<Map<String, Object>> body = response.getBody();
        assertNotNull(body);
        assertEquals(400, body.getCode());
        assertEquals("AGENT_SOURCE_INVALID", body.getErrorCode());
        assertEquals("网页搜索来源不存在: bogus", body.getMessage());
        assertNotNull(body.getTimestamp());
    }
}
