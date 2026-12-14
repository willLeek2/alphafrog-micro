package world.willfrog.agentlangchain.facade;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.OffsetDateTime;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import world.willfrog.agent.platform.entity.AgentRunEvent;
import world.willfrog.agent.platform.service.AgentCreditService;
import world.willfrog.agent.platform.service.AgentRunEventService;
import world.willfrog.agent.platform.service.AgentRunObservabilityService;
import world.willfrog.agent.platform.service.AgentRunStateStore;

import static org.junit.jupiter.api.Assertions.assertEquals;

class LangchainRunStatusReadModelPlanningModeTest {

    private LangchainRunStatusReadModel model() {
        return new LangchainRunStatusReadModel(
                Mockito.mock(AgentRunEventService.class),
                Mockito.mock(AgentRunStateStore.class),
                Mockito.mock(AgentRunObservabilityService.class),
                Mockito.mock(AgentCreditService.class),
                new ObjectMapper(),
                null);
    }

    private AgentRunEvent event(String type, String payload) {
        AgentRunEvent event = new AgentRunEvent();
        event.setEventType(type);
        event.setPayloadJson(payload);
        event.setCreatedAt(OffsetDateTime.now());
        return event;
    }

    @Test
    void resolvePlanningMode_readsLastExecutionStartedPayload() {
        LangchainRunStatusReadModel model = model();
        List<AgentRunEvent> events = List.of(
                event("EXECUTION_STARTED", "{\"planning_mode\":\"planned\"}"),
                event("TOOL_CALL_STARTED", "{}"),
                event("EXECUTION_STARTED", "{\"planning_mode\":\"direct\"}"));
        assertEquals("direct", org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                model, "resolvePlanningMode", events));
    }

    @Test
    void resolvePlanningMode_missingFieldReturnsEmptyForHistoricalRuns() {
        LangchainRunStatusReadModel model = model();
        assertEquals("", org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                model, "resolvePlanningMode",
                List.of(event("EXECUTION_STARTED", "{\"engine\":\"agentLangChainService\"}"))));
        assertEquals("", org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                model, "resolvePlanningMode", List.of()));
    }
}
