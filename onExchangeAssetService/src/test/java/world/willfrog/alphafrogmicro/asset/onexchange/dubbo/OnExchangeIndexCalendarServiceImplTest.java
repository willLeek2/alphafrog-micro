package world.willfrog.alphafrogmicro.asset.onexchange.dubbo;

import org.junit.Test;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.CalendarTradingDaysCountRequest;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.CalendarTradingDaysCountResponse;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.CalendarTradingDayStatusRequest;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.CalendarTradingDayStatusResponse;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.IndexDailyByTradeDateRequest;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.IndexDailyByTradeDateResponse;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.IndexDailyByTsCodeAndDateRangeRequest;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.IndexDailyByTsCodeAndDateRangeResponse;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.IndexDailyItem;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.IndexInfoRequest;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.IndexInfoResponse;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.IndexSearchItem;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.IndexSearchRequest;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.IndexSearchResponse;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.IndexWeightByConCodeAndDateRangeRequest;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.IndexWeightByConCodeAndDateRangeResponse;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.IndexWeightByTsCodeAndDateRangeRequest;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.IndexWeightByTsCodeAndDateRangeResponse;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.IndexWeightItem;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.StockSwIndustryInfoItem;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.StockSwIndustryInfoRequest;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.StockSwIndustryInfoResponse;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.SwIndustryMemberItem;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.SwIndustryMembersRequest;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.SwIndustryMembersResponse;
import world.willfrog.alphafrogmicro.asset.onexchange.query.IndexQueryService;
import world.willfrog.alphafrogmicro.common.utils.AvailabilityCutoff;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.index.IndexDaily;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.index.IndexDailyBasic;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.index.IndexInfo;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.index.IndexWeight;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.index.SwIndustryMember;

import java.time.LocalDateTime;
import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 新契约 OnExchangeIndexCalendarService 10 个 RPC 的 proto 映射测试。
 *
 * 领域服务用 mock 替代，只验证「数据库实体/可空字段 -> proto 字段」的映射规则：
 * optional 字段有值才 set，非 optional 字符串 null 转空串，列表与计数原样透传。
 */
public class OnExchangeIndexCalendarServiceImplTest {

    private final IndexQueryService indexQueryService = mock(IndexQueryService.class);
    private final OnExchangeIndexCalendarServiceImpl service =
            new OnExchangeIndexCalendarServiceImpl(indexQueryService);

    @Test
    public void getIndexInfo_nullFullname_mapsToEmptyString() {
        IndexInfo indexInfo = indexInfo();
        indexInfo.setFullName(null);
        when(indexQueryService.findIndexInfoByTsCode("000300.SH")).thenReturn(indexInfo);

        IndexInfoResponse response = service.getIndexInfo(
                IndexInfoRequest.newBuilder().setTsCode("000300.SH").build());

        assertTrue(response.hasItem());
        assertEquals("000300.SH", response.getItem().getTsCode());
        // fullname 数据库可空，proto 非 optional：null 转空串，不能抛 NPE
        assertEquals("", response.getItem().getFullname());
        assertEquals(20240101L, response.getItem().getBaseDate());
        assertFalse(response.getItem().hasExpDate());
    }

    @Test
    public void getIndexInfo_notFound_returnsEmptyResponse() {
        when(indexQueryService.findIndexInfoByTsCode("999999.SH")).thenReturn(null);

        IndexInfoResponse response = service.getIndexInfo(
                IndexInfoRequest.newBuilder().setTsCode("999999.SH").build());

        assertFalse(response.hasItem());
    }

    @Test
    public void searchIndices_mapsRawTsCodeAndHasDaily() {
        IndexInfo indexInfo = indexInfo();
        when(indexQueryService.searchIndices("沪深300", 200, false)).thenReturn(List.of(indexInfo));

        IndexSearchResponse response = service.searchIndices(
                IndexSearchRequest.newBuilder().setQuery("沪深300").build());

        assertEquals(1, response.getItemsCount());
        IndexSearchItem item = response.getItems(0);
        assertEquals("000300.SH", item.getTsCode());
        assertEquals("沪深300", item.getName());
        assertEquals(1, item.getHasDaily());
        verify(indexQueryService).searchIndices("沪深300", 200, false);
    }

    @Test
    public void searchIndices_includeNoQuote_forwardsFlag() {
        when(indexQueryService.searchIndices("消费", 200, true)).thenReturn(List.of());

        service.searchIndices(IndexSearchRequest.newBuilder()
                .setQuery("消费")
                .setIncludeNoQuoteIndices(true)
                .build());

        verify(indexQueryService).searchIndices("消费", 200, true);
    }

    @Test
    public void getIndexDailyByTsCodeAndDateRange_mapsOptionalFieldsAndCompleteness() {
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

        IndexDailyByTsCodeAndDateRangeResponse response = service.getIndexDailyByTsCodeAndDateRange(
                IndexDailyByTsCodeAndDateRangeRequest.newBuilder()
                        .setTsCode("000300.SH")
                        .setStartDate(20240101L)
                        .setEndDate(20240131L)
                        .build());

        assertEquals(1, response.getItemsCount());
        IndexDailyItem item = response.getItems(0);
        assertFalse(item.hasClose());
        assertTrue(item.hasOpen());
        assertEquals(10.5, item.getOpen(), 0.0);
        assertTrue(item.getMissingFieldsList().contains("close"));
        assertFalse(response.getComplete());
        assertEquals(2, response.getExpectedTradingDays());
        assertEquals(1, response.getActualTradingDays());
        assertEquals(1, response.getMissingCount());
        assertEquals(List.of(20240103L), response.getMissingDatesList());
        assertFalse(response.getUpstreamGap());
    }

    @Test
    public void getIndexDailyByTsCodeAndDateRange_includesValuationColumns() {
        IndexDaily daily = new IndexDaily();
        daily.setTsCode("000300.SH");
        daily.setTradeDate(20240102L);
        daily.setClose(10.5);
        IndexDailyBasic basic = new IndexDailyBasic();
        basic.setTsCode("000300.SH");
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

        IndexDailyByTsCodeAndDateRangeResponse response = service.getIndexDailyByTsCodeAndDateRange(
                IndexDailyByTsCodeAndDateRangeRequest.newBuilder()
                        .setTsCode("000300.SH")
                        .setStartDate(20240101L)
                        .setEndDate(20240131L)
                        .addIncludeColumns("pe_ttm")
                        .addIncludeColumns("pb")
                        .build());

        IndexDailyItem item = response.getItems(0);
        assertTrue(item.hasPeTtm());
        assertEquals(12.3, item.getPeTtm(), 0.0);
        assertTrue(item.hasPb());
        assertEquals(1.5, item.getPb(), 0.0);
        assertTrue(response.getComplete());
        assertEquals(0, response.getMissingCount());
    }

    @Test
    public void getIndexDailyByTradeDate_withData_returnsItems() {
        IndexDaily first = new IndexDaily();
        first.setTsCode("000300.SH");
        first.setTradeDate(20240102L);
        first.setClose(10.5);
        IndexDaily second = new IndexDaily();
        second.setTsCode("000001.SH");
        second.setTradeDate(20240102L);
        second.setClose(20.5);
        when(indexQueryService.getIndexDailyByTradeDate(20240102L)).thenReturn(List.of(first, second));

        IndexDailyByTradeDateResponse response = service.getIndexDailyByTradeDate(
                IndexDailyByTradeDateRequest.newBuilder().setTradeDate(20240102L).build());

        assertEquals(2, response.getItemsCount());
        assertEquals("000300.SH", response.getItems(0).getTsCode());
        assertEquals(10.5, response.getItems(0).getClose(), 0.0);
        assertEquals("000001.SH", response.getItems(1).getTsCode());
    }

    @Test
    public void getIndexDailyByTradeDate_emptyList_returnsEmptyResponse() {
        when(indexQueryService.getIndexDailyByTradeDate(20240103L)).thenReturn(List.of());

        IndexDailyByTradeDateResponse response = service.getIndexDailyByTradeDate(
                IndexDailyByTradeDateRequest.newBuilder().setTradeDate(20240103L).build());

        assertEquals(0, response.getItemsCount());
    }

    @Test
    public void getIndexDailyByTradeDate_appliesOffsetAndLimit() {
        IndexDaily first = daily("000300.SH", 20240102L, 10.5);
        IndexDaily second = daily("000001.SH", 20240102L, 20.5);
        IndexDaily third = daily("399001.SZ", 20240102L, 30.5);
        when(indexQueryService.getIndexDailyByTradeDate(20240102L))
                .thenReturn(List.of(first, second, third));

        IndexDailyByTradeDateResponse response = service.getIndexDailyByTradeDate(
                IndexDailyByTradeDateRequest.newBuilder()
                        .setTradeDate(20240102L).setOffset(1).setLimit(1).build());

        assertEquals(1, response.getItemsCount());
        assertEquals("000001.SH", response.getItems(0).getTsCode());
    }

    @Test
    public void getIndexWeightByTsCodeAndDateRange_mapsOptionalWeightFields() {
        IndexWeight complete = new IndexWeight();
        complete.setIndexCode("000300.SH");
        complete.setConCode("600000.SH");
        complete.setTradeDate(20240102L);
        complete.setWeight(1.25);
        IndexWeight empty = new IndexWeight();
        empty.setIndexCode("000300.SH");
        empty.setConCode("600001.SH");
        when(indexQueryService.getIndexWeightsByTsCodeAndDateRange("000300.SH", 20240101L, 20240131L))
                .thenReturn(List.of(complete, empty));

        IndexWeightByTsCodeAndDateRangeResponse response = service.getIndexWeightByTsCodeAndDateRange(
                IndexWeightByTsCodeAndDateRangeRequest.newBuilder()
                        .setTsCode("000300.SH").setStartDate(20240101L).setEndDate(20240131L).build());

        assertEquals(2, response.getItemsCount());
        IndexWeightItem item = response.getItems(0);
        assertTrue(item.hasTradeDate());
        assertEquals(20240102L, item.getTradeDate());
        assertTrue(item.hasWeight());
        assertEquals(1.25, item.getWeight(), 0.0);
        assertFalse(response.getItems(1).hasTradeDate());
        assertFalse(response.getItems(1).hasWeight());
    }

    @Test
    public void getIndexWeightByConCodeAndDateRange_mapsItems() {
        IndexWeight weight = new IndexWeight();
        weight.setIndexCode("000300.SH");
        weight.setConCode("600000.SH");
        weight.setTradeDate(20240102L);
        weight.setWeight(1.25);
        when(indexQueryService.getIndexWeightsByConCodeAndDateRange("600000.SH", 20240101L, 20240131L))
                .thenReturn(List.of(weight));

        IndexWeightByConCodeAndDateRangeResponse response = service.getIndexWeightByConCodeAndDateRange(
                IndexWeightByConCodeAndDateRangeRequest.newBuilder()
                        .setConCode("600000.SH").setStartDate(20240101L).setEndDate(20240131L).build());

        assertEquals(1, response.getItemsCount());
        assertEquals("000300.SH", response.getItems(0).getIndexCode());
        assertEquals("600000.SH", response.getItems(0).getConCode());
    }

    @Test
    public void isTradingDay_mapsStatus() {
        when(indexQueryService.isTradingDay("SSE", 20240102L))
                .thenReturn(new IndexQueryService.TradingDayStatus("SSE", 20240102L, true, true));

        CalendarTradingDayStatusResponse response = service.isTradingDay(
                CalendarTradingDayStatusRequest.newBuilder()
                        .setExchange("SSE").setDate(20240102L).build());

        assertEquals("SSE", response.getExchange());
        assertEquals(20240102L, response.getDate());
        assertTrue(response.getTradingDay());
        assertTrue(response.getCalendarRecordFound());
    }

    @Test
    public void getTradingDaysCountByDateRange_mapsCount() {
        when(indexQueryService.getTradingDaysCountByDateRange("SSE", 20240101L, 20240131L))
                .thenReturn(new IndexQueryService.TradingDaysCount(
                        "SSE", 20240101L, 20240131L, 20, 20240102L, 20240131L));

        CalendarTradingDaysCountResponse response = service.getTradingDaysCountByDateRange(
                CalendarTradingDaysCountRequest.newBuilder()
                        .setExchange("SSE").setStartDate(20240101L).setEndDate(20240131L).build());

        assertEquals("SSE", response.getExchange());
        assertEquals(20, response.getTradingDaysCount());
        assertEquals(20240102L, response.getFirstTradingDate());
        assertEquals(20240131L, response.getLastTradingDate());
    }

    @Test
    public void getSwIndustryMembers_mapsLevelAndOptionalDates() {
        SwIndustryMember member = new SwIndustryMember();
        member.setTsCode("600000.SH");
        member.setName("浦发银行");
        member.setL1Code("801010");
        member.setL1Name("银行");
        member.setL2Code("801011");
        member.setL2Name("国有大型银行");
        member.setL3Code("80101101");
        member.setL3Name("国有大型银行III");
        member.setIsNew(null);
        when(indexQueryService.getSwIndustryMembers("600000.SH", "", "L2", "", 0, 0))
                .thenReturn(List.of(member));

        SwIndustryMembersResponse response = service.getSwIndustryMembers(
                SwIndustryMembersRequest.newBuilder().setTsCode("600000.SH").setLevel("L2").build());

        assertEquals(1, response.getItemsCount());
        SwIndustryMemberItem item = response.getItems(0);
        assertEquals("600000.SH", item.getTsCode());
        assertEquals("L2", item.getLevel());
        // is_new / in_date / out_date 数据库可空：字符串给空串，时间戳未设置保持 absent
        assertEquals("", item.getIsNew());
        assertFalse(item.hasInDate());
        assertFalse(item.hasOutDate());
    }

    @Test
    public void getStockSwIndustryInfo_mapsClassifyFields() {
        when(indexQueryService.getStockSwIndustryInfo("600000.SH", "", "", 0, 0))
                .thenReturn(List.of(new IndexQueryService.StockSwIndustryInfo(
                        "600000.SH", "801010", "801011", "银行", "L1", "parent", "1", "SW2021", "{}")));

        StockSwIndustryInfoResponse response = service.getStockSwIndustryInfo(
                StockSwIndustryInfoRequest.newBuilder().setTsCode("600000.SH").build());

        assertEquals(1, response.getItemsCount());
        StockSwIndustryInfoItem item = response.getItems(0);
        assertEquals("600000.SH", item.getTsCode());
        assertEquals("801011", item.getIndustryCode());
        assertEquals("银行", item.getIndustryName());
        assertEquals("L1", item.getLevel());
        assertEquals("SW2021", item.getSrc());
        verify(indexQueryService).getStockSwIndustryInfo("600000.SH", "", "", 0, 0);
    }

    private IndexInfo indexInfo() {
        IndexInfo indexInfo = new IndexInfo();
        indexInfo.setTsCode("000300.SH");
        indexInfo.setName("沪深300");
        indexInfo.setFullName("沪深300指数");
        indexInfo.setMarket("SI");
        indexInfo.setBaseDate(20240101L);
        indexInfo.setHasDaily(1);
        return indexInfo;
    }

    private IndexDaily daily(String tsCode, long tradeDate, double close) {
        IndexDaily daily = new IndexDaily();
        daily.setTsCode(tsCode);
        daily.setTradeDate(tradeDate);
        daily.setClose(close);
        return daily;
    }

    @Test
    public void getIndexDailyByTsCodeAndDateRange_cutoffDoesNotDropLaterRows() {
        IndexDaily visible = daily("000300.SH", 20240102L, 10.5);
        visible.setWrittenAt(LocalDateTime.of(2026, 1, 5, 14, 0, 0));
        IndexDaily later = daily("000300.SH", 20240103L, 11.0);
        later.setWrittenAt(LocalDateTime.of(2026, 1, 5, 16, 0, 0));
        when(indexQueryService.getIndexDailyByTsCodeAndDateRange("000300.SH", 20240101L, 20240131L))
                .thenReturn(List.of(visible, later));
        when(indexQueryService.getIndexCompleteness("000300.SH", 20240101L, 20240131L))
                .thenReturn(new IndexQueryService.IndexCompleteness(
                        true, 2, 2, 0, List.of(), false));

        IndexDailyByTsCodeAndDateRangeResponse response = service.getIndexDailyByTsCodeAndDateRange(
                IndexDailyByTsCodeAndDateRangeRequest.newBuilder()
                        .setTsCode("000300.SH")
                        .setStartDate(20240101L)
                        .setEndDate(20240131L)
                        .setDecisionTime("2026-01-05T15:00:00+08:00")
                        .build());

        assertEquals(2, response.getItemsCount());
        assertEquals(20240102L, response.getItems(0).getTradeDate());
        assertEquals("2026-01-05T14:00:00+08:00", response.getItems(0).getWrittenAt());
        assertEquals("", response.getItems(0).getCreatedAt());
        assertEquals(20240103L, response.getItems(1).getTradeDate());
        assertEquals("2026-01-05T16:00:00+08:00", response.getItems(1).getWrittenAt());
    }

    @Test
    public void getIndexDailyByTsCodeAndDateRange_illegalDecisionTime_throwsBeforeQuery() {
        IllegalArgumentException thrown = assertThrows(IllegalArgumentException.class, () ->
                service.getIndexDailyByTsCodeAndDateRange(
                        IndexDailyByTsCodeAndDateRangeRequest.newBuilder()
                                .setTsCode("000300.SH")
                                .setDecisionTime("not-a-time")
                                .build()));
        assertEquals(AvailabilityCutoff.FORMAT_REJECTED, thrown.getMessage());
        verify(indexQueryService, never()).getIndexDailyByTsCodeAndDateRange(anyString(), anyLong(), anyLong());
    }
}
