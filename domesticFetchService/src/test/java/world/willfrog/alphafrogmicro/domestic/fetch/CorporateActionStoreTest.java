package world.willfrog.alphafrogmicro.domestic.fetch;

import com.alibaba.fastjson.JSONArray;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;

class CorporateActionStoreTest {

    @Test
    void dividendUpsertUsesExpressionConflictTarget() {
        assertTrue(CorporateActionStore.DIVIDEND_UPSERT_SQL.contains(
                "(COALESCE(ex_date, 0)), (COALESCE(imp_ann_date, 0))"));
        assertTrue(CorporateActionStore.DIVIDEND_UPSERT_SQL.contains("ON CONFLICT"));
    }

    @Test
    void parseCompactDateAcceptsNumericAndDashed() {
        assertEquals(20231231L, CorporateActionStore.parseCompactDate("20231231"));
        assertEquals(20231231L, CorporateActionStore.parseCompactDate("2023-12-31"));
        assertEquals(20231231L, CorporateActionStore.parseCompactDate(20231231));
        assertEquals(null, CorporateActionStore.parseCompactDate(""));
        assertEquals(null, CorporateActionStore.parseCompactDate(null));
    }

    @Test
    void storeDividendSkipsRowsMissingUniqueKey() {
        JdbcTemplate jdbc = mock(JdbcTemplate.class);
        CorporateActionStore store = new CorporateActionStore(jdbc);
        JSONArray fields = JSONArray.parseArray("[\"ts_code\",\"end_date\",\"ann_date\",\"div_proc\",\"ex_date\"]");
        JSONArray data = new JSONArray();
        data.add(JSONArray.parseArray("[\"600519.SH\",20231231,20231201,\"实施\",20240108]"));
        data.add(JSONArray.parseArray("[\"600519.SH\",20231231,20231201,null,20240108]"));
        int stored = store.storeDividend(data, fields);
        assertEquals(1, stored);
        verify(jdbc).batchUpdate(eq(CorporateActionStore.DIVIDEND_UPSERT_SQL),
                org.mockito.ArgumentMatchers.<java.util.List<Object[]>>any());
    }

    @Test
    void exchangeOfMapsSuffixToSseSzse() {
        assertEquals("SSE", CorporateActionStore.exchangeOf("600519.SH"));
        assertEquals("SZSE", CorporateActionStore.exchangeOf("000001.SZ"));
        assertEquals("BSE", CorporateActionStore.exchangeOf("430047.BJ"));
        assertEquals("SSE", CorporateActionStore.canonicalExchange("SSE"));
        assertEquals("SZSE", CorporateActionStore.canonicalExchange("sz"));
    }
}
