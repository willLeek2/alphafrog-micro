package world.willfrog.alphafrogmicro.frontend.service;

import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 抓取任务错误文本的脱敏与截断工具（控制面写库前的兜底）。
 *
 * <p>执行侧（domesticFetchService）在生成结果消息时已经做过一次脱敏和截断，
 * 控制面写数据库前再按同样的规则做一次兜底，防止异常数据把数据库字段或日志撑爆，
 * 也防止把 token、密码之类凭据写进尝试表。</p>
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

    /** 敏感字段替换：形如 token=xxx、password: xxx、"token":"xxx" 的值统一替换成 ***。 */
    private static final Pattern SENSITIVE_PATTERN = Pattern.compile(
            "(?i)(\"?(?:token|password|passwd|secret|authorization|api[_-]?key|access[_-]?key)\"?\\s*[=:]\\s*\"?)([^\"\\s,&;}]+)");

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
     * 只做脱敏、不截断。
     */
    public static String redact(String text) {
        if (text == null || text.isEmpty()) {
            return text;
        }
        Matcher matcher = SENSITIVE_PATTERN.matcher(text);
        if (!matcher.find()) {
            return text;
        }
        StringBuilder sb = new StringBuilder();
        int last = 0;
        do {
            sb.append(text, last, matcher.start());
            sb.append(matcher.group(1)).append("***");
            last = matcher.end();
        } while (matcher.find());
        sb.append(text, last, text.length());
        return sb.toString();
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
