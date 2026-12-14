package world.willfrog.alphafrogmicro.portfolioservice.service.impl;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.junit.jupiter.MockitoExtension;
import world.willfrog.alphafrogmicro.portfolioservice.domain.PortfolioHoldingPo;
import world.willfrog.alphafrogmicro.portfolioservice.domain.PortfolioTradePo;
import world.willfrog.alphafrogmicro.portfolioservice.dto.TradeCreateItem;
import world.willfrog.alphafrogmicro.portfolioservice.dto.TradeCreateRequest;
import world.willfrog.alphafrogmicro.portfolioservice.exception.BizException;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.HoldingMapper;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.PortfolioMapper;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.TradeMapper;
import world.willfrog.alphafrogmicro.portfolioservice.market.MarketQuotePort;

import java.math.BigDecimal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class TradeServiceImplTest {

    @Mock
    private TradeMapper tradeMapper;
    @Mock
    private PortfolioMapper portfolioMapper;
    @Mock
    private HoldingMapper holdingMapper;
    @Mock
    private MarketQuotePort marketQuotePort;

    private TradeServiceImpl service;

    @BeforeEach
    void setUp() {
        service = new TradeServiceImpl(tradeMapper, portfolioMapper, holdingMapper, marketQuotePort);
        Mockito.lenient().when(portfolioMapper.lockActive(1L, "7")).thenReturn(1L);
        Mockito.lenient().when(holdingMapper.listByPortfolio(1L, "7")).thenReturn(List.of());
        Mockito.lenient().when(tradeMapper.listAll(1L, "7")).thenReturn(List.of());
    }

    @Test
    void acceptsFourDecimalFundAndThreeDecimalEtfPrices() {
        when(marketQuotePort.requireTradable(anyString(), anyString(), any(), any())).thenAnswer(invocation ->
                new MarketQuotePort.TradableAsset(invocation.getArgument(0), invocation.getArgument(1),
                        "名称", "SSE", "CNY"));
        TradeCreateRequest request = new TradeCreateRequest();
        request.setItems(List.of(
                item("000001.OF", "fund", "588.0875", "2.4277"),
                item("510300.SH", "etf", "100", "3.852")
        ));

        assertEquals(2, service.createTrades(1L, "7", request).size());
        verify(tradeMapper, org.mockito.Mockito.times(2)).insert(any());
    }

    @Test
    void rollsBackWhenDeletingTheBuyThatCoversALaterSell() {
        when(tradeMapper.listAll(1L, "7")).thenReturn(List.of(
                stored(1L, "2024-01-03", "BUY", "10"),
                stored(2L, "2024-01-10", "SELL", "4")
        ));

        BizException error = assertThrows(BizException.class, () -> service.deleteTrade(1L, "7", 1L));
        assertEquals(400, error.getCode().getCode());
        verify(tradeMapper, never()).deleteById(anyLong(), anyString(), anyLong());
        verify(holdingMapper, never()).deleteByPortfolioId(anyLong(), anyString());
    }

    @Test
    void rejectsMoreThanSixDecimalPlacesBeforeWriting() {
        TradeCreateRequest request = new TradeCreateRequest();
        request.setItems(List.of(item("000001.OF", "fund", "1.0000001", "2.4277")));

        assertThrows(BizException.class, () -> service.createTrades(1L, "7", request));
        verify(tradeMapper, never()).insert(any());
    }

    @Test
    void rejectsANegativeFeeAndASlippageWithMoreThanSixDecimals() {
        TradeCreateRequest negativeFee = new TradeCreateRequest();
        TradeCreateItem feeItem = item("000001.OF", "fund", "1", "2.4277");
        feeItem.setFee(new BigDecimal("-0.01"));
        negativeFee.setItems(List.of(feeItem));
        BizException feeError = assertThrows(BizException.class, () -> service.createTrades(1L, "7", negativeFee));
        assertEquals("费用不能小于 0", feeError.getMessage());

        TradeCreateRequest fineSlippage = new TradeCreateRequest();
        TradeCreateItem slippageItem = item("000001.OF", "fund", "1", "2.4277");
        slippageItem.setSlippage(new BigDecimal("0.0000001"));
        fineSlippage.setItems(List.of(slippageItem));
        BizException slippageError = assertThrows(BizException.class, () -> service.createTrades(1L, "7", fineSlippage));
        assertEquals("费用和滑点最多保留 6 位小数", slippageError.getMessage());
        verify(tradeMapper, never()).insert(any());
    }

    private static TradeCreateItem item(String symbol, String type, String quantity, String price) {
        TradeCreateItem item = new TradeCreateItem();
        item.setSymbol(symbol);
        item.setSymbolType(type);
        item.setEventType("BUY");
        item.setQuantity(new BigDecimal(quantity));
        item.setPrice(new BigDecimal(price));
        item.setTradeDate("2024-01-03");
        return item;
    }

    private static PortfolioTradePo stored(Long id, String date, String side, String quantity) {
        PortfolioTradePo trade = new PortfolioTradePo();
        trade.setId(id);
        trade.setPortfolioId(1L);
        trade.setUserId("7");
        trade.setSymbol("600519.SH");
        trade.setSymbolType("stock");
        trade.setCurrency("CNY");
        trade.setEventType(side);
        trade.setQuantity(new BigDecimal(quantity));
        trade.setPrice(new BigDecimal("10"));
        trade.setTradeDate(date);
        return trade;
    }
}
