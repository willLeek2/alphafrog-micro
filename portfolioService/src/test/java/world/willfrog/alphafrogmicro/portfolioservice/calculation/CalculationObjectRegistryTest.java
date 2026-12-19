package world.willfrog.alphafrogmicro.portfolioservice.calculation;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import world.willfrog.alphafrogmicro.common.dto.ResponseCode;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class CalculationObjectRegistryTest {
    /**
     * 测试库补数窗口示例，仅作注释与构造请求，不是生产过滤条件。
     * 600900.SH 600036.SH 000001.SZ 510300.SH，2026-01-05 到 2026-09-28。
     */
    private static final String EXAMPLE_OBJECT_ID = "600900.SH";

    private CalculationObjectRegistry registry;

    @BeforeEach
    void setUp() {
        registry = new CalculationObjectRegistry(List.of(new CatalogMarketInstrumentProvider()));
    }

    @Test
    void resolveUnknownObjectTypeRejected() {
        InvalidCalculationRequestException ex = assertThrows(
                InvalidCalculationRequestException.class,
                () -> registry.resolve("NOT_A_TYPE"));
        assertEquals(ResponseCode.PARAM_ERROR, ex.getResponseCode());
        assertTrue(ex.getMessage().contains("objectType 不支持"));
    }

    @Test
    void reservedPortfolioResultIsUnsupported() {
        UnsupportedCalculationObjectException ex = assertThrows(
                UnsupportedCalculationObjectException.class,
                () -> registry.describeFields(DescribeFieldsRequest.builder()
                        .objectType(CalculationObjectType.PORTFOLIO_RESULT.name())
                        .build()));
        assertEquals(CalculationObjectType.PORTFOLIO_RESULT, ex.getObjectType());
        assertEquals(ResponseCode.BUSINESS_ERROR, ex.getResponseCode());
        assertTrue(ex.getMessage().contains("未支持"));
    }

    @Test
    void reservedExternalIsUnsupportedOnFetch() {
        UnsupportedCalculationObjectException ex = assertThrows(
                UnsupportedCalculationObjectException.class,
                () -> registry.fetchSeries(validFetch().objectType(CalculationObjectType.EXTERNAL.name()).build()));
        assertEquals(CalculationObjectType.EXTERNAL, ex.getObjectType());
        assertEquals(ResponseCode.BUSINESS_ERROR, ex.getResponseCode());
        assertTrue(ex.getMessage().contains("EXTERNAL"));
        assertTrue(ex.getMessage().contains("未支持"));
    }

    @Test
    void missingTimezoneOnDecisionTimeRejected() {
        InvalidCalculationRequestException ex = assertThrows(
                InvalidCalculationRequestException.class,
                () -> registry.fetchSeries(validFetch().decisionTime("2026-09-28T15:00:00").build()));
        assertEquals(ResponseCode.PARAM_ERROR, ex.getResponseCode());
        assertTrue(ex.getMessage().contains("时区"));
        assertTrue(ex.getMessage().contains(EXAMPLE_OBJECT_ID));
    }

    @Test
    void invertedDatesRejected() {
        InvalidCalculationRequestException ex = assertThrows(
                InvalidCalculationRequestException.class,
                () -> registry.fetchSeries(validFetch()
                        .fromDate("2026-09-28")
                        .toDate("2026-01-05")
                        .build()));
        assertEquals(ResponseCode.PARAM_ERROR, ex.getResponseCode());
        assertTrue(ex.getMessage().contains("toDate 不得早于 fromDate"));
        assertTrue(ex.getMessage().contains(EXAMPLE_OBJECT_ID));
    }

    @Test
    void emptySeriesWhenProviderHasNoData() {
        FetchSeriesResponse response = registry.fetchSeries(validFetch().build());
        assertEquals(2, response.getSeries().size());
        assertTrue(response.getSeries().get(0).getItems().isEmpty());
        assertTrue(response.getSeries().get(1).getItems().isEmpty());
        assertEquals("无数据", response.getNoDataReason());
        assertEquals("", response.getDataSnapshotId());
        assertEquals("数据快照服务尚未接入", response.getDataSnapshotReason());
        assertEquals("Asia/Shanghai", response.getTimezone());
        assertEquals(AdjustmentBasis.RAW, response.getSeries().get(0).getAdjustmentBasis());
        assertEquals(AdjustmentBasis.CUMULATIVE_ADJUSTED, response.getSeries().get(1).getAdjustmentBasis());
        assertFalse(response.getSeries().get(0).getHasAvailableTime());
    }

    @Test
    void missingTimezoneDefaultsToPortfolioAsiaShanghaiEvenForUsStock() {
        FetchSeriesResponse response = registry.fetchSeries(validFetch()
                .objectId("AAPL")
                .symbolType(SymbolTypes.US_STOCK)
                .build());
        assertEquals("Asia/Shanghai", response.getTimezone());
    }

    @Test
    void explicitIanaTimezoneIsEchoedOnResponse() {
        FetchSeriesResponse response = registry.fetchSeries(validFetch()
                .timezone("America/New_York")
                .build());
        assertEquals("America/New_York", response.getTimezone());
    }

    @Test
    void invalidTimezoneRejected() {
        InvalidCalculationRequestException ex = assertThrows(
                InvalidCalculationRequestException.class,
                () -> registry.fetchSeries(validFetch().timezone("Not/AZone").build()));
        assertEquals(ResponseCode.PARAM_ERROR, ex.getResponseCode());
        assertTrue(ex.getMessage().contains("时区无法识别"));
        assertTrue(ex.getMessage().contains(EXAMPLE_OBJECT_ID));
    }

    @Test
    void offsetTimezoneRejected() {
        InvalidCalculationRequestException ex = assertThrows(
                InvalidCalculationRequestException.class,
                () -> registry.fetchSeries(validFetch().timezone("+08:00").build()));
        assertEquals(ResponseCode.PARAM_ERROR, ex.getResponseCode());
        assertTrue(ex.getMessage().contains("时区无法识别"));
        assertTrue(ex.getMessage().contains(EXAMPLE_OBJECT_ID));
    }

    @Test
    void gmtOffsetTimezoneRejected() {
        InvalidCalculationRequestException ex = assertThrows(
                InvalidCalculationRequestException.class,
                () -> registry.fetchSeries(validFetch().timezone("GMT+8").build()));
        assertEquals(ResponseCode.PARAM_ERROR, ex.getResponseCode());
        assertTrue(ex.getMessage().contains("时区无法识别"));
        assertTrue(ex.getMessage().contains(EXAMPLE_OBJECT_ID));
    }

    @Test
    void unregisteredFieldRejected() {
        InvalidCalculationRequestException ex = assertThrows(
                InvalidCalculationRequestException.class,
                () -> registry.fetchSeries(validFetch().fields(List.of("close", "not_a_field")).build()));
        assertEquals(ResponseCode.PARAM_ERROR, ex.getResponseCode());
        assertTrue(ex.getMessage().contains("字段 not_a_field 不在字段清单中"));
        assertTrue(ex.getMessage().contains(EXAMPLE_OBJECT_ID));
    }

    private static FetchSeriesRequest.FetchSeriesRequestBuilder validFetch() {
        return FetchSeriesRequest.builder()
                .objectType(CalculationObjectType.MARKET_INSTRUMENT.name())
                .objectId(EXAMPLE_OBJECT_ID)
                .symbolType(SymbolTypes.STOCK)
                .fields(List.of("close", "adj_close_cumulative"))
                .fromDate("2026-01-05")
                .toDate("2026-09-28")
                .decisionTime("2026-09-28T15:00:00+08:00");
    }
}
