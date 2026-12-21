package world.willfrog.alphafrogmicro.market.persistence.tiingo;

import org.junit.Test;

import java.time.LocalDate;
import java.time.ZoneOffset;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotEquals;

public class MarketDateMillisTest {

    @Test
    public void newYorkWinterAndSummerDoNotUseShanghaiMidnight() {
        LocalDate winterDate = LocalDate.of(2026, 3, 8);
        long winter = MarketDateMillis.toNewYorkEpochMilli(winterDate);
        assertEquals(winterDate, MarketDateMillis.toNewYorkLocalDate(winter));
        long utcMidnight = winterDate.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli();
        long shanghaiMidnight = winterDate.atStartOfDay(java.time.ZoneId.of("Asia/Shanghai"))
                .toInstant().toEpochMilli();
        assertEquals(utcMidnight + 5L * 3600_000, winter);
        assertNotEquals(shanghaiMidnight, winter);

        LocalDate summerDate = LocalDate.of(2026, 11, 1);
        long summer = MarketDateMillis.toNewYorkEpochMilli(summerDate);
        assertEquals(summerDate, MarketDateMillis.toNewYorkLocalDate(summer));
        long utcMidnightSummer = summerDate.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli();
        assertEquals(utcMidnightSummer + 4L * 3600_000, summer);
    }

    @Test
    public void utcDatesStayOnUtcMidnight() {
        LocalDate date = LocalDate.of(2026, 3, 8);
        long millis = MarketDateMillis.toUtcEpochMilli(date);
        assertEquals(date.atStartOfDay(MarketDateMillis.UTC).toInstant().toEpochMilli(), millis);
        assertEquals(date, MarketDateMillis.toUtcLocalDate(millis));
    }
}
