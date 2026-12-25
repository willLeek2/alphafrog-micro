package world.willfrog.alphafrogmicro.portfolioservice.discipline;

import org.junit.jupiter.api.Test;
import world.willfrog.alphafrogmicro.portfolioservice.ledger.MarketCalendarPolicy;

import java.time.Clock;
import java.time.LocalDate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DisciplineClockConfigTest {

    @Test
    void blankDateUsesSystemClock() {
        Clock clock = DisciplineClockConfig.create("  ", "stable");
        assertEquals(MarketCalendarPolicy.SHANGHAI, clock.getZone());
        long gap = Math.abs(clock.millis() - Clock.system(MarketCalendarPolicy.SHANGHAI).millis());
        assertTrue(gap < 1000);
    }

    @Test
    void productionLaneRejectsFixedDate() {
        IllegalStateException error = assertThrows(IllegalStateException.class,
                () -> DisciplineClockConfig.create("2009-01-01", "stable"));
        assertEquals("生产禁止配置 " + DisciplineClockConfig.FIXED_DATE_PROPERTY, error.getMessage());
        assertThrows(IllegalStateException.class, () -> DisciplineClockConfig.create("2009-01-01", ""));
        assertThrows(IllegalStateException.class, () -> DisciplineClockConfig.create("2009-01-01", null));
    }

    @Test
    void laneTagAllowsFixedDate() {
        Clock clock = DisciplineClockConfig.create("2009-01-01", "p02-followups");
        assertEquals(LocalDate.of(2009, 1, 1), LocalDate.now(clock));
    }
}
