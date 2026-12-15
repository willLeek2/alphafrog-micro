package world.willfrog.alphafrogmicro.asset.offexchange.query;

import com.meilisearch.sdk.Index;
import com.meilisearch.sdk.SearchRequest;
import com.meilisearch.sdk.model.SearchResult;
import lombok.extern.slf4j.Slf4j;
import org.springframework.core.env.Environment;
import org.springframework.dao.DataAccessException;
import org.springframework.stereotype.Service;
import world.willfrog.alphafrogmicro.asset.offexchange.meili.OffExchangeMeiliClientProvider;
import world.willfrog.alphafrogmicro.market.persistence.dao.offexchange.fund.FundInfoDao;
import world.willfrog.alphafrogmicro.market.persistence.dao.offexchange.fund.FundNavDao;
import world.willfrog.alphafrogmicro.market.persistence.dao.offexchange.fund.FundPortfolioDao;
import world.willfrog.alphafrogmicro.market.persistence.dao.offexchange.usfund.UsFundInfoDao;
import world.willfrog.alphafrogmicro.market.persistence.dao.offexchange.usfund.UsFundNavDao;
import world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.etf.share.EtfShareSizeDao;
import world.willfrog.alphafrogmicro.market.persistence.pojo.offexchange.fund.FundInfo;
import world.willfrog.alphafrogmicro.market.persistence.pojo.offexchange.fund.FundNav;
import world.willfrog.alphafrogmicro.market.persistence.pojo.offexchange.fund.FundPortfolio;
import world.willfrog.alphafrogmicro.market.persistence.pojo.offexchange.usfund.UsFundInfo;
import world.willfrog.alphafrogmicro.market.persistence.pojo.offexchange.usfund.UsFundNav;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.etf.EtfShareSize;
import world.willfrog.alphafrogmicro.market.persistence.tiingo.MarketDateMillis;
import world.willfrog.alphafrogmicro.market.persistence.tiingo.TiingoTsCodeNormalizer;

import java.sql.SQLException;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 场外资产查询领域服务实现。
 *
 * 境内公募基金的检索逻辑照搬旧 {@code DomesticFundServiceImpl.searchDomesticFundInfo}：
 * MeiliSearch 正常返回（包括零条）直接以引擎结果为准，只有引擎调用抛异常才回数据库；
 * 回退时用代码片段模糊查询 + 名称模糊查询并去重（缺陷 1「LIKE 改精确匹配」的配套修复）。
 *
 * 美国共同基金走 alphafrog_us_fund_info / alphafrog_us_fund_nav：缺表（PostgreSQL SQLState 42P01，
 * 或异常链消息严格匹配 relation "..." does not exist）时返回空列表并记 warn，不把缺表错误抛给调用方。
 * 关键词为 "%" 或空串时跳过 MeiliSearch，直接 SQL LIMIT；其它关键词先查 us_funds，引擎异常时再按 ts_code 精确回数据库。
 */
@Slf4j
@Service
public class FundQueryServiceImpl implements FundQueryService {

    static final String MEILI_ENABLED_PROP = "advanced.meili-enabled";
    static final String FUND_INDEX = "funds";
    static final String US_FUND_INDEX = "us_funds";
    static final String SQL_LIST_QUERY = "%";

    /** 旧实现 MeiliSearch 检索固定 100 条。 */
    static final int MEILI_SEARCH_LIMIT = 100;
    /** 旧实现数据库兜底两条查询各取 50 条、offset 0。 */
    static final int DB_SEARCH_LIMIT = 50;
    /** 旧实现按代码查详情固定 limit 100、offset 0。 */
    static final int FUND_INFO_PAGE_LIMIT = 100;

    private final FundInfoDao fundInfoDao;
    private final FundNavDao fundNavDao;
    private final FundPortfolioDao fundPortfolioDao;
    private final EtfShareSizeDao etfShareSizeDao;
    private final UsFundInfoDao usFundInfoDao;
    private final UsFundNavDao usFundNavDao;
    private final OffExchangeMeiliClientProvider meiliClientProvider;
    private final Environment environment;

    public FundQueryServiceImpl(FundInfoDao fundInfoDao,
                                FundNavDao fundNavDao,
                                FundPortfolioDao fundPortfolioDao,
                                EtfShareSizeDao etfShareSizeDao,
                                UsFundInfoDao usFundInfoDao,
                                UsFundNavDao usFundNavDao,
                                OffExchangeMeiliClientProvider meiliClientProvider,
                                Environment environment) {
        this.fundInfoDao = fundInfoDao;
        this.fundNavDao = fundNavDao;
        this.fundPortfolioDao = fundPortfolioDao;
        this.etfShareSizeDao = etfShareSizeDao;
        this.usFundInfoDao = usFundInfoDao;
        this.usFundNavDao = usFundNavDao;
        this.meiliClientProvider = meiliClientProvider;
        this.environment = environment;
    }

    @Override
    public List<FundInfo> findFundInfoByTsCode(String tsCode) {
        List<FundInfo> rows = fundInfoDao.getFundInfoByTsCode(tsCode, FUND_INFO_PAGE_LIMIT, 0);
        return rows == null ? List.of() : rows;
    }

    @Override
    public List<FundInfo> searchFunds(String keyword, int limit) {
        String normalizedQuery = keyword == null ? "" : keyword.trim();
        if (normalizedQuery.isEmpty()) {
            return List.of();
        }
        int resultLimit = limit > 0 ? limit : MEILI_SEARCH_LIMIT;

        if (isMeiliEnabled()) {
            try {
                Index index = meiliClientProvider.getClient().index(FUND_INDEX);
                SearchResult searchResult = (SearchResult) index.search(
                        SearchRequest.builder().q(normalizedQuery).limit(MEILI_SEARCH_LIMIT).build());
                // 引擎正常返回（包括零条）时直接以引擎结果为准，只有调用异常才回退关系库查询
                return toFundInfosFromMeiliHits(searchResult.getHits(), resultLimit);
            } catch (Exception e) {
                log.warn("MeiliSearch query failed for fund search query={}, fall back to DB",
                        normalizedQuery, e);
            }
        }

        try {
            List<FundInfo> merged = new ArrayList<>();
            List<FundInfo> byCode = fundInfoDao.searchFundInfoByTsCodeLike(
                    normalizedQuery, DB_SEARCH_LIMIT, 0);
            if (byCode != null) {
                merged.addAll(byCode);
            }
            List<FundInfo> byName = fundInfoDao.getFundInfoByName(
                    normalizedQuery, DB_SEARCH_LIMIT, 0);
            if (byName != null) {
                merged.addAll(byName);
            }
            return dedupeByTsCode(merged, resultLimit);
        } catch (Exception e) {
            log.error("Error occurred while searching fund info with query: {}", normalizedQuery, e);
            return List.of();
        }
    }

    @Override
    public List<FundNav> getFundNavs(String tsCode, long startDate, long endDate) {
        List<FundNav> rows = fundNavDao.getFundNavsByTsCodeAndDateRange(tsCode, startDate, endDate);
        return rows == null ? List.of() : rows;
    }

    @Override
    public List<FundPortfolio> getFundPortfolio(String tsCode, long startDate, long endDate) {
        List<FundPortfolio> rows = fundPortfolioDao.getFundPortfolioByTsCodeAndDateRange(
                tsCode, startDate, endDate);
        return rows == null ? List.of() : rows;
    }

    @Override
    public List<FundPortfolio> getFundPortfolioBySymbol(String symbol, long startDate, long endDate) {
        List<FundPortfolio> rows = fundPortfolioDao.getFundPortfolioBySymbolAndDateRange(
                symbol, startDate, endDate);
        return rows == null ? List.of() : rows;
    }

    @Override
    public List<EtfShareSize> getEtfShareSizes(String tsCode, long startDate, long endDate) {
        List<EtfShareSize> rows = etfShareSizeDao.getByTsCodeAndDateRange(tsCode, startDate, endDate);
        return rows == null ? List.of() : rows;
    }

    @Override
    public List<UsFundInfo> findUsFundInfoByTsCode(String tsCode) {
        try {
            UsFundInfo row = lookupUsFund(tsCode);
            return row == null ? List.of() : List.of(row);
        } catch (DataAccessException e) {
            if (isMissingTable(e)) {
                log.warn("Tiingo 美国共同基金信息表尚未建表，返回空: {}", e.getMessage());
                return List.of();
            }
            throw e;
        }
    }

    @Override
    public List<UsFundInfo> searchUsFunds(String keyword, int limit) {
        String normalizedQuery = keyword == null ? "" : keyword.trim();
        int pageLimit = limit > 0 ? limit : MEILI_SEARCH_LIMIT;
        if (isSqlListQuery(normalizedQuery)) {
            return listUsFundsFromSql(pageLimit);
        }

        if (isMeiliEnabled()) {
            try {
                Index index = meiliClientProvider.getClient().index(US_FUND_INDEX);
                SearchResult searchResult = (SearchResult) index.search(
                        SearchRequest.builder().q(normalizedQuery).limit(MEILI_SEARCH_LIMIT).build());
                List<UsFundInfo> meiliHits = toUsFundInfosFromMeiliHits(searchResult.getHits(), pageLimit);
                if (meiliHits != null && !meiliHits.isEmpty()) {
                    return meiliHits;
                }
            } catch (Exception e) {
                log.warn("MeiliSearch query failed for us fund search query={}, fall back to exact DB match",
                        normalizedQuery, e);
            }
        }

        try {
            UsFundInfo row = lookupUsFund(normalizedQuery);
            return row == null ? List.of() : List.of(row);
        } catch (DataAccessException e) {
            if (isMissingTable(e)) {
                log.warn("Tiingo 美国共同基金信息表尚未建表，检索返回空: {}", e.getMessage());
                return List.of();
            }
            throw e;
        }
    }

    @Override
    public List<UsFundNav> getUsFundNavs(String tsCode, long startDate, long endDate) {
        String normalized = normalizeUsFundTsCode(tsCode);
        LocalDate start = MarketDateMillis.toNewYorkLocalDate(startDate);
        LocalDate end = MarketDateMillis.toNewYorkLocalDate(endDate);
        try {
            List<UsFundNav> rows = usFundNavDao.getByTsCodeAndDateRange(normalized, start, end);
            return rows == null ? List.of() : rows;
        } catch (DataAccessException e) {
            if (isMissingTable(e)) {
                log.warn("Tiingo 美国共同基金净值表尚未建表，返回空: {}", e.getMessage());
                return List.of();
            }
            throw e;
        }
    }

    private UsFundInfo lookupUsFund(String raw) {
        String normalized = normalizeUsFundTsCode(raw);
        UsFundInfo row = usFundInfoDao.getByTsCode(normalized);
        if (row != null) {
            return row;
        }
        if (!normalized.equals(raw) && raw != null && !raw.isBlank()) {
            row = usFundInfoDao.getByTsCode(raw.trim());
            if (row != null) {
                return row;
            }
        }
        String ticker = TiingoTsCodeNormalizer.toTiingoUsTicker(normalized);
        row = usFundInfoDao.getByTicker(ticker);
        if (row != null) {
            return row;
        }
        if (raw != null && !raw.isBlank() && !raw.equals(ticker)) {
            return usFundInfoDao.getByTicker(raw.trim());
        }
        return null;
    }

    private static String normalizeUsFundTsCode(String tsCode) {
        if (tsCode == null || tsCode.isBlank()) {
            return tsCode == null ? "" : tsCode.trim();
        }
        return TiingoTsCodeNormalizer.normalizeUsEquity(tsCode);
    }

    // ========== MeiliSearch / 数据库兜底 ==========

    private List<FundInfo> toFundInfosFromMeiliHits(List<?> hits, int resultLimit) {
        List<FundInfo> results = new ArrayList<>();
        if (hits == null) {
            return results;
        }
        for (Object hitObj : hits) {
            if (results.size() >= resultLimit) {
                break;
            }
            if (!(hitObj instanceof Map<?, ?> hit)) {
                continue;
            }
            FundInfo fundInfo = new FundInfo();
            // 新文档保留原始 ts_code（如 000001.OF），直接读取，不再从文档 ID 反解
            fundInfo.setTsCode(stringValue(hit.get("ts_code")));
            fundInfo.setName(stringValue(hit.get("name")));
            String management = stringValue(hit.get("management"));
            if (!management.isEmpty()) {
                fundInfo.setManagement(management);
            }
            String fundType = stringValue(hit.get("fund_type"));
            if (!fundType.isEmpty()) {
                fundInfo.setFundType(fundType);
            }
            String market = stringValue(hit.get("market"));
            if (!market.isEmpty()) {
                fundInfo.setMarket(market);
            }
            String benchmark = stringValue(hit.get("benchmark"));
            if (!benchmark.isEmpty()) {
                fundInfo.setBenchmark(benchmark);
            }
            results.add(fundInfo);
        }
        return results;
    }

    private List<UsFundInfo> listUsFundsFromSql(int pageLimit) {
        try {
            List<UsFundInfo> rows = usFundInfoDao.getAll(0, pageLimit);
            return rows == null ? List.of() : rows;
        } catch (DataAccessException e) {
            if (isMissingTable(e)) {
                log.warn("Tiingo 美国共同基金信息表尚未建表，检索返回空: {}", e.getMessage());
                return List.of();
            }
            throw e;
        }
    }

    private List<UsFundInfo> toUsFundInfosFromMeiliHits(List<?> hits, int resultLimit) {
        List<UsFundInfo> results = new ArrayList<>();
        if (hits == null) {
            return results;
        }
        for (Object hitObj : hits) {
            if (results.size() >= resultLimit) {
                break;
            }
            if (!(hitObj instanceof Map<?, ?> hit)) {
                continue;
            }
            UsFundInfo fundInfo = new UsFundInfo();
            fundInfo.setTsCode(stringValue(hit.get("ts_code")));
            fundInfo.setTicker(emptyToNull(stringValue(hit.get("ticker"))));
            fundInfo.setName(emptyToNull(stringValue(hit.get("name"))));
            fundInfo.setExchangeCode(emptyToNull(stringValue(hit.get("exchange_code"))));
            fundInfo.setAssetType(emptyToNull(stringValue(hit.get("asset_type"))));
            results.add(fundInfo);
        }
        return results;
    }

    private static boolean isSqlListQuery(String normalizedQuery) {
        return normalizedQuery.isEmpty() || SQL_LIST_QUERY.equals(normalizedQuery);
    }

    private String emptyToNull(String value) {
        return value == null || value.isEmpty() ? null : value;
    }

    /**
     * 代码片段模糊查询与名称模糊查询会命中同一只基金，按 ts_code 去重并保留先出现的记录。
     */
    private List<FundInfo> dedupeByTsCode(List<FundInfo> rows, int resultLimit) {
        Map<String, FundInfo> unique = new LinkedHashMap<>();
        for (FundInfo row : rows) {
            if (row == null) {
                continue;
            }
            String key = row.getTsCode() == null
                    ? "" : row.getTsCode().toUpperCase(Locale.ROOT);
            unique.putIfAbsent(key, row);
        }
        List<FundInfo> deduped = new ArrayList<>(unique.values());
        if (deduped.size() > resultLimit) {
            return new ArrayList<>(deduped.subList(0, resultLimit));
        }
        return deduped;
    }

    private String stringValue(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private boolean isMeiliEnabled() {
        return Boolean.parseBoolean(environment.getProperty(MEILI_ENABLED_PROP, "true"));
    }

    // ========== 缺表保护 ==========

    /**
     * PostgreSQL「关系（表）不存在」的原始错误消息，例如：
     * ERROR: relation "alphafrog_us_fund_info" does not exist
     *
     * 不能只判断消息里有没有 does not exist：列不存在（42703）和操作符不存在（42883）
     * 也会带这句话，按缺表吞掉会掩盖真正的 SQL 错误。
     */
    private static final Pattern MISSING_RELATION_MESSAGE =
            Pattern.compile("(?i)^(error:\\s*)?relation\\s+\"[^\"]+\"\\s+does not exist$");

    /**
     * 判断数据库异常是否由「表不存在」引起。
     * 依据 PostgreSQL SQLState 42P01，或异常链某层消息严格匹配「relation "..." does not exist」。
     * 只用于 Tiingo 新增的美国共同基金两张表；境内存量表的数据库异常照常向上抛。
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
}
