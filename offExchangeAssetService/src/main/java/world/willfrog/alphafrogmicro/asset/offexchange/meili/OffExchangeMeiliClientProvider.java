package world.willfrog.alphafrogmicro.asset.offexchange.meili;

import com.meilisearch.sdk.Client;
import com.meilisearch.sdk.Config;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.util.Objects;

/**
 * 场外资产服务唯一的 MeiliSearch 客户端入口。
 *
 * 与场内资产服务的 {@code MeiliClientProvider} 同构：旧基金服务在实现类里自行 new 一个
 * Client，合并后只保留这一份，检索与同步都从这里取客户端；host / api-key 变化时自动重建，
 * 与旧实现的「配置热更新」行为一致。
 */
@Slf4j
@Component
public class OffExchangeMeiliClientProvider {

    public static final String HOST_PROP = "meilisearch.host";
    public static final String API_KEY_PROP = "meilisearch.api-key";
    public static final String ENABLED_PROP = "advanced.meili-enabled";
    public static final String AUTO_SYNC_PROP = "advanced.meili-auto-sync";

    private static final String DEFAULT_HOST = "http://localhost:7700";
    private static final String DEFAULT_API_KEY = "alphafrog_search_key";

    private final Environment environment;

    private volatile Client client;
    private volatile String clientHost;
    private volatile String clientApiKey;

    public OffExchangeMeiliClientProvider(Environment environment) {
        this.environment = environment;
    }

    /** MeiliSearch 总开关，缺省开启，与旧服务一致 */
    public boolean enabled() {
        return Boolean.parseBoolean(environment.getProperty(ENABLED_PROP, "true"));
    }

    /** 启动时是否自动全量同步，缺省开启 */
    public boolean autoSyncEnabled() {
        return Boolean.parseBoolean(environment.getProperty(AUTO_SYNC_PROP, "true"));
    }

    /**
     * 取客户端；host / api-key 与上次不同时重建（双重检查锁）。
     */
    public Client getClient() {
        String host = environment.getProperty(HOST_PROP, DEFAULT_HOST);
        String apiKey = environment.getProperty(API_KEY_PROP, DEFAULT_API_KEY);

        Client local = client;
        if (local == null || !Objects.equals(clientHost, host) || !Objects.equals(clientApiKey, apiKey)) {
            synchronized (this) {
                local = client;
                if (local == null || !Objects.equals(clientHost, host) || !Objects.equals(clientApiKey, apiKey)) {
                    client = new Client(new Config(host, apiKey));
                    clientHost = host;
                    clientApiKey = apiKey;
                    local = client;
                    log.info("MeiliSearch client refreshed for off-exchange asset service, host={}", host);
                }
            }
        }
        return local;
    }
}
