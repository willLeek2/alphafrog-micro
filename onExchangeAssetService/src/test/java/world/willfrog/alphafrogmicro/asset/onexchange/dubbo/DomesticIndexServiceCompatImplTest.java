package world.willfrog.alphafrogmicro.asset.onexchange.dubbo;

import org.junit.Test;
import world.willfrog.alphafrogmicro.asset.onexchange.query.IndexQueryService;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticIndexDailyByTsCodeAndDateRangeRequest;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticIndexDailyByTsCodeAndDateRangeResponse;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticIndexDailyItem;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticIndexInfoByTsCodeRequest;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticIndexInfoByTsCodeResponse;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticIndexInfoSimpleItem;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticIndexSearchRequest;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticIndexSearchResponse;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticIndexWeightByConCodeAndDateRangeRequest;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticIndexWeightByConCodeAndDateRangeResponse;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticIndexWeightByTsCodeAndDateRangeRequest;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticIndexWeightByTsCodeAndDateRangeResponse;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticIndexWeightItem;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticTradingDaysCountRequest;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticTradingDaysCountResponse;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticTradingDayStatusRequest;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticTradingDayStatusResponse;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.index.IndexDaily;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.index.IndexDailyBasic;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.index.IndexInfo;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.index.IndexWeight;

import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 旧契约 DomesticIndexService 8 个 RPC 的兼容映射测试。
 *
 * 重点：
 * - 指数全名 fullname 数据库可空，旧实现直接 setFullname(null) 会抛 NPE，这里必须转空串；
 * - 本次补齐的 getDomesticIndexDailyByTradeDate 有结果（旧请求类型没有独立交易日字段，取 startDate）。
 */
public class DomesticIndexServiceCompatImplTest {

    private final IndexQueryService indexQueryService = mock(IndexQueryService.class);
    private final DomesticIndexServiceCompatImpl service =
            new DomesticIndexServiceCompatImpl(indexQueryService);

    @Test
    public void getDomesticIndexInfoByTsCode_nullFullname_doesNotThrow() {
        IndexInfo indexInfo = new IndexInfo();
        indexInfo.setTsCode("000300.SH");
        indexInfo.setName("沪深300");
        indexInfo.setFullName(null);
        indexInfo.setMarket("SI");
        when(indexQueryService.findIndexInfoByTsCode("000300.SH")).thenReturn(indexInfo);

        DomesticIndexInfoByTsCodeResponse response = service.getDomesticIndexInfoByTsCode(
                DomesticIndexInfoByTsCodeRequest.newBuilder().setTsCode("000300.SH").build());

        assertTrue(response.hasItem());
        assertEquals("000300.SH", response.getItem().getTsCode());
        assertEquals("沪深300", response.getItem().getName());
        assertEquals("", response.getItem().getFullname());
        assertFalse(response.getItem().hasPublisher());
    }

    @Test
    public void getDomesticIndexInfoByTsCode_notFound_returnsEmptyResponse() {
        when(indexQueryService.findIndexInfoByTsCode("999999.SH")).thenReturn(null);

        DomesticIndexInfoByTsCodeResponse response = service.getDomesticIndexInfoByTsCode(
                DomesticIndexInfoByTsCodeRequest.newBuilder().setTsCode("999999.SH").build());

        assertFalse(response.hasItem());
    }

    @Test
    public void searchDomesticIndex_mapsItems() {
        IndexInfo indexInfo = new IndexInfo();
        indexInfo.setTsCode("000300.SH");
        indexInfo.setName("沪深300");
        indexInfo.setFullName(null);
        indexInfo.setMarket("SI");
        indexInfo.setHasDaily(1);
        when(indexQueryService.searchIndices("沪深300", 200, false)).thenReturn(List.of(indexInfo));

        DomesticIndexSearchResponse response = service.searchDomesticIndex(
                DomesticIndexSearchRequest.newBuilder().setQuery("沪深300").build());

        assertEquals(1, response.getItemsCount());
        DomesticIndexInfoSimpleItem item = response.getItems(0);
        assertEquals("000300.SH", item.getTsCode());
        assertEquals("", item.getFullname());
        assertEquals(1, item.getHasDaily());
    }

    @Test
    public void getDomesticIndexDailyByTsCodeAndDateRange_mapsMissingFieldsAndCompleteness() {
        IndexDaily daily = new IndexDaily();
        daily.setTsCode("000300.SH");
        daily.setTradeDate(20240102L);
        daily.setClose(null);
        daily.setOpen(10.5);
        when(indexQueryService.getIndexDailyByTsCodeAndDateRange("000300.SH", 20240101L, 20240131L))
                .thenReturn(List.of(daily));
        when(indexQueryService.getIndexCompleteness("000300.SH", 20240101L, 20240131L))
                .thenReturn(new IndexQueryService.IndexCompleteness(
                        false, 2, 1, 1, List.of(20240103L), false));

        DomesticIndexDailyByTsCodeAndDateRangeResponse response =
                service.getDomesticIndexDailyByTsCodeAndDateRange(
                        DomesticIndexDailyByTsCodeAndDateRangeRequest.newBuilder()
                                .setTsCode("000300.SH")
                                .setStartDate(20240101L)
                                .setEndDate(20240131L)
                                .build());

        assertEquals(1, response.getItemsCount());
        DomesticIndexDailyItem item = response.getItems(0);
        // 旧 proto 的 close 非 optional，数据库 null 时保持默认 0 并记入 missingFields
        assertEquals(0.0, item.getClose(), 0.0);
        assertTrue(item.getMissingFieldsList().contains("close"));
        assertTrue(item.hasOpen());
        assertEquals(10.5, item.getOpen(), 0.0);
        assertFalse(response.getComplete());
        assertEquals(2, response.getExpectedTradingDays());
        assertEquals(1, response.getActualTradingDays());
        assertEquals(1, response.getMissingCount());
        assertEquals(List.of(20240103L), response.getMissingDatesList());
    }

    @Test
    public void getDomesticIndexDailyByTradeDate_returnsItems() {
        IndexDaily daily = new IndexDaily();
        daily.setTsCode("000300.SH");
        daily.setTradeDate(20240102L);
        daily.setClose(10.5);
        when(indexQueryService.getIndexDailyByTradeDate(20240102L)).thenReturn(List.of(daily));

        DomesticIndexDailyByTsCodeAndDateRangeResponse response =
                service.getDomesticIndexDailyByTradeDate(
                        // 旧请求没有独立交易日字段，按约定取 startDate
                        DomesticIndexDailyByTsCodeAndDateRangeRequest.newBuilder()
                                .setStartDate(20240102L)
                                .setEndDate(20240131L)
                                .build());

        assertEquals(1, response.getItemsCount());
        assertEquals("000300.SH", response.getItems(0).getTsCode());
        assertEquals(20240102L, response.getItems(0).getTradeDate());
        verify(indexQueryService).getIndexDailyByTradeDate(20240102L);
    }

    @Test
    public void getTradingDaysCountByDateRange_mapsCount() {
        when(indexQueryService.getTradingDaysCountByDateRange("SSE", 20240101L, 20240131L))
                .thenReturn(new IndexQueryService.TradingDaysCount(
                        "SSE", 20240101L, 20240131L, 20, 20240102L, 20240131L));

        DomesticTradingDaysCountResponse response = service.getTradingDaysCountByDateRange(
                DomesticTradingDaysCountRequest.newBuilder()
                        .setExchange("SSE").setStartDate(20240101L).setEndDate(20240131L).build());

        assertEquals("SSE", response.getExchange());
        assertEquals(20, response.getTradingDaysCount());
        assertEquals(20240102L, response.getFirstTradingDate());
        assertEquals(20240131L, response.getLastTradingDate());
    }

    @Test
    public void isTradingDay_mapsStatus() {
        when(indexQueryService.isTradingDay("", 20240102L))
                .thenReturn(new IndexQueryService.TradingDayStatus("SSE", 20240102L, true, false));

        DomesticTradingDayStatusResponse response = service.isTradingDay(
                DomesticTradingDayStatusRequest.newBuilder().setDate(20240102L).build());

        assertEquals("SSE", response.getExchange());
        assertEquals(20240102L, response.getDate());
        assertFalse(response.getTradingDay());
        assertTrue(response.getCalendarRecordFound());
    }

    @Test
    public void getDomesticIndexWeightByTsCodeAndDateRange_nullWeight_keepsDefaultZero() {
        IndexWeight weight = new IndexWeight();
        weight.setIndexCode("000300.SH");
        weight.setConCode("600000.SH");
        when(indexQueryService.getIndexWeightsByTsCodeAndDateRange("000300.SH", 20240101L, 20240131L))
                .thenReturn(List.of(weight));

        DomesticIndexWeightByTsCodeAndDateRangeResponse response =
                service.getDomesticIndexWeightByTsCodeAndDateRange(
                        DomesticIndexWeightByTsCodeAndDateRangeRequest.newBuilder()
                                .setTsCode("000300.SH")
                                .setStartDate(20240101L)
                                .setEndDate(20240131L)
                                .build());

        assertEquals(1, response.getItemsCount());
        DomesticIndexWeightItem item = response.getItems(0);
        assertEquals("600000.SH", item.getConCode());
        assertEquals(0L, item.getTradeDate());
        assertEquals(0.0, item.getWeight(), 0.0);
    }

    @Test
    public void getDomesticIndexWeightByConCodeAndDateRange_mapsItems() {
        IndexWeight weight = new IndexWeight();
        weight.setIndexCode("000300.SH");
        weight.setConCode("600000.SH");
        weight.setTradeDate(20240102L);
        weight.setWeight(1.25);
        when(indexQueryService.getIndexWeightsByConCodeAndDateRange("600000.SH", 20240101L, 20240131L))
                .thenReturn(List.of(weight));

        DomesticIndexWeightByConCodeAndDateRangeResponse response =
                service.getDomesticIndexWeightByConCodeAndDateRange(
                        DomesticIndexWeightByConCodeAndDateRangeRequest.newBuilder()
                                .setConCode("600000.SH")
                                .setStartDate(20240101L)
                                .setEndDate(20240131L)
                                .build());

        assertEquals(1, response.getItemsCount());
        assertEquals("000300.SH", response.getItems(0).getIndexCode());
        assertEquals(20240102L, response.getItems(0).getTradeDate());
        assertEquals(1.25, response.getItems(0).getWeight(), 0.0);
    }

    @Test
    public void getDomesticIndexDailyByTsCodeAndDateRange_includesValuationColumns() {
        IndexDaily daily = new IndexDaily();
        daily.setTsCode("000300.SH");
        daily.setTradeDate(20240102L);
        daily.setClose(10.5);
        IndexDailyBasic basic = new IndexDailyBasic();
        basic.setTradeDate(20240102L);
        basic.setPeTtm(12.3);
        basic.setPb(1.5);
        when(indexQueryService.getIndexDailyByTsCodeAndDateRange("000300.SH", 20240101L, 20240131L))
                .thenReturn(List.of(daily));
        when(indexQueryService.getIndexDailyBasicsByTsCodeAndDateRange("000300.SH", 20240101L, 20240131L))
                .thenReturn(List.of(basic));
        when(indexQueryService.getIndexCompleteness("000300.SH", 20240101L, 20240131L))
                .thenReturn(new IndexQueryService.IndexCompleteness(
                        true, 1, 1, 0, List.of(), false));

        DomesticIndexDailyByTsCodeAndDateRangeResponse response =
                service.getDomesticIndexDailyByTsCodeAndDateRange(
                        DomesticIndexDailyByTsCodeAndDateRangeRequest.newBuilder()
                                .setTsCode("000300.SH")
                                .setStartDate(20240101L)
                                .setEndDate(20240131L)
                                .addIncludeColumns("pe_ttm")
                                .addIncludeColumns("pb")
                                .build());

        DomesticIndexDailyItem item = response.getItems(0);
        assertTrue(item.hasPeTtm());
        assertEquals(12.3, item.getPeTtm(), 0.0);
        assertTrue(item.hasPb());
        assertEquals(1.5, item.getPb(), 0.0);
        assertTrue(response.getComplete());
    }
}
