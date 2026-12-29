package world.willfrog.agent.platform.form;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import world.willfrog.agent.platform.entity.AgentRun;
import world.willfrog.agent.platform.mapper.AgentRunMapper;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 根运行锁定结构读取：提示词业务标识读取顺序（顶层显式键优先）、执行路径、严格/宽松形态读取、
 * 根运行编号与根 ext 解析、调试覆盖、创建受理标记与根/子运行判定。
 */
class RootFormLockTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void promptBusinessNamePrefersExplicitNonBlankTopLevelKeyOverApplied() throws Exception {
        JsonNode node = node("""
                {
                  "prompt_business_name": "alphafrog.agent.explicit",
                  "form_experiment": {"applied": {"promptBusinessName": "alphafrog.agent.skill"}}
                }
                """);
        assertEquals("alphafrog.agent.explicit", RootFormLock.promptBusinessName(node));

        JsonNode padded = node("{\"prompt_business_name\":\"  alphafrog.agent.explicit  \"}");
        assertEquals("alphafrog.agent.explicit", RootFormLock.promptBusinessName(padded));
    }

    @Test
    void promptBusinessNameFallsBackToAppliedThenToDefault() throws Exception {
        JsonNode applied = node("{\"form_experiment\":{\"applied\":"
                + "{\"promptBusinessName\":\"alphafrog.agent.skill.planned\"}}}");
        assertEquals("alphafrog.agent.skill.planned", RootFormLock.promptBusinessName(applied));

        JsonNode paddedApplied = node("{\"form_experiment\":{\"applied\":"
                + "{\"promptBusinessName\":\"  alphafrog.agent.skill  \"}}}");
        assertEquals("alphafrog.agent.skill", RootFormLock.promptBusinessName(paddedApplied));

        assertEquals("alphafrog.agent", RootFormLock.promptBusinessName(node("{}")));
        assertEquals("alphafrog.agent", RootFormLock.promptBusinessName(node("{\"prompt_business_name\":\"\"}")));
        assertEquals("alphafrog.agent", RootFormLock.promptBusinessName(node("{\"prompt_business_name\":\"   \"}")));
        assertEquals("alphafrog.agent", RootFormLock.promptBusinessName(node("{\"prompt_business_name\":123}")));
        assertEquals("alphafrog.agent", RootFormLock.promptBusinessName(node("{\"form_experiment\":\"bad\"}")));
        assertEquals("alphafrog.agent", RootFormLock.promptBusinessName(node(
                "{\"form_experiment\":{\"applied\":{\"promptBusinessName\":\"  \"}}}")));
        assertEquals("alphafrog.agent", RootFormLock.promptBusinessName(node("[]")));
        assertEquals("alphafrog.agent", RootFormLock.promptBusinessName(null));
    }

    @Test
    void promptBusinessNameBlankTopLevelKeyFallsBackToApplied() throws Exception {
        JsonNode blankTopLevel = node("""
                {
                  "prompt_business_name": "   ",
                  "form_experiment": {"applied": {"promptBusinessName": "alphafrog.agent.skill"}}
                }
                """);
        assertEquals("alphafrog.agent.skill", RootFormLock.promptBusinessName(blankTopLevel));

        JsonNode nullTopLevel = node("""
                {
                  "prompt_business_name": null,
                  "form_experiment": {"applied": {"promptBusinessName": "alphafrog.agent.skill.planned"}}
                }
                """);
        assertEquals("alphafrog.agent.skill.planned", RootFormLock.promptBusinessName(nullTopLevel));

        JsonNode numberTopLevel = node("""
                {
                  "prompt_business_name": 42,
                  "form_experiment": {"applied": {"promptBusinessName": "alphafrog.agent.skill"}}
                }
                """);
        assertEquals("alphafrog.agent.skill", RootFormLock.promptBusinessName(numberTopLevel));
    }

    @Test
    void planningModeReadsDirectOnlyOtherwisePlanned() throws Exception {
        assertEquals("direct", RootFormLock.planningMode(
                node("{\"form_experiment\":{\"applied\":{\"planningMode\":\"direct\"}}}")));
        assertEquals("planned", RootFormLock.planningMode(
                node("{\"form_experiment\":{\"applied\":{\"planningMode\":\"planned\"}}}")));
        assertEquals("planned", RootFormLock.planningMode(
                node("{\"form_experiment\":{\"applied\":{\"planningMode\":\"fast\"}}}")));
        assertEquals("planned", RootFormLock.planningMode(
                node("{\"form_experiment\":{\"applied\":{\"planningMode\":1}}}")));
        assertEquals("planned", RootFormLock.planningMode(
                node("{\"form_experiment\":{\"applied\":{}}}")));
        assertEquals("planned", RootFormLock.planningMode(node("{\"form_experiment\":\"bad\"}")));
        assertEquals("planned", RootFormLock.planningMode(node("{}")));
        assertEquals("planned", RootFormLock.planningMode(null));

        assertTrue(RootFormLock.isDirectPlanning(
                node("{\"form_experiment\":{\"applied\":{\"planningMode\":\"direct\"}}}")));
        assertFalse(RootFormLock.isDirectPlanning(node("{}")));
    }

    @Test
    void lockedModeLenientFallsBackToLegacyForMissingOrMalformedStructures() throws Exception {
        assertEquals("SKILL_ON_DEMAND", RootFormLock.lockedModeLenient(
                node("{\"form_experiment\":{\"applied\":{\"mode\":\"SKILL_ON_DEMAND\"}}}")));
        assertEquals("LEGACY_ALL_TOOLS", RootFormLock.lockedModeLenient(
                node("{\"form_experiment\":{\"applied\":{\"mode\":\"LEGACY_ALL_TOOLS\"}}}")));
        assertEquals("LEGACY_ALL_TOOLS", RootFormLock.lockedModeLenient(null));
        assertEquals("LEGACY_ALL_TOOLS", RootFormLock.lockedModeLenient(node("{}")));
        assertEquals("LEGACY_ALL_TOOLS", RootFormLock.lockedModeLenient(node("{\"form_experiment\":\"bad\"}")));
        assertEquals("LEGACY_ALL_TOOLS", RootFormLock.lockedModeLenient(node("{\"form_experiment\":{}}")));
        assertEquals("LEGACY_ALL_TOOLS", RootFormLock.lockedModeLenient(
                node("{\"form_experiment\":{\"applied\":\"bad\"}}")));
        assertEquals("LEGACY_ALL_TOOLS", RootFormLock.lockedModeLenient(
                node("{\"form_experiment\":{\"applied\":{\"mode\":\"UNKNOWN\"}}}")));
        assertEquals("LEGACY_ALL_TOOLS", RootFormLock.lockedModeLenient(
                node("{\"form_experiment\":{\"applied\":{\"mode\":1}}}")));

        assertTrue(RootFormLock.isSkillMode(
                node("{\"form_experiment\":{\"applied\":{\"mode\":\"SKILL_ON_DEMAND\"}}}")));
        assertFalse(RootFormLock.isSkillMode(node("{\"form_experiment\":\"bad\"}")));
        assertFalse(RootFormLock.isSkillMode(node("{}")));
    }

    @Test
    void lockedModeStrictTreatsMissingFormExperimentAsLegacy() {
        assertEquals("LEGACY_ALL_TOOLS", RootFormLock.lockedModeStrict(null));
        assertEquals("LEGACY_ALL_TOOLS", RootFormLock.lockedModeStrict(Map.of()));
        assertEquals("LEGACY_ALL_TOOLS", RootFormLock.lockedModeStrict(
                Map.of("allowed_tools", List.of("searchWeb"))));
    }

    @Test
    void lockedModeStrictReadsRecognizedMode() {
        Map<String, Object> skill = Map.of("form_experiment",
                Map.of("applied", Map.of("mode", "SKILL_ON_DEMAND")));
        Map<String, Object> legacy = Map.of("form_experiment",
                Map.of("applied", Map.of("mode", "LEGACY_ALL_TOOLS")));
        assertEquals("SKILL_ON_DEMAND", RootFormLock.lockedModeStrict(skill));
        assertEquals("LEGACY_ALL_TOOLS", RootFormLock.lockedModeStrict(legacy));
    }

    @Test
    void lockedModeStrictRejectsMalformedFormExperiment() {
        assertStrictRejected(Map.of("form_experiment", "bad"));
        assertStrictRejected(Map.of("form_experiment", List.of("bad")));
        assertStrictRejected(Map.of("form_experiment", 123));
        assertStrictRejected(Map.of("form_experiment", Map.of()));
        assertStrictRejected(Map.of("form_experiment", Map.of("applied", "bad")));
        assertStrictRejected(Map.of("form_experiment", Map.of("applied", List.of())));
        assertStrictRejected(Map.of("form_experiment", Map.of("applied", Map.of())));
        assertStrictRejected(Map.of("form_experiment", Map.of("applied", Map.of("mode", "UNKNOWN"))));
        assertStrictRejected(Map.of("form_experiment", Map.of("applied", Map.of("mode", ""))));
        assertStrictRejected(Map.of("form_experiment", Map.of("applied", Map.of("mode", "skill_on_demand"))));
        assertStrictRejected(Map.of("form_experiment", Map.of("applied", Map.of("mode", 1))));

        Map<String, Object> nullForm = new HashMap<>();
        nullForm.put("form_experiment", null);
        assertStrictRejected(nullForm);
    }

    @Test
    void isSkillModeStrictMatchesStrictReading() {
        assertTrue(RootFormLock.isSkillModeStrict(Map.of("form_experiment",
                Map.of("applied", Map.of("mode", "SKILL_ON_DEMAND")))));
        assertFalse(RootFormLock.isSkillModeStrict(Map.of("form_experiment",
                Map.of("applied", Map.of("mode", "LEGACY_ALL_TOOLS")))));
        assertFalse(RootFormLock.isSkillModeStrict(Map.of()));
        assertFalse(RootFormLock.isSkillModeStrict(null));
        assertThrows(IllegalArgumentException.class, () -> RootFormLock.isSkillModeStrict(
                Map.of("form_experiment", Map.of("applied", Map.of("mode", "UNKNOWN")))));
    }

    @Test
    void resolveRootExtReturnsCurrentRunExtForRootRun() throws Exception {
        AgentRunMapper mapper = mock(AgentRunMapper.class);
        String extJson = "{\"form_experiment\":{\"applied\":{\"mode\":\"SKILL_ON_DEMAND\"}}}";
        when(mapper.findById("run-1")).thenReturn(run("run-1", extJson));

        JsonNode resolved = RootFormLock.resolveRootExt(mapper, JSON, "run-1");

        assertEquals(JSON.readTree(extJson), resolved);
        verify(mapper, times(1)).findById("run-1");
    }

    @Test
    void resolveRootExtReadsRootRunWhenRootRunIdPointsElsewhere() throws Exception {
        AgentRunMapper mapper = mock(AgentRunMapper.class);
        when(mapper.findById("child-1")).thenReturn(run("child-1",
                "{\"root_run_id\":\"root-1\",\"child_run\":true}"));
        String rootExt = "{\"form_experiment\":{\"applied\":{\"mode\":\"SKILL_ON_DEMAND\"}},"
                + "\"allowed_tools\":[\"readFile\"]}";
        when(mapper.findById("root-1")).thenReturn(run("root-1", rootExt));

        JsonNode resolved = RootFormLock.resolveRootExt(mapper, JSON, "child-1");

        assertEquals(JSON.readTree(rootExt), resolved);
        verify(mapper).findById("child-1");
        verify(mapper).findById("root-1");
    }

    @Test
    void resolveRootExtTreatsSelfOrBlankRootRunIdAsCurrentRun() throws Exception {
        AgentRunMapper mapper = mock(AgentRunMapper.class);
        when(mapper.findById("run-1")).thenReturn(run("run-1", "{\"root_run_id\":\"run-1\",\"marker\":1}"));
        when(mapper.findById("run-2")).thenReturn(run("run-2", "{\"root_run_id\":\"   \",\"marker\":2}"));

        assertEquals(1, RootFormLock.resolveRootExt(mapper, JSON, "run-1").get("marker").asInt());
        assertEquals(2, RootFormLock.resolveRootExt(mapper, JSON, "run-2").get("marker").asInt());
        verify(mapper, times(1)).findById("run-1");
        verify(mapper, times(1)).findById("run-2");
    }

    @Test
    void resolveRootExtRejectsMissingRunIdOrDependencies() {
        AgentRunMapper mapper = mock(AgentRunMapper.class);
        assertThrows(IllegalArgumentException.class, () -> RootFormLock.resolveRootExt(mapper, JSON, null));
        assertThrows(IllegalArgumentException.class, () -> RootFormLock.resolveRootExt(mapper, JSON, ""));
        assertThrows(IllegalArgumentException.class, () -> RootFormLock.resolveRootExt(mapper, JSON, "   "));
        assertThrows(IllegalArgumentException.class, () -> RootFormLock.resolveRootExt(null, JSON, "run-1"));
        assertThrows(IllegalArgumentException.class, () -> RootFormLock.resolveRootExt(mapper, null, "run-1"));
    }

    @Test
    void resolveRootExtRejectsMissingCurrentRunOrInvalidExt() {
        AgentRunMapper missing = mock(AgentRunMapper.class);
        IllegalArgumentException currentMissing = assertThrows(IllegalArgumentException.class,
                () -> RootFormLock.resolveRootExt(missing, JSON, "run-1"));
        assertEquals("当前运行不存在", currentMissing.getMessage());

        AgentRunMapper invalidExt = mock(AgentRunMapper.class);
        when(invalidExt.findById("run-1")).thenReturn(run("run-1", "not-json"));
        assertThrows(IllegalArgumentException.class,
                () -> RootFormLock.resolveRootExt(invalidExt, JSON, "run-1"));

        AgentRunMapper blankExt = mock(AgentRunMapper.class);
        when(blankExt.findById("run-1")).thenReturn(run("run-1", "  "));
        assertThrows(IllegalArgumentException.class,
                () -> RootFormLock.resolveRootExt(blankExt, JSON, "run-1"));

        AgentRunMapper nullExt = mock(AgentRunMapper.class);
        when(nullExt.findById("run-1")).thenReturn(run("run-1", null));
        assertThrows(IllegalArgumentException.class,
                () -> RootFormLock.resolveRootExt(nullExt, JSON, "run-1"));

        AgentRunMapper nonObjectExt = mock(AgentRunMapper.class);
        when(nonObjectExt.findById("run-1")).thenReturn(run("run-1", "[1,2]"));
        assertThrows(IllegalArgumentException.class,
                () -> RootFormLock.resolveRootExt(nonObjectExt, JSON, "run-1"));
    }

    @Test
    void resolveRootExtRejectsMissingRootRunOrInvalidRootExt() {
        AgentRunMapper missingRoot = mock(AgentRunMapper.class);
        when(missingRoot.findById("child-1")).thenReturn(run("child-1", "{\"root_run_id\":\"root-1\"}"));
        IllegalArgumentException rootMissing = assertThrows(IllegalArgumentException.class,
                () -> RootFormLock.resolveRootExt(missingRoot, JSON, "child-1"));
        assertEquals("根运行不存在", rootMissing.getMessage());

        AgentRunMapper invalidRootExt = mock(AgentRunMapper.class);
        when(invalidRootExt.findById("child-1")).thenReturn(run("child-1", "{\"root_run_id\":\"root-1\"}"));
        when(invalidRootExt.findById("root-1")).thenReturn(run("root-1", "{broken"));
        assertThrows(IllegalArgumentException.class,
                () -> RootFormLock.resolveRootExt(invalidRootExt, JSON, "child-1"));
    }

    @Test
    void resolveRootRunIdReturnsRootRunIdOrSelf() throws Exception {
        assertEquals("root-1", RootFormLock.resolveRootRunId(
                node("{\"root_run_id\":\"root-1\"}"), "child-1"));
        assertEquals("root-1", RootFormLock.resolveRootRunId(
                node("{\"root_run_id\":\"  root-1  \"}"), "child-1"));
        assertEquals("run-1", RootFormLock.resolveRootRunId(
                node("{\"root_run_id\":\"run-1\"}"), "run-1"));
        assertEquals("run-1", RootFormLock.resolveRootRunId(
                node("{\"root_run_id\":\"  \"}"), "run-1"));
        assertEquals("run-1", RootFormLock.resolveRootRunId(
                node("{\"root_run_id\":1}"), "run-1"));
        assertEquals("run-1", RootFormLock.resolveRootRunId(node("{}"), "run-1"));
        assertEquals("run-1", RootFormLock.resolveRootRunId(node("[]"), "run-1"));
        assertEquals("run-1", RootFormLock.resolveRootRunId(null, "run-1"));
    }

    @Test
    void isRootRunTreatsChildRunFlagAsChild() throws Exception {
        assertFalse(RootFormLock.isRootRun(node("{\"child_run\":true}"), "run-1"));
        assertFalse(RootFormLock.isRootRun(node("{\"child_run\":\"true\"}"), "run-1"));
        assertFalse(RootFormLock.isRootRun(node("{\"child_run\":\" TRUE \"}"), "run-1"));
        assertFalse(RootFormLock.isRootRun(
                node("{\"child_run\":true,\"root_run_id\":\"run-1\"}"), "run-1"));
        assertTrue(RootFormLock.isRootRun(node("{\"child_run\":false}"), "run-1"));
        assertTrue(RootFormLock.isRootRun(node("{\"child_run\":\"false\"}"), "run-1"));
        assertTrue(RootFormLock.isRootRun(node("{\"child_run\":null}"), "run-1"));
        // Jackson 的 asBoolean 把非零数字当 true、零当 false。
        assertFalse(RootFormLock.isRootRun(node("{\"child_run\":1}"), "run-1"));
        assertTrue(RootFormLock.isRootRun(node("{\"child_run\":0}"), "run-1"));
    }

    @Test
    void isRootRunTreatsDifferentRootRunIdAsChild() throws Exception {
        assertFalse(RootFormLock.isRootRun(node("{\"root_run_id\":\"root-1\"}"), "child-1"));
        assertTrue(RootFormLock.isRootRun(node("{\"root_run_id\":\"root-1\"}"), "root-1"));
        assertTrue(RootFormLock.isRootRun(node("{\"root_run_id\":\" root-1 \"}"), "root-1"));
        assertTrue(RootFormLock.isRootRun(node("{\"root_run_id\":\"\"}"), "run-1"));
        assertTrue(RootFormLock.isRootRun(node("{\"root_run_id\":\"   \"}"), "run-1"));
        assertTrue(RootFormLock.isRootRun(node("{\"root_run_id\":null}"), "run-1"));
        assertTrue(RootFormLock.isRootRun(node("{\"root_run_id\":123}"), "run-1"));
    }

    @Test
    void isRootRunDefaultsToRootForMissingOrNonObjectExt() throws Exception {
        assertTrue(RootFormLock.isRootRun(null, "run-1"));
        assertTrue(RootFormLock.isRootRun(node("{}"), "run-1"));
        assertTrue(RootFormLock.isRootRun(node("[]"), "run-1"));
        assertTrue(RootFormLock.isRootRun(node("\"text\""), "run-1"));
    }

    @Test
    void isDebugOverrideOnlyReadsFormExperimentBooleanTrue() throws Exception {
        assertTrue(RootFormLock.isDebugOverride(
                node("{\"form_experiment\":{\"debug_override\":true}}")));
        assertFalse(RootFormLock.isDebugOverride(
                node("{\"form_experiment\":{\"debug_override\":false}}")));
        assertFalse(RootFormLock.isDebugOverride(
                node("{\"form_experiment\":{\"debug_override\":\"true\"}}")));
        assertFalse(RootFormLock.isDebugOverride(
                node("{\"form_experiment\":{\"debug_override\":1}}")));
        assertFalse(RootFormLock.isDebugOverride(node("{\"debug_override\":true}")));
        assertFalse(RootFormLock.isDebugOverride(
                node("{\"debug_override\":true,\"form_experiment\":{}}")));
        assertFalse(RootFormLock.isDebugOverride(node("{\"form_experiment\":\"bad\"}")));
        assertFalse(RootFormLock.isDebugOverride(node("{}")));
        assertFalse(RootFormLock.isDebugOverride(null));
    }

    @Test
    void formCreateStateReadsTextValueOrEmpty() throws Exception {
        assertEquals("PENDING", RootFormLock.formCreateState(
                node("{\"form_create_state\":\"PENDING\"}")));
        assertEquals("ACCEPTED", RootFormLock.formCreateState(
                node("{\"form_create_state\":\"ACCEPTED\"}")));
        assertEquals("", RootFormLock.formCreateState(node("{}")));
        assertEquals("", RootFormLock.formCreateState(node("{\"form_create_state\":1}")));
        assertEquals("", RootFormLock.formCreateState(node("{\"form_create_state\":null}")));
        assertEquals("", RootFormLock.formCreateState(null));
    }

    @Test
    void hasFormExperimentRequiresNonNullFieldAndFormExperimentReturnsNode() throws Exception {
        assertTrue(RootFormLock.hasFormExperiment(node("{\"form_experiment\":{}}")));
        assertFalse(RootFormLock.hasFormExperiment(node("{}")));
        assertFalse(RootFormLock.hasFormExperiment(node("{\"form_experiment\":null}")));
        assertFalse(RootFormLock.hasFormExperiment(node("[]")));
        assertFalse(RootFormLock.hasFormExperiment(null));

        JsonNode form = RootFormLock.formExperiment(
                node("{\"form_experiment\":{\"applied\":{\"mode\":\"SKILL_ON_DEMAND\"}}}"));
        assertEquals("SKILL_ON_DEMAND", form.path("applied").path("mode").asText());
        assertNull(RootFormLock.formExperiment(null));
        assertNull(RootFormLock.formExperiment(node("{}")));
    }

    @Test
    void parseExtNodeRejectsBlankInvalidAndNonObjectExt() throws Exception {
        assertEquals(JSON.readTree("{\"a\":1}"), RootFormLock.parseExtNode(JSON, "{\"a\":1}"));
        assertThrows(IllegalArgumentException.class, () -> RootFormLock.parseExtNode(JSON, null));
        assertThrows(IllegalArgumentException.class, () -> RootFormLock.parseExtNode(JSON, "  "));
        assertThrows(IllegalArgumentException.class, () -> RootFormLock.parseExtNode(JSON, "{bad"));
        assertThrows(IllegalArgumentException.class, () -> RootFormLock.parseExtNode(JSON, "[]"));
        assertThrows(IllegalArgumentException.class, () -> RootFormLock.parseExtNode(JSON, "null"));
    }

    private static JsonNode node(String json) throws Exception {
        return JSON.readTree(json);
    }

    private static AgentRun run(String id, String ext) {
        AgentRun run = new AgentRun();
        run.setId(id);
        run.setExt(ext);
        return run;
    }

    private static void assertStrictRejected(Map<String, Object> ext) {
        assertThrows(IllegalArgumentException.class, () -> RootFormLock.lockedModeStrict(ext));
    }
}
