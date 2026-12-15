package world.willfrog.alphafrogmicro.domestic.fetch.tiingo;

import world.willfrog.alphafrogmicro.market.persistence.tiingo.MarketDateMillis;

import java.time.Clock;
import java.time.Instant;
import java.time.ZonedDateTime;

/**
 * 窗口硬停：当前窗口在下一窗口开始前 10 分钟结束。
 * 20:15 美东窗口不得运行到 01:15 美东。
 */
public final class TiingoWindowDeadlines {

    private TiingoWindowDeadlines() {
    }

    public static Instant hardStop(Clock clock, TiingoWindow window) {
        ZonedDateTime now = clock.instant().atZone(MarketDateMillis.NEW_YORK);
        ZonedDateTime nextWindow = nextWindowStart(now, window);
        return nextWindow.minusMinutes(10).toInstant();
    }

    static ZonedDateTime nextWindowStart(ZonedDateTime now, TiingoWindow window) {
        if (window == TiingoWindow.WINDOW1) {
            ZonedDateTime next = now.withHour(1).withMinute(15).withSecond(0).withNano(0);
            if (!now.isBefore(next)) {
                next = next.plusDays(1);
            }
            return next;
        }
        ZonedDateTime next = now.withHour(20).withMinute(15).withSecond(0).withNano(0);
        if (!now.isBefore(next)) {
            next = next.plusDays(1);
        }
        return next;
    }
}
