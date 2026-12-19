package world.willfrog.alphafrogmicro.portfolioservice.backtest;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.springframework.transaction.TransactionStatus;
import org.springframework.transaction.support.TransactionCallback;
import org.springframework.transaction.support.TransactionTemplate;
import world.willfrog.alphafrogmicro.portfolioservice.calculation.BacktestEngineInput;
import world.willfrog.alphafrogmicro.portfolioservice.calculation.StrictBacktestEngine;
import world.willfrog.alphafrogmicro.portfolioservice.calculation.StrictBacktestResult;
import world.willfrog.alphafrogmicro.portfolioservice.calculation.TradingRule;
import world.willfrog.alphafrogmicro.portfolioservice.domain.StrategyBacktestRunPo;
import world.willfrog.alphafrogmicro.portfolioservice.domain.StrategyNavPo;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.StrategyBacktestRunMapper;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.StrategyNavMapper;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class BacktestRunLifecycleTest {

    private static final Long RUN_ID = 41L;
    private static final Long STRATEGY_ID = 7L;
    private static final String USER_ID = "user-1";
    private static final String SIX_KEY_COSTS = """
            {"costs":{"ashareLotSize":"100","ashareLotStep":"100","starLotSize":"200","starLotStep":"1","ashareLimitPct":"0.1","starLimitPct":"0.2"}}
            """;
    private static final String MISSING_ASHARE_LIMIT = """
            {"costs":{"ashareLotSize":"100","ashareLotStep":"100","starLotSize":"200","starLotStep":"1","starLimitPct":"0.2"}}
            """;

    @Mock
    private StrategyBacktestRunMapper runMapper;
    @Mock
    private StrategyNavMapper navMapper;
    @Mock
    private TransactionTemplate transactionTemplate;

    private BacktestRunLifecycle lifecycle;
    private final StrategyBacktestRunEvent event = new StrategyBacktestRunEvent(RUN_ID, STRATEGY_ID, USER_ID);

    @BeforeEach
    void setUp() {
        when(transactionTemplate.execute(any())).thenAnswer(invocation -> {
            TransactionCallback<?> callback = invocation.getArgument(0);
            return callback.doInTransaction(org.mockito.Mockito.mock(TransactionStatus.class));
        });
        lifecycle = spy(new BacktestRunLifecycle(runMapper, navMapper, transactionTemplate, 0L));
    }

    @Test
    void placeholderEngineMarksFailedWithoutNav() {
        StrategyBacktestRunPo run = runningWithFrozen(SIX_KEY_COSTS);
        run.setInputVersion("enqueue-v1");
        run.setDecisionAt(OffsetDateTime.parse("2026-12-20T03:00:00Z"));
        run.setDecisionTimezone("Asia/Shanghai");
        when(runMapper.markRunning(eq(RUN_ID), eq(USER_ID), any())).thenReturn(1);
        when(runMapper.findByIdAndUser(RUN_ID, USER_ID)).thenReturn(run);

        assertEquals(ConsumeDisposition.ACK, lifecycle.handle(event));

        StrategyBacktestRunPo finished = captureFinished();
        assertEquals("failed", finished.getStatus());
        assertEquals("严格回测引擎未就绪", finished.getErrorMessage());
        assertEquals("", finished.getDataSnapshotId());
        assertEquals(1, finished.getAttemptNo());
        assertEquals("enqueue-v1", finished.getInputVersion());
        assertEquals("", finished.getResultHash());
        assertEquals(run.getDecisionAt(), finished.getDecisionAt());
        assertEquals("Asia/Shanghai", finished.getDecisionTimezone());
        verify(navMapper, never()).insertBatch(any());
        verify(lifecycle).createEngine(any(TradingRule.class));
        assertInstanceOf(
                world.willfrog.alphafrogmicro.portfolioservice.calculation.UnreadyStrictBacktestEngine.class,
                lifecycle.createEngine(new TradingRule(
                        new BigDecimal("100"), new BigDecimal("100"),
                        new BigDecimal("200"), new BigDecimal("1"),
                        new BigDecimal("0.1"), new BigDecimal("0.2"))));
    }

    @Test
    void blankFrozenInputFailsWithoutCreateEngine() {
        StrategyBacktestRunPo run = runningWithFrozen("  ");
        run.setInputVersion("should-not-keep");
        when(runMapper.markRunning(eq(RUN_ID), eq(USER_ID), any())).thenReturn(1);
        when(runMapper.findByIdAndUser(RUN_ID, USER_ID)).thenReturn(run);

        assertEquals(ConsumeDisposition.ACK, lifecycle.handle(event));

        StrategyBacktestRunPo finished = captureFinished();
        assertEquals("failed", finished.getStatus());
        assertEquals("冻结输入快照缺失", finished.getErrorMessage());
        assertEquals("", finished.getInputVersion());
        assertEquals("", finished.getDataSnapshotId());
        verify(lifecycle, never()).createEngine(any());
        verify(navMapper, never()).insertBatch(any());
    }

    @Test
    void missingAshareLimitPctFailsWithoutCreateEngine() {
        StrategyBacktestRunPo run = runningWithFrozen(MISSING_ASHARE_LIMIT);
        run.setInputVersion("enqueue-v2");
        when(runMapper.markRunning(eq(RUN_ID), eq(USER_ID), any())).thenReturn(1);
        when(runMapper.findByIdAndUser(RUN_ID, USER_ID)).thenReturn(run);

        assertEquals(ConsumeDisposition.ACK, lifecycle.handle(event));

        StrategyBacktestRunPo finished = captureFinished();
        assertEquals("failed", finished.getStatus());
        assertEquals("冻结输入缺少涨跌停比例键（升级前入队），请重新创建回测", finished.getErrorMessage());
        assertEquals("enqueue-v2", finished.getInputVersion());
        verify(lifecycle, never()).createEngine(any());
        verify(navMapper, never()).insertBatch(any());
    }

    @Test
    void malformedFrozenInputUsesParseFailureReason() {
        StrategyBacktestRunPo run = runningWithFrozen("{not-json");
        run.setInputVersion("enqueue-v3");
        when(runMapper.markRunning(eq(RUN_ID), eq(USER_ID), any())).thenReturn(1);
        when(runMapper.findByIdAndUser(RUN_ID, USER_ID)).thenReturn(run);

        assertEquals(ConsumeDisposition.ACK, lifecycle.handle(event));

        StrategyBacktestRunPo finished = captureFinished();
        assertEquals("failed", finished.getStatus());
        assertEquals("冻结输入无法解析", finished.getErrorMessage());
        assertEquals("enqueue-v3", finished.getInputVersion());
        verify(lifecycle, never()).createEngine(any());
    }

    @Test
    void alreadyCompletedAfterZeroMarkRunningAcksWithoutFinish() {
        StrategyBacktestRunPo completed = new StrategyBacktestRunPo();
        completed.setId(RUN_ID);
        completed.setUserId(USER_ID);
        completed.setStatus("completed");
        when(runMapper.markRunning(eq(RUN_ID), eq(USER_ID), any())).thenReturn(0);
        when(runMapper.findByIdAndUser(RUN_ID, USER_ID)).thenReturn(completed);

        assertEquals(ConsumeDisposition.ACK, lifecycle.handle(event));

        verify(runMapper, never()).markFinishedWithMetadata(any());
        verify(runMapper, times(1)).markRunning(eq(RUN_ID), eq(USER_ID), any());
        verify(lifecycle, never()).createEngine(any());
        verify(navMapper, never()).insertBatch(any());
    }

    @Test
    void alreadyRunningAfterZeroMarkRunningAcksWithoutFinish() {
        StrategyBacktestRunPo running = new StrategyBacktestRunPo();
        running.setId(RUN_ID);
        running.setUserId(USER_ID);
        running.setStatus("running");
        when(runMapper.markRunning(eq(RUN_ID), eq(USER_ID), any())).thenReturn(0);
        when(runMapper.findByIdAndUser(RUN_ID, USER_ID)).thenReturn(running);

        assertEquals(ConsumeDisposition.ACK, lifecycle.handle(event));

        verify(runMapper, never()).markFinishedWithMetadata(any());
        verify(lifecycle, never()).createEngine(any());
    }

    @Test
    void alreadyFailedAfterZeroMarkRunningAcksWithoutFinish() {
        StrategyBacktestRunPo failed = new StrategyBacktestRunPo();
        failed.setId(RUN_ID);
        failed.setUserId(USER_ID);
        failed.setStatus("failed");
        when(runMapper.markRunning(eq(RUN_ID), eq(USER_ID), any())).thenReturn(0);
        when(runMapper.findByIdAndUser(RUN_ID, USER_ID)).thenReturn(failed);

        assertEquals(ConsumeDisposition.ACK, lifecycle.handle(event));

        verify(runMapper, never()).markFinishedWithMetadata(any());
        verify(lifecycle, never()).createEngine(any());
    }

    @Test
    void pendingZeroRowsThenSucceedsOnRetry() {
        StrategyBacktestRunPo pending = new StrategyBacktestRunPo();
        pending.setId(RUN_ID);
        pending.setUserId(USER_ID);
        pending.setStatus("pending");
        StrategyBacktestRunPo running = runningWithFrozen(SIX_KEY_COSTS);
        when(runMapper.markRunning(eq(RUN_ID), eq(USER_ID), any())).thenReturn(0, 1);
        when(runMapper.findByIdAndUser(RUN_ID, USER_ID)).thenReturn(pending, running);

        assertEquals(ConsumeDisposition.ACK, lifecycle.handle(event));

        verify(runMapper, times(2)).markRunning(eq(RUN_ID), eq(USER_ID), any());
        verify(lifecycle, times(1)).sleepBeforeRetry();
        verify(runMapper).markFinishedWithMetadata(any());
    }

    @Test
    void pendingZeroRowsRetriesThreeTimesThenNacks() {
        StrategyBacktestRunPo pending = new StrategyBacktestRunPo();
        pending.setId(RUN_ID);
        pending.setUserId(USER_ID);
        pending.setStatus("pending");
        when(runMapper.markRunning(eq(RUN_ID), eq(USER_ID), any())).thenReturn(0);
        when(runMapper.findByIdAndUser(RUN_ID, USER_ID)).thenReturn(pending);

        assertEquals(ConsumeDisposition.NACK_NO_REQUEUE, lifecycle.handle(event));

        verify(runMapper, times(3)).markRunning(eq(RUN_ID), eq(USER_ID), any());
        verify(lifecycle, times(2)).sleepBeforeRetry();
        verify(runMapper, never()).markFinishedWithMetadata(any());
        verify(lifecycle, never()).createEngine(any());
    }

    @Test
    void missingRowRetriesThreeTimesThenNacks() {
        when(runMapper.markRunning(eq(RUN_ID), eq(USER_ID), any())).thenReturn(0);
        when(runMapper.findByIdAndUser(RUN_ID, USER_ID)).thenReturn(null);

        assertEquals(ConsumeDisposition.NACK_NO_REQUEUE, lifecycle.handle(event));

        verify(runMapper, times(3)).markRunning(eq(RUN_ID), eq(USER_ID), any());
        verify(lifecycle, times(2)).sleepBeforeRetry();
        verify(runMapper, never()).markFinishedWithMetadata(any());
    }

    @Test
    void sixKeysStillUseUnreadyEngineIgnoringTradingRule() {
        StrategyBacktestRunPo run = runningWithFrozen(SIX_KEY_COSTS);
        when(runMapper.markRunning(eq(RUN_ID), eq(USER_ID), any())).thenReturn(1);
        when(runMapper.findByIdAndUser(RUN_ID, USER_ID)).thenReturn(run);

        assertEquals(ConsumeDisposition.ACK, lifecycle.handle(event));

        ArgumentCaptor<TradingRule> ruleCaptor = ArgumentCaptor.forClass(TradingRule.class);
        verify(lifecycle).createEngine(ruleCaptor.capture());
        TradingRule rule = ruleCaptor.getValue();
        assertEquals(new BigDecimal("100"), rule.ashareLotSize());
        assertEquals(new BigDecimal("100"), rule.ashareLotStep());
        assertEquals(new BigDecimal("200"), rule.starLotSize());
        assertEquals(new BigDecimal("1"), rule.starLotStep());
        assertEquals(new BigDecimal("0.1"), rule.ashareLimitPct());
        assertEquals(new BigDecimal("0.2"), rule.starLimitPct());
        assertInstanceOf(
                world.willfrog.alphafrogmicro.portfolioservice.calculation.UnreadyStrictBacktestEngine.class,
                lifecycle.createEngine(rule));

        StrategyBacktestRunPo finished = captureFinished();
        assertEquals("failed", finished.getStatus());
        assertEquals("严格回测引擎未就绪", finished.getErrorMessage());
        assertEquals("", finished.getDataSnapshotId());
        assertEquals(1, finished.getAttemptNo());
        verify(navMapper, never()).insertBatch(any());
    }

    @Test
    void successfulEngineWritesNavAndCompletedMetadataInOneTransaction() {
        StrategyBacktestRunPo run = runningWithFrozen(SIX_KEY_COSTS);
        run.setInputVersion("enqueue-v4");
        run.setDecisionAt(OffsetDateTime.parse("2026-09-28T15:30:00+08:00"));
        run.setDecisionTimezone("Asia/Shanghai");
        when(runMapper.markRunning(eq(RUN_ID), eq(USER_ID), any())).thenReturn(1);
        when(runMapper.findByIdAndUser(RUN_ID, USER_ID)).thenReturn(run);
        OffsetDateTime cutoff = OffsetDateTime.parse("2026-09-28T15:00:00+08:00");
        StrictBacktestResult result = new StrictBacktestResult(
                List.of(new StrictBacktestResult.DailyNav(
                        LocalDate.parse("2026-01-05"),
                        new BigDecimal("1.01"),
                        new BigDecimal("0.01"),
                        new BigDecimal("1.00"),
                        new BigDecimal("0"))),
                "engine-1",
                "11111111-1111-1111-1111-111111111111",
                cutoff,
                "result-hash-1");
        doReturn(succeedingEngine(result)).when(lifecycle).createEngine(any());

        assertEquals(ConsumeDisposition.ACK, lifecycle.handle(event));

        ArgumentCaptor<List<StrategyNavPo>> navCaptor = listCaptor();
        verify(navMapper).insertBatch(navCaptor.capture());
        StrategyNavPo nav = navCaptor.getValue().get(0);
        assertEquals(RUN_ID, nav.getRunId());
        assertEquals(USER_ID, nav.getUserId());
        assertEquals(LocalDate.parse("2026-01-05"), nav.getTradeDate());
        assertEquals(new BigDecimal("1.01"), nav.getNav());

        StrategyBacktestRunPo finished = captureFinished();
        assertEquals("completed", finished.getStatus());
        assertEquals("", finished.getErrorMessage());
        assertEquals("engine-1", finished.getEngineVersion());
        assertEquals("11111111-1111-1111-1111-111111111111", finished.getDataSnapshotId());
        assertEquals(cutoff, finished.getDataCutoffAt());
        assertEquals("enqueue-v4", finished.getInputVersion());
        assertEquals("result-hash-1", finished.getResultHash());
        assertEquals(1, finished.getAttemptNo());
        verify(transactionTemplate, times(2)).execute(any());
    }

    @Test
    void engineFailureKeepsExistingSnapshotId() {
        StrategyBacktestRunPo run = runningWithFrozen(SIX_KEY_COSTS);
        run.setInputVersion("enqueue-v5");
        run.setDataSnapshotId("22222222-2222-2222-2222-222222222222");
        run.setDataCutoffAt(OffsetDateTime.parse("2026-09-28T15:00:00+08:00"));
        when(runMapper.markRunning(eq(RUN_ID), eq(USER_ID), any())).thenReturn(1);
        when(runMapper.findByIdAndUser(RUN_ID, USER_ID)).thenReturn(run);
        doReturn(failingEngine("行情中断")).when(lifecycle).createEngine(any());

        assertEquals(ConsumeDisposition.ACK, lifecycle.handle(event));

        StrategyBacktestRunPo finished = captureFinished();
        assertEquals("failed", finished.getStatus());
        assertEquals("行情中断", finished.getErrorMessage());
        assertEquals("22222222-2222-2222-2222-222222222222", finished.getDataSnapshotId());
        assertEquals(run.getDataCutoffAt(), finished.getDataCutoffAt());
        assertEquals("enqueue-v5", finished.getInputVersion());
        assertEquals("", finished.getResultHash());
        assertEquals(1, finished.getAttemptNo());
        verify(navMapper, never()).insertBatch(any());
    }

    @Test
    void createEngineExceptionMarksFailed() {
        StrategyBacktestRunPo run = runningWithFrozen(SIX_KEY_COSTS);
        when(runMapper.markRunning(eq(RUN_ID), eq(USER_ID), any())).thenReturn(1);
        when(runMapper.findByIdAndUser(RUN_ID, USER_ID)).thenReturn(run);
        doThrow(new IllegalStateException("构造失败")).when(lifecycle).createEngine(any());

        assertEquals(ConsumeDisposition.ACK, lifecycle.handle(event));

        StrategyBacktestRunPo finished = captureFinished();
        assertEquals("failed", finished.getStatus());
        assertEquals("构造失败", finished.getErrorMessage());
        verify(navMapper, never()).insertBatch(any());
    }

    @SuppressWarnings("unchecked")
    private static ArgumentCaptor<List<StrategyNavPo>> listCaptor() {
        return ArgumentCaptor.forClass(List.class);
    }

    private StrategyBacktestRunPo captureFinished() {
        ArgumentCaptor<StrategyBacktestRunPo> captor = ArgumentCaptor.forClass(StrategyBacktestRunPo.class);
        verify(runMapper).markFinishedWithMetadata(captor.capture());
        return captor.getValue();
    }

    private static StrategyBacktestRunPo runningWithFrozen(String frozen) {
        StrategyBacktestRunPo run = new StrategyBacktestRunPo();
        run.setId(RUN_ID);
        run.setUserId(USER_ID);
        run.setStrategyId(STRATEGY_ID);
        run.setStatus("running");
        run.setFrozenInputJson(frozen);
        return run;
    }

    private static StrictBacktestEngine succeedingEngine(StrictBacktestResult result) {
        return new StrictBacktestEngine() {
            @Override
            public void validateOrder(String symbol,
                                      world.willfrog.alphafrogmicro.portfolioservice.calculation.OrderSide side,
                                      BigDecimal quantity,
                                      BigDecimal availableQuantity) {
            }

            @Override
            public StrictBacktestResult execute(BacktestEngineInput input) {
                return result;
            }
        };
    }

    private static StrictBacktestEngine failingEngine(String message) {
        return new StrictBacktestEngine() {
            @Override
            public void validateOrder(String symbol,
                                      world.willfrog.alphafrogmicro.portfolioservice.calculation.OrderSide side,
                                      BigDecimal quantity,
                                      BigDecimal availableQuantity) {
            }

            @Override
            public StrictBacktestResult execute(BacktestEngineInput input) {
                throw new IllegalStateException(message);
            }
        };
    }
}
