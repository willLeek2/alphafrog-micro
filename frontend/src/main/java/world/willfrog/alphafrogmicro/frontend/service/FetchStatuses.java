package world.willfrog.alphafrogmicro.frontend.service;

import java.util.List;

/**
 * 抓取任务/批次状态常量与状态集合判定。
 *
 * <p>状态值口径见 impl-contract.md 第 4.4 节：任务与尝试共用 PENDING、RUNNING、CANCELLING、
 * SUCCESS、FAILURE、CANCELLED、TIMEOUT；批次额外有 PARTIAL_SUCCESS。</p>
 */
public final class FetchStatuses {

    public static final String PENDING = "PENDING";
    public static final String RUNNING = "RUNNING";
    public static final String CANCELLING = "CANCELLING";
    public static final String SUCCESS = "SUCCESS";
    public static final String FAILURE = "FAILURE";
    public static final String CANCELLED = "CANCELLED";
    public static final String TIMEOUT = "TIMEOUT";
    public static final String PARTIAL_SUCCESS = "PARTIAL_SUCCESS";

    /** 任务和尝试的非终态集合。 */
    public static final List<String> NON_TERMINAL = List.of(PENDING, RUNNING, CANCELLING);

    /** 批次仍活跃（未结束、允许更新与派发）的状态集合。 */
    public static final List<String> ACTIVE_JOB_STATUSES = List.of(PENDING, RUNNING);

    /** 批次终态集合。 */
    public static final List<String> TERMINAL_JOB_STATUSES = List.of(SUCCESS, FAILURE, PARTIAL_SUCCESS, CANCELLED, TIMEOUT);

    /** 任务终态集合。 */
    public static final List<String> TERMINAL_TASK_STATUSES = List.of(SUCCESS, FAILURE, CANCELLED, TIMEOUT);

    /** 属于失败类、允许人工重试的任务终态。 */
    public static final List<String> RETRYABLE_TASK_STATUSES = List.of(FAILURE, CANCELLED, TIMEOUT);

    public static boolean isTerminalJobStatus(String status) {
        return status != null && TERMINAL_JOB_STATUSES.contains(status);
    }

    public static boolean isActiveJobStatus(String status) {
        return status != null && ACTIVE_JOB_STATUSES.contains(status);
    }

    public static boolean isTerminalTaskStatus(String status) {
        return status != null && TERMINAL_TASK_STATUSES.contains(status);
    }

    /** 把消息里的 status（大小写不敏感）映射成统一大写状态名，无法识别时返回 null。 */
    public static String normalizeResultStatus(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String s = raw.trim().toUpperCase(java.util.Locale.ROOT);
        return switch (s) {
            case "SUCCESS" -> SUCCESS;
            case "FAILURE", "FAILED" -> FAILURE;
            case "CANCELLED", "CANCELED" -> CANCELLED;
            case "TIMEOUT" -> TIMEOUT;
            case "RUNNING" -> RUNNING;
            case "PENDING" -> PENDING;
            case "CANCELLING" -> CANCELLING;
            default -> null;
        };
    }

    /** 内存状态服务使用的状态值（小写）。 */
    public static String toInMemoryStatus(String status) {
        if (status == null) {
            return null;
        }
        return status.toLowerCase(java.util.Locale.ROOT);
    }

    private FetchStatuses() {
    }
}
