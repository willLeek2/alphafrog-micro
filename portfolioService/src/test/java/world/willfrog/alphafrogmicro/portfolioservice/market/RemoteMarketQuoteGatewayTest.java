package world.willfrog.alphafrogmicro.portfolioservice.market;

import org.apache.dubbo.rpc.RpcException;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import world.willfrog.alphafrogmicro.asset.idl.offexchange.FundInfoResponse;
import world.willfrog.alphafrogmicro.asset.idl.offexchange.FundSearchRequest;
import world.willfrog.alphafrogmicro.asset.idl.offexchange.FundSearchResponse;
import world.willfrog.alphafrogmicro.asset.idl.offexchange.OffExchangeAssetService;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.AssetDailyItem;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.AssetInfoItem;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.CalendarTradingDayStatusRequest;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.CalendarTradingDayStatusResponse;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.CalendarTradingDaysCountResponse;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.GetAssetDailyRequest;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.GetAssetDailyResponse;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.GetAssetInfoResponse;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.OnExchangeAssetCoreService;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.IndexSearchItem;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.IndexSearchRequest;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.IndexSearchResponse;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.OnExchangeIndexCalendarService;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.SearchAssetsRequest;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.SearchAssetsResponse;
import world.willfrog.alphafrogmicro.portfolioservice.exception.BizException;

import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
class RemoteMarketQuoteGatewayTest {

    @Mock
    private OnExchangeAssetCoreService core;
    @Mock
    private OnExchangeIndexCalendarService calendars;
    @Mock
    private OffExchangeAssetService funds;

    private RemoteMarketQuoteGateway gateway;

    @BeforeEach
    void setUp() {
        Clock clock = Clock.fixed(Instant.parse("2024-06-15T15:00:00Z"), ZoneOffset.UTC);
        gateway = new RemoteMarketQuoteGateway(core, calendars, funds, clock);
    }

    @Test
    void usStockResolvesByTickerThenMatchesTsCode() {
        when(core.searchAssets(any())).thenAnswer(invocation -> {
            SearchAssetsRequest request = invocation.getArgument(0);
            if ("%".equals(request.getQuery())) {
                return SearchAssetsResponse.newBuilder()
                        .addItems(AssetInfoItem.newBuilder().setTsCode("ZZZZ.US").setSymbol("ZZZZ").setName("Zebra").build())
                        .build();
            }
            if ("AAPL".equals(request.getQuery())) {
                return SearchAssetsResponse.newBuilder()
                        .addItems(AssetInfoItem.newBuilder()
                                .setTsCode("AAPL.US")
                                .setSymbol("AAPL")
                                .setName("Apple")
                                .setCurrType("USD")
                                .setExchange("NASDAQ")
                                .build())
                        .build();
            }
            return SearchAssetsResponse.getDefaultInstance();
        });
        when(calendars.isTradingDay(any())).thenReturn(CalendarTradingDayStatusResponse.newBuilder()
                .setExchange("NASDAQ")
                .setCalendarRecordFound(true)
                .setTradingDay(true)
                .build());
        when(core.getAssetDaily(any())).thenReturn(GetAssetDailyResponse.newBuilder()
                .addItems(AssetDailyItem.newBuilder()
                        .setTsCode("AAPL.US")
                        .setTradeDate(marketMillis("us_stock", "2024-01-02"))
                        .setOpen(10)
                        .setHigh(12)
                        .setLow(9)
                        .setClose(11)
                        .setVol(100)
                        .build())
                .build());

        MarketQuotePort.TradableAsset asset = gateway.requireTradable(
                "AAPL.US", "us_stock", LocalDate.of(2024, 1, 2), new BigDecimal("11"));

        assertEquals("AAPL.US", asset.symbol());
        assertEquals("us_stock", asset.symbolType());
        ArgumentCaptor<CalendarTradingDayStatusRequest> calendar = ArgumentCaptor.forClass(CalendarTradingDayStatusRequest.class);
        verify(calendars).isTradingDay(calendar.capture());
        assertEquals(marketMillis("us_stock", "2024-01-02"), calendar.getValue().getDate());
        assertTrue(calendar.getValue().getDate() > 1_000_000_000_000L);
    }

    @Test
    void emptyUsTableUsesTheNotReadyMessage() {
        when(funds.getFundInfo(any())).thenReturn(FundInfoResponse.getDefaultInstance());
        when(funds.searchFunds(any())).thenReturn(FundSearchResponse.getDefaultInstance());

        BizException error = assertThrows(BizException.class, () -> gateway.requireTradable(
                "VFIAX.US", "us_fund", LocalDate.of(2024, 1, 2), new BigDecimal("1")));

        assertEquals(RemoteMarketQuoteGateway.US_NOT_READY, error.getMessage());
        ArgumentCaptor<FundSearchRequest> captor = ArgumentCaptor.forClass(FundSearchRequest.class);
        verify(funds).searchFunds(captor.capture());
        assertEquals("%", captor.getValue().getQuery());
        assertEquals("us", captor.getValue().getMarketScope());
    }

    @Test
    void missingUsCalendarUsesTheNotReadyMessage() {
        when(core.searchAssets(any())).thenReturn(SearchAssetsResponse.newBuilder()
                .addItems(AssetInfoItem.newBuilder()
                        .setTsCode("AAPL.US")
                        .setSymbol("AAPL")
                        .setName("Apple")
                        .setCurrType("USD")
                        .build())
                .build());
        when(calendars.isTradingDay(any())).thenReturn(CalendarTradingDayStatusResponse.newBuilder()
                .setCalendarRecordFound(false)
                .setTradingDay(false)
                .build());

        BizException error = assertThrows(BizException.class, () -> gateway.requireTradable(
                "AAPL.US", "us_stock", LocalDate.of(2024, 1, 2), new BigDecimal("11")));

        assertEquals(RemoteMarketQuoteGateway.US_NOT_READY, error.getMessage());
    }

    @Test
    void valuationLooksBackTo1990() {
        when(core.searchAssets(any())).thenAnswer(invocation -> {
            SearchAssetsRequest request = invocation.getArgument(0);
            SearchAssetsResponse.Builder response = SearchAssetsResponse.newBuilder();
            if ("%".equals(request.getQuery()) || "AAPL".equals(request.getQuery())) {
                response.addItems(AssetInfoItem.newBuilder()
                        .setTsCode("AAPL.US")
                        .setSymbol("AAPL")
                        .setName("Apple")
                        .setCurrType("USD")
                        .build());
            }
            return response.build();
        });
        long oldBar = marketMillis("us_stock", "2014-05-31");
        when(core.getAssetDaily(any())).thenAnswer(invocation -> {
            GetAssetDailyRequest request = invocation.getArgument(0);
            if (oldBar < request.getStartDate() || oldBar > request.getEndDate()) {
                return GetAssetDailyResponse.getDefaultInstance();
            }
            return GetAssetDailyResponse.newBuilder()
                    .addItems(AssetDailyItem.newBuilder()
                            .setTsCode("AAPL.US")
                            .setTradeDate(oldBar)
                            .setOpen(20)
                            .setHigh(21)
                            .setLow(19)
                            .setClose(20)
                            .setVol(100)
                            .build())
                    .build();
        });

        MarketQuotePort.PriceMark mark = gateway.mark(
                "AAPL.US", "us_stock", LocalDate.of(2024, 6, 1), new BigDecimal("1"));

        assertEquals("CARRY_FORWARD", mark.priceStatus());
        ArgumentCaptor<GetAssetDailyRequest> captor = ArgumentCaptor.forClass(GetAssetDailyRequest.class);
        verify(core, times(2)).getAssetDaily(captor.capture());
        assertEquals(marketMillis("us_stock", "2024-05-02"), captor.getAllValues().get(0).getStartDate());
        long historyStart = marketMillis("us_stock", "1990-01-01");
        assertEquals(historyStart, captor.getAllValues().get(1).getStartDate());
        assertTrue(historyStart > 0);
        assertTrue(String.valueOf(historyStart).length() >= 12);
    }

    @Test
    void listingUsesTheCalendarDayWhenTheTimestampIsNotMidnight() {
        long afternoon = LocalDate.of(2024, 1, 2).atTime(15, 0)
                .atZone(ZoneId.of("Asia/Shanghai")).toInstant().toEpochMilli();
        when(core.getAssetInfo(any())).thenReturn(GetAssetInfoResponse.newBuilder()
                .setItem(AssetInfoItem.newBuilder()
                        .setTsCode("600000.SH")
                        .setName("浦发银行")
                        .setListDate(afternoon)
                        .build())
                .build());
        when(calendars.isTradingDay(any())).thenReturn(CalendarTradingDayStatusResponse.newBuilder()
                .setCalendarRecordFound(true)
                .setTradingDay(true)
                .build());
        when(core.getAssetDaily(any())).thenReturn(GetAssetDailyResponse.newBuilder()
                .addItems(AssetDailyItem.newBuilder()
                        .setTsCode("600000.SH")
                        .setTradeDate(marketMillis("stock", "2024-01-02"))
                        .setOpen(10)
                        .setHigh(12)
                        .setLow(9)
                        .setClose(11)
                        .setVol(100)
                        .build())
                .build());

        MarketQuotePort.TradableAsset listed = gateway.requireTradable(
                "600000.SH", "stock", LocalDate.of(2024, 1, 2), new BigDecimal("11"));
        assertEquals("600000.SH", listed.symbol());

        BizException early = assertThrows(BizException.class, () -> gateway.requireTradable(
                "600000.SH", "stock", LocalDate.of(2024, 1, 1), new BigDecimal("11")));
        assertEquals("该标的在所选日期尚未上市/已退市", early.getMessage());
    }

    @Test
    void valuationUsesCostWhenTheSymbolIsMissingOrTheQuoteCallFails() {
        when(core.getAssetInfo(any())).thenReturn(GetAssetInfoResponse.getDefaultInstance());

        MarketQuotePort.PriceMark missing = gateway.mark(
                "600000.SH", "stock", LocalDate.of(2024, 6, 1), new BigDecimal("10"));

        assertEquals("COST_FALLBACK", missing.priceStatus());
        assertEquals(new BigDecimal("10"), missing.price());

        when(core.getAssetInfo(any())).thenReturn(GetAssetInfoResponse.newBuilder()
                .setItem(AssetInfoItem.newBuilder().setTsCode("600000.SH").setName("浦发银行").build())
                .build());
        when(core.getAssetDaily(any())).thenThrow(new RpcException("timeout"));

        MarketQuotePort.PriceMark failed = gateway.mark(
                "600000.SH", "stock", LocalDate.of(2024, 6, 1), new BigDecimal("10"));

        assertEquals("COST_FALLBACK", failed.priceStatus());

        when(core.getAssetInfo(any())).thenThrow(new IllegalStateException("boom"));
        assertThrows(IllegalStateException.class, () -> gateway.mark(
                "600000.SH", "stock", LocalDate.of(2024, 6, 1), new BigDecimal("10")));
    }

    @Test
    void tradingDayStatusMapsRpcExceptionToQueryFailed() {
        when(calendars.isTradingDay(any())).thenThrow(new RpcException("calendar down"));

        assertEquals(MarketQuotePort.TradingDayStatus.QUERY_FAILED,
                gateway.tradingDayStatus("stock", LocalDate.of(2024, 1, 1)));
    }

    @Test
    void tradingDayStatusMapsMissingRecordAndEmptyNearest() {
        when(calendars.isTradingDay(any())).thenReturn(CalendarTradingDayStatusResponse.newBuilder()
                .setExchange("SSE")
                .setCalendarRecordFound(false)
                .setTradingDay(false)
                .build());
        assertEquals(MarketQuotePort.TradingDayStatus.RECORD_MISSING,
                gateway.tradingDayStatus("stock", LocalDate.of(2009, 1, 1)));

        when(calendars.isTradingDay(any())).thenReturn(CalendarTradingDayStatusResponse.newBuilder()
                .setExchange("SSE")
                .setCalendarRecordFound(true)
                .setTradingDay(false)
                .build());
        when(calendars.getTradingDaysCountByDateRange(any())).thenReturn(
                CalendarTradingDaysCountResponse.newBuilder().setLastTradingDate(0).build());
        assertEquals(MarketQuotePort.TradingDayStatus.NEAREST_MISSING,
                gateway.tradingDayStatus("stock", LocalDate.of(2024, 1, 1)));
    }

    @Test
    void indexSearchDefaultsToQuotedIndicesAndMarksUnquotedUnavailable() {
        when(calendars.searchIndices(any())).thenReturn(IndexSearchResponse.newBuilder()
                .addItems(IndexSearchItem.newBuilder()
                        .setTsCode("000300.SH")
                        .setName("沪深300")
                        .setMarket("SSE")
                        .setHasDaily(1)
                        .build())
                .addItems(IndexSearchItem.newBuilder()
                        .setTsCode("000806.CSI")
                        .setName("消费服务")
                        .setMarket("CSI")
                        .setHasDaily(0)
                        .build())
                .build());

        List<MarketQuotePort.AssetHit> hits = gateway.search("消费", List.of("index"), "cn", 20);

        ArgumentCaptor<IndexSearchRequest> captor = ArgumentCaptor.forClass(IndexSearchRequest.class);
        verify(calendars).searchIndices(captor.capture());
        assertFalse(captor.getValue().getIncludeNoQuoteIndices());
        assertEquals(2, hits.size());
        assertEquals("000300.SH", hits.get(0).tsCode());
        assertTrue(hits.get(0).available());
        assertEquals("000806.CSI", hits.get(1).tsCode());
        assertFalse(hits.get(1).available());
    }

    @Test
    void indexSearchPassesIncludeNoQuoteIndicesToCalendarService() {
        when(calendars.searchIndices(any())).thenReturn(IndexSearchResponse.getDefaultInstance());

        gateway.search("消费", List.of("index"), "cn", 20, true);

        ArgumentCaptor<IndexSearchRequest> captor = ArgumentCaptor.forClass(IndexSearchRequest.class);
        verify(calendars).searchIndices(captor.capture());
        assertTrue(captor.getValue().getIncludeNoQuoteIndices());
    }

    private static long marketMillis(String symbolType, String date) {
        ZoneId zone = "us_stock".equals(symbolType) || "us_fund".equals(symbolType)
                ? ZoneId.of("America/New_York")
                : ZoneId.of("Asia/Shanghai");
        return LocalDate.parse(date).atStartOfDay(zone).toInstant().toEpochMilli();
    }
}
