package world.willfrog.alphafrogmicro.portfolioservice.calculation;

import java.util.Set;

/**
 * 行情标的类别，取值与现有组合服务 {@code symbolType} 一致。
 */
public final class SymbolTypes {
    public static final String STOCK = "stock";
    public static final String ETF = "etf";
    public static final String INDEX = "index";
    public static final String FUND = "fund";
    public static final String US_STOCK = "us_stock";
    public static final String US_FUND = "us_fund";

    public static final Set<String> ALL = Set.of(STOCK, ETF, INDEX, FUND, US_STOCK, US_FUND);

    private SymbolTypes() {
    }

    public static boolean isKnown(String symbolType) {
        return symbolType != null && ALL.contains(symbolType);
    }
}
