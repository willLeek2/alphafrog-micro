package world.willfrog.alphafrogmicro.portfolioservice.calculation;

import java.math.BigDecimal;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 把行情宽表一行拆成多条「字段加取值」记录。业务日期原样带过；可用时间为空表示不按它过滤。
 * {@code adj_close_cumulative} 由收盘价乘累计因子构造；缺因子时 {@code isNull=true}，不把因子当成 1.0。
 */
public final class CalculationDataConverter {
    private CalculationDataConverter() {
    }

    public static List<ConvertedFieldRecord> splitWideRow(WideQuoteRow row, List<String> fieldIds) {
        if (row == null) {
            return List.of();
        }
        List<ConvertedFieldRecord> records = new ArrayList<>();
        for (String fieldId : resolveFieldIds(row, fieldIds)) {
            records.add(convertField(row, fieldId));
        }
        return List.copyOf(records);
    }

    /**
     * 可用时间为空或空白时不按它过滤，该点保留。
     */
    public static boolean passesAvailableTimeFilter(String availableAt, OffsetDateTime decisionTime) {
        if (availableAt == null || availableAt.isBlank()) {
            return true;
        }
        if (decisionTime == null) {
            return true;
        }
        return !OffsetDateTime.parse(availableAt.trim()).isAfter(decisionTime);
    }

    private static List<String> resolveFieldIds(WideQuoteRow row, List<String> fieldIds) {
        if (fieldIds != null && !fieldIds.isEmpty()) {
            return List.copyOf(fieldIds);
        }
        Set<String> ids = new LinkedHashSet<>();
        if (row.getValues() != null) {
            ids.addAll(row.getValues().keySet());
        }
        if (row.rawValue("close") != null || row.rawValue(MarketInstrumentFieldCatalog.ADJ_FACTOR) != null) {
            ids.add(MarketInstrumentFieldCatalog.ADJ_CLOSE_CUMULATIVE);
        }
        return List.copyOf(ids);
    }

    private static ConvertedFieldRecord convertField(WideQuoteRow row, String fieldId) {
        if (MarketInstrumentFieldCatalog.ADJ_CLOSE_CUMULATIVE.equals(fieldId)) {
            return convertCumulativeClose(row);
        }
        String raw = row.rawValue(fieldId);
        boolean missing = raw == null || raw.isBlank();
        return base(row, fieldId)
                .value(missing ? null : raw)
                .isNull(missing)
                .build();
    }

    private static ConvertedFieldRecord convertCumulativeClose(WideQuoteRow row) {
        String close = row.rawValue("close");
        String factor = row.rawValue(MarketInstrumentFieldCatalog.ADJ_FACTOR);
        if (close == null || close.isBlank() || factor == null || factor.isBlank()) {
            return base(row, MarketInstrumentFieldCatalog.ADJ_CLOSE_CUMULATIVE)
                    .value(null)
                    .isNull(true)
                    .build();
        }
        BigDecimal product = new BigDecimal(close.trim()).multiply(new BigDecimal(factor.trim()));
        return base(row, MarketInstrumentFieldCatalog.ADJ_CLOSE_CUMULATIVE)
                .value(product.stripTrailingZeros().toPlainString())
                .isNull(false)
                .build();
    }

    private static ConvertedFieldRecord.ConvertedFieldRecordBuilder base(WideQuoteRow row, String fieldId) {
        return ConvertedFieldRecord.builder()
                .objectId(row.getObjectId())
                .fieldId(fieldId)
                .businessDate(row.getBusinessDate())
                .availableAt(blankToNull(row.getAvailableAt()))
                .source(row.getSource());
    }

    private static String blankToNull(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return value;
    }
}
