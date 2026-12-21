package world.willfrog.alphafrogmicro.portfolioservice.ledger;

import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;

/**
 * 境内标的按北京时间判断“今天”，美股和美股基金按美东时间判断。
 * 不把美东日期折算成北京时间。
 */
public final class MarketCalendarPolicy {
    public static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");
    public static final ZoneId NEW_YORK = ZoneId.of("America/New_York");

    private MarketCalendarPolicy() {
    }

    public static ZoneId zoneOf(String symbolType) {
        if ("us_stock".equals(symbolType) || "us_fund".equals(symbolType)) {
            return NEW_YORK;
        }
        return SHANGHAI;
    }

    public static boolean isAfterMarketToday(String symbolType, LocalDate tradeDate, Clock clock) {
        LocalDate today = LocalDate.now(clock.withZone(zoneOf(symbolType)));
        return tradeDate.isAfter(today);
    }
}
