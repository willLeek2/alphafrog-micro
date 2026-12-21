package world.willfrog.alphafrogmicro.asset.onexchange.dubbo;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.meilisearch.sdk.Index;
import com.meilisearch.sdk.SearchRequest;
import com.meilisearch.sdk.model.SearchResult;
import lombok.extern.slf4j.Slf4j;
import org.apache.dubbo.config.annotation.DubboService;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.AssetDailyItem;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.AssetInfoItem;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.CryptoDailyItem;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.DubboOnExchangeAssetCoreServiceTriple.OnExchangeAssetCoreServiceImplBase;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.EtfAdjFactorItem;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.EtfShareSizeItem;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.FxDailyItem;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.GetAssetDailyRequest;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.GetAssetDailyResponse;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.GetAssetInfoRequest;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.GetAssetInfoResponse;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.GetCryptoDailyRequest;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.GetCryptoDailyResponse;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.GetEtfAdjFactorsRequest;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.GetEtfAdjFactorsResponse;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.GetEtfShareSizesRequest;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.GetEtfShareSizesResponse;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.GetFxDailyRequest;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.GetFxDailyResponse;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.SearchAssetsRequest;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.SearchAssetsResponse;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.TriggerSearchIndexSyncRequest;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.TriggerSearchIndexSyncResponse;
import world.willfrog.alphafrogmicro.asset.onexchange.meili.MeiliClientProvider;
import world.willfrog.alphafrogmicro.asset.onexchange.meili.OnExchangeMeiliSyncCoordinator;
import world.willfrog.alphafrogmicro.asset.onexchange.query.EtfQueryService;
import world.willfrog.alphafrogmicro.asset.onexchange.query.IndexQueryService;
import world.willfrog.alphafrogmicro.asset.onexchange.query.StockQueryService;
import world.willfrog.alphafrogmicro.common.utils.AvailabilityCutoff;
import world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.crypto.CryptoDailyDao;
import world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.fx.FxDailyDao;
import world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.us.UsStockDailyDao;
import world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.us.UsStockInfoDao;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.crypto.CryptoDaily;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.etf.EtfAdjFactor;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.etf.EtfDaily;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.etf.EtfInfo;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.etf.EtfShareSize;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.fx.FxDaily;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.index.IndexInfo;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.quote.Quote;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.stock.StockDaily;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.stock.StockInfo;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.us.UsStockDaily;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.us.UsStockInfo;
import world.willfrog.alphafrogmicro.market.persistence.tiingo.MarketDateMillis;
import world.willfrog.alphafrogmicro.market.persistence.tiingo.TiingoTsCodeNormalizer;

import java.sql.SQLException;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.DoubleConsumer;
import java.util.function.LongConsumer;
import java.util.regex.Pattern;

/**
 * 场内资产核心查询服务（新契约 OnExchangeAssetCoreService）。
 *
 * 股票、指数分别走共享领域接口 StockQueryService / IndexQueryService；
 * ETF 走 EtfQueryService；Tiingo 美股、外汇、加密做只读查询，
 * 六张新表尚未建表时安全返回空，不把缺表错误抛给调用方。
 */
@DubboService
@Service
@Slf4j
public class OnExchangeAssetCoreServiceImpl extends OnExchangeAssetCoreServiceImplBase {

    private static final String ASSET_TYPE_STOCK = "stock";
    private static final String ASSET_TYPE_ETF = "etf";
    private static final String ASSET_TYPE_INDEX = "index";
    private static final String ASSET_TYPE_US_STOCK = "us_stock";
    private static final String ASSET_TYPE_FX = "fx";
    private static final String ASSET_TYPE_CRYPTO = "crypto";

    private static final String MARKET_SCOPE_CN = "cn";
    private static final String MARKET_SCOPE_US = "us";
    private static final String MARKET_SCOPE_ALL = "all";

    private static final String CURRENCY_CNY = "CNY";
    private static final String CURRENCY_USD = "USD";

    private static final String COLUMN_ADJ_FACTOR = "adj_factor";
    private static final String COLUMN_VALUATION = "valuation";
    private static final String COLUMN_SHARE_TURNOVER = "share_turnover";
    private static final String COLUMN_DIV_CASH = "div_cash";
    private static final String COLUMN_SPLIT_FACTOR = "split_factor";

    private static final String PRICE_MODE_RAW = "raw_ohlc";
    private static final String PRICE_MODE_ADJUSTED = "adjusted";

    private static final String US_STOCKS_INDEX = "us_stocks";
    private static final String SQL_LIST_QUERY = "%";

    private static final int DEFAULT_SEARCH_LIMIT = 20;
    private static final int MAX_SEARCH_LIMIT = 100;

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();

    private final StockQueryService stockQueryService;
    private final IndexQueryService indexQueryService;
    private final EtfQueryService etfQueryService;
    private final UsStockInfoDao usStockInfoDao;
    private final UsStockDailyDao usStockDailyDao;
    private final FxDailyDao fxDailyDao;
    private final CryptoDailyDao cryptoDailyDao;
    private final MeiliClientProvider meiliClientProvider;
    private final OnExchangeMeiliSyncCoordinator meiliSyncCoordinator;

    public OnExchangeAssetCoreServiceImpl(StockQueryService stockQueryService,
                                          IndexQueryService indexQueryService,
                                          EtfQueryService etfQueryService,
                                          UsStockInfoDao usStockInfoDao,
                                          UsStockDailyDao usStockDailyDao,
                                          FxDailyDao fxDailyDao,
                                          CryptoDailyDao cryptoDailyDao,
                                          MeiliClientProvider meiliClientProvider,
                                          OnExchangeMeiliSyncCoordinator meiliSyncCoordinator) {
        this.stockQueryService = stockQueryService;
        this.indexQueryService = indexQueryService;
        this.etfQueryService = etfQueryService;
        this.usStockInfoDao = usStockInfoDao;
        this.usStockDailyDao = usStockDailyDao;
        this.fxDailyDao = fxDailyDao;
        this.cryptoDailyDao = cryptoDailyDao;
        this.meiliClientProvider = meiliClientProvider;
        this.meiliSyncCoordinator = meiliSyncCoordinator;
    }

    @Override
    public GetAssetInfoResponse getAssetInfo(GetAssetInfoRequest request) {
        String tsCode = trimToEmpty(request.getTsCode());
        if (tsCode.isEmpty()) {
            return GetAssetInfoResponse.newBuilder().build();
        }
        String assetType = normalizeAssetType(request.getAssetType());
        if (assetType.isEmpty()) {
            assetType = inferInfoAssetType(tsCode, request.getMarketScope());
        }
        tsCode = normalizeIncomingTsCode(tsCode, assetType, request.getMarketScope());
        if (assetType.isEmpty()) {
            assetType = inferInfoAssetType(tsCode, request.getMarketScope());
        }
        if (assetType.isEmpty()) {
            return getAssetInfoWithInferredType(tsCode);
        }

        AssetInfoItem item = null;
        if (ASSET_TYPE_STOCK.equals(assetType)) {
            if (isUsStockCode(tsCode) || MARKET_SCOPE_US.equals(normalizeMarketScope(request.getMarketScope()))) {
                item = loadUsStockInfoItem(tsCode);
            } else {
                List<StockInfo> stockInfos = stockQueryService.findStockInfoByTsCode(tsCode);
                if (stockInfos != null && !stockInfos.isEmpty()) {
                    item = toStockInfoItem(stockInfos.get(0), true);
                }
            }
        } else if (ASSET_TYPE_US_STOCK.equals(assetType)) {
            item = loadUsStockInfoItem(tsCode);
        } else if (ASSET_TYPE_ETF.equals(assetType)) {
            EtfInfo etfInfo = etfQueryService.findEtfInfoByTsCode(tsCode);
            if (etfInfo != null) {
                item = toEtfInfoItem(etfInfo);
            }
        } else if (ASSET_TYPE_INDEX.equals(assetType)) {
            IndexInfo indexInfo = indexQueryService.findIndexInfoByTsCode(tsCode);
            if (indexInfo != null) {
                item = toIndexInfoItem(indexInfo);
            }
        } else if (ASSET_TYPE_FX.equals(assetType)) {
            item = loadFxInfoItem(tsCode);
        } else if (ASSET_TYPE_CRYPTO.equals(assetType)) {
            item = loadCryptoInfoItem(tsCode);
        }

        if (item == null) {
            return GetAssetInfoResponse.newBuilder().build();
        }
        return GetAssetInfoResponse.newBuilder().setItem(item).build();
    }

    /**
     * assetType 为空时按代码与各表实际数据判断：
     * 先看 ETF（旧实现同样是 .OF/.SH/.SZ 先查 ETF），再看股票，最后看指数。
     */
    private GetAssetInfoResponse getAssetInfoWithInferredType(String tsCode) {
        String upperTsCode = tsCode.toUpperCase(Locale.ROOT);
        if (upperTsCode.endsWith(".OF") || upperTsCode.endsWith(".SH") || upperTsCode.endsWith(".SZ")) {
            EtfInfo etfInfo = etfQueryService.findEtfInfoByTsCode(tsCode);
            if (etfInfo != null) {
                return GetAssetInfoResponse.newBuilder().setItem(toEtfInfoItem(etfInfo)).build();
            }
        }
        List<StockInfo> stockInfos = stockQueryService.findStockInfoByTsCode(tsCode);
        if (stockInfos != null && !stockInfos.isEmpty()) {
            return GetAssetInfoResponse.newBuilder().setItem(toStockInfoItem(stockInfos.get(0), true)).build();
        }
        IndexInfo indexInfo = indexQueryService.findIndexInfoByTsCode(tsCode);
        if (indexInfo != null) {
            return GetAssetInfoResponse.newBuilder().setItem(toIndexInfoItem(indexInfo)).build();
        }
        if (TiingoTsCodeNormalizer.looksLikeUsEquitySymbol(tsCode)) {
            AssetInfoItem usItem = loadUsStockInfoItem(TiingoTsCodeNormalizer.normalizeUsEquity(tsCode));
            if (usItem != null) {
                return GetAssetInfoResponse.newBuilder().setItem(usItem).build();
            }
        }
        return GetAssetInfoResponse.newBuilder().build();
    }

    @Override
    public SearchAssetsResponse searchAssets(SearchAssetsRequest request) {
        String query = trimToEmpty(request.getQuery());
        String marketScope = normalizeMarketScope(request.getMarketScope());
        boolean sqlListQuery = query.isEmpty() || SQL_LIST_QUERY.equals(query);
        if (query.isEmpty() && MARKET_SCOPE_CN.equals(marketScope)) {
            return SearchAssetsResponse.newBuilder().build();
        }
        Set<String> assetTypes = normalizeAssetTypes(request.getAssetTypesList());
        if (assetTypes.isEmpty()) {
            // 契约默认值：stock + etf；指数检索走 OnExchangeIndexCalendarService
            assetTypes.add(ASSET_TYPE_STOCK);
            assetTypes.add(ASSET_TYPE_ETF);
        }
        int limit = normalizeSearchLimit(request.getLimit());
        int offset = Math.max(0, request.getOffset());
        int fetchLimit = offset + limit;

        List<AssetInfoItem> collected = new ArrayList<>();
        Set<String> seenKeys = new HashSet<>();

        if (!MARKET_SCOPE_US.equals(marketScope) && !query.isEmpty()) {
            if (assetTypes.contains(ASSET_TYPE_STOCK)) {
                List<StockInfo> stockInfos = stockQueryService.searchStocks(query, fetchLimit);
                if (stockInfos != null) {
                    for (StockInfo stockInfo : stockInfos) {
                        appendIfNew(collected, seenKeys, toStockInfoItem(stockInfo, false));
                    }
                }
            }
            if (assetTypes.contains(ASSET_TYPE_ETF)) {
                List<EtfInfo> etfInfos = etfQueryService.searchEtfs(query, fetchLimit);
                if (etfInfos != null) {
                    for (EtfInfo etfInfo : etfInfos) {
                        appendIfNew(collected, seenKeys, toEtfInfoItem(etfInfo));
                    }
                }
            }
        }

        if (!MARKET_SCOPE_CN.equals(marketScope) && includesUsStockSearch(assetTypes)) {
            addUsStockSearchResults(collected, seenKeys, query, sqlListQuery, fetchLimit);
        }

        SearchAssetsResponse.Builder response = SearchAssetsResponse.newBuilder();
        for (int i = offset; i < collected.size() && response.getItemsCount() < limit; i++) {
            response.addItems(collected.get(i));
        }
        return response.build();
    }

    private boolean includesUsStockSearch(Set<String> assetTypes) {
        return assetTypes.contains(ASSET_TYPE_STOCK) || assetTypes.contains(ASSET_TYPE_US_STOCK);
    }

    private void addUsStockSearchResults(List<AssetInfoItem> collected,
                                         Set<String> seenKeys,
                                         String query,
                                         boolean sqlListQuery,
                                         int limit) {
        try {
            if (sqlListQuery) {
                List<UsStockInfo> rows = usStockInfoDao.getAll(0, limit);
                appendUsStockRows(collected, seenKeys, rows);
                return;
            }
            List<UsStockInfo> meiliHits = searchUsStocksFromMeili(query, limit);
            if (meiliHits != null && !meiliHits.isEmpty()) {
                appendUsStockRows(collected, seenKeys, meiliHits);
                return;
            }
            String normalized = normalizeUsQuery(query);
            UsStockInfo byTsCode = usStockInfoDao.getByTsCode(normalized);
            if (byTsCode == null && !normalized.equals(query)) {
                byTsCode = usStockInfoDao.getByTsCode(query);
            }
            if (byTsCode != null) {
                appendIfNew(collected, seenKeys, toUsStockInfoItem(byTsCode));
                return;
            }
            UsStockInfo byTicker = usStockInfoDao.getByTicker(TiingoTsCodeNormalizer.toTiingoUsTicker(normalized));
            if (byTicker == null) {
                byTicker = usStockInfoDao.getByTicker(query);
            }
            if (byTicker != null) {
                appendIfNew(collected, seenKeys, toUsStockInfoItem(byTicker));
            }
        } catch (DataAccessException e) {
            if (isMissingTable(e)) {
                log.warn("Tiingo 美股信息表尚未建表，marketScope=us/all 的检索返回空: {}", e.getMessage());
                return;
            }
            throw e;
        }
    }

    private void appendUsStockRows(List<AssetInfoItem> collected,
                                   Set<String> seenKeys,
                                   List<UsStockInfo> rows) {
        if (rows == null) {
            return;
        }
        for (UsStockInfo row : rows) {
            appendIfNew(collected, seenKeys, toUsStockInfoItem(row));
        }
    }

    /**
     * 美股关键词走 {@code us_stocks} 主查；引擎零条或未启用时由调用方做 ts_code/ticker 精确兜底。
     */
    private List<UsStockInfo> searchUsStocksFromMeili(String query, int limit) {
        if (!meiliClientProvider.enabled()) {
            return List.of();
        }
        try {
            Index index = meiliClientProvider.getClient().index(US_STOCKS_INDEX);
            SearchResult searchResult = (SearchResult) index.search(
                    SearchRequest.builder().q(query).limit(limit).build());
            List<UsStockInfo> hits = new ArrayList<>();
            if (searchResult.getHits() == null) {
                return hits;
            }
            for (Object hitObj : searchResult.getHits()) {
                if (hitObj instanceof Map<?, ?> hit) {
                    UsStockInfo stock = usStockInfoFromMeiliHit(hit);
                    if (stock.getTsCode() != null && !stock.getTsCode().isBlank()) {
                        hits.add(stock);
                    }
                }
            }
            return hits;
        } catch (Exception e) {
            log.warn("MeiliSearch 美股检索失败，回退 ts_code/ticker 精确查询: query={}", query, e);
            return List.of();
        }
    }

    private UsStockInfo usStockInfoFromMeiliHit(Map<?, ?> hit) {
        UsStockInfo stock = new UsStockInfo();
        stock.setTsCode(stringValue(hit.get("ts_code")));
        String ticker = stringValue(hit.get("ticker"));
        stock.setTicker(ticker.isEmpty() ? stringValue(hit.get("symbol")) : ticker);
        stock.setName(stringValue(hit.get("name")));
        stock.setExchangeCode(stringValue(hit.get("exchange_code")));
        stock.setPriceCurrency(stringValue(hit.get("price_currency")));
        stock.setDescription(stringValue(hit.get("description")));
        stock.setAssetType(stringValue(hit.get("asset_type")));
        Object isActive = hit.get("is_active");
        if (isActive instanceof Boolean active) {
            stock.setIsActive(active);
        }
        return stock;
    }

    private void appendIfNew(List<AssetInfoItem> collected, Set<String> seenKeys, AssetInfoItem item) {
        if (item == null) {
            return;
        }
        String key = item.getAssetType() + "|" + item.getTsCode();
        if (seenKeys.add(key)) {
            collected.add(item);
        }
    }

    @Override
    public GetAssetDailyResponse getAssetDaily(GetAssetDailyRequest request) {
        OffsetDateTime cutoff = AvailabilityCutoff.resolve(
                request.getDecisionTime(), request.getAvailableBefore());
        String tsCode = trimToEmpty(request.getTsCode());
        if (tsCode.isEmpty()) {
            return GetAssetDailyResponse.newBuilder().build();
        }
        String assetType = normalizeDailyAssetType(request.getAssetType());
        if (assetType.isEmpty()) {
            assetType = inferDailyAssetType(tsCode);
        }
        tsCode = normalizeIncomingTsCode(tsCode, assetType, "");
        if (assetType.isEmpty()) {
            assetType = inferDailyAssetType(tsCode);
        }
        Set<String> includeColumns = normalizeColumns(request.getIncludeColumnsList());
        String priceMode = normalizePriceMode(request.getPriceMode());

        GetAssetDailyResponse.Builder response = GetAssetDailyResponse.newBuilder();
        if (ASSET_TYPE_STOCK.equals(assetType)) {
            List<StockDaily> rows = stockQueryService.getStockDailyByTsCodeAndDateRange(
                    tsCode, request.getStartDate(), request.getEndDate());
            if (rows != null) {
                for (StockDaily row : rows) {
                    if (row != null) {
                        response.addItems(toStockDailyItem(row, includeColumns));
                    }
                }
            }
        } else if (ASSET_TYPE_ETF.equals(assetType)) {
            List<EtfDaily> rows = etfQueryService.getEtfDailyByTsCodeAndDateRange(
                    tsCode, request.getStartDate(), request.getEndDate());
            if (rows != null) {
                for (EtfDaily row : rows) {
                    if (row != null && visibleByWrittenAt(cutoff, row.getWrittenAt())) {
                        response.addItems(toEtfDailyItem(row));
                    }
                }
            }
        } else if (ASSET_TYPE_US_STOCK.equals(assetType)) {
            List<UsStockDaily> rows = loadUsStockDaily(tsCode, request.getStartDate(), request.getEndDate());
            for (UsStockDaily row : rows) {
                if (row != null) {
                    response.addItems(toUsStockDailyItem(row, includeColumns, priceMode));
                }
            }
        } else if (ASSET_TYPE_FX.equals(assetType)) {
            List<FxDaily> rows = loadFxDaily(tsCode, request.getStartDate(), request.getEndDate());
            for (FxDaily row : rows) {
                if (row != null) {
                    response.addItems(toFxAssetDailyItem(row));
                }
            }
        } else if (ASSET_TYPE_CRYPTO.equals(assetType)) {
            List<CryptoDaily> rows = loadCryptoDaily(tsCode, request.getStartDate(), request.getEndDate());
            for (CryptoDaily row : rows) {
                if (row != null) {
                    response.addItems(toCryptoAssetDailyItem(row));
                }
            }
        }
        return response.build();
    }

    private String inferDailyAssetType(String tsCode) {
        String upperTsCode = tsCode.toUpperCase(Locale.ROOT);
        if (upperTsCode.endsWith(".US") || TiingoTsCodeNormalizer.looksLikeUsEquitySymbol(tsCode)) {
            return ASSET_TYPE_US_STOCK;
        }
        if (upperTsCode.endsWith(".FX")) {
            return ASSET_TYPE_FX;
        }
        if (upperTsCode.endsWith(".CRYPTO")) {
            return ASSET_TYPE_CRYPTO;
        }
        EtfInfo etfInfo = etfQueryService.findEtfInfoByTsCode(tsCode);
        return etfInfo != null ? ASSET_TYPE_ETF : ASSET_TYPE_STOCK;
    }

    @Override
    public GetEtfAdjFactorsResponse getEtfAdjFactors(GetEtfAdjFactorsRequest request) {
        OffsetDateTime cutoff = AvailabilityCutoff.resolve(
                request.getDecisionTime(), request.getAvailableBefore());
        String tsCode = trimToEmpty(request.getTsCode());
        GetEtfAdjFactorsResponse.Builder response = GetEtfAdjFactorsResponse.newBuilder();
        if (tsCode.isEmpty()) {
            return response.build();
        }
        List<EtfAdjFactor> rows = etfQueryService.getEtfAdjFactorsByTsCodeAndDateRange(
                tsCode, request.getStartDate(), request.getEndDate());
        if (rows == null) {
            return response.build();
        }
        for (EtfAdjFactor row : rows) {
            if (row == null || !visibleByWrittenAt(cutoff, row.getWrittenAt())) {
                continue;
            }
            EtfAdjFactorItem.Builder item = EtfAdjFactorItem.newBuilder()
                    .setTsCode(nullToEmpty(row.getTsCode()));
            AvailabilityCutoff.setWrittenAtIfPresent(item::setWrittenAt, row.getWrittenAt());
            item.setCreatedAt(AvailabilityCutoff.formatShanghai(row.getCreatedAt()));
            setLongIfPresent(item::setTradeDate, row.getTradeDate());
            setDoubleIfPresent(item::setAdjFactor, row.getAdjFactor());
            if (row.getDataRevision() != null) {
                item.setDataRevision(row.getDataRevision());
            }
            response.addItems(item.build());
        }
        return response.build();
    }

    @Override
    public GetEtfShareSizesResponse getEtfShareSizes(GetEtfShareSizesRequest request) {
        String tsCode = trimToEmpty(request.getTsCode());
        GetEtfShareSizesResponse.Builder response = GetEtfShareSizesResponse.newBuilder();
        if (tsCode.isEmpty()) {
            return response.build();
        }
        List<EtfShareSize> rows = etfQueryService.getEtfShareSizesByTsCodeAndDateRange(
                tsCode, request.getStartDate(), request.getEndDate());
        if (rows == null) {
            return response.build();
        }
        for (EtfShareSize row : rows) {
            if (row == null) {
                continue;
            }
            EtfShareSizeItem.Builder item = EtfShareSizeItem.newBuilder()
                    .setTsCode(nullToEmpty(row.getTsCode()));
            setLongIfPresent(item::setTradeDate, row.getTradeDate());
            setStringIfPresent(item::setEtfName, row.getEtfName());
            setDoubleIfPresent(item::setTotalShare, row.getTotalShare());
            setDoubleIfPresent(item::setTotalSize, row.getTotalSize());
            setDoubleIfPresent(item::setNav, row.getNav());
            setDoubleIfPresent(item::setClose, row.getClose());
            setStringIfPresent(item::setExchange, row.getExchange());
            setStringIfPresent(item::setExtended, row.getExtended());
            response.addItems(item.build());
        }
        return response.build();
    }

    @Override
    public GetFxDailyResponse getFxDaily(GetFxDailyRequest request) {
        String tsCode = TiingoTsCodeNormalizer.normalizeFx(trimToEmpty(request.getTsCode()));
        GetFxDailyResponse.Builder response = GetFxDailyResponse.newBuilder();
        if (tsCode.isEmpty()) {
            return response.build();
        }
        List<FxDaily> rows = loadFxDaily(tsCode, request.getStartDate(), request.getEndDate());
        for (FxDaily row : rows) {
            if (row == null) {
                continue;
            }
            FxDailyItem.Builder item = FxDailyItem.newBuilder()
                    .setTsCode(nullToEmpty(row.getTsCode()));
            setUtcTradeDate(item::setTradeDate, row.getTradeDate());
            setDoubleIfPresent(item::setOpen, row.getOpen());
            setDoubleIfPresent(item::setHigh, row.getHigh());
            setDoubleIfPresent(item::setLow, row.getLow());
            setDoubleIfPresent(item::setClose, row.getClose());
            response.addItems(item.build());
        }
        return response.build();
    }

    @Override
    public GetCryptoDailyResponse getCryptoDaily(GetCryptoDailyRequest request) {
        String tsCode = TiingoTsCodeNormalizer.normalizeCrypto(trimToEmpty(request.getTsCode()));
        GetCryptoDailyResponse.Builder response = GetCryptoDailyResponse.newBuilder();
        if (tsCode.isEmpty()) {
            return response.build();
        }
        List<CryptoDaily> rows = loadCryptoDaily(tsCode, request.getStartDate(), request.getEndDate());
        for (CryptoDaily row : rows) {
            if (row == null) {
                continue;
            }
            CryptoDailyItem.Builder item = CryptoDailyItem.newBuilder()
                    .setTsCode(nullToEmpty(row.getTsCode()));
            setUtcTradeDate(item::setTradeDate, row.getTradeDate());
            setDoubleIfPresent(item::setOpen, row.getOpen());
            setDoubleIfPresent(item::setHigh, row.getHigh());
            setDoubleIfPresent(item::setLow, row.getLow());
            setDoubleIfPresent(item::setClose, row.getClose());
            setDoubleIfPresent(item::setVolume, row.getVolume());
            response.addItems(item.build());
        }
        return response.build();
    }

    @Override
    public TriggerSearchIndexSyncResponse triggerUsStocksIndexSync(TriggerSearchIndexSyncRequest request) {
        OnExchangeMeiliSyncCoordinator.SyncTriggerResult result =
                meiliSyncCoordinator.triggerUsStocksFullSyncDetailed();
        TriggerSearchIndexSyncResponse.Builder response = TriggerSearchIndexSyncResponse.newBuilder()
                .setAccepted(result.accepted());
        if (!result.accepted()) {
            response.setReason(result.reason() == null ? "us_stocks sync was not started" : result.reason());
        }
        return response.build();
    }

    // ========== 缺表保护的日线加载 ==========

    private List<UsStockDaily> loadUsStockDaily(String tsCode, long startDate, long endDate) {
        try {
            List<UsStockDaily> rows = usStockDailyDao.getByTsCodeAndDateRange(
                    tsCode,
                    MarketDateMillis.toNewYorkLocalDate(startDate),
                    MarketDateMillis.toNewYorkLocalDate(endDate));
            return rows == null ? List.of() : rows;
        } catch (DataAccessException e) {
            if (isMissingTable(e)) {
                log.warn("Tiingo 美股日线表尚未建表，返回空: {}", e.getMessage());
                return List.of();
            }
            throw e;
        }
    }

    private List<FxDaily> loadFxDaily(String tsCode, long startDate, long endDate) {
        try {
            List<FxDaily> rows = fxDailyDao.getByTsCodeAndDateRange(
                    tsCode,
                    MarketDateMillis.toUtcLocalDate(startDate),
                    MarketDateMillis.toUtcLocalDate(endDate));
            return rows == null ? List.of() : rows;
        } catch (DataAccessException e) {
            if (isMissingTable(e)) {
                log.warn("Tiingo 外汇日线表尚未建表，返回空: {}", e.getMessage());
                return List.of();
            }
            throw e;
        }
    }

    private List<CryptoDaily> loadCryptoDaily(String tsCode, long startDate, long endDate) {
        try {
            List<CryptoDaily> rows = cryptoDailyDao.getByTsCodeAndDateRange(
                    tsCode,
                    MarketDateMillis.toUtcLocalDate(startDate),
                    MarketDateMillis.toUtcLocalDate(endDate));
            return rows == null ? List.of() : rows;
        } catch (DataAccessException e) {
            if (isMissingTable(e)) {
                log.warn("Tiingo 加密货币日线表尚未建表，返回空: {}", e.getMessage());
                return List.of();
            }
            throw e;
        }
    }

    private AssetInfoItem loadUsStockInfoItem(String tsCode) {
        try {
            UsStockInfo row = usStockInfoDao.getByTsCode(tsCode);
            return row == null ? null : toUsStockInfoItem(row);
        } catch (DataAccessException e) {
            if (isMissingTable(e)) {
                log.warn("Tiingo 美股信息表尚未建表，返回空: {}", e.getMessage());
                return null;
            }
            throw e;
        }
    }

    private AssetInfoItem loadFxInfoItem(String tsCode) {
        try {
            List<FxDaily> rows = fxDailyDao.getLatestByTsCode(tsCode, 1);
            if (rows == null || rows.isEmpty() || rows.get(0) == null) {
                return null;
            }
            return toFxInfoItem(rows.get(0));
        } catch (DataAccessException e) {
            if (isMissingTable(e)) {
                log.warn("Tiingo 外汇日线表尚未建表，返回空: {}", e.getMessage());
                return null;
            }
            throw e;
        }
    }

    private AssetInfoItem loadCryptoInfoItem(String tsCode) {
        try {
            List<CryptoDaily> rows = cryptoDailyDao.getLatestByTsCode(tsCode, 1);
            if (rows == null || rows.isEmpty() || rows.get(0) == null) {
                return null;
            }
            return toCryptoInfoItem(rows.get(0));
        } catch (DataAccessException e) {
            if (isMissingTable(e)) {
                log.warn("Tiingo 加密货币日线表尚未建表，返回空: {}", e.getMessage());
                return null;
            }
            throw e;
        }
    }

    // ========== 实体到 proto 的映射 ==========

    private AssetInfoItem toStockInfoItem(StockInfo stock, boolean loadDedicatedDelist) {
        AssetInfoItem.Builder item = AssetInfoItem.newBuilder()
                .setAssetType(ASSET_TYPE_STOCK)
                .setTsCode(nullToEmpty(stock.getTsCode()))
                .setName(nullToEmpty(stock.getName()));
        setStringIfPresent(item::setSymbol, stock.getSymbol());
        setStringIfPresent(item::setFullName, stock.getFullName());
        setStringIfPresent(item::setEnName, stock.getEnName());
        setStringIfPresent(item::setCnspell, stock.getCnspell());
        setStringIfPresent(item::setArea, stock.getArea());
        setStringIfPresent(item::setIndustry, stock.getIndustry());
        setStringIfPresent(item::setMarket, stock.getMarket());
        setStringIfPresent(item::setExchange, stock.getExchange());
        setStringIfPresent(item::setCurrType, stock.getCurrType());
        setStringIfPresent(item::setListStatus, stock.getListStatus());
        setLongIfPresent(item::setListDate, stock.getListDate());
        Long delistDate = loadDedicatedDelist
                ? AvailabilityCutoff.positiveDedicated(
                        stockQueryService.getEarliestPositiveDelistDate(stock.getTsCode()))
                : AvailabilityCutoff.positiveDedicated(stock.getDelistDate());
        setLongIfPresent(item::setDelistDate, delistDate);
        setStringIfPresent(item::setIsHs, stock.getIsHs());
        setStringIfPresent(item::setActName, stock.getActName());
        setStringIfPresent(item::setActEntType, stock.getActEntType());
        return item.build();
    }

    private AssetInfoItem toEtfInfoItem(EtfInfo etf) {
        AssetInfoItem.Builder item = AssetInfoItem.newBuilder()
                .setAssetType(ASSET_TYPE_ETF)
                .setTsCode(nullToEmpty(etf.getTsCode()))
                .setName(nullToEmpty(etf.getName()));
        // ETF 信息表没有 symbol 列，代码点号前的部分就是交易所内的 6 位代码
        setStringIfPresent(item::setSymbol, extractSymbol(etf.getTsCode()));
        setStringIfPresent(item::setFullName, etf.getFullName());
        setStringIfPresent(item::setExchange, etf.getExchange());
        setStringIfPresent(item::setListStatus, etf.getListStatus());
        setStringIfPresent(item::setMgrName, etf.getMgrName());
        setStringIfPresent(item::setEtfType, etf.getEtfType());
        setStringIfPresent(item::setIndexCode, etf.getIndexCode());
        setStringIfPresent(item::setIndexName, etf.getIndexName());
        setLongIfPresent(item::setListDate, etf.getListDate());
        setLongIfPresent(item::setSetupDate, etf.getSetupDate());
        setStringIfPresent(item::setExtended, etf.getExtended());
        return item.build();
    }

    private AssetInfoItem toIndexInfoItem(IndexInfo index) {
        AssetInfoItem.Builder item = AssetInfoItem.newBuilder()
                .setAssetType(ASSET_TYPE_INDEX)
                .setTsCode(nullToEmpty(index.getTsCode()))
                .setName(nullToEmpty(index.getName()));
        setStringIfPresent(item::setFullName, index.getFullName());
        setStringIfPresent(item::setMarket, index.getMarket());
        setStringIfPresent(item::setPublisher, index.getPublisher());
        setStringIfPresent(item::setIndexType, index.getIndexType());
        setStringIfPresent(item::setCategory, index.getCategory());
        setLongIfPresent(item::setBaseDate, index.getBaseDate());
        setDoubleIfPresent(item::setBasePoint, index.getBasePoint());
        setLongIfPresent(item::setListDate, index.getListDate());
        setStringIfPresent(item::setWeightRule, index.getWeightRule());
        setStringIfPresent(item::setDescription, index.getDesc());
        setLongIfPresent(item::setExpDate, index.getExpDate());
        return item.build();
    }

    private AssetInfoItem toUsStockInfoItem(UsStockInfo stock) {
        AssetInfoItem.Builder item = AssetInfoItem.newBuilder()
                .setAssetType(ASSET_TYPE_STOCK)
                .setTsCode(nullToEmpty(stock.getTsCode()))
                .setName(nullToEmpty(stock.getName()));
        setStringIfPresent(item::setSymbol, stock.getTicker());
        setStringIfPresent(item::setExchange, stock.getExchangeCode());
        setStringIfPresent(item::setCurrType, stock.getPriceCurrency());
        setStringIfPresent(item::setDescription, stock.getDescription());
        if (stock.getStartDate() != null) {
            item.setListDate(MarketDateMillis.toNewYorkEpochMilli(stock.getStartDate()));
        }
        setStringIfPresent(item::setExtended, usStockExtendedJson(stock));
        return item.build();
    }

    private AssetInfoItem toFxInfoItem(FxDaily row) {
        AssetInfoItem.Builder item = AssetInfoItem.newBuilder()
                .setAssetType(ASSET_TYPE_FX)
                .setTsCode(nullToEmpty(row.getTsCode()));
        setStringIfPresent(item::setSymbol, row.getTicker());
        setStringIfPresent(item::setName, row.getTicker());
        return item.build();
    }

    private AssetInfoItem toCryptoInfoItem(CryptoDaily row) {
        AssetInfoItem.Builder item = AssetInfoItem.newBuilder()
                .setAssetType(ASSET_TYPE_CRYPTO)
                .setTsCode(nullToEmpty(row.getTsCode()));
        setStringIfPresent(item::setSymbol, row.getTicker());
        setStringIfPresent(item::setName, row.getTicker());
        setStringIfPresent(item::setCurrType, row.getQuoteCurrency());
        return item.build();
    }

    private String usStockExtendedJson(UsStockInfo stock) {
        Map<String, String> extra = new LinkedHashMap<>();
        if (stock.getPermaTicker() != null && !stock.getPermaTicker().isBlank()) {
            extra.put("perma_ticker", stock.getPermaTicker());
        }
        if (stock.getOpenFigi() != null && !stock.getOpenFigi().isBlank()) {
            extra.put("open_figi", stock.getOpenFigi());
        }
        if (extra.isEmpty()) {
            return null;
        }
        try {
            return OBJECT_MAPPER.writeValueAsString(extra);
        } catch (JsonProcessingException e) {
            log.warn("序列化美股 extended JSON 失败, tsCode={}", stock.getTsCode(), e);
            return null;
        }
    }

    private AssetDailyItem toStockDailyItem(StockDaily row, Set<String> includeColumns) {
        AssetDailyItem.Builder item = AssetDailyItem.newBuilder()
                .setAssetType(ASSET_TYPE_STOCK)
                .setTsCode(nullToEmpty(row.getTsCode()))
                .setCurrency(CURRENCY_CNY);
        fillQuoteColumns(item, row);
        boolean hasOhlc = row.getOpen() != null && row.getHigh() != null
                && row.getLow() != null && row.getClose() != null;
        item.setHasOhlc(hasOhlc);
        if (includeColumns.contains(COLUMN_ADJ_FACTOR)) {
            setDoubleIfPresent(item::setAdjFactor, row.getAdjFactor());
        }
        if (includeColumns.contains(COLUMN_VALUATION)) {
            setStringIfPresent(item::setValuation, row.getValuation());
        }
        if (includeColumns.contains(COLUMN_SHARE_TURNOVER)) {
            setStringIfPresent(item::setShareTurnover, row.getShareTurnover());
        }
        applyWrittenFields(item, row.getWrittenAt(), row.getDataRevision(), row.getCreatedAt());
        return item.build();
    }

    private AssetDailyItem toEtfDailyItem(EtfDaily row) {
        AssetDailyItem.Builder item = AssetDailyItem.newBuilder()
                .setAssetType(ASSET_TYPE_ETF)
                .setTsCode(nullToEmpty(row.getTsCode()))
                .setCurrency(CURRENCY_CNY);
        fillQuoteColumns(item, row);
        boolean hasOhlc = row.getOpen() != null && row.getHigh() != null
                && row.getLow() != null && row.getClose() != null;
        item.setHasOhlc(hasOhlc);
        applyWrittenFields(item, row.getWrittenAt(), row.getDataRevision(), row.getCreatedAt());
        return item.build();
    }

    private AssetDailyItem toUsStockDailyItem(UsStockDaily row,
                                              Set<String> includeColumns,
                                              String priceMode) {
        AssetDailyItem.Builder item = AssetDailyItem.newBuilder()
                .setAssetType(ASSET_TYPE_US_STOCK)
                .setTsCode(nullToEmpty(row.getTsCode()))
                .setCurrency(CURRENCY_USD)
                .setPriceMode(priceMode);
        setNewYorkTradeDate(item::setTradeDate, row.getTradeDate());
        boolean adjusted = PRICE_MODE_ADJUSTED.equals(priceMode);
        Double open = adjusted ? row.getAdjOpen() : row.getOpen();
        Double high = adjusted ? row.getAdjHigh() : row.getHigh();
        Double low = adjusted ? row.getAdjLow() : row.getLow();
        Double close = adjusted ? row.getAdjClose() : row.getClose();
        setDoubleIfPresent(item::setOpen, open);
        setDoubleIfPresent(item::setHigh, high);
        setDoubleIfPresent(item::setLow, low);
        setDoubleIfPresent(item::setClose, close);
        setDoubleIfPresent(item::setAdjClose, row.getAdjClose());
        setVolFromLong(item, row.getVolume());
        if (includeColumns.contains(COLUMN_DIV_CASH)) {
            setDoubleIfPresent(item::setDivCash, row.getDivCash());
        }
        if (includeColumns.contains(COLUMN_SPLIT_FACTOR)) {
            setDoubleIfPresent(item::setSplitFactor, row.getSplitFactor());
        }
        boolean hasOhlc = open != null && high != null && low != null && close != null;
        item.setHasOhlc(hasOhlc);
        applyWrittenFields(item, row.getWrittenAt(), row.getDataRevision(), null);
        item.setCreatedAt(AvailabilityCutoff.formatInstant(row.getCreatedAt()));
        return item.build();
    }

    private AssetDailyItem toFxAssetDailyItem(FxDaily row) {
        AssetDailyItem.Builder item = AssetDailyItem.newBuilder()
                .setAssetType(ASSET_TYPE_FX)
                .setTsCode(nullToEmpty(row.getTsCode()));
        setUtcTradeDate(item::setTradeDate, row.getTradeDate());
        setDoubleIfPresent(item::setOpen, row.getOpen());
        setDoubleIfPresent(item::setHigh, row.getHigh());
        setDoubleIfPresent(item::setLow, row.getLow());
        setDoubleIfPresent(item::setClose, row.getClose());
        boolean hasOhlc = row.getOpen() != null && row.getHigh() != null
                && row.getLow() != null && row.getClose() != null;
        item.setHasOhlc(hasOhlc);
        item.setCreatedAt(AvailabilityCutoff.formatInstant(row.getCreatedAt()));
        return item.build();
    }

    private AssetDailyItem toCryptoAssetDailyItem(CryptoDaily row) {
        AssetDailyItem.Builder item = AssetDailyItem.newBuilder()
                .setAssetType(ASSET_TYPE_CRYPTO)
                .setTsCode(nullToEmpty(row.getTsCode()));
        setUtcTradeDate(item::setTradeDate, row.getTradeDate());
        setDoubleIfPresent(item::setOpen, row.getOpen());
        setDoubleIfPresent(item::setHigh, row.getHigh());
        setDoubleIfPresent(item::setLow, row.getLow());
        setDoubleIfPresent(item::setClose, row.getClose());
        setDoubleIfPresent(item::setVol, row.getVolume());
        boolean hasOhlc = row.getOpen() != null && row.getHigh() != null
                && row.getLow() != null && row.getClose() != null;
        item.setHasOhlc(hasOhlc);
        item.setCreatedAt(AvailabilityCutoff.formatInstant(row.getCreatedAt()));
        return item.build();
    }

    /** 填充 A 股与 ETF 共用的 Quote 行情列，空值保持 proto 未设置状态 */
    private void fillQuoteColumns(AssetDailyItem.Builder item, Quote row) {
        setLongIfPresent(item::setTradeDate, row.getTradeDate());
        setDoubleIfPresent(item::setClose, row.getClose());
        setDoubleIfPresent(item::setOpen, row.getOpen());
        setDoubleIfPresent(item::setHigh, row.getHigh());
        setDoubleIfPresent(item::setLow, row.getLow());
        setDoubleIfPresent(item::setPreClose, row.getPreClose());
        setDoubleIfPresent(item::setChange, row.getChange());
        setDoubleIfPresent(item::setPctChg, row.getPctChg());
        setDoubleIfPresent(item::setVol, row.getVol());
        setDoubleIfPresent(item::setAmount, row.getAmount());
    }

    private boolean visibleByWrittenAt(OffsetDateTime cutoff, LocalDateTime writtenAt) {
        return AvailabilityCutoff.visible(cutoff, AvailabilityCutoff.fromShanghai(writtenAt));
    }

    private void applyWrittenFields(AssetDailyItem.Builder item,
                                    LocalDateTime writtenAt,
                                    Long revision,
                                    LocalDateTime createdAt) {
        AvailabilityCutoff.setWrittenAtIfPresent(item::setWrittenAt, writtenAt);
        if (revision != null) {
            item.setDataRevision(revision);
        }
        item.setCreatedAt(AvailabilityCutoff.formatShanghai(createdAt));
    }

    // ========== 缺表保护 ==========

    /**
     * PostgreSQL「关系（表）不存在」的原始错误消息，例如：
     * ERROR: relation "alphafrog_us_stock_info" does not exist
     *
     * 不能只判断消息里有没有 does not exist：列不存在（42703）和操作符不存在（42883）
     * 也会带这句话，按缺表吞掉会掩盖真正的 SQL 错误。
     */
    private static final Pattern MISSING_RELATION_MESSAGE =
            Pattern.compile("(?i)^(error:\\s*)?relation\\s+\"[^\"]+\"\\s+does not exist$");

    /**
     * 判断数据库异常是否由「表不存在」引起。
     * 依据 PostgreSQL SQLState 42P01，或异常链某层消息严格匹配「relation "..." does not exist」。
     * 只用于 Tiingo 六张新表；境内表的数据库异常照常向上抛。
     */
    static boolean isMissingTable(Throwable throwable) {
        Throwable current = throwable;
        while (current != null) {
            if (current instanceof SQLException sqlException
                    && "42P01".equals(sqlException.getSQLState())) {
                return true;
            }
            String message = current.getMessage();
            if (message != null && MISSING_RELATION_MESSAGE.matcher(message.trim()).matches()) {
                return true;
            }
            current = current.getCause();
        }
        return false;
    }

    // ========== 归一化与空值工具 ==========

    private String inferInfoAssetType(String tsCode, String marketScope) {
        String upperTsCode = tsCode.toUpperCase(Locale.ROOT);
        if (upperTsCode.endsWith(".FX")) {
            return ASSET_TYPE_FX;
        }
        if (upperTsCode.endsWith(".CRYPTO")) {
            return ASSET_TYPE_CRYPTO;
        }
        if (upperTsCode.endsWith(".US") || TiingoTsCodeNormalizer.looksLikeUsEquitySymbol(tsCode)) {
            return ASSET_TYPE_US_STOCK;
        }
        String scope = trimToEmpty(marketScope).toLowerCase(Locale.ROOT);
        if (MARKET_SCOPE_US.equals(scope)) {
            return ASSET_TYPE_US_STOCK;
        }
        return "";
    }

    private boolean isUsStockCode(String tsCode) {
        return tsCode.toUpperCase(Locale.ROOT).endsWith(".US");
    }

    private String normalizeIncomingTsCode(String tsCode, String assetType, String marketScope) {
        String trimmed = trimToEmpty(tsCode);
        if (trimmed.isEmpty()) {
            return trimmed;
        }
        String upper = trimmed.toUpperCase(Locale.ROOT);
        if (ASSET_TYPE_FX.equals(assetType) || upper.endsWith(".FX")) {
            return TiingoTsCodeNormalizer.normalizeFx(trimmed);
        }
        if (ASSET_TYPE_CRYPTO.equals(assetType) || upper.endsWith(".CRYPTO")) {
            return TiingoTsCodeNormalizer.normalizeCrypto(trimmed);
        }
        if (ASSET_TYPE_US_STOCK.equals(assetType)
                || upper.endsWith(".US")
                || MARKET_SCOPE_US.equals(normalizeMarketScope(marketScope))
                || TiingoTsCodeNormalizer.looksLikeUsEquitySymbol(trimmed)) {
            return TiingoTsCodeNormalizer.normalizeUsEquity(trimmed);
        }
        return trimmed;
    }

    private String normalizeUsQuery(String query) {
        String trimmed = trimToEmpty(query);
        if (trimmed.isEmpty() || trimmed.contains(" ")) {
            return trimmed;
        }
        String upper = trimmed.toUpperCase(Locale.ROOT);
        if (upper.endsWith(".US") || upper.contains(".") || upper.contains("-")) {
            return TiingoTsCodeNormalizer.normalizeUsEquity(trimmed);
        }
        return trimmed;
    }

    private String normalizeAssetType(String assetType) {
        String normalized = trimToEmpty(assetType).toLowerCase(Locale.ROOT);
        if ("a_share".equals(normalized) || "listed_stock".equals(normalized)) {
            return ASSET_TYPE_STOCK;
        }
        if ("exchange_traded_fund".equals(normalized) || "listed_etf".equals(normalized)) {
            return ASSET_TYPE_ETF;
        }
        if (ASSET_TYPE_STOCK.equals(normalized)
                || ASSET_TYPE_ETF.equals(normalized)
                || ASSET_TYPE_INDEX.equals(normalized)
                || ASSET_TYPE_US_STOCK.equals(normalized)
                || ASSET_TYPE_FX.equals(normalized)
                || ASSET_TYPE_CRYPTO.equals(normalized)) {
            return normalized;
        }
        return "";
    }

    private String normalizeDailyAssetType(String assetType) {
        String normalized = trimToEmpty(assetType).toLowerCase(Locale.ROOT);
        if (ASSET_TYPE_US_STOCK.equals(normalized) || "us".equals(normalized)) {
            return ASSET_TYPE_US_STOCK;
        }
        return normalizeAssetType(normalized);
    }

    private String normalizePriceMode(String priceMode) {
        String normalized = trimToEmpty(priceMode).toLowerCase(Locale.ROOT);
        if (PRICE_MODE_ADJUSTED.equals(normalized)) {
            return PRICE_MODE_ADJUSTED;
        }
        return PRICE_MODE_RAW;
    }

    private String normalizeMarketScope(String marketScope) {
        String normalized = trimToEmpty(marketScope).toLowerCase(Locale.ROOT);
        if (MARKET_SCOPE_US.equals(normalized)) {
            return MARKET_SCOPE_US;
        }
        if (MARKET_SCOPE_ALL.equals(normalized)) {
            return MARKET_SCOPE_ALL;
        }
        return MARKET_SCOPE_CN;
    }

    private Set<String> normalizeAssetTypes(List<String> assetTypes) {
        Set<String> result = new HashSet<>();
        if (assetTypes == null) {
            return result;
        }
        for (String assetType : assetTypes) {
            String normalized = normalizeAssetType(assetType);
            if (!normalized.isEmpty()) {
                result.add(normalized);
            }
        }
        return result;
    }

    private Set<String> normalizeColumns(List<String> includeColumns) {
        Set<String> result = new HashSet<>();
        if (includeColumns == null) {
            return result;
        }
        for (String column : includeColumns) {
            String normalized = trimToEmpty(column).toLowerCase(Locale.ROOT);
            if (!normalized.isEmpty()) {
                result.add(normalized);
            }
        }
        return result;
    }

    private int normalizeSearchLimit(int limit) {
        if (limit <= 0) {
            return DEFAULT_SEARCH_LIMIT;
        }
        return Math.min(limit, MAX_SEARCH_LIMIT);
    }

    private String extractSymbol(String tsCode) {
        String normalized = trimToEmpty(tsCode);
        int dotIndex = normalized.indexOf('.');
        return dotIndex > 0 ? normalized.substring(0, dotIndex) : "";
    }

    private String trimToEmpty(String value) {
        return value == null ? "" : value.trim();
    }

    private String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    private String stringValue(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private void setStringIfPresent(Consumer<String> setter, String value) {
        if (value != null && !value.isBlank()) {
            setter.accept(value);
        }
    }

    private void setLongIfPresent(LongConsumer setter, Long value) {
        if (value != null) {
            setter.accept(value);
        }
    }

    private void setDoubleIfPresent(DoubleConsumer setter, Double value) {
        if (value != null) {
            setter.accept(value);
        }
    }

    private void setNewYorkTradeDate(LongConsumer setter, LocalDate tradeDate) {
        if (tradeDate != null) {
            setter.accept(MarketDateMillis.toNewYorkEpochMilli(tradeDate));
        }
    }

    private void setUtcTradeDate(LongConsumer setter, LocalDate tradeDate) {
        if (tradeDate != null) {
            setter.accept(MarketDateMillis.toUtcEpochMilli(tradeDate));
        }
    }

    private void setVolFromLong(AssetDailyItem.Builder item, Long volume) {
        if (volume != null) {
            item.setVol(volume.doubleValue());
        }
    }
}
