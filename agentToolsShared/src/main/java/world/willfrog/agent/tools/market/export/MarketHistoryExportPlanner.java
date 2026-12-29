package world.willfrog.agent.tools.market.export;

import java.time.LocalDate;
import java.time.YearMonth;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;

final class MarketHistoryExportPlanner {

    static final long ESTIMATE_BUDGET_BYTES = 28L * 1024 * 1024;
    static final long UPLOAD_SOFT_LIMIT_BYTES = 30L * 1024 * 1024;
    static final long HARD_LIMIT_BYTES = 32L * 1024 * 1024;
    private static final DateTimeFormatter YMD = DateTimeFormatter.BASIC_ISO_DATE;

    private MarketHistoryExportPlanner() {
    }

    static LocalDate parseYmd(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String compact = raw.trim().replace("-", "");
        if (compact.length() != 8) {
            return null;
        }
        try {
            return LocalDate.parse(compact, YMD);
        } catch (DateTimeParseException ignored) {
            return null;
        }
    }

    static String formatYmd(LocalDate date) {
        return date.format(YMD);
    }

    static final String DIVIDEND_PENDING_KEY = "stock_dividend_pending";

    static boolean isPendingDividend(MarketHistoryExportShard shard) {
        return shard != null && shard.kind() == MarketHistoryExportKind.stock_dividend
                && shard.shardKey() != null && shard.shardKey().startsWith(DIVIDEND_PENDING_KEY);
    }

    static List<MarketHistoryExportShard> yearShards(MarketHistoryExportKind kind, LocalDate start, LocalDate end) {
        if (!kind.splitByYear()) {
            return List.of(new MarketHistoryExportShard(kind, formatYmd(start), formatYmd(end), null, kind.name()));
        }
        List<MarketHistoryExportShard> shards = new ArrayList<>();
        int year = start.getYear();
        while (year <= end.getYear()) {
            LocalDate yearStart = LocalDate.of(year, 1, 1);
            LocalDate yearEnd = LocalDate.of(year, 12, 31);
            LocalDate from = start.isAfter(yearStart) ? start : yearStart;
            LocalDate to = end.isBefore(yearEnd) ? end : yearEnd;
            shards.add(new MarketHistoryExportShard(kind, formatYmd(from), formatYmd(to), null,
                    kind.name() + "_" + year));
            year++;
        }
        if (kind == MarketHistoryExportKind.stock_dividend) {
            shards.add(new MarketHistoryExportShard(kind, formatYmd(start), formatYmd(end), null,
                    DIVIDEND_PENDING_KEY));
        }
        return shards;
    }

    static List<MarketHistoryExportShard> splitByExchange(MarketHistoryExportShard shard) {
        if (shard.exchange() != null || !shard.kind().hasCodeColumn()) {
            return List.of();
        }
        return List.of(
                shard.withExchange(MarketHistoryExportShard.EXCHANGE_SSE),
                shard.withExchange(MarketHistoryExportShard.EXCHANGE_SZSE));
    }

    static List<MarketHistoryExportShard> splitByQuarter(MarketHistoryExportShard shard) {
        LocalDate start = parseYmd(shard.startYmd());
        LocalDate end = parseYmd(shard.endYmd());
        if (start == null || end == null || start.getYear() != end.getYear()) {
            return List.of();
        }
        if (start.getMonthValue() > 1 || end.getMonthValue() < 12) {
            if (end.getMonthValue() - start.getMonthValue() < 3) {
                return List.of();
            }
        }
        List<MarketHistoryExportShard> shards = new ArrayList<>();
        for (int quarter = 1; quarter <= 4; quarter++) {
            LocalDate qStart = LocalDate.of(start.getYear(), (quarter - 1) * 3 + 1, 1);
            LocalDate qEnd = qStart.plusMonths(3).minusDays(1);
            LocalDate from = start.isAfter(qStart) ? start : qStart;
            LocalDate to = end.isBefore(qEnd) ? end : qEnd;
            if (!from.isAfter(to)) {
                shards.add(shard.withRange(formatYmd(from), formatYmd(to), "Q" + quarter));
            }
        }
        return shards.size() <= 1 ? List.of() : shards;
    }

    static List<MarketHistoryExportShard> splitByMonth(MarketHistoryExportShard shard) {
        LocalDate start = parseYmd(shard.startYmd());
        LocalDate end = parseYmd(shard.endYmd());
        if (start == null || end == null) {
            return List.of();
        }
        YearMonth fromMonth = YearMonth.from(start);
        YearMonth toMonth = YearMonth.from(end);
        if (fromMonth.equals(toMonth)) {
            return List.of();
        }
        List<MarketHistoryExportShard> shards = new ArrayList<>();
        YearMonth cursor = fromMonth;
        while (!cursor.isAfter(toMonth)) {
            LocalDate monthStart = cursor.atDay(1);
            LocalDate monthEnd = cursor.atEndOfMonth();
            LocalDate from = start.isAfter(monthStart) ? start : monthStart;
            LocalDate to = end.isBefore(monthEnd) ? end : monthEnd;
            shards.add(shard.withRange(formatYmd(from), formatYmd(to),
                    cursor.getYear() + String.format("%02d", cursor.getMonthValue())));
            cursor = cursor.plusMonths(1);
        }
        return shards.size() <= 1 ? List.of() : shards;
    }

    static List<MarketHistoryExportShard> nextSplit(MarketHistoryExportShard shard) {
        List<MarketHistoryExportShard> byExchange = splitByExchange(shard);
        if (!byExchange.isEmpty()) {
            return byExchange;
        }
        if (isPendingDividend(shard)) {
            return List.of();
        }
        List<MarketHistoryExportShard> byQuarter = splitByQuarter(shard);
        if (!byQuarter.isEmpty()) {
            return byQuarter;
        }
        return splitByMonth(shard);
    }
}
