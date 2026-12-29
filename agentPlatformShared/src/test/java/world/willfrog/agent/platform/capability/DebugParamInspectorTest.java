package world.willfrog.agent.platform.capability;

import org.junit.jupiter.api.Test;
import world.willfrog.agent.platform.form.FormDebugParams;

import java.util.HashMap;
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

    @Test
    void sixArchitectureDebugFieldsDeniedForContextAndTopLevelWithPresenceSemantics() {
        UserCapabilities caps = UserCapabilities.builder()
                .roleKey("general_research")
                .build();
        Object[] presentValues = new Object[] {"", Map.of(), false, "candidate-1", Map.of("mode", "SKILL_ON_DEMAND")};
        for (String field : FormDebugParams.ALL_FIELDS) {
            for (Object value : presentValues) {
                List<String> inContext = DebugParamInspector.deniedFields(caps, Map.of(), Map.of(field, value));
                assertEquals(List.of(field), inContext, "context " + field + "=" + value);
                List<String> inTopLevel = DebugParamInspector.deniedFields(caps, Map.of(field, value), Map.of());
                assertEquals(List.of(field), inTopLevel, "topLevel " + field + "=" + value);
            }
            Map<String, Object> withNull = new HashMap<>();
            withNull.put(field, null);
            assertEquals(List.of(), DebugParamInspector.deniedFields(caps, Map.of(), withNull),
                    "null value in context is not present: " + field);
            assertEquals(List.of(), DebugParamInspector.deniedFields(caps, withNull, Map.of()),
                    "null value in topLevel is not present: " + field);
        }
        assertEquals(List.of(), DebugParamInspector.deniedFields(caps, Map.of(), Map.of()),
                "absent fields are allowed");
    }

    @Test
    void sixArchitectureDebugFieldsAllowedWithDebugModePermission() {
        UserCapabilities caps = UserCapabilities.builder()
                .roleKey("internal_admin")
                .allowDebugMode(true)
                .build();
        Map<String, Object> context = new HashMap<>();
        for (String field : FormDebugParams.ALL_FIELDS) {
            context.put(field, "");
        }
        context.put("architectureOverride", Map.of("mode", "SKILL_ON_DEMAND"));
        context.put("architectureExperimentId", "exp-1");
        context.put("pinnedCandidateId", "candidate-1");
        assertEquals(List.of(), DebugParamInspector.deniedFields(caps, Map.of(), context));
    }

    @Test
    void architectureDebugFieldsDeniedListCollectsAllFieldsPresentAcrossBothMaps() {
        UserCapabilities caps = UserCapabilities.builder()
                .roleKey("general_research")
                .build();
        Map<String, Object> context = new HashMap<>();
        context.put("architecture_override", Map.of());
        context.put("pinned_candidate_id", null);
        context.put("pinnedCandidateId", "c1");
        List<String> denied = DebugParamInspector.deniedFields(
                caps,
                Map.of("architectureExperimentId", "exp-1"),
                context);
        assertEquals(List.of("architectureExperimentId", "architecture_override", "pinnedCandidateId"), denied);
    }
}
