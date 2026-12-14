package world.willfrog.alphafrogmicro.portfolioservice.ledger;

import java.time.LocalDate;

/**
 * 按时间重放时，某一天的持仓变成了负数。
 */
public class NegativeHoldingException extends RuntimeException {
    private final LocalDate tradeDate;
    private final String symbol;

    public NegativeHoldingException(LocalDate tradeDate, String symbol) {
        super("操作会导致 " + tradeDate + " 起 " + symbol + " 持仓数量为负，请先调整后续卖出记录");
        this.tradeDate = tradeDate;
        this.symbol = symbol;
    }

    public LocalDate getTradeDate() {
        return tradeDate;
    }

    public String getSymbol() {
        return symbol;
    }
}
