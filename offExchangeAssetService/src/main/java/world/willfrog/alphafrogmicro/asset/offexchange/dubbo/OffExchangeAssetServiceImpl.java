package world.willfrog.alphafrogmicro.asset.offexchange.dubbo;

import lombok.extern.slf4j.Slf4j;
import org.apache.dubbo.config.annotation.DubboService;
import org.springframework.stereotype.Service;
import world.willfrog.alphafrogmicro.asset.idl.offexchange.DubboOffExchangeAssetServiceTriple.OffExchangeAssetServiceImplBase;
import world.willfrog.alphafrogmicro.asset.idl.offexchange.FundInfoItem;
import world.willfrog.alphafrogmicro.asset.idl.offexchange.FundInfoRequest;
import world.willfrog.alphafrogmicro.asset.idl.offexchange.FundInfoResponse;
import world.willfrog.alphafrogmicro.asset.idl.offexchange.FundNavItem;
import world.willfrog.alphafrogmicro.asset.idl.offexchange.FundNavsRequest;
import world.willfrog.alphafrogmicro.asset.idl.offexchange.FundNavsResponse;
import world.willfrog.alphafrogmicro.asset.idl.offexchange.FundPortfolioBySymbolRequest;
import world.willfrog.alphafrogmicro.asset.idl.offexchange.FundPortfolioBySymbolResponse;
import world.willfrog.alphafrogmicro.asset.idl.offexchange.FundPortfolioItem;
import world.willfrog.alphafrogmicro.asset.idl.offexchange.FundPortfolioRequest;
import world.willfrog.alphafrogmicro.asset.idl.offexchange.FundPortfolioResponse;
import world.willfrog.alphafrogmicro.asset.idl.offexchange.FundSearchItem;
import world.willfrog.alphafrogmicro.asset.idl.offexchange.FundSearchRequest;
import world.willfrog.alphafrogmicro.asset.idl.offexchange.FundSearchResponse;
import world.willfrog.alphafrogmicro.asset.idl.offexchange.TriggerSearchIndexSyncRequest;
import world.willfrog.alphafrogmicro.asset.idl.offexchange.TriggerSearchIndexSyncResponse;
import world.willfrog.alphafrogmicro.asset.offexchange.meili.OffExchangeMeiliSyncCoordinator;
import world.willfrog.alphafrogmicro.asset.offexchange.query.FundQueryService;
import world.willfrog.alphafrogmicro.common.utils.AvailabilityCutoff;
import world.willfrog.alphafrogmicro.market.persistence.pojo.offexchange.fund.FundInfo;
import world.willfrog.alphafrogmicro.market.persistence.pojo.offexchange.fund.FundNav;
import world.willfrog.alphafrogmicro.market.persistence.pojo.offexchange.fund.FundPortfolio;
import world.willfrog.alphafrogmicro.market.persistence.pojo.offexchange.usfund.UsFundInfo;
import world.willfrog.alphafrogmicro.market.persistence.pojo.offexchange.usfund.UsFundNav;
import world.willfrog.alphafrogmicro.market.persistence.tiingo.MarketDateMillis;
import world.willfrog.alphafrogmicro.market.persistence.tiingo.TiingoTsCodeNormalizer;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;
import java.util.function.DoubleConsumer;
import java.util.function.LongConsumer;

/**
 * 场外资产新契约 {@code OffExchangeAssetService} 的实现（查询 RPC 加 us_funds 同步触发）。
 *
 * 业务逻辑全部在 {@link FundQueryService}，这里只做「proto 请求 → 领域服务 → proto 响应」的映射。
 * marketScope 取值 cn / us / all，空值按 cn：
 * - 中国公募基金与 Tiingo 美国共同基金两边都查、合并；
 * - 持仓只有中国基金数据，us 返回空，all 返回中国部分，不报错；
 * - proto 里 optional 的数值/字符串字段逐个判空后再赋值，避免 null 自动拆箱抛空指针（缺陷 2）。
 *
 * 异常处理与旧实现一致：DAO 异常记 error 日志并返回空响应，不把异常抛给调用方。
 * 美国共同基金持仓没有数据：getFundPortfolio 在 marketScope=us 时返回空列表，不报错。
 */
@DubboService
@Service
@Slf4j
public class OffExchangeAssetServiceImpl extends OffExchangeAssetServiceImplBase {

    private static final String MARKET_SCOPE_CN = "cn";
    private static final String MARKET_SCOPE_US = "us";
    private static final String MARKET_SCOPE_ALL = "all";
    private static final String US_FUND_TYPE = "Mutual Fund";

    /** 检索固定取 100 条，与旧基金检索一致 */
    private static final int SEARCH_LIMIT = 100;

    private final FundQueryService fundQueryService;
    private final OffExchangeMeiliSyncCoordinator meiliSyncCoordinator;

    public OffExchangeAssetServiceImpl(FundQueryService fundQueryService,
                                       OffExchangeMeiliSyncCoordinator meiliSyncCoordinator) {
        this.fundQueryService = fundQueryService;
        this.meiliSyncCoordinator = meiliSyncCoordinator;
    }

    @Override
    public FundInfoResponse getFundInfo(FundInfoRequest request) {
        String tsCode = trimToEmpty(request.getTsCode());
        if (tsCode.isEmpty()) {
            return FundInfoResponse.newBuilder().build();
        }
        String marketScope = normalizeMarketScope(request.getMarketScope());
        String usTsCode = normalizeUsFundTsCode(tsCode, marketScope);
        try {
            FundInfoResponse.Builder response = FundInfoResponse.newBuilder();
            if (!MARKET_SCOPE_US.equals(marketScope)) {
                List<FundInfo> cnFunds = fundQueryService.findFundInfoByTsCode(tsCode);
                if (cnFunds != null) {
                    for (FundInfo fund : cnFunds) {
                        if (fund != null) {
                            response.addItems(toFundInfoItem(fund));
                        }
                    }
                }
            }
            if (!MARKET_SCOPE_CN.equals(marketScope)) {
                List<UsFundInfo> usFunds = fundQueryService.findUsFundInfoByTsCode(usTsCode);
                if (usFunds != null) {
                    for (UsFundInfo fund : usFunds) {
                        if (fund != null) {
                            response.addItems(toUsFundInfoItem(fund));
                        }
                    }
                }
            }
            return response.build();
        } catch (Exception e) {
            log.error("Error occurred while getting fund info for tsCode: {}, marketScope: {}",
                    tsCode, marketScope, e);
            return FundInfoResponse.newBuilder().build();
        }
    }

    @Override
    public FundSearchResponse searchFunds(FundSearchRequest request) {
        String query = trimToEmpty(request.getQuery());
        if (query.isEmpty()) {
            return FundSearchResponse.newBuilder().build();
        }
        String marketScope = normalizeMarketScope(request.getMarketScope());
        try {
            FundSearchResponse.Builder response = FundSearchResponse.newBuilder();
            if (!MARKET_SCOPE_US.equals(marketScope)) {
                List<FundInfo> cnFunds = fundQueryService.searchFunds(query, SEARCH_LIMIT);
                if (cnFunds != null) {
                    for (FundInfo fund : cnFunds) {
                        if (fund != null) {
                            response.addItems(toFundSearchItem(fund));
                        }
                    }
                }
            }
            if (!MARKET_SCOPE_CN.equals(marketScope)) {
                List<UsFundInfo> usFunds = fundQueryService.searchUsFunds(
                        normalizeUsFundSearchQuery(query), SEARCH_LIMIT);
                if (usFunds != null) {
                    for (UsFundInfo fund : usFunds) {
                        if (fund != null) {
                            response.addItems(toUsFundSearchItem(fund));
                        }
                    }
                }
            }
            return response.build();
        } catch (Exception e) {
            log.error("Error occurred while searching funds with query: {}, marketScope: {}",
                    query, marketScope, e);
            return FundSearchResponse.newBuilder().build();
        }
    }

    @Override
    public FundNavsResponse getFundNavs(FundNavsRequest request) {
        OffsetDateTime cutoff = AvailabilityCutoff.resolve(
                request.getDecisionTime(), request.getAvailableBefore());
        String tsCode = trimToEmpty(request.getTsCode());
        if (tsCode.isEmpty()) {
            return FundNavsResponse.newBuilder().build();
        }
        long startDate = request.getStartDateTimestamp();
        long endDate = request.getEndDateTimestamp();
        String marketScope = normalizeMarketScope(request.getMarketScope());
        String usTsCode = normalizeUsFundTsCode(tsCode, marketScope);
        try {
            FundNavsResponse.Builder response = FundNavsResponse.newBuilder();
            if (!MARKET_SCOPE_US.equals(marketScope)) {
                List<FundNav> cnNavs = fundQueryService.getFundNavs(tsCode, startDate, endDate);
                if (cnNavs != null) {
                    for (FundNav nav : cnNavs) {
                        if (nav != null
                                && AvailabilityCutoff.visible(
                                        cutoff, AvailabilityCutoff.fromFundAnnDate(nav.getAnnDate()))) {
                            response.addItems(toFundNavItem(nav));
                        }
                    }
                }
            }
            if (!MARKET_SCOPE_CN.equals(marketScope)) {
                List<UsFundNav> usNavs = fundQueryService.getUsFundNavs(usTsCode, startDate, endDate);
                if (usNavs != null) {
                    for (UsFundNav nav : usNavs) {
                        if (nav != null) {
                            response.addItems(toUsFundNavItem(nav));
                        }
                    }
                }
            }
            return response.build();
        } catch (Exception e) {
            log.error("Error occurred while getting fund navs for tsCode: {}, dateRange: {}-{}, marketScope: {}",
                    tsCode, startDate, endDate, marketScope, e);
            return FundNavsResponse.newBuilder().build();
        }
    }

    @Override
    public FundPortfolioResponse getFundPortfolio(FundPortfolioRequest request) {
        String tsCode = trimToEmpty(request.getTsCode());
        if (tsCode.isEmpty()) {
            return FundPortfolioResponse.newBuilder().build();
        }
        String marketScope = normalizeMarketScope(request.getMarketScope());
        // 持仓只有中国基金数据：us 返回空，all 返回中国部分
        if (MARKET_SCOPE_US.equals(marketScope)) {
            return FundPortfolioResponse.newBuilder().build();
        }
        try {
            FundPortfolioResponse.Builder response = FundPortfolioResponse.newBuilder();
            List<FundPortfolio> portfolios = fundQueryService.getFundPortfolio(
                    tsCode, request.getStartDateTimestamp(), request.getEndDateTimestamp());
            if (portfolios != null) {
                for (FundPortfolio portfolio : portfolios) {
                    if (portfolio != null) {
                        response.addItems(toFundPortfolioItem(portfolio));
                    }
                }
            }
            return response.build();
        } catch (Exception e) {
            log.error("Error occurred while getting fund portfolio for tsCode: {}, dateRange: {}-{}",
                    tsCode, request.getStartDateTimestamp(), request.getEndDateTimestamp(), e);
            return FundPortfolioResponse.newBuilder().build();
        }
    }

    @Override
    public FundPortfolioBySymbolResponse getFundPortfolioBySymbol(FundPortfolioBySymbolRequest request) {
        String symbol = trimToEmpty(request.getSymbol());
        if (symbol.isEmpty()) {
            return FundPortfolioBySymbolResponse.newBuilder().build();
        }
        String marketScope = normalizeMarketScope(request.getMarketScope());
        // 持仓只有中国基金数据：us 返回空，all 返回中国部分
        if (MARKET_SCOPE_US.equals(marketScope)) {
            return FundPortfolioBySymbolResponse.newBuilder().build();
        }
        try {
            FundPortfolioBySymbolResponse.Builder response = FundPortfolioBySymbolResponse.newBuilder();
            List<FundPortfolio> portfolios = fundQueryService.getFundPortfolioBySymbol(
                    symbol, request.getStartDateTimestamp(), request.getEndDateTimestamp());
            if (portfolios != null) {
                for (FundPortfolio portfolio : portfolios) {
                    if (portfolio != null) {
                        response.addItems(toFundPortfolioItem(portfolio));
                    }
                }
            }
            return response.build();
        } catch (Exception e) {
            log.error("Error occurred while getting fund portfolio for symbol: {}, dateRange: {}-{}",
                    symbol, request.getStartDateTimestamp(), request.getEndDateTimestamp(), e);
            return FundPortfolioBySymbolResponse.newBuilder().build();
        }
    }

    @Override
    public TriggerSearchIndexSyncResponse triggerUsFundsIndexSync(TriggerSearchIndexSyncRequest request) {
        try {
            OffExchangeMeiliSyncCoordinator.TriggerResult result = meiliSyncCoordinator.triggerUsFundsFullSync();
            return TriggerSearchIndexSyncResponse.newBuilder()
                    .setAccepted(result.isAccepted())
                    .setReason(result.reason())
                    .build();
        } catch (Exception e) {
            log.error("Error occurred while triggering us_funds index sync", e);
            return TriggerSearchIndexSyncResponse.newBuilder()
                    .setAccepted(false)
                    .setReason(e.getMessage() == null ? "触发全量同步失败" : e.getMessage())
                    .build();
        }
    }

    // ========== 实体 → proto 映射 ==========

    private FundInfoItem toFundInfoItem(FundInfo fund) {
        FundInfoItem.Builder item = FundInfoItem.newBuilder()
                .setTsCode(nullToEmpty(fund.getTsCode()))
                .setName(nullToEmpty(fund.getName()))
                // 新契约的 market 表示市场 cn / us；库里旧字段 E/O 不写进这个字段
                .setMarket(MARKET_SCOPE_CN);
        setStringIfPresent(item::setManagement, fund.getManagement());
        setStringIfPresent(item::setCustodian, fund.getCustodian());
        setStringIfPresent(item::setFundType, fund.getFundType());
        setLongIfPresent(item::setFoundDate, fund.getFoundDate());
        setLongIfPresent(item::setDueDate, fund.getDueDate());
        setLongIfPresent(item::setListDate, fund.getListDate());
        setLongIfPresent(item::setIssueDate, fund.getIssueDate());
        setLongIfPresent(item::setDelistDate, fund.getDelistDate());
        setDoubleIfPresent(item::setIssueAmount, fund.getIssueAmount());
        setDoubleIfPresent(item::setMFee, fund.getMFee());
        setDoubleIfPresent(item::setCFee, fund.getCFee());
        setDoubleIfPresent(item::setDurationYear, fund.getDurationYear());
        setDoubleIfPresent(item::setPValue, fund.getPValue());
        setDoubleIfPresent(item::setMinAmount, fund.getMinAmount());
        setDoubleIfPresent(item::setExpReturn, fund.getExpReturn());
        setStringIfPresent(item::setBenchmark, fund.getBenchmark());
        setStringIfPresent(item::setStatus, fund.getStatus());
        setStringIfPresent(item::setInvestType, fund.getInvestType());
        setStringIfPresent(item::setType, fund.getType());
        setStringIfPresent(item::setTrustee, fund.getTrustee());
        setLongIfPresent(item::setPurcStartDate, fund.getPurcStartDate());
        setLongIfPresent(item::setRedmStartDate, fund.getRedmStartDate());
        return item.build();
    }

    private FundInfoItem toUsFundInfoItem(UsFundInfo fund) {
        FundInfoItem.Builder item = FundInfoItem.newBuilder()
                .setTsCode(nullToEmpty(fund.getTsCode()))
                .setName(nullToEmpty(fund.getName()))
                .setMarket(MARKET_SCOPE_US);
        setStringIfPresent(item::setFundType, resolveUsFundType(fund.getAssetType()));
        setStringIfPresent(item::setCurrency, fund.getPriceCurrency());
        setStringIfPresent(item::setExchange, fund.getExchangeCode());
        return item.build();
    }

    private FundSearchItem toFundSearchItem(FundInfo fund) {
        FundSearchItem.Builder item = FundSearchItem.newBuilder()
                .setTsCode(nullToEmpty(fund.getTsCode()))
                .setName(nullToEmpty(fund.getName()));
        setStringIfPresent(item::setManagement, fund.getManagement());
        setStringIfPresent(item::setFundType, fund.getFundType());
        setLongIfPresent(item::setFoundDate, fund.getFoundDate());
        setStringIfPresent(item::setBenchmark, fund.getBenchmark());
        return item.build();
    }

    private FundSearchItem toUsFundSearchItem(UsFundInfo fund) {
        FundSearchItem.Builder item = FundSearchItem.newBuilder()
                .setTsCode(nullToEmpty(fund.getTsCode()))
                .setName(nullToEmpty(fund.getName()));
        setStringIfPresent(item::setFundType, resolveUsFundType(fund.getAssetType()));
        return item.build();
    }

    private FundNavItem toFundNavItem(FundNav nav) {
        FundNavItem.Builder item = FundNavItem.newBuilder()
                .setTsCode(nullToEmpty(nav.getTsCode()));
        // annDate / unitNav / adjNav 等数据库可空列必须判空后再赋值，不能直接拆箱
        setLongIfPresent(item::setAnnDate, nav.getAnnDate());
        setLongIfPresent(item::setNavDate, nav.getNavDate());
        setDoubleIfPresent(item::setUnitNav, nav.getUnitNav());
        setDoubleIfPresent(item::setAccumNav, nav.getAccumNav());
        setDoubleIfPresent(item::setAccumDiv, nav.getAccumDiv());
        setDoubleIfPresent(item::setNetAsset, nav.getNetAsset());
        setDoubleIfPresent(item::setTotalNetAsset, nav.getTotalNetAsset());
        setDoubleIfPresent(item::setAdjNav, nav.getAdjNav());
        AvailabilityCutoff.setWrittenAtIfPresent(item::setWrittenAt, nav.getWrittenAt());
        if (nav.getDataRevision() != null) {
            item.setDataRevision(nav.getDataRevision());
        }
        item.setCreatedAt("");
        return item.build();
    }

    private FundNavItem toUsFundNavItem(UsFundNav nav) {
        FundNavItem.Builder item = FundNavItem.newBuilder()
                .setTsCode(nullToEmpty(nav.getTsCode()));
        LocalDate navDate = nav.getNavDate();
        if (navDate != null) {
            item.setNavDate(MarketDateMillis.toNewYorkEpochMilli(navDate));
        }
        setDoubleIfPresent(item::setUnitNav, nav.getUnitNav());
        setDoubleIfPresent(item::setAdjNav, nav.getAdjNav());
        AvailabilityCutoff.setWrittenAtIfPresent(item::setWrittenAt, nav.getWrittenAt());
        if (nav.getDataRevision() != null) {
            item.setDataRevision(nav.getDataRevision());
        }
        item.setCreatedAt(AvailabilityCutoff.formatInstant(nav.getCreatedAt()));
        return item.build();
    }

    private String resolveUsFundType(String assetType) {
        if (assetType == null || assetType.isBlank()) {
            return US_FUND_TYPE;
        }
        return assetType;
    }

    private FundPortfolioItem toFundPortfolioItem(FundPortfolio portfolio) {
        FundPortfolioItem.Builder item = FundPortfolioItem.newBuilder()
                .setTsCode(nullToEmpty(portfolio.getTsCode()))
                .setSymbol(nullToEmpty(portfolio.getSymbol()));
        setLongIfPresent(item::setAnnDate, portfolio.getAnnDate());
        setLongIfPresent(item::setEndDate, portfolio.getEndDate());
        setDoubleIfPresent(item::setMkv, portfolio.getMkv());
        setDoubleIfPresent(item::setAmount, portfolio.getAmount());
        setDoubleIfPresent(item::setSktMkvRatio, portfolio.getStkMkvRatio());
        setDoubleIfPresent(item::setSktFloatRatio, portfolio.getStkFloatRatio());
        return item.build();
    }

    // ========== 归一化与空值工具 ==========

    private String normalizeUsFundTsCode(String tsCode, String marketScope) {
        String trimmed = trimToEmpty(tsCode);
        if (trimmed.isEmpty()) {
            return trimmed;
        }
        String upper = trimmed.toUpperCase(Locale.ROOT);
        if (MARKET_SCOPE_US.equals(marketScope) || upper.endsWith(".US")) {
            return TiingoTsCodeNormalizer.normalizeUsEquity(trimmed);
        }
        return trimmed;
    }

    private String normalizeUsFundSearchQuery(String query) {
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

    private String normalizeMarketScope(String marketScope) {
        String normalized = trimToEmpty(marketScope).toLowerCase(Locale.ROOT);
        if (MARKET_SCOPE_US.equals(normalized)) {
            return MARKET_SCOPE_US;
        }
        if (MARKET_SCOPE_ALL.equals(normalized)) {
            return MARKET_SCOPE_ALL;
        }
        // 空值按 cn
        return MARKET_SCOPE_CN;
    }

    private String trimToEmpty(String value) {
        return value == null ? "" : value.trim();
    }

    private String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    private void setStringIfPresent(Consumer<String> setter, String value) {
        if (value != null) {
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
}
