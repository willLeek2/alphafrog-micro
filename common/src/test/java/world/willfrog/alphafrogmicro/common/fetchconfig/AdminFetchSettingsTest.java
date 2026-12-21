package world.willfrog.alphafrogmicro.common.fetchconfig;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;

/**
 * {@link AdminFetchSettings} 的默认值、访问方法和 JavaBean 别名测试。
 */
class AdminFetchSettingsTest {

    @Test
    void defaultsMatchConfigTableItemByItem() {
        AdminFetchSettings settings = AdminFetchSettings.defaults();

        assertEquals(4, settings.workerThreads());
        assertEquals(200, settings.taskIntervalMs());
        assertEquals(5000, settings.maxLeafTasks());
        assertEquals(1800, settings.maxRuntimeSeconds());
        assertEquals(1000, settings.maxPages());
        assertEquals(200000, settings.maxItems());
        assertEquals(2, settings.maxConcurrentRequests());
        assertEquals(5242880, settings.maxResponseBytes());
        assertEquals(8000, settings.logMaxChars());
        assertEquals(2, settings.retryMaxAttempts());
        assertEquals(10, settings.retryInitialDelaySeconds());
        assertEquals(5, settings.consecutiveFailureThreshold());
        assertEquals(20, settings.totalFailureThreshold());
        assertEquals(3, settings.userRunningJobLimit());
        assertEquals(12, settings.debugRequestTtlHours());
        assertEquals(100, settings.debugRequestMaxEntries());
        assertEquals(262144, settings.debugRequestMaxBytes());
        assertEquals(20, settings.previewLimit());
        assertEquals(60, settings.leaseTtlSeconds());
        assertEquals(15, settings.leaseRenewIntervalSeconds());
        assertEquals(30, settings.heartbeatWritebackIntervalSeconds());
        assertEquals(30, settings.leaseScanIntervalSeconds());
        assertEquals(30, settings.pendingScanIntervalSeconds());
        assertEquals(10, settings.retryScanIntervalSeconds());
        assertEquals(1800, settings.requestTimeoutSeconds());
        assertEquals(4000, settings.upstreamErrorMaxChars());
        assertEquals(500, settings.errorSummaryMaxChars());
        assertEquals(2000, settings.requestParamsSummaryMaxChars());

        assertSame(AdminFetchSettings.DEFAULT, settings);
    }

    @Test
    void accessorsAndJavaBeanAliasesReturnSameValues() {
        // 用 11 到 38 这 28 个互不相同的值，任何字段错位都会被下面的断言发现。
        AdminFetchSettings settings = new AdminFetchSettings(
                11, 12, 13, 14, 15, 16, 17, 18, 19, 20, 21, 22,
                23, 24, 25, 26, 27, 28, 29, 30, 31, 32, 33, 34,
                35, 36, 37, 38
        );

        assertEquals(11, settings.workerThreads());
        assertEquals(11, settings.getWorkerThreads());

        assertEquals(12, settings.taskIntervalMs());
        assertEquals(12, settings.getTaskIntervalMs());

        assertEquals(13, settings.maxLeafTasks());
        assertEquals(13, settings.getMaxLeafTasks());

        assertEquals(14, settings.maxRuntimeSeconds());
        assertEquals(14, settings.getMaxRuntimeSeconds());

        assertEquals(15, settings.maxPages());
        assertEquals(15, settings.getMaxPages());

        assertEquals(16, settings.maxItems());
        assertEquals(16, settings.getMaxItems());

        assertEquals(17, settings.maxConcurrentRequests());
        assertEquals(17, settings.getMaxConcurrentRequests());

        assertEquals(18, settings.maxResponseBytes());
        assertEquals(18, settings.getMaxResponseBytes());

        assertEquals(19, settings.logMaxChars());
        assertEquals(19, settings.getLogMaxChars());

        assertEquals(20, settings.retryMaxAttempts());
        assertEquals(20, settings.getRetryMaxAttempts());

        assertEquals(21, settings.retryInitialDelaySeconds());
        assertEquals(21, settings.getRetryInitialDelaySeconds());

        assertEquals(22, settings.consecutiveFailureThreshold());
        assertEquals(22, settings.getConsecutiveFailureThreshold());

        assertEquals(23, settings.totalFailureThreshold());
        assertEquals(23, settings.getTotalFailureThreshold());

        assertEquals(24, settings.userRunningJobLimit());
        assertEquals(24, settings.getUserRunningJobLimit());

        assertEquals(25, settings.debugRequestTtlHours());
        assertEquals(25, settings.getDebugRequestTtlHours());

        assertEquals(26, settings.debugRequestMaxEntries());
        assertEquals(26, settings.getDebugRequestMaxEntries());

        assertEquals(27, settings.debugRequestMaxBytes());
        assertEquals(27, settings.getDebugRequestMaxBytes());

        assertEquals(28, settings.previewLimit());
        assertEquals(28, settings.getPreviewLimit());

        assertEquals(29, settings.leaseTtlSeconds());
        assertEquals(29, settings.getLeaseTtlSeconds());

        assertEquals(30, settings.leaseRenewIntervalSeconds());
        assertEquals(30, settings.getLeaseRenewIntervalSeconds());

        assertEquals(31, settings.heartbeatWritebackIntervalSeconds());
        assertEquals(31, settings.getHeartbeatWritebackIntervalSeconds());

        assertEquals(32, settings.leaseScanIntervalSeconds());
        assertEquals(32, settings.getLeaseScanIntervalSeconds());

        assertEquals(33, settings.pendingScanIntervalSeconds());
        assertEquals(33, settings.getPendingScanIntervalSeconds());

        assertEquals(34, settings.retryScanIntervalSeconds());
        assertEquals(34, settings.getRetryScanIntervalSeconds());

        assertEquals(35, settings.requestTimeoutSeconds());
        assertEquals(35, settings.getRequestTimeoutSeconds());

        assertEquals(36, settings.upstreamErrorMaxChars());
        assertEquals(36, settings.getUpstreamErrorMaxChars());

        assertEquals(37, settings.errorSummaryMaxChars());
        assertEquals(37, settings.getErrorSummaryMaxChars());

        assertEquals(38, settings.requestParamsSummaryMaxChars());
        assertEquals(38, settings.getRequestParamsSummaryMaxChars());

        assertNotEquals(AdminFetchSettings.defaults(), settings);
    }

    @Test
    void recordEqualityAndDefaultConstantsAreConsistent() {
        AdminFetchSettings expected = new AdminFetchSettings(
                AdminFetchSettings.DEFAULT_WORKER_THREADS,
                AdminFetchSettings.DEFAULT_TASK_INTERVAL_MS,
                AdminFetchSettings.DEFAULT_MAX_LEAF_TASKS,
                AdminFetchSettings.DEFAULT_MAX_RUNTIME_SECONDS,
                AdminFetchSettings.DEFAULT_MAX_PAGES,
                AdminFetchSettings.DEFAULT_MAX_ITEMS,
                AdminFetchSettings.DEFAULT_MAX_CONCURRENT_REQUESTS,
                AdminFetchSettings.DEFAULT_MAX_RESPONSE_BYTES,
                AdminFetchSettings.DEFAULT_LOG_MAX_CHARS,
                AdminFetchSettings.DEFAULT_RETRY_MAX_ATTEMPTS,
                AdminFetchSettings.DEFAULT_RETRY_INITIAL_DELAY_SECONDS,
                AdminFetchSettings.DEFAULT_CONSECUTIVE_FAILURE_THRESHOLD,
                AdminFetchSettings.DEFAULT_TOTAL_FAILURE_THRESHOLD,
                AdminFetchSettings.DEFAULT_USER_RUNNING_JOB_LIMIT,
                AdminFetchSettings.DEFAULT_DEBUG_REQUEST_TTL_HOURS,
                AdminFetchSettings.DEFAULT_DEBUG_REQUEST_MAX_ENTRIES,
                AdminFetchSettings.DEFAULT_DEBUG_REQUEST_MAX_BYTES,
                AdminFetchSettings.DEFAULT_PREVIEW_LIMIT,
                AdminFetchSettings.DEFAULT_LEASE_TTL_SECONDS,
                AdminFetchSettings.DEFAULT_LEASE_RENEW_INTERVAL_SECONDS,
                AdminFetchSettings.DEFAULT_HEARTBEAT_WRITEBACK_INTERVAL_SECONDS,
                AdminFetchSettings.DEFAULT_LEASE_SCAN_INTERVAL_SECONDS,
                AdminFetchSettings.DEFAULT_PENDING_SCAN_INTERVAL_SECONDS,
                AdminFetchSettings.DEFAULT_RETRY_SCAN_INTERVAL_SECONDS,
                AdminFetchSettings.DEFAULT_REQUEST_TIMEOUT_SECONDS,
                AdminFetchSettings.DEFAULT_UPSTREAM_ERROR_MAX_CHARS,
                AdminFetchSettings.DEFAULT_ERROR_SUMMARY_MAX_CHARS,
                AdminFetchSettings.DEFAULT_REQUEST_PARAMS_SUMMARY_MAX_CHARS
        );
        assertEquals(AdminFetchSettings.defaults(), expected);
        assertEquals(AdminFetchSettings.defaults().hashCode(), expected.hashCode());
    }
}
