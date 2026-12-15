package world.willfrog.alphafrogmicro.domestic.fetch.tiingo;

import org.junit.jupiter.api.Test;
import org.springframework.scheduling.annotation.Scheduled;

import java.time.Clock;
import java.time.Instant;
import java.time.ZonedDateTime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class TiingoScheduleAndDeadlineTest {

    @Test
    void windowCronsUseAmericaNewYork() throws Exception {
        Scheduled window1 = TiingoUsMarketFetchJob.class
                .getMethod("scheduledWindow1")
                .getAnnotation(Scheduled.class);
        Scheduled window2 = TiingoUsMarketFetchJob.class
                .getMethod("scheduledWindow2")
                .getAnnotation(Scheduled.class);
        assertEquals("0 15 20 * * *", window1.cron());
        assertEquals("America/New_York", window1.zone());
        assertEquals("0 15 1 * * *", window2.cron());
        assertEquals("America/New_York", window2.zone());
    }

    @Test
    void window1HardStopIsTenMinutesBefore0130EtWindow() {
        Clock clock = Clock.fixed(Instant.parse("2024-07-03T20:15:00-04:00"), TiingoTestSupport.NY);
        Instant hardStop = TiingoWindowDeadlines.hardStop(clock, TiingoWindow.WINDOW1);
        ZonedDateTime ny = hardStop.atZone(TiingoTestSupport.NY);
        assertEquals(1, ny.getHour());
        assertEquals(5, ny.getMinute());
        assertTrue(ny.getDayOfMonth() == 4);
    }
}
