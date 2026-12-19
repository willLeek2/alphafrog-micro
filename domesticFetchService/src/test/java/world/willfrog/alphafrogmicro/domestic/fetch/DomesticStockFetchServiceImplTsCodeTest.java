package world.willfrog.alphafrogmicro.domestic.fetch;

import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import world.willfrog.alphafrogmicro.domestic.fetch.utils.DomesticStockStoreUtils;
import world.willfrog.alphafrogmicro.domestic.fetch.utils.TuShareRequestUtils;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticAdjFactorFetchByTradeDateRequest;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticStockDailyFetchAllByDateRangeRequest;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticStockDailyFetchByTradeDateRequest;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class DomesticStockFetchServiceImplTsCodeTest {

    private static final long TRADE_DATE_MS = 1_767_571_200_000L;
    private static final String TS_CODE = "600900.SH";

    private TuShareRequestUtils tuShareRequestUtils;
    private DomesticStockFetchServiceImpl service;

    @BeforeEach
    @SuppressWarnings("unchecked")
    void setUp() {
        tuShareRequestUtils = mock(TuShareRequestUtils.class);
        DomesticStockStoreUtils storeUtils = mock(DomesticStockStoreUtils.class);
        when(tuShareRequestUtils.createTusharePostRequest(any())).thenReturn(tuShareOkResponse());
        when(storeUtils.storeStockDailyByRawTuShareOutput(any(), any())).thenReturn(1);
        when(storeUtils.storeAdjFactorByRawTuShareOutput(any(), any())).thenReturn(1);
        service = new DomesticStockFetchServiceImpl(tuShareRequestUtils, storeUtils);
    }

    @Test
    void fetchStockDailyByTradeDatePutsTsCodeWhenPresent() {
        service.fetchStockDailyByTradeDate(dailyByTradeDate(TS_CODE));
        assertEquals(TS_CODE, capturedQueryParams().get("ts_code"));
        assertEquals("daily", capturedApiName());
    }

    @Test
    void fetchStockDailyByTradeDateOmitsTsCodeWhenBlank() {
        service.fetchStockDailyByTradeDate(dailyByTradeDate(""));
        assertFalse(capturedQueryParams().containsKey("ts_code"));

        service.fetchStockDailyByTradeDate(dailyByTradeDate("   "));
        assertFalse(lastQueryParams().containsKey("ts_code"));
    }

    @Test
    void fetchStockDailyAllByDateRangePutsTsCodeWhenPresent() {
        service.fetchStockDailyAllByDateRange(dailyByRange(TS_CODE));
        assertEquals(TS_CODE, capturedQueryParams().get("ts_code"));
        assertEquals("daily", capturedApiName());
    }

    @Test
    void fetchStockDailyAllByDateRangeOmitsTsCodeWhenBlank() {
        service.fetchStockDailyAllByDateRange(dailyByRange(""));
        assertFalse(capturedQueryParams().containsKey("ts_code"));

        service.fetchStockDailyAllByDateRange(dailyByRange("   "));
        assertFalse(lastQueryParams().containsKey("ts_code"));
    }

    @Test
    void fetchAdjFactorByTradeDatePutsTsCodeWhenPresent() {
        service.fetchAdjFactorByTradeDate(adjByTradeDate(TS_CODE));
        assertEquals(TS_CODE, capturedQueryParams().get("ts_code"));
        assertEquals("adj_factor", capturedApiName());
    }

    @Test
    void fetchAdjFactorByTradeDateOmitsTsCodeWhenBlank() {
        service.fetchAdjFactorByTradeDate(adjByTradeDate(""));
        assertFalse(capturedQueryParams().containsKey("ts_code"));

        service.fetchAdjFactorByTradeDate(adjByTradeDate("   "));
        assertFalse(lastQueryParams().containsKey("ts_code"));
    }

    @Test
    void fetchAdjFactorByTradeDateTrimsTsCode() {
        service.fetchAdjFactorByTradeDate(adjByTradeDate("  " + TS_CODE + "  "));
        assertEquals(TS_CODE, capturedQueryParams().get("ts_code"));
    }

    private DomesticStockDailyFetchByTradeDateRequest dailyByTradeDate(String tsCode) {
        var builder = DomesticStockDailyFetchByTradeDateRequest.newBuilder()
                .setTradeDate(TRADE_DATE_MS)
                .setOffset(0)
                .setLimit(6000);
        if (tsCode != null) {
            builder.setTsCode(tsCode);
        }
        return builder.build();
    }

    private DomesticStockDailyFetchAllByDateRangeRequest dailyByRange(String tsCode) {
        var builder = DomesticStockDailyFetchAllByDateRangeRequest.newBuilder()
                .setStartDate("20260105")
                .setEndDate("20260928")
                .setOffset(0)
                .setLimit(6000);
        if (tsCode != null) {
            builder.setTsCode(tsCode);
        }
        return builder.build();
    }

    private DomesticAdjFactorFetchByTradeDateRequest adjByTradeDate(String tsCode) {
        var builder = DomesticAdjFactorFetchByTradeDateRequest.newBuilder()
                .setTradeDate(TRADE_DATE_MS)
                .setOffset(0)
                .setLimit(6000);
        if (tsCode != null) {
            builder.setTsCode(tsCode);
        }
        return builder.build();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> capturedQueryParams() {
        ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        org.mockito.Mockito.verify(tuShareRequestUtils, org.mockito.Mockito.atLeastOnce())
                .createTusharePostRequest(captor.capture());
        return (Map<String, Object>) captor.getAllValues().get(0).get("params");
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> lastQueryParams() {
        ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        org.mockito.Mockito.verify(tuShareRequestUtils, org.mockito.Mockito.atLeastOnce())
                .createTusharePostRequest(captor.capture());
        return (Map<String, Object>) captor.getValue().get("params");
    }

    @SuppressWarnings("unchecked")
    private String capturedApiName() {
        ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        org.mockito.Mockito.verify(tuShareRequestUtils, org.mockito.Mockito.atLeastOnce())
                .createTusharePostRequest(captor.capture());
        return String.valueOf(captor.getAllValues().get(0).get("api_name"));
    }

    private static JSONObject tuShareOkResponse() {
        JSONObject response = new JSONObject();
        response.put("code", 0);
        JSONObject data = new JSONObject();
        JSONArray fields = new JSONArray();
        fields.add("ts_code");
        fields.add("trade_date");
        JSONArray row = new JSONArray();
        row.add("600900.SH");
        row.add("20260105");
        JSONArray items = new JSONArray();
        items.add(row);
        data.put("fields", fields);
        data.put("items", items);
        response.put("data", data);
        return response;
    }
}
