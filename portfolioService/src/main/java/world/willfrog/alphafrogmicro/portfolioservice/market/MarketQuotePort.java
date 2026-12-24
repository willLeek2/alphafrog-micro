package world.willfrog.alphafrogmicro.portfolioservice.market;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/**
 * 组合服务看到的行情能力。交易登记失败时抛出业务异常；估值取价失败时退回成本价。
 */
public interface MarketQuotePort {

    List<AssetHit> search(String keyword, List<String> assetTypes, String marketScope, int limit);

    default List<AssetHit> search(String keyword, List<String> assetTypes, String marketScope, int limit,
                                  boolean includeNoQuoteIndices) {
        return search(keyword, assetTypes, marketScope, limit);
    }

    DayQuoteView dayQuote(String symbol, String symbolType, LocalDate tradeDate);

    TradableAsset requireTradable(String symbol, String symbolType, LocalDate tradeDate, BigDecimal price);

    PriceMark mark(String symbol, String symbolType, LocalDate asOf, BigDecimal avgCost);

    /**
     * 某个市场在 date 当天或之前最近的交易日；日历没有覆盖到这个日期时返回 null。
     * 批量录入用它确定回溯窗口的终点：提交当天不是交易日就顺延到最近一个交易日。
     */
    LocalDate nearestTradingDayOnOrBefore(String symbolType, LocalDate date);

    /**
     * 从 anchor（含，必须是交易日）往前数第 tradingDays 个交易日，作为回溯窗口的起点。
     * 日历覆盖不够 tradingDays 个交易日时，返回能找到的最早交易日。
     */
    LocalDate tradingWindowStart(String symbolType, LocalDate anchor, int tradingDays);

    record AssetHit(
            String tsCode,
            String name,
            String symbolType,
            String exchange,
            String currency,
            String listStatus,
            boolean available
    ) {
    }

    record DayQuoteView(
            boolean tradingDay,
            boolean calendarRecordFound,
            String nearestTradingDate,
            boolean hasValidQuote,
            BigDecimal open,
            BigDecimal high,
            BigDecimal low,
            BigDecimal close,
            BigDecimal unitNav,
            String currency,
            String reasonCode,
            String message
    ) {
    }

    record TradableAsset(
            String symbol,
            String symbolType,
            String name,
            String exchange,
            String currency
    ) {
    }

    record PriceMark(
            BigDecimal price,
            String priceDate,
            String priceStatus,
            String symbolName,
            String currency
    ) {
    }
}
