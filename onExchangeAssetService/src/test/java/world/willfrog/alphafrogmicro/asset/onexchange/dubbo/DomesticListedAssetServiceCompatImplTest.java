package world.willfrog.alphafrogmicro.asset.onexchange.dubbo;

import org.junit.Test;
import world.willfrog.alphafrogmicro.asset.onexchange.query.EtfQueryService;
import world.willfrog.alphafrogmicro.asset.onexchange.query.StockQueryService;
import world.willfrog.alphafrogmicro.domestic.idl.ListedAssetAdjFactorItem;
import world.willfrog.alphafrogmicro.domestic.idl.ListedAssetAdjFactorRequest;
import world.willfrog.alphafrogmicro.domestic.idl.ListedAssetAdjFactorResponse;
import world.willfrog.alphafrogmicro.domestic.idl.ListedAssetDailyItem;
import world.willfrog.alphafrogmicro.domestic.idl.ListedAssetDailyRequest;
import world.willfrog.alphafrogmicro.domestic.idl.ListedAssetDailyResponse;
import world.willfrog.alphafrogmicro.domestic.idl.ListedAssetInfoItem;
import world.willfrog.alphafrogmicro.domestic.idl.ListedAssetInfoRequest;
import world.willfrog.alphafrogmicro.domestic.idl.ListedAssetInfoResponse;
import world.willfrog.alphafrogmicro.domestic.idl.ListedAssetSearchRequest;
import world.willfrog.alphafrogmicro.domestic.idl.ListedAssetSearchResponse;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.etf.EtfAdjFactor;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.etf.EtfInfo;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.stock.StockDaily;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.stock.StockInfo;

import java.util.ArrayList;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 旧契约 DomesticListedAssetService 兼容实现单元测试：
 * 四个 RPC 的字段映射、旧检索语义（股票数据库查询 + 疑似代码精确补查；
 * ETF 关键词检索 + 疑似代码的指数代码补查）、日线空值不抛空指针。
 */
public class DomesticListedAssetServiceCompatImplTest {

    private StockQueryService stockQueryService;
    private EtfQueryService etfQueryService;
    private DomesticListedAssetServiceCompatImpl service;

    private DomesticListedAssetServiceCompatImpl newService() {
        stockQueryService = mock(StockQueryService.class);
        etfQueryService = mock(EtfQueryService.class);
        return new DomesticListedAssetServiceCompatImpl(stockQueryService, etfQueryService);
    }

    private StockInfo stockInfo() {
        StockInfo stock = new StockInfo();
        stock.setTsCode("000001.SZ");
        stock.setSymbol("000001");
        stock.setName("平安银行");
        stock.setMarket("主板");
        stock.setExchange("SZSE");
        stock.setIndustry("银行");
        stock.setListStatus("L");
        stock.setListDate(19910403L);
        return stock;
    }

    private EtfInfo etfInfo(String tsCode, String name) {
        EtfInfo etf = new EtfInfo();
        etf.setTsCode(tsCode);
        etf.setName(name);
        etf.setFullName(name + "全称");
        etf.setExchange("SSE");
        etf.setListStatus("L");
        etf.setEtfType("股票型");
        etf.setIndexCode("000300.SH");
        etf.setIndexName("沪深300");
        etf.setMgrName("华泰柏瑞基金");
        etf.setListDate(20120504L);
        return etf;
    }

    @Test
    public void getListedAssetInfo_stock_mapsLegacyFieldsAndSourceService() {
        service = newService();
        when(stockQueryService.findStockInfoByTsCode("000001.SZ"))
                .thenReturn(new ArrayList<>(List.of(stockInfo())));

        ListedAssetInfoResponse response = service.getListedAssetInfo(ListedAssetInfoRequest.newBuilder()
                .setTsCode("000001.SZ")
                .setAssetType("stock")
                .build());

        assertTrue(response.hasItem());
        ListedAssetInfoItem item = response.getItem();
        assertEquals("stock", item.getAssetType());
        assertEquals("000001.SZ", item.getTsCode());
        assertEquals("平安银行", item.getName());
        assertEquals("000001", item.getSymbol());
        assertEquals("domesticStockService", item.getSourceService());
        assertTrue(item.hasListDate());
        assertFalse(item.hasDelistDate());
    }

    @Test
    public void getListedAssetInfo_stock_usesDedicatedPositiveDelistDate() {
        service = newService();
        when(stockQueryService.findStockInfoByTsCode("000001.SZ"))
                .thenReturn(new ArrayList<>(List.of(stockInfo())));
        when(stockQueryService.getEarliestPositiveDelistDate("000001.SZ")).thenReturn(20200101L);

        ListedAssetInfoResponse response = service.getListedAssetInfo(ListedAssetInfoRequest.newBuilder()
                .setTsCode("000001.SZ")
                .setAssetType("stock")
                .build());

        assertEquals(20200101L, response.getItem().getDelistDate());
    }

    @Test
    public void getListedAssetInfo_etf_inferredByCodeWhenAssetTypeEmpty() {
        service = newService();
        when(etfQueryService.findEtfInfoByTsCode("510300.SH")).thenReturn(etfInfo("510300.SH", "沪深300ETF"));

        ListedAssetInfoResponse response = service.getListedAssetInfo(ListedAssetInfoRequest.newBuilder()
                .setTsCode("510300.SH")
                .build());

        assertTrue(response.hasItem());
        assertEquals("etf", response.getItem().getAssetType());
        assertEquals("华泰柏瑞基金", response.getItem().getManagerName());
        assertEquals("domesticListedAssetService", response.getItem().getSourceService());
    }

    @Test
    public void searchListedAssets_stockBranch_codeLikeQueryUsesTsCodeLikeLookup() {
        service = newService();
        when(stockQueryService.searchStockInfoByName("000001", 20))
                .thenReturn(new ArrayList<>(List.of(stockInfo())));
        when(stockQueryService.searchStockInfoByTsCodeLike("000001", 20))
                .thenReturn(new ArrayList<>(List.of(stockInfo())));

        ListedAssetSearchResponse response = service.searchListedAssets(ListedAssetSearchRequest.newBuilder()
                .setQuery("000001")
                .addAssetTypes("stock")
                .build());

        assertEquals(2, response.getItemsCount());
        verify(stockQueryService).searchStockInfoByName("000001", 20);
        verify(stockQueryService).searchStockInfoByTsCodeLike("000001", 20);
        verify(stockQueryService, never()).findStockInfoByTsCode("000001");
    }

    @Test
    public void searchListedAssets_stockBranch_mapsRowDelistWithoutDedicatedQuery() {
        service = newService();
        StockInfo listed = stockInfo();
        listed.setDelistDate(20200101L);
        when(stockQueryService.searchStockInfoByName("平安", 20))
                .thenReturn(new ArrayList<>(List.of(listed)));

        ListedAssetSearchResponse response = service.searchListedAssets(ListedAssetSearchRequest.newBuilder()
                .setQuery("平安")
                .addAssetTypes("stock")
                .build());

        assertEquals(1, response.getItemsCount());
        assertEquals(20200101L, response.getItems(0).getDelistDate());
        verify(stockQueryService, never()).getEarliestPositiveDelistDate(anyString());
    }

    @Test
    public void searchListedAssets_stockFillsLimit_etfBranchDoesNotAppend() {
        service = newService();
        List<StockInfo> stocks = new ArrayList<>();
        for (int i = 0; i < 20; i++) {
            stocks.add(stockInfo());
        }
        when(stockQueryService.searchStockInfoByName("510300", 20)).thenReturn(stocks);
        when(etfQueryService.searchEtfs("510300", 20))
                .thenReturn(new ArrayList<>(List.of(etfInfo("510300.SH", "沪深300ETF"))));

        ListedAssetSearchResponse response = service.searchListedAssets(ListedAssetSearchRequest.newBuilder()
                .setQuery("510300")
                .addAssetTypes("stock")
                .addAssetTypes("etf")
                .build());

        // 旧实现按响应总数与 limit 比较：股票已填满 20 条时 ETF 一条都不追加
        assertEquals(20, response.getItemsCount());
        assertFalse(response.getItemsList().stream()
                .anyMatch(item -> "510300.SH".equals(item.getTsCode())));
    }

    @Test
    public void searchListedAssets_stockBranch_plainKeywordSkipsExactLookup() {
        service = newService();
        when(stockQueryService.searchStockInfoByName("平安", 20))
                .thenReturn(new ArrayList<>(List.of(stockInfo())));

        ListedAssetSearchResponse response = service.searchListedAssets(ListedAssetSearchRequest.newBuilder()
                .setQuery("平安")
                .addAssetTypes("stock")
                .build());

        assertEquals(1, response.getItemsCount());
        verify(stockQueryService, never()).findStockInfoByTsCode(anyString());
    }

    @Test
    public void searchListedAssets_etfCodeLikeQuery_keepsExactAndIndexCodeSupplement() {
        service = newService();
        when(etfQueryService.searchEtfs("510300", 20)).thenReturn(new ArrayList<>());
        when(etfQueryService.findEtfInfoByTsCode("510300")).thenReturn(etfInfo("510300.SH", "沪深300ETF"));
        when(etfQueryService.searchEtfsByIndexCode("510300", 20)).thenReturn(new ArrayList<>());

        ListedAssetSearchResponse response = service.searchListedAssets(ListedAssetSearchRequest.newBuilder()
                .setQuery("510300")
                .addAssetTypes("etf")
                .build());

        // 引擎正常返回零条时不做关键字扫描，但疑似代码的精确等值补查与指数代码补查保留
        assertEquals(1, response.getItemsCount());
        assertEquals("510300.SH", response.getItems(0).getTsCode());
        assertEquals("etf", response.getItems(0).getAssetType());
        verify(etfQueryService).findEtfInfoByTsCode("510300");
        verify(etfQueryService).searchEtfsByIndexCode("510300", 20);
    }

    @Test
    public void searchListedAssets_etfKeywordQuery_usesDomainSearchOnly() {
        service = newService();
        when(etfQueryService.searchEtfs("白酒ETF", 20))
                .thenReturn(new ArrayList<>(List.of(etfInfo("512880.SH", "红利ETF"))));

        ListedAssetSearchResponse response = service.searchListedAssets(ListedAssetSearchRequest.newBuilder()
                .setQuery("白酒ETF")
                .addAssetTypes("etf")
                .build());

        assertEquals(1, response.getItemsCount());
        verify(etfQueryService, never()).findEtfInfoByTsCode(anyString());
        verify(etfQueryService, never()).searchEtfsByIndexCode(anyString(), anyInt());
    }

    @Test
    public void getListedAssetDaily_skeletonRow_doesNotThrowAndKeepsDefaults() {
        service = newService();
        StockDaily daily = new StockDaily();
        daily.setTsCode("000001.SZ");
        daily.setTradeDate(20240102L);
        // 四价与成交量为空（骨架行）
        when(stockQueryService.getStockDailyByTsCodeAndDateRange("000001.SZ", 20240101L, 20240131L))
                .thenReturn(new ArrayList<>(List.of(daily)));

        ListedAssetDailyResponse response = service.getListedAssetDaily(ListedAssetDailyRequest.newBuilder()
                .setTsCode("000001.SZ")
                .setAssetType("stock")
                .setStartDate(20240101L)
                .setEndDate(20240131L)
                .build());

        assertEquals(1, response.getItemsCount());
        ListedAssetDailyItem item = response.getItems(0);
        assertEquals("000001.SZ", item.getTsCode());
        assertEquals(20240102L, item.getTradeDate());
        assertEquals(0.0, item.getOpen(), 0.0);
        assertEquals(0.0, item.getHigh(), 0.0);
        assertEquals(0.0, item.getLow(), 0.0);
        assertEquals(0.0, item.getClose(), 0.0);
        assertFalse(item.hasPreClose());
        assertFalse(item.hasVol());
    }

    @Test
    public void getListedAssetAdjFactors_mapsRowsAndSkipsNulls() {
        service = newService();
        EtfAdjFactor row = new EtfAdjFactor();
        row.setTsCode("510300.SH");
        row.setTradeDate(20240102L);
        row.setAdjFactor(1.234);
        EtfAdjFactor emptyRow = new EtfAdjFactor();
        emptyRow.setTsCode("510300.SH");
        when(etfQueryService.getEtfAdjFactorsByTsCodeAndDateRange("510300.SH", 20240101L, 20240131L))
                .thenReturn(new ArrayList<>(List.of(row, emptyRow)));

        ListedAssetAdjFactorResponse response = service.getListedAssetAdjFactors(
                ListedAssetAdjFactorRequest.newBuilder()
                        .setTsCode("510300.SH")
                        .setStartDate(20240101L)
                        .setEndDate(20240131L)
                        .build());

        assertEquals(2, response.getItemsCount());
        assertEquals(1.234, response.getItems(0).getAdjFactor(), 0.000001);
        assertEquals(20240102L, response.getItems(0).getTradeDate());
        // 空值行保持 proto 默认 0，不抛空指针
        assertEquals(0.0, response.getItems(1).getAdjFactor(), 0.0);
        assertEquals(0L, response.getItems(1).getTradeDate());
    }

    @Test
    public void getListedAssetAdjFactors_cutoffDropsLaterRows() {
        service = newService();
        EtfAdjFactor visible = new EtfAdjFactor();
        visible.setTsCode("510300.SH");
        visible.setTradeDate(20240102L);
        visible.setAdjFactor(1.2);
        visible.setWrittenAt(java.time.LocalDateTime.of(2026, 1, 5, 14, 0, 0));
        EtfAdjFactor hidden = new EtfAdjFactor();
        hidden.setTsCode("510300.SH");
        hidden.setTradeDate(20240103L);
        hidden.setAdjFactor(1.3);
        hidden.setWrittenAt(java.time.LocalDateTime.of(2026, 1, 5, 16, 0, 0));
        when(etfQueryService.getEtfAdjFactorsByTsCodeAndDateRange("510300.SH", 20240101L, 20240131L))
                .thenReturn(new ArrayList<>(List.of(visible, hidden)));

        ListedAssetAdjFactorResponse response = service.getListedAssetAdjFactors(
                ListedAssetAdjFactorRequest.newBuilder()
                        .setTsCode("510300.SH")
                        .setStartDate(20240101L)
                        .setEndDate(20240131L)
                        .setDecisionTime("2026-01-05T15:00:00+08:00")
                        .build());

        assertEquals(1, response.getItemsCount());
        assertEquals(20240102L, response.getItems(0).getTradeDate());
        assertEquals("2026-01-05T14:00:00+08:00", response.getItems(0).getWrittenAt());
    }
}
