package world.willfrog.agent.platform.service;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 模型调用成功时的原始请求与响应片段（未脱敏、未拼接 JSON）。
 *
 * <p>调用入口只负责把调用现场已经拿到的请求地址、请求方法、请求头、请求体、响应状态码、响应头、
 * 响应体原样装进本对象；<b>不在调用线程组装 JSON、不做脱敏、不做截断</b>。真正的
 * {@code {"request":{"url","method","headers","body"},"response":{"statusCode","headers","body"}}}
 * JSON 转义与拼接由 {@link AgentRunTraceDetailWriter} 在后台写入线程执行，随后交给
 * {@link AgentRunTraceCredentialMasker} 的 {@code RAW_HTTP} 规则统一脱敏。</p>
 *
 * <p>本对象是不可变值对象：构造时把请求头/响应头复制成不可修改的有序映射，避免调用方在入队后
 * 修改原始 Map 影响后台线程看到的内容。字段允许为空（例如流式响应没有保留真实响应头时
 * {@code responseHeaders} 可为空映射），{@link #hasContent()} 用来判断是否至少有一项内容需要落库。</p>
 *
 * @param requestUrl        请求完整地址（含查询参数，由脱敏器按敏感参数名替换参数值）
 * @param requestMethod     请求方法，例如 {@code POST}
 * @param requestHeaders    请求头；允许为 null
 * @param requestBody       请求体原文（JSON 或纯文本）；允许为 null
 * @param responseStatusCode 响应 HTTP 状态码；允许为 null
 * @param responseHeaders   响应头；允许为 null
 * @param responseBody      响应体原文（流式响应为结束时的聚合响应 JSON）；允许为 null
 */
public record AgentRunTraceRawHttp(
        String requestUrl,
        String requestMethod,
        Map<String, String> requestHeaders,
        String requestBody,
        Integer responseStatusCode,
        Map<String, String> responseHeaders,
        String responseBody) {

    public AgentRunTraceRawHttp {
        requestHeaders = immutableHeaderCopy(requestHeaders);
        responseHeaders = immutableHeaderCopy(responseHeaders);
    }

    /**
     * 是否至少带有一项可落库的原始请求或响应内容。
     *
     * <p>全部字段为 null/空字符串/空请求头且没有状态码时返回 false，写入服务据此不写
     * {@code RAW_HTTP} 行（"为空/无内容的类型不写行"）。</p>
     */
    public boolean hasContent() {
        return hasText(requestUrl)
                || hasText(requestMethod)
                || hasHeaders(requestHeaders)
                || hasText(requestBody)
                || responseStatusCode != null
                || hasHeaders(responseHeaders)
                || hasText(responseBody);
    }

    private static Map<String, String> immutableHeaderCopy(Map<String, String> headers) {
        if (headers == null) {
            return null;
        }
        if (headers.isEmpty()) {
            return Collections.emptyMap();
        }
        return Collections.unmodifiableMap(new LinkedHashMap<>(headers));
    }

    private static boolean hasText(String value) {
        return value != null && !value.isEmpty();
    }

    private static boolean hasHeaders(Map<String, String> headers) {
        return headers != null && !headers.isEmpty();
    }
}
