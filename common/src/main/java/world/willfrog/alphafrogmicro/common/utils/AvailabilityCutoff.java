package world.willfrog.alphafrogmicro.common.utils;

import java.time.DateTimeException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.time.temporal.ChronoUnit;
import java.util.function.Consumer;

/**
 * 资产查询的「当时可见」截止时点：解析决策时点与额外截止，并判断一行是否应返回。
 *
 * 两个参数都为空时不过滤；都有值时取更早的那个。可用时刻为空的行不过滤。
 * 可用时刻晚于截止时点的行不返回。相等则返回。
 */
public final class AvailabilityCutoff {

    public static final String FORMAT_REJECTED = "决策时点格式无法识别";
    public static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    private static final DateTimeFormatter OFFSET_SECONDS =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssXXX");
    private static final long COMPACT_DATE_MAX = 99_999_999L;

    private AvailabilityCutoff() {
    }

    public static OffsetDateTime resolve(String decisionTime, String availableBefore) {
        OffsetDateTime decision = parseOptional(decisionTime);
        OffsetDateTime extra = parseOptional(availableBefore);
        if (decision == null) {
            return extra;
        }
        if (extra == null || decision.isBefore(extra)) {
            return decision;
        }
        return extra;
    }

    public static boolean visible(OffsetDateTime cutoff, OffsetDateTime availableAt) {
        if (cutoff == null || availableAt == null) {
            return true;
        }
        return !availableAt.isAfter(cutoff);
    }

    public static OffsetDateTime fromShanghai(LocalDateTime writtenAt) {
        if (writtenAt == null) {
            return null;
        }
        return writtenAt.atZone(SHANGHAI).toOffsetDateTime();
    }

    public static OffsetDateTime fromInstant(Instant writtenAt) {
        if (writtenAt == null) {
            return null;
        }
        return writtenAt.atZone(SHANGHAI).toOffsetDateTime();
    }

    /**
     * 中国场外基金净值的可见时刻：公告日东八区次日 00:00。
     * 库里的公告日既可能是毫秒时间戳，也可能是 yyyyMMdd 整数。
     */
    public static OffsetDateTime fromFundAnnDate(Long annDate) {
        LocalDate date = toLocalDate(annDate);
        if (date == null) {
            return null;
        }
        return date.plusDays(1).atStartOfDay(SHANGHAI).toOffsetDateTime();
    }

    public static String formatShanghai(LocalDateTime writtenAt) {
        if (writtenAt == null) {
            return "";
        }
        return writtenAt.atZone(SHANGHAI).toOffsetDateTime()
                .truncatedTo(ChronoUnit.SECONDS)
                .format(OFFSET_SECONDS);
    }

    public static String formatInstant(Instant writtenAt) {
        if (writtenAt == null) {
            return "";
        }
        return writtenAt.atZone(SHANGHAI).toOffsetDateTime()
                .truncatedTo(ChronoUnit.SECONDS)
                .format(OFFSET_SECONDS);
    }

    public static void setWrittenAtIfPresent(Consumer<String> setter, LocalDateTime writtenAt) {
        String formatted = formatShanghai(writtenAt);
        if (!formatted.isEmpty()) {
            setter.accept(formatted);
        }
    }

    public static Long positiveDedicated(Long earliest) {
        if (earliest == null || earliest <= 0) {
            return null;
        }
        return earliest;
    }

    private static OffsetDateTime parseOptional(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String trimmed = raw.trim();
        try {
            return OffsetDateTime.parse(trimmed);
        } catch (DateTimeParseException ignored) {
            // 继续尝试带 Z 的瞬间写法
        }
        try {
            return Instant.parse(trimmed).atOffset(ZoneOffset.UTC);
        } catch (DateTimeException e) {
            throw new IllegalArgumentException(FORMAT_REJECTED);
        }
    }

    private static LocalDate toLocalDate(Long value) {
        if (value == null) {
            return null;
        }
        if (value > COMPACT_DATE_MAX) {
            return Instant.ofEpochMilli(value).atZone(SHANGHAI).toLocalDate();
        }
        String compact = String.format("%08d", value);
        try {
            return LocalDate.parse(compact, DateTimeFormatter.BASIC_ISO_DATE);
        } catch (DateTimeParseException e) {
            return null;
        }
    }
}
