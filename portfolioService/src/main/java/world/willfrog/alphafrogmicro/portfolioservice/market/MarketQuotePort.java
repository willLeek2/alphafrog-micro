package world.willfrog.alphafrogmicro.portfolioservice.market;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;

/**
 * 组合服务看到的行情能力。交易登记失败时抛出业务异常；估值取价失败时退回成本价。
 */
public interface MarketQuotePort {

    List<AssetHit> search(String keyword, List<String> assetTypes, String marketScope, int limit);

    DayQuoteView dayQuote(String symbol, String symbolType, LocalDate tradeDate);

    TradableAsset requireTradable(String symbol, String symbolType, LocalDate tradeDate, BigDecimal price);

    PriceMark mark(String symbol, String symbolType, LocalDate asOf, BigDecimal avgCost);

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
