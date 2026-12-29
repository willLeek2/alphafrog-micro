package world.willfrog.agentlangchain.tools;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import dev.langchain4j.internal.JsonSchemaElementJsonUtils;
import dev.langchain4j.model.chat.request.json.JsonObjectSchema;
import org.junit.jupiter.api.Test;
import world.willfrog.agentlangchain.execution.ToolPromptCatalog;

import java.io.InputStream;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

/**
 * 参数说明夹具的键集合必须等于生产 Schema 经 {@link ToolPromptCatalog#descriptionTexts} 抽出的位置。
 */
class ExportSnapshotParameterPromptFixtureTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void exportMarketHistoryFixtureKeysMatchSchema() throws Exception {
        assertFixtureKeys("exportMarketHistory", ToolCatalogBuilder.exportMarketHistoryParameters());
    }

    @Test
    void getPortfolioSiloSnapshotFixtureKeysMatchSchema() throws Exception {
        assertFixtureKeys("getPortfolioSiloSnapshot", ToolCatalogBuilder.getPortfolioSiloSnapshotParameters());
    }

    private static void assertFixtureKeys(String toolName, JsonObjectSchema schema) throws Exception {
        Map<String, Object> parameters = JsonSchemaElementJsonUtils.toMap(schema);
        Set<String> schemaKeys = ToolPromptCatalog.descriptionTexts(parameters).keySet();
        String path = "/prompt-fixtures/tool-parameters/" + toolName + ".json";
        try (InputStream stream = ExportSnapshotParameterPromptFixtureTest.class.getResourceAsStream(path)) {
            assertNotNull(stream, "missing " + path);
            JsonNode root = JSON.readTree(stream);
            assertEquals("tool.parameters." + toolName, root.path("fragment").asText());
            assertEquals("TOOL_PARAMETER_DESCRIPTIONS", root.path("purpose").asText());
            assertEquals("JAVA_SCHEMA_DESCRIPTIONS", root.path("source").path("kind").asText());
            Map<String, String> fixture = JSON.readValue(
                    root.path("body").asText(), new TypeReference<LinkedHashMap<String, String>>() { });
            assertEquals(schemaKeys, fixture.keySet());
        }
    }
}
