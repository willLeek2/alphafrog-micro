package world.willfrog.alphafrogmicro.portfolioservice.calculation;

import org.junit.jupiter.api.Test;

import java.time.OffsetDateTime;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CalculationDataConverterTest {
    /**
     * 测试库补数窗口示例，仅作合成行，不是生产过滤条件。
     * 600900.SH 600036.SH 000001.SZ 510300.SH，2026-01-05 到 2026-09-28。
     * EXAMPLE_BUSINESS_DATE 对应东八区日历日 2026-01-05 00:00:00。
     */
    private static final String EXAMPLE_OBJECT_ID = "600900.SH";
    private static final Long EXAMPLE_BUSINESS_DATE = 1_767_542_400_000L;

    @Test
    void missingAdjFactorDoesNotInventOnePointZero() {
        Map<String, String> values = new HashMap<>();
        values.put("close", "29.80");
        WideQuoteRow row = WideQuoteRow.builder()
                .objectId(EXAMPLE_OBJECT_ID)
                .symbolType(SymbolTypes.STOCK)
                .businessDate(EXAMPLE_BUSINESS_DATE)
                .availableAt("")
                .source("alphafrog_stock_daily / TuShare")
                .values(values)
                .build();

        List<ConvertedFieldRecord> records = CalculationDataConverter.splitWideRow(
                row, List.of("close", "adj_factor", "adj_close_cumulative"));

        ConvertedFieldRecord close = find(records, "close");
        assertFalse(close.getIsNull());
        assertEquals("29.80", close.getValue());

        ConvertedFieldRecord factor = find(records, "adj_factor");
        assertTrue(factor.getIsNull());
        assertNull(factor.getValue());

        ConvertedFieldRecord constructed = find(records, "adj_close_cumulative");
        assertTrue(constructed.getIsNull());
        assertNull(constructed.getValue());
        assertFalse("1.0".equals(constructed.getValue()));
        assertFalse("1".equals(constructed.getValue()));
    }

    @Test
    void presentAdjFactorConstructsCumulativeClose() {
        Map<String, String> values = new HashMap<>();
        values.put("close", "29.80");
        values.put("adj_factor", "1.2345");
        WideQuoteRow row = WideQuoteRow.builder()
                .objectId(EXAMPLE_OBJECT_ID)
                .businessDate(EXAMPLE_BUSINESS_DATE)
                .source("alphafrog_stock_daily / TuShare")
                .values(values)
                .build();

        ConvertedFieldRecord constructed = find(
                CalculationDataConverter.splitWideRow(row, List.of("adj_close_cumulative")),
                "adj_close_cumulative");
        assertFalse(constructed.getIsNull());
        assertEquals("36.7881", constructed.getValue());
    }

    @Test
    void businessDatePassesThroughUnchanged() {
        Map<String, String> values = new HashMap<>();
        values.put("close", "29.80");
        WideQuoteRow row = WideQuoteRow.builder()
                .objectId(EXAMPLE_OBJECT_ID)
                .businessDate(EXAMPLE_BUSINESS_DATE)
                .availableAt("  ")
                .source("alphafrog_stock_daily / TuShare")
                .values(values)
                .build();

        ConvertedFieldRecord close = find(
                CalculationDataConverter.splitWideRow(row, List.of("close")),
                "close");
        assertSame(EXAMPLE_BUSINESS_DATE, close.getBusinessDate());
        assertNull(close.getAvailableAt());
    }

    @Test
    void emptyAvailableAtDoesNotFilter() {
        OffsetDateTime decisionTime = OffsetDateTime.parse("2026-01-05T15:00:00+08:00");
        assertTrue(CalculationDataConverter.passesAvailableTimeFilter(null, decisionTime));
        assertTrue(CalculationDataConverter.passesAvailableTimeFilter("", decisionTime));
        assertTrue(CalculationDataConverter.passesAvailableTimeFilter("   ", decisionTime));
        assertTrue(CalculationDataConverter.passesAvailableTimeFilter(
                "2026-01-05T15:00:00+08:00", decisionTime));
        assertFalse(CalculationDataConverter.passesAvailableTimeFilter(
                "2026-01-06T00:00:00+08:00", decisionTime));
    }

    private static ConvertedFieldRecord find(List<ConvertedFieldRecord> records, String fieldId) {
        return records.stream()
                .filter(record -> fieldId.equals(record.getFieldId()))
                .findFirst()
                .orElseThrow();
    }
}
