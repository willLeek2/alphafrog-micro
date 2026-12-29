package world.willfrog.agent.platform.form;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 形态三元组校验函数：合法三元组通过并带出规范三元组，任何字段缺失、类型错误、JSON 解析失败、
 * 尾随内容或组合不合法都判定为非法。
 */
class FormArchitectureValidatorTest {

    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void validLegacyTuple() throws Exception {
        FormArchitectureValidator.ValidationResult result =
                FormArchitectureValidator.validate(json("LEGACY_ALL_TOOLS", "planned", "alphafrog.agent"));
        assertTrue(result.valid());
        assertEquals(FormArchitecture.legacy(), result.architecture());
        assertEquals("", result.reason());
    }

    @Test
    void validSkillTuplesForPlannedAndDirect() throws Exception {
        FormArchitectureValidator.ValidationResult direct =
                FormArchitectureValidator.validate(json("SKILL_ON_DEMAND", "direct", "alphafrog.agent.skill"));
        assertTrue(direct.valid());
        assertEquals(new FormArchitecture(
                FormArchitecture.MODE_SKILL_ON_DEMAND,
                FormArchitecture.PLANNING_DIRECT,
                "alphafrog.agent.skill"), direct.architecture());

        FormArchitectureValidator.ValidationResult planned =
                FormArchitectureValidator.validate(json("SKILL_ON_DEMAND", "planned", "alphafrog.agent.skill.planned"));
        assertTrue(planned.valid());
        assertEquals(new FormArchitecture(
                FormArchitecture.MODE_SKILL_ON_DEMAND,
                FormArchitecture.PLANNING_PLANNED,
                "alphafrog.agent.skill.planned"), planned.architecture());
    }

    @Test
    void validBusinessNameCharactersAndLengthBoundaries() throws Exception {
        assertTrue(FormArchitectureValidator.validate(
                json("SKILL_ON_DEMAND", "direct", "a")).valid());
        assertTrue(FormArchitectureValidator.validate(
                json("SKILL_ON_DEMAND", "direct", "a".repeat(96))).valid());
        assertTrue(FormArchitectureValidator.validate(
                json("SKILL_ON_DEMAND", "direct", "skill_v1-beta.2")).valid());
        assertTrue(FormArchitectureValidator.validate(
                json("SKILL_ON_DEMAND", "planned", "0")).valid());
    }

    @Test
    void validIgnoresUnknownExtraFields() throws Exception {
        ObjectNode node = (ObjectNode) JSON.readTree(
                json("SKILL_ON_DEMAND", "direct", "alphafrog.agent.skill"));
        node.put("schemaVersion", 1);
        node.put("note", "extra fields are ignored");
        FormArchitectureValidator.ValidationResult result =
                FormArchitectureValidator.validate(JSON.writeValueAsString(node));
        assertTrue(result.valid());
        assertEquals("alphafrog.agent.skill", result.architecture().promptBusinessName());
    }

    @Test
    void invalidNullOrBlank() {
        assertInvalid(FormArchitectureValidator.validate(null), "null");
        assertInvalid(FormArchitectureValidator.validate(""), "empty");
        assertInvalid(FormArchitectureValidator.validate("   "), "spaces");
        assertInvalid(FormArchitectureValidator.validate("\n\t"), "whitespace");
    }

    @Test
    void invalidNotJsonOrTrailingTokens() throws Exception {
        assertInvalid(FormArchitectureValidator.validate("not-json"), "plain text");
        assertInvalid(FormArchitectureValidator.validate("{"), "truncated");
        assertInvalid(FormArchitectureValidator.validate("{\"mode\":"), "truncated field");
        String valid = json("LEGACY_ALL_TOOLS", "planned", "alphafrog.agent");
        assertInvalid(FormArchitectureValidator.validate(valid + " trailing"), "trailing text");
        assertInvalid(FormArchitectureValidator.validate(valid + "{}"), "second object");
        assertInvalid(FormArchitectureValidator.validate(valid + " []"), "trailing array");
    }

    @Test
    void invalidJsonNullAndNonObject() {
        FormArchitectureValidator.ValidationResult jsonNull = FormArchitectureValidator.validate("null");
        assertInvalid(jsonNull, "json null");
        assertEquals("候选值为空", jsonNull.reason());
        assertInvalid(FormArchitectureValidator.validate("[]"), "array");
        assertInvalid(FormArchitectureValidator.validate("[{}]"), "array of object");
        assertInvalid(FormArchitectureValidator.validate("\"text\""), "string");
        assertInvalid(FormArchitectureValidator.validate("123"), "number");
        assertInvalid(FormArchitectureValidator.validate("true"), "boolean");
    }

    @Test
    void invalidMissingOrNullFields() {
        assertInvalid(FormArchitectureValidator.validate("{}"), "empty object");
        assertInvalid(FormArchitectureValidator.validate(
                "{\"planningMode\":\"planned\",\"promptBusinessName\":\"alphafrog.agent\"}"), "missing mode");
        assertInvalid(FormArchitectureValidator.validate(
                "{\"mode\":\"LEGACY_ALL_TOOLS\",\"promptBusinessName\":\"alphafrog.agent\"}"), "missing planningMode");
        assertInvalid(FormArchitectureValidator.validate(
                "{\"mode\":\"LEGACY_ALL_TOOLS\",\"planningMode\":\"planned\"}"), "missing promptBusinessName");
        assertInvalid(FormArchitectureValidator.validate(
                "{\"mode\":null,\"planningMode\":\"planned\",\"promptBusinessName\":\"alphafrog.agent\"}"), "null mode");
        assertInvalid(FormArchitectureValidator.validate(
                "{\"mode\":\"LEGACY_ALL_TOOLS\",\"planningMode\":null,\"promptBusinessName\":\"alphafrog.agent\"}"),
                "null planningMode");
        assertInvalid(FormArchitectureValidator.validate(
                "{\"mode\":\"LEGACY_ALL_TOOLS\",\"planningMode\":\"planned\",\"promptBusinessName\":null}"),
                "null promptBusinessName");
        assertInvalid(FormArchitectureValidator.validate(
                "{\"mode\":\"  \",\"planningMode\":\"planned\",\"promptBusinessName\":\"alphafrog.agent\"}"), "blank mode");
        assertInvalid(FormArchitectureValidator.validate(
                "{\"mode\":\"LEGACY_ALL_TOOLS\",\"planningMode\":\"  \",\"promptBusinessName\":\"alphafrog.agent\"}"),
                "blank planningMode");
        assertInvalid(FormArchitectureValidator.validate(
                "{\"mode\":\"SKILL_ON_DEMAND\",\"planningMode\":\"direct\",\"promptBusinessName\":\"   \"}"),
                "blank promptBusinessName");
    }

    @Test
    void invalidWrongFieldTypes() {
        assertInvalid(FormArchitectureValidator.validate(
                "{\"mode\":123,\"planningMode\":\"planned\",\"promptBusinessName\":\"alphafrog.agent\"}"), "numeric mode");
        assertInvalid(FormArchitectureValidator.validate(
                "{\"mode\":{},\"planningMode\":\"planned\",\"promptBusinessName\":\"alphafrog.agent\"}"), "object mode");
        assertInvalid(FormArchitectureValidator.validate(
                "{\"mode\":\"LEGACY_ALL_TOOLS\",\"planningMode\":true,\"promptBusinessName\":\"alphafrog.agent\"}"),
                "boolean planningMode");
        assertInvalid(FormArchitectureValidator.validate(
                "{\"mode\":\"LEGACY_ALL_TOOLS\",\"planningMode\":[\"planned\"],\"promptBusinessName\":\"alphafrog.agent\"}"),
                "array planningMode");
        assertInvalid(FormArchitectureValidator.validate(
                "{\"mode\":\"LEGACY_ALL_TOOLS\",\"planningMode\":\"planned\",\"promptBusinessName\":42}"),
                "numeric promptBusinessName");
        assertInvalid(FormArchitectureValidator.validate(
                "{\"mode\":\"LEGACY_ALL_TOOLS\",\"planningMode\":\"planned\",\"promptBusinessName\":[\"alphafrog.agent\"]}"),
                "array promptBusinessName");
        assertInvalid(FormArchitectureValidator.validate(
                "{\"mode\":\"LEGACY_ALL_TOOLS\",\"planningMode\":\"planned\","
                        + "\"promptBusinessName\":{\"v\":\"alphafrog.agent\"}}"), "object promptBusinessName");
    }

    @Test
    void invalidUnknownMode() {
        assertInvalid(FormArchitectureValidator.validate(
                "{\"mode\":\"SKILL\",\"planningMode\":\"planned\",\"promptBusinessName\":\"alphafrog.agent.skill\"}"),
                "unknown mode");
        assertInvalid(FormArchitectureValidator.validate(
                "{\"mode\":\"legacy_all_tools\",\"planningMode\":\"planned\",\"promptBusinessName\":\"alphafrog.agent\"}"),
                "lowercase mode");
        assertInvalid(FormArchitectureValidator.validate(
                "{\"mode\":\" LEGACY_ALL_TOOLS \",\"planningMode\":\"planned\","
                        + "\"promptBusinessName\":\"alphafrog.agent\"}"), "padded mode");
    }

    @Test
    void invalidUnknownPlanningMode() {
        assertInvalid(FormArchitectureValidator.validate(
                "{\"mode\":\"SKILL_ON_DEMAND\",\"planningMode\":\"plan\",\"promptBusinessName\":\"alphafrog.agent.skill\"}"),
                "unknown planningMode");
        assertInvalid(FormArchitectureValidator.validate(
                "{\"mode\":\"SKILL_ON_DEMAND\",\"planningMode\":\"DIRECT\",\"promptBusinessName\":\"alphafrog.agent.skill\"}"),
                "uppercase planningMode");
        assertInvalid(FormArchitectureValidator.validate(
                "{\"mode\":\"SKILL_ON_DEMAND\",\"planningMode\":\" planned \","
                        + "\"promptBusinessName\":\"alphafrog.agent.skill\"}"), "padded planningMode");
    }

    @Test
    void invalidBusinessNameFormatAndLength() throws Exception {
        assertInvalid(FormArchitectureValidator.validate(
                json("SKILL_ON_DEMAND", "direct", "AlphaFrog.Agent")), "uppercase");
        assertInvalid(FormArchitectureValidator.validate(
                json("SKILL_ON_DEMAND", "direct", "alpha frog")), "space");
        assertInvalid(FormArchitectureValidator.validate(
                json("SKILL_ON_DEMAND", "direct", "alpha/frog")), "slash");
        assertInvalid(FormArchitectureValidator.validate(
                json("SKILL_ON_DEMAND", "direct", "alpha:frog")), "colon");
        assertInvalid(FormArchitectureValidator.validate(
                json("SKILL_ON_DEMAND", "direct", "技能.agent")), "chinese");
        assertInvalid(FormArchitectureValidator.validate(
                json("SKILL_ON_DEMAND", "direct", "alpha@frog")), "at sign");
        assertInvalid(FormArchitectureValidator.validate(
                json("SKILL_ON_DEMAND", "direct", " alphafrog.agent.skill")), "leading space");
        assertInvalid(FormArchitectureValidator.validate(
                json("SKILL_ON_DEMAND", "direct", "a".repeat(97))), "97 chars");
    }

    @Test
    void invalidLegacyTupleCombinations() throws Exception {
        assertInvalid(FormArchitectureValidator.validate(
                json("LEGACY_ALL_TOOLS", "direct", "alphafrog.agent")), "legacy direct");
        assertInvalid(FormArchitectureValidator.validate(
                json("LEGACY_ALL_TOOLS", "planned", "alphafrog.agent.skill")), "legacy non-default name");
        assertInvalid(FormArchitectureValidator.validate(
                json("LEGACY_ALL_TOOLS", "direct", "alphafrog.agent.skill")), "legacy both wrong");
    }

    @Test
    void invalidSkillTupleWithDefaultBusinessName() throws Exception {
        assertInvalid(FormArchitectureValidator.validate(
                json("SKILL_ON_DEMAND", "planned", "alphafrog.agent")), "skill planned default");
        assertInvalid(FormArchitectureValidator.validate(
                json("SKILL_ON_DEMAND", "direct", "alphafrog.agent")), "skill direct default");
    }

    @Test
    void validateNodeHandlesParsedJsonNodes() throws Exception {
        JsonNode valid = JSON.readTree(json("SKILL_ON_DEMAND", "direct", "alphafrog.agent.skill"));
        FormArchitectureValidator.ValidationResult result = FormArchitectureValidator.validateNode(valid);
        assertTrue(result.valid());
        assertEquals(new FormArchitecture("SKILL_ON_DEMAND", "direct", "alphafrog.agent.skill"),
                result.architecture());

        assertInvalid(FormArchitectureValidator.validateNode(null), "null node");
        assertInvalid(FormArchitectureValidator.validateNode(JSON.nullNode()), "json null node");
        assertInvalid(FormArchitectureValidator.validateNode(JSON.readTree("[]")), "array node");
        assertInvalid(FormArchitectureValidator.validateNode(JSON.readTree("\"text\"")), "text node");
        assertInvalid(FormArchitectureValidator.validateNode(JSON.readTree("{}")), "empty object node");
        assertInvalid(FormArchitectureValidator.validateNode(
                JSON.readTree("{\"mode\":\"SKILL_ON_DEMAND\"}")), "incomplete object node");

        ObjectNode extra = (ObjectNode) JSON.readTree(
                json("SKILL_ON_DEMAND", "planned", "alphafrog.agent.skill.planned"));
        extra.put("unrelated", true);
        assertEquals("SKILL_ON_DEMAND:planned:alphafrog.agent.skill.planned",
                FormArchitectureValidator.validateNode(extra).architecture().toolProfileId());
    }

    private static String json(String mode, String planningMode, String businessName) throws Exception {
        ObjectNode node = JSON.createObjectNode();
        node.put("mode", mode);
        node.put("planningMode", planningMode);
        node.put("promptBusinessName", businessName);
        return JSON.writeValueAsString(node);
    }

    private static void assertInvalid(FormArchitectureValidator.ValidationResult result, String label) {
        assertFalse(result.valid(), label);
        assertNull(result.architecture(), label);
        assertNotNull(result.reason(), label);
        assertFalse(result.reason().isBlank(), label);
    }
}
