package world.willfrog.alphafrogmicro.domestic.stock;

import com.meilisearch.sdk.Client;
import com.meilisearch.sdk.Index;
import com.meilisearch.sdk.exceptions.MeilisearchException;
import com.meilisearch.sdk.model.SearchResult;
import org.junit.Test;
import org.springframework.core.env.Environment;
import world.willfrog.alphafrogmicro.common.dao.domestic.stock.CbDailyDao;
import world.willfrog.alphafrogmicro.common.dao.domestic.stock.StkAhDao;
import world.willfrog.alphafrogmicro.common.dao.domestic.stock.StockBalancesheetDao;
import world.willfrog.alphafrogmicro.common.dao.domestic.stock.StockCashflowDao;
import world.willfrog.alphafrogmicro.common.dao.domestic.stock.StockExpressDao;
import world.willfrog.alphafrogmicro.common.dao.domestic.stock.StockFinaIndicatorDao;
import world.willfrog.alphafrogmicro.common.dao.domestic.stock.StockInfoDao;
import world.willfrog.alphafrogmicro.common.dao.domestic.stock.StockIncomeDao;
import world.willfrog.alphafrogmicro.common.dao.domestic.stock.StockQuoteDao;
import world.willfrog.alphafrogmicro.common.dao.domestic.stock.StockReportRcDao;
import world.willfrog.alphafrogmicro.common.pojo.domestic.stock.StockInfo;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticStockSearchESRequest;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticStockSearchESResponse;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticStockSearchRequest;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticStockSearchResponse;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 股票检索「引擎正常零条」与「引擎调用异常」两分支的单元测试：
 * 正常零条直接返回空结果，只有真异常才回退关系库查询，且回退保留行数约束。
 */
public class DomesticStockServiceImplSearchTest {

    private static final String MEILI_HOST = "http://localhost:7700";
    private static final String MEILI_API_KEY = "alphafrog_search_key";

    private DomesticStockServiceImpl newService(StockInfoDao stockInfoDao, Index meiliIndex) throws Exception {
        Environment environment = mock(Environment.class);
        // getProperty(key, default) 一律返回默认值：引擎开关打开、客户端连接参数与注入值一致
        when(environment.getProperty(anyString(), anyString())).thenAnswer(inv -> inv.getArgument(1));

        Client meiliClient = mock(Client.class);
        when(meiliClient.index("stocks")).thenReturn(meiliIndex);

        DomesticStockServiceImpl service = new DomesticStockServiceImpl(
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
                environment);
        // 反射注入缓存的 MeiliSearch 客户端与连接参数，使 getMeiliClient 直接复用模拟客户端
        setField(service, "meiliClient", meiliClient);
        setField(service, "meiliClientHost", MEILI_HOST);
        setField(service, "meiliClientApiKey", MEILI_API_KEY);
        return service;
    }

    private SearchResult emptyResult() {
        SearchResult searchResult = mock(SearchResult.class);
        when(searchResult.getHits()).thenReturn(new ArrayList<>());
        return searchResult;
    }

    private SearchResult hitResult() {
        HashMap<String, Object> hit = new HashMap<>();
        hit.put("ts_code", "600519_SH");
        hit.put("symbol", "600519");
        hit.put("name", "贵州茅台");
        hit.put("area", "贵州");
        hit.put("industry", "白酒");
        ArrayList<HashMap<String, Object>> hits = new ArrayList<>();
        hits.add(hit);
        SearchResult searchResult = mock(SearchResult.class);
        when(searchResult.getHits()).thenReturn(hits);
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
    public void searchStock_engineZeroResults_returnsEmptyWithoutDbFallback() throws Exception {
        StockInfoDao stockInfoDao = mock(StockInfoDao.class);
        Index meiliIndex = mock(Index.class);
        SearchResult result = emptyResult();
        when(meiliIndex.search(any(com.meilisearch.sdk.SearchRequest.class))).thenReturn(result);
        DomesticStockServiceImpl service = newService(stockInfoDao, meiliIndex);

        DomesticStockSearchResponse response = service.searchStock(
                DomesticStockSearchRequest.newBuilder().setQuery("不存在的股票").build());

        assertEquals(0, response.getItemsCount());
        verify(stockInfoDao, never()).getStockInfoByName(anyString(), anyInt(), anyInt());
    }

    @Test
    public void searchStock_engineFailure_fallsBackToDbWithRowLimit() throws Exception {
        StockInfoDao stockInfoDao = mock(StockInfoDao.class);
        when(stockInfoDao.getStockInfoByName("不存在的股票", 10, 0)).thenReturn(List.of(dbStock()));
        Index meiliIndex = mock(Index.class);
        when(meiliIndex.search(any(com.meilisearch.sdk.SearchRequest.class)))
                .thenThrow(new MeilisearchException("engine down"));
        DomesticStockServiceImpl service = newService(stockInfoDao, meiliIndex);

        DomesticStockSearchResponse response = service.searchStock(
                DomesticStockSearchRequest.newBuilder().setQuery("不存在的股票").build());

        assertEquals(1, response.getItemsCount());
        assertEquals("600519.SH", response.getItems(0).getTsCode());
        // 回退路径保留行数约束（limit 10、offset 0）
        verify(stockInfoDao).getStockInfoByName("不存在的股票", 10, 0);
    }

    @Test
    public void searchStock_engineHits_returnedDirectly() throws Exception {
        StockInfoDao stockInfoDao = mock(StockInfoDao.class);
        Index meiliIndex = mock(Index.class);
        SearchResult result = hitResult();
        when(meiliIndex.search(any(com.meilisearch.sdk.SearchRequest.class))).thenReturn(result);
        DomesticStockServiceImpl service = newService(stockInfoDao, meiliIndex);

        DomesticStockSearchResponse response = service.searchStock(
                DomesticStockSearchRequest.newBuilder().setQuery("贵州茅台").build());

        assertEquals(1, response.getItemsCount());
        assertEquals("600519.SH", response.getItems(0).getTsCode());
        assertEquals("贵州", response.getItems(0).getArea());
        verify(stockInfoDao, never()).getStockInfoByName(anyString(), anyInt(), anyInt());
    }

    @Test
    public void searchStockES_engineZeroResults_returnsEmptyWithoutDbFallback() throws Exception {
        StockInfoDao stockInfoDao = mock(StockInfoDao.class);
        Index meiliIndex = mock(Index.class);
        SearchResult result = emptyResult();
        when(meiliIndex.search(any(com.meilisearch.sdk.SearchRequest.class))).thenReturn(result);
        DomesticStockServiceImpl service = newService(stockInfoDao, meiliIndex);

        DomesticStockSearchESResponse response = service.searchStockES(
                DomesticStockSearchESRequest.newBuilder().setQuery("不存在的股票").build());

        assertEquals(0, response.getItemsCount());
        verify(stockInfoDao, never()).getStockInfoByName(anyString(), anyInt(), anyInt());
    }

    @Test
    public void searchStockES_engineFailure_fallsBackToDbWithRowLimit() throws Exception {
        StockInfoDao stockInfoDao = mock(StockInfoDao.class);
        when(stockInfoDao.getStockInfoByName("不存在的股票", 20, 0)).thenReturn(List.of(dbStock()));
        Index meiliIndex = mock(Index.class);
        when(meiliIndex.search(any(com.meilisearch.sdk.SearchRequest.class)))
                .thenThrow(new MeilisearchException("engine down"));
        DomesticStockServiceImpl service = newService(stockInfoDao, meiliIndex);

        DomesticStockSearchESResponse response = service.searchStockES(
                DomesticStockSearchESRequest.newBuilder().setQuery("不存在的股票").build());

        assertEquals(1, response.getItemsCount());
        assertEquals("600519.SH", response.getItems(0).getTsCode());
        // 高级检索的回退行数约束是 limit 20、offset 0
        verify(stockInfoDao).getStockInfoByName("不存在的股票", 20, 0);
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}
