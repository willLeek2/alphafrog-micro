package world.willfrog.agentlangchain.tools;

import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.agent.tool.ToolSpecification;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AllowedToolsVisibilityTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    @Test
    void missingAllowedToolsKeepsOriginalList() {
        List<ToolSpecification> specs = List.of(
                ToolSpecification.builder().name("executePython").build(),
                ToolSpecification.builder().name("searchWeb").build());
        List<ToolSpecification> visible = AllowedToolsVisibility.apply(specs, "{\"is_admin\":true}", objectMapper);
        assertEquals(2, visible.size());
        assertTrue(AllowedToolsVisibility.allows("{\"is_admin\":true}", objectMapper, "executePython"));
    }

    @Test
    void allowedToolsRemovesNamesNotOnTheList() {
        String ext = "{\"allowed_tools\":[\"searchWeb\",\"getStockInfo\"]}";
        List<ToolSpecification> specs = List.of(
                ToolSpecification.builder().name("executePython").build(),
                ToolSpecification.builder().name("searchWeb").build());
        List<ToolSpecification> visible = AllowedToolsVisibility.apply(specs, ext, objectMapper);
        assertEquals(List.of("searchWeb"), visible.stream().map(ToolSpecification::name).toList());
        assertFalse(AllowedToolsVisibility.allows(ext, objectMapper, "executePython"));
        assertTrue(AllowedToolsVisibility.allows(ext, objectMapper, "searchWeb"));
    }

    @Test
    void invalidExtFailsClosedAndLogsForAllEntryPoints() {
        List<ToolSpecification> specs = List.of(
                ToolSpecification.builder().name("executePython").build());
        assertEquals(List.of(), AllowedToolsVisibility.apply(specs, "not-json", objectMapper));
        assertEquals(List.of(), AllowedToolsVisibility.apply(specs, null, objectMapper));
        assertFalse(AllowedToolsVisibility.allows("{\"allowed_tools\":\"x\"}", objectMapper, "executePython"));
        assertFalse(AllowedToolsVisibility.allowsAny("not-json", objectMapper, "executePython", "searchWeb"));
        assertEquals(List.of(),
                AllowedToolsVisibility.filterToolNames(List.of("executePython"), "not-json", objectMapper));
    }

    @Test
    void legacyAndHistoricalMissingAllowedToolsKeepAllTools() {
        String legacy = "{\"form_experiment\":{\"applied\":{\"mode\":\"LEGACY_ALL_TOOLS\"}}}";
        String historical = "{\"is_admin\":true}";
        for (String ext : List.of(legacy, historical)) {
            assertTrue(AllowedToolsVisibility.allows(ext, objectMapper, "executePython"), ext);
            assertTrue(AllowedToolsVisibility.allowsAny(ext, objectMapper, "listFiles"), ext);
            assertEquals(List.of("executePython", "searchWeb"),
                    AllowedToolsVisibility.filterToolNames(List.of("executePython", "searchWeb"), ext, objectMapper));
        }
    }

    @Test
    void skillModeMissingAllowedToolsFailsClosed() {
        String skill = "{\"form_experiment\":{\"applied\":{\"mode\":\"SKILL_ON_DEMAND\"}}}";
        List<ToolSpecification> specs = List.of(
                ToolSpecification.builder().name("listFiles").build(),
                ToolSpecification.builder().name("executePython").build());
        assertEquals(List.of(), AllowedToolsVisibility.apply(specs, skill, objectMapper));
        assertFalse(AllowedToolsVisibility.allows(skill, objectMapper, "listFiles"));
        assertFalse(AllowedToolsVisibility.allowsAny(skill, objectMapper, "listFiles", "executePython"));
        assertEquals(List.of(), AllowedToolsVisibility.filterToolNames(
                List.of("listFiles", "executePython"), skill, objectMapper));
    }

    @Test
    void unrecognizedLockedModeFailsClosed() {
        String weird = "{\"form_experiment\":{\"applied\":{\"mode\":\"WEIRD\"}},\"allowed_tools\":[\"executePython\"]}";
        List<ToolSpecification> specs = List.of(
                ToolSpecification.builder().name("executePython").build());
        assertEquals(List.of(), AllowedToolsVisibility.apply(specs, weird, objectMapper));
        assertFalse(AllowedToolsVisibility.allows(weird, objectMapper, "executePython"));
        assertEquals(List.of(), AllowedToolsVisibility.filterToolNames(List.of("executePython"), weird, objectMapper));
    }

    @Test
    void skillModeWithAllowedToolsKeepsOnlyListedTools() {
        String skill = "{\"form_experiment\":{\"applied\":{\"mode\":\"SKILL_ON_DEMAND\"}},"
                + "\"allowed_tools\":[\"listFiles\",\"executePython\"]}";
        List<ToolSpecification> specs = List.of(
                ToolSpecification.builder().name("listFiles").build(),
                ToolSpecification.builder().name("searchWeb").build(),
                ToolSpecification.builder().name("executePython").build());
        assertEquals(List.of("listFiles", "executePython"),
                AllowedToolsVisibility.apply(specs, skill, objectMapper).stream()
                        .map(ToolSpecification::name).toList());
        assertTrue(AllowedToolsVisibility.allows(skill, objectMapper, "listFiles"));
        assertFalse(AllowedToolsVisibility.allows(skill, objectMapper, "searchWeb"));
        assertEquals(List.of("listFiles", "executePython"),
                AllowedToolsVisibility.filterToolNames(
                        List.of("listFiles", "searchWeb", "executePython"), skill, objectMapper));
    }
}
