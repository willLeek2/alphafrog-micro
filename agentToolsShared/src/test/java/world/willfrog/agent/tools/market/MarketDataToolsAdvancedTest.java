package world.willfrog.agent.tools.market;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;
import world.willfrog.agent.platform.config.AgentLlmProperties;
import world.willfrog.agent.platform.service.AgentLlmLocalConfigLoader;
import world.willfrog.agent.tools.dataset.DatasetRegistry;
import world.willfrog.agent.tools.dataset.DatasetWriter;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.OnExchangeIndexCalendarService;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.SwIndustryMemberItem;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.SwIndustryMembersRequest;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.SwIndustryMembersResponse;
import world.willfrog.alphafrogmicro.common.utils.DateConvertUtils;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticIndexService;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticIndexWeightByTsCodeAndDateRangeRequest;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticIndexWeightByTsCodeAndDateRangeResponse;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticIndexWeightItem;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticStockDailyByTsCodeAndDateRangeRequest;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticStockDailyByTsCodeAndDateRangeResponse;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticStockDailyItem;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticStockService;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.StringJoiner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class MarketDataToolsAdvancedTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    private MarketDataTools tools;
    private DomesticStockService stockService;
    private DomesticIndexService indexService;
    private OnExchangeIndexCalendarService indexCalendarService;
    private AgentLlmLocalConfigLoader localConfigLoader;

    @TempDir
    Path tempDir;

    private static final List<String> DAILY_HEADERS = List.of(
            "ts_code", "trade_date", "open", "high", "low", "close",
            "pre_close", "change", "pct_chg", "vol", "amount");
    private static final String ADVANCED_INDEX_QUERY = """
            {"asset_type":"stock","conditions":[{"type":"index_component","index_code":"000300.SH","start_date":"20240101","end_date":"20241231"}]}
            """;

    @BeforeEach
    void setUp() {
        DatasetWriter datasetWriter = mock(DatasetWriter.class);
        when(datasetWriter.isEnabled()).thenReturn(false);
        tools = new MarketDataTools(
                datasetWriter,
                mock(DatasetRegistry.class),
                null,
                null,
                new AgentLlmProperties(),
                objectMapper
        );
        stockService = mock(DomesticStockService.class);
        ReflectionTestUtils.setField(tools, "domesticStockService", stockService);
        indexService = mock(DomesticIndexService.class);
        ReflectionTestUtils.setField(tools, "domesticIndexService", indexService);
        indexCalendarService = mock(OnExchangeIndexCalendarService.class);
        ReflectionTestUtils.setField(tools, "indexCalendarService", indexCalendarService);
        localConfigLoader = mock(AgentLlmLocalConfigLoader.class);
        ReflectionTestUtils.setField(tools, "localConfigLoader", localConfigLoader);
    }

    @Test
    void getStockSwIndustryInfo_shouldReturnL1L2L3ForSingleTsCode() throws Exception {
        SwIndustryMemberItem member = SwIndustryMemberItem.newBuilder()
                .setL1Code("430000")
                .setL1Name("金融")
                .setL2Code("430100")
                .setL2Name("银行")
                .setL3Code("430101")
                .setL3Name("国有大型银行")
                .setTsCode("000001.SZ")
                .setName("平安银行")
                .setInDate(20240101L)
                .setIsNew("Y")
                .build();
        when(indexCalendarService.getSwIndustryMembers(any())).thenReturn(
                SwIndustryMembersResponse.newBuilder().addItems(member).build());

        String response = tools.getStockSwIndustryInfo("000001.SZ");
        Map<String, Object> root = objectMapper.readValue(response, new TypeReference<>() {});
        Map<String, Object> data = castMap(root.get("data"));

        assertEquals(Boolean.TRUE, root.get("ok"));
        assertEquals("000001.SZ", data.get("ts_code"));
        assertEquals(1, ((Number) data.get("count")).intValue());
        List<?> items = (List<?>) data.get("items");
        assertEquals(1, items.size());
        Map<?, ?> item = (Map<?, ?>) items.get(0);
        assertEquals("430000", item.get("l1_code"));
        assertEquals("国有大型银行", item.get("l3_name"));
    }

    @Test
    void getStockSwIndustryInfo_shouldSupportBatch() throws Exception {
        when(indexCalendarService.getSwIndustryMembers(any()))
                .thenReturn(SwIndustryMembersResponse.getDefaultInstance());

        String response = tools.getStockSwIndustryInfo("000001.SZ|600519.SH");
        Map<String, Object> root = objectMapper.readValue(response, new TypeReference<>() {});
        Map<String, Object> data = castMap(root.get("data"));

        assertEquals("batch", data.get("mode"));
        assertEquals(2, ((List<?>) data.get("results")).size());
    }

    @Test
    void getExchangeAssetDaily_advanced_indexComponent_shouldFetchConstituentDailies() throws Exception {
        ReflectionTestUtils.setField(tools, "indexCalendarService", null);
        when(indexService.getDomesticIndexWeightByTsCodeAndDateRange(argThat(this::matchesIndexWeightRequest)))
                .thenReturn(DomesticIndexWeightByTsCodeAndDateRangeResponse.newBuilder()
                        .addItems(indexWeightItem("000300.SH", "000001.SZ", "20240115", 5.0))
                        .addItems(indexWeightItem("000300.SH", "600519.SH", "20240115", 3.0))
                        .build());
        DomesticStockDailyItem item1 = DomesticStockDailyItem.newBuilder()
                .setTsCode("000001.SZ").setTradeDate(20240102L)
                .setOpen(10.0).setHigh(10.5).setLow(9.8).setClose(10.2)
                .setPreClose(10.0).setChange(0.2).setPctChg(2.0).setVol(1000.0).setAmount(10000.0)
                .build();
        DomesticStockDailyItem item2 = DomesticStockDailyItem.newBuilder()
                .setTsCode("600519.SH").setTradeDate(20240102L)
                .setOpen(100.0).setHigh(101.0).setLow(99.0).setClose(100.5)
                .setPreClose(100.0).setChange(0.5).setPctChg(0.5).setVol(500.0).setAmount(50000.0)
                .build();
        when(stockService.getStockDailyByTsCodeAndDateRange(any()))
                .thenReturn(DomesticStockDailyByTsCodeAndDateRangeResponse.newBuilder().addItems(item1).build())
                .thenReturn(DomesticStockDailyByTsCodeAndDateRangeResponse.newBuilder().addItems(item2).build());

        String advancedQuery = """
                {"asset_type":"stock","conditions":[{"type":"index_component","index_code":"000300.SH","start_date":"20240101","end_date":"20241231"}]}
                """;
        String response = tools.getExchangeAssetDaily(null, "stock", "20240101", "20240131", "raw_ohlc", "advanced", advancedQuery);
        Map<String, Object> root = objectMapper.readValue(response, new TypeReference<>() {});
        Map<String, Object> data = castMap(root.get("data"));

        assertEquals(Boolean.TRUE, root.get("ok"));
        assertEquals("advanced", data.get("mode"));
        assertEquals(2, ((Number) data.get("matched_stock_count")).intValue());
        assertEquals(2, ((Number) data.get("row_count")).intValue());
        List<?> matched = (List<?>) data.get("matched_stocks");
        assertTrue(matched.contains("000001.SZ"));
        assertTrue(matched.contains("600519.SH"));
    }

    @Test
    void getExchangeAssetDaily_advanced_swIndustryL3_shouldFetchConstituentDailies() throws Exception {
        ReflectionTestUtils.setField(tools, "domesticIndexService", null);
        SwIndustryMemberItem member = SwIndustryMemberItem.newBuilder()
                .setL1Code("430000")
                .setL1Name("金融")
                .setL2Code("430100")
                .setL2Name("银行")
                .setL3Code("430101")
                .setL3Name("国有大型银行")
                .setTsCode("000001.SZ")
                .setName("平安银行")
                .setIsNew("Y")
                .build();
        when(indexCalendarService.getSwIndustryMembers(argThat(request ->
                "430101".equals(request.getIndustryCode()) && "L3".equals(request.getLevel()))))
                .thenReturn(SwIndustryMembersResponse.newBuilder().addItems(member).build());

        DomesticStockDailyItem item = DomesticStockDailyItem.newBuilder()
                .setTsCode("000001.SZ").setTradeDate(20240102L)
                .setOpen(10.0).setHigh(10.5).setLow(9.8).setClose(10.2)
                .setPreClose(10.0).setChange(0.2).setPctChg(2.0).setVol(1000.0).setAmount(10000.0)
                .build();
        when(stockService.getStockDailyByTsCodeAndDateRange(any()))
                .thenReturn(DomesticStockDailyByTsCodeAndDateRangeResponse.newBuilder().addItems(item).build());

        String advancedQuery = """
                {"asset_type":"stock","conditions":[{"type":"sw_industry_l3_component","industry_code":"430101"}]}
                """;
        String response = tools.getExchangeAssetDaily(null, "stock", "20240101", "20240131", "raw_ohlc", "advanced", advancedQuery);
        Map<String, Object> root = objectMapper.readValue(response, new TypeReference<>() {});
        Map<String, Object> data = castMap(root.get("data"));

        assertEquals(Boolean.TRUE, root.get("ok"));
        assertEquals("advanced", data.get("mode"));
        assertEquals(1, ((Number) data.get("matched_stock_count")).intValue());
        assertEquals(1, ((Number) data.get("row_count")).intValue());
    }

    @Test
    void getExchangeAssetDaily_advanced_swIndustry_shouldRequireIndustryService() throws Exception {
        ReflectionTestUtils.setField(tools, "indexCalendarService", null);
        String advancedQuery = """
                {"asset_type":"stock","conditions":[{"type":"sw_industry_l3_component","industry_code":"430101"}]}
                """;

        String response = tools.getExchangeAssetDaily(null, "stock", "20240101", "20240131", "raw_ohlc", "advanced", advancedQuery);
        Map<String, Object> root = objectMapper.readValue(response, new TypeReference<>() {});

        assertEquals(Boolean.FALSE, root.get("ok"));
        assertEquals("SERVICE_UNAVAILABLE", castMap(root.get("error")).get("code"));
        verify(stockService, never()).getStockDailyByTsCodeAndDateRange(any());
    }

    @Test
    void getExchangeAssetDaily_advanced_emptyIndexWeights_shouldReturnNoData() throws Exception {
        when(indexService.getDomesticIndexWeightByTsCodeAndDateRange(argThat(this::matchesIndexWeightRequest)))
                .thenReturn(DomesticIndexWeightByTsCodeAndDateRangeResponse.getDefaultInstance());
        String advancedQuery = """
                {"asset_type":"stock","conditions":[{"type":"index_component","index_code":"000300.SH","start_date":"20240101","end_date":"20241231"}]}
                """;

        String response = tools.getExchangeAssetDaily(null, "stock", "20240101", "20240131", "raw_ohlc", "advanced", advancedQuery);
        Map<String, Object> root = objectMapper.readValue(response, new TypeReference<>() {});

        assertEquals(Boolean.FALSE, root.get("ok"));
        assertEquals("NO_DATA", castMap(root.get("error")).get("code"));
        verify(stockService, never()).getStockDailyByTsCodeAndDateRange(any());
    }

    @Test
    void getExchangeAssetDaily_advanced_failedIndexWeights_shouldReturnUpstreamError() throws Exception {
        when(indexService.getDomesticIndexWeightByTsCodeAndDateRange(argThat(this::matchesIndexWeightRequest)))
                .thenThrow(new IllegalStateException("index weight service unavailable"));
        String advancedQuery = """
                {"asset_type":"stock","conditions":[{"type":"index_component","index_code":"000300.SH","start_date":"20240101","end_date":"20241231"}]}
                """;

        String response = tools.getExchangeAssetDaily(null, "stock", "20240101", "20240131", "raw_ohlc", "advanced", advancedQuery);
        Map<String, Object> root = objectMapper.readValue(response, new TypeReference<>() {});

        assertEquals(Boolean.FALSE, root.get("ok"));
        assertEquals("UPSTREAM_ERROR", castMap(root.get("error")).get("code"));
        verify(stockService, never()).getStockDailyByTsCodeAndDateRange(any());
    }

    @Test
    void getExchangeAssetDaily_advanced_invalidAssetType_shouldReject() throws Exception {
        String advancedQuery = """
                {"asset_type":"etf","conditions":[{"type":"index_component","index_code":"000300.SH"}]}
                """;
        String response = tools.getExchangeAssetDaily(null, "etf", "20240101", "20240131", "raw_ohlc", "advanced", advancedQuery);
        Map<String, Object> root = objectMapper.readValue(response, new TypeReference<>() {});

        assertEquals(Boolean.FALSE, root.get("ok"));
        Map<String, Object> error = castMap(root.get("error"));
        assertEquals("INVALID_ARGUMENT", error.get("code"));
    }

    @Test
    void getExchangeAssetDaily_advanced_shouldRejectWhenMatchedStocksExceedLimit() throws Exception {
        List<DomesticIndexWeightItem> weights = new java.util.ArrayList<>();
        for (int i = 0; i < 6; i++) {
            weights.add(indexWeightItem("000300.SH", String.format("%06d.SZ", i + 1), "20240115", 1.0));
        }
        when(indexService.getDomesticIndexWeightByTsCodeAndDateRange(argThat(this::matchesIndexWeightRequest)))
                .thenReturn(DomesticIndexWeightByTsCodeAndDateRangeResponse.newBuilder().addAllItems(weights).build());

        AgentLlmProperties limited = new AgentLlmProperties();
        AgentLlmProperties.Runtime runtime = new AgentLlmProperties.Runtime();
        AgentLlmProperties.Parallel parallel = new AgentLlmProperties.Parallel();
        parallel.setMaxAdvancedDailyConstituentStocks(5);
        runtime.setParallel(parallel);
        limited.setRuntime(runtime);
        when(localConfigLoader.current()).thenReturn(Optional.of(limited));

        String advancedQuery = """
                {"asset_type":"stock","conditions":[{"type":"index_component","index_code":"000300.SH","start_date":"20240101","end_date":"20241231"}]}
                """;
        String response = tools.getExchangeAssetDaily(null, "stock", "20240101", "20240131", "raw_ohlc", "advanced", advancedQuery);
        Map<String, Object> root = objectMapper.readValue(response, new TypeReference<>() {});

        assertEquals(Boolean.FALSE, root.get("ok"));
        Map<String, Object> error = castMap(root.get("error"));
        assertEquals("BATCH_LIMIT_EXCEEDED", error.get("code"));
        verify(stockService, never()).getStockDailyByTsCodeAndDateRange(any());
    }

    @Test
    void getExchangeAssetDaily_advanced_withWriterEnabled_shouldReturnDatasetIdAndDatasetIds() throws Exception {
        // Setup mocks with writer+registry ENABLED
        DatasetWriter datasetWriter = mock(DatasetWriter.class);
        DatasetRegistry datasetRegistry = mock(DatasetRegistry.class);
        when(datasetWriter.isEnabled()).thenReturn(true);
        when(datasetRegistry.isEnabled()).thenReturn(true);
        when(datasetRegistry.findReusable(anyString(), anyString(), anyString(), anyString(), anyList()))
                .thenReturn(Optional.empty());
        when(datasetWriter.writeDataset(
                anyString(), anyString(), anyString(), anyString(), anyString(), anyList(), anyList(), any()
        )).thenReturn("test-dataset-id-789");

        MarketDataTools toolsWithWriter = new MarketDataTools(
                datasetWriter, datasetRegistry, null,
                null, new AgentLlmProperties(), objectMapper
        );
        ReflectionTestUtils.setField(toolsWithWriter, "domesticStockService", stockService);
        ReflectionTestUtils.setField(toolsWithWriter, "domesticIndexService", indexService);
        ReflectionTestUtils.setField(toolsWithWriter, "indexCalendarService", indexCalendarService);
        ReflectionTestUtils.setField(toolsWithWriter, "localConfigLoader", localConfigLoader);

        when(indexService.getDomesticIndexWeightByTsCodeAndDateRange(argThat(this::matchesIndexWeightRequest)))
                .thenReturn(DomesticIndexWeightByTsCodeAndDateRangeResponse.newBuilder()
                        .addItems(indexWeightItem("000300.SH", "000001.SZ", "20240115", 5.0))
                        .addItems(indexWeightItem("000300.SH", "600519.SH", "20240115", 3.0))
                        .build());
        DomesticStockDailyItem item1 = DomesticStockDailyItem.newBuilder()
                .setTsCode("000001.SZ").setTradeDate(20240102L)
                .setOpen(10.0).setHigh(10.5).setLow(9.8).setClose(10.2)
                .setPreClose(10.0).setChange(0.2).setPctChg(2.0).setVol(1000.0).setAmount(10000.0)
                .build();
        DomesticStockDailyItem item2 = DomesticStockDailyItem.newBuilder()
                .setTsCode("600519.SH").setTradeDate(20240102L)
                .setOpen(100.0).setHigh(101.0).setLow(99.0).setClose(100.5)
                .setPreClose(100.0).setChange(0.5).setPctChg(0.5).setVol(500.0).setAmount(50000.0)
                .build();
        when(stockService.getStockDailyByTsCodeAndDateRange(any()))
                .thenReturn(DomesticStockDailyByTsCodeAndDateRangeResponse.newBuilder().addItems(item1).build())
                .thenReturn(DomesticStockDailyByTsCodeAndDateRangeResponse.newBuilder().addItems(item2).build());

        String advancedQuery = """
                {"asset_type":"stock","conditions":[{"type":"index_component","index_code":"000300.SH","start_date":"20240101","end_date":"20241231"}]}
                """;
        String response = toolsWithWriter.getExchangeAssetDaily(null, "stock", "20240101", "20240131", "raw_ohlc", "advanced", advancedQuery);
        Map<String, Object> root = objectMapper.readValue(response, new TypeReference<>() {});
        Map<String, Object> data = castMap(root.get("data"));

        assertEquals(Boolean.TRUE, root.get("ok"));
        assertEquals("advanced", data.get("mode"));
        assertEquals("test-dataset-id-789", data.get("dataset_id"));

        @SuppressWarnings("unchecked")
        List<String> datasetIds = (List<String>) data.get("dataset_ids");
        assertNotNull(datasetIds);
        assertEquals(1, datasetIds.size());
        assertEquals("test-dataset-id-789", datasetIds.get(0));

        // Verify registry.registerDataset was called with the same stable identity as writer
        verify(datasetRegistry).registerDataset(
                eq("stock_daily_advanced"), anyString(), eq("20240101"), eq("20240131"), anyList(),
                eq("test-dataset-id-789"), anyInt()
        );
    }

    @Test
    @SuppressWarnings("unchecked")
    void advancedDailyCreatedKeepsAllPreviewRowsWhenAtMost100() throws Exception {
        MarketDataTools toolsWithWriter = toolsWithDatasetWriter();
        stubSingleConstituentIndex();
        when(stockService.getStockDailyByTsCodeAndDateRange(any()))
                .thenReturn(stockDailyResponse("000001.SZ", MarketDataTools.DAILY_FULL_BODY_ROW_LIMIT));

        Map<String, Object> data = castMap(objectMapper.readValue(
                toolsWithWriter.getExchangeAssetDaily(
                        null, "stock", "20240101", "20240131", "raw_ohlc", "advanced", ADVANCED_INDEX_QUERY),
                new TypeReference<Map<String, Object>>() {}).get("data"));

        assertEquals("created", data.get("source"));
        assertEquals(MarketDataTools.DAILY_FULL_BODY_ROW_LIMIT, ((Number) data.get("row_count")).intValue());
        List<Map<String, Object>> preview = (List<Map<String, Object>>) data.get("preview_rows");
        assertEquals(MarketDataTools.DAILY_FULL_BODY_ROW_LIMIT, preview.size());
        assertEquals(20240102L, ((Number) preview.get(0).get("trade_date")).longValue());
    }

    @Test
    @SuppressWarnings("unchecked")
    void advancedDailyCreatedKeepsTenPreviewRowsWhenAtLeast101() throws Exception {
        MarketDataTools toolsWithWriter = toolsWithDatasetWriter();
        stubSingleConstituentIndex();
        when(stockService.getStockDailyByTsCodeAndDateRange(any()))
                .thenReturn(stockDailyResponse("000001.SZ", MarketDataTools.DAILY_FULL_BODY_ROW_LIMIT + 1));

        Map<String, Object> data = castMap(objectMapper.readValue(
                toolsWithWriter.getExchangeAssetDaily(
                        null, "stock", "20240101", "20240131", "raw_ohlc", "advanced", ADVANCED_INDEX_QUERY),
                new TypeReference<Map<String, Object>>() {}).get("data"));

        assertEquals("created", data.get("source"));
        assertEquals(MarketDataTools.DAILY_FULL_BODY_ROW_LIMIT + 1, ((Number) data.get("row_count")).intValue());
        List<Map<String, Object>> preview = (List<Map<String, Object>>) data.get("preview_rows");
        assertEquals(MarketDataTools.DAILY_PREVIEW_ROW_LIMIT, preview.size());
        assertEquals(20240111L, ((Number) preview.get(9).get("trade_date")).longValue());
    }

    @Test
    @SuppressWarnings("unchecked")
    void advancedDailyReuseReadsPreviewRowsFromPersistedCsv() throws Exception {
        int totalRows = MarketDataTools.DAILY_FULL_BODY_ROW_LIMIT + 1;
        writeDailyCsv("group-advanced.csv", totalRows);
        DatasetWriter datasetWriter = mock(DatasetWriter.class);
        DatasetRegistry datasetRegistry = mock(DatasetRegistry.class);
        when(datasetWriter.isEnabled()).thenReturn(true);
        when(datasetRegistry.isEnabled()).thenReturn(true);
        when(datasetRegistry.findReusable(eq("stock_daily_advanced"), anyString(),
                eq("20240101"), eq("20240131"), anyList()))
                .thenReturn(Optional.of(DatasetRegistry.DatasetMeta.builder()
                        .datasetId("ds-adv-reuse")
                        .rowCount(totalRows)
                        .startDate("20240101")
                        .endDate("20240131")
                        .path(tempDir.toString())
                        .dataFileName("group-advanced.csv")
                        .columns(DAILY_HEADERS)
                        .build()));
        MarketDataTools toolsWithWriter = new MarketDataTools(
                datasetWriter, datasetRegistry, null, null, new AgentLlmProperties(), objectMapper);
        ReflectionTestUtils.setField(toolsWithWriter, "domesticStockService", stockService);
        ReflectionTestUtils.setField(toolsWithWriter, "domesticIndexService", indexService);
        ReflectionTestUtils.setField(toolsWithWriter, "indexCalendarService", indexCalendarService);
        ReflectionTestUtils.setField(toolsWithWriter, "localConfigLoader", localConfigLoader);
        stubSingleConstituentIndex();

        Map<String, Object> data = castMap(objectMapper.readValue(
                toolsWithWriter.getExchangeAssetDaily(
                        null, "stock", "20240101", "20240131", "raw_ohlc", "advanced", ADVANCED_INDEX_QUERY),
                new TypeReference<Map<String, Object>>() {}).get("data"));

        assertEquals("reused", data.get("source"));
        assertEquals(totalRows, ((Number) data.get("row_count")).intValue());
        List<Map<String, Object>> preview = (List<Map<String, Object>>) data.get("preview_rows");
        assertEquals(MarketDataTools.DAILY_PREVIEW_ROW_LIMIT, preview.size());
        assertEquals(20240102L, ((Number) preview.get(0).get("trade_date")).longValue());
        verify(stockService, never()).getStockDailyByTsCodeAndDateRange(any());
        verify(datasetWriter, never()).writeDataset(
                anyString(), anyString(), anyString(), anyString(), anyString(), anyList(), anyList(), any());
    }

    private MarketDataTools toolsWithDatasetWriter() {
        DatasetWriter datasetWriter = mock(DatasetWriter.class);
        DatasetRegistry datasetRegistry = mock(DatasetRegistry.class);
        when(datasetWriter.isEnabled()).thenReturn(true);
        when(datasetRegistry.isEnabled()).thenReturn(true);
        when(datasetRegistry.findReusable(anyString(), anyString(), anyString(), anyString(), anyList()))
                .thenReturn(Optional.empty());
        when(datasetWriter.writeDataset(
                anyString(), anyString(), anyString(), anyString(), anyString(), anyList(), anyList(), any()
        )).thenReturn("ds-adv-created");
        MarketDataTools toolsWithWriter = new MarketDataTools(
                datasetWriter, datasetRegistry, null, null, new AgentLlmProperties(), objectMapper);
        ReflectionTestUtils.setField(toolsWithWriter, "domesticStockService", stockService);
        ReflectionTestUtils.setField(toolsWithWriter, "domesticIndexService", indexService);
        ReflectionTestUtils.setField(toolsWithWriter, "indexCalendarService", indexCalendarService);
        ReflectionTestUtils.setField(toolsWithWriter, "localConfigLoader", localConfigLoader);
        return toolsWithWriter;
    }

    private void stubSingleConstituentIndex() {
        when(indexService.getDomesticIndexWeightByTsCodeAndDateRange(argThat(this::matchesIndexWeightRequest)))
                .thenReturn(DomesticIndexWeightByTsCodeAndDateRangeResponse.newBuilder()
                        .addItems(indexWeightItem("000300.SH", "000001.SZ", "20240115", 5.0))
                        .build());
    }

    private DomesticStockDailyByTsCodeAndDateRangeResponse stockDailyResponse(String tsCode, int rows) {
        DomesticStockDailyByTsCodeAndDateRangeResponse.Builder builder =
                DomesticStockDailyByTsCodeAndDateRangeResponse.newBuilder();
        for (int i = 0; i < rows; i++) {
            builder.addItems(DomesticStockDailyItem.newBuilder()
                    .setTsCode(tsCode).setTradeDate(20240102L + i)
                    .setOpen(10.0).setHigh(10.5).setLow(9.8).setClose(10.2)
                    .setPreClose(10.0).setChange(0.2).setPctChg(2.0).setVol(1000.0).setAmount(10000.0)
                    .build());
        }
        return builder.build();
    }

    private Path writeDailyCsv(String fileName, int totalRows) throws Exception {
        Path csv = tempDir.resolve(fileName);
        StringJoiner lines = new StringJoiner("\n");
        lines.add(String.join(",", DAILY_HEADERS));
        for (int i = 0; i < totalRows; i++) {
            lines.add("000001.SZ," + (20240102L + i) + ",10,11,9,10.2,10,0.2,2.0,100,200");
        }
        Files.writeString(csv, lines + "\n");
        return csv;
    }

    private long toTimestamp(String date) {
        return DateConvertUtils.convertDateStrToLong(date, "yyyyMMdd");
    }

    private boolean matchesIndexWeightRequest(DomesticIndexWeightByTsCodeAndDateRangeRequest request) {
        return request != null && "000300.SH".equals(request.getTsCode())
                && request.getStartDate() == toTimestamp("20240101")
                && request.getEndDate() == toTimestamp("20241231");
    }

    private DomesticIndexWeightItem indexWeightItem(String indexCode, String conCode, String tradeDate, double weight) {
        return DomesticIndexWeightItem.newBuilder()
                .setIndexCode(indexCode).setConCode(conCode)
                .setTradeDate(toTimestamp(tradeDate)).setWeight(weight).build();
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> castMap(Object value) {
        assertTrue(value instanceof Map<?, ?>);
        return (Map<String, Object>) value;
    }
}
