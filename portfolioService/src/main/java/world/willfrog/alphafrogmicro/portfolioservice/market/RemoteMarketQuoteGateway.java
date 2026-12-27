package world.willfrog.alphafrogmicro.portfolioservice.market;

import org.apache.dubbo.config.annotation.DubboReference;
import org.apache.dubbo.rpc.RpcException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import world.willfrog.alphafrogmicro.asset.idl.offexchange.FundInfoItem;
import world.willfrog.alphafrogmicro.asset.idl.offexchange.FundInfoRequest;
import world.willfrog.alphafrogmicro.asset.idl.offexchange.FundInfoResponse;
import world.willfrog.alphafrogmicro.asset.idl.offexchange.FundNavItem;
import world.willfrog.alphafrogmicro.asset.idl.offexchange.FundNavsRequest;
import world.willfrog.alphafrogmicro.asset.idl.offexchange.FundNavsResponse;
import world.willfrog.alphafrogmicro.asset.idl.offexchange.FundSearchItem;
import world.willfrog.alphafrogmicro.asset.idl.offexchange.FundSearchRequest;
import world.willfrog.alphafrogmicro.asset.idl.offexchange.FundSearchResponse;
import world.willfrog.alphafrogmicro.asset.idl.offexchange.OffExchangeAssetService;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.AssetDailyItem;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.AssetInfoItem;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.CalendarTradingDayStatusRequest;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.CalendarTradingDayStatusResponse;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.CalendarTradingDaysCountRequest;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.CalendarTradingDaysCountResponse;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.GetAssetDailyRequest;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.GetAssetDailyResponse;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.GetAssetInfoRequest;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.GetAssetInfoResponse;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.IndexDailyByTsCodeAndDateRangeRequest;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.IndexDailyByTsCodeAndDateRangeResponse;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.IndexDailyItem;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.IndexInfoItem;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.IndexInfoRequest;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.IndexInfoResponse;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.IndexSearchItem;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.IndexSearchRequest;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.IndexSearchResponse;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.OnExchangeAssetCoreService;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.OnExchangeIndexCalendarService;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.SearchAssetsRequest;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.SearchAssetsResponse;
import world.willfrog.alphafrogmicro.common.dto.ResponseCode;
import world.willfrog.alphafrogmicro.portfolioservice.exception.BizException;
import world.willfrog.alphafrogmicro.common.tiingo.TiingoTsCodeNormalizer;
import world.willfrog.alphafrogmicro.portfolioservice.ledger.MarketCalendarPolicy;
import world.willfrog.alphafrogmicro.portfolioservice.ledger.QuoteRules;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 按资产类别调用场内、场外和交易日历服务。
 * 场内核心服务把美股资料的类别写成 stock，这里在美股检索结果上改回 us_stock。
 */
@Component
public class RemoteMarketQuoteGateway implements MarketQuotePort {
    private static final Logger log = LoggerFactory.getLogger(RemoteMarketQuoteGateway.class);
    static final String US_NOT_READY = "美股或美股基金行情尚未就绪（尚未上线或数据未就绪），暂不支持登记该标的";
    private static final Set<String> TYPES = Set.of("stock", "etf", "index", "fund", "us_stock", "us_fund");
    private static final String COST_FALLBACK = "COST_FALLBACK";
    private static final String CARRY_FORWARD = "CARRY_FORWARD";
    private static final String EXACT_DATE = "EXACT_DATE";
    private static final LocalDate QUOTE_HISTORY_START = LocalDate.of(1990, 1, 1);
    private static final String ANY_ROW = "%";

    @DubboReference(check = false, lazy = true, timeout = 10000)
    private OnExchangeAssetCoreService core;

    @DubboReference(check = false, lazy = true, timeout = 10000)
    private OnExchangeIndexCalendarService calendars;

    @DubboReference(check = false, lazy = true, timeout = 10000)
    private OffExchangeAssetService funds;

    private final Clock clock;

    public RemoteMarketQuoteGateway() {
        this(Clock.systemUTC());
    }

    RemoteMarketQuoteGateway(OnExchangeAssetCoreService core,
                             OnExchangeIndexCalendarService calendars,
                             OffExchangeAssetService funds,
                             Clock clock) {
        this.core = core;
        this.calendars = calendars;
        this.funds = funds;
        this.clock = clock;
    }

    private RemoteMarketQuoteGateway(Clock clock) {
        this.clock = clock;
    }

    @Override
    public List<AssetHit> search(String keyword, List<String> assetTypes, String marketScope, int limit) {
        return search(keyword, assetTypes, marketScope, limit, false);
    }

    @Override
    public List<AssetHit> search(String keyword, List<String> assetTypes, String marketScope, int limit,
                                 boolean includeNoQuoteIndices) {
        String query = requireText(keyword, "请输入搜索关键字");
        int size = Math.min(Math.max(limit <= 0 ? 20 : limit, 1), 50);
        Set<String> types = normalizeTypes(assetTypes);
        String scope = normalizeScope(marketScope);
        Map<String, AssetHit> hits = new LinkedHashMap<>();
        try {
            if (!"us".equals(scope)) {
                if (types.contains("stock") || types.contains("etf")) {
                    addCoreSearch(hits, query, "cn", types, size);
                }
                if (types.contains("index")) {
                    addIndexSearch(hits, query, size, includeNoQuoteIndices);
                }
                if (types.contains("fund")) {
                    addFundSearch(hits, query, "cn", "fund", "CNY", size);
                }
            }
            if (!"cn".equals(scope)) {
                if (types.contains("us_stock")) {
                    addUsStockSearch(hits, query, size);
                }
                if (types.contains("us_fund")) {
                    addFundSearch(hits, query, "us", "us_fund", "USD", size);
                }
            }
        } catch (RpcException ex) {
            throw unavailable();
        }
        return new ArrayList<>(hits.values()).stream().limit(size).toList();
    }

    @Override
    public DayQuoteView dayQuote(String symbol, String symbolType, LocalDate tradeDate) {
        String code = requireText(symbol, "请填写证券代码");
        String type = normalizeType(symbolType);
        rejectResearchOnly(code);
        try {
            Identity identity = resolveKnown(code, type);
            CalendarState calendar = calendar(type, tradeDate);
            if (isUs(type) && !calendar.recordFound) {
                throw new BizException(ResponseCode.PARAM_ERROR, US_NOT_READY);
            }
            Bar bar = calendar.tradingDay ? barOn(identity.symbol(), type, tradeDate) : null;
            boolean valid = bar != null && bar.validForTrade;
            return new DayQuoteView(
                    calendar.tradingDay,
                    calendar.recordFound,
                    calendar.nearest,
                    valid,
                    bar == null ? null : bar.open,
                    bar == null ? null : bar.high,
                    bar == null ? null : bar.low,
                    bar == null ? null : bar.close,
                    bar == null ? null : bar.unitNav,
                    identity.currency,
                    reasonOf(calendar, bar),
                    messageOf(tradeDate, calendar, bar)
            );
        } catch (RpcException ex) {
            throw unavailable();
        }
    }

    @Override
    public TradableAsset requireTradable(String symbol, String symbolType, LocalDate tradeDate, BigDecimal price) {
        String code = requireText(symbol, "请填写证券代码");
        String type = normalizeType(symbolType);
        rejectResearchOnly(code);
        if (MarketCalendarPolicy.isAfterMarketToday(type, tradeDate, clock)) {
            throw new BizException(ResponseCode.PARAM_ERROR, "不能登记晚于当前市场日期的交易");
        }
        try {
            Identity identity = resolveKnown(code, type);
            ensureListed(identity, tradeDate, type);
            CalendarState calendar = calendar(type, tradeDate);
            if (!calendar.recordFound) {
                if (isUs(type)) {
                    throw new BizException(ResponseCode.PARAM_ERROR, US_NOT_READY);
                }
                throw new BizException(ResponseCode.PARAM_ERROR, "所选日期超出当前交易日历覆盖范围，请检查交易日期");
            }
            if (!calendar.tradingDay) {
                throw new BizException(ResponseCode.PARAM_ERROR, holidayMessage(tradeDate, calendar.nearest));
            }
            Bar bar = barOn(identity.symbol(), type, tradeDate);
            if (bar == null || !bar.pricesPresent) {
                throw new BizException(ResponseCode.PARAM_ERROR, "该标的在所选日期暂无行情或净值数据（可能尚未发布），请更换日期后重试");
            }
            if (bar.suspended) {
                throw new BizException(ResponseCode.PARAM_ERROR, "该标的在所选日期处于停牌或无成交状态，无法登记交易");
            }
            if (isFund(type)) {
                if (!QuoteRules.matchesUnitNav(price, bar.unitNavRaw)) {
                    BigDecimal nav = BigDecimal.valueOf(bar.unitNavRaw).setScale(4, RoundingMode.HALF_UP);
                    throw new BizException(ResponseCode.PARAM_ERROR, "成交价必须等于当日单位净值 " + nav.toPlainString());
                }
            } else if (!QuoteRules.withinRawBand(price, bar.lowRaw, bar.highRaw)) {
                throw new BizException(ResponseCode.PARAM_ERROR,
                        "成交价超出当日未复权价格区间 "
                                + QuoteRules.fromDouble(bar.lowRaw).toPlainString()
                                + " 至 "
                                + QuoteRules.fromDouble(bar.highRaw).toPlainString());
            }
            return new TradableAsset(identity.symbol, type, identity.name, identity.exchange, identity.currency);
        } catch (RpcException ex) {
            throw unavailable();
        }
    }

    @Override
    public PriceMark mark(String symbol, String symbolType, LocalDate asOf, BigDecimal avgCost) {
        BigDecimal cost = avgCost == null ? BigDecimal.ZERO : avgCost;
        String type = symbolType == null ? "" : symbolType.trim();
        String currency = isUs(type) ? "USD" : "CNY";
        if (!TYPES.contains(type)) {
            return fallback(symbol, currency, cost);
        }
        try {
            if (isUs(type) && !ready(type)) {
                return fallback(symbol, currency, cost);
            }
            Identity identity = resolve(symbol, type);
            Bar chosen = latestValid(symbol, type, asOf);
            if (chosen == null) {
                return new PriceMark(cost, null, COST_FALLBACK, identity.name, identity.currency);
            }
            String status = chosen.tradeDate.equals(asOf) ? EXACT_DATE : CARRY_FORWARD;
            BigDecimal price = isFund(type) ? chosen.unitNav : chosen.close;
            return new PriceMark(price, chosen.tradeDate.toString(), status, identity.name, identity.currency);
        } catch (RpcException ex) {
            log.warn("估值取价失败，改按成本价估算。证券代码 {}，类别 {}，原因 {}", symbol, type, ex.getMessage());
            return fallback(symbol, currency, cost);
        } catch (BizException ex) {
            if (ex.getMessage() == null || !ex.getMessage().startsWith("未在【")) {
                throw ex;
            }
            log.warn("估值未找到标的，改按成本价估算。证券代码 {}，类别 {}，原因 {}", symbol, type, ex.getMessage());
            return fallback(symbol, currency, cost);
        }
    }

    @Override
    public LocalDate nearestTradingDayOnOrBefore(String symbolType, LocalDate date) {
        String type = normalizeType(symbolType);
        try {
            CalendarState calendar = calendar(type, date);
            if (!calendar.recordFound) {
                if (isUs(type)) {
                    throw new BizException(ResponseCode.PARAM_ERROR, US_NOT_READY);
                }
                return null;
            }
            if (calendar.tradingDay) {
                return date;
            }
            // calendar() 已经把该日期之前 21 天内最近的交易日算出来了。
            return calendar.nearest == null ? null : LocalDate.parse(calendar.nearest);
        } catch (RpcException ex) {
            throw unavailable();
        }
    }

    @Override
    public TradingDayStatus tradingDayStatus(String symbolType, LocalDate date) {
        String type = normalizeType(symbolType);
        try {
            CalendarState calendar = calendar(type, date);
            if (!calendar.recordFound) {
                return TradingDayStatus.RECORD_MISSING;
            }
            if (calendar.tradingDay) {
                return TradingDayStatus.TRADING;
            }
            if (calendar.nearest == null || calendar.nearest.isBlank()) {
                return TradingDayStatus.NEAREST_MISSING;
            }
            return TradingDayStatus.NOT_TRADING;
        } catch (RpcException ex) {
            return TradingDayStatus.QUERY_FAILED;
        }
    }

    @Override
    public LocalDate tradingWindowStart(String symbolType, LocalDate anchor, int tradingDays) {
        String type = normalizeType(symbolType);
        try {
            String exchange = exchangeWithRecord(type, anchor);
            if (exchange == null) {
                return null;
            }
            LocalDate low = anchor.minusDays(90);
            CalendarTradingDaysCountResponse total = countTradingDays(exchange, type, low, anchor);
            if (total.getTradingDaysCount() <= 0 || total.getFirstTradingDate() <= 0) {
                return null;
            }
            if (total.getTradingDaysCount() < tradingDays) {
                // 日历覆盖不够长，只能回溯到能找到的最早交易日。
                return epochDay(total.getFirstTradingDate(), type);
            }
            // count(d, anchor) 随 d 往后推移单调不增；找最大的 d 使区间内交易日数仍不少于 tradingDays，
            // 这个 d 本身就是从 anchor 往前数的第 tradingDays 个交易日。
            LocalDate best = low;
            LocalDate hi = anchor;
            while (!low.isAfter(hi)) {
                LocalDate mid = low.plusDays(daysBetween(low, hi) / 2);
                if (countTradingDays(exchange, type, mid, anchor).getTradingDaysCount() >= tradingDays) {
                    best = mid;
                    low = mid.plusDays(1);
                } else {
                    hi = mid.minusDays(1);
                }
            }
            return best;
        } catch (RpcException ex) {
            throw unavailable();
        }
    }

    private String exchangeWithRecord(String type, LocalDate date) {
        List<String> exchanges = isUs(type) ? List.of("NYSE", "NASDAQ") : List.of("SSE");
        for (String exchange : exchanges) {
            CalendarTradingDayStatusResponse response = calendars.isTradingDay(CalendarTradingDayStatusRequest.newBuilder()
                    .setExchange(exchange)
                    .setDate(epochDay(date, type))
                    .build());
            if (response.getCalendarRecordFound()) {
                return exchange;
            }
        }
        return null;
    }

    private CalendarTradingDaysCountResponse countTradingDays(String exchange, String type, LocalDate start, LocalDate end) {
        return calendars.getTradingDaysCountByDateRange(
                CalendarTradingDaysCountRequest.newBuilder()
                        .setExchange(exchange)
                        .setStartDate(epochDay(start, type))
                        .setEndDate(epochDay(end, type))
                        .build());
    }

    private static long daysBetween(LocalDate from, LocalDate to) {
        return to.toEpochDay() - from.toEpochDay();
    }

    private void addCoreSearch(Map<String, AssetHit> hits, String query, String scope, Set<String> types, int size) {
        SearchAssetsRequest.Builder request = SearchAssetsRequest.newBuilder()
                .setQuery(query)
                .setMarketScope(scope)
                .setLimit(size);
        if (types.contains("stock")) {
            request.addAssetTypes("stock");
        }
        if (types.contains("etf")) {
            request.addAssetTypes("etf");
        }
        SearchAssetsResponse response = core.searchAssets(request.build());
        for (AssetInfoItem item : response.getItemsList()) {
            if (item.getTsCode().isBlank() || "us_stock".equals(item.getAssetType())) {
                continue;
            }
            String type = item.getAssetType().isBlank() ? "stock" : item.getAssetType();
            if (!types.contains(type)) {
                continue;
            }
            put(hits, new AssetHit(item.getTsCode(), item.getName(), type, item.getExchange(),
                    currencyOr(item.getCurrType(), "CNY"), item.getListStatus(), true));
        }
    }

    private void addUsStockSearch(Map<String, AssetHit> hits, String query, int size) {
        SearchAssetsResponse response = core.searchAssets(SearchAssetsRequest.newBuilder()
                .setQuery(query)
                .setMarketScope("us")
                .addAssetTypes("stock")
                .setLimit(size)
                .build());
        for (AssetInfoItem item : response.getItemsList()) {
            if (!item.getTsCode().toUpperCase(Locale.ROOT).endsWith(".US")) {
                continue;
            }
            put(hits, new AssetHit(item.getTsCode(), item.getName(), "us_stock", item.getExchange(),
                    currencyOr(item.getCurrType(), "USD"), item.getListStatus(), true));
        }
    }

    private void addIndexSearch(Map<String, AssetHit> hits, String query, int size, boolean includeNoQuoteIndices) {
        IndexSearchResponse response = calendars.searchIndices(IndexSearchRequest.newBuilder()
                .setQuery(query)
                .setIncludeNoQuoteIndices(includeNoQuoteIndices)
                .build());
        int kept = 0;
        for (IndexSearchItem item : response.getItemsList()) {
            if (item.getTsCode().isBlank()) {
                continue;
            }
            boolean hasQuote = item.getHasDaily() > 0;
            put(hits, new AssetHit(item.getTsCode(), item.getName(), "index", item.getMarket(), "CNY", "",
                    hasQuote));
            kept++;
            if (kept >= size) {
                return;
            }
        }
    }

    private void addFundSearch(Map<String, AssetHit> hits, String query, String scope, String type, String currency, int size) {
        FundSearchResponse response = funds.searchFunds(FundSearchRequest.newBuilder()
                .setQuery(query)
                .setMarketScope(scope)
                .build());
        int kept = 0;
        for (FundSearchItem item : response.getItemsList()) {
            if (item.getTsCode().isBlank()) {
                continue;
            }
            if ("us".equals(scope) && !item.getTsCode().toUpperCase(Locale.ROOT).endsWith(".US")) {
                continue;
            }
            put(hits, new AssetHit(item.getTsCode(), item.getName(), type, "", currency, "", true));
            kept++;
            if (kept >= size) {
                return;
            }
        }
    }

    private Identity resolve(String symbol, String type) {
        return switch (type) {
            case "stock", "etf" -> resolveListed(symbol, type);
            case "index" -> resolveIndex(symbol);
            case "fund" -> resolveFund(symbol, "cn", "fund", "CNY");
            case "us_stock" -> resolveUsStock(symbol);
            case "us_fund" -> resolveFund(symbol, "us", "us_fund", "USD");
            default -> throw unknownType();
        };
    }

    private Identity resolveListed(String symbol, String type) {
        GetAssetInfoResponse response = core.getAssetInfo(GetAssetInfoRequest.newBuilder()
                .setTsCode(symbol)
                .setAssetType(type)
                .build());
        if (!response.hasItem() || !symbol.equals(response.getItem().getTsCode())) {
            throw missing(type, symbol);
        }
        AssetInfoItem item = response.getItem();
        Long listDate = item.hasListDate()
                ? Long.valueOf(item.getListDate())
                : (item.hasSetupDate() ? Long.valueOf(item.getSetupDate()) : null);
        Long delistDate = item.hasDelistDate() ? Long.valueOf(item.getDelistDate()) : null;
        String currency = "etf".equals(type) ? "CNY" : currencyOr(item.getCurrType(), "CNY");
        return new Identity(item.getTsCode(), blankTo(item.getName(), symbol), item.getExchange(), currency, listDate, delistDate);
    }

    private Identity resolveIndex(String symbol) {
        IndexInfoResponse response = calendars.getIndexInfo(IndexInfoRequest.newBuilder().setTsCode(symbol).build());
        if (!response.hasItem() || !symbol.equals(response.getItem().getTsCode())) {
            throw missing("index", symbol);
        }
        IndexInfoItem item = response.getItem();
        Long listDate = item.hasListDate() && item.getListDate() > 0 ? Long.valueOf((long) item.getListDate()) : null;
        Long expDate = item.hasExpDate() && item.getExpDate() > 0 ? Long.valueOf(item.getExpDate()) : null;
        return new Identity(item.getTsCode(), blankTo(item.getName(), symbol), item.getMarket(), "CNY", listDate, expDate);
    }

    private Identity resolveFund(String symbol, String scope, String type, String defaultCurrency) {
        FundInfoResponse response = funds.getFundInfo(FundInfoRequest.newBuilder()
                .setTsCode(symbol)
                .setMarketScope(scope)
                .build());
        FundInfoItem matched = null;
        for (FundInfoItem item : response.getItemsList()) {
            if (symbol.equals(item.getTsCode())) {
                matched = item;
            }
        }
        if (matched == null) {
            throw missing(type, symbol);
        }
        String currency = matched.hasCurrency() && !matched.getCurrency().isBlank()
                ? matched.getCurrency() : defaultCurrency;
        Long listDate = matched.hasListDate()
                ? Long.valueOf(matched.getListDate())
                : (matched.hasFoundDate() ? Long.valueOf(matched.getFoundDate()) : null);
        Long delistDate = matched.hasDelistDate() ? Long.valueOf(matched.getDelistDate()) : null;
        return new Identity(matched.getTsCode(), blankTo(matched.getName(), symbol),
                matched.hasExchange() ? matched.getExchange() : "", currency, listDate, delistDate);
    }

    private Identity resolveUsStock(String symbol) {
        String expected = TiingoTsCodeNormalizer.normalizeUsEquity(symbol);
        String query = likeLiteral(usTicker(expected));
        int pageSize = 100;
        for (int offset = 0; offset < 1000; offset += pageSize) {
            SearchAssetsResponse response = core.searchAssets(SearchAssetsRequest.newBuilder()
                    .setQuery(query)
                    .setMarketScope("us")
                    .addAssetTypes("stock")
                    .setLimit(pageSize)
                    .setOffset(offset)
                    .build());
            for (AssetInfoItem item : response.getItemsList()) {
                if (expected.equalsIgnoreCase(item.getTsCode()) || symbol.equalsIgnoreCase(item.getTsCode())) {
                    return new Identity(item.getTsCode(), blankTo(item.getName(), symbol), item.getExchange(),
                            currencyOr(item.getCurrType(), "USD"),
                            item.hasListDate() ? Long.valueOf(item.getListDate()) : null,
                            item.hasDelistDate() ? Long.valueOf(item.getDelistDate()) : null);
                }
            }
            if (response.getItemsCount() < pageSize) {
                break;
            }
        }
        throw missing("us_stock", symbol);
    }

    private Identity resolveKnown(String symbol, String type) {
        try {
            return resolve(symbol, type);
        } catch (BizException ex) {
            if (isUs(type) && ex.getMessage() != null && ex.getMessage().startsWith("未在【") && !ready(type)) {
                throw new BizException(ResponseCode.PARAM_ERROR, US_NOT_READY);
            }
            throw ex;
        }
    }

    private CalendarState calendar(String type, LocalDate date) {
        List<String> exchanges = isUs(type) ? List.of("NYSE", "NASDAQ") : List.of("SSE");
        CalendarTradingDayStatusResponse chosen = null;
        for (String exchange : exchanges) {
            CalendarTradingDayStatusResponse response = calendars.isTradingDay(CalendarTradingDayStatusRequest.newBuilder()
                    .setExchange(exchange)
                    .setDate(epochDay(date, type))
                    .build());
            chosen = response;
            if (response.getCalendarRecordFound()) {
                break;
            }
        }
        boolean found = chosen != null && chosen.getCalendarRecordFound();
        boolean trading = chosen != null && chosen.getTradingDay();
        String nearest = null;
        if (found && !trading) {
            LocalDate start = date.minusDays(21);
            LocalDate end = date.minusDays(1);
            if (!end.isBefore(start)) {
                CalendarTradingDaysCountResponse count = calendars.getTradingDaysCountByDateRange(
                        CalendarTradingDaysCountRequest.newBuilder()
                                .setExchange(chosen.getExchange())
                                .setStartDate(epochDay(start, type))
                                .setEndDate(epochDay(end, type))
                                .build());
                if (count.getLastTradingDate() > 0) {
                    nearest = text(count.getLastTradingDate(), type);
                }
            }
        }
        return new CalendarState(found, trading, nearest);
    }

    private Bar barOn(String symbol, String type, LocalDate date) {
        List<Bar> bars = loadBars(symbol, type, date, date);
        return bars.isEmpty() ? null : bars.get(0);
    }

    private Bar latestValid(String symbol, String type, LocalDate asOf) {
        Bar recent = newestValid(loadBars(symbol, type, asOf.minusDays(30), asOf), asOf);
        if (recent != null) {
            return recent;
        }
        LocalDate start = QUOTE_HISTORY_START.isAfter(asOf) ? asOf : QUOTE_HISTORY_START;
        return newestValid(loadBars(symbol, type, start, asOf), asOf);
    }

    private static Bar newestValid(List<Bar> bars, LocalDate asOf) {
        Bar chosen = null;
        for (Bar bar : bars) {
            if (bar.tradeDate.isAfter(asOf) || !bar.validForValue) {
                continue;
            }
            if (chosen == null || bar.tradeDate.isAfter(chosen.tradeDate)) {
                chosen = bar;
            }
        }
        return chosen;
    }

    private List<Bar> loadBars(String symbol, String type, LocalDate start, LocalDate end) {
        long startMillis = epochDay(start, type);
        long endMillis = epochDay(end, type);
        List<Bar> bars = new ArrayList<>();
        if ("index".equals(type)) {
            IndexDailyByTsCodeAndDateRangeResponse response = calendars.getIndexDailyByTsCodeAndDateRange(
                    IndexDailyByTsCodeAndDateRangeRequest.newBuilder()
                            .setTsCode(symbol)
                            .setStartDate(startMillis)
                            .setEndDate(endMillis)
                            .build());
            for (IndexDailyItem item : response.getItemsList()) {
                bars.add(fromIndex(item, type));
            }
            return bars;
        }
        if (isFund(type)) {
            FundNavsResponse response = funds.getFundNavs(FundNavsRequest.newBuilder()
                    .setTsCode(symbol)
                    .setStartDateTimestamp(startMillis)
                    .setEndDateTimestamp(endMillis)
                    .setMarketScope("us_fund".equals(type) ? "us" : "cn")
                    .build());
            for (FundNavItem item : response.getItemsList()) {
                if (!symbol.equals(item.getTsCode())) {
                    continue;
                }
                bars.add(fromNav(item, type));
            }
            return bars;
        }
        String remoteType = "us_stock".equals(type) ? "us_stock" : type;
        GetAssetDailyResponse response = core.getAssetDaily(GetAssetDailyRequest.newBuilder()
                .setTsCode(symbol)
                .setAssetType(remoteType)
                .setStartDate(startMillis)
                .setEndDate(endMillis)
                .build());
        for (AssetDailyItem item : response.getItemsList()) {
            if (!symbol.equals(item.getTsCode())) {
                continue;
            }
            bars.add(fromDaily(item, type));
        }
        return bars;
    }

    private Bar fromDaily(AssetDailyItem item, String type) {
        boolean pricesPresent = item.hasLow() && item.hasHigh() && item.hasClose()
                && item.getLow() > 0 && item.getHigh() >= item.getLow() && item.getClose() > 0;
        boolean suspended = needsVolume(type) && item.hasVol() && item.getVol() <= 0;
        return new Bar(
                epochDay(item.getTradeDate(), type),
                item.hasOpen() ? QuoteRules.fromDouble(item.getOpen()) : null,
                item.hasHigh() ? QuoteRules.fromDouble(item.getHigh()) : null,
                item.hasLow() ? QuoteRules.fromDouble(item.getLow()) : null,
                item.hasClose() ? QuoteRules.fromDouble(item.getClose()) : null,
                null,
                item.hasLow() ? item.getLow() : 0,
                item.hasHigh() ? item.getHigh() : 0,
                0,
                pricesPresent,
                suspended,
                pricesPresent && !suspended,
                item.hasClose() && item.getClose() > 0 && !suspended
        );
    }

    private Bar fromIndex(IndexDailyItem item, String type) {
        boolean pricesPresent = item.hasLow() && item.hasHigh() && item.hasClose()
                && item.getLow() > 0 && item.getHigh() >= item.getLow() && item.getClose() > 0;
        return new Bar(
                epochDay(item.getTradeDate(), type),
                item.hasOpen() ? QuoteRules.fromDouble(item.getOpen()) : null,
                item.hasHigh() ? QuoteRules.fromDouble(item.getHigh()) : null,
                item.hasLow() ? QuoteRules.fromDouble(item.getLow()) : null,
                item.hasClose() ? QuoteRules.fromDouble(item.getClose()) : null,
                null,
                item.hasLow() ? item.getLow() : 0,
                item.hasHigh() ? item.getHigh() : 0,
                0,
                pricesPresent,
                false,
                pricesPresent,
                item.hasClose() && item.getClose() > 0
        );
    }

    private Bar fromNav(FundNavItem item, String type) {
        boolean present = item.hasUnitNav() && item.getUnitNav() > 0;
        BigDecimal nav = present ? BigDecimal.valueOf(item.getUnitNav()).setScale(4, RoundingMode.HALF_UP) : null;
        return new Bar(epochDay(item.getNavDate(), type), null, null, null, null, nav,
                0, 0, item.hasUnitNav() ? item.getUnitNav() : 0,
                present, false, present, present);
    }

    private boolean usStockReady() {
        SearchAssetsResponse response = core.searchAssets(SearchAssetsRequest.newBuilder()
                .setQuery(ANY_ROW)
                .setMarketScope("us")
                .addAssetTypes("stock")
                .setLimit(1)
                .build());
        return response.getItemsCount() > 0;
    }

    private boolean usFundReady() {
        FundSearchResponse response = funds.searchFunds(FundSearchRequest.newBuilder()
                .setQuery(ANY_ROW)
                .setMarketScope("us")
                .build());
        return response.getItemsCount() > 0;
    }

    private boolean ready(String type) {
        return "us_stock".equals(type) ? usStockReady() : usFundReady();
    }

    private static void ensureListed(Identity identity, LocalDate tradeDate, String type) {
        LocalDate listed = marketDate(identity.listDate, type);
        LocalDate delisted = marketDate(identity.delistDate, type);
        if (listed != null && tradeDate.isBefore(listed)) {
            throw new BizException(ResponseCode.PARAM_ERROR, "该标的在所选日期尚未上市/已退市");
        }
        if (delisted != null && tradeDate.isAfter(delisted)) {
            throw new BizException(ResponseCode.PARAM_ERROR, "该标的在所选日期尚未上市/已退市");
        }
    }

    private static LocalDate marketDate(Long millis, String type) {
        if (millis == null || millis <= 0) {
            return null;
        }
        return Instant.ofEpochMilli(millis).atZone(MarketCalendarPolicy.zoneOf(type)).toLocalDate();
    }

    private static void rejectResearchOnly(String symbol) {
        String upper = symbol.toUpperCase(Locale.ROOT);
        if (upper.endsWith(".FX") || upper.endsWith(".CRYPTO")) {
            throw new BizException(ResponseCode.PARAM_ERROR, "外汇与加密货币不能记入自建组合");
        }
    }

    private static Set<String> normalizeTypes(List<String> assetTypes) {
        if (assetTypes == null || assetTypes.isEmpty()) {
            return TYPES;
        }
        java.util.LinkedHashSet<String> selected = new java.util.LinkedHashSet<>();
        for (String raw : assetTypes) {
            if (raw == null || raw.isBlank()) {
                continue;
            }
            for (String part : raw.split(",")) {
                String type = part.trim().toLowerCase(Locale.ROOT);
                if (TYPES.contains(type)) {
                    selected.add(type);
                }
            }
        }
        return selected.isEmpty() ? TYPES : selected;
    }

    private static String normalizeScope(String marketScope) {
        if (marketScope == null || marketScope.isBlank() || "all".equalsIgnoreCase(marketScope)) {
            return "all";
        }
        String scope = marketScope.trim().toLowerCase(Locale.ROOT);
        if ("domestic".equals(scope) || "cn".equals(scope)) {
            return "cn";
        }
        if ("us".equals(scope)) {
            return "us";
        }
        return "all";
    }

    private static String normalizeType(String symbolType) {
        if (symbolType == null || !TYPES.contains(symbolType.trim().toLowerCase(Locale.ROOT))) {
            throw unknownType();
        }
        return symbolType.trim().toLowerCase(Locale.ROOT);
    }

    private static BizException unknownType() {
        return new BizException(ResponseCode.PARAM_ERROR, "资产类别不在可记账范围内");
    }

    private static BizException missing(String type, String symbol) {
        return new BizException(ResponseCode.PARAM_ERROR,
                "未在【" + label(type) + "】中找到代码 " + symbol + "，请核对资产类别与代码");
    }

    private static BizException unavailable() {
        return new BizException(ResponseCode.EXTERNAL_SERVICE_ERROR, "行情服务暂时无法查询，请稍后重试");
    }

    private static String label(String type) {
        return switch (type) {
            case "stock" -> "境内股票";
            case "etf" -> "交易所基金";
            case "index" -> "指数";
            case "fund" -> "境内公募基金";
            case "us_stock" -> "美股";
            case "us_fund" -> "美股基金";
            default -> type;
        };
    }

    private static String holidayMessage(LocalDate date, String nearest) {
        if (nearest == null || nearest.isBlank()) {
            return date + " 为非交易日（休市），请选择开市日";
        }
        return date + " 为非交易日（休市），请选择开市日（如最近交易日 " + nearest + "）";
    }

    private static String reasonOf(CalendarState calendar, Bar bar) {
        if (!calendar.recordFound) {
            return "CALENDAR_MISSING";
        }
        if (!calendar.tradingDay) {
            return "NOT_TRADING_DAY";
        }
        if (bar == null || !bar.pricesPresent) {
            return "NO_QUOTE";
        }
        if (bar.suspended) {
            return "SUSPENDED";
        }
        return "OK";
    }

    private static String messageOf(LocalDate date, CalendarState calendar, Bar bar) {
        if (!calendar.recordFound) {
            return "所选日期超出当前交易日历覆盖范围，请检查交易日期";
        }
        if (!calendar.tradingDay) {
            return holidayMessage(date, calendar.nearest);
        }
        if (bar == null || !bar.pricesPresent) {
            return "该标的在所选日期暂无行情或净值数据（可能尚未发布），请更换日期后重试";
        }
        if (bar.suspended) {
            return "该标的在所选日期处于停牌或无成交状态，无法登记交易";
        }
        return "";
    }

    private static PriceMark fallback(String symbol, String currency, BigDecimal cost) {
        return new PriceMark(cost, null, COST_FALLBACK, symbol, currency);
    }

    private static boolean isUs(String type) {
        return "us_stock".equals(type) || "us_fund".equals(type);
    }

    private static boolean isFund(String type) {
        return "fund".equals(type) || "us_fund".equals(type);
    }

    private static boolean needsVolume(String type) {
        return "stock".equals(type) || "etf".equals(type) || "us_stock".equals(type);
    }

    private static void put(Map<String, AssetHit> hits, AssetHit hit) {
        hits.putIfAbsent(hit.symbolType() + "|" + hit.tsCode(), hit);
    }

    private static String requireText(String value, String message) {
        if (value == null || value.isBlank()) {
            throw new BizException(ResponseCode.PARAM_ERROR, message);
        }
        return value.trim();
    }

    private static String currencyOr(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value;
    }

    private static String blankTo(String value, String fallback) {
        return value == null || value.isBlank() ? fallback : value;
    }

    static String usTicker(String symbol) {
        String upper = symbol.toUpperCase(Locale.ROOT);
        if (upper.endsWith(".US") && upper.length() > 3) {
            return symbol.substring(0, symbol.length() - 3);
        }
        return symbol;
    }

    static String likeLiteral(String value) {
        return value.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_");
    }

    private static long epochDay(LocalDate date, String type) {
        return date.atStartOfDay(MarketCalendarPolicy.zoneOf(type)).toInstant().toEpochMilli();
    }

    private static LocalDate epochDay(long millis, String type) {
        return Instant.ofEpochMilli(millis).atZone(MarketCalendarPolicy.zoneOf(type)).toLocalDate();
    }

    private static String text(long millis, String type) {
        return epochDay(millis, type).toString();
    }

    private record Identity(String symbol, String name, String exchange, String currency, Long listDate, Long delistDate) {
    }

    private record CalendarState(boolean recordFound, boolean tradingDay, String nearest) {
    }

    private record Bar(
            LocalDate tradeDate,
            BigDecimal open,
            BigDecimal high,
            BigDecimal low,
            BigDecimal close,
            BigDecimal unitNav,
            double lowRaw,
            double highRaw,
            double unitNavRaw,
            boolean pricesPresent,
            boolean suspended,
            boolean validForTrade,
            boolean validForValue
    ) {
    }
}
