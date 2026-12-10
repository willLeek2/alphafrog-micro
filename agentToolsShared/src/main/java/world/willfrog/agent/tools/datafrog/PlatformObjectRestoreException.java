package world.willfrog.agent.tools.datafrog;

import java.util.Map;

/**
 * 已登记平台对象在二次使用时无法还原成本地表格。错误码与首次挂载失败对齐。
 */
public final class PlatformObjectRestoreException extends RuntimeException {

    public static final String CODE_UNAVAILABLE = "PLATFORM_OBJECT_UNAVAILABLE";
    public static final String CODE_CHECKSUM_MISMATCH = "PLATFORM_OBJECT_CHECKSUM_MISMATCH";

    public static final String UNCACHED_COPY_REMOVED =
            "超过上限的对象副本已被清理，需要重新挂载";

    private final String errorCode;
    private final Map<String, Object> details;

    public PlatformObjectRestoreException(String errorCode, String message, Map<String, Object> details) {
        super(message);
        this.errorCode = errorCode;
        this.details = details == null ? Map.of() : Map.copyOf(details);
    }

    public PlatformObjectRestoreException(String errorCode, String message,
                                          Map<String, Object> details, Throwable cause) {
        super(message, cause);
        this.errorCode = errorCode;
        this.details = details == null ? Map.of() : Map.copyOf(details);
    }

    public String errorCode() {
        return errorCode;
    }

    public Map<String, Object> details() {
        return details;
    }
}
