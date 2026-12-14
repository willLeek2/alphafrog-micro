package world.willfrog.agent.platform.capability;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DebugParamInspectorTest {

    @Test
    void generalResearchDeniedForTopLevelAndContextDebugFields() {
        UserCapabilities caps = UserCapabilities.builder()
                .roleKey("general_research")
                .build();
        List<String> denied = DebugParamInspector.deniedFields(
                caps,
                Map.of("stage_config_json", "{}", "debugMode", true, "provider", "openrouter"),
                Map.of("debug_observability", Map.of("stressBatchId", "x"), "capture_llm_requests", true)
        );
        assertTrue(denied.contains("stage_config_json"));
        assertTrue(denied.contains("debugMode"));
        assertTrue(denied.contains("provider"));
        assertTrue(denied.contains("debug_observability"));
        assertTrue(denied.contains("capture_llm_requests"));
    }

    @Test
    void adminAllowsDebugAndCustomProvider() {
        UserCapabilities caps = UserCapabilities.builder()
                .roleKey("internal_admin")
                .allowDebugMode(true)
                .allowCaptureLlmRequests(true)
                .allowStageConfigOverride(true)
                .allowPlannerCandidateCount(true)
                .allowContextOverride(true)
                .allowCustomProvider(true)
                .build();
        List<String> denied = DebugParamInspector.deniedFields(
                caps,
                Map.of("debugMode", true, "provider", "openrouter", "plannerCandidateCount", 3),
                Map.of()
        );
        assertEquals(List.of(), denied);
    }

    @Test
    void plannerCandidateZeroIsAllowed() {
        UserCapabilities caps = UserCapabilities.builder().roleKey("general_research").build();
        List<String> denied = DebugParamInspector.deniedFields(
                caps,
                Map.of("plannerCandidateCount", 0),
                Map.of()
        );
        assertEquals(List.of(), denied);
    }
}
