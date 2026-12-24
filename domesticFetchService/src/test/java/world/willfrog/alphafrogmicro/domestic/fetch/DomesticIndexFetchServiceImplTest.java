package world.willfrog.alphafrogmicro.domestic.fetch;

import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import world.willfrog.alphafrogmicro.domestic.fetch.utils.DomesticIndexStoreUtils;
import world.willfrog.alphafrogmicro.domestic.fetch.utils.TuShareRequestUtils;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticIndexDailyFetchAllByDateRangeResponse;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticIndexDailyFetchByTradeDateRequest;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticIndexDailyFetchByTradeDateResponse;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticindexDailyFetchAllByDateRangeRequest;
import world.willfrog.alphafrogmicro.market.persistence.dao.onexchange.index.IndexInfoDao;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.index.IndexInfo;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DomesticIndexFetchServiceImplTest {

    private TuShareRequestUtils tuShareRequestUtils;
    private DomesticIndexStoreUtils domesticIndexStoreUtils;
    private IndexInfoDao indexInfoDao;
    private DomesticIndexFetchServiceImpl service;

    @BeforeEach
    void setUp() {
        tuShareRequestUtils = mock(TuShareRequestUtils.class);
        domesticIndexStoreUtils = mock(DomesticIndexStoreUtils.class);
        indexInfoDao = mock(IndexInfoDao.class);
        service = new DomesticIndexFetchServiceImpl(tuShareRequestUtils, domesticIndexStoreUtils, indexInfoDao);
    }

    @Test
    @SuppressWarnings("unchecked")
    void fetchIndexDailyAllByDateRangeShouldSkipIndexesWithoutLocalDailyHistory() {
        when(indexInfoDao.getAllIndexInfoTsCodesWithDaily(0, 2)).thenReturn(List.of("000300.SH"));
        when(tuShareRequestUtils.createTusharePostRequest(any())).thenReturn(tuShareResponse());
        when(domesticIndexStoreUtils.storeIndexDailyByRawTuShareOutput(any(), any())).thenReturn(1);

        DomesticIndexDailyFetchAllByDateRangeResponse response =
                service.fetchDomesticIndexDailyAllByDateRange(dateRangeRequest().build());

        assertEquals("success", response.getStatus());
        assertEquals(1, response.getFetchedItemsCount());
        ArgumentCaptor<Map<String, Object>> paramsCaptor = ArgumentCaptor.forClass(Map.class);
        verify(tuShareRequestUtils, times(1)).createTusharePostRequest(paramsCaptor.capture());
        Map<String, Object> queryParams = (Map<String, Object>) paramsCaptor.getValue().get("params");
        assertEquals("000300.SH", queryParams.get("ts_code"));
        verify(indexInfoDao).getAllIndexInfoTsCodesWithDaily(0, 2);
        verify(indexInfoDao, never()).getAllIndexInfoTsCodes(0, 2);
    }

    @Test
    @SuppressWarnings("unchecked")
    void fetchIndexDailyByTradeDateWithoutCodesShouldKeepOriginalPositionalLookup() {
        when(indexInfoDao.getAllIndexInfoTsCodesWithDaily(0, 2)).thenReturn(List.of("000300.SH"));
        when(tuShareRequestUtils.createTusharePostRequest(any())).thenReturn(tuShareResponse());
        when(domesticIndexStoreUtils.storeIndexDailyByRawTuShareOutput(any(), any())).thenReturn(1);

        DomesticIndexDailyFetchByTradeDateResponse response = service.fetchDomesticIndexDailyByTradeDate(
                tradeDateRequest().build());

        assertEquals("success", response.getStatus());
        assertEquals(1, response.getFetchedItemsCount());
        ArgumentCaptor<Map<String, Object>> paramsCaptor = ArgumentCaptor.forClass(Map.class);
        verify(tuShareRequestUtils).createTusharePostRequest(paramsCaptor.capture());
        Map<String, Object> queryParams = (Map<String, Object>) paramsCaptor.getValue().get("params");
        assertEquals("000300.SH", queryParams.get("ts_code"));
        verify(indexInfoDao).getAllIndexInfoTsCodesWithDaily(0, 2);
    }

    @Test
    @SuppressWarnings("unchecked")
    void fetchIndexDailyAllByDateRangeWithExplicitCodesShouldBypassDailyFilterAndCanonicalize() {
        when(indexInfoDao.getIndexInfoByTsCode("000009.SH", 1, 0)).thenReturn(List.of(new IndexInfo()));
        when(tuShareRequestUtils.createTusharePostRequest(any())).thenReturn(tuShareResponse());
        when(domesticIndexStoreUtils.storeIndexDailyByRawTuShareOutput(any(), any())).thenReturn(1);

        DomesticIndexDailyFetchAllByDateRangeResponse response = service.fetchDomesticIndexDailyAllByDateRange(
                dateRangeRequest().addTsCodes("000009.sh").addTsCodes("000009.SH").build());

        assertEquals("success", response.getStatus());
        assertEquals(1, response.getFetchedItemsCount());
        ArgumentCaptor<Map<String, Object>> paramsCaptor = ArgumentCaptor.forClass(Map.class);
        verify(tuShareRequestUtils, times(1)).createTusharePostRequest(paramsCaptor.capture());
        Map<String, Object> queryParams = (Map<String, Object>) paramsCaptor.getValue().get("params");
        assertEquals("000009.SH", queryParams.get("ts_code"));
        verify(indexInfoDao, never()).getAllIndexInfoTsCodesWithDaily(anyInt(), anyInt());
    }

    @Test
    @SuppressWarnings("unchecked")
    void fetchIndexDailyByTradeDateWithExplicitCodesShouldRequestEachCodeInOrder() {
        when(indexInfoDao.getIndexInfoByTsCode("000009.SH", 1, 0)).thenReturn(List.of(new IndexInfo()));
        when(indexInfoDao.getIndexInfoByTsCode("000010.SH", 1, 0)).thenReturn(List.of(new IndexInfo()));
        when(tuShareRequestUtils.createTusharePostRequest(any())).thenReturn(tuShareResponse());
        when(domesticIndexStoreUtils.storeIndexDailyByRawTuShareOutput(any(), any())).thenReturn(1);

        DomesticIndexDailyFetchByTradeDateResponse response = service.fetchDomesticIndexDailyByTradeDate(
                tradeDateRequest().addTsCodes("000009.SH").addTsCodes("000010.SH").build());

        assertEquals("success", response.getStatus());
        assertEquals(2, response.getFetchedItemsCount());
        ArgumentCaptor<Map<String, Object>> paramsCaptor = ArgumentCaptor.forClass(Map.class);
        verify(tuShareRequestUtils, times(2)).createTusharePostRequest(paramsCaptor.capture());
        List<String> requestedCodes = paramsCaptor.getAllValues().stream()
                .map(params -> (Map<String, Object>) params.get("params"))
                .map(queryParams -> String.valueOf(queryParams.get("ts_code")))
                .toList();
        assertEquals(List.of("000009.SH", "000010.SH"), requestedCodes);
        verify(indexInfoDao, never()).getAllIndexInfoTsCodesWithDaily(anyInt(), anyInt());
    }

    @Test
    void fetchIndexDailyAllByDateRangeWithUnknownCodesShouldFailBeforeAnyUpstreamRequest() {
        when(indexInfoDao.getIndexInfoByTsCode("000009.SH", 1, 0)).thenReturn(List.of(new IndexInfo()));
        when(indexInfoDao.getIndexInfoByTsCode("BAD1", 1, 0)).thenReturn(List.of());
        when(indexInfoDao.getIndexInfoByTsCode("BAD2", 1, 0)).thenReturn(List.of());

        DomesticIndexDailyFetchAllByDateRangeResponse response = service.fetchDomesticIndexDailyAllByDateRange(
                dateRangeRequest().addTsCodes("000009.SH").addTsCodes("BAD1").addTsCodes("BAD2").build());

        assertEquals("failure", response.getStatus());
        assertEquals(DomesticIndexFetchServiceImpl.INVALID_TS_CODES_RESULT, response.getFetchedItemsCount());
        assertTrue(response.getMessage().contains("BAD1,BAD2"), response.getMessage());
        verify(tuShareRequestUtils, never()).createTusharePostRequest(any());
        verify(domesticIndexStoreUtils, never()).storeIndexDailyByRawTuShareOutput(any(), any());
        verify(indexInfoDao, never()).getAllIndexInfoTsCodesWithDaily(anyInt(), anyInt());
    }

    @Test
    @SuppressWarnings("unchecked")
    void fetchIndexDailyAllByDateRangeWithExplicitCodeAndEmptyUpstreamShouldReturnSuccessZero() {
        when(indexInfoDao.getIndexInfoByTsCode("000009.SH", 1, 0)).thenReturn(List.of(new IndexInfo()));
        when(tuShareRequestUtils.createTusharePostRequest(any())).thenReturn(emptyTuShareResponse());
        // 上游返回空 items 时服务直接计 0 条、不调用入库；这里不给 store mock 预设返回值，避免掩盖真实分支。

        DomesticIndexDailyFetchAllByDateRangeResponse response = service.fetchDomesticIndexDailyAllByDateRange(
                dateRangeRequest().addTsCodes("000009.SH").build());

        assertEquals("success", response.getStatus());
        assertEquals(0, response.getFetchedItemsCount());
        ArgumentCaptor<Map<String, Object>> paramsCaptor = ArgumentCaptor.forClass(Map.class);
        verify(tuShareRequestUtils, times(1)).createTusharePostRequest(paramsCaptor.capture());
        Map<String, Object> queryParams = (Map<String, Object>) paramsCaptor.getValue().get("params");
        assertEquals("000009.SH", queryParams.get("ts_code"));
        verify(domesticIndexStoreUtils, never()).storeIndexDailyByRawTuShareOutput(any(), any());
        verify(indexInfoDao, never()).getAllIndexInfoTsCodesWithDaily(anyInt(), anyInt());
    }

    @Test
    void fetchIndexDailyByTradeDateWithUnknownCodesShouldFailBeforeAnyUpstreamRequest() {
        when(indexInfoDao.getIndexInfoByTsCode("000009.SH", 1, 0)).thenReturn(List.of(new IndexInfo()));
        when(indexInfoDao.getIndexInfoByTsCode("BAD1", 1, 0)).thenReturn(List.of());
        when(indexInfoDao.getIndexInfoByTsCode("BAD2", 1, 0)).thenReturn(List.of());

        DomesticIndexDailyFetchByTradeDateResponse response = service.fetchDomesticIndexDailyByTradeDate(
                tradeDateRequest().addTsCodes("000009.SH").addTsCodes("BAD1").addTsCodes("BAD2").build());

        assertEquals("failure", response.getStatus());
        assertEquals(-5, response.getFetchedItemsCount());
        assertEquals(DomesticIndexFetchServiceImpl.INVALID_TS_CODES_RESULT, response.getFetchedItemsCount());
        assertTrue(response.getMessage().contains("BAD1,BAD2"), response.getMessage());
        verify(tuShareRequestUtils, never()).createTusharePostRequest(any());
        verify(domesticIndexStoreUtils, never()).storeIndexDailyByRawTuShareOutput(any(), any());
        verify(indexInfoDao, never()).getAllIndexInfoTsCodesWithDaily(anyInt(), anyInt());
    }

    private static DomesticindexDailyFetchAllByDateRangeRequest.Builder dateRangeRequest() {
        return DomesticindexDailyFetchAllByDateRangeRequest.newBuilder()
                .setStartDate(1780243200000L)
                .setEndDate(1782230400000L)
                .setIndexOffset(0)
                .setIndexLimit(2)
                .setOffset(0)
                .setLimit(5000);
    }

    private static DomesticIndexDailyFetchByTradeDateRequest.Builder tradeDateRequest() {
        return DomesticIndexDailyFetchByTradeDateRequest.newBuilder()
                .setTradeDate(1780243200000L)
                .setIndexOffset(0)
                .setIndexLimit(2)
                .setOffset(0)
                .setLimit(5000);
    }

    private static JSONObject tuShareResponse() {
        JSONObject response = new JSONObject();
        JSONObject data = new JSONObject();
        JSONArray fields = new JSONArray();
        fields.add("ts_code");
        fields.add("trade_date");
        JSONArray row = new JSONArray();
        row.add("000300.SH");
        row.add("20260601");
        JSONArray items = new JSONArray();
        items.add(row);
        data.put("fields", fields);
        data.put("items", items);
        response.put("data", data);
        return response;
    }

    private static JSONObject emptyTuShareResponse() {
        JSONObject response = tuShareResponse();
        response.getJSONObject("data").put("items", new JSONArray());
        return response;
    }
}
