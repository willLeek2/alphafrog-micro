package world.willfrog.alphafrogmicro.frontend.service;

import world.willfrog.alphafrogmicro.common.fetchcontrol.FetchSecretRedactor;

/**
 * 抓取任务错误文本的脱敏与截断工具（控制面写库前的兜底）。
 *
 * <p>执行侧（domesticFetchService）在生成结果消息时已经做过一次脱敏和截断，
 * 控制面写数据库前再按同样的规则做一次兜底，防止异常数据把数据库字段或日志撑爆，
 * 也防止把 token、密码、api-key、access-key 之类凭据写进尝试表。</p>
 *
 * <p>脱敏规则与执行侧共用 {@link FetchSecretRedactor}（定义在 common 模块）：
 * 除常见键值形式外，{@code Authorization: Bearer xxx} 和 {@code Authorization: Token xxx}
 * 会把方案词与凭据整段替换成 {@code ***}。</p>
 *
 * <p>截断上限与配置默认值对齐：错误摘要 500 字符、请求参数摘要 2000 字符、
 * 上游错误消息 4000 字符、任务日志消息按热配置 {@code log_max_chars}（默认 8000）。</p>
 */
public final class FetchTextSanitizer {

    public static final int ERROR_SUMMARY_MAX_CHARS = 500;
    public static final int REQUEST_PARAMS_SUMMARY_MAX_CHARS = 2000;
    public static final int UPSTREAM_ERROR_MESSAGE_MAX_CHARS = 4000;
    public static final int ERROR_CODE_MAX_CHARS = 128;
    public static final int DATA_SOURCE_MAX_CHARS = 128;

    private FetchTextSanitizer() {
    }

    /**
     * 脱敏后截断：先把常见的 token/密码类取值替换成 ***，再截断到最多 maxChars 个字符。
     *
     * @param text     原始文本，可为 null
     * @param maxChars 最大保留字符数，小于等于 0 时直接返回 null
     * @return 处理后的文本；输入为 null 时返回 null
     */
    public static String sanitize(String text, int maxChars) {
        if (text == null) {
            return null;
        }
        if (maxChars <= 0) {
            return null;
        }
        String redacted = redact(text);
        if (redacted.length() <= maxChars) {
            return redacted;
        }
        return redacted.substring(0, maxChars);
    }

    /**
     * 只做脱敏、不截断。规则与执行侧 {@code FetchRedaction#redact(String)} 完全一致。
     */
    public static String redact(String text) {
        return FetchSecretRedactor.redact(text);
    }

    public static String sanitizeErrorSummary(String text) {
        return sanitize(text, ERROR_SUMMARY_MAX_CHARS);
    }

    public static String sanitizeRequestParamsSummary(String text) {
        return sanitize(text, REQUEST_PARAMS_SUMMARY_MAX_CHARS);
    }

    public static String sanitizeUpstreamErrorMessage(String text) {
        return sanitize(text, UPSTREAM_ERROR_MESSAGE_MAX_CHARS);
    }

    public static String sanitizeMessage(String text, int logMaxChars) {
        int limit = logMaxChars > 0 ? logMaxChars : 8000;
        return sanitize(text, limit);
    }

    public static String truncate(String text, int maxChars) {
        if (text == null || maxChars <= 0) {
            return null;
        }
        return text.length() <= maxChars ? text : text.substring(0, maxChars);
    }
}
