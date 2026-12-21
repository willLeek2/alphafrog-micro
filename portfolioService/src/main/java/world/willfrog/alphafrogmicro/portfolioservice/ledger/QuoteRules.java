package world.willfrog.alphafrogmicro.portfolioservice.ledger;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * 把行情里的双精度价格收成 6 位小数后再比较，基金净值按 4 位小数对齐。
 */
public final class QuoteRules {
    private QuoteRules() {
    }

    public static BigDecimal fromDouble(double value) {
        return BigDecimal.valueOf(value).setScale(6, RoundingMode.HALF_UP);
    }

    public static boolean withinRawBand(BigDecimal price, double low, double high) {
        BigDecimal normalized = price.setScale(6, RoundingMode.HALF_UP);
        BigDecimal lowBound = fromDouble(low);
        BigDecimal highBound = fromDouble(high);
        return normalized.compareTo(lowBound) >= 0 && normalized.compareTo(highBound) <= 0;
    }

    public static boolean matchesUnitNav(BigDecimal price, double unitNav) {
        BigDecimal quoted = BigDecimal.valueOf(unitNav).setScale(4, RoundingMode.HALF_UP);
        BigDecimal paid = price.setScale(4, RoundingMode.HALF_UP);
        return paid.compareTo(quoted) == 0;
    }

    public static int decimalScale(BigDecimal value) {
        if (value == null) {
            return 0;
        }
        return Math.max(value.stripTrailingZeros().scale(), 0);
    }
}
