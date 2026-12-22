package world.willfrog.agent.platform.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Component;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import world.willfrog.agent.platform.entity.AgentModelPrice;
import world.willfrog.agent.platform.exception.AgentModelPriceRejectedException;
import world.willfrog.agent.platform.mapper.AgentModelPriceMapper;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Objects;

/**
 * 模型单价表的查询与受控写入。
 *
 * <p>{@link #resolveEffectivePrice(String, OffsetDateTime)} 只按模型名和 {@code calledAt} 匹配：
 * 选取 {@code effective_from <= calledAt} 的最新一行。配置冲突只检查选中的那一个最新生效时间
 * 是否出现两行，不把历史上多个正常版本算进冲突。</p>
 *
 * <p>{@link #insertVersion} 每次尝试在独立事务里对该模型已有行加行锁，再校验生效时间并生成
 * {@code yyyyMMdd-序号}。某个模型还没有任何历史行时，{@code FOR UPDATE} 锁不到不存在的行；
 * 版本号唯一约束冲突时结束当前事务，再开新事务重取序号插入一次。同一生效时间的唯一约束冲突直接拒绝。</p>
 */
@Component
public class AgentModelPriceService {

    static final ZoneId VERSION_ZONE = ZoneId.of("Asia/Shanghai");
    private static final DateTimeFormatter DAY_FORMAT = DateTimeFormatter.BASIC_ISO_DATE;
    private static final Logger log = LoggerFactory.getLogger(AgentModelPriceService.class);

    private final AgentModelPriceMapper mapper;
    private final TransactionTemplate transactionTemplate;

    @Autowired
    public AgentModelPriceService(AgentModelPriceMapper mapper,
                                  ObjectProvider<PlatformTransactionManager> transactionManagerProvider) {
        this(mapper, transactionTemplateOf(transactionManagerProvider));
    }

    AgentModelPriceService(AgentModelPriceMapper mapper, TransactionTemplate transactionTemplate) {
        this.mapper = Objects.requireNonNull(mapper, "mapper");
        this.transactionTemplate = transactionTemplate;
    }

    /**
     * 按模型名和调用完成时间选取生效单价。
     *
     * @return 匹配到唯一一行时为 {@link EffectivePrice#found(AgentModelPrice)}；
     *         没有匹配行为 {@link EffectivePrice#missing()}；
     *         选中的生效时间出现两行时为 {@link EffectivePrice#conflict()}
     */
    public EffectivePrice resolveEffectivePrice(String modelName, OffsetDateTime calledAt) {
        if (modelName == null || modelName.isBlank() || calledAt == null) {
            return EffectivePrice.missing();
        }
        OffsetDateTime latestFrom = mapper.selectLatestEffectiveFrom(modelName, calledAt);
        if (latestFrom == null) {
            return EffectivePrice.missing();
        }
        List<AgentModelPrice> rows = mapper.selectByModelAndEffectiveFrom(modelName, latestFrom);
        if (rows == null || rows.isEmpty()) {
            return EffectivePrice.missing();
        }
        if (rows.size() > 1) {
            log.warn("AF_LLM_CALL_COST event=PRICE_CONFLICT modelName={} effectiveFrom={} rowCount={}",
                    modelName, latestFrom, rows.size());
            return EffectivePrice.conflict();
        }
        return EffectivePrice.found(rows.get(0));
    }

    /**
     * 插入一条新单价版本。新生效时间早于该模型已有最大 {@code effective_from} 时拒绝。
     * 版本号唯一约束冲突时结束当前事务，再开新事务重取序号插入一次。
     */
    public AgentModelPrice insertVersion(String modelName,
                                         OffsetDateTime effectiveFrom,
                                         BigDecimal inputUnitPrice,
                                         BigDecimal outputUnitPrice,
                                         BigDecimal cachedInputUnitPrice,
                                         String createdBy) {
        requireInsertArgs(modelName, effectiveFrom, inputUnitPrice, outputUnitPrice);
        if (transactionTemplate == null) {
            throw new IllegalStateException("insertVersion 需要数据库事务");
        }
        RuntimeException pendingUnique = null;
        for (int attempt = 1; attempt <= 2; attempt++) {
            try {
                return transactionTemplate.execute(status ->
                        insertVersionInTransaction(modelName, effectiveFrom, inputUnitPrice,
                                outputUnitPrice, cachedInputUnitPrice, createdBy));
            } catch (AgentModelPriceRejectedException rejected) {
                throw rejected;
            } catch (RuntimeException failure) {
                if (AgentLlmCallCostUniqueViolations.isPriceEffectiveConflict(failure)) {
                    throw new AgentModelPriceRejectedException(
                            "该模型已存在相同生效时间的单价: modelName=" + modelName
                                    + " effectiveFrom=" + effectiveFrom);
                }
                boolean retryable = AgentLlmCallCostUniqueViolations.isPriceVersionConflict(failure)
                        || AgentLlmCallCostUniqueViolations.isUniqueViolation(failure);
                if (retryable && attempt < 2) {
                    log.warn("AF_LLM_CALL_COST event=PRICE_INSERT_CONFLICT modelName={} error={}",
                            modelName, failure.getClass().getSimpleName());
                    pendingUnique = failure;
                    continue;
                }
                throw failure;
            }
        }
        throw pendingUnique != null
                ? pendingUnique
                : new IllegalStateException("insertVersion 未完成");
    }

    private AgentModelPrice insertVersionInTransaction(String modelName,
                                                       OffsetDateTime effectiveFrom,
                                                       BigDecimal inputUnitPrice,
                                                       BigDecimal outputUnitPrice,
                                                       BigDecimal cachedInputUnitPrice,
                                                       String createdBy) {
        mapper.lockByModelName(modelName);
        rejectIfEarlierThanExisting(modelName, effectiveFrom);
        AgentModelPrice row = newRow(modelName, effectiveFrom, inputUnitPrice, outputUnitPrice,
                cachedInputUnitPrice, createdBy, nextVersion(modelName, effectiveFrom));
        mapper.insert(row);
        return row;
    }

    private void rejectIfEarlierThanExisting(String modelName, OffsetDateTime effectiveFrom) {
        OffsetDateTime maxEffectiveFrom = mapper.selectMaxEffectiveFrom(modelName);
        if (maxEffectiveFrom != null && effectiveFrom.isBefore(maxEffectiveFrom)) {
            throw new AgentModelPriceRejectedException(
                    "新生效时间早于该模型已有最大生效时间: modelName=" + modelName
                            + " effectiveFrom=" + effectiveFrom
                            + " maxEffectiveFrom=" + maxEffectiveFrom);
        }
    }

    private String nextVersion(String modelName, OffsetDateTime effectiveFrom) {
        String dayPrefix = effectiveFrom.atZoneSameInstant(VERSION_ZONE).toLocalDate().format(DAY_FORMAT);
        int seq = mapper.selectMaxSeqForDay(modelName, dayPrefix) + 1;
        return dayPrefix + "-" + seq;
    }

    private static AgentModelPrice newRow(String modelName,
                                          OffsetDateTime effectiveFrom,
                                          BigDecimal inputUnitPrice,
                                          BigDecimal outputUnitPrice,
                                          BigDecimal cachedInputUnitPrice,
                                          String createdBy,
                                          String priceVersion) {
        AgentModelPrice row = new AgentModelPrice();
        row.setModelName(modelName);
        row.setPriceVersion(priceVersion);
        row.setEffectiveFrom(effectiveFrom);
        row.setInputUnitPrice(inputUnitPrice);
        row.setOutputUnitPrice(outputUnitPrice);
        row.setCachedInputUnitPrice(cachedInputUnitPrice);
        row.setPriceUnit(AgentModelPrice.UNIT_PER_MILLION_TOKENS);
        row.setCurrency(AgentModelPrice.CURRENCY_USD);
        row.setCreatedBy(createdBy);
        return row;
    }

    private static void requireInsertArgs(String modelName,
                                          OffsetDateTime effectiveFrom,
                                          BigDecimal inputUnitPrice,
                                          BigDecimal outputUnitPrice) {
        if (modelName == null || modelName.isBlank()) {
            throw new AgentModelPriceRejectedException("模型名不能为空");
        }
        if (effectiveFrom == null) {
            throw new AgentModelPriceRejectedException("生效时间不能为空");
        }
        if (inputUnitPrice == null || inputUnitPrice.signum() < 0) {
            throw new AgentModelPriceRejectedException("输入单价必须为非负数");
        }
        if (outputUnitPrice == null || outputUnitPrice.signum() < 0) {
            throw new AgentModelPriceRejectedException("输出单价必须为非负数");
        }
    }

    private static TransactionTemplate transactionTemplateOf(
            ObjectProvider<PlatformTransactionManager> transactionManagerProvider) {
        if (transactionManagerProvider == null) {
            return null;
        }
        PlatformTransactionManager manager = transactionManagerProvider.getIfAvailable();
        return manager == null ? null : new TransactionTemplate(manager);
    }

    /**
     * {@link #resolveEffectivePrice(String, OffsetDateTime)} 的匹配结果。
     */
    public static final class EffectivePrice {
        private final AgentModelPrice price;
        private final boolean conflict;

        private EffectivePrice(AgentModelPrice price, boolean conflict) {
            this.price = price;
            this.conflict = conflict;
        }

        public static EffectivePrice found(AgentModelPrice price) {
            return new EffectivePrice(price, false);
        }

        public static EffectivePrice missing() {
            return new EffectivePrice(null, false);
        }

        public static EffectivePrice conflict() {
            return new EffectivePrice(null, true);
        }

        public AgentModelPrice price() {
            return price;
        }

        public boolean isConflict() {
            return conflict;
        }

        public boolean found() {
            return price != null;
        }
    }
}
