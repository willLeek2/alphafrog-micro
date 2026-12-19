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
import world.willfrog.alphafrogmicro.portfolioservice.calculation.TradingRule;
import world.willfrog.alphafrogmicro.portfolioservice.domain.StrategyBacktestRunPo;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.StrategyBacktestRunMapper;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.StrategyNavMapper;

import java.math.BigDecimal;
import java.time.OffsetDateTime;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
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
            {"costs":{"ashareLotSize":"100","ashareLotStep":"100","starLotSize":"200","starLotStep":"200","ashareLimitPct":"0.1","starLimitPct":"0.2"}}
            """;
    private static final String MISSING_ASHARE_LIMIT = """
            {"costs":{"ashareLotSize":"100","ashareLotStep":"100","starLotSize":"200","starLotStep":"200","starLimitPct":"0.2"}}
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
                        new BigDecimal("200"), new BigDecimal("200"),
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
        assertEquals(new BigDecimal("200"), rule.starLotStep());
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
}
