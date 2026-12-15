package world.willfrog.agentlangchain.facade;

import org.junit.jupiter.api.Test;
import world.willfrog.agent.platform.capability.AgentPermissionDeniedException;
import world.willfrog.agent.platform.capability.AgentSourceInvalidException;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

class AgentFacadeFailuresTest {

    @Test
    void sourceInvalidExceptionMapsToSourceInvalidCode() {
        AgentFacadeFailures.Failure failure = AgentFacadeFailures.classifyOrRethrow(
                new AgentSourceInvalidException("网页搜索来源不存在: missing"));

        assertEquals(AgentFacadeFailures.AGENT_SOURCE_INVALID, failure.code());
        assertEquals("网页搜索来源不存在: missing", failure.message());
    }

    @Test
    void sourceInvalidExceptionWithBlankMessageUsesDefaultChineseMessage() {
        AgentFacadeFailures.Failure failure = AgentFacadeFailures.classifyOrRethrow(
                new AgentSourceInvalidException("  "));

        assertEquals(AgentFacadeFailures.AGENT_SOURCE_INVALID, failure.code());
        assertEquals("来源选择不合法", failure.message());
    }

    @Test
    void messageContainingAgentSourceInvalidMapsToSourceInvalidCode() {
        AgentFacadeFailures.Failure failure = AgentFacadeFailures.classifyOrRethrow(
                new IllegalStateException("rpc error: AGENT_SOURCE_INVALID: 来源不存在"));

        assertEquals(AgentFacadeFailures.AGENT_SOURCE_INVALID, failure.code());
        assertEquals("rpc error: AGENT_SOURCE_INVALID: 来源不存在", failure.message());
    }

    @Test
    void permissionDeniedStillMapsToPermissionDeniedCode() {
        AgentPermissionDeniedException denied = new AgentPermissionDeniedException(
                "agent_permission_denied: 当前角色无权使用 sources",
                List.of("sources"), "general_research");

        AgentFacadeFailures.Failure failure = AgentFacadeFailures.classifyOrRethrow(denied);

        assertEquals(AgentFacadeFailures.AGENT_PERMISSION_DENIED, failure.code());
    }

    @Test
    void unknownRuntimeExceptionIsRethrown() {
        IllegalStateException unknown = new IllegalStateException("boom");

        IllegalStateException thrown = assertThrows(IllegalStateException.class,
                () -> AgentFacadeFailures.classifyOrRethrow(unknown));

        assertSame(unknown, thrown);
    }
}
