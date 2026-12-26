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
import world.willfrog.alphafrogmicro.portfolioservice.discipline.DisciplineExecutionResult;
import world.willfrog.alphafrogmicro.portfolioservice.discipline.DisciplineLedgerService;
import world.willfrog.alphafrogmicro.portfolioservice.discipline.DisciplineOrderCommand;
import world.willfrog.alphafrogmicro.portfolioservice.domain.PortfolioCashFlowPo;
import world.willfrog.alphafrogmicro.portfolioservice.domain.PortfolioHoldingPo;
import world.willfrog.alphafrogmicro.portfolioservice.domain.PortfolioPo;
import world.willfrog.alphafrogmicro.portfolioservice.domain.PortfolioSiloPo;
import world.willfrog.alphafrogmicro.portfolioservice.domain.PortfolioTradePo;
import world.willfrog.alphafrogmicro.portfolioservice.dto.SiloSnapshot;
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
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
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
class DisciplineLedgerServiceImplTest {

    private static final long DISCIPLINE_ID = 11L;

    @Mock
    private PortfolioMapper portfolioMapper;
    @Mock
    private TradeMapper tradeMapper;
    @Mock
    private PortfolioSiloMapper siloMapper;
    @Mock
    private HoldingMapper holdingMapper;
    @Mock
    private PortfolioCashFlowMapper cashFlowMapper;
    @Mock
    private MarketQuotePort marketQuotePort;
    @Mock
    private ValuationService valuationService;

    private DisciplineLedgerService service;
    private SiloSnapshot after;

    @BeforeEach
    void setUp() {
        service = new DisciplineLedgerServiceImpl(portfolioMapper, tradeMapper, siloMapper,
                new HoldingRewriter(holdingMapper), new CashFlowServiceImpl(cashFlowMapper, portfolioMapper, siloMapper),
                new TradeAssembler(marketQuotePort), valuationService, new ObjectMapper());
        after = SiloSnapshot.builder().portfolioId(1L).silo("DISCIPLINE").currency("CNY").build();
        Mockito.lenient().when(portfolioMapper.lockActive(1L, "7")).thenReturn(1L);
        Mockito.lenient().when(portfolioMapper.findByIdAndUser(1L, "7")).thenReturn(portfolio());
        Mockito.lenient().when(siloMapper.findByPortfolioAndSilo(1L, "DISCIPLINE"))
                .thenReturn(silo(DISCIPLINE_ID, "DISCIPLINE"));
        Mockito.lenient().when(tradeMapper.countByPayloadField(eq(1L), eq(DISCIPLINE_ID), eq("checkBatchId"), anyString()))
                .thenReturn(0L);
        Mockito.lenient().when(tradeMapper.listAll(1L, "7", DISCIPLINE_ID)).thenReturn(List.of());
        Mockito.lenient().when(holdingMapper.listByPortfolio(1L, "7", DISCIPLINE_ID)).thenReturn(List.of());
        Mockito.lenient().when(cashFlowMapper.listBySilo(1L, "7", DISCIPLINE_ID, null))
                .thenReturn(List.of(flow(1L, "2024-01-01", "CASH_IN", "1000")));
        Mockito.lenient().when(marketQuotePort.requireTradable(anyString(), anyString(), any(), any()))
                .thenAnswer(invocation -> new MarketQuotePort.TradableAsset(
                        invocation.getArgument(0), invocation.getArgument(1), "名称", "SSE", "CNY"));
        Mockito.lenient().when(valuationService.snapshotOf(any(), any(), any(), any())).thenReturn(after);
    }

    @Test
    void onlyTheDisciplineSiloWithABatchIdIsAccepted() {
        assertEquals("规则触发的交易只能写入纪律分仓",
                assertThrows(BizException.class, () -> service.executeOrders(command("MANUAL", "cb-1", List.of()))).getMessage());
        assertEquals("规则写入缺少组合、用户或检查批次编号",
                assertThrows(BizException.class, () -> service.executeOrders(command("DISCIPLINE", " ", List.of()))).getMessage());
        assertEquals(ResponseCode.DATA_NOT_FOUND,
                assertThrows(BizException.class, () -> service.executeOrders(
                        new DisciplineOrderCommand(9L, "7", "DISCIPLINE", "cb-1", null, null, null, List.of()))).getCode());
        verify(tradeMapper, never()).insert(any());
    }

    @Test
    void theSameCheckBatchCannotBeWrittenTwice() {
        when(tradeMapper.countByPayloadField(1L, DISCIPLINE_ID, "checkBatchId", "cb-1")).thenReturn(1L);

        BizException error = assertThrows(BizException.class,
                () -> service.executeOrders(command("DISCIPLINE", "cb-1", List.of(order("r1", "A", "stock", "BUY", "100", "5", "2024-01-02")))));

        assertEquals(ResponseCode.DATA_EXIST, error.getCode());
        assertEquals(409, error.getCode().getCode());
        assertEquals("该检查批次已入账，不能重复写入", error.getMessage());
        verify(tradeMapper, never()).insert(any());
        verify(cashFlowMapper, never()).insert(any());
    }

    @Test
    void badOrdersAreSkippedWithReasonsAndGoodOnesStillExecute() {
        Mockito.when(marketQuotePort.requireTradable(eq("NAVX"), anyString(), any(), any()))
                .thenThrow(new BizException(ResponseCode.PARAM_ERROR, "该标的在所选日期暂无行情或净值数据（可能尚未发布），请更换日期后重试"));
        Mockito.when(marketQuotePort.requireTradable(eq("HALT"), anyString(), any(), any()))
                .thenThrow(new BizException(ResponseCode.PARAM_ERROR, "当天不可交易"));
        Mockito.when(marketQuotePort.requireTradable(eq("RANGE"), anyString(), any(), any()))
                .thenThrow(new BizException(ResponseCode.PARAM_ERROR, "成交价超出当日价格区间"));
        List<DisciplineOrderCommand.Order> orders = Arrays.asList(
                null,
                order("r2", "BTC", "crypto", "BUY", "1", "5", "2024-01-02"),
                order("r3", "000300.SH", "index", "BUY", "100", "5", "2024-01-02"),
                order("r4", "A", "stock", "BUY", "150", "5", "2024-01-02"),
                order("r5", "A", "stock", "BUY", "100", "20", "2024-01-02"),
                order("r6", "A", "stock", "SELL", "100", "12", "2024-01-02"),
                order("r7", "NAVX", "fund", "BUY", "10", "1.1", "2024-01-02"),
                order("r8", "HALT", "stock", "BUY", "100", "5", "2024-01-02"),
                order("r9", "RANGE", "stock", "BUY", "100", "5", "2024-01-02"),
                order("r10", "F", "fund", "BUY", null, "2.5", "2024-01-02"),
                order("r11", "F", "fund", "HOLD", "10", "2.5", "2024-01-02"),
                order("r12", "F", "fund", "BUY", "10", "2.5", "2024-01-03"));

        DisciplineExecutionResult result = service.executeOrders(command("DISCIPLINE", "cb-1", orders));

        List<DisciplineExecutionResult.OrderResult> rows = result.orders();
        assertEquals(12, rows.size());
        assertSkipped(rows.get(0), null, "INVALID_ORDER", "指令为空");
        assertSkipped(rows.get(1), "r2", "INVALID_SYMBOL_TYPE", "不支持的标的类别：crypto");
        assertSkipped(rows.get(2), "r3", "INVALID_SYMBOL_TYPE", PortfolioConstants.MESSAGE_INDEX_NOT_TRADABLE);
        assertSkipped(rows.get(3), "r4", "LOT_SIZE_INVALID",
                "场内资产按手买卖，数量必须是 100 的整数倍且不低于 100（当前 150）");
        assertSkipped(rows.get(4), "r5", "CASH_INSUFFICIENT", "现金不足：2024-01-02 还差 1000.00 CNY");
        assertSkipped(rows.get(5), "r6", "HOLDING_INSUFFICIENT", "卖出数量超过当时持仓 0");
        assertSkipped(rows.get(6), "r7", "NAV_NOT_AVAILABLE", "该标的在所选日期暂无行情或净值数据（可能尚未发布），请更换日期后重试");
        assertSkipped(rows.get(7), "r8", "NOT_TRADABLE", "当天不可交易");
        assertSkipped(rows.get(8), "r9", "PRICE_OUT_OF_RANGE", "成交价超出当日价格区间");
        assertSkipped(rows.get(9), "r10", "INVALID_ORDER", "数量和价格必须大于 0");
        assertSkipped(rows.get(10), "r11", "INVALID_ORDER", "交易方向只支持买入或卖出");
        assertTrue(rows.get(11).executed());
        assertEquals("r12", rows.get(11).clientOrderRef());
        assertNull(rows.get(11).skipReasonCode());
        assertEquals(new BigDecimal("975.00"), rows.get(11).cashAfter());
        assertSame(after, result.after());

        ArgumentCaptor<PortfolioTradePo> trades = ArgumentCaptor.forClass(PortfolioTradePo.class);
        verify(tradeMapper, times(1)).insert(trades.capture());
        assertEquals(DISCIPLINE_ID, trades.getValue().getSiloId());
        assertEquals("F", trades.getValue().getSymbol());
        String payload = trades.getValue().getPayloadJson();
        assertTrue(payload.contains("\"checkBatchId\":\"cb-1\""));
        assertTrue(payload.contains("\"triggerEventId\":\"evt-1\""));
        assertTrue(payload.contains("\"ruleId\":\"rule-7\""));
        assertTrue(payload.contains("\"ruleVersion\":\"3\""));
        assertTrue(payload.contains("\"clientOrderRef\":\"r12\""));
        assertTrue(payload.contains("\"source\":\"DISCIPLINE_RULE\""));
        ArgumentCaptor<PortfolioCashFlowPo> flow = ArgumentCaptor.forClass(PortfolioCashFlowPo.class);
        verify(cashFlowMapper, times(1)).insert(flow.capture());
        assertEquals(CashFlowService.SOURCE_DISCIPLINE_RULE, flow.getValue().getSource());
        assertEquals(DISCIPLINE_ID, flow.getValue().getSiloId());
        assertEquals("2024-01-03", flow.getValue().getBusinessDate());
        verify(holdingMapper).deleteBySilo(1L, "7", DISCIPLINE_ID);
        verify(holdingMapper, never()).deleteBySilo(1L, "7", 10L);
        ArgumentCaptor<List<PortfolioHoldingPo>> rowsWritten = ArgumentCaptor.forClass(List.class);
        verify(holdingMapper).insertBatch(rowsWritten.capture());
        assertEquals(1, rowsWritten.getValue().size());
    }

    @Test
    void ordersAreCheckedInOrderSoEarlierBuysSpendTheCashFirst() {
        List<DisciplineOrderCommand.Order> orders = List.of(
                order("r1", "A", "stock", "BUY", "100", "8", "2024-01-02"),
                order("r2", "B", "stock", "BUY", "100", "5", "2024-01-03"),
                order("r3", "C", "fund", "BUY", "10", "1", "2024-01-03"));

        DisciplineExecutionResult result = service.executeOrders(command("DISCIPLINE", "cb-2", orders));

        assertTrue(result.orders().get(0).executed());
        assertEquals(new BigDecimal("200.00"), result.orders().get(0).cashAfter());
        assertSkipped(result.orders().get(1), "r2", "CASH_INSUFFICIENT", "现金不足：2024-01-03 还差 300.00 CNY");
        assertTrue(result.orders().get(2).executed());
        assertEquals(new BigDecimal("190.00"), result.orders().get(2).cashAfter());
        verify(tradeMapper, times(2)).insert(any());
    }

    @Test
    void aSellOfWhatAnEarlierOrderBoughtInTheSameBatchIsAllowed() {
        List<DisciplineOrderCommand.Order> orders = List.of(
                order("r1", "A", "stock", "BUY", "100", "5", "2024-01-02"),
                order("r2", "A", "stock", "SELL", "100", "6", "2024-01-03"),
                order("r3", "A", "stock", "SELL", "100", "6", "2024-01-04"));

        DisciplineExecutionResult result = service.executeOrders(command("DISCIPLINE", "cb-3", orders));

        assertTrue(result.orders().get(0).executed());
        assertTrue(result.orders().get(1).executed());
        assertEquals(new BigDecimal("1100.00"), result.orders().get(1).cashAfter());
        assertSkipped(result.orders().get(2), "r3", "HOLDING_INSUFFICIENT", "卖出数量超过当时持仓 0");
    }

    @Test
    void whenNothingExecutesNoHoldingRewriteHappens() {
        List<DisciplineOrderCommand.Order> orders = List.of(
                order("r1", "A", "stock", "BUY", "150", "5", "2024-01-02"));

        DisciplineExecutionResult result = service.executeOrders(command("DISCIPLINE", "cb-4", orders));

        assertFalse(result.orders().get(0).executed());
        verify(tradeMapper, never()).insert(any());
        verify(cashFlowMapper, never()).insert(any());
        verify(holdingMapper, never()).deleteBySilo(anyLong(), anyString(), anyLong());
        verify(holdingMapper, never()).insertBatch(any());
        assertSame(after, result.after());
    }

    private static void assertSkipped(DisciplineExecutionResult.OrderResult row, String ref, String code, String reason) {
        assertFalse(row.executed());
        assertEquals(ref, row.clientOrderRef());
        assertEquals(code, row.skipReasonCode());
        assertEquals(reason, row.skipReason());
        assertNull(row.tradeId());
        assertNull(row.cashAfter());
    }

    private static DisciplineOrderCommand command(String silo, String batch, List<DisciplineOrderCommand.Order> orders) {
        return new DisciplineOrderCommand(1L, "7", silo, batch, "evt-1", "rule-7", "3", orders);
    }

    private static DisciplineOrderCommand.Order order(String ref, String symbol, String type, String side,
                                                      String quantity, String price, String date) {
        return new DisciplineOrderCommand.Order(ref, symbol, type, side,
                quantity == null ? null : new BigDecimal(quantity), new BigDecimal(price), date, null);
    }

    private static PortfolioCashFlowPo flow(Long id, String date, String direction, String amount) {
        PortfolioCashFlowPo flow = new PortfolioCashFlowPo();
        flow.setId(id);
        flow.setPortfolioId(1L);
        flow.setUserId("7");
        flow.setSiloId(DISCIPLINE_ID);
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
