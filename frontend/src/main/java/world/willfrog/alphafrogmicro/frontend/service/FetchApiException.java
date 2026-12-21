package world.willfrog.alphafrogmicro.frontend.service;

/**
 * 管理员抓取任务控制面的统一业务异常。
 *
 * <p>控制器和统一异常处理都会把它映射成固定结构的错误体：
 * {@code {"error":"错误说明","errorCode":"机器可读的错误码"}}，HTTP 状态码由
 * {@link #getHttpStatus()} 决定。错误码与状态码的约定见 impl-contract.md 第 5 节：
 * <ul>
 *   <li>400：{@code INVALID_PARAM}、{@code INVALID_EXECUTION_OPTIONS}、{@code JOB_NOT_FOUND}、
 *       {@code IDEMPOTENCY_KEY_REQUIRED}</li>
 *   <li>403：{@code FORBIDDEN}</li>
 *   <li>409：{@code IDEMPOTENCY_KEY_CONFLICT}、{@code IDEMPOTENCY_IN_PROGRESS}、
 *       {@code INVALID_STATUS_TRANSITION}</li>
 *   <li>429：{@code QUOTA_EXCEEDED}</li>
 * </ul>
 * </p>
 */
public class FetchApiException extends RuntimeException {

    private final int httpStatus;
    private final String errorCode;

    public FetchApiException(int httpStatus, String errorCode, String message) {
        super(message);
        this.httpStatus = httpStatus;
        this.errorCode = errorCode;
    }

    public int getHttpStatus() {
        return httpStatus;
    }

    public String getErrorCode() {
        return errorCode;
    }

    public static FetchApiException badRequest(String errorCode, String message) {
        return new FetchApiException(400, errorCode, message);
    }

    public static FetchApiException forbidden() {
        return new FetchApiException(403, "FORBIDDEN", "Forbidden");
    }

    public static FetchApiException conflict(String errorCode, String message) {
        return new FetchApiException(409, errorCode, message);
    }

    public static FetchApiException tooManyRequests(String errorCode, String message) {
        return new FetchApiException(429, errorCode, message);
    }

    public static FetchApiException notFound(String errorCode, String message) {
        return new FetchApiException(404, errorCode, message);
    }

    public static FetchApiException internalError(String errorCode, String message) {
        return new FetchApiException(500, errorCode, message);
    }
}
