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
}
