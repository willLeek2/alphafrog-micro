package world.willfrog.alphafrogmicro.domestic.fetch;

/**
 * 一次上游（TuShare / Tiingo 等）请求失败时记录下来的原始错误信息。
 * <p>记录到 {@link FetchTaskContext} 里，任务最终失败时由 {@link FetchErrorClassifier} 归类并生成 error_detail。</p>
 */
public final class FetchUpstreamError {

    public enum Kind {
        /** 网络连接失败、DNS、读取超时等网络层异常 */
        NETWORK,
        /** HTTP 状态码非 200 */
        HTTP_STATUS,
        /** HTTP 200 且 JSON 可解析，但业务 code != 0 */
        BUSINESS_ERROR,
        /** HTTP 200 但响应不是预期结构（非 JSON、缺少 fields/items/data 等） */
        UNEXPECTED_RESPONSE,
        /** 本地配置问题：token 未配置 */
        CONFIG_MISSING_TOKEN
    }

    private final Kind kind;
    private final String dataSource;
    private final String apiName;
    private final String upstreamErrorCode;
    private final String upstreamErrorMessage;
    private final Integer httpStatus;
    private final String exceptionType;
    private final String requestParamsSummary;
    private final long occurredAt;

    public FetchUpstreamError(Kind kind,
                              String dataSource,
                              String apiName,
                              String upstreamErrorCode,
                              String upstreamErrorMessage,
                              Integer httpStatus,
                              String exceptionType,
                              String requestParamsSummary,
                              long occurredAt) {
        this.kind = kind;
        this.dataSource = dataSource;
        this.apiName = apiName;
        this.upstreamErrorCode = upstreamErrorCode;
        this.upstreamErrorMessage = upstreamErrorMessage;
        this.httpStatus = httpStatus;
        this.exceptionType = exceptionType;
        this.requestParamsSummary = requestParamsSummary;
        this.occurredAt = occurredAt;
    }

    public Kind getKind() {
        return kind;
    }

    public String getDataSource() {
        return dataSource;
    }

    public String getApiName() {
        return apiName;
    }

    public String getUpstreamErrorCode() {
        return upstreamErrorCode;
    }

    public String getUpstreamErrorMessage() {
        return upstreamErrorMessage;
    }

    public Integer getHttpStatus() {
        return httpStatus;
    }

    public String getExceptionType() {
        return exceptionType;
    }

    public String getRequestParamsSummary() {
        return requestParamsSummary;
    }

    public long getOccurredAt() {
        return occurredAt;
    }
}
