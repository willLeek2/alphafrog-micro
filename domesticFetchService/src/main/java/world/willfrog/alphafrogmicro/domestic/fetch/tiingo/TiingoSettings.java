package world.willfrog.alphafrogmicro.domestic.fetch.tiingo;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * Tiingo 采集配置。token 为空时定时任务与手动任务都跳过，不让进程启动失败。
 */
@Component
public class TiingoSettings {

    public static final String DEFAULT_API_BASE_URL = "https://api.tiingo.com";
    public static final String DEFAULT_SUPPORTED_TICKERS_URL =
            "https://apimedia.tiingo.com/docs/tiingo/daily/supported_tickers.zip";

    private final String token;
    private final String fxTickers;
    private final String cryptoTickers;
    private final String apiBaseUrl;
    private final String supportedTickersUrl;

    public TiingoSettings(
            @Value("${tiingo.token:}") String token,
            @Value("${tiingo.fx-tickers:usdcny,eurusd}") String fxTickers,
            @Value("${tiingo.crypto-tickers:btcusd,ethusd}") String cryptoTickers,
            @Value("${tiingo.api-base-url:" + DEFAULT_API_BASE_URL + "}") String apiBaseUrl,
            @Value("${tiingo.supported-tickers-url:" + DEFAULT_SUPPORTED_TICKERS_URL + "}")
            String supportedTickersUrl) {
        this.token = token == null ? "" : token.trim();
        this.fxTickers = fxTickers;
        this.cryptoTickers = cryptoTickers;
        this.apiBaseUrl = blankToDefault(apiBaseUrl, DEFAULT_API_BASE_URL);
        this.supportedTickersUrl = blankToDefault(supportedTickersUrl, DEFAULT_SUPPORTED_TICKERS_URL);
    }

    public String getToken() {
        return token;
    }

    public boolean hasToken() {
        return !token.isBlank();
    }

    public String getApiBaseUrl() {
        return apiBaseUrl;
    }

    public String getSupportedTickersUrl() {
        return supportedTickersUrl;
    }

    public List<String> fxTickers() {
        return splitCsv(fxTickers);
    }

    public List<String> cryptoTickers() {
        return splitCsv(cryptoTickers);
    }

    private static List<String> splitCsv(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        return Arrays.stream(raw.split(","))
                .map(String::trim)
                .filter(s -> !s.isEmpty())
                .map(s -> s.toLowerCase(Locale.ROOT))
                .toList();
    }

    private static String blankToDefault(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value.trim();
    }
}
