package world.willfrog.alphafrogmicro.portfolioservice.service.impl;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InOrder;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import world.willfrog.alphafrogmicro.common.dto.ResponseCode;
import world.willfrog.alphafrogmicro.portfolioservice.constants.PortfolioConstants;
import world.willfrog.alphafrogmicro.portfolioservice.discipline.CandidateIndicatorCatalog;
import world.willfrog.alphafrogmicro.portfolioservice.discipline.DisciplineCheckReasons;
import world.willfrog.alphafrogmicro.portfolioservice.discipline.DisciplineCheckResult;
import world.willfrog.alphafrogmicro.portfolioservice.discipline.DisciplineCheckService;
import world.willfrog.alphafrogmicro.portfolioservice.discipline.DisciplineExecutionResult;
import world.willfrog.alphafrogmicro.portfolioservice.discipline.DisciplineLedgerService;
import world.willfrog.alphafrogmicro.portfolioservice.discipline.DisciplineOrderCommand;
import world.willfrog.alphafrogmicro.portfolioservice.domain.PortfolioSiloPo;
import world.willfrog.alphafrogmicro.portfolioservice.domain.StrategyDefinitionPo;
import world.willfrog.alphafrogmicro.portfolioservice.domain.StrategyRuleVersionPo;
import world.willfrog.alphafrogmicro.portfolioservice.domain.StrategyTargetPo;
import world.willfrog.alphafrogmicro.portfolioservice.domain.StrategyTriggerEventPo;
import world.willfrog.alphafrogmicro.portfolioservice.dto.MetricsResponse;
import world.willfrog.alphafrogmicro.portfolioservice.dto.SiloSnapshot;
import world.willfrog.alphafrogmicro.portfolioservice.dto.ValuationResponse;
import world.willfrog.alphafrogmicro.portfolioservice.exception.BizException;
import world.willfrog.alphafrogmicro.portfolioservice.ledger.MarketCalendarPolicy;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.StrategyDefinitionMapper;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.StrategyRuleVersionMapper;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.StrategyTargetMapper;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.StrategyTriggerEventMapper;
import world.willfrog.alphafrogmicro.portfolioservice.market.MarketQuotePort;
import world.willfrog.alphafrogmicro.portfolioservice.service.PortfolioMetricsService;
import world.willfrog.alphafrogmicro.portfolioservice.service.PortfolioSiloService;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.inOrder;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class DisciplineCheckServiceImplTest {
    private static final long PORTFOLIO_ID = 1L;
    private static final long SILO_ID = 11L;
    private static final String USER_ID = "7";
    private static final Instant CHECK_INSTANT = Instant.parse("2024-01-31T02:00:00Z");
    private static final String CALENDAR_JSON =
            "{\"triggerMode\":\"FIXED_CALENDAR\",\"calendar\":\"MONTHLY\",\"minTradeAmount\":1}";
    private static final String DEVIATION_JSON =
            "{\"triggerMode\":\"DEVIATION_THRESHOLD\",\"deviationType\":\"ABSOLUTE_PERCENTAGE_POINTS\","
                    + "\"deviationThreshold\":5,\"minTradeAmount\":1}";
    private static final String CONDITION_JSON =
            "{\"triggerMode\":\"FIXED_CALENDAR\",\"calendar\":\"MONTHLY\",\"minTradeAmount\":1,"
                    + "\"conditionJoin\":\"ALL\",\"conditions\":["
                    + "{\"indicator\":\"return_pct\",\"operator\":\">=\",\"value\":0.1,\"window\":20}]}";

    @Mock
    private PortfolioSiloService siloService;
    @Mock
    private StrategyDefinitionMapper strategyDefinitionMapper;
    @Mock
    private StrategyTargetMapper strategyTargetMapper;
    @Mock
    private StrategyRuleVersionMapper strategyRuleVersionMapper;
    @Mock
    private StrategyTriggerEventMapper triggerEventMapper;
    @Mock
    private DisciplineLedgerService ledgerService;
    @Mock
    private PortfolioMetricsService metricsService;
    @Mock
    private MarketQuotePort quotePort;

    private DisciplineCheckService service;
    private SiloSnapshot snapshot;
    private SiloSnapshot after;

    @BeforeEach
    void setUp() {
        Clock clock = Clock.fixed(CHECK_INSTANT, MarketCalendarPolicy.SHANGHAI);
        service = new DisciplineCheckServiceImpl(
                siloService, strategyDefinitionMapper, strategyTargetMapper, strategyRuleVersionMapper,
                triggerEventMapper, ledgerService, metricsService, quotePort, new CandidateIndicatorCatalog(),
                clock, new ObjectMapper());
        snapshot = SiloSnapshot.builder()
                .portfolioId(PORTFOLIO_ID)
                .silo(PortfolioConstants.SILO_DISCIPLINE)
                .currency("CNY")
                .cashBalance(new BigDecimal("100000"))
                .marketValue(BigDecimal.ZERO)
                .netValue(new BigDecimal("100000"))
                .valuationDate("2024-01-31")
                .multiCurrencyMixed(false)
                .positions(List.of())
                .build();
        after = SiloSnapshot.builder()
                .portfolioId(PORTFOLIO_ID)
                .silo(PortfolioConstants.SILO_DISCIPLINE)
                .currency("CNY")
                .cashBalance(new BigDecimal("10000"))
                .marketValue(new BigDecimal("90000"))
                .netValue(new BigDecimal("100000"))
                .valuationDate("2024-01-31")
                .multiCurrencyMixed(false)
                .positions(List.of(position("600000.SH", "stock", "9000", "90000", "10")))
                .build();
    }

    @Test
    void missingPortfolioDoesNotWriteEvents() {
        when(siloService.requireSiloForUser(PORTFOLIO_ID, USER_ID, PortfolioConstants.SILO_DISCIPLINE))
                .thenThrow(new BizException(ResponseCode.DATA_NOT_FOUND, PortfolioConstants.MESSAGE_PORTFOLIO_NOT_FOUND));

        BizException error = assertThrows(BizException.class, () -> service.checkOnce(PORTFOLIO_ID, USER_ID));

        assertEquals(ResponseCode.DATA_NOT_FOUND, error.getCode());
        verify(siloService, never()).getSilo(anyLong(), anyString(), anyString());
        verify(triggerEventMapper, never()).insert(any());
        verify(ledgerService, never()).executeOrders(any());
    }

    @Test
    void noEnabledRulesReturnsEmptyEvents() {
        stubSilo();
        when(strategyDefinitionMapper.listEnabledBySiloId(SILO_ID)).thenReturn(List.of());

        DisciplineCheckResult result = service.checkOnce(PORTFOLIO_ID, USER_ID);

        assertNotNull(result.checkBatchId());
        assertTrue(result.events().isEmpty());
        assertSame(snapshot, result.after());
        verify(siloService).getSilo(PORTFOLIO_ID, USER_ID, PortfolioConstants.SILO_DISCIPLINE);
        verify(ledgerService, never()).executeOrders(any());
        verify(triggerEventMapper, never()).insert(any());
    }

    @Test
    void unstructuredEnabledRuleWritesEventAndDoesNotOrder() {
        stubSilo();
        when(strategyDefinitionMapper.listEnabledBySiloId(SILO_ID)).thenReturn(List.of(unstructured(21L, 1)));

        DisciplineCheckResult result = service.checkOnce(PORTFOLIO_ID, USER_ID);

        assertEquals(1, result.events().size());
        StrategyTriggerEventPo event = result.events().get(0);
        assertEquals(DisciplineCheckReasons.UNSTRUCTURED_RULE, event.getReasonCode());
        assertEquals("未配置结构化规则", event.getReasonText());
        assertFalse(event.getFired());
        assertEquals(21L, event.getStrategyId());
        verify(ledgerService, never()).executeOrders(any());
        verify(triggerEventMapper).insert(event);
    }

    @Test
    void calendarNotDueWritesUnfiredEvent() {
        stubSilo();
        Clock midMonth = Clock.fixed(Instant.parse("2024-01-15T02:00:00Z"), MarketCalendarPolicy.SHANGHAI);
        service = new DisciplineCheckServiceImpl(
                siloService, strategyDefinitionMapper, strategyTargetMapper, strategyRuleVersionMapper,
                triggerEventMapper, ledgerService, metricsService, quotePort, new CandidateIndicatorCatalog(),
                midMonth, new ObjectMapper());
        stubTradingDays();
        when(strategyDefinitionMapper.listEnabledBySiloId(SILO_ID)).thenReturn(List.of(structured(21L, 1, CALENDAR_JSON)));
        when(strategyTargetMapper.listByStrategy(21L, USER_ID)).thenReturn(List.of(target("600000.SH", "stock", "100", "DEFAULT")));
        when(strategyRuleVersionMapper.findById(100L)).thenReturn(version(100L, CALENDAR_JSON));

        DisciplineCheckResult result = service.checkOnce(PORTFOLIO_ID, USER_ID);

        assertEquals(DisciplineCheckReasons.CALENDAR_NOT_DUE, result.events().get(0).getReasonCode());
        assertEquals("固定时间表未到期", result.events().get(0).getReasonText());
        assertFalse(result.events().get(0).getFired());
        verify(ledgerService, never()).executeOrders(any());
    }

    @Test
    void monthlyDuePlansOrdersThenWritesEventInTheSameCall() {
        stubSilo();
        stubTradingDays();
        stubQuote("600000.SH", "stock", "10", "11", "9", "10");
        when(strategyDefinitionMapper.listEnabledBySiloId(SILO_ID)).thenReturn(List.of(structured(21L, 1, CALENDAR_JSON)));
        when(strategyTargetMapper.listByStrategy(21L, USER_ID)).thenReturn(List.of(target("600000.SH", "stock", "100", "DEFAULT")));
        when(strategyRuleVersionMapper.findById(100L)).thenReturn(version(100L, CALENDAR_JSON));
        when(ledgerService.executeOrders(any())).thenReturn(new DisciplineExecutionResult(
                List.of(new DisciplineExecutionResult.OrderResult("600000.SH", true, null, null, 88L, new BigDecimal("10000"))),
                after));

        DisciplineCheckResult result = service.checkOnce(PORTFOLIO_ID, USER_ID);

        ArgumentCaptor<DisciplineOrderCommand> command = ArgumentCaptor.forClass(DisciplineOrderCommand.class);
        InOrder order = inOrder(siloService, ledgerService, triggerEventMapper);
        order.verify(siloService).requireSiloForUser(PORTFOLIO_ID, USER_ID, PortfolioConstants.SILO_DISCIPLINE);
        order.verify(siloService).getSilo(PORTFOLIO_ID, USER_ID, PortfolioConstants.SILO_DISCIPLINE);
        order.verify(ledgerService).executeOrders(command.capture());
        order.verify(triggerEventMapper).insert(any());
        DisciplineOrderCommand sent = command.getValue();
        assertEquals(PORTFOLIO_ID, sent.portfolioId());
        assertEquals(USER_ID, sent.userId());
        assertEquals(PortfolioConstants.SILO_DISCIPLINE, sent.silo());
        assertEquals(result.checkBatchId() + ":21", sent.checkBatchId());
        assertEquals("21", sent.ruleId());
        assertEquals("1", sent.ruleVersion());
        assertFalse(sent.orders().isEmpty());
        assertEquals("BUY", sent.orders().get(0).side());
        assertEquals("600000.SH", sent.orders().get(0).symbol());
        StrategyTriggerEventPo event = result.events().get(0);
        assertTrue(event.getFired());
        assertEquals("FIXED_CALENDAR", event.getTriggerMode());
        assertEquals("DEFAULT", event.getTargetGroupUsed());
        assertNull(event.getReasonCode());
        assertEquals(result.checkBatchId(), event.getCheckBatchId());
        assertSame(after, result.after());
        verify(metricsService, never()).metrics(any(), any(), any(), any(), any());
    }

    @Test
    void deviationWithinBandDoesNotOrder() {
        stubSilo();
        SiloSnapshot balanced = SiloSnapshot.builder()
                .portfolioId(PORTFOLIO_ID)
                .silo(PortfolioConstants.SILO_DISCIPLINE)
                .currency("CNY")
                .cashBalance(BigDecimal.ZERO)
                .marketValue(new BigDecimal("100000"))
                .netValue(new BigDecimal("100000"))
                .multiCurrencyMixed(false)
                .positions(List.of(position("600000.SH", "stock", "10000", "100000", "10")))
                .build();
        when(siloService.getSilo(PORTFOLIO_ID, USER_ID, PortfolioConstants.SILO_DISCIPLINE)).thenReturn(balanced);
        when(strategyDefinitionMapper.listEnabledBySiloId(SILO_ID)).thenReturn(List.of(structured(21L, 1, DEVIATION_JSON)));
        when(strategyTargetMapper.listByStrategy(21L, USER_ID)).thenReturn(List.of(target("600000.SH", "stock", "100", "DEFAULT")));
        when(strategyRuleVersionMapper.findById(100L)).thenReturn(version(100L, DEVIATION_JSON));

        DisciplineCheckResult result = service.checkOnce(PORTFOLIO_ID, USER_ID);

        assertEquals(DisciplineCheckReasons.DRIFT_WITHIN_BAND, result.events().get(0).getReasonCode());
        assertFalse(result.events().get(0).getFired());
        verify(ledgerService, never()).executeOrders(any());
    }

    @Test
    void cashTargetUsesCashBalanceForDeviation() {
        stubSilo();
        SiloSnapshot withCash = SiloSnapshot.builder()
                .portfolioId(PORTFOLIO_ID)
                .silo(PortfolioConstants.SILO_DISCIPLINE)
                .currency("CNY")
                .cashBalance(new BigDecimal("20000"))
                .marketValue(new BigDecimal("80000"))
                .netValue(new BigDecimal("100000"))
                .multiCurrencyMixed(false)
                .positions(List.of(position("600000.SH", "stock", "8000", "80000", "10")))
                .build();
        when(siloService.getSilo(PORTFOLIO_ID, USER_ID, PortfolioConstants.SILO_DISCIPLINE)).thenReturn(withCash);
        when(strategyDefinitionMapper.listEnabledBySiloId(SILO_ID)).thenReturn(List.of(structured(21L, 1, DEVIATION_JSON)));
        when(strategyTargetMapper.listByStrategy(21L, USER_ID)).thenReturn(List.of(
                target("600000.SH", "stock", "80", "DEFAULT"),
                target("CASH", "etf", "20", "DEFAULT")));
        when(strategyRuleVersionMapper.findById(100L)).thenReturn(version(100L, DEVIATION_JSON));

        DisciplineCheckResult result = service.checkOnce(PORTFOLIO_ID, USER_ID);

        assertEquals(DisciplineCheckReasons.DRIFT_WITHIN_BAND, result.events().get(0).getReasonCode());
        assertFalse(result.events().get(0).getFired());
        verify(ledgerService, never()).executeOrders(any());
    }

    @Test
    void cashTargetDoesNotFetchQuoteOrWritePriceSkip() {
        stubSilo();
        stubTradingDays();
        stubQuote("600000.SH", "stock", "10", "11", "9", "10");
        String json = "{\"triggerMode\":\"FIXED_CALENDAR\",\"calendar\":\"MONTHLY\",\"minTradeAmount\":99999999}";
        when(strategyDefinitionMapper.listEnabledBySiloId(SILO_ID)).thenReturn(List.of(structured(21L, 1, json)));
        when(strategyTargetMapper.listByStrategy(21L, USER_ID)).thenReturn(List.of(
                target("600000.SH", "stock", "80", "DEFAULT"),
                target("CASH", "etf", "20", "DEFAULT")));
        when(strategyRuleVersionMapper.findById(100L)).thenReturn(version(100L, json));

        DisciplineCheckResult result = service.checkOnce(PORTFOLIO_ID, USER_ID);

        assertEquals(DisciplineCheckReasons.MIN_TRADE_FILTERED, result.events().get(0).getReasonCode());
        assertFalse(result.events().get(0).getFired());
        String summary = result.events().get(0).getOrderSummaryJson();
        assertTrue(summary == null || !summary.contains("CASH"));
        verify(quotePort, never()).dayQuote(eq("CASH"), any(), any());
        verify(ledgerService, never()).executeOrders(any());
    }

    @Test
    void unavailableIndicatorDoesNotOrderAndDoesNotCallLedger() {
        stubSilo();
        stubTradingDays();
        when(quotePort.tradingWindowStart(eq("stock"), any(), eq(20))).thenReturn(LocalDate.of(2024, 1, 4));
        when(metricsService.metrics(eq(PORTFOLIO_ID), eq(USER_ID), anyString(), anyString(),
                eq(PortfolioConstants.SILO_DISCIPLINE)))
                .thenReturn(MetricsResponse.builder().returnPct("").build());
        when(strategyDefinitionMapper.listEnabledBySiloId(SILO_ID)).thenReturn(List.of(structured(21L, 1, CONDITION_JSON)));
        when(strategyTargetMapper.listByStrategy(21L, USER_ID)).thenReturn(List.of(
                target("600000.SH", "stock", "100", "ON_TRUE"),
                target("000001.SZ", "stock", "100", "ON_FALSE")));
        when(strategyRuleVersionMapper.findById(100L)).thenReturn(version(100L, CONDITION_JSON));

        DisciplineCheckResult result = service.checkOnce(PORTFOLIO_ID, USER_ID);

        assertEquals(DisciplineCheckReasons.INDICATOR_UNAVAILABLE, result.events().get(0).getReasonCode());
        verify(metricsService).metrics(PORTFOLIO_ID, USER_ID, "2024-01-04", "2024-01-31",
                PortfolioConstants.SILO_DISCIPLINE);
        verify(ledgerService, never()).executeOrders(any());
    }

    @Test
    void missingTargetGroupWritesEvent() {
        stubSilo();
        stubTradingDays();
        when(strategyDefinitionMapper.listEnabledBySiloId(SILO_ID)).thenReturn(List.of(structured(21L, 1, CALENDAR_JSON)));
        when(strategyTargetMapper.listByStrategy(21L, USER_ID)).thenReturn(List.of());
        when(strategyRuleVersionMapper.findById(100L)).thenReturn(version(100L, CALENDAR_JSON));

        DisciplineCheckResult result = service.checkOnce(PORTFOLIO_ID, USER_ID);

        assertEquals(DisciplineCheckReasons.TARGET_GROUP_MISSING, result.events().get(0).getReasonCode());
        assertEquals("DEFAULT", result.events().get(0).getTargetGroupUsed());
        verify(ledgerService, never()).executeOrders(any());
    }

    @Test
    void mixedCurrencyNavMissingSkipsStructuredRules() {
        stubSilo();
        SiloSnapshot mixed = SiloSnapshot.builder()
                .portfolioId(PORTFOLIO_ID)
                .silo(PortfolioConstants.SILO_DISCIPLINE)
                .multiCurrencyMixed(true)
                .netValue(null)
                .cashBalance(null)
                .marketValue(null)
                .positions(List.of())
                .build();
        when(siloService.getSilo(PORTFOLIO_ID, USER_ID, PortfolioConstants.SILO_DISCIPLINE)).thenReturn(mixed);
        when(strategyDefinitionMapper.listEnabledBySiloId(SILO_ID)).thenReturn(List.of(
                unstructured(20L, 1),
                structured(21L, 2, CALENDAR_JSON)));
        when(strategyRuleVersionMapper.findById(100L)).thenReturn(version(100L, CALENDAR_JSON));

        DisciplineCheckResult result = service.checkOnce(PORTFOLIO_ID, USER_ID);

        assertEquals(DisciplineCheckReasons.UNSTRUCTURED_RULE, result.events().get(0).getReasonCode());
        assertEquals(DisciplineCheckReasons.MULTI_CURRENCY_NAV_MISSING, result.events().get(1).getReasonCode());
        assertEquals("多币种无法给出顶层净值", result.events().get(1).getReasonText());
        verify(ledgerService, never()).executeOrders(any());
        verify(strategyTargetMapper, never()).listByStrategy(any(), any());
    }

    @Test
    void secondRuleSeesLedgerSnapshotAfterFirstRule() {
        stubSilo();
        stubTradingDays();
        stubQuote("600000.SH", "stock", "10", "11", "9", "10");
        stubQuote("000001.SZ", "stock", "10", "11", "9", "10");
        StrategyDefinitionPo first = structured(21L, 1, CALENDAR_JSON);
        StrategyDefinitionPo second = structured(22L, 2, CALENDAR_JSON);
        second.setCurrentVersionId(101L);
        when(strategyDefinitionMapper.listEnabledBySiloId(SILO_ID)).thenReturn(List.of(first, second));
        when(strategyTargetMapper.listByStrategy(21L, USER_ID)).thenReturn(List.of(target("600000.SH", "stock", "100", "DEFAULT")));
        when(strategyTargetMapper.listByStrategy(22L, USER_ID)).thenReturn(List.of(target("000001.SZ", "stock", "100", "DEFAULT")));
        when(strategyRuleVersionMapper.findById(100L)).thenReturn(version(100L, CALENDAR_JSON));
        StrategyRuleVersionPo secondVersion = version(101L, CALENDAR_JSON);
        secondVersion.setVersionNo(2);
        when(strategyRuleVersionMapper.findById(101L)).thenReturn(secondVersion);
        SiloSnapshot afterSecond = SiloSnapshot.builder()
                .portfolioId(PORTFOLIO_ID)
                .silo(PortfolioConstants.SILO_DISCIPLINE)
                .cashBalance(new BigDecimal("500"))
                .marketValue(new BigDecimal("99500"))
                .netValue(new BigDecimal("100000"))
                .build();
        when(ledgerService.executeOrders(any())).thenReturn(
                new DisciplineExecutionResult(List.of(new DisciplineExecutionResult.OrderResult("600000.SH", true, null, null, 1L, new BigDecimal("10000"))), after),
                new DisciplineExecutionResult(List.of(new DisciplineExecutionResult.OrderResult("000001.SZ", true, null, null, 2L, new BigDecimal("500"))), afterSecond));

        DisciplineCheckResult result = service.checkOnce(PORTFOLIO_ID, USER_ID);

        ArgumentCaptor<DisciplineOrderCommand> commands = ArgumentCaptor.forClass(DisciplineOrderCommand.class);
        verify(ledgerService, times(2)).executeOrders(commands.capture());
        assertEquals("21", commands.getAllValues().get(0).ruleId());
        assertEquals("22", commands.getAllValues().get(1).ruleId());
        assertEquals(result.checkBatchId() + ":21", commands.getAllValues().get(0).checkBatchId());
        assertEquals(result.checkBatchId() + ":22", commands.getAllValues().get(1).checkBatchId());
        assertEquals(2, result.events().size());
        assertSame(afterSecond, result.after());
        verify(siloService).getSilo(PORTFOLIO_ID, USER_ID, PortfolioConstants.SILO_DISCIPLINE);
        assertEquals("1", commands.getAllValues().get(0).ruleVersion());
        assertEquals("2", commands.getAllValues().get(1).ruleVersion());
    }

    @Test
    void unknownFieldDoesNotOrder() {
        stubSilo();
        String json = "{\"triggerMode\":\"FIXED_CALENDAR\",\"calendar\":\"MONTHLY\",\"minTradeAmount\":1,\"foo\":1}";
        when(strategyDefinitionMapper.listEnabledBySiloId(SILO_ID)).thenReturn(List.of(structured(21L, 1, json)));
        when(strategyRuleVersionMapper.findById(100L)).thenReturn(version(100L, json));

        DisciplineCheckResult result = service.checkOnce(PORTFOLIO_ID, USER_ID);

        assertEquals(DisciplineCheckReasons.RULE_UNKNOWN_FIELD, result.events().get(0).getReasonCode());
        assertEquals("规则内容包含不认识的字段：foo", result.events().get(0).getReasonText());
        assertFalse(result.events().get(0).getFired());
        verify(ledgerService, never()).executeOrders(any());
    }

    @Test
    void calendarRecordMissingDoesNotOrder() {
        stubSilo();
        when(quotePort.tradingDayStatus(eq("stock"), any()))
                .thenReturn(MarketQuotePort.TradingDayStatus.RECORD_MISSING);
        when(strategyDefinitionMapper.listEnabledBySiloId(SILO_ID)).thenReturn(List.of(structured(21L, 1, CALENDAR_JSON)));
        when(strategyTargetMapper.listByStrategy(21L, USER_ID)).thenReturn(List.of(target("600000.SH", "stock", "100", "DEFAULT")));
        when(strategyRuleVersionMapper.findById(100L)).thenReturn(version(100L, CALENDAR_JSON));

        DisciplineCheckResult result = service.checkOnce(PORTFOLIO_ID, USER_ID);

        assertEquals(DisciplineCheckReasons.CALENDAR_RECORD_MISSING, result.events().get(0).getReasonCode());
        assertEquals("无法判断：交易日历没有当天记录", result.events().get(0).getReasonText());
        assertFalse(result.events().get(0).getFired());
        verify(ledgerService, never()).executeOrders(any());
    }

    @Test
    void calendarQueryFailedDoesNotOrder() {
        stubSilo();
        when(quotePort.tradingDayStatus(eq("stock"), any()))
                .thenReturn(MarketQuotePort.TradingDayStatus.QUERY_FAILED);
        when(strategyDefinitionMapper.listEnabledBySiloId(SILO_ID)).thenReturn(List.of(structured(21L, 1, CALENDAR_JSON)));
        when(strategyTargetMapper.listByStrategy(21L, USER_ID)).thenReturn(List.of(target("600000.SH", "stock", "100", "DEFAULT")));
        when(strategyRuleVersionMapper.findById(100L)).thenReturn(version(100L, CALENDAR_JSON));

        DisciplineCheckResult result = service.checkOnce(PORTFOLIO_ID, USER_ID);

        assertEquals(DisciplineCheckReasons.CALENDAR_QUERY_FAILED, result.events().get(0).getReasonCode());
        assertEquals("无法判断：交易日历查询出错", result.events().get(0).getReasonText());
        assertFalse(result.events().get(0).getFired());
        verify(ledgerService, never()).executeOrders(any());
    }

    @Test
    void minTradeFilterDoesNotCallLedger() {
        stubSilo();
        stubTradingDays();
        stubQuote("600000.SH", "stock", "10", "11", "9", "10");
        String json = "{\"triggerMode\":\"FIXED_CALENDAR\",\"calendar\":\"MONTHLY\",\"minTradeAmount\":99999999}";
        StrategyDefinitionPo rule = structured(21L, 1, json);
        when(strategyDefinitionMapper.listEnabledBySiloId(SILO_ID)).thenReturn(List.of(rule));
        when(strategyTargetMapper.listByStrategy(21L, USER_ID)).thenReturn(List.of(target("600000.SH", "stock", "100", "DEFAULT")));
        when(strategyRuleVersionMapper.findById(100L)).thenReturn(version(100L, json));

        DisciplineCheckResult result = service.checkOnce(PORTFOLIO_ID, USER_ID);

        assertEquals(DisciplineCheckReasons.MIN_TRADE_FILTERED, result.events().get(0).getReasonCode());
        assertFalse(result.events().get(0).getFired());
        verify(ledgerService, never()).executeOrders(any());
        verify(triggerEventMapper).insert(any());
    }

    private void stubSilo() {
        PortfolioSiloPo silo = new PortfolioSiloPo();
        silo.setId(SILO_ID);
        silo.setPortfolioId(PORTFOLIO_ID);
        silo.setSilo(PortfolioConstants.SILO_DISCIPLINE);
        silo.setUserId(USER_ID);
        when(siloService.requireSiloForUser(PORTFOLIO_ID, USER_ID, PortfolioConstants.SILO_DISCIPLINE)).thenReturn(silo);
        when(siloService.getSilo(PORTFOLIO_ID, USER_ID, PortfolioConstants.SILO_DISCIPLINE)).thenReturn(snapshot);
    }

    private void stubTradingDays() {
        when(quotePort.tradingDayStatus(eq("stock"), any())).thenAnswer(invocation -> {
            LocalDate date = invocation.getArgument(1);
            return switch (date.getDayOfWeek()) {
                case SATURDAY, SUNDAY -> MarketQuotePort.TradingDayStatus.NOT_TRADING;
                default -> MarketQuotePort.TradingDayStatus.TRADING;
            };
        });
        org.mockito.Mockito.lenient().when(quotePort.nearestTradingDayOnOrBefore(eq("stock"), any())).thenAnswer(invocation -> {
            LocalDate date = invocation.getArgument(1);
            return switch (date.getDayOfWeek()) {
                case SATURDAY, SUNDAY -> null;
                default -> date;
            };
        });
    }

    private void stubQuote(String symbol, String type, String open, String high, String low, String close) {
        when(quotePort.dayQuote(eq(symbol), eq(type), any())).thenReturn(new MarketQuotePort.DayQuoteView(
                true, true, "2024-01-31", true,
                new BigDecimal(open), new BigDecimal(high), new BigDecimal(low), new BigDecimal(close),
                null, "CNY", null, null));
    }

    private static StrategyDefinitionPo structured(long id, int rank, String json) {
        StrategyDefinitionPo po = new StrategyDefinitionPo();
        po.setId(id);
        po.setPortfolioId(PORTFOLIO_ID);
        po.setUserId(USER_ID);
        po.setSiloId(SILO_ID);
        po.setRank(rank);
        po.setEnabled(true);
        po.setCurrentVersionId(100L);
        po.setRuleJson(json);
        po.setStatus("active");
        return po;
    }

    private static StrategyDefinitionPo unstructured(long id, int rank) {
        StrategyDefinitionPo po = structured(id, rank, "{\"monthly\":true}");
        po.setCurrentVersionId(null);
        return po;
    }

    private static StrategyTargetPo target(String symbol, String type, String percent, String group) {
        StrategyTargetPo po = new StrategyTargetPo();
        po.setSymbol(symbol);
        po.setSymbolType(type);
        po.setTargetWeight(new BigDecimal(percent));
        po.setTargetGroup(group);
        po.setUserId(USER_ID);
        return po;
    }

    private static StrategyRuleVersionPo version(long id, String json) {
        StrategyRuleVersionPo po = new StrategyRuleVersionPo();
        po.setId(id);
        po.setVersionNo(1);
        po.setSnapshotJson(json);
        return po;
    }

    private static ValuationResponse.ValuationPosition position(String symbol, String type,
                                                               String quantity, String market, String price) {
        return ValuationResponse.ValuationPosition.builder()
                .silo(PortfolioConstants.SILO_DISCIPLINE)
                .symbol(symbol)
                .symbolType(type)
                .quantity(new BigDecimal(quantity))
                .marketValue(new BigDecimal(market))
                .lastPrice(new BigDecimal(price))
                .avgCost(new BigDecimal(price))
                .priceStatus("EXACT_DATE")
                .build();
    }
}
