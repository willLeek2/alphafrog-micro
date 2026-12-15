package world.willfrog.alphafrogmicro.domestic.fetch.tiingo;

import java.time.Duration;

@FunctionalInterface
public interface TiingoSleeper {

    TiingoSleeper THREAD = duration -> {
        long millis = Math.max(0L, duration.toMillis());
        if (millis > 0L) {
            Thread.sleep(millis);
        }
    };

    void sleep(Duration duration) throws InterruptedException;
}
