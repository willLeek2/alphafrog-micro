package world.willfrog.alphafrogmicro.common.fetchconfig;

import ch.qos.logback.classic.Level;
import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import world.willfrog.alphafrogmicro.common.config.nacos.NacosMemoryConfigs;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * {@link AdminFetchConfig} 的读取、校验、回退、热更新和告警去重测试。
 *
 * <p>测试用真实的 {@link NacosMemoryConfigs} 内存对象模拟配置中心推送，并用 Logback 的
 * {@code ListAppender} 捕获 {@link AdminFetchConfig} 自己打的 warn 日志来断言告警次数与内容。</p>
 */
class AdminFetchConfigTest {

    private NacosMemoryConfigs memory;
    private AdminFetchConfig config;
    private Logger logger;
    private Level previousLoggerLevel;
    private ListAppender<ILoggingEvent> appender;

    @BeforeEach
    void setUp() {
        memory = new NacosMemoryConfigs();
        config = new AdminFetchConfig(memory);

        logger = (Logger) LoggerFactory.getLogger(AdminFetchConfig.class);
        previousLoggerLevel = logger.getLevel();
        // 无论测试环境默认日志级别是什么，都保证 WARN 能被捕获。
        logger.setLevel(Level.DEBUG);
        appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
    }

    @AfterEach
    void tearDown() {
        logger.detachAppender(appender);
        appender.stop();
        appender.list.clear();
        logger.setLevel(previousLoggerLevel);
    }

    private void put(String json) {
        memory.put(AdminFetchConfig.DATA_ID, json.getBytes(StandardCharsets.UTF_8));
    }

    private int warnCount() {
        return (int) appender.list.stream()
                .filter(event -> event.getLevel() == Level.WARN)
                .count();
    }

    private List<String> warnMessages() {
        return appender.list.stream()
                .filter(event -> event.getLevel() == Level.WARN)
                .map(ILoggingEvent::getFormattedMessage)
                .toList();
    }

    // ==================== 缺失、合法覆盖、边界值 ====================

    @Test
    void missingConfigUsesDefaultsAndWarnsOncePerMissingEpisode() {
        assertEquals(AdminFetchSettings.defaults(), config.current());
        assertEquals(1, warnCount());
        assertTrue(warnMessages().get(0).contains(AdminFetchConfig.DATA_ID));

        // 一直缺失：不再重复告警
        assertEquals(AdminFetchSettings.defaults(), config.current());
        assertEquals(AdminFetchSettings.defaults(), config.current());
        assertEquals(1, warnCount());

        // 配置出现（合法的空对象）：不额外告警
        put("{}");
        assertEquals(AdminFetchSettings.defaults(), config.current());
        assertEquals(1, warnCount());

        // 配置消失：可以重新提醒一次
        memory.remove(AdminFetchConfig.DATA_ID);
        assertEquals(AdminFetchSettings.defaults(), config.current());
        assertEquals(2, warnCount());
        config.current();
        config.current();
        assertEquals(2, warnCount());
    }

    @Test
    void validJsonOverridesListedFieldsAndKeepsOthersDefault() {
        put("""
                {
                  "worker_threads": 8,
                  "max_leaf_tasks": 100,
                  "max_pages": 500,
                  "max_items": 12345,
                  "retry_max_attempts": 0,
                  "lease_ttl_seconds": 120,
                  "lease_renew_interval_seconds": 30,
                  "preview_limit": 50,
                  "request_timeout_seconds": 600,
                  "upstream_error_max_chars": 8000,
                  "error_summary_max_chars": 1000,
                  "request_params_summary_max_chars": 4000
                }
                """);

        AdminFetchSettings settings = config.current();
        assertEquals(8, settings.workerThreads());
        assertEquals(100, settings.maxLeafTasks());
        assertEquals(500, settings.maxPages());
        assertEquals(12345, settings.maxItems());
        assertEquals(0, settings.retryMaxAttempts());
        assertEquals(120, settings.leaseTtlSeconds());
        assertEquals(30, settings.leaseRenewIntervalSeconds());
        assertEquals(50, settings.previewLimit());
        assertEquals(600, settings.requestTimeoutSeconds());
        assertEquals(8000, settings.upstreamErrorMaxChars());
        assertEquals(1000, settings.errorSummaryMaxChars());
        assertEquals(4000, settings.requestParamsSummaryMaxChars());

        // 未出现在 JSON 里的字段保持默认值
        assertEquals(AdminFetchSettings.DEFAULT_TASK_INTERVAL_MS, settings.taskIntervalMs());
        assertEquals(AdminFetchSettings.DEFAULT_MAX_RUNTIME_SECONDS, settings.maxRuntimeSeconds());
        assertEquals(AdminFetchSettings.DEFAULT_LOG_MAX_CHARS, settings.logMaxChars());
        assertEquals(AdminFetchSettings.DEFAULT_LEASE_SCAN_INTERVAL_SECONDS, settings.leaseScanIntervalSeconds());

        assertEquals(0, warnCount());
    }

    @Test
    void boundaryMinValuesAreAccepted() {
        put("""
                {
                  "worker_threads": 1,
                  "task_interval_ms": 0,
                  "max_leaf_tasks": 1,
                  "max_runtime_seconds": 60,
                  "max_pages": 1,
                  "max_items": 1,
                  "max_concurrent_requests": 1,
                  "max_response_bytes": 1024,
                  "log_max_chars": 1000,
                  "retry_max_attempts": 0,
                  "retry_initial_delay_seconds": 1,
                  "consecutive_failure_threshold": 1,
                  "total_failure_threshold": 1,
                  "user_running_job_limit": 1,
                  "debug_request_ttl_hours": 1,
                  "debug_request_max_entries": 1,
                  "debug_request_max_bytes": 1024,
                  "preview_limit": 1,
                  "lease_ttl_seconds": 10,
                  "lease_renew_interval_seconds": 1,
                  "heartbeat_writeback_interval_seconds": 1,
                  "lease_scan_interval_seconds": 5,
                  "pending_scan_interval_seconds": 5,
                  "retry_scan_interval_seconds": 1,
                  "request_timeout_seconds": 1,
                  "upstream_error_max_chars": 100,
                  "error_summary_max_chars": 50,
                  "request_params_summary_max_chars": 100
                }
                """);

        AdminFetchSettings settings = config.current();
        assertEquals(1, settings.workerThreads());
        assertEquals(0, settings.taskIntervalMs());
        assertEquals(1, settings.maxLeafTasks());
        assertEquals(60, settings.maxRuntimeSeconds());
        assertEquals(1, settings.maxPages());
        assertEquals(1, settings.maxItems());
        assertEquals(1, settings.maxConcurrentRequests());
        assertEquals(1024, settings.maxResponseBytes());
        assertEquals(1000, settings.logMaxChars());
        assertEquals(0, settings.retryMaxAttempts());
        assertEquals(1, settings.retryInitialDelaySeconds());
        assertEquals(1, settings.consecutiveFailureThreshold());
        assertEquals(1, settings.totalFailureThreshold());
        assertEquals(1, settings.userRunningJobLimit());
        assertEquals(1, settings.debugRequestTtlHours());
        assertEquals(1, settings.debugRequestMaxEntries());
        assertEquals(1024, settings.debugRequestMaxBytes());
        assertEquals(1, settings.previewLimit());
        assertEquals(10, settings.leaseTtlSeconds());
        assertEquals(1, settings.leaseRenewIntervalSeconds());
        assertEquals(1, settings.heartbeatWritebackIntervalSeconds());
        assertEquals(5, settings.leaseScanIntervalSeconds());
        assertEquals(5, settings.pendingScanIntervalSeconds());
        assertEquals(1, settings.retryScanIntervalSeconds());
        assertEquals(1, settings.requestTimeoutSeconds());
        assertEquals(100, settings.upstreamErrorMaxChars());
        assertEquals(50, settings.errorSummaryMaxChars());
        assertEquals(100, settings.requestParamsSummaryMaxChars());
        assertEquals(0, warnCount());
    }

    @Test
    void boundaryMaxValuesAreAccepted() {
        put("""
                {
                  "worker_threads": 20,
                  "task_interval_ms": 5000,
                  "max_leaf_tasks": 5000,
                  "max_runtime_seconds": 86400,
                  "max_pages": 10000,
                  "max_items": 1000000,
                  "max_concurrent_requests": 8,
                  "max_response_bytes": 52428800,
                  "log_max_chars": 100000,
                  "retry_max_attempts": 5,
                  "retry_initial_delay_seconds": 300,
                  "consecutive_failure_threshold": 100,
                  "total_failure_threshold": 1000,
                  "user_running_job_limit": 50,
                  "debug_request_ttl_hours": 168,
                  "debug_request_max_entries": 10000,
                  "debug_request_max_bytes": 10485760,
                  "preview_limit": 100,
                  "lease_ttl_seconds": 600,
                  "lease_renew_interval_seconds": 300,
                  "heartbeat_writeback_interval_seconds": 600,
                  "lease_scan_interval_seconds": 600,
                  "pending_scan_interval_seconds": 600,
                  "retry_scan_interval_seconds": 300,
                  "request_timeout_seconds": 86400,
                  "upstream_error_max_chars": 20000,
                  "error_summary_max_chars": 5000,
                  "request_params_summary_max_chars": 10000
                }
                """);

        AdminFetchSettings settings = config.current();
        assertEquals(20, settings.workerThreads());
        assertEquals(5000, settings.taskIntervalMs());
        assertEquals(5000, settings.maxLeafTasks());
        assertEquals(86400, settings.maxRuntimeSeconds());
        assertEquals(10000, settings.maxPages());
        assertEquals(1000000, settings.maxItems());
        assertEquals(8, settings.maxConcurrentRequests());
        assertEquals(52428800, settings.maxResponseBytes());
        assertEquals(100000, settings.logMaxChars());
        assertEquals(5, settings.retryMaxAttempts());
        assertEquals(300, settings.retryInitialDelaySeconds());
        assertEquals(100, settings.consecutiveFailureThreshold());
        assertEquals(1000, settings.totalFailureThreshold());
        assertEquals(50, settings.userRunningJobLimit());
        assertEquals(168, settings.debugRequestTtlHours());
        assertEquals(10000, settings.debugRequestMaxEntries());
        assertEquals(10485760, settings.debugRequestMaxBytes());
        assertEquals(100, settings.previewLimit());
        assertEquals(600, settings.leaseTtlSeconds());
        assertEquals(300, settings.leaseRenewIntervalSeconds());
        assertEquals(600, settings.heartbeatWritebackIntervalSeconds());
        assertEquals(600, settings.leaseScanIntervalSeconds());
        assertEquals(600, settings.pendingScanIntervalSeconds());
        assertEquals(300, settings.retryScanIntervalSeconds());
        assertEquals(86400, settings.requestTimeoutSeconds());
        assertEquals(20000, settings.upstreamErrorMaxChars());
        assertEquals(5000, settings.errorSummaryMaxChars());
        assertEquals(10000, settings.requestParamsSummaryMaxChars());
        assertEquals(0, warnCount());
    }

    // ==================== 未知字段、缺失字段、逐字段非法 ====================

    @Test
    void unknownFieldsAndWrongCaseKeysAreIgnoredAndMissingFieldsUseDefaults() {
        put("""
                {
                  "unknown_field": 123,
                  "Worker_Threads": 7,
                  "workerThreads": 9,
                  "max_pages": 123
                }
                """);

        AdminFetchSettings settings = config.current();
        assertEquals(123, settings.maxPages());
        // 只认下划线键名；驼峰写法和别的字段都被当作未知字段忽略
        assertEquals(AdminFetchSettings.DEFAULT_WORKER_THREADS, settings.workerThreads());
        assertEquals(AdminFetchSettings.DEFAULT_TASK_INTERVAL_MS, settings.taskIntervalMs());
        assertEquals(AdminFetchSettings.DEFAULT_PREVIEW_LIMIT, settings.previewLimit());
        assertEquals(AdminFetchSettings.DEFAULT_LEASE_TTL_SECONDS, settings.leaseTtlSeconds());
        assertEquals(0, warnCount());
    }

    @Test
    void invalidFieldsFallBackIndividuallyAndKeepValidFields() {
        put("""
                {
                  "worker_threads": "8",
                  "task_interval_ms": 4.5,
                  "max_leaf_tasks": 0,
                  "max_runtime_seconds": 86401,
                  "max_pages": true,
                  "max_items": null,
                  "max_concurrent_requests": [2],
                  "max_response_bytes": {"v": 1},
                  "log_max_chars": 999,
                  "retry_max_attempts": 6,
                  "retry_initial_delay_seconds": 9999999999999,
                  "consecutive_failure_threshold": 7,
                  "preview_limit": 30
                }
                """);

        AdminFetchSettings settings = config.current();

        // 11 个非法字段各自回退默认值
        assertEquals(AdminFetchSettings.DEFAULT_WORKER_THREADS, settings.workerThreads());
        assertEquals(AdminFetchSettings.DEFAULT_TASK_INTERVAL_MS, settings.taskIntervalMs());
        assertEquals(AdminFetchSettings.DEFAULT_MAX_LEAF_TASKS, settings.maxLeafTasks());
        assertEquals(AdminFetchSettings.DEFAULT_MAX_RUNTIME_SECONDS, settings.maxRuntimeSeconds());
        assertEquals(AdminFetchSettings.DEFAULT_MAX_PAGES, settings.maxPages());
        assertEquals(AdminFetchSettings.DEFAULT_MAX_ITEMS, settings.maxItems());
        assertEquals(AdminFetchSettings.DEFAULT_MAX_CONCURRENT_REQUESTS, settings.maxConcurrentRequests());
        assertEquals(AdminFetchSettings.DEFAULT_MAX_RESPONSE_BYTES, settings.maxResponseBytes());
        assertEquals(AdminFetchSettings.DEFAULT_LOG_MAX_CHARS, settings.logMaxChars());
        assertEquals(AdminFetchSettings.DEFAULT_RETRY_MAX_ATTEMPTS, settings.retryMaxAttempts());
        assertEquals(AdminFetchSettings.DEFAULT_RETRY_INITIAL_DELAY_SECONDS, settings.retryInitialDelaySeconds());

        // 同一份 JSON 里的合法字段照常生效
        assertEquals(7, settings.consecutiveFailureThreshold());
        assertEquals(30, settings.previewLimit());

        List<String> invalidKeys = List.of(
                "worker_threads",
                "task_interval_ms",
                "max_leaf_tasks",
                "max_runtime_seconds",
                "max_pages",
                "max_items",
                "max_concurrent_requests",
                "max_response_bytes",
                "log_max_chars",
                "retry_max_attempts",
                "retry_initial_delay_seconds"
        );
        assertEquals(invalidKeys.size(), warnCount());
        List<String> messages = warnMessages();
        for (String key : invalidKeys) {
            assertTrue(messages.stream().anyMatch(message -> message.contains(key)),
                    "应有一条告警提到字段 " + key + "，实际告警：" + messages);
        }
        // 告警里写明实际值和允许范围
        assertTrue(messages.stream().anyMatch(message ->
                message.contains("worker_threads") && message.contains("\"8\"") && message.contains("1 到 20")),
                "类型非法告警应包含字段名、实际值和范围：" + messages);
        assertTrue(messages.stream().anyMatch(message ->
                message.contains("max_leaf_tasks") && message.contains("0") && message.contains("1 到 5000")),
                "越界告警应包含字段名、实际值和范围：" + messages);

        // 同一份字节再次读取：命中缓存，不重复告警
        AdminFetchSettings again = config.current();
        assertSame(settings, again);
        assertEquals(invalidKeys.size(), warnCount());
    }

    @Test
    void newConfigKeysInvalidValuesFallBackIndividually() {
        // 4 个新增键各自给出越界/类型错误的值，同时带一个合法字段验证互不影响。
        put("""
                {
                  "request_timeout_seconds": 0,
                  "upstream_error_max_chars": 20001,
                  "error_summary_max_chars": 49,
                  "request_params_summary_max_chars": "2000",
                  "worker_threads": 6
                }
                """);

        AdminFetchSettings settings = config.current();
        assertEquals(AdminFetchSettings.DEFAULT_REQUEST_TIMEOUT_SECONDS, settings.requestTimeoutSeconds());
        assertEquals(AdminFetchSettings.DEFAULT_UPSTREAM_ERROR_MAX_CHARS, settings.upstreamErrorMaxChars());
        assertEquals(AdminFetchSettings.DEFAULT_ERROR_SUMMARY_MAX_CHARS, settings.errorSummaryMaxChars());
        assertEquals(AdminFetchSettings.DEFAULT_REQUEST_PARAMS_SUMMARY_MAX_CHARS, settings.requestParamsSummaryMaxChars());
        assertEquals(6, settings.workerThreads());
        assertEquals(4, warnCount());

        List<String> messages = warnMessages();
        for (String key : List.of(
                "request_timeout_seconds",
                "upstream_error_max_chars",
                "error_summary_max_chars",
                "request_params_summary_max_chars")) {
            assertTrue(messages.stream().anyMatch(message -> message.contains(key)),
                    "应有一条告警提到字段 " + key + "，实际告警：" + messages);
        }
        assertTrue(messages.stream().anyMatch(message ->
                message.contains("request_timeout_seconds") && message.contains("1 到 86400")));
        assertTrue(messages.stream().anyMatch(message ->
                message.contains("upstream_error_max_chars") && message.contains("100 到 20000")));
        assertTrue(messages.stream().anyMatch(message ->
                message.contains("error_summary_max_chars") && message.contains("50 到 5000")));
        assertTrue(messages.stream().anyMatch(message ->
                message.contains("request_params_summary_max_chars") && message.contains("100 到 10000")));

        // 换一份新的坏字节，覆盖另一侧边界：全部回退默认值，各再告警一次。
        put("""
                {
                  "request_timeout_seconds": 86401,
                  "upstream_error_max_chars": 99,
                  "error_summary_max_chars": 5001,
                  "request_params_summary_max_chars": 10001
                }
                """);
        settings = config.current();
        assertEquals(AdminFetchSettings.DEFAULT_REQUEST_TIMEOUT_SECONDS, settings.requestTimeoutSeconds());
        assertEquals(AdminFetchSettings.DEFAULT_UPSTREAM_ERROR_MAX_CHARS, settings.upstreamErrorMaxChars());
        assertEquals(AdminFetchSettings.DEFAULT_ERROR_SUMMARY_MAX_CHARS, settings.errorSummaryMaxChars());
        assertEquals(AdminFetchSettings.DEFAULT_REQUEST_PARAMS_SUMMARY_MAX_CHARS, settings.requestParamsSummaryMaxChars());
        assertEquals(8, warnCount());

        // 同一份字节重复读取不重复告警
        config.current();
        assertEquals(8, warnCount());
    }

    // ==================== 整份 JSON 非法 ====================

    @Test
    void malformedJsonAndNonObjectRootFallBackToDefaults() {
        put("{not-json");
        assertEquals(AdminFetchSettings.defaults(), config.current());
        assertEquals(1, warnCount());

        // 根对象后面跟着多余内容，也算非法 JSON
        put("{\"max_pages\": 10} trailing");
        assertEquals(AdminFetchSettings.defaults(), config.current());
        assertEquals(2, warnCount());

        put("[]");
        assertEquals(AdminFetchSettings.defaults(), config.current());
        assertEquals(3, warnCount());

        put("null");
        assertEquals(AdminFetchSettings.defaults(), config.current());
        assertEquals(4, warnCount());

        put("\"text\"");
        assertEquals(AdminFetchSettings.defaults(), config.current());
        assertEquals(5, warnCount());

        put("   ");
        assertEquals(AdminFetchSettings.defaults(), config.current());
        assertEquals(6, warnCount());

        memory.put(AdminFetchConfig.DATA_ID, new byte[0]);
        assertEquals(AdminFetchSettings.defaults(), config.current());
        assertEquals(7, warnCount());

        assertTrue(warnMessages().stream().allMatch(message -> message.contains(AdminFetchConfig.DATA_ID)));
    }

    // ==================== 租约续期与有效期规则 ====================

    @Test
    void leaseRenewGreaterThanOrEqualToTtlFallsBackToDefaultRenew() {
        put("{\"lease_ttl_seconds\": 60, \"lease_renew_interval_seconds\": 90}");
        AdminFetchSettings settings = config.current();
        assertEquals(60, settings.leaseTtlSeconds());
        assertEquals(15, settings.leaseRenewIntervalSeconds());
        assertEquals(1, warnCount());
        assertTrue(warnMessages().get(0).contains("lease_renew_interval_seconds"));
        assertTrue(warnMessages().get(0).contains("lease_ttl_seconds"));

        // 相等也违反「续期间隔必须小于租约有效期」
        put("{\"lease_ttl_seconds\": 60, \"lease_renew_interval_seconds\": 60}");
        settings = config.current();
        assertEquals(60, settings.leaseTtlSeconds());
        assertEquals(15, settings.leaseRenewIntervalSeconds());
        assertEquals(2, warnCount());

        // 只配续期间隔 90（租约有效期取默认 60）：同样回退默认 15
        put("{\"lease_renew_interval_seconds\": 90}");
        settings = config.current();
        assertEquals(60, settings.leaseTtlSeconds());
        assertEquals(15, settings.leaseRenewIntervalSeconds());
        assertEquals(3, warnCount());
    }

    @Test
    void leaseTtlNotLargerThanDefaultRenewTightensRenewToTtlMinusOne() {
        // 租约有效期 10 秒，未配续期间隔（默认 15 秒）：
        // 先按规则回退默认 15 秒，仍不小于 10 秒，再收紧为 10 - 1 = 9 秒，共打两条告警。
        put("{\"lease_ttl_seconds\": 10}");
        AdminFetchSettings settings = config.current();
        assertEquals(10, settings.leaseTtlSeconds());
        assertEquals(9, settings.leaseRenewIntervalSeconds());
        assertEquals(2, warnCount());
        assertTrue(warnMessages().stream().anyMatch(message -> message.contains("收紧为 9 秒")),
                "应有一条告警说明收紧后的值：" + warnMessages());

        // 边界：租约有效期 15 秒，默认续期 15 秒不小于 15 秒，收紧为 14 秒
        put("{\"lease_ttl_seconds\": 15}");
        settings = config.current();
        assertEquals(15, settings.leaseTtlSeconds());
        assertEquals(14, settings.leaseRenewIntervalSeconds());
        assertEquals(4, warnCount());

        // 边界：租约有效期 16 秒，默认续期 15 秒已经小于 16 秒，不再收紧也不告警
        put("{\"lease_ttl_seconds\": 16}");
        settings = config.current();
        assertEquals(16, settings.leaseTtlSeconds());
        assertEquals(15, settings.leaseRenewIntervalSeconds());
        assertEquals(4, warnCount());

        // 显式配了 15 秒的续期间隔但租约有效期只有 10 秒：同样先回退默认 15 再收紧为 9
        put("{\"lease_ttl_seconds\": 10, \"lease_renew_interval_seconds\": 15}");
        settings = config.current();
        assertEquals(10, settings.leaseTtlSeconds());
        assertEquals(9, settings.leaseRenewIntervalSeconds());
        assertEquals(6, warnCount());
    }

    @Test
    void explicitValidLeaseRenewBelowTtlIsKept() {
        put("{\"lease_ttl_seconds\": 10, \"lease_renew_interval_seconds\": 5}");
        AdminFetchSettings settings = config.current();
        assertEquals(10, settings.leaseTtlSeconds());
        assertEquals(5, settings.leaseRenewIntervalSeconds());
        assertEquals(0, warnCount());

        put("{\"lease_ttl_seconds\": 120, \"lease_renew_interval_seconds\": 30}");
        settings = config.current();
        assertEquals(120, settings.leaseTtlSeconds());
        assertEquals(30, settings.leaseRenewIntervalSeconds());
        assertEquals(0, warnCount());
    }

    @Test
    void invalidLeaseTtlFallsBackBeforeLeaseRuleRuns() {
        // 租约有效期 5 越界（允许 10 到 600），先回退默认 60；
        // 续期间隔 70 单字段合法（1 到 300），但对生效的 60 来说不小于 60，按规则回退默认 15。
        put("{\"lease_ttl_seconds\": 5, \"lease_renew_interval_seconds\": 70}");
        AdminFetchSettings settings = config.current();
        assertEquals(60, settings.leaseTtlSeconds());
        assertEquals(15, settings.leaseRenewIntervalSeconds());
        assertEquals(2, warnCount());
        assertTrue(warnMessages().stream().anyMatch(message ->
                message.contains("lease_ttl_seconds") && message.contains("10 到 600")));
        assertTrue(warnMessages().stream().anyMatch(message ->
                message.contains("lease_renew_interval_seconds") && message.contains("70")));
    }

    // ==================== 热更新、缓存与告警去重 ====================

    @Test
    void hotUpdateAppliesNewBytesAndCachesEqualBytes() {
        put("{\"worker_threads\": 6}");
        AdminFetchSettings first = config.current();
        assertEquals(6, first.workerThreads());
        assertEquals(0, warnCount());

        // 相同内容的字节（新数组）命中缓存：直接返回同一个缓存结果
        put("{\"worker_threads\": 6}");
        assertSame(first, config.current());

        // 字节内容变了：重新解析，返回新结果
        put("{\"worker_threads\": 7}");
        AdminFetchSettings second = config.current();
        assertEquals(7, second.workerThreads());
        assertNotSame(first, second);

        // 推一份坏字节：回退默认值并告警一次；重复读取不重复告警
        put("{broken");
        assertEquals(AdminFetchSettings.defaults(), config.current());
        assertEquals(1, warnCount());
        config.current();
        assertEquals(1, warnCount());

        // 再推一份合法字节：恢复生效
        put("{\"worker_threads\": 8}");
        assertEquals(8, config.current().workerThreads());
        assertEquals(1, warnCount());
    }

    @Test
    void sameBadBytesWarnOnlyOnceAndNewBadBytesWarnAgain() {
        put("{\"worker_threads\": 0}");
        config.current();
        config.current();
        config.current();
        assertEquals(1, warnCount());
        assertTrue(warnMessages().get(0).contains("worker_threads"));

        // 内容相同的新字节数组：仍只告警一次
        put("{\"worker_threads\": 0}");
        config.current();
        config.current();
        assertEquals(1, warnCount());

        // 换一份新的坏字节（类型错误）：重新告警一次
        put("{\"worker_threads\": \"not-an-int\"}");
        config.current();
        config.current();
        assertEquals(2, warnCount());
        assertTrue(warnMessages().get(1).contains("worker_threads"));

        // 整份 JSON 非法：同一份只在第一次告警
        put("{bad");
        config.current();
        config.current();
        assertEquals(3, warnCount());

        // 再换一份不同的非法 JSON：再告警一次
        put("[1, 2]");
        config.current();
        config.current();
        assertEquals(4, warnCount());
    }

    @Test
    void leaseRuleWarningIsLoggedOnlyOnceForSameBytes() {
        put("{\"lease_ttl_seconds\": 60, \"lease_renew_interval_seconds\": 90}");
        config.current();
        config.current();
        config.current();
        assertEquals(1, warnCount());
    }

    @Test
    void parseCanBeCalledDirectlyByTests() {
        AdminFetchSettings parsed = config.parse("{\"worker_threads\": 9}".getBytes(StandardCharsets.UTF_8));
        assertEquals(9, parsed.workerThreads());
        assertEquals(0, warnCount());

        AdminFetchSettings invalid = config.parse("{bad".getBytes(StandardCharsets.UTF_8));
        assertEquals(AdminFetchSettings.defaults(), invalid);
        assertEquals(1, warnCount());
    }

    @Test
    void concurrentCurrentCallsReturnConsistentSettings() throws Exception {
        put("{\"worker_threads\": 6, \"max_pages\": 321}");

        int threadCount = 8;
        int callsPerThread = 25;
        ExecutorService pool = Executors.newFixedThreadPool(threadCount);
        try {
            List<Future<AdminFetchSettings>> futures = new ArrayList<>();
            for (int i = 0; i < threadCount * callsPerThread; i++) {
                futures.add(pool.submit(config::current));
            }
            for (Future<AdminFetchSettings> future : futures) {
                AdminFetchSettings settings = future.get(5, TimeUnit.SECONDS);
                assertEquals(6, settings.workerThreads());
                assertEquals(321, settings.maxPages());
            }
        } finally {
            pool.shutdownNow();
        }
        assertEquals(0, warnCount());
    }
}
