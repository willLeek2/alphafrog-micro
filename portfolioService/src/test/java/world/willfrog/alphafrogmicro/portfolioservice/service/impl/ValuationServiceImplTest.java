package world.willfrog.alphafrogmicro.portfolioservice.service.impl;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import world.willfrog.alphafrogmicro.portfolioservice.domain.PortfolioPo;
import world.willfrog.alphafrogmicro.portfolioservice.domain.PortfolioTradePo;
import world.willfrog.alphafrogmicro.portfolioservice.exception.BizException;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.PortfolioMapper;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.TradeMapper;
import world.willfrog.alphafrogmicro.portfolioservice.market.MarketQuotePort;

import java.math.BigDecimal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ValuationServiceImplTest {

    @Mock
    private PortfolioMapper portfolioMapper;
    @Mock
    private TradeMapper tradeMapper;
    @Mock
    private MarketQuotePort marketQuotePort;
    @InjectMocks
    private ValuationServiceImpl service;

    @Test
    void historicalNegativeHoldingKeepsTheReplayMessage() {
        PortfolioPo portfolio = new PortfolioPo();
        portfolio.setBaseCurrency("CNY");
        when(portfolioMapper.findByIdAndUser(1L, "u")).thenReturn(portfolio);
        when(tradeMapper.listAll(1L, "u")).thenReturn(List.of(
                trade(1L, "2024-01-02", "BUY", "1"),
                trade(2L, "2024-01-03", "SELL", "2")));

        BizException error = assertThrows(BizException.class, () -> service.valuate(1L, "u", "2024-01-03"));

        assertTrue(error.getMessage().contains("2024-01-03"));
        assertTrue(error.getMessage().contains("持仓数量为负"));
    }

    private static PortfolioTradePo trade(long id, String date, String side, String quantity) {
        PortfolioTradePo trade = new PortfolioTradePo();
        trade.setId(id);
        trade.setSymbol("600000.SH");
        trade.setSymbolType("stock");
        trade.setCurrency("CNY");
        trade.setTradeDate(date);
        trade.setEventType(side);
        trade.setQuantity(new BigDecimal(quantity));
        trade.setPrice(new BigDecimal("10"));
        return trade;
    }
}
