package world.willfrog.agent.tools.market;

import static world.willfrog.agent.tools.support.ToolPromptTestFixture.configure;
import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.test.util.ReflectionTestUtils;
import world.willfrog.agent.platform.config.AgentLlmProperties;
import world.willfrog.agent.platform.service.AgentLlmLocalConfigLoader;
import world.willfrog.agent.tools.dataset.DatasetRegistry;
import world.willfrog.agent.tools.dataset.DatasetWriter;
import world.willfrog.alphafrogmicro.asset.idl.offexchange.FundNavItem;
import world.willfrog.alphafrogmicro.asset.idl.offexchange.FundNavsRequest;
import world.willfrog.alphafrogmicro.asset.idl.offexchange.FundNavsResponse;
import world.willfrog.alphafrogmicro.asset.idl.offexchange.FundSearchItem;
import world.willfrog.alphafrogmicro.asset.idl.offexchange.FundSearchResponse;
import world.willfrog.alphafrogmicro.asset.idl.offexchange.OffExchangeAssetService;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.AssetDailyItem;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.AssetInfoItem;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.GetAssetDailyRequest;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.GetAssetDailyResponse;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.GetCryptoDailyRequest;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.GetCryptoDailyResponse;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.GetFxDailyRequest;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.GetFxDailyResponse;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.OnExchangeAssetCoreService;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.SearchAssetsRequest;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.SearchAssetsResponse;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticFundService;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticIndexService;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticListedAssetService;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticStockService;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticTradingDaysCountRequest;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticTradingDaysCountResponse;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class MarketDataToolsUsMarketTest {

    private final ObjectMapper objectMapper = new ObjectMapper();
    private OnExchangeAssetCoreService coreService;
    private OffExchangeAssetService offExchangeAssetService;
    private DomesticStockService stockService;
    private DomesticIndexService indexService;
    private MarketDataTools tools;

    @BeforeEach
    void setUp() {
        coreService = mock(OnExchangeAssetCoreService.class);
        offExchangeAssetService = mock(OffExchangeAssetService.class);
        stockService = mock(DomesticStockService.class);
        indexService = mock(DomesticIndexService.class);
        DatasetWriter datasetWriter = mock(DatasetWriter.class);
        DatasetRegistry datasetRegistry = mock(DatasetRegistry.class);
        AgentLlmLocalConfigLoader localConfigLoader = mock(AgentLlmLocalConfigLoader.class);
        when(localConfigLoader.current()).thenReturn(Optional.empty());
        when(datasetWriter.isEnabled()).thenReturn(false);
        when(datasetRegistry.isEnabled()).thenReturn(false);
        tools = configure(new MarketDataTools(datasetWriter, datasetRegistry, null, localConfigLoader,
                new AgentLlmProperties(), objectMapper));
        ReflectionTestUtils.setField(tools, "onExchangeAssetCoreService", coreService);
        ReflectionTestUtils.setField(tools, "offExchangeAssetService", offExchangeAssetService);
        ReflectionTestUtils.setField(tools, "domesticStockService", stockService);
        ReflectionTestUtils.setField(tools, "domesticFundService", mock(DomesticFundService.class));
        ReflectionTestUtils.setField(tools, "domesticIndexService", indexService);
        ReflectionTestUtils.setField(tools, "domesticListedAssetService", mock(DomesticListedAssetService.class));
    }

    @Test
    void searchAssetInfo_fxKeywordSearchReturnsUnsupportedNotNoData() throws Exception {
        Map<String, Object> response = parse(tools.searchAssetInfo("USD", "fx", "us", null, null));
        assertEquals(Boolean.FALSE, response.get("ok"));
        Map<String, Object> error = errorOf(response);
        assertEquals("INVALID_ARGUMENT", error.get("code"));
        assertEquals("Keyword search is not supported for assetType=fx", error.get("message"));
        verify(coreService, never()).searchAssets(any());
    }

    @Test
    void searchAssetInfo_usStockUsesCoreService() throws Exception {
        when(coreService.searchAssets(any())).thenReturn(SearchAssetsResponse.newBuilder()
                .addItems(AssetInfoItem.newBuilder().setTsCode("AAPL.US").setName("Apple").setSymbol("AAPL").build())
                .build());
        Map<String, Object> response = parse(tools.searchAssetInfo("Apple", "us_stock", "us", null, null));
        assertEquals(Boolean.TRUE, response.get("ok"));
        Map<String, Object> row = listOfMaps(dataOf(response).get("items")).get(0);
        assertEquals("AAPL.US", row.get("ts_code"));
        assertEquals("us_stock", row.get("asset_type"));
        ArgumentCaptor<SearchAssetsRequest> captor = ArgumentCaptor.forClass(SearchAssetsRequest.class);
        verify(coreService).searchAssets(captor.capture());
        assertEquals("us", captor.getValue().getMarketScope());
        assertEquals(List.of("stock"), captor.getValue().getAssetTypesList());
        verify(stockService, never()).searchStock(any());
    }

    @Test
    void searchAssetInfo_usFundUsesOffExchangeSearchFunds() throws Exception {
        when(offExchangeAssetService.searchFunds(any())).thenReturn(FundSearchResponse.newBuilder()
                .addItems(FundSearchItem.newBuilder().setTsCode("VFIAX.US").setName("Vanguard 500").build())
                .build());
        Map<String, Object> response = parse(tools.searchAssetInfo("Vanguard", "us_fund", "us", null, null));
        assertEquals(Boolean.TRUE, response.get("ok"));
        assertEquals("us_fund", listOfMaps(dataOf(response).get("items")).get(0).get("asset_type"));
        verify(offExchangeAssetService).searchFunds(any());
    }

    @Test
    void getExchangeAssetDaily_usStockAlwaysIncludesDivCashSplitFactorAndNyDates() throws Exception {
        when(coreService.getAssetDaily(any())).thenReturn(GetAssetDailyResponse.newBuilder()
                .addItems(AssetDailyItem.newBuilder()
                        .setTsCode("BRK-A.US")
                        .setTradeDate(1L)
                        .setOpen(1).setHigh(2).setLow(0.5).setClose(1.5)
                        .setVol(10)
                        .setAdjClose(1.4)
                        .setDivCash(0.2)
                        .setSplitFactor(1.0)
                        .build())
                .build());
        Map<String, Object> response = parse(tools.getExchangeAssetDaily(
                "BRK-A.US", "us_stock", "20240102", "20240103", "", null, null));
        assertEquals(Boolean.TRUE, response.get("ok"));
        Map<String, Object> data = dataOf(response);
        Map<String, Object> preview = listOfMaps(data.get("preview_rows")).get(0);
        assertEquals(1.4, ((Number) preview.get("adj_close")).doubleValue());
        assertEquals(0.2, ((Number) preview.get("div_cash")).doubleValue());
        assertEquals(1.0, ((Number) preview.get("split_factor")).doubleValue());
        assertEquals("raw_ohlc", data.get("price_mode"));
        assertFalse(preview.containsKey("pre_close"));
        assertFalse(preview.containsKey("change"));
        assertFalse(preview.containsKey("pct_chg"));
        assertFalse(preview.containsKey("amount"));
        ArgumentCaptor<GetAssetDailyRequest> captor = ArgumentCaptor.forClass(GetAssetDailyRequest.class);
        verify(coreService).getAssetDaily(captor.capture());
        assertEquals("us_stock", captor.getValue().getAssetType());
        assertEquals("raw_ohlc", captor.getValue().getPriceMode());
        assertEquals(List.of("div_cash", "split_factor"), captor.getValue().getIncludeColumnsList());
        long expectedStart = LocalDate.of(2024, 1, 2).atStartOfDay(ZoneId.of("America/New_York")).toInstant().toEpochMilli();
        assertEquals(expectedStart, captor.getValue().getStartDate());
    }

    @Test
    void getExchangeAssetDaily_fxUsesUtcGetFxDaily() throws Exception {
        when(coreService.getFxDaily(any())).thenReturn(GetFxDailyResponse.newBuilder().build());
        tools.getExchangeAssetDaily("USDCNY.FX", "fx", "20240102", "20240103", "", null, null);
        ArgumentCaptor<GetFxDailyRequest> captor = ArgumentCaptor.forClass(GetFxDailyRequest.class);
        verify(coreService).getFxDaily(captor.capture());
        long expected = LocalDate.of(2024, 1, 2).atStartOfDay(ZoneId.of("UTC")).toInstant().toEpochMilli();
        assertEquals(expected, captor.getValue().getStartDate());
        verify(coreService, never()).getAssetDaily(any());
        verify(coreService, never()).getCryptoDaily(any());
    }

    @Test
    void getExchangeAssetDaily_cryptoUsesGetCryptoDaily() throws Exception {
        when(coreService.getCryptoDaily(any())).thenReturn(GetCryptoDailyResponse.newBuilder().build());
        tools.getExchangeAssetDaily("BTCUSD.CRYPTO", "crypto", "20240102", "20240103", "", null, null);
        verify(coreService).getCryptoDaily(any());
        verify(coreService, never()).getFxDaily(any());
    }

    @Test
    void getOffExchangeAssetDaily_usTsCodeUsesNyDatesAndAdjNav() throws Exception {
        when(offExchangeAssetService.getFundNavs(any())).thenReturn(FundNavsResponse.newBuilder()
                .addItems(FundNavItem.newBuilder().setTsCode("VFIAX.US").setNavDate(1L).setUnitNav(100).setAdjNav(110).build())
                .build());
        Map<String, Object> response = parse(tools.getOffExchangeAssetDaily("VFIAX.US", "20240102", "20240103", null));
        assertEquals(Boolean.TRUE, response.get("ok"));
        assertEquals("us_fund", dataOf(response).get("asset_type"));
        assertEquals(110.0, ((Number) listOfMaps(dataOf(response).get("preview_rows")).get(0).get("adj_nav")).doubleValue());
        ArgumentCaptor<FundNavsRequest> captor = ArgumentCaptor.forClass(FundNavsRequest.class);
        verify(offExchangeAssetService).getFundNavs(captor.capture());
        assertEquals("us", captor.getValue().getMarketScope());
        long expected = LocalDate.of(2024, 1, 2).atStartOfDay(ZoneId.of("America/New_York")).toInstant().toEpochMilli();
        assertEquals(expected, captor.getValue().getStartDateTimestamp());
    }

    @Test
    void getExchangeAssetDaily_normalizesShareClassAndLowercaseCodes() throws Exception {
        when(coreService.getAssetDaily(any())).thenReturn(GetAssetDailyResponse.newBuilder()
                .addItems(AssetDailyItem.newBuilder().setTsCode("BRK-A.US").setTradeDate(1L).build())
                .build());
        tools.getExchangeAssetDaily("BRK.A.US", "us_stock", "20240102", "20240103", "", null, null);
        tools.getExchangeAssetDaily("aapl.us", "us_stock", "20240102", "20240103", "", null, null);
        ArgumentCaptor<GetAssetDailyRequest> captor = ArgumentCaptor.forClass(GetAssetDailyRequest.class);
        verify(coreService, times(2)).getAssetDaily(captor.capture());
        assertEquals("BRK-A.US", captor.getAllValues().get(0).getTsCode());
        assertEquals("AAPL.US", captor.getAllValues().get(1).getTsCode());

        tools.getExchangeAssetDaily("usdcny.fx", "fx", "20240102", "20240103", "", null, null);
        ArgumentCaptor<GetFxDailyRequest> fxCaptor = ArgumentCaptor.forClass(GetFxDailyRequest.class);
        verify(coreService).getFxDaily(fxCaptor.capture());
        assertEquals("USDCNY.FX", fxCaptor.getValue().getTsCode());
    }

    @Test
    void getExchangeAssetDaily_rawAndAdjustedDoNotShareDataset() throws Exception {
        DatasetWriter datasetWriter = mock(DatasetWriter.class);
        DatasetRegistry datasetRegistry = mock(DatasetRegistry.class);
        when(datasetWriter.isEnabled()).thenReturn(true);
        when(datasetRegistry.isEnabled()).thenReturn(true);
        when(datasetRegistry.findReusable(eq("us_stock_daily_raw_ohlc"), any(), any(), any(), any()))
                .thenReturn(Optional.empty());
        when(datasetRegistry.findReusable(eq("us_stock_daily_adjusted"), any(), any(), any(), any()))
                .thenReturn(Optional.empty());
        AgentLlmLocalConfigLoader localConfigLoader = mock(AgentLlmLocalConfigLoader.class);
        when(localConfigLoader.current()).thenReturn(Optional.empty());
        MarketDataTools isolated = configure(new MarketDataTools(datasetWriter, datasetRegistry, null,
                localConfigLoader, new AgentLlmProperties(), objectMapper));
        ReflectionTestUtils.setField(isolated, "onExchangeAssetCoreService", coreService);
        when(coreService.getAssetDaily(any())).thenReturn(GetAssetDailyResponse.newBuilder()
                .addItems(AssetDailyItem.newBuilder().setTsCode("AAPL.US").setTradeDate(1L).setClose(1).build())
                .build());

        isolated.getExchangeAssetDaily("AAPL.US", "us_stock", "20240102", "20240103", "raw_ohlc", null, null);
        isolated.getExchangeAssetDaily("AAPL.US", "us_stock", "20240102", "20240103", "adjusted", null, null);

        ArgumentCaptor<GetAssetDailyRequest> captor = ArgumentCaptor.forClass(GetAssetDailyRequest.class);
        verify(coreService, times(2)).getAssetDaily(captor.capture());
        assertEquals("raw_ohlc", captor.getAllValues().get(0).getPriceMode());
        assertEquals("adjusted", captor.getAllValues().get(1).getPriceMode());
        verify(datasetRegistry).findReusable(eq("us_stock_daily_raw_ohlc"), eq("AAPL.US"), any(), any(), any());
        verify(datasetRegistry).findReusable(eq("us_stock_daily_adjusted"), eq("AAPL.US"), any(), any(), any());
    }

    @Test
    void tradingDaysSummary_nyseUsesNewYorkMidnight() throws Exception {
        when(indexService.getTradingDaysCountByDateRange(any()))
                .thenReturn(DomesticTradingDaysCountResponse.newBuilder().setTradingDaysCount(1).build());
        tools.getTradingDaysSummary("20240102", "20240103", "NYSE");
        ArgumentCaptor<DomesticTradingDaysCountRequest> captor =
                ArgumentCaptor.forClass(DomesticTradingDaysCountRequest.class);
        verify(indexService).getTradingDaysCountByDateRange(captor.capture());
        long expected = LocalDate.of(2024, 1, 2).atStartOfDay(ZoneId.of("America/New_York")).toInstant().toEpochMilli();
        assertEquals(expected, captor.getValue().getStartDate());
        assertEquals("NYSE", captor.getValue().getExchange());
    }

    @Test
    void convertToMsTimestamp_keepsShanghaiDefaultAndNyOverload() {
        long shanghai = tools.convertToMsTimestamp("20240102");
        long ny = tools.convertToMsTimestamp("20240102", ZoneId.of("America/New_York"));
        assertTrue(ny > shanghai);
        assertEquals(LocalDate.of(2024, 1, 2).atStartOfDay(ZoneId.of("America/New_York")).toInstant().toEpochMilli(), ny);
    }

    private Map<String, Object> parse(String json) throws Exception {
        return objectMapper.readValue(json, new TypeReference<>() {});
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> dataOf(Map<String, Object> response) {
        return (Map<String, Object>) response.get("data");
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> errorOf(Map<String, Object> response) {
        return (Map<String, Object>) response.get("error");
    }

    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> listOfMaps(Object value) {
        return (List<Map<String, Object>>) value;
    }
}
