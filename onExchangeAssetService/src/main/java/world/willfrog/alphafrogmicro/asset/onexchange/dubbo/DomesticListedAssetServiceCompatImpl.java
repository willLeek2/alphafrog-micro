package world.willfrog.alphafrogmicro.asset.onexchange.dubbo;

import lombok.extern.slf4j.Slf4j;
import org.apache.dubbo.config.annotation.DubboService;
import org.springframework.stereotype.Service;
import world.willfrog.alphafrogmicro.asset.onexchange.query.EtfQueryService;
import world.willfrog.alphafrogmicro.asset.onexchange.query.StockQueryService;
import world.willfrog.alphafrogmicro.domestic.idl.DubboDomesticListedAssetServiceTriple.DomesticListedAssetServiceImplBase;
import world.willfrog.alphafrogmicro.domestic.idl.ListedAssetAdjFactorItem;
import world.willfrog.alphafrogmicro.domestic.idl.ListedAssetAdjFactorRequest;
import world.willfrog.alphafrogmicro.domestic.idl.ListedAssetAdjFactorResponse;
import world.willfrog.alphafrogmicro.domestic.idl.ListedAssetDailyItem;
import world.willfrog.alphafrogmicro.domestic.idl.ListedAssetDailyRequest;
import world.willfrog.alphafrogmicro.domestic.idl.ListedAssetDailyResponse;
import world.willfrog.alphafrogmicro.domestic.idl.ListedAssetInfoItem;
import world.willfrog.alphafrogmicro.domestic.idl.ListedAssetInfoRequest;
import world.willfrog.alphafrogmicro.domestic.idl.ListedAssetInfoResponse;
import world.willfrog.alphafrogmicro.domestic.idl.ListedAssetSearchRequest;
import world.willfrog.alphafrogmicro.domestic.idl.ListedAssetSearchResponse;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.etf.EtfAdjFactor;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.etf.EtfDaily;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.etf.EtfInfo;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.quote.Quote;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.stock.StockDaily;
import world.willfrog.alphafrogmicro.common.utils.AvailabilityCutoff;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.stock.StockInfo;

import java.time.OffsetDateTime;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 旧契约 DomesticListedAssetService 的兼容实现。
 *
 * 只做请求/响应映射与旧语义保持，业务查询全部走共享领域接口：
 * 股票走 StockQueryService，ETF 走 EtfQueryService。
 * 旧契约的数值字段大多不是 optional，数据库列为空时跳过 setXxx，保持 proto 默认 0，不能抛空指针。
 */
@DubboService
@Service
@Slf4j
public class DomesticListedAssetServiceCompatImpl extends DomesticListedAssetServiceImplBase {

    private static final String ASSET_TYPE_STOCK = "stock";
    private static final String ASSET_TYPE_ETF = "etf";
    private static final int DEFAULT_SEARCH_LIMIT = 20;
    private static final int MAX_SEARCH_LIMIT = 100;

    private final StockQueryService stockQueryService;
    private final EtfQueryService etfQueryService;

    public DomesticListedAssetServiceCompatImpl(StockQueryService stockQueryService,
                                                EtfQueryService etfQueryService) {
        this.stockQueryService = stockQueryService;
        this.etfQueryService = etfQueryService;
    }

    @Override
    public ListedAssetInfoResponse getListedAssetInfo(ListedAssetInfoRequest request) {
        String tsCode = trimToEmpty(request.getTsCode());
        String assetType = normalizeAssetType(request.getAssetType());
        if (tsCode.isEmpty()) {
            return ListedAssetInfoResponse.newBuilder().build();
        }
        if (assetType.isEmpty()) {
            assetType = inferAssetType(tsCode);
        }

        ListedAssetInfoItem item = null;
        if (ASSET_TYPE_STOCK.equals(assetType)) {
            item = findStockInfo(tsCode);
        } else if (ASSET_TYPE_ETF.equals(assetType)) {
            item = findEtfInfo(tsCode);
        }

        ListedAssetInfoResponse.Builder response = ListedAssetInfoResponse.newBuilder();
        if (item != null) {
            response.setItem(item);
        }
        return response.build();
    }

    @Override
    public ListedAssetSearchResponse searchListedAssets(ListedAssetSearchRequest request) {
        String query = trimToEmpty(request.getQuery());
        if (query.isEmpty()) {
            return ListedAssetSearchResponse.newBuilder().build();
        }

        Set<String> assetTypes = normalizeAssetTypes(request.getAssetTypesList());
        if (assetTypes.isEmpty()) {
            assetTypes.add(ASSET_TYPE_STOCK);
            assetTypes.add(ASSET_TYPE_ETF);
        }
        int limit = normalizeLimit(request.hasLimit() ? request.getLimit() : DEFAULT_SEARCH_LIMIT);
        int perTypeLimit = Math.max(1, limit);

        ListedAssetSearchResponse.Builder response = ListedAssetSearchResponse.newBuilder();
        if (assetTypes.contains(ASSET_TYPE_STOCK)) {
            addStockSearchResults(response, query, perTypeLimit);
        }
        if (assetTypes.contains(ASSET_TYPE_ETF)) {
            addEtfSearchResults(response, query, perTypeLimit);
        }
        return response.build();
    }

    @Override
    public ListedAssetDailyResponse getListedAssetDaily(ListedAssetDailyRequest request) {
        String tsCode = trimToEmpty(request.getTsCode());
        String assetType = normalizeAssetType(request.getAssetType());
        if (tsCode.isEmpty()) {
            return ListedAssetDailyResponse.newBuilder().build();
        }
        if (assetType.isEmpty()) {
            assetType = inferAssetType(tsCode);
        }

        ListedAssetDailyResponse.Builder response = ListedAssetDailyResponse.newBuilder();
        try {
            if (ASSET_TYPE_STOCK.equals(assetType)) {
                List<StockDaily> rows = stockQueryService.getStockDailyByTsCodeAndDateRange(
                        tsCode, request.getStartDate(), request.getEndDate());
                if (rows != null) {
                    rows.forEach(row -> response.addItems(toDailyItem(ASSET_TYPE_STOCK, row)));
                }
            } else if (ASSET_TYPE_ETF.equals(assetType)) {
                List<EtfDaily> rows = etfQueryService.getEtfDailyByTsCodeAndDateRange(
                        tsCode, request.getStartDate(), request.getEndDate());
                if (rows != null) {
                    rows.forEach(row -> response.addItems(toDailyItem(ASSET_TYPE_ETF, row)));
                }
            }
        } catch (Exception e) {
            log.error("Error getting listed asset daily for tsCode={}, assetType={}", tsCode, assetType, e);
            return ListedAssetDailyResponse.newBuilder().build();
        }
        return response.build();
    }

    @Override
    public ListedAssetAdjFactorResponse getListedAssetAdjFactors(ListedAssetAdjFactorRequest request) {
        OffsetDateTime cutoff = AvailabilityCutoff.resolve(
                request.getDecisionTime(), request.getAvailableBefore());
        String tsCode = trimToEmpty(request.getTsCode());
        if (tsCode.isEmpty()) {
            return ListedAssetAdjFactorResponse.newBuilder().build();
        }
        ListedAssetAdjFactorResponse.Builder response = ListedAssetAdjFactorResponse.newBuilder();
        try {
            List<EtfAdjFactor> rows = etfQueryService.getEtfAdjFactorsByTsCodeAndDateRange(
                    tsCode, request.getStartDate(), request.getEndDate());
            if (rows != null) {
                for (EtfAdjFactor row : rows) {
                    if (row == null
                            || !AvailabilityCutoff.visible(
                                    cutoff, AvailabilityCutoff.fromShanghai(row.getWrittenAt()))) {
                        continue;
                    }
                    ListedAssetAdjFactorItem.Builder item = ListedAssetAdjFactorItem.newBuilder()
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
            }
        } catch (Exception e) {
            log.error("Error getting ETF adj factors for tsCode={}", tsCode, e);
            return ListedAssetAdjFactorResponse.newBuilder().build();
        }
        return response.build();
    }

    private ListedAssetInfoItem findStockInfo(String tsCode) {
        try {
            List<StockInfo> rows = stockQueryService.findStockInfoByTsCode(tsCode);
            if (rows == null || rows.isEmpty()) {
                return null;
            }
            return toStockInfoItem(rows.get(0), true);
        } catch (Exception e) {
            log.error("Error getting stock info for tsCode={}", tsCode, e);
            return null;
        }
    }

    private ListedAssetInfoItem findEtfInfo(String tsCode) {
        try {
            EtfInfo row = etfQueryService.findEtfInfoByTsCode(tsCode);
            return row == null ? null : toEtfInfoItem(row);
        } catch (Exception e) {
            log.error("Error getting ETF info for tsCode={}", tsCode, e);
            return null;
        }
    }

    /**
     * 旧语义的股票检索分支：数据库按名称模糊查询；疑似代码时再按代码片段模糊补查（旧 SQL 是 LIKE），
     * 精确方法只用于详情/标识。
     */
    private void addStockSearchResults(ListedAssetSearchResponse.Builder response, String query, int limit) {
        try {
            List<StockInfo> rows = stockQueryService.searchStockInfoByName(query, limit);
            if (rows != null) {
                rows.forEach(row -> response.addItems(toStockInfoItem(row, false)));
            }
            if (looksLikeTsCode(query)) {
                List<StockInfo> codeRows = stockQueryService.searchStockInfoByTsCodeLike(query, limit);
                if (codeRows != null) {
                    codeRows.forEach(row -> response.addItems(toStockInfoItem(row, false)));
                }
            }
        } catch (Exception e) {
            log.error("Error searching stock info for query={}", query, e);
        }
    }

    /**
     * 旧语义的 ETF 检索分支：
     * 1. EtfQueryService.searchEtfs 内部已经实现「Meili 优先、异常回退数据库关键字扫描」；
     * 2. 疑似代码时保留精确等值补查与按指数代码补查；
     * 3. 结果总数（含前面股票分支已追加的条目）不超过 limit，旧实现用响应总数与 limit 比较。
     */
    private void addEtfSearchResults(ListedAssetSearchResponse.Builder response, String query, int limit) {
        LinkedHashSet<String> seenTsCodes = new LinkedHashSet<>();
        int normalizedLimit = normalizeLimit(limit);
        try {
            List<EtfInfo> rows = etfQueryService.searchEtfs(query, normalizedLimit);
            if (rows != null) {
                for (EtfInfo row : rows) {
                    if (response.getItemsCount() >= normalizedLimit) {
                        break;
                    }
                    appendEtfItemIfNew(response, seenTsCodes, row);
                }
            }
            // 疑似代码的精确等值补查保留：executeHasStockForEtfs 依赖它
            if (response.getItemsCount() < normalizedLimit && looksLikeTsCode(query)) {
                int remaining = normalizedLimit - response.getItemsCount();
                EtfInfo exact = etfQueryService.findEtfInfoByTsCode(query);
                if (exact != null) {
                    appendEtfItemIfNew(response, seenTsCodes, exact);
                }
                List<EtfInfo> indexRows = etfQueryService.searchEtfsByIndexCode(query, remaining);
                if (indexRows != null) {
                    for (EtfInfo row : indexRows) {
                        if (response.getItemsCount() >= normalizedLimit) {
                            break;
                        }
                        appendEtfItemIfNew(response, seenTsCodes, row);
                    }
                }
            }
        } catch (Exception e) {
            log.error("Error searching ETF info for query={}", query, e);
        }
    }

    private boolean appendEtfItemIfNew(ListedAssetSearchResponse.Builder response,
                                       LinkedHashSet<String> seenTsCodes,
                                       EtfInfo row) {
        if (row == null) {
            return false;
        }
        String tsCode = nullToEmpty(row.getTsCode());
        if (tsCode.isBlank() || !seenTsCodes.add(tsCode)) {
            return false;
        }
        response.addItems(toEtfInfoItem(row));
        return true;
    }

    private ListedAssetInfoItem toStockInfoItem(StockInfo stock, boolean loadDedicatedDelist) {
        ListedAssetInfoItem.Builder item = ListedAssetInfoItem.newBuilder()
                .setAssetType(ASSET_TYPE_STOCK)
                .setTsCode(nullToEmpty(stock.getTsCode()))
                .setName(nullToEmpty(stock.getName()))
                .setSourceService("domesticStockService");
        setStringIfPresent(item::setSymbol, stock.getSymbol());
        setStringIfPresent(item::setFullName, stock.getFullName());
        setStringIfPresent(item::setExchange, stock.getExchange());
        setStringIfPresent(item::setMarket, stock.getMarket());
        setStringIfPresent(item::setIndustry, stock.getIndustry());
        setStringIfPresent(item::setListStatus, stock.getListStatus());
        setLongIfPresent(item::setListDate, stock.getListDate());
        Long delistDate = loadDedicatedDelist
                ? AvailabilityCutoff.positiveDedicated(
                        stockQueryService.getEarliestPositiveDelistDate(stock.getTsCode()))
                : AvailabilityCutoff.positiveDedicated(stock.getDelistDate());
        setLongIfPresent(item::setDelistDate, delistDate);
        return item.build();
    }

    private ListedAssetInfoItem toEtfInfoItem(EtfInfo etf) {
        ListedAssetInfoItem.Builder item = ListedAssetInfoItem.newBuilder()
                .setAssetType(ASSET_TYPE_ETF)
                .setTsCode(nullToEmpty(etf.getTsCode()))
                .setName(nullToEmpty(etf.getName()))
                .setSourceService("domesticListedAssetService");
        setStringIfPresent(item::setFullName, etf.getFullName());
        setStringIfPresent(item::setExchange, etf.getExchange());
        setStringIfPresent(item::setListStatus, etf.getListStatus());
        setStringIfPresent(item::setEtfType, etf.getEtfType());
        setStringIfPresent(item::setIndexCode, etf.getIndexCode());
        setStringIfPresent(item::setIndexName, etf.getIndexName());
        setStringIfPresent(item::setManagerName, etf.getMgrName());
        setLongIfPresent(item::setListDate, etf.getListDate());
        return item.build();
    }

    /**
     * 旧契约日线映射：数据库空值跳过 setXxx，proto 默认保持 0。
     */
    private ListedAssetDailyItem toDailyItem(String assetType, Quote quote) {
        ListedAssetDailyItem.Builder item = ListedAssetDailyItem.newBuilder()
                .setAssetType(assetType)
                .setTsCode(nullToEmpty(quote.getTsCode()));
        setLongIfPresent(item::setTradeDate, quote.getTradeDate());
        setDoubleIfPresent(item::setOpen, quote.getOpen());
        setDoubleIfPresent(item::setHigh, quote.getHigh());
        setDoubleIfPresent(item::setLow, quote.getLow());
        setDoubleIfPresent(item::setClose, quote.getClose());
        setDoubleIfPresent(item::setPreClose, quote.getPreClose());
        setDoubleIfPresent(item::setChange, quote.getChange());
        setDoubleIfPresent(item::setPctChg, quote.getPctChg());
        setDoubleIfPresent(item::setVol, quote.getVol());
        setDoubleIfPresent(item::setAmount, quote.getAmount());
        return item.build();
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

    private String normalizeAssetType(String assetType) {
        String normalized = trimToEmpty(assetType).toLowerCase(Locale.ROOT);
        if ("a_share".equals(normalized) || "listed_stock".equals(normalized)) {
            return ASSET_TYPE_STOCK;
        }
        if ("exchange_traded_fund".equals(normalized) || "listed_etf".equals(normalized)) {
            return ASSET_TYPE_ETF;
        }
        if (ASSET_TYPE_STOCK.equals(normalized) || ASSET_TYPE_ETF.equals(normalized)) {
            return normalized;
        }
        return "";
    }

    private String inferAssetType(String tsCode) {
        String normalized = tsCode.toUpperCase(Locale.ROOT);
        if (normalized.endsWith(".OF") || normalized.endsWith(".SH") || normalized.endsWith(".SZ")) {
            EtfInfo etf = etfQueryService.findEtfInfoByTsCode(tsCode);
            if (etf != null) {
                return ASSET_TYPE_ETF;
            }
        }
        return ASSET_TYPE_STOCK;
    }

    private int normalizeLimit(int limit) {
        if (limit <= 0) {
            return DEFAULT_SEARCH_LIMIT;
        }
        return Math.min(limit, MAX_SEARCH_LIMIT);
    }

    private boolean looksLikeTsCode(String query) {
        return query.indexOf('.') > 0 || query.chars().anyMatch(Character::isDigit);
    }

    private String trimToEmpty(String value) {
        return value == null ? "" : value.trim();
    }

    private String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    private void setStringIfPresent(java.util.function.Consumer<String> setter, String value) {
        if (value != null && !value.isBlank()) {
            setter.accept(value);
        }
    }

    private void setLongIfPresent(java.util.function.LongConsumer setter, Long value) {
        if (value != null) {
            setter.accept(value);
        }
    }

    private void setDoubleIfPresent(java.util.function.DoubleConsumer setter, Double value) {
        if (value != null) {
            setter.accept(value);
        }
    }
}
