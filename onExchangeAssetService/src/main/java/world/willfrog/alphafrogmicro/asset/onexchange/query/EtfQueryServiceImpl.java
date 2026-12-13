package world.willfrog.alphafrogmicro.asset.onexchange.query;

import com.meilisearch.sdk.Index;
import com.meilisearch.sdk.SearchRequest;
import com.meilisearch.sdk.model.SearchResult;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import world.willfrog.alphafrogmicro.asset.onexchange.meili.MeiliClientProvider;
import world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.etf.EtfAdjFactorDao;
import world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.etf.EtfDailyDao;
import world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.etf.EtfInfoDao;
import world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.etf.share.EtfShareSizeDao;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.etf.EtfAdjFactor;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.etf.EtfDaily;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.etf.EtfInfo;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.etf.EtfShareSize;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * ETF 领域查询实现。
 *
 * 关键词检索沿用旧 DomesticListedAssetServiceImpl 的语义：
 * MeiliSearch 启用且调用成功时（包括正常返回零条）以引擎结果为准；
 * 引擎禁用或调用异常时回退数据库关键字模糊查询。
 */
@Slf4j
@Service
public class EtfQueryServiceImpl implements EtfQueryService {

    /** 与旧场内资产服务一致的索引名 */
    private static final String MEILI_ETF_INDEX = "etfs";
    private static final int DEFAULT_SEARCH_LIMIT = 20;
    private static final int MAX_SEARCH_LIMIT = 100;

    private final EtfInfoDao etfInfoDao;
    private final EtfDailyDao etfDailyDao;
    private final EtfAdjFactorDao etfAdjFactorDao;
    private final EtfShareSizeDao etfShareSizeDao;
    private final MeiliClientProvider meiliClientProvider;

    public EtfQueryServiceImpl(EtfInfoDao etfInfoDao,
                               EtfDailyDao etfDailyDao,
                               EtfAdjFactorDao etfAdjFactorDao,
                               EtfShareSizeDao etfShareSizeDao,
                               MeiliClientProvider meiliClientProvider) {
        this.etfInfoDao = etfInfoDao;
        this.etfDailyDao = etfDailyDao;
        this.etfAdjFactorDao = etfAdjFactorDao;
        this.etfShareSizeDao = etfShareSizeDao;
        this.meiliClientProvider = meiliClientProvider;
    }

    @Override
    public EtfInfo findEtfInfoByTsCode(String tsCode) {
        String normalizedTsCode = trimToEmpty(tsCode);
        if (normalizedTsCode.isEmpty()) {
            return null;
        }
        return etfInfoDao.getByTsCode(normalizedTsCode);
    }

    @Override
    public List<EtfInfo> searchEtfs(String keyword, int limit) {
        String query = trimToEmpty(keyword);
        if (query.isEmpty()) {
            return new ArrayList<>();
        }
        int normalizedLimit = normalizeLimit(limit);

        if (meiliClientProvider.enabled()) {
            try {
                Index index = meiliClientProvider.getClient().index(MEILI_ETF_INDEX);
                SearchResult searchResult = (SearchResult) index.search(
                        SearchRequest.builder()
                                .q(query)
                                .limit(Math.min(normalizedLimit, MAX_SEARCH_LIMIT))
                                .build());
                List<EtfInfo> hits = new ArrayList<>();
                if (searchResult.getHits() != null) {
                    Set<String> seenTsCodes = new LinkedHashSet<>();
                    for (Object hitObj : searchResult.getHits()) {
                        if (!(hitObj instanceof Map<?, ?> hit)) {
                            continue;
                        }
                        EtfInfo etf = toEtfInfoFromMeiliHit(hit);
                        if (etf == null || etf.getTsCode() == null || etf.getTsCode().isBlank()) {
                            continue;
                        }
                        if (!seenTsCodes.add(etf.getTsCode())) {
                            continue;
                        }
                        hits.add(etf);
                        if (hits.size() >= normalizedLimit) {
                            break;
                        }
                    }
                }
                // 引擎正常返回（包括零条或少于上限）时以引擎结果为准，不再查库
                return hits;
            } catch (Exception e) {
                log.warn("MeiliSearch query failed for ETF search query={}, fall back to DB", query, e);
            }
        }
        return searchEtfsFromDb(query, normalizedLimit);
    }

    @Override
    public List<EtfInfo> searchEtfsByIndexCode(String indexCode, int limit) {
        String normalizedIndexCode = trimToEmpty(indexCode);
        if (normalizedIndexCode.isEmpty()) {
            return new ArrayList<>();
        }
        List<EtfInfo> rows = etfInfoDao.getByIndexCode(normalizedIndexCode, normalizeLimit(limit));
        return rows == null ? new ArrayList<>() : rows;
    }

    @Override
    public List<EtfDaily> getEtfDailyByTsCodeAndDateRange(String tsCode, long startDate, long endDate) {
        String normalizedTsCode = trimToEmpty(tsCode);
        if (normalizedTsCode.isEmpty()) {
            return new ArrayList<>();
        }
        List<EtfDaily> rows = etfDailyDao.getByTsCodeAndDateRange(normalizedTsCode, startDate, endDate);
        return rows == null ? new ArrayList<>() : rows;
    }

    @Override
    public List<EtfAdjFactor> getEtfAdjFactorsByTsCodeAndDateRange(String tsCode, long startDate, long endDate) {
        String normalizedTsCode = trimToEmpty(tsCode);
        if (normalizedTsCode.isEmpty()) {
            return new ArrayList<>();
        }
        List<EtfAdjFactor> rows = etfAdjFactorDao.getByTsCodeAndDateRange(normalizedTsCode, startDate, endDate);
        return rows == null ? new ArrayList<>() : rows;
    }

    @Override
    public List<EtfShareSize> getEtfShareSizesByTsCodeAndDateRange(String tsCode, long startDate, long endDate) {
        String normalizedTsCode = trimToEmpty(tsCode);
        if (normalizedTsCode.isEmpty()) {
            return new ArrayList<>();
        }
        List<EtfShareSize> rows = etfShareSizeDao.getByTsCodeAndDateRange(normalizedTsCode, startDate, endDate);
        return rows == null ? new ArrayList<>() : rows;
    }

    /**
     * 数据库关键字模糊查询，作为 MeiliSearch 禁用或异常时的兜底。
     * 查询异常时返回空列表，与旧实现「捕获异常后保留已收集结果」的行为一致。
     */
    private List<EtfInfo> searchEtfsFromDb(String query, int limit) {
        try {
            List<EtfInfo> rows = etfInfoDao.searchByKeyword(query, limit);
            return rows == null ? new ArrayList<>() : rows;
        } catch (Exception e) {
            log.error("DB fallback failed for ETF search query={}", query, e);
            return new ArrayList<>();
        }
    }

    /**
     * 把 MeiliSearch 命中转换成 ETF 实体。
     *
     * 新格式文档同时保留原始 ts_code 与编码后的 id；这里优先读取原始 ts_code，
     * 只有缺失时才从 id 的 __DOT__ 编码还原，避免把带点号的代码直接用作文档 ID。
     */
    private EtfInfo toEtfInfoFromMeiliHit(Map<?, ?> hit) {
        String tsCode = resolveTsCode(hit);
        if (tsCode.isBlank()) {
            return null;
        }
        EtfInfo etf = new EtfInfo();
        etf.setTsCode(tsCode);
        etf.setName(stringValue(hit.get("name")));
        etf.setFullName(nullIfBlank(hit.get("full_name")));
        etf.setExchange(nullIfBlank(hit.get("exchange")));
        etf.setEtfType(nullIfBlank(hit.get("etf_type")));
        etf.setIndexCode(nullIfBlank(hit.get("index_code")));
        etf.setIndexName(nullIfBlank(hit.get("index_name")));
        etf.setMgrName(nullIfBlank(hit.get("mgr_name")));
        etf.setListStatus(nullIfBlank(hit.get("list_status")));
        return etf;
    }

    private String resolveTsCode(Map<?, ?> hit) {
        String rawTsCode = stringValue(hit.get("ts_code")).trim();
        if (rawTsCode.indexOf('.') >= 0) {
            return rawTsCode;
        }
        String id = stringValue(hit.get("id")).trim();
        if (id.startsWith("etf_")) {
            return id.substring("etf_".length()).replace("__DOT__", ".");
        }
        return rawTsCode;
    }

    private int normalizeLimit(int limit) {
        if (limit <= 0) {
            return DEFAULT_SEARCH_LIMIT;
        }
        return Math.min(limit, MAX_SEARCH_LIMIT);
    }

    private String trimToEmpty(String value) {
        return value == null ? "" : value.trim();
    }

    private String nullIfBlank(Object value) {
        String text = stringValue(value);
        return text.isBlank() ? null : text;
    }

    private String stringValue(Object value) {
        return value == null ? "" : String.valueOf(value);
    }
}
