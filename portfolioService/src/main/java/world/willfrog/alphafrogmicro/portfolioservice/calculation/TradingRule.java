package world.willfrog.alphafrogmicro.portfolioservice.calculation;

import java.math.BigDecimal;
import java.util.Objects;

/**
 * 回测交易规则：手数与涨跌停比例。构造时一次传入全部字段，之后不再修改。
 */
public record TradingRule(
        BigDecimal ashareLotSize,
        BigDecimal ashareLotStep,
        BigDecimal starLotSize,
        BigDecimal starLotStep,
        BigDecimal ashareLimitPct,
        BigDecimal starLimitPct
) {
    public TradingRule {
        ashareLotSize = requireValue(ashareLotSize, "ashareLotSize");
        ashareLotStep = requireValue(ashareLotStep, "ashareLotStep");
        starLotSize = requireValue(starLotSize, "starLotSize");
        starLotStep = requireValue(starLotStep, "starLotStep");
        ashareLimitPct = requireValue(ashareLimitPct, "ashareLimitPct");
        starLimitPct = requireValue(starLimitPct, "starLimitPct");
    }

    private static BigDecimal requireValue(BigDecimal value, String name) {
        return Objects.requireNonNull(value, name);
    }
}
