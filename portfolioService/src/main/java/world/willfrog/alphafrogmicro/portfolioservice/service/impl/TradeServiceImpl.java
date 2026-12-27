package world.willfrog.alphafrogmicro.portfolioservice.service.impl;

import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import world.willfrog.alphafrogmicro.common.dto.ResponseCode;
import world.willfrog.alphafrogmicro.portfolioservice.constants.PortfolioConstants;
import world.willfrog.alphafrogmicro.portfolioservice.domain.PortfolioCashFlowPo;
import world.willfrog.alphafrogmicro.portfolioservice.domain.PortfolioSiloPo;
import world.willfrog.alphafrogmicro.portfolioservice.domain.PortfolioTradePo;
import world.willfrog.alphafrogmicro.portfolioservice.dto.PageResult;
import world.willfrog.alphafrogmicro.portfolioservice.dto.TradeCreateItem;
import world.willfrog.alphafrogmicro.portfolioservice.dto.TradeCreateRequest;
import world.willfrog.alphafrogmicro.portfolioservice.dto.TradeResponse;
import world.willfrog.alphafrogmicro.portfolioservice.exception.BizException;
import world.willfrog.alphafrogmicro.portfolioservice.ledger.CashTimeline;
import world.willfrog.alphafrogmicro.portfolioservice.ledger.HoldingReplay;
import world.willfrog.alphafrogmicro.portfolioservice.ledger.HoldingRewriter;
import world.willfrog.alphafrogmicro.portfolioservice.ledger.ReplayPosition;
import world.willfrog.alphafrogmicro.portfolioservice.ledger.TradeAssembler;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.PortfolioMapper;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.PortfolioSiloMapper;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.TradeMapper;
import world.willfrog.alphafrogmicro.portfolioservice.service.CashFlowService;
import world.willfrog.alphafrogmicro.portfolioservice.service.PortfolioSiloService;
import world.willfrog.alphafrogmicro.portfolioservice.service.TradeService;
import world.willfrog.alphafrogmicro.portfolioservice.util.PortfolioConverter;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 手工买卖。每一步都只动请求所在分仓的流水、持仓和现金：
 * 新增只进手动分仓，现金不够时按缺口自动补记一笔入金；修改不能跨分仓，改完同步改对应的现金流水，
 * 手动分仓的成交现金不够时同样自动补记，纪律分仓的成交照旧拒绝；
 * 删除按原流水所在分仓重算持仓与现金，成交自动补记的入金随之删除；重放永远只喂一个分仓的流水。
 */
@Service
public class TradeServiceImpl implements TradeService {
    private static final Set<String> EXTRA_EVENT_TYPES = Set.of("DIVIDEND_CASH", "DIVIDEND_STOCK", "SPLIT", "FEE", "CASH_IN", "CASH_OUT");

    private final TradeMapper tradeMapper;
    private final PortfolioMapper portfolioMapper;
    private final HoldingRewriter holdingRewriter;
    private final PortfolioSiloMapper siloMapper;
    private final CashFlowService cashFlowService;
    private final PortfolioSiloService siloService;
    private final TradeAssembler tradeAssembler;

    public TradeServiceImpl(TradeMapper tradeMapper,
                            PortfolioMapper portfolioMapper,
                            HoldingRewriter holdingRewriter,
                            PortfolioSiloMapper siloMapper,
                            CashFlowService cashFlowService,
                            PortfolioSiloService siloService,
                            TradeAssembler tradeAssembler) {
        this.tradeMapper = tradeMapper;
        this.portfolioMapper = portfolioMapper;
        this.holdingRewriter = holdingRewriter;
        this.siloMapper = siloMapper;
        this.cashFlowService = cashFlowService;
        this.siloService = siloService;
        this.tradeAssembler = tradeAssembler;
    }

    @Override
    @Transactional
    public List<TradeResponse> createTrades(Long portfolioId, String userId, TradeCreateRequest request) {
        lock(portfolioId, userId);
        PortfolioSiloPo silo = siloService.requireManualSiloForInput(portfolioId, userId, request.getSilo());
        List<PortfolioTradePo> existing = tradeMapper.listAll(portfolioId, userId, silo.getId());
        long nextId = maxId(existing) + 1;
        List<PortfolioTradePo> proposed = new ArrayList<>(existing);
        List<PortfolioTradePo> created = new ArrayList<>();
        List<PortfolioCashFlowPo> flows = cashFlowService.timeline(portfolioId, userId, silo.getId(), null);
        long nextFlowId = maxFlowId(flows) + 1;
        List<CashTimeline.Effect> effects = new ArrayList<>();
        if (request.getItems() != null) {
            int row = 1;
            for (TradeCreateItem item : request.getItems()) {
                PortfolioTradePo trade = tradeAssembler.build(portfolioId, userId, silo.getId(), item);
                trade.setId(nextId++);
                created.add(trade);
                proposed.add(trade);
                effects.add(cashFlowService.tradeEffect(trade, nextFlowId++, row++));
            }
        }
        List<ReplayPosition> positions = HoldingReplay.replayPortfolioTrades(proposed);
        CashTimeline.AutoDepositPlan plan = cashFlowService.planAutoDeposits(flows, effects);
        plan.unfixable().ifPresent(problem -> {
            throw new BizException(ResponseCode.PARAM_ERROR, "现金不足：" + problem.describe());
        });
        holdingRewriter.rewrite(portfolioId, userId, silo, positions);
        List<TradeResponse> responses = new ArrayList<>();
        for (int i = 0; i < created.size(); i++) {
            PortfolioTradePo trade = created.get(i);
            trade.setId(null);
            tradeMapper.insert(trade);
            PortfolioCashFlowPo autoDeposit = recordAutoDeposit(trade, plan.amounts().get(i + 1));
            cashFlowService.recordTradeCashFlow(trade, CashFlowService.SOURCE_TRADE, trade.getPayloadJson());
            responses.add(PortfolioConverter.toTradeResponse(trade, silo.getSilo(), autoDeposit));
        }
        return responses;
    }

    @Override
    public TradeResponse getTrade(Long portfolioId, String userId, Long tradeId) {
        PortfolioTradePo trade = requireTrade(portfolioId, userId, tradeId);
        return PortfolioConverter.toTradeResponse(trade, siloNameOf(portfolioId, trade.getSiloId()));
    }

    @Override
    @Transactional
    public TradeResponse updateTrade(Long portfolioId, String userId, Long tradeId, TradeCreateItem item) {
        lock(portfolioId, userId);
        PortfolioTradePo current = requireTrade(portfolioId, userId, tradeId);
        PortfolioSiloPo silo = requireSiloOfTrade(portfolioId, current);
        String requested = PortfolioSiloService.normalizeOptionalSilo(item == null ? null : item.getSilo());
        if (requested != null && !requested.equals(silo.getSilo())) {
            throw new BizException(ResponseCode.PARAM_ERROR, PortfolioConstants.MESSAGE_CROSS_SILO_UPDATE);
        }
        List<PortfolioTradePo> existing = tradeMapper.listAll(portfolioId, userId, silo.getId());
        PortfolioTradePo updated = tradeAssembler.build(portfolioId, userId, silo.getId(), item);
        updated.setId(tradeId);
        updated.setFee(current.getFee());
        updated.setSlippage(current.getSlippage());
        updated.setSettleDate(current.getSettleDate());
        updated.setPayloadJson(current.getPayloadJson());
        List<PortfolioTradePo> proposed = new ArrayList<>();
        for (PortfolioTradePo trade : existing) {
            proposed.add(tradeId.equals(trade.getId()) ? updated : trade);
        }
        List<ReplayPosition> positions = HoldingReplay.replayPortfolioTrades(proposed);
        List<PortfolioCashFlowPo> flows = cashFlowService.timeline(portfolioId, userId, silo.getId(), tradeId);
        CashTimeline.Effect effect = cashFlowService.tradeEffect(updated, maxFlowId(flows) + 1, 1);
        BigDecimal autoDepositAmount = null;
        if (PortfolioConstants.SILO_MANUAL.equals(silo.getSilo())) {
            CashTimeline.AutoDepositPlan plan = cashFlowService.planAutoDeposits(flows, List.of(effect));
            plan.unfixable().ifPresent(problem -> {
                throw new BizException(ResponseCode.PARAM_ERROR, "现金不足：" + problem.describe());
            });
            autoDepositAmount = plan.amounts().get(1);
        } else {
            cashFlowService.ensureCashNeverNegative(flows, List.of(effect));
        }
        holdingRewriter.rewrite(portfolioId, userId, silo, positions);
        tradeMapper.update(updated);
        // 成交原来的现金流水和它自动补记的入金都按 trade_id 删除，再按改后的成交重新记一遍。
        cashFlowService.deleteTradeCashFlow(portfolioId, tradeId);
        PortfolioCashFlowPo autoDeposit = recordAutoDeposit(updated, autoDepositAmount);
        cashFlowService.recordTradeCashFlow(updated, CashFlowService.SOURCE_TRADE, updated.getPayloadJson());
        return PortfolioConverter.toTradeResponse(updated, silo.getSilo(), autoDeposit);
    }

    @Override
    @Transactional
    public void deleteTrade(Long portfolioId, String userId, Long tradeId) {
        lock(portfolioId, userId);
        PortfolioTradePo current = requireTrade(portfolioId, userId, tradeId);
        PortfolioSiloPo silo = requireSiloOfTrade(portfolioId, current);
        List<PortfolioTradePo> existing = tradeMapper.listAll(portfolioId, userId, silo.getId());
        List<PortfolioTradePo> proposed = new ArrayList<>();
        for (PortfolioTradePo trade : existing) {
            if (!tradeId.equals(trade.getId())) {
                proposed.add(trade);
            }
        }
        List<ReplayPosition> positions = HoldingReplay.replayPortfolioTrades(proposed);
        cashFlowService.ensureCashNeverNegative(
                cashFlowService.timeline(portfolioId, userId, silo.getId(), tradeId), List.of());
        holdingRewriter.rewrite(portfolioId, userId, silo, positions);
        // 必须先删现金流再删成交：现金流表的 trade_id 外键是 ON DELETE SET NULL，
        // 成交先删会把流水上的 trade_id 置空，再按 trade_id 删就找不到这条流水，现金余额会一直留着已删成交的金额。
        cashFlowService.deleteTradeCashFlow(portfolioId, tradeId);
        tradeMapper.deleteById(portfolioId, userId, tradeId);
    }

    @Override
    public PageResult<TradeResponse> listTrades(Long portfolioId, String userId, String fromDate, String toDate,
                                                String eventType, String symbol, String silo, int page, int size) {
        if (StringUtils.isNotBlank(eventType) && !TradeAssembler.EVENT_TYPES.contains(eventType)
                && !EXTRA_EVENT_TYPES.contains(eventType)) {
            throw new BizException(ResponseCode.PARAM_ERROR, "eventType 不合法");
        }
        String from = TradeAssembler.normalizeDate(fromDate);
        String to = TradeAssembler.normalizeDate(toDate);
        String code = StringUtils.trimToNull(symbol);
        Long siloId = siloService.optionalSiloId(portfolioId, userId, silo);
        int pageNum = Math.max(page, PortfolioConstants.DEFAULT_PAGE);
        int pageSize = Math.min(Math.max(size, 1), PortfolioConstants.MAX_PAGE_SIZE);
        int offset = (pageNum - 1) * pageSize;
        List<PortfolioTradePo> list = tradeMapper.list(portfolioId, userId, siloId, from, to, eventType, code, offset, pageSize);
        long total = tradeMapper.count(portfolioId, userId, siloId, from, to, eventType, code);
        Map<Long, String> siloNames = siloNamesBySiloId(portfolioId, userId);
        return PageResult.<TradeResponse>builder()
                .items(list.stream()
                        .map(trade -> PortfolioConverter.toTradeResponse(trade, siloNames.get(trade.getSiloId())))
                        .toList())
                .total(total)
                .page(pageNum)
                .size(pageSize)
                .build();
    }

    private void lock(Long portfolioId, String userId) {
        Long locked = portfolioMapper.lockActive(portfolioId, userId);
        if (locked == null) {
            throw new BizException(ResponseCode.DATA_NOT_FOUND, PortfolioConstants.MESSAGE_PORTFOLIO_NOT_FOUND);
        }
    }

    /** 金额为空表示这笔成交不需要补记；先于成交自己的流水写入，同一天里入金的编号更小，按编号累计时先入金后扣款。 */
    private PortfolioCashFlowPo recordAutoDeposit(PortfolioTradePo trade, BigDecimal amount) {
        return amount == null ? null : cashFlowService.recordAutoDeposit(trade, amount);
    }

    private PortfolioTradePo requireTrade(Long portfolioId, String userId, Long tradeId) {
        PortfolioTradePo trade = tradeMapper.findById(portfolioId, userId, tradeId);
        if (trade == null) {
            throw new BizException(ResponseCode.DATA_NOT_FOUND, "交易记录不存在");
        }
        return trade;
    }

    private PortfolioSiloPo requireSiloOfTrade(Long portfolioId, PortfolioTradePo trade) {
        PortfolioSiloPo silo = trade.getSiloId() == null ? null : siloMapper.findById(portfolioId, trade.getSiloId());
        if (silo == null) {
            throw new BizException(ResponseCode.SYSTEM_ERROR, "交易流水缺少分仓记录");
        }
        return silo;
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

    private String siloNameOf(Long portfolioId, Long siloId) {
        if (siloId == null) {
            return null;
        }
        PortfolioSiloPo po = siloMapper.findById(portfolioId, siloId);
        return po == null ? null : po.getSilo();
    }

    private Map<Long, String> siloNamesBySiloId(Long portfolioId, String userId) {
        Map<Long, String> names = new HashMap<>();
        for (PortfolioSiloPo po : siloMapper.listByPortfolio(portfolioId, userId)) {
            names.put(po.getId(), po.getSilo());
        }
        return names;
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
}
