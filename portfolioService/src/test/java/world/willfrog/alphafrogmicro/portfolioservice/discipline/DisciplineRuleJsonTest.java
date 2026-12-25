package world.willfrog.alphafrogmicro.portfolioservice.discipline;

import org.junit.jupiter.api.Test;
import world.willfrog.alphafrogmicro.common.dto.ResponseCode;
import world.willfrog.alphafrogmicro.portfolioservice.exception.BizException;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DisciplineRuleJsonTest {

    @Test
    void parsesFixedCalendarAndDeviationThreshold() {
        DisciplineRuleJson calendar = DisciplineRuleJson.parse("""
                {"triggerMode":"FIXED_CALENDAR","calendar":"WEEKLY","minTradeAmount":100.5,
                 "executionPrice":"CLOSE"}
                """);
        assertEquals(DisciplineRuleJson.TriggerMode.FIXED_CALENDAR, calendar.triggerMode());
        assertEquals(DisciplineRuleJson.Calendar.WEEKLY, calendar.calendar());
        assertNull(calendar.deviationType());
        assertEquals(new BigDecimal("100.5"), calendar.minTradeAmount());
        assertEquals(DisciplineRuleJson.ExecutionPrice.CLOSE, calendar.executionPrice());
        assertTrue(calendar.conditions().isEmpty());

        DisciplineRuleJson deviation = DisciplineRuleJson.parse("""
                {"triggerMode":"DEVIATION_THRESHOLD","deviationType":"RELATIVE_PERCENT",
                 "deviationThreshold":5,"minTradeAmount":1,
                 "conditionJoin":"ALL","conditions":[
                   {"indicator":"return_pct","operator":">=","value":0.1,"window":20}
                 ]}
                """);
        assertEquals(DisciplineRuleJson.TriggerMode.DEVIATION_THRESHOLD, deviation.triggerMode());
        assertEquals(DisciplineRuleJson.DeviationType.RELATIVE_PERCENT, deviation.deviationType());
        assertEquals(new BigDecimal("5"), deviation.deviationThreshold());
        assertEquals(DisciplineRuleJson.ExecutionPrice.HIGH_LOW_MID, deviation.executionPrice());
        assertEquals(DisciplineRuleJson.ConditionJoin.ALL, deviation.conditionJoin());
        assertEquals("return_pct", deviation.conditions().get(0).indicator());
        assertEquals(20, deviation.conditions().get(0).window());
        assertTrue(DisciplineRuleJson.isStructured("""
                {"triggerMode":"FIXED_CALENDAR","calendar":"MONTHLY","minTradeAmount":1}
                """));
    }

    @Test
    void rejectsTheOtherTriggerFieldsAndMissingMinTradeAmount() {
        assertFormat("""
                {"triggerMode":"FIXED_CALENDAR","calendar":"WEEKLY",
                 "deviationType":"ABSOLUTE_PERCENTAGE_POINTS","minTradeAmount":1}
                """);
        assertFormat("""
                {"triggerMode":"DEVIATION_THRESHOLD","calendar":"WEEKLY",
                 "deviationType":"ABSOLUTE_PERCENTAGE_POINTS","deviationThreshold":1,"minTradeAmount":1}
                """);
        assertFormat("""
                {"triggerMode":"FIXED_CALENDAR","calendar":"WEEKLY"}
                """);
        assertFormat("""
                {"triggerMode":"FIXED_CALENDAR","calendar":"WEEKLY","minTradeAmount":0}
                """);
        assertFormat("""
                {"triggerMode":"FIXED_CALENDAR","calendar":"WEEKLY","minTradeAmount":0.0000001}
                """);
    }

    @Test
    void nestedOrTooManyConditionsAreOneLayer() {
        BizException nested = assertThrows(BizException.class, () -> DisciplineRuleJson.requireStructured("""
                {"triggerMode":"FIXED_CALENDAR","calendar":"WEEKLY","minTradeAmount":1,
                 "conditionJoin":"ALL","conditions":[
                   {"indicator":"return_pct","operator":">","value":1,
                    "conditions":[{"indicator":"volatility","operator":">","value":1}]}
                 ]}
                """));
        assertEquals(ResponseCode.PARAM_ERROR, nested.getCode());
        assertEquals("规则只支持一层条件", nested.getMessage());

        BizException tooMany = assertThrows(BizException.class, () -> DisciplineRuleJson.parse("""
                {"triggerMode":"FIXED_CALENDAR","calendar":"WEEKLY","minTradeAmount":1,
                 "conditionJoin":"ANY","conditions":[
                   {"indicator":"return_pct","operator":">","value":1},
                   {"indicator":"volatility","operator":">","value":1},
                   {"indicator":"cash_ratio","operator":">","value":1},
                   {"indicator":"position_ratio","operator":">","value":1}
                 ]}
                """));
        assertEquals("规则只支持一层条件", tooMany.getMessage());
    }

    @Test
    void unknownRootAndConditionFieldsAreRejected() {
        BizException root = assertThrows(BizException.class, () -> DisciplineRuleJson.parse("""
                {"triggerMode":"FIXED_CALENDAR","calendar":"WEEKLY","minTradeAmount":1,"foo":"ignored"}
                """));
        assertEquals(ResponseCode.PARAM_ERROR, root.getCode());
        assertEquals("规则内容包含不认识的字段：foo", root.getMessage());
        assertTrue(DisciplineRuleJson.looksStructured("""
                {"triggerMode":"FIXED_CALENDAR","calendar":"WEEKLY","minTradeAmount":1,"foo":"ignored"}
                """));
        assertFalse(DisciplineRuleJson.isStructured("""
                {"triggerMode":"FIXED_CALENDAR","calendar":"WEEKLY","minTradeAmount":1,"foo":"ignored"}
                """));

        BizException nested = assertThrows(BizException.class, () -> DisciplineRuleJson.parse("""
                {"triggerMode":"DEVIATION_THRESHOLD","deviationType":"RELATIVE_PERCENT",
                 "deviationThreshold":5,"minTradeAmount":1,"conditionJoin":"ALL","conditions":[
                   {"indicator":"return_pct","operator":">=","value":0.1,"window":20,"bar":1}
                 ]}
                """));
        assertEquals("规则内容包含不认识的字段：bar", nested.getMessage());
    }

    @Test
    void unknownIndicatorIsRejected() {
        BizException error = assertThrows(BizException.class, () -> DisciplineRuleJson.requireStructured("""
                {"triggerMode":"FIXED_CALENDAR","calendar":"WEEKLY","minTradeAmount":1,
                 "conditionJoin":"ALL","conditions":[
                   {"indicator":"pe_ratio","operator":">","value":10}
                 ]}
                """));
        assertEquals(ResponseCode.PARAM_ERROR, error.getCode());
        assertEquals("条件只能从平台候选指标中选择", error.getMessage());
    }

    @Test
    void emptyObjectIsNotStructured() {
        assertFalse(DisciplineRuleJson.isStructured("{}"));
        assertFalse(DisciplineRuleJson.isStructured(null));
        assertFalse(DisciplineRuleJson.isStructured(""));
        assertEquals(Optional.empty(), DisciplineRuleJson.tryParse("{}"));
        BizException error = assertThrows(BizException.class, () -> DisciplineRuleJson.parse("{}"));
        assertEquals(ResponseCode.PARAM_ERROR, error.getCode());
        assertEquals("规则格式不正确", error.getMessage());
    }

    @Test
    void targetPercentsMustSumToOneHundred() {
        DisciplineRuleJson.validateTargetPercents(List.of(new BigDecimal("60"), new BigDecimal("40.00")));
        BizException error = assertThrows(BizException.class,
                () -> DisciplineRuleJson.validateTargetPercents(List.of(new BigDecimal("50"))));
        assertEquals("目标比例合计必须为 100%", error.getMessage());
        assertEquals(ResponseCode.PARAM_ERROR, error.getCode());
    }

    private static void assertFormat(String json) {
        BizException error = assertThrows(BizException.class, () -> DisciplineRuleJson.requireStructured(json));
        assertEquals(ResponseCode.PARAM_ERROR, error.getCode());
        assertEquals("规则格式不正确", error.getMessage());
    }
}
