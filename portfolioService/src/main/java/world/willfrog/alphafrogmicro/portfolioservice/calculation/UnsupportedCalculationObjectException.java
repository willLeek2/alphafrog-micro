package world.willfrog.alphafrogmicro.portfolioservice.calculation;

import world.willfrog.alphafrogmicro.common.dto.ResponseCode;

/**
 * 预留计算对象类别本版未实现。服务层可映射为 HTTP 422。
 */
public class UnsupportedCalculationObjectException extends RuntimeException {
    private final CalculationObjectType objectType;

    public UnsupportedCalculationObjectException(CalculationObjectType objectType) {
        super("计算对象类别 " + objectType.name() + " 未支持");
        this.objectType = objectType;
    }

    public CalculationObjectType getObjectType() {
        return objectType;
    }

    public ResponseCode getResponseCode() {
        return ResponseCode.BUSINESS_ERROR;
    }
}
