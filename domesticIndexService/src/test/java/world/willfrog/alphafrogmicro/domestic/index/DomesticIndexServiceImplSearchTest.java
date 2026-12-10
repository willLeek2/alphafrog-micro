package world.willfrog.alphafrogmicro.domestic.index;

import com.meilisearch.sdk.Client;
import com.meilisearch.sdk.Index;
import com.meilisearch.sdk.exceptions.MeilisearchException;
import com.meilisearch.sdk.model.SearchResult;
import org.junit.Test;
import org.springframework.core.env.Environment;
import world.willfrog.alphafrogmicro.common.dao.domestic.calendar.TradeCalendarDao;
import world.willfrog.alphafrogmicro.common.dao.domestic.index.IndexDailyBasicDao;
import world.willfrog.alphafrogmicro.common.dao.domestic.index.IndexInfoDao;
import world.willfrog.alphafrogmicro.common.dao.domestic.index.IndexQuoteDao;
import world.willfrog.alphafrogmicro.common.dao.domestic.index.IndexWeightDao;
import world.willfrog.alphafrogmicro.common.pojo.domestic.index.IndexInfo;
import world.willfrog.alphafrogmicro.domestic.index.service.IndexDataCompletenessService;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticIndexSearchRequest;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticIndexSearchResponse;

import java.lang.reflect.Field;
import java.util.ArrayList;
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
 * 指数检索「引擎正常零条」与「引擎调用异常」两分支的单元测试：
 * 正常零条直接返回空结果，只有真异常才回退关系库查询，且回退保留行数约束。
 */
public class DomesticIndexServiceImplSearchTest {

    private static final String MEILI_HOST = "http://localhost:7700";
    private static final String MEILI_API_KEY = "alphafrog_search_key";

    private DomesticIndexServiceImpl newService(IndexInfoDao indexInfoDao, Index meiliIndex) throws Exception {
        Environment environment = mock(Environment.class);
        // getProperty(key, default) 一律返回默认值：引擎开关打开、客户端连接参数与注入值一致
        when(environment.getProperty(anyString(), anyString())).thenAnswer(inv -> inv.getArgument(1));

        Client meiliClient = mock(Client.class);
        when(meiliClient.index("indices")).thenReturn(meiliIndex);

        DomesticIndexServiceImpl service = new DomesticIndexServiceImpl(
                indexInfoDao,
                mock(IndexQuoteDao.class),
                mock(IndexWeightDao.class),
                mock(IndexDataCompletenessService.class),
                mock(TradeCalendarDao.class),
                mock(IndexDailyBasicDao.class),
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

    private IndexInfo dbIndex() {
        IndexInfo indexInfo = new IndexInfo();
        indexInfo.setTsCode("000300.SH");
        indexInfo.setName("沪深300");
        indexInfo.setFullName("沪深300指数");
        indexInfo.setMarket("SI");
        indexInfo.setHasDaily(1);
        return indexInfo;
    }

    @Test
    public void searchDomesticIndex_engineZeroResults_returnsEmptyWithoutDbFallback() throws Exception {
        IndexInfoDao indexInfoDao = mock(IndexInfoDao.class);
        Index meiliIndex = mock(Index.class);
        SearchResult result = emptyResult();
        when(meiliIndex.search(any(com.meilisearch.sdk.SearchRequest.class))).thenReturn(result);
        DomesticIndexServiceImpl service = newService(indexInfoDao, meiliIndex);

        DomesticIndexSearchResponse response = service.searchDomesticIndex(
                DomesticIndexSearchRequest.newBuilder().setQuery("不存在的指数").build());

        assertEquals(0, response.getItemsCount());
        verify(indexInfoDao, never()).searchIndexInfoWithDaily(anyString(), anyInt(), anyInt());
    }

    @Test
    public void searchDomesticIndex_engineFailure_fallsBackToDbWithRowLimit() throws Exception {
        IndexInfoDao indexInfoDao = mock(IndexInfoDao.class);
        when(indexInfoDao.searchIndexInfoWithDaily("不存在的指数", 200, 0)).thenReturn(List.of(dbIndex()));
        Index meiliIndex = mock(Index.class);
        when(meiliIndex.search(any(com.meilisearch.sdk.SearchRequest.class)))
                .thenThrow(new MeilisearchException("engine down"));
        DomesticIndexServiceImpl service = newService(indexInfoDao, meiliIndex);

        DomesticIndexSearchResponse response = service.searchDomesticIndex(
                DomesticIndexSearchRequest.newBuilder().setQuery("不存在的指数").build());

        assertEquals(1, response.getItemsCount());
        assertEquals("000300.SH", response.getItems(0).getTsCode());
        assertEquals(1, response.getItems(0).getHasDaily());
        // 回退路径保留行数约束（limit 200、offset 0）
        verify(indexInfoDao).searchIndexInfoWithDaily("不存在的指数", 200, 0);
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}
