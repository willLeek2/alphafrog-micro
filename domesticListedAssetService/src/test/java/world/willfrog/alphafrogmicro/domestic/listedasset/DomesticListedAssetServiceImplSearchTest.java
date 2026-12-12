package world.willfrog.alphafrogmicro.domestic.listedasset;

import com.meilisearch.sdk.Client;
import com.meilisearch.sdk.Index;
import com.meilisearch.sdk.exceptions.MeilisearchException;
import com.meilisearch.sdk.model.SearchResult;
import org.junit.Test;
import org.springframework.core.env.Environment;
import world.willfrog.alphafrogmicro.common.dao.domestic.etf.EtfAdjFactorDao;
import world.willfrog.alphafrogmicro.common.dao.domestic.etf.EtfDailyDao;
import world.willfrog.alphafrogmicro.common.dao.domestic.etf.EtfInfoDao;
import world.willfrog.alphafrogmicro.common.dao.domestic.stock.StockInfoDao;
import world.willfrog.alphafrogmicro.common.dao.domestic.stock.StockQuoteDao;
import world.willfrog.alphafrogmicro.common.pojo.domestic.etf.EtfInfo;
import world.willfrog.alphafrogmicro.domestic.idl.ListedAssetSearchRequest;
import world.willfrog.alphafrogmicro.domestic.idl.ListedAssetSearchResponse;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.HashMap;

import static org.junit.Assert.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * ETF 检索「引擎正常返回（含零条/少于上限）」与「引擎禁用或调用异常」两分支的单元测试：
 * 引擎调用成功时跳过关系库关键字模糊扫描，疑似代码的精确等值补查保留。
 */
public class DomesticListedAssetServiceImplSearchTest {

    private static final String MEILI_HOST = "http://localhost:7700";
    private static final String MEILI_API_KEY = "alphafrog_search_key";

    private DomesticListedAssetServiceImpl newService(EtfInfoDao etfInfoDao, Index meiliIndex) throws Exception {
        Environment environment = mock(Environment.class);
        // getProperty(key, default) 一律返回默认值：引擎开关打开、客户端连接参数与注入值一致
        when(environment.getProperty(anyString(), anyString())).thenAnswer(inv -> inv.getArgument(1));

        Client meiliClient = mock(Client.class);
        when(meiliClient.index("etfs")).thenReturn(meiliIndex);

        DomesticListedAssetServiceImpl service = new DomesticListedAssetServiceImpl(
                mock(StockInfoDao.class),
                mock(StockQuoteDao.class),
                etfInfoDao,
                mock(EtfDailyDao.class),
                mock(EtfAdjFactorDao.class),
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
        hit.put("ts_code", "510300_SH");
        hit.put("name", "沪深300ETF");
        ArrayList<HashMap<String, Object>> hits = new ArrayList<>();
        hits.add(hit);
        SearchResult searchResult = mock(SearchResult.class);
        when(searchResult.getHits()).thenReturn(hits);
        return searchResult;
    }

    private EtfInfo dbEtf(String tsCode, String name) {
        EtfInfo etfInfo = new EtfInfo();
        etfInfo.setTsCode(tsCode);
        etfInfo.setName(name);
        return etfInfo;
    }

    private ListedAssetSearchRequest etfOnlyRequest(String query) {
        return ListedAssetSearchRequest.newBuilder()
                .setQuery(query)
                .addAssetTypes("etf")
                .build();
    }

    @Test
    public void searchEtf_engineZeroResults_skipsKeywordScan() throws Exception {
        EtfInfoDao etfInfoDao = mock(EtfInfoDao.class);
        Index meiliIndex = mock(Index.class);
        SearchResult result = emptyResult();
        when(meiliIndex.search(any(com.meilisearch.sdk.SearchRequest.class))).thenReturn(result);
        DomesticListedAssetServiceImpl service = newService(etfInfoDao, meiliIndex);

        ListedAssetSearchResponse response = service.searchListedAssets(etfOnlyRequest("白酒ETF"));

        assertEquals(0, response.getItemsCount());
        // 引擎正常返回零条：不做关键字模糊扫描，查询不含数字也不触发精确补查
        verify(etfInfoDao, never()).searchByKeyword(anyString(), anyInt());
        verify(etfInfoDao, never()).getByTsCode(anyString());
        verify(etfInfoDao, never()).getByIndexCode(anyString(), anyInt());
    }

    @Test
    public void searchEtf_engineHitsUnderLimit_noTopUpKeywordScan() throws Exception {
        EtfInfoDao etfInfoDao = mock(EtfInfoDao.class);
        Index meiliIndex = mock(Index.class);
        SearchResult result = hitResult();
        when(meiliIndex.search(any(com.meilisearch.sdk.SearchRequest.class))).thenReturn(result);
        DomesticListedAssetServiceImpl service = newService(etfInfoDao, meiliIndex);

        ListedAssetSearchResponse response = service.searchListedAssets(etfOnlyRequest("沪深三百"));

        // 引擎返回 1 条、少于默认上限 20 条，同样不再用模糊扫描补齐
        assertEquals(1, response.getItemsCount());
        assertEquals("510300.SH", response.getItems(0).getTsCode());
        assertEquals("etf", response.getItems(0).getAssetType());
        verify(etfInfoDao, never()).searchByKeyword(anyString(), anyInt());
    }

    @Test
    public void searchEtf_engineFailure_fallsBackToKeywordScan() throws Exception {
        EtfInfoDao etfInfoDao = mock(EtfInfoDao.class);
        when(etfInfoDao.searchByKeyword("白酒ETF", 20)).thenReturn(new ArrayList<>(java.util.List.of(dbEtf("512880.SH", "红利ETF"))));
        Index meiliIndex = mock(Index.class);
        when(meiliIndex.search(any(com.meilisearch.sdk.SearchRequest.class)))
                .thenThrow(new MeilisearchException("engine down"));
        DomesticListedAssetServiceImpl service = newService(etfInfoDao, meiliIndex);

        ListedAssetSearchResponse response = service.searchListedAssets(etfOnlyRequest("白酒ETF"));

        assertEquals(1, response.getItemsCount());
        assertEquals("512880.SH", response.getItems(0).getTsCode());
        // 引擎调用异常才回退模糊扫描，默认上限 20 全量可用
        verify(etfInfoDao).searchByKeyword("白酒ETF", 20);
    }

    @Test
    public void searchEtf_engineDisabled_fallsBackToKeywordScan() throws Exception {
        EtfInfoDao etfInfoDao = mock(EtfInfoDao.class);
        when(etfInfoDao.searchByKeyword("白酒ETF", 20)).thenReturn(new ArrayList<>(java.util.List.of(dbEtf("512880.SH", "红利ETF"))));
        Index meiliIndex = mock(Index.class);
        DomesticListedAssetServiceImpl service = newService(etfInfoDao, meiliIndex);
        // 引擎开关关闭：getMeiliClient 不应被调用，直接回退模糊扫描
        Environment environment = (Environment) getField(service, "environment");
        when(environment.getProperty("advanced.meili-enabled", "true")).thenReturn("false");

        ListedAssetSearchResponse response = service.searchListedAssets(etfOnlyRequest("白酒ETF"));

        assertEquals(1, response.getItemsCount());
        verify(etfInfoDao).searchByKeyword("白酒ETF", 20);
        verify(meiliIndex, never()).search(any(com.meilisearch.sdk.SearchRequest.class));
    }

    @Test
    public void searchEtf_exactMatchSupplementKeptForCodeLikeQuery() throws Exception {
        EtfInfoDao etfInfoDao = mock(EtfInfoDao.class);
        when(etfInfoDao.getByTsCode("510300")).thenReturn(dbEtf("510300.SH", "沪深300ETF"));
        Index meiliIndex = mock(Index.class);
        SearchResult result = emptyResult();
        when(meiliIndex.search(any(com.meilisearch.sdk.SearchRequest.class))).thenReturn(result);
        DomesticListedAssetServiceImpl service = newService(etfInfoDao, meiliIndex);

        ListedAssetSearchResponse response = service.searchListedAssets(etfOnlyRequest("510300"));

        // 引擎正常返回零条时不做模糊扫描，但疑似代码的精确等值补查保留
        assertEquals(1, response.getItemsCount());
        assertEquals("510300.SH", response.getItems(0).getTsCode());
        verify(etfInfoDao, never()).searchByKeyword(anyString(), anyInt());
        verify(etfInfoDao).getByTsCode("510300");
        verify(etfInfoDao).getByIndexCode("510300", 20);
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }

    private static Object getField(Object target, String name) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(target);
    }
}
