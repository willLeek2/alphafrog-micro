package world.willfrog.alphafrogmicro.domestic.fetch;

import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 单个抓取任务的执行上下文，通过 ThreadLocal 绑定在当前执行线程上。
 * <p>保存资源上限、取消/超时标志、已用页数/条数、并发请求信号量以及本次上游错误记录。
 * 定时任务（RAG/Tiingo 的 @Scheduled 入口）没有这个上下文，{@link FetchLimitGuard} 的所有检查
 * 在无上下文时都直接放行，不改变原有行为。</p>
 *
 * <p>取消信号的来源有两个：
 * <ol>
 *   <li>维护调度线程每秒读 Redis 取消标志并调用 {@link #markCancelRequested(boolean)}（FORCE 时打断执行线程）；</li>
 *   <li>循环间隙的检查点通过 {@link #refreshCancelFlagIfDue(long)} 以限流频率直接读 Redis 取消标志，
 *       让优雅终止能尽快在下一页/下一天前停下。</li>
 * </ol></p>
 */
public class FetchTaskContext {

    /** 可选的取消标志读取器（由消费端注入，读 Redis fetch:task:cancel:&lt;taskUuid&gt;）。 */
    @FunctionalInterface
    public interface CancelFlagReader {
        /** 返回 "GRACEFUL" / "FORCE" 或 null。实现里应吞掉 Redis 异常并返回 null。 */
        String readCancelFlag();
    }

    private static final ThreadLocal<FetchTaskContext> CURRENT = new ThreadLocal<>();

    private final String taskUuid;
    private final String taskName;
    private final String attemptUuid;
    private final Integer attemptNo;
    private final String jobUuid;
    private final FetchTaskLimits limits;
    private long startNanos;
    private final long startEpochMillis;
    private final AtomicLong items = new AtomicLong();
    private final AtomicInteger pages = new AtomicInteger();
    private final Semaphore requestSemaphore;
    private final CancelFlagReader cancelFlagReader;

    private volatile boolean cancelRequested;
    private volatile boolean forceCancel;
    private volatile boolean runtimeExceeded;
    private volatile boolean leaseLost;
    private volatile String cancelReason;
    private volatile long lastCancelPollNanos;
    private volatile FetchUpstreamError lastUpstreamError;
    private volatile String lastDataSource;
    private volatile String lastApiName;
    private volatile String lastRequestParamsSummary;
    private volatile String requestParamsSummary;

    public FetchTaskContext(String taskUuid,
                            String taskName,
                            String attemptUuid,
                            Integer attemptNo,
                            String jobUuid,
                            FetchTaskLimits limits,
                            CancelFlagReader cancelFlagReader) {
        this.taskUuid = taskUuid;
        this.taskName = taskName;
        this.attemptUuid = attemptUuid;
        this.attemptNo = attemptNo;
        this.jobUuid = jobUuid;
        this.limits = limits != null ? limits : new FetchTaskLimits(1800, 1000, 200000, 2, 5242880, 8000);
        this.cancelFlagReader = cancelFlagReader;
        this.startNanos = System.nanoTime();
        this.startEpochMillis = System.currentTimeMillis();
        this.requestSemaphore = new Semaphore(Math.max(1, this.limits.maxConcurrentRequests()), true);
    }

    public static FetchTaskContext current() {
        return CURRENT.get();
    }

    public static void set(FetchTaskContext context) {
        if (context == null) {
            CURRENT.remove();
        } else {
            CURRENT.set(context);
        }
    }

    /** 当前任务是否已有执行上下文（定时任务为 false）。 */
    public static boolean hasContext() {
        return CURRENT.get() != null;
    }

    public static void clear() {
        CURRENT.remove();
    }

    // ==================== 基础字段 ====================

    public String getTaskUuid() {
        return taskUuid;
    }

    public String getTaskName() {
        return taskName;
    }

    public String getAttemptUuid() {
        return attemptUuid;
    }

    public Integer getAttemptNo() {
        return attemptNo;
    }

    public String getJobUuid() {
        return jobUuid;
    }

    public FetchTaskLimits getLimits() {
        return limits;
    }

    public long getStartEpochMillis() {
        return startEpochMillis;
    }

    public long getElapsedMillis() {
        return (System.nanoTime() - startNanos) / 1_000_000L;
    }

    /** 已运行秒数（向上取整，用于超限记录里的实际值）。 */
    public long getElapsedSecondsCeil() {
        long millis = getElapsedMillis();
        return millis <= 0 ? 0 : (millis + 999L) / 1000L;
    }

    public long getRemainingRuntimeMillis() {
        return Math.max(0L, limits.maxRuntimeSeconds() * 1000L - getElapsedMillis());
    }

    // ==================== 页数 / 条数 ====================

    public int incrementPages() {
        return pages.incrementAndGet();
    }

    public int getPages() {
        return pages.get();
    }

    public long addItems(long delta) {
        if (delta <= 0) {
            return items.get();
        }
        return items.addAndGet(delta);
    }

    /** 取当前已写条数和 result 的较大值（用于单次请求方法在返回后统一计条数）。 */
    public long raiseItemsTo(long value) {
        if (value <= 0) {
            return items.get();
        }
        return items.accumulateAndGet(value, Math::max);
    }

    public long getItems() {
        return items.get();
    }

    // ==================== 取消 / 超时 ====================

    public void markCancelRequested(boolean force) {
        if (force) {
            this.forceCancel = true;
        }
        if (this.cancelReason == null) {
            this.cancelReason = force ? "force cancelled by admin" : "cancelled by admin";
        }
        this.cancelRequested = true;
    }

    public void markLeaseLost(String reason) {
        this.cancelReason = reason != null ? reason : "lease lost";
        this.leaseLost = true;
        this.forceCancel = true;
        this.cancelRequested = true;
    }

    /** 是否因为租约丢失/被其他尝试接管而停止（与管理员取消区分，结果按瞬时失败上报）。 */
    public boolean isLeaseLost() {
        return leaseLost;
    }

    public void markRuntimeExceeded() {
        this.runtimeExceeded = true;
    }

    public boolean isCancelRequested() {
        return cancelRequested;
    }

    public boolean isForceCancel() {
        return forceCancel;
    }

    public boolean isRuntimeExceeded() {
        return runtimeExceeded;
    }

    public String getCancelReason() {
        return cancelReason;
    }

    public void setCancelReason(String cancelReason) {
        this.cancelReason = cancelReason;
    }

    /**
     * 按最小间隔从 Redis 读取消标志（默认由 {@link FetchLimitGuard} 在循环间隙调用）。
     * 读到 FORCE 记强制取消，读到 GRACEFUL 记优雅取消；Redis 异常忽略并交由维护线程兜底。
     */
    public void refreshCancelFlagIfDue(long minIntervalNanos) {
        if (cancelFlagReader == null || forceCancel) {
            return;
        }
        long now = System.nanoTime();
        if (lastCancelPollNanos != 0 && now - lastCancelPollNanos < minIntervalNanos) {
            return;
        }
        lastCancelPollNanos = now;
        String flag;
        try {
            flag = cancelFlagReader.readCancelFlag();
        } catch (Exception e) {
            return;
        }
        if (flag == null) {
            return;
        }
        String normalized = flag.trim().toUpperCase();
        if ("FORCE".equals(normalized)) {
            markCancelRequested(true);
        } else if ("GRACEFUL".equals(normalized)) {
            markCancelRequested(false);
        }
    }

    // ==================== 并发请求信号量 ====================

    public Semaphore getRequestSemaphore() {
        return requestSemaphore;
    }

    // ==================== 上游错误 / 最近一次请求 ====================

    /** 在一次新的上游请求开始前清空上一次错误，避免旧错误影响本次结果判断。 */
    public void clearUpstreamError() {
        this.lastUpstreamError = null;
    }

    public void recordUpstreamError(FetchUpstreamError error) {
        if (error != null) {
            this.lastUpstreamError = error;
        }
    }

    public FetchUpstreamError getLastUpstreamError() {
        return lastUpstreamError;
    }

    public boolean hasUpstreamError() {
        return lastUpstreamError != null;
    }

    /** 记录最近一次发起的上游请求（用于 error_detail 的 dataSource/apiName/requestParamsSummary）。 */
    public void noteRequest(String dataSource, String apiName, String requestParamsSummary) {
        if (dataSource != null) {
            this.lastDataSource = dataSource;
        }
        if (apiName != null) {
            this.lastApiName = apiName;
        }
        if (requestParamsSummary != null) {
            this.lastRequestParamsSummary = requestParamsSummary;
        }
    }

    public String getLastDataSource() {
        return lastDataSource;
    }

    public String getLastApiName() {
        return lastApiName;
    }

    public String getLastRequestParamsSummary() {
        return lastRequestParamsSummary;
    }

    public String getRequestParamsSummary() {
        return requestParamsSummary;
    }

    public void setRequestParamsSummary(String requestParamsSummary) {
        this.requestParamsSummary = requestParamsSummary;
    }

    /** 仅供单元测试模拟时钟推进：把“开始时间”往前挪 elapsedMillis 毫秒，使已运行时间增加。 */
    void shiftStartForTest(long elapsedMillis) {
        this.startNanos -= elapsedMillis * 1_000_000L;
    }
}
