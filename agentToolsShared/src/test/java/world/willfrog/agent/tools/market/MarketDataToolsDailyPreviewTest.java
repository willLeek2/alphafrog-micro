package world.willfrog.agent.tools.market;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

class MarketDataToolsDailyPreviewTest {

    @Test
    void thresholdsMatchRequirement() {
        assertEquals(100, MarketDataTools.DAILY_FULL_BODY_ROW_LIMIT);
        assertEquals(10, MarketDataTools.DAILY_PREVIEW_ROW_LIMIT);
    }

    @Test
    void fiveRowsKeepEveryDataRow() {
        List<Map<String, Object>> selected = MarketDataTools.selectDailyResultRows(rows(5));
        assertEquals(5, selected.size());
        assertEquals(1, selected.get(0).get("trade_date"));
        assertEquals(5, selected.get(4).get("trade_date"));
    }

    @Test
    void oneHundredOneRowsKeepTenPreviewRowsAndDropTheEleventh() {
        List<Map<String, Object>> selected = MarketDataTools.selectDailyResultRows(rows(101));
        assertEquals(10, selected.size());
        assertEquals(10, selected.get(9).get("trade_date"));
        assertFalse(selected.stream().anyMatch(row -> Integer.valueOf(11).equals(row.get("trade_date"))));
    }

    private static List<Map<String, Object>> rows(int count) {
        List<Map<String, Object>> rows = new ArrayList<>();
        for (int i = 1; i <= count; i++) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("trade_date", i);
            row.put("close", i * 1.0);
            rows.add(row);
        }
        return rows;
    }
}
