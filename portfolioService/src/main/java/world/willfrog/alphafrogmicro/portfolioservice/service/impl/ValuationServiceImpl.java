package world.willfrog.alphafrogmicro.portfolioservice.service.impl;

import org.springframework.stereotype.Service;
import world.willfrog.alphafrogmicro.common.dto.ResponseCode;
import world.willfrog.alphafrogmicro.portfolioservice.domain.PortfolioPo;
import world.willfrog.alphafrogmicro.portfolioservice.domain.PortfolioTradePo;
import world.willfrog.alphafrogmicro.portfolioservice.dto.ValuationResponse;
import world.willfrog.alphafrogmicro.portfolioservice.exception.BizException;
import world.willfrog.alphafrogmicro.portfolioservice.ledger.HoldingReplay;
import world.willfrog.alphafrogmicro.portfolioservice.ledger.NegativeHoldingException;
import world.willfrog.alphafrogmicro.portfolioservice.ledger.MarketCalendarPolicy;
import world.willfrog.alphafrogmicro.portfolioservice.ledger.ReplayLeg;
import world.willfrog.alphafrogmicro.portfolioservice.ledger.ReplayPosition;
import world.willfrog.alphafrogmicro.portfolioservice.ledger.ValuationMath;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.PortfolioMapper;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.TradeMapper;
import world.willfrog.alphafrogmicro.portfolioservice.market.MarketQuotePort;
import world.willfrog.alphafrogmicro.portfolioservice.service.ValuationService;

import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;

@Service
public class ValuationServiceImpl implements ValuationService {
    private final PortfolioMapper portfolioMapper;
    private final TradeMapper tradeMapper;
    private final MarketQuotePort marketQuotePort;

    public ValuationServiceImpl(PortfolioMapper portfolioMapper,
                                TradeMapper tradeMapper,
                                MarketQuotePort marketQuotePort) {
        this.portfolioMapper = portfolioMapper;
        this.tradeMapper = tradeMapper;
        this.marketQuotePort = marketQuotePort;
    }

    @Override
    public ValuationResponse valuate(Long portfolioId, String userId, String dateText) {
        PortfolioPo portfolio = portfolioMapper.findByIdAndUser(portfolioId, userId);
        if (portfolio == null) {
            throw new BizException(ResponseCode.DATA_NOT_FOUND, "组合不存在或已归档");
        }
        LocalDate valuationDate = dateText == null || dateText.isBlank()
                ? LocalDate.now(MarketCalendarPolicy.SHANGHAI)
                : parseDate(dateText);
        List<ReplayLeg> legs = new ArrayList<>();
        for (PortfolioTradePo trade : tradeMapper.listAll(portfolioId, userId)) {
            if (trade.getTradeDate() == null || trade.getQuantity() == null || trade.getPrice() == null) {
                continue;
            }
            LocalDate tradeDate = LocalDate.parse(trade.getTradeDate());
            if (tradeDate.isAfter(valuationDate)) {
                continue;
            }
            legs.add(new ReplayLeg(
                    trade.getId() == null ? 0L : trade.getId(),
                    trade.getSymbol(),
                    trade.getSymbolType(),
                    trade.getCurrency(),
                    trade.getExchange(),
                    tradeDate,
                    trade.getEventType(),
                    trade.getQuantity(),
                    trade.getPrice()
            ));
        }
        List<ReplayPosition> positions;
        try {
            positions = HoldingReplay.replay(legs);
        } catch (NegativeHoldingException ex) {
            throw new BizException(ResponseCode.PARAM_ERROR, ex.getMessage());
        }
        List<ValuationMath.PricedLine> lines = new ArrayList<>();
        for (ReplayPosition position : positions) {
            MarketQuotePort.PriceMark mark = marketQuotePort.mark(
                    position.symbol(), position.symbolType(), valuationDate, position.avgCost());
            lines.add(new ValuationMath.PricedLine(
                    position.symbol(),
                    mark.symbolName(),
                    position.symbolType(),
                    position.currency(),
                    position.quantity(),
                    position.avgCost(),
                    mark.price(),
                    mark.priceDate(),
                    mark.priceStatus()
            ));
        }
        String baseCurrency = portfolio.getBaseCurrency() == null || portfolio.getBaseCurrency().isBlank()
                ? "CNY" : portfolio.getBaseCurrency();
        return ValuationMath.assemble(valuationDate.toString(), baseCurrency, lines);
    }

    private static LocalDate parseDate(String raw) {
        try {
            return LocalDate.parse(raw.trim().substring(0, Math.min(10, raw.trim().length())));
        } catch (DateTimeParseException | StringIndexOutOfBoundsException ex) {
            throw new BizException(ResponseCode.PARAM_ERROR, "日期格式应为 yyyy-MM-dd");
        }
    }
}
