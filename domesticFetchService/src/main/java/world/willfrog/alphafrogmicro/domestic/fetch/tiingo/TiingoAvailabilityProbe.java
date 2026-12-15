package world.willfrog.alphafrogmicro.domestic.fetch.tiingo;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;

import java.net.http.HttpClient;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 启动后异步探测外汇与公司行为接口，5 秒超时，不阻塞启动。
 * 200 启用；401/403/404 关闭；超时或 5xx 本轮关闭。token 为空时跳过并打 warn。
 */
@Component
@Slf4j
public class TiingoAvailabilityProbe {

    private final TiingoSettings settings;
    private final TiingoRateLimiter rateLimiter;
    private final RestClient probeClient;
    private final AtomicBoolean fxEnabled = new AtomicBoolean(false);
    private final AtomicBoolean corporateActionsEnabled = new AtomicBoolean(false);
    private final AtomicBoolean probed = new AtomicBoolean(false);

    @Autowired
    public TiingoAvailabilityProbe(TiingoSettings settings, TiingoRateLimiter rateLimiter) {
        this.settings = settings;
        this.rateLimiter = rateLimiter;
        HttpClient httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(5))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(httpClient);
        factory.setReadTimeout(Duration.ofSeconds(5));
        this.probeClient = RestClient.builder()
                .baseUrl(settings.getApiBaseUrl())
                .requestFactory(factory)
                .build();
    }

    TiingoAvailabilityProbe(TiingoSettings settings, TiingoRateLimiter rateLimiter, RestClient probeClient) {
        this.settings = settings;
        this.rateLimiter = rateLimiter;
        this.probeClient = probeClient;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void onReady() {
        CompletableFuture.runAsync(() -> {
            try {
                refresh();
            } catch (RuntimeException e) {
                log.warn("Tiingo 可用性探测失败，本轮关闭外汇与公司行为: {}", e.getMessage());
                fxEnabled.set(false);
                corporateActionsEnabled.set(false);
                probed.set(true);
            }
        }, runnable -> {
            Thread thread = new Thread(runnable, "tiingo-availability-probe");
            thread.setDaemon(true);
            thread.start();
        });
    }

    public synchronized void refresh() {
        if (!settings.hasToken()) {
            log.warn("TIINGO_TOKEN 为空，跳过 Tiingo 采集与可用性探测，进程继续启动");
            fxEnabled.set(false);
            corporateActionsEnabled.set(false);
            probed.set(true);
            return;
        }
        Instant fxDeadline = rateLimiter.clock().instant().plusSeconds(5);
        fxEnabled.set(interpret("外汇日线", probeGet("/tiingo/fx/usdcny/prices"
                + "?startDate=2020-01-02&endDate=2020-01-03&resampleFreq=1day", fxDeadline)));
        Instant corpDeadline = rateLimiter.clock().instant().plusSeconds(5);
        corporateActionsEnabled.set(interpret("公司行为", probeGet(
                "/tiingo/corporate-actions/splits?ticker=AAPL&exDate=2020-08-31", corpDeadline)));
        probed.set(true);
        log.info("Tiingo 可用性探测完成 fxEnabled={} corporateActionsEnabled={}",
                fxEnabled.get(), corporateActionsEnabled.get());
    }

    public boolean isFxEnabled() {
        return fxEnabled.get();
    }

    public boolean isCorporateActionsEnabled() {
        return corporateActionsEnabled.get();
    }

    public boolean hasProbed() {
        return probed.get();
    }

    public void ensureProbed() {
        if (!probed.get()) {
            refresh();
        }
    }

    public void retryIfDisabled() {
        if (!probed.get() || !fxEnabled.get() || !corporateActionsEnabled.get()) {
            probed.set(false);
            refresh();
        }
    }

    private boolean interpret(String apiName, int status) {
        if (status == 200) {
            return true;
        }
        if (status == 401 || status == 403 || status == 404) {
            log.warn("Tiingo 探测 {} 返回 HTTP {}，已禁用该子项", apiName, status);
            return false;
        }
        log.warn("Tiingo 探测 {} 返回 HTTP {}，本轮关闭该子项", apiName, status);
        return false;
    }

    private int probeGet(String pathAndQuery, Instant deadline) {
        if (!rateLimiter.acquire(deadline)) {
            return 0;
        }
        try {
            Integer status = probeClient.get()
                    .uri(pathAndQuery)
                    .header("Authorization", "Token " + settings.getToken())
                    .exchange((request, response) -> {
                        byte[] body = response.getBody().readAllBytes();
                        rateLimiter.recordResponseBytes(body.length);
                        return response.getStatusCode().value();
                    });
            return status == null ? 0 : status;
        } catch (RuntimeException e) {
            log.warn("Tiingo 探测请求超时或失败 path={} error={}", pathAndQuery, e.getMessage());
            return 0;
        }
    }
}
