package world.willfrog.alphafrogmicro.portfolioservice.calculation;

/**
 * 计算对象类别。本版实现 {@link #MARKET_INSTRUMENT}；
 * {@link #PORTFOLIO_RESULT} 与 {@link #EXTERNAL} 只占位，调用时返回未支持。
 */
public enum CalculationObjectType {
    MARKET_INSTRUMENT,
    PORTFOLIO_RESULT,
    EXTERNAL;

    public boolean isReserved() {
        return this == PORTFOLIO_RESULT || this == EXTERNAL;
    }

    public static CalculationObjectType parse(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new InvalidCalculationRequestException("objectType 不能为空");
        }
        String token = raw.trim();
        try {
            return CalculationObjectType.valueOf(token);
        } catch (IllegalArgumentException ex) {
            throw new InvalidCalculationRequestException("objectType 不支持: " + token);
        }
    }
}
