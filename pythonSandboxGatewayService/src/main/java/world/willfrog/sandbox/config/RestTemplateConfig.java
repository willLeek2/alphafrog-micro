package world.willfrog.sandbox.config;

import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.IdleConnectionEvictor;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManager;
import org.apache.hc.core5.util.TimeValue;
import org.apache.hc.core5.util.Timeout;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.client.HttpComponentsClientHttpRequestFactory;
import org.springframework.web.client.RestTemplate;

/**
 * 260809-26Q3-stage1-w3 D13: Gateway HTTP client assembly.
 *
 * 底层工厂已从 JDK HttpURLConnection
 * （SimpleClientHttpRequestFactory）换成 Apache HttpClient 5
 * （HttpComponentsClientHttpRequestFactory），并引入一个共享的连接池。
 * httpclient5 不在网关 pom 里直接声明——它由 agentPlatformShared → common
 * 传递进入网关类路径（common/pom.xml 钉 5.3），网关只消费不选型。
 *
 * 三个 RestTemplate bean，各自的连接超时相同、读超时按操作类别分档：
 *   - sandboxLongHttpClient:     createTask + getTaskResult（下游可能跑满整个任务时长；
 *                                取结果不再有前置状态查询，一次 GET /tasks/{id} 完成）
 *   - sandboxShortHttpClient:    getTaskStatus + getTaskByOperationId + cancelTask
 *                                + sealWorkspace + queryWorkspace + listWorkspaceExpiryCandidates
 *   - sandboxWorkspaceHttpClient: acquireWorkspace + deleteWorkspace（申请工作区可能要建目录、
 *                                删除工作区要 rm -rf 并确认容器停止，耗时介于短查询与长任务
 *                                之间；不再占用 35 分钟长超时客户端的连接）
 *
 * D13 plan §4.1 + red lines 1/2/3 + Cindy 91490076 #3 (runtime invariants):
 *   - No production path may use a no-timeout default RestTemplate.
 *   - Long-path read >= max task timeout_millis + queue/prepare margin.
 *   - Short-query uses strictly shorter read timeout; workspace read sits strictly
 *     between short and long (0 < short < workspace < long).
 *   - All bounds positive (including the three pool bounds); short < workspace < long;
 *     long >= max + margin. Any violation fails fast at bean construction
 *     (IllegalArgumentException) so misconfiguration cannot silently restore infinite
 *     waits or invert client roles.
 *
 * 连接池：maxTotal / maxPerRoute 必须覆盖并发长请求（每条在途的 35 分钟级请求同时
 * 占住一条 Dubbo 业务线程与一条池内连接）；租借前对空闲超过
 * pool-validate-after-inactivity-millis 的连接做活性校验，避免把已被对端关闭的
 * 连接租给请求；一条后台驱逐线程周期性关闭过期与空闲超过 60 秒的连接。
 * 连接池租借等待上限固定 5 秒：httpclient5 5.2/5.3 池满时 LeaseRequest.get 抛
 * java.util.concurrent.TimeoutException（"Timeout while waiting for connection
 * from pool"），由 PythonSandboxGatewayServiceImpl#buildTransportErrorDetail
 * 归类为 OVERLOADED_OR_UNAVAILABLE（池满＝本服务过载，不是下游超时）。
 *
 * Inject with @Qualifier — every consumer must prove it binds the correct bean.
 */
@Configuration
public class RestTemplateConfig {

    /**
     * 连接池租借等待上限（毫秒）。池满时最多等这么久；固定值而非配置键，
     * 因为它保护的是网关自身的线程预算，不随下游容量变化。
     */
    static final int CONNECTION_LEASE_TIMEOUT_MILLIS = 5000;

    /**
     * 空闲连接驱逐的两档节奏：每 30 秒扫一次，关闭过期连接与空闲超过 60 秒的
     * 连接。固定值而非配置键：它们只影响回收速度，不影响正确性（租借前的
     * 活性校验才是正确性防线）。
     */
    static final long IDLE_EVICT_INTERVAL_SECONDS = 30;
    static final long IDLE_EVICT_MAX_IDLE_SECONDS = 60;

    @Bean(name = "sandboxHttpClientConnectionManager")
    public PoolingHttpClientConnectionManager sandboxHttpClientConnectionManager(
            @Value("${sandbox.service.connect-timeout-millis:5000}") long connectMillis,
            @Value("${sandbox.service.long-read-timeout-millis:2100000}") long longReadMillis,
            @Value("${sandbox.service.short-read-timeout-millis:10000}") long shortReadMillis,
            @Value("${sandbox.service.workspace-read-timeout-millis:120000}") long workspaceReadMillis,
            @Value("${sandbox.service.archive-read-timeout-millis:600000}") long archiveReadMillis,
            @Value("${sandbox.service.max-task-timeout-millis:1800000}") long maxTaskTimeoutMillis,
            @Value("${sandbox.service.queue-prepare-margin-millis:300000}") long queuePrepareMarginMillis,
            @Value("${sandbox.service.pool-max-total:200}") long poolMaxTotal,
            @Value("${sandbox.service.pool-max-per-route:200}") long poolMaxPerRoute,
            @Value("${sandbox.service.pool-validate-after-inactivity-millis:2000}") long poolValidateAfterInactivityMillis
    ) {
        // 连接池 bean 通常最先创建；在这里也做全套校验，保证任何一个 bean 的
        // 创建路径都能让坏配置在 context 启动时立刻失败。
        validateTimeoutConfiguration(connectMillis, shortReadMillis, workspaceReadMillis,
                archiveReadMillis, longReadMillis, maxTaskTimeoutMillis, queuePrepareMarginMillis,
                poolMaxTotal, poolMaxPerRoute, poolValidateAfterInactivityMillis);
        PoolingHttpClientConnectionManager connectionManager = new PoolingHttpClientConnectionManager();
        connectionManager.setMaxTotal(Math.toIntExact(poolMaxTotal));
        connectionManager.setDefaultMaxPerRoute(Math.toIntExact(poolMaxPerRoute));
        // 空闲超过该时长的连接在租借前先做活性校验（stale check），校验失败的
        // 连接被丢弃并新建，避免把对端已关闭的连接租给请求造成首请求失败。
        connectionManager.setValidateAfterInactivity(
                TimeValue.ofMilliseconds(poolValidateAfterInactivityMillis));
        return connectionManager;
    }

    /**
     * 连接池的后台驱逐线程：周期性关闭已被对端关闭的过期连接与空闲过久的
     * 连接。daemon 线程 + destroyMethod=shutdown，context 关闭时随 bean 销毁
     * 停止，不阻塞 JVM 退出。
     */
    @Bean(destroyMethod = "shutdown")
    public IdleConnectionEvictor sandboxIdleConnectionEvictor(
            PoolingHttpClientConnectionManager connectionManager) {
        IdleConnectionEvictor evictor = new IdleConnectionEvictor(connectionManager, null,
                TimeValue.ofSeconds(IDLE_EVICT_INTERVAL_SECONDS),
                TimeValue.ofSeconds(IDLE_EVICT_MAX_IDLE_SECONDS));
        evictor.start();
        return evictor;
    }

    @Bean(name = "sandboxLongHttpClient")
    public RestTemplate sandboxLongHttpClient(
            PoolingHttpClientConnectionManager connectionManager,
            @Value("${sandbox.service.connect-timeout-millis:5000}") long connectMillis,
            @Value("${sandbox.service.long-read-timeout-millis:2100000}") long longReadMillis,
            @Value("${sandbox.service.short-read-timeout-millis:10000}") long shortReadMillis,
            @Value("${sandbox.service.workspace-read-timeout-millis:120000}") long workspaceReadMillis,
            @Value("${sandbox.service.archive-read-timeout-millis:600000}") long archiveReadMillis,
            @Value("${sandbox.service.max-task-timeout-millis:1800000}") long maxTaskTimeoutMillis,
            @Value("${sandbox.service.queue-prepare-margin-millis:300000}") long queuePrepareMarginMillis,
            @Value("${sandbox.service.pool-max-total:200}") long poolMaxTotal,
            @Value("${sandbox.service.pool-max-per-route:200}") long poolMaxPerRoute,
            @Value("${sandbox.service.pool-validate-after-inactivity-millis:2000}") long poolValidateAfterInactivityMillis
    ) {
        validateTimeoutConfiguration(connectMillis, shortReadMillis, workspaceReadMillis,
                archiveReadMillis, longReadMillis, maxTaskTimeoutMillis, queuePrepareMarginMillis,
                poolMaxTotal, poolMaxPerRoute, poolValidateAfterInactivityMillis);
        return buildRestTemplate(connectionManager, connectMillis, longReadMillis);
    }

    @Bean(name = "sandboxShortHttpClient")
    public RestTemplate sandboxShortHttpClient(
            PoolingHttpClientConnectionManager connectionManager,
            @Value("${sandbox.service.connect-timeout-millis:5000}") long connectMillis,
            @Value("${sandbox.service.long-read-timeout-millis:2100000}") long longReadMillis,
            @Value("${sandbox.service.short-read-timeout-millis:10000}") long shortReadMillis,
            @Value("${sandbox.service.workspace-read-timeout-millis:120000}") long workspaceReadMillis,
            @Value("${sandbox.service.archive-read-timeout-millis:600000}") long archiveReadMillis,
            @Value("${sandbox.service.max-task-timeout-millis:1800000}") long maxTaskTimeoutMillis,
            @Value("${sandbox.service.queue-prepare-margin-millis:300000}") long queuePrepareMarginMillis,
            @Value("${sandbox.service.pool-max-total:200}") long poolMaxTotal,
            @Value("${sandbox.service.pool-max-per-route:200}") long poolMaxPerRoute,
            @Value("${sandbox.service.pool-validate-after-inactivity-millis:2000}") long poolValidateAfterInactivityMillis
    ) {
        // Validate again on the short bean path; all three client beans share the same
        // config so a single misconfiguration fails fast regardless of which bean
        // Spring instantiates first.
        validateTimeoutConfiguration(connectMillis, shortReadMillis, workspaceReadMillis,
                archiveReadMillis, longReadMillis, maxTaskTimeoutMillis, queuePrepareMarginMillis,
                poolMaxTotal, poolMaxPerRoute, poolValidateAfterInactivityMillis);
        return buildRestTemplate(connectionManager, connectMillis, shortReadMillis);
    }

    @Bean(name = "sandboxWorkspaceHttpClient")
    public RestTemplate sandboxWorkspaceHttpClient(
            PoolingHttpClientConnectionManager connectionManager,
            @Value("${sandbox.service.connect-timeout-millis:5000}") long connectMillis,
            @Value("${sandbox.service.long-read-timeout-millis:2100000}") long longReadMillis,
            @Value("${sandbox.service.short-read-timeout-millis:10000}") long shortReadMillis,
            @Value("${sandbox.service.workspace-read-timeout-millis:120000}") long workspaceReadMillis,
            @Value("${sandbox.service.archive-read-timeout-millis:600000}") long archiveReadMillis,
            @Value("${sandbox.service.max-task-timeout-millis:1800000}") long maxTaskTimeoutMillis,
            @Value("${sandbox.service.queue-prepare-margin-millis:300000}") long queuePrepareMarginMillis,
            @Value("${sandbox.service.pool-max-total:200}") long poolMaxTotal,
            @Value("${sandbox.service.pool-max-per-route:200}") long poolMaxPerRoute,
            @Value("${sandbox.service.pool-validate-after-inactivity-millis:2000}") long poolValidateAfterInactivityMillis
    ) {
        validateTimeoutConfiguration(connectMillis, shortReadMillis, workspaceReadMillis,
                archiveReadMillis, longReadMillis, maxTaskTimeoutMillis, queuePrepareMarginMillis,
                poolMaxTotal, poolMaxPerRoute, poolValidateAfterInactivityMillis);
        return buildRestTemplate(connectionManager, connectMillis, workspaceReadMillis);
    }

    @Bean(name = "sandboxArchiveHttpClient")
    public RestTemplate sandboxArchiveHttpClient(
            PoolingHttpClientConnectionManager connectionManager,
            @Value("${sandbox.service.connect-timeout-millis:5000}") long connectMillis,
            @Value("${sandbox.service.long-read-timeout-millis:2100000}") long longReadMillis,
            @Value("${sandbox.service.short-read-timeout-millis:10000}") long shortReadMillis,
            @Value("${sandbox.service.workspace-read-timeout-millis:120000}") long workspaceReadMillis,
            @Value("${sandbox.service.archive-read-timeout-millis:600000}") long archiveReadMillis,
            @Value("${sandbox.service.max-task-timeout-millis:1800000}") long maxTaskTimeoutMillis,
            @Value("${sandbox.service.queue-prepare-margin-millis:300000}") long queuePrepareMarginMillis,
            @Value("${sandbox.service.pool-max-total:200}") long poolMaxTotal,
            @Value("${sandbox.service.pool-max-per-route:200}") long poolMaxPerRoute,
            @Value("${sandbox.service.pool-validate-after-inactivity-millis:2000}") long poolValidateAfterInactivityMillis
    ) {
        validateTimeoutConfiguration(connectMillis, shortReadMillis, workspaceReadMillis,
                archiveReadMillis, longReadMillis, maxTaskTimeoutMillis, queuePrepareMarginMillis,
                poolMaxTotal, poolMaxPerRoute, poolValidateAfterInactivityMillis);
        return buildRestTemplate(connectionManager, connectMillis, archiveReadMillis);
    }

    /**
     * D13 MUST-FIX 3 + round-2 #2 (Cindy 91490076 #3 + 6a6e6158 + 1b29792d #2 +
     * codex 3d78edba/aa8987d1): runtime invariants. Throws IllegalArgumentException
     * on any violation so Spring context fails to start instead of silently accepting bad config.
     *
     * Checks (long arithmetic with overflow guard — every value MUST be a positive long):
     *   1. connectMillis > 0
     *   2. shortReadMillis > 0
     *   3. workspaceReadMillis > 0
     *   4. longReadMillis > 0
     *   5. maxTaskTimeoutMillis > 0
     *   6. queuePrepareMarginMillis > 0 (margin must be strictly positive — zero margin
     *      would silently allow long-read == max-task-timeout, defeating the budget proof)
     *   7. poolMaxTotal > 0、poolMaxPerRoute > 0、poolValidateAfterInactivityMillis > 0
     *      （连接池三参数）
     *   8. shortReadMillis < workspaceReadMillis < archiveReadMillis < longReadMillis
     *      （四档严格递增；归档默认 10 分钟，介于工作区与长任务之间）
     *   9. longReadMillis >= maxTaskTimeoutMillis + queuePrepareMarginMillis (with overflow guard)
     */
    public static void validateTimeoutConfiguration(
            long connectMillis, long shortReadMillis, long workspaceReadMillis, long longReadMillis,
            long maxTaskTimeoutMillis, long queuePrepareMarginMillis,
            long poolMaxTotal, long poolMaxPerRoute, long poolValidateAfterInactivityMillis
    ) {
        validateTimeoutConfiguration(connectMillis, shortReadMillis, workspaceReadMillis,
                600000L, longReadMillis, maxTaskTimeoutMillis, queuePrepareMarginMillis,
                poolMaxTotal, poolMaxPerRoute, poolValidateAfterInactivityMillis);
    }

    public static void validateTimeoutConfiguration(
            long connectMillis, long shortReadMillis, long workspaceReadMillis,
            long archiveReadMillis, long longReadMillis,
            long maxTaskTimeoutMillis, long queuePrepareMarginMillis,
            long poolMaxTotal, long poolMaxPerRoute, long poolValidateAfterInactivityMillis
    ) {
        if (connectMillis <= 0) {
            throw new IllegalArgumentException(
                    "sandbox.service.connect-timeout-millis must be > 0, got " + connectMillis);
        }
        if (shortReadMillis <= 0) {
            throw new IllegalArgumentException(
                    "sandbox.service.short-read-timeout-millis must be > 0, got " + shortReadMillis);
        }
        if (workspaceReadMillis <= 0) {
            throw new IllegalArgumentException(
                    "sandbox.service.workspace-read-timeout-millis must be > 0, got "
                            + workspaceReadMillis);
        }
        if (archiveReadMillis <= 0) {
            throw new IllegalArgumentException(
                    "sandbox.service.archive-read-timeout-millis must be > 0, got "
                            + archiveReadMillis);
        }
        if (longReadMillis <= 0) {
            throw new IllegalArgumentException(
                    "sandbox.service.long-read-timeout-millis must be > 0, got " + longReadMillis);
        }
        if (maxTaskTimeoutMillis <= 0) {
            throw new IllegalArgumentException(
                    "sandbox.service.max-task-timeout-millis must be > 0, got " + maxTaskTimeoutMillis);
        }
        if (queuePrepareMarginMillis <= 0) {
            throw new IllegalArgumentException(
                    "sandbox.service.queue-prepare-margin-millis must be > 0, got "
                            + queuePrepareMarginMillis);
        }
        if (poolMaxTotal <= 0) {
            throw new IllegalArgumentException(
                    "sandbox.service.pool-max-total must be > 0, got " + poolMaxTotal);
        }
        if (poolMaxPerRoute <= 0) {
            throw new IllegalArgumentException(
                    "sandbox.service.pool-max-per-route must be > 0, got " + poolMaxPerRoute);
        }
        if (poolValidateAfterInactivityMillis <= 0) {
            throw new IllegalArgumentException(
                    "sandbox.service.pool-validate-after-inactivity-millis must be > 0, got "
                            + poolValidateAfterInactivityMillis);
        }
        if (shortReadMillis >= workspaceReadMillis) {
            throw new IllegalArgumentException(
                    "sandbox.service.short-read-timeout-millis (" + shortReadMillis
                            + ") must be strictly less than workspace-read-timeout-millis ("
                            + workspaceReadMillis + ")");
        }
        if (workspaceReadMillis >= archiveReadMillis) {
            throw new IllegalArgumentException(
                    "sandbox.service.workspace-read-timeout-millis (" + workspaceReadMillis
                            + ") must be strictly less than archive-read-timeout-millis ("
                            + archiveReadMillis + ")");
        }
        if (archiveReadMillis >= longReadMillis) {
            throw new IllegalArgumentException(
                    "sandbox.service.archive-read-timeout-millis (" + archiveReadMillis
                            + ") must be strictly less than long-read-timeout-millis ("
                            + longReadMillis + ")");
        }
        // Overflow-safe addition: if maxTaskTimeoutMillis + margin overflows, the config is
        // clearly absurd; reject without computing the wrapped sum.
        if (maxTaskTimeoutMillis > Long.MAX_VALUE - queuePrepareMarginMillis) {
            throw new IllegalArgumentException(
                    "sandbox.service.max-task-timeout-millis + queue-prepare-margin-millis overflow: "
                            + maxTaskTimeoutMillis + " + " + queuePrepareMarginMillis);
        }
        long requiredLongRead = maxTaskTimeoutMillis + queuePrepareMarginMillis;
        if (longReadMillis < requiredLongRead) {
            throw new IllegalArgumentException(
                    "sandbox.service.long-read-timeout-millis (" + longReadMillis
                            + ") must be >= max-task-timeout-millis + queue-prepare-margin-millis ("
                            + maxTaskTimeoutMillis + " + " + queuePrepareMarginMillis
                            + " = " + requiredLongRead + ")");
        }
    }

    /**
     * 三个客户端共享同一个池化连接管理器（连接复用的物理载体），只有
     * 读超时不同；连接超时与池租借超时三者一致。
     *
     * 实现说明：Spring 6.1 的 HttpComponentsClientHttpRequestFactory 只有
     * connect / connectionRequest 两档工厂级超时，没有 setReadTimeout（那是
     * Spring 6.2 才加的），读超时必须由 httpclient5 自己的 RequestConfig
     * （responseTimeout）携带。因此这里为每个客户端构建一个 CloseableHttpClient，
     * 它们都挂到同一个共享池上（setConnectionManagerShared(true)：client 关闭时
     * 不连带关闭共享池，池的生命周期归连接池 bean 自己管理）。
     */
    private static RestTemplate buildRestTemplate(
            PoolingHttpClientConnectionManager connectionManager, long connectMillis, long readMillis) {
        CloseableHttpClient httpClient = HttpClients.custom()
                .setConnectionManager(connectionManager)
                .setConnectionManagerShared(true)
                .setDefaultRequestConfig(RequestConfig.custom()
                        .setConnectTimeout(Timeout.ofMilliseconds(connectMillis))
                        .setConnectionRequestTimeout(Timeout.ofMilliseconds(CONNECTION_LEASE_TIMEOUT_MILLIS))
                        .setResponseTimeout(Timeout.ofMilliseconds(readMillis))
                        .build())
                .build();
        return new RestTemplate(new HttpComponentsClientHttpRequestFactory(httpClient));
    }
}
