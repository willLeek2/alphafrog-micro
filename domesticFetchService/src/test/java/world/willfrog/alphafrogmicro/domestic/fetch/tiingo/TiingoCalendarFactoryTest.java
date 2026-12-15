package world.willfrog.alphafrogmicro.domestic.fetch.tiingo;

import org.junit.jupiter.api.Test;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.calendar.TradeCalendar;
import world.willfrog.alphafrogmicro.market.persistence.tiingo.MarketDateMillis;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TiingoCalendarFactoryTest {

    @Test
    void holidaysAndWeekendsAreClosedAndTimestampsStayOnNewYorkMidnight() {
        Set<LocalDate> spyOpen = Set.of(
                LocalDate.of(2024, 7, 3),
                LocalDate.of(2024, 7, 5),
                LocalDate.of(2024, 11, 27),
                LocalDate.of(2024, 11, 29)
        );
        List<TradeCalendar> rows = TiingoCalendarFactory.fromSpyOpenDates(
                spyOpen, LocalDate.of(2024, 7, 3), LocalDate.of(2024, 7, 6));

        TradeCalendar july4Nyse = rows.stream()
                .filter(r -> "NYSE".equals(r.getExchange())
                        && r.getCalDateTimestamp() == MarketDateMillis.toNewYorkEpochMilli(LocalDate.of(2024, 7, 4)))
                .findFirst()
                .orElseThrow();
        assertEquals(0, july4Nyse.getIsOpen());
        TradeCalendar july5Nasdaq = rows.stream()
                .filter(r -> "NASDAQ".equals(r.getExchange())
                        && r.getCalDateTimestamp() == MarketDateMillis.toNewYorkEpochMilli(LocalDate.of(2024, 7, 5)))
                .findFirst()
                .orElseThrow();
        assertEquals(1, july5Nasdaq.getIsOpen());
        assertEquals(MarketDateMillis.toNewYorkEpochMilli(LocalDate.of(2024, 7, 3)),
                july5Nasdaq.getPreTradeDateTimestamp());

        long shanghai = LocalDate.of(2024, 7, 4).atStartOfDay(ZoneId.of("Asia/Shanghai"))
                .toInstant().toEpochMilli();
        assertNotEquals(shanghai, july4Nyse.getCalDateTimestamp());
        assertEquals(2, rows.stream().filter(r ->
                r.getCalDateTimestamp().equals(july4Nyse.getCalDateTimestamp())).count());
    }

    @Test
    void coversThroughRejectsEmptyAndOutOfRangeBars() {
        assertFalse(TiingoCalendarFactory.coversThrough(Set.of(), LocalDate.of(2010, 1, 1), LocalDate.of(2014, 12, 31)));
        assertFalse(TiingoCalendarFactory.coversThrough(
                Set.of(LocalDate.of(2024, 7, 3)), LocalDate.of(2010, 1, 1), LocalDate.of(2014, 12, 31)));
        assertFalse(TiingoCalendarFactory.coversThrough(
                Set.of(LocalDate.of(2014, 6, 1)), LocalDate.of(2010, 1, 1), LocalDate.of(2014, 12, 31)));
        assertTrue(TiingoCalendarFactory.coversThrough(
                Set.of(LocalDate.of(2014, 12, 26)), LocalDate.of(2010, 1, 1), LocalDate.of(2014, 12, 31)));
    }

    @Test
    void previousOpenTsCarriesIntoTheNextSegment() {
        long prev = MarketDateMillis.toNewYorkEpochMilli(LocalDate.of(2014, 12, 31));
        List<TradeCalendar> rows = TiingoCalendarFactory.fromSpyOpenDates(
                Set.of(LocalDate.of(2015, 1, 2)),
                LocalDate.of(2015, 1, 1),
                LocalDate.of(2015, 1, 2),
                prev);
        TradeCalendar jan2 = rows.stream()
                .filter(r -> "NYSE".equals(r.getExchange())
                        && r.getCalDateTimestamp() == MarketDateMillis.toNewYorkEpochMilli(LocalDate.of(2015, 1, 2)))
                .findFirst()
                .orElseThrow();
        assertEquals(prev, jan2.getPreTradeDateTimestamp());
    }
}
