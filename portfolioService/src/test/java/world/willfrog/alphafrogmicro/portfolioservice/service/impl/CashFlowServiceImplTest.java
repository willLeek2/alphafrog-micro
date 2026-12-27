package world.willfrog.alphafrogmicro.portfolioservice.service.impl;

import org.junit.jupiter.api.Assumptions;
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
import world.willfrog.alphafrogmicro.portfolioservice.domain.PortfolioPo;
import world.willfrog.alphafrogmicro.portfolioservice.domain.PortfolioSiloPo;
import world.willfrog.alphafrogmicro.portfolioservice.domain.PortfolioTradePo;
import world.willfrog.alphafrogmicro.portfolioservice.dto.CashFlowCreateRequest;
import world.willfrog.alphafrogmicro.portfolioservice.dto.CashFlowResponse;
import world.willfrog.alphafrogmicro.portfolioservice.exception.BizException;
import world.willfrog.alphafrogmicro.portfolioservice.ledger.CashTimeline;
import world.willfrog.alphafrogmicro.portfolioservice.ledger.MarketCalendarPolicy;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.PortfolioCashFlowMapper;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.PortfolioMapper;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.PortfolioSiloMapper;
import world.willfrog.alphafrogmicro.portfolioservice.service.CashFlowService;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class CashFlowServiceImplTest {

    @Mock
    private PortfolioCashFlowMapper cashFlowMapper;
    @Mock
    private PortfolioMapper portfolioMapper;
    @Mock
    private PortfolioSiloMapper siloMapper;

    private CashFlowServiceImpl service;

    @BeforeEach
    void setUp() {
        service = new CashFlowServiceImpl(cashFlowMapper, portfolioMapper, siloMapper);
    }

    @Test
    void depositRequiresASiloAnAmountAndADate() {
        CashFlowCreateRequest noSilo = request(null, "100", "2024-01-02");
        assertEquals(PortfolioConstants.MESSAGE_PICK_SILO, message(noSilo));

        CashFlowCreateRequest badSilo = request("OTHER", "100", "2024-01-02");
        assertEquals(PortfolioConstants.MESSAGE_SILO_VALUE, message(badSilo));

        CashFlowCreateRequest zero = request("MANUAL", "0", "2024-01-02");
        assertEquals("金额必须大于 0", message(zero));

        CashFlowCreateRequest negative = request("MANUAL", "-5", "2024-01-02");
        assertEquals("金额必须大于 0", message(negative));

        CashFlowCreateRequest missingAmount = request("MANUAL", null, "2024-01-02");
        assertEquals("金额必须大于 0", message(missingAmount));

        CashFlowCreateRequest tooPrecise = request("MANUAL", "1.0000001", "2024-01-02");
        assertEquals("金额最多保留 6 位小数", message(tooPrecise));

        CashFlowCreateRequest badDate = request("MANUAL", "100", "2024/01/02");
        assertEquals(PortfolioConstants.MESSAGE_DATE_FORMAT, message(badDate));

        verify(cashFlowMapper, never()).insert(any());
    }

    @Test
    void depositIntoEitherSiloWritesOneCashInRowInThePortfolioCurrency() {
        Mockito.lenient().when(portfolioMapper.lockActive(1L, "u")).thenReturn(1L);
        Mockito.lenient().when(portfolioMapper.findByIdAndUser(1L, "u")).thenReturn(portfolio());
        Mockito.lenient().when(siloMapper.findByPortfolioAndSilo(1L, "MANUAL")).thenReturn(silo(10L, "MANUAL"));
        when(siloMapper.findByPortfolioAndSilo(1L, "DISCIPLINE")).thenReturn(silo(11L, "DISCIPLINE"));

        CashFlowResponse manual = service.createDeposit(1L, "u", request("MANUAL", "1000", "2024-01-02"));
        CashFlowResponse discipline = service.createDeposit(1L, "u", request(" DISCIPLINE ", "500.5", "2024-01-03T10:00:00+08:00"));

        ArgumentCaptor<PortfolioCashFlowPo> rows = ArgumentCaptor.forClass(PortfolioCashFlowPo.class);
        verify(cashFlowMapper, Mockito.times(2)).insert(rows.capture());
        PortfolioCashFlowPo first = rows.getAllValues().get(0);
        assertEquals(10L, first.getSiloId());
        assertEquals("CASH_IN", first.getDirection());
        assertEquals(CashFlowService.SOURCE_DEPOSIT, first.getSource());
        assertEquals("CNY", first.getCurrency());
        assertEquals("2024-01-02", first.getBusinessDate());
        assertNull(first.getTradeId());
        assertEquals(0, new BigDecimal("1000").compareTo(first.getAmount()));
        PortfolioCashFlowPo second = rows.getAllValues().get(1);
        assertEquals(11L, second.getSiloId());
        assertEquals("2024-01-03", second.getBusinessDate());
        assertEquals("MANUAL", manual.getSilo());
        assertEquals("DISCIPLINE", discipline.getSilo());
        assertEquals("CASH_IN", discipline.getDirection());
    }

    @Test
    void depositDefaultsWithoutASiloRecordOrCurrency() {
        Mockito.lenient().when(portfolioMapper.lockActive(1L, "u")).thenReturn(1L);
        Mockito.lenient().when(portfolioMapper.findByIdAndUser(1L, "u")).thenReturn(new PortfolioPo());
        when(siloMapper.findByPortfolioAndSilo(1L, "MANUAL")).thenReturn(silo(10L, "MANUAL"));

        CashFlowResponse created = service.createDeposit(1L, "u", request("MANUAL", "10", "2024-01-02"));

        ArgumentCaptor<PortfolioCashFlowPo> row = ArgumentCaptor.forClass(PortfolioCashFlowPo.class);
        verify(cashFlowMapper).insert(row.capture());
        // 组合没有基准币种时按人民币。
        assertEquals(PortfolioConstants.DEFAULT_BASE_CURRENCY, row.getValue().getCurrency());
        assertEquals("10", created.getAmount().toPlainString());
    }

    @Test
    void depositDateCannotBeInTheFuture() {
        Mockito.lenient().when(portfolioMapper.lockActive(1L, "u")).thenReturn(1L);
        Mockito.lenient().when(siloMapper.findByPortfolioAndSilo(1L, "MANUAL")).thenReturn(silo(10L, "MANUAL"));
        String tomorrow = LocalDate.now(MarketCalendarPolicy.SHANGHAI).plusDays(1).toString();

        BizException error = assertThrows(BizException.class,
                () -> service.createDeposit(1L, "u", request("MANUAL", "10", tomorrow)));

        assertEquals(ResponseCode.PARAM_ERROR, error.getCode());
        assertEquals("新增资金日期不能晚于今天", error.getMessage());
    }

    @Test
    void usdDepositJudgesTodayByNewYorkTime() {
        Mockito.lenient().when(portfolioMapper.lockActive(1L, "u")).thenReturn(1L);
        Mockito.lenient().when(siloMapper.findByPortfolioAndSilo(1L, "MANUAL")).thenReturn(silo(10L, "MANUAL"));
        LocalDate newYorkTomorrow = LocalDate.now(MarketCalendarPolicy.NEW_YORK).plusDays(1);

        BizException error = assertThrows(BizException.class,
                () -> service.createDeposit(1L, "u", usdRequest("10", newYorkTomorrow.toString())));

        assertEquals("新增资金日期不能晚于今天", error.getMessage());
        verify(cashFlowMapper, never()).insert(any());

        // 美东的今天可以入金。
        service.createDeposit(1L, "u", usdRequest("10", LocalDate.now(MarketCalendarPolicy.NEW_YORK).toString()));
        verify(cashFlowMapper).insert(any());
    }

    @Test
    void usdDepositRejectsBeijingsTodayWhenNewYorkIsStillYesterday() {
        // 北京时间 0 点到 13 点之间，美东还是前一天：这段时间里「北京的今天」对美元入金来说已经是明天。
        // 其他时段两个时区是同一天，这个区分不成立，按假设跳过。
        LocalDate beijingToday = LocalDate.now(MarketCalendarPolicy.SHANGHAI);
        LocalDate newYorkToday = LocalDate.now(MarketCalendarPolicy.NEW_YORK);
        Assumptions.assumeTrue(beijingToday.isAfter(newYorkToday));
        Mockito.lenient().when(portfolioMapper.lockActive(1L, "u")).thenReturn(1L);
        Mockito.lenient().when(siloMapper.findByPortfolioAndSilo(1L, "MANUAL")).thenReturn(silo(10L, "MANUAL"));

        // 这里必须用已注入模拟对象的服务实例：message() 辅助方法会另建一个没有配置组合查询的服务，
        // 返回的是「组合不存在」，验证不到日期判断。这个测试只在北京时间 0 点到 13 点之间真正执行，
        // 其他时段按假设跳过，所以之前在下午执行的测试没有发现这个问题。
        assertEquals("新增资金日期不能晚于今天",
                assertThrows(BizException.class,
                        () -> service.createDeposit(1L, "u", usdRequest("10", beijingToday.toString()))).getMessage());
    }

    @Test
    void depositOnAnArchivedPortfolioIsNotFound() {
        when(portfolioMapper.lockActive(1L, "u")).thenReturn(null);

        BizException error = assertThrows(BizException.class,
                () -> service.createDeposit(1L, "u", request("MANUAL", "10", "2024-01-02")));

        assertEquals(ResponseCode.DATA_NOT_FOUND, error.getCode());
        assertEquals(PortfolioConstants.MESSAGE_PORTFOLIO_NOT_FOUND, error.getMessage());
    }

    @Test
    void cashAmountsSumPerCurrencyUpToTheDate() {
        when(cashFlowMapper.listBySilo(1L, "u", 10L, null)).thenReturn(List.of(
                flow(1L, "2024-01-01", "CASH_IN", "1000", "CNY", CashFlowService.SOURCE_DEPOSIT),
                flow(2L, "2024-01-02", "CASH_OUT", "400", "CNY", CashFlowService.SOURCE_TRADE),
                flow(3L, "2024-01-03", "CASH_IN", "25", "USD", CashFlowService.SOURCE_DEPOSIT),
                flow(4L, "2024-01-06", "CASH_IN", "7", "CNY", CashFlowService.SOURCE_DEPOSIT)));

        List<world.willfrog.alphafrogmicro.portfolioservice.ledger.ValuationMath.CashAmount> amounts =
                service.cashAmounts(1L, "u", 10L, LocalDate.parse("2024-01-05"));

        assertEquals(2, amounts.size());
        assertEquals("CNY", amounts.get(0).currency());
        assertEquals(0, new BigDecimal("600").compareTo(amounts.get(0).amount()));
        assertEquals("USD", amounts.get(1).currency());
        assertEquals(0, new BigDecimal("25").compareTo(amounts.get(1).amount()));
        // 不传日期就是截至今天，全部流水都算。
        assertEquals(0, new BigDecimal("607").compareTo(service.cashAmounts(1L, "u", 10L, null).get(0).amount()));
    }

    @Test
    void tradeEffectsAndCashRowsFollowTheTradeSide() {
        PortfolioCashFlowPo out = flow(1L, "2024-01-01", "CASH_IN", "1000", "CNY", CashFlowService.SOURCE_DEPOSIT);
        List<CashTimeline.Effect> effects = service.effectsOf(List.of(out));
        assertEquals(0, new BigDecimal("1000").compareTo(effects.get(0).signedAmount()));
        assertEquals(LocalDate.parse("2024-01-01"), effects.get(0).date());
        assertTrue(!effects.get(0).proposed());

        PortfolioTradePo buy = new PortfolioTradePo();
        buy.setPortfolioId(1L);
        buy.setUserId("u");
        buy.setSiloId(10L);
        buy.setId(77L);
        buy.setSymbol("600000.SH");
        buy.setSymbolType("stock");
        buy.setCurrency("CNY");
        buy.setEventType("BUY");
        buy.setQuantity(new BigDecimal("100"));
        buy.setPrice(new BigDecimal("10"));
        buy.setTradeDate("2024-01-02");
        CashTimeline.Effect effect = service.tradeEffect(buy, 5L, 3);
        assertEquals(0, new BigDecimal("-1000").compareTo(effect.signedAmount()));
        assertEquals(5L, effect.orderKey());
        assertEquals(3, effect.row());

        service.recordTradeCashFlow(buy, CashFlowService.SOURCE_DISCIPLINE_RULE, "{}");
        ArgumentCaptor<PortfolioCashFlowPo> row = ArgumentCaptor.forClass(PortfolioCashFlowPo.class);
        verify(cashFlowMapper).insert(row.capture());
        assertEquals("CASH_OUT", row.getValue().getDirection());
        assertEquals(10L, row.getValue().getSiloId());
        assertEquals(77L, row.getValue().getTradeId());
        assertEquals(CashFlowService.SOURCE_DISCIPLINE_RULE, row.getValue().getSource());

        buy.setEventType("SELL");
        service.recordTradeCashFlow(buy, CashFlowService.SOURCE_TRADE, " ");
        ArgumentCaptor<PortfolioCashFlowPo> both = ArgumentCaptor.forClass(PortfolioCashFlowPo.class);
        verify(cashFlowMapper, Mockito.times(2)).insert(both.capture());
        assertEquals("CASH_IN", both.getAllValues().get(1).getDirection());
        assertEquals("{}", both.getAllValues().get(1).getPayloadJson());
    }

    @Test
    void cashCheckNamesTheRowWhenSeveralTradesAreProposed() {
        PortfolioTradePo first = trade(1L, "2024-01-02", "BUY", "100", "6");
        PortfolioTradePo second = trade(2L, "2024-01-03", "BUY", "100", "5");
        List<PortfolioCashFlowPo> flows = List.of(flow(1L, "2024-01-01", "CASH_IN", "1000", "CNY", CashFlowService.SOURCE_DEPOSIT));

        BizException error = assertThrows(BizException.class, () -> service.ensureCashNeverNegative(flows, List.of(
                service.tradeEffect(first, 10L, 1), service.tradeEffect(second, 11L, 2))));

        assertEquals("第 2 笔买入后现金不足：2024-01-03 还差 100.00 CNY", error.getMessage());

        PortfolioTradePo big = trade(3L, "2024-01-03", "BUY", "300", "5");
        BizException single = assertThrows(BizException.class, () -> service.ensureCashNeverNegative(flows, List.of(
                service.tradeEffect(big, 11L, 2))));
        assertEquals("现金不足：2024-01-03 还差 500.00 CNY", single.getMessage());

        service.ensureCashNeverNegative(flows, List.of(service.tradeEffect(first, 10L, 1)));
    }

    @Test
    void autoDepositPlanTopsUpOnlyTheBuyThatOverdraws() {
        PortfolioTradePo first = trade(1L, "2024-01-02", "BUY", "100", "6");
        PortfolioTradePo second = trade(2L, "2024-01-03", "BUY", "100", "5");
        List<PortfolioCashFlowPo> flows = List.of(flow(1L, "2024-01-01", "CASH_IN", "1000", "CNY", CashFlowService.SOURCE_DEPOSIT));

        CashTimeline.AutoDepositPlan plan = service.planAutoDeposits(flows, List.of(
                service.tradeEffect(first, 10L, 1), service.tradeEffect(second, 11L, 2)));

        assertTrue(plan.unfixable().isEmpty());
        assertEquals(Map.of(2, new BigDecimal("100.000000")), plan.amounts());

        // 已有流水本身已经为负时没有可以归责的本次买入，方案里带着这一处。
        CashTimeline.AutoDepositPlan unfixable = service.planAutoDeposits(
                List.of(flow(1L, "2024-01-01", "CASH_OUT", "100", "CNY", CashFlowService.SOURCE_TRADE)),
                List.of(service.tradeEffect(second, 11L, 2)));
        assertTrue(unfixable.unfixable().isPresent());
        assertTrue(unfixable.amounts().isEmpty());
    }

    @Test
    void autoDepositIsRecordedAsADepositLinkedToTheTrade() {
        PortfolioTradePo buy = trade(77L, "2024-01-03", "BUY", "100", "10");

        service.recordAutoDeposit(buy, new BigDecimal("1000"));

        ArgumentCaptor<PortfolioCashFlowPo> row = ArgumentCaptor.forClass(PortfolioCashFlowPo.class);
        verify(cashFlowMapper).insert(row.capture());
        assertEquals("CASH_IN", row.getValue().getDirection());
        assertEquals(CashFlowService.SOURCE_DEPOSIT, row.getValue().getSource());
        assertEquals(0, new BigDecimal("1000").compareTo(row.getValue().getAmount()));
        assertEquals("CNY", row.getValue().getCurrency());
        assertEquals("2024-01-03", row.getValue().getBusinessDate());
        assertEquals(10L, row.getValue().getSiloId());
        assertEquals(77L, row.getValue().getTradeId());
        assertEquals(CashFlowService.NOTE_AUTO_SUPPLEMENT, row.getValue().getNote());
        assertEquals("{\"autoSupplement\":true}", row.getValue().getPayloadJson());
    }

    private static String message(CashFlowCreateRequest request) {
        return assertThrows(BizException.class, () -> service().createDeposit(1L, "u", request)).getMessage();
    }

    private static CashFlowServiceImpl service() {
        return new CashFlowServiceImpl(Mockito.mock(PortfolioCashFlowMapper.class), Mockito.mock(PortfolioMapper.class),
                Mockito.mock(PortfolioSiloMapper.class));
    }

    private static CashFlowCreateRequest request(String silo, String amount, String date) {
        CashFlowCreateRequest request = new CashFlowCreateRequest();
        request.setSilo(silo);
        request.setAmount(amount == null ? null : new BigDecimal(amount));
        request.setBusinessDate(date);
        return request;
    }

    private static CashFlowCreateRequest usdRequest(String amount, String date) {
        CashFlowCreateRequest request = request("MANUAL", amount, date);
        request.setCurrency("USD");
        return request;
    }

    private static PortfolioCashFlowPo flow(Long id, String date, String direction, String amount, String currency,
                                            String source) {
        PortfolioCashFlowPo flow = new PortfolioCashFlowPo();
        flow.setId(id);
        flow.setPortfolioId(1L);
        flow.setUserId("u");
        flow.setSiloId(10L);
        flow.setDirection(direction);
        flow.setAmount(new BigDecimal(amount));
        flow.setCurrency(currency);
        flow.setBusinessDate(date);
        flow.setSource(source);
        return flow;
    }

    private static PortfolioTradePo trade(long id, String date, String side, String quantity, String price) {
        PortfolioTradePo trade = new PortfolioTradePo();
        trade.setId(id);
        trade.setPortfolioId(1L);
        trade.setUserId("u");
        trade.setSiloId(10L);
        trade.setSymbolType("stock");
        trade.setCurrency("CNY");
        trade.setEventType(side);
        trade.setQuantity(new BigDecimal(quantity));
        trade.setPrice(new BigDecimal(price));
        trade.setTradeDate(date);
        return trade;
    }

    private static PortfolioPo portfolio() {
        PortfolioPo po = new PortfolioPo();
        po.setId(1L);
        po.setUserId("u");
        po.setBaseCurrency("CNY");
        return po;
    }

    private static PortfolioSiloPo silo(long id, String silo) {
        PortfolioSiloPo po = new PortfolioSiloPo();
        po.setId(id);
        po.setPortfolioId(1L);
        po.setUserId("u");
        po.setSilo(silo);
        return po;
    }
}
