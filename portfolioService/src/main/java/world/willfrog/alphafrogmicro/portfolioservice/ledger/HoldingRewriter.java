package world.willfrog.alphafrogmicro.portfolioservice.ledger;

import org.springframework.stereotype.Component;
import world.willfrog.alphafrogmicro.portfolioservice.domain.PortfolioHoldingPo;
import world.willfrog.alphafrogmicro.portfolioservice.domain.PortfolioSiloPo;
import world.willfrog.alphafrogmicro.portfolioservice.domain.PortfolioTradePo;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.HoldingMapper;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 按一个分仓的全部流水重算持仓：先删该分仓的持仓，再整批写回。
 * 只删该分仓，另一个分仓的持仓不受影响；重放也只喂该分仓的流水。
 */
@Component
public class HoldingRewriter {
    private final HoldingMapper holdingMapper;

    public HoldingRewriter(HoldingMapper holdingMapper) {
        this.holdingMapper = holdingMapper;
    }

    /** trades 必须是该分仓的全部流水（已有加本次），负持仓抛 400。 */
    public void rewriteFromTrades(Long portfolioId, String userId, PortfolioSiloPo silo, List<PortfolioTradePo> trades) {
        rewrite(portfolioId, userId, silo, HoldingReplay.replayPortfolioTrades(trades));
    }

    public void rewrite(Long portfolioId, String userId, PortfolioSiloPo silo, List<ReplayPosition> positions) {
        Map<String, String> knownExchanges = new HashMap<>();
        for (PortfolioHoldingPo holding : holdingMapper.listByPortfolio(portfolioId, userId, silo.getId())) {
            knownExchanges.put(holding.getSymbol() + "|" + holding.getSymbolType() + "|" + holding.getCurrency(),
                    holding.getExchange());
        }
        holdingMapper.deleteBySilo(portfolioId, userId, silo.getId());
        if (positions.isEmpty()) {
            return;
        }
        List<PortfolioHoldingPo> rows = new ArrayList<>();
        for (ReplayPosition position : positions) {
            String exchange = position.exchange();
            if (exchange == null || exchange.isBlank()) {
                exchange = knownExchanges.get(position.symbol() + "|" + position.symbolType() + "|" + position.currency());
            }
            PortfolioHoldingPo row = new PortfolioHoldingPo();
            row.setPortfolioId(portfolioId);
            row.setUserId(userId);
            row.setSiloId(silo.getId());
            row.setSymbol(position.symbol());
            row.setSymbolType(position.symbolType());
            row.setCurrency(position.currency());
            row.setExchange(exchange);
            row.setPositionSide("LONG");
            row.setQuantity(position.quantity());
            row.setAvgCost(position.avgCost());
            row.setExtJson("{}");
            rows.add(row);
        }
        holdingMapper.insertBatch(rows);
    }
}
