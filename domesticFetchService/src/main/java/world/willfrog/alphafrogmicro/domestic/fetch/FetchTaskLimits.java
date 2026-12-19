package world.willfrog.alphafrogmicro.domestic.fetch;

import com.alibaba.fastjson.JSONObject;
import world.willfrog.alphafrogmicro.common.fetchconfig.AdminFetchSettings;

/**
 * 单个任务本次执行使用的资源上限快照。
 * <p>优先使用派发消息里的 {@code limits} 对象（snake_case 字段名），缺失或非法的字段回退到
 * {@link AdminFetchSettings} 当前值；旧格式消息没有 limits 时全部取当前配置默认值。</p>
 */
public record FetchTaskLimits(
        int maxRuntimeSeconds,
        int maxPages,
        int maxItems,
        int maxConcurrentRequests,
        int maxResponseBytes,
        int logMaxChars
) {

    public static FetchTaskLimits from(JSONObject limits, AdminFetchSettings settings) {
        int runtimeDefault = settings != null ? settings.maxRuntimeSeconds() : 1800;
        int pagesDefault = settings != null ? settings.maxPages() : 1000;
        int itemsDefault = settings != null ? settings.maxItems() : 200000;
        int concurrentDefault = settings != null ? settings.maxConcurrentRequests() : 2;
        int bytesDefault = settings != null ? settings.maxResponseBytes() : 5242880;
        int logDefault = settings != null ? settings.logMaxChars() : 8000;

        return new FetchTaskLimits(
                positiveInt(limits, "max_runtime_seconds", runtimeDefault),
                positiveInt(limits, "max_pages", pagesDefault),
                positiveInt(limits, "max_items", itemsDefault),
                positiveInt(limits, "max_concurrent_requests", concurrentDefault),
                positiveInt(limits, "max_response_bytes", bytesDefault),
                positiveInt(limits, "log_max_chars", logDefault)
        );
    }

    private static int positiveInt(JSONObject limits, String key, int defaultValue) {
        if (limits == null || !limits.containsKey(key)) {
            return defaultValue;
        }
        Object v = limits.get(key);
        if (v instanceof Number n) {
            int value = n.intValue();
            return value > 0 ? value : defaultValue;
        }
        if (v != null) {
            try {
                int value = Integer.parseInt(v.toString().trim());
                return value > 0 ? value : defaultValue;
            } catch (NumberFormatException ignored) {
                // 非法值回退默认值
            }
        }
        return defaultValue;
    }
}
