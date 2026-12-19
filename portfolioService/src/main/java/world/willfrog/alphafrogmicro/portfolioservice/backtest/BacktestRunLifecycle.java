package world.willfrog.alphafrogmicro.portfolioservice.backtest;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import world.willfrog.alphafrogmicro.portfolioservice.calculation.BacktestEngineInput;
import world.willfrog.alphafrogmicro.portfolioservice.calculation.EngineNotReadyException;
import world.willfrog.alphafrogmicro.portfolioservice.calculation.StrictBacktestEngine;
import world.willfrog.alphafrogmicro.portfolioservice.calculation.StrictBacktestResult;
import world.willfrog.alphafrogmicro.portfolioservice.calculation.TradingRule;
import world.willfrog.alphafrogmicro.portfolioservice.calculation.UnreadyStrictBacktestEngine;
import world.willfrog.alphafrogmicro.portfolioservice.domain.StrategyBacktestRunPo;
import world.willfrog.alphafrogmicro.portfolioservice.domain.StrategyNavPo;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.StrategyBacktestRunMapper;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.StrategyNavMapper;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;

/**
 * 回测运行的领取、冻结输入校验、成功写净值与失败收尾。不注入引擎 bean，由 {@link #createEngine} 构造。
 */
@Slf4j
@Service
public class BacktestRunLifecycle {

    static final String ERROR_ENGINE_NOT_READY = EngineNotReadyException.DEFAULT_REASON;
    static final String ERROR_FROZEN_INPUT_MISSING = "冻结输入快照缺失";
    static final String ERROR_LIMIT_PCT_MISSING = "冻结输入缺少涨跌停比例键（升级前入队），请重新创建回测";
    static final String ERROR_FROZEN_INPUT_UNREADABLE = "冻结输入无法解析";
    static final String ERROR_LOT_KEYS_MISSING = "冻结输入缺少申报数量键";
    static final String ERROR_COST_UNREADABLE = "冻结输入成本参数无法解析";

    private static final int MARK_RUNNING_ATTEMPTS = 3;
    private static final long DEFAULT_RETRY_INTERVAL_MILLIS = 200L;
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();
    private static final String[] LOT_KEYS = {
            "ashareLotSize", "ashareLotStep", "starLotSize", "starLotStep"
    };

    private final StrategyBacktestRunMapper runMapper;
    private final StrategyNavMapper navMapper;
    private final TransactionTemplate isolatedTransaction;
    private final long retryIntervalMillis;

    @Autowired
    public BacktestRunLifecycle(StrategyBacktestRunMapper runMapper,
                                StrategyNavMapper navMapper,
                                PlatformTransactionManager transactionManager) {
        this(runMapper, navMapper, requiresNew(transactionManager), DEFAULT_RETRY_INTERVAL_MILLIS);
    }

    BacktestRunLifecycle(StrategyBacktestRunMapper runMapper,
                         StrategyNavMapper navMapper,
                         TransactionTemplate isolatedTransaction,
                         long retryIntervalMillis) {
        this.runMapper = runMapper;
        this.navMapper = navMapper;
        this.isolatedTransaction = isolatedTransaction;
        this.retryIntervalMillis = retryIntervalMillis;
    }

    public ConsumeDisposition handle(StrategyBacktestRunEvent event) {
        int updated = commitMarkRunning(event);
        int attempts = 1;
        while (updated == 0) {
            StrategyBacktestRunPo current = runMapper.findByIdAndUser(event.runId(), event.userId());
            if (alreadyClaimed(current)) {
                return ConsumeDisposition.ACK;
            }
            if (attempts >= MARK_RUNNING_ATTEMPTS) {
                return ConsumeDisposition.NACK_NO_REQUEUE;
            }
            sleepBeforeRetry();
            updated = commitMarkRunning(event);
            attempts++;
        }

        StrategyBacktestRunPo run = runMapper.findByIdAndUser(event.runId(), event.userId());
        if (run == null) {
            return ConsumeDisposition.NACK_NO_REQUEUE;
        }

        RunContext context = RunContext.from(run);
        if (StringUtils.isBlank(run.getFrozenInputJson())) {
            finishFailed(run, context, ERROR_FROZEN_INPUT_MISSING, "");
            return ConsumeDisposition.ACK;
        }

        TradingRule tradingRule;
        try {
            tradingRule = parseTradingRule(run.getFrozenInputJson());
        } catch (MissingLimitPctException ex) {
            finishFailed(run, context, ERROR_LIMIT_PCT_MISSING, keepInputVersion(run));
            return ConsumeDisposition.ACK;
        } catch (FrozenInputParseException ex) {
            log.error("Failed to parse frozen input: runId={}", event.runId(), ex);
            finishFailed(run, context, ex.getMessage(), keepInputVersion(run));
            return ConsumeDisposition.ACK;
        }

        StrictBacktestResult result;
        try {
            StrictBacktestEngine engine = createEngine(tradingRule);
            result = engine.execute(new BacktestEngineInput(
                    event.runId(), event.userId(), run.getFrozenInputJson()));
        } catch (EngineNotReadyException ex) {
            finishFailed(run, context, ERROR_ENGINE_NOT_READY, keepInputVersion(run));
            return ConsumeDisposition.ACK;
        } catch (RuntimeException ex) {
            log.error("Backtest engine failed: runId={}", event.runId(), ex);
            String message = StringUtils.defaultIfBlank(ex.getMessage(), "回测执行失败");
            finishFailed(run, context, StringUtils.abbreviate(message, 500), keepInputVersion(run));
            return ConsumeDisposition.ACK;
        }
        finishCompleted(run, context, result);
        return ConsumeDisposition.ACK;
    }

    /**
     * 按交易规则构造严格回测引擎。当前忽略规则参数，返回未就绪占位实现。
     */
    public StrictBacktestEngine createEngine(TradingRule tradingRule) {
        return new UnreadyStrictBacktestEngine();
    }

    protected void sleepBeforeRetry() {
        if (retryIntervalMillis <= 0) {
            return;
        }
        try {
            Thread.sleep(retryIntervalMillis);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("领取回测任务时被中断", ex);
        }
    }

    private int commitMarkRunning(StrategyBacktestRunEvent event) {
        OffsetDateTime startedAt = OffsetDateTime.now();
        Integer rows = isolatedTransaction.execute(status ->
                runMapper.markRunning(event.runId(), event.userId(), startedAt));
        return rows == null ? 0 : rows;
    }

    private void finishCompleted(StrategyBacktestRunPo run, RunContext context, StrictBacktestResult result) {
        List<StrategyNavPo> navRows = toNavRows(run, result);
        StrategyBacktestRunPo patch = metadataPatch(run, context, result, "completed", "");
        isolatedTransaction.execute(status -> {
            if (!navRows.isEmpty()) {
                navMapper.insertBatch(navRows);
            }
            runMapper.markFinishedWithMetadata(patch);
            return null;
        });
    }

    private void finishFailed(StrategyBacktestRunPo run, RunContext context, String errorMessage, String inputVersion) {
        StrategyBacktestRunPo patch = metadataPatch(run, context, null, "failed", errorMessage);
        patch.setInputVersion(inputVersion);
        isolatedTransaction.execute(status -> {
            runMapper.markFinishedWithMetadata(patch);
            return null;
        });
    }

    private StrategyBacktestRunPo metadataPatch(
            StrategyBacktestRunPo run,
            RunContext context,
            StrictBacktestResult result,
            String status,
            String errorMessage) {
        StrategyBacktestRunPo patch = new StrategyBacktestRunPo();
        patch.setId(run.getId());
        patch.setUserId(run.getUserId());
        patch.setStatus(status);
        patch.setFinishedAt(OffsetDateTime.now());
        patch.setErrorMessage(StringUtils.abbreviate(StringUtils.defaultString(errorMessage), 500));
        patch.setDecisionAt(run.getDecisionAt());
        patch.setDecisionTimezone(run.getDecisionTimezone());
        if (result != null) {
            patch.setEngineVersion(blankToEmpty(result.engineVersion()));
            patch.setDataSnapshotId(firstNonBlank(result.dataSnapshotId(), context.dataSnapshotId));
            patch.setDataCutoffAt(result.dataCutoffAt() != null ? result.dataCutoffAt() : context.dataCutoffAt);
            patch.setResultHash(blankToEmpty(result.resultHash()));
        } else {
            patch.setEngineVersion(blankToEmpty(run.getEngineVersion()));
            patch.setDataSnapshotId(blankToEmpty(context.dataSnapshotId));
            patch.setDataCutoffAt(context.dataCutoffAt);
            patch.setResultHash("");
        }
        patch.setInputVersion(keepInputVersion(run));
        patch.setAttemptNo(1);
        return patch;
    }

    private static List<StrategyNavPo> toNavRows(StrategyBacktestRunPo run, StrictBacktestResult result) {
        List<StrategyNavPo> rows = new ArrayList<>();
        if (result == null || result.navSeries() == null) {
            return rows;
        }
        OffsetDateTime now = OffsetDateTime.now();
        for (StrictBacktestResult.DailyNav point : result.navSeries()) {
            if (point == null || point.tradeDate() == null) {
                continue;
            }
            StrategyNavPo row = new StrategyNavPo();
            row.setRunId(run.getId());
            row.setUserId(run.getUserId());
            row.setTradeDate(point.tradeDate());
            row.setNav(point.nav());
            row.setReturnPct(point.returnPct());
            row.setBenchmarkNav(point.benchmarkNav());
            row.setDrawdown(point.drawdown());
            row.setCreatedAt(now);
            rows.add(row);
        }
        return rows;
    }

    private static boolean alreadyClaimed(StrategyBacktestRunPo current) {
        if (current == null || StringUtils.isBlank(current.getStatus())) {
            return false;
        }
        String status = current.getStatus();
        return "running".equals(status) || "completed".equals(status) || "failed".equals(status);
    }

    private static String keepInputVersion(StrategyBacktestRunPo run) {
        return run.getInputVersion() == null ? "" : run.getInputVersion();
    }

    private static TradingRule parseTradingRule(String frozenInputJson) {
        JsonNode root;
        try {
            root = OBJECT_MAPPER.readTree(frozenInputJson);
        } catch (Exception ex) {
            throw new FrozenInputParseException(ERROR_FROZEN_INPUT_UNREADABLE, ex);
        }
        JsonNode costs = root == null ? null : root.get("costs");
        if (costs == null || !costs.isObject()) {
            throw new FrozenInputParseException(ERROR_FROZEN_INPUT_UNREADABLE);
        }
        String ashareLimit = costText(costs, "ashareLimitPct");
        String starLimit = costText(costs, "starLimitPct");
        if (StringUtils.isBlank(ashareLimit) || StringUtils.isBlank(starLimit)) {
            throw new MissingLimitPctException();
        }
        String[] lotValues = new String[LOT_KEYS.length];
        for (int i = 0; i < LOT_KEYS.length; i++) {
            lotValues[i] = costText(costs, LOT_KEYS[i]);
            if (StringUtils.isBlank(lotValues[i])) {
                throw new FrozenInputParseException(ERROR_LOT_KEYS_MISSING);
            }
        }
        try {
            return new TradingRule(
                    new BigDecimal(lotValues[0]),
                    new BigDecimal(lotValues[1]),
                    new BigDecimal(lotValues[2]),
                    new BigDecimal(lotValues[3]),
                    new BigDecimal(ashareLimit),
                    new BigDecimal(starLimit)
            );
        } catch (NumberFormatException ex) {
            throw new FrozenInputParseException(ERROR_COST_UNREADABLE, ex);
        }
    }

    private static String costText(JsonNode costs, String key) {
        if (!costs.has(key)) {
            return null;
        }
        JsonNode value = costs.get(key);
        if (value == null || value.isNull()) {
            return null;
        }
        String text = value.asText();
        return StringUtils.isBlank(text) ? null : text.trim();
    }

    private static String firstNonBlank(String preferred, String fallback) {
        if (StringUtils.isNotBlank(preferred)) {
            return preferred;
        }
        return blankToEmpty(fallback);
    }

    private static String blankToEmpty(String value) {
        return value == null ? "" : value;
    }

    private static TransactionTemplate requiresNew(PlatformTransactionManager transactionManager) {
        TransactionTemplate template = new TransactionTemplate(transactionManager);
        template.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        return template;
    }

    private static final class RunContext {
        private final String dataSnapshotId;
        private final OffsetDateTime dataCutoffAt;

        private RunContext(String dataSnapshotId, OffsetDateTime dataCutoffAt) {
            this.dataSnapshotId = dataSnapshotId;
            this.dataCutoffAt = dataCutoffAt;
        }

        private static RunContext from(StrategyBacktestRunPo run) {
            return new RunContext(blankToEmpty(run.getDataSnapshotId()), run.getDataCutoffAt());
        }
    }

    private static final class MissingLimitPctException extends RuntimeException {
        private MissingLimitPctException() {
            super(ERROR_LIMIT_PCT_MISSING);
        }
    }

    private static final class FrozenInputParseException extends RuntimeException {
        private FrozenInputParseException(String message) {
            super(message);
        }

        private FrozenInputParseException(String message, Throwable cause) {
            super(message, cause);
        }
    }
}
