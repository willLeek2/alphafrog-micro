package world.willfrog.alphafrogmicro.portfolioservice.ledger;

import java.math.BigDecimal;
import java.time.LocalDate;

/**
 * 参与持仓重放的一笔买卖。其他流水类型不改变持仓。
 */
public record ReplayLeg(
        long id,
        String symbol,
        String symbolType,
        String currency,
        String exchange,
        LocalDate tradeDate,
        String eventType,
        BigDecimal quantity,
        BigDecimal price
) {
}
