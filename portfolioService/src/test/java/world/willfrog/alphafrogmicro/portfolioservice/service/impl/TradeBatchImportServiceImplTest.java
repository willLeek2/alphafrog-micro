package world.willfrog.alphafrogmicro.portfolioservice.service.impl;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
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
import world.willfrog.alphafrogmicro.portfolioservice.dto.SiloSnapshot;
import world.willfrog.alphafrogmicro.portfolioservice.dto.TradeBatchCreateRequest;
import world.willfrog.alphafrogmicro.portfolioservice.dto.TradeBatchCreateResponse;
import world.willfrog.alphafrogmicro.portfolioservice.dto.TradeCreateItem;
import world.willfrog.alphafrogmicro.portfolioservice.exception.BizException;
import world.willfrog.alphafrogmicro.portfolioservice.ledger.HoldingRewriter;
import world.willfrog.alphafrogmicro.portfolioservice.ledger.MarketCalendarPolicy;
import world.willfrog.alphafrogmicro.portfolioservice.ledger.TradeAssembler;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.HoldingMapper;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.PortfolioCashFlowMapper;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.PortfolioMapper;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.PortfolioSiloMapper;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.TradeMapper;
import world.willfrog.alphafrogmicro.portfolioservice.market.MarketQuotePort;
import world.willfrog.alphafrogmicro.portfolioservice.service.CashFlowService;
import world.willfrog.alphafrogmicro.portfolioservice.service.PortfolioSiloService;
import world.willfrog.alphafrogmicro.portfolioservice.service.ValuationService;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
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

@ExtendWith(MockitoExtension.class)
class TradeBatchImportServiceImplTest {

    private static final long MANUAL_ID = 10L;
    private static final String IN_WINDOW = LocalDate.now(MarketCalendarPolicy.SHANGHAI).minusDays(10).toString();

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
    @Mock
    private PortfolioSiloService siloService;
    @Mock
    private ValuationService valuationService;

    private TradeBatchImportServiceImpl service;

    @BeforeEach
    void setUp() {
        service = new TradeBatchImportServiceImpl(tradeMapper, portfolioMapper, new HoldingRewriter(holdingMapper),
                siloService, new CashFlowServiceImpl(cashFlowMapper, portfolioMapper, siloMapper),
                new TradeAssembler(marketQuotePort), valuationService, marketQuotePort, new ObjectMapper());
        Mockito.lenient().when(portfolioMapper.lockActive(1L, "7")).thenReturn(1L);
        Mockito.lenient().when(portfolioMapper.findByIdAndUser(1L, "7")).thenReturn(portfolio());
        Mockito.lenient().when(siloService.requireManualSiloForInput(1L, "7", null)).thenReturn(silo(MANUAL_ID, "MANUAL"));
        Mockito.lenient().when(tradeMapper.listAll(1L, "7", MANUAL_ID)).thenReturn(List.of());
        Mockito.lenient().when(holdingMapper.listByPortfolio(1L, "7", MANUAL_ID)).thenReturn(List.of());
        Mockito.lenient().when(cashFlowMapper.listBySilo(1L, "7", MANUAL_ID, null))
                .thenReturn(List.of(flow(1L, "2024-01-01", "CASH_IN", "100000")));
        Mockito.lenient().when(marketQuotePort.nearestTradingDayOnOrBefore(eq("stock"), any()))
                .thenReturn(LocalDate.now(MarketCalendarPolicy.SHANGHAI));
        Mockito.lenient().when(marketQuotePort.tradingWindowStart(eq("stock"), any(), eq(30)))
                .thenReturn(LocalDate.now(MarketCalendarPolicy.SHANGHAI).minusDays(45));
        Mockito.lenient().when(marketQuotePort.requireTradable(anyString(), anyString(), any(), any()))
                .thenAnswer(invocation -> new MarketQuotePort.TradableAsset(
                        invocation.getArgument(0), invocation.getArgument(1), "名称", "SSE", "CNY"));
        Mockito.lenient().when(valuationService.snapshotOf(any(), any(), any(), any())).thenReturn(
                SiloSnapshot.builder().portfolioId(1L).silo("MANUAL").currency("CNY")
                        .cashBalance(new BigDecimal("98200.00")).netValue(new BigDecimal("98200.00")).build());
    }

    @Test
    void emptyAndOversizedBatchesAreRejected() {
        TradeBatchCreateRequest empty = new TradeBatchCreateRequest();
        assertEquals("请填写至少一笔交易", message(empty));

        TradeBatchCreateRequest tooMany = new TradeBatchCreateRequest();
        List<TradeCreateItem> items = new ArrayList<>();
        for (int i = 0; i < PortfolioConstants.BATCH_MAX_ITEMS + 1; i++) {
            items.add(item("A", "BUY", "100", "10", IN_WINDOW));
        }
        tooMany.setItems(items);
        assertEquals("单批最多 100 笔", message(tooMany));
        verify(tradeMapper, never()).insert(any());
    }

    @Test
    void disciplineSiloIsForManualBatchInput() {
        when(siloService.requireManualSiloForInput(1L, "7", "DISCIPLINE"))
                .thenThrow(new BizException(ResponseCode.PARAM_ERROR, PortfolioConstants.MESSAGE_DISCIPLINE_MANUAL_INPUT));
        TradeBatchCreateRequest request = new TradeBatchCreateRequest();
        request.setSilo("DISCIPLINE");
        request.setItems(List.of(item("A", "BUY", "100", "10", IN_WINDOW)));

        assertEquals(PortfolioConstants.MESSAGE_DISCIPLINE_MANUAL_INPUT, message(request));
    }

    @Test
    void datesOutsideTheLookbackWindowRejectTheWholeBatch() {
        TradeBatchCreateRequest request = new TradeBatchCreateRequest();
        request.setItems(List.of(item("A", "BUY", "100", "10", "2024-01-03")));

        BizException error = assertThrows(BizException.class, () -> service.importBatch(1L, "7", request));

        assertEquals(ResponseCode.PARAM_ERROR, error.getCode());
        assertTrue(error.getMessage().startsWith("整批校验未通过，一笔都没有入账。第 1 笔（2024-01-03）：日期超出可回溯窗口（"));
        verify(tradeMapper, never()).insert(any());
    }

    @Test
    void calendarWithoutCoverageIsReportedOnTheRow() {
        Mockito.when(marketQuotePort.nearestTradingDayOnOrBefore(eq("stock"), any())).thenReturn(null);
        TradeBatchCreateRequest request = new TradeBatchCreateRequest();
        request.setItems(List.of(item("A", "BUY", "100", "10", IN_WINDOW)));

        assertEquals("整批校验未通过，一笔都没有入账。第 1 笔（" + IN_WINDOW + "）：交易日历未覆盖，无法确定可回溯窗口",
                message(request));
    }

    @Test
    void everyBadRowIsListedAndNothingIsWritten() {
        Mockito.when(marketQuotePort.requireTradable(eq("C"), eq("stock"), any(), any()))
                .thenThrow(new BizException(ResponseCode.PARAM_ERROR, "成交价超出当日价格区间"));
        TradeBatchCreateRequest request = new TradeBatchCreateRequest();
        request.setItems(List.of(
                item("A", "BUY", "100", "10", IN_WINDOW),
                item("B", "BUY", "150", "10", IN_WINDOW),
                item("C", "BUY", "100", "99", IN_WINDOW),
                item("D", "BUY", "0", "10", IN_WINDOW)));

        BizException error = assertThrows(BizException.class, () -> service.importBatch(1L, "7", request));

        String message = error.getMessage();
        assertTrue(message.startsWith("整批校验未通过，一笔都没有入账。"));
        assertTrue(message.contains("第 2 笔（" + IN_WINDOW + "）：场内资产按手买卖，数量必须是 100 的整数倍且不低于 100（当前 150）"));
        assertTrue(message.contains("第 3 笔（" + IN_WINDOW + "）：成交价超出当日价格区间"));
        assertTrue(message.contains("第 4 笔（" + IN_WINDOW + "）：数量和价格必须大于 0"));
        assertTrue(!message.contains("第 1 笔"));
        verify(tradeMapper, never()).insert(any());
        verify(cashFlowMapper, never()).insert(any());
        verify(holdingMapper, never()).deleteBySilo(anyLong(), anyString(), anyLong());
    }

    @Test
    void cashShortageOnALaterRowIsToppedUpInsteadOfRejectingTheBatch() {
        Mockito.when(cashFlowMapper.listBySilo(1L, "7", MANUAL_ID, null))
                .thenReturn(List.of(flow(1L, "2024-01-01", "CASH_IN", "1000")));
        TradeBatchCreateRequest request = new TradeBatchCreateRequest();
        String day1 = LocalDate.now(MarketCalendarPolicy.SHANGHAI).minusDays(10).toString();
        String day2 = LocalDate.now(MarketCalendarPolicy.SHANGHAI).minusDays(9).toString();
        request.setItems(List.of(
                item("A", "BUY", "100", "10", day1),
                item("B", "BUY", "100", "10", day2)));

        TradeBatchCreateResponse response = service.importBatch(1L, "7", request);

        // 第 1 行花 1000 正好用完，第 2 行再花 1000 缺 1000：只给第 2 行补记入金，整批都入账。
        assertNull(response.getItems().get(0).getTrade().getAutoDeposit());
        assertEquals(0, new BigDecimal("1000.000000").compareTo(response.getItems().get(1).getTrade().getAutoDeposit().getAmount()));
        assertEquals("CNY", response.getItems().get(1).getTrade().getAutoDeposit().getCurrency());
        verify(tradeMapper, times(2)).insert(any());
        ArgumentCaptor<PortfolioCashFlowPo> flows = ArgumentCaptor.forClass(PortfolioCashFlowPo.class);
        verify(cashFlowMapper, times(3)).insert(flows.capture());
        assertEquals(List.of("CASH_OUT", "CASH_IN", "CASH_OUT"),
                flows.getAllValues().stream().map(PortfolioCashFlowPo::getDirection).toList());
        assertEquals(List.of("TRADE", "DEPOSIT", "TRADE"),
                flows.getAllValues().stream().map(PortfolioCashFlowPo::getSource).toList());
        assertEquals(day2, flows.getAllValues().get(1).getBusinessDate());
        assertEquals(CashFlowService.NOTE_AUTO_SUPPLEMENT, flows.getAllValues().get(1).getNote());
        assertEquals(new BigDecimal("0.00"), response.getItems().get(0).getCashAfter());
        assertEquals(new BigDecimal("0.00"), response.getItems().get(1).getCashAfter());
    }

    @Test
    void sameDayRowsAreToppedUpInLedgerOrderAndCashAfterFollowsIt() {
        String day = LocalDate.now(MarketCalendarPolicy.SHANGHAI).minusDays(10).toString();
        Mockito.when(cashFlowMapper.listBySilo(1L, "7", MANUAL_ID, null)).thenReturn(List.of());
        TradeBatchCreateRequest request = new TradeBatchCreateRequest();
        request.setItems(List.of(
                item("A", "BUY", "100", "10", day),
                item("A", "SELL", "100", "12", day),
                item("B", "BUY", "100", "20", day)));

        TradeBatchCreateResponse response = service.importBatch(1L, "7", request);

        // 同一天三行按行号顺序记账：第 1 行买入缺 1000 补 1000；第 2 行卖出后现金 1200；第 3 行买入 2000 缺 800 补 800。
        assertEquals(new BigDecimal("0.00"), response.getItems().get(0).getCashAfter());
        assertEquals(new BigDecimal("1200.00"), response.getItems().get(1).getCashAfter());
        assertEquals(new BigDecimal("0.00"), response.getItems().get(2).getCashAfter());
        assertEquals(0, new BigDecimal("1000.000000").compareTo(response.getItems().get(0).getTrade().getAutoDeposit().getAmount()));
        assertNull(response.getItems().get(1).getTrade().getAutoDeposit());
        assertEquals(0, new BigDecimal("800.000000").compareTo(response.getItems().get(2).getTrade().getAutoDeposit().getAmount()));
        // 每一行先写补记的入金再写成交自己的流水：入金 1000、成交 1、卖出、入金 800、成交 3。
        ArgumentCaptor<PortfolioCashFlowPo> flows = ArgumentCaptor.forClass(PortfolioCashFlowPo.class);
        verify(cashFlowMapper, times(5)).insert(flows.capture());
        assertEquals(List.of("CASH_IN", "CASH_OUT", "CASH_IN", "CASH_IN", "CASH_OUT"),
                flows.getAllValues().stream().map(PortfolioCashFlowPo::getDirection).toList());
    }

    @Test
    void sellingWhatAnEarlierRowBoughtIsAllowedButSellingMoreIsNot() {
        String day1 = LocalDate.now(MarketCalendarPolicy.SHANGHAI).minusDays(10).toString();
        String day2 = LocalDate.now(MarketCalendarPolicy.SHANGHAI).minusDays(9).toString();
        TradeBatchCreateRequest request = new TradeBatchCreateRequest();
        request.setItems(List.of(
                item("A", "BUY", "100", "10", day1),
                item("A", "SELL", "200", "12", day2)));

        assertTrue(message(request).contains("第 2 笔（" + day2 + "）：卖出数量超过当时持仓 100"));
        verify(tradeMapper, never()).insert(any());
    }

    @Test
    void validBatchWritesEveryRowWithTheBatchIdAndCashRows() {
        String day1 = LocalDate.now(MarketCalendarPolicy.SHANGHAI).minusDays(10).toString();
        String day2 = LocalDate.now(MarketCalendarPolicy.SHANGHAI).minusDays(9).toString();
        String day3 = LocalDate.now(MarketCalendarPolicy.SHANGHAI).minusDays(8).toString();
        TradeBatchCreateRequest request = new TradeBatchCreateRequest();
        request.setItems(List.of(
                item("A", "BUY", "100", "10", day1),
                item("A", "SELL", "100", "12", day2),
                item("B", "BUY", "100", "20", day3)));

        TradeBatchCreateResponse response = service.importBatch(1L, "7", request);

        ArgumentCaptor<PortfolioTradePo> trades = ArgumentCaptor.forClass(PortfolioTradePo.class);
        verify(tradeMapper, times(3)).insert(trades.capture());
        String batchId = response.getBatchId();
        assertTrue(batchId != null && batchId.length() == 36);
        assertEquals(List.of(day1, day2, day3), trades.getAllValues().stream().map(PortfolioTradePo::getTradeDate).toList());
        for (int i = 0; i < 3; i++) {
            assertEquals(MANUAL_ID, trades.getAllValues().get(i).getSiloId());
            assertTrue(trades.getAllValues().get(i).getPayloadJson().contains("\"batchId\":\"" + batchId + "\""));
            assertTrue(trades.getAllValues().get(i).getPayloadJson().contains("\"row\":" + (i + 1)));
        }
        ArgumentCaptor<PortfolioCashFlowPo> flows = ArgumentCaptor.forClass(PortfolioCashFlowPo.class);
        verify(cashFlowMapper, times(3)).insert(flows.capture());
        assertEquals(List.of("CASH_OUT", "CASH_IN", "CASH_OUT"),
                flows.getAllValues().stream().map(PortfolioCashFlowPo::getDirection).toList());
        assertEquals(List.of("TRADE", "TRADE", "TRADE"),
                flows.getAllValues().stream().map(PortfolioCashFlowPo::getSource).toList());
        verify(holdingMapper).deleteBySilo(1L, "7", MANUAL_ID);
        ArgumentCaptor<List<PortfolioHoldingPo>> rows = ArgumentCaptor.forClass(List.class);
        verify(holdingMapper).insertBatch(rows.capture());
        // A 买 100 又卖 100，持仓归零后不再保留持仓行，只剩 B。
        assertEquals(1, rows.getValue().size());
        assertEquals("B", rows.getValue().get(0).getSymbol());
        assertEquals(MANUAL_ID, rows.getValue().get(0).getSiloId());

        assertEquals(3, response.getItems().size());
        assertEquals(1, response.getItems().get(0).getRow());
        assertEquals("MANUAL", response.getItems().get(0).getTrade().getSilo());
        assertNull(response.getItems().get(0).getTrade().getId());
        assertEquals(new BigDecimal("99000.00"), response.getItems().get(0).getCashAfter());
        assertEquals(new BigDecimal("100200.00"), response.getItems().get(1).getCashAfter());
        assertEquals(new BigDecimal("98200.00"), response.getItems().get(2).getCashAfter());
        assertEquals(0, new BigDecimal("100").compareTo(response.getItems().get(0).getQuantityAfter()));
        assertEquals(0, new BigDecimal("0").compareTo(response.getItems().get(1).getQuantityAfter()));
        assertEquals(0, new BigDecimal("100").compareTo(response.getItems().get(2).getQuantityAfter()));
        assertEquals(new BigDecimal("98200.00"), response.getCashBalance());
        assertEquals(new BigDecimal("98200.00"), response.getNetValue());
    }

    private String message(TradeBatchCreateRequest request) {
        return assertThrows(BizException.class, () -> service.importBatch(1L, "7", request)).getMessage();
    }

    private static TradeCreateItem item(String symbol, String side, String quantity, String price, String date) {
        TradeCreateItem item = new TradeCreateItem();
        item.setSymbol(symbol);
        item.setSymbolType("stock");
        item.setEventType(side);
        item.setQuantity(new BigDecimal(quantity));
        item.setPrice(new BigDecimal(price));
        item.setTradeDate(date);
        return item;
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

    private static PortfolioPo portfolio() {
        PortfolioPo po = new PortfolioPo();
        po.setId(1L);
        po.setUserId("7");
        po.setBaseCurrency("CNY");
        po.setStatus("active");
        return po;
    }

    private static PortfolioSiloPo silo(long id, String silo) {
        PortfolioSiloPo po = new PortfolioSiloPo();
        po.setId(id);
        po.setPortfolioId(1L);
        po.setUserId("7");
        po.setSilo(silo);
        return po;
    }
}
