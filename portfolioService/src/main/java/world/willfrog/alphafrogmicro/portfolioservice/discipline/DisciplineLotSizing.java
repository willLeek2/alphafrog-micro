package world.willfrog.alphafrogmicro.portfolioservice.discipline;

import java.math.BigDecimal;
import java.math.RoundingMode;

/**
 * 纪律规则下单手数。场内股票和场内基金按手取整；科创板（代码 688/689）一手 200；境内场外基金按份、不取整。
 */
public final class DisciplineLotSizing {
    private static final BigDecimal ASHARE_LOT = new BigDecimal("100");
    private static final BigDecimal STAR_LOT = new BigDecimal("200");
    private static final int QTY_SCALE = 6;

    private DisciplineLotSizing() {
    }

    public static BigDecimal roundBuy(String symbol, String symbolType, BigDecimal rawQty,
                                      BigDecimal price, BigDecimal cash) {
        if (rawQty == null || rawQty.signum() <= 0 || price == null || price.signum() <= 0
                || cash == null || cash.signum() <= 0) {
            return BigDecimal.ZERO;
        }
        BigDecimal lot = lotSize(symbol, symbolType);
        BigDecimal maxByCash = cash.divide(price, QTY_SCALE, RoundingMode.DOWN);
        if (maxByCash.signum() <= 0) {
            return BigDecimal.ZERO;
        }
        BigDecimal capped = rawQty.min(maxByCash);
        if (lot == null) {
            return capped.signum() <= 0 ? BigDecimal.ZERO : capped;
        }
        if (cash.compareTo(lot.multiply(price)) < 0) {
            return BigDecimal.ZERO;
        }
        BigDecimal lots = capped.divideToIntegralValue(lot);
        if (lots.signum() <= 0) {
            return BigDecimal.ZERO;
        }
        return lots.multiply(lot);
    }

    public static BigDecimal roundSell(String symbol, String symbolType, BigDecimal rawQty, BigDecimal holding) {
        if (rawQty == null || holding == null || holding.signum() <= 0) {
            return BigDecimal.ZERO;
        }
        BigDecimal desired = rawQty.abs();
        if (desired.signum() <= 0) {
            return BigDecimal.ZERO;
        }
        BigDecimal lot = lotSize(symbol, symbolType);
        if (lot == null) {
            return desired.min(holding);
        }
        if (holding.compareTo(lot) < 0) {
            return BigDecimal.ZERO;
        }
        BigDecimal ceiled = desired.divide(lot, 0, RoundingMode.CEILING).multiply(lot);
        if (ceiled.compareTo(holding) <= 0) {
            return ceiled;
        }
        BigDecimal maxLots = holding.divideToIntegralValue(lot);
        if (maxLots.signum() <= 0) {
            return BigDecimal.ZERO;
        }
        return maxLots.multiply(lot);
    }

    static BigDecimal lotSize(String symbol, String symbolType) {
        String type = symbolType == null ? "" : symbolType.trim();
        if ("fund".equals(type)) {
            return null;
        }
        if ("stock".equals(type) || "etf".equals(type)) {
            return isStar(symbol) ? STAR_LOT : ASHARE_LOT;
        }
        return null;
    }

    static boolean isStar(String symbol) {
        if (symbol == null || symbol.isBlank()) {
            return false;
        }
        String code = symbol.trim();
        int dot = code.indexOf('.');
        if (dot >= 0) {
            code = code.substring(0, dot);
        }
        return code.startsWith("688") || code.startsWith("689");
    }
}
