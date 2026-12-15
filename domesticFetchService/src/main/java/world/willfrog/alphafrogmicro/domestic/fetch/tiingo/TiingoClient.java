package world.willfrog.alphafrogmicro.domestic.fetch.tiingo;

import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestClient;
import org.springframework.web.util.UriBuilder;

import java.net.URI;
import java.time.Instant;
import java.time.LocalDate;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Function;

/**
 * Tiingo REST 客户端。鉴权使用 {@code Authorization: Token}，所有请求先走限流并记录响应字节。
 */
@Component
@Slf4j
public class TiingoClient {

    private final RestClient restClient;
    private final TiingoSettings settings;
    private final TiingoRateLimiter rateLimiter;

    public TiingoClient(RestClient tiingoRestClient,
                        TiingoSettings settings,
                        TiingoRateLimiter rateLimiter) {
        this.restClient = tiingoRestClient;
        this.settings = settings;
        this.rateLimiter = rateLimiter;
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
        if (startDate != null) {
            query.put("startDate", startDate.toString());
        }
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
        if (start != null) {
            query.put("startExDate", start.toString());
        }
        if (end != null) {
            query.put("endExDate", end.toString());
        }
        return get("/tiingo/corporate-actions/" + ticker + "/splits", query, deadline);
    }

    public TiingoHttpResponse getTickerDistributions(String ticker, LocalDate start, LocalDate end, Instant deadline) {
        Map<String, String> query = new LinkedHashMap<>();
        if (start != null) {
            query.put("startExDate", start.toString());
        }
        if (end != null) {
            query.put("endExDate", end.toString());
        }
        return get("/tiingo/corporate-actions/" + ticker + "/distributions", query, deadline);
    }

    public TiingoHttpResponse getAbsolute(String url, Instant deadline) {
        return exchange(uriBuilder -> URI.create(url), deadline);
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
        }, deadline);
    }

    private TiingoHttpResponse exchange(Function<UriBuilder, URI> uriFunction, Instant deadline) {
        if (!rateLimiter.acquire(deadline)) {
            throw new TiingoQuotaExhaustedException("Tiingo 请求或字节额度已用尽，或已到窗口硬停时刻");
        }
        try {
            return restClient.get()
                    .uri(uriFunction)
                    .header("Authorization", "Token " + settings.getToken())
                    .exchange((request, response) -> {
                        byte[] body = response.getBody().readAllBytes();
                        rateLimiter.recordResponseBytes(body.length);
                        int status = response.getStatusCode().value();
                        if (status == 429) {
                            throw new TiingoRateLimitException(status);
                        }
                        if (status >= 500) {
                            throw new TiingoTransientException("Tiingo HTTP " + status);
                        }
                        return new TiingoHttpResponse(status, body);
                    });
        } catch (TiingoRateLimitException | TiingoQuotaExhaustedException | TiingoTransientException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new TiingoTransientException("Tiingo HTTP 调用失败: " + e.getMessage(), e);
        }
    }

    private static Map<String, String> dateQuery(LocalDate start, LocalDate end) {
        Map<String, String> query = new LinkedHashMap<>();
        if (start != null) {
            query.put("startDate", start.toString());
        }
        if (end != null) {
            query.put("endDate", end.toString());
        }
        return query;
    }
}
