package world.willfrog.alphafrogmicro.asset.onexchange.query;

import com.meilisearch.sdk.Client;
import com.meilisearch.sdk.Index;
import com.meilisearch.sdk.SearchRequest;
import com.meilisearch.sdk.exceptions.MeilisearchException;
import com.meilisearch.sdk.model.SearchResult;
import org.junit.Test;
import world.willfrog.alphafrogmicro.asset.onexchange.meili.MeiliClientProvider;
import world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.etf.EtfAdjFactorDao;
import world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.etf.EtfDailyDao;
import world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.etf.EtfInfoDao;
import world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.etf.share.EtfShareSizeDao;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.etf.EtfInfo;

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
 * ETF 关键词检索「引擎正常返回（含零条/少于上限）」与「引擎禁用或调用异常」两分支的单元测试，
 * 覆盖点从旧 DomesticListedAssetServiceImplSearchTest 迁移而来：
 * 引擎成功时跳过数据库关键字模糊扫描，引擎异常或禁用时回退数据库。
 */
public class EtfQueryServiceImplTest {

    private EtfQueryServiceImpl newService(EtfInfoDao etfInfoDao,
                                           Index meiliIndex,
                                           boolean meiliEnabled) {
        MeiliClientProvider meiliClientProvider = mock(MeiliClientProvider.class);
        when(meiliClientProvider.enabled()).thenReturn(meiliEnabled);
        Client meiliClient = mock(Client.class);
        when(meiliClientProvider.getClient()).thenReturn(meiliClient);
        when(meiliClient.index("etfs")).thenReturn(meiliIndex);

        return new EtfQueryServiceImpl(
                etfInfoDao,
                mock(EtfDailyDao.class),
                mock(EtfAdjFactorDao.class),
                mock(EtfShareSizeDao.class),
                meiliClientProvider);
    }

    private SearchResult emptyResult() {
        SearchResult searchResult = mock(SearchResult.class);
        when(searchResult.getHits()).thenReturn(new ArrayList<>());
        return searchResult;
    }

    private SearchResult hitResult() {
        HashMap<String, Object> hit = new HashMap<>();
        // 新格式文档：ts_code 保留原始代码，id 是编码后的主键
        hit.put("id", "etf_510300__DOT__SH");
        hit.put("ts_code", "510300.SH");
        hit.put("name", "沪深300ETF");
        hit.put("full_name", "华泰柏瑞沪深300交易型开放式指数证券投资基金");
        hit.put("exchange", "SSE");
        hit.put("etf_type", "股票型");
        hit.put("index_code", "000300.SH");
        hit.put("index_name", "沪深300");
        hit.put("mgr_name", "华泰柏瑞基金");
        hit.put("list_status", "L");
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

    @Test
    public void searchEtfs_engineZeroResults_skipsKeywordScan() throws Exception {
        EtfInfoDao etfInfoDao = mock(EtfInfoDao.class);
        Index meiliIndex = mock(Index.class);
        SearchResult emptyResult = emptyResult();
        when(meiliIndex.search(any(SearchRequest.class))).thenReturn(emptyResult);
        EtfQueryServiceImpl service = newService(etfInfoDao, meiliIndex, true);

        List<EtfInfo> result = service.searchEtfs("白酒ETF", 20);

        assertTrue(result.isEmpty());
        // 引擎正常返回零条：不做关键字模糊扫描
        verify(etfInfoDao, never()).searchByKeyword(anyString(), anyInt());
    }

    @Test
    public void searchEtfs_engineHitsUnderLimit_returnsEngineResultsOnly() throws Exception {
        EtfInfoDao etfInfoDao = mock(EtfInfoDao.class);
        Index meiliIndex = mock(Index.class);
        SearchResult hitResult = hitResult();
        when(meiliIndex.search(any(SearchRequest.class))).thenReturn(hitResult);
        EtfQueryServiceImpl service = newService(etfInfoDao, meiliIndex, true);

        List<EtfInfo> result = service.searchEtfs("沪深三百", 20);

        // 引擎返回 1 条、少于上限 20 条，同样不再用模糊扫描补齐
        assertEquals(1, result.size());
        assertEquals("510300.SH", result.get(0).getTsCode());
        assertEquals("沪深300ETF", result.get(0).getName());
        assertEquals("SSE", result.get(0).getExchange());
        assertEquals("股票型", result.get(0).getEtfType());
        assertEquals("000300.SH", result.get(0).getIndexCode());
        assertEquals("沪深300", result.get(0).getIndexName());
        assertEquals("华泰柏瑞基金", result.get(0).getMgrName());
        verify(etfInfoDao, never()).searchByKeyword(anyString(), anyInt());
    }

    @Test
    public void searchEtfs_engineFailure_fallsBackToKeywordScan() throws Exception {
        EtfInfoDao etfInfoDao = mock(EtfInfoDao.class);
        when(etfInfoDao.searchByKeyword("白酒ETF", 20))
                .thenReturn(new ArrayList<>(List.of(dbEtf("512880.SH", "红利ETF"))));
        Index meiliIndex = mock(Index.class);
        when(meiliIndex.search(any(SearchRequest.class)))
                .thenThrow(new MeilisearchException("engine down"));
        EtfQueryServiceImpl service = newService(etfInfoDao, meiliIndex, true);

        List<EtfInfo> result = service.searchEtfs("白酒ETF", 20);

        assertEquals(1, result.size());
        assertEquals("512880.SH", result.get(0).getTsCode());
        verify(etfInfoDao).searchByKeyword("白酒ETF", 20);
    }

    @Test
    public void searchEtfs_engineDisabled_fallsBackToKeywordScan() throws Exception {
        EtfInfoDao etfInfoDao = mock(EtfInfoDao.class);
        when(etfInfoDao.searchByKeyword("白酒ETF", 20))
                .thenReturn(new ArrayList<>(List.of(dbEtf("512880.SH", "红利ETF"))));
        Index meiliIndex = mock(Index.class);
        EtfQueryServiceImpl service = newService(etfInfoDao, meiliIndex, false);

        List<EtfInfo> result = service.searchEtfs("白酒ETF", 20);

        assertEquals(1, result.size());
        verify(etfInfoDao).searchByKeyword("白酒ETF", 20);
        verify(meiliIndex, never()).search(any(SearchRequest.class));
    }
}
