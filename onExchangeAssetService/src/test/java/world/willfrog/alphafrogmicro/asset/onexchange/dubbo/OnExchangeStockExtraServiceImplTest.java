package world.willfrog.alphafrogmicro.asset.onexchange.dubbo;

import org.junit.Test;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.StockCbDailyByTsCodeAndDateRangeRequest;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.StockCbDailyByTsCodeAndDateRangeResponse;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.StockCbDailyItem;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.StockFinancialQueryRequest;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.StockIncomeItem;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.StockIncomeQueryResponse;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.StockStkAhByTsCodeAndDateRangeRequest;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.StockStkAhByTsCodeAndDateRangeResponse;
import world.willfrog.alphafrogmicro.asset.idl.onexchange.StockStkAhItem;
import world.willfrog.alphafrogmicro.asset.onexchange.query.StockQueryService;
import world.willfrog.alphafrogmicro.common.utils.DateConvertUtils;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.stock.CbDaily;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.stock.StkAh;
import world.willfrog.alphafrogmicro.market.persistence.pojo.onexchange.stock.StockIncome;

import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 新契约 OnExchangeStockExtraService 的空值映射：数据库可空数值列在 optional 字段里
 * 保持「没有值」，有值的列原样返回；字符串可空列返回空串。
 */
public class OnExchangeStockExtraServiceImplTest {

    @Test
    public void getCbDailyByTsCodeAndDateRange_nullNumericFields_keptUnset() {
        CbDaily row = new CbDaily();
        row.setTsCode("113001.SH");
        row.setTradeDate(1700000000000L);
        row.setPremium("{\"bond_value\":90.1}");
        StockQueryService stockQueryService = mock(StockQueryService.class);
        when(stockQueryService.getCbDailyByTsCodeAndDateRange("113001.SH", 1L, 2L))
                .thenReturn(List.of(row));
        OnExchangeStockExtraServiceImpl impl = new OnExchangeStockExtraServiceImpl(stockQueryService);

        StockCbDailyByTsCodeAndDateRangeResponse response = impl.getCbDailyByTsCodeAndDateRange(
                StockCbDailyByTsCodeAndDateRangeRequest.newBuilder()
                        .setTsCode("113001.SH")
                        .setStartDate(1L)
                        .setEndDate(2L)
                        .build());

        assertEquals(1, response.getItemsCount());
        StockCbDailyItem item = response.getItems(0);
        assertEquals("113001.SH", item.getTsCode());
        assertEquals(1700000000000L, item.getTradeDate());
        assertEquals("{\"bond_value\":90.1}", item.getPremium());
        // 行情列全部为空：optional 字段保持未设置，不改写成 0
        assertFalse(item.hasPreClose());
        assertFalse(item.hasOpen());
        assertFalse(item.hasHigh());
        assertFalse(item.hasLow());
        assertFalse(item.hasClose());
        assertFalse(item.hasChange());
        assertFalse(item.hasPctChg());
        assertFalse(item.hasVol());
        assertFalse(item.hasAmount());
    }

    @Test
    public void getCbDailyByTsCodeAndDateRange_presentValues_kept() {
        CbDaily row = new CbDaily();
        row.setTsCode("113001.SH");
        row.setTradeDate(1700000000000L);
        row.setPreClose(100.0);
        row.setOpen(101.0);
        row.setHigh(102.0);
        row.setLow(99.0);
        row.setClose(101.5);
        row.setChange(1.5);
        row.setPctChg(1.5);
        row.setVol(1000.0);
        row.setAmount(101500.0);
        row.setPremium("{}");
        StockQueryService stockQueryService = mock(StockQueryService.class);
        when(stockQueryService.getCbDailyByTsCodeAndDateRange("113001.SH", 1L, 2L))
                .thenReturn(List.of(row));
        OnExchangeStockExtraServiceImpl impl = new OnExchangeStockExtraServiceImpl(stockQueryService);

        StockCbDailyItem item = impl.getCbDailyByTsCodeAndDateRange(
                        StockCbDailyByTsCodeAndDateRangeRequest.newBuilder()
                                .setTsCode("113001.SH")
                                .setStartDate(1L)
                                .setEndDate(2L)
                                .build())
                .getItems(0);

        assertTrue(item.hasPreClose());
        assertEquals(100.0, item.getPreClose(), 0.0);
        assertTrue(item.hasClose());
        assertEquals(101.5, item.getClose(), 0.0);
        assertTrue(item.hasAmount());
        assertEquals(101500.0, item.getAmount(), 0.0);
    }

    @Test
    public void getStkAhByTsCodeAndDateRange_nullNumericFields_keptUnset() {
        StkAh row = new StkAh();
        row.setTsCode("600519.SH");
        // hk_code 与全部比价数值列为空
        row.setTradeDate(1700000000000L);
        StockQueryService stockQueryService = mock(StockQueryService.class);
        when(stockQueryService.getStkAhByTsCodeAndDateRange("600519.SH", 1L, 2L))
                .thenReturn(List.of(row));
        OnExchangeStockExtraServiceImpl impl = new OnExchangeStockExtraServiceImpl(stockQueryService);

        StockStkAhByTsCodeAndDateRangeResponse response = impl.getStkAhByTsCodeAndDateRange(
                StockStkAhByTsCodeAndDateRangeRequest.newBuilder()
                        .setTsCode("600519.SH")
                        .setStartDate(1L)
                        .setEndDate(2L)
                        .build());

        assertEquals(1, response.getItemsCount());
        StockStkAhItem item = response.getItems(0);
        assertEquals("600519.SH", item.getTsCode());
        assertEquals("", item.getHkCode());
        assertEquals(1700000000000L, item.getTradeDate());
        assertFalse(item.hasClose());
        assertFalse(item.hasHkClose());
        assertFalse(item.hasPctChg());
        assertFalse(item.hasHkPctChg());
        assertFalse(item.hasAhComparison());
        assertFalse(item.hasAhPremium());
    }

    @Test
    public void getStkAhByTsCodeAndDateRange_presentValues_kept() {
        StkAh row = new StkAh();
        row.setTsCode("600519.SH");
        row.setHkCode("00700.HK");
        row.setTradeDate(1700000000000L);
        row.setClose(1700.0);
        row.setHkClose(320.0);
        row.setPctChg(1.2);
        row.setHkPctChg(-0.5);
        row.setAhComparison(5.31);
        row.setAhPremium(431.0);
        StockQueryService stockQueryService = mock(StockQueryService.class);
        when(stockQueryService.getStkAhByTsCodeAndDateRange("600519.SH", 1L, 2L))
                .thenReturn(List.of(row));
        OnExchangeStockExtraServiceImpl impl = new OnExchangeStockExtraServiceImpl(stockQueryService);

        StockStkAhItem item = impl.getStkAhByTsCodeAndDateRange(
                        StockStkAhByTsCodeAndDateRangeRequest.newBuilder()
                                .setTsCode("600519.SH")
                                .setStartDate(1L)
                                .setEndDate(2L)
                                .build())
                .getItems(0);

        assertEquals("00700.HK", item.getHkCode());
        assertEquals(1700.0, item.getClose(), 0.0);
        assertEquals(320.0, item.getHkClose(), 0.0);
        assertTrue(item.hasAhComparison());
        assertEquals(5.31, item.getAhComparison(), 1e-9);
        assertTrue(item.hasAhPremium());
        assertEquals(431.0, item.getAhPremium(), 0.0);
    }

    @Test
    public void queryStockIncome_nullNumericFields_keptUnset() {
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
        OnExchangeStockExtraServiceImpl impl = new OnExchangeStockExtraServiceImpl(stockQueryService);

        StockIncomeQueryResponse response = impl.queryStockIncome(
                StockFinancialQueryRequest.newBuilder()
                        .setTsCode("600519.SH")
                        .setStartPeriod("20220101")
                        .setEndPeriod("20231231")
                        .build());

        assertEquals(1, response.getItemsCount());
        StockIncomeItem item = response.getItems(0);
        assertEquals("600519.SH", item.getTsCode());
        assertEquals(DateConvertUtils.convertTimestampToString(endDate, "yyyyMMdd"), item.getEndDate());
        assertEquals("1", item.getReportType());
        assertTrue(item.hasRevenue());
        assertEquals(100.5, item.getRevenue(), 0.0);
        // 数据库空值在 optional 字段保持未设置，不用 0 冒充
        assertFalse(item.hasTotalRevenue());
        assertFalse(item.hasNIncome());
        assertFalse(item.hasRdExp());
    }

    @Test
    public void queryStockIncome_nullEndDate_returnsEmptyDateString() {
        StockIncome row = new StockIncome();
        row.setTsCode("600519.SH");
        StockQueryService stockQueryService = mock(StockQueryService.class);
        when(stockQueryService.queryStockIncome(
                eq("600519.SH"),
                eq(DateConvertUtils.convertDateStrToLong("20220101", "yyyyMMdd")),
                eq(DateConvertUtils.convertDateStrToLong("20231231", "yyyyMMdd"))))
                .thenReturn(List.of(row));
        OnExchangeStockExtraServiceImpl impl = new OnExchangeStockExtraServiceImpl(stockQueryService);

        StockIncomeQueryResponse response = impl.queryStockIncome(
                StockFinancialQueryRequest.newBuilder()
                        .setTsCode("600519.SH")
                        .setStartPeriod("20220101")
                        .setEndPeriod("20231231")
                        .build());

        assertEquals(1, response.getItemsCount());
        assertEquals("", response.getItems(0).getEndDate());
    }
}
