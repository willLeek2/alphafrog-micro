package world.willfrog.alphafrogmicro.common.fetchconfig;

/**
 * 抓取任务控制面的 28 项热配置快照（对应 Nacos 配置 {@code admin-fetch.json} 的 28 个下划线配置键）。
 *
 * <p>本类是一个不可变 record：创建之后所有字段都不能再修改，可以安全地在多个线程之间共享。
 * 读取配置文件、逐字段校验允许范围和回退默认值的逻辑都在 {@link AdminFetchConfig} 里；
 * 本类只负责保存「已经校验通过的一组生效值」。</p>
 *
 * <p><b>访问方法命名：</b>按实现契约，主访问方法是不带 {@code get} 前缀的驼峰形式
 * （例如 {@link #workerThreads()}、{@link #leaseTtlSeconds()}），与配置键一一对应：
 * {@code worker_threads} 对应 {@code workerThreads()}。为了兼容习惯 JavaBean 写法的调用方，
 * 同时提供 {@code getWorkerThreads()}、{@code getLeaseTtlSeconds()} 等别名方法，
 * 它们返回的值与主访问方法完全一致。</p>
 *
 * <p>默认值取自实现细节文档（{@code impl.md}）第四节配置表，以及负责人 2026-12-19 补充裁定的
 * 4 个新增配置键（请求超时和三个错误摘要截断长度）；28 项都是整数。</p>
 */
public record AdminFetchSettings(
        int workerThreads,
        int taskIntervalMs,
        int maxLeafTasks,
        int maxRuntimeSeconds,
        int maxPages,
        int maxItems,
        int maxConcurrentRequests,
        int maxResponseBytes,
        int logMaxChars,
        int retryMaxAttempts,
        int retryInitialDelaySeconds,
        int consecutiveFailureThreshold,
        int totalFailureThreshold,
        int userRunningJobLimit,
        int debugRequestTtlHours,
        int debugRequestMaxEntries,
        int debugRequestMaxBytes,
        int previewLimit,
        int leaseTtlSeconds,
        int leaseRenewIntervalSeconds,
        int heartbeatWritebackIntervalSeconds,
        int leaseScanIntervalSeconds,
        int pendingScanIntervalSeconds,
        int retryScanIntervalSeconds,
        int requestTimeoutSeconds,
        int upstreamErrorMaxChars,
        int errorSummaryMaxChars,
        int requestParamsSummaryMaxChars
) {

    /** 工作线程数（配置键 {@code worker_threads}）默认值。 */
    public static final int DEFAULT_WORKER_THREADS = 4;

    /** 任务间隔（配置键 {@code task_interval_ms}）默认值，单位毫秒。 */
    public static final int DEFAULT_TASK_INTERVAL_MS = 200;

    /** 单个批次叶子任务上限（配置键 {@code max_leaf_tasks}）默认值。 */
    public static final int DEFAULT_MAX_LEAF_TASKS = 5000;

    /** 总运行时长上限（配置键 {@code max_runtime_seconds}）默认值，单位秒。 */
    public static final int DEFAULT_MAX_RUNTIME_SECONDS = 1800;

    /** 页数上限（配置键 {@code max_pages}）默认值。 */
    public static final int DEFAULT_MAX_PAGES = 1000;

    /** 条数上限（配置键 {@code max_items}）默认值。 */
    public static final int DEFAULT_MAX_ITEMS = 200000;

    /** 并发请求上限（配置键 {@code max_concurrent_requests}）默认值。 */
    public static final int DEFAULT_MAX_CONCURRENT_REQUESTS = 2;

    /** 响应体大小上限（配置键 {@code max_response_bytes}）默认值，单位字节。 */
    public static final int DEFAULT_MAX_RESPONSE_BYTES = 5242880;

    /** 日志截断长度（配置键 {@code log_max_chars}）默认值，单位字符。 */
    public static final int DEFAULT_LOG_MAX_CHARS = 8000;

    /** 瞬时错误自动重试次数（配置键 {@code retry_max_attempts}）默认值。 */
    public static final int DEFAULT_RETRY_MAX_ATTEMPTS = 2;

    /** 首次重试等待时间（配置键 {@code retry_initial_delay_seconds}）默认值，单位秒。 */
    public static final int DEFAULT_RETRY_INITIAL_DELAY_SECONDS = 10;

    /** 连续失败阈值（配置键 {@code consecutive_failure_threshold}）默认值。 */
    public static final int DEFAULT_CONSECUTIVE_FAILURE_THRESHOLD = 5;

    /** 失败总数阈值（配置键 {@code total_failure_threshold}）默认值。 */
    public static final int DEFAULT_TOTAL_FAILURE_THRESHOLD = 20;

    /** 按用户并发配额（配置键 {@code user_running_job_limit}）默认值。 */
    public static final int DEFAULT_USER_RUNNING_JOB_LIMIT = 3;

    /** 失败调试请求保留时长（配置键 {@code debug_request_ttl_hours}）默认值，单位小时。 */
    public static final int DEFAULT_DEBUG_REQUEST_TTL_HOURS = 12;

    /** 失败调试请求最多条数（配置键 {@code debug_request_max_entries}）默认值。 */
    public static final int DEFAULT_DEBUG_REQUEST_MAX_ENTRIES = 100;

    /** 失败调试请求最大体积（配置键 {@code debug_request_max_bytes}）默认值，单位字节。 */
    public static final int DEFAULT_DEBUG_REQUEST_MAX_BYTES = 262144;

    /** 批次详情预览条数（配置键 {@code preview_limit}）默认值。 */
    public static final int DEFAULT_PREVIEW_LIMIT = 20;

    /** 租约有效期（配置键 {@code lease_ttl_seconds}）默认值，单位秒。 */
    public static final int DEFAULT_LEASE_TTL_SECONDS = 60;

    /** 心跳续期间隔（配置键 {@code lease_renew_interval_seconds}）默认值，单位秒。 */
    public static final int DEFAULT_LEASE_RENEW_INTERVAL_SECONDS = 15;

    /** 心跳时间写回尝试行间隔（配置键 {@code heartbeat_writeback_interval_seconds}）默认值，单位秒。 */
    public static final int DEFAULT_HEARTBEAT_WRITEBACK_INTERVAL_SECONDS = 30;

    /** 租约过期扫描周期（配置键 {@code lease_scan_interval_seconds}）默认值，单位秒。 */
    public static final int DEFAULT_LEASE_SCAN_INTERVAL_SECONDS = 30;

    /** 网关重启后扫描待派发任务周期（配置键 {@code pending_scan_interval_seconds}）默认值，单位秒。 */
    public static final int DEFAULT_PENDING_SCAN_INTERVAL_SECONDS = 30;

    /** 自动重试扫描周期（配置键 {@code retry_scan_interval_seconds}）默认值，单位秒。 */
    public static final int DEFAULT_RETRY_SCAN_INTERVAL_SECONDS = 10;

    /** 单次上游请求超时时间（配置键 {@code request_timeout_seconds}）默认值，单位秒；默认等于总运行时长上限。 */
    public static final int DEFAULT_REQUEST_TIMEOUT_SECONDS = 1800;

    /** 上游错误信息截断长度（配置键 {@code upstream_error_max_chars}）默认值，单位字符。 */
    public static final int DEFAULT_UPSTREAM_ERROR_MAX_CHARS = 4000;

    /** 错误摘要截断长度（配置键 {@code error_summary_max_chars}）默认值，单位字符。 */
    public static final int DEFAULT_ERROR_SUMMARY_MAX_CHARS = 500;

    /** 请求参数摘要截断长度（配置键 {@code request_params_summary_max_chars}）默认值，单位字符。 */
    public static final int DEFAULT_REQUEST_PARAMS_SUMMARY_MAX_CHARS = 2000;

    /** 全部 28 项都取默认值的共享实例。 */
    public static final AdminFetchSettings DEFAULT = new AdminFetchSettings(
            DEFAULT_WORKER_THREADS,
            DEFAULT_TASK_INTERVAL_MS,
            DEFAULT_MAX_LEAF_TASKS,
            DEFAULT_MAX_RUNTIME_SECONDS,
            DEFAULT_MAX_PAGES,
            DEFAULT_MAX_ITEMS,
            DEFAULT_MAX_CONCURRENT_REQUESTS,
            DEFAULT_MAX_RESPONSE_BYTES,
            DEFAULT_LOG_MAX_CHARS,
            DEFAULT_RETRY_MAX_ATTEMPTS,
            DEFAULT_RETRY_INITIAL_DELAY_SECONDS,
            DEFAULT_CONSECUTIVE_FAILURE_THRESHOLD,
            DEFAULT_TOTAL_FAILURE_THRESHOLD,
            DEFAULT_USER_RUNNING_JOB_LIMIT,
            DEFAULT_DEBUG_REQUEST_TTL_HOURS,
            DEFAULT_DEBUG_REQUEST_MAX_ENTRIES,
            DEFAULT_DEBUG_REQUEST_MAX_BYTES,
            DEFAULT_PREVIEW_LIMIT,
            DEFAULT_LEASE_TTL_SECONDS,
            DEFAULT_LEASE_RENEW_INTERVAL_SECONDS,
            DEFAULT_HEARTBEAT_WRITEBACK_INTERVAL_SECONDS,
            DEFAULT_LEASE_SCAN_INTERVAL_SECONDS,
            DEFAULT_PENDING_SCAN_INTERVAL_SECONDS,
            DEFAULT_RETRY_SCAN_INTERVAL_SECONDS,
            DEFAULT_REQUEST_TIMEOUT_SECONDS,
            DEFAULT_UPSTREAM_ERROR_MAX_CHARS,
            DEFAULT_ERROR_SUMMARY_MAX_CHARS,
            DEFAULT_REQUEST_PARAMS_SUMMARY_MAX_CHARS
    );

    /** 返回全部 28 项都取默认值的实例（等同于 {@link #DEFAULT}）。 */
    public static AdminFetchSettings defaults() {
        return DEFAULT;
    }

    /** JavaBean 风格别名，与 {@link #workerThreads()} 返回同一个值。 */
    public int getWorkerThreads() {
        return workerThreads;
    }

    /** JavaBean 风格别名，与 {@link #taskIntervalMs()} 返回同一个值。 */
    public int getTaskIntervalMs() {
        return taskIntervalMs;
    }

    /** JavaBean 风格别名，与 {@link #maxLeafTasks()} 返回同一个值。 */
    public int getMaxLeafTasks() {
        return maxLeafTasks;
    }

    /** JavaBean 风格别名，与 {@link #maxRuntimeSeconds()} 返回同一个值。 */
    public int getMaxRuntimeSeconds() {
        return maxRuntimeSeconds;
    }

    /** JavaBean 风格别名，与 {@link #maxPages()} 返回同一个值。 */
    public int getMaxPages() {
        return maxPages;
    }

    /** JavaBean 风格别名，与 {@link #maxItems()} 返回同一个值。 */
    public int getMaxItems() {
        return maxItems;
    }

    /** JavaBean 风格别名，与 {@link #maxConcurrentRequests()} 返回同一个值。 */
    public int getMaxConcurrentRequests() {
        return maxConcurrentRequests;
    }

    /** JavaBean 风格别名，与 {@link #maxResponseBytes()} 返回同一个值。 */
    public int getMaxResponseBytes() {
        return maxResponseBytes;
    }

    /** JavaBean 风格别名，与 {@link #logMaxChars()} 返回同一个值。 */
    public int getLogMaxChars() {
        return logMaxChars;
    }

    /** JavaBean 风格别名，与 {@link #retryMaxAttempts()} 返回同一个值。 */
    public int getRetryMaxAttempts() {
        return retryMaxAttempts;
    }

    /** JavaBean 风格别名，与 {@link #retryInitialDelaySeconds()} 返回同一个值。 */
    public int getRetryInitialDelaySeconds() {
        return retryInitialDelaySeconds;
    }

    /** JavaBean 风格别名，与 {@link #consecutiveFailureThreshold()} 返回同一个值。 */
    public int getConsecutiveFailureThreshold() {
        return consecutiveFailureThreshold;
    }

    /** JavaBean 风格别名，与 {@link #totalFailureThreshold()} 返回同一个值。 */
    public int getTotalFailureThreshold() {
        return totalFailureThreshold;
    }

    /** JavaBean 风格别名，与 {@link #userRunningJobLimit()} 返回同一个值。 */
    public int getUserRunningJobLimit() {
        return userRunningJobLimit;
    }

    /** JavaBean 风格别名，与 {@link #debugRequestTtlHours()} 返回同一个值。 */
    public int getDebugRequestTtlHours() {
        return debugRequestTtlHours;
    }

    /** JavaBean 风格别名，与 {@link #debugRequestMaxEntries()} 返回同一个值。 */
    public int getDebugRequestMaxEntries() {
        return debugRequestMaxEntries;
    }

    /** JavaBean 风格别名，与 {@link #debugRequestMaxBytes()} 返回同一个值。 */
    public int getDebugRequestMaxBytes() {
        return debugRequestMaxBytes;
    }

    /** JavaBean 风格别名，与 {@link #previewLimit()} 返回同一个值。 */
    public int getPreviewLimit() {
        return previewLimit;
    }

    /** JavaBean 风格别名，与 {@link #leaseTtlSeconds()} 返回同一个值。 */
    public int getLeaseTtlSeconds() {
        return leaseTtlSeconds;
    }

    /** JavaBean 风格别名，与 {@link #leaseRenewIntervalSeconds()} 返回同一个值。 */
    public int getLeaseRenewIntervalSeconds() {
        return leaseRenewIntervalSeconds;
    }

    /** JavaBean 风格别名，与 {@link #heartbeatWritebackIntervalSeconds()} 返回同一个值。 */
    public int getHeartbeatWritebackIntervalSeconds() {
        return heartbeatWritebackIntervalSeconds;
    }

    /** JavaBean 风格别名，与 {@link #leaseScanIntervalSeconds()} 返回同一个值。 */
    public int getLeaseScanIntervalSeconds() {
        return leaseScanIntervalSeconds;
    }

    /** JavaBean 风格别名，与 {@link #pendingScanIntervalSeconds()} 返回同一个值。 */
    public int getPendingScanIntervalSeconds() {
        return pendingScanIntervalSeconds;
    }

    /** JavaBean 风格别名，与 {@link #retryScanIntervalSeconds()} 返回同一个值。 */
    public int getRetryScanIntervalSeconds() {
        return retryScanIntervalSeconds;
    }

    /** JavaBean 风格别名，与 {@link #requestTimeoutSeconds()} 返回同一个值。 */
    public int getRequestTimeoutSeconds() {
        return requestTimeoutSeconds;
    }

    /** JavaBean 风格别名，与 {@link #upstreamErrorMaxChars()} 返回同一个值。 */
    public int getUpstreamErrorMaxChars() {
        return upstreamErrorMaxChars;
    }

    /** JavaBean 风格别名，与 {@link #errorSummaryMaxChars()} 返回同一个值。 */
    public int getErrorSummaryMaxChars() {
        return errorSummaryMaxChars;
    }

    /** JavaBean 风格别名，与 {@link #requestParamsSummaryMaxChars()} 返回同一个值。 */
    public int getRequestParamsSummaryMaxChars() {
        return requestParamsSummaryMaxChars;
    }
}
