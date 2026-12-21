package world.willfrog.alphafrogmicro.domestic.fetch.tiingo;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import world.willfrog.alphafrogmicro.domestic.fetch.FetchLimitGuard;
import world.willfrog.alphafrogmicro.domestic.fetch.FetchTaskContext;
import world.willfrog.alphafrogmicro.domestic.fetch.UpstreamRequestFailedException;
import world.willfrog.alphafrogmicro.market.persistence.tiingo.MarketDateMillis;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.ConcurrentHashMap;

/**
 * HTTP 429 指数退避。达到最大重试次数后把该 ticker 记下一次，当前批次继续处理其余标的。
 * deferred 只在本轮窗口内有效，下一轮 {@link #clearDeferred()} 后重新尝试。
 */
@Component
@Slf4j
public class TiingoRetryPolicy {

    public static final int MAX_RETRIES = 5;

    private final TiingoSleeper sleeper;
    private final Clock clock;
    private final Set<String> deferredKeys = ConcurrentHashMap.newKeySet();

    @Autowired
    public TiingoRetryPolicy() {
        this(TiingoSleeper.THREAD, Clock.system(MarketDateMillis.NEW_YORK));
    }

    public TiingoRetryPolicy(TiingoSleeper sleeper) {
        this(sleeper, Clock.system(MarketDateMillis.NEW_YORK));
    }

    public TiingoRetryPolicy(TiingoSleeper sleeper, Clock clock) {
        this.sleeper = sleeper == null ? TiingoSleeper.THREAD : sleeper;
        this.clock = clock == null ? Clock.system(MarketDateMillis.NEW_YORK) : clock;
    }

    public boolean isDeferred(String key) {
        return key != null && deferredKeys.contains(key);
    }

    public void markDeferred(String key) {
        if (key != null && !key.isBlank()) {
            deferredKeys.add(key);
        }
    }

    public void clearDeferred() {
        deferredKeys.clear();
    }

    public <T> T execute(String key, Instant deadline, Callable<T> call) {
        int attempt = 0;
        while (true) {
            FetchLimitGuard.checkpoint();
            try {
                return call.call();
            } catch (TiingoQuotaExhaustedException e) {
                throw e;
            } catch (TiingoRateLimitException | TiingoTransientException e) {
                if (attempt >= MAX_RETRIES) {
                    markDeferred(key);
                    log.warn("Tiingo 重试已用尽，标的留到后续窗口 key={} error={}", key, e.getMessage());
                    if (FetchTaskContext.current() != null) {
                        // 队列任务里重试耗尽要上报失败（TRANSIENT_ERROR），不能静默当成部分成功
                        throw new UpstreamRequestFailedException(
                                "Tiingo 重试已用尽 key=" + key + ": " + e.getMessage(), e);
                    }
                    return null;
                }
                Duration backoff = Duration.ofMillis(1000L * (1L << attempt));
                attempt++;
                if (deadline != null && clock.instant().plus(backoff).isAfter(deadline)) {
                    markDeferred(key);
                    log.warn("Tiingo 退避会越过窗口硬停，标的留到后续窗口 key={}", key);
                    return null;
                }
                try {
                    sleeper.sleep(backoff);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    // 有任务上下文时，取消/超时引起的中断会在这里抛出对应异常
                    FetchLimitGuard.translateInterrupt();
                    markDeferred(key);
                    return null;
                }
            } catch (RuntimeException e) {
                throw e;
            } catch (Exception e) {
                throw new TiingoTransientException("Tiingo 调用失败: " + e.getMessage(), e);
            }
        }
    }
}
