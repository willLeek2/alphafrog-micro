package world.willfrog.alphafrogmicro.domestic.fetch.tiingo;

import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.calendar.TradeCalendar;
import world.willfrog.alphafrogmicro.market.persistence.tiingo.MarketDateMillis;

import java.time.DayOfWeek;
import java.time.LocalDate;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Set;

/**
 * 用 SPY 交易日生成 NYSE 与 NASDAQ 同一份日历。
 * 有 SPY 行情的日期 is_open=1，区间内其余日期（周末与感恩节、圣诞节、独立日等）is_open=0。
 * {@code pre_trade_date_timestamp} 为上一开放日的美东零点毫秒。
 */
public final class TiingoCalendarFactory {

    static final int START_COVER_DAYS = 4;
    static final int MAX_OPEN_GAP_DAYS = 8;
    static final int MAX_TAIL_WEEKDAYS = 2;

    private TiingoCalendarFactory() {
    }

    public static List<TradeCalendar> fromSpyOpenDates(Set<LocalDate> spyOpenDates,
                                                       LocalDate rangeStart,
                                                       LocalDate rangeEnd) {
        return fromSpyOpenDates(spyOpenDates, rangeStart, rangeEnd, null);
    }

    public static List<TradeCalendar> fromSpyOpenDates(Set<LocalDate> spyOpenDates,
                                                       LocalDate rangeStart,
                                                       LocalDate rangeEnd,
                                                       Long previousOpenTs) {
        List<TradeCalendar> rows = new ArrayList<>();
        if (spyOpenDates == null || rangeStart == null || rangeEnd == null || rangeStart.isAfter(rangeEnd)) {
            return rows;
        }
        Long previous = previousOpenTs;
        for (LocalDate date = rangeStart; !date.isAfter(rangeEnd); date = date.plusDays(1)) {
            boolean open = spyOpenDates.contains(date);
            long ts = MarketDateMillis.toNewYorkEpochMilli(date);
            rows.add(row("NYSE", ts, open ? 1 : 0, previous));
            rows.add(row("NASDAQ", ts, open ? 1 : 0, previous));
            if (open) {
                previous = ts;
            }
        }
        return rows;
    }

    /**
     * 段首、段中、段末都覆盖到，才能把缺失日期写成休市并推进游标。
     * 最早开市日不晚于段首后 4 个自然日（周末或周一假期后的首个开市日）；
     * 相邻开市日间隔不超过 8 个自然日（允许 9·11 那种 7 天休市，拒绝整周 5 个交易日缺失）；
     * 最大开市日之后到段末之间的工作日不超过 2 天。
     */
    public static boolean coversThrough(Set<LocalDate> spyOpenDates, LocalDate segmentStart, LocalDate segmentEnd) {
        List<LocalDate> opens = opensInRange(spyOpenDates, segmentStart, segmentEnd);
        if (opens.isEmpty() || segmentStart == null || segmentEnd == null) {
            return false;
        }
        LocalDate first = opens.get(0);
        LocalDate last = opens.get(opens.size() - 1);
        if (first.isAfter(segmentStart.plusDays(START_COVER_DAYS))) {
            return false;
        }
        if (weekdaysAfter(last, segmentEnd) > MAX_TAIL_WEEKDAYS) {
            return false;
        }
        for (int i = 1; i < opens.size(); i++) {
            if (ChronoUnit.DAYS.between(opens.get(i - 1), opens.get(i)) > MAX_OPEN_GAP_DAYS) {
                return false;
            }
        }
        return true;
    }

    public static LocalDate maxOpenOnOrBefore(Set<LocalDate> spyOpenDates, LocalDate limit) {
        if (spyOpenDates == null || limit == null) {
            return null;
        }
        LocalDate max = null;
        for (LocalDate date : spyOpenDates) {
            if (date == null || date.isAfter(limit)) {
                continue;
            }
            if (max == null || date.isAfter(max)) {
                max = date;
            }
        }
        return max;
    }

    /**
     * 段末是纽约今天且响应里还没有今天的开市日时，覆盖判定只做到昨天，避免把尚未发布的今天写成休市。
     */
    public static LocalDate coverageEnd(LocalDate segmentEnd, LocalDate nyToday, Set<LocalDate> spyOpenDates) {
        if (segmentEnd == null) {
            return null;
        }
        if (nyToday != null
                && segmentEnd.equals(nyToday)
                && (spyOpenDates == null || !spyOpenDates.contains(nyToday))) {
            return nyToday.minusDays(1);
        }
        return segmentEnd;
    }

    static int weekdaysAfter(LocalDate fromExclusive, LocalDate toInclusive) {
        if (fromExclusive == null || toInclusive == null || !fromExclusive.isBefore(toInclusive)) {
            return 0;
        }
        int count = 0;
        for (LocalDate date = fromExclusive.plusDays(1); !date.isAfter(toInclusive); date = date.plusDays(1)) {
            DayOfWeek week = date.getDayOfWeek();
            if (week != DayOfWeek.SATURDAY && week != DayOfWeek.SUNDAY) {
                count++;
            }
        }
        return count;
    }

    private static List<LocalDate> opensInRange(Set<LocalDate> spyOpenDates, LocalDate start, LocalDate end) {
        if (spyOpenDates == null || start == null || end == null) {
            return List.of();
        }
        List<LocalDate> opens = new ArrayList<>();
        for (LocalDate date : spyOpenDates) {
            if (date == null || date.isBefore(start) || date.isAfter(end)) {
                continue;
            }
            opens.add(date);
        }
        opens.sort(Comparator.naturalOrder());
        return opens;
    }

    private static TradeCalendar row(String exchange, long calTs, int isOpen, Long previousOpenTs) {
        TradeCalendar calendar = new TradeCalendar();
        calendar.setExchange(exchange);
        calendar.setCalDateTimestamp(calTs);
        calendar.setIsOpen(isOpen);
        calendar.setPreTradeDateTimestamp(previousOpenTs);
        return calendar;
    }
}
