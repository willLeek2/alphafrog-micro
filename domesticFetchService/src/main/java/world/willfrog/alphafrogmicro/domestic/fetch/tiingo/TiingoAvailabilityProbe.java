package world.willfrog.alphafrogmicro.domestic.fetch.tiingo;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import world.willfrog.alphafrogmicro.common.fetchconfig.AdminFetchConfig;
import world.willfrog.alphafrogmicro.common.fetchconfig.AdminFetchSettings;
import world.willfrog.alphafrogmicro.domestic.fetch.FetchLimitGuard;
import world.willfrog.alphafrogmicro.domestic.fetch.FetchRedaction;
import world.willfrog.alphafrogmicro.domestic.fetch.FetchTaskContext;
import world.willfrog.alphafrogmicro.domestic.fetch.FetchUpstreamError;
import world.willfrog.alphafrogmicro.domestic.fetch.LimitExceededException;
import world.willfrog.alphafrogmicro.domestic.fetch.TaskCancelledException;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.http.HttpClient;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 启动后异步探测外汇与公司行为接口，不阻塞启动。
 * 200 启用；401/403/404 关闭；超时或 5xx 本轮关闭。token 为空时跳过并打 warn。
 * HTTP 连接/读取超时取 admin-fetch 的 {@code request_timeout_seconds}；在队列任务上下文里执行时
 * 再与任务剩余运行时长取较小值，并受取消/运行时长/页数/并发/响应体上限约束。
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
    private final AdminFetchConfig adminFetchConfig;

    @Autowired
    public TiingoAvailabilityProbe(TiingoSettings settings, TiingoRateLimiter rateLimiter,
                                   AdminFetchConfig adminFetchConfig) {
        this.settings = settings;
        this.rateLimiter = rateLimiter;
        this.adminFetchConfig = adminFetchConfig;
        int timeoutSeconds = configuredRequestTimeoutSeconds(adminFetchConfig);
        this.probeClient = buildProbeClient(settings, timeoutSeconds);
    }

    TiingoAvailabilityProbe(TiingoSettings settings, TiingoRateLimiter rateLimiter, RestClient probeClient) {
        this(settings, rateLimiter, probeClient, null);
    }

    TiingoAvailabilityProbe(TiingoSettings settings, TiingoRateLimiter rateLimiter, RestClient probeClient,
                            AdminFetchConfig adminFetchConfig) {
        this.settings = settings;
        this.rateLimiter = rateLimiter;
        this.probeClient = probeClient;
        this.adminFetchConfig = adminFetchConfig;
    }

    private static RestClient buildProbeClient(TiingoSettings settings, int timeoutSeconds) {
        HttpClient httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(Math.max(1, timeoutSeconds)))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(httpClient);
        factory.setReadTimeout(Duration.ofSeconds(Math.max(1, timeoutSeconds)));
        return RestClient.builder()
                .baseUrl(settings.getApiBaseUrl())
                .requestFactory(factory)
                .requestInterceptor(TiingoClient.requestLoggingInterceptor())
                .build();
    }

    private static int configuredRequestTimeoutSeconds(AdminFetchConfig adminFetchConfig) {
        try {
            AdminFetchSettings current = adminFetchConfig == null ? null : adminFetchConfig.current();
            if (current != null) {
                return Math.max(1, current.requestTimeoutSeconds());
            }
        } catch (Exception e) {
            log.warn("读取 admin-fetch 配置失败，Tiingo 探测超时使用默认值: {}", e.getMessage());
        }
        return Math.max(1, AdminFetchSettings.defaults().requestTimeoutSeconds());
    }

    private RestClient clientForProbe() {
        if (!FetchLimitGuard.hasContext() || adminFetchConfig == null) {
            return probeClient;
        }
        int timeoutSeconds = FetchLimitGuard.readTimeoutSeconds(configuredRequestTimeoutSeconds(adminFetchConfig));
        return buildProbeClient(settings, timeoutSeconds);
    }

    private static void recordError(FetchTaskContext ctx, String apiName, FetchUpstreamError.Kind kind,
                                    String upstreamErrorCode, String upstreamErrorMessage,
                                    Integer httpStatus, String exceptionType) {
        if (ctx == null) {
            return;
        }
        String safeMessage = upstreamErrorMessage == null ? null : FetchRedaction.redact(upstreamErrorMessage);
        ctx.recordUpstreamError(new FetchUpstreamError(kind, TiingoClient.DATA_SOURCE, apiName,
                upstreamErrorCode, safeMessage, httpStatus, exceptionType, apiName, System.currentTimeMillis()));
    }

    private static byte[] readBodyBounded(InputStream in, long maxBytes) throws IOException {
        if (in == null) {
            return new byte[0];
        }
        if (maxBytes <= 0) {
            return in.readAllBytes();
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[8192];
        long total = 0;
        int read;
        while ((read = in.read(buffer)) != -1) {
            total += read;
            if (total > maxBytes) {
                throw new LimitExceededException(LimitExceededException.MAX_RESPONSE_BYTES, total, maxBytes);
            }
            out.write(buffer, 0, read);
        }
        return out.toByteArray();
    }

    private static <T extends RuntimeException> T findCause(Throwable e, Class<T> type) {
        Throwable current = e;
        while (current != null) {
            if (type.isInstance(current)) {
                return type.cast(current);
            }
            current = current.getCause();
        }
        return null;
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
        FetchTaskContext ctx = FetchTaskContext.current();
        FetchLimitGuard.checkBeforeRequest();
        boolean permitHeld = FetchLimitGuard.acquirePermit();
        try {
            FetchLimitGuard.checkpoint();
            if (!rateLimiter.acquire(deadline)) {
                FetchLimitGuard.translateInterrupt();
                FetchLimitGuard.checkpoint();
                return 0;
            }
            try {
                RestClient client = clientForProbe();
                Integer status = client.get()
                        .uri(pathAndQuery)
                        .header("Authorization", "Token " + settings.getToken())
                        .exchange((request, response) -> {
                            long contentLength = response.getHeaders().getContentLength();
                            long maxBytes = FetchLimitGuard.responseByteLimit();
                            if (maxBytes > 0 && contentLength > maxBytes) {
                                throw new LimitExceededException(LimitExceededException.MAX_RESPONSE_BYTES,
                                        contentLength, maxBytes);
                            }
                            byte[] body;
                            try (InputStream in = response.getBody()) {
                                body = readBodyBounded(in, maxBytes);
                            }
                            rateLimiter.recordResponseBytes(body.length);
                            if (maxBytes > 0) {
                                FetchLimitGuard.checkResponseBytes(body.length);
                            }
                            return response.getStatusCode().value();
                        });
                FetchLimitGuard.recheckCancelNow();
                int code = status == null ? 0 : status;
                if (code == 401 || code == 403 || (code >= 400 && code != 404)) {
                    recordError(ctx, pathAndQuery, FetchUpstreamError.Kind.HTTP_STATUS,
                            String.valueOf(code), "Tiingo 探测返回 HTTP " + code, code, null);
                }
                return code;
            } catch (LimitExceededException | TaskCancelledException e) {
                throw e;
            } catch (RuntimeException e) {
                LimitExceededException limit = findCause(e, LimitExceededException.class);
                if (limit != null) {
                    throw limit;
                }
                TaskCancelledException cancelled = findCause(e, TaskCancelledException.class);
                if (cancelled != null) {
                    throw cancelled;
                }
                if (ctx != null && (ctx.isRuntimeExceeded() || ctx.isCancelRequested()
                        || Thread.currentThread().isInterrupted())) {
                    FetchLimitGuard.translateInterrupt();
                }
                String message = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
                recordError(ctx, pathAndQuery, FetchUpstreamError.Kind.NETWORK, null,
                        message, null, e.getClass().getSimpleName());
                log.warn("Tiingo 探测请求超时或失败 path={} error={}", pathAndQuery, FetchRedaction.redact(message));
                return 0;
            }
        } finally {
            FetchLimitGuard.releasePermit(permitHeld);
        }
    }
}
