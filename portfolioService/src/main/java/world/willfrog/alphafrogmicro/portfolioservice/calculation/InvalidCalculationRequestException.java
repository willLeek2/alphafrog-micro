package world.willfrog.alphafrogmicro.portfolioservice.calculation;

import world.willfrog.alphafrogmicro.common.dto.ResponseCode;

/**
 * 计算对象请求参数不合法。服务层可映射为 HTTP 400。
 */
public class InvalidCalculationRequestException extends RuntimeException {
    public InvalidCalculationRequestException(String message) {
        super(message);
    }

    public ResponseCode getResponseCode() {
        return ResponseCode.PARAM_ERROR;
    }
}
