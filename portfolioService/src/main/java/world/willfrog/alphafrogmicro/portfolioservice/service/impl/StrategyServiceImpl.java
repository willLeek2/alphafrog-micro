package world.willfrog.alphafrogmicro.portfolioservice.service.impl;

import org.apache.commons.lang3.StringUtils;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import world.willfrog.alphafrogmicro.common.dto.ResponseCode;
import world.willfrog.alphafrogmicro.portfolioservice.backtest.BacktestCreateRequestSupport;
import world.willfrog.alphafrogmicro.portfolioservice.backtest.StrategyBacktestPublisher;
import world.willfrog.alphafrogmicro.portfolioservice.backtest.StrategyBacktestRunEvent;
import world.willfrog.alphafrogmicro.portfolioservice.calculation.DefaultBacktestCostSettings;
import world.willfrog.alphafrogmicro.portfolioservice.calculation.FrozenInput;
import world.willfrog.alphafrogmicro.portfolioservice.calculation.FrozenInputCanonicalizer;
import world.willfrog.alphafrogmicro.portfolioservice.constants.PortfolioConstants;
import world.willfrog.alphafrogmicro.portfolioservice.discipline.DisciplineRuleJson;
import world.willfrog.alphafrogmicro.portfolioservice.domain.*;
import world.willfrog.alphafrogmicro.portfolioservice.dto.*;
import world.willfrog.alphafrogmicro.portfolioservice.exception.BizException;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.*;
import world.willfrog.alphafrogmicro.portfolioservice.service.PortfolioSiloService;
import world.willfrog.alphafrogmicro.portfolioservice.service.StrategyService;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

@Service
public class StrategyServiceImpl implements StrategyService {

    private static final Set<String> STRATEGY_STATUS_SET = Set.of("active", "archived");
    private static final Set<String> SYMBOL_TYPES = Set.of("stock", "etf", "index", "fund");
    private static final BigDecimal PERCENT_TO_FRACTION = new BigDecimal("100");

    private final StrategyDefinitionMapper strategyDefinitionMapper;
    private final StrategyTargetMapper strategyTargetMapper;
    private final StrategyBacktestRunMapper strategyBacktestRunMapper;
    private final StrategyNavMapper strategyNavMapper;
    private final PortfolioMapper portfolioMapper;
    private final StrategyBacktestPublisher backtestPublisher;
    private final DefaultBacktestCostSettings costSettings;
    private final TransactionTemplate publishFailureTransaction;
    private final PortfolioSiloService siloService;

    @Autowired
    public StrategyServiceImpl(StrategyDefinitionMapper strategyDefinitionMapper,
                               StrategyTargetMapper strategyTargetMapper,
                               StrategyBacktestRunMapper strategyBacktestRunMapper,
                               StrategyNavMapper strategyNavMapper,
                               PortfolioMapper portfolioMapper,
                               StrategyBacktestPublisher backtestPublisher,
                               DefaultBacktestCostSettings costSettings,
                               PortfolioSiloService siloService,
                               PlatformTransactionManager transactionManager) {
        this(strategyDefinitionMapper, strategyTargetMapper, strategyBacktestRunMapper, strategyNavMapper,
                portfolioMapper, backtestPublisher, costSettings, requiresNew(transactionManager), siloService);
    }

    StrategyServiceImpl(StrategyDefinitionMapper strategyDefinitionMapper,
                        StrategyTargetMapper strategyTargetMapper,
                        StrategyBacktestRunMapper strategyBacktestRunMapper,
                        StrategyNavMapper strategyNavMapper,
                        PortfolioMapper portfolioMapper,
                        StrategyBacktestPublisher backtestPublisher,
                        DefaultBacktestCostSettings costSettings,
                        TransactionTemplate publishFailureTransaction,
                        PortfolioSiloService siloService) {
        this.strategyDefinitionMapper = strategyDefinitionMapper;
        this.strategyTargetMapper = strategyTargetMapper;
        this.strategyBacktestRunMapper = strategyBacktestRunMapper;
        this.strategyNavMapper = strategyNavMapper;
        this.portfolioMapper = portfolioMapper;
        this.backtestPublisher = backtestPublisher;
        this.costSettings = costSettings;
        this.publishFailureTransaction = publishFailureTransaction;
        this.siloService = siloService;
    }

    @Override
    @Transactional
    public StrategyResponse create(String userId, StrategyCreateRequest request) {
        if (portfolioMapper.countActiveName(userId, request.getName()) > 0) {
            throw new BizException(ResponseCode.DATA_EXIST, "同名组合已存在");
        }

        PortfolioPo portfolio = new PortfolioPo();
        portfolio.setUserId(userId);
        portfolio.setName(request.getName());
        portfolio.setVisibility(PortfolioConstants.DEFAULT_VISIBILITY);
        portfolio.setTagsJson("[]");
        portfolio.setPortfolioType("STRATEGY");
        portfolio.setBaseCurrency(defaultBaseCurrency(request.getBaseCurrency()));
        portfolio.setBenchmarkSymbol(request.getBenchmarkSymbol());
        portfolio.setStatus(PortfolioConstants.DEFAULT_STATUS);
        portfolio.setTimezone(PortfolioConstants.DEFAULT_TIMEZONE);
        portfolio.setExtJson("{}");
        portfolioMapper.insert(portfolio);
        // 策略类型的组合同样在同一事务里建两个分仓，旧策略组合由迁移补建。
        siloService.createSilos(portfolio.getId(), userId);

        StrategyDefinitionPo po = new StrategyDefinitionPo();
        po.setPortfolioId(portfolio.getId());
        po.setUserId(userId);
        po.setName(request.getName());
        po.setDescription(request.getDescription());
        po.setRuleJson(defaultJson(request.getRuleJson()));
        po.setRebalanceRule(request.getRebalanceRule());
        po.setCapitalBase(defaultCapitalBase(request.getCapitalBase()));
        po.setStartDate(request.getStartDate());
        po.setEndDate(request.getEndDate());
        po.setStatus(PortfolioConstants.DEFAULT_STATUS);
        po.setExtJson("{}");
        strategyDefinitionMapper.insert(po);

        OffsetDateTime now = OffsetDateTime.now();
        po.setCreatedAt(now);
        po.setUpdatedAt(now);
        return toResponse(po, portfolio);
    }

    @Override
    public PageResult<StrategyResponse> list(String userId, String status, String keyword, int page, int size) {
        int pageNum = Math.max(page, PortfolioConstants.DEFAULT_PAGE);
        int pageSize = Math.min(Math.max(size, 1), PortfolioConstants.MAX_PAGE_SIZE);
        String normalizedStatus = normalizeStatus(status);
        int offset = (pageNum - 1) * pageSize;

        List<StrategyDefinitionPo> list = strategyDefinitionMapper.list(userId, normalizedStatus, keyword, offset, pageSize);
        long total = strategyDefinitionMapper.count(userId, normalizedStatus, keyword);

        List<StrategyResponse> dtoList = new ArrayList<>();
        for (StrategyDefinitionPo po : list) {
            PortfolioPo portfolio = portfolioMapper.findByIdAndUser(po.getPortfolioId(), userId);
            dtoList.add(toResponse(po, portfolio));
        }

        return PageResult.<StrategyResponse>builder()
                .items(dtoList)
                .total(total)
                .page(pageNum)
                .size(pageSize)
                .build();
    }

    @Override
    public StrategyResponse getById(Long id, String userId) {
        StrategyDefinitionPo po = strategyDefinitionMapper.findByIdAndUser(id, userId);
        if (po == null) {
            throw new BizException(ResponseCode.DATA_NOT_FOUND, "策略不存在");
        }
        PortfolioPo portfolio = requireStrategyPortfolio(po.getPortfolioId(), userId);
        return toResponse(po, portfolio);
    }

    @Override
    @Transactional
    public StrategyResponse update(Long id, String userId, StrategyUpdateRequest request) {
        StrategyDefinitionPo po = strategyDefinitionMapper.findByIdAndUser(id, userId);
        if (po == null) {
            throw new BizException(ResponseCode.DATA_NOT_FOUND, "策略不存在");
        }
        PortfolioPo portfolio = requireStrategyPortfolio(po.getPortfolioId(), userId);

        if (StringUtils.isNotBlank(request.getName())
                && !StringUtils.equals(request.getName(), po.getName())
                && portfolioMapper.countActiveName(userId, request.getName()) > 0) {
            throw new BizException(ResponseCode.DATA_EXIST, "同名组合已存在");
        }

        if (StringUtils.isNotBlank(request.getName())) {
            po.setName(request.getName());
            portfolio.setName(request.getName());
        }
        if (request.getDescription() != null) {
            po.setDescription(request.getDescription());
        }
        if (request.getRuleJson() != null) {
            po.setRuleJson(defaultJson(request.getRuleJson()));
        }
        if (request.getRebalanceRule() != null) {
            po.setRebalanceRule(request.getRebalanceRule());
        }
        if (request.getCapitalBase() != null) {
            po.setCapitalBase(defaultCapitalBase(request.getCapitalBase()));
        }
        if (request.getStartDate() != null) {
            po.setStartDate(request.getStartDate());
        }
        if (request.getEndDate() != null) {
            po.setEndDate(request.getEndDate());
        }
        if (StringUtils.isNotBlank(request.getStatus())) {
            String normalizedStatus = normalizeStatus(request.getStatus());
            po.setStatus(normalizedStatus);
            portfolio.setStatus(normalizedStatus);
        }
        if (StringUtils.isNotBlank(request.getBaseCurrency())) {
            portfolio.setBaseCurrency(defaultBaseCurrency(request.getBaseCurrency()));
        }
        if (StringUtils.isNotBlank(request.getBenchmarkSymbol())) {
            portfolio.setBenchmarkSymbol(request.getBenchmarkSymbol());
        }

        strategyDefinitionMapper.update(po);
        portfolioMapper.update(portfolio);

        return toResponse(po, portfolio);
    }

    @Override
    @Transactional
    public void archive(Long id, String userId) {
        StrategyDefinitionPo po = strategyDefinitionMapper.findByIdAndUser(id, userId);
        if (po == null) {
            throw new BizException(ResponseCode.DATA_NOT_FOUND, "策略不存在");
        }
        strategyDefinitionMapper.archive(id, userId);
        PortfolioPo portfolio = portfolioMapper.findByIdAndUser(po.getPortfolioId(), userId);
        if (portfolio != null) {
            portfolio.setName(buildArchivedName(portfolio.getName(), portfolio.getId()));
            portfolio.setStatus("archived");
            portfolioMapper.update(portfolio);
        } else {
            portfolioMapper.archive(po.getPortfolioId(), userId);
        }
    }

    @Override
    @Transactional
    public List<StrategyTargetResponse> upsertTargets(Long strategyId, String userId, StrategyTargetUpsertRequest request) {
        StrategyDefinitionPo strategy = strategyDefinitionMapper.findByIdAndUser(strategyId, userId);
        if (strategy == null || !"active".equals(strategy.getStatus())) {
            throw new BizException(ResponseCode.DATA_NOT_FOUND, "策略不存在或已归档");
        }

        List<StrategyTargetPo> list = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        List<BigDecimal> percents = new ArrayList<>();
        for (StrategyTargetUpsertItem item : request.getItems()) {
            validateTarget(item);
            String symbol = item.getSymbol() == null ? "" : item.getSymbol().trim();
            if (!seen.add(symbol)) {
                throw new BizException(ResponseCode.PARAM_ERROR, DisciplineRuleJson.MESSAGE_FORMAT);
            }
            percents.add(item.getTargetWeight());
            StrategyTargetPo target = new StrategyTargetPo();
            target.setStrategyId(strategyId);
            target.setUserId(userId);
            target.setSymbol(symbol);
            target.setSymbolType(item.getSymbolType());
            target.setTargetWeight(item.getTargetWeight());
            target.setEffectiveDate(item.getEffectiveDate());
            target.setExtJson("{}");
            list.add(target);
        }
        DisciplineRuleJson.validateTargetPercents(percents);

        strategyTargetMapper.deleteByStrategyId(strategyId, userId);
        if (!list.isEmpty()) {
            strategyTargetMapper.insertBatch(list);
        }

        return listTargets(strategyId, userId);
    }

    @Override
    public List<StrategyTargetResponse> listTargets(Long strategyId, String userId) {
        List<StrategyTargetPo> list = strategyTargetMapper.listByStrategy(strategyId, userId);
        return list.stream().map(this::toTargetResponse).toList();
    }

    @Override
    @Transactional
    public StrategyBacktestRunResponse createBacktestRun(Long strategyId, String userId, StrategyBacktestRunCreateRequest request) {
        StrategyDefinitionPo strategy = strategyDefinitionMapper.findByIdAndUser(strategyId, userId);
        if (strategy == null || !"active".equals(strategy.getStatus())) {
            throw new BizException(ResponseCode.DATA_NOT_FOUND, "策略不存在或已归档");
        }

        LocalDate startDate = request.getStartDate();
        LocalDate endDate = request.getEndDate();
        if (startDate == null || endDate == null || endDate.isBefore(startDate)) {
            throw new BizException(ResponseCode.PARAM_ERROR, BacktestCreateRequestSupport.PARAM_FORMAT);
        }
        OffsetDateTime decisionTime = BacktestCreateRequestSupport.parseDecisionTime(request.getDecisionTime());

        PortfolioPo portfolio = portfolioMapper.findByIdAndUser(strategy.getPortfolioId(), userId);
        String timezone = BacktestCreateRequestSupport.resolveCreateTimezone(
                request.getTimezone(),
                portfolio == null ? null : portfolio.getTimezone());
        OffsetDateTime decisionAt = BacktestCreateRequestSupport.convertToTimezone(decisionTime, timezone);

        String paramsJson = request.getParamsJson();
        if (paramsJson != null && paramsJson.length() > 8000) {
            throw new BizException(ResponseCode.PARAM_ERROR, BacktestCreateRequestSupport.PARAM_FORMAT);
        }
        BacktestCreateRequestSupport.MergedCosts merged =
                BacktestCreateRequestSupport.mergeCosts(paramsJson, costSettings);

        BigDecimal capitalBase = strategy.getCapitalBase() == null ? BigDecimal.ZERO : strategy.getCapitalBase();
        if (capitalBase.compareTo(BigDecimal.ZERO) <= 0) {
            throw new BizException(ResponseCode.PARAM_ERROR, "请先在组合里设置资金");
        }

        List<StrategyTargetPo> targets = strategyTargetMapper.listByStrategy(strategyId, userId);
        rejectIfRequiresNewBacktest(strategy, targets);
        validateCreateTargets(targets);

        FrozenInput frozenInput = new FrozenInput(
                merged.costs(),
                "",
                "",
                decisionAt,
                capitalBase,
                "",
                merged.priceChoice(),
                new FrozenInput.FrozenRange(startDate.toString(), endDate.toString()),
                List.of(),
                "DISCIPLINE",
                toFrozenTargets(targets),
                timezone
        );
        String frozenJson = FrozenInputCanonicalizer.canonicalize(frozenInput);
        String inputVersion = FrozenInputCanonicalizer.sha256Hex(frozenJson);
        String liveCostsJson = FrozenInputCanonicalizer.canonicalizeLiveCosts(merged.costs(), merged.priceChoice());

        OffsetDateTime now = OffsetDateTime.now();
        StrategyBacktestRunPo run = new StrategyBacktestRunPo();
        run.setStrategyId(strategyId);
        run.setUserId(userId);
        run.setRunTime(now);
        run.setStartDate(startDate);
        run.setEndDate(endDate);
        run.setParamsJson(liveCostsJson);
        run.setStatus("pending");
        run.setQueuedAt(now);
        run.setExtJson("{}");
        run.setDecisionAt(decisionAt);
        run.setDecisionTimezone(timezone);
        run.setEngineVersion("");
        run.setDataSnapshotId("");
        run.setDataCutoffAt(null);
        run.setInputVersion(inputVersion);
        run.setResultHash("");
        run.setAttemptNo(0);
        run.setFrozenInputJson(frozenJson);
        strategyBacktestRunMapper.insert(run);

        StrategyBacktestRunResponse response = toRunResponse(run);
        publishAfterCommit(run, strategyId, userId, response);
        return response;
    }

    @Override
    public PageResult<StrategyBacktestRunResponse> listBacktestRuns(Long strategyId,
                                                                    String userId,
                                                                    String status,
                                                                    int page,
                                                                    int size) {
        StrategyDefinitionPo strategy = strategyDefinitionMapper.findByIdAndUser(strategyId, userId);
        if (strategy == null) {
            throw new BizException(ResponseCode.DATA_NOT_FOUND, "策略不存在");
        }

        int pageNum = Math.max(page, PortfolioConstants.DEFAULT_PAGE);
        int pageSize = Math.min(Math.max(size, 1), PortfolioConstants.MAX_PAGE_SIZE);
        int offset = (pageNum - 1) * pageSize;

        List<StrategyBacktestRunPo> list = strategyBacktestRunMapper.listByStrategy(strategyId, userId, status, offset, pageSize);
        long total = strategyBacktestRunMapper.countByStrategy(strategyId, userId, status);

        List<StrategyBacktestRunResponse> dtoList = list.stream().map(this::toRunResponse).toList();
        return PageResult.<StrategyBacktestRunResponse>builder()
                .items(dtoList)
                .total(total)
                .page(pageNum)
                .size(pageSize)
                .build();
    }

    @Override
    public PageResult<StrategyNavResponse> listNav(Long strategyId,
                                                   Long runId,
                                                   String userId,
                                                   LocalDate from,
                                                   LocalDate to,
                                                   int page,
                                                   int size) {
        StrategyBacktestRunPo run = strategyBacktestRunMapper.findByIdAndUser(runId, userId);
        if (run == null || !run.getStrategyId().equals(strategyId)) {
            throw new BizException(ResponseCode.DATA_NOT_FOUND, "回测记录不存在");
        }

        int pageNum = Math.max(page, PortfolioConstants.DEFAULT_PAGE);
        int pageSize = Math.min(Math.max(size, 1), PortfolioConstants.MAX_PAGE_SIZE);
        int offset = (pageNum - 1) * pageSize;

        List<StrategyNavPo> list = strategyNavMapper.listByRun(runId, userId, from, to, offset, pageSize);
        long total = strategyNavMapper.countByRun(runId, userId, from, to);

        List<StrategyNavResponse> dtoList = list.stream().map(this::toNavResponse).toList();
        return PageResult.<StrategyNavResponse>builder()
                .items(dtoList)
                .total(total)
                .page(pageNum)
                .size(pageSize)
                .build();
    }

    private String normalizeStatus(String status) {
        if (StringUtils.isBlank(status)) {
            return null;
        }
        if (!STRATEGY_STATUS_SET.contains(status)) {
            throw new BizException(ResponseCode.PARAM_ERROR, "status 仅支持 active/archived");
        }
        return status;
    }

    private String defaultBaseCurrency(String baseCurrency) {
        String value = StringUtils.defaultIfBlank(baseCurrency, PortfolioConstants.DEFAULT_BASE_CURRENCY);
        return value.toUpperCase();
    }

    private BigDecimal defaultCapitalBase(BigDecimal capitalBase) {
        BigDecimal value = capitalBase == null ? BigDecimal.ZERO : capitalBase;
        if (value.compareTo(BigDecimal.ZERO) < 0) {
            throw new BizException(ResponseCode.PARAM_ERROR, "capitalBase 不能为负数");
        }
        if (value.scale() > 2) {
            throw new BizException(ResponseCode.PARAM_ERROR, "capitalBase 最多两位小数");
        }
        return value;
    }

    private String defaultJson(String json) {
        return StringUtils.defaultIfBlank(json, "{}");
    }

    private void validateTarget(StrategyTargetUpsertItem item) {
        if (item.getSymbolType() == null || !SYMBOL_TYPES.contains(item.getSymbolType())) {
            throw new BizException(ResponseCode.PARAM_ERROR, "symbolType 仅支持 stock/etf/index/fund");
        }
        if (item.getTargetWeight().scale() > 6) {
            throw new BizException(ResponseCode.PARAM_ERROR, "targetWeight 最多六位小数");
        }
        if (item.getTargetWeight().compareTo(BigDecimal.ZERO) < 0) {
            throw new BizException(ResponseCode.PARAM_ERROR, "targetWeight 不能为负数");
        }
    }

    private String buildArchivedName(String name, Long id) {
        String base = StringUtils.defaultString(name, "portfolio");
        String suffix = " [archived-" + (id == null ? "unknown" : id) + "]";
        int maxLen = 255;
        if (suffix.length() >= maxLen) {
            return suffix.substring(0, maxLen);
        }
        int available = maxLen - suffix.length();
        if (base.length() > available) {
            base = base.substring(0, available);
        }
        return base + suffix;
    }

    private PortfolioPo requireStrategyPortfolio(Long portfolioId, String userId) {
        PortfolioPo portfolio = portfolioMapper.findByIdAndUser(portfolioId, userId);
        if (portfolio == null || !"active".equals(portfolio.getStatus())) {
            throw new BizException(ResponseCode.DATA_NOT_FOUND, "组合不存在或已归档");
        }
        if (!"STRATEGY".equals(portfolio.getPortfolioType())) {
            throw new BizException(ResponseCode.PARAM_ERROR, "该组合不是策略类型");
        }
        return portfolio;
    }

    private StrategyResponse toResponse(StrategyDefinitionPo po, PortfolioPo portfolio) {
        return StrategyResponse.builder()
                .id(po.getId())
                .portfolioId(po.getPortfolioId())
                .userId(po.getUserId())
                .name(po.getName())
                .description(po.getDescription())
                .ruleJson(po.getRuleJson())
                .rebalanceRule(po.getRebalanceRule())
                .capitalBase(po.getCapitalBase())
                .startDate(po.getStartDate())
                .endDate(po.getEndDate())
                .status(po.getStatus())
                .baseCurrency(portfolio != null ? portfolio.getBaseCurrency() : null)
                .benchmarkSymbol(portfolio != null ? portfolio.getBenchmarkSymbol() : null)
                .createdAt(po.getCreatedAt())
                .updatedAt(po.getUpdatedAt())
                .build();
    }

    private StrategyTargetResponse toTargetResponse(StrategyTargetPo po) {
        return StrategyTargetResponse.builder()
                .id(po.getId())
                .strategyId(po.getStrategyId())
                .symbol(po.getSymbol())
                .symbolType(po.getSymbolType())
                .targetWeight(po.getTargetWeight())
                .effectiveDate(po.getEffectiveDate())
                .updatedAt(po.getUpdatedAt())
                .build();
    }

    private StrategyBacktestRunResponse toRunResponse(StrategyBacktestRunPo po) {
        return StrategyBacktestRunResponse.builder()
                .id(po.getId())
                .strategyId(po.getStrategyId())
                .runTime(po.getRunTime())
                .startDate(po.getStartDate())
                .endDate(po.getEndDate())
                .status(po.getStatus())
                .decisionAt(po.getDecisionAt())
                .decisionTimezone(po.getDecisionTimezone())
                .engineVersion(po.getEngineVersion())
                .dataSnapshotId(po.getDataSnapshotId())
                .dataCutoffAt(po.getDataCutoffAt())
                .inputVersion(po.getInputVersion())
                .attemptNo(po.getAttemptNo())
                .resultHash(po.getResultHash())
                .build();
    }

    private void validateCreateTargets(List<StrategyTargetPo> targets) {
        if (targets == null || targets.isEmpty()) {
            throw new BizException(ResponseCode.BUSINESS_ERROR, "目标比例未配置");
        }
        for (StrategyTargetPo target : targets) {
            String symbol = target.getSymbol();
            if (symbol != null && symbol.endsWith(".BJ")) {
                throw new BizException(ResponseCode.BUSINESS_ERROR, "北交所标的不纳入本版交易");
            }
        }
        for (StrategyTargetPo target : targets) {
            if ("index".equals(target.getSymbolType())) {
                throw new BizException(ResponseCode.BUSINESS_ERROR, "指数只作指标输入，不能下单");
            }
        }
        Set<String> seen = new HashSet<>();
        Map<String, List<BigDecimal>> percentsByGroup = new LinkedHashMap<>();
        for (StrategyTargetPo target : targets) {
            String key = String.valueOf(target.getSymbol()) + '\0' + target.getSymbolType();
            if (!seen.add(key)) {
                throw new BizException(ResponseCode.PARAM_ERROR, "目标或规则名次重复");
            }
            String group = StringUtils.defaultIfBlank(target.getTargetGroup(), "DEFAULT");
            percentsByGroup.computeIfAbsent(group, ignored -> new ArrayList<>())
                    .add(target.getTargetWeight() == null ? BigDecimal.ZERO : target.getTargetWeight());
        }
        for (List<BigDecimal> percents : percentsByGroup.values()) {
            DisciplineRuleJson.validateTargetPercents(percents);
        }
    }

    private void rejectIfRequiresNewBacktest(StrategyDefinitionPo strategy, List<StrategyTargetPo> targets) {
        if (strategy.getRank() != null || DisciplineRuleJson.isStructured(strategy.getRuleJson())) {
            throw new BizException(ResponseCode.PARAM_ERROR, DisciplineRuleJson.MESSAGE_REQUIRE_NEW_BACKTEST);
        }
        if (targets == null) {
            return;
        }
        for (StrategyTargetPo target : targets) {
            String group = target.getTargetGroup();
            if ("ON_TRUE".equals(group) || "ON_FALSE".equals(group)) {
                throw new BizException(ResponseCode.PARAM_ERROR, DisciplineRuleJson.MESSAGE_REQUIRE_NEW_BACKTEST);
            }
        }
    }

    private static List<FrozenInput.FrozenTarget> toFrozenTargets(List<StrategyTargetPo> targets) {
        List<FrozenInput.FrozenTarget> frozen = new ArrayList<>(targets.size());
        for (StrategyTargetPo target : targets) {
            BigDecimal percent = target.getTargetWeight() == null ? BigDecimal.ZERO : target.getTargetWeight();
            frozen.add(new FrozenInput.FrozenTarget(
                    target.getSymbol(),
                    target.getSymbolType(),
                    percent.divide(PERCENT_TO_FRACTION, 8, RoundingMode.HALF_UP)
            ));
        }
        return frozen;
    }

    private void publishAfterCommit(
            StrategyBacktestRunPo run,
            Long strategyId,
            String userId,
            StrategyBacktestRunResponse response) {
        Runnable publish = () -> {
            try {
                backtestPublisher.publish(new StrategyBacktestRunEvent(run.getId(), strategyId, userId));
            } catch (Exception e) {
                String message = StringUtils.abbreviate(e.getMessage(), 500);
                publishFailureTransaction.execute(status -> {
                    strategyBacktestRunMapper.markFinished(
                            run.getId(), userId, "failed", OffsetDateTime.now(), message);
                    return null;
                });
                run.setStatus("failed");
                response.setStatus("failed");
            }
        };
        if (TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                @Override
                public void afterCommit() {
                    publish.run();
                }
            });
        } else {
            publish.run();
        }
    }

    private static TransactionTemplate requiresNew(PlatformTransactionManager transactionManager) {
        TransactionTemplate template = new TransactionTemplate(transactionManager);
        template.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        return template;
    }

    private StrategyNavResponse toNavResponse(StrategyNavPo po) {
        return StrategyNavResponse.builder()
                .id(po.getId())
                .runId(po.getRunId())
                .tradeDate(po.getTradeDate())
                .nav(po.getNav())
                .returnPct(po.getReturnPct())
                .benchmarkNav(po.getBenchmarkNav())
                .drawdown(po.getDrawdown())
                .build();
    }
}
