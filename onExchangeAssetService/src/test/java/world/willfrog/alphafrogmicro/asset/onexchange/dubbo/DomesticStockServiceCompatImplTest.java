package world.willfrog.alphafrogmicro.asset.onexchange.dubbo;

import org.junit.Test;
import world.willfrog.alphafrogmicro.asset.onexchange.query.StockQueryService;
import world.willfrog.alphafrogmicro.common.utils.DateConvertUtils;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticStockDailyByTradeDateRequest;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticStockDailyByTradeDateResponse;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticStockDailyByTsCodeAndDateRangeRequest;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticStockDailyByTsCodeAndDateRangeResponse;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticStockDailyItem;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticStockFinancialQueryRequest;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticStockInfoByTsCodeRequest;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticStockInfoByTsCodeResponse;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticStockIncomeQueryResponse;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticStockSearchESRequest;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticStockSearchESResponse;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticStockSearchRequest;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticStockSearchResponse;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticStockTsCodeRequest;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticStockTsCodeResponse;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.stock.StockDaily;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.stock.StockIncome;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.stock.StockInfo;

import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 旧契约兼容实现的关键语义：
 * 1. 完整信息接口字段一一对应；
 * 2. 日线行情列可空（估值/复权骨架行）时不再抛空指针、空字段保持 proto 默认值 0；
 * 3. 交易日查询返回 null 列表时返回空响应；
 * 4. 搜索沿用旧实现固定 20 条。
 */
public class DomesticStockServiceCompatImplTest {

    private StockInfo fullStock() {
        StockInfo stockInfo = new StockInfo();
        stockInfo.setTsCode("600519.SH");
        stockInfo.setSymbol("600519");
        stockInfo.setName("贵州茅台");
        stockInfo.setArea("贵州");
        stockInfo.setIndustry("白酒");
        stockInfo.setFullName("贵州茅台酒股份有限公司");
        stockInfo.setEnName("Kweichow Moutai");
        stockInfo.setCnspell("GZMT");
        stockInfo.setMarket("主板");
        stockInfo.setExchange("上海证券交易所");
        stockInfo.setCurrType("CNY");
        stockInfo.setListStatus("L");
        stockInfo.setListDate(20010827L);
        stockInfo.setDelistDate(20991231L);
        stockInfo.setIsHs("H");
        stockInfo.setActName("贵州省国资委");
        stockInfo.setActEntType("地方国企");
        return stockInfo;
    }

    @Test
    public void getStockInfoByTsCode_mapsAllFieldsOneToOne() {
        StockQueryService stockQueryService = mock(StockQueryService.class);
        when(stockQueryService.findStockInfoByTsCode("600519.SH")).thenReturn(List.of(fullStock()));
        when(stockQueryService.getEarliestPositiveDelistDate("600519.SH")).thenReturn(20991231L);
        DomesticStockServiceCompatImpl impl = new DomesticStockServiceCompatImpl(stockQueryService);

        DomesticStockInfoByTsCodeResponse response = impl.getStockInfoByTsCode(
                DomesticStockInfoByTsCodeRequest.newBuilder().setTsCode("600519.SH").build());

        assertTrue(response.hasItem());
        assertEquals("600519.SH", response.getItem().getTsCode());
        assertEquals("600519", response.getItem().getSymbol());
        assertEquals("贵州茅台", response.getItem().getName());
        assertEquals(-1L, response.getItem().getStockInfoId());
        // 地区、行业、市场、交易所与数据来源一一对应，不交叉赋值
        assertEquals("贵州", response.getItem().getArea());
        assertEquals("白酒", response.getItem().getIndustry());
        assertEquals("主板", response.getItem().getMarket());
        assertEquals("上海证券交易所", response.getItem().getExchange());
        assertEquals("贵州茅台酒股份有限公司", response.getItem().getFullName());
        assertEquals("Kweichow Moutai", response.getItem().getEnName());
        assertEquals("GZMT", response.getItem().getCnspell());
        assertEquals("CNY", response.getItem().getCurrType());
        assertEquals("L", response.getItem().getListStatus());
        assertEquals(20010827L, response.getItem().getListDate());
        assertEquals(20991231L, response.getItem().getDelistDate());
        assertEquals("H", response.getItem().getIsHs());
        assertEquals("贵州省国资委", response.getItem().getActName());
        assertEquals("地方国企", response.getItem().getActEntType());
    }

    @Test
    public void getStockInfoByTsCode_zeroDelistDate_omitsField() {
        StockQueryService stockQueryService = mock(StockQueryService.class);
        StockInfo stockInfo = fullStock();
        stockInfo.setDelistDate(0L);
        when(stockQueryService.findStockInfoByTsCode("600519.SH")).thenReturn(List.of(stockInfo));
        when(stockQueryService.getEarliestPositiveDelistDate("600519.SH")).thenReturn(null);
        DomesticStockServiceCompatImpl impl = new DomesticStockServiceCompatImpl(stockQueryService);

        DomesticStockInfoByTsCodeResponse response = impl.getStockInfoByTsCode(
                DomesticStockInfoByTsCodeRequest.newBuilder().setTsCode("600519.SH").build());

        assertTrue(response.hasItem());
        assertFalse(response.getItem().hasDelistDate());
    }

    @Test
    public void getStockInfoByTsCode_noResidualValuesWhenMarketExchangeNull() {
        StockInfo stockInfo = fullStock();
        stockInfo.setMarket(null);
        stockInfo.setExchange(null);
        StockQueryService stockQueryService = mock(StockQueryService.class);
        when(stockQueryService.findStockInfoByTsCode("600519.SH")).thenReturn(List.of(stockInfo));
        DomesticStockServiceCompatImpl impl = new DomesticStockServiceCompatImpl(stockQueryService);

        DomesticStockInfoByTsCodeResponse response = impl.getStockInfoByTsCode(
                DomesticStockInfoByTsCodeRequest.newBuilder().setTsCode("600519.SH").build());

        assertEquals("", response.getItem().getMarket());
        assertEquals("", response.getItem().getExchange());
        assertEquals("贵州", response.getItem().getArea());
        assertEquals("白酒", response.getItem().getIndustry());
    }

    @Test
    public void getStockInfoByTsCode_notFound_returnsEmptyResponse() {
        StockQueryService stockQueryService = mock(StockQueryService.class);
        when(stockQueryService.findStockInfoByTsCode("000001")).thenReturn(List.of());
        DomesticStockServiceCompatImpl impl = new DomesticStockServiceCompatImpl(stockQueryService);

        DomesticStockInfoByTsCodeResponse response = impl.getStockInfoByTsCode(
                DomesticStockInfoByTsCodeRequest.newBuilder().setTsCode("000001").build());

        assertFalse(response.hasItem());
    }

    @Test
    public void getStockDailyByTsCodeAndDateRange_allNullQuoteFields_keepsProtoDefaults() {
        StockDaily skeletonRow = new StockDaily();
        skeletonRow.setTsCode("600519.SH");
        // 四价与成交量、成交额、涨跌幅全部为空（数据库占位骨架行），只有复权因子与估值两列有值
        skeletonRow.setAdjFactor(1.234);
        skeletonRow.setValuation("{\"pe\":30.5}");
        skeletonRow.setShareTurnover("{\"turnover_rate\":1.1}");
        StockQueryService stockQueryService = mock(StockQueryService.class);
        when(stockQueryService.getStockDailyByTsCodeAndDateRange("600519.SH", 1000L, 2000L))
                .thenReturn(List.of(skeletonRow));
        DomesticStockServiceCompatImpl impl = new DomesticStockServiceCompatImpl(stockQueryService);

        DomesticStockDailyByTsCodeAndDateRangeResponse response = impl.getStockDailyByTsCodeAndDateRange(
                DomesticStockDailyByTsCodeAndDateRangeRequest.newBuilder()
                        .setTsCode("600519.SH")
                        .setStartDate(1000L)
                        .setEndDate(2000L)
                        .addIncludeColumns("adj_factor")
                        .addIncludeColumns("valuation")
                        .addIncludeColumns("share_turnover")
                        .build());

        assertEquals(1, response.getItemsCount());
        DomesticStockDailyItem item = response.getItems(0);
        // 空行情列跳过赋值，保持 proto 默认 0，不能抛空指针
        assertEquals(0.0, item.getClose(), 0.0);
        assertEquals(0.0, item.getOpen(), 0.0);
        assertEquals(0.0, item.getHigh(), 0.0);
        assertEquals(0.0, item.getLow(), 0.0);
        assertEquals(0.0, item.getPreClose(), 0.0);
        assertEquals(0.0, item.getChange(), 0.0);
        assertEquals(0.0, item.getPctChg(), 0.0);
        assertEquals(0.0, item.getVol(), 0.0);
        assertEquals(0.0, item.getAmount(), 0.0);
        assertEquals(0L, item.getTradeDate());
        assertEquals("600519.SH", item.getTsCode());
        // 估值与复权因子保留
        assertTrue(item.hasAdjFactor());
        assertEquals(1.234, item.getAdjFactor(), 1e-9);
        assertEquals("{\"pe\":30.5}", item.getValuation());
        assertEquals("{\"turnover_rate\":1.1}", item.getShareTurnover());
    }

    @Test
    public void getStockDailyByTsCodeAndDateRange_columnsNotRequested_notSet() {
        StockDaily row = new StockDaily();
        row.setTsCode("600519.SH");
        row.setTradeDate(1700000000000L);
        row.setClose(1700.0);
        row.setAdjFactor(1.234);
        row.setValuation("{\"pe\":30.5}");
        StockQueryService stockQueryService = mock(StockQueryService.class);
        when(stockQueryService.getStockDailyByTsCodeAndDateRange("600519.SH", 1000L, 2000L))
                .thenReturn(List.of(row));
        DomesticStockServiceCompatImpl impl = new DomesticStockServiceCompatImpl(stockQueryService);

        DomesticStockDailyByTsCodeAndDateRangeResponse response = impl.getStockDailyByTsCodeAndDateRange(
                DomesticStockDailyByTsCodeAndDateRangeRequest.newBuilder()
                        .setTsCode("600519.SH")
                        .setStartDate(1000L)
                        .setEndDate(2000L)
                        .build());

        DomesticStockDailyItem item = response.getItems(0);
        assertEquals(1700.0, item.getClose(), 0.0);
        assertEquals(1700000000000L, item.getTradeDate());
        assertFalse(item.hasAdjFactor());
        assertEquals("", item.getValuation());
        assertEquals("", item.getShareTurnover());
    }

    @Test
    public void getStockDailyByTradeDate_nullList_returnsEmptyResponse() {
        StockQueryService stockQueryService = mock(StockQueryService.class);
        when(stockQueryService.getStockDailyByTradeDate(20240101L)).thenReturn(null);
        DomesticStockServiceCompatImpl impl = new DomesticStockServiceCompatImpl(stockQueryService);

        DomesticStockDailyByTradeDateResponse response = impl.getStockDailyByTradeDate(
                DomesticStockDailyByTradeDateRequest.newBuilder().setTradeDate(20240101L).build());

        assertEquals(0, response.getItemsCount());
    }

    @Test
    public void searchStock_usesLegacyLimitsMeiliTwentyDbTen() {
        StockQueryService stockQueryService = mock(StockQueryService.class);
        when(stockQueryService.searchStocks("茅台", 20, 10)).thenReturn(List.of(fullStock()));
        DomesticStockServiceCompatImpl impl = new DomesticStockServiceCompatImpl(stockQueryService);

        DomesticStockSearchResponse response = impl.searchStock(
                DomesticStockSearchRequest.newBuilder().setQuery("茅台").build());

        assertEquals(1, response.getItemsCount());
        assertEquals("600519.SH", response.getItems(0).getTsCode());
        assertEquals("贵州", response.getItems(0).getArea());
        verify(stockQueryService).searchStocks("茅台", 20, 10);
    }

    @Test
    public void searchStockES_usesLegacyLimitsTwentyForBoth() {
        StockQueryService stockQueryService = mock(StockQueryService.class);
        when(stockQueryService.searchStocks("茅台", 20, 20)).thenReturn(List.of(fullStock()));
        DomesticStockServiceCompatImpl impl = new DomesticStockServiceCompatImpl(stockQueryService);

        DomesticStockSearchESResponse response = impl.searchStockES(
                DomesticStockSearchESRequest.newBuilder().setQuery("茅台").build());

        assertEquals(1, response.getItemsCount());
        assertEquals("600519.SH", response.getItems(0).getTsCode());
        verify(stockQueryService).searchStocks("茅台", 20, 20);
    }

    @Test
    public void getStockTsCode_mapsCodeList() {
        StockQueryService stockQueryService = mock(StockQueryService.class);
        when(stockQueryService.listStockTsCodes(0, 2)).thenReturn(List.of("000001.SZ", "600519.SH"));
        DomesticStockServiceCompatImpl impl = new DomesticStockServiceCompatImpl(stockQueryService);

        DomesticStockTsCodeResponse response = impl.getStockTsCode(
                DomesticStockTsCodeRequest.newBuilder().setOffset(0).setLimit(2).build());

        assertEquals(2, response.getTsCodesCount());
        assertEquals("000001.SZ", response.getTsCodes(0));
        assertEquals("600519.SH", response.getTsCodes(1));
    }

    @Test
    public void queryStockIncome_nullNumericFields_skippedAsProtoDefaults() {
        long endDate = DateConvertUtils.convertDateStrToLong("20231231", "yyyyMMdd");
        StockIncome row = new StockIncome();
        row.setTsCode("600519.SH");
        row.setEndDate(endDate);
        row.setReportType("1");
        row.setRevenue(100.5);
        // totalRevenue / nIncome 等保持 null
        StockQueryService stockQueryService = mock(StockQueryService.class);
        when(stockQueryService.queryStockIncome(
                eq("600519.SH"),
                eq(DateConvertUtils.convertDateStrToLong("20220101", "yyyyMMdd")),
                eq(DateConvertUtils.convertDateStrToLong("20231231", "yyyyMMdd"))))
                .thenReturn(List.of(row));
        DomesticStockServiceCompatImpl impl = new DomesticStockServiceCompatImpl(stockQueryService);

        DomesticStockIncomeQueryResponse response = impl.queryStockIncome(
                DomesticStockFinancialQueryRequest.newBuilder()
                        .setTsCode("600519.SH")
                        .setStartPeriod("20220101")
                        .setEndPeriod("20231231")
                        .build());

        assertEquals(1, response.getItemsCount());
        assertEquals("600519.SH", response.getItems(0).getTsCode());
        assertEquals(DateConvertUtils.convertTimestampToString(endDate, "yyyyMMdd"),
                response.getItems(0).getEndDate());
        assertEquals("1", response.getItems(0).getReportType());
        assertEquals(100.5, response.getItems(0).getRevenue(), 0.0);
        // null 数值保持 proto 默认 0，不抛空指针
        assertEquals(0.0, response.getItems(0).getTotalRevenue(), 0.0);
        assertEquals(0.0, response.getItems(0).getNIncome(), 0.0);
        assertEquals(0.0, response.getItems(0).getRdExp(), 0.0);
    }
}
