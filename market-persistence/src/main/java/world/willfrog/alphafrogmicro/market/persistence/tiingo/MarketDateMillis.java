package world.willfrog.alphafrogmicro.market.persistence.tiingo;

import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZonedDateTime;

/**
 * 库内 {@code date} 与 Dubbo {@code int64} 毫秒之间的换算。
 * 美股、美国基金、NYSE/NASDAQ 使用 {@code America/New_York} 当日 00:00；
 * 外汇与加密货币使用 {@code UTC} 当日 00:00。
 * 不使用 {@code java.sql.Date#getTime()}，避免容器 {@code TZ=Asia/Shanghai} 漂到上海零点。
 */
public final class MarketDateMillis {

    public static final ZoneId NEW_YORK = ZoneId.of("America/New_York");
    public static final ZoneId UTC = ZoneId.of("UTC");

    private MarketDateMillis() {
    }

    public static long toEpochMilli(LocalDate date, ZoneId zone) {
        if (date == null || zone == null) {
            throw new IllegalArgumentException("date 与 zone 不能为空");
        }
        return date.atStartOfDay(zone).toInstant().toEpochMilli();
    }

    public static LocalDate toLocalDate(long epochMilli, ZoneId zone) {
        if (zone == null) {
            throw new IllegalArgumentException("zone 不能为空");
        }
        return Instant.ofEpochMilli(epochMilli).atZone(zone).toLocalDate();
    }

    public static long toNewYorkEpochMilli(LocalDate date) {
        return toEpochMilli(date, NEW_YORK);
    }

    public static LocalDate toNewYorkLocalDate(long epochMilli) {
        return toLocalDate(epochMilli, NEW_YORK);
    }

    public static long toUtcEpochMilli(LocalDate date) {
        return toEpochMilli(date, UTC);
    }

    public static LocalDate toUtcLocalDate(long epochMilli) {
        return toLocalDate(epochMilli, UTC);
    }

    public static LocalDate parseIsoDate(String isoDate) {
        if (isoDate == null || isoDate.isBlank()) {
            return null;
        }
        String datePart = isoDate.trim();
        int tIndex = datePart.indexOf('T');
        if (tIndex > 0) {
            datePart = datePart.substring(0, tIndex);
        }
        return LocalDate.parse(datePart);
    }

    public static ZonedDateTime newYorkNow() {
        return ZonedDateTime.now(NEW_YORK);
    }
}
