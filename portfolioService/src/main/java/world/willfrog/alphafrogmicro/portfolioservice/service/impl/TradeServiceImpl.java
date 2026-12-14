package world.willfrog.alphafrogmicro.portfolioservice.service.impl;

import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import world.willfrog.alphafrogmicro.common.dto.ResponseCode;
import world.willfrog.alphafrogmicro.portfolioservice.constants.PortfolioConstants;
import world.willfrog.alphafrogmicro.portfolioservice.domain.PortfolioHoldingPo;
import world.willfrog.alphafrogmicro.portfolioservice.domain.PortfolioPo;
import world.willfrog.alphafrogmicro.portfolioservice.domain.PortfolioTradePo;
import world.willfrog.alphafrogmicro.portfolioservice.dto.PageResult;
import world.willfrog.alphafrogmicro.portfolioservice.dto.TradeCreateItem;
import world.willfrog.alphafrogmicro.portfolioservice.dto.TradeCreateRequest;
import world.willfrog.alphafrogmicro.portfolioservice.dto.TradeResponse;
import world.willfrog.alphafrogmicro.portfolioservice.exception.BizException;
import world.willfrog.alphafrogmicro.portfolioservice.ledger.HoldingReplay;
import world.willfrog.alphafrogmicro.portfolioservice.ledger.MarketCalendarPolicy;
import world.willfrog.alphafrogmicro.portfolioservice.ledger.NegativeHoldingException;
import world.willfrog.alphafrogmicro.portfolioservice.ledger.QuoteRules;
import world.willfrog.alphafrogmicro.portfolioservice.ledger.ReplayLeg;
import world.willfrog.alphafrogmicro.portfolioservice.ledger.ReplayPosition;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.HoldingMapper;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.PortfolioMapper;
import world.willfrog.alphafrogmicro.portfolioservice.mapper.TradeMapper;
import world.willfrog.alphafrogmicro.portfolioservice.market.MarketQuotePort;
import world.willfrog.alphafrogmicro.portfolioservice.service.TradeService;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

@Service
public class TradeServiceImpl implements TradeService {
    private static final Set<String> EVENT_TYPES = Set.of("BUY", "SELL");

    private final TradeMapper tradeMapper;
    private final PortfolioMapper portfolioMapper;
    private final HoldingMapper holdingMapper;
    private final MarketQuotePort marketQuotePort;

    public TradeServiceImpl(TradeMapper tradeMapper,
                            PortfolioMapper portfolioMapper,
                            HoldingMapper holdingMapper,
                            MarketQuotePort marketQuotePort) {
        this.tradeMapper = tradeMapper;
        this.portfolioMapper = portfolioMapper;
        this.holdingMapper = holdingMapper;
        this.marketQuotePort = marketQuotePort;
    }

    @Override
    @Transactional
    public List<TradeResponse> createTrades(Long portfolioId, String userId, TradeCreateRequest request) {
        lock(portfolioId, userId);
        List<PortfolioTradePo> existing = tradeMapper.listAll(portfolioId, userId);
        long nextId = maxId(existing) + 1;
        List<PortfolioTradePo> proposed = new ArrayList<>(existing);
        List<PortfolioTradePo> created = new ArrayList<>();
        if (request.getItems() != null) {
            for (TradeCreateItem item : request.getItems()) {
                PortfolioTradePo trade = buildTrade(portfolioId, userId, item, nextId++);
                created.add(trade);
                proposed.add(trade);
            }
        }
        replaceHoldings(portfolioId, userId, replay(proposed));
        for (PortfolioTradePo trade : created) {
            trade.setId(null);
            tradeMapper.insert(trade);
        }
        return created.stream().map(this::toResponse).toList();
    }

    @Override
    public TradeResponse getTrade(Long portfolioId, String userId, Long tradeId) {
        PortfolioTradePo trade = tradeMapper.findById(portfolioId, userId, tradeId);
        if (trade == null) {
            throw new BizException(ResponseCode.DATA_NOT_FOUND, "交易记录不存在");
        }
        return toResponse(trade);
    }

    @Override
    @Transactional
    public TradeResponse updateTrade(Long portfolioId, String userId, Long tradeId, TradeCreateItem item) {
        lock(portfolioId, userId);
        List<PortfolioTradePo> existing = tradeMapper.listAll(portfolioId, userId);
        PortfolioTradePo current = null;
        for (PortfolioTradePo trade : existing) {
            if (tradeId.equals(trade.getId())) {
                current = trade;
            }
        }
        if (current == null) {
            throw new BizException(ResponseCode.DATA_NOT_FOUND, "交易记录不存在");
        }
        PortfolioTradePo updated = buildTrade(portfolioId, userId, item, tradeId);
        updated.setFee(current.getFee());
        updated.setSlippage(current.getSlippage());
        updated.setSettleDate(current.getSettleDate());
        updated.setPayloadJson(current.getPayloadJson());
        List<PortfolioTradePo> proposed = new ArrayList<>();
        for (PortfolioTradePo trade : existing) {
            proposed.add(tradeId.equals(trade.getId()) ? updated : trade);
        }
        replaceHoldings(portfolioId, userId, replay(proposed));
        tradeMapper.update(updated);
        return toResponse(updated);
    }

    @Override
    @Transactional
    public void deleteTrade(Long portfolioId, String userId, Long tradeId) {
        lock(portfolioId, userId);
        List<PortfolioTradePo> existing = tradeMapper.listAll(portfolioId, userId);
        List<PortfolioTradePo> proposed = new ArrayList<>();
        boolean found = false;
        for (PortfolioTradePo trade : existing) {
            if (tradeId.equals(trade.getId())) {
                found = true;
                continue;
            }
            proposed.add(trade);
        }
        if (!found) {
            throw new BizException(ResponseCode.DATA_NOT_FOUND, "交易记录不存在");
        }
        replaceHoldings(portfolioId, userId, replay(proposed));
        tradeMapper.deleteById(portfolioId, userId, tradeId);
    }

    @Override
    public PageResult<TradeResponse> listTrades(Long portfolioId, String userId, String fromDate, String toDate,
                                                String eventType, String symbol, int page, int size) {
        if (StringUtils.isNotBlank(eventType) && !EVENT_TYPES.contains(eventType)
                && !Set.of("DIVIDEND_CASH", "DIVIDEND_STOCK", "SPLIT", "FEE", "CASH_IN", "CASH_OUT").contains(eventType)) {
            throw new BizException(ResponseCode.PARAM_ERROR, "eventType 不合法");
        }
        String from = normalizeFilterDate(fromDate);
        String to = normalizeFilterDate(toDate);
        String code = StringUtils.trimToNull(symbol);
        int pageNum = Math.max(page, PortfolioConstants.DEFAULT_PAGE);
        int pageSize = Math.min(Math.max(size, 1), PortfolioConstants.MAX_PAGE_SIZE);
        int offset = (pageNum - 1) * pageSize;
        List<PortfolioTradePo> list = tradeMapper.list(portfolioId, userId, from, to, eventType, code, offset, pageSize);
        long total = tradeMapper.count(portfolioId, userId, from, to, eventType, code);
        return PageResult.<TradeResponse>builder()
                .items(list.stream().map(this::toResponse).toList())
                .total(total)
                .page(pageNum)
                .size(pageSize)
                .build();
    }

    private PortfolioTradePo buildTrade(Long portfolioId, String userId, TradeCreateItem item, long id) {
        if (item == null || !EVENT_TYPES.contains(item.getEventType())) {
            throw new BizException(ResponseCode.PARAM_ERROR, "交易方向只支持买入或卖出");
        }
        if (item.getQuantity() == null || item.getPrice() == null
                || item.getQuantity().signum() <= 0 || item.getPrice().signum() <= 0) {
            throw new BizException(ResponseCode.PARAM_ERROR, "数量和价格必须大于 0");
        }
        if (QuoteRules.decimalScale(item.getQuantity()) > 6 || QuoteRules.decimalScale(item.getPrice()) > 6) {
            throw new BizException(ResponseCode.PARAM_ERROR, "数量和价格最多保留 6 位小数");
        }
        if (QuoteRules.decimalScale(item.getFee()) > 6 || QuoteRules.decimalScale(item.getSlippage()) > 6) {
            throw new BizException(ResponseCode.PARAM_ERROR, "费用和滑点最多保留 6 位小数");
        }
        if (item.getFee() != null && item.getFee().signum() < 0) {
            throw new BizException(ResponseCode.PARAM_ERROR, "费用不能小于 0");
        }
        LocalDate tradeDate = parseDate(item.getTradeDate());
        MarketQuotePort.TradableAsset asset = marketQuotePort.requireTradable(
                item.getSymbol(), item.getSymbolType(), tradeDate, item.getPrice());
        PortfolioTradePo trade = new PortfolioTradePo();
        trade.setId(id);
        trade.setPortfolioId(portfolioId);
        trade.setUserId(userId);
        trade.setSymbol(asset.symbol());
        trade.setSymbolType(asset.symbolType());
        trade.setCurrency(asset.currency());
        trade.setExchange(asset.exchange());
        trade.setEventType(item.getEventType());
        trade.setQuantity(item.getQuantity());
        trade.setPrice(item.getPrice());
        trade.setFee(item.getFee() == null ? BigDecimal.ZERO : item.getFee());
        trade.setSlippage(item.getSlippage());
        trade.setTradeDate(tradeDate.toString());
        trade.setTradeTime(tradeDate.atStartOfDay(MarketCalendarPolicy.zoneOf(asset.symbolType())).toOffsetDateTime());
        trade.setSettleDate(item.getSettleDate());
        trade.setNote(item.getNote());
        trade.setPayloadJson(StringUtils.defaultIfBlank(item.getPayloadJson(), "{}"));
        return trade;
    }

    private void lock(Long portfolioId, String userId) {
        Long locked = portfolioMapper.lockActive(portfolioId, userId);
        if (locked == null) {
            throw new BizException(ResponseCode.DATA_NOT_FOUND, "组合不存在或已归档");
        }
    }

    private List<ReplayPosition> replay(List<PortfolioTradePo> trades) {
        List<ReplayLeg> legs = new ArrayList<>();
        for (PortfolioTradePo trade : trades) {
            if (trade.getTradeDate() == null || trade.getQuantity() == null || trade.getPrice() == null) {
                continue;
            }
            legs.add(new ReplayLeg(
                    trade.getId() == null ? 0L : trade.getId(),
                    trade.getSymbol(),
                    trade.getSymbolType(),
                    trade.getCurrency(),
                    trade.getExchange(),
                    LocalDate.parse(trade.getTradeDate()),
                    trade.getEventType(),
                    trade.getQuantity(),
                    trade.getPrice()
            ));
        }
        try {
            return HoldingReplay.replay(legs);
        } catch (NegativeHoldingException ex) {
            throw new BizException(ResponseCode.PARAM_ERROR, ex.getMessage());
        }
    }

    private void replaceHoldings(Long portfolioId, String userId,         List<ReplayPosition> positions) {
        java.util.Map<String, String> knownExchanges = new java.util.HashMap<>();
        for (PortfolioHoldingPo holding : holdingMapper.listByPortfolio(portfolioId, userId)) {
            knownExchanges.put(holding.getSymbol() + "|" + holding.getSymbolType() + "|" + holding.getCurrency(),
                    holding.getExchange());
        }
        holdingMapper.deleteByPortfolioId(portfolioId, userId);
        if (positions.isEmpty()) {
            return;
        }
        List<PortfolioHoldingPo> rows = new ArrayList<>();
        for (ReplayPosition position : positions) {
            String exchange = position.exchange();
            if (exchange == null || exchange.isBlank()) {
                exchange = knownExchanges.get(position.symbol() + "|" + position.symbolType() + "|" + position.currency());
            }
            PortfolioHoldingPo row = new PortfolioHoldingPo();
            row.setPortfolioId(portfolioId);
            row.setUserId(userId);
            row.setSymbol(position.symbol());
            row.setSymbolType(position.symbolType());
            row.setCurrency(position.currency());
            row.setExchange(exchange);
            row.setPositionSide("LONG");
            row.setQuantity(position.quantity());
            row.setAvgCost(position.avgCost());
            row.setExtJson("{}");
            rows.add(row);
        }
        holdingMapper.insertBatch(rows);
    }

    private TradeResponse toResponse(PortfolioTradePo po) {
        return TradeResponse.builder()
                .id(po.getId())
                .portfolioId(po.getPortfolioId())
                .symbol(po.getSymbol())
                .symbolType(po.getSymbolType())
                .currency(po.getCurrency())
                .eventType(po.getEventType())
                .quantity(po.getQuantity())
                .price(po.getPrice())
                .fee(po.getFee())
                .slippage(po.getSlippage())
                .tradeDate(po.getTradeDate())
                .tradeTime(po.getTradeTime())
                .settleDate(po.getSettleDate())
                .note(po.getNote())
                .build();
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

    private static LocalDate parseDate(String raw) {
        String text = normalizeFilterDate(raw);
        if (text == null) {
            throw new BizException(ResponseCode.PARAM_ERROR, "日期格式应为 yyyy-MM-dd");
        }
        try {
            return LocalDate.parse(text);
        } catch (DateTimeParseException ex) {
            throw new BizException(ResponseCode.PARAM_ERROR, "日期格式应为 yyyy-MM-dd");
        }
    }

    private static String normalizeFilterDate(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String text = raw.trim();
        if (text.length() >= 10 && text.charAt(4) == '-' && text.charAt(7) == '-') {
            text = text.substring(0, 10);
        }
        try {
            return LocalDate.parse(text).toString();
        } catch (DateTimeParseException ex) {
            throw new BizException(ResponseCode.PARAM_ERROR, "日期格式应为 yyyy-MM-dd");
        }
    }
}
