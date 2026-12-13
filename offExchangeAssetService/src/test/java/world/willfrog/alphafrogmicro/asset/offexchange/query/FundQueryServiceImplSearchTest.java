package world.willfrog.alphafrogmicro.asset.offexchange.query;

import com.meilisearch.sdk.Client;
import com.meilisearch.sdk.Index;
import com.meilisearch.sdk.SearchRequest;
import com.meilisearch.sdk.exceptions.MeilisearchException;
import com.meilisearch.sdk.model.SearchResult;
import org.junit.Test;
import org.springframework.core.env.Environment;
import world.willfrog.alphafrogmicro.asset.offexchange.meili.OffExchangeMeiliClientProvider;
import world.willfrog.alphafrogmicro.market.persistence.dao.offexchange.fund.FundInfoDao;
import world.willfrog.alphafrogmicro.market.persistence.dao.offexchange.fund.FundNavDao;
import world.willfrog.alphafrogmicro.market.persistence.dao.offexchange.fund.FundPortfolioDao;
import world.willfrog.alphafrogmicro.market.persistence.dao.offexchange.usfund.UsFundInfoDao;
import world.willfrog.alphafrogmicro.market.persistence.dao.offexchange.usfund.UsFundNavDao;
import world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.etf.share.EtfShareSizeDao;
import world.willfrog.alphafrogmicro.market.persistence.pojo.offexchange.fund.FundInfo;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/**
 * 基金检索「引擎正常零条」与「引擎调用异常」两分支的单元测试（从旧
 * DomesticFundServiceImplSearchTest 迁移并补强）：
 * 正常零条直接返回空结果，只有真异常才回退关系库查询；
 * 回退保留旧的行数约束（两条查询各 limit 50、offset 0），并按 ts_code 去重；
 * 引擎命中直接读取文档里的原始 ts_code，不再从文档 ID 反解。
 */
public class FundQueryServiceImplSearchTest {

    private OffExchangeMeiliClientProvider meiliClientProvider;
    private Client meiliClient;

    private FundQueryServiceImpl newService(FundInfoDao fundInfoDao, Index meiliIndex) {
        Environment environment = mock(Environment.class);
        // getProperty(key, default) 一律返回默认值：引擎开关打开
        when(environment.getProperty(anyString(), anyString())).thenAnswer(inv -> inv.getArgument(1));

        meiliClientProvider = mock(OffExchangeMeiliClientProvider.class);
        meiliClient = mock(Client.class);
        when(meiliClient.index("funds")).thenReturn(meiliIndex);
        when(meiliClientProvider.getClient()).thenReturn(meiliClient);

        return new FundQueryServiceImpl(
                fundInfoDao,
                mock(FundNavDao.class),
                mock(FundPortfolioDao.class),
                mock(EtfShareSizeDao.class),
                mock(UsFundInfoDao.class),
                mock(UsFundNavDao.class),
                meiliClientProvider,
                environment);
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
    public void searchFunds_engineZeroResults_returnsEmptyWithoutDbFallback() throws Exception {
        FundInfoDao fundInfoDao = mock(FundInfoDao.class);
        Index meiliIndex = mock(Index.class);
        SearchResult emptySearchResult = emptyResult();
        when(meiliIndex.search(any(SearchRequest.class))).thenReturn(emptySearchResult);
        FundQueryServiceImpl service = newService(fundInfoDao, meiliIndex);

        List<FundInfo> result = service.searchFunds("不存在的基金", 100);

        assertEquals(0, result.size());
        verify(fundInfoDao, never()).searchFundInfoByTsCodeLike(anyString(), anyInt(), anyInt());
        verify(fundInfoDao, never()).getFundInfoByName(anyString(), anyInt(), anyInt());
    }

    @Test
    public void searchFunds_engineFailure_fallsBackToDbWithRowLimitAndDedupes() throws Exception {
        FundInfoDao fundInfoDao = mock(FundInfoDao.class);
        when(fundInfoDao.searchFundInfoByTsCodeLike("不存在的基金", 50, 0))
                .thenReturn(new ArrayList<>(List.of(dbFund("000001.OF", "华夏成长"))));
        // 名称查询与代码查询命中同一只基金，必须去重
        when(fundInfoDao.getFundInfoByName("不存在的基金", 50, 0))
                .thenReturn(List.of(dbFund("000002.OF", "华夏回报"),
                        dbFund("000001.OF", "华夏成长")));
        Index meiliIndex = mock(Index.class);
        when(meiliIndex.search(any(SearchRequest.class)))
                .thenThrow(new MeilisearchException("engine down"));
        FundQueryServiceImpl service = newService(fundInfoDao, meiliIndex);

        List<FundInfo> result = service.searchFunds("不存在的基金", 100);

        assertEquals(2, result.size());
        assertEquals("000001.OF", result.get(0).getTsCode());
        assertEquals("华夏基金", result.get(0).getManagement());
        // 回退路径保留行数约束（两条查询各 limit 50、offset 0）
        verify(fundInfoDao).searchFundInfoByTsCodeLike("不存在的基金", 50, 0);
        verify(fundInfoDao).getFundInfoByName("不存在的基金", 50, 0);
        // 回退必须走新的模糊方法，不能再依赖精确匹配的 getFundInfoByTsCode
        verify(fundInfoDao, never()).getFundInfoByTsCode(anyString(), anyInt(), anyInt());
    }

    @Test
    public void searchFunds_blankKeyword_returnsEmptyWithoutAnyQuery() {
        FundInfoDao fundInfoDao = mock(FundInfoDao.class);
        Index meiliIndex = mock(Index.class);
        FundQueryServiceImpl service = newService(fundInfoDao, meiliIndex);

        assertEquals(0, service.searchFunds(null, 100).size());
        assertEquals(0, service.searchFunds("   ", 100).size());

        verifyNoInteractions(meiliClientProvider);
        verifyNoInteractions(fundInfoDao);
    }

    @Test
    public void searchFunds_engineHits_readRawTsCodeAndMapFields() throws Exception {
        FundInfoDao fundInfoDao = mock(FundInfoDao.class);
        Map<String, Object> hit = new HashMap<>();
        hit.put("ts_code", "000001.OF");
        hit.put("name", "华夏成长");
        hit.put("management", "华夏基金");
        hit.put("fund_type", "契约型开放式");
        hit.put("market", "O");
        hit.put("benchmark", "沪深300");
        ArrayList<HashMap<String, Object>> hits = new ArrayList<>();
        hits.add(new HashMap<>(hit));
        SearchResult searchResult = mock(SearchResult.class);
        when(searchResult.getHits()).thenReturn(hits);
        Index meiliIndex = mock(Index.class);
        when(meiliIndex.search(any(SearchRequest.class))).thenReturn(searchResult);
        FundQueryServiceImpl service = newService(fundInfoDao, meiliIndex);

        List<FundInfo> result = service.searchFunds("华夏", 100);

        assertEquals(1, result.size());
        // 新文档保留原始代码，直接读取，不再 fromMeiliId 反解
        assertEquals("000001.OF", result.get(0).getTsCode());
        assertEquals("华夏成长", result.get(0).getName());
        assertEquals("华夏基金", result.get(0).getManagement());
        assertEquals("契约型开放式", result.get(0).getFundType());
        assertEquals("沪深300", result.get(0).getBenchmark());
        verify(fundInfoDao, never()).searchFundInfoByTsCodeLike(anyString(), anyInt(), anyInt());
    }

    @Test
    public void searchFunds_limitCapsMergedResults() throws Exception {
        FundInfoDao fundInfoDao = mock(FundInfoDao.class);
        Map<String, Object> first = new HashMap<>();
        first.put("ts_code", "000001.OF");
        first.put("name", "华夏成长");
        Map<String, Object> second = new HashMap<>();
        second.put("ts_code", "000002.OF");
        second.put("name", "华夏回报");
        ArrayList<HashMap<String, Object>> hits = new ArrayList<>();
        hits.add(new HashMap<>(first));
        hits.add(new HashMap<>(second));
        SearchResult searchResult = mock(SearchResult.class);
        when(searchResult.getHits()).thenReturn(hits);
        Index meiliIndex = mock(Index.class);
        when(meiliIndex.search(any(SearchRequest.class))).thenReturn(searchResult);
        FundQueryServiceImpl service = newService(fundInfoDao, meiliIndex);

        List<FundInfo> result = service.searchFunds("华夏", 1);

        assertEquals(1, result.size());
        assertEquals("000001.OF", result.get(0).getTsCode());
    }

    @Test
    public void findFundInfoByTsCode_usesOldLimitAndOffset() {
        FundInfoDao fundInfoDao = mock(FundInfoDao.class);
        when(fundInfoDao.getFundInfoByTsCode("000001.OF", 100, 0))
                .thenReturn(List.of(dbFund("000001.OF", "华夏成长")));
        FundQueryServiceImpl service = newService(fundInfoDao, mock(Index.class));

        List<FundInfo> result = service.findFundInfoByTsCode("000001.OF");

        assertEquals(1, result.size());
        verify(fundInfoDao).getFundInfoByTsCode("000001.OF", 100, 0);
        assertTrue(result.get(0).getTsCode().endsWith(".OF"));
    }
}
