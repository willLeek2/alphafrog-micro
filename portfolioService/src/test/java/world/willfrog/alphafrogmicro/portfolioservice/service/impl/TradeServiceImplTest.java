package world.willfrog.alphafrogmicro.portfolioservice.service.impl;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.Mockito;
import org.mockito.junit.jupiter.MockitoExtension;
import world.willfrog.alphafrogmicro.common.dto.ResponseCode;
import world.willfrog.alphafrogmicro.portfolioservice.constants.PortfolioConstants;
import world.willfrog.alphafrogmicro.portfolioservice.domain.PortfolioCashFlowPo;
import world.willfrog.alphafrogmicro.portfolioservice.domain.PortfolioHoldingPo;
import world.willfrog.alphafrogmicro.portfolioservice.domain.PortfolioPo;
import world.willfrog.alphafrogmicro.portfolioservice.domain.PortfolioSiloPo;
import world.willfrog.alphafrogmicro.portfolioservice.domain.PortfolioTradePo;
import world.willfrog.alphafrogmicro.portfolioservice.dto.TradeCreateItem;
import world.willfrog.alphafrogmicro.portfolioservice.dto.TradeCreateRequest;
import world.willfrog.alphafrogmicro.portfolioservice.dto.TradeResponse;
import world.willfrog.alphafrogmicro.portfolioservice.exception.BizException;
import world.willfrog.alphafrogmicro.portfolioservice.ledger.HoldingRewriter;
import world.willfrog.alphafrogmicro.portfolioservice.ledger.TradeAssembler;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.HoldingMapper;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.PortfolioCashFlowMapper;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.PortfolioMapper;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.PortfolioSiloMapper;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.TradeMapper;
import world.willfrog.alphafrogmicro.portfolioservice.market.MarketQuotePort;
import world.willfrog.alphafrogmicro.portfolioservice.service.CashFlowService;
import world.willfrog.alphafrogmicro.portfolioservice.service.ValuationService;

import java.math.BigDecimal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 单笔买卖：真实的流水组装、持仓重算、现金检查和分仓服务，只有数据库访问用替身。
 */
@ExtendWith(MockitoExtension.class)
class TradeServiceImplTest {

    private static final long MANUAL_ID = 10L;

    @Mock
    private TradeMapper tradeMapper;
    @Mock
    private PortfolioMapper portfolioMapper;
    @Mock
    private HoldingMapper holdingMapper;
    @Mock
    private MarketQuotePort marketQuotePort;
    @Mock
    private PortfolioSiloMapper siloMapper;
    @Mock
    private PortfolioCashFlowMapper cashFlowMapper;

    private TradeServiceImpl service;

    @BeforeEach
    void setUp() {
        PortfolioSiloServiceImpl siloService = new PortfolioSiloServiceImpl(siloMapper, portfolioMapper,
                Mockito.mock(ValuationService.class));
        service = new TradeServiceImpl(tradeMapper, portfolioMapper, new HoldingRewriter(holdingMapper), siloMapper,
                new CashFlowServiceImpl(cashFlowMapper, portfolioMapper, siloMapper), siloService,
                new TradeAssembler(marketQuotePort));
        Mockito.lenient().when(portfolioMapper.lockActive(1L, "7")).thenReturn(1L);
        Mockito.lenient().when(portfolioMapper.findByIdAndUser(1L, "7")).thenReturn(portfolio());
        Mockito.lenient().when(siloMapper.findByPortfolioAndSilo(1L, "MANUAL")).thenReturn(silo(MANUAL_ID, "MANUAL"));
        Mockito.lenient().when(siloMapper.findByPortfolioAndSilo(1L, "DISCIPLINE")).thenReturn(silo(11L, "DISCIPLINE"));
        Mockito.lenient().when(siloMapper.findById(1L, MANUAL_ID)).thenReturn(silo(MANUAL_ID, "MANUAL"));
        Mockito.lenient().when(siloMapper.listByPortfolio(1L, "7"))
                .thenReturn(List.of(silo(MANUAL_ID, "MANUAL"), silo(11L, "DISCIPLINE")));
        Mockito.lenient().when(holdingMapper.listByPortfolio(1L, "7", MANUAL_ID)).thenReturn(List.of());
        Mockito.lenient().when(tradeMapper.listAll(1L, "7", MANUAL_ID)).thenReturn(List.of());
        Mockito.lenient().when(cashFlowMapper.listBySilo(1L, "7", MANUAL_ID, null))
                .thenReturn(List.of(flow(1L, "2024-01-01", "CASH_IN", "100000")));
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

        List<TradeResponse> created = service.createTrades(1L, "7", request);

        assertEquals(2, created.size());
        // 不传分仓按手动分仓，返回里带分仓名。
        assertEquals("MANUAL", created.get(0).getSilo());
        assertEquals("MANUAL", created.get(1).getSilo());
        verify(tradeMapper, times(2)).insert(any());
        // 每笔成交各写一条现金流水，再只重算手动分仓的持仓。
        verify(cashFlowMapper, times(2)).insert(any());
        verify(holdingMapper).deleteBySilo(1L, "7", MANUAL_ID);
        verify(holdingMapper, never()).deleteBySilo(1L, "7", 11L);
        ArgumentCaptor<List<PortfolioHoldingPo>> rows = ArgumentCaptor.forClass(List.class);
        verify(holdingMapper).insertBatch(rows.capture());
        assertEquals(2, rows.getValue().size());
        assertEquals(MANUAL_ID, rows.getValue().get(0).getSiloId());
    }

    @Test
    void rollsBackWhenDeletingTheBuyThatCoversALaterSell() {
        when(tradeMapper.findById(1L, "7", 1L)).thenReturn(stored(1L, "2024-01-03", "BUY", "10"));
        when(tradeMapper.listAll(1L, "7", MANUAL_ID)).thenReturn(List.of(
                stored(1L, "2024-01-03", "BUY", "10"),
                stored(2L, "2024-01-10", "SELL", "4")
        ));

        BizException error = assertThrows(BizException.class, () -> service.deleteTrade(1L, "7", 1L));

        assertEquals(400, error.getCode().getCode());
        assertTrue(error.getMessage().contains("持仓数量为负"));
        verify(tradeMapper, never()).deleteById(anyLong(), anyString(), anyLong());
        verify(holdingMapper, never()).deleteBySilo(anyLong(), anyString(), anyLong());
        verify(cashFlowMapper, never()).deleteByTradeId(anyLong(), anyLong());
    }

    @Test
    void deletesTheCashFlowBeforeTheTradeSoTheForeignKeyCannotOrphanIt() {
        when(tradeMapper.findById(1L, "7", 1L)).thenReturn(stored(1L, "2024-01-03", "BUY", "10"));
        when(tradeMapper.listAll(1L, "7", MANUAL_ID)).thenReturn(List.of(stored(1L, "2024-01-03", "BUY", "10")));

        service.deleteTrade(1L, "7", 1L);

        // 现金流表的 trade_id 外键是 ON DELETE SET NULL：成交先删，流水上的 trade_id 就被置空，再按 trade_id 删不到它，余额会留着已删成交的金额。
        InOrder order = Mockito.inOrder(cashFlowMapper, tradeMapper);
        order.verify(cashFlowMapper).deleteByTradeId(1L, 1L);
        order.verify(tradeMapper).deleteById(1L, "7", 1L);
    }

    @Test
    void rejectsMoreThanSixDecimalPlacesBeforeWriting() {
        TradeCreateRequest request = new TradeCreateRequest();
        request.setItems(List.of(item("000001.OF", "fund", "1.0000001", "2.4277")));

        assertThrows(BizException.class, () -> service.createTrades(1L, "7", request));
        verify(tradeMapper, never()).insert(any());
        verify(cashFlowMapper, never()).insert(any());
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

    @Test
    void buyWithoutCashRecordsAnAutoDepositEqualToTheGap() {
        Mockito.when(cashFlowMapper.listBySilo(1L, "7", MANUAL_ID, null)).thenReturn(List.of());
        stubTradable();
        TradeCreateRequest request = new TradeCreateRequest();
        request.setItems(List.of(item("510300.SH", "etf", "100", "10")));

        List<TradeResponse> created = service.createTrades(1L, "7", request);

        TradeResponse trade = created.get(0);
        assertEquals("MANUAL", trade.getSilo());
        assertEquals(0, new BigDecimal("1000.000000").compareTo(trade.getAutoDeposit().getAmount()));
        assertEquals("CNY", trade.getAutoDeposit().getCurrency());
        // 先写补记的入金再写成交自己的流水：同一天里入金的编号更小，按编号累计时先入金后扣款。
        ArgumentCaptor<PortfolioCashFlowPo> flows = ArgumentCaptor.forClass(PortfolioCashFlowPo.class);
        verify(cashFlowMapper, times(2)).insert(flows.capture());
        PortfolioCashFlowPo deposit = flows.getAllValues().get(0);
        assertEquals("CASH_IN", deposit.getDirection());
        assertEquals(CashFlowService.SOURCE_DEPOSIT, deposit.getSource());
        assertEquals("2024-01-03", deposit.getBusinessDate());
        assertEquals("CNY", deposit.getCurrency());
        assertEquals(CashFlowService.NOTE_AUTO_SUPPLEMENT, deposit.getNote());
        assertEquals(0, new BigDecimal("1000").compareTo(deposit.getAmount()));
        PortfolioCashFlowPo out = flows.getAllValues().get(1);
        assertEquals("CASH_OUT", out.getDirection());
        assertEquals(CashFlowService.SOURCE_TRADE, out.getSource());
        verify(holdingMapper).deleteBySilo(1L, "7", MANUAL_ID);
    }

    @Test
    void aDepositDatedBeforeTheBuyCoversItButOneDatedAfterLeavesAGap() {
        stubTradable();
        TradeCreateRequest request = new TradeCreateRequest();
        request.setItems(List.of(item("510300.SH", "etf", "100", "10")));

        Mockito.when(cashFlowMapper.listBySilo(1L, "7", MANUAL_ID, null))
                .thenReturn(List.of(flow(1L, "2024-01-02", "CASH_IN", "1000")));
        assertNull(service.createTrades(1L, "7", request).get(0).getAutoDeposit());
        verify(cashFlowMapper, times(1)).insert(any());

        // 入金在买入之后才到账，按业务日期顺序累计时买入那天现金为负，缺口按买入当天的金额补记。
        Mockito.when(cashFlowMapper.listBySilo(1L, "7", MANUAL_ID, null))
                .thenReturn(List.of(flow(1L, "2024-01-04", "CASH_IN", "100000")));
        TradeResponse toppedUp = service.createTrades(1L, "7", request).get(0);
        assertEquals(0, new BigDecimal("1000.000000").compareTo(toppedUp.getAutoDeposit().getAmount()));
        verify(cashFlowMapper, times(3)).insert(any());
    }

    @Test
    void manualInputIntoDisciplineSiloIsRejected() {
        TradeCreateRequest request = new TradeCreateRequest();
        request.setSilo("DISCIPLINE");
        request.setItems(List.of(item("510300.SH", "etf", "100", "10")));

        BizException error = assertThrows(BizException.class, () -> service.createTrades(1L, "7", request));

        assertEquals(PortfolioConstants.MESSAGE_DISCIPLINE_MANUAL_INPUT, error.getMessage());
        verify(tradeMapper, never()).insert(any());
    }

    @Test
    void sellingMoreThanHeldIsRejectedBeforeWriting() {
        Mockito.when(tradeMapper.listAll(1L, "7", MANUAL_ID)).thenReturn(List.of(
                stored(1L, "2024-01-03", "BUY", "100")));
        stubTradable();
        TradeCreateItem sell = item("510300.SH", "etf", "200", "10");
        sell.setEventType("SELL");
        sell.setTradeDate("2024-01-10");
        TradeCreateRequest request = new TradeCreateRequest();
        request.setItems(List.of(sell));

        BizException error = assertThrows(BizException.class, () -> service.createTrades(1L, "7", request));

        assertEquals(ResponseCode.PARAM_ERROR, error.getCode());
        assertTrue(error.getMessage().contains("持仓数量为负"));
        verify(tradeMapper, never()).insert(any());
    }

    @Test
    void crossSiloUpdateIsRejected() {
        when(tradeMapper.findById(1L, "7", 1L)).thenReturn(stored(1L, "2024-01-03", "BUY", "100"));
        TradeCreateItem change = item("510300.SH", "etf", "200", "10");
        change.setSilo("DISCIPLINE");

        BizException error = assertThrows(BizException.class, () -> service.updateTrade(1L, "7", 1L, change));

        assertEquals(PortfolioConstants.MESSAGE_CROSS_SILO_UPDATE, error.getMessage());
        verify(tradeMapper, never()).update(any());
        verify(cashFlowMapper, never()).deleteByTradeId(anyLong(), anyLong());
    }

    @Test
    void updateRewritesTheTradeAndItsCashFlowInTheSameSilo() {
        PortfolioTradePo current = stored(1L, "2024-01-03", "BUY", "100");
        current.setFee(new BigDecimal("1"));
        when(tradeMapper.findById(1L, "7", 1L)).thenReturn(current);
        when(tradeMapper.listAll(1L, "7", MANUAL_ID)).thenReturn(List.of(current));
        when(cashFlowMapper.listBySilo(1L, "7", MANUAL_ID, 1L))
                .thenReturn(List.of(flow(1L, "2024-01-01", "CASH_IN", "100000")));
        stubTradable();
        TradeCreateItem change = item("510300.SH", "etf", "200", "12");

        TradeResponse updated = service.updateTrade(1L, "7", 1L, change);

        assertEquals("MANUAL", updated.getSilo());
        // 现金够用，没有补记。
        assertNull(updated.getAutoDeposit());
        ArgumentCaptor<PortfolioTradePo> saved = ArgumentCaptor.forClass(PortfolioTradePo.class);
        verify(tradeMapper).update(saved.capture());
        assertEquals(1L, saved.getValue().getId());
        assertEquals(MANUAL_ID, saved.getValue().getSiloId());
        assertEquals(0, new BigDecimal("200").compareTo(saved.getValue().getQuantity()));
        assertEquals(0, new BigDecimal("1").compareTo(saved.getValue().getFee()));
        verify(cashFlowMapper).deleteByTradeId(1L, 1L);
        ArgumentCaptor<PortfolioCashFlowPo> flow = ArgumentCaptor.forClass(PortfolioCashFlowPo.class);
        verify(cashFlowMapper).insert(flow.capture());
        assertEquals("CASH_OUT", flow.getValue().getDirection());
        assertEquals(0, new BigDecimal("2400").compareTo(flow.getValue().getAmount()));
        verify(holdingMapper).deleteBySilo(1L, "7", MANUAL_ID);
    }

    @Test
    void updateThatOverdrawsCashRecordsADepositInsteadOfRejecting() {
        PortfolioTradePo current = stored(1L, "2024-01-03", "BUY", "100");
        when(tradeMapper.findById(1L, "7", 1L)).thenReturn(current);
        when(tradeMapper.listAll(1L, "7", MANUAL_ID)).thenReturn(List.of(current));
        Mockito.when(cashFlowMapper.listBySilo(1L, "7", MANUAL_ID, 1L))
                .thenReturn(List.of(flow(1L, "2024-01-01", "CASH_IN", "1500")));
        stubTradable();
        TradeCreateItem change = item("510300.SH", "etf", "200", "10");

        TradeResponse updated = service.updateTrade(1L, "7", 1L, change);

        assertEquals(0, new BigDecimal("500.000000").compareTo(updated.getAutoDeposit().getAmount()));
        assertEquals("CNY", updated.getAutoDeposit().getCurrency());
        // 成交原来的流水先删，再按改后的成交记：先补记的入金 500，后成交自己的流水 2000。
        verify(cashFlowMapper).deleteByTradeId(1L, 1L);
        ArgumentCaptor<PortfolioCashFlowPo> flows = ArgumentCaptor.forClass(PortfolioCashFlowPo.class);
        verify(cashFlowMapper, times(2)).insert(flows.capture());
        assertEquals(List.of("CASH_IN", "CASH_OUT"),
                flows.getAllValues().stream().map(PortfolioCashFlowPo::getDirection).toList());
        assertEquals(List.of(CashFlowService.SOURCE_DEPOSIT, CashFlowService.SOURCE_TRADE),
                flows.getAllValues().stream().map(PortfolioCashFlowPo::getSource).toList());
        assertEquals(0, new BigDecimal("2000").compareTo(flows.getAllValues().get(1).getAmount()));
    }

    @Test
    void updateOfADisciplineTradeThatOverdrawsCashIsStillRejected() {
        PortfolioTradePo current = stored(1L, "2024-01-03", "BUY", "100");
        current.setSiloId(11L);
        when(tradeMapper.findById(1L, "7", 1L)).thenReturn(current);
        when(siloMapper.findById(1L, 11L)).thenReturn(silo(11L, "DISCIPLINE"));
        when(tradeMapper.listAll(1L, "7", 11L)).thenReturn(List.of(current));
        when(cashFlowMapper.listBySilo(1L, "7", 11L, 1L))
                .thenReturn(List.of(flow(1L, "2024-01-01", "CASH_IN", "1500")));
        stubTradable();
        TradeCreateItem change = item("510300.SH", "etf", "200", "10");

        BizException error = assertThrows(BizException.class, () -> service.updateTrade(1L, "7", 1L, change));

        // 纪律分仓不做自动补记，现金不够照旧拒绝；给人看的金额保留两位小数。
        assertEquals("现金不足：2024-01-03 还差 500.00 CNY", error.getMessage());
        verify(tradeMapper, never()).update(any());
        verify(cashFlowMapper, never()).deleteByTradeId(anyLong(), anyLong());
        verify(cashFlowMapper, never()).insert(any());
    }

    private void stubTradable() {
        when(marketQuotePort.requireTradable(anyString(), anyString(), any(), any())).thenAnswer(invocation ->
                new MarketQuotePort.TradableAsset(invocation.getArgument(0), invocation.getArgument(1),
                        "名称", "SSE", "CNY"));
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
        trade.setSiloId(MANUAL_ID);
        trade.setSymbol("600519.SH");
        trade.setSymbolType("stock");
        trade.setCurrency("CNY");
        trade.setEventType(side);
        trade.setQuantity(new BigDecimal(quantity));
        trade.setPrice(new BigDecimal("10"));
        trade.setTradeDate(date);
        return trade;
    }

    private static PortfolioCashFlowPo flow(Long id, String date, String direction, String amount) {
        PortfolioCashFlowPo flow = new PortfolioCashFlowPo();
        flow.setId(id);
        flow.setPortfolioId(1L);
        flow.setUserId("7");
        flow.setSiloId(MANUAL_ID);
        flow.setDirection(direction);
        flow.setAmount(new BigDecimal(amount));
        flow.setCurrency("CNY");
        flow.setBusinessDate(date);
        flow.setSource(CashFlowService.SOURCE_DEPOSIT);
        return flow;
    }

    private static PortfolioSiloPo silo(long id, String silo) {
        PortfolioSiloPo po = new PortfolioSiloPo();
        po.setId(id);
        po.setPortfolioId(1L);
        po.setUserId("7");
        po.setSilo(silo);
        return po;
    }

    private static PortfolioPo portfolio() {
        PortfolioPo po = new PortfolioPo();
        po.setId(1L);
        po.setUserId("7");
        po.setBaseCurrency("CNY");
        po.setStatus("active");
        return po;
    }
}
