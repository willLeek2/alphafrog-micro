package world.willfrog.alphafrogmicro.portfolioservice.discipline;

/**
 * 现金目标行的约定写法。方案允许把现金写成一项目标；分仓快照里现金在
 * {@code cashBalance}，不在持仓列表，所以检查与下单都按这个保留代码识别。
 */
public final class DisciplineCash {
    public static final String SYMBOL_CASH = "CASH";
    public static final String SYMBOL_CASH_CN = "现金";

    private DisciplineCash() {
    }

    public static boolean isCashSymbol(String symbol) {
        if (symbol == null) {
            return false;
        }
        String value = symbol.trim();
        return SYMBOL_CASH.equalsIgnoreCase(value) || SYMBOL_CASH_CN.equals(value);
    }
}
