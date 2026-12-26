package world.willfrog.alphafrogmicro.portfolioservice.service.impl;

import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import world.willfrog.alphafrogmicro.common.dto.ResponseCode;
import world.willfrog.alphafrogmicro.portfolioservice.constants.PortfolioConstants;
import world.willfrog.alphafrogmicro.portfolioservice.domain.PortfolioCashFlowPo;
import world.willfrog.alphafrogmicro.portfolioservice.domain.PortfolioPo;
import world.willfrog.alphafrogmicro.portfolioservice.domain.PortfolioSiloPo;
import world.willfrog.alphafrogmicro.portfolioservice.domain.PortfolioTradePo;
import world.willfrog.alphafrogmicro.portfolioservice.dto.CashFlowCreateRequest;
import world.willfrog.alphafrogmicro.portfolioservice.dto.CashFlowResponse;
import world.willfrog.alphafrogmicro.portfolioservice.exception.BizException;
import world.willfrog.alphafrogmicro.portfolioservice.ledger.CashTimeline;
import world.willfrog.alphafrogmicro.portfolioservice.ledger.MarketCalendarPolicy;
import world.willfrog.alphafrogmicro.portfolioservice.ledger.QuoteRules;
import world.willfrog.alphafrogmicro.portfolioservice.ledger.TradeAssembler;
import world.willfrog.alphafrogmicro.portfolioservice.ledger.ValuationMath;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.PortfolioCashFlowMapper;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.PortfolioMapper;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.PortfolioSiloMapper;
import world.willfrog.alphafrogmicro.portfolioservice.service.CashFlowService;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

@Service
public class CashFlowServiceImpl implements CashFlowService {

    private final PortfolioCashFlowMapper cashFlowMapper;
    private final PortfolioMapper portfolioMapper;
    private final PortfolioSiloMapper siloMapper;

    public CashFlowServiceImpl(PortfolioCashFlowMapper cashFlowMapper,
                               PortfolioMapper portfolioMapper,
                               PortfolioSiloMapper siloMapper) {
        this.cashFlowMapper = cashFlowMapper;
        this.portfolioMapper = portfolioMapper;
        this.siloMapper = siloMapper;
    }

    @Override
    @Transactional
    public CashFlowResponse createDeposit(Long portfolioId, String userId, CashFlowCreateRequest request) {
        if (request == null || StringUtils.isBlank(request.getSilo())) {
            throw new BizException(ResponseCode.PARAM_ERROR, PortfolioConstants.MESSAGE_PICK_SILO);
        }
        String silo = request.getSilo().trim();
        if (!PortfolioConstants.SILO_ORDER.contains(silo)) {
            throw new BizException(ResponseCode.PARAM_ERROR, PortfolioConstants.MESSAGE_SILO_VALUE);
        }
        if (request.getAmount() == null || request.getAmount().signum() <= 0) {
            throw new BizException(ResponseCode.PARAM_ERROR, "金额必须大于 0");
        }
        if (QuoteRules.decimalScale(request.getAmount()) > 6) {
            throw new BizException(ResponseCode.PARAM_ERROR, "金额最多保留 6 位小数");
        }
        LocalDate businessDate = TradeAssembler.parseDate(request.getBusinessDate());
        if (portfolioMapper.lockActive(portfolioId, userId) == null) {
            throw new BizException(ResponseCode.DATA_NOT_FOUND, PortfolioConstants.MESSAGE_PORTFOLIO_NOT_FOUND);
        }
        PortfolioSiloPo siloPo = siloMapper.findByPortfolioAndSilo(portfolioId, silo);
        if (siloPo == null) {
            throw new BizException(ResponseCode.DATA_NOT_FOUND, PortfolioConstants.MESSAGE_PORTFOLIO_NOT_FOUND);
        }
        PortfolioPo portfolio = portfolioMapper.findByIdAndUser(portfolioId, userId);
        String currency = StringUtils.defaultIfBlank(request.getCurrency(),
                StringUtils.defaultIfBlank(portfolio == null ? null : portfolio.getBaseCurrency(),
                        PortfolioConstants.DEFAULT_BASE_CURRENCY)).trim().toUpperCase();
        // 「今天」按入金币种所在的市场时区判断：美元按美东日期，其余按北京时间。
        if (businessDate.isAfter(LocalDate.now(MarketCalendarPolicy.zoneOfCurrency(currency)))) {
            throw new BizException(ResponseCode.PARAM_ERROR, "新增资金日期不能晚于今天");
        }

        PortfolioCashFlowPo po = new PortfolioCashFlowPo();
        po.setPortfolioId(portfolioId);
        po.setUserId(userId);
        po.setSiloId(siloPo.getId());
        po.setDirection(DIRECTION_IN);
        po.setAmount(request.getAmount());
        po.setCurrency(currency);
        po.setBusinessDate(businessDate.toString());
        po.setTradeId(null);
        po.setSource(SOURCE_DEPOSIT);
        po.setNote(request.getNote());
        po.setPayloadJson("{}");
        cashFlowMapper.insert(po);
        po.setCreatedAt(OffsetDateTime.now());
        return toResponse(po, siloPo.getSilo());
    }

    @Override
    public List<ValuationMath.CashAmount> cashAmounts(Long portfolioId, String userId, Long siloId, LocalDate asOf) {
        Map<String, BigDecimal> balances = new LinkedHashMap<>();
        for (PortfolioCashFlowPo flow : cashFlowMapper.listBySilo(portfolioId, userId, siloId, null)) {
            if (asOf != null && flow.getBusinessDate() != null
                    && LocalDate.parse(flow.getBusinessDate()).isAfter(asOf)) {
                continue;
            }
            balances.merge(flow.getCurrency(), signedAmount(flow), BigDecimal::add);
        }
        List<ValuationMath.CashAmount> amounts = new ArrayList<>();
        balances.forEach((currency, amount) -> amounts.add(new ValuationMath.CashAmount(currency, amount)));
        return amounts;
    }

    @Override
    public List<PortfolioCashFlowPo> timeline(Long portfolioId, String userId, Long siloId, Long excludeTradeId) {
        return cashFlowMapper.listBySilo(portfolioId, userId, siloId, excludeTradeId);
    }

    @Override
    public List<CashTimeline.Effect> effectsOf(List<PortfolioCashFlowPo> flows) {
        List<CashTimeline.Effect> effects = new ArrayList<>();
        for (PortfolioCashFlowPo flow : flows) {
            effects.add(effectOf(flow));
        }
        return effects;
    }

    @Override
    public CashTimeline.Effect effectOf(PortfolioCashFlowPo flow) {
        return new CashTimeline.Effect(
                LocalDate.parse(flow.getBusinessDate()),
                flow.getId() == null ? 0L : flow.getId(),
                false,
                flow.getCurrency(),
                signedAmount(flow),
                null);
    }

    @Override
    public CashTimeline.Effect tradeEffect(PortfolioTradePo trade, long orderKey, Integer row) {
        BigDecimal amount = trade.getQuantity().multiply(trade.getPrice());
        BigDecimal signed = "BUY".equals(trade.getEventType()) ? amount.negate() : amount;
        return new CashTimeline.Effect(LocalDate.parse(trade.getTradeDate()), orderKey, true,
                trade.getCurrency(), signed, row);
    }

    @Override
    public void ensureCashNeverNegative(List<PortfolioCashFlowPo> existing, List<CashTimeline.Effect> proposed) {
        List<CashTimeline.Effect> effects = new ArrayList<>(effectsOf(existing));
        effects.addAll(proposed);
        Optional<CashTimeline.Violation> violation = CashTimeline.firstNegative(effects);
        if (violation.isEmpty()) {
            return;
        }
        CashTimeline.Violation problem = violation.get();
        if (problem.row() != null && proposed.size() > 1) {
            throw new BizException(ResponseCode.PARAM_ERROR,
                    "第 " + problem.row() + " 笔买入后现金不足：" + problem.describe());
        }
        throw new BizException(ResponseCode.PARAM_ERROR, "现金不足：" + problem.describe());
    }

    @Override
    public CashTimeline.AutoDepositPlan planAutoDeposits(List<PortfolioCashFlowPo> existing, List<CashTimeline.Effect> proposed) {
        List<CashTimeline.Effect> effects = new ArrayList<>(effectsOf(existing));
        effects.addAll(proposed);
        return CashTimeline.planAutoDeposits(effects);
    }

    @Override
    public PortfolioCashFlowPo recordTradeCashFlow(PortfolioTradePo trade, String source, String payloadJson) {
        PortfolioCashFlowPo po = new PortfolioCashFlowPo();
        po.setPortfolioId(trade.getPortfolioId());
        po.setUserId(trade.getUserId());
        po.setSiloId(trade.getSiloId());
        po.setDirection("BUY".equals(trade.getEventType()) ? DIRECTION_OUT : DIRECTION_IN);
        po.setAmount(trade.getQuantity().multiply(trade.getPrice()));
        po.setCurrency(trade.getCurrency());
        po.setBusinessDate(trade.getTradeDate());
        po.setTradeId(trade.getId());
        po.setSource(source);
        po.setNote(trade.getNote());
        po.setPayloadJson(StringUtils.defaultIfBlank(payloadJson, "{}"));
        cashFlowMapper.insert(po);
        return po;
    }

    @Override
    public PortfolioCashFlowPo recordAutoDeposit(PortfolioTradePo trade, BigDecimal amount) {
        PortfolioCashFlowPo po = new PortfolioCashFlowPo();
        po.setPortfolioId(trade.getPortfolioId());
        po.setUserId(trade.getUserId());
        po.setSiloId(trade.getSiloId());
        po.setDirection(DIRECTION_IN);
        po.setAmount(amount);
        po.setCurrency(trade.getCurrency());
        po.setBusinessDate(trade.getTradeDate());
        po.setTradeId(trade.getId());
        po.setSource(SOURCE_DEPOSIT);
        po.setNote(NOTE_AUTO_SUPPLEMENT);
        po.setPayloadJson(PAYLOAD_AUTO_SUPPLEMENT);
        cashFlowMapper.insert(po);
        return po;
    }

    @Override
    public void deleteTradeCashFlow(Long portfolioId, Long tradeId) {
        cashFlowMapper.deleteByTradeId(portfolioId, tradeId);
    }

    private static BigDecimal signedAmount(PortfolioCashFlowPo flow) {
        BigDecimal amount = flow.getAmount() == null ? BigDecimal.ZERO : flow.getAmount();
        return DIRECTION_OUT.equals(flow.getDirection()) ? amount.negate() : amount;
    }

    private static CashFlowResponse toResponse(PortfolioCashFlowPo po, String silo) {
        return CashFlowResponse.builder()
                .id(po.getId())
                .portfolioId(po.getPortfolioId())
                .silo(silo)
                .direction(po.getDirection())
                .amount(po.getAmount())
                .currency(po.getCurrency())
                .businessDate(po.getBusinessDate())
                .tradeId(po.getTradeId())
                .source(po.getSource())
                .note(po.getNote())
                .createdAt(po.getCreatedAt())
                .build();
    }
}
