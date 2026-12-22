package world.willfrog.alphafrogmicro.portfolioservice.service.impl;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import world.willfrog.alphafrogmicro.common.dto.ResponseCode;
import world.willfrog.alphafrogmicro.portfolioservice.constants.PortfolioConstants;
import world.willfrog.alphafrogmicro.portfolioservice.discipline.DisciplineExecutionResult;
import world.willfrog.alphafrogmicro.portfolioservice.discipline.DisciplineLedgerService;
import world.willfrog.alphafrogmicro.portfolioservice.discipline.DisciplineOrderCommand;
import world.willfrog.alphafrogmicro.portfolioservice.domain.PortfolioCashFlowPo;
import world.willfrog.alphafrogmicro.portfolioservice.domain.PortfolioPo;
import world.willfrog.alphafrogmicro.portfolioservice.domain.PortfolioSiloPo;
import world.willfrog.alphafrogmicro.portfolioservice.domain.PortfolioTradePo;
import world.willfrog.alphafrogmicro.portfolioservice.dto.SiloSnapshot;
import world.willfrog.alphafrogmicro.portfolioservice.dto.TradeCreateItem;
import world.willfrog.alphafrogmicro.portfolioservice.exception.BizException;
import world.willfrog.alphafrogmicro.portfolioservice.ledger.BatchSimulation;
import world.willfrog.alphafrogmicro.portfolioservice.ledger.CashTimeline;
import world.willfrog.alphafrogmicro.portfolioservice.ledger.HoldingReplay;
import world.willfrog.alphafrogmicro.portfolioservice.ledger.HoldingRewriter;
import world.willfrog.alphafrogmicro.portfolioservice.ledger.MarketCalendarPolicy;
import world.willfrog.alphafrogmicro.portfolioservice.ledger.TradeAssembler;
import world.willfrog.alphafrogmicro.portfolioservice.ledger.TradeLotRules;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.PortfolioMapper;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.PortfolioSiloMapper;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.TradeMapper;
import world.willfrog.alphafrogmicro.portfolioservice.service.CashFlowService;
import world.willfrog.alphafrogmicro.portfolioservice.service.ValuationService;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * 规则写入纪律分仓。逐笔校验，不合法的跳过并给原因，不抛异常；只有数据库或行情故障才抛异常，由同一事务整体回滚。
 * 每笔成交写一条交易流水和一条 source = DISCIPLINE_RULE 的现金流水，只重算纪律分仓持仓。
 * 同一检查批次重复调用被拒绝。
 */
@Service
public class DisciplineLedgerServiceImpl implements DisciplineLedgerService {
    public static final String SKIP_CASH_INSUFFICIENT = "CASH_INSUFFICIENT";
    public static final String SKIP_HOLDING_INSUFFICIENT = "HOLDING_INSUFFICIENT";
    public static final String SKIP_INVALID_ORDER = "INVALID_ORDER";
    public static final String PAYLOAD_CHECK_BATCH = "checkBatchId";
    public static final String DUPLICATE_BATCH_MESSAGE = "该检查批次已入账，不能重复写入";

    private final PortfolioMapper portfolioMapper;
    private final TradeMapper tradeMapper;
    private final PortfolioSiloMapper siloMapper;
    private final HoldingRewriter holdingRewriter;
    private final CashFlowService cashFlowService;
    private final TradeAssembler tradeAssembler;
    private final ValuationService valuationService;
    private final ObjectMapper objectMapper;

    public DisciplineLedgerServiceImpl(PortfolioMapper portfolioMapper,
                                       TradeMapper tradeMapper,
                                       PortfolioSiloMapper siloMapper,
                                       HoldingRewriter holdingRewriter,
                                       CashFlowService cashFlowService,
                                       TradeAssembler tradeAssembler,
                                       ValuationService valuationService,
                                       ObjectMapper objectMapper) {
        this.portfolioMapper = portfolioMapper;
        this.tradeMapper = tradeMapper;
        this.siloMapper = siloMapper;
        this.holdingRewriter = holdingRewriter;
        this.cashFlowService = cashFlowService;
        this.tradeAssembler = tradeAssembler;
        this.valuationService = valuationService;
        this.objectMapper = objectMapper;
    }

    @Override
    @Transactional(propagation = Propagation.REQUIRED)
    public DisciplineExecutionResult executeOrders(DisciplineOrderCommand command) {
        if (command == null || command.portfolioId() == null || StringUtils.isBlank(command.userId())
                || StringUtils.isBlank(command.checkBatchId())) {
            throw new BizException(ResponseCode.PARAM_ERROR, "规则写入缺少组合、用户或检查批次编号");
        }
        if (!PortfolioConstants.SILO_DISCIPLINE.equals(StringUtils.trimToNull(command.silo()))) {
            throw new BizException(ResponseCode.PARAM_ERROR, "规则触发的交易只能写入纪律分仓");
        }
        Long portfolioId = command.portfolioId();
        String userId = command.userId();
        if (portfolioMapper.lockActive(portfolioId, userId) == null) {
            throw new BizException(ResponseCode.DATA_NOT_FOUND, PortfolioConstants.MESSAGE_PORTFOLIO_NOT_FOUND);
        }
        PortfolioPo portfolio = portfolioMapper.findByIdAndUser(portfolioId, userId);
        PortfolioSiloPo silo = siloMapper.findByPortfolioAndSilo(portfolioId, PortfolioConstants.SILO_DISCIPLINE);
        if (portfolio == null || silo == null) {
            throw new BizException(ResponseCode.DATA_NOT_FOUND, PortfolioConstants.MESSAGE_PORTFOLIO_NOT_FOUND);
        }
        if (tradeMapper.countByPayloadField(portfolioId, silo.getId(), PAYLOAD_CHECK_BATCH, command.checkBatchId()) > 0) {
            throw new BizException(ResponseCode.DATA_EXIST, DUPLICATE_BATCH_MESSAGE);
        }

        List<PortfolioTradePo> existing = tradeMapper.listAll(portfolioId, userId, silo.getId());
        List<PortfolioCashFlowPo> flows = cashFlowService.timeline(portfolioId, userId, silo.getId(), null);
        long nextTradeId = maxId(existing) + 1;
        long nextFlowId = maxFlowId(flows) + 1;
        List<BatchSimulation.Leg> legs = new ArrayList<>();
        for (PortfolioTradePo trade : existing) {
            legs.add(legOf(trade, trade.getId() == null ? 0L : trade.getId(), false, null));
        }
        List<CashTimeline.Effect> effects = new ArrayList<>(cashFlowService.effectsOf(flows));
        List<DisciplineOrderCommand.Order> orders = command.orders() == null ? List.of() : command.orders();
        // 每条指令按顺序占一个位置：跳过的直接记原因，成交的先记下流水与现金效果，插入后再补流水号。
        DisciplineExecutionResult.OrderResult[] results = new DisciplineExecutionResult.OrderResult[orders.size()];
        PortfolioTradePo[] acceptedByIndex = new PortfolioTradePo[orders.size()];
        CashTimeline.Effect[] effectByIndex = new CashTimeline.Effect[orders.size()];
        List<PortfolioTradePo> accepted = new ArrayList<>();

        for (int index = 0; index < orders.size(); index++) {
            int row = index + 1;
            DisciplineOrderCommand.Order order = orders.get(index);
            String ref = order == null ? null : order.clientOrderRef();
            if (order == null) {
                results[index] = skipped(ref, SKIP_INVALID_ORDER, "指令为空");
                continue;
            }
            if (!TradeAssembler.knownSymbolType(order.symbolType())) {
                results[index] = skipped(ref, TradeAssembler.SKIP_INVALID_SYMBOL_TYPE,
                        "不支持的标的类别：" + StringUtils.defaultIfBlank(order.symbolType(), "空"));
                continue;
            }
            Optional<String> lot = TradeLotRules.violation(order.symbolType(), order.quantity());
            if (lot.isPresent() && "index".equals(StringUtils.trimToEmpty(order.symbolType()))) {
                results[index] = skipped(ref, TradeAssembler.SKIP_INVALID_SYMBOL_TYPE, lot.get());
                continue;
            }
            if (lot.isPresent()) {
                results[index] = skipped(ref, TradeAssembler.SKIP_LOT_SIZE_INVALID, lot.get());
                continue;
            }
            PortfolioTradePo trade;
            try {
                trade = tradeAssembler.build(portfolioId, userId, silo.getId(), toItem(order));
            } catch (BizException ex) {
                boolean own = isAssemblerMessage(ex.getMessage());
                results[index] = skipped(ref, own ? SKIP_INVALID_ORDER : TradeAssembler.classifyTradableFailure(ex),
                        ex.getMessage());
                continue;
            }
            // 逐笔模拟：把这一笔加进已有的流水与现金，先看持仓再看现金，不通过就跳过，不影响前面已接受的指令。
            trade.setId(nextTradeId + accepted.size());
            BatchSimulation.Leg leg = legOf(trade, trade.getId(), true, row);
            List<BatchSimulation.Leg> trialLegs = new ArrayList<>(legs);
            trialLegs.add(leg);
            Map<Integer, String> holdingErrors = new HashMap<>();
            BatchSimulation.checkHoldings(trialLegs, holdingErrors, new HashSet<>());
            if (!holdingErrors.isEmpty()) {
                results[index] = skipped(ref, SKIP_HOLDING_INSUFFICIENT, holdingErrors.values().iterator().next());
                continue;
            }
            CashTimeline.Effect effect = cashFlowService.tradeEffect(trade, nextFlowId + accepted.size(), row);
            List<CashTimeline.Effect> trialEffects = new ArrayList<>(effects);
            trialEffects.add(effect);
            Optional<CashTimeline.Violation> violation = CashTimeline.firstNegative(trialEffects);
            if (violation.isPresent()) {
                results[index] = skipped(ref, SKIP_CASH_INSUFFICIENT, "现金不足：" + violation.get().describe());
                continue;
            }
            trade.setPayloadJson(payloadOf(command, order));
            legs.add(leg);
            effects.add(effect);
            accepted.add(trade);
            acceptedByIndex[index] = trade;
            effectByIndex[index] = effect;
        }

        for (PortfolioTradePo trade : accepted) {
            trade.setId(null);
            tradeMapper.insert(trade);
            cashFlowService.recordTradeCashFlow(trade, CashFlowService.SOURCE_DISCIPLINE_RULE, trade.getPayloadJson());
        }
        if (!accepted.isEmpty()) {
            List<PortfolioTradePo> all = new ArrayList<>(existing);
            all.addAll(accepted);
            holdingRewriter.rewrite(portfolioId, userId, silo, HoldingReplay.replayPortfolioTrades(all));
        }
        for (int index = 0; index < orders.size(); index++) {
            PortfolioTradePo trade = acceptedByIndex[index];
            if (trade != null) {
                results[index] = new DisciplineExecutionResult.OrderResult(
                        orders.get(index).clientOrderRef(), true, null, null, trade.getId(),
                        CashTimeline.balanceAfter(effects, effectByIndex[index]).setScale(2, RoundingMode.HALF_UP));
            }
        }
        return new DisciplineExecutionResult(List.of(results), valuationService.snapshotOf(portfolio, userId, silo,
                LocalDate.now(MarketCalendarPolicy.SHANGHAI)));
    }

    private static DisciplineExecutionResult.OrderResult skipped(String ref, String code, String reason) {
        return new DisciplineExecutionResult.OrderResult(ref, false, code, reason, null, null);
    }

    private static TradeCreateItem toItem(DisciplineOrderCommand.Order order) {
        TradeCreateItem item = new TradeCreateItem();
        item.setSymbol(order.symbol());
        item.setSymbolType(order.symbolType());
        item.setEventType(order.side());
        item.setQuantity(order.quantity());
        item.setPrice(order.price());
        item.setTradeDate(order.tradeDate());
        item.setNote(order.note());
        return item;
    }

    private static boolean isAssemblerMessage(String message) {
        return message != null && (message.startsWith("交易方向") || message.startsWith("数量和价格")
                || message.startsWith("费用") || message.equals(PortfolioConstants.MESSAGE_DATE_FORMAT));
    }

    private static BatchSimulation.Leg legOf(PortfolioTradePo trade, long orderKey, boolean proposed, Integer row) {
        return new BatchSimulation.Leg(
                LocalDate.parse(trade.getTradeDate()), orderKey, proposed, row, trade.getSymbol(),
                trade.getSymbolType(), trade.getCurrency(), trade.getEventType(), trade.getQuantity());
    }

    private String payloadOf(DisciplineOrderCommand command, DisciplineOrderCommand.Order order) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("source", CashFlowService.SOURCE_DISCIPLINE_RULE);
        payload.put(PAYLOAD_CHECK_BATCH, command.checkBatchId());
        payload.put("triggerEventId", command.triggerEventId());
        payload.put("ruleId", command.ruleId());
        payload.put("ruleVersion", command.ruleVersion());
        payload.put("clientOrderRef", order.clientOrderRef());
        try {
            return objectMapper.writeValueAsString(payload);
        } catch (Exception ex) {
            return "{}";
        }
    }

    private static long maxId(List<PortfolioTradePo> trades) {
        long max = 0L;
        for (PortfolioTradePo trade : trades) {
            if (trade.getId() != null && trade.getId() > max) {
                max = trade.getId();
            }
        }
        return max;
    }

    private static long maxFlowId(List<PortfolioCashFlowPo> flows) {
        long max = 0L;
        for (PortfolioCashFlowPo flow : flows) {
            if (flow.getId() != null && flow.getId() > max) {
                max = flow.getId();
            }
        }
        return max;
    }
}
