package world.willfrog.alphafrogmicro.frontend.service.trace;

import java.util.Map;
import java.util.Set;

/**
 * 把运行轨迹查询的请求参数按定稿做严格解析：每个参数只允许一个值，布尔值只接受
 * {@code true}/{@code false}，整数先按 long 检查范围。
 */
public final class AgentRunTraceQueryParams {

    public static final Set<String> STATUSES = Set.of(
            "RECEIVED", "PLANNING", "EXECUTING", "WAITING_TOOL_JOB", "WAITING", "SUMMARIZING",
            "COMPLETED", "PARTIAL", "FAILED", "CANCELING", "CANCELED", "EXPIRED");
    public static final Set<Long> DAYS = Set.of(1L, 7L, 30L, 90L);

    private AgentRunTraceQueryParams() {
    }

    public static String single(Map<String, String[]> params, String name) {
        if (params == null || !params.containsKey(name)) {
            return null;
        }
        String[] values = params.get(name);
        if (values == null || values.length == 0) {
            return null;
        }
        if (values.length != 1) {
            throw AgentRunTraceQueryException.invalidArgument(name + " 只能出现一次");
        }
        return values[0];
    }

    public static String optionalText(Map<String, String[]> params, String name, int minLen, int maxLen) {
        String raw = single(params, name);
        if (raw == null) {
            return null;
        }
        String trimmed = raw.trim();
        if (trimmed.length() < minLen || trimmed.length() > maxLen) {
            throw AgentRunTraceQueryException.invalidArgument(name + " 长度不在允许范围");
        }
        return trimmed;
    }

    public static String requireRunId(String runId) {
        if (runId == null || runId.length() < 1 || runId.length() > 64) {
            throw AgentRunTraceQueryException.invalidArgument("runId 长度必须为 1 到 64");
        }
        return runId;
    }

    public static String optionalStatus(Map<String, String[]> params) {
        String raw = single(params, "status");
        if (raw == null || raw.isEmpty()) {
            return null;
        }
        if (!STATUSES.contains(raw)) {
            throw AgentRunTraceQueryException.invalidArgument("status 不在允许取值内");
        }
        return raw;
    }

    public static long requiredLong(Map<String, String[]> params, String name, long defaultValue, long min, long max) {
        String raw = single(params, name);
        if (raw == null) {
            return defaultValue;
        }
        return parseLong(name, raw, min, max);
    }

    public static long parseLong(String name, String raw, long min, long max) {
        if (raw == null || raw.isEmpty() || !raw.chars().allMatch(ch -> ch >= '0' && ch <= '9')) {
            throw AgentRunTraceQueryException.invalidArgument(name + " 必须是十进制整数");
        }
        long value;
        try {
            value = Long.parseLong(raw);
        } catch (NumberFormatException e) {
            throw AgentRunTraceQueryException.invalidArgument(name + " 超出整数范围");
        }
        if (value < min || value > max) {
            throw AgentRunTraceQueryException.invalidArgument(name + " 不在允许范围");
        }
        return value;
    }

    public static Boolean optionalExactBoolean(Map<String, String[]> params, String name) {
        String raw = single(params, name);
        if (raw == null) {
            return null;
        }
        if ("true".equals(raw)) {
            return Boolean.TRUE;
        }
        if ("false".equals(raw)) {
            return Boolean.FALSE;
        }
        throw AgentRunTraceQueryException.invalidArgument(name + " 只接受 true 或 false");
    }

    public static boolean requiredExactBoolean(Map<String, String[]> params, String name, boolean defaultValue) {
        Boolean value = optionalExactBoolean(params, name);
        return value == null ? defaultValue : value;
    }

    public static long days(Map<String, String[]> params) {
        long value = requiredLong(params, "days", 30L, 1L, 90L);
        if (!DAYS.contains(value)) {
            throw AgentRunTraceQueryException.invalidArgument("days 只接受 1、7、30、90");
        }
        return value;
    }

    public static long offsetOrInvalid(long page, long pageSize) {
        try {
            long zeroBased = Math.subtractExact(page, 1L);
            return Math.multiplyExact(zeroBased, pageSize);
        } catch (ArithmeticException e) {
            throw AgentRunTraceQueryException.invalidArgument("分页偏移量溢出");
        }
    }

    public static String requireTraceId(Map<String, String[]> params) {
        String raw = single(params, "traceId");
        if (raw == null || raw.length() < 1 || raw.length() > 256) {
            throw AgentRunTraceQueryException.invalidArgument("traceId 长度必须为 1 到 256");
        }
        return raw;
    }
}
