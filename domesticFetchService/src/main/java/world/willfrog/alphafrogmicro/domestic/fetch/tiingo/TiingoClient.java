package world.willfrog.alphafrogmicro.domestic.fetch.tiingo;

import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.http.client.ClientHttpRequestInterceptor;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.util.UriBuilder;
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
import java.net.URI;
import java.net.http.HttpClient;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Function;

/**
 * Tiingo REST 客户端。鉴权使用 {@code Authorization: Token}，所有请求先走限流并记录响应字节。
 *
 * <p>第七版起，在队列任务上下文（{@link FetchTaskContext}）中执行时会额外做这些事：
 * 每次请求前检查取消/中断/已用时长并计一页、用信号量限制并发请求数、按任务剩余运行时长和
 * admin-fetch 的 {@code request_timeout_seconds} 取较小值作为连接/读取超时、响应体按
 * {@code max_response_bytes} 有界读取，并把上游错误（HTTP 状态码、网络异常等）记录到上下文，
 * 供消费端生成完整的 error_detail。没有上下文的定时任务路径保持原有行为。</p>
 */
@Component
@Slf4j
public class TiingoClient {

    public static final String DATA_SOURCE = "tiingo";

    /** 每次请求发出前记录接口路径和查询参数（不含请求头，令牌只在 Authorization 请求头中）。 */
    private static final ClientHttpRequestInterceptor REQUEST_LOGGING_INTERCEPTOR = (request, body, execution) -> {
        URI uri = request.getURI();
        String pathAndQuery = uri.getRawQuery() == null
                ? uri.getRawPath()
                : uri.getRawPath() + "?" + uri.getRawQuery();
        log.info("Tiingo HTTP 请求 method={} path={}", request.getMethod(), pathAndQuery);
        return execution.execute(request, body);
    };

    static ClientHttpRequestInterceptor requestLoggingInterceptor() {
        return REQUEST_LOGGING_INTERCEPTOR;
    }

    private final RestClient restClient;
    private final TiingoSettings settings;
    private final TiingoRateLimiter rateLimiter;
    private final AdminFetchConfig adminFetchConfig;

    /** 测试/旧调用使用的构造器：不读取 admin-fetch 配置，默认超时取配置默认值。 */
    public TiingoClient(RestClient tiingoRestClient,
                        TiingoSettings settings,
                        TiingoRateLimiter rateLimiter) {
        this(tiingoRestClient, settings, rateLimiter, null);
    }

    @Autowired
    public TiingoClient(RestClient tiingoRestClient,
                        TiingoSettings settings,
                        TiingoRateLimiter rateLimiter,
                        AdminFetchConfig adminFetchConfig) {
        this.restClient = tiingoRestClient;
        this.settings = settings;
        this.rateLimiter = rateLimiter;
        this.adminFetchConfig = adminFetchConfig;
    }

    public TiingoHttpResponse getDailyPrices(String ticker, LocalDate start, LocalDate end, Instant deadline) {
        Map<String, String> query = dateQuery(start, end);
        query.put("resampleFreq", "daily");
        return get("/tiingo/daily/" + ticker + "/prices", query, deadline);
    }

    public TiingoHttpResponse getDailyMeta(String ticker, Instant deadline) {
        return get("/tiingo/daily/" + ticker, Map.of(), deadline);
    }

    public TiingoHttpResponse getFxPrices(String ticker, LocalDate start, LocalDate end, Instant deadline) {
        Map<String, String> query = dateQuery(start, end);
        query.put("resampleFreq", "1day");
        return get("/tiingo/fx/" + ticker + "/prices", query, deadline);
    }

    public TiingoHttpResponse getCryptoPrices(String ticker, LocalDate start, LocalDate end, Instant deadline) {
        Map<String, String> query = dateQuery(start, end);
        query.put("tickers", ticker);
        query.put("resampleFreq", "1day");
        query.put("includeRawExchangeData", "false");
        return get("/tiingo/crypto/prices", query, deadline);
    }

    public TiingoHttpResponse getNews(int limit, int offset, Instant deadline) {
        return getNews(limit, offset, null, null, deadline);
    }

    /**
     * {@code startDate}/{@code endDate} 按官方文档过滤 {@code publishedDate}（YYYY-MM-DD），
     * {@code sortBy=crawlDate} 固定降序。同一批分页必须沿用同一对日期，只增加 {@code offset}。
     */
    public TiingoHttpResponse getNews(int limit, int offset, LocalDate startDate, LocalDate endDate, Instant deadline) {
        Map<String, String> query = new LinkedHashMap<>();
        query.put("sortBy", "crawlDate");
        query.put("limit", Integer.toString(limit));
        query.put("offset", Integer.toString(offset));
        query.put("startDate", floorDate(startDate).toString());
        if (endDate != null) {
            query.put("endDate", endDate.toString());
        }
        return get("/tiingo/news", query, deadline);
    }

    public TiingoHttpResponse getFxProbe(Instant deadline) {
        Map<String, String> query = new LinkedHashMap<>();
        query.put("startDate", "2020-01-02");
        query.put("endDate", "2020-01-03");
        query.put("resampleFreq", "1day");
        return get("/tiingo/fx/usdcny/prices", query, deadline);
    }

    public TiingoHttpResponse getCorporateActionsSplitsProbe(Instant deadline) {
        Map<String, String> query = new LinkedHashMap<>();
        query.put("ticker", "AAPL");
        query.put("exDate", "2020-08-31");
        return get("/tiingo/corporate-actions/splits", query, deadline);
    }

    public TiingoHttpResponse getSplitsByExDate(LocalDate exDate, Instant deadline) {
        Map<String, String> query = new LinkedHashMap<>();
        if (exDate != null) {
            query.put("exDate", exDate.toString());
        }
        return get("/tiingo/corporate-actions/splits", query, deadline);
    }

    public TiingoHttpResponse getDistributionsByExDate(LocalDate exDate, Instant deadline) {
        Map<String, String> query = new LinkedHashMap<>();
        if (exDate != null) {
            query.put("exDate", exDate.toString());
        }
        return get("/tiingo/corporate-actions/distributions", query, deadline);
    }

    public TiingoHttpResponse getTickerSplits(String ticker, LocalDate start, LocalDate end, Instant deadline) {
        Map<String, String> query = new LinkedHashMap<>();
        query.put("startExDate", floorDate(start).toString());
        if (end != null) {
            query.put("endExDate", end.toString());
        }
        return get("/tiingo/corporate-actions/" + ticker + "/splits", query, deadline);
    }

    public TiingoHttpResponse getTickerDistributions(String ticker, LocalDate start, LocalDate end, Instant deadline) {
        Map<String, String> query = new LinkedHashMap<>();
        query.put("startExDate", floorDate(start).toString());
        if (end != null) {
            query.put("endExDate", end.toString());
        }
        return get("/tiingo/corporate-actions/" + ticker + "/distributions", query, deadline);
    }

    public TiingoHttpResponse getAbsolute(String url, Instant deadline) {
        return exchange(uriBuilder -> URI.create(url), deadline, url);
    }

    public TiingoHttpResponse get(String path, Map<String, String> query, Instant deadline) {
        return exchange(uriBuilder -> {
            UriBuilder builder = uriBuilder.path(path);
            if (query != null) {
                query.forEach((key, value) -> {
                    if (value != null) {
                        builder.queryParam(key, value);
                    }
                });
            }
            return builder.build();
        }, deadline, path);
    }

    private TiingoHttpResponse exchange(Function<UriBuilder, URI> uriFunction, Instant deadline, String apiName) {
        FetchTaskContext ctx = FetchTaskContext.current();
        if (ctx != null) {
            ctx.clearUpstreamError();
        }
        FetchLimitGuard.checkBeforeRequest();
        boolean permitHeld = FetchLimitGuard.acquirePermit();
        try {
            FetchLimitGuard.checkpoint();
            if (!rateLimiter.acquire(deadline)) {
                // 若等待限流期间被取消或超时打断，先按取消/超时抛出，而不是当成配额用尽
                FetchLimitGuard.translateInterrupt();
                FetchLimitGuard.checkpoint();
                // 额度/窗口硬停是正常的窗口结束条件，不记为上游错误（由调用方按窗口结束处理）
                throw new TiingoQuotaExhaustedException("Tiingo 请求或字节额度已用尽，或已到窗口硬停时刻");
            }
            try {
                RestClient client = clientForRequest();
                return client.get()
                        .uri(uriFunction)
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
                            int status = response.getStatusCode().value();
                            if (status == 429) {
                                recordError(ctx, apiName, FetchUpstreamError.Kind.HTTP_STATUS, "429",
                                        "Tiingo HTTP 429（请求过于频繁）", status, null);
                                throw new TiingoRateLimitException(status);
                            }
                            if (status >= 500) {
                                recordError(ctx, apiName, FetchUpstreamError.Kind.HTTP_STATUS,
                                        String.valueOf(status), "Tiingo HTTP " + status, status, null);
                                throw new TiingoTransientException("Tiingo HTTP " + status);
                            }
                            if (status == 401 || status == 403 || (status >= 400 && status != 404)) {
                                // 401/403 是权限/凭据问题；其他 4xx（404 除外）多半是参数问题；404 表示标的不存在，属正常情况
                                recordError(ctx, apiName, FetchUpstreamError.Kind.HTTP_STATUS,
                                        String.valueOf(status), "Tiingo HTTP " + status, status, null);
                            }
                            // 响应返回后、交给调用方写库/汇报前再核对一次取消标志：已取消则丢弃晚到结果
                            FetchLimitGuard.recheckCancelNow();
                            return new TiingoHttpResponse(status, body);
                        });
            } catch (LimitExceededException | TaskCancelledException e) {
                throw e;
            } catch (TiingoRateLimitException | TiingoQuotaExhaustedException | TiingoTransientException e) {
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
                recordError(ctx, apiName, FetchUpstreamError.Kind.NETWORK, null,
                        message, null, e.getClass().getSimpleName());
                log.warn("Tiingo HTTP 调用失败 api={} error={}", apiName, FetchRedaction.redact(message));
                throw new TiingoTransientException("Tiingo HTTP 调用失败: " + FetchRedaction.redact(message), e);
            }
        } finally {
            FetchLimitGuard.releasePermit(permitHeld);
        }
    }

    /**
     * 有任务上下文时按“配置的 request_timeout_seconds 与剩余运行时长取较小值”创建本次请求的客户端
     * （连接超时与读取超时都用这个值）；没有上下文时沿用注入的共享客户端（其超时在
     * {@code TiingoHttpConfiguration} 里按当前配置设置）。
     */
    private RestClient clientForRequest() {
        if (!FetchLimitGuard.hasContext() && restClient != null) {
            return restClient;
        }
        int timeoutSeconds = FetchLimitGuard.readTimeoutSeconds(configuredRequestTimeoutSeconds());
        HttpClient httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(timeoutSeconds))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(httpClient);
        factory.setReadTimeout(Duration.ofSeconds(timeoutSeconds));
        return RestClient.builder()
                .baseUrl(settings.getApiBaseUrl())
                .requestFactory(factory)
                .requestInterceptor(REQUEST_LOGGING_INTERCEPTOR)
                .build();
    }

    private int configuredRequestTimeoutSeconds() {
        AdminFetchSettings settings = null;
        if (adminFetchConfig != null) {
            try {
                settings = adminFetchConfig.current();
            } catch (Exception ex) {
                log.warn("读取 admin-fetch 配置失败，Tiingo 请求超时使用默认值: {}", ex.getMessage());
            }
        }
        if (settings == null) {
            settings = AdminFetchSettings.defaults();
        }
        return Math.max(1, settings.requestTimeoutSeconds());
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

    private static void recordError(FetchTaskContext ctx, String apiName, FetchUpstreamError.Kind kind,
                                    String upstreamErrorCode, String upstreamErrorMessage,
                                    Integer httpStatus, String exceptionType) {
        if (ctx == null) {
            return;
        }
        String safeMessage = upstreamErrorMessage == null ? null : FetchRedaction.redact(upstreamErrorMessage);
        ctx.recordUpstreamError(new FetchUpstreamError(kind, DATA_SOURCE, apiName,
                upstreamErrorCode, safeMessage, httpStatus, exceptionType,
                apiName, System.currentTimeMillis()));
    }

    private static Map<String, String> dateQuery(LocalDate start, LocalDate end) {
        Map<String, String> query = new LinkedHashMap<>();
        query.put("startDate", floorDate(start).toString());
        if (end != null) {
            query.put("endDate", end.toString());
        }
        return query;
    }

    /** 所有带日期范围的请求都不早于 2010-01-01；未传起始日时按 2010-01-01 处理。 */
    private static LocalDate floorDate(LocalDate date) {
        LocalDate floor = TiingoBackfillPlanner.DEFAULT_HISTORY_START;
        if (date == null || date.isBefore(floor)) {
            return floor;
        }
        return date;
    }
}
