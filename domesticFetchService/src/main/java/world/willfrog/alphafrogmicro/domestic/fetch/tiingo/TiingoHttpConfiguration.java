package world.willfrog.alphafrogmicro.domestic.fetch.tiingo;

import lombok.extern.slf4j.Slf4j;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.JdkClientHttpRequestFactory;
import org.springframework.web.client.RestClient;
import world.willfrog.alphafrogmicro.common.fetchconfig.AdminFetchConfig;
import world.willfrog.alphafrogmicro.common.fetchconfig.AdminFetchSettings;

import java.net.http.HttpClient;
import java.time.Duration;

/**
 * Tiingo 共享 RestClient 配置。
 *
 * <p>连接超时与读取超时都取 admin-fetch 配置里的 {@code request_timeout_seconds}
 * （默认 1800 秒）。队列任务在任务上下文里执行时，{@link TiingoClient} 会按
 * “request_timeout_seconds 与当前任务剩余运行时长取较小值”另外创建本次请求的客户端；
 * 这里的共享客户端用于没有任务上下文的定时任务路径和可用性探测。</p>
 */
@Configuration
@Slf4j
public class TiingoHttpConfiguration {

    @Bean
    public RestClient tiingoRestClient(TiingoSettings settings, AdminFetchConfig adminFetchConfig) {
        int timeoutSeconds = Math.max(1, AdminFetchSettings.defaults().requestTimeoutSeconds());
        try {
            AdminFetchSettings current = adminFetchConfig == null ? null : adminFetchConfig.current();
            if (current != null) {
                timeoutSeconds = Math.max(1, current.requestTimeoutSeconds());
            }
        } catch (Exception e) {
            log.warn("读取 admin-fetch 配置失败，Tiingo 客户端超时使用默认值: {}", e.getMessage());
        }
        HttpClient httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofSeconds(timeoutSeconds))
                .followRedirects(HttpClient.Redirect.NORMAL)
                .build();
        JdkClientHttpRequestFactory factory = new JdkClientHttpRequestFactory(httpClient);
        factory.setReadTimeout(Duration.ofSeconds(timeoutSeconds));
        return RestClient.builder()
                .baseUrl(settings.getApiBaseUrl())
                .requestFactory(factory)
                .requestInterceptor(TiingoClient.requestLoggingInterceptor())
                .build();
    }
}
