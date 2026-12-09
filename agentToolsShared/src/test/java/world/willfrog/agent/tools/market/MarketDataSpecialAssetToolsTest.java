package world.willfrog.agent.tools.market;

import static world.willfrog.agent.tools.support.ToolPromptTestFixture.configure;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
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

import java.util.List;
import java.util.Map;
import java.util.Optional;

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

    private Map<String, Object> parse(String json) throws Exception {
        return objectMapper.readValue(json, new TypeReference<>() {});
    }

    @SuppressWarnings("unchecked")
    private static Map<String, Object> dataOf(Map<String, Object> response) {
        return (Map<String, Object>) response.get("data");
    }
}
