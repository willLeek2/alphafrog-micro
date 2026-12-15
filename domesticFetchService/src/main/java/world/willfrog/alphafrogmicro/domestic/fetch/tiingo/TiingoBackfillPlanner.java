package world.willfrog.alphafrogmicro.domestic.fetch.tiingo;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

/**
 * 历史回补分段：每段最多 5 年；已完成分段的结束日写入游标后，次日从下一天继续。
 */
public final class TiingoBackfillPlanner {

    public static final int MAX_SEGMENT_YEARS = 5;
    public static final LocalDate DEFAULT_HISTORY_START = LocalDate.of(2010, 1, 1);

    private TiingoBackfillPlanner() {
    }

    public record DateSegment(LocalDate start, LocalDate end) {
    }

    public static LocalDate effectiveHistoryStart(LocalDate zipStart, LocalDate overrideStart) {
        LocalDate start = DEFAULT_HISTORY_START;
        if (zipStart != null && zipStart.isAfter(start)) {
            start = zipStart;
        }
        if (overrideStart != null) {
            start = overrideStart;
        }
        return start;
    }

    public static List<DateSegment> remainingSegments(LocalDate historyStart,
                                                      LocalDate endInclusive,
                                                      LocalDate lastCompletedEnd) {
        if (historyStart == null || endInclusive == null || historyStart.isAfter(endInclusive)) {
            return List.of();
        }
        LocalDate next = historyStart;
        if (lastCompletedEnd != null) {
            next = lastCompletedEnd.plusDays(1);
        }
        if (next.isAfter(endInclusive)) {
            return List.of();
        }
        List<DateSegment> segments = new ArrayList<>();
        while (!next.isAfter(endInclusive)) {
            LocalDate segmentEnd = next.plusYears(MAX_SEGMENT_YEARS).minusDays(1);
            if (segmentEnd.isAfter(endInclusive)) {
                segmentEnd = endInclusive;
            }
            segments.add(new DateSegment(next, segmentEnd));
            next = segmentEnd.plusDays(1);
        }
        return segments;
    }
}
