package world.willfrog.alphafrogmicro.portfolioservice.service.impl;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import world.willfrog.alphafrogmicro.common.dto.ResponseCode;
import world.willfrog.alphafrogmicro.portfolioservice.constants.PortfolioConstants;
import world.willfrog.alphafrogmicro.portfolioservice.domain.PortfolioCashFlowPo;
import world.willfrog.alphafrogmicro.portfolioservice.domain.PortfolioPo;
import world.willfrog.alphafrogmicro.portfolioservice.domain.PortfolioSiloPo;
import world.willfrog.alphafrogmicro.portfolioservice.domain.PortfolioTradePo;
import world.willfrog.alphafrogmicro.portfolioservice.dto.SiloSnapshot;
import world.willfrog.alphafrogmicro.portfolioservice.dto.TradeBatchCreateRequest;
import world.willfrog.alphafrogmicro.portfolioservice.dto.TradeBatchCreateResponse;
import world.willfrog.alphafrogmicro.portfolioservice.dto.TradeBatchItemResult;
import world.willfrog.alphafrogmicro.portfolioservice.dto.TradeCreateItem;
import world.willfrog.alphafrogmicro.portfolioservice.exception.BizException;
import world.willfrog.alphafrogmicro.portfolioservice.ledger.BatchSimulation;
import world.willfrog.alphafrogmicro.portfolioservice.ledger.CashTimeline;
import world.willfrog.alphafrogmicro.portfolioservice.ledger.HoldingReplay;
import world.willfrog.alphafrogmicro.portfolioservice.ledger.HoldingRewriter;
import world.willfrog.alphafrogmicro.portfolioservice.ledger.MarketCalendarPolicy;
import world.willfrog.alphafrogmicro.portfolioservice.ledger.TradeAssembler;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.PortfolioMapper;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.TradeMapper;
import world.willfrog.alphafrogmicro.portfolioservice.market.MarketQuotePort;
import world.willfrog.alphafrogmicro.portfolioservice.service.CashFlowService;
import world.willfrog.alphafrogmicro.portfolioservice.service.PortfolioSiloService;
import world.willfrog.alphafrogmicro.portfolioservice.service.TradeBatchImportService;
import world.willfrog.alphafrogmicro.portfolioservice.service.ValuationService;
import world.willfrog.alphafrogmicro.portfolioservice.util.PortfolioConverter;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

@Service
public class TradeBatchImportServiceImpl implements TradeBatchImportService {
    private static final TypeReference<Map<String, Object>> PAYLOAD_TYPE = new TypeReference<>() {
    };

    private final TradeMapper tradeMapper;
    private final PortfolioMapper portfolioMapper;
    private final HoldingRewriter holdingRewriter;
    private final PortfolioSiloService siloService;
    private final CashFlowService cashFlowService;
    private final TradeAssembler tradeAssembler;
    private final ValuationService valuationService;
    private final MarketQuotePort marketQuotePort;
    private final ObjectMapper objectMapper;

    public TradeBatchImportServiceImpl(TradeMapper tradeMapper,
                                       PortfolioMapper portfolioMapper,
                                       HoldingRewriter holdingRewriter,
                                       PortfolioSiloService siloService,
                                       CashFlowService cashFlowService,
                                       TradeAssembler tradeAssembler,
                                       ValuationService valuationService,
                                       MarketQuotePort marketQuotePort,
                                       ObjectMapper objectMapper) {
        this.tradeMapper = tradeMapper;
        this.portfolioMapper = portfolioMapper;
        this.holdingRewriter = holdingRewriter;
        this.siloService = siloService;
        this.cashFlowService = cashFlowService;
        this.tradeAssembler = tradeAssembler;
        this.valuationService = valuationService;
        this.marketQuotePort = marketQuotePort;
        this.objectMapper = objectMapper;
    }

    @Override
    @Transactional
    public TradeBatchCreateResponse importBatch(Long portfolioId, String userId, TradeBatchCreateRequest request) {
        if (request == null || request.getItems() == null || request.getItems().isEmpty()) {
            throw new BizException(ResponseCode.PARAM_ERROR, "请填写至少一笔交易");
        }
        if (request.getItems().size() > PortfolioConstants.BATCH_MAX_ITEMS) {
            throw new BizException(ResponseCode.PARAM_ERROR, "单批最多 " + PortfolioConstants.BATCH_MAX_ITEMS + " 笔");
        }
        if (portfolioMapper.lockActive(portfolioId, userId) == null) {
            throw new BizException(ResponseCode.DATA_NOT_FOUND, PortfolioConstants.MESSAGE_PORTFOLIO_NOT_FOUND);
        }
        PortfolioPo portfolio = portfolioMapper.findByIdAndUser(portfolioId, userId);
        PortfolioSiloPo silo = siloService.requireManualSiloForInput(portfolioId, userId, request.getSilo());
        List<TradeCreateItem> items = request.getItems();
        Map<Integer, String> errors = new LinkedHashMap<>();

        // 第一步：逐笔校验要素并组装流水，哪一笔有问题就记哪一笔。
        List<PortfolioTradePo> built = new ArrayList<>();
        for (int i = 0; i < items.size(); i++) {
            built.add(null);
        }
        for (int i = 0; i < items.size(); i++) {
            try {
                built.set(i, tradeAssembler.build(portfolioId, userId, silo.getId(), items.get(i)));
            } catch (BizException ex) {
                errors.put(i + 1, ex.getMessage());
            }
        }
        // 第二步：按标的所在市场确定回溯窗口（提交当天不是交易日就顺延到最近一个交易日），日期必须在窗口内。
        Map<String, Window> windows = new HashMap<>();
        for (int i = 0; i < built.size(); i++) {
            PortfolioTradePo trade = built.get(i);
            if (trade == null) {
                continue;
            }
            String symbolType = trade.getSymbolType();
            Window window = windows.computeIfAbsent(symbolType, this::resolveWindow);
            if (window == null) {
                errors.put(i + 1, "交易日历未覆盖，无法确定可回溯窗口");
                continue;
            }
            LocalDate date = LocalDate.parse(trade.getTradeDate());
            if (date.isAfter(window.end()) || date.isBefore(window.start())) {
                errors.put(i + 1, "日期超出可回溯窗口（" + window.start() + " 至 " + window.end() + "）");
            }
        }
        rejectIfAny(errors, items);

        // 第三步：把已有流水、已有现金和本次成交放在一起按时间顺序模拟。
        List<PortfolioTradePo> existing = tradeMapper.listAll(portfolioId, userId, silo.getId());
        List<PortfolioCashFlowPo> flows = cashFlowService.timeline(portfolioId, userId, silo.getId(), null);
        long nextTradeId = maxId(existing) + 1;
        long nextFlowId = maxFlowId(flows) + 1;
        List<BatchSimulation.Leg> legs = new ArrayList<>();
        for (PortfolioTradePo trade : existing) {
            legs.add(legOf(trade, trade.getId() == null ? 0L : trade.getId(), false, null));
        }
        List<CashTimeline.Effect> effects = new ArrayList<>(cashFlowService.effectsOf(flows));
        for (int i = 0; i < built.size(); i++) {
            PortfolioTradePo trade = built.get(i);
            trade.setId(nextTradeId + i);
            legs.add(legOf(trade, nextTradeId + i, true, i + 1));
            effects.add(cashFlowService.tradeEffect(trade, nextFlowId + i, i + 1));
        }
        Map<Integer, BigDecimal> quantityAfter = BatchSimulation.checkHoldings(legs, errors, new HashSet<>());
        rejectIfAny(errors, items);
        // 持仓全部通过后再看现金：哪一笔买入让现金变成负数，就为它自动补记一笔入金，不再因此拒绝整批。
        Map<Integer, BigDecimal> autoDeposits = BatchSimulation.planAutoDeposits(effects);

        // 第四步：同一个事务里写入流水与现金流水，现金不够的行先写补记的入金再写成交自己的流水，重算手动分仓持仓。
        String batchId = UUID.randomUUID().toString();
        List<PortfolioCashFlowPo> autoDepositFlows = new ArrayList<>();
        List<PortfolioTradePo> writtenTrades = new ArrayList<>();
        for (int i = 0; i < built.size(); i++) {
            PortfolioTradePo trade = built.get(i);
            trade.setPayloadJson(payloadWithBatch(trade.getPayloadJson(), batchId, i + 1));
            trade.setId(null);
            tradeMapper.insert(trade);
            BigDecimal topUp = autoDeposits.get(i + 1);
            PortfolioCashFlowPo autoDeposit = topUp == null ? null : cashFlowService.recordAutoDeposit(trade, topUp);
            cashFlowService.recordTradeCashFlow(trade, CashFlowService.SOURCE_TRADE, trade.getPayloadJson());
            autoDepositFlows.add(autoDeposit);
            writtenTrades.add(trade);
        }
        List<PortfolioTradePo> allTrades = new ArrayList<>(existing);
        allTrades.addAll(writtenTrades);
        holdingRewriter.rewrite(portfolioId, userId, silo, HoldingReplay.replayPortfolioTrades(allTrades));

        // 第五步：按记账顺序返回每笔的结果和手动分仓记账后的快照。补记的入金在流水表里编号小于成交自己的流水，
        // 同一天里先入金后扣款，这里用相邻的排序键按同样的先后顺序排：第 i 行的入金是 2i、成交是 2i+1。
        List<CashTimeline.Effect> allEffects = new ArrayList<>(cashFlowService.effectsOf(flows));
        List<CashTimeline.Effect> tradeEffects = new ArrayList<>();
        for (int i = 0; i < writtenTrades.size(); i++) {
            PortfolioTradePo trade = writtenTrades.get(i);
            PortfolioCashFlowPo autoDeposit = autoDepositFlows.get(i);
            if (autoDeposit != null) {
                allEffects.add(new CashTimeline.Effect(LocalDate.parse(trade.getTradeDate()), 2L * i, true,
                        autoDeposit.getCurrency(), autoDeposit.getAmount(), null));
            }
            CashTimeline.Effect tradeEffect = cashFlowService.tradeEffect(trade, 2L * i + 1, i + 1);
            allEffects.add(tradeEffect);
            tradeEffects.add(tradeEffect);
        }
        List<TradeBatchItemResult> results = new ArrayList<>();
        for (int i = 0; i < writtenTrades.size(); i++) {
            results.add(TradeBatchItemResult.builder()
                    .row(i + 1)
                    .trade(PortfolioConverter.toTradeResponse(writtenTrades.get(i), silo.getSilo(), autoDepositFlows.get(i)))
                    .cashAfter(CashTimeline.balanceAfter(allEffects, tradeEffects.get(i)).setScale(2, java.math.RoundingMode.HALF_UP))
                    .quantityAfter(quantityAfter.get(i + 1))
                    .build());
        }
        SiloSnapshot snapshot = valuationService.snapshotOf(portfolio, userId, silo,
                LocalDate.now(MarketCalendarPolicy.SHANGHAI));
        return TradeBatchCreateResponse.builder()
                .batchId(batchId)
                .items(results)
                .cashBalance(snapshot.getCashBalance())
                .netValue(snapshot.getNetValue())
                .positions(snapshot.getPositions())
                .build();
    }

    private record Window(LocalDate start, LocalDate end) {
    }

    private Window resolveWindow(String symbolType) {
        try {
            LocalDate today = LocalDate.now(MarketCalendarPolicy.zoneOf(symbolType));
            LocalDate end = marketQuotePort.nearestTradingDayOnOrBefore(symbolType, today);
            if (end == null) {
                return null;
            }
            LocalDate start = marketQuotePort.tradingWindowStart(
                    symbolType, end, PortfolioConstants.BATCH_LOOKBACK_TRADING_DAYS);
            return start == null ? null : new Window(start, end);
        } catch (BizException ex) {
            return null;
        }
    }

    private static BatchSimulation.Leg legOf(PortfolioTradePo trade, long orderKey, boolean proposed, Integer row) {
        return new BatchSimulation.Leg(
                LocalDate.parse(trade.getTradeDate()),
                orderKey,
                proposed,
                row,
                trade.getSymbol(),
                trade.getSymbolType(),
                trade.getCurrency(),
                trade.getEventType(),
                trade.getQuantity()
        );
    }

    private static void rejectIfAny(Map<Integer, String> errors, List<TradeCreateItem> items) {
        if (errors.isEmpty()) {
            return;
        }
        List<String> parts = new ArrayList<>();
        errors.forEach((row, message) -> {
            String date = items.get(row - 1) == null ? null
                    : safeDate(items.get(row - 1).getTradeDate());
            parts.add("第 " + row + " 笔" + (date == null ? "" : "（" + date + "）") + "：" + message);
        });
        throw new BizException(ResponseCode.PARAM_ERROR, "整批校验未通过，一笔都没有入账。" + String.join("；", parts));
    }

    private static String safeDate(String raw) {
        try {
            return TradeAssembler.normalizeDate(raw);
        } catch (BizException ex) {
            return null;
        }
    }

    private String payloadWithBatch(String payloadJson, String batchId, int row) {
        Map<String, Object> payload = new LinkedHashMap<>();
        if (payloadJson != null && !payloadJson.isBlank()) {
            try {
                Map<String, Object> parsed = objectMapper.readValue(payloadJson, PAYLOAD_TYPE);
                if (parsed != null) {
                    payload.putAll(parsed);
                }
            } catch (Exception ex) {
                // 请求里的扩展字段不是合法对象时只保留批次信息，不因此拒绝整批。
            }
        }
        payload.put("batchId", batchId);
        payload.put("row", row);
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
