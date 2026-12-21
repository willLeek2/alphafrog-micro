package world.willfrog.alphafrogmicro.common.fetchcontrol;

import java.util.Locale;

/**
 * 抓取任务一次尝试失败时的错误分类（对应尝试表列 {@code error_category} 和结果消息里的
 * {@code error_detail.errorCategory}）。
 *
 * <p>枚举名（{@link #name()}）就是写入数据库和消息的字符串值，调用方不要另造别名。
 * 是否属于「瞬时错误」决定控制面会不会自动重试：只有 {@link #TRANSIENT_ERROR} 是瞬时错误，
 * 其余分类（包括外部接口返回不符合预期、配置错误、参数错误、超出执行上限）都不会自动重试。</p>
 */
public enum FetchErrorCategory {

    /** 缺少必填参数：任务参数里没有提供模板定义要求必填的字段。 */
    MISSING_REQUIRED_PARAM,

    /** 参数不合法：提供了必填参数，但类型、取值范围或取值集合不符合模板定义。 */
    INVALID_PARAM,

    /** 外部接口返回不符合预期：调用有响应，但返回结构、业务码或内容与我们的预期不一致。 */
    UNEXPECTED_EXTERNAL_RESPONSE,

    /** 瞬时错误：网络超时、连接失败、上游限流或 5xx 等稍后重试可能成功的错误。 */
    TRANSIENT_ERROR,

    /** 确定性配置错误：配置或参数定义本身有问题，重试也不会改变结果。 */
    DETERMINISTIC_CONFIG_ERROR,

    /** 超出执行上限：运行时长、页数、条数、并发数或响应体大小超过了配置的上限。 */
    LIMIT_EXCEEDED;

    /**
     * 是否属于瞬时错误（自动重试只会针对这类错误）。
     *
     * @return 仅 {@link #TRANSIENT_ERROR} 返回 true，其余分类都返回 false
     */
    public boolean isTransient() {
        return this == TRANSIENT_ERROR;
    }

    /**
     * 把字符串解析成枚举值，解析不了时返回 null，不抛异常。
     *
     * <p>处理规则：null 或空白字符串返回 null；先去掉首尾空白（包括 Unicode 空白），
     * 再统一转成大写后与枚举名精确比较，所以 {@code "transient_error"}、
     * {@code " TRANSIENT_ERROR "} 都能解析成 {@link #TRANSIENT_ERROR}，而拼写不同、
     * 多一段或少一段的未知值一律返回 null。</p>
     *
     * @param raw 待解析的字符串，可来自数据库旧数据或消息字段
     * @return 对应的枚举值；无法识别时返回 null
     */
    public static FetchErrorCategory fromStringOrNull(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String normalized = raw.strip().toUpperCase(Locale.ROOT);
        for (FetchErrorCategory category : values()) {
            if (category.name().equals(normalized)) {
                return category;
            }
        }
        return null;
    }
}
