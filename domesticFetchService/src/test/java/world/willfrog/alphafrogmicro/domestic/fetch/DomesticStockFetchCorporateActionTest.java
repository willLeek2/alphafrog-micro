package world.willfrog.alphafrogmicro.domestic.fetch;

import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import world.willfrog.alphafrogmicro.domestic.fetch.utils.DomesticStockStoreUtils;
import world.willfrog.alphafrogmicro.domestic.fetch.utils.TuShareRequestUtils;

import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DomesticStockFetchCorporateActionTest {

    private TuShareRequestUtils tuShareRequestUtils;
    private CorporateActionStore corporateActionStore;
    private DomesticStockFetchServiceImpl service;

    @BeforeEach
    void setUp() {
        tuShareRequestUtils = mock(TuShareRequestUtils.class);
        corporateActionStore = mock(CorporateActionStore.class);
        service = new DomesticStockFetchServiceImpl(
                tuShareRequestUtils, mock(DomesticStockStoreUtils.class), corporateActionStore);
    }

    @Test
    @SuppressWarnings("unchecked")
    void stkLimitByTradeDatePaginatesWhenPageHits5800() {
        when(tuShareRequestUtils.createTusharePostRequest(any()))
                .thenReturn(page(5800))
                .thenReturn(page(12));
        when(corporateActionStore.storeStkLimit(any(), any())).thenReturn(5800, 12);

        int stored = service.fetchStkLimitByTradeDate("20231229", 0, 5800);

        assertEquals(5812, stored);
        ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        verify(tuShareRequestUtils, times(2)).createTusharePostRequest(captor.capture());
        Map<String, Object> first = (Map<String, Object>) captor.getAllValues().get(0).get("params");
        Map<String, Object> second = (Map<String, Object>) captor.getAllValues().get(1).get("params");
        assertEquals("stk_limit", captor.getAllValues().get(0).get("api_name"));
        assertEquals(0, first.get("offset"));
        assertEquals(5800, second.get("offset"));
        assertEquals("20231229", first.get("trade_date"));
    }

    @Test
    @SuppressWarnings("unchecked")
    void dividendByTsCodeUsesApiNameDividend() {
        when(tuShareRequestUtils.createTusharePostRequest(any())).thenReturn(page(2));
        when(corporateActionStore.storeDividend(any(), any())).thenReturn(2);

        int stored = service.fetchStockDividendByTsCode("600519.SH", 0, 2000);

        assertEquals(2, stored);
        ArgumentCaptor<Map<String, Object>> captor = ArgumentCaptor.forClass(Map.class);
        verify(tuShareRequestUtils).createTusharePostRequest(captor.capture());
        assertEquals("dividend", captor.getValue().get("api_name"));
        Map<String, Object> query = (Map<String, Object>) captor.getValue().get("params");
        assertEquals("600519.SH", query.get("ts_code"));
    }

    private static JSONObject page(int rows) {
        JSONObject data = new JSONObject();
        JSONArray items = new JSONArray();
        for (int i = 0; i < rows; i++) {
            items.add(JSONArray.parseArray("[\"600519.SH\"]"));
        }
        data.put("items", items);
        data.put("fields", JSONArray.parseArray("[\"ts_code\"]"));
        JSONObject response = new JSONObject();
        response.put("data", data);
        return response;
    }
}
