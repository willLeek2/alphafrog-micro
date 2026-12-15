package world.willfrog.alphafrogmicro.domestic.fetch.tiingo;

import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.calendar.TradeCalendar;
import world.willfrog.alphafrogmicro.market.persistence.tiingo.MarketDateMillis;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * 用 SPY 交易日生成 NYSE 与 NASDAQ 同一份日历。
 * 有 SPY 行情的日期 is_open=1，区间内其余日期（周末与感恩节、圣诞节、独立日等）is_open=0。
 * {@code pre_trade_date_timestamp} 为上一开放日的美东零点毫秒。
 */
public final class TiingoCalendarFactory {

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
     * 响应里最大开市日不早于段末前 7 个自然日，才认为这段日历已经覆盖到段末，
     * 才能把段内缺失日期写成休市并推进游标。
     */
    public static boolean coversThrough(Set<LocalDate> spyOpenDates, LocalDate segmentStart, LocalDate segmentEnd) {
        if (spyOpenDates == null || spyOpenDates.isEmpty() || segmentStart == null || segmentEnd == null) {
            return false;
        }
        LocalDate maxInRange = null;
        for (LocalDate date : spyOpenDates) {
            if (date == null || date.isBefore(segmentStart) || date.isAfter(segmentEnd)) {
                continue;
            }
            if (maxInRange == null || date.isAfter(maxInRange)) {
                maxInRange = date;
            }
        }
        return maxInRange != null && !maxInRange.isBefore(segmentEnd.minusDays(7));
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
