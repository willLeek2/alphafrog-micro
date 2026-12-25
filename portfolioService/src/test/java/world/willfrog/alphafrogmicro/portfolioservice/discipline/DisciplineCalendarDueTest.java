package world.willfrog.alphafrogmicro.portfolioservice.discipline;

import org.junit.jupiter.api.Test;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DisciplineCalendarDueTest {

    private static final Set<LocalDate> HOLIDAYS = Set.of(
            LocalDate.of(2024, 1, 1)
    );

    private final DisciplineCalendarDue due = new DisciplineCalendarDue(date ->
            date.getDayOfWeek() != DayOfWeek.SATURDAY
                    && date.getDayOfWeek() != DayOfWeek.SUNDAY
                    && !HOLIDAYS.contains(date));

    @Test
    void monthlyLastTradingDayIsDueEvenIntradayAndMidMonthIsNot() {
        assertFalse(due.isDue(LocalDate.of(2024, 1, 15), DisciplineRuleJson.Calendar.MONTHLY));
        assertTrue(due.isDue(LocalDate.of(2024, 1, 31), DisciplineRuleJson.Calendar.MONTHLY));
        assertFalse(due.isDue(LocalDate.of(2024, 1, 30), DisciplineRuleJson.Calendar.MONTHLY));
    }

    @Test
    void weeklyDueOnFirstTradingDayOfIsoWeek() {
        assertTrue(due.isDue(LocalDate.of(2024, 1, 15), DisciplineRuleJson.Calendar.WEEKLY));
        assertFalse(due.isDue(LocalDate.of(2024, 1, 16), DisciplineRuleJson.Calendar.WEEKLY));
        assertTrue(due.isDue(LocalDate.of(2024, 1, 2), DisciplineRuleJson.Calendar.WEEKLY));
        assertFalse(due.isDue(LocalDate.of(2024, 1, 3), DisciplineRuleJson.Calendar.WEEKLY));
    }

    @Test
    void quarterEndUsesLastTradingDayOfMarchJuneSeptemberDecember() {
        assertTrue(due.isDue(LocalDate.of(2024, 3, 29), DisciplineRuleJson.Calendar.QUARTER_END));
        assertFalse(due.isDue(LocalDate.of(2024, 3, 28), DisciplineRuleJson.Calendar.QUARTER_END));
        assertFalse(due.isDue(LocalDate.of(2024, 4, 30), DisciplineRuleJson.Calendar.QUARTER_END));
        assertTrue(due.isDue(LocalDate.of(2024, 6, 28), DisciplineRuleJson.Calendar.QUARTER_END));
    }

    @Test
    void probeExceptionPropagatesAndEmptyWindowIsNotDue() {
        DisciplineCalendarDue failing = new DisciplineCalendarDue(date -> {
            throw new IllegalStateException("calendar down");
        });
        assertThrows(IllegalStateException.class,
                () -> failing.isDue(LocalDate.of(2024, 1, 15), DisciplineRuleJson.Calendar.WEEKLY));

        DisciplineCalendarDue none = new DisciplineCalendarDue(date -> false);
        assertFalse(none.isDue(LocalDate.of(2024, 1, 31), DisciplineRuleJson.Calendar.MONTHLY));
    }
}
