package world.willfrog.alphafrogmicro.portfolioservice.backtest;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;
import world.willfrog.alphafrogmicro.portfolioservice.calculation.BacktestEngineInput;
import world.willfrog.alphafrogmicro.portfolioservice.calculation.EngineNotReadyException;
import world.willfrog.alphafrogmicro.portfolioservice.calculation.StrictBacktestEngine;
import world.willfrog.alphafrogmicro.portfolioservice.calculation.TradingRule;
import world.willfrog.alphafrogmicro.portfolioservice.calculation.UnreadyStrictBacktestEngine;
import world.willfrog.alphafrogmicro.portfolioservice.domain.StrategyBacktestRunPo;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.StrategyBacktestRunMapper;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.StrategyNavMapper;

import java.math.BigDecimal;
import java.time.OffsetDateTime;

/**
 * 回测运行的领取、冻结输入校验与失败收尾。不注入引擎 bean，由 {@link #createEngine} 构造。
 */
@Slf4j
@Service
public class BacktestRunLifecycle {

    static final String ERROR_ENGINE_NOT_READY = EngineNotReadyException.DEFAULT_REASON;
    static final String ERROR_FROZEN_INPUT_MISSING = "冻结输入快照缺失";
    static final String ERROR_LIMIT_PCT_MISSING = "冻结输入缺少涨跌停比例键（升级前入队），请重新创建回测";

    private static final int MARK_RUNNING_ATTEMPTS = 3;
    private static final long DEFAULT_RETRY_INTERVAL_MILLIS = 200L;
    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();
    private static final String[] COST_KEYS = {
            "ashareLotSize", "ashareLotStep", "starLotSize", "starLotStep",
            "ashareLimitPct", "starLimitPct"
    };

    private final StrategyBacktestRunMapper runMapper;
    /** 预留给成功路径写入净值；占位引擎失败时不调用。 */
    private final StrategyNavMapper navMapper;
    private final TransactionTemplate failureTransaction;
    private final long retryIntervalMillis;

    public BacktestRunLifecycle(StrategyBacktestRunMapper runMapper,
                                StrategyNavMapper navMapper,
                                PlatformTransactionManager transactionManager) {
        this(runMapper, navMapper, requiresNew(transactionManager), DEFAULT_RETRY_INTERVAL_MILLIS);
    }

    BacktestRunLifecycle(StrategyBacktestRunMapper runMapper,
                         StrategyNavMapper navMapper,
                         TransactionTemplate failureTransaction,
                         long retryIntervalMillis) {
        this.runMapper = runMapper;
        this.navMapper = navMapper;
        this.failureTransaction = failureTransaction;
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

        if (StringUtils.isBlank(run.getFrozenInputJson())) {
            finishFailed(run, ERROR_FROZEN_INPUT_MISSING, "");
            return ConsumeDisposition.ACK;
        }

        TradingRule tradingRule;
        try {
            tradingRule = parseTradingRule(run.getFrozenInputJson());
        } catch (MissingLimitPctException ex) {
            finishFailed(run, ERROR_LIMIT_PCT_MISSING, keepInputVersion(run));
            return ConsumeDisposition.ACK;
        } catch (RuntimeException ex) {
            log.error("Failed to parse frozen input: runId={}", event.runId(), ex);
            finishFailed(run, ERROR_LIMIT_PCT_MISSING, keepInputVersion(run));
            return ConsumeDisposition.ACK;
        }

        StrictBacktestEngine engine = createEngine(tradingRule);
        try {
            engine.execute(new BacktestEngineInput(event.runId(), event.userId()));
        } catch (EngineNotReadyException ex) {
            finishFailed(run, ERROR_ENGINE_NOT_READY, keepInputVersion(run));
            return ConsumeDisposition.ACK;
        } catch (RuntimeException ex) {
            log.error("Backtest engine failed: runId={}", event.runId(), ex);
            String message = StringUtils.defaultIfBlank(ex.getMessage(), "回测执行失败");
            finishFailed(run, StringUtils.abbreviate(message, 500), keepInputVersion(run));
            return ConsumeDisposition.ACK;
        }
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
        Integer rows = failureTransaction.execute(status ->
                runMapper.markRunning(event.runId(), event.userId(), startedAt));
        return rows == null ? 0 : rows;
    }

    private void finishFailed(StrategyBacktestRunPo run, String errorMessage, String inputVersion) {
        StrategyBacktestRunPo patch = new StrategyBacktestRunPo();
        patch.setId(run.getId());
        patch.setUserId(run.getUserId());
        patch.setStatus("failed");
        patch.setFinishedAt(OffsetDateTime.now());
        patch.setErrorMessage(StringUtils.abbreviate(errorMessage, 500));
        patch.setDecisionAt(run.getDecisionAt());
        patch.setDecisionTimezone(run.getDecisionTimezone());
        patch.setEngineVersion(run.getEngineVersion());
        patch.setDataSnapshotId("");
        patch.setDataCutoffAt(run.getDataCutoffAt());
        patch.setInputVersion(inputVersion);
        patch.setResultHash("");
        patch.setAttemptNo(1);
        failureTransaction.execute(status -> {
            runMapper.markFinishedWithMetadata(patch);
            return null;
        });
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
            throw new MissingLimitPctException();
        }
        JsonNode costs = root == null ? null : root.get("costs");
        if (costs == null || !costs.isObject()) {
            throw new MissingLimitPctException();
        }
        String[] values = new String[COST_KEYS.length];
        for (int i = 0; i < COST_KEYS.length; i++) {
            values[i] = costText(costs, COST_KEYS[i]);
            if (StringUtils.isBlank(values[i])) {
                throw new MissingLimitPctException();
            }
        }
        return new TradingRule(
                new BigDecimal(values[0]),
                new BigDecimal(values[1]),
                new BigDecimal(values[2]),
                new BigDecimal(values[3]),
                new BigDecimal(values[4]),
                new BigDecimal(values[5])
        );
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

    private static TransactionTemplate requiresNew(PlatformTransactionManager transactionManager) {
        TransactionTemplate template = new TransactionTemplate(transactionManager);
        template.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        return template;
    }

    private static final class MissingLimitPctException extends RuntimeException {
        private MissingLimitPctException() {
            super(ERROR_LIMIT_PCT_MISSING);
        }
    }
}
