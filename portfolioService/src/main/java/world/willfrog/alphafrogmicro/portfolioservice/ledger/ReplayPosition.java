package world.willfrog.alphafrogmicro.portfolioservice.ledger;

import java.math.BigDecimal;

public record ReplayPosition(
        String symbol,
        String symbolType,
        String currency,
        String exchange,
        BigDecimal quantity,
        BigDecimal avgCost
) {
}
