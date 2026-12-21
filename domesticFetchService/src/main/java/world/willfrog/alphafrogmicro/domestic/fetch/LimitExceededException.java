package world.willfrog.alphafrogmicro.domestic.fetch;

/**
 * 单个任务超过资源上限时抛出（运行时长、页数、条数、并发等待、响应体大小）。
 * 执行侧根据 limitName/actualValue/limitValue 上报 limit_detail 与 error_detail。
 */
public class LimitExceededException extends RuntimeException {

    public static final String MAX_RUNTIME_SECONDS = "max_runtime_seconds";
    public static final String MAX_PAGES = "max_pages";
    public static final String MAX_ITEMS = "max_items";
    public static final String MAX_CONCURRENT_REQUESTS = "max_concurrent_requests";
    public static final String MAX_RESPONSE_BYTES = "max_response_bytes";

    private final String limitName;
    private final long actualValue;
    private final long limitValue;

    public LimitExceededException(String limitName, long actualValue, long limitValue) {
        super("超过资源上限 " + limitName + "：实际 " + actualValue + "，上限 " + limitValue);
        this.limitName = limitName;
        this.actualValue = actualValue;
        this.limitValue = limitValue;
    }

    public String getLimitName() {
        return limitName;
    }

    public long getActualValue() {
        return actualValue;
    }

    public long getLimitValue() {
        return limitValue;
    }
}
