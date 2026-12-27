package world.willfrog.alphafrogmicro.portfolioservice.service.impl;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import world.willfrog.alphafrogmicro.common.dto.ResponseCode;
import world.willfrog.alphafrogmicro.portfolioservice.backtest.StrategyBacktestPublisher;
import world.willfrog.alphafrogmicro.portfolioservice.calculation.DefaultBacktestCostSettings;
import world.willfrog.alphafrogmicro.portfolioservice.calculation.FrozenInputCanonicalizer;
import world.willfrog.alphafrogmicro.portfolioservice.domain.PortfolioPo;
import world.willfrog.alphafrogmicro.portfolioservice.domain.StrategyBacktestRunPo;
import world.willfrog.alphafrogmicro.portfolioservice.domain.StrategyDefinitionPo;
import world.willfrog.alphafrogmicro.portfolioservice.domain.StrategyTargetPo;
import world.willfrog.alphafrogmicro.portfolioservice.dto.StrategyBacktestRunCreateRequest;
import world.willfrog.alphafrogmicro.portfolioservice.dto.StrategyBacktestRunResponse;
import world.willfrog.alphafrogmicro.portfolioservice.exception.BizException;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.PortfolioMapper;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.StrategyBacktestRunMapper;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.StrategyDefinitionMapper;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.StrategyNavMapper;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.StrategyTargetMapper;
import world.willfrog.alphafrogmicro.portfolioservice.service.PortfolioSiloService;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class StrategyBacktestCreateTest {

    private static final Long STRATEGY_ID = 11L;
    private static final Long PORTFOLIO_ID = 22L;
    private static final String USER_ID = "user-1";

    @Mock
    private StrategyDefinitionMapper strategyDefinitionMapper;
    @Mock
    private StrategyTargetMapper strategyTargetMapper;
    @Mock
    private StrategyBacktestRunMapper strategyBacktestRunMapper;
    @Mock
    private StrategyNavMapper strategyNavMapper;
    @Mock
    private PortfolioMapper portfolioMapper;
    @Mock
    private StrategyBacktestPublisher backtestPublisher;
    @Mock
    private TransactionTemplate publishFailureTransaction;
    @Mock
    private PortfolioSiloService siloService;

    private StrategyServiceImpl service;

    @BeforeEach
    void setUp() {
        service = new StrategyServiceImpl(
                strategyDefinitionMapper,
                strategyTargetMapper,
                strategyBacktestRunMapper,
                strategyNavMapper,
                portfolioMapper,
                backtestPublisher,
                new DefaultBacktestCostSettings(),
                publishFailureTransaction,
                siloService
        );
    }

    @Test
    void capitalBaseMustBePositive() {
        when(strategyDefinitionMapper.findByIdAndUser(STRATEGY_ID, USER_ID)).thenReturn(activeStrategy(BigDecimal.ZERO));
        when(portfolioMapper.findByIdAndUser(PORTFOLIO_ID, USER_ID)).thenReturn(portfolio("Asia/Shanghai"));

        BizException ex = assertThrows(BizException.class, () -> service.createBacktestRun(STRATEGY_ID, USER_ID, validRequest()));
        assertEquals(ResponseCode.PARAM_ERROR, ex.getCode());
        assertEquals("请先在组合里设置资金", ex.getMessage());
        verify(strategyBacktestRunMapper, never()).insert(any());
    }

    @Test
    void lotKeysRejected() {
        stubReadyStrategy();
        StrategyBacktestRunCreateRequest request = validRequest();
        request.setParamsJson("{\"ashareLotSize\":\"100\"}");

        BizException ex = assertThrows(BizException.class, () -> service.createBacktestRun(STRATEGY_ID, USER_ID, request));
        assertEquals("最小申报数量与递增步长由平台配置决定，不支持在创建回测时传入", ex.getMessage());
    }

    @Test
    void limitKeysRejected() {
        stubReadyStrategy();
        StrategyBacktestRunCreateRequest request = validRequest();
        request.setParamsJson("{\"starLimitPct\":\"0.2\"}");

        BizException ex = assertThrows(BizException.class, () -> service.createBacktestRun(STRATEGY_ID, USER_ID, request));
        assertEquals("涨跌停比例由平台配置决定，不支持在创建回测时传入", ex.getMessage());
    }

    @Test
    void feeRateRejected() {
        stubReadyStrategy();
        StrategyBacktestRunCreateRequest request = validRequest();
        request.setParamsJson("{\"feeRate\":0.001}");

        BizException ex = assertThrows(BizException.class, () -> service.createBacktestRun(STRATEGY_ID, USER_ID, request));
        assertEquals("不允许多只资产共用一个费率", ex.getMessage());
    }

    @Test
    void emptyTargetsRejected() {
        when(strategyDefinitionMapper.findByIdAndUser(STRATEGY_ID, USER_ID)).thenReturn(activeStrategy(new BigDecimal("1000000")));
        when(portfolioMapper.findByIdAndUser(PORTFOLIO_ID, USER_ID)).thenReturn(portfolio("Asia/Shanghai"));
        when(strategyTargetMapper.listByStrategy(STRATEGY_ID, USER_ID)).thenReturn(List.of());

        BizException ex = assertThrows(BizException.class, () -> service.createBacktestRun(STRATEGY_ID, USER_ID, validRequest()));
        assertEquals(ResponseCode.BUSINESS_ERROR, ex.getCode());
        assertEquals("目标比例未配置", ex.getMessage());
    }

    @Test
    void beijingExchangeRejected() {
        when(strategyDefinitionMapper.findByIdAndUser(STRATEGY_ID, USER_ID)).thenReturn(activeStrategy(new BigDecimal("1000000")));
        when(portfolioMapper.findByIdAndUser(PORTFOLIO_ID, USER_ID)).thenReturn(portfolio("Asia/Shanghai"));
        when(strategyTargetMapper.listByStrategy(STRATEGY_ID, USER_ID)).thenReturn(List.of(
                target("830799.BJ", "stock", "1")
        ));

        BizException ex = assertThrows(BizException.class, () -> service.createBacktestRun(STRATEGY_ID, USER_ID, validRequest()));
        assertEquals(ResponseCode.BUSINESS_ERROR, ex.getCode());
        assertEquals("北交所标的不纳入本版交易", ex.getMessage());
    }

    @Test
    void indexTargetRejected() {
        when(strategyDefinitionMapper.findByIdAndUser(STRATEGY_ID, USER_ID)).thenReturn(activeStrategy(new BigDecimal("1000000")));
        when(portfolioMapper.findByIdAndUser(PORTFOLIO_ID, USER_ID)).thenReturn(portfolio("Asia/Shanghai"));
        when(strategyTargetMapper.listByStrategy(STRATEGY_ID, USER_ID)).thenReturn(List.of(
                target("000300.SH", "index", "1")
        ));

        BizException ex = assertThrows(BizException.class, () -> service.createBacktestRun(STRATEGY_ID, USER_ID, validRequest()));
        assertEquals(ResponseCode.BUSINESS_ERROR, ex.getCode());
        assertEquals("指数只作指标输入，不能下单", ex.getMessage());
    }

    @Test
    void weightSumMustBeOneHundred() {
        when(strategyDefinitionMapper.findByIdAndUser(STRATEGY_ID, USER_ID)).thenReturn(activeStrategy(new BigDecimal("1000000")));
        when(portfolioMapper.findByIdAndUser(PORTFOLIO_ID, USER_ID)).thenReturn(portfolio("Asia/Shanghai"));
        when(strategyTargetMapper.listByStrategy(STRATEGY_ID, USER_ID)).thenReturn(List.of(
                target("600036.SH", "stock", "0.40")
        ));

        BizException ex = assertThrows(BizException.class, () -> service.createBacktestRun(STRATEGY_ID, USER_ID, validRequest()));
        assertEquals(ResponseCode.PARAM_ERROR, ex.getCode());
        assertEquals("目标比例合计必须为 100%", ex.getMessage());
    }

    @Test
    void structuredRuleRequiresNewBacktest() {
        StrategyDefinitionPo strategy = activeStrategy(new BigDecimal("1000000"));
        strategy.setRuleJson("""
                {"triggerMode":"FIXED_CALENDAR","calendar":"WEEKLY","minTradeAmount":100}
                """);
        when(strategyDefinitionMapper.findByIdAndUser(STRATEGY_ID, USER_ID)).thenReturn(strategy);
        when(portfolioMapper.findByIdAndUser(PORTFOLIO_ID, USER_ID)).thenReturn(portfolio("Asia/Shanghai"));
        when(strategyTargetMapper.listByStrategy(STRATEGY_ID, USER_ID)).thenReturn(List.of(
                target("600036.SH", "stock", "100")
        ));

        BizException ex = assertThrows(BizException.class, () -> service.createBacktestRun(STRATEGY_ID, USER_ID, validRequest()));
        assertEquals(ResponseCode.PARAM_ERROR, ex.getCode());
        assertEquals("该规则需按新回测接口运行", ex.getMessage());
    }

    @Test
    void usesPortfolioTimezoneWhenRequestOmitsIt() throws Exception {
        stubHappyPath("America/New_York");

        StrategyBacktestRunResponse response = service.createBacktestRun(STRATEGY_ID, USER_ID, validRequest());

        ArgumentCaptor<StrategyBacktestRunPo> captor = ArgumentCaptor.forClass(StrategyBacktestRunPo.class);
        verify(strategyBacktestRunMapper).insert(captor.capture());
        assertEquals("America/New_York", captor.getValue().getDecisionTimezone());
        assertEquals("America/New_York", response.getDecisionTimezone());
        verify(backtestPublisher).publish(any());
    }

    @Test
    void blankPortfolioTimezoneFallsBackToAsiaShanghai() throws Exception {
        stubHappyPath("  ");

        service.createBacktestRun(STRATEGY_ID, USER_ID, validRequest());

        ArgumentCaptor<StrategyBacktestRunPo> captor = ArgumentCaptor.forClass(StrategyBacktestRunPo.class);
        verify(strategyBacktestRunMapper).insert(captor.capture());
        assertEquals("Asia/Shanghai", captor.getValue().getDecisionTimezone());
    }

    @Test
    void enqueueWritesSixCostKeysAndAttemptZero() throws Exception {
        stubHappyPath("Asia/Shanghai");

        service.createBacktestRun(STRATEGY_ID, USER_ID, validRequest());

        ArgumentCaptor<StrategyBacktestRunPo> captor = ArgumentCaptor.forClass(StrategyBacktestRunPo.class);
        verify(strategyBacktestRunMapper).insert(captor.capture());
        StrategyBacktestRunPo saved = captor.getValue();
        assertTrue(saved.getFrozenInputJson().contains("\"ashareLimitPct\":\"0.1\""));
        assertTrue(saved.getFrozenInputJson().contains("\"starLimitPct\":\"0.2\""));
        assertEquals(0, saved.getAttemptNo());
        assertEquals("", saved.getDataSnapshotId());
        assertEquals("", saved.getEngineVersion());
        assertEquals("", saved.getResultHash());
        assertNull(saved.getDataCutoffAt());
        assertEquals("pending", saved.getStatus());
        assertTrue(saved.getParamsJson().contains("\"ashareLimitPct\":\"0.1\""));
        assertTrue(saved.getParamsJson().contains("\"priceChoice\":\"MID_HL\""));
        assertEquals(FrozenInputCanonicalizer.sha256Hex(saved.getFrozenInputJson()), saved.getInputVersion());
    }

    @Test
    void newYorkPortfolioConvertsDecisionTimeWithSeconds() throws Exception {
        stubHappyPath("America/New_York");

        StrategyBacktestRunResponse response = service.createBacktestRun(STRATEGY_ID, USER_ID, validRequest());

        ArgumentCaptor<StrategyBacktestRunPo> captor = ArgumentCaptor.forClass(StrategyBacktestRunPo.class);
        verify(strategyBacktestRunMapper).insert(captor.capture());
        assertEquals(
                "2026-09-28T03:30:00-04:00",
                FrozenInputCanonicalizer.formatOffsetDateTime(captor.getValue().getDecisionAt()));
        assertEquals("America/New_York", response.getDecisionTimezone());
    }

    @Test
    void requestTimezoneOverridesPortfolioTimezone() throws Exception {
        stubHappyPath("America/New_York");
        StrategyBacktestRunCreateRequest request = validRequest();
        request.setTimezone("Asia/Shanghai");

        service.createBacktestRun(STRATEGY_ID, USER_ID, request);

        ArgumentCaptor<StrategyBacktestRunPo> captor = ArgumentCaptor.forClass(StrategyBacktestRunPo.class);
        verify(strategyBacktestRunMapper).insert(captor.capture());
        assertEquals("Asia/Shanghai", captor.getValue().getDecisionTimezone());
        assertEquals(
                "2026-09-28T15:30:00+08:00",
                FrozenInputCanonicalizer.formatOffsetDateTime(captor.getValue().getDecisionAt()));
    }

    @Test
    void illegalTimezoneRejected() {
        stubReadyStrategy();
        StrategyBacktestRunCreateRequest request = validRequest();
        request.setTimezone("+08:00");

        BizException error = assertThrows(
                BizException.class, () -> service.createBacktestRun(STRATEGY_ID, USER_ID, request));
        assertEquals(ResponseCode.PARAM_ERROR, error.getCode());
        assertEquals("时区无法识别", error.getMessage());
        verify(strategyBacktestRunMapper, never()).insert(any());
    }

    @Test
    void missingDecisionTimeRejected() {
        when(strategyDefinitionMapper.findByIdAndUser(STRATEGY_ID, USER_ID)).thenReturn(activeStrategy(new BigDecimal("1000000")));
        StrategyBacktestRunCreateRequest request = validRequest();
        request.setDecisionTime(null);

        BizException error = assertThrows(
                BizException.class, () -> service.createBacktestRun(STRATEGY_ID, USER_ID, request));
        assertEquals(ResponseCode.PARAM_ERROR, error.getCode());
        assertEquals("参数格式错误", error.getMessage());
    }

    @Test
    void fractionalDecisionTimeRejected() {
        when(strategyDefinitionMapper.findByIdAndUser(STRATEGY_ID, USER_ID)).thenReturn(activeStrategy(new BigDecimal("1000000")));
        StrategyBacktestRunCreateRequest request = validRequest();
        request.setDecisionTime("2026-09-28T15:30:00.1+08:00");

        BizException error = assertThrows(
                BizException.class, () -> service.createBacktestRun(STRATEGY_ID, USER_ID, request));
        assertEquals("参数格式错误", error.getMessage());
    }

    @Test
    void invertedRangeRejected() {
        when(strategyDefinitionMapper.findByIdAndUser(STRATEGY_ID, USER_ID)).thenReturn(activeStrategy(new BigDecimal("1000000")));
        StrategyBacktestRunCreateRequest request = validRequest();
        request.setStartDate(LocalDate.parse("2026-09-28"));
        request.setEndDate(LocalDate.parse("2026-01-05"));

        BizException error = assertThrows(
                BizException.class, () -> service.createBacktestRun(STRATEGY_ID, USER_ID, request));
        assertEquals("参数格式错误", error.getMessage());
        verify(strategyBacktestRunMapper, never()).insert(any());
    }

    @Test
    void negativeSlippageRejected() {
        stubReadyStrategy();
        StrategyBacktestRunCreateRequest request = validRequest();
        request.setParamsJson("{\"slippage\":\"-0.1\"}");

        BizException error = assertThrows(
                BizException.class, () -> service.createBacktestRun(STRATEGY_ID, USER_ID, request));
        assertEquals("参数格式错误", error.getMessage());
    }

    @Test
    void amountScaleOverTwoRejected() {
        stubReadyStrategy();
        StrategyBacktestRunCreateRequest request = validRequest();
        request.setParamsJson("{\"feeAmountBySymbol\":{\"600036.SH\":\"1.234\"}}");

        BizException error = assertThrows(
                BizException.class, () -> service.createBacktestRun(STRATEGY_ID, USER_ID, request));
        assertEquals("参数格式错误", error.getMessage());
    }

    @Test
    void trailingTokensInParamsJsonRejected() {
        stubReadyStrategy();
        StrategyBacktestRunCreateRequest request = validRequest();
        request.setParamsJson("{\"slippage\":\"0.1\"}xyz");

        BizException error = assertThrows(
                BizException.class, () -> service.createBacktestRun(STRATEGY_ID, USER_ID, request));
        assertEquals("参数格式错误", error.getMessage());
    }

    @Test
    void unknownParamsKeyRejected() {
        stubReadyStrategy();
        StrategyBacktestRunCreateRequest request = validRequest();
        request.setParamsJson("{\"foo\":\"1\"}");

        BizException error = assertThrows(
                BizException.class, () -> service.createBacktestRun(STRATEGY_ID, USER_ID, request));
        assertEquals("参数格式错误", error.getMessage());
    }

    @Test
    void publishFailureMarksReturnedResponseFailedAfterCommit() throws Exception {
        stubHappyPath("Asia/Shanghai");
        when(publishFailureTransaction.execute(any())).thenAnswer(invocation -> {
            TransactionCallback<?> callback = invocation.getArgument(0);
            return callback.doInTransaction(org.mockito.Mockito.mock(TransactionStatus.class));
        });
        doThrow(new RuntimeException("mq down")).when(backtestPublisher).publish(any());
        TransactionSynchronizationManager.initSynchronization();
        try {
            StrategyBacktestRunResponse response = service.createBacktestRun(STRATEGY_ID, USER_ID, validRequest());
            assertEquals("pending", response.getStatus());
            for (TransactionSynchronization synchronization :
                    new ArrayList<>(TransactionSynchronizationManager.getSynchronizations())) {
                synchronization.afterCommit();
            }
            assertEquals("failed", response.getStatus());
            verify(strategyBacktestRunMapper).markFinished(eq(99L), eq(USER_ID), eq("failed"), any(), any());
        } finally {
            TransactionSynchronizationManager.clearSynchronization();
        }
    }

    private void stubReadyStrategy() {
        when(strategyDefinitionMapper.findByIdAndUser(STRATEGY_ID, USER_ID)).thenReturn(activeStrategy(new BigDecimal("1000000")));
        when(portfolioMapper.findByIdAndUser(PORTFOLIO_ID, USER_ID)).thenReturn(portfolio("Asia/Shanghai"));
    }

    private void stubHappyPath(String portfolioTimezone) {
        when(strategyDefinitionMapper.findByIdAndUser(STRATEGY_ID, USER_ID)).thenReturn(activeStrategy(new BigDecimal("1000000")));
        when(portfolioMapper.findByIdAndUser(PORTFOLIO_ID, USER_ID)).thenReturn(portfolio(portfolioTimezone));
        when(strategyTargetMapper.listByStrategy(STRATEGY_ID, USER_ID)).thenReturn(List.of(
                target("600036.SH", "stock", "40"),
                target("600900.SH", "stock", "35"),
                target("510300.SH", "etf", "25")
        ));
        when(strategyBacktestRunMapper.insert(any())).thenAnswer(invocation -> {
            StrategyBacktestRunPo po = invocation.getArgument(0);
            po.setId(99L);
            return 1;
        });
    }

    private static StrategyBacktestRunCreateRequest validRequest() {
        StrategyBacktestRunCreateRequest request = new StrategyBacktestRunCreateRequest();
        request.setStartDate(LocalDate.parse("2026-01-05"));
        request.setEndDate(LocalDate.parse("2026-09-28"));
        request.setDecisionTime("2026-09-28T15:30:00+08:00");
        request.setParamsJson("{}");
        return request;
    }

    private static StrategyDefinitionPo activeStrategy(BigDecimal capitalBase) {
        StrategyDefinitionPo strategy = new StrategyDefinitionPo();
        strategy.setId(STRATEGY_ID);
        strategy.setPortfolioId(PORTFOLIO_ID);
        strategy.setUserId(USER_ID);
        strategy.setStatus("active");
        strategy.setCapitalBase(capitalBase);
        strategy.setStartDate(LocalDate.parse("2026-01-05"));
        strategy.setEndDate(LocalDate.parse("2026-09-28"));
        return strategy;
    }

    private static PortfolioPo portfolio(String timezone) {
        PortfolioPo portfolio = new PortfolioPo();
        portfolio.setId(PORTFOLIO_ID);
        portfolio.setUserId(USER_ID);
        portfolio.setStatus("active");
        portfolio.setTimezone(timezone);
        return portfolio;
    }

    private static StrategyTargetPo target(String symbol, String symbolType, String weight) {
        StrategyTargetPo target = new StrategyTargetPo();
        target.setSymbol(symbol);
        target.setSymbolType(symbolType);
        target.setTargetWeight(new BigDecimal(weight));
        return target;
    }
}
