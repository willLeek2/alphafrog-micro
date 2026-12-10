package world.willfrog.alphafrogmicro.domestic.stock;

import org.junit.Test;
import org.springframework.core.env.Environment;
import world.willfrog.alphafrogmicro.common.dao.domestic.stock.CbDailyDao;
import world.willfrog.alphafrogmicro.common.dao.domestic.stock.StkAhDao;
import world.willfrog.alphafrogmicro.common.dao.domestic.stock.StockBalancesheetDao;
import world.willfrog.alphafrogmicro.common.dao.domestic.stock.StockCashflowDao;
import world.willfrog.alphafrogmicro.common.dao.domestic.stock.StockExpressDao;
import world.willfrog.alphafrogmicro.common.dao.domestic.stock.StockFinaIndicatorDao;
import world.willfrog.alphafrogmicro.common.dao.domestic.stock.StockInfoDao;
import world.willfrog.alphafrogmicro.common.dao.domestic.stock.StockIncomeDao;
import world.willfrog.alphafrogmicro.common.dao.domestic.stock.StockQuoteDao;
import world.willfrog.alphafrogmicro.common.dao.domestic.stock.StockReportRcDao;
import world.willfrog.alphafrogmicro.common.pojo.domestic.stock.StockInfo;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticStockInfoByTsCodeRequest;
import world.willfrog.alphafrogmicro.domestic.idl.DomesticStockInfoByTsCodeResponse;

import java.util.List;

import static org.junit.Assert.assertEquals;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 完整信息接口地区/行业/市场/交易所四字段一一对应赋值的单元测试。
 */
public class DomesticStockServiceImplFullInfoTest {

    private StockInfo fullStock() {
        StockInfo stockInfo = new StockInfo();
        stockInfo.setTsCode("600519.SH");
        stockInfo.setSymbol("600519");
        stockInfo.setName("贵州茅台");
        stockInfo.setArea("贵州");
        stockInfo.setIndustry("白酒");
        stockInfo.setMarket("主板");
        stockInfo.setExchange("上海证券交易所");
        return stockInfo;
    }

    private DomesticStockServiceImpl newService(StockInfoDao stockInfoDao) {
        return new DomesticStockServiceImpl(
                stockInfoDao,
                mock(StockQuoteDao.class),
                mock(StockIncomeDao.class),
                mock(StockBalancesheetDao.class),
                mock(StockCashflowDao.class),
                mock(StockExpressDao.class),
                mock(StockFinaIndicatorDao.class),
                mock(StockReportRcDao.class),
                mock(CbDailyDao.class),
                mock(StkAhDao.class),
                mock(Environment.class));
    }

    @Test
    public void getStockInfoByTsCode_mapsAreaIndustryMarketExchangeFromSource() {
        StockInfoDao stockInfoDao = mock(StockInfoDao.class);
        when(stockInfoDao.getStockInfoByTsCode(eq("600519.SH"), anyInt(), anyInt()))
                .thenReturn(List.of(fullStock()));
        DomesticStockServiceImpl service = newService(stockInfoDao);

        DomesticStockInfoByTsCodeResponse response = service.getStockInfoByTsCode(
                DomesticStockInfoByTsCodeRequest.newBuilder().setTsCode("600519.SH").build());

        // 四个字段与数据来源一一对应，不允许地区填进市场、行业填进交易所
        assertEquals("贵州", response.getItem().getArea());
        assertEquals("白酒", response.getItem().getIndustry());
        assertEquals("主板", response.getItem().getMarket());
        assertEquals("上海证券交易所", response.getItem().getExchange());
        assertEquals("贵州茅台", response.getItem().getName());
        assertEquals("600519.SH", response.getItem().getTsCode());
    }

    @Test
    public void getStockInfoByTsCode_noResidualValuesWhenMarketExchangeNull() {
        StockInfo stockInfo = fullStock();
        stockInfo.setMarket(null);
        stockInfo.setExchange(null);
        StockInfoDao stockInfoDao = mock(StockInfoDao.class);
        when(stockInfoDao.getStockInfoByTsCode(anyString(), anyInt(), anyInt()))
                .thenReturn(List.of(stockInfo));
        DomesticStockServiceImpl service = newService(stockInfoDao);

        DomesticStockInfoByTsCodeResponse response = service.getStockInfoByTsCode(
                DomesticStockInfoByTsCodeRequest.newBuilder().setTsCode("600519.SH").build());

        // 市场与交易所为空时保持为空，不再残留地区/行业的值
        assertEquals("", response.getItem().getMarket());
        assertEquals("", response.getItem().getExchange());
        assertEquals("贵州", response.getItem().getArea());
        assertEquals("白酒", response.getItem().getIndustry());
    }
}
