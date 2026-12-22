package world.willfrog.alphafrogmicro.portfolioservice.ledger;

import org.apache.commons.lang3.StringUtils;
import org.springframework.stereotype.Component;
import world.willfrog.alphafrogmicro.common.dto.ResponseCode;
import world.willfrog.alphafrogmicro.portfolioservice.constants.PortfolioConstants;
import world.willfrog.alphafrogmicro.portfolioservice.domain.PortfolioTradePo;
import world.willfrog.alphafrogmicro.portfolioservice.dto.TradeCreateItem;
import world.willfrog.alphafrogmicro.portfolioservice.exception.BizException;
import world.willfrog.alphafrogmicro.portfolioservice.market.MarketQuotePort;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.format.DateTimeParseException;
import java.util.Set;

/**
 * 把一笔买卖请求校验并组装成交易流水。手工录入、批量录入和规则写入三个入口共用这一套校验，
 * 保证单笔与批量、手工与规则对同一笔交易的要求一致。遇到第一个问题就抛 400。
 */
@Component
public class TradeAssembler {
    public static final Set<String> EVENT_TYPES = Set.of("BUY", "SELL");
    /** 规则写入用来把行情校验的失败归到跳过原因上。 */
    public static final String SKIP_INVALID_SYMBOL_TYPE = "INVALID_SYMBOL_TYPE";
    public static final String SKIP_LOT_SIZE_INVALID = "LOT_SIZE_INVALID";
    public static final String SKIP_PRICE_OUT_OF_RANGE = "PRICE_OUT_OF_RANGE";
    public static final String SKIP_NAV_NOT_AVAILABLE = "NAV_NOT_AVAILABLE";
    public static final String SKIP_NOT_TRADABLE = "NOT_TRADABLE";
    private static final Set<String> SYMBOL_TYPES = Set.of("stock", "etf", "index", "fund", "us_stock", "us_fund");

    private final MarketQuotePort marketQuotePort;

    public TradeAssembler(MarketQuotePort marketQuotePort) {
        this.marketQuotePort = marketQuotePort;
    }

    public PortfolioTradePo build(Long portfolioId, String userId, Long siloId, TradeCreateItem item) {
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
        TradeLotRules.validate(item.getSymbolType(), item.getQuantity());
        LocalDate tradeDate = parseDate(item.getTradeDate());
        MarketQuotePort.TradableAsset asset = marketQuotePort.requireTradable(
                item.getSymbol(), item.getSymbolType(), tradeDate, item.getPrice());
        PortfolioTradePo trade = new PortfolioTradePo();
        trade.setPortfolioId(portfolioId);
        trade.setUserId(userId);
        trade.setSiloId(siloId);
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

    /**
     * 行情校验抛出的业务异常归到规则写入的跳过原因上：价格区间或单位净值不匹配是价格超出范围，
     * 暂无净值数据是净值不可得，其余都算当天不可交易。
     */
    public static String classifyTradableFailure(BizException error) {
        String message = error.getMessage() == null ? "" : error.getMessage();
        // 先判断“暂无净值数据”，再判断价格区间：前者是数据缺失，后者才是价格不合规。
        if (message.contains("净值数据") || message.contains("暂无行情")) {
            return SKIP_NAV_NOT_AVAILABLE;
        }
        if (message.contains("价格区间") || message.contains("单位净值")) {
            return SKIP_PRICE_OUT_OF_RANGE;
        }
        return SKIP_NOT_TRADABLE;
    }

    public static boolean knownSymbolType(String symbolType) {
        return symbolType != null && SYMBOL_TYPES.contains(symbolType.trim());
    }

    public static LocalDate parseDate(String raw) {
        String text = normalizeDate(raw);
        if (text == null) {
            throw new BizException(ResponseCode.PARAM_ERROR, PortfolioConstants.MESSAGE_DATE_FORMAT);
        }
        try {
            return LocalDate.parse(text);
        } catch (DateTimeParseException ex) {
            throw new BizException(ResponseCode.PARAM_ERROR, PortfolioConstants.MESSAGE_DATE_FORMAT);
        }
    }

    public static String normalizeDate(String raw) {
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
            throw new BizException(ResponseCode.PARAM_ERROR, PortfolioConstants.MESSAGE_DATE_FORMAT);
        }
    }
}
