package world.willfrog.alphafrogmicro.portfolioservice.service.impl;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import world.willfrog.alphafrogmicro.common.dto.ResponseCode;
import world.willfrog.alphafrogmicro.portfolioservice.constants.PortfolioConstants;
import world.willfrog.alphafrogmicro.portfolioservice.domain.PortfolioPo;
import world.willfrog.alphafrogmicro.portfolioservice.domain.PortfolioSiloPo;
import world.willfrog.alphafrogmicro.portfolioservice.domain.PortfolioTradePo;
import world.willfrog.alphafrogmicro.portfolioservice.dto.SiloSnapshot;
import world.willfrog.alphafrogmicro.portfolioservice.dto.ValuationResponse;
import world.willfrog.alphafrogmicro.portfolioservice.exception.BizException;
import world.willfrog.alphafrogmicro.portfolioservice.ledger.ValuationMath;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.PortfolioMapper;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.PortfolioSiloMapper;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.TradeMapper;
import world.willfrog.alphafrogmicro.portfolioservice.market.MarketQuotePort;
import world.willfrog.alphafrogmicro.portfolioservice.service.CashFlowService;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class ValuationServiceImplTest {

    @Mock
    private PortfolioMapper portfolioMapper;
    @Mock
    private TradeMapper tradeMapper;
    @Mock
    private PortfolioSiloMapper siloMapper;
    @Mock
    private CashFlowService cashFlowService;
    @Mock
    private MarketQuotePort marketQuotePort;
    @InjectMocks
    private ValuationServiceImpl service;

    @Test
    void historicalNegativeHoldingKeepsTheReplayMessage() {
        PortfolioPo portfolio = portfolio();
        when(portfolioMapper.findByIdAndUser(1L, "u")).thenReturn(portfolio);
        when(siloMapper.listByPortfolio(1L, "u")).thenReturn(List.of(silo(5L, "MANUAL")));
        when(tradeMapper.listAll(1L, "u", 5L)).thenReturn(List.of(
                trade(1L, "2024-01-02", "BUY", "1"),
                trade(2L, "2024-01-03", "SELL", "2")));

        BizException error = assertThrows(BizException.class, () -> service.valuate(1L, "u", "2024-01-03", null));

        assertTrue(error.getMessage().contains("2024-01-03"));
        assertTrue(error.getMessage().contains("持仓数量为负"));
    }

    @Test
    void twoSilosAreCombinedWithCashSummedAndPositionsTagged() {
        when(portfolioMapper.findByIdAndUser(1L, "u")).thenReturn(portfolio());
        when(siloMapper.listByPortfolio(1L, "u")).thenReturn(List.of(silo(5L, "MANUAL"), silo(6L, "DISCIPLINE")));
        when(tradeMapper.listAll(1L, "u", 5L)).thenReturn(List.of(
                trade(1L, "2024-01-02", "BUY", "100")));
        when(tradeMapper.listAll(1L, "u", 6L)).thenReturn(List.of(
                fund(2L, "2024-01-02", "10")));
        when(marketQuotePort.mark(eq("600000.SH"), eq("stock"), eq(LocalDate.parse("2024-01-05")), argThat(v -> v != null && v.compareTo(new BigDecimal("10")) == 0)))
                .thenReturn(new MarketQuotePort.PriceMark(new BigDecimal("12"), "2024-01-05", "EXACT_DATE", "浦发银行", "CNY"));
        when(marketQuotePort.mark(eq("000001.OF"), eq("fund"), eq(LocalDate.parse("2024-01-05")), argThat(v -> v != null && v.compareTo(new BigDecimal("2")) == 0)))
                .thenReturn(new MarketQuotePort.PriceMark(new BigDecimal("2.5"), "2024-01-05", "EXACT_DATE", "华夏成长", "CNY"));
        when(cashFlowService.cashAmounts(1L, "u", 5L, LocalDate.parse("2024-01-05")))
                .thenReturn(List.of(new ValuationMath.CashAmount("CNY", new BigDecimal("300"))));
        when(cashFlowService.cashAmounts(1L, "u", 6L, LocalDate.parse("2024-01-05")))
                .thenReturn(List.of(new ValuationMath.CashAmount("CNY", new BigDecimal("50"))));

        ValuationResponse response = service.valuate(1L, "u", "2024-01-05", null);

        assertEquals(Boolean.FALSE, response.getMultiCurrencyMixed());
        assertEquals("CNY", response.getCurrency());
        // 合计查询时顶层分仓为空，持仓明细各自带分仓。
        assertNull(response.getSilo());
        assertEquals(2, response.getPositions().size());
        assertEquals("MANUAL", response.getPositions().get(0).getSilo());
        assertEquals("DISCIPLINE", response.getPositions().get(1).getSilo());
        assertEquals(new BigDecimal("1200.00"), response.getPositions().get(0).getMarketValue());
        assertEquals(new BigDecimal("25.00"), response.getPositions().get(1).getMarketValue());
        assertEquals(new BigDecimal("1225.00"), response.getTotalValue());
        assertEquals(new BigDecimal("350.00"), response.getCashBalance());
        // 净值 = 持仓市值 + 现金。
        assertEquals(new BigDecimal("1575.00"), response.getNetValue());
        assertEquals(1, response.getCurrencyTotals().size());
        assertEquals(new BigDecimal("350.00"), response.getCurrencyTotals().get(0).getCashBalance());
        assertEquals(new BigDecimal("1575.00"), response.getCurrencyTotals().get(0).getNetValue());
    }

    @Test
    void singleSiloValuationCarriesTheSiloNameAndItsOwnCash() {
        when(portfolioMapper.findByIdAndUser(1L, "u")).thenReturn(portfolio());
        when(siloMapper.findByPortfolioAndSilo(1L, "DISCIPLINE")).thenReturn(silo(6L, "DISCIPLINE"));
        when(tradeMapper.listAll(1L, "u", 6L)).thenReturn(List.of(fund(2L, "2024-01-02", "10")));
        when(marketQuotePort.mark(eq("000001.OF"), eq("fund"), eq(LocalDate.parse("2024-01-05")), argThat(v -> v != null && v.compareTo(new BigDecimal("2")) == 0)))
                .thenReturn(new MarketQuotePort.PriceMark(new BigDecimal("2.5"), "2024-01-05", "EXACT_DATE", "华夏成长", "CNY"));
        when(cashFlowService.cashAmounts(1L, "u", 6L, LocalDate.parse("2024-01-05")))
                .thenReturn(List.of(new ValuationMath.CashAmount("CNY", new BigDecimal("50"))));

        ValuationResponse response = service.valuate(1L, "u", "2024-01-05", "DISCIPLINE");

        assertEquals("DISCIPLINE", response.getSilo());
        assertEquals(1, response.getPositions().size());
        assertEquals("DISCIPLINE", response.getPositions().get(0).getSilo());
        assertEquals(new BigDecimal("25.00"), response.getTotalValue());
        assertEquals(new BigDecimal("50.00"), response.getCashBalance());
        assertEquals(new BigDecimal("75.00"), response.getNetValue());
    }

    @Test
    void snapshotOfExposesCashAndNetValueForTheDisciplineLedger() {
        PortfolioPo portfolio = portfolio();
        PortfolioSiloPo silo = silo(6L, "DISCIPLINE");
        when(tradeMapper.listAll(1L, "u", 6L)).thenReturn(List.of());
        when(cashFlowService.cashAmounts(1L, "u", 6L, LocalDate.parse("2024-01-05")))
                .thenReturn(List.of(new ValuationMath.CashAmount("CNY", new BigDecimal("80"))));

        SiloSnapshot snapshot = service.snapshotOf(portfolio, "u", silo, LocalDate.parse("2024-01-05"));

        assertEquals(1L, snapshot.getPortfolioId());
        assertEquals("DISCIPLINE", snapshot.getSilo());
        // 空仓时市值是 0 而不是空值，净值就是现金。
        assertEquals(new BigDecimal("0.00"), snapshot.getMarketValue());
        assertEquals(new BigDecimal("80.00"), snapshot.getCashBalance());
        assertEquals(new BigDecimal("80.00"), snapshot.getNetValue());
        assertEquals("2024-01-05", snapshot.getValuationDate());
        assertEquals(Boolean.FALSE, snapshot.getMultiCurrencyMixed());
        assertEquals(java.util.Map.of(), snapshot.getPayload());
    }

    @Test
    void snapshotOfParsesPayloadJsonOntoSnapshot() {
        PortfolioPo portfolio = portfolio();
        PortfolioSiloPo silo = silo(6L, "DISCIPLINE");
        silo.setPayloadJson("{\"latestRunId\":\"r1\"}");
        when(tradeMapper.listAll(1L, "u", 6L)).thenReturn(List.of());
        when(cashFlowService.cashAmounts(1L, "u", 6L, LocalDate.parse("2024-01-05")))
                .thenReturn(List.of());

        SiloSnapshot snapshot = service.snapshotOf(portfolio, "u", silo, LocalDate.parse("2024-01-05"));

        assertEquals("r1", ((java.util.Map<?, ?>) snapshot.getPayload()).get("latestRunId"));
    }

    @Test
    void multiCurrencyLeavesTopLevelAmountsEmptyButKeepsPerCurrencyCash() {
        when(portfolioMapper.findByIdAndUser(1L, "u")).thenReturn(portfolio());
        when(siloMapper.findByPortfolioAndSilo(1L, "MANUAL")).thenReturn(silo(5L, "MANUAL"));
        PortfolioTradePo apple = trade(2L, "2024-01-02", "BUY", "1");
        apple.setSymbol("AAPL.US");
        apple.setSymbolType("us_stock");
        apple.setCurrency("USD");
        apple.setPrice(new BigDecimal("180"));
        when(tradeMapper.listAll(1L, "u", 5L)).thenReturn(List.of(trade(1L, "2024-01-02", "BUY", "100"), apple));
        when(marketQuotePort.mark(anyString(), anyString(), any(), any())).thenAnswer(invocation -> {
            String symbol = invocation.getArgument(0);
            boolean us = symbol.endsWith(".US");
            return new MarketQuotePort.PriceMark(us ? new BigDecimal("190") : new BigDecimal("12"),
                    "2024-01-05", "EXACT_DATE", symbol, us ? "USD" : "CNY");
        });
        when(cashFlowService.cashAmounts(1L, "u", 5L, LocalDate.parse("2024-01-05"))).thenReturn(List.of(
                new ValuationMath.CashAmount("CNY", new BigDecimal("300")),
                new ValuationMath.CashAmount("USD", new BigDecimal("10"))));

        ValuationResponse response = service.valuate(1L, "u", "2024-01-05", "MANUAL");

        assertEquals(Boolean.TRUE, response.getMultiCurrencyMixed());
        assertNull(response.getCurrency());
        assertNull(response.getTotalValue());
        assertNull(response.getCashBalance());
        assertNull(response.getNetValue());
        assertEquals(2, response.getCurrencyTotals().size());
        ValuationResponse.CurrencyTotal cny = response.getCurrencyTotals().get(0);
        ValuationResponse.CurrencyTotal usd = response.getCurrencyTotals().get(1);
        assertEquals("CNY", cny.getCurrency());
        assertEquals(new BigDecimal("300.00"), cny.getCashBalance());
        assertEquals(new BigDecimal("1500.00"), cny.getNetValue());
        assertEquals("USD", usd.getCurrency());
        assertEquals(new BigDecimal("10.00"), usd.getCashBalance());
        assertEquals(new BigDecimal("200.00"), usd.getNetValue());
    }

    @Test
    void tradesAfterTheValuationDateAreNotCounted() {
        when(portfolioMapper.findByIdAndUser(1L, "u")).thenReturn(portfolio());
        when(siloMapper.findByPortfolioAndSilo(1L, "MANUAL")).thenReturn(silo(5L, "MANUAL"));
        when(tradeMapper.listAll(1L, "u", 5L)).thenReturn(List.of(
                trade(1L, "2024-01-02", "BUY", "100"),
                trade(2L, "2024-01-03", "SELL", "40")));
        when(marketQuotePort.mark(eq("600000.SH"), eq("stock"), eq(LocalDate.parse("2024-01-02")), argThat(v -> v != null && v.compareTo(new BigDecimal("10")) == 0)))
                .thenReturn(new MarketQuotePort.PriceMark(new BigDecimal("11"), "2024-01-02", "EXACT_DATE", "浦发银行", "CNY"));
        when(cashFlowService.cashAmounts(1L, "u", 5L, LocalDate.parse("2024-01-02"))).thenReturn(List.of());

        ValuationResponse response = service.valuate(1L, "u", "2024-01-02", "MANUAL");

        assertEquals(1, response.getPositions().size());
        assertEquals(0, new BigDecimal("100").compareTo(response.getPositions().get(0).getQuantity()));
        assertEquals(new BigDecimal("1100.00"), response.getTotalValue());
        assertEquals(new BigDecimal("0.00"), response.getCashBalance());
    }

    @Test
    void unknownSiloValueAndMissingSiloRecordAreRejected() {
        BizException badValue = assertThrows(BizException.class,
                () -> service.valuate(1L, "u", "2024-01-05", "OTHER"));
        assertEquals(ResponseCode.PARAM_ERROR, badValue.getCode());
        assertEquals(PortfolioConstants.MESSAGE_SILO_VALUE, badValue.getMessage());

        when(portfolioMapper.findByIdAndUser(1L, "u")).thenReturn(portfolio());
        when(siloMapper.findByPortfolioAndSilo(1L, "DISCIPLINE")).thenReturn(null);
        BizException missing = assertThrows(BizException.class,
                () -> service.valuate(1L, "u", "2024-01-05", "DISCIPLINE"));
        assertEquals(ResponseCode.DATA_NOT_FOUND, missing.getCode());
    }

    private static PortfolioPo portfolio() {
        PortfolioPo portfolio = new PortfolioPo();
        portfolio.setId(1L);
        portfolio.setUserId("u");
        portfolio.setBaseCurrency("CNY");
        return portfolio;
    }

    private static PortfolioSiloPo silo(long id, String silo) {
        PortfolioSiloPo po = new PortfolioSiloPo();
        po.setId(id);
        po.setPortfolioId(1L);
        po.setUserId("u");
        po.setSilo(silo);
        return po;
    }

    private static PortfolioTradePo trade(long id, String date, String side, String quantity) {
        PortfolioTradePo trade = new PortfolioTradePo();
        trade.setId(id);
        trade.setPortfolioId(1L);
        trade.setUserId("u");
        trade.setSiloId(5L);
        trade.setSymbol("600000.SH");
        trade.setSymbolType("stock");
        trade.setCurrency("CNY");
        trade.setTradeDate(date);
        trade.setEventType(side);
        trade.setQuantity(new BigDecimal(quantity));
        trade.setPrice(new BigDecimal("10"));
        return trade;
    }

    private static PortfolioTradePo fund(long id, String date, String quantity) {
        PortfolioTradePo trade = trade(id, date, "BUY", quantity);
        trade.setSymbol("000001.OF");
        trade.setSymbolType("fund");
        trade.setPrice(new BigDecimal("2"));
        return trade;
    }
}
