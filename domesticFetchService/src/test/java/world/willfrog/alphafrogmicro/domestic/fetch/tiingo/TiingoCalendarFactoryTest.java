package world.willfrog.alphafrogmicro.domestic.fetch.tiingo;

import org.junit.jupiter.api.Test;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.calendar.TradeCalendar;
import world.willfrog.alphafrogmicro.market.persistence.tiingo.MarketDateMillis;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TiingoCalendarFactoryTest {

    private static final LocalDate SEGMENT_START = LocalDate.of(2010, 1, 1);
    private static final LocalDate SEGMENT_END = LocalDate.of(2014, 12, 31);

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
    void coversThroughRejectsEmptySingleLateBarMissingTailAndMidGap() {
        assertFalse(TiingoCalendarFactory.coversThrough(Set.of(), SEGMENT_START, SEGMENT_END));
        assertFalse(TiingoCalendarFactory.coversThrough(
                Set.of(LocalDate.of(2024, 7, 3)), SEGMENT_START, SEGMENT_END));
        assertFalse(TiingoCalendarFactory.coversThrough(
                Set.of(LocalDate.of(2014, 6, 1)), SEGMENT_START, SEGMENT_END));
        assertFalse(TiingoCalendarFactory.coversThrough(
                Set.of(LocalDate.of(2014, 12, 26)), SEGMENT_START, SEGMENT_END));

        Set<LocalDate> missingLastThree = new HashSet<>(TiingoTestSupport.nyseOpenDates(SEGMENT_START, SEGMENT_END));
        missingLastThree.remove(LocalDate.of(2014, 12, 29));
        missingLastThree.remove(LocalDate.of(2014, 12, 30));
        missingLastThree.remove(LocalDate.of(2014, 12, 31));
        assertFalse(TiingoCalendarFactory.coversThrough(missingLastThree, SEGMENT_START, SEGMENT_END));

        Set<LocalDate> jumpToEnd = new HashSet<>(TiingoTestSupport.nyseOpenDates(
                SEGMENT_START, LocalDate.of(2012, 12, 31)));
        jumpToEnd.add(LocalDate.of(2014, 12, 31));
        assertFalse(TiingoCalendarFactory.coversThrough(jumpToEnd, SEGMENT_START, SEGMENT_END));
    }

    @Test
    void coversThroughRejectsMissingFiveTradingDaysInJuly2014() {
        Set<LocalDate> missingFiveDayWeek = new HashSet<>(TiingoTestSupport.nyseOpenDates(SEGMENT_START, SEGMENT_END));
        missingFiveDayWeek.remove(LocalDate.of(2014, 7, 14));
        missingFiveDayWeek.remove(LocalDate.of(2014, 7, 15));
        missingFiveDayWeek.remove(LocalDate.of(2014, 7, 16));
        missingFiveDayWeek.remove(LocalDate.of(2014, 7, 17));
        missingFiveDayWeek.remove(LocalDate.of(2014, 7, 18));
        assertFalse(TiingoCalendarFactory.coversThrough(missingFiveDayWeek, SEGMENT_START, SEGMENT_END));
    }

    @Test
    void coversThroughRejectsFiveMissingWeekdaysSpanningWeekendWithEightCalendarDays() {
        Set<LocalDate> missingAcrossWeekend = new HashSet<>(TiingoTestSupport.nyseOpenDates(SEGMENT_START, SEGMENT_END));
        missingAcrossWeekend.remove(LocalDate.of(2014, 7, 9));
        missingAcrossWeekend.remove(LocalDate.of(2014, 7, 10));
        missingAcrossWeekend.remove(LocalDate.of(2014, 7, 11));
        missingAcrossWeekend.remove(LocalDate.of(2014, 7, 14));
        missingAcrossWeekend.remove(LocalDate.of(2014, 7, 15));
        assertFalse(TiingoCalendarFactory.coversThrough(missingAcrossWeekend, SEGMENT_START, SEGMENT_END));
    }

    @Test
    void coversThroughRejectsMondayStartMissingFirstTradingWeek() {
        LocalDate mondayStart = LocalDate.of(2014, 7, 7);
        LocalDate afterFirstWeek = LocalDate.of(2014, 7, 18);
        Set<LocalDate> missingFirstWeek = new HashSet<>(TiingoTestSupport.nyseOpenDates(mondayStart, afterFirstWeek));
        missingFirstWeek.remove(LocalDate.of(2014, 7, 7));
        missingFirstWeek.remove(LocalDate.of(2014, 7, 8));
        missingFirstWeek.remove(LocalDate.of(2014, 7, 9));
        missingFirstWeek.remove(LocalDate.of(2014, 7, 10));
        missingFirstWeek.remove(LocalDate.of(2014, 7, 11));
        assertFalse(TiingoCalendarFactory.coversThrough(missingFirstWeek, mondayStart, afterFirstWeek));
    }

    @Test
    void coversThroughAcceptsSevenCalendarDayGapLikeSeptember2001() {
        Set<LocalDate> opens = Set.of(LocalDate.of(2001, 9, 10), LocalDate.of(2001, 9, 17));
        assertTrue(TiingoCalendarFactory.coversThrough(
                opens, LocalDate.of(2001, 9, 10), LocalDate.of(2001, 9, 17)));
    }

    @Test
    void coversThroughAcceptsRealisticFiveYearNyseOpensAndKnownHolidaysStayClosed() {
        List<LocalDate> opens = TiingoTestSupport.nyseOpenDates(SEGMENT_START, SEGMENT_END);
        Set<LocalDate> openSet = new HashSet<>(opens);
        assertTrue(TiingoCalendarFactory.coversThrough(openSet, SEGMENT_START, SEGMENT_END));
        assertEquals(LocalDate.of(2010, 1, 4), opens.get(0));
        assertEquals(LocalDate.of(2014, 12, 31), opens.get(opens.size() - 1));
        assertFalse(openSet.contains(LocalDate.of(2014, 7, 4)));
        assertFalse(openSet.contains(LocalDate.of(2014, 12, 25)));
        assertFalse(openSet.contains(LocalDate.of(2014, 11, 27)));

        List<TradeCalendar> rows = TiingoCalendarFactory.fromSpyOpenDates(openSet, SEGMENT_START, SEGMENT_END);
        long nyseOpen = rows.stream()
                .filter(row -> "NYSE".equals(row.getExchange()) && row.getIsOpen() == 1)
                .count();
        assertEquals(opens.size(), nyseOpen);
        assertEquals(0, isOpenOn(rows, "NYSE", LocalDate.of(2014, 7, 4)));
        assertEquals(0, isOpenOn(rows, "NYSE", LocalDate.of(2014, 12, 25)));
        assertEquals(0, isOpenOn(rows, "NYSE", LocalDate.of(2014, 11, 27)));
        assertEquals(1, isOpenOn(rows, "NYSE", LocalDate.of(2014, 12, 31)));
    }

    @Test
    void coverageEndTrimsUnpublishedTodayAndLeavesPublishedToday() {
        LocalDate today = LocalDate.of(2024, 7, 3);
        Set<LocalDate> throughYesterday = Set.of(LocalDate.of(2024, 7, 2));
        assertEquals(LocalDate.of(2024, 7, 2),
                TiingoCalendarFactory.coverageEnd(today, today, throughYesterday));
        assertEquals(today, TiingoCalendarFactory.coverageEnd(today, today, Set.of(today)));
        assertEquals(SEGMENT_END, TiingoCalendarFactory.coverageEnd(SEGMENT_END, today, Set.of()));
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

    @Test
    void maxOpenOnOrBeforeIgnoresDatesAfterLimit() {
        assertEquals(LocalDate.of(2014, 12, 26), TiingoCalendarFactory.maxOpenOnOrBefore(
                Set.of(LocalDate.of(2014, 12, 26), LocalDate.of(2014, 12, 31)),
                LocalDate.of(2014, 12, 26)));
        assertNull(TiingoCalendarFactory.maxOpenOnOrBefore(Set.of(LocalDate.of(2015, 1, 2)), SEGMENT_END));
    }

    private static int isOpenOn(List<TradeCalendar> rows, String exchange, LocalDate date) {
        long ts = MarketDateMillis.toNewYorkEpochMilli(date);
        return rows.stream()
                .filter(row -> exchange.equals(row.getExchange()) && row.getCalDateTimestamp() == ts)
                .findFirst()
                .orElseThrow()
                .getIsOpen();
    }
}
