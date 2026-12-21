package world.willfrog.alphafrogmicro.domestic.fetch;

import com.alibaba.fastjson.JSONObject;
import world.willfrog.alphafrogmicro.common.fetchconfig.AdminFetchSettings;
import world.willfrog.alphafrogmicro.common.fetchcontrol.FetchErrorCategory;

import java.util.Locale;

/**
 * 执行侧错误分类与 error_detail 构造。
 *
 * <p>分类口径（与实现契约 §4.7 / §6 对齐）：
 * <ul>
 *   <li>本地 token 未配置、401/403/4xx 类配置或凭据问题：{@code DETERMINISTIC_CONFIG_ERROR}。</li>
 *   <li>网络异常、读取/连接超时、HTTP 5xx/429/408、上游限频/服务繁忙/请稍后类消息：{@code TRANSIENT_ERROR}。</li>
 *   <li>上游业务错误码（参数错误、权限不足、字段不符等）与响应结构不符合预期：
 *       {@code UNEXPECTED_EXTERNAL_RESPONSE}，且 {@code suspectDefinition=true}
 *       （上游返回与本版参数定义不一致时，提示管理员复核参数定义）。</li>
 *   <li>本地校验失败（缺必填/取值不合法）：{@code MISSING_REQUIRED_PARAM} / {@code INVALID_PARAM}。</li>
 *   <li>资源超限：{@code LIMIT_EXCEEDED}（状态映射为 timeout，由消费端另行构造）。</li>
 * </ul></p>
 *
 * <p>截断口径取 admin-fetch 热配置：errorSummary 用 {@code error_summary_max_chars}（默认 500）、
 * requestParamsSummary 用 {@code request_params_summary_max_chars}（默认 2000）、
 * upstreamErrorMessage 用 {@code upstream_error_max_chars}（默认 4000）；全部先脱敏 token 再截断。</p>
 */
public final class FetchErrorClassifier {

    public static final int DEFAULT_MAX_ERROR_SUMMARY_CHARS = 500;
    public static final int DEFAULT_MAX_REQUEST_PARAMS_SUMMARY_CHARS = 2000;
    public static final int DEFAULT_MAX_UPSTREAM_ERROR_MESSAGE_CHARS = 4000;

    private FetchErrorClassifier() {
    }

    public record Classification(FetchErrorCategory category, boolean suspectDefinition) {
    }

    /**
     * 按上游错误原始信息归类。
     */
    public static Classification classify(FetchUpstreamError err) {
        if (err == null) {
            return new Classification(FetchErrorCategory.UNEXPECTED_EXTERNAL_RESPONSE, true);
        }
        switch (err.getKind()) {
            case CONFIG_MISSING_TOKEN:
                return new Classification(FetchErrorCategory.DETERMINISTIC_CONFIG_ERROR, false);
            case NETWORK:
                return new Classification(FetchErrorCategory.TRANSIENT_ERROR, false);
            case HTTP_STATUS: {
                Integer status = err.getHttpStatus();
                int code = status == null ? 0 : status;
                if (code == 429 || code == 408 || code >= 500) {
                    return new Classification(FetchErrorCategory.TRANSIENT_ERROR, false);
                }
                if (code >= 400) {
                    // HTTP 4xx（除 429/408）：按契约归为确定性配置错误，并标记疑似定义/配置需复核
                    return new Classification(FetchErrorCategory.DETERMINISTIC_CONFIG_ERROR, true);
                }
                return new Classification(FetchErrorCategory.UNEXPECTED_EXTERNAL_RESPONSE, true);
            }
            case UNEXPECTED_RESPONSE:
                return new Classification(FetchErrorCategory.UNEXPECTED_EXTERNAL_RESPONSE, true);
            case BUSINESS_ERROR:
            default:
                return classifyBusinessMessage(err.getUpstreamErrorCode(), err.getUpstreamErrorMessage());
        }
    }

    /**
     * 上游业务错误（HTTP 200 且 code != 0）的细分：
     * token 无效/未配置类 -> DETERMINISTIC_CONFIG_ERROR；
     * 限频/繁忙/超时/服务不可用类 -> TRANSIENT_ERROR；
     * 其余（参数错误、权限不足、字段不符等）-> UNEXPECTED_EXTERNAL_RESPONSE 且 suspectDefinition=true。
     */
    public static Classification classifyBusinessMessage(String code, String msg) {
        String text = ((code == null ? "" : code) + " " + (msg == null ? "" : msg)).toLowerCase(Locale.ROOT);
        if (containsAny(text,
                "token不对", "token 不对", "token不对", "token无效", "token 无效", "token不存在", "token不存在",
                "token过期", "token已过期", "token有误", "invalid token", "token is invalid", "token expired",
                "token验证失败", "请提供token", "未配置token")) {
            return new Classification(FetchErrorCategory.DETERMINISTIC_CONFIG_ERROR, false);
        }
        if (containsAny(text,
                "每分钟", "每小时", "每天最多", "访问频率", "调用频率", "请求频率", "频率超限", "频率限制", "限频", "限流",
                "超过限制", "超过上限", "超过最大", "超过允许", "次数限制", "访问次数", "调用次数",
                "rate limit", "ratelimit", "too many", "quota", "throttl",
                "系统繁忙", "服务繁忙", "服务器繁忙", "服务暂不可用", "服务不可用", "暂时不可用", "请稍后", "请稍后再试",
                "超时", "timeout", "timed out", "unavailable", "internal server error", "bad gateway",
                "gateway timeout", "系统错误", "服务异常", "服务内部错误",
                "额度已用尽", "硬停", "quota exhausted")) {
            return new Classification(FetchErrorCategory.TRANSIENT_ERROR, false);
        }
        return new Classification(FetchErrorCategory.UNEXPECTED_EXTERNAL_RESPONSE, true);
    }

    private static boolean containsAny(String text, String... keywords) {
        for (String keyword : keywords) {
            if (text.contains(keyword)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 生成上游错误的错误摘要（供 errorSummary 与 message 使用）。
     */
    public static String summarize(FetchUpstreamError err) {
        if (err == null) {
            return "未知上游错误";
        }
        String source = err.getDataSource() == null ? "上游" : err.getDataSource();
        String api = err.getApiName();
        String apiPart = (api == null || api.isBlank()) ? "" : " 接口 " + api;
        switch (err.getKind()) {
            case CONFIG_MISSING_TOKEN:
                return source + " token 未配置";
            case NETWORK: {
                String exType = err.getExceptionType() == null ? "网络异常" : err.getExceptionType();
                String exMsg = err.getUpstreamErrorMessage();
                return source + apiPart + " 请求网络异常: " + exType + (exMsg == null ? "" : ": " + exMsg);
            }
            case HTTP_STATUS: {
                String body = err.getUpstreamErrorMessage();
                return source + apiPart + " 返回 HTTP " + err.getHttpStatus()
                        + (body == null || body.isBlank() ? "" : ": " + body);
            }
            case BUSINESS_ERROR:
                return source + apiPart + " 返回错误码 " + err.getUpstreamErrorCode()
                        + (err.getUpstreamErrorMessage() == null ? "" : ": " + err.getUpstreamErrorMessage());
            case UNEXPECTED_RESPONSE:
            default:
                return source + apiPart + " 响应不符合预期: "
                        + (err.getUpstreamErrorMessage() == null ? "" : err.getUpstreamErrorMessage());
        }
    }

    /**
     * 构造结果消息里的 error_detail 对象（camelCase 字段，与契约 §4.3 一致）。
     * 所有文本字段先脱敏再截断；null 字段不写入（fastjson 默认省略 null）。
     */
    public static JSONObject buildErrorDetail(FetchErrorCategory category,
                                              String errorSummary,
                                              String dataSource,
                                              String apiName,
                                              String requestParamsSummary,
                                              String upstreamErrorCode,
                                              String upstreamErrorMessage,
                                              long occurredAtEpochMillis,
                                              Integer attemptNo,
                                              boolean suspectDefinition) {
        return buildErrorDetail(category, errorSummary, dataSource, apiName, requestParamsSummary,
                upstreamErrorCode, upstreamErrorMessage, occurredAtEpochMillis, attemptNo,
                suspectDefinition, null);
    }

    public static JSONObject buildErrorDetail(FetchErrorCategory category,
                                              String errorSummary,
                                              String dataSource,
                                              String apiName,
                                              String requestParamsSummary,
                                              String upstreamErrorCode,
                                              String upstreamErrorMessage,
                                              long occurredAtEpochMillis,
                                              Integer attemptNo,
                                              boolean suspectDefinition,
                                              AdminFetchSettings settings) {
        AdminFetchSettings effective = settings != null ? settings : AdminFetchSettings.defaults();
        int summaryMax = positiveOrDefault(effective.errorSummaryMaxChars(), DEFAULT_MAX_ERROR_SUMMARY_CHARS);
        int paramsSummaryMax = positiveOrDefault(effective.requestParamsSummaryMaxChars(),
                DEFAULT_MAX_REQUEST_PARAMS_SUMMARY_CHARS);
        int upstreamMsgMax = positiveOrDefault(effective.upstreamErrorMaxChars(),
                DEFAULT_MAX_UPSTREAM_ERROR_MESSAGE_CHARS);
        JSONObject detail = new JSONObject();
        if (category != null) {
            detail.put("errorCategory", category.name());
        }
        detail.put("errorSummary", FetchRedaction.redactAndTruncate(errorSummary, summaryMax));
        if (dataSource != null) {
            detail.put("dataSource", dataSource);
        }
        if (apiName != null && !apiName.isBlank()) {
            detail.put("apiName", apiName);
        }
        if (requestParamsSummary != null) {
            detail.put("requestParamsSummary",
                    FetchRedaction.redactAndTruncate(requestParamsSummary, paramsSummaryMax));
        }
        if (upstreamErrorCode != null) {
            detail.put("upstreamErrorCode", upstreamErrorCode);
        }
        if (upstreamErrorMessage != null) {
            detail.put("upstreamErrorMessage",
                    FetchRedaction.redactAndTruncate(upstreamErrorMessage, upstreamMsgMax));
        }
        detail.put("occurredAt", occurredAtEpochMillis);
        if (attemptNo != null) {
            detail.put("attemptNo", attemptNo);
        }
        detail.put("suspectDefinition", suspectDefinition);
        return detail;
    }

    private static int positiveOrDefault(int value, int fallback) {
        return value > 0 ? value : fallback;
    }
}
