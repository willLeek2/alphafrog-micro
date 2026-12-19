package world.willfrog.alphafrogmicro.domestic.fetch;

import com.alibaba.fastjson.JSON;

import java.util.regex.Pattern;

/**
 * 凭据脱敏与文本截断工具。
 * <p>错误摘要、请求参数摘要、上游错误原文和失败调试请求都只保留“脱敏后再截断”的文本，
 * 避免 TuShare token、Tiingo token 等凭据明文落库或进消息队列。</p>
 */
public final class FetchRedaction {

    /** JSON 字段形式：{"token":"xxx"} / {"api_key": "xxx"} 等 */
    private static final Pattern JSON_SECRET = Pattern.compile(
            "(?i)(\"(?:token|access_token|api_key|apikey|secret|password)\"\\s*:\\s*\")[^\"]*(\")");

    /** URL 查询串或普通 key=value 形式：token=xxx（前面允许是 ?、&、空白、引号、括号或行首） */
    private static final Pattern KEY_VALUE_SECRET = Pattern.compile(
            "(?i)((?:^|[?&\\s\"'(,;])(?:token|access_token|api_key|apikey|secret|password)=)[^&\\s\"']+");

    /** HTTP 头形式：Authorization: Token xxx */
    private static final Pattern AUTH_HEADER_SECRET = Pattern.compile(
            "(?i)((?:authorization|x-api-key)\\s*[:=]\\s*)(?:Token\\s+)?[^\\s,;\"']+");

    private static final String MASK = "***";

    private FetchRedaction() {
    }

    /**
     * 把文本里出现的 token / api_key / secret / password 值替换为 {@code ***}。
     * null 或空串原样返回。
     */
    public static String redact(String text) {
        if (text == null || text.isEmpty()) {
            return text;
        }
        String result = JSON_SECRET.matcher(text).replaceAll("$1" + MASK + "$2");
        result = KEY_VALUE_SECRET.matcher(result).replaceAll("$1" + MASK);
        result = AUTH_HEADER_SECRET.matcher(result).replaceAll("$1" + MASK);
        return result;
    }

    /** 先脱敏，再按字符数截断（超过 maxChars 时只保留前 maxChars 个字符）。 */
    public static String redactAndTruncate(String text, int maxChars) {
        return truncate(redact(text), maxChars);
    }

    /** 按字符数截断；null 原样返回。 */
    public static String truncate(String text, int maxChars) {
        if (text == null) {
            return null;
        }
        if (maxChars <= 0 || text.length() <= maxChars) {
            return text;
        }
        return text.substring(0, maxChars);
    }

    /** 把请求参数对象序列化成 JSON，脱敏后截断，用于 requestParamsSummary。 */
    public static String summarizeParams(Object params, int maxChars) {
        if (params == null) {
            return null;
        }
        try {
            return redactAndTruncate(JSON.toJSONString(params), maxChars);
        } catch (Exception e) {
            return redactAndTruncate(String.valueOf(params), maxChars);
        }
    }
}
