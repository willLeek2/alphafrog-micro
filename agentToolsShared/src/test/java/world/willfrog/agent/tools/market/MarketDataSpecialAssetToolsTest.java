package world.willfrog.agent.tools.market;

import static world.willfrog.agent.tools.support.ToolPromptTestFixture.configure;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.mockito.ArgumentCaptor;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.data.redis.core.SetOperations;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ValueOperations;
import org.springframework.test.util.ReflectionTestUtils;
import world.willfrog.agent.platform.config.AgentLlmProperties;
import world.willfrog.agent.platform.service.AgentLlmLocalConfigLoader;
import world.willfrog.agent.tools.dataset.DatasetRegistry;
import world.willfrog.agent.tools.dataset.DatasetWriter;
import world.willfrog.alphafrogmicro.domestic.idl.CbDailyItem;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticCbDailyByTsCodeAndDateRangeResponse;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticStockService;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticStkAhByTsCodeAndDateRangeResponse;
import world.willfrog.alphafrogmicro.domestic.idl.StkAhItem;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.StringJoiner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class MarketDataSpecialAssetToolsTest {

    private static final List<String> CB_DAILY_HEADERS = List.of(
            "ts_code", "trade_date", "pre_close", "open", "high", "low", "close",
            "change", "pct_chg", "vol", "amount", "premium");
    private static final List<String> STK_AH_HEADERS = List.of(
            "ts_code", "hk_code", "trade_date", "close", "hk_close", "pct_chg",
            "hk_pct_chg", "ah_comparison", "ah_premium");

    private final ObjectMapper objectMapper = new ObjectMapper();

    private DomesticStockService stockService;
    private DatasetWriter datasetWriter;
    private DatasetRegistry datasetRegistry;
    private MarketDataSpecialAssetTools tools;

    @TempDir
    Path tempDir;

    @BeforeEach
    void setUp() {
        stockService = mock(DomesticStockService.class);
        datasetWriter = mock(DatasetWriter.class);
        datasetRegistry = mock(DatasetRegistry.class);
        AgentLlmLocalConfigLoader localConfigLoader = mock(AgentLlmLocalConfigLoader.class);
        when(localConfigLoader.current()).thenReturn(Optional.empty());
        when(datasetWriter.isEnabled()).thenReturn(true);
        when(datasetRegistry.isEnabled()).thenReturn(true);
        MarketDataTools support = configure(new MarketDataTools(
                datasetWriter, datasetRegistry, null, localConfigLoader,
                new AgentLlmProperties(), objectMapper));
        ReflectionTestUtils.setField(support, "domesticStockService", stockService);
        tools = new MarketDataSpecialAssetTools(stockService, datasetWriter, datasetRegistry, support);
    }

    @Test
    void cbDailySecondCallReusesRegisteredDatasetWithoutWriteOrRegister() throws Exception {
        DatasetRegistry.DatasetMeta meta = DatasetRegistry.DatasetMeta.builder()
                .datasetId("ds-cb-1")
                .rowCount(1)
                .startDate("20240101")
                .endDate("20240331")
                .build();
        when(datasetRegistry.findReusable(eq("cb_daily"), eq("110059.SH"),
                eq("20240101"), eq("20240331"), eq(CB_DAILY_HEADERS)))
                .thenReturn(Optional.empty())
                .thenReturn(Optional.of(meta));
        when(datasetWriter.writeDataset(eq("cb_daily"), anyString(), eq("110059.SH"),
                eq("20240101"), eq("20240331"), anyList(), eq(CB_DAILY_HEADERS), any()))
                .thenReturn("ds-cb-1");
        when(stockService.getCbDailyByTsCodeAndDateRange(any()))
                .thenReturn(DomesticCbDailyByTsCodeAndDateRangeResponse.newBuilder()
                        .addItems(CbDailyItem.newBuilder()
                                .setTsCode("110059.SH")
                                .setTradeDate(20240102L)
                                .setClose(128.5)
                                .setPremium("1.2")
                                .build())
                        .build());

        Map<String, Object> first = parse(tools.getSpecialAssetDaily(
                "110059.SH", "cb", "20240101", "20240331"));
        Map<String, Object> second = parse(tools.getSpecialAssetDaily(
                "110059.SH", "cb", "20240101", "20240331"));

        assertEquals(Boolean.TRUE, first.get("ok"));
        assertEquals("created", dataOf(first).get("source"));
        assertEquals("ds-cb-1", dataOf(first).get("dataset_id"));
        assertEquals(Boolean.FALSE, dataOf(first).get("cache_hit"));

        assertEquals(Boolean.TRUE, second.get("ok"));
        assertEquals("reused", dataOf(second).get("source"));
        assertEquals("ds-cb-1", dataOf(second).get("dataset_id"));
        assertEquals(Boolean.TRUE, dataOf(second).get("cache_hit"));
        assertEquals(List.of("ds-cb-1"), dataOf(second).get("dataset_ids"));

        verify(datasetWriter, times(1)).writeDataset(eq("cb_daily"), anyString(), eq("110059.SH"),
                eq("20240101"), eq("20240331"), anyList(), eq(CB_DAILY_HEADERS), any());
        verify(datasetRegistry, times(1)).registerDataset(eq("cb_daily"), eq("110059.SH"),
                eq("20240101"), eq("20240331"), eq(CB_DAILY_HEADERS), eq("ds-cb-1"), eq(1));
        verify(stockService, times(1)).getCbDailyByTsCodeAndDateRange(any());
    }

    @Test
    void ahDailySecondCallReusesRegisteredDatasetWithoutWriteOrRegister() throws Exception {
        DatasetRegistry.DatasetMeta meta = DatasetRegistry.DatasetMeta.builder()
                .datasetId("ds-ah-1")
                .rowCount(1)
                .startDate("20240101")
                .endDate("20240331")
                .build();
        when(datasetRegistry.findReusable(eq("stk_ah"), eq("000001.SZ"),
                eq("20240101"), eq("20240331"), eq(STK_AH_HEADERS)))
                .thenReturn(Optional.empty())
                .thenReturn(Optional.of(meta));
        when(datasetWriter.writeDataset(eq("stk_ah"), anyString(), eq("000001.SZ"),
                eq("20240101"), eq("20240331"), anyList(), eq(STK_AH_HEADERS), any()))
                .thenReturn("ds-ah-1");
        when(stockService.getStkAhByTsCodeAndDateRange(any()))
                .thenReturn(DomesticStkAhByTsCodeAndDateRangeResponse.newBuilder()
                        .addItems(StkAhItem.newBuilder()
                                .setTsCode("000001.SZ")
                                .setHkCode("00001.HK")
                                .setTradeDate(20240102L)
                                .setClose(10.2)
                                .build())
                        .build());

        Map<String, Object> first = parse(tools.getSpecialAssetDaily(
                "000001.SZ", "ah", "20240101", "20240331"));
        Map<String, Object> second = parse(tools.getSpecialAssetDaily(
                "000001.SZ", "ah", "20240101", "20240331"));

        assertEquals("created", dataOf(first).get("source"));
        assertEquals("reused", dataOf(second).get("source"));
        assertEquals("ds-ah-1", dataOf(second).get("dataset_id"));
        assertTrue((Boolean) dataOf(second).get("cache_hit"));
        assertFalse((Boolean) dataOf(first).get("cache_hit"));

        verify(datasetWriter, times(1)).writeDataset(eq("stk_ah"), anyString(), eq("000001.SZ"),
                eq("20240101"), eq("20240331"), anyList(), eq(STK_AH_HEADERS), any());
        verify(datasetRegistry, times(1)).registerDataset(eq("stk_ah"), eq("000001.SZ"),
                eq("20240101"), eq("20240331"), eq(STK_AH_HEADERS), eq("ds-ah-1"), eq(1));
        verify(stockService, times(1)).getStkAhByTsCodeAndDateRange(any());
        verify(stockService, never()).getCbDailyByTsCodeAndDateRange(any());
        verify(datasetWriter, never()).writeDataset(eq("cb_daily"), anyString(), anyString(),
                anyString(), anyString(), anyList(), anyList(), any());
        verify(datasetRegistry, never()).registerDataset(eq("cb_daily"), anyString(), anyString(),
                anyString(), anyList(), anyString(), anyInt());
    }

    @Test
    @SuppressWarnings("unchecked")
    void cbDailyFindReusableAndRegisterUseTheSameQueryKeyFiveTuple() throws Exception {
        StringRedisTemplate redisTemplate = mock(StringRedisTemplate.class);
        ValueOperations<String, String> valueOps = mock(ValueOperations.class);
        SetOperations<String, String> setOps = mock(SetOperations.class);
        when(redisTemplate.opsForValue()).thenReturn(valueOps);
        when(redisTemplate.opsForSet()).thenReturn(setOps);
        when(valueOps.get(anyString())).thenReturn(null);

        DatasetRegistry realRegistry = new DatasetRegistry(
                redisTemplate, mock(ApplicationEventPublisher.class));
        ReflectionTestUtils.setField(realRegistry, "enabled", true);
        ReflectionTestUtils.setField(realRegistry, "ttlSeconds", 3600L);
        ReflectionTestUtils.setField(realRegistry, "allowRangeReuse", false);
        ReflectionTestUtils.setField(realRegistry, "databaseFetchedPath", "/tmp/req06-special-asset-query-key");

        AgentLlmLocalConfigLoader localConfigLoader = mock(AgentLlmLocalConfigLoader.class);
        when(localConfigLoader.current()).thenReturn(Optional.empty());
        when(datasetWriter.isEnabled()).thenReturn(true);
        when(datasetWriter.writeDataset(eq("cb_daily"), anyString(), eq("110059.SH"),
                eq("20240101"), eq("20240331"), anyList(), eq(CB_DAILY_HEADERS), any()))
                .thenReturn("ds-cb-key");
        when(stockService.getCbDailyByTsCodeAndDateRange(any()))
                .thenReturn(DomesticCbDailyByTsCodeAndDateRangeResponse.newBuilder()
                        .addItems(CbDailyItem.newBuilder()
                                .setTsCode("110059.SH")
                                .setTradeDate(20240102L)
                                .setClose(128.5)
                                .build())
                        .build());

        MarketDataTools support = configure(new MarketDataTools(
                datasetWriter, realRegistry, null, localConfigLoader,
                new AgentLlmProperties(), objectMapper));
        ReflectionTestUtils.setField(support, "domesticStockService", stockService);
        MarketDataSpecialAssetTools realRegistryTools = new MarketDataSpecialAssetTools(
                stockService, datasetWriter, realRegistry, support);

        String json = realRegistryTools.getSpecialAssetDaily(
                "110059.SH", "cb", "20240101", "20240331");
        Map<String, Object> parsed = parse(json);
        assertEquals(Boolean.TRUE, parsed.get("ok"));
        assertEquals("created", dataOf(parsed).get("source"));

        String expectedQueryKey = ReflectionTestUtils.invokeMethod(
                realRegistry, "buildQueryKey",
                "cb_daily", "110059.SH", "20240101", "20240331", CB_DAILY_HEADERS);
        String expectedMetaKey = "dataset:meta:" + expectedQueryKey;

        ArgumentCaptor<String> getKeyCaptor = ArgumentCaptor.forClass(String.class);
        verify(valueOps).get(getKeyCaptor.capture());
        ArgumentCaptor<String> setKeyCaptor = ArgumentCaptor.forClass(String.class);
        verify(valueOps).set(setKeyCaptor.capture(), anyString());

        assertEquals(expectedMetaKey, getKeyCaptor.getValue());
        assertEquals(expectedMetaKey, setKeyCaptor.getValue());
        assertEquals(getKeyCaptor.getValue(), setKeyCaptor.getValue());
    }

    @Test
    @SuppressWarnings("unchecked")
    void cbDailyCreatedKeepsAllPreviewRowsWhenAtMost100() throws Exception {
        when(datasetRegistry.findReusable(eq("cb_daily"), eq("110059.SH"),
                eq("20240101"), eq("20240331"), eq(CB_DAILY_HEADERS)))
                .thenReturn(Optional.empty());
        when(datasetWriter.writeDataset(eq("cb_daily"), anyString(), eq("110059.SH"),
                eq("20240101"), eq("20240331"), anyList(), eq(CB_DAILY_HEADERS), any()))
                .thenReturn("ds-cb-100");
        when(stockService.getCbDailyByTsCodeAndDateRange(any()))
                .thenReturn(cbDailyResponse(MarketDataTools.DAILY_FULL_BODY_ROW_LIMIT));

        Map<String, Object> data = dataOf(parse(tools.getSpecialAssetDaily(
                "110059.SH", "cb", "20240101", "20240331")));

        assertEquals("created", data.get("source"));
        assertEquals(MarketDataTools.DAILY_FULL_BODY_ROW_LIMIT, ((Number) data.get("rows")).intValue());
        List<Map<String, Object>> preview = (List<Map<String, Object>>) data.get("preview_rows");
        assertEquals(MarketDataTools.DAILY_FULL_BODY_ROW_LIMIT, preview.size());
        assertEquals(20240102L, ((Number) preview.get(0).get("trade_date")).longValue());
        assertEquals(20240102L + MarketDataTools.DAILY_FULL_BODY_ROW_LIMIT - 1,
                ((Number) preview.get(preview.size() - 1).get("trade_date")).longValue());
    }

    @Test
    @SuppressWarnings("unchecked")
    void cbDailyCreatedKeepsTenPreviewRowsWhenAtLeast101() throws Exception {
        when(datasetRegistry.findReusable(eq("cb_daily"), eq("110059.SH"),
                eq("20240101"), eq("20240331"), eq(CB_DAILY_HEADERS)))
                .thenReturn(Optional.empty());
        when(datasetWriter.writeDataset(eq("cb_daily"), anyString(), eq("110059.SH"),
                eq("20240101"), eq("20240331"), anyList(), eq(CB_DAILY_HEADERS), any()))
                .thenReturn("ds-cb-101");
        when(stockService.getCbDailyByTsCodeAndDateRange(any()))
                .thenReturn(cbDailyResponse(MarketDataTools.DAILY_FULL_BODY_ROW_LIMIT + 1));

        Map<String, Object> data = dataOf(parse(tools.getSpecialAssetDaily(
                "110059.SH", "cb", "20240101", "20240331")));

        assertEquals("created", data.get("source"));
        assertEquals(MarketDataTools.DAILY_FULL_BODY_ROW_LIMIT + 1, ((Number) data.get("rows")).intValue());
        List<Map<String, Object>> preview = (List<Map<String, Object>>) data.get("preview_rows");
        assertEquals(MarketDataTools.DAILY_PREVIEW_ROW_LIMIT, preview.size());
        assertEquals(20240102L, ((Number) preview.get(0).get("trade_date")).longValue());
        assertEquals(20240111L, ((Number) preview.get(9).get("trade_date")).longValue());
    }

    @Test
    @SuppressWarnings("unchecked")
    void cbDailyReuseReadsPreviewRowsFromPersistedCsv() throws Exception {
        int totalRows = MarketDataTools.DAILY_FULL_BODY_ROW_LIMIT + 1;
        writeCbCsv("110059.SH.csv", totalRows);
        DatasetRegistry.DatasetMeta meta = DatasetRegistry.DatasetMeta.builder()
                .datasetId("ds-cb-reuse")
                .rowCount(totalRows)
                .startDate("20240101")
                .endDate("20240331")
                .path(tempDir.toString())
                .dataFileName("110059.SH.csv")
                .columns(CB_DAILY_HEADERS)
                .build();
        when(datasetRegistry.findReusable(eq("cb_daily"), eq("110059.SH"),
                eq("20240101"), eq("20240331"), eq(CB_DAILY_HEADERS)))
                .thenReturn(Optional.of(meta));

        Map<String, Object> data = dataOf(parse(tools.getSpecialAssetDaily(
                "110059.SH", "cb", "20240101", "20240331")));

        assertEquals("reused", data.get("source"));
        assertEquals(totalRows, ((Number) data.get("rows")).intValue());
        List<Map<String, Object>> preview = (List<Map<String, Object>>) data.get("preview_rows");
        assertEquals(MarketDataTools.DAILY_PREVIEW_ROW_LIMIT, preview.size());
        assertEquals("110059.SH", preview.get(0).get("ts_code"));
        assertEquals(20240102L, ((Number) preview.get(0).get("trade_date")).longValue());
        verify(stockService, never()).getCbDailyByTsCodeAndDateRange(any());
        verify(datasetWriter, never()).writeDataset(eq("cb_daily"), anyString(), anyString(),
                anyString(), anyString(), anyList(), anyList(), any());
    }

    @Test
    @SuppressWarnings("unchecked")
    void ahDailyCreatedKeepsAllPreviewRowsWhenAtMost100() throws Exception {
        when(datasetRegistry.findReusable(eq("stk_ah"), eq("000001.SZ"),
                eq("20240101"), eq("20240331"), eq(STK_AH_HEADERS)))
                .thenReturn(Optional.empty());
        when(datasetWriter.writeDataset(eq("stk_ah"), anyString(), eq("000001.SZ"),
                eq("20240101"), eq("20240331"), anyList(), eq(STK_AH_HEADERS), any()))
                .thenReturn("ds-ah-100");
        when(stockService.getStkAhByTsCodeAndDateRange(any()))
                .thenReturn(stkAhResponse(MarketDataTools.DAILY_FULL_BODY_ROW_LIMIT));

        Map<String, Object> data = dataOf(parse(tools.getSpecialAssetDaily(
                "000001.SZ", "ah", "20240101", "20240331")));

        assertEquals("created", data.get("source"));
        assertEquals(MarketDataTools.DAILY_FULL_BODY_ROW_LIMIT, ((Number) data.get("rows")).intValue());
        List<Map<String, Object>> preview = (List<Map<String, Object>>) data.get("preview_rows");
        assertEquals(MarketDataTools.DAILY_FULL_BODY_ROW_LIMIT, preview.size());
        assertEquals(20240102L, ((Number) preview.get(0).get("trade_date")).longValue());
        assertEquals(20240102L + MarketDataTools.DAILY_FULL_BODY_ROW_LIMIT - 1,
                ((Number) preview.get(preview.size() - 1).get("trade_date")).longValue());
    }

    @Test
    @SuppressWarnings("unchecked")
    void ahDailyCreatedKeepsTenPreviewRowsWhenAtLeast101() throws Exception {
        when(datasetRegistry.findReusable(eq("stk_ah"), eq("000001.SZ"),
                eq("20240101"), eq("20240331"), eq(STK_AH_HEADERS)))
                .thenReturn(Optional.empty());
        when(datasetWriter.writeDataset(eq("stk_ah"), anyString(), eq("000001.SZ"),
                eq("20240101"), eq("20240331"), anyList(), eq(STK_AH_HEADERS), any()))
                .thenReturn("ds-ah-101");
        when(stockService.getStkAhByTsCodeAndDateRange(any()))
                .thenReturn(stkAhResponse(MarketDataTools.DAILY_FULL_BODY_ROW_LIMIT + 1));

        Map<String, Object> data = dataOf(parse(tools.getSpecialAssetDaily(
                "000001.SZ", "ah", "20240101", "20240331")));

        assertEquals("created", data.get("source"));
        assertEquals(MarketDataTools.DAILY_FULL_BODY_ROW_LIMIT + 1, ((Number) data.get("rows")).intValue());
        List<Map<String, Object>> preview = (List<Map<String, Object>>) data.get("preview_rows");
        assertEquals(MarketDataTools.DAILY_PREVIEW_ROW_LIMIT, preview.size());
        assertEquals(20240102L, ((Number) preview.get(0).get("trade_date")).longValue());
        assertEquals(20240111L, ((Number) preview.get(9).get("trade_date")).longValue());
    }

    @Test
    @SuppressWarnings("unchecked")
    void ahDailyReuseReadsPreviewRowsFromPersistedCsv() throws Exception {
        int totalRows = MarketDataTools.DAILY_FULL_BODY_ROW_LIMIT + 1;
        writeAhCsv("000001.SZ.csv", totalRows);
        DatasetRegistry.DatasetMeta meta = DatasetRegistry.DatasetMeta.builder()
                .datasetId("ds-ah-reuse")
                .rowCount(totalRows)
                .startDate("20240101")
                .endDate("20240331")
                .path(tempDir.toString())
                .dataFileName("000001.SZ.csv")
                .columns(STK_AH_HEADERS)
                .build();
        when(datasetRegistry.findReusable(eq("stk_ah"), eq("000001.SZ"),
                eq("20240101"), eq("20240331"), eq(STK_AH_HEADERS)))
                .thenReturn(Optional.of(meta));

        Map<String, Object> data = dataOf(parse(tools.getSpecialAssetDaily(
                "000001.SZ", "ah", "20240101", "20240331")));

        assertEquals("reused", data.get("source"));
        assertEquals(totalRows, ((Number) data.get("rows")).intValue());
        List<Map<String, Object>> preview = (List<Map<String, Object>>) data.get("preview_rows");
        assertEquals(MarketDataTools.DAILY_PREVIEW_ROW_LIMIT, preview.size());
        assertEquals("000001.SZ", preview.get(0).get("ts_code"));
        assertEquals(20240102L, ((Number) preview.get(0).get("trade_date")).longValue());
        verify(stockService, never()).getStkAhByTsCodeAndDateRange(any());
        verify(datasetWriter, never()).writeDataset(eq("stk_ah"), anyString(), anyString(),
                anyString(), anyString(), anyList(), anyList(), any());
    }

    private DomesticCbDailyByTsCodeAndDateRangeResponse cbDailyResponse(int rows) {
        DomesticCbDailyByTsCodeAndDateRangeResponse.Builder builder =
                DomesticCbDailyByTsCodeAndDateRangeResponse.newBuilder();
        for (int i = 0; i < rows; i++) {
            builder.addItems(CbDailyItem.newBuilder()
                    .setTsCode("110059.SH")
                    .setTradeDate(20240102L + i)
                    .setClose(128.5)
                    .setPremium("1.2")
                    .build());
        }
        return builder.build();
    }

    private Path writeCbCsv(String fileName, int totalRows) throws Exception {
        Path csv = tempDir.resolve(fileName);
        StringJoiner lines = new StringJoiner("\n");
        lines.add(String.join(",", CB_DAILY_HEADERS));
        for (int i = 0; i < totalRows; i++) {
            lines.add("110059.SH," + (20240102L + i) + ",,,,128.5,,,,,1.2");
        }
        Files.writeString(csv, lines + "\n");
        return csv;
    }

    private DomesticStkAhByTsCodeAndDateRangeResponse stkAhResponse(int rows) {
        DomesticStkAhByTsCodeAndDateRangeResponse.Builder builder =
                DomesticStkAhByTsCodeAndDateRangeResponse.newBuilder();
        for (int i = 0; i < rows; i++) {
            builder.addItems(StkAhItem.newBuilder()
                    .setTsCode("000001.SZ")
                    .setHkCode("00001.HK")
                    .setTradeDate(20240102L + i)
                    .setClose(10.2)
                    .build());
        }
        return builder.build();
    }

    private Path writeAhCsv(String fileName, int totalRows) throws Exception {
        Path csv = tempDir.resolve(fileName);
        StringJoiner lines = new StringJoiner("\n");
        lines.add(String.join(",", STK_AH_HEADERS));
        for (int i = 0; i < totalRows; i++) {
            lines.add("000001.SZ,00001.HK," + (20240102L + i) + ",10.2,9.8,0.1,0.1,1.04,4.0");
        }
        Files.writeString(csv, lines + "\n");
        return csv;
    }

    private Map<String, Object> parse(String json) throws Exception {
        return objectMapper.readValue(json, new TypeReference<>() {});
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> dataOf(Map<String, Object> response) {
        return (Map<String, Object>) response.get("data");
    }
}
