package world.willfrog.alphafrogmicro.portfolioservice.exception;

import lombok.Getter;
import world.willfrog.alphafrogmicro.common.dto.ResponseCode;

@Getter
public class ResultSnapshotException extends BizException {
    private final String errorCode;

    public ResultSnapshotException(ResponseCode code, String errorCode, String message) {
        super(code, message);
        this.errorCode = errorCode;
    }

    public static ResultSnapshotException notFound(String message) {
        return new ResultSnapshotException(ResponseCode.DATA_NOT_FOUND, "PORTFOLIO_NOT_FOUND", message);
    }

    public static ResultSnapshotException snapshotNotFound() {
        return new ResultSnapshotException(ResponseCode.DATA_NOT_FOUND, "SNAPSHOT_NOT_FOUND", "结果不存在");
    }

    public static ResultSnapshotException hashMismatch() {
        return new ResultSnapshotException(
                ResponseCode.BUSINESS_ERROR, "CONTENT_HASH_MISMATCH", "结果内容校验失败，无法打开");
    }

    public static ResultSnapshotException conflict(String errorCode, String message) {
        return new ResultSnapshotException(ResponseCode.DATA_EXIST, errorCode, message);
    }

    public static ResultSnapshotException unprocessable(String errorCode, String message) {
        return new ResultSnapshotException(ResponseCode.BUSINESS_ERROR, errorCode, message);
    }

    public static ResultSnapshotException badRequest(String message) {
        return new ResultSnapshotException(ResponseCode.PARAM_ERROR, "PARAM_ERROR", message);
    }
}
