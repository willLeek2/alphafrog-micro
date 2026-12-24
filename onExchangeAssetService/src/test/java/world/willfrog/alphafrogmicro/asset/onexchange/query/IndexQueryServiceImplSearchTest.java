package world.willfrog.alphafrogmicro.asset.onexchange.query;

import com.meilisearch.sdk.Client;
import com.meilisearch.sdk.Index;
import com.meilisearch.sdk.SearchRequest;
import com.meilisearch.sdk.exceptions.MeilisearchException;
import com.meilisearch.sdk.model.SearchResult;
import org.junit.Test;
import org.springframework.core.env.Environment;
import world.willfrog.alphafrogmicro.asset.onexchange.meili.MeiliClientProvider;
import world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.calendar.TradeCalendarDao;
import world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.common.DataCompletenessDao;
import world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.index.IndexDailyBasicDao;
import world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.index.IndexInfoDao;
import world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.index.IndexQuoteDao;
import world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.index.IndexWeightDao;
import world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.index.SwIndustryClassifyDao;
import world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.index.SwIndustryMemberDao;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.index.IndexInfo;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 指数检索「引擎正常零条」与「引擎调用异常」两分支的单元测试（从旧
 * DomesticIndexServiceImplSearchTest 迁移）：
 * 正常零条直接返回空结果，只有真异常才回退关系库查询，且回退保留行数约束。
 *
 * 新同步写入 MeiliSearch 的文档里 ts_code 是原始值，检索结果直接读取，不再从文档 ID 反推。
 */
public class IndexQueryServiceImplSearchTest {

    private IndexQueryServiceImpl newService(IndexInfoDao indexInfoDao, Index meiliIndex) {
        Client meiliClient = mock(Client.class);
        when(meiliClient.index("indices")).thenReturn(meiliIndex);
        MeiliClientProvider provider = new MeiliClientProvider(mock(Environment.class)) {
            @Override
            public boolean enabled() {
                return true;
            }

            @Override
            public Client getClient() {
                return meiliClient;
            }
        };
        return new IndexQueryServiceImpl(
                indexInfoDao,
                mock(IndexQuoteDao.class),
                mock(IndexDailyBasicDao.class),
                mock(IndexWeightDao.class),
                mock(TradeCalendarDao.class),
                mock(DataCompletenessDao.class),
                mock(SwIndustryMemberDao.class),
                mock(SwIndustryClassifyDao.class),
                provider);
    }

    private SearchResult searchHits(List<HashMap<String, Object>> hits) {
        SearchResult searchResult = mock(SearchResult.class);
        when(searchResult.getHits()).thenReturn(new ArrayList<>(hits));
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
    public void searchIndices_engineZeroResults_returnsEmptyWithoutDbFallback() throws Exception {
        IndexInfoDao indexInfoDao = mock(IndexInfoDao.class);
        Index meiliIndex = mock(Index.class);
        SearchResult emptyResult = searchHits(List.of());
        when(meiliIndex.search(any(SearchRequest.class))).thenReturn(emptyResult);
        IndexQueryServiceImpl service = newService(indexInfoDao, meiliIndex);

        List<IndexInfo> result = service.searchIndices("不存在的指数", 200);

        assertEquals(0, result.size());
        verify(indexInfoDao, never()).searchIndexInfoWithDailyFilter(anyString(), anyInt(), anyInt(), anyBoolean());
    }

    @Test
    public void searchIndices_engineFailure_fallsBackToDbWithRowLimit() throws Exception {
        IndexInfoDao indexInfoDao = mock(IndexInfoDao.class);
        when(indexInfoDao.searchIndexInfoWithDailyFilter("不存在的指数", 200, 0, false)).thenReturn(List.of(dbIndex()));
        Index meiliIndex = mock(Index.class);
        when(meiliIndex.search(any(SearchRequest.class)))
                .thenThrow(new MeilisearchException("engine down"));
        IndexQueryServiceImpl service = newService(indexInfoDao, meiliIndex);

        List<IndexInfo> result = service.searchIndices("不存在的指数", 200);

        assertEquals(1, result.size());
        assertEquals("000300.SH", result.get(0).getTsCode());
        assertEquals(Integer.valueOf(1), result.get(0).getHasDaily());
        verify(indexInfoDao).searchIndexInfoWithDailyFilter("不存在的指数", 200, 0, false);
    }

    @Test
    public void searchIndices_engineHit_readsRawTsCodeFromDocument() throws Exception {
        IndexInfoDao indexInfoDao = mock(IndexInfoDao.class);
        HashMap<String, Object> hit = new HashMap<>();
        // 新同步写入的文档：ts_code 是原始值，不是 000300_SH
        hit.put("ts_code", "000300.SH");
        hit.put("name", "沪深300");
        hit.put("full_name", "沪深300指数");
        hit.put("market", "SI");
        hit.put("has_daily", 1);
        Index meiliIndex = mock(Index.class);
        SearchResult searchResult = searchHits(List.of(hit));
        when(meiliIndex.search(any(SearchRequest.class))).thenReturn(searchResult);
        IndexQueryServiceImpl service = newService(indexInfoDao, meiliIndex);

        List<IndexInfo> result = service.searchIndices("沪深300", 200);

        assertEquals(1, result.size());
        assertEquals("000300.SH", result.get(0).getTsCode());
        assertEquals(Integer.valueOf(1), result.get(0).getHasDaily());
        verify(indexInfoDao, never()).searchIndexInfoWithDailyFilter(anyString(), anyInt(), anyInt(), anyBoolean());
    }

    @Test
    public void searchIndices_blankQuery_returnsEmptyWithoutEngineCall() {
        IndexInfoDao indexInfoDao = mock(IndexInfoDao.class);
        Index meiliIndex = mock(Index.class);
        IndexQueryServiceImpl service = newService(indexInfoDao, meiliIndex);

        assertEquals(0, service.searchIndices("   ", 200).size());
        verify(indexInfoDao, never()).searchIndexInfoWithDailyFilter(anyString(), anyInt(), anyInt(), anyBoolean());
    }

    @Test
    public void searchIndices_default_filtersQuotedIndicesOnEngine() throws Exception {
        IndexInfoDao indexInfoDao = mock(IndexInfoDao.class);
        Index meiliIndex = mock(Index.class);
        SearchResult emptyResult = searchHits(List.of());
        when(meiliIndex.search(any(SearchRequest.class))).thenReturn(emptyResult);
        IndexQueryServiceImpl service = newService(indexInfoDao, meiliIndex);

        service.searchIndices("沪深300", 200);

        org.mockito.ArgumentCaptor<SearchRequest> captor = org.mockito.ArgumentCaptor.forClass(SearchRequest.class);
        verify(meiliIndex).search(captor.capture());
        String[] filter = captor.getValue().getFilter();
        org.junit.Assert.assertNotNull(filter);
        assertEquals("has_daily = 1", filter[0]);
        verify(indexInfoDao, never()).searchIndexInfoWithDailyFilter(anyString(), anyInt(), anyInt(), anyBoolean());
    }

    @Test
    public void searchIndices_includeNoQuote_omitsEngineFilter() throws Exception {
        IndexInfoDao indexInfoDao = mock(IndexInfoDao.class);
        Index meiliIndex = mock(Index.class);
        SearchResult emptyResult = searchHits(List.of());
        when(meiliIndex.search(any(SearchRequest.class))).thenReturn(emptyResult);
        IndexQueryServiceImpl service = newService(indexInfoDao, meiliIndex);

        service.searchIndices("消费", 200, true);

        org.mockito.ArgumentCaptor<SearchRequest> captor = org.mockito.ArgumentCaptor.forClass(SearchRequest.class);
        verify(meiliIndex).search(captor.capture());
        org.junit.Assert.assertNull(captor.getValue().getFilter());
        verify(indexInfoDao, never()).searchIndexInfoWithDailyFilter(anyString(), anyInt(), anyInt(), anyBoolean());
    }

    @Test
    public void searchIndices_includeNoQuote_skipsEngineFilterAndPassesFlagToDbFallback() throws Exception {
        IndexInfoDao indexInfoDao = mock(IndexInfoDao.class);
        when(indexInfoDao.searchIndexInfoWithDailyFilter(eq("消费"), eq(200), eq(0), eq(true)))
                .thenReturn(List.of(dbIndex()));
        Index meiliIndex = mock(Index.class);
        when(meiliIndex.search(any(SearchRequest.class)))
                .thenThrow(new MeilisearchException("engine down"));
        IndexQueryServiceImpl service = newService(indexInfoDao, meiliIndex);

        List<IndexInfo> result = service.searchIndices("消费", 200, true);

        assertEquals(1, result.size());
        verify(indexInfoDao).searchIndexInfoWithDailyFilter("消费", 200, 0, true);
    }
}
