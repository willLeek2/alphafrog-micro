package world.willfrog.alphafrogmicro.domestic.fund;

import com.meilisearch.sdk.Client;
import com.meilisearch.sdk.Index;
import com.meilisearch.sdk.exceptions.MeilisearchException;
import com.meilisearch.sdk.model.SearchResult;
import org.junit.Test;
import org.springframework.core.env.Environment;
import world.willfrog.alphafrogmicro.common.dao.domestic.fund.EtfShareSizeDao;
import world.willfrog.alphafrogmicro.common.dao.domestic.fund.FundInfoDao;
import world.willfrog.alphafrogmicro.common.dao.domestic.fund.FundNavDao;
import world.willfrog.alphafrogmicro.common.dao.domestic.fund.FundPortfolioDao;
import world.willfrog.alphafrogmicro.common.pojo.domestic.fund.FundInfo;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticFundSearchRequest;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticFundSearchResponse;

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
 * 基金检索「引擎正常零条」与「引擎调用异常」两分支的单元测试：
 * 正常零条直接返回空结果，只有真异常才回退关系库查询，且回退保留行数约束。
 */
public class DomesticFundServiceImplSearchTest {

    private static final String MEILI_HOST = "http://localhost:7700";
    private static final String MEILI_API_KEY = "alphafrog_search_key";

    private DomesticFundServiceImpl newService(FundInfoDao fundInfoDao, Index meiliIndex) throws Exception {
        Environment environment = mock(Environment.class);
        // getProperty(key, default) 一律返回默认值：引擎开关打开、客户端连接参数与注入值一致
        when(environment.getProperty(anyString(), anyString())).thenAnswer(inv -> inv.getArgument(1));

        Client meiliClient = mock(Client.class);
        when(meiliClient.index("funds")).thenReturn(meiliIndex);

        DomesticFundServiceImpl service = new DomesticFundServiceImpl(
                mock(FundNavDao.class),
                fundInfoDao,
                mock(FundPortfolioDao.class),
                mock(EtfShareSizeDao.class),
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

    private FundInfo dbFund(String tsCode, String name) {
        FundInfo fundInfo = new FundInfo();
        fundInfo.setTsCode(tsCode);
        fundInfo.setName(name);
        fundInfo.setManagement("华夏基金");
        fundInfo.setFundType("契约型开放式");
        return fundInfo;
    }

    @Test
    public void searchDomesticFundInfo_engineZeroResults_returnsEmptyWithoutDbFallback() throws Exception {
        FundInfoDao fundInfoDao = mock(FundInfoDao.class);
        Index meiliIndex = mock(Index.class);
        SearchResult result = emptyResult();
        when(meiliIndex.search(any(com.meilisearch.sdk.SearchRequest.class))).thenReturn(result);
        DomesticFundServiceImpl service = newService(fundInfoDao, meiliIndex);

        DomesticFundSearchResponse response = service.searchDomesticFundInfo(
                DomesticFundSearchRequest.newBuilder().setQuery("不存在的基金").build());

        assertEquals(0, response.getItemsCount());
        verify(fundInfoDao, never()).getFundInfoByTsCode(anyString(), anyInt(), anyInt());
        verify(fundInfoDao, never()).getFundInfoByName(anyString(), anyInt(), anyInt());
    }

    @Test
    public void searchDomesticFundInfo_engineFailure_fallsBackToDbWithRowLimit() throws Exception {
        FundInfoDao fundInfoDao = mock(FundInfoDao.class);
        // 生产代码会在第一条结果上 addAll 合并第二条查询，桩数据需返回可变列表
        when(fundInfoDao.getFundInfoByTsCode("不存在的基金", 50, 0))
                .thenReturn(new ArrayList<>(List.of(dbFund("000001.OF", "华夏成长"))));
        when(fundInfoDao.getFundInfoByName("不存在的基金", 50, 0)).thenReturn(List.of(dbFund("000002.OF", "华夏回报")));
        Index meiliIndex = mock(Index.class);
        when(meiliIndex.search(any(com.meilisearch.sdk.SearchRequest.class)))
                .thenThrow(new MeilisearchException("engine down"));
        DomesticFundServiceImpl service = newService(fundInfoDao, meiliIndex);

        DomesticFundSearchResponse response = service.searchDomesticFundInfo(
                DomesticFundSearchRequest.newBuilder().setQuery("不存在的基金").build());

        assertEquals(2, response.getItemsCount());
        assertEquals("000001.OF", response.getItems(0).getTsCode());
        assertEquals("华夏基金", response.getItems(0).getManagement());
        // 回退路径保留行数约束（两条查询各 limit 50、offset 0）
        verify(fundInfoDao).getFundInfoByTsCode("不存在的基金", 50, 0);
        verify(fundInfoDao).getFundInfoByName("不存在的基金", 50, 0);
    }

    private static void setField(Object target, String name, Object value) throws Exception {
        Field field = target.getClass().getDeclaredField(name);
        field.setAccessible(true);
        field.set(target, value);
    }
}
