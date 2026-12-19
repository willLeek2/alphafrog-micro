package world.willfrog.alphafrogmicro.domestic.fetch;

import com.alibaba.fastjson.JSON;
import world.willfrog.alphafrogmicro.common.fetchcontrol.FetchSecretRedactor;

/**
 * 凭据脱敏与文本截断工具。
 * <p>错误摘要、请求参数摘要、上游错误原文和失败调试请求都只保留“脱敏后再截断”的文本，
 * 避免 TuShare token、Tiingo token、密码、api-key、access-key 等凭据明文落库或进消息队列。</p>
 *
 * <p>脱敏规则与执行侧、控制面共用 {@link FetchSecretRedactor}（定义在 common 模块），
 * 保证两边对同一段文本的掩码结果一致；本类只额外提供截断、参数摘要序列化等执行侧工具方法。</p>
 */
public final class FetchRedaction {

    private FetchRedaction() {
    }

    /**
     * 把文本里出现的 token / api-key / access-key / secret / password / passwd 等敏感值，
     * 以及 {@code Authorization: Bearer xxx}、{@code Authorization: Token xxx} 的整段凭据
     * 替换为 {@code ***}。null 或空串原样返回。
     */
    public static String redact(String text) {
        return FetchSecretRedactor.redact(text);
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
