package world.willfrog.alphafrogmicro.domestic.fetch;

import world.willfrog.alphafrogmicro.common.fetchconfig.AdminFetchConfig;
import world.willfrog.alphafrogmicro.common.fetchconfig.AdminFetchSettings;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 测试共用：构造带指定上限的 AdminFetchSettings / AdminFetchConfig。 */
public final class FetchTestSupport {

    private FetchTestSupport() {
    }

    public static AdminFetchSettings settings(int maxRuntimeSeconds, int maxPages, int maxItems,
                                       int maxConcurrentRequests, int maxResponseBytes) {
        AdminFetchSettings d = AdminFetchSettings.defaults();
        return new AdminFetchSettings(
                d.workerThreads(), d.taskIntervalMs(), d.maxLeafTasks(),
                maxRuntimeSeconds, maxPages, maxItems, maxConcurrentRequests, maxResponseBytes,
                d.logMaxChars(), d.retryMaxAttempts(), d.retryInitialDelaySeconds(),
                d.consecutiveFailureThreshold(), d.totalFailureThreshold(), d.userRunningJobLimit(),
                d.debugRequestTtlHours(), d.debugRequestMaxEntries(), d.debugRequestMaxBytes(),
                d.previewLimit(), d.leaseTtlSeconds(), d.leaseRenewIntervalSeconds(),
                d.heartbeatWritebackIntervalSeconds(), d.leaseScanIntervalSeconds(),
                d.pendingScanIntervalSeconds(), d.retryScanIntervalSeconds(),
                d.requestTimeoutSeconds(), d.upstreamErrorMaxChars(), d.errorSummaryMaxChars(),
                d.requestParamsSummaryMaxChars());
    }

    public static AdminFetchSettings settings(int maxRuntimeSeconds, int maxPages, int maxItems,
                                              int maxConcurrentRequests, int maxResponseBytes, int logMaxChars) {
        AdminFetchSettings d = AdminFetchSettings.defaults();
        return new AdminFetchSettings(
                d.workerThreads(), d.taskIntervalMs(), d.maxLeafTasks(),
                maxRuntimeSeconds, maxPages, maxItems, maxConcurrentRequests, maxResponseBytes,
                logMaxChars, d.retryMaxAttempts(), d.retryInitialDelaySeconds(),
                d.consecutiveFailureThreshold(), d.totalFailureThreshold(), d.userRunningJobLimit(),
                d.debugRequestTtlHours(), d.debugRequestMaxEntries(), d.debugRequestMaxBytes(),
                d.previewLimit(), d.leaseTtlSeconds(), d.leaseRenewIntervalSeconds(),
                d.heartbeatWritebackIntervalSeconds(), d.leaseScanIntervalSeconds(),
                d.pendingScanIntervalSeconds(), d.retryScanIntervalSeconds(),
                d.requestTimeoutSeconds(), d.upstreamErrorMaxChars(), d.errorSummaryMaxChars(),
                d.requestParamsSummaryMaxChars());
    }

    public static AdminFetchSettings settingsWithTimeoutsAndChars(int requestTimeoutSeconds,
                                                           int upstreamErrorMaxChars,
                                                           int errorSummaryMaxChars,
                                                           int requestParamsSummaryMaxChars) {
        AdminFetchSettings d = AdminFetchSettings.defaults();
        return new AdminFetchSettings(
                d.workerThreads(), d.taskIntervalMs(), d.maxLeafTasks(),
                d.maxRuntimeSeconds(), d.maxPages(), d.maxItems(), d.maxConcurrentRequests(),
                d.maxResponseBytes(), d.logMaxChars(), d.retryMaxAttempts(), d.retryInitialDelaySeconds(),
                d.consecutiveFailureThreshold(), d.totalFailureThreshold(), d.userRunningJobLimit(),
                d.debugRequestTtlHours(), d.debugRequestMaxEntries(), d.debugRequestMaxBytes(),
                d.previewLimit(), d.leaseTtlSeconds(), d.leaseRenewIntervalSeconds(),
                d.heartbeatWritebackIntervalSeconds(), d.leaseScanIntervalSeconds(),
                d.pendingScanIntervalSeconds(), d.retryScanIntervalSeconds(),
                requestTimeoutSeconds, upstreamErrorMaxChars, errorSummaryMaxChars,
                requestParamsSummaryMaxChars);
    }

    public static AdminFetchSettings settingsWithDebug(int ttlHours, int maxEntries, int maxBytes) {
        AdminFetchSettings d = AdminFetchSettings.defaults();
        return new AdminFetchSettings(
                d.workerThreads(), d.taskIntervalMs(), d.maxLeafTasks(),
                d.maxRuntimeSeconds(), d.maxPages(), d.maxItems(), d.maxConcurrentRequests(),
                d.maxResponseBytes(), d.logMaxChars(), d.retryMaxAttempts(), d.retryInitialDelaySeconds(),
                d.consecutiveFailureThreshold(), d.totalFailureThreshold(), d.userRunningJobLimit(),
                ttlHours, maxEntries, maxBytes,
                d.previewLimit(), d.leaseTtlSeconds(), d.leaseRenewIntervalSeconds(),
                d.heartbeatWritebackIntervalSeconds(), d.leaseScanIntervalSeconds(),
                d.pendingScanIntervalSeconds(), d.retryScanIntervalSeconds(),
                d.requestTimeoutSeconds(), d.upstreamErrorMaxChars(), d.errorSummaryMaxChars(),
                d.requestParamsSummaryMaxChars());
    }

    public static AdminFetchConfig configReturning(AdminFetchSettings settings) {
        AdminFetchConfig config = mock(AdminFetchConfig.class);
        when(config.current()).thenReturn(settings);
        return config;
    }

    public static FetchTaskLimits limits(int runtime, int pages, int items, int concurrency, int bytes, int logChars) {
        return new FetchTaskLimits(runtime, pages, items, concurrency, bytes, logChars);
    }
}
