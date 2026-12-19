package world.willfrog.alphafrogmicro.asset.onexchange.query;

import com.meilisearch.sdk.Index;
import com.meilisearch.sdk.SearchRequest;
import com.meilisearch.sdk.model.SearchResult;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Service;
import world.willfrog.alphafrogmicro.asset.onexchange.meili.MeiliClientProvider;
import world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.stock.CbDailyDao;
import world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.stock.StkAhDao;
import world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.stock.StockBalancesheetDao;
import world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.stock.StockCashflowDao;
import world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.stock.StockExpressDao;
import world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.stock.StockFinaIndicatorDao;
import world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.stock.StockIncomeDao;
import world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.stock.StockInfoDao;
import world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.stock.StockQuoteDao;
import world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.stock.StockReportRcDao;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.stock.CbDaily;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.stock.StkAh;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.stock.StockBalancesheet;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.stock.StockCashflow;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.stock.StockDaily;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.stock.StockExpress;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.stock.StockFinaIndicator;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.stock.StockIncome;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.stock.StockInfo;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.stock.StockReportRc;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 股票查询领域服务的唯一实现：旧 DomesticStockService 的 14 个只读 RPC 与
 * 新 OnExchangeStockExtraService 的 8 个 RPC 都从这里取数据。
 *
 * 只做 DAO 调用与 MeiliSearch 检索，不出现任何 proto 类型；请求参数到查询条件的
 * 日期解析由调用方（Dubbo 实现类）完成，这里只收毫秒时间戳。
 */
@Slf4j
@Service
public class StockQueryServiceImpl implements StockQueryService {

    /** 股票检索索引名，与同步组件使用的索引一致 */
    private static final String STOCK_INDEX_NAME = "stocks";

    private final StockInfoDao stockInfoDao;
    private final StockQuoteDao stockQuoteDao;
    private final StockIncomeDao stockIncomeDao;
    private final StockBalancesheetDao stockBalancesheetDao;
    private final StockCashflowDao stockCashflowDao;
    private final StockExpressDao stockExpressDao;
    private final StockFinaIndicatorDao stockFinaIndicatorDao;
    private final StockReportRcDao stockReportRcDao;
    private final CbDailyDao cbDailyDao;
    private final StkAhDao stkAhDao;
    private final MeiliClientProvider meiliClientProvider;

    public StockQueryServiceImpl(StockInfoDao stockInfoDao,
                                 StockQuoteDao stockQuoteDao,
                                 StockIncomeDao stockIncomeDao,
                                 StockBalancesheetDao stockBalancesheetDao,
                                 StockCashflowDao stockCashflowDao,
                                 StockExpressDao stockExpressDao,
                                 StockFinaIndicatorDao stockFinaIndicatorDao,
                                 StockReportRcDao stockReportRcDao,
                                 CbDailyDao cbDailyDao,
                                 StkAhDao stkAhDao,
                                 MeiliClientProvider meiliClientProvider) {
        this.stockInfoDao = stockInfoDao;
        this.stockQuoteDao = stockQuoteDao;
        this.stockIncomeDao = stockIncomeDao;
        this.stockBalancesheetDao = stockBalancesheetDao;
        this.stockCashflowDao = stockCashflowDao;
        this.stockExpressDao = stockExpressDao;
        this.stockFinaIndicatorDao = stockFinaIndicatorDao;
        this.stockReportRcDao = stockReportRcDao;
        this.cbDailyDao = cbDailyDao;
        this.stkAhDao = stkAhDao;
        this.meiliClientProvider = meiliClientProvider;
    }

    @Override
    public List<StockInfo> findStockInfoByTsCode(String tsCode) {
        return emptyIfNull(stockInfoDao.getStockInfoByTsCode(tsCode, 10, 0));
    }

    @Override
    public Long getEarliestPositiveDelistDate(String tsCode) {
        return stockInfoDao.getEarliestPositiveDelistDate(tsCode);
    }

    @Override
    public List<StockInfo> searchStockInfoByName(String keyword, int limit) {
        return emptyIfNull(stockInfoDao.getStockInfoByName(keyword, limit, 0));
    }

    @Override
    public List<StockInfo> searchStockInfoByTsCodeLike(String keyword, int limit) {
        return emptyIfNull(stockInfoDao.searchStockInfoByTsCodeLike(keyword, limit, 0));
    }

    @Override
    public List<StockInfo> searchStocks(String keyword, int limit) {
        return searchStocks(keyword, limit, limit);
    }

    @Override
    public List<StockInfo> searchStocks(String keyword, int meiliLimit, int dbLimit) {
        if (keyword == null || keyword.trim().isEmpty()) {
            return List.of();
        }
        String normalizedKeyword = keyword.trim();
        if (meiliClientProvider.enabled()) {
            try {
                Index index = meiliClientProvider.getClient().index(STOCK_INDEX_NAME);
                SearchResult searchResult = (SearchResult) index.search(
                        SearchRequest.builder().q(normalizedKeyword).limit(meiliLimit).build());
                List<StockInfo> hits = new ArrayList<>();
                for (Object hitObj : searchResult.getHits()) {
                    if (hitObj instanceof Map<?, ?> hit) {
                        hits.add(toStockInfo(hit));
                    }
                }
                // 引擎正常返回（包括零条）时直接以引擎结果为准，只有调用异常才回退关系库查询
                return hits;
            } catch (Exception e) {
                log.warn("MeiliSearch 股票检索失败，回退数据库按名称查询: query={}", normalizedKeyword, e);
            }
        }
        try {
            return searchStockInfoByName(normalizedKeyword, dbLimit);
        } catch (Exception e) {
            // 旧实现同样吞掉数据库兜底异常：Meili 与数据库都不可用时返回空结果，不把错误抛给调用方
            log.error("DB fallback failed for stock search query={}", normalizedKeyword, e);
            return List.of();
        }
    }

    @Override
    public List<StockDaily> getStockDailyByTsCodeAndDateRange(String tsCode, long startDate, long endDate) {
        return emptyIfNull(stockQuoteDao.getStockDailyByTsCodeAndDateRange(tsCode, startDate, endDate));
    }

    @Override
    public List<StockDaily> getStockDailyByTradeDate(long tradeDate) {
        return emptyIfNull(stockQuoteDao.getStockDailyByTradeDate(tradeDate));
    }

    @Override
    public List<String> listStockTsCodes(int offset, int limit) {
        return emptyIfNull(stockInfoDao.getStockTsCode(offset, limit));
    }

    @Override
    public List<CbDaily> getCbDailyByTsCodeAndDateRange(String tsCode, long startDate, long endDate) {
        return emptyIfNull(cbDailyDao.getByTsCodeAndDateRange(tsCode, startDate, endDate));
    }

    @Override
    public List<StkAh> getStkAhByTsCodeAndDateRange(String tsCode, long startDate, long endDate) {
        return emptyIfNull(stkAhDao.getByTsCodeAndDateRange(tsCode, startDate, endDate));
    }

    @Override
    public List<StockIncome> queryStockIncome(String tsCode, long startDate, long endDate) {
        return emptyIfNull(stockIncomeDao.getByTsCodeAndEndDateRange(tsCode, startDate, endDate));
    }

    @Override
    public List<StockBalancesheet> queryStockBalancesheet(String tsCode, long startDate, long endDate) {
        return emptyIfNull(stockBalancesheetDao.getByTsCodeAndEndDateRange(tsCode, startDate, endDate));
    }

    @Override
    public List<StockCashflow> queryStockCashflow(String tsCode, long startDate, long endDate) {
        return emptyIfNull(stockCashflowDao.getByTsCodeAndEndDateRange(tsCode, startDate, endDate));
    }

    @Override
    public List<StockExpress> queryStockExpress(String tsCode, long startDate, long endDate) {
        return emptyIfNull(stockExpressDao.getByTsCodeAndEndDateRange(tsCode, startDate, endDate));
    }

    @Override
    public List<StockFinaIndicator> queryStockFinaIndicator(String tsCode, long startDate, long endDate) {
        return emptyIfNull(stockFinaIndicatorDao.getByTsCodeAndEndDateRange(tsCode, startDate, endDate));
    }

    @Override
    public List<StockReportRc> queryStockReportRc(String tsCode, long startDate, long endDate) {
        return emptyIfNull(stockReportRcDao.getByTsCodeAndReportDateRange(tsCode, startDate, endDate));
    }

    /**
     * MeiliSearch 命中转换成股票实体。同步组件写入的文档里 ts_code 就是原始代码
     * （如 000001.SZ），只有 id 做了编码，所以这里直接读 ts_code，不做解码。
     */
    private StockInfo toStockInfo(Map<?, ?> hit) {
        StockInfo stockInfo = new StockInfo();
        stockInfo.setTsCode(stringValue(hit.get("ts_code")));
        stockInfo.setSymbol(stringValue(hit.get("symbol")));
        stockInfo.setName(stringValue(hit.get("name")));
        stockInfo.setArea(stringValue(hit.get("area")));
        stockInfo.setIndustry(stringValue(hit.get("industry")));
        stockInfo.setEnName(stringValue(hit.get("en_name")));
        String fullName = stringValue(hit.get("full_name"));
        if (fullName.isEmpty()) {
            fullName = stringValue(hit.get("fullname"));
        }
        stockInfo.setFullName(fullName);
        return stockInfo;
    }

    private String stringValue(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private <T> List<T> emptyIfNull(List<T> rows) {
        return rows == null ? List.of() : rows;
    }
}
