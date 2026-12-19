package world.willfrog.alphafrogmicro.portfolioservice.calculation;

import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MarketInstrumentFieldCatalogTest {

    @Test
    void fieldListIsStableAndOrdered() {
        List<String> fieldIds = MarketInstrumentFieldCatalog.fields().stream()
                .map(FieldDescriptor::getFieldId)
                .toList();
        assertEquals(List.of(
                "open", "high", "low", "close", "pre_close", "change", "pct_chg",
                "vol", "amount", "adj_factor", "adj_close_cumulative",
                "unit_nav", "accum_nav", "adj_nav", "ann_date", "ex_date"
        ), fieldIds);
        assertEquals("3", MarketInstrumentFieldCatalog.PROVIDER_VERSION);
    }

    @Test
    void describeFieldsReturnsTheSameCatalogTwice() {
        CatalogMarketInstrumentProvider provider = new CatalogMarketInstrumentProvider();
        DescribeFieldsRequest request = DescribeFieldsRequest.builder()
                .objectType(CalculationObjectType.MARKET_INSTRUMENT.name())
                .symbolType(SymbolTypes.STOCK)
                .build();
        DescribeFieldsResponse first = provider.describeFields(request);
        DescribeFieldsResponse second = provider.describeFields(request);
        assertEquals(first.getFields(), second.getFields());
        assertEquals(MarketInstrumentFieldCatalog.fieldsFor(SymbolTypes.STOCK), first.getFields());
        assertEquals(MarketInstrumentFieldCatalog.PROVIDER_VERSION, first.getProviderVersion());
        assertFalse(first.getFields().stream()
                .filter(field -> "close".equals(field.getFieldId()))
                .findFirst()
                .orElseThrow()
                .getHasAvailableTime());

        DescribeFieldsResponse etf = provider.describeFields(DescribeFieldsRequest.builder()
                .objectType(CalculationObjectType.MARKET_INSTRUMENT.name())
                .symbolType(SymbolTypes.ETF)
                .build());
        assertTrue(etf.getFields().stream()
                .filter(field -> "close".equals(field.getFieldId()))
                .findFirst()
                .orElseThrow()
                .getHasAvailableTime());
        assertFalse(etf.getFields().stream()
                .filter(field -> "unit_nav".equals(field.getFieldId()))
                .findFirst()
                .orElseThrow()
                .getHasAvailableTime());
    }

    @Test
    void fundNavHasAvailableTime() {
        DescribeFieldsResponse fund = describe(SymbolTypes.FUND);
        assertTrue(field(fund, "unit_nav").getHasAvailableTime());
        assertTrue(field(fund, "adj_nav").getHasAvailableTime());
    }

    @Test
    void usStockCloseHasNoAvailableTime() {
        DescribeFieldsResponse usStock = describe(SymbolTypes.US_STOCK);
        assertFalse(field(usStock, "close").getHasAvailableTime());
    }

    @Test
    void etfAdjFactorHasAvailableTime() {
        DescribeFieldsResponse etf = describe(SymbolTypes.ETF);
        assertTrue(field(etf, "adj_factor").getHasAvailableTime());
    }

    @Test
    void cumulativeAdjustedIsPresentAndAsOfAdjustedIsAbsent() {
        FieldDescriptor constructed = MarketInstrumentFieldCatalog.require("adj_close_cumulative");
        assertEquals(AdjustmentBasis.CUMULATIVE_ADJUSTED, constructed.getAdjustmentBasis());
        assertEquals("累计复权构造收盘价", constructed.getDisplayName());
        assertEquals(AdjustmentBasis.SOURCE_CUMULATIVE, MarketInstrumentFieldCatalog.require("adj_nav").getAdjustmentBasis());
        assertTrue(Arrays.stream(AdjustmentBasis.values())
                .anyMatch(value -> value == AdjustmentBasis.SOURCE_CUMULATIVE));
        assertEquals(ValueType.DECIMAL, constructed.getValueType());
        assertEquals("CNY", constructed.getUnit());

        FieldDescriptor factor = MarketInstrumentFieldCatalog.require("adj_factor");
        assertEquals(AdjustmentBasis.NONE, factor.getAdjustmentBasis());
        assertEquals("NONE", factor.getUnit());

        boolean anyAsOf = MarketInstrumentFieldCatalog.fields().stream()
                .anyMatch(field -> "AS_OF_ADJUSTED".equals(field.getAdjustmentBasis().name()));
        assertFalse(anyAsOf);
        boolean enumHasAsOf = Arrays.stream(AdjustmentBasis.values())
                .anyMatch(value -> "AS_OF_ADJUSTED".equals(value.name()));
        assertFalse(enumHasAsOf);
        assertTrue(Arrays.stream(AdjustmentBasis.values())
                .anyMatch(value -> value == AdjustmentBasis.CUMULATIVE_ADJUSTED));
    }

    private static DescribeFieldsResponse describe(String symbolType) {
        return new CatalogMarketInstrumentProvider().describeFields(DescribeFieldsRequest.builder()
                .objectType(CalculationObjectType.MARKET_INSTRUMENT.name())
                .symbolType(symbolType)
                .build());
    }

    private static FieldDescriptor field(DescribeFieldsResponse response, String fieldId) {
        return response.getFields().stream()
                .filter(item -> fieldId.equals(item.getFieldId()))
                .findFirst()
                .orElseThrow();
    }
}
