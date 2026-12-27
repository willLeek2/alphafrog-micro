package world.willfrog.alphafrogmicro.portfolioservice.discipline;

import org.junit.jupiter.api.Test;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class DisciplineCalendarDueTest {

    private static final Set<LocalDate> HOLIDAYS = Set.of(
            LocalDate.of(2024, 1, 1)
    );

    private final DisciplineCalendarDue due = new DisciplineCalendarDue(date -> {
        if (date.getDayOfWeek() == DayOfWeek.SATURDAY || date.getDayOfWeek() == DayOfWeek.SUNDAY
                || HOLIDAYS.contains(date)) {
            return DisciplineCalendarDue.DayStatus.NOT_TRADING;
        }
        return DisciplineCalendarDue.DayStatus.TRADING;
    });

    @Test
    void monthlyLastTradingDayIsDueEvenIntradayAndMidMonthIsNot() {
        assertEquals(DisciplineCalendarDue.Due.NOT_DUE,
                due.evaluate(LocalDate.of(2024, 1, 15), DisciplineRuleJson.Calendar.MONTHLY).due());
        assertEquals(DisciplineCalendarDue.Due.DUE,
                due.evaluate(LocalDate.of(2024, 1, 31), DisciplineRuleJson.Calendar.MONTHLY).due());
        assertEquals(DisciplineCalendarDue.Due.NOT_DUE,
                due.evaluate(LocalDate.of(2024, 1, 30), DisciplineRuleJson.Calendar.MONTHLY).due());
    }

    @Test
    void weeklyDueOnFirstTradingDayOfIsoWeek() {
        assertEquals(DisciplineCalendarDue.Due.DUE,
                due.evaluate(LocalDate.of(2024, 1, 15), DisciplineRuleJson.Calendar.WEEKLY).due());
        assertEquals(DisciplineCalendarDue.Due.NOT_DUE,
                due.evaluate(LocalDate.of(2024, 1, 16), DisciplineRuleJson.Calendar.WEEKLY).due());
        assertEquals(DisciplineCalendarDue.Due.DUE,
                due.evaluate(LocalDate.of(2024, 1, 2), DisciplineRuleJson.Calendar.WEEKLY).due());
        assertEquals(DisciplineCalendarDue.Due.NOT_DUE,
                due.evaluate(LocalDate.of(2024, 1, 3), DisciplineRuleJson.Calendar.WEEKLY).due());
    }

    @Test
    void quarterEndUsesLastTradingDayOfMarchJuneSeptemberDecember() {
        assertEquals(DisciplineCalendarDue.Due.DUE,
                due.evaluate(LocalDate.of(2024, 3, 29), DisciplineRuleJson.Calendar.QUARTER_END).due());
        assertEquals(DisciplineCalendarDue.Due.NOT_DUE,
                due.evaluate(LocalDate.of(2024, 3, 28), DisciplineRuleJson.Calendar.QUARTER_END).due());
        assertEquals(DisciplineCalendarDue.Due.NOT_DUE,
                due.evaluate(LocalDate.of(2024, 4, 30), DisciplineRuleJson.Calendar.QUARTER_END).due());
        assertEquals(DisciplineCalendarDue.Due.DUE,
                due.evaluate(LocalDate.of(2024, 6, 28), DisciplineRuleJson.Calendar.QUARTER_END).due());
    }

    @Test
    void missingRecordAndQueryFailureAreUnknownNotNonTrading() {
        DisciplineCalendarDue missing = new DisciplineCalendarDue(date -> DisciplineCalendarDue.DayStatus.RECORD_MISSING);
        DisciplineCalendarDue.Result missingResult = missing.evaluate(
                LocalDate.of(2024, 1, 31), DisciplineRuleJson.Calendar.MONTHLY);
        assertEquals(DisciplineCalendarDue.Due.UNKNOWN, missingResult.due());
        assertEquals(DisciplineCheckReasons.CALENDAR_RECORD_MISSING, missingResult.reasonCode());

        DisciplineCalendarDue failing = new DisciplineCalendarDue(date -> DisciplineCalendarDue.DayStatus.QUERY_FAILED);
        DisciplineCalendarDue.Result failed = failing.evaluate(
                LocalDate.of(2024, 1, 15), DisciplineRuleJson.Calendar.WEEKLY);
        assertEquals(DisciplineCalendarDue.Due.UNKNOWN, failed.due());
        assertEquals(DisciplineCheckReasons.CALENDAR_QUERY_FAILED, failed.reasonCode());
    }

    @Test
    void laterUnknownDayBlocksMonthlyLastTradingDay() {
        DisciplineCalendarDue mixed = new DisciplineCalendarDue(date -> {
            if (date.equals(LocalDate.of(2024, 1, 31))) {
                return DisciplineCalendarDue.DayStatus.RECORD_MISSING;
            }
            if (date.getDayOfWeek() == DayOfWeek.SATURDAY || date.getDayOfWeek() == DayOfWeek.SUNDAY) {
                return DisciplineCalendarDue.DayStatus.NOT_TRADING;
            }
            return DisciplineCalendarDue.DayStatus.TRADING;
        });
        DisciplineCalendarDue.Result result = mixed.evaluate(
                LocalDate.of(2024, 1, 30), DisciplineRuleJson.Calendar.MONTHLY);
        assertEquals(DisciplineCalendarDue.Due.UNKNOWN, result.due());
        assertEquals(DisciplineCheckReasons.CALENDAR_RECORD_MISSING, result.reasonCode());
    }

    @Test
    void allNonTradingDaysAreNotDue() {
        DisciplineCalendarDue none = new DisciplineCalendarDue(date -> DisciplineCalendarDue.DayStatus.NOT_TRADING);
        DisciplineCalendarDue.Result result = none.evaluate(
                LocalDate.of(2024, 1, 31), DisciplineRuleJson.Calendar.MONTHLY);
        assertEquals(DisciplineCalendarDue.Due.NOT_DUE, result.due());
        assertEquals(DisciplineCheckReasons.CALENDAR_NOT_DUE, result.reasonCode());
        assertNull(due.evaluate(LocalDate.of(2024, 1, 31), DisciplineRuleJson.Calendar.MONTHLY).reasonCode());
    }
}
