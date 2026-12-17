package world.willfrog.externalinfo.ingestion;

/**
 * 知识库"写入失败、读原文失败"的唯一错误载体。
 *
 * <p>携带固定错误码（见 {@link RagErrorCodes}）与对应的 HTTP 状态码，
 * 入库的 Dubbo 实现和内网 HTTP 控制器都按这两个字段向外返回，
 * 不再把写入失败吞成"成功写入 0 条"。</p>
 */
public class RagOperationException extends RuntimeException {

    private final String errorCode;
    private final int httpStatus;

    public RagOperationException(String errorCode, int httpStatus, String message) {
        super(message);
        this.errorCode = errorCode;
        this.httpStatus = httpStatus;
    }

    public RagOperationException(String errorCode, int httpStatus, String message, Throwable cause) {
        super(message, cause);
        this.errorCode = errorCode;
        this.httpStatus = httpStatus;
    }

    /** 固定错误码（RagErrorCodes 中的常量）。 */
    public String getErrorCode() {
        return errorCode;
    }

    /** 对外的 HTTP 状态码。 */
    public int getHttpStatus() {
        return httpStatus;
    }
}
