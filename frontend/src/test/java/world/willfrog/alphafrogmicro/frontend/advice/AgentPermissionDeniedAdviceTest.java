package world.willfrog.alphafrogmicro.frontend.advice;

import org.junit.jupiter.api.Test;
import org.springframework.http.ResponseEntity;
import world.willfrog.agent.platform.capability.AgentPermissionDeniedException;
import world.willfrog.alphafrogmicro.common.dto.ResponseWrapper;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;

class AgentPermissionDeniedAdviceTest {

    @Test
    void mapsExceptionToHttp403WithDeniedFieldsAndRoleKey() {
        AgentPermissionDeniedAdvice advice = new AgentPermissionDeniedAdvice();
        AgentPermissionDeniedException exception = new AgentPermissionDeniedException(
                "当前业务角色无权使用调试与阶段模型覆盖参数",
                List.of("debugMode", "plannerCandidateCount"),
                "general_research");

        ResponseEntity<ResponseWrapper<Map<String, Object>>> response = advice.handle(exception);

        assertEquals(403, response.getStatusCode().value());
        ResponseWrapper<Map<String, Object>> body = response.getBody();
        assertEquals(403, body.getCode());
        assertEquals("AGENT_PERMISSION_DENIED", body.getErrorCode());
        assertEquals("当前业务角色无权使用调试与阶段模型覆盖参数", body.getMessage());
        assertEquals(List.of("debugMode", "plannerCandidateCount"), body.getData().get("deniedFields"));
        assertEquals("general_research", body.getData().get("roleKey"));
    }
}
