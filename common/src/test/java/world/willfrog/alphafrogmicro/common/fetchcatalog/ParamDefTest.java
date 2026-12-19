package world.willfrog.alphafrogmicro.common.fetchcatalog;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link ParamDef} 反序列化兼容性与新字段行为测试。
 */
class ParamDefTest {

    private final ObjectMapper objectMapper = new ObjectMapper()
            .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false);

    @Test
    void deserializesLegacyFiveFieldJson() throws Exception {
        String json = """
                {
                  "label": "开始日期",
                  "description": "日期范围的开始日期",
                  "type": "string",
                  "format": "yyyyMMdd",
                  "default": "20200101"
                }
                """;

        ParamDef def = objectMapper.readValue(json, ParamDef.class);

        assertEquals("开始日期", def.getLabel());
        assertEquals("日期范围的开始日期", def.getDescription());
        assertEquals("string", def.getType());
        assertEquals("yyyyMMdd", def.getFormat());
        assertEquals("20200101", def.getDefaultValue());
        // 旧 JSON 没有新字段时，新字段全部保持 null
        assertNull(def.getMin());
        assertNull(def.getMax());
        assertNull(def.getChoices());
        assertNull(def.getFixed());
        assertNull(def.getFixedValue());
        assertNull(def.getConflictsWith());
        assertNull(def.getDependsOn());
        // fixed 为 null 时 isFixed() 为 false；effectiveFixedValue() 回退到 default
        assertFalse(def.isFixed());
        assertEquals("20200101", def.effectiveFixedValue());
    }

    @Test
    void deserializesAllNewFieldsAndIgnoresUnknownFields() throws Exception {
        String json = """
                {
                  "label": "每页条数",
                  "description": "分页大小",
                  "type": "number",
                  "format": null,
                  "default": 100,
                  "min": 1,
                  "max": 6000,
                  "choices": [1, 100, 6000, "auto"],
                  "fixed": true,
                  "fixedValue": 100,
                  "conflictsWith": ["offset", "date_range"],
                  "dependsOn": ["trade_date", "limit"],
                  "someUnknownField": { "a": 1 }
                }
                """;

        ParamDef def = objectMapper.readValue(json, ParamDef.class);

        assertEquals("每页条数", def.getLabel());
        assertEquals("number", def.getType());
        assertEquals(100, def.getDefaultValue());
        assertEquals(Double.valueOf(1.0), def.getMin());
        assertEquals(Double.valueOf(6000.0), def.getMax());
        assertEquals(Arrays.asList(1, 100, 6000, "auto"), def.getChoices());
        assertEquals(Boolean.TRUE, def.getFixed());
        assertTrue(def.isFixed());
        assertEquals(100, def.getFixedValue());
        assertEquals(List.of("offset", "date_range"), def.getConflictsWith());
        assertEquals(List.of("trade_date", "limit"), def.getDependsOn());
        assertEquals(100, def.effectiveFixedValue());
    }

    @Test
    void deserializesFixedFalseAndMissingOptionalFieldsToNull() throws Exception {
        String json = """
                {
                  "type": "number",
                  "fixed": false,
                  "default": 10
                }
                """;

        ParamDef def = objectMapper.readValue(json, ParamDef.class);

        assertFalse(def.isFixed());
        assertEquals(Boolean.FALSE, def.getFixed());
        assertNull(def.getFixedValue());
        assertNull(def.getLabel());
        assertNull(def.getDescription());
        assertNull(def.getFormat());
        assertNull(def.getMin());
        assertNull(def.getMax());
        assertNull(def.getChoices());
        assertNull(def.getConflictsWith());
        assertNull(def.getDependsOn());
        assertEquals(10, def.getDefaultValue());
        // 非固定项 effectiveFixedValue 仍按 fixedValue 否则 default 计算
        assertEquals(10, def.effectiveFixedValue());
    }

    @Test
    void emptyJsonObjectGivesAllNullsAndNotFixed() throws Exception {
        ParamDef def = objectMapper.readValue("{}", ParamDef.class);

        assertNull(def.getLabel());
        assertNull(def.getDescription());
        assertNull(def.getType());
        assertNull(def.getFormat());
        assertNull(def.getDefaultValue());
        assertNull(def.getMin());
        assertNull(def.getMax());
        assertNull(def.getChoices());
        assertNull(def.getFixed());
        assertNull(def.getFixedValue());
        assertNull(def.getConflictsWith());
        assertNull(def.getDependsOn());
        assertFalse(def.isFixed());
        assertNull(def.effectiveFixedValue());
    }

    @Test
    void effectiveFixedValuePrefersFixedValueThenFallsBackToDefault() {
        ParamDef def = new ParamDef();
        assertNull(def.effectiveFixedValue());

        def.setDefaultValue("fallback");
        assertEquals("fallback", def.effectiveFixedValue());

        def.setFixedValue("explicit");
        assertEquals("explicit", def.effectiveFixedValue());

        def.setFixedValue(null);
        assertEquals("fallback", def.effectiveFixedValue());
    }

    @Test
    void isFixedOnlyTrueWhenFixedIsBooleanTrue() {
        ParamDef def = new ParamDef();
        assertFalse(def.isFixed());

        def.setFixed(Boolean.FALSE);
        assertFalse(def.isFixed());

        def.setFixed(Boolean.TRUE);
        assertTrue(def.isFixed());

        def.setFixed(null);
        assertFalse(def.isFixed());
    }

    @Test
    void gettersAndSettersRoundTripAllNewFields() {
        ParamDef def = new ParamDef();
        def.setMin(0.0);
        def.setMax(100.0);
        def.setChoices(List.of("a", 1));
        def.setFixed(Boolean.TRUE);
        def.setFixedValue("a");
        def.setConflictsWith(List.of("x"));
        def.setDependsOn(List.of("y"));

        assertEquals(Double.valueOf(0.0), def.getMin());
        assertEquals(Double.valueOf(100.0), def.getMax());
        assertEquals(List.of("a", 1), def.getChoices());
        assertEquals(Boolean.TRUE, def.getFixed());
        assertTrue(def.isFixed());
        assertEquals("a", def.getFixedValue());
        assertEquals("a", def.effectiveFixedValue());
        assertEquals(List.of("x"), def.getConflictsWith());
        assertEquals(List.of("y"), def.getDependsOn());
    }
}
