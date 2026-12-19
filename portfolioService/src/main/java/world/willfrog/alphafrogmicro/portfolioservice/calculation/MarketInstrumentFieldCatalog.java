package world.willfrog.alphafrogmicro.portfolioservice.calculation;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 行情标的字段清单。与 {@code describeFields} 共用这一份数据；字段口径变化时提升 {@link #PROVIDER_VERSION}。
 * {@code adj_factor} 是无量纲因子，复权方式为 {@link AdjustmentBasis#NONE}；
 * 构造价字段 {@code adj_close_cumulative} 的复权方式为 {@link AdjustmentBasis#CUMULATIVE_ADJUSTED}。
 */
public final class MarketInstrumentFieldCatalog {
    public static final String PROVIDER_VERSION = "3";
    public static final String ADJ_FACTOR = "adj_factor";
    public static final String ADJ_CLOSE_CUMULATIVE = "adj_close_cumulative";

    private static final List<FieldDescriptor> FIELDS;
    private static final Map<String, FieldDescriptor> BY_ID;

    static {
        List<FieldDescriptor> defined = List.of(
                field("open", "开盘价", ValueType.DECIMAL, "CNY", AdjustmentBasis.RAW, false),
                field("high", "最高价", ValueType.DECIMAL, "CNY", AdjustmentBasis.RAW, false),
                field("low", "最低价", ValueType.DECIMAL, "CNY", AdjustmentBasis.RAW, false),
                field("close", "收盘价", ValueType.DECIMAL, "CNY", AdjustmentBasis.RAW, false),
                field("pre_close", "前收盘价", ValueType.DECIMAL, "CNY", AdjustmentBasis.RAW, false),
                field("change", "涨跌额", ValueType.DECIMAL, "CNY", AdjustmentBasis.RAW, false),
                field("pct_chg", "涨跌幅", ValueType.DECIMAL, "RATIO", AdjustmentBasis.RAW, false),
                field("vol", "成交量", ValueType.DECIMAL, "SHARES", AdjustmentBasis.NONE, false),
                field("amount", "成交额", ValueType.DECIMAL, "CNY", AdjustmentBasis.NONE, false),
                field(ADJ_FACTOR, "复权因子", ValueType.DECIMAL, "NONE", AdjustmentBasis.NONE, false),
                field(ADJ_CLOSE_CUMULATIVE, "累计复权构造收盘价", ValueType.DECIMAL, "CNY",
                        AdjustmentBasis.CUMULATIVE_ADJUSTED, false),
                field("unit_nav", "单位净值", ValueType.DECIMAL, "CNY", AdjustmentBasis.RAW, true),
                field("accum_nav", "累计净值", ValueType.DECIMAL, "CNY", AdjustmentBasis.RAW, true),
                field("adj_nav", "复权净值", ValueType.DECIMAL, "CNY", AdjustmentBasis.SOURCE_CUMULATIVE, true),
                field("ann_date", "公告日", ValueType.DATE, null, AdjustmentBasis.NONE, false),
                field("ex_date", "除权除息日", ValueType.DATE, null, AdjustmentBasis.NONE, false)
        );
        Map<String, FieldDescriptor> index = new LinkedHashMap<>();
        for (FieldDescriptor descriptor : defined) {
            index.put(descriptor.getFieldId(), descriptor);
        }
        FIELDS = List.copyOf(defined);
        BY_ID = Collections.unmodifiableMap(index);
    }

    private MarketInstrumentFieldCatalog() {
    }

    public static List<FieldDescriptor> fields() {
        return FIELDS;
    }

    /**
     * 按标的类型返回字段清单。{@code hasAvailableTime} 是字段级属性：股票、指数、美股股票为 false；
     * ETF 行情与因子为 true；场外基金与美股净值为 true。不能按某一行是否新插入来变。
     */
    public static List<FieldDescriptor> fieldsFor(String symbolType) {
        boolean quoteHasAvailableTime = SymbolTypes.ETF.equals(symbolType);
        boolean navHasAvailableTime = SymbolTypes.FUND.equals(symbolType)
                || SymbolTypes.US_FUND.equals(symbolType);
        return FIELDS.stream()
                .map(field -> field.toBuilder()
                        .hasAvailableTime(availableTimeFlag(field.getFieldId(), quoteHasAvailableTime, navHasAvailableTime))
                        .build())
                .toList();
    }

    public static FieldDescriptor require(String fieldId) {
        FieldDescriptor descriptor = BY_ID.get(fieldId);
        if (descriptor == null) {
            throw new InvalidCalculationRequestException("字段 " + fieldId + " 不在字段清单中");
        }
        return descriptor;
    }

    public static boolean contains(String fieldId) {
        return BY_ID.containsKey(fieldId);
    }

    private static boolean availableTimeFlag(String fieldId, boolean quoteHasAvailableTime,
                                            boolean navHasAvailableTime) {
        return switch (fieldId) {
            case "open", "high", "low", "close", "pre_close", "change", "pct_chg",
                    "vol", "amount", ADJ_FACTOR, ADJ_CLOSE_CUMULATIVE -> quoteHasAvailableTime;
            case "unit_nav", "accum_nav", "adj_nav" -> navHasAvailableTime;
            default -> false;
        };
    }

    private static FieldDescriptor field(String fieldId, String displayName, ValueType valueType,
                                        String unit, AdjustmentBasis adjustmentBasis, boolean hasAvailableTime) {
        return FieldDescriptor.builder()
                .fieldId(fieldId)
                .displayName(displayName)
                .valueType(valueType)
                .unit(unit)
                .adjustmentBasis(adjustmentBasis)
                .hasAvailableTime(hasAvailableTime)
                .build();
    }
}
