package world.willfrog.alphafrogmicro.asset.onexchange.query;

import com.meilisearch.sdk.Index;
import com.meilisearch.sdk.SearchRequest;
import com.meilisearch.sdk.model.SearchResult;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import world.willfrog.alphafrogmicro.asset.onexchange.meili.MeiliClientProvider;
import world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.calendar.TradeCalendarDao;
import world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.common.DataCompletenessDao;
import world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.index.IndexDailyBasicDao;
import world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.index.IndexInfoDao;
import world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.index.IndexQuoteDao;
import world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.index.IndexWeightDao;
import world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.index.SwIndustryClassifyDao;
import world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.index.SwIndustryMemberDao;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.index.IndexDaily;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.index.IndexDailyBasic;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.index.IndexInfo;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.index.IndexWeight;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.index.SwIndustryClassify;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.index.SwIndustryMember;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 指数、交易日历与申万行业查询的领域实现。
 *
 * 新契约 OnExchangeIndexCalendarService 与旧契约 DomesticIndexService 的兼容实现都调用这里，
 * 数据库访问、MeiliSearch 检索与申万行业过滤逻辑只写一份；这里不出现任何 proto 类型。
 */
@Slf4j
@Service
public class IndexQueryServiceImpl implements IndexQueryService {

    /** 指数检索使用的 MeiliSearch 索引名，与旧服务一致 */
    private static final String MEILI_INDEX_NAME = "indices";
    /** 旧 searchDomesticIndex 的固定返回条数 */
    private static final int SEARCH_LIMIT = 200;
    /** 交易日历的兜底交易所，与旧实现一致 */
    private static final String DEFAULT_EXCHANGE = "SSE";
    /** 申万行业分类默认数据来源；抓取服务未显式指定 src 时写 SW2021 */
    private static final String DEFAULT_SW_SRC = "SW2021";

    private final IndexInfoDao indexInfoDao;
    private final IndexQuoteDao indexQuoteDao;
    private final IndexDailyBasicDao indexDailyBasicDao;
    private final IndexWeightDao indexWeightDao;
    private final TradeCalendarDao tradeCalendarDao;
    private final DataCompletenessDao dataCompletenessDao;
    private final SwIndustryMemberDao swIndustryMemberDao;
    private final SwIndustryClassifyDao swIndustryClassifyDao;
    private final MeiliClientProvider meiliClientProvider;

    public IndexQueryServiceImpl(IndexInfoDao indexInfoDao,
                                 IndexQuoteDao indexQuoteDao,
                                 IndexDailyBasicDao indexDailyBasicDao,
                                 IndexWeightDao indexWeightDao,
                                 TradeCalendarDao tradeCalendarDao,
                                 DataCompletenessDao dataCompletenessDao,
                                 SwIndustryMemberDao swIndustryMemberDao,
                                 SwIndustryClassifyDao swIndustryClassifyDao,
                                 MeiliClientProvider meiliClientProvider) {
        this.indexInfoDao = indexInfoDao;
        this.indexQuoteDao = indexQuoteDao;
        this.indexDailyBasicDao = indexDailyBasicDao;
        this.indexWeightDao = indexWeightDao;
        this.tradeCalendarDao = tradeCalendarDao;
        this.dataCompletenessDao = dataCompletenessDao;
        this.swIndustryMemberDao = swIndustryMemberDao;
        this.swIndustryClassifyDao = swIndustryClassifyDao;
        this.meiliClientProvider = meiliClientProvider;
    }

    @Override
    public IndexInfo findIndexInfoByTsCode(String tsCode) {
        if (tsCode == null || tsCode.isBlank()) {
            return null;
        }
        try {
            List<IndexInfo> indexInfoList = indexInfoDao.getIndexInfoByTsCode(tsCode, 1, 0);
            return indexInfoList == null || indexInfoList.isEmpty() ? null : indexInfoList.get(0);
        } catch (Exception e) {
            // 与旧 getDomesticIndexInfoByTsCode 一致：数据库异常时按「未找到」处理
            log.error("Error occurred while getting index info for tsCode: {}", tsCode, e);
            return null;
        }
    }

    @Override
    public List<IndexInfo> searchIndices(String keyword, int limit) {
        return searchIndices(keyword, limit, false);
    }

    @Override
    public List<IndexInfo> searchIndices(String keyword, int limit, boolean includeNoQuoteIndices) {
        if (keyword == null || keyword.isBlank()) {
            return List.of();
        }
        String normalizedQuery = keyword.trim();
        int effectiveLimit = limit > 0 ? limit : SEARCH_LIMIT;
        if (meiliClientProvider.enabled()) {
            try {
                Index index = meiliClientProvider.getClient().index(MEILI_INDEX_NAME);
                var request = SearchRequest.builder()
                        .q(normalizedQuery)
                        .limit(effectiveLimit)
                        .sort(new String[]{"has_daily:desc"});
                if (!includeNoQuoteIndices) {
                    request.filter(new String[]{"has_daily = 1"});
                }
                SearchResult searchResult = (SearchResult) index.search(request.build());
                List<IndexInfo> indices = new ArrayList<>();
                for (Object hitObj : searchResult.getHits()) {
                    if (!(hitObj instanceof Map<?, ?> hit)) {
                        continue;
                    }
                    // 新同步写入的文档里 ts_code 是原始值，直接读取，不再从文档 ID 反推
                    IndexInfo indexInfo = new IndexInfo();
                    indexInfo.setTsCode(stringValue(hit.get("ts_code")));
                    indexInfo.setName(stringValue(hit.get("name")));
                    indexInfo.setFullName(stringValue(hit.get("full_name")));
                    indexInfo.setMarket(stringValue(hit.get("market")));
                    indexInfo.setHasDaily(intValue(hit.get("has_daily")));
                    indices.add(indexInfo);
                }
                // 引擎正常返回（包括零条）时直接以引擎结果为准，只有调用异常才回退关系库查询
                return indices;
            } catch (Exception e) {
                log.warn("MeiliSearch query failed for index search query={}, fall back to DB", normalizedQuery, e);
            }
        }
        try {
            List<IndexInfo> indexInfoList = indexInfoDao.searchIndexInfoWithDailyFilter(
                    normalizedQuery, effectiveLimit, 0, includeNoQuoteIndices);
            return indexInfoList == null ? List.of() : indexInfoList;
        } catch (Exception e) {
            log.error("Error occurred while searching index info with query: {}", normalizedQuery, e);
            return List.of();
        }
    }

    @Override
    public List<IndexDaily> getIndexDailyByTsCodeAndDateRange(String tsCode, long startDate, long endDate) {
        return safeList(indexQuoteDao.getIndexDailiesByTsCodeAndDateRange(tsCode, startDate, endDate));
    }

    @Override
    public List<IndexDailyBasic> getIndexDailyBasicsByTsCodeAndDateRange(String tsCode, long startDate, long endDate) {
        return safeList(indexDailyBasicDao.getByTsCodeAndDateRange(tsCode, startDate, endDate));
    }

    @Override
    public IndexCompleteness getIndexCompleteness(String tsCode, long startDate, long endDate) {
        // 与旧 IndexDataCompletenessService 相同：境内指数以 SSE 交易日历为准
        List<Long> tradingDates = safeList(tradeCalendarDao.getTradingDatesByRange(DEFAULT_EXCHANGE, startDate, endDate));
        List<Long> existingDates = safeList(dataCompletenessDao.getExistingDates(
                "alphafrog_index_daily", "ts_code", "trade_date", tsCode, startDate, endDate));

        Set<Long> tradingDateSet = new HashSet<>(tradingDates);
        tradingDateSet.remove(null);
        Set<Long> existingDateSet = new HashSet<>(existingDates);
        existingDateSet.remove(null);

        Set<Long> missing = new HashSet<>(tradingDateSet);
        missing.removeAll(existingDateSet);
        List<Long> missingDates = missing.stream().sorted().toList();

        // 不带 Redis 状态缓存，无法判断「连续两轮不完整」的上游缺口冷却，恒为 false
        return new IndexCompleteness(missing.isEmpty(), tradingDateSet.size(), existingDateSet.size(),
                missing.size(), missingDates, false);
    }

    @Override
    public List<IndexDaily> getIndexDailyByTradeDate(long tradeDate) {
        try {
            return safeList(indexQuoteDao.getIndexDailiesByTradeDate(tradeDate));
        } catch (Exception e) {
            log.error("Error occurred while getting index daily data for tradeDate: {}", tradeDate, e);
            return List.of();
        }
    }

    @Override
    public List<IndexWeight> getIndexWeightsByTsCodeAndDateRange(String tsCode, long startDate, long endDate) {
        return safeList(indexWeightDao.getIndexWeightsByTsCodeAndDateRange(tsCode, startDate, endDate));
    }

    @Override
    public List<IndexWeight> getIndexWeightsByConCodeAndDateRange(String conCode, long startDate, long endDate) {
        return safeList(indexWeightDao.getIndexWeightsByConCodeAndDateRange(conCode, startDate, endDate));
    }

    @Override
    public TradingDayStatus isTradingDay(String exchange, long date) {
        String normalizedExchange = normalizeExchange(exchange);
        try {
            int records = tradeCalendarDao.countCalendarRecordsByDate(normalizedExchange, date);
            int openDays = tradeCalendarDao.countTradingDaysByDate(normalizedExchange, date);
            return new TradingDayStatus(normalizedExchange, date, records > 0, openDays > 0);
        } catch (Exception e) {
            log.error("Error occurred while checking trading day: exchange={}, date={}", normalizedExchange, date, e);
            return new TradingDayStatus(normalizedExchange, date, false, false);
        }
    }

    @Override
    public TradingDaysCount getTradingDaysCountByDateRange(String exchange, long startDate, long endDate) {
        String normalizedExchange = normalizeExchange(exchange);
        if (startDate > endDate) {
            log.warn("Invalid trading days date range: exchange={}, startDate={}, endDate={}",
                    normalizedExchange, startDate, endDate);
            return new TradingDaysCount(normalizedExchange, startDate, endDate, 0, 0L, 0L);
        }
        try {
            int count = tradeCalendarDao.countTradingDaysByRange(normalizedExchange, startDate, endDate);
            List<Long> tradingDates = safeList(
                    tradeCalendarDao.getTradingDatesByRange(normalizedExchange, startDate, endDate));
            long firstTradingDate = tradingDates.isEmpty() ? 0L : tradingDates.get(0);
            long lastTradingDate = tradingDates.isEmpty() ? 0L : tradingDates.get(tradingDates.size() - 1);
            return new TradingDaysCount(normalizedExchange, startDate, endDate, count,
                    firstTradingDate, lastTradingDate);
        } catch (Exception e) {
            log.error("Error occurred while counting trading days: exchange={}, dateRange={}-{}",
                    normalizedExchange, startDate, endDate, e);
            return new TradingDaysCount(normalizedExchange, startDate, endDate, 0, 0L, 0L);
        }
    }

    @Override
    public List<SwIndustryMember> getSwIndustryMembers(String tsCode,
                                                       String industryCode,
                                                       String level,
                                                       String isNew,
                                                       int offset,
                                                       int limit) {
        String normalizedLevel = normalizeLevel(level);
        List<SwIndustryMember> candidates;
        if (tsCode != null && !tsCode.isBlank()) {
            candidates = safeList(swIndustryMemberDao.getByTsCode(tsCode.trim()));
        } else if (industryCode != null && !industryCode.isBlank()) {
            candidates = loadMembersByIndustryCode(industryCode.trim(), normalizedLevel);
        } else {
            // 现有 DAO 没有「整表按 is_new 过滤」的方法；缺少股票代码或行业代码时返回空列表
            return List.of();
        }

        List<SwIndustryMember> filtered = new ArrayList<>();
        for (SwIndustryMember member : candidates) {
            if (member == null) {
                continue;
            }
            if (!matchesIndustry(member, industryCode, normalizedLevel)) {
                continue;
            }
            if (isNew != null && !isNew.isBlank()
                    && !isNew.trim().equalsIgnoreCase(Objects.toString(member.getIsNew(), ""))) {
                continue;
            }
            filtered.add(member);
        }
        return applyPage(filtered, offset, limit);
    }

    @Override
    public List<StockSwIndustryInfo> getStockSwIndustryInfo(String tsCode,
                                                            String industryCode,
                                                            String level,
                                                            int offset,
                                                            int limit) {
        String normalizedLevel = normalizeLevel(level);
        List<SwIndustryClassify> classifies = loadClassifies(normalizedLevel);
        List<StockSwIndustryInfo> results = new ArrayList<>();

        if (tsCode != null && !tsCode.isBlank()) {
            List<SwIndustryMember> members = safeList(swIndustryMemberDao.getByTsCode(tsCode.trim()));
            for (SwIndustryMember member : members) {
                if (member == null) {
                    continue;
                }
                addClassifyItems(results, member.getTsCode(), member, classifies);
            }
        } else {
            for (SwIndustryClassify classify : classifies) {
                if (classify != null) {
                    results.add(toStockSwIndustryInfo("", classify));
                }
            }
        }

        if (industryCode != null && !industryCode.isBlank()) {
            String target = industryCode.trim();
            results.removeIf(item -> !target.equalsIgnoreCase(Objects.toString(item.getIndustryCode(), "")));
        }
        return applyPage(results, offset, limit);
    }

    /** 按行业代码与层级取成分股：层级为空时依次匹配 L1/L2/L3 并去重 */
    private List<SwIndustryMember> loadMembersByIndustryCode(String industryCode, String level) {
        if ("L1".equals(level)) {
            return safeList(swIndustryMemberDao.getByL1Code(industryCode));
        }
        if ("L2".equals(level)) {
            return safeList(swIndustryMemberDao.getByL2Code(industryCode));
        }
        if ("L3".equals(level)) {
            return safeList(swIndustryMemberDao.getByL3Code(industryCode));
        }
        Map<String, SwIndustryMember> merged = new LinkedHashMap<>();
        for (List<SwIndustryMember> rows : List.of(
                safeList(swIndustryMemberDao.getByL1Code(industryCode)),
                safeList(swIndustryMemberDao.getByL2Code(industryCode)),
                safeList(swIndustryMemberDao.getByL3Code(industryCode)))) {
            for (SwIndustryMember member : rows) {
                if (member != null) {
                    merged.putIfAbsent(memberKey(member), member);
                }
            }
        }
        return new ArrayList<>(merged.values());
    }

    /** 取申万行业分类；level 为空时取该数据源的全部层级 */
    private List<SwIndustryClassify> loadClassifies(String level) {
        if (level == null || level.isEmpty()) {
            return safeList(swIndustryClassifyDao.getBySrc(DEFAULT_SW_SRC));
        }
        return safeList(swIndustryClassifyDao.getByLevelAndSrc(level, DEFAULT_SW_SRC));
    }

    /** 把一只股票在 L1/L2/L3 上的行业归属按分类表展开成条目 */
    private void addClassifyItems(List<StockSwIndustryInfo> results,
                                  String tsCode,
                                  SwIndustryMember member,
                                  List<SwIndustryClassify> classifies) {
        addClassifyItem(results, tsCode, member.getL1Code(), "L1", classifies);
        addClassifyItem(results, tsCode, member.getL2Code(), "L2", classifies);
        addClassifyItem(results, tsCode, member.getL3Code(), "L3", classifies);
    }

    private void addClassifyItem(List<StockSwIndustryInfo> results,
                                 String tsCode,
                                 String indexCode,
                                 String level,
                                 List<SwIndustryClassify> classifies) {
        if (indexCode == null || indexCode.isBlank()) {
            return;
        }
        for (SwIndustryClassify classify : classifies) {
            if (classify == null) {
                continue;
            }
            if (indexCode.equalsIgnoreCase(Objects.toString(classify.getIndexCode(), ""))
                    && level.equalsIgnoreCase(Objects.toString(classify.getLevel(), ""))) {
                results.add(toStockSwIndustryInfo(tsCode, classify));
                return;
            }
        }
    }

    private StockSwIndustryInfo toStockSwIndustryInfo(String tsCode, SwIndustryClassify classify) {
        return new StockSwIndustryInfo(
                Objects.toString(tsCode, ""),
                Objects.toString(classify.getIndexCode(), ""),
                Objects.toString(classify.getIndustryCode(), ""),
                Objects.toString(classify.getIndustryName(), ""),
                Objects.toString(classify.getLevel(), ""),
                Objects.toString(classify.getParentCode(), ""),
                Objects.toString(classify.getIsPub(), ""),
                Objects.toString(classify.getSrc(), ""),
                Objects.toString(classify.getExtended(), ""));
    }

    private boolean matchesIndustry(SwIndustryMember member, String industryCode, String level) {
        if (industryCode == null || industryCode.isBlank()) {
            return true;
        }
        String target = industryCode.trim();
        if ("L1".equals(level)) {
            return target.equalsIgnoreCase(Objects.toString(member.getL1Code(), ""));
        }
        if ("L2".equals(level)) {
            return target.equalsIgnoreCase(Objects.toString(member.getL2Code(), ""));
        }
        if ("L3".equals(level)) {
            return target.equalsIgnoreCase(Objects.toString(member.getL3Code(), ""));
        }
        return target.equalsIgnoreCase(Objects.toString(member.getL1Code(), ""))
                || target.equalsIgnoreCase(Objects.toString(member.getL2Code(), ""))
                || target.equalsIgnoreCase(Objects.toString(member.getL3Code(), ""));
    }

    private static String memberKey(SwIndustryMember member) {
        return Objects.toString(member.getTsCode(), "")
                + "|" + Objects.toString(member.getL1Code(), "")
                + "|" + Objects.toString(member.getL2Code(), "")
                + "|" + Objects.toString(member.getL3Code(), "")
                + "|" + Objects.toString(member.getInDate(), "")
                + "|" + Objects.toString(member.getOutDate(), "");
    }

    /** 交易所标识归一：空值回落 SSE，其余去空格转大写 */
    private static String normalizeExchange(String exchange) {
        if (exchange == null || exchange.isBlank()) {
            return DEFAULT_EXCHANGE;
        }
        return exchange.trim().toUpperCase(Locale.ROOT);
    }

    /** 行业层级归一：非法值按「未指定」处理 */
    private static String normalizeLevel(String level) {
        if (level == null || level.isBlank()) {
            return "";
        }
        String normalized = level.trim().toUpperCase(Locale.ROOT);
        return switch (normalized) {
            case "L1", "L2", "L3" -> normalized;
            default -> "";
        };
    }

    private static <T> List<T> applyPage(List<T> rows, int offset, int limit) {
        int from = Math.max(0, offset);
        if (from >= rows.size()) {
            return List.of();
        }
        if (limit <= 0) {
            return rows.subList(from, rows.size());
        }
        int to = Math.min(rows.size(), from + limit);
        return rows.subList(from, to);
    }

    private static String stringValue(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private static int intValue(Object value) {
        if (value instanceof Number number) {
            return number.intValue();
        }
        if (value instanceof Boolean bool) {
            return bool ? 1 : 0;
        }
        if (value != null) {
            try {
                return Integer.parseInt(String.valueOf(value));
            } catch (NumberFormatException ignored) {
                return 0;
            }
        }
        return 0;
    }

    private static <T> List<T> safeList(List<T> input) {
        return input == null ? List.of() : input;
    }
}
