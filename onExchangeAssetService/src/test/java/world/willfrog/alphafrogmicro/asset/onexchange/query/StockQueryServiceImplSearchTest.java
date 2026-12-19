package world.willfrog.alphafrogmicro.asset.onexchange.query;

import com.meilisearch.sdk.Client;
import com.meilisearch.sdk.Index;
import com.meilisearch.sdk.SearchRequest;
import com.meilisearch.sdk.exceptions.MeilisearchException;
import com.meilisearch.sdk.model.SearchResult;
import org.junit.Test;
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
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.stock.StockInfo;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 股票检索两条分支的单元测试：
 * 引擎正常返回（包括零条）直接以引擎结果为准，只有引擎调用异常才回退关系库；
 * 同步后的文档里 ts_code 是原始代码，检索结果直接使用，不再做 id 解码。
 */
public class StockQueryServiceImplSearchTest {

    private StockQueryServiceImpl newService(StockInfoDao stockInfoDao, Client meiliClient) {
        return newService(stockInfoDao, meiliClient, true);
    }

    private StockQueryServiceImpl newService(StockInfoDao stockInfoDao, Client meiliClient, boolean meiliEnabled) {
        MeiliClientProvider meiliClientProvider = mock(MeiliClientProvider.class);
        when(meiliClientProvider.enabled()).thenReturn(meiliEnabled);
        when(meiliClientProvider.getClient()).thenReturn(meiliClient);
        return new StockQueryServiceImpl(
                stockInfoDao,
                mock(StockQuoteDao.class),
                mock(StockIncomeDao.class),
                mock(StockBalancesheetDao.class),
                mock(StockCashflowDao.class),
                mock(StockExpressDao.class),
                mock(StockFinaIndicatorDao.class),
                mock(StockReportRcDao.class),
                mock(CbDailyDao.class),
                mock(StkAhDao.class),
                meiliClientProvider);
    }

    private Client meiliClient(Index meiliIndex) throws Exception {
        Client meiliClient = mock(Client.class);
        when(meiliClient.index("stocks")).thenReturn(meiliIndex);
        return meiliClient;
    }

    private SearchResult searchResultWithHits(List<HashMap<String, Object>> hits) {
        SearchResult searchResult = mock(SearchResult.class);
        when(searchResult.getHits()).thenReturn(new ArrayList<>(hits));
        return searchResult;
    }

    private StockInfo dbStock() {
        StockInfo stockInfo = new StockInfo();
        stockInfo.setTsCode("600519.SH");
        stockInfo.setSymbol("600519");
        stockInfo.setName("贵州茅台");
        stockInfo.setArea("贵州");
        stockInfo.setIndustry("白酒");
        return stockInfo;
    }

    @Test
    public void searchStocks_engineZeroHits_returnsEmptyWithoutDbFallback() throws Exception {
        StockInfoDao stockInfoDao = mock(StockInfoDao.class);
        Index meiliIndex = mock(Index.class);
        SearchResult emptyResult = searchResultWithHits(List.of());
        when(meiliIndex.search(any(SearchRequest.class))).thenReturn(emptyResult);
        StockQueryServiceImpl service = newService(stockInfoDao, meiliClient(meiliIndex));

        List<StockInfo> rows = service.searchStocks("不存在的股票", 10);

        assertTrue(rows.isEmpty());
        verify(stockInfoDao, never()).getStockInfoByName(anyString(), anyInt(), anyInt());
    }

    @Test
    public void searchStocks_engineFailure_fallsBackToDbWithRowLimit() throws Exception {
        StockInfoDao stockInfoDao = mock(StockInfoDao.class);
        when(stockInfoDao.getStockInfoByName("不存在的股票", 20, 0)).thenReturn(List.of(dbStock()));
        Index meiliIndex = mock(Index.class);
        when(meiliIndex.search(any(SearchRequest.class)))
                .thenThrow(new MeilisearchException("engine down"));
        StockQueryServiceImpl service = newService(stockInfoDao, meiliClient(meiliIndex));

        List<StockInfo> rows = service.searchStocks("不存在的股票", 20);

        assertEquals(1, rows.size());
        assertEquals("600519.SH", rows.get(0).getTsCode());
        // 回退路径保留行数约束（limit 20、offset 0）
        verify(stockInfoDao).getStockInfoByName("不存在的股票", 20, 0);
    }

    @Test
    public void searchStocks_engineHits_returnedWithRawTsCodeFromDocument() throws Exception {
        StockInfoDao stockInfoDao = mock(StockInfoDao.class);
        HashMap<String, Object> hit = new HashMap<>();
        // 同步后的 MeiliSearch 文档里 ts_code 保留原始值（点号），只有 id 做了编码
        hit.put("ts_code", "600519.SH");
        hit.put("symbol", "600519");
        hit.put("name", "贵州茅台");
        hit.put("area", "贵州");
        hit.put("industry", "白酒");
        hit.put("full_name", "贵州茅台酒股份有限公司");
        Index meiliIndex = mock(Index.class);
        SearchResult hitResult = searchResultWithHits(List.of(hit));
        when(meiliIndex.search(any(SearchRequest.class))).thenReturn(hitResult);
        StockQueryServiceImpl service = newService(stockInfoDao, meiliClient(meiliIndex));

        List<StockInfo> rows = service.searchStocks("贵州茅台", 10);

        assertEquals(1, rows.size());
        assertEquals("600519.SH", rows.get(0).getTsCode());
        assertEquals("贵州", rows.get(0).getArea());
        assertEquals("贵州茅台酒股份有限公司", rows.get(0).getFullName());
        verify(stockInfoDao, never()).getStockInfoByName(anyString(), anyInt(), anyInt());
    }

    @Test
    public void searchStocks_blankKeyword_returnsEmptyWithoutEngineOrDb() throws Exception {
        StockInfoDao stockInfoDao = mock(StockInfoDao.class);
        Client meiliClient = mock(Client.class);
        StockQueryServiceImpl service = newService(stockInfoDao, meiliClient);

        assertTrue(service.searchStocks("   ", 10).isEmpty());
        verify(meiliClient, never()).index(anyString());
        verify(stockInfoDao, never()).getStockInfoByName(anyString(), anyInt(), anyInt());
    }

    @Test
    public void searchStocks_meiliDisabledAndDbThrows_returnsEmptyWithoutPropagating() {
        StockInfoDao stockInfoDao = mock(StockInfoDao.class);
        when(stockInfoDao.getStockInfoByName("平安", 10, 0))
                .thenThrow(new RuntimeException("db down"));
        StockQueryServiceImpl service = newService(stockInfoDao, mock(Client.class), false);

        List<StockInfo> rows = service.searchStocks("平安", 20, 10);

        // 旧实现吞掉数据库兜底异常：Meili 关闭且数据库异常时返回空结果，不向调用方抛 RPC 错误
        assertTrue(rows.isEmpty());
    }

    @Test
    public void searchStocks_meiliDisabledAndDbThrowsWithEngineAndDbLimitTwenty_returnsEmptyWithoutPropagating() {
        StockInfoDao stockInfoDao = mock(StockInfoDao.class);
        when(stockInfoDao.getStockInfoByName("平安", 20, 0))
                .thenThrow(new RuntimeException("db down"));
        StockQueryServiceImpl service = newService(stockInfoDao, mock(Client.class), false);

        List<StockInfo> rows = service.searchStocks("平安", 20, 20);

        // searchStockES 兼容路径（引擎与数据库兜底都是 20 条）同样返回空结果且不抛异常
        assertTrue(rows.isEmpty());
    }

    @Test
    public void searchStockInfoByName_queriesDaoWithLimitAndZeroOffset() {
        StockInfoDao stockInfoDao = mock(StockInfoDao.class);
        when(stockInfoDao.getStockInfoByName("茅台", 10, 0)).thenReturn(List.of(dbStock()));
        StockQueryServiceImpl service = newService(stockInfoDao, mock(Client.class));

        List<StockInfo> rows = service.searchStockInfoByName("茅台", 10);

        assertEquals(1, rows.size());
        verify(stockInfoDao).getStockInfoByName("茅台", 10, 0);
    }

    @Test
    public void findStockInfoByTsCode_queriesWithLimitTenAndZeroOffset() {
        StockInfoDao stockInfoDao = mock(StockInfoDao.class);
        when(stockInfoDao.getStockInfoByTsCode("600519.SH", 10, 0)).thenReturn(List.of(dbStock()));
        StockQueryServiceImpl service = newService(stockInfoDao, mock(Client.class));

        List<StockInfo> rows = service.findStockInfoByTsCode("600519.SH");

        assertEquals(1, rows.size());
        verify(stockInfoDao).getStockInfoByTsCode("600519.SH", 10, 0);
    }

    @Test
    public void findStockInfoByTsCode_daoReturnsNull_returnsEmptyList() {
        StockInfoDao stockInfoDao = mock(StockInfoDao.class);
        when(stockInfoDao.getStockInfoByTsCode("600519.SH", 10, 0)).thenReturn(null);
        StockQueryServiceImpl service = newService(stockInfoDao, mock(Client.class));

        assertTrue(service.findStockInfoByTsCode("600519.SH").isEmpty());
    }

    @Test
    public void getEarliestPositiveDelistDate_delegatesToDao() {
        StockInfoDao stockInfoDao = mock(StockInfoDao.class);
        when(stockInfoDao.getEarliestPositiveDelistDate("600519.SH")).thenReturn(20200101L);
        StockQueryServiceImpl service = newService(stockInfoDao, mock(Client.class));

        assertEquals(Long.valueOf(20200101L), service.getEarliestPositiveDelistDate("600519.SH"));
        verify(stockInfoDao).getEarliestPositiveDelistDate("600519.SH");
    }
}
