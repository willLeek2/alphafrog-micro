package world.willfrog.agent.platform.capability;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 严格解析运行扩展信息与按锁定形态过滤工具清单（失败关闭、历史运行兼容与旧形态放行）。
 */
class RunCapabilitySnapshotTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final List<String> TOOLS =
            List.of("getStockInfo", "readFile", "searchWeb", "queryMarketDb");

    @Test
    void filterToolNamesRejectsInvalidOrMissingExtJson() {
        assertTrue(RunCapabilitySnapshot.filterToolNames(TOOLS, null, JSON).isEmpty());
        assertTrue(RunCapabilitySnapshot.filterToolNames(TOOLS, "", JSON).isEmpty());
        assertTrue(RunCapabilitySnapshot.filterToolNames(TOOLS, "   ", JSON).isEmpty());
        assertTrue(RunCapabilitySnapshot.filterToolNames(TOOLS, "not-json", JSON).isEmpty());
        assertTrue(RunCapabilitySnapshot.filterToolNames(TOOLS, "{", JSON).isEmpty());
        assertTrue(RunCapabilitySnapshot.filterToolNames(TOOLS, "[]", JSON).isEmpty());
        assertTrue(RunCapabilitySnapshot.filterToolNames(TOOLS, "\"text\"", JSON).isEmpty());
        assertTrue(RunCapabilitySnapshot.filterToolNames(TOOLS, "123", JSON).isEmpty());
        assertTrue(RunCapabilitySnapshot.filterToolNames(TOOLS, "null", JSON).isEmpty());
        assertTrue(RunCapabilitySnapshot.filterToolNames(
                TOOLS, "{\"allowed_tools\":[\"readFile\"]}", null).isEmpty());
    }

    @Test
    void filterToolNamesIntersectsAllowedToolsPreservingInputOrderAndDuplicates() {
        assertEquals(List.of("readFile", "searchWeb"),
                RunCapabilitySnapshot.filterToolNames(
                        List.of("getStockInfo", "readFile", "searchWeb", "queryMarketDb"),
                        "{\"allowed_tools\":[\"searchWeb\",\"readFile\"]}", JSON));
        assertEquals(List.of("readFile", "readFile"),
                RunCapabilitySnapshot.filterToolNames(
                        List.of("readFile", "readFile", "getStockInfo"),
                        "{\"allowed_tools\":[\"readFile\"]}", JSON));
        assertEquals(List.of("readFile"),
                RunCapabilitySnapshot.filterToolNames(
                        Arrays.asList("readFile", null, "queryMarketDb"),
                        "{\"allowed_tools\":[\"readFile\"]}", JSON));
        assertEquals(List.of(),
                RunCapabilitySnapshot.filterToolNames(
                        List.of("readFile"), "{\"allowed_tools\":[]}", JSON));
        assertEquals(List.of("readFile"),
                RunCapabilitySnapshot.filterToolNames(
                        List.of("readFile"),
                        "{\"allowed_tools\":[\"readFile\",\"executePython\"],\"turn_generation\":2}", JSON));
    }

    @Test
    void filterToolNamesHandlesNullOrEmptyToolList() {
        assertEquals(List.of(), RunCapabilitySnapshot.filterToolNames(null, "{}", JSON));
        assertEquals(List.of(), RunCapabilitySnapshot.filterToolNames(List.of(), "{}", JSON));
        assertEquals(List.of(), RunCapabilitySnapshot.filterToolNames(
                null, "{\"allowed_tools\":[\"readFile\"]}", JSON));
    }

    @Test
    void filterToolNamesRejectsWrongAllowedToolsTypes() {
        List<String> invalidExts = List.of(
                "{\"allowed_tools\":\"readFile\"}",
                "{\"allowed_tools\":{\"readFile\":true}}",
                "{\"allowed_tools\":123}",
                "{\"allowed_tools\":true}",
                "{\"allowed_tools\":null}",
                "{\"allowed_tools\":[1]}",
                "{\"allowed_tools\":[\"readFile\",null]}",
                "{\"allowed_tools\":[\"readFile\",\"\"]}",
                "{\"allowed_tools\":[\"readFile\",\"   \"]}",
                "{\"allowed_tools\":[\"readFile\",{}]}",
                "{\"allowed_tools\":[[\"readFile\"]]}");
        for (String extJson : invalidExts) {
            assertTrue(RunCapabilitySnapshot.filterToolNames(TOOLS, extJson, JSON).isEmpty(), extJson);
        }
    }

    @Test
    void filterToolNamesFailsClosedForSkillFormWithoutAllowedTools() {
        String skillExt = "{\"form_experiment\":{\"applied\":{\"mode\":\"SKILL_ON_DEMAND\","
                + "\"planningMode\":\"direct\",\"promptBusinessName\":\"alphafrog.agent.skill\"}}}";
        assertTrue(RunCapabilitySnapshot.filterToolNames(
                List.of("executePython", "readFile", "searchWeb"), skillExt, JSON).isEmpty());

        String minimalSkillExt = "{\"form_experiment\":{\"applied\":{\"mode\":\"SKILL_ON_DEMAND\"}}}";
        assertTrue(RunCapabilitySnapshot.filterToolNames(TOOLS, minimalSkillExt, JSON).isEmpty());
    }

    @Test
    void filterToolNamesAllowsAllToolsForLegacyFormWithoutAllowedTools() {
        String legacyExt = "{\"form_experiment\":{\"applied\":{\"mode\":\"LEGACY_ALL_TOOLS\","
                + "\"planningMode\":\"planned\",\"promptBusinessName\":\"alphafrog.agent\"}}}";
        assertEquals(List.of("getStockInfo", "readFile"),
                RunCapabilitySnapshot.filterToolNames(List.of("getStockInfo", "readFile"), legacyExt, JSON));

        // 空能力快照只会缺席 allowed_tools 键，旧形态锁定仍应按旧形态放行全部工具。
        String minimalLegacyExt = "{\"form_experiment\":{\"applied\":{\"mode\":\"LEGACY_ALL_TOOLS\"}}}";
        assertEquals(TOOLS, RunCapabilitySnapshot.filterToolNames(TOOLS, minimalLegacyExt, JSON));
    }

    @Test
    void filterToolNamesFiltersLegacyFormWhenAllowedToolsPresent() {
        String legacyExt = "{\"form_experiment\":{\"applied\":{\"mode\":\"LEGACY_ALL_TOOLS\"}},"
                + "\"allowed_tools\":[\"getStockInfo\"]}";
        assertEquals(List.of("getStockInfo"),
                RunCapabilitySnapshot.filterToolNames(TOOLS, legacyExt, JSON));
    }

    @Test
    void filterToolNamesAllowsAllToolsForHistoricalExtWithoutFormOrAllowedTools() {
        assertEquals(TOOLS, RunCapabilitySnapshot.filterToolNames(TOOLS, "{}", JSON));
        assertEquals(TOOLS, RunCapabilitySnapshot.filterToolNames(
                TOOLS, "{\"turn_generation\":2,\"root_run_id\":\"root-1\"}", JSON));
        assertEquals(List.of("getStockInfo", "executePython"),
                RunCapabilitySnapshot.filterToolNames(
                        List.of("getStockInfo", "executePython"), "{\"model_tier\":\"fast\"}", JSON));
    }

    @Test
    void filterToolNamesFailsClosedForUnrecognizedFormExperiment() {
        List<String> malformedExts = List.of(
                "{\"form_experiment\":\"SKILL_ON_DEMAND\"}",
                "{\"form_experiment\":[]}",
                "{\"form_experiment\":123}",
                "{\"form_experiment\":null}",
                "{\"form_experiment\":{}}",
                "{\"form_experiment\":{\"applied\":\"SKILL_ON_DEMAND\"}}",
                "{\"form_experiment\":{\"applied\":[]}}",
                "{\"form_experiment\":{\"applied\":{}}}",
                "{\"form_experiment\":{\"applied\":{\"mode\":\"UNKNOWN\"}}}",
                "{\"form_experiment\":{\"applied\":{\"mode\":\"\"}}}",
                "{\"form_experiment\":{\"applied\":{\"mode\":123}}}",
                "{\"form_experiment\":{\"applied\":{\"mode\":\"skill_on_demand\"}}}",
                "{\"form_experiment\":{\"applied\":{\"mode\":\"UNKNOWN\"}},\"allowed_tools\":[\"readFile\"]}",
                "{\"form_experiment\":\"bad\",\"allowed_tools\":[\"readFile\"]}");
        for (String extJson : malformedExts) {
            assertTrue(RunCapabilitySnapshot.filterToolNames(
                    List.of("readFile", "getStockInfo"), extJson, JSON).isEmpty(), extJson);
        }
    }

    @Test
    void parseExtStrictRejectsBlankInvalidOrNonObjectExt() {
        assertThrows(IllegalArgumentException.class, () -> RunCapabilitySnapshot.parseExtStrict(null, JSON));
        assertThrows(IllegalArgumentException.class, () -> RunCapabilitySnapshot.parseExtStrict("", JSON));
        assertThrows(IllegalArgumentException.class, () -> RunCapabilitySnapshot.parseExtStrict("   ", JSON));
        assertThrows(IllegalArgumentException.class, () -> RunCapabilitySnapshot.parseExtStrict("not-json", JSON));
        assertThrows(IllegalArgumentException.class, () -> RunCapabilitySnapshot.parseExtStrict("{", JSON));
        assertThrows(IllegalArgumentException.class, () -> RunCapabilitySnapshot.parseExtStrict("[]", JSON));
        assertThrows(IllegalArgumentException.class, () -> RunCapabilitySnapshot.parseExtStrict("\"text\"", JSON));
        assertThrows(IllegalArgumentException.class, () -> RunCapabilitySnapshot.parseExtStrict("123", JSON));
        assertThrows(IllegalArgumentException.class, () -> RunCapabilitySnapshot.parseExtStrict("null", JSON));
        assertThrows(IllegalArgumentException.class, () -> RunCapabilitySnapshot.parseExtStrict("{}", null));
    }

    @Test
    void parseExtStrictRejectsAllowedToolsNonArray() {
        List<String> invalidExts = List.of(
                "{\"allowed_tools\":\"readFile\"}",
                "{\"allowed_tools\":{\"readFile\":true}}",
                "{\"allowed_tools\":123}",
                "{\"allowed_tools\":true}",
                "{\"allowed_tools\":null}");
        for (String extJson : invalidExts) {
            IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                    () -> RunCapabilitySnapshot.parseExtStrict(extJson, JSON), extJson);
            assertTrue(failure.getMessage().contains("allowed_tools"), extJson);
        }
    }

    @Test
    void parseExtStrictRejectsAllowedToolsWithBlankOrNonStringItems() {
        List<String> invalidExts = List.of(
                "{\"allowed_tools\":[\"readFile\",\"\"]}",
                "{\"allowed_tools\":[\"readFile\",\"   \"]}",
                "{\"allowed_tools\":[\"readFile\",null]}",
                "{\"allowed_tools\":[1]}",
                "{\"allowed_tools\":[true]}",
                "{\"allowed_tools\":[{}]}",
                "{\"allowed_tools\":[[\"readFile\"]]}");
        for (String extJson : invalidExts) {
            IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                    () -> RunCapabilitySnapshot.parseExtStrict(extJson, JSON), extJson);
            assertTrue(failure.getMessage().contains("非空字符串"), extJson);
        }
    }

    @Test
    void parseExtStrictRejectsMalformedFormExperiment() {
        List<String> invalidExts = List.of(
                "{\"form_experiment\":\"SKILL_ON_DEMAND\"}",
                "{\"form_experiment\":[]}",
                "{\"form_experiment\":123}",
                "{\"form_experiment\":null}",
                "{\"form_experiment\":{}}",
                "{\"form_experiment\":{\"applied\":\"direct\"}}",
                "{\"form_experiment\":{\"applied\":[]}}",
                "{\"form_experiment\":{\"applied\":{}}}",
                "{\"form_experiment\":{\"applied\":{\"mode\":\"UNKNOWN\"}}}",
                "{\"form_experiment\":{\"applied\":{\"mode\":\"skill_on_demand\"}}}",
                "{\"form_experiment\":{\"applied\":{\"mode\":123}}}",
                "{\"form_experiment\":{\"applied\":{\"mode\":\"\"}}}",
                "{\"allowed_tools\":[\"readFile\"],\"form_experiment\":{\"applied\":{}}}");
        for (String extJson : invalidExts) {
            assertThrows(IllegalArgumentException.class,
                    () -> RunCapabilitySnapshot.parseExtStrict(extJson, JSON), extJson);
        }
    }

    @Test
    void parseExtStrictAcceptsValidExtShapes() {
        Map<String, Object> empty = RunCapabilitySnapshot.parseExtStrict("{}", JSON);
        assertTrue(empty.isEmpty());

        Map<String, Object> skill = RunCapabilitySnapshot.parseExtStrict(
                "{\"allowed_tools\":[\"readFile\",\"executePython\"],"
                        + "\"form_experiment\":{\"applied\":{\"mode\":\"SKILL_ON_DEMAND\","
                        + "\"planningMode\":\"direct\",\"promptBusinessName\":\"alphafrog.agent.skill\"}},"
                        + "\"turn_generation\":2}", JSON);
        assertEquals(List.of("readFile", "executePython"), skill.get("allowed_tools"));
        assertEquals(List.of("readFile", "executePython"), RunCapabilitySnapshot.allowedTools(skill));
        assertTrue(skill.get("form_experiment") instanceof Map<?, ?>);
        assertEquals(2, ((Number) skill.get("turn_generation")).intValue());

        Map<String, Object> legacy = RunCapabilitySnapshot.parseExtStrict(
                "{\"allowed_tools\":[],\"form_experiment\":{\"applied\":{\"mode\":\"LEGACY_ALL_TOOLS\"}}}", JSON);
        assertEquals(List.of(), RunCapabilitySnapshot.allowedTools(legacy));

        Map<String, Object> noForm = RunCapabilitySnapshot.parseExtStrict(
                "{\"allowed_tools\":[\"searchWeb\"],\"default_tool_call_budget\":5}", JSON);
        assertEquals(List.of("searchWeb"), RunCapabilitySnapshot.allowedTools(noForm));
        assertFalse(noForm.containsKey("form_experiment"));
    }
}
