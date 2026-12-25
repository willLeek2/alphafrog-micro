package world.willfrog.alphafrogmicro.portfolioservice.service.impl;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import world.willfrog.alphafrogmicro.common.dto.ResponseCode;
import world.willfrog.alphafrogmicro.portfolioservice.constants.PortfolioConstants;
import world.willfrog.alphafrogmicro.portfolioservice.discipline.CandidateIndicatorCatalog;
import world.willfrog.alphafrogmicro.portfolioservice.discipline.DisciplineCash;
import world.willfrog.alphafrogmicro.portfolioservice.discipline.DisciplineCalendarDue;
import world.willfrog.alphafrogmicro.portfolioservice.discipline.DisciplineCheckReasons;
import world.willfrog.alphafrogmicro.portfolioservice.discipline.DisciplineCheckResult;
import world.willfrog.alphafrogmicro.portfolioservice.discipline.DisciplineCheckService;
import world.willfrog.alphafrogmicro.portfolioservice.discipline.DisciplineConditionEval;
import world.willfrog.alphafrogmicro.portfolioservice.discipline.DisciplineExecutionResult;
import world.willfrog.alphafrogmicro.portfolioservice.discipline.DisciplineLedgerService;
import world.willfrog.alphafrogmicro.portfolioservice.discipline.DisciplineOrderCommand;
import world.willfrog.alphafrogmicro.portfolioservice.discipline.DisciplineOrderPlanner;
import world.willfrog.alphafrogmicro.portfolioservice.discipline.DisciplineRuleJson;
import world.willfrog.alphafrogmicro.portfolioservice.domain.PortfolioSiloPo;
import world.willfrog.alphafrogmicro.portfolioservice.domain.StrategyDefinitionPo;
import world.willfrog.alphafrogmicro.portfolioservice.domain.StrategyRuleVersionPo;
import world.willfrog.alphafrogmicro.portfolioservice.domain.StrategyTargetPo;
import world.willfrog.alphafrogmicro.portfolioservice.domain.StrategyTriggerEventPo;
import world.willfrog.alphafrogmicro.portfolioservice.dto.MetricsResponse;
import world.willfrog.alphafrogmicro.portfolioservice.dto.PageResult;
import world.willfrog.alphafrogmicro.portfolioservice.dto.SiloSnapshot;
import world.willfrog.alphafrogmicro.portfolioservice.dto.ValuationResponse;
import world.willfrog.alphafrogmicro.portfolioservice.exception.BizException;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.StrategyDefinitionMapper;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.StrategyRuleVersionMapper;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.StrategyTargetMapper;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.StrategyTriggerEventMapper;
import world.willfrog.alphafrogmicro.portfolioservice.market.MarketQuotePort;
import world.willfrog.alphafrogmicro.portfolioservice.service.PortfolioMetricsService;
import world.willfrog.alphafrogmicro.portfolioservice.service.PortfolioSiloService;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 纪律分仓「检查一次」。买卖执行和触发事件写在同一数据库事务里；账本 {@code executeOrders} 加入本事务。
 */
@Service
public class DisciplineCheckServiceImpl implements DisciplineCheckService {
    private static final LocalTime CN_CLOSE = LocalTime.of(15, 0);
    private static final int PRICE_SCALE = 6;
    private static final int RATIO_SCALE = 8;

    private final PortfolioSiloService siloService;
    private final StrategyDefinitionMapper strategyDefinitionMapper;
    private final StrategyTargetMapper strategyTargetMapper;
    private final StrategyRuleVersionMapper strategyRuleVersionMapper;
    private final StrategyTriggerEventMapper triggerEventMapper;
    private final DisciplineLedgerService ledgerService;
    private final PortfolioMetricsService metricsService;
    private final MarketQuotePort quotePort;
    private final CandidateIndicatorCatalog catalog;
    private final Clock clock;
    private final ObjectMapper objectMapper;

    @Autowired
    public DisciplineCheckServiceImpl(PortfolioSiloService siloService,
                                      StrategyDefinitionMapper strategyDefinitionMapper,
                                      StrategyTargetMapper strategyTargetMapper,
                                      StrategyRuleVersionMapper strategyRuleVersionMapper,
                                      StrategyTriggerEventMapper triggerEventMapper,
                                      DisciplineLedgerService ledgerService,
                                      PortfolioMetricsService metricsService,
                                      MarketQuotePort quotePort,
                                      CandidateIndicatorCatalog catalog,
                                      Clock clock) {
        this(siloService, strategyDefinitionMapper, strategyTargetMapper, strategyRuleVersionMapper,
                triggerEventMapper, ledgerService, metricsService, quotePort, catalog,
                clock, new ObjectMapper());
    }

    DisciplineCheckServiceImpl(PortfolioSiloService siloService,
                               StrategyDefinitionMapper strategyDefinitionMapper,
                               StrategyTargetMapper strategyTargetMapper,
                               StrategyRuleVersionMapper strategyRuleVersionMapper,
                               StrategyTriggerEventMapper triggerEventMapper,
                               DisciplineLedgerService ledgerService,
                               PortfolioMetricsService metricsService,
                               MarketQuotePort quotePort,
                               CandidateIndicatorCatalog catalog,
                               Clock clock,
                               ObjectMapper objectMapper) {
        this.siloService = siloService;
        this.strategyDefinitionMapper = strategyDefinitionMapper;
        this.strategyTargetMapper = strategyTargetMapper;
        this.strategyRuleVersionMapper = strategyRuleVersionMapper;
        this.triggerEventMapper = triggerEventMapper;
        this.ledgerService = ledgerService;
        this.metricsService = metricsService;
        this.quotePort = quotePort;
        this.catalog = catalog;
        this.clock = clock;
        this.objectMapper = objectMapper;
    }

    @Override
    @Transactional
    public DisciplineCheckResult checkOnce(Long portfolioId, String userId) {
        if (portfolioId == null) {
            throw new BizException(ResponseCode.PARAM_ERROR, "请填写组合编号");
        }
        PortfolioSiloPo silo = siloService.requireSiloForUser(
                portfolioId, userId, PortfolioConstants.SILO_DISCIPLINE);
        SiloSnapshot snapshot = siloService.getSilo(
                portfolioId, userId, PortfolioConstants.SILO_DISCIPLINE);
        String checkBatchId = UUID.randomUUID().toString();
        OffsetDateTime checkedAt = OffsetDateTime.now(clock);
        LocalDate checkDate = checkedAt.toLocalDate();
        List<StrategyDefinitionPo> rules = strategyDefinitionMapper.listEnabledBySiloId(silo.getId());
        if (rules == null || rules.isEmpty()) {
            return new DisciplineCheckResult(checkBatchId, List.of(), snapshot);
        }
        boolean navMissing = Boolean.TRUE.equals(snapshot.getMultiCurrencyMixed()) && snapshot.getNetValue() == null;
        DisciplineCalendarDue calendarDue = new DisciplineCalendarDue(this::calendarDay);
        List<StrategyTriggerEventPo> events = new ArrayList<>();
        SiloSnapshot current = snapshot;
        for (StrategyDefinitionPo rule : rules) {
            RuleOutcome outcome = navMissing
                    ? skipUnstructuredOr(rule, DisciplineCheckReasons.MULTI_CURRENCY_NAV_MISSING)
                    : evaluateRule(portfolioId, userId, rule, current, checkDate, calendarDue);
            if (outcome.orders != null && !outcome.orders.isEmpty()) {
                DisciplineExecutionResult executed = ledgerService.executeOrders(new DisciplineOrderCommand(
                        portfolioId, userId, PortfolioConstants.SILO_DISCIPLINE,
                        checkBatchId + ":" + rule.getId(),
                        outcome.triggerEventId,
                        String.valueOf(rule.getId()),
                        outcome.ruleVersion,
                        outcome.orders));
                outcome = outcome.withLedger(executed);
                if (executed.after() != null) {
                    current = executed.after();
                }
            }
            StrategyTriggerEventPo event = toEvent(
                    checkBatchId, portfolioId, silo.getId(), userId, checkedAt, rule, outcome);
            triggerEventMapper.insert(event);
            events.add(event);
        }
        return new DisciplineCheckResult(checkBatchId, List.copyOf(events), current);
    }

    @Override
    public PageResult<StrategyTriggerEventPo> listTriggerEvents(Long portfolioId, String userId, int page, int size) {
        if (portfolioId == null) {
            throw new BizException(ResponseCode.PARAM_ERROR, "请填写组合编号");
        }
        siloService.requireSiloForUser(portfolioId, userId, PortfolioConstants.SILO_DISCIPLINE);
        int pageNum = Math.max(page, PortfolioConstants.DEFAULT_PAGE);
        int pageSize = Math.min(Math.max(size, 1), PortfolioConstants.MAX_PAGE_SIZE);
        int offset = (pageNum - 1) * pageSize;
        List<StrategyTriggerEventPo> items = triggerEventMapper.listByPortfolio(portfolioId, userId, offset, pageSize);
        long total = triggerEventMapper.countByPortfolio(portfolioId, userId);
        return PageResult.<StrategyTriggerEventPo>builder()
                .items(items == null ? List.of() : items)
                .total(total)
                .page(pageNum)
                .size(pageSize)
                .build();
    }

    private RuleOutcome skipUnstructuredOr(StrategyDefinitionPo rule, String reasonCode) {
        if (!hasStructuredLook(rule)) {
            return RuleOutcome.skip(DisciplineCheckReasons.UNSTRUCTURED_RULE, null);
        }
        try {
            DisciplineRuleJson parsed = DisciplineRuleJson.parse(rule.getRuleJson());
            return RuleOutcome.skip(reasonCode, parsed.triggerMode().name());
        } catch (BizException ex) {
            return parseFailure(ex);
        }
    }

    private RuleOutcome evaluateRule(Long portfolioId, String userId, StrategyDefinitionPo rule,
                                     SiloSnapshot snapshot, LocalDate checkDate,
                                     DisciplineCalendarDue calendarDue) {
        if (!hasStructuredLook(rule)) {
            return RuleOutcome.skip(DisciplineCheckReasons.UNSTRUCTURED_RULE, null);
        }
        DisciplineRuleJson parsed;
        try {
            parsed = DisciplineRuleJson.parse(rule.getRuleJson());
        } catch (BizException ex) {
            return parseFailure(ex);
        }
        String triggerMode = parsed.triggerMode().name();
        List<StrategyTargetPo> allTargets = strategyTargetMapper.listByStrategy(rule.getId(), userId);
        if (parsed.triggerMode() == DisciplineRuleJson.TriggerMode.FIXED_CALENDAR) {
            DisciplineCalendarDue.Result due = calendarDue.evaluate(checkDate, parsed.calendar());
            if (due.due() == DisciplineCalendarDue.Due.UNKNOWN) {
                return RuleOutcome.skip(due.reasonCode(), triggerMode);
            }
            if (due.due() != DisciplineCalendarDue.Due.DUE) {
                return RuleOutcome.skip(DisciplineCheckReasons.CALENDAR_NOT_DUE, triggerMode);
            }
        }
        String group;
        if (parsed.conditions() == null || parsed.conditions().isEmpty()) {
            group = DisciplineCheckReasons.GROUP_DEFAULT;
        } else {
            Map<String, String> metrics = loadMetrics(portfolioId, userId, checkDate, parsed);
            DisciplineConditionEval.Result condition = DisciplineConditionEval.evaluate(parsed, metrics);
            if (condition == DisciplineConditionEval.Result.UNAVAILABLE) {
                return RuleOutcome.skip(DisciplineCheckReasons.INDICATOR_UNAVAILABLE, triggerMode);
            }
            group = condition == DisciplineConditionEval.Result.TRUE
                    ? DisciplineCheckReasons.GROUP_ON_TRUE
                    : DisciplineCheckReasons.GROUP_ON_FALSE;
        }
        List<DisciplineOrderPlanner.Target> targets = targetsOf(allTargets, group);
        if (targets.isEmpty()) {
            return RuleOutcome.skip(DisciplineCheckReasons.TARGET_GROUP_MISSING, triggerMode).withGroup(group);
        }
        if (parsed.triggerMode() == DisciplineRuleJson.TriggerMode.DEVIATION_THRESHOLD) {
            Drift drift = measureDrift(snapshot, targets, parsed);
            if (drift == Drift.UNAVAILABLE) {
                return RuleOutcome.skip(DisciplineCheckReasons.DRIFT_WITHIN_BAND, triggerMode)
                        .withGroup(group)
                        .withText("净值为零，无法计算占比");
            }
            if (drift == Drift.WITHIN) {
                return RuleOutcome.skip(DisciplineCheckReasons.DRIFT_WITHIN_BAND, triggerMode).withGroup(group);
            }
        }
        return planOrders(rule, parsed, snapshot, checkDate, triggerMode, group, targets);
    }

    private RuleOutcome planOrders(StrategyDefinitionPo rule, DisciplineRuleJson parsed, SiloSnapshot snapshot,
                                   LocalDate checkDate, String triggerMode, String group,
                                   List<DisciplineOrderPlanner.Target> targets) {
        Map<String, DisciplineOrderPlanner.Position> holdings = holdingsOf(snapshot);
        Map<String, BigDecimal> prices = new LinkedHashMap<>();
        Map<String, String> tradeDates = new LinkedHashMap<>();
        List<DisciplineOrderPlanner.Skip> priceSkips = new ArrayList<>();
        String priceStatus = null;
        for (String symbol : symbolsOf(targets, holdings)) {
            if (DisciplineCash.isCashSymbol(symbol)) {
                continue;
            }
            String type = typeOf(symbol, targets, holdings);
            ValuationResponse.ValuationPosition holding = holdingOf(snapshot, symbol);
            ResolvedPrice resolved = resolvePrice(symbol, type, parsed.executionPrice(), checkDate, holding);
            if (resolved == null) {
                priceSkips.add(new DisciplineOrderPlanner.Skip(symbol, skipForMissingPrice(type)));
                continue;
            }
            prices.put(symbol, resolved.price());
            if (resolved.tradeDate() != null) {
                tradeDates.put(symbol, resolved.tradeDate());
            }
            if ("COST_FALLBACK".equals(resolved.priceStatus())) {
                priceStatus = "COST_FALLBACK";
            }
        }
        DisciplineOrderPlanner.Plan plan = DisciplineOrderPlanner.plan(
                snapshot.getNetValue(), snapshot.getCashBalance(), holdings, targets,
                prices, parsed.minTradeAmount());
        List<DisciplineOrderPlanner.Skip> skips = new ArrayList<>(priceSkips);
        skips.addAll(plan.skips());
        List<DisciplineOrderCommand.Order> orders = datedOrders(plan.orders(), tradeDates);
        if (orders.isEmpty()) {
            String reason = firstSkipCode(skips, DisciplineCheckReasons.MIN_TRADE_FILTERED);
            return RuleOutcome.skip(reason, triggerMode)
                    .withGroup(group)
                    .withPriceStatus(priceStatus)
                    .withSummary(orders, skips, List.of())
                    .withWeights(targets);
        }
        return RuleOutcome.ready(
                triggerMode, group, ledgerRuleVersion(rule),
                UUID.randomUUID().toString(), orders, skips, targets, priceStatus);
    }

    private Map<String, String> loadMetrics(Long portfolioId, String userId, LocalDate checkDate,
                                            DisciplineRuleJson parsed) {
        Map<String, String> values = new LinkedHashMap<>();
        LocalDate to = tradingDayOnOrBefore(checkDate);
        for (DisciplineRuleJson.Condition condition : parsed.conditions()) {
            if (condition == null || condition.indicator() == null) {
                continue;
            }
            Integer window = condition.window();
            if (window == null) {
                window = catalogWindow(condition.indicator());
            }
            LocalDate from = to;
            if (window != null && window > 0) {
                LocalDate start = quotePort.tradingWindowStart("stock", to, window);
                from = start == null || start.isAfter(to) ? to.minusDays(window) : start;
            }
            MetricsResponse response = metricsService.metrics(
                    portfolioId, userId, from.toString(), to.toString(), PortfolioConstants.SILO_DISCIPLINE);
            putMetric(values, condition.indicator(), response);
        }
        return values;
    }

    private Integer catalogWindow(String indicator) {
        for (CandidateIndicatorCatalog.Indicator item : catalog.list()) {
            if (item.field().equals(indicator)) {
                return item.defaultWindow();
            }
        }
        return null;
    }

    private static void putMetric(Map<String, String> values, String indicator, MetricsResponse response) {
        if (response == null) {
            return;
        }
        String raw = switch (indicator) {
            case CandidateIndicatorCatalog.RETURN_PCT -> response.getReturnPct();
            case CandidateIndicatorCatalog.VOLATILITY -> response.getVolatility();
            case CandidateIndicatorCatalog.MAX_DRAWDOWN -> response.getMaxDrawdown();
            case CandidateIndicatorCatalog.CASH_RATIO -> response.getCashRatio();
            case CandidateIndicatorCatalog.POSITION_RATIO -> response.getPositionRatio();
            case CandidateIndicatorCatalog.DAYS_SINCE_LAST_REBALANCE -> response.getDaysSinceLastRebalance();
            default -> null;
        };
        if (raw != null) {
            values.put(indicator, raw);
        }
    }

    private Drift measureDrift(SiloSnapshot snapshot, List<DisciplineOrderPlanner.Target> targets,
                               DisciplineRuleJson parsed) {
        BigDecimal nav = snapshot.getNetValue();
        if (nav == null || nav.signum() == 0) {
            return Drift.UNAVAILABLE;
        }
        Map<String, BigDecimal> market = new LinkedHashMap<>();
        if (snapshot.getPositions() != null) {
            for (ValuationResponse.ValuationPosition position : snapshot.getPositions()) {
                if (position == null || position.getSymbol() == null) {
                    continue;
                }
                market.put(position.getSymbol(), zeroIfNull(position.getMarketValue()));
            }
        }
        boolean anyOver = false;
        for (DisciplineOrderPlanner.Target target : targets) {
            BigDecimal heldValue = DisciplineCash.isCashSymbol(target.symbol())
                    ? zeroIfNull(snapshot.getCashBalance())
                    : zeroIfNull(market.get(target.symbol()));
            BigDecimal actual = heldValue
                    .multiply(new BigDecimal("100"))
                    .divide(nav, RATIO_SCALE, RoundingMode.HALF_UP);
            BigDecimal wanted = zeroIfNull(target.percent());
            if (parsed.deviationType() == DisciplineRuleJson.DeviationType.RELATIVE_PERCENT) {
                if (wanted.signum() == 0) {
                    continue;
                }
                BigDecimal relative = actual.divide(wanted, RATIO_SCALE, RoundingMode.HALF_UP)
                        .subtract(BigDecimal.ONE).abs()
                        .multiply(new BigDecimal("100"));
                if (relative.compareTo(parsed.deviationThreshold()) > 0) {
                    anyOver = true;
                }
            } else if (actual.subtract(wanted).abs().compareTo(parsed.deviationThreshold()) > 0) {
                anyOver = true;
            }
        }
        return anyOver ? Drift.OVER : Drift.WITHIN;
    }

    private ResolvedPrice resolvePrice(String symbol, String type, DisciplineRuleJson.ExecutionPrice choice,
                                       LocalDate checkDate, ValuationResponse.ValuationPosition holding) {
        if ("fund".equals(type == null ? "" : type.trim())) {
            LocalDate navDate = fundNavDate(checkDate);
            MarketQuotePort.DayQuoteView quote = quoteOrNull(symbol, type, navDate);
            if (quote != null && quote.hasValidQuote() && quote.unitNav() != null && quote.unitNav().signum() > 0) {
                return new ResolvedPrice(quote.unitNav(), navDate.toString(), null);
            }
            return null;
        }
        MarketQuotePort.DayQuoteView quote = quoteOrNull(symbol, type, checkDate);
        BigDecimal picked = pickExecutionPrice(quote, choice);
        if (picked != null && picked.signum() > 0) {
            return new ResolvedPrice(picked, checkDate.toString(), null);
        }
        if (holding != null) {
            BigDecimal fallback = firstPositive(holding.getLastPrice(), holding.getAvgCost());
            if (fallback != null) {
                String status = holding.getPriceStatus() == null ? "COST_FALLBACK" : holding.getPriceStatus();
                if (!"COST_FALLBACK".equals(status) && holding.getLastPrice() == null) {
                    status = "COST_FALLBACK";
                }
                String date = holding.getPriceDate() == null ? checkDate.toString() : holding.getPriceDate();
                return new ResolvedPrice(fallback, date, status);
            }
        }
        return null;
    }

    private MarketQuotePort.DayQuoteView quoteOrNull(String symbol, String type, LocalDate date) {
        try {
            return quotePort.dayQuote(symbol, type, date);
        } catch (BizException ex) {
            return null;
        }
    }

    private static BigDecimal pickExecutionPrice(MarketQuotePort.DayQuoteView quote,
                                                 DisciplineRuleJson.ExecutionPrice choice) {
        if (quote == null || !quote.hasValidQuote()) {
            return null;
        }
        DisciplineRuleJson.ExecutionPrice wanted = choice == null
                ? DisciplineRuleJson.ExecutionPrice.HIGH_LOW_MID : choice;
        return switch (wanted) {
            case OPEN -> quote.open();
            case CLOSE -> quote.close();
            case HIGH -> quote.high();
            case LOW -> quote.low();
            case HIGH_LOW_MID -> mid(quote.high(), quote.low(), quote.close());
        };
    }

    private static BigDecimal mid(BigDecimal high, BigDecimal low, BigDecimal close) {
        if (high != null && low != null) {
            return high.add(low).divide(new BigDecimal("2"), PRICE_SCALE, RoundingMode.HALF_UP);
        }
        return close;
    }

    private LocalDate fundNavDate(LocalDate checkDate) {
        OffsetDateTime now = OffsetDateTime.now(clock);
        if (!now.toLocalTime().isAfter(CN_CLOSE)) {
            return checkDate;
        }
        for (int i = 1; i <= 15; i++) {
            LocalDate candidate = checkDate.plusDays(i);
            if (calendarDay(candidate) == DisciplineCalendarDue.DayStatus.TRADING) {
                return candidate;
            }
        }
        return checkDate.plusDays(1);
    }

    private DisciplineCalendarDue.DayStatus calendarDay(LocalDate date) {
        MarketQuotePort.TradingDayStatus status = quotePort.tradingDayStatus("stock", date);
        if (status == null) {
            return DisciplineCalendarDue.DayStatus.QUERY_FAILED;
        }
        return switch (status) {
            case TRADING -> DisciplineCalendarDue.DayStatus.TRADING;
            case NOT_TRADING -> DisciplineCalendarDue.DayStatus.NOT_TRADING;
            case RECORD_MISSING -> DisciplineCalendarDue.DayStatus.RECORD_MISSING;
            case QUERY_FAILED -> DisciplineCalendarDue.DayStatus.QUERY_FAILED;
            case NEAREST_MISSING -> DisciplineCalendarDue.DayStatus.NEAREST_MISSING;
        };
    }

    private LocalDate tradingDayOnOrBefore(LocalDate date) {
        LocalDate nearest = quotePort.nearestTradingDayOnOrBefore("stock", date);
        return nearest == null ? date : nearest;
    }

    private StrategyTriggerEventPo toEvent(String checkBatchId, Long portfolioId, Long siloId, String userId,
                                           OffsetDateTime checkedAt, StrategyDefinitionPo rule, RuleOutcome outcome) {
        StrategyTriggerEventPo event = new StrategyTriggerEventPo();
        event.setCheckBatchId(checkBatchId);
        event.setPortfolioId(portfolioId);
        event.setSiloId(siloId);
        event.setStrategyId(rule.getId());
        event.setRuleVersionId(rule.getCurrentVersionId());
        event.setRank(rule.getRank());
        event.setCheckedAt(checkedAt);
        event.setTriggerMode(outcome.triggerMode);
        event.setFired(outcome.fired);
        event.setTargetGroupUsed(outcome.group);
        event.setReasonCode(outcome.reasonCode);
        event.setReasonText(outcome.reasonText != null
                ? outcome.reasonText : DisciplineCheckReasons.text(outcome.reasonCode));
        event.setPriceStatus(outcome.priceStatus);
        event.setTargetWeightsJson(writeJson(outcome.weights == null ? Map.of() : outcome.weights));
        event.setOrderSummaryJson(writeJson(outcome.summary == null ? List.of() : outcome.summary));
        event.setRuleSnapshotJson(ruleSnapshot(rule));
        event.setUserId(userId);
        return event;
    }

    private String ruleSnapshot(StrategyDefinitionPo rule) {
        if (rule.getCurrentVersionId() != null) {
            StrategyRuleVersionPo version = strategyRuleVersionMapper.findById(rule.getCurrentVersionId());
            if (version != null && version.getSnapshotJson() != null && !version.getSnapshotJson().isBlank()) {
                return version.getSnapshotJson();
            }
        }
        return rule.getRuleJson() == null || rule.getRuleJson().isBlank() ? "{}" : rule.getRuleJson();
    }

    private String writeJson(Object value) {
        try {
            return objectMapper.writeValueAsString(value);
        } catch (Exception ex) {
            return value instanceof List<?> ? "[]" : "{}";
        }
    }

    private String ledgerRuleVersion(StrategyDefinitionPo rule) {
        if (rule.getCurrentVersionId() == null) {
            return null;
        }
        StrategyRuleVersionPo version = strategyRuleVersionMapper.findById(rule.getCurrentVersionId());
        if (version == null || version.getVersionNo() == null) {
            return null;
        }
        return String.valueOf(version.getVersionNo());
    }

    private static boolean hasStructuredLook(StrategyDefinitionPo rule) {
        return rule.getCurrentVersionId() != null && DisciplineRuleJson.looksStructured(rule.getRuleJson());
    }

    private static RuleOutcome parseFailure(BizException ex) {
        if (ex.getMessage() != null && ex.getMessage().startsWith(DisciplineRuleJson.MESSAGE_UNKNOWN_FIELD)) {
            return RuleOutcome.skip(DisciplineCheckReasons.RULE_UNKNOWN_FIELD, null).withText(ex.getMessage());
        }
        return RuleOutcome.skip(DisciplineCheckReasons.UNSTRUCTURED_RULE, null);
    }

    private static List<DisciplineOrderPlanner.Target> targetsOf(List<StrategyTargetPo> all, String group) {
        List<DisciplineOrderPlanner.Target> targets = new ArrayList<>();
        if (all == null) {
            return targets;
        }
        for (StrategyTargetPo row : all) {
            if (row == null || row.getSymbol() == null || row.getSymbol().isBlank()) {
                continue;
            }
            String rowGroup = row.getTargetGroup() == null || row.getTargetGroup().isBlank()
                    ? DisciplineCheckReasons.GROUP_DEFAULT : row.getTargetGroup();
            if (group.equals(rowGroup)) {
                targets.add(new DisciplineOrderPlanner.Target(row.getSymbol(), row.getSymbolType(), row.getTargetWeight()));
            }
        }
        return targets;
    }

    private static Map<String, DisciplineOrderPlanner.Position> holdingsOf(SiloSnapshot snapshot) {
        Map<String, DisciplineOrderPlanner.Position> holdings = new LinkedHashMap<>();
        if (snapshot == null || snapshot.getPositions() == null) {
            return holdings;
        }
        for (ValuationResponse.ValuationPosition position : snapshot.getPositions()) {
            if (position == null || position.getSymbol() == null) {
                continue;
            }
            holdings.put(position.getSymbol(), new DisciplineOrderPlanner.Position(
                    zeroIfNull(position.getQuantity()),
                    zeroIfNull(position.getMarketValue()),
                    position.getSymbolType()));
        }
        return holdings;
    }

    private static ValuationResponse.ValuationPosition holdingOf(SiloSnapshot snapshot, String symbol) {
        if (snapshot == null || snapshot.getPositions() == null) {
            return null;
        }
        for (ValuationResponse.ValuationPosition position : snapshot.getPositions()) {
            if (position != null && symbol.equals(position.getSymbol())) {
                return position;
            }
        }
        return null;
    }

    private static List<String> symbolsOf(List<DisciplineOrderPlanner.Target> targets,
                                          Map<String, DisciplineOrderPlanner.Position> holdings) {
        List<String> symbols = new ArrayList<>();
        for (DisciplineOrderPlanner.Target target : targets) {
            symbols.add(target.symbol());
        }
        for (String symbol : holdings.keySet()) {
            if (!symbols.contains(symbol)) {
                symbols.add(symbol);
            }
        }
        return symbols;
    }

    private static String typeOf(String symbol, List<DisciplineOrderPlanner.Target> targets,
                                 Map<String, DisciplineOrderPlanner.Position> holdings) {
        for (DisciplineOrderPlanner.Target target : targets) {
            if (symbol.equals(target.symbol())) {
                return target.symbolType();
            }
        }
        DisciplineOrderPlanner.Position position = holdings.get(symbol);
        return position == null ? null : position.symbolType();
    }

    private static List<DisciplineOrderCommand.Order> datedOrders(List<DisciplineOrderCommand.Order> orders,
                                                                  Map<String, String> tradeDates) {
        List<DisciplineOrderCommand.Order> dated = new ArrayList<>();
        for (DisciplineOrderCommand.Order order : orders) {
            dated.add(new DisciplineOrderCommand.Order(
                    order.clientOrderRef(), order.symbol(), order.symbolType(), order.side(),
                    order.quantity(), order.price(),
                    tradeDates.getOrDefault(order.symbol(), order.tradeDate()),
                    order.note()));
        }
        return dated;
    }

    private static String firstSkipCode(List<DisciplineOrderPlanner.Skip> skips, String fallback) {
        for (DisciplineOrderPlanner.Skip skip : skips) {
            if (skip != null && skip.reasonCode() != null) {
                return skip.reasonCode();
            }
        }
        return fallback;
    }

    private static String skipForMissingPrice(String symbolType) {
        if ("fund".equals(symbolType == null ? "" : symbolType.trim())) {
            return DisciplineOrderPlanner.SKIP_NAV_NOT_PUBLISHED;
        }
        return DisciplineOrderPlanner.SKIP_PRICE_UNAVAILABLE;
    }

    private static BigDecimal zeroIfNull(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }

    private static BigDecimal firstPositive(BigDecimal first, BigDecimal second) {
        if (first != null && first.signum() > 0) {
            return first;
        }
        if (second != null && second.signum() > 0) {
            return second;
        }
        return null;
    }

    private enum Drift {
        OVER,
        WITHIN,
        UNAVAILABLE
    }

    private record ResolvedPrice(BigDecimal price, String tradeDate, String priceStatus) {
    }

    private static final class RuleOutcome {
        private final String triggerMode;
        private final String group;
        private final String reasonCode;
        private final String reasonText;
        private final String priceStatus;
        private final String ruleVersion;
        private final String triggerEventId;
        private final boolean fired;
        private final List<DisciplineOrderCommand.Order> orders;
        private final Map<String, String> weights;
        private final List<Map<String, Object>> summary;

        private RuleOutcome(String triggerMode, String group, String reasonCode, String reasonText,
                            String priceStatus, String ruleVersion, String triggerEventId, boolean fired,
                            List<DisciplineOrderCommand.Order> orders, Map<String, String> weights,
                            List<Map<String, Object>> summary) {
            this.triggerMode = triggerMode;
            this.group = group;
            this.reasonCode = reasonCode;
            this.reasonText = reasonText;
            this.priceStatus = priceStatus;
            this.ruleVersion = ruleVersion;
            this.triggerEventId = triggerEventId;
            this.fired = fired;
            this.orders = orders;
            this.weights = weights;
            this.summary = summary;
        }

        static RuleOutcome skip(String reasonCode, String triggerMode) {
            return new RuleOutcome(triggerMode, null, reasonCode, null, null, null, null, false,
                    List.of(), Map.of(), List.of());
        }

        static RuleOutcome ready(String triggerMode, String group, String ruleVersion, String triggerEventId,
                                 List<DisciplineOrderCommand.Order> orders,
                                 List<DisciplineOrderPlanner.Skip> skips,
                                 List<DisciplineOrderPlanner.Target> targets, String priceStatus) {
            return new RuleOutcome(triggerMode, group, null, null, priceStatus, ruleVersion, triggerEventId,
                    true, orders, weightMap(targets), summaryOf(orders, skips, List.of()));
        }

        RuleOutcome withGroup(String used) {
            return new RuleOutcome(triggerMode, used, reasonCode, reasonText, priceStatus, ruleVersion,
                    triggerEventId, fired, orders, weights, summary);
        }

        RuleOutcome withText(String text) {
            return new RuleOutcome(triggerMode, group, reasonCode, text, priceStatus, ruleVersion,
                    triggerEventId, fired, orders, weights, summary);
        }

        RuleOutcome withPriceStatus(String status) {
            return new RuleOutcome(triggerMode, group, reasonCode, reasonText, status, ruleVersion,
                    triggerEventId, fired, orders, weights, summary);
        }

        RuleOutcome withSummary(List<DisciplineOrderCommand.Order> planned,
                                List<DisciplineOrderPlanner.Skip> skips,
                                List<DisciplineExecutionResult.OrderResult> ledger) {
            return new RuleOutcome(triggerMode, group, reasonCode, reasonText, priceStatus, ruleVersion,
                    triggerEventId, fired, planned, weights, summaryOf(planned, skips, ledger));
        }

        RuleOutcome withWeights(List<DisciplineOrderPlanner.Target> targets) {
            return new RuleOutcome(triggerMode, group, reasonCode, reasonText, priceStatus, ruleVersion,
                    triggerEventId, fired, orders, weightMap(targets), summary);
        }

        RuleOutcome withLedger(DisciplineExecutionResult executed) {
            List<DisciplineExecutionResult.OrderResult> results =
                    executed == null || executed.orders() == null ? List.of() : executed.orders();
            boolean anyExecuted = false;
            String skipCode = reasonCode;
            String skipText = reasonText;
            for (DisciplineExecutionResult.OrderResult result : results) {
                if (result != null && result.executed()) {
                    anyExecuted = true;
                } else if (result != null && skipCode == null && result.skipReasonCode() != null) {
                    skipCode = result.skipReasonCode();
                    skipText = result.skipReason();
                }
            }
            return new RuleOutcome(triggerMode, group, skipCode, skipText, priceStatus, ruleVersion,
                    triggerEventId, fired || anyExecuted, orders, weights, summaryOf(orders, List.of(), results));
        }

        private static Map<String, String> weightMap(List<DisciplineOrderPlanner.Target> targets) {
            Map<String, String> map = new LinkedHashMap<>();
            if (targets == null) {
                return map;
            }
            for (DisciplineOrderPlanner.Target target : targets) {
                map.put(target.symbol(), target.percent() == null ? "0" : target.percent().toPlainString());
            }
            return map;
        }

        private static List<Map<String, Object>> summaryOf(List<DisciplineOrderCommand.Order> orders,
                                                           List<DisciplineOrderPlanner.Skip> skips,
                                                           List<DisciplineExecutionResult.OrderResult> ledger) {
            List<Map<String, Object>> rows = new ArrayList<>();
            if (orders != null) {
                for (DisciplineOrderCommand.Order order : orders) {
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("symbol", order.symbol());
                    row.put("side", order.side());
                    row.put("quantity", order.quantity() == null ? null : order.quantity().toPlainString());
                    row.put("price", order.price() == null ? null : order.price().toPlainString());
                    row.put("tradeDate", order.tradeDate());
                    rows.add(row);
                }
            }
            if (skips != null) {
                for (DisciplineOrderPlanner.Skip skip : skips) {
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("symbol", skip.symbol());
                    row.put("reasonCode", skip.reasonCode());
                    rows.add(row);
                }
            }
            if (ledger != null) {
                for (DisciplineExecutionResult.OrderResult result : ledger) {
                    if (result == null) {
                        continue;
                    }
                    Map<String, Object> row = new LinkedHashMap<>();
                    row.put("clientOrderRef", result.clientOrderRef());
                    row.put("executed", result.executed());
                    row.put("skipReasonCode", result.skipReasonCode());
                    row.put("skipReason", result.skipReason());
                    row.put("tradeId", result.tradeId());
                    rows.add(row);
                }
            }
            return rows;
        }
    }
}
