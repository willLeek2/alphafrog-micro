package world.willfrog.alphafrogmicro.frontend.service;

import com.alibaba.fastjson2.JSON;
import com.alibaba.fastjson2.JSONObject;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import world.willfrog.alphafrogmicro.common.fetchconfig.AdminFetchConfig;
import world.willfrog.alphafrogmicro.common.fetchconfig.AdminFetchSettings;
import world.willfrog.alphafrogmicro.common.pojo.agent.AdminFetchJob;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.ToIntFunction;

/**
 * 批次创建参数 {@code execution_options} 的统一解析与校验服务。
 *
 * <p>请求体里的 {@code execution_options} 使用下划线命名，支持 8 个字段：
 * <ul>
 *   <li>{@code worker_threads}：1..20，默认取热配置 workerThreads（4）</li>
 *   <li>{@code task_interval_ms}：0..5000，默认取热配置 taskIntervalMs（200）</li>
 *   <li>{@code max_runtime_seconds}：60..86400</li>
 *   <li>{@code max_pages}：1..10000</li>
 *   <li>{@code max_items}：1..1000000</li>
 *   <li>{@code max_concurrent_requests}：1..8</li>
 *   <li>{@code max_response_bytes}：1024..52428800</li>
 *   <li>{@code log_max_chars}：1000..100000</li>
 * </ul>
 * 字段缺失（或为 null / 空白字符串）时取热配置 {@link AdminFetchConfig#current()} 的当前默认值；
 * 字段存在但不是整数或超出允许范围时，明确返回一条校验错误，不做静默回退。</p>
 *
 * <p>存库与响应使用驼峰字段名的 JSON（保持旧响应结构 workerThreads/taskIntervalMs）；
 * 发往执行侧 RabbitMQ 消息里的 {@code limits} 使用下划线字段名。</p>
 */
@Service
@RequiredArgsConstructor
@Slf4j
public class FetchExecutionOptionsService {

    public static final String ERROR_CODE_INVALID_EXECUTION_OPTIONS = "INVALID_EXECUTION_OPTIONS";

    private final AdminFetchConfig adminFetchConfig;

    /** 一条 execution_options 校验错误。 */
    public record OptionError(String path, String code, String message) {
    }

    /** 校验结果：values 永远包含全部 8 个驼峰字段（有错的字段保留默认值，方便预览展示）。 */
    public record ValidationResult(Map<String, Object> values, List<OptionError> errors) {
        public boolean valid() {
            return errors.isEmpty();
        }
    }

    /** 一次任务尝试执行时使用的资源上限（来自批次 execution_options 快照）。 */
    public record Limits(
            int maxRuntimeSeconds,
            int maxPages,
            int maxItems,
            int maxConcurrentRequests,
            int maxResponseBytes,
            int logMaxChars
    ) {
    }

    private record OptionSpec(
            String requestKey,
            String responseKey,
            int min,
            int max,
            ToIntFunction<AdminFetchSettings> defaultGetter
    ) {
    }

    private static final List<OptionSpec> SPECS = List.of(
            new OptionSpec("worker_threads", "workerThreads", 1, 20, AdminFetchSettings::workerThreads),
            new OptionSpec("task_interval_ms", "taskIntervalMs", 0, 5000, AdminFetchSettings::taskIntervalMs),
            new OptionSpec("max_runtime_seconds", "maxRuntimeSeconds", 60, 86400, AdminFetchSettings::maxRuntimeSeconds),
            new OptionSpec("max_pages", "maxPages", 1, 10000, AdminFetchSettings::maxPages),
            new OptionSpec("max_items", "maxItems", 1, 1000000, AdminFetchSettings::maxItems),
            new OptionSpec("max_concurrent_requests", "maxConcurrentRequests", 1, 8, AdminFetchSettings::maxConcurrentRequests),
            new OptionSpec("max_response_bytes", "maxResponseBytes", 1024, 52428800, AdminFetchSettings::maxResponseBytes),
            new OptionSpec("log_max_chars", "logMaxChars", 1000, 100000, AdminFetchSettings::logMaxChars)
    );

    /** 当前热配置对应的 8 个默认值（驼峰字段名）。 */
    public Map<String, Object> defaultValues() {
        return defaultValues(adminFetchConfig.current());
    }

    private Map<String, Object> defaultValues(AdminFetchSettings settings) {
        Map<String, Object> defaults = new LinkedHashMap<>();
        for (OptionSpec spec : SPECS) {
            defaults.put(spec.responseKey(), spec.defaultGetter().applyAsInt(settings));
        }
        return defaults;
    }

    /**
     * 解析并校验请求体里的 execution_options。
     */
    public ValidationResult validate(Map<String, Object> body) {
        AdminFetchSettings settings = adminFetchConfig.current();
        Map<String, Object> values = defaultValues(settings);
        List<OptionError> errors = new ArrayList<>();

        Object eoRaw = body == null ? null : body.get("execution_options");
        if (eoRaw == null) {
            return new ValidationResult(values, errors);
        }
        if (!(eoRaw instanceof Map<?, ?> eoMap)) {
            errors.add(new OptionError(
                    "execution_options",
                    ERROR_CODE_INVALID_EXECUTION_OPTIONS,
                    "execution_options 必须是 JSON 对象"));
            return new ValidationResult(values, errors);
        }

        for (OptionSpec spec : SPECS) {
            Object raw = eoMap.get(spec.requestKey());
            if (raw == null || (raw instanceof String s && s.isBlank())) {
                // 缺失或空白：按热配置默认值
                continue;
            }
            Integer parsed = parseStrictInteger(raw);
            String path = "execution_options." + spec.requestKey();
            if (parsed == null) {
                errors.add(new OptionError(
                        path,
                        ERROR_CODE_INVALID_EXECUTION_OPTIONS,
                        "execution_options." + spec.requestKey() + " 必须是整数，当前值：" + describeValue(raw)));
                continue;
            }
            if (parsed < spec.min() || parsed > spec.max()) {
                errors.add(new OptionError(
                        path,
                        ERROR_CODE_INVALID_EXECUTION_OPTIONS,
                        "execution_options." + spec.requestKey() + " 超出允许范围 [" + spec.min() + ", " + spec.max()
                                + "]，当前值：" + parsed));
                continue;
            }
            values.put(spec.responseKey(), parsed);
        }
        return new ValidationResult(values, errors);
    }

    /**
     * 从校验结果里取资源上限（缺失字段用当前热配置补齐）。
     */
    public Limits toLimits(Map<String, Object> camelValues) {
        AdminFetchSettings settings = adminFetchConfig.current();
        Map<String, Object> values = camelValues == null ? Map.of() : camelValues;
        return new Limits(
                intValue(values.get("maxRuntimeSeconds"), settings.maxRuntimeSeconds()),
                intValue(values.get("maxPages"), settings.maxPages()),
                intValue(values.get("maxItems"), settings.maxItems()),
                intValue(values.get("maxConcurrentRequests"), settings.maxConcurrentRequests()),
                intValue(values.get("maxResponseBytes"), settings.maxResponseBytes()),
                intValue(values.get("logMaxChars"), settings.logMaxChars())
        );
    }

    /**
     * 解析批次上保存的 execution_options 快照得到资源上限；旧批次没有快照字段时用当前热配置兜底。
     */
    public Limits limitsFromJob(AdminFetchJob job) {
        AdminFetchSettings settings = adminFetchConfig.current();
        Map<String, Object> stored = parseMap(job == null ? null : job.getExecutionOptions());
        return new Limits(
                pick(stored, "maxRuntimeSeconds", "max_runtime_seconds", settings.maxRuntimeSeconds()),
                pick(stored, "maxPages", "max_pages", settings.maxPages()),
                pick(stored, "maxItems", "max_items", settings.maxItems()),
                pick(stored, "maxConcurrentRequests", "max_concurrent_requests", settings.maxConcurrentRequests()),
                pick(stored, "maxResponseBytes", "max_response_bytes", settings.maxResponseBytes()),
                pick(stored, "logMaxChars", "log_max_chars", settings.logMaxChars())
        );
    }

    /** 组装发往执行侧消息里的 limits 对象（下划线字段名）。 */
    public Map<String, Object> toLimitsPayload(Limits limits) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("max_runtime_seconds", limits.maxRuntimeSeconds());
        map.put("max_pages", limits.maxPages());
        map.put("max_items", limits.maxItems());
        map.put("max_concurrent_requests", limits.maxConcurrentRequests());
        map.put("max_response_bytes", limits.maxResponseBytes());
        map.put("log_max_chars", limits.logMaxChars());
        return map;
    }

    /** 从批次快照取 workerThreads（缺失时用当前热配置）。 */
    public int workerThreads(AdminFetchJob job) {
        AdminFetchSettings settings = adminFetchConfig.current();
        Map<String, Object> stored = parseMap(job == null ? null : job.getExecutionOptions());
        return pick(stored, "workerThreads", "worker_threads", settings.workerThreads());
    }

    /** 从批次快照取 taskIntervalMs（缺失时用当前热配置）。 */
    public int taskIntervalMs(AdminFetchJob job) {
        AdminFetchSettings settings = adminFetchConfig.current();
        Map<String, Object> stored = parseMap(job == null ? null : job.getExecutionOptions());
        return pick(stored, "taskIntervalMs", "task_interval_ms", settings.taskIntervalMs());
    }

    // ==================== 私有工具 ====================

    /**
     * 严格解析整数：接受整数类型（Integer/Long/Short/Byte/BigInteger）、数值恰为整数的
     * Decimal/Double/Float（如 4.0），以及纯整数字符串；布尔、小数、数组、对象都返回 null。
     */
    static Integer parseStrictInteger(Object raw) {
        if (raw == null) {
            return null;
        }
        try {
            if (raw instanceof Integer i) {
                return i;
            }
            if (raw instanceof Long l) {
                return l >= Integer.MIN_VALUE && l <= Integer.MAX_VALUE ? l.intValue() : null;
            }
            if (raw instanceof Short s) {
                return s.intValue();
            }
            if (raw instanceof Byte b) {
                return b.intValue();
            }
            if (raw instanceof BigInteger bi) {
                return bi.compareTo(BigInteger.valueOf(Integer.MIN_VALUE)) >= 0
                        && bi.compareTo(BigInteger.valueOf(Integer.MAX_VALUE)) <= 0 ? bi.intValue() : null;
            }
            if (raw instanceof BigDecimal bd) {
                try {
                    return bd.intValueExact();
                } catch (ArithmeticException e) {
                    return null;
                }
            }
            if (raw instanceof Double d) {
                if (d.isNaN() || d.isInfinite()) {
                    return null;
                }
                BigDecimal bd = BigDecimal.valueOf(d);
                try {
                    return bd.intValueExact();
                } catch (ArithmeticException e) {
                    return null;
                }
            }
            if (raw instanceof Float f) {
                if (f.isNaN() || f.isInfinite()) {
                    return null;
                }
                BigDecimal bd = new BigDecimal(f.toString());
                try {
                    return bd.intValueExact();
                } catch (ArithmeticException e) {
                    return null;
                }
            }
            if (raw instanceof String s) {
                String trimmed = s.trim();
                if (!trimmed.matches("[-+]?\\d+")) {
                    return null;
                }
                try {
                    long v = Long.parseLong(trimmed);
                    return v >= Integer.MIN_VALUE && v <= Integer.MAX_VALUE ? (int) v : null;
                } catch (NumberFormatException e) {
                    return null;
                }
            }
        } catch (Exception e) {
            return null;
        }
        return null;
    }

    private static String describeValue(Object raw) {
        if (raw instanceof Map<?, ?> || raw instanceof List<?>) {
            return raw.getClass().getSimpleName();
        }
        return String.valueOf(raw);
    }

    private static int intValue(Object value, int fallback) {
        Integer parsed = parseStrictInteger(value);
        return parsed == null ? fallback : parsed;
    }

    private static int pick(Map<String, Object> stored, String camelKey, String snakeKey, int fallback) {
        if (stored.containsKey(camelKey)) {
            Integer v = parseStrictInteger(stored.get(camelKey));
            if (v != null) {
                return v;
            }
        }
        if (stored.containsKey(snakeKey)) {
            Integer v = parseStrictInteger(stored.get(snakeKey));
            if (v != null) {
                return v;
            }
        }
        return fallback;
    }

    private static Map<String, Object> parseMap(String json) {
        if (json == null || json.isBlank()) {
            return new LinkedHashMap<>();
        }
        try {
            JSONObject obj = JSON.parseObject(json);
            if (obj != null) {
                return new LinkedHashMap<>(obj);
            }
        } catch (Exception e) {
            log.warn("解析 execution_options JSON 失败，按空快照处理: {}", json, e);
        }
        return new LinkedHashMap<>();
    }
}
