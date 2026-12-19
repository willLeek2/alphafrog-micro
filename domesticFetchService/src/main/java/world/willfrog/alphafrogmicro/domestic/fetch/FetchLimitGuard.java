package world.willfrog.alphafrogmicro.domestic.fetch;

import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

/**
 * 资源上限与取消检查的统一入口。
 * <p><b>所有方法在没有 {@link FetchTaskContext}（定时任务等非队列路径）时都直接放行，不抛异常、不改变行为。</b>
 * 队列任务由 {@code FetchTopicConsumer} 在开始执行前绑定上下文并设置各项上限。</p>
 *
 * <p>检查点分布：
 * <ul>
 *   <li>外部 HTTP 请求入口（{@code TuShareRequestUtils}、{@code TiingoClient}、探测请求）：
 *       {@link #checkBeforeRequest()} 检查取消/中断/运行时长并计一页；{@link #acquirePermit()} 限并发；
 *       响应体按 {@link #responseByteLimit()} 读取并用 {@link #checkResponseBytes(long)} 复核。</li>
 *   <li>各抓取服务的分页/按日/按月/按标的循环：每轮开头 {@link #checkpoint()}，每轮写入后 {@link #addItems(long)}。</li>
 *   <li>单次请求方法：由 HTTP 入口检查取消/时长/页数/并发/响应体，方法返回后由消费端 {@link #recordFinalItems(long)} 检查条数。</li>
 * </ul></p>
 */
public final class FetchLimitGuard {

    /** 循环间隙读取消标志的最小间隔（500 毫秒），避免每个检查点都打 Redis。 */
    private static final long CANCEL_POLL_MIN_INTERVAL_NANOS = 500_000_000L;

    private FetchLimitGuard() {
    }

    public static boolean hasContext() {
        return FetchTaskContext.current() != null;
    }

    private static LimitExceededException runtimeLimit(FetchTaskContext ctx) {
        long actual = Math.max(ctx.getElapsedSecondsCeil(), (long) ctx.getLimits().maxRuntimeSeconds() + 1L);
        return new LimitExceededException(LimitExceededException.MAX_RUNTIME_SECONDS,
                actual, ctx.getLimits().maxRuntimeSeconds());
    }

    /**
     * 取消/中断/运行时长三项组合检查，循环每轮开头调用。
     * 若没有上下文直接返回。
     */
    public static void checkpoint() {
        FetchTaskContext ctx = FetchTaskContext.current();
        if (ctx == null) {
            return;
        }
        ctx.refreshCancelFlagIfDue(CANCEL_POLL_MIN_INTERVAL_NANOS);
        checkInterrupted();
        checkCancel();
        checkRuntime();
        // 防御性再核对一次页数（正常情况下 recordPage 在每次请求前已拦住）
        int pages = ctx.getPages();
        if (pages > ctx.getLimits().maxPages()) {
            throw new LimitExceededException(LimitExceededException.MAX_PAGES, pages, ctx.getLimits().maxPages());
        }
    }

    /** 优雅/强制取消标志已设置时抛出 {@link TaskCancelledException}。 */
    public static void checkCancel() {
        FetchTaskContext ctx = FetchTaskContext.current();
        if (ctx == null) {
            return;
        }
        if (ctx.isCancelRequested()) {
            String reason = ctx.getCancelReason();
            if (reason == null || reason.isBlank()) {
                reason = ctx.isForceCancel() ? "force cancelled by admin" : "cancelled by admin";
            }
            throw new TaskCancelledException(reason, ctx.isForceCancel());
        }
    }

    /**
     * 线程被中断或上下文已标记运行时长超限/取消时抛出对应异常。
     * 运行时长超限优先于取消（维护线程超时会先标记 runtimeExceeded 再 cancel(true)）。
     */
    public static void checkInterrupted() {
        FetchTaskContext ctx = FetchTaskContext.current();
        if (ctx == null) {
            return;
        }
        if (ctx.isRuntimeExceeded()) {
            throw runtimeLimit(ctx);
        }
        if (ctx.isCancelRequested()) {
            checkCancel();
        }
        if (Thread.currentThread().isInterrupted()) {
            // 未带任何上下文标志的裸中断按取消处理，避免线程继续跑残留任务
            throw new TaskCancelledException("interrupted", true);
        }
    }

    /** 已用运行时间超过 max_runtime_seconds 时抛出 {@link LimitExceededException}。 */
    public static void checkRuntime() {
        FetchTaskContext ctx = FetchTaskContext.current();
        if (ctx == null) {
            return;
        }
        if (ctx.isRuntimeExceeded() || ctx.getElapsedMillis() > ctx.getLimits().maxRuntimeSeconds() * 1000L) {
            throw runtimeLimit(ctx);
        }
    }

    /**
     * 每发起一页/一个上游请求前调用：检查取消、中断、运行时长，并把页数加一后检查 max_pages。
     * 没有上下文时直接返回。
     */
    public static void checkBeforeRequest() {
        FetchTaskContext ctx = FetchTaskContext.current();
        if (ctx == null) {
            return;
        }
        checkpoint();
        recordPage();
    }

    /** 页数加一并检查 max_pages。 */
    public static void recordPage() {
        FetchTaskContext ctx = FetchTaskContext.current();
        if (ctx == null) {
            return;
        }
        int pages = ctx.incrementPages();
        if (pages > ctx.getLimits().maxPages()) {
            throw new LimitExceededException(LimitExceededException.MAX_PAGES,
                    pages, ctx.getLimits().maxPages());
        }
    }

    /** 写入条数累加并检查 max_items（循环内每页写入后调用）。 */
    public static void addItems(long delta) {
        FetchTaskContext ctx = FetchTaskContext.current();
        if (ctx == null || delta <= 0) {
            return;
        }
        long total = ctx.addItems(delta);
        if (total > ctx.getLimits().maxItems()) {
            throw new LimitExceededException(LimitExceededException.MAX_ITEMS,
                    total, ctx.getLimits().maxItems());
        }
    }

    /**
     * 单次请求方法返回后统一记录条数：取上下文已计条数与返回值较大者，并检查 max_items。
     * 对内部已经逐页 {@link #addItems(long)} 的循环服务，两者数值一致（取最大不会重复累加）。
     */
    public static void recordFinalItems(long resultItems) {
        FetchTaskContext ctx = FetchTaskContext.current();
        if (ctx == null || resultItems <= 0) {
            return;
        }
        long total = ctx.raiseItemsTo(resultItems);
        if (total > ctx.getLimits().maxItems()) {
            throw new LimitExceededException(LimitExceededException.MAX_ITEMS,
                    total, ctx.getLimits().maxItems());
        }
    }

    /**
     * 获取一个并发请求名额（可中断，最多等到剩余运行时长）。
     * 返回 true 表示确实拿到了许可，调用方必须在 finally 里调用 {@link #releasePermit(boolean)}；
     * 没有上下文时返回 false（不占许可）。
     */
    public static boolean acquirePermit() {
        FetchTaskContext ctx = FetchTaskContext.current();
        if (ctx == null) {
            return false;
        }
        Semaphore semaphore = ctx.getRequestSemaphore();
        while (true) {
            checkpoint();
            long remaining = ctx.getRemainingRuntimeMillis();
            if (remaining <= 0) {
                throw runtimeLimit(ctx);
            }
            try {
                if (semaphore.tryAcquire(remaining, TimeUnit.MILLISECONDS)) {
                    // 拿到许可后再确认一次取消/运行时，避免等待期间刚好超时或取消
                    checkpoint();
                    return true;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                translateInterrupt();
                throw new TaskCancelledException("interrupted", true);
            }
            // 等待超时：回到循环顶部，由 checkpoint 按运行时长超限抛出
        }
    }

    public static void releasePermit(boolean acquired) {
        if (!acquired) {
            return;
        }
        FetchTaskContext ctx = FetchTaskContext.current();
        if (ctx != null) {
            ctx.getRequestSemaphore().release();
        }
    }

    /** 响应体大小上限；没有上下文返回 -1（不限制，保持旧行为）。 */
    public static long responseByteLimit() {
        FetchTaskContext ctx = FetchTaskContext.current();
        return ctx == null ? -1L : ctx.getLimits().maxResponseBytes();
    }

    /** 响应体实际字节数超过 max_response_bytes 时抛出限时异常。 */
    public static void checkResponseBytes(long actualBytes) {
        FetchTaskContext ctx = FetchTaskContext.current();
        if (ctx == null) {
            return;
        }
        long limit = ctx.getLimits().maxResponseBytes();
        if (actualBytes > limit) {
            throw new LimitExceededException(LimitExceededException.MAX_RESPONSE_BYTES, actualBytes, limit);
        }
    }

    /**
     * 立即（不受 500 毫秒节流限制）重新读一次 Redis 取消标志；若已取消直接抛 {@link TaskCancelledException}。
     * 用于一次性请求拿到响应之后、写库或发送结果之前，以及发送 result 之前核对取消状态。
     * 没有上下文时不做任何事。
     */
    public static void recheckCancelNow() {
        FetchTaskContext ctx = FetchTaskContext.current();
        if (ctx == null) {
            return;
        }
        ctx.refreshCancelFlagIfDue(0L);
        checkCancel();
    }

    /**
     * 计算本次 HTTP 请求的超时秒数：有上下文时取 min(defaultSeconds, 剩余运行时长秒数)；
     * 剩余时长不足时直接抛出 max_runtime_seconds 限时异常。没有上下文返回 defaultSeconds。
     * defaultSeconds 由调用方传 admin-fetch 的 {@code request_timeout_seconds}。
     */
    public static int readTimeoutSeconds(int defaultSeconds) {
        FetchTaskContext ctx = FetchTaskContext.current();
        if (ctx == null) {
            return defaultSeconds;
        }
        long remainingMs = ctx.getRemainingRuntimeMillis();
        if (remainingMs <= 0) {
            throw runtimeLimit(ctx);
        }
        long remainingSec = (remainingMs + 999L) / 1000L;
        return (int) Math.max(1L, Math.min(defaultSeconds, remainingSec));
    }

    /**
     * 把线程中断/取消/超时状态翻译成对应异常；没有上下文时不做任何事。
     * 用于 HTTP 客户端捕获 InterruptedIOException/InterruptedException 后的分类。
     */
    public static void translateInterrupt() {
        FetchTaskContext ctx = FetchTaskContext.current();
        if (ctx == null) {
            return;
        }
        if (ctx.isRuntimeExceeded()) {
            throw runtimeLimit(ctx);
        }
        if (ctx.isCancelRequested()) {
            checkCancel();
        }
        boolean timedOut = ctx.getElapsedMillis() > ctx.getLimits().maxRuntimeSeconds() * 1000L;
        if (timedOut) {
            throw runtimeLimit(ctx);
        }
        if (Thread.currentThread().isInterrupted()) {
            throw new TaskCancelledException("interrupted", true);
        }
    }

    /**
     * 可中断的 sleep（原代码里的 Thread.sleep(200/500) 替换点）。
     *
     * @return true 表示正常睡完；false 表示线程被中断且未抛出异常（无上下文时的旧行为）。
     *         有上下文时，中断会翻译成 TaskCancelledException / LimitExceededException 抛出。
     */
    public static boolean sleepMillis(long millis) {
        FetchTaskContext ctx = FetchTaskContext.current();
        if (ctx == null) {
            try {
                Thread.sleep(millis);
                return true;
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        checkpoint();
        long remaining = ctx.getRemainingRuntimeMillis();
        long sleep = Math.min(millis, Math.max(1L, remaining));
        try {
            Thread.sleep(sleep);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            translateInterrupt();
            throw new TaskCancelledException("interrupted", true);
        }
        checkpoint();
        return true;
    }
}
